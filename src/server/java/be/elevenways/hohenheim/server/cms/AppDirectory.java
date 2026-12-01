package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.instance.InstanceEndpointView;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.site.SiteHostnamesCell;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.MessageResolvers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.Reader;
import be.elevenways.protoblast.common.i18n.wording.Wording.RecentDay;
import be.elevenways.protoblast.common.key.IdentifierKey;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelEntry;
import be.elevenways.zenit.cms.common.resource.HealthTone;
import be.elevenways.zenit.cms.common.resource.HeldRecords.Holder;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.cms.server.page.CmsRecordSources;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.KeyedRows;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.widget.common.data.WidgetBadge;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The apps a panel lists for one viewer: every instance that is an app ({@link InstanceKinds#isApp}), with the sites
 * serving it, read from the rows that panel's own Instances entry lists for that viewer; and, for the record pages and
 * what this server tells its master, the facts of the sites and stacks those pages draw.
 *
 * AIDEV-NOTE: an app is a READING, never a record: the data model stays sites, instances and stacks, and each app row
 * opens its instance's record page. The rows are read through each entry's own panel source
 * ({@link CmsRecordSources#panelSource}) under the entry's admission, so this list can never show a viewer a row the
 * Instances list hides from them (the /manage twin reads the tenant scopes the same way), and never a raw model find.
 * Since board FO137 an app is only what Hohenheim keeps running: a site of its own (static files, a proxy, a redirect,
 * This panel) is an address, listed on the Sites list; each service of a stack is an app, the stack is what it is made
 * from; a generated instance a database or a release owns is never one.
 *
 * @author Jelle De Loecker
 * @since  0.2.0
 */
final class AppDirectory {

    /**
     * What a record page's app facts are read from: the closed set of records whose pages lead with an app's facts and
     * whose facts this server tells its master. Only a {@link #WORKLOAD} is an app of the Apps list.
     */
    enum Source {

        /** A workload, together with the sites that serve it. */
        WORKLOAD(HohenheimSlugs.INSTANCES),

        /** A site that serves no workload the viewer may open: an address, never an app of the list. */
        WEBSITE(HohenheimSlugs.SITES),

        /** A Docker stack: what its services, each an app, are made from. */
        STACK(HohenheimSlugs.STACKS);

        private final @NonNull String entrySlug;

        Source(@NonNull String entrySlug) {
            this.entrySlug = entrySlug;
        }

        /** @return the stable token the list's kind filter and the row key carry */
        @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }
    }

    /** @return the slug of the entry whose rows the apps are read from */
    static @NonNull String[] sourceEntrySlugs() {
        return new String[] {Source.WORKLOAD.entrySlug};
    }

    /**
     * An app as the Apps list names it: by its list key, a linked server's behind that server's key. No operation
     * takes it: an app's verbs are its record's (a linked server's run where it lives, on its record's own page).
     */
    static final SubjectType<Listed> APP = SubjectType.of(HohenheimIds.id("app"), Listed.class,
        app -> app.cells().key());

    /**
     * One app as a list draws it: this server's, opening its record page ({@link App}), or a linked server's as that
     * server last told it, opening its record's own page here under the key it is kept by ({@link HeldApp}).
     */
    sealed interface Listed permits App, HeldApp {

        /** @return its cells, worded for the viewer it was read for */
        @NonNull Cells cells();
    }

    /**
     * The cells of one app, worded for the viewer it was read for.
     *
     * @param key         unique over the list: the source's token and the record's id, behind the linked server's
     *                    key for an app of another server
     * @param source      the kind of record it is read from, null for a linked server's app this build cannot read
     * @param kind        what it is, in the words its own record page uses
     * @param addressText the address cell as plain text, for the list's search; null when it has none
     * @param host        the host it runs on (a website's: the host of the instance serving it), null without one and
     *                    on the delegated panel
     * @param https       what HTTPS gives its main address (the one the address cell shows), in the Addresses list's
     *                    words; null without an exact address
     * @param health      the verdict its own record page leads with; an app of this server's offers its fixes on the
     *                    record it speaks for, a told one carries none
     * @param started     when what runs last started, null while nothing runs
     * @param madeFrom    what it is made from (board FO137's Made from), null where no fact says it
     * @param madeFromNote the quiet word beside it ("Docker"), null for none
     */
    record Cells(@NonNull String key, @Nullable Source source, int id, @NonNull String name, @NonNull String kind,
                 @Nullable SiteHostnamesCell address, @Nullable String addressText, @Nullable String host,
                 @Nullable StateLineCell https, @NonNull RecordHealth health, @Nullable Instant started,
                 @Nullable String madeFrom, @Nullable String madeFromNote) {

        private static @NonNull Cells of(@NonNull String key, @NonNull AppFacts facts, @Nullable StateLineCell https,
                                         @NonNull RecordHealth health, @NonNull Wording words) {
            return new Cells(key, facts.source(), facts.id(), facts.name(), words.say(facts.kind()), facts.address(),
                facts.address() == null ? null : facts.address().primary(), facts.host(), https, health,
                facts.started(), facts.madeFrom() == null ? null : words.say(facts.madeFrom()),
                facts.madeFromNote() == null ? null : words.say(facts.madeFromNote()));
        }
    }

    /**
     * One app of this server.
     *
     * @param target  its record page's front door
     * @param stopped whether someone stopped what runs and it stays stopped: the dashboard's "switched off"
     */
    record App(@NonNull Cells cells, @NonNull RouteTarget target, boolean stopped) implements Listed {

        /** @return this server's app drawn from its facts, opening its record page */
        static @NonNull App of(@NonNull AppFacts facts, @NonNull RouteTarget target, boolean stopped,
                               @NonNull Wording words) {
            // AIDEV-NOTE: an app is a reading, so its verdict's fixes are ROW actions of the record behind it (or of
            // the site a workload's verdict already speaks for), never of the Apps entry: ResourceHealth.fixColumn()
            // offers them on that record exactly as its band does ("Get a certificate").
            RecordHealth health = facts.health().fixesOn() == null
                ? facts.health().on(facts.source().entrySlug, facts.id()) : facts.health();
            return new App(Cells.of(facts.key(), facts, facts.https(), health, words), target, stopped);
        }

        /** @return how the dashboard and the sidebar count this app, by the verdict its record page leads with */
        @NonNull Count count() {
            return Count.of(this.cells.health().tone(), this.stopped);
        }
    }

    /**
     * One app of a linked server, drawn by this server's own cell code from the facts that server last told.
     *
     * @param held the linked server it lives on
     */
    record HeldApp(@NonNull Cells cells, @NonNull Holder held) implements Listed {

        /**
         * @return a linked server's app; a silent server's keeps what it told of the app itself, while its verdict and
         *         HTTPS, no longer current, say only when the server last answered, as a plain line
         */
        static @NonNull HeldApp of(@NonNull AppFacts facts, @NonNull Holder held, @NonNull Wording words) {
            String key = held.key() + "-" + facts.key();
            if (!held.silent()) {
                return new HeldApp(Cells.of(key, facts, facts.https(), facts.health(), words), held);
            }
            return new HeldApp(Cells.of(key, facts, ClusterLists.lastSeen(held, words.reader()),
                ClusterLists.silent(held), words), held);
        }

        /**
         * @return a linked server's app whose told state this build cannot read (told by a newer build, or damaged):
         *         listed under the name its record is kept by, saying so, so it never vanishes from the list unseen
         * @param recordKey the key its state is kept under on its server
         * @param title     the name its state is kept by
         */
        static @NonNull HeldApp unreadable(@NonNull String recordKey, @NonNull String title, @NonNull Holder held,
                                           @NonNull Wording words) {
            RecordHealth unread = new RecordHealth(HealthTone.UNKNOWN, HohenheimMicrocopy.APP_LIST.of("held_unreadable")
                .withArg("server", held.name()), null, List.of(), null);
            Cells cells = new Cells(held.key() + "-" + recordKey, null, 0, title, "", null, null, null, null, unread,
                null, null, null);
            return new HeldApp(cells, held);
        }
    }

    /**
     * How an app is counted: live, with a problem, switched off (stopped by someone and staying so), neither
     * (starting, deploying, not deployed yet or not read yet), or retired (out of service on purpose, so never a
     * problem and never waiting to be read).
     */
    enum Count {
        LIVE,
        PROBLEM,
        SWITCHED_OFF,
        NEITHER,
        RETIRED;

        /**
         * @param stopped whether someone stopped what runs: switched off unless its verdict is a problem (a stopped
         *                app whose visitors get an error page is broken whoever stopped it)
         */
        static @NonNull Count of(@NonNull HealthTone tone, boolean stopped) {
            return switch (tone) {
                case OK -> LIVE;
                case ATTENTION, BROKEN -> PROBLEM;
                case UNKNOWN, OFF, SILENT -> stopped ? SWITCHED_OFF : NEITHER;
                case RETIRED -> RETIRED;
            };
        }
    }

    private AppDirectory() {
    }

    /**
     * The records the apps are made of, from the rows the Instances entry holds: the instances that are apps
     * ({@link InstanceKinds#isApp}), THE rule of what an app is, read by the Apps list, its sidebar badge, the
     * dashboard's Apps tile and the installation's own app count ({@link InstallationCounts}). Beside them, for the
     * record pages and what this server tells its master, the sites serving none of those and the stacks, which are no
     * apps.
     *
     * @param workloads the instances that are apps, in the order given
     * @param websites  the sites serving none of them, in the order given: addresses, never apps
     * @param stacks    the stacks: what their services are made from, never apps
     */
    record Members(@NonNull List<Row> workloads, @NonNull List<Row> websites, @NonNull List<Row> stacks) {

        static @NonNull Members of(@NonNull List<Row> sites, @NonNull List<Row> instances, @NonNull List<Row> stacks) {
            List<Row> workloads = new ArrayList<>();
            Set<Integer> workloadIds = new HashSet<>();
            for (Row instance : instances) {
                if (InstanceKinds.isApp(instance)) {
                    workloads.add(instance);
                    workloadIds.add(instance.get(InstanceModel.ID));
                }
            }
            List<Row> websites = new ArrayList<>();
            for (Row site : sites) {
                Integer instanceId = site.get(SiteModel.INSTANCE_ID);
                if (instanceId == null || !workloadIds.contains(instanceId)) {
                    websites.add(site);
                }
            }
            return new Members(workloads, websites, stacks);
        }

        /** @return how many apps these records make: one per workload, never a site or a stack */
        int apps() {
            return this.workloads.size();
        }
    }

    /**
     * @return how many of these apps have a problem: the Apps tile's "with a problem" and the Apps entry's sidebar
     *         badge, one count
     */
    static int withProblem(@NonNull List<App> apps) {
        int problems = 0;
        for (App app : apps) {
            if (app.count() == Count.PROBLEM) {
                problems++;
            }
        }
        return problems;
    }

    /**
     * @return the apps this panel lists for this viewer, by name; read once per request, because the sidebar's badge,
     *         the dashboard and the Apps list of one page all ask
     */
    static @NonNull List<App> read(@NonNull Panel panel, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        if (conduit == null) {
            return readUncached(panel, access);
        }
        return conduit.memo(IdentifierKey.of("hohenheim", "app_directory_" + panel.slug()),
            () -> readUncached(panel, access));
    }

    private static @NonNull List<App> readUncached(@NonNull Panel panel, @NonNull AccessContext access) {
        boolean delegated = HohenheimSlugs.MANAGE.equals(panel.slug());
        Wording words = Wording.of(access);
        // Only the workloads are apps: the sites and stacks are not read for the list at all.
        Members records = Members.of(List.of(), listed(panel, HohenheimSlugs.INSTANCES, access), List.of());
        List<App> apps = new ArrayList<>();
        for (Located located : located(records, delegated, access, panel.slug())) {
            apps.add(App.of(located.facts(), located.target(), located.stopped(), words));
        }
        apps.sort(Comparator.comparing((App app) -> app.cells().name().toLowerCase(Locale.ROOT))
            .thenComparing(app -> app.cells().key()));
        return List.copyOf(apps);
    }

    /**
     * @return the sites of their own (serving no app of the viewer's) this panel lists for this viewer, read as their
     *         record pages lead with them: addresses, never apps, whose verdicts the /manage dashboard's attention
     *         band reads beside the apps' (the operator's band reads them through ProxyAttention)
     */
    static @NonNull List<App> websites(@NonNull Panel panel, @NonNull AccessContext access) {
        Members records = Members.of(listed(panel, HohenheimSlugs.SITES, access),
            listed(panel, HohenheimSlugs.INSTANCES, access), List.of());
        Wording words = Wording.of(access);
        List<App> websites = new ArrayList<>();
        for (Located located : located(new Members(List.of(), records.websites(), List.of()),
                HohenheimSlugs.MANAGE.equals(panel.slug()), access, panel.slug())) {
            websites.add(App.of(located.facts(), located.target(), located.stopped(), words));
        }
        return websites;
    }

    /**
     * The facts of every app of this installation as the operator's Apps list holds them, read without a viewer from
     * the rows the operator's entries hold (as {@link InstallationCounts} counts them): what this server tells its
     * master ({@link AppStates}). A fixed number of reads whatever the installation holds.
     *
     * AIDEV-NOTE: read as nobody (the request-less anonymous context, which widens nothing), yet equal to what an
     * administrator's own list holds: on the operator's face every fact a state document carries is the record's,
     * never the reader's (a verdict's "deploying" reads whether any run is open, OperationRuns.anyOpenOn; a placement
     * refusal is the gate's own words there). The one reader-dependent part, an HTTPS cell's certificate name and
     * link, is never told (AppFacts.document). A new fact read for the viewer breaks this: read it for nobody.
     */
    static @NonNull List<AppFacts> operatorFacts() {
        Members records = Members.of(Models.get(SiteModel.class).find().noCache().all(),
            Models.get(InstanceModel.class).find().noCache().where(InstanceParts.listedByOperator()).all(),
            Models.get(StackModel.class).find().noCache().all());
        // Where each app's Open site goes, as its own page offers it, told so the master's page offers the same.
        Map<Integer, String> openWorkloads = AppHealth.openInstances(records.workloads());
        Map<Integer, String> openWebsites = AppHealth.openSites(records.websites());
        List<AppFacts> facts = new ArrayList<>();
        for (Located located : located(records, false, AccessContext.anonymous(), HohenheimSlugs.ADMIN)) {
            AppFacts read = located.facts();
            facts.add(read.opening(switch (read.source()) {
                case WORKLOAD -> openWorkloads.get(read.id());
                case WEBSITE -> openWebsites.get(read.id());
                case STACK -> null;
            }));
        }
        return facts;
    }

    /**
     * One app's facts and its record page's front door on the panel they were read for.
     *
     * @param stopped whether someone stopped what runs ({@link App#stopped})
     */
    private record Located(@NonNull AppFacts facts, @NonNull RouteTarget target, boolean stopped) {
    }

    /** The facts of the apps these records make, read from this process for this reader. */
    private static @NonNull List<Located> located(@NonNull Members records, boolean delegated,
                                                  @NonNull AccessContext access, @NonNull String panelSlug) {
        List<Row> instances = records.workloads();
        List<Row> stacks = records.stacks();
        Set<String> working = AppHealth.workingNames();
        // The HTTPS column's certificate rows, read once for the whole list (and only when a main name asks), shared
        // with the site and instance verdicts below.
        Supplier<List<Row>> certificates = AppHealth.certificateRows(access);
        Map<Integer, Row> workloads = new LinkedHashMap<>();
        for (Row instance : instances) {
            workloads.put(instance.get(InstanceModel.ID), instance);
        }
        List<Row> websites = records.websites();
        // AIDEV-NOTE: a workload's address is read from EVERY live site serving it, listed for this viewer or not.
        // The names are the app's public face, which its visitors already type; reading them grants nothing on the
        // site record, whose row and page stay hidden from a viewer the Sites entry does not list it for. Without this
        // a tenant granted only the instance saw its bare port and "No address".
        Map<Integer, List<Row>> servingSites = servingSitesOf(new ArrayList<>(workloads.keySet()));
        List<Row> named = new ArrayList<>(websites);
        servingSites.values().forEach(named::addAll);
        Map<Integer, List<Row>> domains = domainsBySite(named);

        List<Located> apps = new ArrayList<>();
        Function<Row, RecordHealth> workloadHealth = AppHealth.instances(delegated).read(instances, access);
        // Since when what runs started: an application's serving release, which its own record never is.
        Map<Integer, Row> runtimes = ApplicationReleases.runtimeRows(instances);
        // Where each workload no site serves is reached: every claim and its host read once for the page.
        Map<Integer, List<InstanceEndpointView>> endpoints = InstanceOverview.endpointsOfAll(instances, delegated);
        Map<Integer, Row> servedBy = delegated ? Map.of() : servingInstancesOf(websites);
        // Where each app runs, every host named in one read of the servers, never one read per app.
        Map<Integer, String> hosts = delegated ? Map.of() : hostNames(instances, servedBy.values(), stacks);
        // What each workload is made from: its template's name, its stack's, else what its kind says, read at once.
        Function<Row, MadeFrom> madeFrom = madeFrom(instances);
        for (Row instance : instances) {
            int id = instance.get(InstanceModel.ID);
            List<Row> served = servingSites.getOrDefault(id, List.of());
            List<Row> names = new ArrayList<>();
            for (Row site : served) {
                names.addAll(domains.getOrDefault(site.get(SiteModel.ID), List.of()));
            }
            // With no address and no port, every app says "No address yet" (board FO137): a machine reached on its own
            // network may still publish a port, and its overview's Network card holds the addresses it has there.
            SiteHostnamesCell address = !names.isEmpty() ? SiteParts.hostnamesCellOf(names)
                : endpointAddress(endpoints.getOrDefault(id, List.of()));
            Row runtime = runtimes.getOrDefault(id, instance);
            MadeFrom made = madeFrom.apply(instance);
            apps.add(new Located(new AppFacts(Source.WORKLOAD, id,
                String.valueOf((Object) instance.get(InstanceModel.NAME)), kindOf(instance), made.what(), made.note(),
                address,
                delegated ? null : hosts.get(instance.get(InstanceModel.HOST_ID)),
                mainHttps(names, served, working, certificates, access, panelSlug), workloadHealth.apply(instance),
                started(runtime)),
                InstanceParts.recordRoute(panelSlug, instance, null),
                InstanceModel.STATUS_STOPPED.equals(runtime.get(InstanceModel.STATUS))));
        }

        Function<Row, RecordHealth> websiteHealth = AppHealth.sites(delegated).read(websites, access);
        for (Row site : websites) {
            int id = site.get(SiteModel.ID);
            List<Row> names = domains.getOrDefault(id, List.of());
            SiteHostnamesCell address = SiteParts.addressCellOf(site, names);
            apps.add(new Located(new AppFacts(Source.WEBSITE, id, String.valueOf((Object) site.get(SiteModel.NAME)),
                SiteParts.upstreamLabel(site), null, null, address, websiteHost(site, servedBy, hosts),
                mainHttps(names, List.of(site), working, certificates, access, panelSlug),
                websiteHealth.apply(site), null), SiteParts.recordRoute(panelSlug, id), false));
        }

        Function<Row, RecordHealth> stackHealth = AppHealth.stacks().read(stacks, access);
        Map<Integer, Long> members = memberCounts(stacks);
        for (Row stack : stacks) {
            int id = stack.get(StackModel.ID);
            apps.add(new Located(new AppFacts(Source.STACK, id, String.valueOf((Object) stack.get(StackModel.NAME)),
                HohenheimMicrocopy.APP_LIST.of("stack_kind").withArg("count", members.getOrDefault(id, 0L)), null,
                null, new SiteHostnamesCell(null, 0),
                delegated ? null : hosts.get(stack.get(StackModel.HOST_ID)), null,
                stackHealth.apply(stack), null),
                CmsRoutes.subpage(panelSlug, HohenheimSlugs.STACKS, id, HohenheimSlugs.Tab.SERVICES), false));
        }
        return apps;
    }

    /**
     * @return the cells of one record as the Apps list of the viewer's panel draws it, read from this process: the
     *         facts its own page leads with, the same the list and a linked server's master hold of it
     */
    static @NonNull Cells cellsOf(@NonNull Source source, @NonNull Row record, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        List<Row> one = List.of(record);
        Members members = switch (source) {
            case WORKLOAD -> new Members(one, List.of(), List.of());
            case WEBSITE -> new Members(List.of(), one, List.of());
            case STACK -> new Members(List.of(), List.of(), one);
        };
        Located located = located(members, CmsSupport.isDelegatedPanel(conduit), access,
            CmsSupport.panelSlug(conduit)).getFirst();
        return App.of(located.facts(), located.target(), located.stopped(), Wording.of(access)).cells();
    }

    /** @return when what the runtime row speaks for last started, null while it does not run */
    private static @Nullable Instant started(@NonNull Row runtime) {
        return InstanceModel.STATUS_RUNNING.equals(runtime.get(InstanceModel.STATUS))
            ? runtime.get(InstanceModel.STARTED_AT) : null;
    }

    /** @return a workload's kind in the words its record's kind field declares, its stored key when it declares none */
    private static @NonNull Microcopy kindOf(@NonNull Row instance) {
        String stored = String.valueOf((Object) instance.get(InstanceModel.KIND));
        EnumField.EnumValue value = InstanceModel.KIND.getValues().get(stored);
        return value == null ? Microcopy.literal(stored) : value.getLabel();
    }

    /**
     * What a workload is made from (board FO137's Made from), and the quiet word beside it.
     *
     * @param note the kind's quiet word ("Docker"), said only beside what the kind itself says; null for none
     */
    private record MadeFrom(@NonNull Microcopy what, @Nullable Microcopy note) {
    }

    /**
     * What each of these workloads is made from: the name of the template that made it, the stack a stack's service
     * belongs to, else what its kind says of its settings ({@link InstanceKindHandler#madeFrom}) with the kind's quiet
     * word. The templates, and the services with their stacks, are read once for all of them.
     */
    private static @NonNull Function<Row, MadeFrom> madeFrom(@NonNull List<Row> instances) {
        List<Integer> templateIds = new ArrayList<>();
        List<Integer> serviceIds = new ArrayList<>();
        String serviceModel = StackServiceModel.MODEL_ID.toString();
        for (Row instance : instances) {
            Integer templateId = instance.get(InstanceModel.TEMPLATE_ID);
            if (templateId != null) {
                templateIds.add(templateId);
            }
            Integer serviceId = instance.get(InstanceModel.GENERATED_FOR_ID);
            if (serviceId != null && serviceModel.equals(instance.get(InstanceModel.GENERATED_FOR_MODEL))) {
                serviceIds.add(serviceId);
            }
        }
        Map<Integer, String> templates = new HashMap<>();
        KeyedRows.byAsked(Models.get(InstanceTemplateModel.class).find(), InstanceTemplateModel.ID, templateIds)
            .forEach((id, rows) -> templates.put(id,
                String.valueOf((Object) rows.get(0).get(InstanceTemplateModel.NAME))));
        Map<Integer, Integer> stackOfService = new HashMap<>();
        KeyedRows.byAsked(Models.get(StackServiceModel.class).find(), StackServiceModel.ID, serviceIds)
            .forEach((id, rows) -> stackOfService.put(id, rows.get(0).get(StackServiceModel.STACK_ID)));
        Map<Integer, String> stacks = new HashMap<>();
        KeyedRows.byAsked(Models.get(StackModel.class).find(), StackModel.ID, new ArrayList<>(stackOfService.values()))
            .forEach((id, rows) -> stacks.put(id, String.valueOf((Object) rows.get(0).get(StackModel.NAME))));
        return instance -> {
            String template = templates.get(instance.get(InstanceModel.TEMPLATE_ID));
            if (template != null) {
                return new MadeFrom(Microcopy.literal(template), null);
            }
            String stack = stacks.get(stackOfService.get(instance.get(InstanceModel.GENERATED_FOR_ID)));
            if (stack != null && serviceModel.equals(instance.get(InstanceModel.GENERATED_FOR_MODEL))) {
                return new MadeFrom(HohenheimMicrocopy.APP_LIST.of("made_from_stack").withArg("stack", stack), null);
            }
            InstanceKindHandler kind = InstanceKinds.handlerOf(instance);
            return kind == null ? new MadeFrom(kindOf(instance), null)
                : new MadeFrom(kind.madeFrom(InstanceModel.settingsOf(instance)), kind.madeFromNote());
        };
    }

    /**
     * The name of the app a site belongs to, as the Apps list names it: the workload's when the site serves one that is
     * an app (not a generated database or engine container, not removed), else the site's own.
     *
     * AIDEV-NOTE: the one answer every operator surface that names an app from a site reads (the attention items' "Fix
     * on", the Addresses list's App column), so one app never reads "alchemy-skeleton" in the lists and "Alchemy
     * skeleton" in the band. A surface a viewer reads without the workload in their scope (the /manage
     * Addresses twin) names the site, as their Apps list does: {@link #nameOf(Row, boolean)}.
     */
    static @NonNull String nameOf(@NonNull Row site) {
        return nameOf(site, true);
    }

    /** @param workloadVisible whether the reader's Apps list holds the site's workload as the app */
    static @NonNull String nameOf(@NonNull Row site, boolean workloadVisible) {
        Integer instanceId = site.get(SiteModel.INSTANCE_ID);
        return nameOf(site, workloadVisible && instanceId != null
            ? Models.get(InstanceModel.class).findById(instanceId) : null);
    }

    /**
     * {@link #nameOf(Row)} with the site's workload already read: a linked server's site and the workload its server
     * keeps name its app as that server's Apps list does.
     *
     * @param instance the site's workload, null for none or one the reader's Apps list does not hold
     */
    static @NonNull String nameOf(@NonNull Row site, @Nullable Row instance) {
        if (instance != null && InstanceKinds.isApp(instance)
                && instance.get(InstanceModel.DELETED_AT) == null) {
            return String.valueOf((Object) instance.get(InstanceModel.NAME));
        }
        return String.valueOf((Object) site.get(SiteModel.NAME));
    }

    /** @return the app name of the site with this id ({@link #nameOf(Row)}), or the given fallback when it is gone */
    static @NonNull String nameOfSite(int siteId, @NonNull String fallback) {
        Row site = Models.get(SiteModel.class).findById(siteId);
        return site == null ? fallback : nameOf(site);
    }

    /**
     * The rows one entry of this panel lists for this viewer, through that entry's own source: nothing for an entry
     * the panel does not register (a node without that role) or does not admit this viewer to.
     */
    static @NonNull List<Row> listed(@NonNull Panel panel, @NonNull String slug, @NonNull AccessContext access) {
        if (!offers(panel, slug, access)) {
            return List.of();
        }
        PanelEntry entry = panel.entryBySlug(slug);
        RecordSource<?> source = CmsRecordSources.panelSource(panel, entry);
        if (source == null || !source.authorizes(access)) {
            return List.of();
        }
        return source.buildQuery(null, null, null, SortOrder.ASC, null, access).all();
    }

    /** @return whether this panel registers the entry and admits this viewer to it */
    static boolean offers(@NonNull Panel panel, @NonNull String slug, @NonNull AccessContext access) {
        PanelEntry entry = panel.entryBySlug(slug);
        return entry != null && panel.admits(entry, access);
    }

    /**
     * What HTTPS gives an app's main address, the first name its address cell shows, through the Addresses list's own
     * cell ({@link DomainParts#certificateCell}): one name's HTTPS reads the same words on both lists, never the app's
     * overall verdict.
     *
     * @param sites        the sites the names belong to, which decide whether the name is a TLS passthrough
     * @param certificates the certificate rows, read once for the request ({@link AppHealth#certificateRows})
     * @return the cell, null without a name; a pattern's says HTTPS works per name a certificate covers
     */
    private static @Nullable StateLineCell mainHttps(@NonNull List<Row> names, @NonNull List<Row> sites,
                                                     @NonNull Set<String> working,
                                                     @NonNull Supplier<List<Row>> certificates,
                                                     @NonNull AccessContext access, @NonNull String panelSlug) {
        if (names.isEmpty()) {
            return null;
        }
        Row main = names.get(0);
        boolean passthrough = false;
        for (Row site : sites) {
            if (Objects.equals(site.get(SiteModel.ID), main.get(SiteDomainModel.SITE_ID))) {
                passthrough = SiteParts.tlsPassthrough(site);
            }
        }
        return DomainParts.certificateCell(main, passthrough, working, certificates, access, panelSlug);
    }

    /**
     * The instances these websites serve that are no app of their own here (a generated instance, one this viewer's
     * Instances list does not show), read once, by id: the website runs where its instance runs.
     */
    private static @NonNull Map<Integer, Row> servingInstancesOf(@NonNull List<Row> websites) {
        List<Integer> ids = new ArrayList<>();
        for (Row site : websites) {
            Integer instanceId = site.get(SiteModel.INSTANCE_ID);
            if (instanceId != null) {
                ids.add(instanceId);
            }
        }
        Map<Integer, Row> instances = new HashMap<>();
        KeyedRows.byAsked(Models.get(InstanceModel.class).find(), InstanceModel.ID, ids)
            .forEach((id, rows) -> instances.put(id, rows.get(0)));
        return instances;
    }

    /**
     * @param servedBy the instances websites serve, by id ({@link #servingInstancesOf}); empty on the delegated panel
     * @param hosts    the names of the hosts they run on ({@link #hostNames})
     * @return the host of the instance serving this website, null for a website no instance serves
     */
    private static @Nullable String websiteHost(@NonNull Row site, @NonNull Map<Integer, Row> servedBy,
                                                @NonNull Map<Integer, String> hosts) {
        Integer instanceId = site.get(SiteModel.INSTANCE_ID);
        Row instance = instanceId == null ? null : servedBy.get(instanceId);
        return instance == null ? null : hosts.get(instance.get(InstanceModel.HOST_ID));
    }

    /**
     * The name of every host these workloads, served instances and stacks run on, by stored host id (null is the local
     * daemon), as {@link HostModel#canonicalNameOf} names one.
     */
    private static @NonNull Map<Integer, String> hostNames(@NonNull List<Row> workloads,
                                                           @NonNull Collection<Row> served,
                                                           @NonNull List<Row> stacks) {
        Set<Integer> ids = new HashSet<>();
        for (Row instance : workloads) {
            ids.add(instance.get(InstanceModel.HOST_ID));
        }
        for (Row instance : served) {
            ids.add(instance.get(InstanceModel.HOST_ID));
        }
        for (Row stack : stacks) {
            ids.add(stack.get(StackModel.HOST_ID));
        }
        return ids.isEmpty() ? Map.of() : HostModel.canonicalNamesOf(ids);
    }

    /** The live (untrashed) sites serving each of these workloads, read once, in stored order. */
    private static @NonNull Map<Integer, List<Row>> servingSitesOf(@NonNull List<Integer> workloadIds) {
        Map<Integer, List<Row>> serving = new HashMap<>();
        KeyedRows.byAsked(Models.get(SiteModel.class).find().orderBy(SiteModel.ID, SortOrder.ASC),
                SiteModel.INSTANCE_ID, workloadIds)
            .forEach((instanceId, sites) -> {
                for (Row site : sites) {
                    if (site.get(SiteModel.DELETED_AT) == null) {
                        serving.computeIfAbsent(instanceId, id -> new ArrayList<>()).add(site);
                    }
                }
            });
        return serving;
    }

    /** Every name of these sites, read once, in each site's stored order. */
    private static @NonNull Map<Integer, List<Row>> domainsBySite(@NonNull List<Row> sites) {
        List<Integer> ids = new ArrayList<>();
        for (Row site : sites) {
            ids.add(site.get(SiteModel.ID));
        }
        return KeyedRows.byAsked(Models.get(SiteDomainModel.class).find().orderBy(SiteDomainModel.ID, SortOrder.ASC),
            SiteDomainModel.SITE_ID, ids);
    }

    /** How many services each of these stacks declares, counted in one grouped read. */
    private static @NonNull Map<Integer, Long> memberCounts(@NonNull List<Row> stacks) {
        List<Integer> ids = new ArrayList<>();
        for (Row stack : stacks) {
            ids.add(stack.get(StackModel.ID));
        }
        return ids.isEmpty() ? Map.of()
            : Models.get(StackServiceModel.class).find().countBy(StackServiceModel.STACK_ID, ids);
    }

    /**
     * Where a workload no site serves is reached: its first claimed port players may reach on its host's public
     * address (the overview's own endpoint read, less the ports its host alone reaches), else "No address yet".
     */
    private static @NonNull SiteHostnamesCell endpointAddress(@NonNull List<InstanceEndpointView> claimed) {
        List<InstanceEndpointView> endpoints = InstanceOverview.forPlayers(claimed);
        if (endpoints.isEmpty()) {
            return new SiteHostnamesCell(null, 0);
        }
        InstanceEndpointView first = endpoints.get(0);
        return new SiteHostnamesCell(first.address() + ":" + first.port(), endpoints.size() - 1);
    }

    /**
     * @return where the moment's day stands on the reader's calendar, as a message selects on it ({@code today},
     *         {@code yesterday}, {@code older}): the time alone today ("14:02"), else the day with it
     */
    static @NonNull String recentDay(@NonNull Reader reader, @NonNull Instant at) {
        return RecentDay.of(reader, at).name().toLowerCase(Locale.ROOT);
    }

    /**
     * The viewer's language, for the words a row carries as text (so the list sorts and searches what it shows).
     *
     * @param reader the viewer as a message's moments are worded for, on their calendar
     */
    record Wording(@NonNull LocaleChain locales, @Nullable MessageResolver resolver, @NonNull Reader reader) {

        static @NonNull Wording of(@NonNull AccessContext access) {
            Conduit conduit = access.conduit();
            LocaleChain locales = conduit != null ? conduit.getLocales() : null;
            // A conduit that negotiated no language (a detached or test conduit) words the rows in the default one.
            return locales != null ? new Wording(locales, conduit.getMessageResolver(), access.getReader())
                : new Wording(LocaleChain.ofTags("en"), MessageResolvers.getDefault(), access.getReader());
        }

        @NonNull String say(@NonNull Microcopy copy) {
            return copy.resolve(this.locales, this.resolver);
        }

        /** @return the parts said one after the other ("3 live, 1 with a problem"), null when there are none */
        @Nullable String join(@NonNull List<Microcopy> parts) {
            if (parts.isEmpty()) {
                return null;
            }
            List<String> said = new ArrayList<>(parts.size());
            for (Microcopy part : parts) {
                said.add(this.say(part));
            }
            return String.join(", ", said);
        }
    }
}
