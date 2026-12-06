package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.server.traffic.UsageLevel;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.server.LevelTotals;
import be.elevenways.zenit.traffic.server.TrafficQuery;
import be.elevenways.zenit.traffic.server.TrafficTotals;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

import static be.elevenways.hohenheim.test.FixtureRows.application;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a server and its apps did, from one minute's reading of the server's kernel to an assistant's answer: the
 * reading parses, two of them turn into kept levels (processor as cores busy, memory, bytes, filesystems), the apps'
 * sweeps rank them, and usage_read and the server's read lines answer through the real MCP endpoint, refusing an
 * argument the subject does not take and a customer the server.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class ServerUsageJourneyTest extends HohenheimHttpTestBase {

    private static final long GIB = 1024L * 1024 * 1024;

    @Test
    void aServersMinuteReadingsBecomeLevelsThatAToolAndItsReadLinesAnswer() throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        try {
            TrafficFixtures.countUnder(cleanUp, "usage-" + tag);
            int server = HostFixtures.admittedDockerHost("usage-" + tag, 16_384);
            cleanUp.push(() -> HostFixtures.remove(server));
            // An ssh server without its target: the minute sampler of this test server never reads it itself.
            Row row = Models.get(HostModel.class).findById(server);
            row.set(HostModel.MODE, HostModel.MODE_SSH);
            Models.get(HostModel.class).save(row);
            int busy = onServer(application(cleanUp, "usage-busy-" + tag), server);
            int big = onServer(application(cleanUp, "usage-big-" + tag), server);
            Instant first = Now.instant().minus(Duration.ofMinutes(3));
            Instant second = first.plus(Duration.ofMinutes(1));

            // 1. One minute's output parses into its parts: the processor's counters and cores, the 5-minute load,
            //    the waiting shares, memory with the ZFS cache above its least counted as cache, the real cards, the
            //    sensors and each filesystem once, a mount holding a space whole, the df header and a repeated
            //    mount left out.
            HostReadings.Reading before = Objects.requireNonNull(HostReadings.parse(output(1_000, 500, 8_000, 200,
                8_192_000, 1_000_000, 500_000, "86400.55")));
            assertThat(before).as("step 1: every part").isEqualTo(new HostReadings.Reading(
                new HostReadings.Memory(16_384_000 * 1024L, 8_192_000 * 1024L, 1_024_000 * 1024L, 512_000 * 1024L,
                    null),
                2_048_000 * 1024L, 2_000_000_000L, new HostReadings.Counters(1_500, 200, 9_700), 4, 1.25, 0.07, 0.0,
                86_400L, List.of(new HostReadings.Card("enp1s0", 1_000_000, 500_000)),
                List.of(new HostReadings.Sensor("k10temp", 45.25, null, null),
                    new HostReadings.Sensor("nvme", 38.85, 84.85, 89.85)),
                List.of(new HostReadings.Filesystem("/", 100_000_000_000L, 40_000_000_000L),
                    new HostReadings.Filesystem("/srv/my data", 200_000_000_000L, 50_000_000_000L))));
            assertThat(List.of(before.usedBytes(), before.cacheBytes(), before.memory().swapUsedBytes()))
                .as("step 1: in use, cache (the kernel's and the ZFS cache's), swap in use")
                .containsExactly(6_388_608_000L, 8_291_456_000L, 524_288_000L);
            assertThat(before.processorSensor()).as("step 1: the processor's sensor, not the drive's")
                .isEqualTo(before.sensors().getFirst());

            // 2. A first reading only sets the baseline of the counters; the second gives the minute's cores busy
            //    (300 of 1200 ticks of 4 cores) and its bytes a second. Both keep their memory; the filesystems are
            //    kept once per 5 minutes. What the server is doing is stored on it and reads back whole.
            HostReadings.Usage baseline = UsageCounting.observe(server, before, first);
            assertThat(baseline.processorCores()).as("step 2: no processor after a first reading").isNull();
            assertThat(baseline.receivedPerSecond()).as("step 2: nor bytes a second").isNull();
            HostReadings.Reading after = Objects.requireNonNull(HostReadings.parse(output(1_200, 600, 8_840, 260,
                7_168_000, 7_000_000, 1_100_000, "86460.55")));
            HostReadings.Usage usage = UsageCounting.observe(server, after, second);
            assertThat(List.of(usage.processorCores(), usage.waitingDisk(), usage.temperature()))
                .as("step 2: cores busy, waiting for a disk, temperature").containsExactly(1.0, 0.07, 45.25);
            assertThat(List.of(usage.receivedPerSecond(), usage.sentPerSecond(), usage.usedBytes()))
                .as("step 2: bytes a second and memory in use").containsExactly(100_000L, 10_000L, 7_437_184_000L);
            assertThat(usage.upSince()).as("step 2: up since").isEqualTo(first.minusSeconds(86_400));
            row = Models.get(HostModel.class).findById(server);
            HostReadings.record(row, usage);
            Models.get(HostModel.class).save(row);
            assertThat(HostReadings.usageOf(Models.get(HostModel.class).findById(server)))
                .as("step 2: stored on the server").isEqualTo(usage);
            TrafficTotals kept = kept(HohenheimTraffic.serverSource(server));
            assertThat(kept.level(UsageLevel.PROCESSOR.storageKey())).as("step 2: one processor level")
                .isEqualTo(new LevelTotals(1, 1.0, 1.0));
            assertThat(kept.level(UsageLevel.MEMORY_USED.storageKey())).as("step 2: two of memory")
                .isEqualTo(new LevelTotals(2, 6_388_608_000.0 + 7_437_184_000.0, 7_437_184_000.0));
            assertThat(List.of(kept.bytesReceived(), kept.bytesSent(), kept.requests()))
                .as("step 2: the cards' bytes, no request").containsExactly(6_000_000L, 600_000L, 0L);
            assertThat(kept(HohenheimTraffic.diskSource(server, "/")).level(UsageLevel.DISK_USED.storageKey()))
                .as("step 2: the filesystem kept once in the 5 minutes")
                .isEqualTo(new LevelTotals(1, 40_000_000_000.0, 40_000_000_000.0));

            // 3. Each sweep counts an app once, its workloads added up: one app busy, the other big. An app one of
            //    whose workloads said no processor this minute (a first reading, a failed read) keeps its memory and
            //    no processor level, never a partial sum as its truth.
            UsageCounting.AppSweep sweep = new UsageCounting.AppSweep();
            sweep.workload(busy, 1.5, GIB / 2);
            sweep.workload(busy, 0.5, GIB / 2);
            sweep.count(first);
            int partial = application(cleanUp, "usage-partial-" + tag);
            sweep = new UsageCounting.AppSweep();
            sweep.workload(busy, 1.0, 3 * GIB);
            sweep.workload(big, 0.5, 4 * GIB);
            sweep.workload(partial, 1.0, GIB);
            sweep.workload(partial, null, GIB);
            sweep.count(second);
            TrafficTotals half = kept(HohenheimTraffic.Counted.APPS, HohenheimTraffic.appSource(partial));
            assertThat(half.level(UsageLevel.PROCESSOR.storageKey())).as("step 3: no partial processor").isNull();
            assertThat(half.level(UsageLevel.MEMORY_USED.storageKey())).as("step 3: its memory still kept")
                .isEqualTo(new LevelTotals(1, 2.0 * GIB, 2.0 * GIB));
            // The stores write what they hold as the process stops, and open again with it; what a server's two
            // minutes take on disk is printed for the landing's report.
            HohenheimTraffic.stop();
            System.out.println("USAGE STORE: the servers' store holds " + storeBytes("servers") + " bytes after two"
                + " minutes of one server; the apps' " + storeBytes("apps") + " bytes after three app readings");
            HohenheimTraffic.start();

            // 4. An administrator reads the server's hour by tool: each level's average and highest, the bytes, the
            //    busiest step, the steps that kept a reading, the filesystems, then the apps by processor and by
            //    memory, each ranking its own.
            URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
            McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(mcp, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            AccessContext operator = TenantConduits.operator();
            String serverCode = McpCalls.code(HostModel.MODEL_ID, server, operator);
            String busyCode = McpCalls.code(InstanceModel.MODEL_ID, busy, operator);
            String bigCode = McpCalls.code(InstanceModel.MODEL_ID, big, operator);
            McpHttpSession.Answer hour = admin.call("usage_read", Map.of("code", serverCode, "period", "hour",
                "top", "apps"));
            assertThat(hour.error()).as("step 4: " + hour.text()).isFalse();
            assertThat(hour.text()).as("step 4: the hour per minute, its figures exact").contains("per minute")
                .contains("cores: 4; processor is cores busy on average, 4 is every core busy")
                .contains("processor: average 1 cores, highest 1 cores, 1 readings")
                .contains("memory_used: average 6912896000 bytes, highest 7437184000 bytes, 2 readings")
                .contains("waiting_disk: average 7 percent, highest 7 percent, 2 readings")
                .contains("temperature: average 45.3 C, highest 45.3 C, 2 readings")
                .contains("network: received 6000000 bytes, sent 600000 bytes")
                .contains("processor highest moment: the step of ")
                .contains(": -, -, 6388608000 bytes, 6388608000 bytes")
                .contains(": 1 cores, 1 cores, 7437184000 bytes, 7437184000 bytes")
                .contains("filesystem /: used average 40000000000 bytes, highest 40000000000 bytes, size "
                    + "100000000000 bytes")
                .contains("filesystem /srv/my data: used average 50000000000 bytes");
            String byProcessor = hour.text().substring(hour.text().indexOf("apps by processor"));
            String byMemory = hour.text().substring(hour.text().indexOf("apps by memory"));
            assertThat(byProcessor).as("step 4: the busy app first by processor")
                .contains(busyCode + " average 1.5 cores, highest 2 cores usage-busy-" + tag + "\n" + bigCode
                    + " average 0.5 cores, highest 0.5 cores usage-big-" + tag);
            assertThat(byMemory).as("step 4: the big app first by memory")
                .contains(bigCode + " average 4294967296 bytes, highest 4294967296 bytes usage-big-" + tag + "\n"
                    + busyCode + " average 2147483648 bytes, highest 3221225472 bytes usage-busy-" + tag);

            // 5. An app's own hour: its levels only.
            McpHttpSession.Answer app = admin.call("usage_read", Map.of("code", busyCode, "period", "hour"));
            assertThat(app.error()).as("step 5: " + app.text()).isFalse();
            assertThat(app.text()).as("step 5: the app's own levels")
                .contains("processor: average 1.5 cores, highest 2 cores, 2 readings")
                .contains("memory_used: average 2147483648 bytes, highest 3221225472 bytes, 2 readings")
                .doesNotContain("cores: ").doesNotContain("apps by");

            // 6. A wrong call is refused by the argument it names: an app has no apps to rank, a year is no period.
            McpHttpSession.Answer ranked = admin.call("usage_read", Map.of("code", busyCode, "top", "apps"));
            assertThat(ranked.error()).as("step 6: " + ranked.text()).isTrue();
            assertThat(ranked.text()).as("step 6: the refusal names it").contains("top");
            McpHttpSession.Answer year = admin.call("usage_read", Map.of("code", serverCode, "period", "year"));
            assertThat(year.error()).as("step 6: " + year.text()).isTrue();
            assertThat(year.text()).as("step 6: the refusal names it").contains("period");

            // 7. The server's read lines say what it is doing as last read, and each app's last minute.
            McpHttpSession.Answer read = admin.call("read", Map.of("codes", List.of(serverCode)));
            assertThat(read.error()).as("step 7: " + read.text()).isFalse();
            assertThat(read.text()).as("step 7: its read lines")
                .contains("processor: 1 of its 4 cores busy on average over the last minute")
                .contains("load: 1.25 over the last 5 minutes").contains("temperature: 45.3 degrees Celsius")
                .contains("filesystem /: ").contains("filesystem /srv/my data: ")
                .contains("app usage-busy-" + tag + ": 1 cores busy and ")
                .contains("app usage-big-" + tag + ": 0.5 cores busy and ");

            // 8. A customer who manages the busy app reads it, and is refused the server.
            UUID customer = ApiSupport.user("usage-" + tag + "@hohenheim.local", "Usage customer");
            cleanUp.push(() -> Models.get(UserModel.class).delete(customer));
            RecordGrants.grant(GrantSubjectType.USER, customer, InstanceModel.MODEL_ID, busy,
                HohenheimCapabilities.MANAGE, true);
            McpHttpSession own = McpCalls.presetSession(mcp, endpoint, customer, "Usage customer");
            McpHttpSession.Answer his = own.call("usage_read", Map.of("code", busyCode, "period", "hour"));
            assertThat(his.error()).as("step 8: " + his.text()).isFalse();
            assertThat(his.text()).as("step 8: his own app").contains("processor: average 1.5 cores");
            McpHttpSession.Answer theirs = own.call("usage_read", Map.of("code", serverCode, "period", "hour"));
            assertThat(theirs.error()).as("step 8: " + theirs.text()).isTrue();
            assertThat(theirs.text()).as("step 8: nothing of it").doesNotContain("processor:");
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
        }
    }

    /** @return the bytes of every file of the named store under the data path */
    private static long storeBytes(String store) throws IOException {
        Path root = Path.of(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH));
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(Files::isRegularFile)
                .filter(file -> root.relativize(file).toString().contains(store))
                .mapToLong(file -> file.toFile().length()).sum();
        }
    }

    /** @return the app, moved onto the server */
    private static int onServer(int app, int server) {
        Row row = Models.get(InstanceModel.class).findById(app);
        row.set(InstanceModel.HOST_ID, server);
        Models.get(InstanceModel.class).save(row);
        return app;
    }

    /** @return the source's kept totals over the day around now */
    private static TrafficTotals kept(String source) {
        return kept(HohenheimTraffic.Counted.SERVERS, source);
    }

    /** @return the source's kept totals in the store over the day around now */
    private static TrafficTotals kept(HohenheimTraffic.Counted store, String source) {
        Instant now = Now.instant();
        return Objects.requireNonNull(HohenheimTraffic.store(store)).reader()
            .totals(TrafficQuery.of(source, now.minus(Duration.ofDays(1)).truncatedTo(ChronoUnit.DAYS),
                now.plus(Duration.ofDays(1)), TrafficGranularity.DAY));
    }

    /** @return a minute's output as the reading's script prints it on a 4-core machine with ZFS */
    private static String output(long user, long system, long idle, long iowait, long availableKb, long received,
                                 long sent, String uptime) {
        String cpu = "cpu  " + user + " 0 " + system + " " + idle + " " + iowait + " 0 0 0 0 0\n";
        return "@@hh stat\n" + cpu + "cpu0 1 0 1 1 0 0 0 0 0 0\ncpu1 1 0 1 1 0 0 0 0 0 0\n"
            + "cpu2 1 0 1 1 0 0 0 0 0 0\ncpu3 1 0 1 1 0 0 0 0 0 0\n"
            + "@@hh loadavg\n0.50 1.25 0.75 1/300 12345\n"
            + "@@hh pressure_io\nsome avg10=0.00 avg60=7.00 avg300=1.00 total=123\n"
            + "full avg10=0.00 avg60=1.00 avg300=0.50 total=100\n"
            + "@@hh pressure_memory\nsome avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"
            + "full avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"
            + "@@hh meminfo\nMemTotal:       16384000 kB\nMemFree:         2048000 kB\n"
            + "MemAvailable:    " + availableKb + " kB\nSwapTotal:       1024000 kB\nSwapFree:         512000 kB\n"
            + "@@hh arc\nsize                            4    3000000000\n"
            + "c_min                           4    1000000000\n"
            + "@@hh net\nenp1s0 " + received + " " + sent + "\n"
            + "@@hh uptime\n" + uptime + " 300000.00\n"
            + "@@hh temp\nk10temp 45250 - -\nnvme 38850 84850 89850\n"
            + "@@hh disk\n   1B-blocks        Used Mounted on\n100000000000 40000000000 /\n"
            + "200000000000 50000000000 /srv/my data\n200000000000 50000000000 /srv/my data\n"
            + "@@hh end\n";
    }
}
