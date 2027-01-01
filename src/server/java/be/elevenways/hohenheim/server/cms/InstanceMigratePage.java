package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.MigrationTargetView;
import be.elevenways.hohenheim.instance.MoveServerView;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.database.DatabaseServerMoves;
import be.elevenways.hohenheim.server.cluster.AppMoves;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.MasterReach;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.server.page.PageActions;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Move tab on an instance: to another host of the server it runs on (the cold move, one placed migrate operation
 * offered once per eligible destination row, its form preset with that host) and, on a cluster's master, to another
 * server (the move between servers, one placed form per server that can take it now). On an address of its own it is
 * the same tab with the "to another server" card alone: one page, two placements, as the Files tab has them.
 *
 * OPERATOR-ONLY, twice over and deliberately: {@link #visibleFor} hides the tab AND 404s its route for anyone without
 * the installation-wide admin permission, and the migrate operation's authorizer and
 * {@code InstanceMigrations.migrateTo} refuse everyone else by name. Placement is an operator authority, so the
 * delegated surface never carries this page ({@link InstanceParts#manage()} and SiteParts' manage twin do not list
 * it).
 *
 * AIDEV-NOTE: a linked server's app opens it too ({@link #servesHeld}): its host card says in one line that a move
 * between that server's hosts is made on that server's own panel, and offers no form: this tab's migrate form carries
 * its host hidden per surveyed row (transport), and this server's survey reads this server's hosts alone, so a form
 * here drew no host and could not work (seen on the real master 2026-12-04). The server card is drawn on a master
 * only: a managed server's own panel says the move is asked from its master's, which alone orders the server the app
 * lands on (cluster AppMoveOrders). A linked server's address of its own opens it the same way: the master orders its
 * move, carried to that server as an app's is.
 */
public final class InstanceMigratePage implements RecordTab.Rendered<Row> {

    /** Which records the tab sits on; every fact that differs between them is an exhaustive switch here. */
    private enum Placement { APP, SITE }

    private final @NonNull Placement placement;

    /** The app's tab. */
    public InstanceMigratePage() {
        this(Placement.APP);
    }

    private InstanceMigratePage(@NonNull Placement placement) {
        this.placement = placement;
    }

    /** @return the tab on an address of its own: its move to another server alone */
    public static @NonNull InstanceMigratePage onSites() {
        return new InstanceMigratePage(Placement.SITE);
    }

    /** The cold move's dialog: what it is and that the app stops while it moves, wherever a move is offered. */
    static final ConfirmationSpec COLD_MOVE = ConfirmationSpec.of(HohenheimMicrocopy.INSTANCE_MIGRATE.of("migrate"),
        HohenheimMicrocopy.INSTANCE_MIGRATE.of("migrate_here"), HohenheimMicrocopy.INSTANCE_MIGRATE.of("cold_note"),
        ActionStyle.DESTRUCTIVE);

    /** The words after a move: with databases, that a backup of each was taken first. */
    static @NonNull Microcopy migratedToast(@NonNull Row instance, @NonNull String host) {
        // A linked server's app tells no databases here: this server's links are not that server's.
        return HohenheimMicrocopy.INSTANCE.of(instance instanceof HeldRow
                || InstanceDatabaseLinks.databasesOf(instance).isEmpty() ? "migrated_toast"
                : "migrated_toast_databases")
            .withArg("name", instance.get(InstanceModel.NAME))
            .withArg("host", host);
    }

    /** The move between servers' dialog, FO119 screen 9: its body names the app and the server it runs on. */
    static final ConfirmationSpec SERVER_MOVE = ConfirmationSpec.of(
        HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_title"), HohenheimMicrocopy.INSTANCE_MIGRATE.of(
            "move_server_move"), HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_note"), ActionStyle.DESTRUCTIVE);

    /** The migrate operation over this tab's own record, its destination carried hidden per row. */
    private static final PanelAction<Row> MIGRATE = PanelAction.<Row, Integer>places(InstanceOperations.MIGRATE,
            ActionPlacement.PAGE, (request, serverId) -> CmsActionResult.refreshWithToast(
                migratedToast(request.subject(), request.subject() instanceof HeldRow ? String.valueOf(serverId)
                    : HostModel.nameOf(serverId))))
        .confirmation(COLD_MOVE)
        // The destination is the row's own; the dialog names it beside the source, so a move is confirmed for
        // exactly the two hosts it involves.
        .confirmationBody((instance, input) -> {
            if (instance instanceof HeldRow) {
                return HohenheimMicrocopy.INSTANCE_MIGRATE.of("migrate_confirm_held").withArg("name",
                    instance.get(InstanceModel.NAME));
            }
            int to = destination(input);
            List<String> databases = DatabaseServerMoves.movingNames(instance, to);
            Microcopy confirm = HohenheimMicrocopy.INSTANCE_MIGRATE.of(databases.isEmpty() ? "migrate_confirm"
                    : "migrate_confirm_databases")
                .withArg("name", instance.get(InstanceModel.NAME))
                .withArg("from", HostModel.canonicalNameOf(instance.get(InstanceModel.HOST_ID)))
                .withArg("to", HostModel.nameOf(to))
                .withArg("databases", String.join(", ", databases));
            // Where each folder lands there, by its area's name, before the move: the move's run says it again.
            List<Microcopy> folders = InstanceVolumes.landingWords(instance.get(InstanceModel.ID), to);
            return folders.isEmpty() ? confirm : HohenheimMicrocopy.INSTANCE_MIGRATE.of("migrate_confirm_folders")
                .withArg("confirm", confirm).withArg("to", HostModel.nameOf(to))
                .withArg("folders", Microcopy.list(folders));
        })
        .transport(InstanceOperations.TARGET_HOST.name())
        .selectedByRoute(instance -> routeKey(instance, instance.get(InstanceModel.ID)))
        .build();

    /** The move to another server over this tab's own record, its server carried hidden per row. */
    private static final PanelAction<Row> MOVE = PanelAction.<Row, Void>placesRun(InstanceOperations.MOVE_TO_SERVER,
            ActionPlacement.PAGE)
        .confirmation(SERVER_MOVE)
        .confirmationBody((instance, input) -> HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_confirm")
            .withArg("name", instance.get(InstanceModel.NAME))
            .withArg("from", serverOf(instance))
            .withArg("to", serverNamed(input.get(InstanceOperations.TARGET_SERVER.getName()))))
        .transport(InstanceOperations.TARGET_SERVER.getName())
        .selectedByRoute(instance -> routeKey(instance, instance.get(InstanceModel.ID)))
        .build();

    /** The move between servers' dialog on an address: what moves with it, and that it is served until it moved. */
    static final ConfirmationSpec ADDRESS_MOVE = ConfirmationSpec.of(
        HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_title"), HohenheimMicrocopy.INSTANCE_MIGRATE.of(
            "move_server_move"), HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_note"), ActionStyle.DESTRUCTIVE);

    /** The move of an address of its own to another server over this tab's own record, its server hidden per row. */
    private static final PanelAction<Row> MOVE_ADDRESS = PanelAction.<Row, Void>placesRun(
            InstanceOperations.MOVE_ADDRESS_TO_SERVER, ActionPlacement.PAGE)
        .confirmation(ADDRESS_MOVE)
        .confirmationBody((site, input) -> HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_confirm")
            .withArg("name", site.get(SiteModel.NAME))
            .withArg("from", serverOf(site))
            .withArg("to", serverNamed(input.get(InstanceOperations.TARGET_SERVER.getName()))))
        .transport(InstanceOperations.TARGET_SERVER.getName())
        .selectedByRoute(site -> routeKey(site, site.get(SiteModel.ID)))
        .build();

    @Override
    public @NonNull Identifier id() {
        return switch (this.placement) {
            case APP -> HohenheimIds.id("instance_migrate");
            case SITE -> HohenheimIds.id("site_migrate");
        };
    }

    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE.of("migrate"); }
    /**
     * Housekeeping, not an everyday destination: the tab lives in the strip's "More"
     * menu so the visible strip stays the handful of tabs an operator opens daily.
     */
    @Override public boolean secondaryTab() { return true; }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.MIGRATE; }
    @Override public @NonNull Icon icon() { return Icon.of("truck-fast"); }

    /**
     * Hide AND enforce: an operator authority is not merely an unrendered button, so the
     * route answers 404 for a delegate rather than a form whose submit can only refuse.
     *
     * AIDEV-NOTE: an app in the Trash has no such tab: nothing of it moves before it is restored, and the survey
     * resolves live apps alone, so the tab it linked answered 422 (2026-12-23).
     */
    @Override
    public boolean visibleFor(@NonNull Row record, @NonNull AccessContext accessContext) {
        // A server that lets this one only look refuses the move whoever asks it.
        if (record instanceof HeldRow held && MasterReach.onlyLooksAt(held)) {
            return false;
        }
        // An address that cannot move (one serving an app, a folder of the host) is offered it all the same, as an app
        // that cannot is: its move refuses in words naming what to do.
        return HohenheimAccess.isAdmin(accessContext) && switch (this.placement) {
            case APP -> !InstanceModel.SOFT_DELETE.isTrashed(record) && !InstanceKinds.runsNothing(record);
            case SITE -> true;
        };
    }

    /** A linked server's app or address opens it too: see the class note. */
    @Override
    public boolean servesHeld() {
        return true;
    }

    @Override
    public @NonNull List<PanelAction<Row>> actions() {
        return switch (this.placement) {
            case APP -> List.of(MIGRATE, MOVE);
            case SITE -> List.of(MOVE_ADDRESS);
        };
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row record) {
        return switch (this.placement) {
            case APP -> this.renderApp(request, record);
            case SITE -> this.renderAddress(request, record);
        };
    }

    /** The address's tab: the "to another server" card alone, in the same words with the address's name. */
    private @NonNull ActionResult<?> renderAddress(@NonNull PanelRequest request, @NonNull Row site) {
        Conduit conduit = request.conduit();
        String name = this.nameOf(site);
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(conduit, HohenheimMicrocopy.INSTANCE_MIGRATE, name));
        vars.put("instanceName", name);
        vars.put("instanceId", site.get(SiteModel.ID));
        vars.put("held", site instanceof HeldRow);
        vars.put("hostMove", false);
        vars.put("server", serverOf(site));
        vars.put("sourceHost", "");
        vars.put("targets", List.of());
        // Whether it may move now is the operation's own offer: a server whose form it withholds draws none.
        vars.put("servers", this.serversFor(request, site, true));
        vars.put("serversNote", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_note"));
        String master = AppMoves.masterName();
        vars.put("master", master == null ? "" : master);
        vars.put("head", recordHead(conduit));
        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_MIGRATE, vars);
    }

    private @NonNull ActionResult<?> renderApp(@NonNull PanelRequest request, @NonNull Row instance) {
        Conduit conduit = request.conduit();
        Integer instanceId = instance.get(InstanceModel.ID);
        String name = String.valueOf((Object) instance.get(InstanceModel.NAME));
        boolean held = instance instanceof HeldRow;
        // The protected-status vocabulary is asked, never re-listed: a fourth in-flight
        // status refuses here the moment it refuses in InstanceOperationGuard.
        boolean operable = InstanceModel.isOperable(instance);

        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(conduit, HohenheimMicrocopy.INSTANCE_MIGRATE, name));
        vars.put("instanceName", name);
        vars.put("instanceId", instanceId);
        vars.put("held", held);
        String server = serverOf(instance);
        vars.put("server", server);
        // An app made of releases moves to no other host, whichever server it is on: said once, with what does work,
        // where the move or the survey would stand.
        Microcopy staysOnHost = InstanceMigrations.releasesRefusal(instance);
        vars.put("staysOnHost", staysOnHost);
        vars.put("elsewhere", held && staysOnHost == null ? HohenheimMicrocopy.INSTANCE_MIGRATE
            .of("to_another_host_elsewhere").withArg("server", server)
            .withArg("action", InstanceActions.HELD_MIGRATE_LABEL) : null);
        vars.put("sourceHost", held ? "" : HostModel.canonicalNameOf(instance.get(InstanceModel.HOST_ID)));
        vars.put("operable", operable);
        vars.put("status", instance.get(InstanceModel.STATUS));
        vars.put("targets", held || !operable || staysOnHost != null ? List.of()
            : this.targetsFor(request, instance, operable));
        // A device of its server stays with its server: the refusal stands where the servers would, with the way to
        // the tab that takes them back (board FO157 screen 5); the move itself refuses it in the same words.
        InstanceDevices.HeldDevices devices = held ? null : InstanceDevices.heldDevices(instance);
        vars.put("devicesTitle", devices == null ? null : devices.title().asString(conduit));
        vars.put("devicesBody", devices == null ? null : devices.body().asString(conduit));
        vars.put("devicesTarget", devices == null ? null : CmsRoutes.subpage(request.panelSlug(),
            HohenheimSlugs.INSTANCES, instanceId, HohenheimSlugs.Tab.DEVICES));
        vars.put("servers", devices != null ? List.of() : this.serversFor(request, instance, operable));
        vars.put("serversNote", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_note"));
        String master = AppMoves.masterName();
        vars.put("master", master == null ? "" : master);
        vars.put("head", recordHead(conduit));
        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_MIGRATE, vars);
    }

    /** The cluster's servers as moves to them stand now, each that can take it carrying its preset form. */
    private @NonNull List<MoveServerView> serversFor(@NonNull PanelRequest request, @NonNull Row record,
                                                     boolean operable) {
        Conduit conduit = request.conduit();
        String here = serverOf(record);
        PanelAction<Row> move = switch (this.placement) {
            case APP -> MOVE;
            case SITE -> MOVE_ADDRESS;
        };
        List<MoveServerView> views = new ArrayList<>();
        for (AppMoves.Destination destination : AppMoves.destinations()) {
            Microcopy state = destination.name().equals(here)
                ? HohenheimMicrocopy.INSTANCE_MIGRATE.of(switch (this.placement) {
                    case APP -> "move_server_runs_here";
                    case SITE -> "move_address_served_here";
                }).withArg("name", this.nameOf(record))
                : destination.unavailable();
            views.add(new MoveServerView(destination.name(), destination.token(),
                state == null ? "" : state.asString(conduit),
                state == null && operable ? this.formFor(request, record, move,
                    Map.of(InstanceOperations.TARGET_SERVER.getName(), destination.token())) : null));
        }
        return views;
    }

    private @NonNull String nameOf(@NonNull Row record) {
        return switch (this.placement) {
            case APP -> String.valueOf((Object) record.get(InstanceModel.NAME));
            case SITE -> String.valueOf((Object) record.get(SiteModel.NAME));
        };
    }

    /** The survey, every refusal resolved for this reader's locale, an eligible row carrying its preset form. */
    private @NonNull List<MigrationTargetView> targetsFor(@NonNull PanelRequest request, @NonNull Row instance,
                                                          boolean operable) {
        Conduit conduit = request.conduit();
        List<MigrationTargetView> views = new ArrayList<>();
        for (InstanceMigrations.Destination destination
                : new InstanceMigrations().destinationsFor(instance.get(InstanceModel.ID))) {
            boolean offered = destination.eligible() && operable;
            views.add(new MigrationTargetView(
                destination.serverId(),
                destination.name(),
                destination.eligible(),
                destination.refusal() == null ? ""
                    : destination.refusal().asString(conduit),
                destination.bookableMb() > 0,
                destination.bookedMb(),
                destination.bookableMb(),
                offered ? this.formFor(request, instance, MIGRATE,
                    Map.of(InstanceOperations.TARGET_HOST.name(), destination.serverId())) : null));
        }
        return views;
    }

    /** The form of one of this tab's moves preset with its destination; null when the operation withholds a form. */
    private @Nullable PageFormState formFor(@NonNull PanelRequest request, @NonNull Row instance,
                                            @NonNull PanelAction<Row> action, @NonNull Map<String, Object> preset) {
        PageActions.Opened opened = PageActions.open(request, this, instance, action.id(), preset);
        return opened instanceof PageActions.Form form ? form.state() : null;
    }

    /** @return the destination the form opens with, -1 when it names none */
    private static int destination(@NonNull Map<String, Object> input) {
        Object value = input.get(InstanceOperations.TARGET_HOST.name());
        return RawValues.intOr(value, -1);
    }

    /** @return the key the route names the record by: a linked server's by its key among every server's */
    private static @Nullable String routeKey(@NonNull Row record, @Nullable Object id) {
        return record instanceof HeldRow held ? held.listKey() : String.valueOf(id);
    }

    /** @return the name of the server the app runs on: a linked server's, else this one's */
    private static @NonNull String serverOf(@NonNull Row instance) {
        String linked = instance instanceof HeldRow held ? AppMoves.serverOf(held) : null;
        return linked != null ? linked : LinkedServers.ownName();
    }

    /** @return the name of the server a move's form names by its identity, the identity itself for none known */
    private static @NonNull String serverNamed(@Nullable Object token) {
        for (AppMoves.Destination destination : AppMoves.destinations()) {
            if (destination.token().equals(token)) {
                return destination.name();
            }
        }
        return String.valueOf(token);
    }
}
