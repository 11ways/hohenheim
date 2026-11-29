package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.LiveFigureState;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.InstanceStats;
import be.elevenways.hohenheim.server.instance.MemoryHistory;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.cms.common.render.CmsTemplateIds;
import be.elevenways.zenit.cms.common.schema.GroupedListSpec;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.AppDirectory.App;
import be.elevenways.hohenheim.server.cms.AppDirectory.Cells;
import be.elevenways.hohenheim.server.cms.AppDirectory.HeldApp;
import be.elevenways.hohenheim.server.cms.AppDirectory.Listed;
import be.elevenways.hohenheim.server.cms.AppDirectory.Source;
import be.elevenways.hohenheim.server.cms.AppDirectory.Wording;
import be.elevenways.hohenheim.server.project.Projects;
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
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.cms.common.resource.ListChrome;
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
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.routing.Door;
import be.elevenways.zenit.auth.server.GroupDoors;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The Apps list of both panels: one row per app of the {@link AppDirectory}, each of this server's opening its record
 * page; on the operator's panel an administrator also sees every linked server's apps as they last told them, with a
 * Server column and filter that exist only while this server manages one.
 *
 * AIDEV-NOTE: a typed store over the directory, fully loaded per request and paged in memory
 * ({@link StorePages#inMemory}): the directory already holds only what the viewer may list, and an installation's apps
 * are counted in hundreds. The health column is the verdict each row's own record page leads with ({@link AppHealth},
 * read by the directory, or told by its server); the kind and state filters are the directory's closed {@link Source}
 * set and the framework's {@link HealthTone}, each derived from its home.
 * AIDEV-NOTE: every row opens its app's record page, a linked server's too: a workload on the Instances page, a website
 * on the Sites page, under the key the master keeps it by (its server's key, then its own), where that page draws it
 * from what its server told and offers the operations that run where their subject lives (zenit-cms opensHeld,
 * RecordTab.servesHeld); a stack on the Stacks page's overview. A silent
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
    private static final StringField KIND = StringField.builder("kind").label(HohenheimMicrocopy.APP_LIST.of("kind"))
        .build();
    private static final StringField HOST = StringField.builder("host").label(HohenheimMicrocopy.APP_LIST.of("host"))
        .build();
    private static final EnumField TYPE = typeField();
    private static final EnumField STATE = stateField();

    /** The two drawn columns no field carries: the address cell and the main address's HTTPS. */
    private static final String ADDRESS_COLUMN = "address";
    private static final String HTTPS_COLUMN = "https";
    /** What a project's address draws an app under, then who is on, its memory and CPU (board FO135). */
    private static final String BAND_COLUMN = "band";
    private static final String ONLINE_COLUMN = "online";
    private static final String MEMORY_COLUMN = "memory";
    private static final String CPU_COLUMN = "cpu";

    /**
     * The groups a project's address draws its apps in (board FO135 Home): what runs, with who is on and its load, then
     * what is stopped, then the sites; within one, the directory's own order.
     */
    enum Band {
        RUNNING, STOPPED, SITES;

        /** @return the band of an app: a workload or a stack by whether it runs, a website among the sites */
        static @NonNull Band of(@NonNull Cells cells) {
            Source source = cells.source();
            // A linked server's app this build cannot read is no app of a project's address; it stays quiet.
            if (source == null) {
                return STOPPED;
            }
            return switch (source) {
                case WORKLOAD, STACK -> cells.started() != null ? RUNNING : STOPPED;
                case WEBSITE -> SITES;
            };
        }

        @NonNull Microcopy words() {
            return switch (this) {
                case RUNNING -> HohenheimMicrocopy.APP_LIST.of("band_running");
                case STOPPED -> HohenheimMicrocopy.APP_LIST.of("band_stopped");
                case SITES -> HohenheimMicrocopy.APP_LIST.of("band_sites");
            };
        }
    }

    /** The face a project's address draws: its apps by band, each with what it holds now, glyph first. */
    private static final GroupedListSpec DOOR_FACE = GroupedListSpec.of(BAND_COLUMN, ResourceHealth.COLUMN,
            NAME.getName()).meta(KIND.getName(), ADDRESS_TEXT.getName())
        .facts(ONLINE_COLUMN, MEMORY_COLUMN, CPU_COLUMN).glyphLeading().titleOpensRecord();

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
        return onward(entry(HohenheimIds.id("app"), HohenheimSlugs.ADMIN, true), related, shown, putOnline, null)
            .build();
    }

    /**
     * @param related   the slugs of the /manage entries an app is made of that this node registers, linked from the
     *                  list's toolbar
     * @param shown     the slugs of this node's /manage entries whose rows the list draws
     *                  ({@link AppDirectory#sourceEntrySlugs})
     * @param putOnline the entry that puts something online, null on a node that has none
     * @return the /manage twin: the apps made of the sites and instances the caller may list there; no host column,
     *         since the delegated panel names no host
     */
    static @NonNull PanelResource<Listed> manage(@NonNull List<String> related, @NonNull List<String> shown,
                                              @Nullable String putOnline) {
        // A tenant granted nothing an app is made of sees no empty entry; the list stays scoped. Through a project's
        // address it is the project's one home page (servers and sites), with "New server" for whoever may create
        // there: a Creator of a project that has nothing yet still lands on it, and so does a reader whose databases
        // are on Home there (DatabaseParts.onHome).
        return ManageTwin.listed(onward(entry(ManageTwin.id("app"), HohenheimSlugs.MANAGE, false), related, shown,
                    putOnline, InstanceTemplateParts::offersTenantCatalog),
                access -> HohenheimAccess.managesAnySite(access)
                    || HohenheimAccess.reachesAny(access, InstanceModel.MODEL_ID, HohenheimCapabilities.VIEW)
                    || Projects.mayCreateAtDoor(access)
                    || DatabaseParts.onHome(access)
                        && HohenheimAccess.reachesAny(access, DatabaseModel.MODEL_ID, HohenheimCapabilities.VIEW))
            .shownAtDoors()
            .build();
    }

    /**
     * Both twins' sidebar place, toolbar pages, primary verb and the entries whose rows they draw, so a site's or an
     * instance's record trails "Apps / record", never through its own list.
     *
     * @param offered who is offered the primary verb, null for everyone the panel admits
     */
    private static PanelResource.@NonNull Builder<Listed> onward(PanelResource.@NonNull Builder<Listed> builder,
                                                              @NonNull List<String> related,
                                                              @NonNull List<String> shown,
                                                              @Nullable String putOnline,
                                                              @Nullable Predicate<AccessContext> offered) {
        builder.navGroup(NavGroup.DEFAULT).navOrder(20).showsRowsOf(shown.toArray(String[]::new));
        List<RelatedPage> pages = new ArrayList<>();
        for (String slug : related) {
            pages.add(RelatedPage.toPeer(slug));
        }
        builder.relatedPages(pages.toArray(RelatedPage[]::new));
        if (putOnline != null) {
            builder.actions(putOnlineActions(putOnline, offered));
        }
        return builder;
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
        // The operator's list also shows every linked server's apps, as they last told them (THE declaration of a
        // list of every server's things); the /manage twin lists the tenant's apps of this server alone.
        HeldRecords<Listed> held = withHost ? held() : null;
        StorePages<Listed> pages = new StorePages<>() {
            @Override
            public @NonNull List<Field<?, ?>> fields() {
                return held != null ? List.of(NAME, ADDRESS_TEXT, KIND, HOST, held.field(), TYPE, STATE)
                    : List.of(NAME, ADDRESS_TEXT, KIND, TYPE, STATE);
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
                return this.inMemory(applied, own(panelSlug, access), (app, column) -> values(app).get(column.name()),
                    access);
            }
        };
        ResourceList.Builder<Listed> list = ResourceList.store(table(held), pages, APPS_FEED)
            // The notice about a silent server stands over the rows it speaks of (board FO119).
            .chrome(ListChrome.MINIMAL.withNoticeOverRows(true))
            .emptyDescription(HohenheimMicrocopy.APP_LIST.of("empty"))
            // At a project's address the lead speaks of what its label names there (board FO135); elsewhere the
            // resource's description stays the lead.
            .lead(access -> {
                Door door = Door.of(access.conduit());
                return door != null && GroupDoors.KIND.equals(door.kind())
                    ? HohenheimMicrocopy.APP_LIST.of("lead_at_door") : null;
            });
        if (held != null) {
            list.search(NAME.getName(), ADDRESS_TEXT.getName(), HOST.getName());
            list.held(held);
            list.notice(held::notice);
            list.toolNote(access -> held.counted(access, own(panelSlug, access).size()));
        } else {
            list.search(NAME.getName(), ADDRESS_TEXT.getName());
            // At a project's address where its reader may make no database, Home lists his databases under the apps.
            list.widgetsBelow(DatabaseParts::homeCard);
        }
        return PanelResource.builder(id, HohenheimSlugs.APPS, AppDirectory.APP)
            .label(HohenheimMicrocopy.APP_LIST.of("plural"))
            // At a project's address its servers and sites are what it holds (board FO135).
            .labelAtDoors(GroupDoors.KIND, HohenheimMicrocopy.APP_LIST.of("plural_at_door"))
            .recordLabel(HohenheimMicrocopy.APP_LIST.of("singular"))
            // The operator reads the data model it lists; a tenant reads their apps, never "sites, instances and
            // stacks".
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
            .list(list.rowLink((app, request) -> switch (app) {
                case App local -> local.target();
                // A linked server's app opens its record's own page here, under the key the master keeps it by.
                case HeldApp linked -> heldTarget(linked, panelSlug);
            }).build())
            // Every app opens its record's own page, so the list has no page of its own: no key loads one.
            .reads(ResourceReads.<Listed>typed(app -> app.cells().key())
                .load((key, access) -> null)
                .values(AppParts::values)
                .build()
                .title(app -> Microcopy.literalOrNull(app.cells().name())));
    }

    /**
     * @return a linked server's app's record page: a workload's, a website's or a stack's opens on this panel's
     *         Instances, Sites or Stacks page under its server's key and its own; one this build cannot read opens
     *         nothing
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

    /**
     * The operator's Apps list's declaration of every linked server's apps: as they last told them, drawn by this
     * server's own cells, in the list's own order by name; each opens its record's own page here (rowLink).
     */
    private static @NonNull HeldRecords<Listed> held() {
        return ClusterLists.<Listed>declare(HohenheimIds.id("app"),
                access -> List.copyOf(AppStates.held(Wording.of(access))),
                app -> app instanceof HeldApp linked ? linked.held() : null, app -> app.cells().key(), "held_band",
                "list_app_count")
            .cells((app, column) -> values(app).get(column.name()))
            .health(app -> app.cells().health())
            .order(Comparator.comparing((Listed app) -> app.cells().name().toLowerCase(Locale.ROOT))
                .thenComparing(app -> app.cells().key()))
            .opens((app, request) -> app instanceof HeldApp linked ? heldTarget(linked, request.panelSlug()) : null)
            .build();
    }

    /**
     * The table: state glyph, app, address, kind, host and server (operator only; the server while one is linked),
     * HTTPS, fix; the filter columns stay hidden.
     *
     * @param held the operator's declaration of every linked server's apps, null on the /manage twin
     */
    private static @NonNull TableSpec<Listed> table(@Nullable HeldRecords<Listed> held) {
        TableSpec.Builder<Listed> table = TableSpec.<Listed>builder()
            .column(ResourceHealth.column())
            .column(ColumnSpec.fromField(NAME).sortable().build())
            .column(ColumnSpec.virtual(ADDRESS_COLUMN, HohenheimMicrocopy.APP_LIST.of("address"))
                .renderer(HohenheimTemplateIds.CELL_SITE_HOSTNAMES).build())
            .column(ColumnSpec.fromField(ADDRESS_TEXT).hidden().build())
            .column(ColumnSpec.fromField(KIND).sortable().build());
        if (held != null) {
            // A website no instance serves runs on no host: a dash, never the framework's "None".
            table.column(ColumnSpec.fromField(HOST).sortable().absent(HohenheimMicrocopy.APP_LIST.of("host_none"))
                .build());
            table.column(held.column());
        }
        // The main address's HTTPS in the Addresses list's words and cell, never the app's overall verdict; then the
        // framework's fix cell ("Get a certificate"), offered as the app's record's band offers it.
        table.column(ColumnSpec.virtual(HTTPS_COLUMN, HohenheimMicrocopy.APP_LIST.of("https"))
            .renderer(HohenheimTemplateIds.CELL_STATE_LINE).build())
            .column(ResourceHealth.fixColumn());
        if (held == null) {
            // The door face's band and figures, offered hidden in the column picker beside the table's own.
            table.column(ColumnSpec.virtual(BAND_COLUMN, HohenheimMicrocopy.APP_LIST.of("band"))
                    .renderer(CmsTemplateIds.CELL_BAND).hidden().build())
                .column(ColumnSpec.virtual(ONLINE_COLUMN, HohenheimMicrocopy.APP_LIST.of("online_column")).hidden()
                    .build())
                .column(ColumnSpec.virtual(MEMORY_COLUMN, HohenheimMicrocopy.APP_LIST.of("app_memory_column"))
                    .hidden().build())
                .column(ColumnSpec.virtual(CPU_COLUMN, HohenheimMicrocopy.APP_LIST.of("app_cpu_column"))
                    .hidden().build())
                // At a project's address its servers and sites stand in their bands (board FO135 Home).
                .groupedAtDoors(GroupDoors.KIND, DOOR_FACE);
        }
        table
            .column(ColumnSpec.fromField(TYPE).hidden().build())
            .column(ColumnSpec.fromField(STATE).hidden().build())
            .filter(FilterSpec.leaf(TYPE, CoreTypes.EQUALS).label(HohenheimMicrocopy.APP_LIST.of("kind")).build());
        if (held != null) {
            table.filter(FilterSpec.leaf(HOST, CoreTypes.CONTAINS).label(HohenheimMicrocopy.APP_LIST.of("host"))
                .build());
        }
        table.filter(FilterSpec.leaf(STATE, CoreTypes.EQUALS).label(HohenheimMicrocopy.APP_LIST.of("state")).build());
        if (held != null) {
            // The board's order: Kind, Host, State, Server.
            table.filter(held.filter());
        }
        return table.build();
    }

    /** @return every column's value of one app, keyed by the column it fills; its server is the list's own */
    private static @NonNull Map<String, Object> values(@NonNull Listed app) {
        Cells cells = app.cells();
        Map<String, Object> values = new HashMap<>();
        values.put(NAME.getName(), cells.name());
        values.put(ADDRESS_COLUMN, cells.address());
        values.put(ADDRESS_TEXT.getName(), cells.addressText());
        values.put(KIND.getName(), cells.kind());
        values.put(HOST.getName(), cells.host());
        values.put(HTTPS_COLUMN, cells.https());
        values.put(TYPE.getName(), cells.source() == null ? null : cells.source().token());
        values.put(STATE.getName(), cells.health().tone().token());
        values.put(BAND_COLUMN, Band.of(cells).words());
        if (cells.source() == Source.WORKLOAD && cells.started() != null) {
            figuresInto(values, cells.id());
        }
        return values;
    }

    /**
     * What a running workload holds now, as this server last heard it: who is on while a viewer keeps its figure,
     * its memory and CPU while a viewer keeps its stream, else the last memory sample the sweep recorded. Asks no
     * server anything: an app nobody watches says nobody on and no CPU.
     */
    private static void figuresInto(@NonNull Map<String, Object> values, int instanceId) {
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
        MemoryHistory.Track track = MemoryHistory.trackOf(instanceId);
        if (track != null && !track.samples().isEmpty()) {
            values.put(MEMORY_COLUMN, HohenheimMicrocopy.APP_LIST.of("memory_used")
                .withArg("used", track.samples().getLast().usedBytes()));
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
            apps.sort(Comparator.comparing(app -> Band.of(app.cells())));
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

    /** The kind filter's values: the directory's own closed set. */
    private static @NonNull EnumField typeField() {
        EnumField.Builder builder = EnumField.builder("type");
        for (Source source : Source.values()) {
            builder.value(source.token(), spec -> spec.label(HohenheimMicrocopy.APP_LIST.of("type_" + source.token())));
        }
        return builder.label(HohenheimMicrocopy.APP_LIST.of("kind")).build();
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
