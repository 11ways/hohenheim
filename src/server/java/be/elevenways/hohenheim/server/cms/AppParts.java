package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.LiveFigureState;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceStats;
import be.elevenways.hohenheim.server.instance.KindListFact;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.cms.common.render.CmsTemplateIds;
import be.elevenways.zenit.cms.common.schema.GroupedListSpec;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.AppDirectory.App;
import be.elevenways.hohenheim.server.cms.AppDirectory.Cells;
import be.elevenways.hohenheim.server.cms.AppDirectory.HeldApp;
import be.elevenways.hohenheim.server.cms.AppDirectory.Listed;
import be.elevenways.hohenheim.server.cms.AppDirectory.Source;
import be.elevenways.hohenheim.server.cms.AppDirectory.Wording;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.NavGroup;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.resource.HealthTone;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.HeldRecords.Holder;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.ListLane;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RelatedPage;
import be.elevenways.zenit.cms.common.resource.ResourceHealth;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.StorePages;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.cms.common.schema.TableView;
import be.elevenways.zenit.common.data.RecordPage;
import be.elevenways.zenit.common.orm.RecordRef;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.routing.Door;
import be.elevenways.zenit.common.routing.ParameterDefinition;
import be.elevenways.zenit.auth.server.GroupDoors;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.peer.HeldRights;
import be.elevenways.zenit.server.peer.HeldRows;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The Apps list of both panels: one row per app of the {@link AppDirectory}, each of this server's opening its record
 * page; on the operator's panel an administrator also sees every linked server's apps as they last told them, with a
 * Hohenheim column and filter that exist only while this server manages one.
 *
 * AIDEV-NOTE: a typed store over the directory, fully loaded per request and paged in memory
 * ({@link StorePages#inMemory}): the directory already holds only what the viewer may list, and an installation's apps
 * are counted in hundreds. The health column is the verdict each row's own record page leads with ({@link AppHealth},
 * read by the directory, or told by its server); the state filter is the framework's {@link HealthTone}, derived from
 * its home. Since board FO137 every row is an app (an instance AppDirectory.Members counts): a site of its own is an
 * address, listed on the Sites list the toolbar links, with its actions; a stack on the Stacks list.
 * AIDEV-NOTE: every row opens its app's record page, a linked server's too: on the Instances page, under the key the
 * master keeps it by (its server's key, then its own), where that page draws it from what its server told and offers
 * the operations that run where their subject lives (zenit-cms opensHeld, RecordTab.servesHeld). A silent
 * server's rows recede, draw no state glyph and say when it last answered, and the list's notice over its rows says it
 * does not answer.
 *
 * @author Jelle De Loecker
 * @since  0.2.0
 */
public final class AppParts {

    private static final StringField NAME = StringField.builder("name").label(HohenheimMicrocopy.APP_LIST.of("name"))
        .build();
    private static final StringField ADDRESS_TEXT = StringField.builder("address_text")
        .label(HohenheimMicrocopy.APP_LIST.of("address")).build();
    /** What an app is made from (board FO137), the kind's quiet word beside it ("Docker") as its subtext. */
    private static final StringField MADE_FROM = StringField.builder("made_from")
        .label(HohenheimMicrocopy.APP_LIST.of("made_from")).build();
    private static final StringField MADE_FROM_NOTE = StringField.builder("made_from_note")
        .label(HohenheimMicrocopy.APP_LIST.of("made_from")).build();
    /** The server (the machine) an app runs on. */
    private static final StringField HOST = StringField.builder("host").label(HohenheimMicrocopy.APP_LIST.of("host"))
        .build();
    private static final EnumField STATE = stateField();

    /** The two drawn columns no field carries: the address cell and the main address's HTTPS. */
    private static final String ADDRESS_COLUMN = "address";
    private static final String HTTPS_COLUMN = "https";
    /** What a project's address draws an app under, then who is on, its memory and CPU (board FO135). */
    private static final String BAND_COLUMN = "band";
    private static final String ONLINE_COLUMN = "online";
    private static final String MEMORY_COLUMN = "memory";
    private static final String CPU_COLUMN = "cpu";
    /** The app's line under its name: "Used by this Hohenheim for abuse protection" (board FO138 frame 3). */
    private static final String USED_FOR_COLUMN = "used_for";

    /**
     * The groups a project's address draws its apps in (board FO135 Home): what runs, with who is on and its load, then
     * what is stopped; within one, the directory's own order.
     */
    enum Band {
        RUNNING, STOPPED;

        /** @return the band of an app, by whether what it runs runs */
        static @NonNull Band of(@NonNull Cells cells) {
            return cells.started() != null ? RUNNING : STOPPED;
        }

        @NonNull Microcopy words() {
            return switch (this) {
                case RUNNING -> HohenheimMicrocopy.APP_LIST.of("band_running");
                case STOPPED -> HohenheimMicrocopy.APP_LIST.of("band_stopped");
            };
        }
    }

    /** The face a project's address draws: its apps by band, each with what it holds now, glyph first. */
    private static final GroupedListSpec DOOR_FACE = GroupedListSpec.of(BAND_COLUMN, ResourceHealth.COLUMN,
            NAME.getName()).meta(MADE_FROM.getName(), ADDRESS_TEXT.getName())
        .facts(ONLINE_COLUMN, MEMORY_COLUMN, CPU_COLUMN).glyphLeading().titleOpensRecord();

    /** The directory's own order, which a linked server's apps join. */
    static final Comparator<Listed> BY_NAME = Comparator
        .comparing((Listed app) -> app.cells().name().toLowerCase(Locale.ROOT)).thenComparing(app -> app.cells().key());

    /** The order at a project's address: band by band, by name within one. */
    private static final Comparator<Listed> BY_BAND = Comparator.comparing((Listed app) -> Band.of(app.cells()))
        .thenComparing(BY_NAME);

    private AppParts() {
    }

    /**
     * @param related the slugs of the admin entries an app is made of (sites, instances, stacks, projects) that this
     *                node registers, linked from the list's toolbar
     * @param shown   the slugs of this node's entries whose rows the list draws ({@link AppDirectory#sourceEntrySlugs})
     * @param putOnline the entry that puts something online, null on a node that has none
     * @return the operator's Apps list
     */
    static @NonNull PanelResource<Listed> admin(@NonNull List<String> related, @NonNull List<String> shown,
                                             @Nullable String putOnline) {
        // Its Trash is the Instances list's: every app is an instance there, and a deleted one waits in its Trash.
        List<PanelAction<Listed>> trash = related.contains(HohenheimSlugs.INSTANCES) ? List.of(trashLink())
            : List.of();
        return onward(entry(HohenheimIds.id("app"), HohenheimSlugs.ADMIN, true), related, shown, putOnline, null,
            trash).build();
    }

    /**
     * @param related   the slugs of the /manage entries an app is made of that this node registers, linked from the
     *                  list's toolbar
     * @param shown     the slugs of this node's /manage entries whose rows the list draws
     *                  ({@link AppDirectory#sourceEntrySlugs})
     * @param putOnline the entry that puts something online, null on a node that has none
     * @return the /manage twin: the apps made of the instances the caller may list there; no server column, since
     *         the delegated panel names no server
     */
    static @NonNull PanelResource<Listed> manage(@NonNull List<String> related, @NonNull List<String> shown,
                                              @Nullable String putOnline) {
        // A tenant granted nothing an app is made of sees no empty entry; the list stays scoped. Through a project's
        // address it is the project's one home page (its apps), listed for everyone of the project whatever
        // he holds there, so the address always lands on it (board FO135 Home) and never on My account.
        return ManageTwin.listed(onward(entry(ManageTwin.id("app"), HohenheimSlugs.MANAGE, false), related, shown,
                    putOnline, InstanceTemplateParts::offersTenantCatalog, List.of()),
                access -> Projects.doorProjectId(access) != null || HohenheimAccess.managesAnySite(access)
                    || HohenheimAccess.reachesAny(access, InstanceModel.MODEL_ID, HohenheimCapabilities.VIEW)
                    // Or an app of a linked server, given to the person or to a project of theirs here.
                    || HeldRights.given(HeldRows.installs(access).keySet(), access).values().stream()
                        .anyMatch(there -> there.containsKey(InstanceModel.MODEL_ID)))
            .shownAtDoors()
            .build();
    }

    /**
     * Both twins' sidebar place, toolbar pages, primary verb and the entries whose rows they draw, so a site's or an
     * instance's record trails "Apps / record", never through its own list.
     *
     * @param offered who is offered the primary verb, null for everyone the panel admits
     * @param more    the twin's own header links after the primary verb
     */
    private static PanelResource.@NonNull Builder<Listed> onward(PanelResource.@NonNull Builder<Listed> builder,
                                                              @NonNull List<String> related,
                                                              @NonNull List<String> shown,
                                                              @Nullable String putOnline,
                                                              @Nullable Predicate<AccessContext> offered,
                                                              @NonNull List<PanelAction<Listed>> more) {
        builder.navGroup(NavGroup.DEFAULT).navOrder(20).showsRowsOf(shown.toArray(String[]::new));
        List<RelatedPage> pages = new ArrayList<>();
        for (String slug : related) {
            pages.add(RelatedPage.toPeer(slug));
        }
        builder.relatedPages(pages.toArray(RelatedPage[]::new));
        List<PanelAction<Listed>> actions = new ArrayList<>();
        if (putOnline != null) {
            actions.addAll(putOnlineActions(putOnline, offered));
        }
        actions.addAll(more);
        if (!actions.isEmpty()) {
            builder.actions(actions);
        }
        return builder;
    }

    /**
     * The operator's way to the apps in the Trash: the Instances list's own Trash, offered to whom that list's Trash
     * link is offered (zenit-cms checks the target declares one at boot).
     */
    private static @NonNull PanelAction<Listed> trashLink() {
        return PanelAction.<Listed>link(HohenheimIds.id("app_trash"), ActionPlacement.HEADER)
            .label(HohenheimMicrocopy.APP_LIST.of("app_trash"))
            .icon(Icon.TRASH)
            .toEntry(HohenheimSlugs.INSTANCES)
            .lane(ListLane.TRASH)
            .build();
    }

    /**
     * The feed the app lists hear: every model an app's row and its health read, so a change there reaches the list at
     * once; what the linked servers tell wakes the operator's list through its declaration ({@link ClusterLists}).
     */
    private static final LiveFeed APPS_FEED = LiveFeed.of(AccessContext::actsAsPerson, InstanceModel.MODEL_ID,
        SiteModel.MODEL_ID, SiteDomainModel.MODEL_ID, StackModel.MODEL_ID, StackServiceModel.MODEL_ID,
        HostModel.MODEL_ID, CertificateModel.MODEL_ID, ProtectedPathModel.MODEL_ID,
        BuildOperationModel.MODEL_ID, ReleaseOperationModel.MODEL_ID);

    private static PanelResource.@NonNull Builder<Listed> entry(@NonNull Identifier id, @NonNull String panelSlug,
                                                                boolean withHost) {
        // The list also shows every linked server's apps the reader is shown, as those servers last told them (THE
        // declaration of a list of every server's things): the operator's all of them, a person's what is given them.
        HeldRecords<Listed> held = held(withHost);
        StorePages<Listed> pages = new StorePages<>() {
            @Override
            public @NonNull List<Field<?, ?>> fields() {
                List<Field<?, ?>> fields = new ArrayList<>(List.of(NAME, ADDRESS_TEXT, MADE_FROM, MADE_FROM_NOTE,
                    STATE));
                if (withHost) {
                    fields.add(HOST);
                }
                fields.add(held.field());
                for (InstanceKindHandler kind : InstanceKinds.withListFacts()) {
                    kind.listFacts().stream().map(KindListFact::field).filter(Objects::nonNull).forEach(fields::add);
                }
                return fields;
            }

            @Override
            public @NonNull List<String> searchColumns() {
                return withHost ? List.of(NAME.getName(), ADDRESS_TEXT.getName(), HOST.getName())
                    : List.of(NAME.getName(), ADDRESS_TEXT.getName());
            }

            @Override
            public @NonNull RecordPage<Listed> page(TableView.@NonNull Applied<Listed> applied,
                                                    @NonNull AccessContext access) {
                // This server's own apps: the list's held merge sets the linked servers' beside them.
                List<Listed> apps = own(panelSlug, access);
                Map<Integer, UsageReads.AppNow> kept = keptOf(apps);
                Map<Integer, Map<String, Object>> facts = kindFacts(narrowedTo(access), apps);
                // Each row's values are built once for the page, however many columns, filters and sorts read them.
                Map<Listed, Map<String, Object>> rows = new IdentityHashMap<>();
                return this.inMemory(applied, apps,
                    (app, column) -> rows.computeIfAbsent(app, row -> values(row, kept, facts)).get(column.name()),
                    access);
            }
        };
        ResourceList.Builder<Listed> list = ResourceList.store(table(withHost), pages, APPS_FEED)
            // The notice about a silent server stands over the rows it speaks of (board FO119).
            .chrome(ListChrome.MINIMAL.withNoticeOverRows(true))
            .emptyDescription(access -> HohenheimMicrocopy.APP_LIST.of(
                Projects.doorProjectId(access) != null ? "empty_at_door" : "empty"))
            // At a project's address the lead speaks of what its label names there (board FO135); elsewhere the
            // resource's description stays the lead.
            .lead(access -> {
                Door door = Door.of(access.conduit());
                return door != null && GroupDoors.KIND.equals(door.kind())
                    ? HohenheimMicrocopy.APP_LIST.of("lead_at_door") : null;
            })
            // The records behind the apps have a list of their own: found here, they are not found there again.
            .paletteStandsFor(app -> app instanceof App own && own.cells().source() == Source.WORKLOAD
                ? RecordRef.of(InstanceModel.MODEL_ID, own.cells().id()) : null);
        if (withHost) {
            list.search(NAME.getName(), ADDRESS_TEXT.getName(), HOST.getName());
            list.held(held, HOST.getName());
            list.notice(held::notice);
            list.toolNote(access -> held.counted(access, own(panelSlug, access).size()));
        } else {
            list.search(NAME.getName(), ADDRESS_TEXT.getName());
            list.held(held, MADE_FROM.getName());
            list.notice(held::notice);
            // At a project's address where its reader may make no database, Home lists his databases under the apps.
            list.widgetsBelow(DatabaseParts::homeCard);
        }
        return PanelResource.builder(id, HohenheimSlugs.APPS, AppDirectory.APP)
            .label(HohenheimMicrocopy.APP_LIST.of("plural"))
            // At a project's address too the list is its apps (board FO137): no word of its own there.
            .recordLabel(HohenheimMicrocopy.APP_LIST.of("singular"))
            // The operator reads what an app is; a tenant reads their apps, never "sites, instances and stacks".
            .description(withHost ? HohenheimMicrocopy.APP.of("nav_hint")
                : HohenheimMicrocopy.MANAGE_APP.of("nav_hint"))
            .icon(Icon.of("cubes"))
            // The one count the sidebar carries: this server's apps with a problem, as the Apps tile says them. A
            // linked server's apps are left out of it until Jelle decides whether they count.
            .navBadge(access -> {
                Panel panel = PanelRegistry.getBySlug(panelSlug);
                int problems = panel == null ? 0 : AppDirectory.withProblem(AppDirectory.read(panel, access));
                return problems == 0 ? null : (long) problems;
            })
            .health(ResourceHealth.of((app, access) -> app.cells().health()))
            .list(list.rowLink((app, request) -> targetOf(app, panelSlug)).build())
            // Every app opens its record's own page, so the list has no page of its own: no key loads one.
            .reads(ResourceReads.<Listed>typed(app -> app.cells().key())
                .load((key, access) -> null)
                .values(app -> values(app, keptOf(List.of(app)), Map.of()))
                .build()
                // What each reads of a store of its own is read for the page's rows at once.
                .pageBatch((apps, access) -> {
                    Map<Integer, UsageReads.AppNow> kept = keptOf(apps);
                    Map<Integer, Map<String, Object>> facts = kindFacts(narrowedTo(access), apps);
                    Map<Listed, Map<String, Object>> rows = new IdentityHashMap<>();
                    return (app, column) -> rows.computeIfAbsent(app, row -> values(row, kept, facts))
                        .get(column.name());
                })
                .title(app -> Microcopy.literalOrNull(app.cells().name())));
    }

    /**
     * The kind this list is narrowed to by its own Made from filter, asked for in the words the list shows; its apps'
     * own facts are then columns of the list ({@link InstanceKindHandler#listFacts}).
     *
     * @return null while it is narrowed to no kind that has any
     */
    private static @Nullable InstanceKindHandler narrowedTo(@NonNull AccessContext access) {
        String asked = access.conduit() == null ? null
            : access.conduit().getQueryParam(FilterSpec.paramName(MADE_FROM.getName()));
        if (asked == null || asked.isBlank()) {
            return null;
        }
        for (InstanceKindHandler kind : InstanceKinds.withListFacts()) {
            if (asked.strip().equalsIgnoreCase(access.text(kind.madeFrom(Map.of())))) {
                return kind;
            }
        }
        return null;
    }

    /** @return the kind's facts of this server's own apps, one read for all of them; a linked server tells none */
    private static @NonNull Map<Integer, Map<String, Object>> kindFacts(@Nullable InstanceKindHandler kind,
                                                                        @NonNull List<Listed> apps) {
        return kind == null ? Map.of() : kind.listValues(apps.stream()
            .filter(app -> app instanceof App && app.cells().source() == Source.WORKLOAD)
            .map(app -> app.cells().id()).toList());
    }

    /**
     * @return the Apps list narrowed to what one kind made on one server, by the list's own two filters: what an app
     *         is made from reads in the reader's language there, so it is asked for in it
     */
    static @NonNull RouteTarget madeFromOn(@NonNull String panelSlug, @NonNull Identifier kind, int serverId,
                                           @NonNull AccessContext access) {
        InstanceKindHandler handler = Objects.requireNonNull(InstanceKinds.getHandler(kind.toString()), "a known kind");
        return CmsRoutes.list(panelSlug, HohenheimSlugs.APPS)
            .with(filterText(MADE_FROM), access.text(handler.madeFrom(Map.of())))
            .with(filterText(HOST), HostModel.canonicalNameOf(serverId));
    }

    private static @NonNull ParameterDefinition<String> filterText(@NonNull StringField field) {
        return ParameterDefinition.builder(String.class).name(FilterSpec.paramName(field.getName()))
            .stringResolver(value -> value).build();
    }

    /**
     * @return the page an app opens: a linked server's its record's own page here, under the key the master keeps it by;
     *         null for one this build cannot read
     */
    static @Nullable RouteTarget targetOf(@NonNull Listed app, @NonNull String panelSlug) {
        return switch (app) {
            case App local -> local.target();
            case HeldApp linked -> heldTarget(linked, panelSlug);
        };
    }

    /**
     * @return a linked server's app's record page: a workload's opens on this panel's Instances page under its
     *         server's key and its own (a website's or a stack's, told by a server of an older build, on the Sites or
     *         Stacks page); one this build cannot read opens nothing
     */
    private static @Nullable RouteTarget heldTarget(@NonNull HeldApp app, @NonNull String panelSlug) {
        Source source = app.cells().source();
        String key = app.held().key() + "-" + app.cells().id();
        return source == null ? null : switch (source) {
            case WORKLOAD -> CmsRoutes.subpage(panelSlug, HohenheimSlugs.INSTANCES, key, RecordOverview.SLUG);
            case WEBSITE -> CmsRoutes.subpage(panelSlug, HohenheimSlugs.SITES, key, RecordOverview.SLUG);
            case STACK -> CmsRoutes.subpage(panelSlug, HohenheimSlugs.STACKS, key, RecordOverview.SLUG);
        };
    }

    /** @return the linked servers' apps of an Apps list, those alone the work's reader is shown, in no set order */
    static @NonNull List<Listed> heldApps(@NonNull AccessContext access) {
        return AppStates.held(Wording.of(access)).stream()
            .filter(app -> app.cells().source() == null || app.cells().source() == Source.WORKLOAD)
            .map(app -> (Listed) app).toList();
    }

    /**
     * The operator's Apps list's declaration of every linked server's apps: as they last told them, drawn by this
     * server's own cells, in the list's own order by name; each opens its record's own page here (rowLink). Of what a
     * server tells, only its workloads are apps (AppDirectory.Members), beside a state this build cannot read, listed
     * saying so: its sites' and stacks' facts serve their own pages and lists here. Its column names the Hohenheim an
     * app lives on, the Server column the server it runs on there.
     */
    private static @NonNull HeldRecords<Listed> held(boolean withHost) {
        Function<AccessContext, List<Listed>> records = AppParts::heldApps;
        Function<Listed, @Nullable Holder> holder = app -> app instanceof HeldApp linked ? linked.held() : null;
        // A person reads which server an app of theirs is on; the operator's own column names the machine beside it.
        return (withHost ? ClusterLists.declare(HohenheimIds.id("app"), records, holder, app -> app.cells().key(),
                "held_band", "list_app_count", "hohenheim_column", "list_hohenheim_count")
            : ClusterLists.declare(HohenheimIds.id("manage_app"), records, holder, app -> app.cells().key(),
                "held_band", "list_app_count"))
            .cells((app, column) -> values(app, Map.of(), Map.of()).get(column.name()))
            .health(app -> app.cells().health())
            .order(BY_NAME)
            .groupedOrder(BY_BAND)
            .opens((app, request) -> app instanceof HeldApp linked ? heldTarget(linked, request.panelSlug()) : null)
            .build();
    }

    /**
     * The table as board FO137 draws it: state glyph, app, address, what it is made from, the server it runs on
     * (operator only) and, while one is linked, the Hohenheim it lives on, then what the one kind it is narrowed to
     * says of its apps; then the framework's fix cell. The main
     * address's HTTPS and the filter columns stay hidden, HTTPS in the column picker.
     *
     * @param withHost whether the server an app runs on is named: the operator's list, not the /manage twin's
     */
    private static @NonNull TableSpec<Listed> table(boolean withHost) {
        TableSpec.Builder<Listed> table = TableSpec.<Listed>builder()
            .column(ResourceHealth.column())
            .column(ColumnSpec.fromField(NAME).sortable().subtext(USED_FOR_COLUMN).build())
            .column(ColumnSpec.virtual(USED_FOR_COLUMN, HohenheimMicrocopy.SPAMSERVICE.of("app_used_for")).hidden()
                .build())
            .column(ColumnSpec.virtual(ADDRESS_COLUMN, HohenheimMicrocopy.APP_LIST.of("address"))
                .renderer(HohenheimTemplateIds.CELL_SITE_HOSTNAMES)
                // What runs nothing is reached at no address of its own.
                .shownWhen(access -> !(narrowedTo(access) instanceof InstanceKindHandler kind && kind.runsNothing()))
                .build())
            .column(ColumnSpec.fromField(ADDRESS_TEXT).hidden().build())
            .column(ColumnSpec.fromField(MADE_FROM).sortable().subtext(MADE_FROM_NOTE.getName()).build())
            .column(ColumnSpec.fromField(MADE_FROM_NOTE).hidden().build());
        if (withHost) {
            // An app whose server is not named (a told one that named none): a dash, never the framework's "None".
            table.column(ColumnSpec.fromField(HOST).sortable().absent(HohenheimMicrocopy.APP_LIST.of("host_none"))
                .build());
        }
        for (InstanceKindHandler kind : InstanceKinds.withListFacts()) {
            for (KindListFact fact : kind.listFacts()) {
                ColumnSpec.Builder column = fact.field() == null
                    ? ColumnSpec.virtual(fact.name(), Objects.requireNonNull(fact.label(), "a worded fact's label"))
                    : ColumnSpec.fromField(fact.field()).sortable();
                if (fact.field() instanceof DateTimeField) {
                    column.dateStyle(ColumnSpec.DateStyle.RECENT_AT);
                }
                table.column(column.shownWhen(access -> narrowedTo(access) == kind).build());
            }
        }
        // The main address's HTTPS in the Addresses list's words and cell, never the app's overall verdict, offered in
        // the column picker; then the framework's fix cell ("Get a certificate"), as the app's record's band offers it.
        table.column(ColumnSpec.virtual(HTTPS_COLUMN, HohenheimMicrocopy.APP_LIST.of("https"))
            .renderer(HohenheimTemplateIds.CELL_STATE_LINE).hidden().build())
            .column(ResourceHealth.fixColumn());
        if (!withHost) {
            // The door face's band and figures, offered hidden in the column picker beside the table's own.
            table.column(ColumnSpec.virtual(BAND_COLUMN, HohenheimMicrocopy.APP_LIST.of("band"))
                    .renderer(CmsTemplateIds.CELL_BAND).hidden().build())
                .column(ColumnSpec.virtual(ONLINE_COLUMN, HohenheimMicrocopy.APP_LIST.of("online_column")).hidden()
                    .build())
                .column(ColumnSpec.virtual(MEMORY_COLUMN, HohenheimMicrocopy.APP_LIST.of("app_memory_column"))
                    .hidden().build())
                .column(ColumnSpec.virtual(CPU_COLUMN, HohenheimMicrocopy.APP_LIST.of("app_cpu_column"))
                    .hidden().build())
                // At a project's address its apps stand in their bands (board FO135 Home).
                .groupedAtDoors(GroupDoors.KIND, DOOR_FACE);
        }
        table.column(ColumnSpec.fromField(STATE).hidden().build());
        // The board's filters (FO137): what an app is made from ("WordPress" finds every app that template made), then
        // the server it runs on.
        table.filter(FilterSpec.leaf(MADE_FROM, CoreTypes.CONTAINS).label(HohenheimMicrocopy.APP_LIST.of("made_from"))
            .build());
        if (withHost) {
            table.filter(FilterSpec.leaf(HOST, CoreTypes.CONTAINS).label(HohenheimMicrocopy.APP_LIST.of("host"))
                .build());
        }
        table.filter(FilterSpec.leaf(STATE, CoreTypes.EQUALS).label(HohenheimMicrocopy.APP_LIST.of("state")).build());
        return table.build();
    }

    /**
     * @param kept what the apps used in their last kept minute ({@link #keptOf}); a linked server's app finds none
     * @param facts what the one kind the list is narrowed to says of its apps ({@link #kindFacts}), none else
     * @return every column's value of one app, keyed by the column it fills; its server is the list's own
     */
    private static @NonNull Map<String, Object> values(@NonNull Listed app,
                                                       @NonNull Map<Integer, UsageReads.AppNow> kept,
                                                       @NonNull Map<Integer, Map<String, Object>> facts) {
        Cells cells = app.cells();
        Map<String, Object> values = new HashMap<>();
        values.put(NAME.getName(), cells.name());
        values.put(ADDRESS_COLUMN, cells.address());
        values.put(ADDRESS_TEXT.getName(), cells.addressText());
        values.put(MADE_FROM.getName(), cells.madeFrom());
        values.put(MADE_FROM_NOTE.getName(), cells.madeFromNote());
        values.put(HOST.getName(), cells.host());
        values.put(HTTPS_COLUMN, cells.https());
        values.put(STATE.getName(), cells.health().tone().token());
        values.put(BAND_COLUMN, Band.of(cells).words());
        Integer spamApp = SpamserviceConnection.get().ownAppInUse();
        values.put(USED_FOR_COLUMN, cells.source() == Source.WORKLOAD && spamApp != null && spamApp == cells.id()
            ? HohenheimMicrocopy.SPAMSERVICE.of("app_used_for") : null);
        if (app instanceof App && cells.source() == Source.WORKLOAD) {
            values.putAll(facts.getOrDefault(cells.id(), Map.of()));
        }
        if (cells.source() == Source.WORKLOAD && cells.started() != null) {
            figuresInto(values, cells.id(), kept.get(cells.id()));
        }
        return values;
    }

    /**
     * @return what this server's running apps among these used in their last kept minute, one store read for all of
     *         them; a linked server's app is never looked up, its id being that server's
     */
    private static @NonNull Map<Integer, UsageReads.AppNow> keptOf(@NonNull List<Listed> apps) {
        List<Integer> ids = new ArrayList<>();
        for (Listed app : apps) {
            if (app instanceof App && app.cells().source() == Source.WORKLOAD && app.cells().started() != null) {
                ids.add(app.cells().id());
            }
        }
        return UsageReads.lastMinute(ids);
    }

    /**
     * What a running workload holds now, as this server last heard it: who is on while a viewer keeps its figure,
     * its memory and CPU while a viewer keeps its stream, else the memory of its last kept minute. Asks no server
     * anything: an app nobody watches says nobody on and no CPU, and one nothing was kept of says no memory, never 0.
     */
    private static void figuresInto(@NonNull Map<String, Object> values, int instanceId,
                                    UsageReads.@Nullable AppNow kept) {
        InstanceFigures.Figure figure = InstanceFigures.last(instanceId);
        if (figure != null && figure.state() == LiveFigureState.ANSWERING && figure.label() != null) {
            values.put(ONLINE_COLUMN, HohenheimMicrocopy.APP_LIST.of("online_figure")
                .withArg("online", figure.online()).withArg("capacity", figure.capacity()));
        }
        List<InstanceStats.Sample> samples = InstanceStats.history(instanceId);
        InstanceStats.Sample sample = samples.isEmpty() ? null : samples.getLast();
        if (sample != null) {
            values.put(MEMORY_COLUMN, sample.memoryLimit() > 0
                ? HohenheimMicrocopy.APP_LIST.of("memory_of").withArg("used", sample.memoryBytes())
                    .withArg("limit", sample.memoryLimit())
                : HohenheimMicrocopy.APP_LIST.of("memory_used").withArg("used", sample.memoryBytes()));
            if (sample.cpuReported()) {
                values.put(CPU_COLUMN, HohenheimMicrocopy.APP_LIST.of("cpu_figure").withArg("cpu",
                    Percent.of(Math.round(sample.cpuPercent() / Math.max(1, sample.cores())))));
            }
            return;
        }
        if (kept != null && kept.memoryBytes() != null) {
            values.put(MEMORY_COLUMN, HohenheimMicrocopy.APP_LIST.of("memory_used")
                .withArg("used", kept.memoryBytes()));
        }
    }

    /**
     * @return this server's apps the named panel lists for this viewer; none for a panel this node does not register.
     *         At a project's address they stand in their bands' order, the directory's own within each.
     */
    private static @NonNull List<Listed> own(@NonNull String panelSlug, @NonNull AccessContext access) {
        Panel panel = PanelRegistry.getBySlug(panelSlug);
        if (panel == null) {
            return List.of();
        }
        List<Listed> apps = new ArrayList<>(AppDirectory.read(panel, access));
        if (GroupDoors.groupOf(Door.of(access.conduit())) != null) {
            apps.sort(BY_BAND);
        }
        return List.copyOf(apps);
    }

    /**
     * The list's primary verb: the Put something online flow, away from a project's address; at one, the same flow
     * as "New server", for whoever may create into that project (narrowed there to what the project may use).
     *
     * @param offered who is offered it away from a project's address, null for everyone the panel admits
     */
    private static @NonNull List<PanelAction<Listed>> putOnlineActions(@NonNull String entrySlug,
                                                                       @Nullable Predicate<AccessContext> offered) {
        Predicate<AccessContext> away = access -> Door.of(access.conduit()) == null
            && (offered == null || offered.test(access));
        return List.of(putOnlineAction("app_put_online", HohenheimMicrocopy.APP_LIST.of("put_online"), entrySlug,
                offered == null ? null : away),
            putOnlineAction("app_new_server", HohenheimMicrocopy.APP_LIST.of("new_server"), entrySlug,
                access -> Door.of(access.conduit()) != null && Projects.mayCreateAtDoor(access)));
    }

    private static @NonNull PanelAction<Listed> putOnlineAction(@NonNull String id, @NonNull Microcopy label,
                                                                @NonNull String entrySlug,
                                                                @Nullable Predicate<AccessContext> offered) {
        PanelAction.LinkBuilder<Listed> link = PanelAction.<Listed>link(HohenheimIds.id(id), ActionPlacement.HEADER)
            .label(label)
            .icon(Icon.of("plus"))
            .style(ActionStyle.PRIMARY)
            .inlineInHeader(true)
            .toEntry(entrySlug);
        if (offered != null) {
            link.shownWhen((app, access) -> offered.test(access));
        }
        return link.build();
    }

    /** The state filter's values: the framework's verdict tones an app's verdict can carry, worded for an app. */
    private static @NonNull EnumField stateField() {
        EnumField.Builder builder = EnumField.builder("state");
        for (HealthTone tone : HealthTone.values()) {
            if (judgesAnApp(tone)) {
                builder.value(tone.token(), spec -> spec.label(stateLabel(tone.token())));
            }
        }
        return builder.label(HohenheimMicrocopy.APP_LIST.of("state")).build();
    }

    /**
     * @return whether an app's verdict ({@link AppHealth}) can carry this tone, so the state filter offers it: an app
     *         is never judged off (not set up or switched off), so filtering on it could match no app; a silent
     *         server's app carries no verdict of its own then, so no state filters it
     */
    static boolean judgesAnApp(@NonNull HealthTone tone) {
        return switch (tone) {
            case OK, ATTENTION, BROKEN, UNKNOWN, RETIRED -> true;
            case OFF, SILENT -> false;
        };
    }

    /** @return a verdict tone's one word for an app ("Working"), the state filter's */
    static @NonNull Microcopy stateLabel(@NonNull String toneToken) {
        return HohenheimMicrocopy.APP_LIST.of("state_" + toneToken);
    }

    /**
     * The one word for a verdict a held app's remembered state names ("Working at 14:02"): its tone's word, except
     * where the tone is unknown, whose word ("Unknown") would contradict what is known exactly ("Not deployed yet",
     * "Deploying"); every unknown verdict's headline is that short state.
     */
    static @NonNull Microcopy stateWord(@NonNull RecordHealth verdict) {
        return switch (verdict.tone()) {
            case OK, ATTENTION, BROKEN, RETIRED, OFF -> stateLabel(verdict.tone().token());
            case UNKNOWN, SILENT -> verdict.headline();
        };
    }
}
