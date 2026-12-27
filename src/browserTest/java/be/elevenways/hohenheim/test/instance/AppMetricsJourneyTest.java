package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimStatsFunctions;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceStats;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.plumage.PlumageMicrocopy;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.generation.ModelGenerationModel;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.http.SessionCookies;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.microcopy.MicrocopyEndpoints;
import be.elevenways.zenit.microcopy.server.TranslationModel;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.options.WaitUntilState;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Stats tab of a running app (hh-usage, the part a server's page draws): every figure now in words -- processor
 * against the app's processor limit, memory against its cap, received and sent as a rate per second -- kept current by
 * the live channel, over graphs of what was kept.
 */
class AppMetricsJourneyTest extends HohenheimTestBase {

    private static final Duration WAIT = Duration.ofSeconds(15);

    private static int instanceId;
    private static String handle;

    @BeforeAll
    static void seed() {
        FakeNativeDaemons.register();
        int hostId = HostFixtures.admittedIncusHost("appmetrics-host");

        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "appmetrics-web");
        row.set(InstanceModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
        row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image", "cpu_limit", 2));
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        instanceId = row.get(InstanceModel.ID);

        new InstanceService().deploy(instanceId);
        handle = FakeNativeDaemons.handleOf(instanceId);
    }

    @AfterAll
    static void tearDown() {
        InstanceStats.shutdown();
        FakeNativeDaemons.resetStreams();
    }

    @Test
    void theStatsTabReadsEveryFigureNowInWordsAndKeepsThemLive(TestReporter reporter) throws Exception {
        List<InstanceStats.Sample> seen = new CopyOnWriteArrayList<>();
        InstanceStats.Subscription viewer = InstanceStats.subscribe(instanceId, seen::add);
        Duration offset = Now.offset();
        try {
            // 1. Three samples a second apart land in the hub's ring: the CPU delta is a full
            //    core of four, memory is 512 MiB of a 1 GiB cap, and both counters grow by 200
            //    bytes a second.
            FakeNativeDaemons.ScriptedStream stream = FakeNativeDaemons.STATS_STREAMS.get(handle);
            assertThat(stream).as("step 1: the hub opened the driver's stats lane").isNotNull();
            pushSpaced(stream, seen, 1, sample(1_000_000_000L, 10_000_000_000L, 300, 400));
            pushSpaced(stream, seen, 2, sample(1_100_000_000L, 10_400_000_000L, 500, 600));
            pushSpaced(stream, seen, 3, sample(1_200_000_000L, 10_800_000_000L, 700, 800));

            // 2. The tab draws the part: Processor, Memory and Network, each over its graph of the span. Nothing was
            //    kept of this app yet, so those graphs say so in words; the line that said the figures are live only
            //    is gone, and so are the sparklines of before.
            navigateToApp("/admin/instances/" + instanceId + "/page/stats");
            waitForHydration();
            assertThat(page.locator("[data-hh-usage-card]").count())
                .as("step 2: processor, memory and network; an app has no Disks card of the part").isEqualTo(3);
            assertThat(page.locator("[data-hh-usage-empty]").all().stream()
                .map(graph -> graph.getAttribute("data-hh-usage-empty")).toList())
                .as("step 2: the graphs of what was kept say it is nothing; the bytes the samples moved are counted")
                .containsExactly("processor", "memory");
            assertThat(page.locator("pl-sparkline, [data-stats-contract]").count())
                .as("step 2: no sparkline and no live-only line").isZero();

            // 3. Every figure now is in words: a full core is half of the 2-core limit, memory reads against its cap,
            //    and the counters read as a rate.
            assertThat(nowText("processor")).as("step 3: processor against the limit").isEqualTo("50%");
            assertThat(page.locator("[data-hh-usage-card='processor'] .hh-usage-now").textContent())
                .as("step 3: of the app's two cores").contains("of 2 cores");
            assertThat(nowText("memory")).as("step 3: memory in use").isEqualTo("512 MB");
            assertThat(page.locator("[data-hh-usage-card='memory'] .hh-usage-now").textContent())
                .as("step 3: of its cap").contains("in use of 1 GB");
            assertThat(nowText("received")).as("step 3: received per second").matches("\\d+ B/s");
            assertThat(nowText("sent")).as("step 3: sent per second").matches("\\d+ B/s");
            assertThat(nowText("free")).as("step 3: what is free of its cap").isEqualTo("512 MB");

            // 4. A sample arriving after the render updates the words through the live link: 200 KB more received
            //    reads as the rate between the two samples' own moments (the seconds between them include the page
            //    load), in the size words a rate takes. A push is the hub's frame on the link, no server render, so
            //    it validates and reads no translation: a word the page draws for the first time (a rate in KB/s) is
            //    the BROWSER's to fetch. Its key fetches are held at the wire, so every read before they are released
            //    is the push's own. The words this test expects are resolved only after that count: resolved outside
            //    a render they validate once per key they ask (the rate's message, the size and its unit word), and
            //    counted inside the window they read as the push's.
            Now.setOffset(Now.offset().plus(Duration.ofSeconds(1)));
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource());
            Predicate<String> keyFetch = url -> url.contains(MicrocopyEndpoints.FIND_RECORDS_BATCH.toUrl());
            List<Route> heldFetches = new CopyOnWriteArrayList<>();
            List<String> keyFetches = new CopyOnWriteArrayList<>();
            Consumer<Request> countFetches = request -> {
                if (keyFetch.test(request.url())) {
                    keyFetches.add(request.url());
                }
            };
            page.onRequest(countFetches);
            page.route(keyFetch, heldFetches::add);
            String shown = nowText("received");
            probe.reset();
            stream.push(sample(1_300_000_000L, 11_200_000_000L, 200_700, 1_000) + "\n");
            Poll.until("sample 4 reached the ring", WAIT, () -> seen.size() >= 4);
            page.waitForCondition(() -> !heldFetches.isEmpty() || !nowText("received").equals(shown),
                new Page.WaitForConditionOptions().setTimeout(WAIT.toMillis()));
            List<Integer> pushReads = List.of(probe.queriesAgainst(TranslationModel.MODEL_ID),
                probe.queriesAgainst(ModelGenerationModel.MODEL_ID));
            page.unroute(keyFetch);
            heldFetches.forEach(Route::resume);
            page.waitForCondition(() -> !nowText("received").isEmpty() && !nowText("received").equals(shown),
                new Page.WaitForConditionOptions().setTimeout(WAIT.toMillis()));
            List<Integer> fetchReads = List.of(probe.queriesAgainst(TranslationModel.MODEL_ID),
                probe.queriesAgainst(ModelGenerationModel.MODEL_ID));
            probe.reset();
            String expected = rateWords(seen.get(2), seen.get(3));
            List<Integer> expectationReads = List.of(probe.queriesAgainst(TranslationModel.MODEL_ID),
                probe.queriesAgainst(ModelGenerationModel.MODEL_ID));
            page.waitForFunction(
                "w => document.querySelector(\"[data-hh-usage-now='received']\").textContent.trim() === w",
                expected, new Page.WaitForFunctionOptions().setTimeout(WAIT.toMillis()));
            assertThat(nowText("received")).as("step 4: the received rate updated live").isEqualTo(expected)
                .endsWith(" KB/s");
            reporter.publishEntry(Map.of("push_reads", pushReads.toString(),
                "push_and_key_fetch_reads", fetchReads.toString(),
                "browser_key_fetches", String.valueOf(keyFetches.size()),
                "expected_words_reads", expectationReads.toString()));
            assertThat(pushReads).as("step 4: THE ASSERTION, a live push reads and validates no translation "
                + "(translations, generations; key fetches %s, the test's own expected words %s)",
                keyFetches.size(), expectationReads).containsExactly(0, 0);

            // 4b. A second sample in the same units, a faster rate: the page holds every word it draws, so neither the
            //     push nor the browser reads a translation.
            Now.setOffset(Now.offset().plus(Duration.ofSeconds(1)));
            keyFetches.clear();
            probe.reset();
            stream.push(sample(1_400_000_000L, 11_600_000_000L, 500_700, 1_200) + "\n");
            Poll.until("sample 5 reached the ring", WAIT, () -> seen.size() >= 5);
            page.waitForCondition(() -> !nowText("received").isEmpty() && !nowText("received").equals(expected),
                new Page.WaitForConditionOptions().setTimeout(WAIT.toMillis()));
            List<Integer> warmReads = List.of(probe.queriesAgainst(TranslationModel.MODEL_ID),
                probe.queriesAgainst(ModelGenerationModel.MODEL_ID), keyFetches.size());
            page.offRequest(countFetches);
            String again = rateWords(seen.get(3), seen.get(4));
            assertThat(nowText("received")).as("step 4b: the rate updated again").isEqualTo(again);
            assertThat(warmReads).as("step 4b: a push in words the page holds reads no translation, validates none "
                + "and fetches no key").containsExactly(0, 0, 0);
        } finally {
            viewer.close();
            Now.setOffset(offset);
        }
    }

    @Test
    void theOverviewOpensTheFeedWhileItIsViewedAndReadsMemoryAndCpu() throws Exception {
        InstanceStats.shutdown();
        FakeNativeDaemons.resetStreams();
        Duration offset = Now.offset();
        try {
            // 1. Nobody has the Metrics tab open. Viewing the overview is itself a viewer of the live feed: the hub
            //    opens the driver's stats lane for it, and until the first reading the gauges say they wait.
            navigateToApp("/admin/instances/" + instanceId + "/page/overview");
            waitForHydration();
            Poll.until("step 1: the overview holds the hub's feed", WAIT,
                () -> InstanceStats.viewers(instanceId) == 1 && FakeNativeDaemons.STATS_STREAMS.get(handle) != null);
            assertThat(gaugeText("memory")).as("step 1: memory waits for its first reading, in words")
                .contains("Waiting for its first live reading.");

            // 2. Two readings a second apart: memory is measured against its cap, and CPU is the window between them,
            //    a full core of four.
            FakeNativeDaemons.ScriptedStream stream = FakeNativeDaemons.STATS_STREAMS.get(handle);
            pushHeld(stream, 1, sample(1_000_000_000L, 10_000_000_000L, 300, 400));
            pushHeld(stream, 2, sample(1_100_000_000L, 10_400_000_000L, 500, 600));
            awaitGauge("step 2: the memory gauge reads the live sample", "memory", "512 MB", "1 GB");
            awaitGauge("step 2: the CPU gauge reads the window", "cpu", "100%", "4 cores");
            Object gap = page.evaluate("() => document.querySelector(\"[data-live-gauge='cpu'] .widget-usage\")"
                + ".getBoundingClientRect().top - document.querySelector(\"[data-live-gauge='memory'] .widget-usage\")"
                + ".getBoundingClientRect().bottom");
            assertThat(((Number) gap).doubleValue())
                .as("step 2: the CPU gauge keeps apart from the memory gauge above it, as gauges in a card do")
                .isGreaterThanOrEqualTo(16.0);

            // 3. Leaving the overview releases the feed: no viewer is left, so the daemon stream closes.
            navigateToApp("/admin/instances");
            waitForHydration();
            Poll.until("step 3: nobody holds the feed once the overview is left", WAIT,
                () -> InstanceStats.viewers(instanceId) == 0);
        } finally {
            Now.setOffset(offset);
            // Whatever step stopped, no live link or hub session outlives this test.
            navigateToApp("/admin");
            InstanceStats.shutdown();
        }
    }

    /**
     * A Stats tab whose live link opens only after a sample arrived still reads that sample: the hub hands a new link
     * the readings it holds, and the page folds only those newer than its seed. The app has no processor limit here,
     * as most have none: its processor reads as a share of one core.
     */
    @Test
    void aTabWhoseLinkOpensAfterASampleReadsIt() throws Exception {
        InstanceStats.shutdown();
        FakeNativeDaemons.resetStreams();
        List<InstanceStats.Sample> seen = new CopyOnWriteArrayList<>();
        InstanceStats.Subscription viewer = InstanceStats.subscribe(instanceId, seen::add);
        Duration offset = Now.offset();
        limitProcessor(null);
        List<Route> held = new CopyOnWriteArrayList<>();
        Predicate<String> bundle = url -> url.contains("/cms.js");
        try {
            // 1. Three samples land in the hub's ring before the tab is opened.
            FakeNativeDaemons.ScriptedStream stream = FakeNativeDaemons.STATS_STREAMS.get(handle);
            pushSpaced(stream, seen, 1, sample(1_000_000_000L, 10_000_000_000L, 300, 400));
            pushSpaced(stream, seen, 2, sample(1_100_000_000L, 10_400_000_000L, 500, 600));
            pushSpaced(stream, seen, 3, sample(1_200_000_000L, 10_800_000_000L, 700, 800));

            // 2. The tab renders from the ring, but its bundle is held at the wire, so no element of it has opened
            //    its live link: the hub's one viewer is this test's own.
            page.route(bundle, held::add);
            page.context().addCookies(List.of(new Cookie(SessionCookies.name(), sessionToken)
                .setDomain("localhost").setPath("/")));
            page.navigate(baseUrl() + "/admin/instances/" + instanceId + "/page/stats",
                new Page.NavigateOptions().setWaitUntil(WaitUntilState.COMMIT));
            page.waitForCondition(() -> held.size() == 1);
            assertThat(InstanceStats.viewers(instanceId)).as("step 2: the page holds no link yet").isEqualTo(1);

            // 3. A fourth sample arrives while the page has no link to hear it on.
            pushSpaced(stream, seen, 4, sample(1_300_000_000L, 11_200_000_000L, 200_700, 1_000));

            // 4. THE ASSERTION: the bundle is released, the link opens after the sample, and the page still reads it.
            held.get(0).resume();
            page.unroute(bundle);
            waitForHydration();
            String expected = rateWords(seen.get(2), seen.get(3));
            Poll.until("step 4: the late link read the sample it missed (" + expected + ")", WAIT,
                () -> nowText("received").equals(expected));
            assertThat(nowText("processor")).as("step 4: THE ASSERTION, a full core of an app without a limit")
                .isEqualTo("100%");
        } finally {
            viewer.close();
            Now.setOffset(offset);
            limitProcessor(2);
            navigateToApp("/admin");
            InstanceStats.shutdown();
        }
    }

    /**
     * A viewer attaching while the hub fans a new sample out receives that sample exactly once, after the readings
     * the hub replayed to it: no reading falls between the replay and the live feed.
     */
    @Test
    void aViewerAttachingWhileASampleFansOutReceivesItExactlyOnce() throws Exception {
        InstanceStats.shutdown();
        FakeNativeDaemons.resetStreams();
        List<InstanceStats.Sample> first = new CopyOnWriteArrayList<>();
        InstanceStats.Subscription firstViewer = InstanceStats.subscribe(instanceId, first::add);
        InstanceStats.Subscription lateViewer = null;
        Duration offset = Now.offset();
        try {
            // 1. Two samples are held in the ring.
            FakeNativeDaemons.ScriptedStream stream = FakeNativeDaemons.STATS_STREAMS.get(handle);
            pushSpaced(stream, first, 1, sample(1_000_000_000L, 10_000_000_000L, 300, 400));
            pushSpaced(stream, first, 2, sample(1_100_000_000L, 10_400_000_000L, 500, 600));

            // 2. A second viewer attaches, and while the hub hands it the readings it holds the third sample is read:
            //    the hub either fans it out at once or holds it until the replay is done.
            List<InstanceStats.Sample> late = new CopyOnWriteArrayList<>();
            AtomicBoolean interleaved = new AtomicBoolean();
            lateViewer = InstanceStats.subscribe(instanceId, sample -> {
                if (interleaved.compareAndSet(false, true)) {
                    Now.setOffset(Now.offset().plus(Duration.ofSeconds(1)));
                    stream.push(sample(1_200_000_000L, 10_800_000_000L, 700, 800) + "\n");
                    Poll.until("step 2: the third sample was fanned out or waits for the replay", WAIT,
                        () -> first.size() >= 3 || pumpWaitsOnTheHub());
                }
                late.add(sample);
            });

            // 3. THE ASSERTION: the late viewer holds every reading, the third exactly once and last.
            Poll.until("step 3: the late viewer received the third sample", WAIT, () -> late.size() >= 3);
            assertThat(late.stream().map(InstanceStats.Sample::rxBytes).toList())
                .as("step 3: replayed readings, then the live one, each once").containsExactly(300L, 500L, 700L);
        } finally {
            if (lateViewer != null) {
                lateViewer.close();
            }
            firstViewer.close();
            Now.setOffset(offset);
            InstanceStats.shutdown();
        }
    }

    /** The words the page says for the received rate between two samples, from their own moments. */
    private static String rateWords(InstanceStats.Sample before, InstanceStats.Sample after) {
        Long rate = HohenheimStatsFunctions.rate(before.toMap(), after.toMap(), "rx");
        assertThat(rate).as("two samples a moment apart have a rate").isNotNull();
        return PlumageMicrocopy.mc("bytes_per_second").withArg("value", rate)
            .resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver());
    }

    /** Gives the app a processor limit in cores, null for none; its page reads it with each render. */
    private static void limitProcessor(@Nullable Integer cores) {
        Row row = Objects.requireNonNull(Models.get(InstanceModel.class).findById(instanceId));
        row.set(InstanceModel.SETTINGS, cores == null ? Map.of("image", "fake/image")
            : Map.of("image", "fake/image", "cpu_limit", cores));
        Models.get(InstanceModel.class).save(row);
    }

    /** @return whether the hub's stream pump is blocked on its session, waiting to record what it read */
    private static boolean pumpWaitsOnTheHub() {
        for (Map.Entry<Thread, StackTraceElement[]> thread : Thread.getAllStackTraces().entrySet()) {
            if (thread.getKey().getState() == Thread.State.BLOCKED && Arrays.stream(thread.getValue())
                    .anyMatch(frame -> frame.getClassName().endsWith("InstanceStats$Session")
                        && frame.getMethodName().equals("pump"))) {
                return true;
            }
        }
        return false;
    }

    /** Waits until the gauge reads every expected part, failing with what it does read. */
    private void awaitGauge(String step, String metric, String... parts) throws Exception {
        try {
            Poll.until(step, WAIT, () -> List.of(parts).stream().allMatch(gaugeText(metric)::contains));
        } catch (AssertionError timeout) {
            throw new AssertionError(step + ": the gauge reads \"" + gaugeText(metric) + "\"", timeout);
        }
    }

    /** Advances the clock a second, then pushes one sample and waits until the hub holds it. */
    private static void pushHeld(FakeNativeDaemons.ScriptedStream stream, int count, String sample) throws Exception {
        Now.setOffset(Now.offset().plus(Duration.ofSeconds(1)));
        stream.push(sample + "\n");
        Poll.until("sample " + count + " reached the ring", WAIT,
            () -> InstanceStats.history(instanceId).size() >= count);
    }

    private String gaugeText(String metric) {
        return page.locator("[data-live-gauge='" + metric + "']").textContent().trim();
    }

    /** Advances the clock a second, then pushes one sample and waits until the hub decoded it. */
    private static void pushSpaced(FakeNativeDaemons.ScriptedStream stream, List<InstanceStats.Sample> seen,
                                   int count, String sample) throws Exception {
        Now.setOffset(Now.offset().plus(Duration.ofSeconds(1)));
        stream.push(sample + "\n");
        Poll.until("sample " + count + " reached the ring", WAIT, () -> seen.size() >= count);
    }

    private String nowText(String metric) {
        return page.locator("[data-hh-usage-now='" + metric + "']").textContent().trim();
    }

    /** One docker-shaped stats object; every number the decode reads is declared here. */
    private static String sample(long cpuUsage, long systemUsage, long rx, long tx) {
        return "{\"cpu_stats\":{\"cpu_usage\":{\"total_usage\":" + cpuUsage + "},"
            + "\"system_cpu_usage\":" + systemUsage + ",\"online_cpus\":4},"
            + "\"memory_stats\":{\"usage\":536870912,\"limit\":1073741824},"
            + "\"networks\":{\"eth0\":{\"rx_bytes\":" + rx + ",\"tx_bytes\":" + tx + "}}}";
    }
}
