package be.elevenways.hohenheim.server.cms;

import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.routing.MalformedQuery;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import java.util.function.Function;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.instance.ComputerBackupsView;
import be.elevenways.hohenheim.instance.ComputerRestoreView;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackups;
import be.elevenways.hohenheim.server.backup.computers.ComputerBackupsKind;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.ContainerVolumeMoves;
import be.elevenways.hohenheim.server.backup.BackupSchedules;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceQuota;
import be.elevenways.hohenheim.server.instance.MachineFirmware;
import be.elevenways.hohenheim.server.quota.ChargedDimension.Charge;
import be.elevenways.hohenheim.model.InstanceQuotaModel;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.app.PutOnlineReach;
import be.elevenways.hohenheim.ports.PortPurpose;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.runtime.WorkloadLane;
import be.elevenways.hohenheim.HohenheimWidgets;
import be.elevenways.hohenheim.instance.InstanceDiskView;
import be.elevenways.hohenheim.instance.InstanceEndpointTable;
import be.elevenways.hohenheim.instance.InstanceEndpointView;
import be.elevenways.hohenheim.instance.InstanceLiveUsageView;
import be.elevenways.hohenheim.instance.LiveFigureView;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.server.application.AppImageFollowers;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.InstanceStats;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.Reader;
import be.elevenways.protoblast.common.i18n.wording.Wording;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.auth.server.GrantAdministration;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.render.table.HealthCellState;
import be.elevenways.zenit.cms.common.resource.HealthTone;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.OrmConstants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.KnownCapabilities;
import be.elevenways.zenit.common.security.KnownCapability;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.widget.common.WidgetInstance;
import be.elevenways.zenit.widget.common.WidgetTree;
import be.elevenways.zenit.widget.common.builtin.AlertVariant;
import be.elevenways.zenit.widget.common.builtin.AlertWidget;
import be.elevenways.zenit.widget.common.builtin.CardWidget;
import be.elevenways.zenit.widget.common.data.NoticeData;
import be.elevenways.zenit.widget.common.data.UsageData;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.zenit.widget.common.data.WidgetBadge;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Overview tab on an instance, and the record's own front door: the app composition ({@link AppOverview}) over the
 * workload, with the STORED disk observation and the public endpoint resolved out of the port ledger. The verdict
 * above it (running, cannot start, stopped after an error) is the resource's health part ({@link AppHealth}).
 *
 * AIDEV-NOTE: the delegated projection is applied FIELD BY FIELD in {@link #widgets},
 * not by trusting the entry: this is the SAME tab on both panels (both instance entries
 * declare it, {@link InstanceParts}), so the omissions are here or nowhere. See the
 * AIDEV-NOTEs at each censored card for what is dropped and why.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class InstanceOverview {

    private InstanceOverview() {
    }

    /**
     * The tab both instance entries declare; loading it reads the stored evidence afresh. A linked server's workload
     * opens it too, drawn from what that server told ({@link AppOverview#heldWidgets}).
     */
    static @NonNull RecordOverview<Row> tab() {
        return RecordOverview.<Row>fields(RecordOverview.SLUG, HohenheimMicrocopy.INSTANCE.of("overview"))
            .withoutFields()
            .widgets(InstanceOverview::widgets)
            .servesHeld((instance, access) -> AppOverview.heldWidgets(instance, AppDirectory.Source.WORKLOAD, access));
    }

    private static @NonNull WidgetTree widgets(@NonNull Row instance, @NonNull AccessContext accessContext) {
        Conduit conduit = accessContext.conduit();
        Integer instanceId = instance.get(InstanceModel.ID);
        int serverId = HostModel.canonicalHostId(instance.get(InstanceModel.HOST_ID));
        String panelSlug = CmsSupport.panelSlug(conduit);
        boolean delegated = CmsSupport.isDelegatedPanel(conduit);
        LocaleChain locales = conduit.getLocales();
        MessageResolver resolver = conduit.getMessageResolver();

        // Why the instance cannot start, whether it runs and what it is live at are the resource's health verdict
        // (AppHealth), drawn by the framework as the page's first band; this tree is what follows it.
        // The record's actions are its heading's (zenitcms:record-head).
        List<WidgetInstance> top = new ArrayList<>();

        // AIDEV-NOTE: install_error is stamped with the daemon's or transport's OWN text
        // (InstanceInstalls stamps describe(IOException) and "exit N" plus the script's
        // output tail), so it names image registries, socket paths, host paths and ssh
        // failures. The health band already tells the tenant the install failed, which
        // is the fact they can act on; the operator reads the reason here.
        String installError = instance.get(InstanceModel.INSTALL_ERROR);
        if (!delegated && installError != null && !installError.isBlank()) {
            top.add(new WidgetInstance(AlertWidget.ID, Map.of("variant", AlertVariant.DESTRUCTIVE.token()))
                .withData(NoticeData.of(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("install_error")
                    .resolve(locales, resolver), installError)));
        }
        // An app still on named volumes says first that it moves, and how: its deploy, backup and snapshot wait on it.
        Microcopy move = delegated || instanceId == null ? null
            : ContainerVolumeMoves.toMove(InstanceModel.MODEL_ID, instanceId);
        if (move != null) {
            top.add(new WidgetInstance(AlertWidget.ID, Map.of("variant", AlertVariant.WARNING.token()))
                .withData(NoticeData.of(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("move_volumes_first")
                    .resolve(locales, resolver), move.resolve(locales, resolver))));
        }

        if (ComputerBackupsKind.isPlace(instance)) {
            // Its kind and server stand in the heading, and it runs nothing a Details card would tell of (board FO304).
            return AppOverview.compose(top, List.of(new WidgetInstance(HohenheimWidgets.COMPUTER_BACKUPS.id(), Map.of())
                .withData(placeView(instance, instanceId, panelSlug, accessContext))), List.of());
        }

        // A kind a site can serve answers on the names of the sites that serve it (the sites.instance_id reverse lookup
        // the column exists for). A machine no site can serve is reached on its own network instead: its Network card
        // says how it is connected and the addresses its guest holds. Both read the kind's and its driver's facts.
        List<WidgetInstance> main = new ArrayList<>();
        // The ports it answers on directly: the Network card says the outside reaches it on them.
        List<InstanceEndpointView> ports = endpointsOf(instanceId, delegated);
        InstanceKindHandler kind = InstanceKinds.handlerOf(instance);
        PutOnlineReach reach = InstanceKinds.reachOf(instance);
        if (kind != null && reach.asksAddress()) {
            List<Row> sites = Models.get(SiteModel.class).find().where(SiteModel.INSTANCE_ID.eq(instanceId)).all();
            main.add(AppOverview.addresses(sites, accessContext));
            WidgetInstance protection = AppOverview.protection(sites, accessContext);
            if (protection != null) {
                main.add(protection);
            }
        } else if (InstanceKinds.offers(instance, WorkloadLane.GUEST_ADDRESSES)) {
            main.addAll(InstanceNetwork.cards(instance, !ports.isEmpty(), locales, resolver));
        }
        // Only where it holds a port is its Connect to card drawn: no card is drawn for an app
        // reached through its addresses alone, where "holds no port claim" was ledger words about nothing.
        // A service is reached on its ports: the card says where to connect, and names the game address first;
        // its lead speaks to players only when one of its ports is theirs (PortPurpose.reachedByPlayers). A port its
        // host alone reaches is the app's own (an RCON port), so a service's card leaves it out.
        boolean service = reach.asksPorts();
        List<InstanceEndpointView> listed = service ? forPlayers(ports) : ports;
        if (!listed.isEmpty()) {
            String gameAddress = instance.get(InstanceModel.GAME_ADDRESS);
            WidgetInstance card = portsCard(HohenheimMicrocopy.INSTANCE_OVERVIEW.of(service ? "connect" : "endpoint"),
                service && gameAddress != null
                    ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("connect_name").withArg("address", gameAddress)
                    : service ? PortPurpose.connectLead(namedPorts(InstanceModel.settingsOf(instance)).stream()
                        .map(PublishedPort::purpose).toList())
                    : HohenheimMicrocopy.INSTANCE_OVERVIEW.of("endpoint_hint"), listed, liveFigure(instance));
            // The game address is the operator's entry on the Configuration (InstanceParts.gameAddressAccess): the card
            // that names it leads there, so a game server is given a name from its own page.
            String linkKey = gameAddress != null ? "game_address_change" : "game_address_set";
            main.add(service && !delegated ? CardWidget.withLink(card, HohenheimMicrocopy.INSTANCE_OVERVIEW.of(linkKey),
                CmsRoutes.detail(panelSlug, HohenheimSlugs.INSTANCES, instanceId).toUrl(), "pen") : card);
        }
        // Memory, CPU, disk. A running workload's memory and CPU are LIVE: the gauges' element holds the stats hub's
        // feed while this page is open (seeded from what the hub holds now), never a stream opened by this render.
        // An application's three are its serving release's, the container that runs (ApplicationReleases.runtimeRows).
        Row runtime = ApplicationReleases.runtimeRowOf(instance);
        List<WidgetInstance> gauges = new ArrayList<>(resourceGauges(runtime, locales, resolver));
        gauges.addAll(volumeGauges(InstanceVolumes.declaredFor(instanceId)));
        main.add(AppOverview.resources(gauges));

        List<WidgetInstance> side = new ArrayList<>();
        side.add(AppOverview.details(facts(instance, runtime, serverId, panelSlug, delegated, accessContext)));
        // AIDEV-NOTE: the per-record RECENT ACTIVITY card, read through core's per-record history
        // (AdminActivityResource.recentFor over History.inContext), narrowed by the shared
        // `zenit:activity` source's rules.
        // AIDEV-NOTE: OPERATOR-ONLY, and deliberately by omission rather than by an empty
        // list. The shared source is registered with HohenheimSources.ADMIN_ACCESS
        // (HohenheimRecordSources.register -> ActivitySources.register("admin", ADMIN_ACCESS)), so
        // a tenant fails the source's own gate and would be shown a card that is always empty --
        // a censoring that looks like a bug. Widening the audience is a decision about the AUDIT
        // LOG, not about this page: the log carries every operator's actions on every record.
        if (!delegated) {
            side.add(AppOverview.recent(Models.get(InstanceModel.class), instanceId, accessContext));
        } else {
            side.add(yourPart(instanceId, accessContext, locales, resolver));
        }
        return AppOverview.compose(top, main, side);
    }

    /** @return the press as words alone, as the dialog of a place's page draws it; null for one that is not offered */
    private static @Nullable InvokeActionState inWords(@Nullable InvokeActionState press) {
        return press == null ? null : press.inHeading();
    }

    /** The page of a place one computer backs up into, with the presses this reader is offered on it. */
    private static @NonNull ComputerBackupsView placeView(@NonNull Row place, int instanceId,
                                                          @NonNull String panelSlug, @NonNull AccessContext access) {
        Endpoint.declareQueryOn(access.conduit(), MalformedQuery.ABSENT, List.of(HohenheimParams.CONNECT,
            HohenheimParams.FILES_BACK));
        PanelRequest request = new PanelRequest(Objects.requireNonNull(PanelRegistry.getBySlug(panelSlug),
            "the page's panel"), access.conduit(), access, null);
        RouteTarget page = CmsRoutes.subpage(panelSlug, HohenheimSlugs.INSTANCES, instanceId, RecordOverview.SLUG);
        Function<Identifier, @Nullable InvokeActionState> offered = action -> CmsSupport.rowOffers(request,
            HohenheimSlugs.INSTANCES, List.of(place), page.toUrl(), action).apply(place);
        // What is pressed in the dialog comes back to it, where the line it made then stands.
        String dialog = page.with(HohenheimParams.FILES_BACK, InstanceActions.filesBackWord(true)).toUrl();
        Function<Identifier, @Nullable InvokeActionState> inside = action -> CmsSupport.rowOffers(request,
            HohenheimSlugs.INSTANCES, List.of(place), dialog, action).apply(place);
        String asked = Objects.requireNonNullElse(access.conduit().getParameter(HohenheimParams.FILES_BACK), "");
        InvokeActionState files = inside.apply(InstanceOperations.MAKE_FILES_LINE.id());
        return ComputerBackups.view(place, offered.apply(InstanceOperations.MAKE_COMPUTER_LINE.id()),
            () -> ComputerConnectPart.at(access, panelSlug, place), offered.apply(InstanceOperations.CONNECT_COMPUTER.id()),
            page.with(HohenheimParams.CONNECT, "1").toUrl(),
            offered.apply(InstanceOperations.DISCONNECT_COMPUTER.id()),
            access.conduit().getParameter(HohenheimParams.CONNECT) != null,
            words -> words.resolve(access.conduit().getLocales(), access.conduit().getMessageResolver()),
            new ComputerBackups.Presses(offered.apply(InstanceOperations.PUT_PLACE_BACK.id()),
                offered.apply(InstanceOperations.MAKE_PLACE_ROOM.id()),
                offered.apply(InstanceOperations.LEAVE_REMOVAL.id()),
                files == null ? null : new ComputerRestoreView(asked, InstanceActions.isForAnother(asked),
                    files.inHeading(), inWords(inside.apply(InstanceOperations.MAKE_COMPUTER_LINE.id())),
                    ComputerBackups.keyOf(instanceId) == null ? null
                        : inWords(inside.apply(InstanceOperations.DISCONNECT_COMPUTER.id()))),
                HohenheimAccess.canManageInstance(access, instanceId)
                    ? CmsRoutes.detail(panelSlug, HohenheimSlugs.INSTANCES, instanceId).toUrl() : null));
    }

    /**
     * The Details card: the app's facts every app page leads with ({@link AppOverview#identity}, through the one
     * facts source), then what only its record here says: its install, how old the stored status is, its budget,
     * databases, image lines and backups.
     *
     * AIDEV-NOTE: the Status is the verdict (AppHealth), never the stored status token: a shop once read "Cannot
     * start yet" in the band beside a red "Error" here, an older failed start the host's refusal had since overtaken.
     *
     * AIDEV-NOTE: the host is operator inventory, and BOTH halves leak it -- the name is the machine's identity and
     * the link carries its numeric server id, which is the id every host-scoped admin route is keyed on. A tenant is
     * told WHAT their workload is doing, never WHERE it runs; the censoring is the fact simply NOT BEING ADDED (the
     * delegated panel's facts hold no host).
     *
     * @param runtime the row whose status speaks for its runtime: an application's serving release, else itself
     */
    private static @NonNull List<WidgetFact> facts(@NonNull Row instance, @NonNull Row runtime, int serverId,
                                                   @NonNull String panelSlug, boolean delegated,
                                                   @NonNull AccessContext viewer) {
        LocaleChain locales = viewer.conduit().getLocales();
        MessageResolver resolver = viewer.conduit().getMessageResolver();
        List<WidgetFact> facts = new ArrayList<>(AppOverview.identity(
            AppDirectory.cellsOf(AppDirectory.Source.WORKLOAD, instance, viewer), delegated ? null
                : CmsRoutes.subpage(panelSlug, HohenheimSlugs.HOSTS, serverId, RecordOverview.SLUG).toUrl(), null,
            viewer));
        // The install line only while there IS an install lifecycle (InstanceModel.isNotableInstallState); "no
        // install step" on every record is the clutter this card exists to avoid.
        Object installState = instance.get(InstanceModel.INSTALL_STATE);
        if (InstanceModel.isNotableInstallState(installState)) {
            facts.add(WidgetFact.badge(AppOverview.text("install", locales, resolver),
                WidgetBadge.of(InstanceModel.INSTALL_STATE, installState, locales, resolver)));
        }
        // The verdict above reads the STORED status, and a stored column is a claim about
        // the past. This says how old that claim is, from the only write that means "a
        // runtime actually answered" (InstanceStatusReconciler). It is a stored fact too,
        // deliberately: reading it costs nothing, while dialling the daemon per render is
        // the thing the disk gauge already refuses to do.
        facts.add(statusConfirmation(runtime, locales, resolver));
        if (!delegated) {
            WidgetFact quota = quotaFact(instance, panelSlug, locales, resolver);
            if (quota != null) {
                facts.add(quota);
            }
        }
        facts.addAll(databaseFacts(instance.get(InstanceModel.ID), panelSlug, delegated, locales, resolver));
        facts.addAll(imageAppFacts(instance, panelSlug, delegated, locales, resolver));
        // Whether a machine that asks for Secure Boot runs with it, as its server's helper establishes it now.
        MachineFirmware.SecureBoot secureBoot = MachineFirmware.of(instance);
        if (secureBoot != null) {
            facts.add(WidgetFact.of(HohenheimMicrocopy.HOHENHEIM_FIELD.of("secure_boot").resolve(locales, resolver),
                secureBoot.words().resolve(locales, resolver)));
        }
        facts.add(backupFact(instance, () -> Models.get(InstanceBackupModel.class)
            .newestOf(instance.get(InstanceModel.ID)), () -> BackupSchedules.failing(instance.get(InstanceModel.ID)),
            locales, resolver));
        return facts;
    }

    /**
     * The owner budget the record is charged to (InstanceQuota.COUNT's own answer, a stampless row the operator's), as
     * "2 of 5 workloads, 4096 of 8192 MB memory", linked to that owner's quota when one is set and to the quotas
     * otherwise: every live workload, a game server included, counts there.
     *
     * @return null for a record the count charges nothing
     */
    private static @Nullable WidgetFact quotaFact(@NonNull Row instance, @NonNull String panelSlug,
                                                  @NonNull LocaleChain locales, @NonNull MessageResolver resolver) {
        Charge charge = InstanceQuota.COUNT.held(instance);
        if (charge == null) {
            return null;
        }
        String owner = OwnerBudget.INSTANCES.packOf(charge.bucket());
        String words = Texts.factRun(
            usage(OwnerBudget.INSTANCES, owner, "quota_workloads").resolve(locales, resolver),
            usage(OwnerBudget.OWNER_MEMORY, owner, "quota_memory").resolve(locales, resolver));
        Row override = OwnerBudget.INSTANCES.overrideIn(charge.bucket());
        String url = override != null
            ? CmsRoutes.open(panelSlug, HohenheimSlugs.INSTANCE_QUOTAS, override.get(InstanceQuotaModel.ID)).toUrl()
            : CmsRoutes.list(panelSlug, HohenheimSlugs.INSTANCE_QUOTAS).toUrl();
        return WidgetFact.link(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("owner_quota").resolve(locales, resolver),
            words, url);
    }

    /** @return one budget's spend for the owner, "2 of 5 workloads", or "2 workloads, no cap" where none is set */
    private static @NonNull Microcopy usage(@NonNull OwnerBudget budget, @NonNull String owner, @NonNull String key) {
        Integer limit = budget.limitFor(owner);
        Microcopy words = HohenheimMicrocopy.INSTANCE_OVERVIEW.of(limit != null ? key : key + "_open")
            .withArg("used", budget.worded(budget.usedBy(owner)));
        return limit != null ? words.withArg("limit", budget.worded(limit)) : words;
    }

    /**
     * One Database line per managed database the workload uses ("shop (MySQL)"), with the
     * database's own state when it does not serve ({@link DatabaseVerdict}), linked to its page for the operator.
     */
    private static @NonNull List<WidgetFact> databaseFacts(int instanceId, @NonNull String panelSlug,
                                                           boolean delegated, @NonNull LocaleChain locales,
                                                           @Nullable MessageResolver resolver) {
        List<WidgetFact> facts = new ArrayList<>();
        String label = HohenheimMicrocopy.INSTANCE_OVERVIEW.of("database").resolve(locales, resolver);
        List<Row> databases = new ArrayList<>();
        for (Row link : Models.get(InstanceDatabaseModel.class).find()
                .where(InstanceDatabaseModel.INSTANCE_ID.eq(instanceId)).all()) {
            Row database = Models.get(DatabaseModel.class).findById(link.get(InstanceDatabaseModel.DATABASE_ID));
            if (database != null) {
                databases.add(database);
            }
        }
        // Each named as it is shown, a project's by the name it gave: their projects read once for them all.
        List<@Nullable String> names = TenantDatabases.shownNames(databases);
        for (int i = 0; i < databases.size(); i++) {
            Row database = databases.get(i);
            Integer databaseId = database.get(DatabaseModel.ID);
            DatabaseVerdict verdict = DatabaseVerdict.ofDatabase(database);
            String words = databaseLine(names.get(i), database, verdict.state().serves() ? null
                : verdict.state().label(), locales, resolver);
            facts.add(delegated ? WidgetFact.of(label, words)
                : WidgetFact.link(label, words, CmsRoutes.open(panelSlug, HohenheimSlugs.DATABASES, databaseId)
                .toUrl()));
        }
        return facts;
    }

    /**
     * The lines of an image taken from an app: on an app, one "Background container" line per container taking its
     * image from it, in name order; on such a container, one "Image from app" line. A quiet one is its name alone;
     * words are added only when it is not running or still on an older version, and a refused one reads its reason,
     * which names the app itself. Linked for the operator, plain text for a delegate, who reads a line only while
     * both records have their owner.
     *
     * AIDEV-NOTE: an app's lines cost one read of its containers and one of its serving release, however many there
     * are (AppImageFollowers.olderVersionAmong); a delegate's owner check is one grant read per line.
     */
    private static @NonNull List<WidgetFact> imageAppFacts(@NonNull Row instance, @NonNull String panelSlug,
                                                           boolean delegated, @NonNull LocaleChain locales,
                                                           @Nullable MessageResolver resolver) {
        List<WidgetFact> facts = new ArrayList<>();
        int instanceId = instance.get(InstanceModel.ID);
        if (ApplicationKind.ID.toString().equals(instance.get(InstanceModel.KIND))) {
            List<Row> followers = AppImageFollowers.followersAmong(List.of(instanceId))
                .getOrDefault(instanceId, List.of());
            Set<Integer> older = AppImageFollowers.olderVersionAmong(instanceId, followers);
            String label = HohenheimMicrocopy.INSTANCE_OVERVIEW.of("background_container").resolve(locales, resolver);
            for (Row follower : followers) {
                int followerId = follower.get(InstanceModel.ID);
                if (delegated && !HohenheimAccess.sameOwner(InstanceModel.MODEL_ID, followerId, instanceId)) {
                    continue;
                }
                InstanceStatus status = InstanceStatus.forToken(follower.get(InstanceModel.STATUS));
                Microcopy value = status != null && status != InstanceStatus.RUNNING
                    ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("background_value_state")
                        .withArg("state", status.label().withFilter("case", "sentence"))
                    : older.contains(followerId) ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("background_value_behind")
                    : HohenheimMicrocopy.INSTANCE_OVERVIEW.of("background_value");
                facts.add(relatedFact(label, value.withArg("name", follower.get(InstanceModel.NAME)), followerId,
                    panelSlug, delegated, locales, resolver));
            }
        }
        AppImageFollowers.Reading reading = AppImageFollowers.readingOf(instance);
        if (reading == null || (delegated && (reading.app() == null || !HohenheimAccess.sameOwner(
                InstanceModel.MODEL_ID, instanceId, reading.app().get(InstanceModel.ID))))) {
            return facts;
        }
        String label = HohenheimMicrocopy.INSTANCE_OVERVIEW.of("image_from_app").resolve(locales, resolver);
        Microcopy value = reading.refusal() != null ? reading.refusal()
            : (reading.olderVersion() ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("image_from_app_behind")
                : HohenheimMicrocopy.INSTANCE_OVERVIEW.of("image_from_app_value"))
                .withArg("name", reading.app().get(InstanceModel.NAME));
        facts.add(reading.app() == null ? WidgetFact.of(label, value.resolve(locales, resolver))
            : relatedFact(label, value, reading.app().get(InstanceModel.ID), panelSlug, delegated, locales, resolver));
        return facts;
    }

    /** One Details line naming a related instance: linked to its overview for the operator, plain for a delegate. */
    private static @NonNull WidgetFact relatedFact(@NonNull String label, @NonNull Microcopy value, int relatedId,
                                                   @NonNull String panelSlug, boolean delegated,
                                                   @NonNull LocaleChain locales, @Nullable MessageResolver resolver) {
        String words = value.resolve(locales, resolver);
        return delegated ? WidgetFact.of(label, words)
            : WidgetFact.link(label, words,
                CmsRoutes.subpage(panelSlug, HohenheimSlugs.INSTANCES, relatedId, RecordOverview.SLUG).toUrl());
    }

    /**
     * The Details lines a linked server's workload adds to the facts every app page leads with, as its own server's
     * overview draws them, from what this server keeps of that server: one Database line per database it uses (by the
     * name that server shows it under, with the state that server told while it does not serve) and its Backups line
     * from its newest kept backup. Linked nowhere here: those records' pages are that server's.
     */
    static @NonNull List<WidgetFact> heldDetailFacts(@NonNull KeptRow app, @NonNull LocaleChain locales,
                                                     @Nullable MessageResolver resolver) {
        List<WidgetFact> facts = new ArrayList<>();
        String label = HohenheimMicrocopy.INSTANCE_OVERVIEW.of("database").resolve(locales, resolver);
        String sibling = app.peer() + "-" + app.key();
        Map<String, KeptRow> databases = ClusterLists.byKey(Models.get(DatabaseModel.class), DatabaseStates.KIND);
        for (KeptRow link : ClusterLists.grouped(Models.get(InstanceDatabaseModel.class),
                InstanceDatabaseModel.MODEL_ID, InstanceDatabaseModel.INSTANCE_ID.getName())
                .getOrDefault(sibling, List.of())) {
            KeptRow database = databases.get(app.peer() + "-" + link.get(InstanceDatabaseModel.DATABASE_ID));
            if (database == null) {
                continue;
            }
            // Its state as that server told it, said only while that server's verdict is not that it works.
            StateLineCell told = ClusterLists.toldState(database);
            RecordHealth health = ClusterLists.toldHealth(database);
            facts.add(WidgetFact.of(label, databaseLine(DatabaseStates.shownName(database), database,
                health == null || health.tone() == HealthTone.OK || told == null ? null : told.label(), locales,
                resolver)));
        }
        // Its newest backup by the owner's own rule (InstanceBackupModel.newestOf): the highest id.
        Row newest = null;
        for (KeptRow backup : ClusterLists.grouped(Models.get(InstanceBackupModel.class),
                InstanceBackupModel.MODEL_ID, InstanceBackupModel.INSTANCE_ID.getName())
                .getOrDefault(sibling, List.of())) {
            Integer id = backup.get(InstanceBackupModel.ID);
            Integer before = newest == null ? null : newest.get(InstanceBackupModel.ID);
            if (id != null && (before == null || id > before)) {
                newest = backup;
            }
        }
        Row found = newest;
        // Its schedules are the owner's alone (InstanceBackupsPage), so whether one fails is not told here.
        facts.add(backupFact(app, () -> found, () -> false, locales, resolver));
        return facts;
    }

    /**
     * One Database line's words ("shop (MySQL)"), with the database's state when it does not serve.
     *
     * @param name  the database as it is shown
     * @param state its state's words, null while it serves
     */
    private static @NonNull String databaseLine(@Nullable String name, @NonNull Row database,
                                                @Nullable Microcopy state, @NonNull LocaleChain locales,
                                                @Nullable MessageResolver resolver) {
        return (state == null ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("database_value")
                : HohenheimMicrocopy.INSTANCE_OVERVIEW.of("database_value_state")
                    .withArg("state", state.withFilter("case", "sentence")))
            .withArg("name", name)
            .withArg("engine", WidgetBadge.of(DatabaseModel.ENGINE, database.get(DatabaseModel.ENGINE), locales,
                resolver).label())
            .resolve(locales, resolver);
    }

    /**
     * The Backups line ("last one 03:00, 212 MB"): its newest backup, failed or made, that its scheduled ones fail, or
     * that none is made because it has no backup target, neither its own nor the installation's default.
     *
     * AIDEV-NOTE: a refused backup leaves no backup row and its schedule alerts once, when it starts failing, so the
     * newest row read as a backup in order while every night's was refused (Herinnerd, 2026-12-24). The line says it
     * for as long as they fail, with the last one there is.
     *
     * @param newestOf       the record's newest backup, null for none; asked only for a record with a target
     * @param scheduledFails whether a schedule that backs it up fails; asked only for a record with a target
     */
    private static @NonNull WidgetFact backupFact(@NonNull Row instance, @NonNull Supplier<@Nullable Row> newestOf,
                                                  @NonNull BooleanSupplier scheduledFails,
                                                  @NonNull LocaleChain locales,
                                                  @Nullable MessageResolver resolver) {
        String label = HohenheimMicrocopy.INSTANCE_OVERVIEW.of("backups").resolve(locales, resolver);
        if (!InstanceBackups.hasTarget(instance)) {
            return WidgetFact.of(label, HohenheimMicrocopy.INSTANCE_OVERVIEW.of("backups_no_target")
                .resolve(locales, resolver));
        }
        Row newest = newestOf.get();
        if (scheduledFails.getAsBoolean()) {
            Integer id = instance.get(InstanceModel.ID);
            Row complete = Models.get(InstanceBackupModel.class).newestCompleteOfEach(List.of(id)).get(id);
            Instant last = complete == null ? null : complete.get(InstanceBackupModel.CREATED_AT);
            Microcopy fails = HohenheimMicrocopy.INSTANCE_OVERVIEW.of(last == null ? "backups_scheduled_fail_none"
                : "backups_scheduled_fail");
            return WidgetFact.of(label, (last == null ? fails : fails.withArg("ago",
                Wording.relative(Reader.of(locales, resolver), last, resolver))).resolve(locales, resolver));
        }
        Instant at = newest == null ? null : newest.get(InstanceBackupModel.CREATED_AT);
        if (newest == null || at == null) {
            return WidgetFact.of(label, HohenheimMicrocopy.INSTANCE_OVERVIEW.of("backups_none_yet")
                .resolve(locales, resolver));
        }
        boolean made = InstanceBackupModel.STATUS_COMPLETE.equals(newest.get(InstanceBackupModel.STATUS));
        Long size = newest.get(InstanceBackupModel.SIZE_BYTES);
        Microcopy words = InstanceBackupModel.STATUS_UNCHECKED.equals(newest.get(InstanceBackupModel.STATUS))
            ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("backups_last_unchecked")
            : !made ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("backups_last_failed")
            : size == null ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("backups_last_unsized")
            : HohenheimMicrocopy.INSTANCE_OVERVIEW.of("backups_last").withArg("size", size);
        return WidgetFact.of(label, words.withArg("ago", Wording.relative(Reader.of(locales, resolver), at, resolver))
            .resolve(locales, resolver));
    }

    // -- live usage ------------------------------------------------------------------

    /**
     * The memory and CPU gauges: live for a running workload whose driver reads live stats (the
     * {@link HohenheimWidgets#INSTANCE_LIVE_USAGE} element holds the hub's feed while the overview is open, seeded with
     * the hub's newest two readings), otherwise both not measured for the one reason that applies.
     *
     * AIDEV-NOTE: the render itself never opens a stream (InstanceStats.lastMemoryMb's rule); the element's channel
     * link does, as a viewer of the ONE hub session per instance the Metrics tab also joins. Memory is measured
     * against the runtime's cap, else what the host booked for it.
     *
     * @return the gauge widgets, memory first
     */
    static @NonNull List<WidgetInstance> liveGauges(@NonNull Row instance, @NonNull LocaleChain locales,
                                                   @Nullable MessageResolver resolver) {
        return liveGauges(instance, locales, resolver, false);
    }

    /** @param compact whether each gauge draws as one line over its bar ({@link AppOverview#gauge}) */
    private static @NonNull List<WidgetInstance> liveGauges(@NonNull Row instance, @NonNull LocaleChain locales,
                                                           @Nullable MessageResolver resolver, boolean compact) {
        int instanceId = instance.get(InstanceModel.ID);
        return liveGauges(instance, String.valueOf(instanceId), InstanceStats.history(instanceId), true, compact,
            locales, resolver);
    }

    /**
     * The memory and CPU gauges of a linked server's app on its page here: the same element, whose link opens the
     * same channel by the app's key among every server's, relayed from that server (core RelayedChannels), so its
     * readings are that server's hub's; nothing of this server's hub seeds it.
     *
     * AIDEV-NOTE: whether its driver reads live stats depends on its host there, which this server does not hold (the
     * kept host id names another record here), so it is not judged here: that server's handler refuses a link of an
     * app without the lane, and the gauges keep waiting. Whether it runs is its kept runtime row's state.
     *
     * @param runtime the kept row that runs: an application's serving release, else the app itself
     * @return the gauge widgets, memory first
     */
    private static @NonNull List<WidgetInstance> heldGauges(@NonNull KeptRow app, @NonNull Row runtime,
                                                           @NonNull LocaleChain locales,
                                                           @Nullable MessageResolver resolver) {
        return liveGauges(runtime, app.listKey(), List.of(), false, false, locales, resolver);
    }

    /**
     * The Resources card's gauges of a linked server's app, as its own server's overview draws them: its live memory
     * and CPU ({@link #heldGauges}), the disk its kept record holds as that server measured it, and each kept volume
     * with a size limit against it.
     *
     * @param volumes the volumes that server keeps of the app
     */
    static @NonNull List<WidgetInstance> heldResourceGauges(@NonNull KeptRow app, @NonNull List<? extends Row> volumes,
                                                           @NonNull LocaleChain locales,
                                                           @Nullable MessageResolver resolver) {
        Row runtime = AppRuntimes.of(app);
        List<WidgetInstance> gauges = new ArrayList<>(heldGauges(app, runtime, locales, resolver));
        gauges.add(AppOverview.gauge(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("disk"), diskUsage(runtime, locales,
            resolver)));
        gauges.addAll(volumeGauges(volumes));
        return gauges;
    }

    /** Each declared volume with a size limit, measured against it ("uploads: 3 GB of 10 GB"). */
    private static @NonNull List<WidgetInstance> volumeGauges(@NonNull List<? extends Row> volumes) {
        List<WidgetInstance> gauges = new ArrayList<>();
        for (Row volume : volumes) {
            UsageData usage = VolumeParts.usageData(volume);
            if (usage != null) {
                gauges.add(AppOverview.gauge(HohenheimMicrocopy.INSTANCE_VOLUME.of("volume_gauge")
                    .withArg("name", String.valueOf((Object) volume.get(InstanceVolumeModel.NAME))), usage));
            }
        }
        return gauges;
    }

    /**
     * @param subject    the key the element's link names the record by
     * @param held       the readings the gauges are seeded with, oldest first
     * @param judgesLane whether this server judges the record's live stats lane (its host is this server's)
     * @param compact    whether each gauge draws as one line over its bar ({@link AppOverview#gauge})
     */
    private static @NonNull List<WidgetInstance> liveGauges(@NonNull Row instance, @NonNull String subject,
                                                            @NonNull List<InstanceStats.Sample> held,
                                                            boolean judgesLane, boolean compact,
                                                            @NonNull LocaleChain locales,
                                                            @Nullable MessageResolver resolver) {
        Microcopy memoryLabel = HohenheimMicrocopy.INSTANCE_OVERVIEW.of("memory");
        Microcopy cpuLabel = HohenheimMicrocopy.INSTANCE_OVERVIEW.of("cpu");
        Microcopy unmeasured = judgesLane && !InstanceKinds.offers(instance, WorkloadLane.LIVE_STATS)
            ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("live_no_lane")
            : !InstanceModel.STATUS_RUNNING.equals(instance.get(InstanceModel.STATUS))
            ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("live_not_running") : null;
        if (unmeasured != null) {
            UsageData none = UsageData.unmeasured(unmeasured.resolve(locales, resolver));
            return List.of(AppOverview.gauge(memoryLabel, none, compact), AppOverview.gauge(cpuLabel, none, compact));
        }
        long booked = ByteUnit.MEGABYTE.bytes(InstanceCapacity.bookedMbOf(instance));
        InstanceLiveUsageView view = new InstanceLiveUsageView(subject,
            held.isEmpty() ? null : held.get(held.size() - 1).toMap(),
            held.size() < 2 ? null : held.get(held.size() - 2).toMap(),
            booked > 0 ? booked : null,
            AppOverview.gauge(memoryLabel, null, compact), AppOverview.gauge(cpuLabel, null, compact));
        return List.of(new WidgetInstance(HohenheimWidgets.INSTANCE_LIVE_USAGE.id(), Map.of()).withData(view));
    }

    /**
     * The workload's memory, CPU and disk gauges as its overview's Resources card draws them: live memory and CPU
     * ({@link #liveGauges}), then the stored disk observation.
     *
     * @param runtime the row that runs: an application's serving release, else the record itself
     */
    static @NonNull List<WidgetInstance> resourceGauges(@NonNull Row runtime, @NonNull LocaleChain locales,
                                                        @Nullable MessageResolver resolver) {
        List<WidgetInstance> gauges = new ArrayList<>(liveGauges(runtime, locales, resolver));
        gauges.add(AppOverview.gauge(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("disk"),
            diskUsage(runtime, locales, resolver)));
        return gauges;
    }

    /**
     * The gauges a game server's Play strip draws, each one line over its bar: live memory and CPU while it runs (a
     * quiet "Measuring" until the first reading), and its disk where a limit applies and it was measured. A gauge with
     * nothing to say (memory and CPU of an app that does not run, a disk without a limit) is left out.
     *
     * @param runtime the row that runs: an application's serving release, else the record itself
     */
    static @NonNull List<WidgetInstance> playGauges(@NonNull Row runtime, @NonNull LocaleChain locales,
                                                    @Nullable MessageResolver resolver) {
        List<WidgetInstance> gauges = new ArrayList<>();
        if (InstanceModel.STATUS_RUNNING.equals(runtime.get(InstanceModel.STATUS))
                && InstanceKinds.offers(runtime, WorkloadLane.LIVE_STATS)) {
            gauges.addAll(liveGauges(runtime, locales, resolver, true));
        }
        InstanceDiskView disk = diskOf(runtime);
        if (disk.measured() && disk.enforced()) {
            gauges.add(AppOverview.gauge(HohenheimMicrocopy.INSTANCE_PLAY.of("play_disk"),
                UsageData.bytes(disk.usedBytes(), disk.limitBytes(), disk.observedAtIso()), true));
        }
        return gauges;
    }

    // -- status ----------------------------------------------------------------------

    /**
     * When a runtime last CONFIRMED the badge above, or the honest admission that none
     * ever has.
     *
     * AIDEV-NOTE: null is NOT rendered as "just now" and not hidden either -- a record
     * deployed before this column existed, one on a host that has been unreachable since
     * boot, and one nothing has swept yet are all the same answer: nobody has checked.
     * Hiding the fact would leave the badge looking freshly verified, which is exactly
     * the lie the reconciler exists to stop telling.
     */
    private static @NonNull WidgetFact statusConfirmation(@NonNull Row instance,
                                                          @NonNull LocaleChain locales,
                                                          @Nullable MessageResolver resolver) {
        String label = HohenheimMicrocopy.INSTANCE_OVERVIEW.of("status_confirmed").resolve(locales, resolver);
        Instant observedAt = instance.get(InstanceModel.STATUS_OBSERVED_AT);
        if (observedAt == null) {
            return WidgetFact.of(label,
                HohenheimMicrocopy.INSTANCE_OVERVIEW.of("status_never_confirmed").resolve(locales, resolver));
        }
        return WidgetFact.instant(label, observedAt.toString());
    }

    // -- disk ------------------------------------------------------------------------

    /**
     * The STORED observation {@code ObserveInstanceDisk} stamps, as the usage widget's
     * own NOT-MEASURED-is-an-answer shape.
     *
     * A null observation is SILENCE, exactly as {@code AttentionCollector} reads it:
     * Docker enforces no root quota and stamps nothing, so the whole tier is unmeasured
     * by contract and a percentage computed from zeros would be a fabricated reading.
     *
     * AIDEV-NOTE: "by contract" is a recorded DECISION, not an omission awaiting a fix --
     * the reasoning lives on {@code ResourceLimits}.
     * Read it before changing this branch.
     */
    private static @NonNull UsageData diskUsage(@NonNull Row instance, @NonNull LocaleChain locales,
                                                @Nullable MessageResolver resolver) {
        InstanceDiskView disk = diskOf(instance);
        if (!disk.measured() || !disk.enforced()) {
            return UsageData.unmeasured(
                HohenheimMicrocopy.INSTANCE_OVERVIEW.of("not_measured_body").resolve(locales, resolver));
        }
        return UsageData.bytes(disk.usedBytes(), disk.limitBytes(), disk.observedAtIso());
    }

    /** The stored disk observation as a view, for the attention collector and this page. */
    static @NonNull InstanceDiskView diskViewOf(@NonNull Row instance) {
        return diskOf(instance);
    }

    /** @param instance this server's record, or a linked server's as kept here: its own stored observation either way */
    private static @NonNull InstanceDiskView diskOf(@NonNull Row instance) {
        Long used = instance.get(InstanceModel.DISK_USED_BYTES);
        Long limit = instance.get(InstanceModel.DISK_LIMIT_BYTES);
        Instant observedAt = instance.get(InstanceModel.DISK_OBSERVED_AT);
        boolean measured = observedAt != null && used != null;
        return new InstanceDiskView(
            measured,
            measured && limit != null && limit > 0,
            used != null ? used : 0L,
            limit != null ? limit : 0L,
            observedAt != null ? observedAt.toString() : null,
            InstanceKinds.hostRuntimeOf(instance));
    }

    // -- endpoints -------------------------------------------------------------------

    /**
     * Every port claim this instance holds, joined to its host's declared address.
     *
     * @param delegated whether the reader is a tenant, who reads why a port has no address without the host's
     *                  internals
     */
    static @NonNull List<InstanceEndpointView> endpointsOf(int instanceId, boolean delegated) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        return instance == null ? endpointsOf(InstanceModel.MODEL_ID, instanceId, List.of(), false, delegated)
            : endpointsOfAll(List.of(instance), delegated).getOrDefault(instanceId, List.of());
    }

    /**
     * {@link #endpointsOf(int, boolean)} of a page of instances: their claims and their hosts read once for the page.
     *
     * @return per instance id its endpoints; an instance holding no claim is left out
     */
    static @NonNull Map<Integer, List<InstanceEndpointView>> endpointsOfAll(@NonNull List<Row> instances,
                                                                         boolean delegated) {
        List<Integer> ids = new ArrayList<>();
        for (Row instance : instances) {
            ids.add(instance.get(InstanceModel.ID));
        }
        Map<Integer, List<Row>> claims = PortLedger.claimsOfAll(InstanceModel.MODEL_ID, ids);
        List<Row> every = new ArrayList<>();
        claims.values().forEach(every::addAll);
        Map<Integer, Row> hosts = hostsOf(every);
        Map<Integer, List<InstanceEndpointView>> endpoints = new LinkedHashMap<>();
        for (Row instance : instances) {
            Integer id = instance.get(InstanceModel.ID);
            List<Row> held = claims.get(id);
            if (held == null) {
                continue;
            }
            InstanceStatus status = InstanceStatus.forToken(instance.get(InstanceModel.STATUS));
            endpoints.put(id, endpointsOf(held, hosts, namedPorts(InstanceModel.settingsOf(instance)),
                status != null && status.servable(), delegated));
        }
        return endpoints;
    }

    /**
     * Where players connect, as the Connect to card leads with it: the game address, else the game port at its host's
     * address ("203.0.113.25:30000").
     *
     * @return null when it has neither, as while its game port holds no address
     */
    static @Nullable String playersAddress(@NonNull Row instance, boolean delegated) {
        String gameAddress = instance.get(InstanceModel.GAME_ADDRESS);
        if (gameAddress != null && !gameAddress.isBlank()) {
            return gameAddress;
        }
        List<InstanceEndpointView> endpoints = endpointsOf(instance.get(InstanceModel.ID), delegated);
        for (PublishedPort published : namedPorts(InstanceModel.settingsOf(instance))) {
            if (published.purpose() != PortPurpose.GAME || published.hostPort() == null) {
                continue;
            }
            for (InstanceEndpointView endpoint : endpoints) {
                if (endpoint.port() == published.hostPort() && !endpoint.address().isEmpty()) {
                    return endpoint.address() + ":" + endpoint.port();
                }
            }
        }
        return null;
    }

    /** The card listing where clients connect: each port an owner holds, its protocol, purpose and state. */
    static @NonNull WidgetInstance portsCard(@NonNull Microcopy title, @NonNull Microcopy lead,
                                             @NonNull List<InstanceEndpointView> ports) {
        return portsCard(title, lead, ports, null);
    }

    /** {@link #portsCard(Microcopy, Microcopy, List)} led by the service's live figure, when it declares one. */
    static @NonNull WidgetInstance portsCard(@NonNull Microcopy title, @NonNull Microcopy lead,
                                             @NonNull List<InstanceEndpointView> ports,
                                             @Nullable WidgetInstance figure) {
        List<WidgetInstance> body = new ArrayList<>();
        if (figure != null) {
            body.add(figure);
        }
        body.add(new WidgetInstance(HohenheimWidgets.INSTANCE_ENDPOINTS.id(), Map.of())
            .withData(InstanceEndpointTable.of(ports)));
        return new WidgetInstance(CardWidget.ID, Map.of("title", title, "lead", lead), new WidgetTree(body));
    }

    /**
     * The service's live figure ("8 of 20 players online"): its element holds the live figure link while the overview
     * is open, seeded from the row and the hub's memory ({@link InstanceFigures#viewOf}); the render never asks.
     *
     * @return null for an instance that declares no status probe
     */
    private static @Nullable WidgetInstance liveFigure(@NonNull Row instance) {
        LiveFigureView view = InstanceFigures.viewOf(instance);
        return view == null ? null
            : new WidgetInstance(HohenheimWidgets.INSTANCE_LIVE_FIGURE.id(), Map.of()).withData(view);
    }

    /** @return the endpoints players may connect to: every one but those only its host reaches */
    static @NonNull List<InstanceEndpointView> forPlayers(@NonNull List<InstanceEndpointView> endpoints) {
        return endpoints.stream().filter(endpoint -> !endpoint.loopback()).toList();
    }

    /**
     * Every port one owner holds in the ledger, as the Connect to card lists it: a workload's published ports, a
     * stream's public port.
     *
     * @param live whether what holds them serves right now, which tells In use from Reserved
     */
    static @NonNull List<InstanceEndpointView> endpointsOf(@NonNull Identifier ownerModel, int ownerId,
                                                           @NonNull List<PublishedPort> named, boolean live,
                                                           boolean delegated) {
        List<Row> claims = PortLedger.claimsOf(ownerModel, ownerId);
        return endpointsOf(claims, hostsOf(claims), named, live, delegated);
    }

    /** The endpoints of one owner's claims, their hosts read already. */
    private static @NonNull List<InstanceEndpointView> endpointsOf(@NonNull List<Row> claims,
                                                                   @NonNull Map<Integer, Row> hosts,
                                                                   @NonNull List<PublishedPort> named,
                                                                   boolean workloadLive, boolean delegated) {
        List<InstanceEndpointView> endpoints = new ArrayList<>();
        for (Row claim : claims) {
            Integer port = claim.get(PortAllocationModel.PORT);
            if (port == null) {
                continue;
            }
            PortState state = PortState.of(claim, workloadLive);
            String address = addressOf(hosts.get(claim.get(PortAllocationModel.HOST_ID)));
            String protocol = Objects.toString(claim.get(PortAllocationModel.PROTOCOL), "");
            // A loopback port is reached by its host alone: no public address would change that, so none is asked.
            boolean loopback = PublishedPort.LOOPBACK.equals(claim.get(PortAllocationModel.HOST_IP));
            boolean asksAddress = address.isBlank() && !loopback;
            endpoints.add(new InstanceEndpointView(
                loopback ? "" : address,
                port,
                protocol,
                state.key(),
                state.words(),
                PortLedger.isPreallocated(claim),
                loopback ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("loopback_only").withArg("port", port)
                    : !asksAddress ? null
                    : delegated ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("no_public_address_delegated")
                    : HohenheimMicrocopy.INSTANCE_OVERVIEW.of("no_public_address").withArg("port", port)
                        .withArg("host", HostModel.labelOf(claim.get(PortAllocationModel.HOST_ID))),
                purposeOf(named, port, protocol),
                !asksAddress || delegated ? null : CmsRoutes.detail(HohenheimSlugs.ADMIN,
                    HohenheimSlugs.HOSTS, claim.get(PortAllocationModel.HOST_ID)).toUrl(),
                loopback));
        }
        return endpoints;
    }

    /** @return the hosts these claims are on, by id, in one read per key chunk */
    private static @NonNull Map<Integer, Row> hostsOf(@NonNull List<Row> claims) {
        Set<Integer> ids = new LinkedHashSet<>();
        for (Row claim : claims) {
            Integer host = claim.get(PortAllocationModel.HOST_ID);
            if (host != null) {
                ids.add(host);
            }
        }
        Map<Integer, Row> hosts = new HashMap<>();
        for (List<Integer> chunk : BlastCollection.batches(new ArrayList<>(ids), OrmConstants.KEY_CHUNK)) {
            for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(chunk)).all()) {
                hosts.put(server.get(HostModel.ID), server);
            }
        }
        return hosts;
    }

    /** @return what the published port on this host port and protocol is for, or null when none names it */
    private static @Nullable Microcopy purposeOf(@NonNull List<PublishedPort> named, int port,
                                                 @NonNull String protocol) {
        for (PublishedPort published : named) {
            if (Integer.valueOf(port).equals(published.hostPort()) && published.protocol().equals(protocol)) {
                PortPurpose purpose = published.purpose();
                if (purpose != PortPurpose.OTHER) {
                    return purpose.label();
                }
                String name = published.name();
                return name == null || name.isBlank() ? null : Microcopy.literal(name);
            }
        }
        return null;
    }

    /** @return the published ports the settings name, none when their spelling is refused (the deploy says why) */
    private static @NonNull List<PublishedPort> namedPorts(@NonNull Map<String, Object> settings) {
        try {
            return PublishedPort.of(settings);
        } catch (Violations unspelled) {
            return List.of();
        }
    }

    /** What a claim means to an operator, as a stable hook and in words; never the ledger's own status word. */
    private record PortState(@NonNull String key, @NonNull Microcopy words) {

        /**
         * @param workloadLive whether the owning record leaves a workload that holds its ports; every claim outlives a
         *                     stop (the owner's number for life), so only this says whether anything listens on it
         */
        static @NonNull PortState of(@NonNull Row claim, boolean workloadLive) {
            String status = claim.get(PortAllocationModel.STATUS);
            if (PortAllocationModel.STATUS_RELEASING.equals(status)) {
                return new PortState("port_freeing",
                    HohenheimMicrocopy.INSTANCE_OVERVIEW.of("port_freeing"));
            }
            if (!workloadLive) {
                return new PortState("reserved",
                    HohenheimMicrocopy.INSTANCE_OVERVIEW.of("reserved"));
            }
            if (PortAllocationModel.STATUS_HELD.equals(status)) {
                return new PortState("port_in_use",
                    HohenheimMicrocopy.INSTANCE_OVERVIEW.of("port_in_use"));
            }
            return new PortState("port_unknown",
                HohenheimMicrocopy.INSTANCE_OVERVIEW.of("port_unknown"));
        }
    }

    /**
     * The address a claim on this host is reachable at: the host's declared public IPv4, then its IPv6, then BLANK.
     * Never a fabricated {@code localhost} -- on a remote host that would be a reachable-looking lie, and the template
     * says so out loud instead.
     */
    private static @NonNull String addressOf(@Nullable Row server) {
        if (server == null) {
            return "";
        }
        String v4 = server.get(HostModel.PUBLIC_IPV4);
        if (v4 != null && !v4.isBlank()) {
            return v4;
        }
        String v6 = server.get(HostModel.PUBLIC_IPV6);
        return v6 != null && !v6.isBlank() ? v6 : "";
    }

    /**
     * What this delegate may do here, in what the instance vocabulary says each held capability
     * allows, and what stays the operator's. It reads the same capability walk every tab and action is gated by, so
     * it cannot promise a door that refuses.
     *
     * AIDEV-NOTE: sharing is the Access tab's own gate ({@link GrantAdministration#mayAdministerRecordAccess}), never
     * MANAGE: every instance capability is delegable, so a VIEW holder may already hand VIEW on, and a card saying
     * "who has access is up to the operator" sat beside the tab that lets them do it. Removing the app is the
     * destroy gate's answer, the one that makes the /manage entry's Delete live (the destroy operation's
     * availability), so a listed Destroy always has its door.
     */
    private static @NonNull WidgetInstance yourPart(int instanceId, @NonNull AccessContext access,
                                                    @NonNull LocaleChain locales, @Nullable MessageResolver resolver) {
        List<KnownCapability> holds = new ArrayList<>();
        for (KnownCapability capability : KnownCapabilities.forModel(InstanceModel.MODEL_ID)) {
            if (capability.label() != null && !HohenheimCapabilities.VIEW.equals(capability.capability())
                && HohenheimAccess.hasInstanceCapability(access, instanceId, capability.capability())) {
                holds.add(capability);
            }
        }
        // Each held capability in what it allows (its description, else its sentence label), leaving out one a
        // broader held capability implies: a tenant reads "start and stop it, its console, settings and removal",
        // never the umbrella's verbs again as a raw list ("Console, power, configure, destroy").
        List<String> held = new ArrayList<>();
        for (KnownCapability capability : holds) {
            if (holds.stream().anyMatch(other -> capability.impliedBy().contains(other.capability()))) {
                continue;
            }
            Microcopy words = capability.description() != null ? capability.description()
                : Objects.requireNonNull(capability.label()).withFilter("case", "sentence");
            held.add(words.resolve(locales, resolver));
        }
        boolean shares = GrantAdministration.mayAdministerRecordAccess(access, InstanceModel.MODEL_ID, instanceId);
        String can;
        if (held.isEmpty()) {
            can = HohenheimMicrocopy.INSTANCE_OVERVIEW.of(shares ? "you_can_look_share" : "you_can_look")
                .resolve(locales, resolver);
        } else {
            if (shares) {
                held.add(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("you_can_share")
                    .withFilter("case", "sentence").resolve(locales, resolver));
            }
            String sentence = String.join(", ", held);
            can = BlastString.upperFirst(sentence);
        }
        boolean removes = HohenheimAccess.destroyUnavailableReason(access, instanceId) == null;
        List<WidgetFact> facts = new ArrayList<>();
        facts.add(WidgetFact.of(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("you_can").resolve(locales, resolver), can));
        String operators = removes && shares ? null
            : removes ? "operator_decides_access" : shares ? "operator_decides_removal" : "operator_decides_detail";
        if (operators != null) {
            facts.add(WidgetFact.of(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("operator_decides")
                .resolve(locales, resolver),
                HohenheimMicrocopy.INSTANCE_OVERVIEW.of(operators).resolve(locales, resolver)));
        }
        return CardWidget.ofFacts(HohenheimMicrocopy.INSTANCE_OVERVIEW.of("your_part"), facts);
    }

    // -- helpers ---------------------------------------------------------------------
}
