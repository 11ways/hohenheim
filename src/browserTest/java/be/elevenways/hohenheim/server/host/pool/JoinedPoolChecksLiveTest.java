package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static be.elevenways.hohenheim.server.host.pool.JoinedPoolMachine.FOLDER;
import static be.elevenways.hohenheim.server.host.pool.JoinedPoolMachine.member;
import static be.elevenways.hohenheim.server.host.pool.JoinedPoolMachine.said;
import static be.elevenways.hohenheim.server.host.pool.JoinedPoolMachine.uuidOf;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The checks of a pool of drives as they are, on the kernel's own scrub ({@link JoinedPoolMachine}: the pool tardis
 * made of three real Btrfs drives on a throwaway virtual machine): a damaged block read through the join is an error,
 * never a shorter file; the hourly run checks one drive at a time and names the damaged file by the kernel's own line,
 * follows a check across a restart of the controller, holds while the pool is closed, and a check on request finds the
 * drive clean once the file is gone.
 *
 * AIDEV-NOTE: steps 5 and 5b of JoinedPoolLiveTest until 2026-12-16 (it no longer fit a test call); a2's scrub is slowed
 * to 16 MiB/s over 1.3 GB for the test only, long enough to restart the controller in it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class JoinedPoolChecksLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static JoinedPoolMachine machine;

    @Test
    void aPoolsDrivesAreCheckedOneAtATimeOnTheKernelsOwnScrub() throws Exception {
        machine = JoinedPoolMachine.on("CHECKS");
        machine.build("", false);
        machine.asController(APP, JoinedPoolChecksLiveTest::journey);
    }

    private static void journey(@NonNull Row server) {
        DiskPools pools = new DiskPools();
        DiskPools.Made made = machine.makeTardis(server);
        String a1 = "/srv/pool/.tardis/" + uuidOf(made.pool(), "incus_a1");
        machine.lap("make");

        // 1. A block of film.mkv overwritten on a1 below Btrfs: read through the join, an error, never a shorter file.
        in("f=" + a1 + "/shared/tardis/videos/film.mkv; dev=$(findmnt -n -o SOURCE " + a1 + ");"
            + " l=$(filefrag -v $f | awk '$1 == \"0:\" { sub(/\\.\\./, \"\", $4); print $4 }');"
            + " p=$(btrfs-map-logical -l $((l * 4096 + 1048576)) $dev | awk '/physical/ { print $6; exit }');"
            + " dd if=/dev/urandom of=$dev bs=4096 count=1 seek=$((p / 4096)) oflag=direct conv=notrunc status=none;"
            + " sync; echo 3 > /proc/sys/vm/drop_caches", 60);
        HostShell.Result damaged = machine.shell().run("cat " + FOLDER + "/videos/film.mkv | wc -c", 60);
        assertThat(damaged.text()).as("step 1: an error, never a shorter file").contains("Input/output error")
            .doesNotContain("8388608");
        machine.lap("damage");

        // 2. (P4) The checks, on the kernel's own scrub. A reader of a file on a2 through the join, before and while
        //    a2 is scrubbed at the idle I/O class through the check's own arm (measured, said in the report).
        String uuidA1 = uuidOf(made.pool(), "incus_a1");
        String uuidA2 = uuidOf(made.pool(), "incus_a2");
        String a2Folder = "/srv/pool/.tardis/" + uuidA2 + "/shared/tardis";
        in("head -c 268435456 /dev/urandom > " + a2Folder + "/videos/read.bin && head -c 1073741824 /dev/urandom > "
            + a2Folder + "/videos/big.bin && chown 8001:8002 " + a2Folder + "/videos/read.bin " + a2Folder
            + "/videos/big.bin && sync", 300);
        String reader = "echo 3 > /proc/sys/vm/drop_caches; dd if=" + FOLDER + "/videos/read.bin"
            + " of=/dev/null bs=1M 2>&1 | tail -n 1";
        machine.note("reader alone: " + in(reader, 120));
        in(check(uuidA2, "start"), 60);
        machine.note("reader while a2 is checked: " + in(reader, 120) + "; the check then: " + in(check(uuidA2,
            "status"), 60).lines().filter(line -> line.startsWith("Status:") || line.startsWith("Bytes scrubbed:")
                || line.startsWith("Rate:")).toList());
        in(check(uuidA2, "stop") + "; sleep 2", 60);
        // a2's scrub slowed for the test only (16 MiB/s over 1.3 GB): long enough to restart the controller in it.
        in("echo 16777216 > /sys/fs/btrfs/" + uuidA2 + "/devinfo/1/scrub_speed_max", 30);

        //    The hourly run checks a1 first, then a2 in the same run that ends a1's: the damaged film named, the
        //    counters it ended at the kernel's own, one alert and one error item naming the file.
        List<String> ran = runUntil(server, "tardis checked incus_a1");
        assertThat(ran).as("step 2: a1 first, then a2 in the run that ended a1's")
            .startsWith("tardis check incus_a1").contains("tardis check incus_a2")
            .doesNotContain("tardis check incus_a3");
        Row a1Member = member(made.pool(), "incus_a1");
        assertThat(JoinedPoolChecks.Found.of(a1Member.get(DiskPoolMemberModel.CHECK_FOUND)))
            .as("step 2: the film named, by the kernel's own line").satisfies(found -> {
                assertThat(found.files()).containsExactly(List.of("shared/tardis/videos/film.mkv"));
                assertThat(found.blocks()).isPositive();
            });
        assertThat((Long) a1Member.get(DiskPoolMemberModel.ERRORS_COUNTED)).as("step 2: the counters read back")
            .isEqualTo(Long.parseLong(in("cat /sys/fs/btrfs/" + uuidA1 + "/devinfo/*/error_stats | awk '{ s += $2 }"
                + " END { print s }'", 30))).isPositive();
        assertThat(DiskPools.troubled(Map.of((Integer) server.get(HostModel.ID), server))).as("step 2: one item")
            .singleElement().satisfies(trouble -> assertThat(said(trouble.words())).contains("found a damaged file on ")
                .contains(": videos/film.mkv. There is no copy to repair from"));
        assertThat(Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis")
            .get(DiskPoolModel.HEALTH).toString()).as("step 2: degraded, its one alert").isEqualTo("degraded");
        machine.lap("check a1");

        //    A restart of the controller in a2's check: the scrub is its own unit, not the caller's; a controller
        //    that knows only the rows follows the same scrub, never starting it again.
        String unit = "hohenheim-pool-check-tardis-" + uuidA2;
        assertThat(in("systemctl is-active " + unit + "; grep -c " + unit + " /proc/$(systemctl show -p MainPID"
            + " --value " + unit + ")/cgroup", 30)).as("step 2: a2's scrub runs in its own unit").isEqualTo("active\n1");
        String status = check(uuidA2, "status");
        String startedBefore = in(status, 30).lines().filter(line -> line.startsWith("Scrub started:")).findFirst()
            .orElseThrow();
        assertThat(DiskPools.runDue(server, machine.shell(), Now.instant())).as("step 2: followed after the restart")
            .containsExactly("tardis checking incus_a2");
        assertThat(in(status, 30)).as("step 2: the same scrub, going on").contains(startedBefore)
            .contains("Status:           running");

        //    Closed while a2's check runs (a1 detached): a2's check ends on its own drive; nothing starts while the
        //    pool is closed, though a3 is due and there; open again, a3's check starts.
        machine.detach("a1");
        pools.observe(server, machine.shell());
        assertThat(Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis")
            .get(DiskPoolModel.STATE).toString()).as("step 2: closed").isEqualTo("not_mounted");
        ran = runUntil(server, "tardis checked incus_a2");
        assertThat(ran).as("step 2: nothing starts while closed").noneMatch(line -> line.startsWith("tardis check "));
        machine.attach("a1");
        pools.observe(server, machine.shell());
        assertThat(DiskPools.runDue(server, machine.shell(), Now.instant())).as("step 2: open, a3 next")
            .containsExactly("tardis check incus_a3");
        runUntil(server, "tardis checked incus_a3");
        machine.lap("checks a2 a3");

        //    The film deleted (the board's way), a1 checked again on request: clean, healthy again.
        in("rm " + a1 + "/shared/tardis/videos/film.mkv && sync", 30);
        assertThat(said(pools.check(server, "tardis", "incus_a1", machine.shell()))).as("step 2: started on request")
            .contains(" started: each of its files is read once");
        runUntil(server, "tardis checked incus_a1");
        assertThat(JoinedPoolChecks.Found.of(member(made.pool(), "incus_a1").get(DiskPoolMemberModel.CHECK_FOUND))
            .damage()).as("step 2: nothing found").isFalse();
        assertThat(Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis")
            .get(DiskPoolModel.HEALTH).toString()).as("step 2: healthy again").isEqualTo("healthy");
        in("rm " + a2Folder + "/videos/read.bin " + a2Folder + "/videos/big.bin && echo 0 > /sys/fs/btrfs/" + uuidA2
            + "/devinfo/1/scrub_speed_max", 30);
        machine.lap("check again");
    }

    /** @return the check arm's {@code verb} (start, status, stop) on the member {@code uuid}, through the helper */
    private static @NonNull String check(@NonNull String uuid, @NonNull String verb) {
        return PrivilegedHelper.throughHelper(machine.shell(), PrivilegedHelper.MEMBER_CHECK_SINCE,
            PrivilegedHelper.Verb.POOL_CHECK, "tardis", "scrub", uuid, verb);
    }

    /** @return every hourly run's answer until one says {@code expected}, run every two seconds for four minutes */
    private static @NonNull List<String> runUntil(@NonNull Row server, @NonNull String expected) {
        List<String> ran = new ArrayList<>();
        Poll.until(expected, Duration.ofMinutes(4), Duration.ofSeconds(2), () -> {
            ran.addAll(DiskPools.runDue(server, machine.shell(), Now.instant()));
            return ran.contains(expected);
        });
        return ran;
    }

    @AfterAll
    static void tearDown() {
        if (machine != null) {
            machine.close();
        }
    }

    private static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        return machine.in(script, timeoutSeconds);
    }
}
