package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimChannels;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimStatsFunctions;
import be.elevenways.hohenheim.host.ServerGlassView;
import be.elevenways.hohenheim.host.WorkloadView;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.InstanceStats;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.traffic.UsageView;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.wording.ByteBase;
import be.elevenways.protoblast.common.i18n.wording.ByteShare;
import be.elevenways.protoblast.common.i18n.wording.Reader;
import be.elevenways.protoblast.common.i18n.wording.Wording;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.channel.ChannelHandler;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.peer.RelayedChannels;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.FakeChannelLink;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.FixtureRows.application;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A server's page (board FO158): the part at its top saying what the server does now and over the chosen span
 * (UsageScreens, hh-usage), then its Apps with what each uses now beside what it reserved. An empty server says it has
 * no reading in words; a busy one draws its figures, facts, disks and the apps in its graphs; the page and its Apps
 * list read flat as apps grow; and the part's figures move by the server's own live link.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class ServerPageJourneyTest extends HohenheimHttpTestBase {

    private static final long GIB = 1024L * 1024 * 1024;
    private static final LocaleChain EN = LocaleChain.ofTags("en");
    private static final Duration WAIT = Duration.ofSeconds(20);

    @Test
    void aServersPageSaysWhatItDoesNowAndOverTimeAndReadsFlatAsAppsGrow() throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        try {
            TrafficFixtures.countUnder(cleanUp, "page-" + tag);
            int server = HostFixtures.admittedDockerHost("page-" + tag, 16_384);
            cleanUp.push(() -> HostFixtures.remove(server));
            // The sweep forgets a server it no longer reads; a removed fixture's id may be the next class's server.
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            // An ssh server without its target: the minute sampler of this test server never reads it itself.
            Row row = Models.get(HostModel.class).findById(server);
            row.set(HostModel.MODE, HostModel.MODE_SSH);
            Models.get(HostModel.class).save(row);
            String page = "/admin/" + HohenheimSlugs.HOSTS + "/" + server + "/page/overview";

            // 1. Nothing was read of the server yet: the part draws its four cards, each figure now says it has no
            //    reading, each graph and the Disks card say nothing was kept, and the header says no running since.
            //    The memory left the folded facts table; the Apps card says, once, that the server runs no apps yet.
            String empty = adminGet(page).body();
            assertThat(count(empty, "data-hh-usage-card=\"")).as("step 1: processor, memory, network and disks")
                .isEqualTo(4);
            assertThat(texts(empty, "data-hh-usage-now=\"[a-z]+\"[^>]*>(.*?)</span>"))
                .as("step 1: no figure now, in words").containsExactly("No reading", "No reading", "No reading");
            assertThat(empty).as("step 1: each graph says the span kept nothing")
                .contains("data-hh-usage-empty=\"processor\"").contains("data-hh-usage-empty=\"memory\"")
                .contains("data-hh-usage-empty=\"network\"").contains("Nothing was kept in this span.")
                .as("step 1: and the Disks card has no disk").contains("data-hh-usage-empty=\"disks\"")
                .as("step 1: no running since without a reading").doesNotContain("running since")
                .as("step 1: the memory is no fact row").doesNotContain("data-fact=\"mem_total\"");
            assertThat(texts(empty, "data-hh-apps-reserved[^>]*>(.*?)</pl-section-header-lead>")).singleElement()
                .as("step 1: no apps yet, beside the Apps heading, nothing about reserved memory")
                .isEqualTo("This server runs no apps yet.");

            // 2. Two minutes are read (a first only sets the counters' baseline), and two apps on it are swept: one
            //    busy, one big. The page reads them as of now.
            int busy = onServer(application(cleanUp, "page-busy-" + tag), server);
            int big = onServer(application(cleanUp, "page-big-" + tag), server);
            Instant first = Now.instant().minus(Duration.ofMinutes(3));
            Instant second = first.plus(Duration.ofMinutes(1));
            UsageCounting.observe(server, Objects.requireNonNull(HostReadings.parse(HostFixtures.minuteOutput(1_000,
                500, 8_000, 200, 8_192_000, 1_000_000, 500_000, "86400.55"))), first);
            HostReadings.Usage usage = UsageCounting.observe(server, Objects.requireNonNull(HostReadings.parse(
                HostFixtures.minuteOutput(1_200, 600, 8_840, 260, 7_168_000, 7_000_000, 1_100_000, "86460.55"))),
                second);
            row = Models.get(HostModel.class).findById(server);
            HostReadings.record(row, usage);
            Models.get(HostModel.class).save(row);
            sweep(first, Map.of(busy, 1.0, big, 0.5), Map.of(busy, GIB, big, 4 * GIB));
            sweep(second, Map.of(busy, 1.0, big, 0.5), Map.of(busy, 3 * GIB, big, 4 * GIB));
            String busyPage = adminGet(page).body();

            // 2a. The header says since when it runs; the figures now are the last minute's: one core of four busy,
            //     memory in use of its total, and its bytes a second in and out.
            assertThat(busyPage).as("step 2a: running since its boot, a day ago, its day in digits year first (board"
                + " FO158 screen 2)").containsPattern("running since \\d{4}-\\d{2}-\\d{2}, 1 day");
            assertThat(texts(busyPage, "data-hh-traffic-span[^>]*>(.*?)</span>")).as("step 2a: the span in digits")
                .singleElement().asString()
                .matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2} to \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}");
            assertThat(nowText(busyPage, "processor")).as("step 2a: one core of four").isEqualTo("25%");
            assertThat(busyPage).as("step 2a: of its cores").contains("of 4 cores");
            assertThat(nowText(busyPage, "memory")).as("step 2a: memory in use").isEqualTo(size(usage.usedBytes()));
            assertThat(busyPage).as("step 2a: of its total").contains("in use of " + size(usage.totalBytes()));
            assertThat(nowText(busyPage, "received")).as("step 2a: bytes a second in").isEqualTo(size(100_000) + "/s");
            assertThat(nowText(busyPage, "free")).as("step 2a: what is free of it")
                .isEqualTo(size(usage.totalBytes() - usage.usedBytes()));

            // 2b. Under the graphs, its facts: temperature, waiting for a disk, swap, and the cache Free includes.
            assertThat(factText(busyPage, "temperature")).as("step 2b: its processor's temperature")
                .contains("45 degrees");
            assertThat(factText(busyPage, "waiting_disk")).as("step 2b: waiting for a disk, of the last minute")
                .contains("Waiting for a disk").contains("7% of the last minute");
            assertThat(factText(busyPage, "swap")).as("step 2b: swap in use")
                .contains(share(usage.swapUsedBytes(), usage.swapTotalBytes()));
            assertThat(busyPage).as("step 2b: free includes the disk cache")
                .contains("Free includes " + size(usage.cacheBytes()) + " of disk cache.");

            // 2c. The graphs draw the span: the processor's stacks each app by its name, the server itself last, on top
            //     of them (board FO158 screen 2).
            String processorGraph = between(busyPage, "data-hh-usage-graph=\"processor\"", "</pl-chart>");
            assertThat(processorGraph).as("step 2c: each app by name, and the server itself")
                .contains("page-busy-" + tag).contains("page-big-" + tag).contains("page-" + tag + " itself");
            assertThat(processorGraph.lastIndexOf("page-" + tag + " itself"))
                .as("step 2c: the server itself drawn after every app, so it stacks on top")
                .isGreaterThan(processorGraph.lastIndexOf("page-busy-" + tag))
                .isGreaterThan(processorGraph.lastIndexOf("page-big-" + tag));
            assertThat(busyPage).as("step 2c: memory and network draw too")
                .contains("data-hh-usage-graph=\"memory\"").contains("data-hh-usage-graph=\"network\"");

            // 2d. Its disks, each how full now: the root named System, another by its mount.
            assertThat(texts(busyPage, "data-hh-usage-disk=\"/\"[^>]*>(.*?)</pl-usage-bar>")).singleElement()
                .asString().contains("System").contains(share(40_000_000_000L, 100_000_000_000L));
            assertThat(busyPage).as("step 2d: the second filesystem").contains("data-hh-usage-disk=\"/srv/my data\"");

            // 2e. The Apps list: each app by its kind, then what each uses now beside what it reserved, its last
            //     minute of the server's cores.
            assertThat(texts(busyPage, "data-hh-app-kind[^>]*>(.*?)</pl-table-cell>"))
                .as("step 2e: each by its kind, as the board's Kind column").containsExactly("Application",
                    "Application");
            assertThat(texts(busyPage, "data-hh-app-processor[^>]*>(.*?)</pl-table-cell>"))
                .as("step 2e: processor of the server's four cores").containsExactlyInAnyOrder("25%", "13%");
            assertThat(texts(busyPage, "data-hh-app-memory[^>]*>(.*?)</pl-table-cell>"))
                .as("step 2e: memory in use").containsExactlyInAnyOrder(size(3 * GIB), size(4 * GIB));

            // 3. THE ASSERTION of reads: the page's parts and its Apps list read flat as apps grow, three more apps
            //    on the server, each swept.
            AccessContext operator = TenantConduits.operator();
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource());
            List<DatasourceProbe.Statements> pages = new ArrayList<>();
            List<DatasourceProbe.Statements> lists = new ArrayList<>();
            for (int round = 0; round < 2; round++) {
                for (int more = 0; round == 1 && more < 3; more++) {
                    int added = onServer(application(cleanUp, "page-more-" + more + "-" + tag), server);
                    sweep(second, Map.of(added, 0.25), Map.of(added, GIB));
                }
                Row read = Models.get(HostModel.class).findById(server);
                // The part as the page builds it, for the span the page opens on.
                Runnable wholePage = () -> UsageScreens.server(read, operator,
                    CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, server, RecordOverview.SLUG),
                    new TrafficScreens.Asked(TrafficReads.windowOf(null), null));
                Runnable appsList = () -> HostOverviewState.workloadsOf(HohenheimSlugs.ADMIN, server, 4);
                wholePage.run();
                try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                    pages.add(probe.statementsOf(wholePage));
                    lists.add(probe.statementsOf(appsList));
                }
            }
            pages.get(0).requireFlat(pages.get(1), "step 3: THE ASSERTION, the server's part reads flat as apps grow");
            lists.get(0).requireFlat(lists.get(1), "step 3: and its Apps list");
            assertThat(HostOverviewState.workloadsOf(HohenheimSlugs.ADMIN, server, 4)).as("step 3: five apps listed")
                .hasSize(5);

            // 3b. An application made of releases reads as the release serving it, its own record never running: on the
            //     Apps list its badge says Running, and the glass names the app once, never its release beside it.
            int served = onServer(application(cleanUp, "page-served-" + tag), server);
            InstanceModel instances = Models.get(InstanceModel.class);
            int[] release = new int[1];
            ApplicationReleases.inScopeUnchecked(served, () -> {
                Row serving = instances.createEmptyRow();
                serving.set(InstanceModel.NAME, "page-release-" + tag);
                serving.set(InstanceModel.KIND, "hohenheim:release");
                serving.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine")));
                serving.set(InstanceModel.HOST_ID, server);
                serving.set(InstanceModel.RUNTIME_ROLE, InstanceModel.ROLE_SERVING);
                instances.save(serving);
                release[0] = serving.get(InstanceModel.ID);
            });
            try {
                instances.find().where(InstanceModel.ID.eq(release[0]))
                    .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).bypassBehaviours().updateAll();
                WorkloadView listed = HostOverviewState.workloadsOf(HohenheimSlugs.ADMIN, server, 4).stream()
                    .filter(app -> ("page-served-" + tag).equals(app.name())).findFirst().orElseThrow();
                assertThat(Objects.requireNonNull(listed.status()).key()).as("step 3b: the app's badge")
                    .isEqualTo(InstanceModel.STATUS_RUNNING);
                List<ServerGlassView.App> glass = ServerGlass.of(Objects.requireNonNull(
                    Models.get(HostModel.class).findById(server)), operator).apps();
                assertThat(glass).as("step 3b: the glass names the app once").extracting(ServerGlassView.App::name)
                    .containsOnlyOnce("page-served-" + tag).doesNotContain("page-release-" + tag);
                assertThat(glass).as("step 3b: and never says it was not started")
                    .filteredOn(app -> ("page-served-" + tag).equals(app.name())).singleElement()
                    .satisfies(app -> assertThat(app.state()).isNotEqualTo("not started yet"));
            } finally {
                ApplicationReleases.inScopeUnchecked(served, () -> HardDeletes.byId(instances, release[0]));
            }

            // 4. A stopped app supplied no samples. The bars still sum to the server's readings, without
            //    claiming that everything outside the measured apps belongs to the server itself.
            onServer(application(cleanUp, "page-stopped-" + tag), server);
            // Both stores tick independently and put late samples in their open minute. Give this sweep
            // the next whole minute so none of the earlier apps can share it, even after a tick.
            Instant third = Now.instant().truncatedTo(ChronoUnit.MINUTES).plus(Duration.ofMinutes(1));
            HostReadings.Usage latest = UsageCounting.observe(server, Objects.requireNonNull(HostReadings.parse(
                HostFixtures.minuteOutput(1_400, 700, 9_680, 320, 7_168_000, 7_000_000, 1_100_000, "86520.55"))),
                third);
            sweep(third, Map.of(busy, 0.25), Map.of(busy, GIB));
            UsageView view = UsageScreens.server(row, operator,
                CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, server, RecordOverview.SLUG),
                new TrafficScreens.Asked(TrafficReads.windowOf("hour"), third.plus(Duration.ofMinutes(1))));
            for (UsageView.Graph graph : List.of(view.processor(), view.memory())) {
                var unassigned = graph.series().getLast();
                assertThat(unassigned.key()).as("step 4: " + graph.key()).isEqualTo(UsageScreens.UNATTRIBUTED);
                int step = unassigned.points().size() - 1;
                double total = graph == view.processor() ? 25d : (double) latest.usedBytes();
                double measuredApp = graph == view.processor() ? 6.25d : (double) GIB;
                assertThat(graph.series().stream().filter(series -> series.key().equals(HohenheimTraffic.appSource(busy)))
                    .findFirst().orElseThrow().points().get(step).y()).as("step 4: the measured app's share")
                    .isEqualTo(measuredApp);
                assertThat(unassigned.points().get(step).y()).as("step 4: only the missing share")
                    .isEqualTo(total - measuredApp);
                double drawn = graph.series().stream().map(series -> series.points().get(step).y())
                    .filter(Objects::nonNull).mapToDouble(Double::doubleValue).sum();
                assertThat(drawn).as("step 4: measured total once")
                    .isEqualTo(total);
                assertThat(graph.series().stream().filter(series -> series.key().equals(UsageScreens.ITSELF))
                    .findFirst().orElseThrow().points().get(step).y()).as("step 4: attribution unknown").isNull();
            }
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
        }
    }

    /**
     * The part's figures move by the server's own live link: the hub reads the server it runs on every two seconds
     * for whoever watches, an administrator's link carries the readings, anyone else is refused before anything is
     * read, and the last viewer leaving releases it. A read the server misses tells its viewers the figures stopped
     * and is read again; a stream that fails ends its session cleanly, and the next viewer starts a fresh one.
     */
    @Test
    void theServersLiveLinkCarriesItsOwnReadingsToAnAdministratorOnly() throws Exception {
        int server = HostFixtures.admittedDockerHost("page-live-" + McpCalls.letters(), 16_384);
        List<InstanceStats.Sample> seen = new CopyOnWriteArrayList<>();
        FakeChannelLink<Object, Object> link = new FakeChannelLink<>(HohenheimChannels.SERVER_STATS, "page-live")
            .principal(TenantConduits.operator().principal());
        ChannelHandler<Object, Object> handler = RelayedChannels.handler(link);
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        try {
            // 1. A viewer of the hub's server session: the machine it runs on is read, its memory and its cores.
            InstanceStats.Subscription viewer = InstanceStats.subscribeServer(server, seen::add);
            try {
                Poll.until("step 1: the server was read", WAIT, () -> !seen.isEmpty());
                InstanceStats.Sample sample = seen.getFirst();
                assertThat(sample.memoryLimit()).as("step 1: its memory's total").isPositive();
                assertThat(sample.memoryBytes()).as("step 1: and what is in use of it").isPositive()
                    .isLessThanOrEqualTo(sample.memoryLimit());
                assertThat(sample.cores()).as("step 1: its cores").isPositive();
                assertThat(InstanceStats.serverViewers(server)).as("step 1: one viewer").isEqualTo(1);

                // 2. An administrator's link opens on the same session and carries its readings as the wire shape.
                handler.onOpen(String.valueOf(server));
                Object frame = link.awaitSubmitted(each -> each instanceof Map<?, ?>, 1, WAIT).getFirst();
                assertThat(((Map<?, ?>) frame).get(HohenheimStatsFunctions.Metric.MEMORY.key()))
                    .as("step 2: the link carries the memory reading").isNotNull();
                assertThat(InstanceStats.serverViewers(server)).as("step 2: two viewers, one session").isEqualTo(2);
            } finally {
                viewer.close();
            }

            // 3. Someone who is no administrator is refused before anything is read for them.
            UUID stranger = UUID.randomUUID();
            assertThrows(DomainRefusal.class, () -> RelayedChannels.handler(
                new FakeChannelLink<>(HohenheimChannels.SERVER_STATS, "page-stranger")
                    .principal(new UserPrincipal(stranger, "Page stranger"))).onOpen(String.valueOf(server)));
            assertThat(InstanceStats.serverViewers(server)).as("step 3: still the administrator's one").isEqualTo(1);

            // 4. The administrator leaves: no viewer is left of the session.
            link.close();
            handler.onClose();
            Poll.until("step 4: the session holds no viewer", WAIT, () -> InstanceStats.serverViewers(server) == 0);

            // 5. The server misses one read (its shell answers nothing once): the viewer is told its figures stopped,
            //    in the frame the page folds to "No reading", and the feed reads on at its pace on the same session.
            HostShell.Shells real = HostShell.SHELLS.require();
            AtomicReference<String> trouble = new AtomicReference<>("");
            HostShell.SHELLS.install(row -> row == null || !Objects.equals(row.get(HostModel.ID), server)
                ? real.of(row) : (script, timeoutSeconds) -> switch (trouble.getAndUpdate(
                    now -> now.equals("miss") ? "" : now)) {
                    case "miss" -> new HostShell.Result(124, "");
                    case "fail" -> throw new IllegalStateException("The shell broke");
                    default -> real.of(row).run(script, timeoutSeconds);
                });
            List<Map<String, Object>> frames = new CopyOnWriteArrayList<>();
            InstanceStats.Subscription watcher = InstanceStats.subscribeServer(server,
                InstanceStats.Viewer.ofFrames(frames::add));
            try {
                Poll.until("step 5: a first reading", WAIT, () -> !frames.isEmpty());
                int before = frames.size();
                trouble.set("miss");
                Poll.until("step 5: the viewer is told the figures stopped", WAIT,
                    () -> firstUnread(frames, before) >= 0);
                int told = firstUnread(frames, before);
                assertThat(HohenheimStatsFunctions.now(frames.get(told - 1), frames.get(told),
                    new UsageView.Now(25L, false, GIB, 4 * GIB, 10L, 10L), 4d, true)).as("step 5: the page's fold of "
                    + "that frame knows nothing now, which it says as No reading").isEqualTo(UsageView.Now.NONE);
                Poll.until("step 5: the feed reads on after the miss", WAIT,
                    () -> frames.size() > told + 1 && !unread(frames.getLast()));
                assertThat(InstanceStats.serverViewers(server)).as("step 5: on the same session").isEqualTo(1);

                // 6. The stream fails (its shell throws): the session ends cleanly, its viewer told the figures
                //    stopped and the session gone from the hub.
                trouble.set("fail");
                int failedFrom = frames.size();
                Poll.until("step 6: the session ended", WAIT, () -> InstanceStats.serverViewers(server) == 0);
                assertThat(firstUnread(frames, failedFrom)).as("step 6: its viewer was told").isNotNegative();
            } finally {
                watcher.close();
            }

            // 7. The next viewer starts a fresh session, which reads the server again.
            trouble.set("");
            List<InstanceStats.Sample> fresh = new CopyOnWriteArrayList<>();
            InstanceStats.Subscription again = InstanceStats.subscribeServer(server, fresh::add);
            try {
                Poll.until("step 7: a fresh session reads the server", WAIT, () -> !fresh.isEmpty());
                assertThat(InstanceStats.serverViewers(server)).as("step 7: its one viewer").isEqualTo(1);
            } finally {
                again.close();
            }
        } finally {
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            InstanceStats.shutdown();
            HostFixtures.remove(server);
        }
    }

    /** @return the index of the first frame from {@code from} on saying the figures stopped, -1 for none */
    private static int firstUnread(List<Map<String, Object>> frames, int from) {
        for (int i = from; i < frames.size(); i++) {
            if (unread(frames.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private static boolean unread(Map<String, Object> frame) {
        return Boolean.TRUE.equals(frame.get(HohenheimStatsFunctions.UNREAD_KEY));
    }

    /** Sweeps the apps' minute: each app's processor (cores busy) and memory in use. */
    private static void sweep(Instant at, Map<Integer, Double> cores, Map<Integer, Long> memory) {
        UsageCounting.AppSweep sweep = new UsageCounting.AppSweep();
        for (Map.Entry<Integer, Double> app : cores.entrySet()) {
            sweep.workload(app.getKey(), app.getValue(), memory.get(app.getKey()));
        }
        sweep.count(at);
    }

    /** @return the app, moved onto the server */
    private static int onServer(int app, int server) {
        Row row = Models.get(InstanceModel.class).findById(app);
        row.set(InstanceModel.HOST_ID, server);
        Models.get(InstanceModel.class).save(row);
        return app;
    }

    private static String nowText(String page, String metric) {
        return texts(page, "data-hh-usage-now=\"" + metric + "\"[^>]*>(.*?)</span>").getFirst();
    }

    /** @return the words from a fact on, to the end of its row of facts */
    private static String factText(String page, String fact) {
        return between(page, "data-hh-usage-fact=\"" + fact + "\"", "</div>").replaceAll("<[^>]*>", " ")
            .replaceAll("\\s+", " ");
    }

    /** @return the markup from the first occurrence of the start up to the next end after it */
    private static String between(String markup, String start, String end) {
        int from = markup.indexOf(start);
        assertThat(from).as("the page holds " + start).isNotNegative();
        int to = markup.indexOf(end, from);
        return markup.substring(from, to < 0 ? markup.length() : to);
    }

    private static int count(String markup, String needle) {
        return markup.split(Pattern.quote(needle), -1).length - 1;
    }

    private static String size(long bytes) {
        return Wording.bytes(Reader.of(EN, Zenit.getMessageResolver()), bytes, Zenit.getMessageResolver());
    }

    /** @return a part of a size beside its whole, worded in English in the whole's unit */
    private static String share(long part, long whole) {
        return Wording.bytes(Reader.of(EN, Zenit.getMessageResolver()), new ByteShare(part, whole), ByteBase.BINARY,
            Zenit.getMessageResolver());
    }

    /** @return the text of every first group of the pattern in the markup, tags and edge whitespace dropped */
    private static List<String> texts(String markup, String regex) {
        List<String> found = new ArrayList<>();
        Matcher matcher = Pattern.compile(regex, Pattern.DOTALL).matcher(markup);
        while (matcher.find()) {
            found.add(matcher.group(1).replaceAll("<[^>]*>", "").trim());
        }
        return found;
    }
}
