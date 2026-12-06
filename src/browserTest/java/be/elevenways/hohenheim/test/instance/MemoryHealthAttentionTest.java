package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.cms.MemoryAttention;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostReadings.Memory;
import be.elevenways.hohenheim.server.instance.MemoryHealth;
import be.elevenways.hohenheim.server.runtime.DockerStatsFeed;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.server.traffic.UsageMemory;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongUnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The memory health checks of apps, judged from the memory the minute sampler keeps per app in the apps' store and
 * said on the dashboard in English and Dutch: use that stays above the reservation (and a short peak that must not
 * warn), use far below it over the whole window, use near the maximum, the same advice after Hohenheim restarts, and a
 * kill for memory; a server short of memory is ServerTroubleJourneyTest's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class MemoryHealthAttentionTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String PREFIX = "memcheck-";

    private static final long MIB = 1024L * 1024;

    private static final MemoryHealth.Thresholds THRESHOLDS = new MemoryHealth.Thresholds(
        Duration.ofMinutes(60), 85, 33, Duration.ofDays(7), 25);

    @Test
    void eachMemoryCheckSpeaksOnlyWhenItsStateLastsAndSaysTheSameAfterARestart() throws Exception {
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        try {
            // A store of this test's own, so the dashboard's lines are only of the apps it keeps figures of.
            TrafficFixtures.countUnder(cleanUp, "memcheck");
            Db.run(APP.database(), MemoryHealthAttentionTest::journey);
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    private static void journey() {
        List<Integer> apps = new ArrayList<>();
        List<Integer> hosts = new ArrayList<>();
        Duration offset = Now.offset();
        try {
            Instant now = Now.instant();
            // 1. Use above the reservation for the whole hour of kept minutes warns, suggesting the peak plus its
            //    headroom (320 MB + 25% = 400 MB, up to a whole 64 MB: 448 MB), never past the maximum.
            MemoryHealth.Kept above = minutes(now, Duration.ofMinutes(70), minute -> 300 + minute % 3 * 10);
            assertThat(MemoryHealth.judge(above, 256, 1024, THRESHOLDS, now))
                .as("step 1: an hour above 256 MB reserved")
                .containsExactly(new MemoryHealth.Judgement(MemoryHealth.Finding.ABOVE_RESERVED, 320 * MIB, 448));
            assertThat(MemoryHealth.judge(above, 256, 352, THRESHOLDS, now))
                .as("step 1: the suggestion stops at the maximum, which the use is near too")
                .extracting(MemoryHealth.Judgement::suggestedMb).containsExactly(352L, 0L);

            // 2. A short peak says nothing, and neither do figures younger than the window, nor figures whose newest
            //    minute is an hour old, nor an app nothing was kept of.
            assertThat(MemoryHealth.judge(minutes(now, Duration.ofMinutes(70), minute -> minute == 30 ? 320 : 200),
                    256, 1024, THRESHOLDS, now))
                .as("step 2: one minute above the reservation is a peak, not a state").isEmpty();
            assertThat(MemoryHealth.judge(minutes(now, Duration.ofMinutes(30), minute -> 320), 256, 1024,
                    THRESHOLDS, now))
                .as("step 2: half an hour kept cannot say an hour lasted").isEmpty();
            assertThat(MemoryHealth.judge(minutes(now.minus(Duration.ofHours(1)), Duration.ofMinutes(70),
                    minute -> 500), 256, 512, THRESHOLDS, now))
                .as("step 2: figures whose newest minute is an hour old say nothing").isEmpty();
            assertThat(MemoryHealth.judge(null, 256, 512, THRESHOLDS, now))
                .as("step 2: no kept figures say nothing, never a use of zero").isEmpty();

            // 3. A week of hours: one that lost two minutes to a restart still covers the week, one that kept no
            //    reading for twenty minutes breaks it.
            assertThat(MemoryHealth.judge(hours(now, hour -> 58), 512, 512, THRESHOLDS, now))
                .as("step 3: two minutes missed in every hour")
                .containsExactly(new MemoryHealth.Judgement(MemoryHealth.Finding.FAR_BELOW_RESERVED, 100 * MIB, 128));
            assertThat(MemoryHealth.judge(hours(now, hour -> hour == 40 ? 40 : 60), 512, 512, THRESHOLDS, now))
                .as("step 3: twenty minutes silent in one hour").isEmpty();

            // 4. The sampler's eight days on a moved clock, through its own counting: an idle app for the whole of
            //    them, a young one for three days, a grown one above its reservation for the last 70 minutes, a full
            //    one read once at the end and one that was never read. The last two hours are read minute by minute;
            //    each hour before them is counted whole in its first minute, as the week's hour steps hold it alike
            //    and no minute window reaches back that far (each closed minute costs the store a file write).
            int host = HostFixtures.admittedDockerHost(PREFIX + "apps", 8192);
            hosts.add(host);
            int idle = app(apps, "idle", host, 512, null);
            int young = app(apps, "young", host, 512, null);
            int grown = app(apps, "grown", host, 1024, 256);
            int full = app(apps, "full", host, 512, null);
            int unread = app(apps, "unread", host, 512, 256);
            Sampled sampled = new Sampled(idle, young, grown, full);
            Instant end = Now.instant();
            Instant minutesFrom = end.minus(Duration.ofHours(2)).truncatedTo(ChronoUnit.HOURS);
            for (Instant hour = end.minus(Duration.ofDays(8)).truncatedTo(ChronoUnit.HOURS);
                    hour.isBefore(minutesFrom); hour = hour.plus(Duration.ofHours(1))) {
                Now.setOffset(offset.minus(Duration.between(hour, end)));
                for (long minute = 0; minute < 60; minute++) {
                    sampled.sweep(Duration.between(hour, end).toMinutes() - minute);
                }
            }
            for (Instant minute = minutesFrom; !minute.isAfter(end); minute = minute.plus(Duration.ofMinutes(1))) {
                Now.setOffset(offset.minus(Duration.between(minute, end)));
                sampled.sweep(Duration.between(minute, end).toMinutes());
            }
            Now.setOffset(offset);
            Instant swept = Now.instant();
            List<String> advice = appItems(swept, "en");
            assertThat(advice).as("step 4: the idle app is hinted down, the grown one up, the full one warned; the "
                    + "young and the unread app say nothing")
                .containsExactlyInAnyOrder(
                    "info " + PREFIX + "idle reserves far more memory than it uses | Over the last 7 days it used at "
                        + "most 100 MB of the 512 MB it reserves. Lowering its reserved memory to 128 MB frees room on "
                        + "its host. -> /admin/instances/" + idle + "/page/overview",
                    "warning " + PREFIX + "grown uses more memory than it reserves | For the last 1h it used up to "
                        + "320 MB, more than the 256 MB its host reserves for it. Raise its reserved memory to 448 MB. "
                        + "-> /admin/instances/" + grown + "/page/overview",
                    "warning " + PREFIX + "full is close to its maximum memory | It uses 460 MB, 90% of its 512 MB "
                        + "maximum. At the maximum the kernel kills it, so raise its maximum memory. -> "
                        + "/admin/instances/" + full + "/page/overview");
            assertThat(appItems(swept, "nl")).as("step 4: in Dutch")
                .contains("warning " + PREFIX + "full zit dicht bij het maximale geheugen | Het gebruikt 460 MB, 90% "
                    + "van het maximum van 512 MB. Bij het maximum stopt de kernel het, dus verhoog het maximale "
                    + "geheugen. -> /admin/instances/" + full + "/page/overview");
            assertThat(UsageMemory.of(List.of(unread), THRESHOLDS, swept))
                .as("step 4: an app nothing was kept of has no figures, never figures of zero").isEmpty();

            // 5. Hohenheim stops and starts: the stores write what they hold and open again from their files, and
            //    the advice is the same.
            HohenheimTraffic.stop();
            HohenheimTraffic.start();
            assertThat(appItems(swept, "en")).as("step 5: the same advice after a restart")
                .containsExactlyInAnyOrderElementsOf(advice);

            // 6. A kill the status reconciler stored is an alert naming the app and the moment, on the dashboard.
            int killed = app(apps, "killed", host, 512, null);
            Instant killedAt = swept.minus(Duration.ofMinutes(20));
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(killed))
                .assign(InstanceModel.WORKLOAD_KILLED_AT, killedAt)
                .bypassBehaviours()
                .updateAll();
            List<AttentionItem> kills = new ArrayList<>();
            MemoryAttention.killedForMemory(kills);
            assertThat(said(kills, "en")).as("step 6: one alert for the killed app")
                .filteredOn(line -> line.contains(PREFIX)).singleElement().satisfies(line -> assertThat(line)
                    .startsWith("error " + PREFIX + "killed was killed for running out of memory | The kernel "
                        + "killed a process in it at ")
                    .endsWith(". It runs on without that process until it is restarted: raise its maximum "
                        + "memory, then restart it. -> /admin/instances/" + killed + "/page/overview")
                    .doesNotContain("{$"));
            assertThat(said(kills, "nl")).as("step 6: in Dutch")
                .filteredOn(line -> line.contains(PREFIX)).singleElement().satisfies(line -> assertThat(line)
                    .startsWith("error " + PREFIX + "killed werd gestopt omdat het geheugen op was | De kernel "
                        + "stopte er om ").doesNotContain("{$"));
            assertThat(said(AttentionCollector.collect(), "en")).as("step 6: the dashboard collects it")
                .anySatisfy(line -> assertThat(line).startsWith("error " + PREFIX + "killed was killed"));

            // 7. The readings themselves: the kernel's meminfo, and Docker's working set without page cache.
            assertThat(Objects.requireNonNull(HostReadings.parse("@@hh meminfo\nMemTotal:       16384 kB\n"
                    + "MemAvailable:    4096 kB\nSwapTotal:        2048 kB\nSwapFree:          512 kB\n")).memory())
                .as("step 7: meminfo in kB read as bytes")
                .isEqualTo(new Memory(16384 * 1024L, 4096 * 1024L, 2048 * 1024L, 512 * 1024L, null));
            assertThat(HostReadings.parse("@@hh meminfo\nMemTotal: 16384 kB\n"))
                .as("step 7: a missing line reads nothing").isNull();
            assertThat(DockerStatsFeed.workingSetOf(Map.of("usage", 300 * MIB,
                    "stats", Map.of("inactive_file", 100 * MIB))))
                .as("step 7: cgroup v2 usage less its inactive file cache").isEqualTo(200 * MIB);
            assertThat(DockerStatsFeed.workingSetOf(Map.of("usage", 300 * MIB,
                    "stats", Map.of("total_inactive_file", 50 * MIB, "inactive_file", 10 * MIB))))
                .as("step 7: cgroup v1 names the cache total_inactive_file").isEqualTo(250 * MIB);
            assertThat(DockerStatsFeed.workingSetOf(Map.of("usage", 300 * MIB)))
                .as("step 7: no cache figure leaves the usage").isEqualTo(300 * MIB);
        } finally {
            Now.setOffset(offset);
            for (int id : apps) {
                HardDeletes.byId(Models.get(InstanceModel.class), id);
            }
            for (int id : hosts) {
                HardDeletes.byId(Models.get(HostModel.class), id);
            }
        }
    }

    /** The apps the sampler reads in step 4, each minute's sweep counting what each held then. */
    private record Sampled(int idle, int young, int grown, int full) {

        /** One sweep at Now, {@code minutesBack} minutes before the end of the eight days. */
        void sweep(long minutesBack) {
            UsageCounting.AppSweep sweep = new UsageCounting.AppSweep();
            sweep.workload(this.idle, null, (60 + minutesBack % 5 * 10) * MIB);
            if (minutesBack <= Duration.ofDays(3).toMinutes()) {
                sweep.workload(this.young, null, 60 * MIB);
            }
            if (minutesBack <= 70) {
                sweep.workload(this.grown, null, (300 + minutesBack % 3 * 10) * MIB);
            }
            if (minutesBack == 0) {
                sweep.workload(this.full, null, 460 * MIB);
            }
            sweep.count(Now.instant());
        }
    }

    /** Kept minutes up to {@code until}, one reading each of {@code mb.applyAsLong(minutes back)} MB. */
    private static MemoryHealth.Kept minutes(Instant until, Duration watched, LongUnaryOperator mb) {
        List<MemoryHealth.Step> steps = new ArrayList<>();
        for (long minute = watched.toMinutes(); minute >= 0; minute--) {
            Instant start = until.minus(Duration.ofMinutes(minute)).truncatedTo(ChronoUnit.MINUTES);
            long bytes = mb.applyAsLong(minute) * MIB;
            steps.add(new MemoryHealth.Step(start, start.plus(Duration.ofMinutes(1)), 1, bytes, bytes));
        }
        MemoryHealth.Track track = new MemoryHealth.Track(steps);
        return new MemoryHealth.Kept(track, track, MemoryHealth.Track.NONE);
    }

    /**
     * Kept hours of the last eight days at 60 to 100 MB, {@code readings.applyAsLong(hours back)} readings each (the
     * current hour one a minute so far), the newest minute kept beside them.
     */
    private static MemoryHealth.Kept hours(Instant now, LongUnaryOperator readings) {
        List<MemoryHealth.Step> steps = new ArrayList<>();
        Instant current = now.truncatedTo(ChronoUnit.HOURS);
        for (long hour = Duration.ofDays(8).toHours(); hour >= 0; hour--) {
            Instant start = current.minus(Duration.ofHours(hour));
            long count = hour == 0 ? Duration.between(start, now).toMinutes() + 1 : readings.applyAsLong(hour);
            steps.add(new MemoryHealth.Step(start, start.plus(Duration.ofHours(1)), count, 80 * MIB, 100 * MIB));
        }
        Instant minute = now.truncatedTo(ChronoUnit.MINUTES);
        return new MemoryHealth.Kept(new MemoryHealth.Track(List.of(new MemoryHealth.Step(minute,
            minute.plus(Duration.ofMinutes(1)), 1, 80 * MIB, 80 * MIB))), MemoryHealth.Track.NONE,
            new MemoryHealth.Track(steps));
    }

    /** A running Docker container app of this memory limit, as the reconciler would have confirmed it. */
    private static int app(List<Integer> made, String name, int serverId, int limitMb, Integer reservedMb) {
        Row row = TestWorkloads.dockerContainer(PREFIX + name, serverId, limitMb, reservedMb);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        made.add(id);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
            .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING)
            .bypassBehaviours()
            .updateAll();
        return id;
    }

    /** @return this test's apps' memory items as said in {@code language} */
    private static List<String> appItems(Instant now, String language) {
        List<AttentionItem> items = new ArrayList<>();
        MemoryAttention.appMemory(items, THRESHOLDS, now);
        return said(items, language).stream().filter(line -> line.contains(PREFIX)).toList();
    }

    /** Each item as "severity title | detail -> target" in {@code language}. */
    private static List<String> said(List<AttentionItem> items, String language) {
        LocaleChain reader = LocaleChain.ofTags(language);
        List<String> lines = new ArrayList<>();
        for (AttentionItem item : items) {
            lines.add(item.severity().key() + " " + item.title().resolve(reader, Zenit.getMessageResolver()) + " | "
                + (item.detail() == null ? "" : item.detail().resolve(reader, Zenit.getMessageResolver()))
                + (item.target() == null ? "" : " -> " + item.target().toUrl()));
        }
        return lines;
    }
}
