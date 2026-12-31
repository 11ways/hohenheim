package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.model.SharedGroupReleaseModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.host.BtrfsVolumeKind;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.RootFacts;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.server.host.pool.JoinedPoolMachine.FOLDER;
import static be.elevenways.hohenheim.server.host.pool.JoinedPoolMachine.said;
import static be.elevenways.hohenheim.server.host.pool.JoinedPoolMachine.uuidOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A pool of drives as they are on real kernel code, judged, made, closed and opened through Hohenheim's host shell
 * seam ({@link JoinedPoolMachine}: a throwaway virtual machine on the test server, its drives populated, the REAL
 * helper, mergerfs installed by the making itself): a Docker container and an unprivileged Incus system container
 * write through the pool's folder, the pool closes and opens as its drives leave and return, also in use and the way
 * hardware loses one, with a Hohenheim app on the machine's Docker daemon stopped and started by the pool's watch, and
 * it is taken apart with every file kept.
 *
 * AIDEV-NOTE: the pool's drive checks (JoinedPoolChecksLiveTest) and a shared folder's access on its drives
 * (JoinedPoolAccessLiveTest) were steps of this class until 2026-12-16, when it no longer fit a test call's 600 s
 * (565 s at its hardware loss, run of lane hh-pool 2026-12-16 18:43); each is its own subject on its own machine now.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class JoinedPoolLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static JoinedPoolMachine machine;

    @Test
    void drivesAsTheyAreAreJoinedClosedAndOpenedWithoutOneOnRealKernelCode() throws Exception {
        machine = JoinedPoolMachine.on("POOL");
        machine.build("docker.io docker-cli incus dnsmasq-base nftables", true);
        // 1. The real installer allowed the four drives; mergerfs is NOT installed: the making installs it through the
        //    helper, as an operator's making on a fresh server does.
        assertThat(in("command -v mergerfs || echo none", 30)).as("step 1: no mergerfs yet").isEqualTo("none");
        machine.asController(APP, JoinedPoolLiveTest::journey);
    }

    private static void journey(@NonNull Row server) {
        DiskPools pools = new DiskPools();

        // 2. The preview: a4's snapshot refused by name; then the three, nothing touched (mounts and drives read back).
        String before = in("findmnt -rn -o TARGET | sort; for d in $(lsblk -nr -o NAME,FSTYPE | awk '$2 == \"btrfs\""
            + " { print $1 }'); do btrfs inspect-internal dump-super /dev/$d | grep '^generation'; done", 60);
        assertThat(said(pools.preview(server, request("incus_a1", "incus_a4"), machine.shell()))).as("step 2: refused")
            .contains("The drive incus_a4 holds 1 snapshot, snapshots-2024: in a pool it would show as a folder and"
                + " count its files twice. Remove it, then take the drive.");
        String preview = said(pools.preview(server, request("incus_a1", "incus_a2", "incus_a3"), machine.shell()));
        assertThat(preview).as("step 2: the preview").startsWith("tardis: 3 drives as one pool of ")
            .contains("Each drive is mounted in turn; a large, nearly full one can take minutes.")
            .contains("Making it first installs mergerfs")
            .containsPattern("videos \\([0-9.]+ [kMG]?B, written by group 8002\\)")
            .containsPattern("downloads \\([0-9.]+ [kMG]?B, written by anyone\\)")
            .containsPattern("audio \\([0-9.]+ [kMG]?B, written by group 8003\\)")
            .contains("its group of writers is 8002; apps that write also run in 8003.")
            .contains("1 path is on two drives with different content")
            .contains("1 file lies beside the folders (key.pub)");
        assertThat(in("command -v mergerfs || echo none", 30)).as("step 2: nothing installed").isEqualTo("none");
        assertThat(in("findmnt -rn -o TARGET | sort; for d in $(lsblk -nr -o NAME,FSTYPE | awk '$2 == \"btrfs\""
            + " { print $1 }'); do btrfs inspect-internal dump-super /dev/$d | grep '^generation'; done", 60))
            .as("step 2: nothing mounted, nothing written").isEqualTo(before);
        machine.lap("preview");

        // 2b. (PS1b) The make page's Read the drives, as its run calls it: every drive a pool may take read once, a4
        //     refused for its snapshot; what each top folder holds is what du counts on the drives, the path on two
        //     drives counted among a1 to a3 alone; nothing mounted or written, the reading kept.
        Map<String, Long> du = new LinkedHashMap<>();
        for (String line : in("set -e; d() { lsblk -dnr -o NAME,SERIAL | awk -v s=incus_$1 '$2 == s { print $1 }'; };"
                + " for x in a1:$(d a1) a2:$(d a2)1 a3:$(d a3); do m=/mnt/du/${x%%:*}; mkdir -p $m;"
                + " mount -o ro,rescue=nologreplay /dev/${x#*:} $m; for t in videos downloads audio; do"
                + " printf '%s %s\\n' $t $(du -sb $m/$t | cut -f1); done; umount $m; done", 120).split("\n")) {
            String[] said = line.split(" ");
            du.merge(said[0], Long.parseLong(said[1]), Long::sum);
        }
        assertThat(said(JoinedPoolType.readCandidates(server, machine.shell(), DiskPools.Progress.NONE)))
            .as("step 2b: the run's words").isEqualTo("4 drives of " + DiskPools.nameOf(server)
                + " read; nothing was touched");
        JoinedPoolReadings.Kept reading = Objects.requireNonNull(JoinedPoolReadings.of(server), "step 2b: kept");
        JoinedPoolPreview page = Objects.requireNonNull(JoinedPoolType.previewKept(server, null));
        assertThat(page.candidates().stream().map(drive -> drive.serial() + " " + drive.taken() + " "
            + drive.refusals().stream().map(JoinedPoolMachine::said).toList()).toList())
            // In the machine's order of its drives, which its boot gives the four volumes as it likes (run 75 of
            // lane hh-gw named a1 last): what each says is the step's, never their order.
            .as("step 2b: every drive a pool may take, a4 refused in its row's words").containsExactlyInAnyOrder(
                "incus_a1 true []", "incus_a2 true []", "incus_a3 true []",
                "incus_a4 false [Refused: it holds 1 snapshot, snapshots-2024. In a pool it would show as a folder and"
                    + " count its files twice. Remove it, then tick it.]");
        Map<String, Long> folders = new LinkedHashMap<>();
        page.folders().forEach(top -> folders.put(top.name(), top.bytes()));
        assertThat(folders).as("step 2b: what each top folder holds, as du counts it on the drives").isEqualTo(du);
        assertThat(page.conflicts() + " " + page.loose()).as("step 2b: on two drives, beside the folders")
            .isEqualTo("1 1");
        assertThat(in("command -v mergerfs || echo none; findmnt -rn -o TARGET | sort; for d in $(lsblk -nr -o"
            + " NAME,FSTYPE | awk '$2 == \"btrfs\" { print $1 }'); do btrfs inspect-internal dump-super /dev/$d"
            + " | grep '^generation'; done", 60)).as("step 2b: nothing installed, mounted or written")
            .isEqualTo("none\n" + before);
        machine.lap("read the drives");

        // 3. Made through the product's own path on a machine without mergerfs, confirmed against the page's reading
        //    as its Make posts it: the making installs the pinned release first; joined, its area and ONE shared
        //    folder; owners, groups and modes kept; the loose file at a1's root; each member's mount given minutes;
        //    the state read finds no folder left outside.
        DiskPools.Made made = pools.make(server, new DiskPools.Request("tardis", List.of("incus_a1", "incus_a2",
            "incus_a3"), List.of(), JoinedPoolType.ID.getPath(), reading.token()), machine.shell(),
            DiskPools.Progress.NONE);
        assertThat(made.pool().get(DiskPoolModel.CONFLICTS)).as("step 3: the reading's count, never walked again")
            .isEqualTo(1L);
        assertThat(JoinedPoolReadings.of(server)).as("step 3: the reading forgotten once its drives are pooled")
            .isNull();
        assertThat(in("mergerfs --version | head -n 1", 30)).as("step 3: the pinned release, installed by the making")
            .startsWith("mergerfs v2.42.0");
        assertThat(in("grep -h '^TimeoutSec=' /etc/systemd/system/srv-pool-*.mount | sort -u", 30))
            .as("step 3: a member may take minutes to mount").isEqualTo("TimeoutSec=15min");
        assertThat(made.pool().get(DiskPoolModel.STATE) + " " + made.pool().get(DiskPoolModel.HEALTH))
            .as("step 3: ready, healthy: " + said(made.words())).isEqualTo("ready healthy");
        assertThat(in("findmnt -n -o FSTYPE,SOURCE /srv/pool/tardis", 30)).as("step 3: joined")
            .isEqualTo("fuse.mergerfs hoh-tardis");
        assertThat(in("cd " + FOLDER + " && stat -c '%n %u:%g %a' videos downloads audio downloads/x", 30))
            .as("step 3: files keep owner, group and mode").isEqualTo("videos 8001:8002 2775\ndownloads 8003:8003 777"
                + "\naudio 8001:8003 775\ndownloads/x 8003:8003 664");
        Row folder = Models.get(SharedFolderModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(folder.get(SharedFolderModel.GROUP_ID) + " " + folder.get(SharedFolderModel.INNER_GROUPS))
            .as("step 3: one shared folder, its group and its inner group").isEqualTo("8002 [8003]");
        assertThat(StorageAreas.of(server).stream().filter(area -> area.root().equals("/srv/pool/tardis"))
            .map(area -> area.kind().token()).toList()).as("step 3: its area").containsExactly(
                "hohenheim:joined_drives");
        String a1 = "/srv/pool/.tardis/" + uuidOf(made.pool(), "incus_a1");
        assertThat(in("ls " + a1 + " && ls " + a1 + "/shared/tardis", 30)).as("step 3: the loose file stays at the"
            + " root, every top folder moved").isEqualTo("key.pub\nshared\naudio\ndownloads\nvideos");
        machine.lap("make");
        List<String> stateArgs = new ArrayList<>(List.of("tardis", "state"));
        for (Row member : DiskPools.poolMembers(made.pool())) {
            stateArgs.add(member.get(DiskPoolMemberModel.FS_UUID));
        }
        assertThat(in(PrivilegedHelper.pool(machine.shell(), PrivilegedHelper.Verb.POOL_JOIN,
            stateArgs.toArray(String[]::new)), 30).lines().filter(line -> line.startsWith("@@outside "))
            .map(line -> line.substring(line.lastIndexOf(' ') + 1)).toList())
            .as("step 3: every top folder moved, written out").containsExactly("0", "0", "0");

        // 4. Writers: a Docker app and an unprivileged Incus system container, with the folder's groups; each writes
        //    and links downloads into videos, one inode through the join; FUSE passthrough is on.
        machine.startWriters(server);
        // The drive's own count first, then the join's, read after its attribute cache (1 s) ran out: run 11 read
        // the join's count right after the container's link and found 1; whether the drive held 2 then was not read.
        assertThat(in("for m in /srv/pool/.tardis/*; do [ -e $m/shared/tardis/downloads/ct.mkv ] && stat -c %h"
            + " $m/shared/tardis/downloads/ct.mkv; done; true", 30)).as("step 4: two names on the drive")
            .isEqualTo("2");
        assertThat(in("sleep 2; cd " + FOLDER + " && stat -c '%n %u:%g %a %h' downloads/docker.mkv downloads/ct.mkv"
            + " && [ $(stat -c %i downloads/docker.mkv) = $(stat -c %i videos/docker.mkv) ] && [ $(stat -c %i"
            + " downloads/ct.mkv) = $(stat -c %i videos/ct.mkv) ] && echo one-inode-each", 30))
            .as("step 4: each wrote with its numbers and linked, one inode through the join")
            .isEqualTo("downloads/docker.mkv 8004:8003 644 2\ndownloads/ct.mkv 1001500:8002 644 2\none-inode-each");
        assertThat(in("getfattr --only-values -n user.mergerfs.passthrough.io /srv/pool/tardis/.mergerfs"
            + " 2>/dev/null", 30))
            .as("step 4: FUSE passthrough on").isEqualTo("rw");
        machine.lap("writers");

        String others = in("for u in " + uuidOf(made.pool(), "incus_a1") + " " + uuidOf(made.pool(), "incus_a2")
            + "; do (cd /srv/pool/.tardis/$u/shared/tardis && find . -type f); done | sort -u", 30);

        // 5. a3 detached and the machine restarted: closed, nothing mounted at its place, a write refused there, the
        //    Docker app not running, the Incus container not started, one alert naming the drive's serial.
        machine.restartWithout("a3");
        pools.observe(server, machine.shell());
        Row pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH)).as("step 5: closed")
            .isEqualTo("not_mounted faulted");
        assertThat(in("findmnt -n /srv/pool/tardis || echo none; touch /srv/pool/tardis/x 2>&1 || true;"
            + " docker inspect -f '{{.State.Running}}' p2-writer; incus list p2-ct -f csv -c s", 60))
            .as("step 5: nothing mounted, a write refused, the apps not running")
            .isEqualTo("none\ntouch: cannot touch '/srv/pool/tardis/x': Operation not permitted\nfalse\nSTOPPED");
        assertThat(DiskPools.troubled(Map.of((Integer) server.get(HostModel.ID), server))).as("step 5: one alert")
            .singleElement().satisfies(trouble -> assertThat(said(trouble.words()))
                .startsWith("Closed: argon").contains(" is not there since ").contains("serial incus_a3"));
        assertThat(DiskPools.placeAway(server, "/srv/pool/tardis")).as("step 5: an app's start is refused").isNotNull();
        machine.lap("closed");

        // 6. Opened without it (its label typed): degraded, the apps start, argon's files absent, nothing else changed.
        assertThat(said(pools.openWithout(server, "tardis", "incus_a3", "argon", false, machine.shell())))
            .as("step 6: opened").startsWith("tardis is open without argon");
        pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.HEALTH)).as("step 6: degraded").isEqualTo("degraded");
        in("docker start p2-writer >/dev/null && incus start p2-ct", 60);
        assertThat(in("docker inspect -f '{{.State.Running}}' p2-writer; incus list p2-ct -f csv -c s;"
            + " cd " + FOLDER + " && find . -type f | sort", 30)).as("step 6: running; only argon's files gone")
            .isEqualTo("true\nRUNNING\n" + others);
        in("echo new > " + FOLDER + "/videos/argon.txt", 30);
        machine.lap("open without");

        // 7. a3 attached again: joined last at runtime, healthy, the paths on two drives counted exactly (info.nfo,
        //    and argon.txt written again while it was away).
        machine.attach("a3");
        pools.observe(server, machine.shell());
        pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.HEALTH) + " " + pool.get(DiskPoolModel.CONFLICTS))
            .as("step 7: healthy, two paths on two drives").isEqualTo("healthy 2");
        assertThat(in("getfattr --only-values -n user.mergerfs.branches /srv/pool/tardis/.mergerfs 2>/dev/null", 30))
            .as("step 7: argon last").endsWith("/srv/pool/.tardis/" + uuidOf(pool, "incus_a3") + "=RW");
        assertThat(in("cat " + FOLDER + "/videos/argon.txt", 30)).as("step 7: what apps saw keeps showing")
            .isEqualTo("new");

        // 7b. A folder whole on one drive, of the drive that stays and of the one that goes next: root's alone, a
        //     subvolume with its copies beside it, in no folder of the pool, no path on two drives, without a size limit.
        String staying = DiskPools.memberMountOf("tardis", uuidOf(pool, "incus_a1")) + "/.hohenheim-places";
        String going = DiskPools.memberMountOf("tardis", uuidOf(pool, "incus_a3")) + "/.hohenheim-places";
        VolumeOperations onDrive = VolumeOperations.forBackend(VolumeBackend.resolve(BtrfsVolumeKind.ID.toString()),
            machine.shell(), PrivilegedHelper.DRIVE_PLACES_SINCE);
        for (String root : List.of(staying, going)) {
            assertThat(onDrive.create(root + "/7/backups")).as("step 7b: made").isTrue();
            in("echo " + root + " > " + root + "/7/backups/data", 30);
        }
        String copy = onDrive.snapshot(staying + "/7/backups", "before");
        in("rm " + staying + "/7/backups/data", 30);
        onDrive.revert(staying + "/7/backups", copy);
        assertThat(in("cat " + staying + "/7/backups/data; stat -c %U:%a " + staying + "; find " + FOLDER
            + " -path '*places*'; ls /srv/pool/tardis", 30)).as("step 7b: put back, closed, unseen")
            .isEqualTo(staying + "\nroot:700\nshared");
        assertThatThrownBy(() -> onDrive.setQuota(staying + "/7/backups", 1_000_000L)).as("step 7b: no limit");
        assertThat(in(PrivilegedHelper.PATH + " pool-join tardis conflicts " + uuidOf(pool, "incus_a1") + " "
            + uuidOf(pool, "incus_a3"), 60)).as("step 7b: its paths are no paths of the pool")
            .doesNotContain("@@conflicts 3");
        machine.lap("back");

        // 8. In use, a reader holding a file of a1 open and both writers running, argon detached: its udev rule stops
        //    new files at once and marks it; the next look closes the pool (lazily: the reader keeps its file), nothing
        //    is mounted at its place, the place refuses a write, and the one alert says what was written last.
        String uuidA3 = uuidOf(pool, "incus_a3");
        in("mkfifo /run/p2b-reader && (nohup sh -c 'exec 3<" + FOLDER + "/videos/info.nfo; read x < /run/p2b-reader'"
            + " >/dev/null 2>&1 &)", 30);
        machine.detach("a3");
        assertThat(in("sleep 1; touch " + FOLDER + "/downloads/after-lost 2>&1 || true; cat"
            + " /run/hohenheim/pool-lost/tardis/" + uuidA3 + " >/dev/null && echo marked", 30))
            .as("step 8: no new file within a second, the mark there")
            .isEqualTo("touch: cannot touch '" + FOLDER + "/downloads/after-lost': Read-only file system\nmarked");
        pools.observe(server, machine.shell());
        pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH)).as("step 8: closed")
            .isEqualTo("not_mounted faulted");
        assertThat(in("findmnt -n /srv/pool/tardis || echo none; touch /srv/pool/tardis/x 2>&1 || true", 60))
            .as("step 8: nothing mounted, a write refused")
            .isEqualTo("none\ntouch: cannot touch '/srv/pool/tardis/x': Operation not permitted");
        assertThat(DiskPools.troubled(Map.of((Integer) server.get(HostModel.ID), server))).as("step 8: one alert")
            .singleElement().satisfies(trouble -> assertThat(said(trouble.words())).startsWith("Closed: argon")
                .contains("It went away while tardis was in use: what was written to it in its last 30 seconds may be"
                    + " lost.").contains("serial incus_a3"));
        // The drive that stayed keeps its folder with the pool closed; the one that went is no folder of the system's disk.
        onDrive.snapshot(staying + "/7/backups", "closed");
        RootFacts there = Objects.requireNonNull(RootFacts.read(machine.shell(), staying, List.of()));
        assertThat(there.source() + " " + there.mount()).as("step 8: the drive that stayed").isEqualTo(
            uuidOf(pool, "incus_a1") + " " + DiskPools.memberMountOf("tardis", uuidOf(pool, "incus_a1")));
        assertThat(Objects.requireNonNull(RootFacts.read(machine.shell(), going, List.of())).mount())
            .as("step 8: the drive that went").isEqualTo("/");
        assertThatThrownBy(() -> onDrive.create(going + "/8/backups")).as("step 8: nothing is made in its place");
        // The writers are no apps of this Hohenheim (it reaches the machine's shell, not its daemons): stopped here as
        // the look stops an app (DiskPoolJourneyTest), proving both stop on a closed place and start once it opens.
        assertThat(in("docker stop -t 5 p2-writer >/dev/null && incus stop p2-ct && docker inspect -f"
            + " '{{.State.Running}}' p2-writer && incus list p2-ct -f csv -c s", 120)).as("step 8: the writers stop")
            .isEqualTo("false\nSTOPPED");
        machine.lap("lost in use");

        // 9. argon attached again: the next look opens the pool with every drive, the mark is spent, healthy, the
        //    writers start and see argon's files.
        machine.attach("a3");
        pools.observe(server, machine.shell());
        pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH)).as("step 9: open, healthy")
            .isEqualTo("ready healthy");
        assertThat(DiskPools.poolMembers(pool)).as("step 9: no drive lost any more")
            .allMatch(member -> member.get(DiskPoolMemberModel.LOST_AT) == null);
        assertThat(in("ls -A /run/hohenheim/pool-lost/tardis; docker start p2-writer >/dev/null && incus start p2-ct"
            + " && docker exec p2-writer cat /data/videos/argon.txt && incus exec p2-ct -- cat /data/videos/on-a3.txt",
            120)).as("step 9: the mark spent; the writers run and see argon's files").isEqualTo("new\na3");
        machine.lap("open again");

        // 10. The way hardware loses a drive, with a Hohenheim app on the folder and the pool's watch waiting on the
        //     machine: a3 deleted from the SCSI bus. systemd unmounts its member and the join before Hohenheim acts;
        //     the watch's look stops the app within seconds; one alert says it was lost in use since its udev mark.
        //     Rescanned, a3 is back: the pool opens within seconds and the app runs again, reading a3's files.
        in("docker rm -f p2-writer >/dev/null && incus stop p2-ct", 120);
        // The controller's own record places apps (admitted and measured), as a server Hohenheim runs on does.
        HostFixtures.makeLocalPlaceable(2048);
        int app = poolApp(server, folder);
        new InstanceService().deploy(app);
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, app);
        assertThat(in("docker exec " + handle + " cat /data/videos/on-a3.txt", 60)).as("step 10: the app reads a3")
            .isEqualTo("a3");
        JoinedPoolWatch.install();
        Poll.until("the pool's watch waits on the machine", Duration.ofSeconds(60), Duration.ofMillis(500),
            () -> machine.shell().run("pgrep -f 'pool-join tardis [w]atch' >/dev/null", 30).ok());
        String device = in("basename $(readlink -f /dev/disk/by-uuid/" + uuidA3 + ")", 30);
        long lost = System.nanoTime();
        String deleted = in("date +%s; echo 1 > /sys/block/" + device + "/device/delete", 30);
        Poll.until("the app stopped by Hohenheim", Duration.ofSeconds(120), Duration.ofMillis(250),
            () -> InstanceModel.STATUS_ERROR.equals(statusOf(app)));
        long stoppedMs = (System.nanoTime() - lost) / 1_000_000L;
        machine.note("loss to app stopped: " + stoppedMs + " ms");
        assertThat(stoppedMs).as("step 10: stopped within seconds of the loss").isLessThan(30_000L);
        assertThat(in("docker inspect -f '{{.State.Running}}' " + handle, 60)).as("step 10: the app is stopped")
            .isEqualTo("false");
        String unmounted = in("journalctl -o short-unix --no-pager --since @" + deleted + " -u srv-pool-tardis.mount"
            + " | awk '/Deactivated|Unmounted/ { print $1; exit }'", 30);
        String finished = in("date -d \"$(docker inspect -f '{{.State.FinishedAt}}' " + handle + ")\" +%s.%N", 30);
        machine.note("join unmounted by systemd at " + unmounted + ", app stopped at " + finished);
        assertThat(Double.parseDouble(unmounted)).as("step 10: systemd unmounted the join before Hohenheim acted")
            .isLessThan(Double.parseDouble(finished));
        long mark = Long.parseLong(in("cat /run/hohenheim/pool-lost/tardis/" + uuidA3, 30));
        pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH)).as("step 10: closed")
            .isEqualTo("not_mounted faulted");
        assertThat(DiskPools.poolMembers(pool).stream().filter(member -> uuidA3.equals(member.get(
            DiskPoolMemberModel.FS_UUID))).map(member -> ((Instant) member.get(DiskPoolMemberModel.AWAY_SINCE))
            .getEpochSecond()).toList()).as("step 10: away since the udev mark").containsExactly(mark);
        assertThat(DiskPools.troubled(Map.of((Integer) server.get(HostModel.ID), server))).as("step 10: one alert")
            .singleElement().satisfies(trouble -> assertThat(said(trouble.words())).startsWith("Closed: argon")
                .contains("It went away while tardis was in use").contains("serial incus_a3"));
        machine.lap("hardware loss");
        long back = System.nanoTime();
        in("for h in /sys/class/scsi_host/host*/scan; do echo '- - -' > $h; done; udevadm settle", 120);
        Poll.until("the pool open and the app running", Duration.ofSeconds(180), Duration.ofMillis(250),
            () -> InstanceModel.STATUS_RUNNING.equals(statusOf(app)) && "ready".equals(Models.get(DiskPoolModel.class)
                .findNamed(server.get(HostModel.ID), "tardis").get(DiskPoolModel.STATE)));
        long backMs = (System.nanoTime() - back) / 1_000_000L;
        machine.note("return to app running: " + backMs + " ms");
        assertThat(backMs).as("step 10: open and running within seconds of the return").isLessThan(60_000L);
        assertThat(in("docker exec " + handle + " cat /data/videos/on-a3.txt", 60))
            .as("step 10: the app runs again on the place opened now and reads a3's files").isEqualTo("a3");
        pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.HEALTH)).as("step 10: healthy").isEqualTo("healthy");
        new InstanceService().destroy(app);
        HardDeletes.where(Models.get(SharedFolderUseModel.class), SharedFolderUseModel.INSTANCE_ID.eq(app));
        machine.lap("hardware return");

        // 11. Taken apart once the reader let go and the writers stopped: release ran, nothing mounted, the units and
        //     the rule gone, every drive keeps its folders with the owners, groups and modes the making kept, and the
        //     folder and its numbers are gone from Hohenheim and from the machine's ledger with nothing pending.
        in("echo done > /run/p2b-reader; sleep 2", 120);
        List<String> uuids = new ArrayList<>();
        for (String drive : List.of("incus_a1", "incus_a2", "incus_a3")) {
            uuids.add(uuidOf(pool, drive));
        }
        assertThat(said(pools.takeApart(server, "tardis", "tardis", machine.shell()))).as("step 11: taken apart")
            .startsWith("tardis on " + server.get(HostModel.NAME) + " is taken apart: its drives keep every file");
        assertThat(in("findmnt -rn -o TARGET | grep -c /srv/pool || true; ls /etc/systemd/system | grep -c"
            + " 'srv-pool\\|hohenheim-pool' || true; ls /etc/udev/rules.d | grep -c hohenheim-pool || true;"
            + " cat /etc/hohenheim/shared-groups; ls -A /srv/pool 2>/dev/null; true", 60))
            .as("step 11: nothing mounted, no unit, no rule, an empty ledger").isEqualTo("0\n0\n0");
        assertThat(machine.keptOnDrives(uuids)).as("step 11: every drive keeps its folders as the making kept them")
            .isEqualTo("videos 8001:8002 2775\ndownloads 8003:8003 777\n".repeat(3));
        assertThat(Models.get(SharedFolderModel.class).findNamed(server.get(HostModel.ID), "tardis"))
            .as("step 11: the folder is gone").isNull();
        assertThat(Models.get(SharedGroupReleaseModel.class).find().noCache()
            .where(SharedGroupReleaseModel.SERVER_ID.eq(server.get(HostModel.ID))).all())
            .as("step 11: nothing pending").isEmpty();
        machine.lap("taken apart");
    }

    /** @return a Hohenheim app on the controller's own server (the machine's Docker) reading {@code folder} at /data */
    private static int poolApp(@NonNull Row server, @NonNull Row folder) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "alpine");
        settings.put("tag", "3.21");
        // It ends on SIGTERM, as a real app does: the time measured is Hohenheim's, never a stop's grace run out.
        settings.put("command", "/bin/sh -c \"trap 'exit 0' TERM; while true; do sleep 1; done\"");
        settings.put("memory_limit_mb", 64);
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "p2d-reader");
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, server.get(HostModel.ID));
        Models.get(InstanceModel.class).save(row);
        int app = row.get(InstanceModel.ID);
        Row use = Models.get(SharedFolderUseModel.class).createEmptyRow();
        use.set(SharedFolderUseModel.FOLDER_ID, folder.get(SharedFolderModel.ID));
        use.set(SharedFolderUseModel.INSTANCE_ID, app);
        use.set(SharedFolderUseModel.CONTAINER_PATH, "/data");
        use.set(SharedFolderUseModel.WRITES, false);
        Models.get(SharedFolderUseModel.class).save(use);
        return app;
    }

    /** @return the app's status as Hohenheim records it now */
    private static String statusOf(int app) {
        return Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(app)).first()
            .get(InstanceModel.STATUS);
    }

    @AfterAll
    static void tearDown() {
        if (machine != null) {
            machine.close();
        }
    }

    /** The making of the pool tardis of these drives, of drives as they are. */
    private static DiskPools.@NonNull Request request(@NonNull String... serials) {
        return new DiskPools.Request("tardis", List.of(serials), List.of(), JoinedPoolType.ID.getPath());
    }

    private static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        return machine.in(script, timeoutSeconds);
    }
}
