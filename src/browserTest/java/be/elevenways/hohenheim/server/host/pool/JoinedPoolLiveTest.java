package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.model.SharedGroupReleaseModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.ProcessDockerTransport;
import be.elevenways.hohenheim.server.host.AccessWalk;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.instance.AccessRepairs;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A pool of drives as they are on real kernel code: one throwaway Incus virtual machine on the test server with four
 * sparse block volumes holding Btrfs filesystems full of files, the REAL helper installed into it by install-host.sh
 * with those drives allowed, mergerfs installed from its pinned release by the making itself (nothing installed by
 * hand), and Hohenheim judging, making, closing and opening the pool through its host shell seam; a Docker container
 * and an unprivileged Incus system container write through the pool's folder, Repair access walks its drives (preview,
 * repair, a second repair that changes nothing, then writers that change what another made), what every way in makes
 * in a shared folder takes its access there and on a plain Btrfs folder, and the folder puts right by itself what no
 * setting covers, the drives' checks run on
 * the kernel's own scrub (a damaged block named by its file, followed across a restart of the controller, held while
 * the pool is closed), and a Hohenheim app on the machine's Docker daemon is stopped and started by the pool's watch as
 * hardware loses and returns a drive.
 *
 * AIDEV-NOTE: the machine and its volumes are named {@code r1-<random>} (the last wave that ran it on the shared test
 * server) and deleted at the end, also when a step
 * fails. The volumes are 20 GiB each, sparse (a few MiB written), so the join's 15 GiB minimum free room on a member
 * still takes new files. The pool belongs to the controller's own server record, whose shell is the machine's and whose
 * Docker daemon is the machine's (reached over the test server's ssh and {@code incus exec}), so Hohenheim deploys,
 * stops and starts a real app there; the by-hand writers run with the groups the folder's row holds.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class JoinedPoolLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");

    /** The drives, by their device name in the machine: three to join and one holding a snapshot. */
    private static final List<String> DRIVES = List.of("a1", "a2", "a3", "a4");

    private static LiveIncusHost daystrom;
    private static String vm;
    private static final List<String> SECONDS = new ArrayList<>();

    @Test
    void drivesAsTheyAreAreJoinedClosedAndOpenedWithoutOneOnRealKernelCode() throws Exception {
        long started = System.nanoTime();
        daystrom = LiveIncusHost.requirePrimary();
        vm = "r1-" + UUID.randomUUID().toString().substring(0, 8);
        String images = daystrom.hostCommand("incus", "image", "list", "-f", "csv", "-c", "f");
        try {
            for (String drive : DRIVES) {
                daystrom.hostCommand(120, "incus", "storage", "volume", "create", "default", vm + "-" + drive,
                    "--type=block", "size=20GiB");
            }
            daystrom.hostCommand(900, "incus", "init", "images:debian/13", vm, "--vm", "-c", "limits.cpu=2", "-c",
                "limits.memory=2GiB", "-c", "security.secureboot=false");
            for (String drive : DRIVES) {
                daystrom.hostCommand(120, "incus", "storage", "volume", "attach", "default", vm + "-" + drive, vm,
                    drive);
            }
            daystrom.hostCommand(120, "incus", "start", vm);
            agent();
            in("apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends"
                + " btrfs-progs gdisk sudo acl attr e2fsprogs curl ca-certificates docker.io docker-cli incus"
                + " dnsmasq-base nftables samba smbclient >/dev/null", 900);
            // Fetched while the drives are made: the writers' images.
            in("(docker pull -q alpine:3.21 >/dev/null 2>&1 &); incus admin init --minimal"
                + " && (incus image copy images:alpine/3.21 local: --alias p2-alpine >/dev/null 2>&1 &)", 300);
            lap("machine");

            // 1. Three populated Btrfs drives (a1 whole, a2 on partition 1, a3 labelled argon), a path on a1 and a3
            //    with other content, a hard link pair on a2, top folders with the facts file's groups, a loose file at
            //    a1's root; a4 holds a snapshot. The real installer allows the four.
            in("set -e; d() { lsblk -dnr -o NAME,SERIAL | awk -v s=incus_$1 '$2 == s { print $1 }'; };"
                + " A1=$(d a1); A2=$(d a2); A3=$(d a3); A4=$(d a4);"
                + " sgdisk -o -n 1:0:0 -t 1:8300 /dev/$A2 >/dev/null; udevadm settle;"
                + " for i in $(seq 1 20); do [ -b /dev/${A2}1 ] && break; sleep 0.5; done; mkfs.btrfs -q -f /dev/$A1;"
                + " mkfs.btrfs -q -f /dev/${A2}1; mkfs.btrfs -q -f -L argon /dev/$A3;"
                + " mkfs.btrfs -q -f -L belzagor /dev/$A4;"
                + " for x in a1:$A1 a2:${A2}1 a3:$A3 a4:$A4; do n=${x%%:*}; m=/mnt/p/$n; mkdir -p $m;"
                + " mount /dev/${x#*:} $m;"
                + " mkdir $m/videos $m/downloads $m/audio; chown 8001:8002 $m/videos; chmod 2775 $m/videos;"
                + " chown 8003:8003 $m/downloads; chmod 0777 $m/downloads; chown 8001:8003 $m/audio;"
                + " chmod 0775 $m/audio; echo $n > $m/videos/on-$n.txt; done;"
                + " echo key > /mnt/p/a1/key.pub; head -c 1048576 /dev/urandom > /mnt/p/a2/downloads/x;"
                + " chown 8003:8003 /mnt/p/a2/downloads/x; chmod 0664 /mnt/p/a2/downloads/x;"
                + " ln /mnt/p/a2/downloads/x /mnt/p/a2/videos/x; echo one > /mnt/p/a1/videos/info.nfo;"
                + " echo other > /mnt/p/a3/videos/info.nfo; echo argon-old > /mnt/p/a3/videos/argon.txt;"
                + " head -c 8388608 /dev/urandom > /mnt/p/a1/videos/film.mkv;"
                + " btrfs subvolume snapshot -r /mnt/p/a4 /mnt/p/a4/snapshots-2024 >/dev/null;"
                + " for n in a1 a2 a3 a4; do umount /mnt/p/$n; done", 120);
            // The script's argument is quoted for the test server's shell, so the file is written inside the machine.
            HostShell.Result pushed = daystrom.hostCommandGiving(Files.readString(HostFixtures.INSTALLER), 120, "incus",
                "exec", vm, "-T", "--", "sh", "-c", HostShell.quote("cat > /root/install-host.sh"));
            assertThat(pushed.exitCode()).as("the installer pushed into the machine: " + pushed.text()).isZero();
            in("useradd --system --user-group --shell /usr/sbin/nologin hohenheim && bash /root/install-host.sh"
                + " --helper-only --volume-root /srv/hoh-volumes --pool-drive incus_a1 --pool-drive incus_a2"
                + " --pool-drive incus_a3 --pool-drive incus_a4 >/dev/null", 300);
            // mergerfs is NOT installed here: the making installs it through the helper, as an operator's making on a
            // fresh server does.
            assertThat(in("command -v mergerfs || echo none", 30)).as("step 1: no mergerfs yet").isEqualTo("none");
            lap("drives");

            // The controller's own record reaches the machine wherever Hohenheim opens its shell, and its Docker daemon
            // is the machine's; every other record keeps its real shell.
            HostShell.Shells before = HostShell.SHELLS.installed();
            HostShell.Shells real = HostShell.SHELLS.require();
            HostShell.SHELLS.install(row -> row == null
                || Objects.equals(row.get(HostModel.ID), HostModel.localHostId()) ? SHELL : real.of(row));
            DockerClient.overrideLocalTransportForTest(() -> new ProcessDockerTransport(List.of("ssh", "-o",
                "BatchMode=yes", "-o", "ConnectTimeout=10", "--", daystrom.trustTarget(), "incus", "exec", vm, "-T",
                "--", "docker", "system", "dial-stdio")));
            // Its apps' network policy is applied by nft in the machine's own kernel, as on a server Hohenheim runs on.
            WorkloadNetworkPolicy.overrideForTest(new WorkloadNetworkPolicy((args, stdin) -> {
                StringBuilder nft = new StringBuilder("nft");
                args.forEach(arg -> nft.append(' ').append(HostShell.quote(arg)));
                return NftRunner.Result.of(List.of("ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10", "--",
                    daystrom.trustTarget(), "incus", "exec", vm, "-T", "--", "sh", "-c",
                    HostShell.quote(nft.toString())), stdin, 60);
            }, () -> true));
            try {
                Db.run(APP.database(), () -> {
                    HostFixtures.LocalHostState local = HostFixtures.captureLocal();
                    try {
                        journey(Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId())));
                    } finally {
                        local.restore();
                    }
                });
            } finally {
                WorkloadNetworkPolicy.overrideForTest(null);
                DockerClient.overrideLocalTransportForTest(null);
                HostShell.SHELLS.restoreInstalled(before);
            }
        } finally {
            SECONDS.add("whole " + (System.nanoTime() - started) / 1_000_000_000L + " s");
        }
    }

    private static void journey(@NonNull Row server) {
        DiskPools pools = new DiskPools();

        // 2. The preview: a4's snapshot refused by name; then the three, nothing touched (mounts and drives read back).
        String before = in("findmnt -rn -o TARGET | sort; for d in $(lsblk -nr -o NAME,FSTYPE | awk '$2 == \"btrfs\""
            + " { print $1 }'); do btrfs inspect-internal dump-super /dev/$d | grep '^generation'; done", 60);
        assertThat(said(pools.preview(server, request("incus_a1", "incus_a4"), SHELL))).as("step 2: refused")
            .contains("The drive incus_a4 holds 1 snapshot, snapshots-2024: in a pool it would show as a folder and"
                + " count its files twice. Remove it, then take the drive.");
        String preview = said(pools.preview(server, request("incus_a1", "incus_a2", "incus_a3"), SHELL));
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
        lap("preview");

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
        Microcopy read = JoinedPoolType.readCandidates(server, SHELL, DiskPools.Progress.NONE);
        assertThat(said(read)).as("step 2b: the run's words").isEqualTo("4 drives of " + DiskPools.nameOf(server)
            + " read; nothing was touched");
        JoinedPoolReadings.Kept reading = Objects.requireNonNull(JoinedPoolReadings.of(server), "step 2b: kept");
        JoinedPoolPreview page = Objects.requireNonNull(JoinedPoolType.previewKept(server, null));
        assertThat(page.candidates().stream().map(drive -> drive.serial() + " " + drive.taken() + " "
            + drive.refusals().stream().map(JoinedPoolLiveTest::said).toList()).toList())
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
        lap("read the drives");

        // 3. Made through the product's own path on a machine without mergerfs, confirmed against the page's reading
        //    as its Make posts it: the making installs the pinned release first; joined, its area and ONE shared
        //    folder; owners, groups and modes kept; the loose file at a1's root; each member's mount given minutes;
        //    the state read finds no folder left outside.
        DiskPools.Made made = pools.make(server, new DiskPools.Request("tardis", List.of("incus_a1", "incus_a2",
            "incus_a3"), List.of(), JoinedPoolType.ID.getPath(), reading.token()), SHELL, DiskPools.Progress.NONE);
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
        String folderPath = "/srv/pool/tardis/shared/tardis";
        assertThat(in("cd " + folderPath + " && stat -c '%n %u:%g %a' videos downloads audio downloads/x", 30))
            .as("step 3: files keep owner, group and mode")
            .isEqualTo("videos 8001:8002 2775\ndownloads 8003:8003 777\naudio 8001:8003 775\n"
                + "downloads/x 8003:8003 664");
        Row folder = Models.get(SharedFolderModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(folder.get(SharedFolderModel.GROUP_ID) + " " + folder.get(SharedFolderModel.INNER_GROUPS))
            .as("step 3: one shared folder, its group and its inner group").isEqualTo("8002 [8003]");
        assertThat(StorageAreas.of(server).stream().filter(area -> area.root().equals("/srv/pool/tardis"))
            .map(area -> area.kind().token()).toList()).as("step 3: its area").containsExactly(
                "hohenheim:joined_drives");
        String a1 = "/srv/pool/.tardis/" + uuidOf(made.pool(), "incus_a1");
        assertThat(in("ls " + a1 + " && ls " + a1 + "/shared/tardis", 30)).as("step 3: the loose file stays at the"
            + " root, every top folder moved").isEqualTo("key.pub\nshared\naudio\ndownloads\nvideos");
        lap("make");
        List<String> stateArgs = new ArrayList<>(List.of("tardis", "state"));
        for (Row member : DiskPools.poolMembers(made.pool())) {
            stateArgs.add(member.get(DiskPoolMemberModel.FS_UUID));
        }
        assertThat(in(PrivilegedHelper.pool(SHELL, PrivilegedHelper.Verb.POOL_JOIN, stateArgs.toArray(String[]::new)),
            30).lines().filter(line -> line.startsWith("@@outside ")).map(line -> line.substring(line.lastIndexOf(' ')
            + 1)).toList()).as("step 3: every top folder moved, written out").containsExactly("0", "0", "0");

        // 4. Writers: a Docker app and an unprivileged Incus system container, with the folder's groups; each writes
        //    and links downloads into videos, one inode through the join; FUSE passthrough is on.
        StorageAreas.Area area = SharedFoldersOf.area(server);
        StorageAreas.operations(server, area).mapGroup(folderPath);
        StorageAreas.operations(server, area).mapInnerGroup(folderPath, 8003);
        in("docker run --rm --user 8004:8003 --group-add 8002 -v " + folderPath + ":/data alpine:3.21 sh -c"
            + " 'echo d > /data/downloads/docker.mkv && ln /data/downloads/docker.mkv /data/videos/docker.mkv'"
            + " && docker run -d --name p2-writer --restart unless-stopped --user 8004:8003 --group-add 8002 -v "
            + folderPath + ":/data alpine:3.21 sleep 100000 >/dev/null", 300);
        // Incus reads root's subordinate groups when it starts: the folder's groups mapped above take with a restart.
        in("systemctl restart incus; for i in $(seq 1 60); do incus image info p2-alpine >/dev/null 2>&1 && break;"
            + " sleep 2; done;"
            + " incus init p2-alpine p2-ct -c boot.autostart=false -c raw.idmap=\"$(printf 'gid 8002 8002\\ngid 8003"
            + " 8003')\" >/dev/null && incus config device add p2-ct data disk source=" + folderPath + " path=/data"
            + " >/dev/null && incus start p2-ct && incus exec p2-ct --user 1500 --group 8002 -- sh -c 'echo c >"
            + " /data/downloads/ct.mkv && ln /data/downloads/ct.mkv /data/videos/ct.mkv'", 300);
        // The drive's own count first, then the join's, read after its attribute cache (1 s) ran out: run 11 read
        // the join's count right after the container's link and found 1; whether the drive held 2 then was not read.
        assertThat(in("for m in /srv/pool/.tardis/*; do [ -e $m/shared/tardis/downloads/ct.mkv ] && stat -c %h"
            + " $m/shared/tardis/downloads/ct.mkv; done; true", 30)).as("step 4: two names on the drive")
            .isEqualTo("2");
        assertThat(in("sleep 2; cd " + folderPath + " && stat -c '%n %u:%g %a %h' downloads/docker.mkv downloads/ct.mkv"
            + " && [ $(stat -c %i downloads/docker.mkv) = $(stat -c %i videos/docker.mkv) ] && [ $(stat -c %i"
            + " downloads/ct.mkv) = $(stat -c %i videos/ct.mkv) ] && echo one-inode-each", 30))
            .as("step 4: each wrote with its numbers and linked, one inode through the join")
            .isEqualTo("downloads/docker.mkv 8004:8003 644 2\ndownloads/ct.mkv 1001500:8002 644 2\none-inode-each");
        assertThat(in("getfattr --only-values -n user.mergerfs.passthrough.io /srv/pool/tardis/.mergerfs"
            + " 2>/dev/null", 30))
            .as("step 4: FUSE passthrough on").isEqualTo("rw");
        lap("writers");

        // 4b. (RA1) Repair access on real drives, shaped as Gobelijn's: a top folder of another group (backups,
        //     1000:1000), a root-owned 0755 folder in audio with a root file, a file moved by rename from downloads
        //     into videos (keeping 8003), a link pointing outside the folder, and 50,000 files on a1 to time it. An
        //     application-shaped writer (its own number, the folder's groups as extra groups, umask 022) is refused
        //     in the root-owned folder before the repair.
        String a1Folder = a1 + "/shared/tardis";
        // backups is made as Gobelijn's is (1000:1000 0755, no default ACL, no setgid bit), not as the folder's
        // default ACL and setgid bit would make it.
        in("cd " + folderPath + " && mkdir backups && setfacl -b backups && chmod g-s backups && chmod 0755 backups"
            + " && chown 1000:1000 backups && echo b > backups/b && chmod 0644 backups/b"
            + " && chown 1000:1000 backups/b && mkdir audio/music && chmod 0755 audio/music"
            + " && echo x > audio/music/a.flac"
            + " && echo m > downloads/moved.nfo && chgrp 8003 downloads/moved.nfo && mv downloads/moved.nfo"
            + " videos/moved.nfo && ln -s /etc/shadow audio/music/link && mkdir -p " + a1Folder + "/audio/bulk && cd "
            + a1Folder + "/audio/bulk && for d in $(seq 1 100); do mkdir d$d && (cd d$d && seq 1 500 | xargs touch);"
            + " done", 300);
        String writer = "docker run --rm --user 8004:8004 --group-add 8002 --group-add 8003 -v " + folderPath
            + ":/data alpine:3.21 sh -c ";
        assertThat(SHELL.run(writer + "'umask 022; touch /data/audio/music/before.flac' 2>&1", 120).text())
            .as("step 4b: a writer refused in the root-owned folder before the repair").contains("Permission denied");
        //     (R1) What anyone may change, as Gobelijn's old chmod 777 left it, in downloads (0777 on every drive): a
        //     file (0666), a program (0777), a file whose group lacks write and is none of the folder's, a set-id file,
        //     a link and a folder anyone may change holding such a file. A user of no group of the folder reads,
        //     changes, makes and deletes there before the repair.
        String open = "downloads/open.f downloads/open.x downloads/nogw.f downloads/setid.x downloads/open.d"
            + " downloads/open.d/in.f";
        in("cd " + folderPath + "/downloads && echo o > open.f && chmod 0666 open.f && echo x > open.x && chmod 0777"
            + " open.x && echo g > nogw.f && chgrp 1000 nogw.f && chmod 0646 nogw.f && echo s > setid.x && chmod 4777"
            + " setid.x && ln -s open.f link.f && mkdir open.d && chmod 00777 open.d && echo i > open.d/in.f"
            + " && chmod 0666 open.d/in.f", 60);
        assertThat(tries("9302:9302", folderPath, "downloads", "cat open.f", "echo w >> open.f", "touch outsider.f",
            "rm outsider.f", "echo w >> open.d/in.f")).as("step 4b: before, anyone changes, makes and deletes there")
            .isEqualTo("yes\nyes\nyes\nyes\nyes");
        String openStats = "sleep 2; cd " + folderPath + " && stat -c '%n %u:%g %a' downloads " + open;
        assertThat(in(openStats, 30)).as("step 4b: what anyone may change, before").isEqualTo(
            "downloads 8003:8003 777\ndownloads/open.f 0:0 666\ndownloads/open.x 0:0 777\ndownloads/nogw.f 0:1000"
            + " 646\ndownloads/setid.x 0:0 4777\ndownloads/open.d 0:0 777\ndownloads/open.d/in.f 0:0 666");
        String stats = "sleep 2; cd " + folderPath + " && stat -c '%n %u:%g %a' audio audio/music audio/music/a.flac"
            + " videos/moved.nfo downloads/docker.mkv backups backups/b /etc/shadow";
        assertThat(in(stats, 30)).as("step 4b: before").isEqualTo("audio 8001:8003 775\naudio/music 0:0 755\n"
            + "audio/music/a.flac 0:0 644\nvideos/moved.nfo 0:8003 644\ndownloads/docker.mkv 8004:8003 644\n"
            + "backups 1000:1000 755\nbackups/b 1000:1000 644\n/etc/shadow 0:42 640");
        // Each drive's entries by inode, link names apart: what changed is counted once per file, as the walk does.
        String snapshot = "for m in /srv/pool/.tardis/*; do (cd $m/shared/tardis && find . -path ./backups -prune -o"
            + " ! -type l -printf \"${m##*/} %i %G %m\\n\"); done | sort -u";
        in(snapshot + " > /root/ra1-before", 120);
        //     The preview (closing to others, the default) counts and changes nothing: every drive's groups and rights
        //     read back the same.
        Row tardis = Objects.requireNonNull(Models.get(SharedFolderModel.class).findById(folder.get(
            SharedFolderModel.ID)));
        String previewed = said(AccessRepairs.preview(tardis, null, true));
        assertThat(in(snapshot + " | cmp - /root/ra1-before && echo same", 120)).as("step 4b: the preview changed"
            + " nothing").isEqualTo("same");
        //     The repair: per top folder its own group, backups left alone and named, owners kept, the link's target
        //     untouched, what anyone may change closed to others; its counts are exactly what changed on the drives,
        //     and they are the preview's.
        long walking = System.nanoTime();
        String repaired = said(AccessRepairs.repair(tardis, null, true, new AccessRepairs.Progress() {
            @Override
            public void walked(AccessRepairs.@NonNull Tally tally) {
            }

            @Override
            public boolean stopRequested() {
                return false;
            }
        }));
        long walkMs = (System.nanoTime() - walking) / 1_000_000L;
        AccessRepairs.Tally tally = Objects.requireNonNull(AccessRepairs.lastOf(Objects.requireNonNull(
            Models.get(SharedFolderModel.class).findById(folder.get(SharedFolderModel.ID)))));
        SECONDS.add("repair access: " + tally.walked() + " entries in " + walkMs + " ms, "
            + (tally.walked() * 1000L / Math.max(1L, walkMs)) + " entries/s, " + tally.entries() + " changed");
        assertThat(in(stats, 30)).as("step 4b: THE ASSERTION, after").isEqualTo("audio 8001:8003 2775\n"
            + "audio/music 0:8003 2775\naudio/music/a.flac 0:8003 664\nvideos/moved.nfo 0:8002 664\n"
            + "downloads/docker.mkv 8004:8003 664\nbackups 1000:1000 755\nbackups/b 1000:1000 644\n"
            + "/etc/shadow 0:42 640");
        in(snapshot + " > /root/ra1-after", 120);
        assertThat(tally.groups() + " " + tally.modes() + " " + tally.closed())
            .as("step 4b: THE ASSERTION, its counts are what changed").isEqualTo(changed("/root/ra1-before",
                "/root/ra1-after"));
        assertThat(tally.walked()).as("step 4b: the 50,000 files walked").isGreaterThan(50_000L);
        assertThat(repaired).as("step 4b: its words").contains("Access of tardis repaired, walked: ")
            .contains("backups keeps its own group 1000: no app of this folder reaches it.")
            .contains("Each of its 3 drives was walked on its own.")
            .contains("Files and folders anyone could change, now closed to everyone outside their group, who still"
                + " read them: " + tally.closed() + ".")
            .contains("Left as they are: files and folders anyone may change (1),");
        String counts = repaired.substring(repaired.indexOf("changed: ") + "changed: ".length(),
            repaired.indexOf(").") + 2);
        assertThat(previewed).as("step 4b: the preview said the same counts (" + counts + ")")
            .contains("it would change " + counts).contains("Files and folders anyone may change that it would close"
                + " to everyone outside their group, who still read them: " + tally.closed() + ".")
            .contains("Nothing was changed.");
        //     (R1) Closed once the group's rights were right: the set-id file and the folder of another group left;
        //     a user of no group of the folder still reads but no longer changes, makes or deletes; a second member
        //     of the group still does all three.
        assertThat(in(openStats, 30)).as("step 4b: THE ASSERTION, closed to others with the group's rights")
            .isEqualTo("downloads 8003:8003 2775\ndownloads/open.f 0:8003 664\ndownloads/open.x 0:8003 775\n"
                + "downloads/nogw.f 0:8003 664\ndownloads/setid.x 0:0 4777\ndownloads/open.d 0:8003 2775\n"
                + "downloads/open.d/in.f 0:8003 664");
        assertThat(tries("9302:9302", folderPath, "downloads", "cat open.f", "echo w >> open.f", "touch outsider.f",
            "rm open.x", "echo w >> open.d/in.f")).as("step 4b: THE ASSERTION, no group of the folder: reads only")
            .isEqualTo("yes\nno\nno\nno\nno");
        assertThat(tries("8005:8005 --group-add 8003", folderPath, "downloads", "echo m >> open.f",
            "echo m >> open.d/in.f", "touch member.f", "rm member.f open.x"))
            .as("step 4b: THE ASSERTION, a second member of the group changes, makes and deletes").isEqualTo(
                "yes\nyes\nyes\nyes");
        //     A second repair changes nothing.
        String again = said(AccessRepairs.repair(Objects.requireNonNull(Models.get(SharedFolderModel.class)
            .findById(folder.get(SharedFolderModel.ID))), null, true, new AccessRepairs.Progress() {
                @Override
                public void walked(AccessRepairs.@NonNull Tally seen) {
                }

                @Override
                public boolean stopRequested() {
                    return false;
                }
            }));
        assertThat(again).as("step 4b: THE ASSERTION, a second repair changes nothing")
            .contains("changed: 0 (their group: 0, the group's rights: 0, the group's rights on what is made in a"
                + " folder: 0).");
        //     The writer creates, renames and deletes in audio and in the once root-owned folder; a second writer
        //     edits the first one's file.
        in(writer + "'umask 022; echo a > /data/audio/new.flac && mv /data/audio/new.flac /data/audio/kept.flac"
            + " && echo n > /data/audio/music/n.flac && mv /data/audio/music/n.flac /data/audio/music/m.flac"
            + " && rm /data/audio/music/a.flac'", 120);
        in("docker run --rm --user 8005:8005 --group-add 8002 --group-add 8003 -v " + folderPath + ":/data alpine:3.21"
            + " sh -c 'umask 022; echo more >> /data/audio/kept.flac && echo more >> /data/audio/music/m.flac'", 120);
        assertThat(in("sleep 2; cd " + folderPath + " && stat -c '%n %u:%g %a' audio/kept.flac audio/music/m.flac"
            + " && cat audio/kept.flac audio/music/m.flac && ls audio/music", 30))
            .as("step 4b: THE ASSERTION, both writers changed what the other made, in the folder's group")
            .isEqualTo("audio/kept.flac 8004:8003 664\naudio/music/m.flac 8004:8003 664\na\nmore\nn\nmore\n"
                + "link\nm.flac");
        in("rm -rf " + a1Folder + "/audio/bulk /root/ra1-before /root/ra1-after && cd " + folderPath + "/downloads"
            + " && rm -rf open.f nogw.f setid.x link.f open.d", 120);
        lap("repair access");

        // 4c. (NA1) What is made in a shared folder takes its access whoever makes it, on a plain Btrfs folder (the
        //     helper's volume root made a Btrfs filesystem for the step, the folder given its group 8010 by the
        //     helper's volume-share, as an area's folder is) and in audio through
        //     the join after 4b's repair: a writer with umask 077, root (umask 022), an app-shaped writer (its own
        //     number, the folder's groups as extra groups, umask 022), an SMB client (Samba with the share settings
        //     files-serve writes) and an SFTP upload (the helper's volume-files, as the file manager's tree writes)
        //     each make a file and a folder; a second writer of the groups then changes and deletes every one.
        Instant before4c = Now.instant();
        String plain = "/srv/hoh-volumes/shared/plain";
        in("! mountpoint -q /srv/hoh-volumes && truncate -s 1G /var/tmp/na1-plain.img && mkfs.btrfs -q -f"
            + " /var/tmp/na1-plain.img && mkdir -p /srv/hoh-volumes && mount -o loop /var/tmp/na1-plain.img"
            + " /srv/hoh-volumes && mkdir -p " + plain, 60);
        VolumeOperations plainOps = VolumeOperations.forBackend(HostFixtures.btrfs(), SHELL);
        plainOps.share(plain, 8010);
        VolumeOperations poolOps = StorageAreas.operations(server, area);
        String smbShare = String.join("\n", "\tread only = no", "\tvalid users = na1smb", "\tcreate mask = 0664",
            "\tforce create mode = 0664", "\tdirectory mask = 2775", "\tforce directory mode = 2775",
            "\tinherit acls = no", "\tmap archive = no", "\toplocks = no", "\tlevel2 oplocks = no");
        in("for g in 8002 8003 8010; do getent group $g >/dev/null || groupadd -g $g hohenheim-$g; done"
            + " && useradd -M -s /usr/sbin/nologin -G hohenheim-8002,hohenheim-8003,hohenheim-8010 na1smb"
            + " && printf 'pw\\npw\\n' | smbpasswd -s -a na1smb >/dev/null && cat > /etc/samba/smb.conf <<'EOF'\n"
            + "[global]\n\tserver min protocol = SMB3_00\n[plain]\n\tpath = " + plain + "\n" + smbShare
            + "\n[tardis]\n\tpath = " + folderPath + "\n" + smbShare + "\nEOF\nsystemctl restart smbd", 120);
        Map<String, String> places = new LinkedHashMap<>();
        places.put(plain, "8010");
        places.put(folderPath + "/audio", "8002,8003");
        String entries = "u077.f u077.d root.f root.d app.f app.d smb.f smb.d sftp.f sftp.d";
        StringBuilder made4c = new StringBuilder();
        for (Map.Entry<String, String> place : places.entrySet()) {
            String dir = place.getKey();
            String groups = place.getValue();
            String share = dir.equals(plain) ? "plain" : "tardis";
            in("setpriv --reuid=9301 --regid=9301 --groups=" + groups + " -- sh -c 'umask 077; echo a > " + dir
                + "/u077.f && mkdir " + dir + "/u077.d' && (umask 022; echo r > " + dir + "/root.f && mkdir " + dir
                + "/root.d) && docker run --rm --user 8004:8004 --group-add " + groups.replace(",", " --group-add ")
                + " -v " + dir + ":/data alpine:3.21 sh -c 'umask 022; echo d > /data/app.f && mkdir /data/app.d'"
                + " && smbclient //127.0.0.1/" + share + " -U na1smb%pw -c '" + (share.equals("plain") ? ""
                : "cd audio; ") + "put /etc/hostname smb.f; mkdir smb.d' >/dev/null", 180);
            String handle = dir.equals(plain) ? plain : folderPath;
            String inside = dir.equals(plain) ? "" : "/audio";
            // The upload's bytes reach the arm on stdin, as FolderFileTree's payload shell hands them; this test's
            // shell streams none, so they are piped in the machine into the very call FolderFileTree makes.
            in("printf 's\\n' | { " + PrivilegedHelper.throughHelper(SHELL, PrivilegedHelper.Verb.VOLUME_FILES, handle,
                "write", inside + "/sftp.f", "0664") + "\n}", 60);
            InstanceFileSupport files = (dir.equals(plain) ? plainOps : poolOps).folderFiles();
            try {
                files.makeDirectory(handle, inside + "/sftp.d", Map.of());
            } catch (IOException refused) {
                throw new AssertionError("step 4c: the SFTP folder in " + dir + " was refused", refused);
            }
            made4c.append(in("sleep 2; cd " + dir + " && stat -c '%n %G %a' " + entries
                + " | sed 's/hohenheim-//'", 30)).append('\n');
        }
        String audioGroup = "8003";
        StringBuilder expected4c = new StringBuilder();
        for (String dir : places.keySet()) {
            String group = dir.equals(plain) ? "8010" : audioGroup;
            for (String name : entries.split(" ")) {
                expected4c.append(name).append(' ').append(group).append(' ')
                    .append(name.endsWith(".d") ? "2775" : "664").append('\n');
            }
        }
        assertThat(made4c.toString()).as("step 4c: THE ASSERTION, every way in made its file group-writable and its"
            + " folder group-writable with the group bit, in the folder's group").isEqualTo(expected4c.toString());
        //     An unprivileged system container's writer (its numbers mapped, the folder's groups straight) too.
        in("incus exec p2-ct --user 1500 --group 8003 -- sh -c 'umask 077; echo c > /data/audio/ct.f && mkdir"
            + " /data/audio/ct.d'", 60);
        assertThat(in("sleep 2; cd " + folderPath + "/audio && stat -c '%n %g %a' ct.f ct.d", 30))
            .as("step 4c: THE ASSERTION, and an unprivileged system container's").isEqualTo("ct.f 8003 664\n"
                + "ct.d 8003 2775");
        for (Map.Entry<String, String> place : places.entrySet()) {
            String dir = place.getKey();
            in("docker run --rm --user 8005:8005 --group-add " + place.getValue().replace(",", " --group-add ")
                + " -v " + dir + ":/data alpine:3.21 sh -c 'umask 022; cd /data && for f in *.f; do echo more >> $f"
                + " && touch $f.seen; done && rm -f *.f && rmdir *.d'", 120);
            assertThat(in("cd " + dir + " && ls -A | grep -E '[.](f|d|seen)$' | sort | tr '\\n' ' '", 30))
                .as("step 4c: THE ASSERTION, a second writer changed and deleted everything made in " + dir)
                .isEqualTo(dir.equals(plain) ? "app.f.seen root.f.seen sftp.f.seen smb.f.seen u077.f.seen"
                    : "app.f.seen ct.f.seen root.f.seen sftp.f.seen smb.f.seen u077.f.seen");
            in("rm -f " + dir + "/*.seen", 30);
        }
        lap("made inherits");

        // 4d. (NA1) What no setting covers: a writer that sets its own rights after writing (0600 and, R1, 0666) and a
        //     file moved by rename from downloads into videos (it keeps downloads' group 8003). Wrong at first; right
        //     after the folder keeps its own access (the hourly walk, judging only what changed since 4c began),
        //     the pool's closing what anyone may change as its last repair (4b) did, the plain folder's walk not.
        String wrongWriter = "docker run --rm --user 8004:8004 --group-add 8002 --group-add 8003 --group-add 8010 ";
        in(wrongWriter + "-v " + plain + ":/data alpine:3.21 sh -c 'echo x > /data/mine.f && chmod 0600"
            + " /data/mine.f && echo o > /data/open.f && chmod 0666 /data/open.f' && " + wrongWriter + "-v "
            + folderPath + ":/data alpine:3.21 sh -c 'echo x > /data/audio/mine.f && chmod 0600 /data/audio/mine.f"
            + " && echo o > /data/audio/open.f && chmod 0666 /data/audio/open.f && echo m > /data/downloads/moved.mkv"
            + " && mv /data/downloads/moved.mkv /data/videos/moved.mkv'", 120);
        String wrong = "sleep 2; stat -c '%n %g %a' " + plain + "/mine.f " + plain + "/open.f " + folderPath
            + "/audio/mine.f " + folderPath + "/audio/open.f " + folderPath + "/videos/moved.mkv";
        assertThat(in(wrong, 30)).as("step 4d: wrong at first").isEqualTo(plain + "/mine.f 8010 600\n" + plain
            + "/open.f 8010 666\n" + folderPath + "/audio/mine.f 8003 600\n" + folderPath + "/audio/open.f 8003 666\n"
            + folderPath + "/videos/moved.mkv 8003 664");
        //     The plain folder's walk is the helper's own (its operations, from 4c's start on); the pool's folder
        //     keeps itself through AccessRepairs.keep, as the hourly task runs it.
        long keeping = System.nanoTime();
        AccessWalk plainWalk = plainOps.walkAccess(plain, true, false, null, null, AccessWalk.CALL_ENTRIES,
            AccessWalk.CALL_SECONDS, before4c);
        long plainMs = (System.nanoTime() - keeping) / 1_000_000L;
        keeping = System.nanoTime();
        AccessRepairs.Kept poolKept = AccessRepairs.keep(Objects.requireNonNull(Models.get(SharedFolderModel.class)
            .findById(folder.get(SharedFolderModel.ID))));
        long poolMs = (System.nanoTime() - keeping) / 1_000_000L;
        SECONDS.add("keeping: plain " + plainWalk.walked() + " entries in " + plainMs + " ms, " + plainWalk.entries()
            + " put right; pool " + poolMs + " ms, " + poolKept.right() + " put right");
        assertThat(List.of(plainWalk.done(), plainWalk.entries(), plainWalk.world(), poolKept.said() == null,
                poolKept.cursor() == null))
            .as("step 4d: both walks ended, the plain one putting right its one file and leaving the one anyone may"
                + " change: " + plainWalk.refusal() + " " + poolKept.said()).containsExactly(true, 1L, 1L, true, true);
        assertThat(in(wrong, 30)).as("step 4d: THE ASSERTION, right after the folder's own keeping")
            .isEqualTo(plain + "/mine.f 8010 660\n" + plain + "/open.f 8010 666\n" + folderPath + "/audio/mine.f 8003"
                + " 660\n" + folderPath + "/audio/open.f 8003 664\n" + folderPath + "/videos/moved.mkv 8002 664");
        assertThat(poolKept.right()).as("step 4d: the pool's folder put right at least its three")
            .isGreaterThanOrEqualTo(3L);
        in("docker run --rm --user 8005:8005 --group-add 8002 --group-add 8003 -v " + folderPath + ":/data"
            + " alpine:3.21 sh -c 'echo more >> /data/audio/mine.f && echo more >> /data/videos/moved.mkv && rm"
            + " /data/audio/mine.f /data/audio/open.f /data/videos/moved.mkv'", 120);
        lap("keeps itself");

        // 4e. (R1) Repair access closing to others on the plain Btrfs folder, as on the pool in 4b, through the
        //     helper's own walk: a folder anyone may change (0777) holding a file (0666), a program (0777), a file
        //     whose group lacks write and is none of the folder's, a set-id file and a link, beside 4d's file anyone
        //     may change. The preview's counts are what the repair changed; a user of no group of the folder no
        //     longer changes, makes or deletes; a member of its group still does.
        //     The folder's own setgid bit gives each file its group; the folder loses that bit last, as a chmod 777
        //     by hand does.
        in("cd " + plain + " && mkdir open.d && cd open.d && echo o > open.f && chmod 0666 open.f && echo x > open.x"
            + " && chmod 0777 open.x && echo g > nogw.f && chgrp 1000 nogw.f && chmod 0646 nogw.f && echo s > setid.x"
            + " && chmod 4777 setid.x && ln -s open.f link.f && cd .. && chmod 00777 open.d", 60);
        String plainStats = "cd " + plain + " && stat -c '%n %u:%g %a' open.f open.d open.d/open.f open.d/open.x"
            + " open.d/nogw.f open.d/setid.x";
        assertThat(in(plainStats, 30)).as("step 4e: before").isEqualTo("open.f 8004:8010 666\nopen.d 0:8010 777\n"
            + "open.d/open.f 0:8010 666\nopen.d/open.x 0:8010 777\nopen.d/nogw.f 0:1000 646\nopen.d/setid.x 0:8010"
            + " 4777");
        assertThat(tries("9302:9302", plain, "open.d", "cat open.f", "echo w >> open.f", "touch outsider.f",
            "rm outsider.f")).as("step 4e: before, anyone changes, makes and deletes").isEqualTo("yes\nyes\nyes\nyes");
        String plainSnapshot = "cd " + plain + " && find . ! -type l -printf '- %i %G %m\\n' | sort";
        in(plainSnapshot + " > /root/r1-plain-before", 30);
        AccessWalk plainPreview = plainOps.walkAccess(plain, false, true, null, null, AccessWalk.CALL_ENTRIES,
            AccessWalk.CALL_SECONDS, null);
        assertThat(in(plainSnapshot + " | cmp - /root/r1-plain-before && echo same", 30))
            .as("step 4e: the preview changed nothing").isEqualTo("same");
        AccessWalk plainRepair = plainOps.walkAccess(plain, true, true, null, null, AccessWalk.CALL_ENTRIES,
            AccessWalk.CALL_SECONDS, null);
        in(plainSnapshot + " > /root/r1-plain-after", 30);
        String plainChanged = changed("/root/r1-plain-before", "/root/r1-plain-after");
        assertThat(List.of(plainPreview.done(), plainRepair.done(), plainPreview.groups() + " " + plainPreview.modes()
                + " " + plainPreview.closed(), plainRepair.groups() + " " + plainRepair.modes() + " "
                + plainRepair.closed(), plainRepair.closed() + " " + plainRepair.world()))
            .as("step 4e: THE ASSERTION, the preview counted what the repair changed: five closed, the set-id file"
                + " left: " + plainRepair.refusal()).containsExactly(true, true, plainChanged, plainChanged, "5 1");
        assertThat(in(plainStats, 30)).as("step 4e: THE ASSERTION, closed to others with the group's rights")
            .isEqualTo("open.f 8004:8010 664\nopen.d 0:8010 2775\nopen.d/open.f 0:8010 664\nopen.d/open.x 0:8010"
                + " 775\nopen.d/nogw.f 0:8010 664\nopen.d/setid.x 0:8010 4777");
        assertThat(tries("9302:9302", plain, "open.d", "cat open.f", "echo w >> open.f", "touch outsider.f",
            "rm open.x")).as("step 4e: THE ASSERTION, no group of the folder: reads only").isEqualTo("yes\nno\nno\nno");
        assertThat(tries("8005:8005 --group-add 8010", plain, "open.d", "echo m >> open.f", "touch member.f",
            "rm member.f open.x")).as("step 4e: THE ASSERTION, a member of the group changes, makes and deletes")
            .isEqualTo("yes\nyes\nyes");
        in("rm -rf " + plain + "/open.d " + plain + "/open.f " + plain + "/mine.f /root/r1-plain-before"
            + " /root/r1-plain-after && rmdir " + plain, 60);
        // Gone, the plain folder gives its group back to the machine's ledger, as a deleted folder's does; then the
        //     volume root is the machine's own directory again.
        plainOps.releaseGroup(plain);
        in("umount /srv/hoh-volumes && rm /var/tmp/na1-plain.img && rmdir /srv/hoh-volumes", 60);
        lap("plain folder closed");

        // 5. A block of film.mkv overwritten on a1 below Btrfs: read through the join, an error, never a shorter file.
        in("f=" + a1 + "/shared/tardis/videos/film.mkv; dev=$(findmnt -n -o SOURCE " + a1 + ");"
            + " l=$(filefrag -v $f | awk '$1 == \"0:\" { sub(/\\.\\./, \"\", $4); print $4 }');"
            + " p=$(btrfs-map-logical -l $((l * 4096 + 1048576)) $dev | awk '/physical/ { print $6; exit }');"
            + " dd if=/dev/urandom of=$dev bs=4096 count=1 seek=$((p / 4096)) oflag=direct conv=notrunc status=none;"
            + " sync; echo 3 > /proc/sys/vm/drop_caches", 60);
        HostShell.Result damaged = SHELL.run("cat " + folderPath + "/videos/film.mkv | wc -c", 60);
        assertThat(damaged.text()).as("step 5: an error, never a shorter file").contains("Input/output error")
            .doesNotContain("8388608");
        lap("damage");

        // 5b. (P4) The checks, on the kernel's own scrub. A reader of a file on a2 through the join, before and while
        //     a2 is scrubbed at the idle I/O class through the check's own arm (measured, said in the report).
        String uuidA1 = uuidOf(made.pool(), "incus_a1");
        String uuidA2 = uuidOf(made.pool(), "incus_a2");
        String a2Folder = "/srv/pool/.tardis/" + uuidA2 + "/shared/tardis";
        in("head -c 268435456 /dev/urandom > " + a2Folder + "/videos/read.bin && head -c 1073741824 /dev/urandom > "
            + a2Folder + "/videos/big.bin && chown 8001:8002 " + a2Folder + "/videos/read.bin " + a2Folder
            + "/videos/big.bin && sync", 300);
        String reader = "echo 3 > /proc/sys/vm/drop_caches; dd if=" + folderPath + "/videos/read.bin"
            + " of=/dev/null bs=1M 2>&1 | tail -n 1";
        SECONDS.add("reader alone: " + in(reader, 120));
        in(PrivilegedHelper.throughHelper(SHELL, PrivilegedHelper.MEMBER_CHECK_SINCE, PrivilegedHelper.Verb.POOL_CHECK,
            "tardis", "scrub", uuidA2, "start"), 60);
        SECONDS.add("reader while a2 is checked: " + in(reader, 120) + "; the check then: " + in(PrivilegedHelper
            .throughHelper(SHELL, PrivilegedHelper.MEMBER_CHECK_SINCE, PrivilegedHelper.Verb.POOL_CHECK, "tardis",
                "scrub", uuidA2, "status"), 60).lines().filter(line -> line.startsWith("Status:")
                    || line.startsWith("Bytes scrubbed:") || line.startsWith("Rate:")).toList());
        in(PrivilegedHelper.throughHelper(SHELL, PrivilegedHelper.MEMBER_CHECK_SINCE, PrivilegedHelper.Verb.POOL_CHECK,
            "tardis", "scrub", uuidA2, "stop") + "; sleep 2", 60);
        // a2's scrub slowed for the test only (16 MiB/s over 1.3 GB): long enough to restart the controller in it.
        in("echo 16777216 > /sys/fs/btrfs/" + uuidA2 + "/devinfo/1/scrub_speed_max", 30);

        //     The hourly run checks a1 first, then a2 in the same run that ends a1's: the damaged film named, the
        //     counters it ended at the kernel's own, one alert and one error item naming the file.
        List<String> ran = runUntil(server, "tardis checked incus_a1");
        assertThat(ran).as("step 5b: a1 first, then a2 in the run that ended a1's")
            .startsWith("tardis check incus_a1").contains("tardis check incus_a2")
            .doesNotContain("tardis check incus_a3");
        Row a1Member = member(made.pool(), "incus_a1");
        assertThat(JoinedPoolChecks.Found.of(a1Member.get(DiskPoolMemberModel.CHECK_FOUND)))
            .as("step 5b: the film named, by the kernel's own line").satisfies(found -> {
                assertThat(found.files()).containsExactly(List.of("shared/tardis/videos/film.mkv"));
                assertThat(found.blocks()).isPositive();
            });
        assertThat((Long) a1Member.get(DiskPoolMemberModel.ERRORS_COUNTED)).as("step 5b: the counters read back")
            .isEqualTo(Long.parseLong(in("cat /sys/fs/btrfs/" + uuidA1 + "/devinfo/*/error_stats | awk '{ s += $2 }"
                + " END { print s }'", 30))).isPositive();
        assertThat(DiskPools.troubled(Map.of((Integer) server.get(HostModel.ID), server))).as("step 5b: one item")
            .singleElement().satisfies(trouble -> assertThat(said(trouble.words())).contains("found a damaged file on ")
                .contains(": videos/film.mkv. There is no copy to repair from"));
        assertThat(Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis")
            .get(DiskPoolModel.HEALTH).toString()).as("step 5b: degraded, its one alert").isEqualTo("degraded");
        lap("check a1");

        //     A restart of the controller in a2's check: the scrub is its own unit, not the caller's; a controller
        //     that knows only the rows follows the same scrub, never starting it again.
        String unit = "hohenheim-pool-check-tardis-" + uuidA2;
        assertThat(in("systemctl is-active " + unit + "; grep -c " + unit + " /proc/$(systemctl show -p MainPID"
            + " --value " + unit + ")/cgroup", 30)).as("step 5b: a2's scrub runs in its own unit").isEqualTo("active\n1");
        String status = PrivilegedHelper.throughHelper(SHELL, PrivilegedHelper.MEMBER_CHECK_SINCE,
            PrivilegedHelper.Verb.POOL_CHECK, "tardis", "scrub", uuidA2, "status");
        String startedBefore = in(status, 30).lines().filter(line -> line.startsWith("Scrub started:")).findFirst()
            .orElseThrow();
        assertThat(DiskPools.runDue(server, SHELL, Now.instant())).as("step 5b: followed after the restart")
            .containsExactly("tardis checking incus_a2");
        assertThat(in(status, 30)).as("step 5b: the same scrub, going on").contains(startedBefore)
            .contains("Status:           running");

        //     Closed while a2's check runs (a1 detached): a2's check ends on its own drive; nothing starts while the
        //     pool is closed, though a3 is due and there; open again, a3's check starts.
        detach("a1");
        pools.observe(server, SHELL);
        assertThat(Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis")
            .get(DiskPoolModel.STATE).toString()).as("step 5b: closed").isEqualTo("not_mounted");
        ran = runUntil(server, "tardis checked incus_a2");
        assertThat(ran).as("step 5b: nothing starts while closed").noneMatch(line -> line.startsWith("tardis check "));
        attach("a1");
        pools.observe(server, SHELL);
        assertThat(DiskPools.runDue(server, SHELL, Now.instant())).as("step 5b: open, a3 next")
            .containsExactly("tardis check incus_a3");
        runUntil(server, "tardis checked incus_a3");
        lap("checks a2 a3");

        //     The film deleted (the board's way), a1 checked again on request: clean, healthy again.
        in("rm " + a1 + "/shared/tardis/videos/film.mkv && sync", 30);
        assertThat(said(pools.check(server, "tardis", "incus_a1", SHELL))).as("step 5b: started on request")
            .contains(" started: each of its files is read once");
        runUntil(server, "tardis checked incus_a1");
        assertThat(JoinedPoolChecks.Found.of(member(made.pool(), "incus_a1").get(DiskPoolMemberModel.CHECK_FOUND))
            .damage()).as("step 5b: nothing found").isFalse();
        assertThat(Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis")
            .get(DiskPoolModel.HEALTH).toString()).as("step 5b: healthy again").isEqualTo("healthy");
        in("rm " + a2Folder + "/videos/read.bin " + a2Folder + "/videos/big.bin && echo 0 > /sys/fs/btrfs/" + uuidA2
            + "/devinfo/1/scrub_speed_max", 30);
        lap("check again");

        String others = in("for u in " + uuidOf(made.pool(), "incus_a1") + " " + uuidOf(made.pool(), "incus_a2")
            + "; do (cd /srv/pool/.tardis/$u/shared/tardis && find . -type f); done | sort -u", 30);

        // 6. a3 detached and the machine restarted: closed, nothing mounted at its place, a write refused there, the
        //    Docker app not running, the Incus container not started, one alert naming the drive's serial.
        restart(() -> quietly("incus", "storage", "volume", "detach", "default", vm + "-a3", vm));
        pools.observe(server, SHELL);
        Row pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH)).as("step 6: closed")
            .isEqualTo("not_mounted faulted");
        assertThat(in("findmnt -n /srv/pool/tardis || echo none; touch /srv/pool/tardis/x 2>&1 || true;"
            + " docker inspect -f '{{.State.Running}}' p2-writer; incus list p2-ct -f csv -c s", 60))
            .as("step 6: nothing mounted, a write refused, the apps not running")
            .isEqualTo("none\ntouch: cannot touch '/srv/pool/tardis/x': Operation not permitted\nfalse\nSTOPPED");
        assertThat(DiskPools.troubled(Map.of((Integer) server.get(HostModel.ID), server))).as("step 6: one alert")
            .singleElement().satisfies(trouble -> assertThat(said(trouble.words()))
                .startsWith("Closed: argon").contains(" is not there since ").contains("serial incus_a3"));
        assertThat(DiskPools.placeAway(server, "/srv/pool/tardis")).as("step 6: an app's start is refused").isNotNull();
        lap("closed");

        // 7. Opened without it (its label typed): degraded, the apps start, argon's files absent, nothing else changed.
        assertThat(said(pools.openWithout(server, "tardis", "incus_a3", "argon", false, SHELL)))
            .as("step 7: opened").startsWith("tardis is open without argon");
        pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.HEALTH)).as("step 7: degraded").isEqualTo("degraded");
        in("docker start p2-writer >/dev/null && incus start p2-ct", 60);
        assertThat(in("docker inspect -f '{{.State.Running}}' p2-writer; incus list p2-ct -f csv -c s;"
            + " cd " + folderPath + " && find . -type f | sort", 30)).as("step 7: running; only argon's files gone")
            .isEqualTo("true\nRUNNING\n" + others);
        in("echo new > " + folderPath + "/videos/argon.txt", 30);
        lap("open without");

        // 8. a3 attached again: joined last at runtime, healthy, the paths on two drives counted exactly (info.nfo,
        //    and argon.txt written again while it was away).
        try {
            daystrom.hostCommand(120, "incus", "storage", "volume", "attach", "default", vm + "-a3", vm, "a3");
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
        in("sleep 3; udevadm settle", 60);
        pools.observe(server, SHELL);
        pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.HEALTH) + " " + pool.get(DiskPoolModel.CONFLICTS))
            .as("step 8: healthy, two paths on two drives").isEqualTo("healthy 2");
        assertThat(in("getfattr --only-values -n user.mergerfs.branches /srv/pool/tardis/.mergerfs 2>/dev/null", 30))
            .as("step 8: argon last").endsWith("/srv/pool/.tardis/" + uuidOf(pool, "incus_a3") + "=RW");
        assertThat(in("cat " + folderPath + "/videos/argon.txt", 30)).as("step 8: what apps saw keeps showing")
            .isEqualTo("new");
        lap("back");

        // 9. In use, a reader holding a file of a1 open and both writers running, argon detached: its udev rule stops
        //    new files at once and marks it; the next look closes the pool (lazily: the reader keeps its file), nothing
        //    is mounted at its place, the place refuses a write, and the one alert says what was written last.
        String uuidA3 = uuidOf(pool, "incus_a3");
        in("mkfifo /run/p2b-reader && (nohup sh -c 'exec 3<" + folderPath + "/videos/info.nfo; read x < /run/p2b-reader'"
            + " >/dev/null 2>&1 &)", 30);
        detach("a3");
        assertThat(in("sleep 1; touch " + folderPath + "/downloads/after-lost 2>&1 || true; cat"
            + " /run/hohenheim/pool-lost/tardis/" + uuidA3 + " >/dev/null && echo marked", 30))
            .as("step 9: no new file within a second, the mark there")
            .isEqualTo("touch: cannot touch '" + folderPath + "/downloads/after-lost': Read-only file system\nmarked");
        pools.observe(server, SHELL);
        pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH)).as("step 9: closed")
            .isEqualTo("not_mounted faulted");
        assertThat(in("findmnt -n /srv/pool/tardis || echo none; touch /srv/pool/tardis/x 2>&1 || true", 60))
            .as("step 9: nothing mounted, a write refused")
            .isEqualTo("none\ntouch: cannot touch '/srv/pool/tardis/x': Operation not permitted");
        assertThat(DiskPools.troubled(Map.of((Integer) server.get(HostModel.ID), server))).as("step 9: one alert")
            .singleElement().satisfies(trouble -> assertThat(said(trouble.words())).startsWith("Closed: argon")
                .contains("It went away while tardis was in use: what was written to it in its last 30 seconds may be"
                    + " lost.").contains("serial incus_a3"));
        // The writers are no apps of this Hohenheim (it reaches the machine's shell, not its daemons): stopped here as
        // the look stops an app (DiskPoolJourneyTest), proving both stop on a closed place and start once it opens.
        assertThat(in("docker stop -t 5 p2-writer >/dev/null && incus stop p2-ct && docker inspect -f"
            + " '{{.State.Running}}' p2-writer && incus list p2-ct -f csv -c s", 120)).as("step 9: the writers stop")
            .isEqualTo("false\nSTOPPED");
        lap("lost in use");

        // 10. argon attached again: the next look opens the pool with every drive, the mark is spent, healthy, the
        //     writers start and see argon's files.
        attach("a3");
        pools.observe(server, SHELL);
        pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH)).as("step 10: open, healthy")
            .isEqualTo("ready healthy");
        assertThat(DiskPools.poolMembers(pool)).as("step 10: no drive lost any more")
            .allMatch(member -> member.get(DiskPoolMemberModel.LOST_AT) == null);
        assertThat(in("ls -A /run/hohenheim/pool-lost/tardis; docker start p2-writer >/dev/null && incus start p2-ct"
            + " && docker exec p2-writer cat /data/videos/argon.txt && incus exec p2-ct -- cat /data/videos/on-a3.txt",
            120)).as("step 10: the mark spent; the writers run and see argon's files").isEqualTo("new\na3");
        lap("open again");

        // 11. The way hardware loses a drive, with a Hohenheim app on the folder and the pool's watch waiting on the
        //     machine: a3 deleted from the SCSI bus. systemd unmounts its member and the join before Hohenheim acts;
        //     the watch's look stops the app within seconds; one alert says it was lost in use since its udev mark.
        //     Rescanned, a3 is back: the pool opens within seconds and the app runs again, reading a3's files.
        in("docker rm -f p2-writer >/dev/null && incus stop p2-ct", 120);
        // The controller's own record places apps (admitted and measured), as a server Hohenheim runs on does.
        HostFixtures.makeLocalPlaceable(2048);
        int app = poolApp(server, folder);
        new InstanceService().deploy(app);
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, app);
        assertThat(in("docker exec " + handle + " cat /data/videos/on-a3.txt", 60)).as("step 11: the app reads a3")
            .isEqualTo("a3");
        JoinedPoolWatch.install();
        Poll.until("the pool's watch waits on the machine", Duration.ofSeconds(60), Duration.ofMillis(500),
            () -> SHELL.run("pgrep -f 'pool-join tardis [w]atch' >/dev/null", 30).ok());
        String device = in("basename $(readlink -f /dev/disk/by-uuid/" + uuidA3 + ")", 30);
        long lost = System.nanoTime();
        String deleted = in("date +%s; echo 1 > /sys/block/" + device + "/device/delete", 30);
        Poll.until("the app stopped by Hohenheim", Duration.ofSeconds(120), Duration.ofMillis(250),
            () -> InstanceModel.STATUS_ERROR.equals(statusOf(app)));
        long stoppedMs = (System.nanoTime() - lost) / 1_000_000L;
        SECONDS.add("loss to app stopped: " + stoppedMs + " ms");
        assertThat(stoppedMs).as("step 11: stopped within seconds of the loss").isLessThan(30_000L);
        assertThat(in("docker inspect -f '{{.State.Running}}' " + handle, 60)).as("step 11: the app is stopped")
            .isEqualTo("false");
        String unmounted = in("journalctl -o short-unix --no-pager --since @" + deleted + " -u srv-pool-tardis.mount"
            + " | awk '/Deactivated|Unmounted/ { print $1; exit }'", 30);
        String finished = in("date -d \"$(docker inspect -f '{{.State.FinishedAt}}' " + handle + ")\" +%s.%N", 30);
        SECONDS.add("join unmounted by systemd at " + unmounted + ", app stopped at " + finished);
        assertThat(Double.parseDouble(unmounted)).as("step 11: systemd unmounted the join before Hohenheim acted")
            .isLessThan(Double.parseDouble(finished));
        long mark = Long.parseLong(in("cat /run/hohenheim/pool-lost/tardis/" + uuidA3, 30));
        pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH)).as("step 11: closed")
            .isEqualTo("not_mounted faulted");
        assertThat(DiskPools.poolMembers(pool).stream().filter(member -> uuidA3.equals(member.get(
            DiskPoolMemberModel.FS_UUID))).map(member -> ((Instant) member.get(DiskPoolMemberModel.AWAY_SINCE))
            .getEpochSecond()).toList()).as("step 11: away since the udev mark").containsExactly(mark);
        assertThat(DiskPools.troubled(Map.of((Integer) server.get(HostModel.ID), server))).as("step 11: one alert")
            .singleElement().satisfies(trouble -> assertThat(said(trouble.words())).startsWith("Closed: argon")
                .contains("It went away while tardis was in use").contains("serial incus_a3"));
        lap("hardware loss");
        long back = System.nanoTime();
        in("for h in /sys/class/scsi_host/host*/scan; do echo '- - -' > $h; done; udevadm settle", 120);
        Poll.until("the pool open and the app running", Duration.ofSeconds(180), Duration.ofMillis(250),
            () -> InstanceModel.STATUS_RUNNING.equals(statusOf(app)) && "ready".equals(Models.get(DiskPoolModel.class)
                .findNamed(server.get(HostModel.ID), "tardis").get(DiskPoolModel.STATE)));
        long backMs = (System.nanoTime() - back) / 1_000_000L;
        SECONDS.add("return to app running: " + backMs + " ms");
        assertThat(backMs).as("step 11: open and running within seconds of the return").isLessThan(60_000L);
        assertThat(in("docker exec " + handle + " cat /data/videos/on-a3.txt", 60))
            .as("step 11: the app runs again on the place opened now and reads a3's files").isEqualTo("a3");
        pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tardis");
        assertThat(pool.get(DiskPoolModel.HEALTH)).as("step 11: healthy").isEqualTo("healthy");
        new InstanceService().destroy(app);
        HardDeletes.where(Models.get(SharedFolderUseModel.class), SharedFolderUseModel.INSTANCE_ID.eq(app));
        lap("hardware return");

        // 12. Taken apart once the reader let go and the writers stopped: release ran, nothing mounted, the units and
        //     the rule gone, every drive keeps its files with the owners, groups and modes step 4b's repair left
        //     (downloads gained its setgid bit and lost anyone's write), and the folder and its numbers are gone from
        //     Hohenheim and from the machine's ledger with nothing pending.
        in("echo done > /run/p2b-reader; sleep 2", 120);
        Map<String, String> uuids = new LinkedHashMap<>();
        for (String drive : List.of("incus_a1", "incus_a2", "incus_a3")) {
            uuids.put(drive, uuidOf(pool, drive));
        }
        assertThat(said(pools.takeApart(server, "tardis", "tardis", SHELL))).as("step 12: taken apart")
            .startsWith("tardis on " + server.get(HostModel.NAME) + " is taken apart: its drives keep every file");
        assertThat(in("findmnt -rn -o TARGET | grep -c /srv/pool || true; ls /etc/systemd/system | grep -c"
            + " 'srv-pool\\|hohenheim-pool' || true; ls /etc/udev/rules.d | grep -c hohenheim-pool || true;"
            + " cat /etc/hohenheim/shared-groups; ls -A /srv/pool 2>/dev/null; true", 60))
            .as("step 12: nothing mounted, no unit, no rule, an empty ledger").isEqualTo("0\n0\n0");
        StringBuilder kept = new StringBuilder();
        for (String uuid : uuids.values()) {
            kept.append(in("mkdir -p /mnt/k && mount -o ro /dev/disk/by-uuid/" + uuid + " /mnt/k && cd /mnt/k/shared/"
                + "tardis && stat -c '%n %u:%g %a' videos downloads; cd /; umount /mnt/k", 60)).append('\n');
        }
        assertThat(kept.toString()).as("step 12: every drive keeps its folders as the repair left them")
            .isEqualTo(("videos 8001:8002 2775\ndownloads 8003:8003 2775\n").repeat(3));
        assertThat(Models.get(SharedFolderModel.class).findNamed(server.get(HostModel.ID), "tardis"))
            .as("step 12: the folder is gone").isNull();
        assertThat(Models.get(SharedGroupReleaseModel.class).find().noCache()
            .where(SharedGroupReleaseModel.SERVER_ID.eq(server.get(HostModel.ID))).all())
            .as("step 12: nothing pending").isEmpty();
        lap("taken apart");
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
        if (vm == null) {
            return;
        }
        System.out.println("P2 SECONDS " + vm + ": " + String.join(", ", SECONDS));
        quietly("incus", "delete", "--force", vm);
        for (String drive : DRIVES) {
            quietly("incus", "storage", "volume", "delete", "default", vm + "-" + drive);
        }
        try {
            String left = daystrom.hostCommand("incus", "list", "-f", "csv", "-c", "n") + "\n"
                + daystrom.hostCommand("incus", "storage", "volume", "list", "default", "-f", "csv", "-c", "n");
            System.out.println("P2 LEFT " + vm + ": " + (left.contains(vm) ? "SOMETHING: " + left : "nothing"));
        } catch (IOException unread) {
            System.out.println("P2 LEFT " + vm + ": not read - " + unread.getMessage());
        }
    }

    /** The making of the pool tardis of these drives, of drives as they are. */
    private static DiskPools.@NonNull Request request(@NonNull String... serials) {
        return new DiskPools.Request("tardis", List.of(serials), List.of(), JoinedPoolType.ID.getPath());
    }

    /** @return every hourly run's answer until one says {@code expected}, run every two seconds for four minutes */
    private static @NonNull List<String> runUntil(@NonNull Row server, @NonNull String expected) {
        List<String> ran = new ArrayList<>();
        Poll.until(expected, Duration.ofMinutes(4), Duration.ofSeconds(2), () -> {
            ran.addAll(DiskPools.runDue(server, SHELL, Now.instant()));
            return ran.contains(expected);
        });
        return ran;
    }

    /** @return the pool's member on the drive {@code serial}, as stored now */
    private static @NonNull Row member(@NonNull Row pool, @NonNull String serial) {
        return DiskPools.poolMembers(pool).stream().filter(member -> serial.equals(member.get(
            DiskPoolMemberModel.SERIAL))).findFirst().orElseThrow();
    }

    /** @return the filesystem UUID of the pool's member on the drive {@code serial} */
    private static @NonNull String uuidOf(@NonNull Row pool, @NonNull String serial) {
        Map<String, String> uuids = new LinkedHashMap<>();
        for (Row member : DiskPools.poolMembers(pool)) {
            uuids.put(member.get(DiskPoolMemberModel.SERIAL), member.get(DiskPoolMemberModel.FS_UUID));
        }
        return uuids.get(serial);
    }

    /** Stops the machine, does {@code meanwhile}, starts it and waits until its boot has ended. */
    private static void restart(@NonNull Runnable meanwhile) throws IllegalStateException {
        try {
            daystrom.hostCommand(300, "incus", "stop", vm);
            meanwhile.run();
            daystrom.hostCommand(120, "incus", "start", vm);
            agent();
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
        SECONDS.add("boot: " + in("systemctl is-system-running --wait >/dev/null; systemd-analyze | head -n 1", 300));
    }

    private static void agent() throws IOException {
        daystrom.hostCommand(330, "timeout", "300", "incus", "wait", vm, "agent", "--interval", "2");
    }

    /** Detaches the machine's drive {@code drive} on the test server while it runs. */
    private static void detach(@NonNull String drive) {
        try {
            daystrom.hostCommand(120, "incus", "storage", "volume", "detach", "default", vm + "-" + drive, vm);
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** Attaches the machine's drive {@code drive} again while it runs and waits until udev settled. */
    private static void attach(@NonNull String drive) {
        try {
            daystrom.hostCommand(120, "incus", "storage", "volume", "attach", "default", vm + "-" + drive, vm, drive);
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
        in("sleep 3; udevadm settle", 60);
    }

    private static void lap(@NonNull String what) {
        SECONDS.add(what + " at " + Now.instant());
    }

    /** @return what a command printed in the machine, as root; the test fails naming it when it fails */
    private static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        HostShell.Result result = SHELL.run(script, timeoutSeconds);
        assertThat(result.exitCode()).as("in " + vm + ": " + script.substring(0, Math.min(160, script.length()))
            + " -> " + result.text()).isZero();
        return result.text();
    }

    private static void quietly(@NonNull String... command) {
        try {
            daystrom.hostCommand(300, command);
        } catch (IOException ignored) {
            System.out.println("P2 cleanup: " + String.join(" ", command) + " - " + ignored.getMessage());
        }
    }

    private static String said(@NonNull Microcopy words) {
        return words.resolve(ENGLISH, Zenit.getMessageResolver());
    }

    /** @return "groups rights closed": the entries whose group, group's rights or anyone's write changed between two
     *          listings of "place inode group mode" lines, as the walk counts them */
    private static @NonNull String changed(@NonNull String before, @NonNull String after) {
        return in("awk 'NR == FNR { g[$1 \" \" $2] = $3; m[$1 \" \" $2] = $4; next } ($1 \" \" $2) in g {"
            + " k = $1 \" \" $2; o = m[k]; n = $4; if (g[k] != $3) G++;"
            + " if (substr(o, 1, length(o) - 1) != substr(n, 1, length(n) - 1)) M++;"
            + " if (substr(o, length(o)) ~ /[2367]/ && substr(n, length(n)) !~ /[2367]/) C++ }"
            + " END { print G + 0, M + 0, C + 0 }' " + before + " " + after, 120);
    }

    /**
     * @return per command, run in {@code dir} of {@code folder} in a container as {@code as} (its numbers and extra
     *         groups), "yes" where it worked and "no" where it did not, a line each
     */
    private static @NonNull String tries(@NonNull String as, @NonNull String folder, @NonNull String dir,
                                         @NonNull String... commands) {
        StringBuilder each = new StringBuilder();
        for (String command : commands) {
            each.append(" \"").append(command).append('"');
        }
        return in("sleep 2; docker run --rm --user " + as + " -v " + folder + ":/data alpine:3.21 sh -c 'cd /data/"
            + dir + "; for t in" + each + "; do eval \"$t\" >/dev/null 2>&1 && echo yes || echo no; done'", 120);
    }

    /** The machine's root shell through {@code incus exec} on the test server: Hohenheim's HostShell seam. */
    private static final HostShell SHELL = (script, timeoutSeconds) -> {
        String end = "@@p2-exit ";
        try {
            String out = daystrom.hostCommand(timeoutSeconds + 30, "incus", "exec", vm, "-T", "--", "sh", "-c",
                HostShell.quote("{ " + script + "\n} </dev/null 2>&1; echo \"" + end + "$?\""));
            int at = out.lastIndexOf(end);
            return at < 0 ? new HostShell.Result(255, out)
                : new HostShell.Result(Integer.parseInt(out.substring(at + end.length()).trim()),
                    out.substring(0, at).trim());
        } catch (IOException | RuntimeException unreached) {
            return new HostShell.Result(255, String.valueOf(unreached.getMessage()));
        }
    };

    /** The pool's area as the folder's own operations reach it. */
    private static final class SharedFoldersOf {

        private SharedFoldersOf() {
        }

        static StorageAreas.@NonNull Area area(@NonNull Row server) {
            return StorageAreas.of(server).stream().filter(area -> area.root().equals("/srv/pool/tardis")).findFirst()
                .orElseThrow();
        }
    }
}
