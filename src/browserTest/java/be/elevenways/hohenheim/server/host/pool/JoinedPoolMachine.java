package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The fixture of the joined pool's live classes: one throwaway Incus virtual machine on the test server standing in
 * for the controller's own server, with four sparse block volumes holding populated Btrfs drives (a1 whole, a2 on
 * partition 1, a3 labelled argon, a4 holding a snapshot), the REAL helper installed into it by install-host.sh with the
 * four allowed, and nothing of mergerfs: the making installs it.
 *
 * AIDEV-NOTE: built ONCE per class, being most of a class's time (image, boot, packages: 74 to 127 s measured on
 * Daystrom, 2026-12-15 and 16); the machine and its volumes are named {@code t1-<random>} and removed by {@link #close},
 * also when a step failed. The volumes are 20 GiB each, sparse (a few MiB written), so the join's 15 GiB minimum free
 * room on a member still takes new files. Its shell ends every script with its exit status on a line of its own
 * ({@code incus exec} over ssh), its stdin closed, its words trimmed, as the classes' product calls were proven with.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class JoinedPoolMachine implements AutoCloseable {

    /** The drives, by their device name in the machine: three to join and one holding a snapshot. */
    static final List<String> DRIVES = List.of("a1", "a2", "a3", "a4");

    /** The pool's one shared folder, as the making names it. */
    static final String FOLDER = "/srv/pool/tardis/shared/tardis";

    /** What every machine installs; a class adds what its writers need. */
    private static final String PACKAGES = "btrfs-progs gdisk sudo acl attr e2fsprogs curl ca-certificates";

    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");

    private final String label;
    private final LiveIncusHost daystrom;
    private final String vm;
    private final List<String> seconds = new ArrayList<>();
    private final long started = System.nanoTime();

    /** The machine's root shell through {@code incus exec} on the test server: Hohenheim's HostShell seam. */
    private final HostShell shell;

    private JoinedPoolMachine(@NonNull String label, @NonNull LiveIncusHost daystrom, @NonNull String vm) {
        this.label = label;
        this.daystrom = daystrom;
        this.vm = vm;
        this.shell = (script, timeoutSeconds) -> {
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
    }

    /**
     * The machine a class will build on the established test server, named but not made yet: a class keeps it before
     * {@link #build} so its tearDown removes whatever a failed build left.
     *
     * @param label what the class's time line and leftovers are printed under
     */
    static @NonNull JoinedPoolMachine on(@NonNull String label) {
        return new JoinedPoolMachine(label, LiveIncusHost.requirePrimary(), "t1-" + UUID.randomUUID().toString()
            .substring(0, 8));
    }

    /**
     * Launches the machine with these packages beside the drives' own, populates the drives and installs the helper.
     *
     * @param writers whether to fetch the writers' images too (Docker's alpine, Incus's alpine as p2-alpine), in the
     *                background while the drives are made; true needs Docker and Incus among the packages
     */
    void build(@NonNull String packages, boolean writers) throws IOException {
        this.daystrom.launchMachine(this.vm, "20GiB", PACKAGES + " " + packages, DRIVES.toArray(String[]::new));
        if (writers) {
            in("(docker pull -q alpine:3.21 >/dev/null 2>&1 &); incus admin init --minimal"
                + " && (incus image copy images:alpine/3.21 local: --alias p2-alpine >/dev/null 2>&1 &)", 300);
        }
        lap("machine");
        // Three populated Btrfs drives (a1 whole, a2 on partition 1, a3 labelled argon), a path on a1 and a3 with other
        // content, a hard link pair on a2, top folders with the facts file's groups, a loose file at a1's root; a4
        // holds a snapshot.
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
        this.daystrom.installHelper(this.vm, "--volume-root /srv/hoh-volumes --pool-drive incus_a1 --pool-drive"
            + " incus_a2 --pool-drive incus_a3 --pool-drive incus_a4");
        lap("drives");
    }

    /**
     * Runs {@code journey} in the served app's database with the controller's own server record reaching the machine:
     * its shell, its Docker daemon and its apps' network policy applied by nft in the machine's kernel; every other
     * record keeps its real shell.
     */
    void asController(@NonNull ServedApp app, @NonNull Consumer<Row> journey) {
        Runnable controller = this.daystrom.controllerIn(this.vm, this.shell);
        try {
            Db.run(app.database(), () -> {
                HostFixtures.LocalHostState local = HostFixtures.captureLocal();
                try {
                    journey.accept(Objects.requireNonNull(Models.get(HostModel.class).findById(
                        HostModel.localHostId())));
                } finally {
                    local.restore();
                }
            });
        } finally {
            controller.run();
        }
    }

    /** @return the pool tardis made of a1 to a3 through the product's own path, confirmed against its reading */
    DiskPools.@NonNull Made makeTardis(@NonNull Row server) {
        JoinedPoolType.readCandidates(server, this.shell, DiskPools.Progress.NONE);
        return new DiskPools().make(server, new DiskPools.Request("tardis", List.of("incus_a1", "incus_a2",
            "incus_a3"), List.of(), JoinedPoolType.ID.getPath(), Objects.requireNonNull(JoinedPoolReadings.of(server))
            .token()), this.shell, DiskPools.Progress.NONE);
    }

    /**
     * Starts the writers of a made pool's folder, with its groups: the folder's group and inner group 8003 mapped, a
     * Docker app and an unprivileged Incus system container (p2-ct) each writing a file in downloads and linking it into
     * videos, and a Docker app p2-writer left running on the folder.
     */
    void startWriters(@NonNull Row server) {
        StorageAreas.Area area = area(server);
        StorageAreas.operations(server, area).mapGroup(FOLDER);
        StorageAreas.operations(server, area).mapInnerGroup(FOLDER, 8003);
        in("docker run --rm --user 8004:8003 --group-add 8002 -v " + FOLDER + ":/data alpine:3.21 sh -c"
            + " 'echo d > /data/downloads/docker.mkv && ln /data/downloads/docker.mkv /data/videos/docker.mkv'"
            + " && docker run -d --name p2-writer --restart unless-stopped --user 8004:8003 --group-add 8002 -v "
            + FOLDER + ":/data alpine:3.21 sleep 100000 >/dev/null", 300);
        // Incus reads root's subordinate groups when it starts: the folder's groups mapped above take with a restart.
        in("systemctl restart incus; for i in $(seq 1 60); do incus image info p2-alpine >/dev/null 2>&1 && break;"
            + " sleep 2; done;"
            + " incus init p2-alpine p2-ct -c boot.autostart=false -c raw.idmap=\"$(printf 'gid 8002 8002\\ngid 8003"
            + " 8003')\" >/dev/null && incus config device add p2-ct data disk source=" + FOLDER + " path=/data"
            + " >/dev/null && incus start p2-ct && incus exec p2-ct --user 1500 --group 8002 -- sh -c 'echo c >"
            + " /data/downloads/ct.mkv && ln /data/downloads/ct.mkv /data/videos/ct.mkv'", 300);
    }

    /** @return the pool's area as the folder's own operations reach it */
    static StorageAreas.@NonNull Area area(@NonNull Row server) {
        return StorageAreas.of(server).stream().filter(area -> area.root().equals("/srv/pool/tardis")).findFirst()
            .orElseThrow();
    }

    HostShell shell() {
        return this.shell;
    }

    /** @return what a command printed in the machine, as root; the test fails naming it when it fails */
    @NonNull String in(@NonNull String script, long timeoutSeconds) {
        HostShell.Result result = this.shell.run(script, timeoutSeconds);
        assertThat(result.exitCode()).as("in " + this.vm + ": " + script.substring(0, Math.min(160, script.length()))
            + " -> " + result.text()).isZero();
        return result.text();
    }

    /** Detaches the machine's drive {@code drive} on the test server while it runs. */
    void detach(@NonNull String drive) {
        try {
            this.daystrom.hostCommand(120, "incus", "storage", "volume", "detach", "default", this.vm + "-" + drive,
                this.vm);
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** Attaches the machine's drive {@code drive} again while it runs and waits until udev settled. */
    void attach(@NonNull String drive) {
        try {
            this.daystrom.hostCommand(120, "incus", "storage", "volume", "attach", "default", this.vm + "-" + drive,
                this.vm, drive);
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
        in("sleep 3; udevadm settle", 60);
    }

    /** Stops the machine, detaches its drive {@code drive} meanwhile, starts it and waits until its boot has ended. */
    void restartWithout(@NonNull String drive) {
        try {
            this.daystrom.hostCommand(300, "incus", "stop", this.vm);
            this.daystrom.hostCommand(120, "incus", "storage", "volume", "detach", "default", this.vm + "-" + drive,
                this.vm);
            this.daystrom.hostCommand(120, "incus", "start", this.vm);
            this.daystrom.hostCommand(330, "timeout", "300", "incus", "wait", this.vm, "agent", "--interval", "2");
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
        note("boot: " + in("systemctl is-system-running --wait >/dev/null; systemd-analyze | head -n 1", 300));
    }

    /** @return each drive's videos and downloads as {@code name owner:group mode} lines, read on it mounted alone */
    @NonNull String keptOnDrives(@NonNull List<String> uuids) {
        StringBuilder kept = new StringBuilder();
        for (String uuid : uuids) {
            kept.append(in("mkdir -p /mnt/k && mount -o ro /dev/disk/by-uuid/" + uuid + " /mnt/k && cd /mnt/k/shared/"
                + "tardis && stat -c '%n %u:%g %a' videos downloads; cd /; umount /mnt/k", 60)).append('\n');
        }
        return kept.toString();
    }

    /** Marks the end of a step on the class's time line. */
    void lap(@NonNull String what) {
        note(what + " at " + Now.instant());
    }

    /** Adds a measurement to the class's time line. */
    void note(@NonNull String measured) {
        this.seconds.add(measured);
    }

    /** Prints the class's time line and removes the machine with its volumes, whatever of them is there. */
    @Override
    public void close() {
        this.seconds.add("whole " + (System.nanoTime() - this.started) / 1_000_000_000L + " s");
        System.out.println(this.label + " SECONDS " + this.vm + ": " + String.join(", ", this.seconds));
        System.out.println(this.label + " LEFT " + this.vm + ": " + this.daystrom.removeGuest(this.vm, DRIVES.stream()
            .map(drive -> this.vm + "-" + drive).toArray(String[]::new)));
    }

    /** @return the pool's member on the drive {@code serial}, as stored now */
    static @NonNull Row member(@NonNull Row pool, @NonNull String serial) {
        return DiskPools.poolMembers(pool).stream().filter(member -> serial.equals(member.get(
            DiskPoolMemberModel.SERIAL))).findFirst().orElseThrow();
    }

    /** @return the filesystem UUID of the pool's member on the drive {@code serial} */
    static @NonNull String uuidOf(@NonNull Row pool, @NonNull String serial) {
        return member(pool, serial).get(DiskPoolMemberModel.FS_UUID);
    }

    static @NonNull String said(@NonNull Microcopy words) {
        return words.resolve(ENGLISH, Zenit.getMessageResolver());
    }
}
