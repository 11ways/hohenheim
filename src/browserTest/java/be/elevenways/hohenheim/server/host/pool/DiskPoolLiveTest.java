package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.host.pool.DiskPoolPlanner;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ServerProgramInstall;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The drill of a disk pool on real kernel code: one throwaway Incus virtual machine on the test server with small
 * sparse disks of mixed sizes and one standing for the fast mirror, the REAL helper installed into it by
 * install-host.sh, and Hohenheim working on the pool through its host shell seam: made and restarted; two drives
 * swapped in service; the pool taken apart; a power cut before every step of a making; a spare reserve taking a pulled
 * drive by itself, a second and a third drive lost meanwhile; a silently damaged block mended, and one named damaged
 * while a member of its part is missing; and the rounds of the user's move, a pool growing round after round from three
 * big drives and a small one to seven big and three small, once through a power cut.
 *
 * AIDEV-NOTE: nothing pool-related ever runs on the test server itself: every md, LVM, Btrfs and partitioning command
 * runs inside the machine through {@code incus exec}, which is how the drill hands Hohenheim's HostShell seam the
 * machine. The machine and its volumes are named {@code pxn-<random>} and deleted at the end of the class, also when
 * it fails. The rows of the pool's life share the machine: each checks its start state (the previous row's end) and
 * builds it when it is absent, so each reports and re-runs on its own. Every row prints its measured seconds.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DiskPoolLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final long GIB = 1024L * 1024 * 1024;

    /** Parts of 256 MiB and journals of 64 MiB: the planner's rule at the scale of 2 GiB disks. */
    private static final DiskPools.Sizing SMALL = new DiskPools.Sizing(256, 64);

    /** The pool of the user's move: its name, apart from the pool of the other rows. */
    private static final String MOVE_POOL = "move";

    private static final long MIB = 1024L * 1024;

    /**
     * The machine's disks, by device name, with their sizes: four of 2 GiB and one of 3 GiB for the pool, a 3 GiB
     * replacement (larger than the drive it replaces), a 2 GiB swap target, the fast one of 1 GiB.
     */
    private static final Map<String, String> DISKS = new LinkedHashMap<>();

    static {
        DISKS.put("d1", "2GiB");
        DISKS.put("d2", "2GiB");
        DISKS.put("d3", "2GiB");
        DISKS.put("d4", "2GiB");
        DISKS.put("d5", "3GiB");
        DISKS.put("d6", "3GiB");
        DISKS.put("d7", "2GiB");
        // The user's drives at the drill's scale: his 20 TB drives 6 units of 256 MiB, his 8 TB drives 3 (2.5 to 1).
        for (int big = 1; big <= 7; big++) {
            DISKS.put("b" + big, "1536MiB");
        }
        for (int small = 1; small <= 3; small++) {
            DISKS.put("s" + small, "768MiB");
        }
        DISKS.put("fast", "1GiB");
        // The drives of a pool of one drive, which the installer does not allow a pool: a making admits them.
        DISKS.put("o1", "1GiB");
        DISKS.put("o2", "1GiB");
    }

    /** The pool's own five drives. */
    private static final List<String> POOL = List.of("d1", "d2", "d3", "d4", "d5");

    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");

    private static LiveIncusHost daystrom;
    private static String vm;
    private static VmShell shell;
    private static String images;
    private static final Map<String, String> SERIALS = new LinkedHashMap<>();
    private static String rootSerial;
    private static final List<String> SECONDS = new ArrayList<>();

    /** The checksum of the file written into the pool; every row of its life reads it back unchanged. */
    private static String film;

    /** The byte of the film whose block the mending rows damage: 20 MiB in, as E9 did. */
    private static final long FILM_BYTE = 20L * 1024 * 1024;

    /**
     * The seconds of the class a row must end within: the test call ends at 600 s and about 140 s of it pass outside
     * the class's rows (the build's tasks, the served app, the teardown deleting the machine; measured in the drill's
     * first run), so a row that would end later is reported as not run instead and runs in a call of its own.
     */
    private static final long CLASS_SECONDS = 430;

    private static long classStarted;

    @BeforeAll
    static void setUp() throws Exception {
        classStarted = System.nanoTime();
        daystrom = LiveIncusHost.requirePrimary();
        // The drill's volumes live in the default storage pool, which may be a filesystem of its own (Daystrom's is).
        String[] df = daystrom.hostCommand("df", "--output=avail", "-B1", "/var/lib/incus/storage-pools/default")
            .split("\n");
        assertThat(Long.parseLong(df[df.length - 1].trim())).as("room for the drill on the test server")
            .isGreaterThan(13 * GIB);
        vm = "pxn-" + UUID.randomUUID().toString().substring(0, 8);
        images = daystrom.hostCommand("incus", "image", "list", "-f", "csv", "-c", "f");
        long started = System.nanoTime();
        try {
            for (Map.Entry<String, String> disk : DISKS.entrySet()) {
                daystrom.hostCommand(120, "incus", "storage", "volume", "create", "default", vm + "-" + disk.getKey(),
                    "--type=block", "size=" + disk.getValue());
            }
            daystrom.hostCommand(900, "incus", "init", "images:debian/13", vm, "--vm", "-c", "limits.cpu=2", "-c",
                "limits.memory=1GiB", "-c", "security.secureboot=false");
            for (String disk : DISKS.keySet()) {
                daystrom.hostCommand(120, "incus", "storage", "volume", "attach", "default", vm + "-" + disk, vm,
                    disk);
            }
            daystrom.hostCommand(120, "incus", "start", vm);
            shell = new VmShell();
            waitForAgent();
            shell.require("apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq"
                + " --no-install-recommends mdadm lvm2 btrfs-progs gdisk xfsprogs sudo >/dev/null", 900);
            readSerials();
            // What the operator prepares: the fast volume group on its own drive, and a filesystem on d5 to be erased;
            // and the service's own account, which the sudoers grant names and the sandboxed row runs as.
            shell.require("pvcreate -q /dev/" + node("fast") + " && vgcreate -q hoh_fast /dev/" + node("fast")
                + " && mkfs.ext4 -q -L films3 /dev/" + node("d5") + " && useradd --system --user-group --shell"
                + " /usr/sbin/nologin hohenheim", 120);
            // The REAL installer, run as root would at install, allowing the seven data disks by serial.
            String installer = Base64.getEncoder().encodeToString(Files.readAllBytes(HostFixtures.INSTALLER));
            // In pieces: one argument of a command line holds at most 128 KiB, on the test server and in the machine.
            shell.require(": > /root/install-host.b64", 60);
            for (int at = 0; at < installer.length(); at += 60_000) {
                shell.require("printf '%s' '" + installer.substring(at, Math.min(installer.length(), at + 60_000))
                    + "' >> /root/install-host.b64", 120);
            }
            shell.require("base64 -d /root/install-host.b64 > /root/install-host.sh", 60);
            StringBuilder install = new StringBuilder("bash /root/install-host.sh --helper-only --volume-root"
                + " /srv/hoh-volumes --pool-fast hoh_fast");
            for (String disk : DISKS.keySet()) {
                if (!disk.equals("fast") && !disk.startsWith("o")) {
                    install.append(" --pool-drive ").append(serial(disk));
                }
            }
            shell.require(install + " >/dev/null", 300);
            Db.run(APP.database(), () -> {
                Row server = Models.get(HostModel.class).createEmptyRow();
                server.set(HostModel.NAME, vm);
                server.set(HostModel.MODE, HostModel.MODE_SSH);
                Models.get(HostModel.class).save(server);
            });
        } finally {
            SECONDS.add("setup " + seconds(started));
        }
    }

    @AfterAll
    static void tearDown() {
        if (vm == null) {
            return;
        }
        System.out.println("DRILL SECONDS " + vm + ": " + String.join(", ", SECONDS));
        try {
            Db.run(APP.database(), () -> {
                Row server = Models.get(HostModel.class).findByName(vm);
                if (server != null) {
                    HardDeletes.row(Models.get(HostModel.class), server);
                }
            });
        } finally {
            quietly("incus", "delete", "--force", vm);
            for (String disk : DISKS.keySet()) {
                quietly("incus", "storage", "volume", "delete", "default", vm + "-" + disk);
            }
            try {
                for (String image : daystrom.hostCommand("incus", "image", "list", "-f", "csv", "-c", "f")
                        .split("\n")) {
                    if (!image.isBlank() && images != null && !images.contains(image.trim())) {
                        quietly("incus", "image", "delete", image.trim());
                    }
                }
                String left = daystrom.hostCommand("incus", "list", "-f", "csv", "-c", "n") + "\n"
                    + daystrom.hostCommand("incus", "storage", "volume", "list", "default", "-f", "csv", "-c", "n");
                System.out.println("DRILL LEFT " + vm + ": " + (left.contains(vm) ? "SOMETHING: " + left : "nothing"));
            } catch (IOException unread) {
                System.out.println("DRILL LEFT " + vm + ": not read - " + unread.getMessage());
            }
        }
    }

    /**
     * 1. The preview of the mixed set, in words. 2. Every wrong request refused in its words. 3. The pool made: the
     * machine holds exactly what the models say. 4. A file written and read. 5. A restart: assembled and mounted by
     * the boot, the file the same. The pool stays for the rows of its life.
     */
    @Test
    @Order(1)
    void aPoolIsMadeOnRealKernelCodeAndComesBackAfterARestart() {
        long started = System.nanoTime();
        Db.run(APP.database(), () -> {
            Row server = server();
            clean(server);
            DiskPools pools = new DiskPools(SMALL);
            DiskPools.Request tank = new DiskPools.Request("tank", serials(POOL), List.of(serial("d5")));

            // 1. The preview: three parts' worth usable, protection, and why the upper GiB of d5 waits.
            assertThat(said(pools.preview(server, tank, shell))).as("step 1: the plan")
                .startsWith("tank: 3.2 GB usable, two drives may fail (2.1 GB set aside for that). 1.1 GB on 1 drive"
                    + " waits for 3 more drives of at least 2.1 GB. 4 parts are planned and 2 are built now; their"
                    + " write journals take 128 MB of the fast drives now");

            // 2a. A name clash: an array called hoh-tank-p1 under another UUID (a disk from another machine, here
            // a mirror over d6 and d7) refuses the making in words, and is never touched.
            shell.require("mdadm --create /dev/md/hoh-tank-p1 --name=hoh-tank-p1 --level=1 --raid-devices=2"
                + " --metadata=1.2 --run /dev/" + node("d6") + " /dev/" + node("d7") + " </dev/null >/dev/null 2>&1"
                + " && udevadm settle", 120);
            try {
                assertThat(said(pools.preview(server, tank, shell))).as("step 2a: a name clash\n" + report(server))
                    .contains("An array or partition named for pool tank that no record of this Hohenheim holds is on"
                        + " the server (p1 (");
                assertThat(shell.require("cat /proc/mdstat", 30)).as("step 2a: the foreign mirror untouched")
                    .contains("raid1");
            } finally {
                shell.require("mdadm --stop /dev/md/hoh-tank-p1 >/dev/null 2>&1; mdadm --zero-superblock /dev/"
                    + node("d6") + " /dev/" + node("d7") + " && udevadm settle", 120);
            }

            // 2. Refused in words before anything is touched: d5's filesystem unnamed, the system disk, three drives.
            assertThat(said(pools.preview(server, new DiskPools.Request("tank", serials(POOL), List.of()), shell)))
                .as("step 2: a drive holding a filesystem").contains("The drive " + serial("d5")
                    + " holds A filesystem called films3; name it under confirm to have it erased.");
            assertThat(said(pools.preview(server, new DiskPools.Request("tank", List.of(serial("d1"), serial("d2"),
                serial("d3"), rootSerial), List.of(rootSerial)), shell))).as("step 2: the system disk")
                .contains("The drive " + rootSerial + " was not allowed for a disk pool")
                .contains("The drive " + rootSerial + " holds " + vm + " itself and is never erased.");
            assertThat(said(pools.preview(server, new DiskPools.Request("tank", serials(POOL).subList(0, 3),
                List.of()), shell))).as("step 2: three drives").contains("A pool needs at least 4 drives; 3 were"
                    + " chosen.");
            assertThat(shell.require("lsblk -nr -o NAME,FSTYPE,LABEL /dev/" + node("d5"), 30))
                .as("step 2: nothing touched").contains("films3");

            // 3. Made: the machine holds exactly what the models say, each array under its recorded UUID.
            DiskPools.Made made = pools.make(server, tank, shell, DiskPools.Progress.NONE);
            assertThat(said(made.words())).as("step 3: made").startsWith("tank is made on " + vm + ": ");
            requireMade(server, "step 3", serials(POOL), 2);

            // 4. A file written and read back.
            film = shell.require("head -c 52428800 /dev/urandom > /srv/pool/tank/film && sync"
                + " && sha256sum /srv/pool/tank/film | cut -c1-64", 300);
            assertThat(film).as("step 4: written").hasSize(64);

            // 5. A clean restart: the BOOT assembles the arrays with their journals and mounts the pool.
            restart(false);
            requireBootMounted("step 5");
            pools.observeOne(server, pool(server), shell);
            requireMade(server, "step 5", serials(POOL), 2);
            requireFilm("step 5");
        });
        SECONDS.add("made, restarted " + seconds(started));
    }

    /**
     * A drive pulled ({@code device/delete}, as the kernel loses a drive): the pool keeps serving the file, the next
     * look takes the drive out of every part that still lists it, and the pool says which drive is gone and that one
     * more may fail; one latch moves.
     */
    @Test
    @Order(2)
    void aPulledDriveLeavesThePoolServingWithOneDriveOfProtection() {
        long started = System.nanoTime();
        withinTheCall("pull one drive", 30);
        Db.run(APP.database(), () -> {
            Row server = server();
            requireHealthyPool(server);
            pull("d1");
            new DiskPools(SMALL).observe(server, shell);
            String seen = "\n" + report(server);
            assertThat(health(server)).as("one more drive may fail, naming d1 (by its bay where the machine says one)"
                + seen).startsWith("degraded Your data is safe; one more drive may fail. The drive " + serial("d1")
                    + " ").contains(" is missing").doesNotContain(serial("d2"));
            for (int part : List.of(1, 2)) {
                assertThat(DiskPools.read(shell, "tank", arrays(server)).machine().arrays().get(part).degraded())
                    .as("part " + part + " misses d1 in md's own count" + seen).isEqualTo(1);
            }
            assertThat(latch(server)).as("the latch moved once").isEqualTo("degraded");
            requireFilm("a drive pulled");
        });
        SECONDS.add("pull one " + seconds(started));
    }

    /** A second drive pulled: still readable, and no drive may fail now, at error level. */
    @Test
    @Order(3)
    void aSecondPulledDriveLeavesNoProtectionAndTheFileReadable() {
        long started = System.nanoTime();
        withinTheCall("pull a second drive", 30);
        Db.run(APP.database(), () -> {
            Row server = server();
            if (!"degraded".equals(healthToken(server)) || present("d1")) {
                requireHealthyPool(server);
                pull("d1");
                new DiskPools(SMALL).observe(server, shell);
            }
            pull("d2");
            new DiskPools(SMALL).observe(server, shell);
            String seen = "\n" + report(server);
            assertThat(health(server)).as("no drive may fail, naming d1 and d2" + seen)
                .startsWith("unprotected No drive may fail now: do not pull any drive. The drive ")
                .contains("The drive " + serial("d1") + " ").contains("The drive " + serial("d2") + " ");
            assertThat(latch(server)).as("the latch rose to error level").isEqualTo("unprotected");
            requireFilm("two drives pulled");
        });
        SECONDS.add("pull a second " + seconds(started));
    }

    /**
     * The pulled drives only stalled and come back (the bus scanned again): each is put in again and rebuilt in every
     * part, said as such, never as a replacement; once rebuilt the pool is healthy and the file the same.
     */
    @Test
    @Order(4)
    void aStalledDriveThatComesBackIsRebuiltInPlace() {
        long started = System.nanoTime();
        withinTheCall("stalled drives come back", 90);
        Db.run(APP.database(), () -> {
            Row server = server();
            if (!"unprotected".equals(healthToken(server))) {
                requireHealthyPool(server);
                pull("d1");
                pull("d2");
                new DiskPools(SMALL).observe(server, shell);
            }
            rescan();
            // What the kernel did by itself with the returning members (the boot's incremental rule ran for them).
            System.out.println("DRILL FACT drives back, before Hohenheim acts:\n" + shell.run("cat /proc/mdstat;"
                + " mdadm --examine /dev/" + node("d1") + "1 | grep -E 'Events|Array UUID|Device Role|State :';"
                + " dmesg | grep -iE 'md|raid' | tail -n 8", 60).text());
            long writtenBefore = sectorsWritten("d1");
            new DiskPools(SMALL).observe(server, shell);
            String seen = "\n" + report(server);
            System.out.println("DRILL FACT drives back, after Hohenheim added them:\n" + shell.run("cat /proc/mdstat",
                30).text());
            assertThat(health(server)).as("came back and rebuilt" + seen)
                .contains("The drive " + serial("d1") + " came back and is being rebuilt; it was not replaced.");
            settleArrays();
            System.out.println("DRILL FACT the rebuild wrote " + (sectorsWritten("d1") - writtenBefore) / 2048
                + " MiB to d1, whose two built parts hold " + shell.require("cat /sys/block/" + node("d1") + "/"
                + node("d1") + "1/size", 30) + " sectors each: a catch-up writes only what it missed, a full rebuild"
                + " all of it");
            new DiskPools(SMALL).observe(server, shell);
            assertThat(health(server)).as("healthy again\n" + report(server)).isEqualTo("healthy Healthy: two drives"
                + " may fail.");
            requireFilm("drives back");
        });
        SECONDS.add("stalled drives back " + seconds(started));
    }

    /**
     * A failed drive replaced by a larger one, with the power cut while part 2 is rebuilt: the boot brings the pool
     * back, the next contacts finish the replacement, and the larger drive is a member of every part.
     */
    @Test
    @Order(5)
    void aFailedDriveIsReplacedByALargerOneThroughAPowerCut() {
        long started = System.nanoTime();
        withinTheCall("replace a failed drive with a cut", 160);
        Db.run(APP.database(), () -> {
            Row server = server();
            requireHealthyPool(server);
            pull("d1");
            DiskPools pools = new DiskPools(SMALL);
            pools.observe(server, shell);
            int built = builtParts(server);
            DiskPools.Replacement replace = new DiskPools.Replacement("tank", serial("d1"), serial("d6"), List.of());
            assertThat(said(pools.preview(server, replace, shell))).as("the plan")
                .startsWith("tank: " + serial("d6") + " takes the place of " + serial("d1") + ", rebuilt part by part"
                    + " with the least protected first, " + built + " parts.");
            shell.cutAt = "'fail' '2'";
            assertThatThrownBy(() -> pools.replace(server, replace, shell, DiskPools.Progress.NONE))
                .as("the power is cut in part 2").isInstanceOf(Violations.class)
                .satisfies(refused -> assertThat(said((Violations) refused)).contains(" stopped answering"));
            assertThat(Models.get(DiskPoolJournalModel.class).findByPoolId(pool(server).get(DiskPoolModel.ID))
                .get(DiskPoolJournalModel.STEP)).as("the journal waits at part 2").isEqualTo("rebuild:2");
            restart(true);
            System.out.println("DRILL FACT the boot after the cut in the replacement, before any settle:\n"
                + shell.run("cat /proc/mdstat; findmnt -n /srv/pool/tank; dmesg | grep -iE 'kicking|non-fresh|md/raid'"
                    + " | tail -n 8", 60).text());
            String last = "";
            for (int contact = 0; contact < 6 && !last.contains("took the place of"); contact++) {
                List<Microcopy> settled = pools.settle(server, shell);
                last = settled.isEmpty() ? "nothing settled" : said(settled.get(0));
                settleArrays();
            }
            String seen = "\n" + report(server);
            assertThat(last).as("finished by the contacts after the boot" + seen)
                .isEqualTo(serial("d6") + " took the place of " + serial("d1") + " in tank");
            pools.observe(server, shell);
            List<String> want = new ArrayList<>(serials(POOL));
            want.set(0, serial("d6"));
            requireMade(server, "replaced", want, built);
            assertThat(health(server)).as("healthy" + seen).isEqualTo("healthy Healthy: two drives may fail.");
            requireFilm("replaced through a cut");
        });
        SECONDS.add("replace with a cut " + seconds(started));
    }

    /** A working drive swapped onto another in service: no part misses a member at any moment it is looked at. */
    @Test
    @Order(6)
    void aWorkingDriveIsSwappedWithoutLosingProtection() {
        long started = System.nanoTime();
        withinTheCall("planned swap", 90);
        Db.run(APP.database(), () -> {
            Row server = server();
            requireHealthyPool(server);
            String old = members(server).contains(serial("d2")) ? serial("d2") : serial("d3");
            int[] mostMissing = {0};
            List<String> samples = new ArrayList<>();
            DiskPools.Progress watched = new DiskPools.Progress() {
                @Override
                public void stepDone(@NonNull String stage, @NonNull Microcopy words) {
                }

                @Override
                public boolean stopRequested() {
                    String degraded = shell.run("cat /sys/block/md*/md/degraded 2>/dev/null", 60).text();
                    samples.add(degraded.replace('\n', ' '));
                    for (String line : degraded.split("\n")) {
                        if (line.trim().matches("\\d")) {
                            mostMissing[0] = Math.max(mostMissing[0], Integer.parseInt(line.trim()));
                        }
                    }
                    return false;
                }
            };
            Microcopy swapped = new DiskPools(SMALL).replace(server, new DiskPools.Replacement("tank", old,
                serial("d7"), List.of()), shell, watched);
            String seen = "\n" + report(server) + "\nsamples: " + samples;
            assertThat(said(swapped)).as("swapped" + seen).isEqualTo(serial("d7") + " took the place of " + old
                + " in tank");
            assertThat(mostMissing[0]).as("no part ever missed a member" + seen).isZero();
            assertThat(members(server)).as("d7 in, the old drive out" + seen).contains(serial("d7"))
                .doesNotContain(old);
            requireFilm("swapped");
        });
        SECONDS.add("planned swap " + seconds(started));
    }

    /** Taken apart on request, its name typed again: no array, volume or journal left, every drive empty, allowed. */
    @Test
    @Order(7)
    void aPoolIsTakenApartOnRequest() {
        long started = System.nanoTime();
        withinTheCall("take apart", 110);
        Db.run(APP.database(), () -> {
            Row server = server();
            if (pool(server) == null) {
                requireHealthyPool(server);
            }
            DiskPools pools = new DiskPools(SMALL);
            assertThatThrownBy(() -> pools.takeApart(server, "tank", "tnak", shell)).as("mistyped")
                .isInstanceOf(Violations.class);
            assertThat(said(pools.takeApart(server, "tank", "tank", shell))).as("taken apart")
                .isEqualTo("tank on " + vm + " is taken apart: its drives are empty and stay allowed for a pool");
            requireClean(server, "taken apart");
            pools.preview(server, new DiskPools.Request("again", serials(POOL), List.of()), shell);
            for (Row drive : Models.get(HostDriveModel.class).findByServerId(server.get(HostModel.ID))) {
                if (serials(POOL).contains(String.valueOf((Object) drive.get(HostDriveModel.SERIAL)))) {
                    assertThat(drive.get(HostDriveModel.POOL_ALLOWED)).as(drive.get(HostDriveModel.SERIAL)
                        + " stays allowed").isEqualTo(true);
                }
            }
        });
        SECONDS.add("taken apart " + seconds(started));
    }

    /**
     * A drive added and the pool grown over it with the power cut while LVM moves part 2 aside, at the drill's part
     * size: the second round of the user's move. 1. The pool as round 2 starts: three big drives and a small one, the
     *    files of round 1 and 2 in it. 2. Grown onto the second small drive, the power cut at the second ask about part
     *    2's move, while LVM moves it in the background. 3. The boot mounts the pool, LVM's move goes on, the next
     *    contacts finish the growth. 4. The round ends as it does without a cut: every file right, the space the
     *    planner promised, every part over five drives with two drives of protection.
     */
    @Test
    @Order(8)
    void aDriveIsAddedAndThePoolGrowsThroughAPowerCut() {
        long started = System.nanoTime();
        Round round = ROUNDS.get(1);
        withinTheCall("add a drive and grow, with a cut", round.seconds() + 40);
        Db.run(APP.database(), () -> {
            Row server = server();

            // 1. The pool as round 2 starts.
            Map<String, String> files = roundStart(server, round);

            // 2. Grown, the power cut at the second ask about part 2's move.
            DiskPoolGrowth growth = new DiskPoolGrowth(new DiskPools(round.sizing()));
            DiskPools.Request added = new DiskPools.Request(MOVE_POOL, serials(round.added()), List.of());
            System.out.println("DRILL FACT the plan: " + said(growth.preview(server, added, shell)));
            shell.cutAt = "'move' '2'";
            shell.cutSkip = 1;
            assertThatThrownBy(() -> growth.add(server, added, shell, DiskPools.Progress.NONE))
                .as("step 2: the power is cut").isInstanceOf(Violations.class)
                .satisfies(refused -> assertThat(said((Violations) refused)).contains(" stopped answering"));
            assertThat(Models.get(DiskPoolJournalModel.class).findByPoolId(pool(server, MOVE_POOL)
                .get(DiskPoolModel.ID)).get(DiskPoolJournalModel.STEP)).as("step 2: the journal waits at the move")
                .isEqualTo("move:2");

            // 3. The boot mounts the pool; LVM's move goes on; the next contacts finish.
            restart(true);
            requireBootMounted("grow", MOVE_POOL);
            String last = "";
            for (int contact = 0; contact < 8 && !last.startsWith(MOVE_POOL + " grew onto"); contact++) {
                List<Microcopy> settled = new DiskPools(round.sizing()).settle(server, shell);
                last = settled.isEmpty() ? "nothing settled" : said(settled.get(0));
                System.out.println("DRILL FACT contact " + contact + " after the cut: " + last);
                // LVM's own pvmove without arguments waits for a move in flight to end.
                shell.run("pvmove >/dev/null 2>&1; true", 300);
            }
            assertThat(last).as("step 3: finished after the boot\n" + report(server, MOVE_POOL))
                .startsWith(MOVE_POOL + " grew onto " + serial(round.added().get(0)));

            // 4. The round ends as it does without a cut.
            roundEnd(server, round, files, "step 4: grown through a cut");
        });
        SECONDS.add("add and grow with a cut " + seconds(started));
    }

    /** @return the step boundaries of a making while its drives are cut and its arrays built */
    static Stream<String> arrayBoundaries() {
        return boundariesOf("claim", "parts");
    }

    /** @return the step boundaries of a making while its volume is made, joined and registered */
    static Stream<String> volumeBoundaries() {
        return boundariesOf("volume", "register");
    }

    /**
     * @return every boundary of a making of two built parts whose step belongs to one of {@code stages}; only those
     *         {@code hohenheim.drill.boundaries} names (comma separated) when it is set, so a call holds the rows
     *         that fit it
     */
    private static Stream<String> boundariesOf(@NonNull String... stages) {
        List<String> wanted = List.of(stages);
        String only = System.getProperty("hohenheim.drill.boundaries", "");
        return DiskPoolWorks.making(2).stream().filter(step -> wanted.contains(step.kind().stage()))
            .map(DiskPoolSteps.Step::token)
            .filter(token -> only.isBlank() || List.of(only.split(",")).contains(token));
    }

    /**
     * A power cut ({@code incus stop --force}) right before each step that cuts the drives or builds an array, its
     * journal naming that step: after the start the next contact finishes it, and the machine and the models agree.
     *
     * AIDEV-NOTE: the boundaries are two tables, the arrays' and the volume's, only because one test call has 600 s
     * and each row boots the machine: each table with the class's setup fits one call (run them as two calls).
     */
    @ParameterizedTest(name = "power cut before {0}")
    @MethodSource("arrayBoundaries")
    @Order(10)
    void aMakingCutByPowerWhileItsArraysAreBuiltIsFinishedByItsJournal(String boundary) {
        cutAndSettle(boundary);
    }

    /**
     * The same power cut right before each step that makes, joins or registers the volume; once the volume step was
     * done before the cut, the BOOT mounts the pool by itself, before any settle.
     */
    @ParameterizedTest(name = "power cut before {0}")
    @MethodSource("volumeBoundaries")
    @Order(11)
    void aMakingCutByPowerWhileItsVolumeIsMadeIsFinishedByItsJournal(String boundary) {
        cutAndSettle(boundary);
    }

    /** One row: a clean machine, the making cut before {@code boundary}, the start, the settle, the made pool. */
    private static void cutAndSettle(@NonNull String boundary) {
        long started = System.nanoTime();
        withinTheCall("power cut before " + boundary, 110);
        Db.run(APP.database(), () -> {
            Row server = server();
            clean(server);
            cutBefore(server, boundary);
            restart(true);
            if (boundary.equals("extend:2") || boundary.equals("register")) {
                // The volume step made the unit and its link durable before it counted as done.
                requireBootMounted(boundary);
            }
            List<Microcopy> settled = new DiskPools(SMALL).settle(server, shell);
            assertThat(settled).as(boundary + ": one pool settled").hasSize(1);
            assertThat(said(settled.get(0))).as(boundary + ": finished").startsWith("tank is made on " + vm + ": ");
            requireMade(server, boundary, serials(POOL), 2);
            takeApart(server, boundary);
        });
        SECONDS.add(boundary + " " + seconds(started));
    }

    /** A power cut before the second part with d3 gone when the machine comes back: taken apart, without a person. */
    @Test
    @Order(12)
    void aMakingCutWithADriveGoneIsTakenApart() throws IOException {
        long started = System.nanoTime();
        withinTheCall("cut with d3 gone", 90);
        Db.run(APP.database(), () -> {
            Row server = server();
            clean(server);
            cutBefore(server, "part:2");
            try {
                daystrom.hostCommand(120, "incus", "storage", "volume", "detach", "default", vm + "-d3", vm);
                restart(true);
                List<Microcopy> settled = new DiskPools(SMALL).settle(server, shell);
                assertThat(said(settled.get(0))).as("taken back").isEqualTo("The interrupted making of tank on " + vm
                    + " was taken back: its drives are empty");
                PoolMachine machine = DiskPools.read(shell, "tank", List.of()).machine();
                assertThat(machine.arrays()).as("no array").isEmpty();
                assertThat(machine.groupSize()).as("no volume group").isNull();
                assertThat(machine.journals()).as("no journal").isEmpty();
                for (String disk : List.of("d1", "d2", "d4", "d5")) {
                    assertThat(machine.disks().get(serial(disk)).partitions()).as(disk + " empty").isEmpty();
                }
                assertThat(Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID))).as("forgotten")
                    .isEmpty();
            } catch (IOException failed) {
                throw new IllegalStateException(failed);
            } finally {
                try {
                    daystrom.hostCommand(120, "incus", "storage", "volume", "attach", "default", vm + "-d3", vm, "d3");
                } catch (IOException ignored) {
                    System.out.println("DRILL d3 not attached again: " + ignored.getMessage());
                }
            }
        });
        SECONDS.add("cut with d3 gone " + seconds(started));
    }

    /**
     * A spare reserve takes a pulled drive by itself: 1. switched on over the five drives. 2. d1 pulled: the look that
     *    sees it starts the rebuild onto the reserve and moves the latch once. 3. The next contacts finish it without
     *    anyone acting, no part ever two members short. 4. Every built part over the four drives left with its
     *    journal, two drives may fail again, the reserve used up, the latch back at healthy, the film unchanged.
     */
    @Test
    @Order(13)
    void aSpareReserveRebuildsAPulledDriveByItself() {
        long started = System.nanoTime();
        withinTheCall("reserve failover", 200);
        Db.run(APP.database(), () -> {
            Row server = server();
            requireFiveDrives(server);
            DiskPools pools = new DiskPools(SMALL);

            // 1. On.
            String on = said(pools.reserve(server, "tank", true, false, shell));
            System.out.println("DRILL FACT reserve on: " + on);
            assertThat(on).as("step 1: on\n" + report(server)).startsWith("tank keeps a spare reserve of ");
            List<String> left = new ArrayList<>(members(server));
            left.remove(serial("d1"));

            // 2. d1 pulled: the rebuild starts at this look; md's count of missing members sampled before every arm.
            int[] mostMissing = {0};
            shell.beforeArm = script -> {
                for (String line : shell.run("cat /sys/block/md*/md/degraded 2>/dev/null", 30).text().split("\n")) {
                    if (line.trim().matches("\\d")) {
                        mostMissing[0] = Math.max(mostMissing[0], Integer.parseInt(line.trim()));
                    }
                }
            };
            try {
                pull("d1");
                pools.observe(server, shell);
                assertThat(latch(server)).as("step 2: one alert\n" + report(server)).isEqualTo("degraded");

                // 3. The next contacts finish it.
                for (int contact = 0; contact < 12 && journalOf(server) != null; contact++) {
                    List<Microcopy> settled = pools.settle(server, shell);
                    System.out.println("DRILL FACT contact " + contact + ": "
                        + (settled.isEmpty() ? "nothing settled" : said(settled.get(0))));
                    settleArrays();
                }
            } finally {
                shell.beforeArm = null;
            }
            String seen = "\n" + report(server);
            assertThat(journalOf(server)).as("step 3: finished" + seen).isNull();
            assertThat(mostMissing[0]).as("step 3: no part was ever two members short" + seen).isLessThanOrEqualTo(1);

            // 4. Two drives may fail again over the four left.
            pools.observe(server, shell);
            PoolMachine machine = DiskPools.read(shell, "tank", arrays(server)).machine();
            assertThat(machine.arrays()).as("step 4: parts built" + seen).isNotEmpty();
            machine.arrays().forEach((part, array) -> {
                assertThat(new TreeSet<>(array.members())).as("step 4: part " + part + seen)
                    .isEqualTo(new TreeSet<>(left));
                assertThat(array.journal()).as("step 4: part " + part + " journal" + seen).isTrue();
                assertThat(array.degraded()).as("step 4: part " + part + " whole" + seen).isZero();
            });
            assertThat(health(server)).as("step 4: protected again" + seen).startsWith("healthy Healthy: two drives may"
                + " fail. The reserve is used up: add a drive to have one again (");
            assertThat(latch(server)).as("step 4: one alert again").isEqualTo("healthy");
            requireFilm("rebuilt onto the reserve");
        });
        SECONDS.add("reserve failover " + seconds(started));
    }

    /**
     * A second drive lost while the reserve takes the first: 1. on, d1 pulled, and d2 pulled while LVM moves the
     *    first part aside. 2. The next contact drops the rebuild where it stands, the emptied part joined back. 3. No
     *    drive may fail now, said at error level; the reserve says it takes one failed drive only; the film readable.
     */
    @Test
    @Order(14)
    void aSecondDriveLostDuringTheRebuildOntoTheReserveStopsIt() {
        long started = System.nanoTime();
        withinTheCall("a second drive during the reserve's rebuild", 200);
        Db.run(APP.database(), () -> {
            Row server = server();
            requireFiveDrives(server);
            DiskPools pools = new DiskPools(SMALL);
            pools.reserve(server, "tank", true, false, shell);

            // 1. d1 pulled; d2 pulled at the first move of the rebuild.
            boolean[] pulled = {false};
            shell.beforeArm = script -> {
                if (!pulled[0] && script.contains("'move'")) {
                    pulled[0] = true;
                    pull("d2");
                }
            };
            try {
                pull("d1");
                pools.observe(server, shell);
            } finally {
                shell.beforeArm = null;
            }
            assertThat(pulled[0]).as("step 1: d2 pulled during a move\n" + report(server)).isTrue();

            // 2. Dropped where it stands.
            String last = "";
            for (int contact = 0; contact < 6 && journalOf(server) != null; contact++) {
                List<Microcopy> settled = pools.settle(server, shell);
                last = settled.isEmpty() ? "nothing settled" : said(settled.get(0));
                shell.run("pvmove >/dev/null 2>&1; true", 300);
            }
            String seen = "\n" + report(server);
            assertThat(last).as("step 2: dropped" + seen).isEqualTo("The rebuild of tank onto its reserve stopped: 2"
                + " drives are gone. What it made anew stays; the rest waits for a person to replace a drive");
            PoolMachine machine = DiskPools.read(shell, "tank", arrays(server)).machine();
            assertThat(machine.groupFree()).as("step 2: every built part back in the volume group" + seen).isNotNull();
            machine.arrays().forEach((part, array) -> assertThat(array.pvSize()).as("step 2: part " + part
                + " is a volume of the pool" + seen).isNotNull());

            // 3. What the pool says.
            pools.observe(server, shell);
            assertThat(health(server)).as("step 3: no drive may fail" + seen)
                .startsWith("unprotected No drive may fail now: do not pull any drive. ")
                .contains("The drive " + serial("d1") + " ").contains("The drive " + serial("d2") + " ")
                .endsWith("The reserve takes one failed drive only and 2 drives are missing: replace all of them but"
                    + " one and the last is rebuilt onto the reserve by itself.");
            assertThat(latch(server)).as("step 3: at error level").isEqualTo("unprotected");
            requireFilm("a second drive lost during the reserve's rebuild");
        });
        SECONDS.add("second drive during the reserve's rebuild " + seconds(started));
    }

    /**
     * A silently damaged block mended (E9's shape): 1. byte 20 MiB of the film followed down the watcher's own way
     *    to one page of one member, which holds the film's bytes there. 2. That page overwritten with random bytes on
     *    the member: a reader gets an error and the kernel names the block. 3. The next look mends it: the pool says
     *    "1 block of film repaired", the member holds the film's bytes again, the film reads right. 4. Damaged again
     *    while another arm holds the pool's lock: the helper refuses the write, nothing is written, and the film is
     *    named damaged with the helper's reason. 5. The lock let go and the film read again: mended, no longer named.
     *    6. A flood of 250 complaints: the watcher's read hands back 200 and the cursor of the last it read, the next
     *    read the other 50, the one after none.
     */
    @Test
    @Order(15)
    void aSilentlyDamagedBlockIsMendedAndTheFileReadsRight() {
        long started = System.nanoTime();
        withinTheCall("a damaged block mended", 200);
        Db.run(APP.database(), () -> {
            Row server = server();
            requireHealthyPool(server);
            requireNoReserve(server);

            // 1. The way down.
            DiskPoolMending.Place place = placeOfFilm(server);
            String node = nodeOf(server, place, place.slot());
            long at = memberByte(node, place);
            String original = filmPage();
            assertThat(memberPage(node, at)).as("step 1: the member holds the film's bytes at " + place).isEqualTo(
                original);

            // 2. Damaged: a reader gets an error, the kernel names the block.
            damage(node, at);
            HostShell.Result reader = shell.run("cat /srv/pool/tank/film > /dev/null", 120);
            System.out.println("DRILL FACT reader of the damaged film: exit " + reader.exitCode() + " " + reader.text());
            assertThat(shell.require("journalctl -k --no-pager -o cat | grep -c 'csum failed' || true", 30).trim())
                .as("step 2: the kernel named it").isNotEqualTo("0");

            // 3. Mended at the next look.
            long looked = System.nanoTime();
            new DiskPools(SMALL).observe(server, shell);
            System.out.println("DRILL FACT the look that mended took " + seconds(looked));
            String seen = "\n" + report(server);
            assertThat(health(server)).as("step 3: said" + seen).contains("1 block of film repaired");
            assertThat(memberPage(node, at)).as("step 3: the member holds the film's bytes again").isEqualTo(original);
            requireFilm("mended");

            // 4. Damaged again while another arm holds the pool's lock: the write is refused, the film named.
            damage(node, at);
            String damaged = memberPage(node, at);
            shell.require("setsid -f flock -o /run/hohenheim-pool-tank.lock sleep 600 </dev/null >/dev/null 2>&1;"
                + " sleep 1", 30);
            try {
                System.out.println("DRILL FACT reader while the lock is held: exit "
                    + shell.run("cat /srv/pool/tank/film > /dev/null", 120).exitCode());
                new DiskPools(SMALL).observe(server, shell);
                seen = "\n" + report(server);
                assertThat(health(server)).as("step 4: named with the helper's reason" + seen)
                    .contains("film is damaged: the repair of a block of it was refused (another pool arm works on"
                        + " pool tank now)");
                assertThat(memberPage(node, at)).as("step 4: nothing written").isEqualTo(damaged);
            } finally {
                shell.run("pkill -f 'flock -o /run/hohenheim-pool-tank.lock'; sleep 1", 30);
            }

            // 5. Read again: the kernel complains again, the next look mends it, and the film is whole.
            shell.run("cat /srv/pool/tank/film > /dev/null", 120);
            new DiskPools(SMALL).observe(server, shell);
            seen = "\n" + report(server);
            assertThat(health(server)).as("step 5: mended" + seen).contains("2 blocks of film repaired")
                .doesNotContain("is damaged");
            assertThat(memberPage(node, at)).as("step 5: the member holds the film's bytes again").isEqualTo(original);
            requireFilm("mended after a refusal");

            // 6. A flood of 250 complaints about a file that is not there: read 200 at a time from the cursor on.
            String dm = shell.require("basename \"$(readlink -f /dev/hoh_tank/data)\"", 30).trim();
            shell.require("for i in $(seq 1 250); do echo \"BTRFS warning (device " + dm + "): csum failed root 5"
                + " ino 999999 off $((i * 4096)) csum 0x00000000 expected csum 0x00000001 mirror 1\" > /dev/kmsg;"
                + " done; journalctl --sync", 60);
            String cursor = pool(server).get(DiskPoolModel.LOG_CURSOR);
            List<Integer> counts = new ArrayList<>();
            for (int look = 0; look < 3; look++) {
                String read = DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_MEND, "tank", "log", cursor);
                counts.add((int) read.lines().filter(line -> line.contains("ino 999999")).count());
                cursor = read.lines().filter(line -> line.startsWith("@@cursor ")).map(line -> line.substring(9))
                    .findFirst().orElse(cursor);
            }
            assertThat(counts).as("step 6: 200, then the other 50, then none").containsExactly(200, 50, 0);
            // The drill's own flood is not the pool's: its watcher starts after it.
            Row read = pool(server);
            read.set(DiskPoolModel.LOG_CURSOR, cursor);
            Models.get(DiskPoolModel.class).save(read);
        });
        SECONDS.add("damaged block mended " + seconds(started));
    }

    /**
     * A block damaged while a member of its part is missing (E10's shape): 1. a drive of another slot pulled, the
     *    block damaged. 2. The next look writes nothing and names the film damaged. 3. The drive back and rebuilt: the
     *    parities now agree with the wrong block, the reader still gets an error, and the film is still named. The
     *    film is written anew afterwards for the rows that follow.
     */
    @Test
    @Order(16)
    void aBlockDamagedWhileAMemberIsMissingIsNamedDamaged() {
        long started = System.nanoTime();
        withinTheCall("a damaged block named", 150);
        Db.run(APP.database(), () -> {
            Row server = server();
            requireHealthyPool(server);
            requireNoReserve(server);
            DiskPools pools = new DiskPools(SMALL);
            try {
                // 1. Another member's drive pulled, then the block damaged.
                DiskPoolMending.Place place = placeOfFilm(server);
                String node = nodeOf(server, place, place.slot());
                long at = memberByte(node, place);
                String other = nodeOf(server, place, (place.slot() + 1) % place.disks());
                String otherDisk = null;
                for (String disk : DISKS.keySet()) {
                    if (other.startsWith(node(disk))) {
                        otherDisk = disk;
                    }
                }
                assertThat(otherDisk).as("step 1: the drive of " + other).isNotNull();
                pull(otherDisk);
                pools.observe(server, shell);
                damage(node, at);
                String damaged = memberPage(node, at);
                assertThat(shell.run("cat /srv/pool/tank/film > /dev/null", 120).ok()).as("step 1: the reader errs")
                    .isFalse();

                // 2. Nothing written; the film named.
                pools.observe(server, shell);
                String seen = "\n" + report(server);
                assertThat(health(server)).as("step 2: named" + seen).contains("film is damaged: a block of it could"
                    + " not be repaired while a drive is missing; copy it back from elsewhere");
                assertThat(memberPage(node, at)).as("step 2: nothing written").isEqualTo(damaged);

                // 3. The drive back and rebuilt: still wrong, still named.
                rescan();
                pools.observe(server, shell);
                settleArrays();
                pools.observe(server, shell);
                assertThat(shell.run("cat /srv/pool/tank/film > /dev/null", 120).ok()).as("step 3: the reader still"
                    + " errs").isFalse();
                pools.observe(server, shell);
                seen = "\n" + report(server);
                assertThat(health(server)).as("step 3: still named" + seen).startsWith("healthy ")
                    .contains("film is damaged");
            } finally {
                film = shell.require("rm -f /srv/pool/tank/film && head -c 52428800 /dev/urandom"
                    + " > /srv/pool/tank/film && sync && sha256sum /srv/pool/tank/film | cut -c1-64", 300);
            }
        });
        SECONDS.add("damaged block named " + seconds(started));
    }

    /**
     * A third drive lost while the reserve takes the first: 1. on, d1 pulled; d2 and d3 pulled at the first move of the
     *    rebuild. 2. The next contacts. 3. What the pool says (every part stopped, at error level) and what a reader
     *    gets.
     */
    @Test
    @Order(17)
    void aThirdDriveLostDuringTheRebuildOntoTheReserveStopsThePool() {
        long started = System.nanoTime();
        withinTheCall("a third drive during the reserve's rebuild", 200);
        Db.run(APP.database(), () -> {
            Row server = server();
            requireFiveDrives(server);
            DiskPools pools = new DiskPools(SMALL);
            pools.reserve(server, "tank", true, false, shell);

            // 1. d1 pulled; d2 and d3 pulled at the first move of the rebuild.
            boolean[] pulled = {false};
            shell.beforeArm = script -> {
                if (!pulled[0] && script.contains("'move'")) {
                    pulled[0] = true;
                    pull("d2");
                    pull("d3");
                }
            };
            try {
                pull("d1");
                pools.observe(server, shell);
            } finally {
                shell.beforeArm = null;
            }
            assertThat(pulled[0]).as("step 1: d2 and d3 pulled during a move\n" + report(server)).isTrue();

            // 2. The next contacts.
            for (int contact = 0; contact < 4 && journalOf(server) != null; contact++) {
                List<Microcopy> settled = pools.settle(server, shell);
                System.out.println("DRILL FACT contact " + contact + " with three drives gone: "
                    + (settled.isEmpty() ? "nothing settled" : said(settled.get(0))));
            }
            pools.observe(server, shell);
            HostShell.Result reader = shell.run("sync; echo 3 > /proc/sys/vm/drop_caches; cat /srv/pool/tank/film"
                + " > /dev/null", 120);
            String seen = "\n" + report(server) + "\nreader: exit " + reader.exitCode() + " " + reader.text()
                + "\n" + shell.run("dmesg | grep -iE 'raid|btrfs' | tail -n 12", 30).text();
            System.out.println("DRILL FACT three drives gone during the rebuild onto the reserve:" + seen);

            // 3. What it says, and what a reader gets.
            assertThat(health(server)).as("step 3: every part stopped" + seen).startsWith("faulted ")
                .contains("The drive " + serial("d1") + " ").contains("The drive " + serial("d2") + " ")
                .contains("The drive " + serial("d3") + " ");
            assertThat(latch(server)).as("step 3: at error level").isEqualTo("faulted");
            assertThat(reader.ok()).as("step 3: the film cannot be read" + seen).isFalse();
        });
        SECONDS.add("third drive during the reserve's rebuild " + seconds(started));
    }

    /**
     * (H1) The helper called as the service calls it on its own machine: as the service's account, through sudo, under
     * the installer's sandbox (ProtectSystem=full, PrivateTmp=true), which held /usr and /etc read-only for the helper
     * up to version 14 (Starfleet 2026-12-05). 1. The sandbox is real: /etc is mounted read-only there. 2. A harmless
     * program the machine lacks is installed through it. 3. A pool is made through it: LVM's metadata and the mount
     * unit written, the pool mounted where the machine sees it. 4. Read back through it. 5. Taken apart through it:
     * the unit gone, nothing of the pool left.
     */
    @Test
    @Order(18)
    void theHelperCalledAsTheServiceDoesInstallsAndMakesAPool() {
        long started = System.nanoTime();
        withinTheCall("through the service's sandbox", 200);
        Db.run(APP.database(), () -> {
            Row server = server();
            clean(server);
            HostShell service = new ServiceShell();

            // 1. The service's view: /etc read-only, the helper the version this controller calls.
            assertThat(service.run("findmnt -n -o OPTIONS /etc", 60).text()).as("step 1: /etc is read-only there")
                .startsWith("ro");
            assertThat(PrivilegedHelper.standing(service)).as("step 1: the helper answers through sudo there")
                .isEqualTo(new PrivilegedHelper.Standing(PrivilegedHelper.VERSION));

            // 2. unzip, which the machine lacks, installed through the sandboxed call.
            assertThat(shell.run("command -v unzip", 30).ok()).as("step 2: the machine lacks unzip").isFalse();
            ServerProgramInstall.Done installed = ServerProgramInstall.run(service, List.of("unzip"));
            assertThat(installed.outcomes()).extracting(outcome -> outcome.said().token() + " " + outcome.line())
                .as("step 2: installed, refused nothing (" + installed.refused() + ")").containsExactly("installed ");
            assertThat(shell.require("command -v unzip", 30)).as("step 2: unzip answers").isEqualTo("/usr/bin/unzip");

            // 3. A pool made through it: mounted in the machine's own view, its unit written and enabled.
            DiskPools pools = new DiskPools(SMALL);
            DiskPools.Made made = pools.make(server, new DiskPools.Request("tank", serials(POOL),
                List.of(serial("d5"))), service, DiskPools.Progress.NONE);
            assertThat(said(made.words())).as("step 3: made\n" + report(server)).startsWith("tank is made on " + vm);
            requireMade(server, "step 3", serials(POOL), 2);
            assertThat(shell.require("systemctl is-enabled srv-pool-tank.mount && findmnt -n -o SOURCE /srv/pool/tank",
                60)).as("step 3: the unit enabled, the pool mounted for the machine")
                .isEqualTo("enabled\n/dev/mapper/hoh_tank-data");

            // 4. Read back through it: the machine's pool as the helper reads it from the service.
            PoolMachine read = DiskPools.read(service, "tank", arrays(server)).machine();
            assertThat(read).as("step 4: read through the sandbox").isNotNull();
            assertThat(read.filesystem() + " " + read.mount()).as("step 4: the pool's filesystem where it is mounted")
                .isEqualTo("btrfs /srv/pool/tank");

            // 5. Taken apart through it: nothing of the pool is left, its unit neither.
            assertThat(said(pools.takeApart(server, "tank", "tank", service))).as("step 5: taken apart")
                .startsWith("tank on " + vm + " is taken apart");
            requireClean(server, "step 5");
            assertThat(shell.run("test -e /etc/systemd/system/srv-pool-tank.mount", 30).ok()).as("step 5: no unit")
                .isFalse();
        });
        SECONDS.add("through the service's sandbox " + seconds(started));
    }

    /**
     * @return the rounds of the user's move, each a row of its own call: only those {@code hohenheim.drill.rounds}
     *         names (comma separated) when it is set
     */
    static Stream<Arguments> rounds() {
        String only = System.getProperty("hohenheim.drill.rounds", "");
        return ROUNDS.stream().filter(round -> only.isBlank() || List.of(only.split(","))
            .contains(String.valueOf(round.number()))).map(round -> Arguments.of(round.number(), round));
    }

    /**
     * One round of the user's move at the drill's scale, made directly so it re-runs alone: 1. the pool over the
     *    round's first drives, the files of the earlier rounds in it, the parts the watcher builds ahead of them. 2.
     *    This round's files copied in (his next old drive's). 3. Grown onto the drive the round adds (none in round 1).
     *    4. Every file right, the space the planner promised for the round (less what md and LVM keep), every part RAID
     *    6 over its planned drives with its journal, two drives may fail.
     */
    @ParameterizedTest(name = "round {0} of the user's move")
    @MethodSource("rounds")
    @Order(20)
    void aRoundOfTheUsersMoveEndsWithEveryFileRightAndThePromisedSpace(int number, Round round) {
        long started = System.nanoTime();
        withinTheCall("round " + number + " of the user's move", round.seconds());
        Db.run(APP.database(), () -> {
            Row server = server();

            // 1, 2. The pool as the round starts, this round's files in it.
            Map<String, String> files = roundStart(server, round);

            // 3. Grown onto the round's drive.
            if (!round.added().isEmpty()) {
                DiskPoolGrowth growth = new DiskPoolGrowth(new DiskPools(round.sizing()));
                DiskPools.Request added = new DiskPools.Request(MOVE_POOL, serials(round.added()), List.of());
                System.out.println("DRILL FACT round " + number + " plan: " + said(growth.preview(server, added,
                    shell)));
                long grew = System.nanoTime();
                Microcopy grown = growth.add(server, added, shell, DiskPools.Progress.NONE);
                System.out.println("DRILL FACT round " + number + " grown in " + seconds(grew) + ": " + said(grown));
            }

            // 4. Every file right, the promised space, the protection.
            roundEnd(server, round, files, "round " + number);
        });
        SECONDS.add("round " + number + " " + seconds(started));
    }

    /**
     * A pool of one drive on real kernel code, its drives ones the installer did not allow a pool: 1. The helper
     * refuses to allow a pool the system's drive, a mounted drive and a volume group's drive, whatever the controller
     * asks; the making of the volume group's drive is refused in the helper's words, nothing erased. 2. The preview
     * names what the ext4 drive holds and its reading; made with its serial and reading: allowed, erased, XFS with
     * project quotas at its place. 3. A folder with a size limit on its area refuses a write past the limit. 4. A
     * restart: the boot mounts it by its own target. 5. Its drive detached under a process holding the place: closed
     * by the look; attached again: open, the folder's file the same. 6. Taken apart: the drive given back empty.
     */
    @Test
    @Order(21)
    void aPoolOfOneDriveIsMadeOnlyOfADriveNothingHoldsAndClosesWhileItIsAway() {
        long started = System.nanoTime();
        // Hohenheim reaches the machine wherever it opens the server's shell (its areas' folders); every other
        // record keeps its real shell.
        HostShell.Shells before = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        HostShell.SHELLS.install(row -> row != null && vm.equals(row.get(HostModel.NAME)) ? shell : real.of(row));
        try {
            Db.run(APP.database(), () -> {
                Row server = server();
                DiskPools pools = new DiskPools(SMALL);
                String o1 = serial("o1");
                String o2 = serial("o2");
                shell.require("mkfs.ext4 -q -L o2files /dev/" + node("o2") + " && mkdir -p /mnt/o2 && mount /dev/"
                    + node("o2") + " /mnt/o2 && echo kept > /mnt/o2/old.txt && pvcreate -q /dev/" + node("o1")
                    + " && vgcreate -q d1old /dev/" + node("o1"), 120);

                // 1. The helper itself refuses, whatever the controller asks.
                for (Map.Entry<String, String> asked : Map.of(rootSerial, "is mounted", o2, "is mounted", o1,
                        "is in the volume group d1old").entrySet()) {
                    HostShell.Result refused = shell.run(PrivilegedHelper.pool(shell, PrivilegedHelper.Verb.POOL_ADMIT,
                        asked.getKey()), 60);
                    System.out.println("DRILL FACT pool-admit " + asked.getKey() + ": " + refused.exitCode() + " "
                        + refused.text());
                    assertThat(refused.ok() + " " + refused.text()).as("step 1: pool-admit " + asked.getKey())
                        .startsWith("false ").contains(asked.getValue());
                }
                String vgPlan = said(pools.preview(server, new DiskPools.Request("one", List.of(o1), List.of(o1),
                    SingleDrivePoolType.ID.getPath()), shell));
                System.out.println("DRILL FACT preview of the volume group's drive: " + vgPlan);
                Matcher vgToken = Pattern.compile("give reading ([0-9a-f]{12})").matcher(vgPlan);
                assertThat(vgToken.find()).as("step 1: the controller alone would take it: " + vgPlan).isTrue();
                assertThatThrownBy(() -> pools.make(server, new DiskPools.Request("one", List.of(o1), List.of(o1),
                    SingleDrivePoolType.ID.getPath(), vgToken.group(1)), shell, DiskPools.Progress.NONE))
                    .as("step 1: the helper refuses the volume group's drive")
                    .isInstanceOfSatisfying(Violations.class, refused -> assertThat(said(refused))
                        .contains("The server refused to allow the drive " + o1 + " a pool, and nothing was erased")
                        .contains("is in the volume group d1old"));
                assertThat(shell.require("pvs --noheadings -o vg_name /dev/" + node("o1"), 30).trim())
                    .as("step 1: nothing erased").isEqualTo("d1old");
                assertThat(said(pools.preview(server, new DiskPools.Request("one", List.of(o2), List.of(o2),
                    SingleDrivePoolType.ID.getPath()), shell))).as("step 1: the mounted drive, in its words")
                    .contains("mounted at /mnt/o2");

                // 2. The ext4 drive, unmounted: named in its preview, made with its serial and reading.
                shell.require("umount /mnt/o2", 30);
                String plan = said(pools.preview(server, new DiskPools.Request("one", List.of(o2), List.of(o2),
                    SingleDrivePoolType.ID.getPath()), shell));
                System.out.println("DRILL FACT preview of the ext4 drive: " + plan);
                assertThat(plan).as("step 2: what it holds, named").contains("o2files").contains("ext4");
                Matcher token = Pattern.compile("give reading ([0-9a-f]{12})").matcher(plan);
                assertThat(token.find()).as("step 2: its reading").isTrue();
                String made = said(pools.make(server, new DiskPools.Request("one", List.of(o2), List.of(o2),
                    SingleDrivePoolType.ID.getPath(), token.group(1)), shell, DiskPools.Progress.NONE).words());
                System.out.println("DRILL FACT made: " + made);
                assertThat(made).as("step 2: made").startsWith("one is made on " + vm);
                String mounted = shell.require("findmnt -n -o FSTYPE,OPTIONS /srv/pool/one; grep -cx " + o2
                    + " /etc/hohenheim/pool-admitted; lsblk -nr -o PARTLABEL /dev/" + node("o2"), 30);
                System.out.println("DRILL FACT the place: " + mounted);
                assertThat(mounted).as("step 2: XFS with project quotas, the drive admitted, its partition named")
                    .startsWith("xfs ").contains("prjquota").contains("\n1\n").contains("hoh-one-one");

                // 3. A folder with a size limit of 16 MiB on its area refuses a write of 32 MiB.
                StorageAreas.Area area = StorageAreas.named(server, "one");
                // An app's folder lies at <root>/<owner>/<name>: the area's operations take its root from that shape.
                String folder = area.root() + "/d1/limit";
                StorageAreas.operations(server, area).create(folder);
                StorageAreas.operations(server, area).setQuota(folder, 16 * MIB);
                HostShell.Result past = shell.run("dd if=/dev/zero of=" + folder + "/fill bs=1M count=32 conv=fsync"
                    + " status=none", 120);
                String used = shell.require("du -sm " + folder + " | cut -f1", 30).trim();
                System.out.println("DRILL FACT write past the limit: " + past.exitCode() + " " + past.text() + "; used "
                    + used + " MiB");
                assertThat(past.ok() + " " + past.text()).as("step 3: refused past the limit")
                    .startsWith("false ").contains("No space left on device");
                assertThat(Integer.parseInt(used)).as("step 3: at most the limit").isLessThanOrEqualTo(16);
                shell.require("rm -f " + folder + "/fill && echo kept > " + folder + "/kept.txt", 30);

                // 4. A restart: the boot mounts it through its own target.
                restart(false);
                String booted = shell.require("systemctl is-enabled hohenheim-pool-one.target; findmnt -n -o FSTYPE"
                    + " /srv/pool/one; cat " + folder + "/kept.txt", 30);
                System.out.println("DRILL FACT after the restart: " + booted);
                assertThat(booted).as("step 4: mounted by the boot").isEqualTo("enabled\nxfs\nkept");
                Row pool = Objects.requireNonNull(pool(server, "one"));
                pool = pools.observeOne(server, pool, shell);
                assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH)).as("step 4: open")
                    .isEqualTo("ready healthy");

                // 5. Its drive detached under a running service writing on the place (an app's stand-in), then
                //    attached again once the service is stopped, as Hohenheim stops the apps on a closed place.
                shell.require("systemd-run --quiet --unit d1-writer --working-directory=" + folder
                    + " sh -c 'while :; do date > now.txt; sleep 1; done'; sleep 2", 30);
                try {
                    onDaystrom("incus", "storage", "volume", "detach", "default", vm + "-o2", vm);
                    shell.require("udevadm settle", 60);
                    pool = pools.observeOne(server, pool, shell);
                    String away = shell.run("mountpoint /srv/pool/one; lsattr -d /srv/pool/one", 30).text();
                    System.out.println("DRILL FACT the drive detached: " + pool.get(DiskPoolModel.STATE) + " "
                        + pool.get(DiskPoolModel.HEALTH) + "; " + away);
                    assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH))
                        .as("step 5: closed while its drive is away").isEqualTo("not_mounted faulted");
                    assertThat(away).as("step 5: the place empty").contains("is not a mountpoint");
                } finally {
                    shell.run("systemctl stop d1-writer", 60);
                    onDaystrom("incus", "storage", "volume", "attach", "default", vm + "-o2", vm, "o2");
                    shell.run("udevadm settle", 60);
                    readSerials();
                }
                pool = pools.observeOne(server, pool, shell);
                String back = shell.require("findmnt -n -o FSTYPE /srv/pool/one; cat " + folder + "/kept.txt", 30);
                System.out.println("DRILL FACT the drive back: " + pool.get(DiskPoolModel.STATE) + " "
                    + pool.get(DiskPoolModel.HEALTH) + "; " + back);
                assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH) + " " + back)
                    .as("step 5: open again, the file the same").isEqualTo("ready healthy xfs\nkept");

                // 6. Taken apart: the drive given back empty.
                StorageAreas.operations(server, area).setQuota(folder, null);
                shell.require("rm -rf " + folder, 30);
                System.out.println("DRILL FACT taken apart: " + said(pools.takeApart(server, "one", "one", shell)));
                String empty = shell.require("lsblk -nr -o NAME /dev/" + node("o2") + " | wc -l; wipefs -n /dev/"
                    + node("o2") + " | wc -l; test -e /srv/pool/one && echo there || echo gone; ls"
                    + " /etc/systemd/system | grep -c hohenheim-pool-one || true", 30);
                System.out.println("DRILL FACT the drive after: " + empty);
                assertThat(empty).as("step 6: one device, no signature, no place, no unit").isEqualTo("1\n0\ngone\n0");
            });
        } finally {
            HostShell.SHELLS.restoreInstalled(before);
        }
        SECONDS.add("one drive " + seconds(started));
    }

    // -- the user's move --------------------------------------------------------------------------------------------

    /**
     * One round of the user's move at the drill's scale.
     *
     * @param number   its number, from 1
     * @param start    the drives the pool has as it starts
     * @param added    the drive it adds, none in the first round (the pool is made)
     * @param filesMib what is copied in during the round (his next old drive's files)
     * @param promised what the planner promises once the round is done, in MiB
     * @param sizing   the part size the round runs at, declared when its pool is made
     * @param seconds  the most the round takes in its call
     */
    record Round(int number, @NonNull List<String> start, @NonNull List<String> added, int filesMib, long promised,
                 DiskPools.@NonNull Sizing sizing, long seconds) {
    }

    /**
     * His rounds (design 2.6, his order): three new 20 TB drives and his emptied 8 TB drive, then 8, 8, 20, 20, 20,
     * 20 TB one at a time; usable his 16, 24, 32, 64, 84, 104 and 124 TB at 64 MiB each. Parts of 128 MiB while the
     * pool has only its lower slice (a move needs a part's room: a quarter of the slice, not half), 256 MiB once the
     * upper slice is built (ten parts of 128 MiB do not fit a call).
     */
    static final List<Round> ROUNDS = List.of(
        new Round(1, List.of("b1", "b2", "b3", "s1"), List.of(), 400, 1024, new DiskPools.Sizing(128, 64, 256), 200),
        new Round(2, List.of("b1", "b2", "b3", "s1"), List.of("s2"), 100, 1536, new DiskPools.Sizing(128, 64, 256),
            300),
        new Round(3, List.of("b1", "b2", "b3", "s1", "s2"), List.of("s3"), 50, 2048,
            new DiskPools.Sizing(128, 64, 256), 330),
        new Round(4, List.of("b1", "b2", "b3", "s1", "s2", "s3"), List.of("b4"), 50, 4096,
            new DiskPools.Sizing(256, 64, 256), 320),
        new Round(5, List.of("b1", "b2", "b3", "b4", "s1", "s2", "s3"), List.of("b5"), 50, 5376,
            new DiskPools.Sizing(256, 64, 256), 320),
        new Round(6, List.of("b1", "b2", "b3", "b4", "b5", "s1", "s2", "s3"), List.of("b6"), 50, 6656,
            new DiskPools.Sizing(256, 64, 256), 320),
        new Round(7, List.of("b1", "b2", "b3", "b4", "b5", "b6", "s1", "s2", "s3"), List.of("b7"), 50, 7936,
            new DiskPools.Sizing(256, 64, 256), 320));

    /**
     * Makes the pool as a round starts: made over its first drives, the files of every earlier round written into it
     * and the watcher looking after each, then this round's files the same.
     *
     * @return every file's digest by name
     */
    private static @NonNull Map<String, String> roundStart(@NonNull Row server, @NonNull Round round) {
        Row left = pool(server, MOVE_POOL);
        if (left != null) {
            new DiskPools(round.sizing()).takeApart(server, left, Models.get(DiskPoolJournalModel.class)
                .findByPoolId(left.get(DiskPoolModel.ID)), shell, DiskPoolWorks.MAKE);
        }
        DiskPools pools = new DiskPools(round.sizing());
        long made = System.nanoTime();
        pools.make(server, new DiskPools.Request(MOVE_POOL, serials(round.start()), List.of()), shell,
            DiskPools.Progress.NONE);
        System.out.println("DRILL FACT round " + round.number() + " made in " + seconds(made));
        Map<String, String> files = new TreeMap<>();
        int planned = DiskPools.partsOf(pool(server, MOVE_POOL)).size();
        int built = 0;
        for (Round earlier : ROUNDS) {
            if (earlier.number() <= round.number()) {
                long written = System.nanoTime();
                // Four files of 50 MiB at a time, the watcher looking after each four while parts are unbuilt: at
                // this scale two parts ahead are seconds of copying, as on his drives they are hours.
                for (int first = 0; first < earlier.filesMib() / 50; first += 4) {
                    StringBuilder write = new StringBuilder("cd /srv/pool/move");
                    for (int file = first; file < Math.min(first + 4, earlier.filesMib() / 50); file++) {
                        String name = "r" + earlier.number() + "-" + file;
                        write.append(" && head -c 52428800 /dev/urandom > ").append(name);
                    }
                    shell.require(write + " && sync", 300);
                    if (built < planned) {
                        built = lookAhead(server, pools);
                    }
                }
                for (String line : shell.require("cd /srv/pool/move && sha256sum r" + earlier.number() + "-*", 300)
                        .split("\n")) {
                    String[] sum = line.trim().split("\\s+");
                    files.put(sum[1], sum[0]);
                }
                System.out.println("DRILL FACT round " + round.number() + ": the files of round " + earlier.number()
                    + " written in " + seconds(written) + ", parts built " + built + " of " + planned);
            }
        }
        return files;
    }

    /**
     * Looks at the pool until a look builds no part more: the watcher keeping two parts ahead of the data.
     *
     * @return how many parts are built
     */
    private static int lookAhead(@NonNull Row server, @NonNull DiskPools pools) {
        int built = -1;
        for (int look = 0; look < 12; look++) {
            pools.observe(server, shell);
            int now = (int) DiskPools.partsOf(pool(server, MOVE_POOL)).stream()
                .filter(part -> Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT))).count();
            if (now == built) {
                return now;
            }
            built = now;
        }
        return built;
    }

    /**
     * Asserts how a round ends: every file right read from the drives, the space the planner promised for the
     * round's drives (the volume group less what md and LVM keep, all of it the filesystem's), and every part RAID 6
     * over its planned drives with its journal and no member short; two drives may fail.
     */
    private static void roundEnd(@NonNull Row server, @NonNull Round round, @NonNull Map<String, String> files,
                                 @NonNull String row) {
        DiskPools pools = new DiskPools(round.sizing());
        lookAhead(server, pools);
        String seen = "\n" + report(server, MOVE_POOL);

        // Every file right, from the drives.
        Map<String, String> read = new TreeMap<>();
        for (String line : shell.require("sync; echo 3 > /proc/sys/vm/drop_caches; cd /srv/pool/move && sha256sum *",
                300).split("\n")) {
            String[] sum = line.trim().split("\\s+");
            if (sum.length == 2) {
                read.put(sum[1], sum[0]);
            }
        }
        assertThat(read).as(row + ": every file right" + seen).isEqualTo(files);

        // The plan of the round's drives: the space it promises, each part's drives.
        PoolMachine machine = DiskPools.read(shell, MOVE_POOL, arrays(server, MOVE_POOL)).machine();
        List<String> drives = new ArrayList<>(round.start());
        drives.addAll(round.added());
        List<DiskPoolPlanner.Drive> sized = new ArrayList<>();
        for (String drive : drives) {
            sized.add(new DiskPoolPlanner.Drive(serial(drive), machine.disks().get(serial(drive)).sizeBytes()));
        }
        DiskPoolPlanner.Plan plan = DiskPoolPlanner.plan(sized, round.sizing().partMib(), round.sizing().unitMib());
        assertThat(plan.usableMib()).as(row + ": the planner's promise").isEqualTo(round.promised());

        // The protection: every planned part built, RAID 6 over its planned drives, its journal, no member short.
        assertThat(machine.arrays().keySet()).as(row + ": every planned part built" + seen)
            .containsExactlyElementsOf(plan.parts().stream().map(DiskPoolPlanner.Part::number).toList());
        for (DiskPoolPlanner.Part part : plan.parts()) {
            PoolMachine.Array array = machine.arrays().get(part.number());
            assertThat(array.level()).as(row + ": part " + part.number() + " is RAID 6" + seen).isEqualTo("raid6");
            assertThat(new TreeSet<>(array.members())).as(row + ": part " + part.number() + "'s drives" + seen)
                .isEqualTo(new TreeSet<>(part.members()));
            assertThat(array.journal()).as(row + ": part " + part.number() + " has its journal" + seen).isTrue();
            assertThat(array.degraded()).as(row + ": part " + part.number() + " whole" + seen).isZero();
        }
        assertThat(health(server, MOVE_POOL)).as(row + ": two drives may fail" + seen)
            .isEqualTo("healthy Healthy: two drives may fail.");

        // The promised space: all of the volume group the volume's and the filesystem's; md and LVM keep the rest.
        String[] sizes = shell.require("lvs --noheadings --units b --nosuffix -o lv_size hoh_move/data;"
            + " btrfs device usage -b /srv/pool/move | awk '/Device size:/ {print $3}';"
            + " df -B1 --output=size,used /srv/pool/move | tail -n 1", 60).trim().split("\\s+");
        long promised = round.promised() * MIB;
        long group = Objects.requireNonNull(machine.groupSize());
        System.out.println("DRILL FACT " + row + ": promised " + promised + " bytes, volume group " + group
            + ", volume " + sizes[0] + ", Btrfs device " + sizes[1] + ", df size " + sizes[2] + " used " + sizes[3]
            + "; md and LVM keep " + (promised - group) + " bytes; the files " + files.size() * 50 + " MiB; "
            + daystromFree());
        assertThat(machine.groupFree()).as(row + ": nothing left free in the group" + seen).isZero();
        assertThat(sizes[1]).as(row + ": the filesystem fills the volume" + seen).isEqualTo(sizes[0]);
        assertThat(Long.parseLong(sizes[0])).as(row + ": the volume is the group").isEqualTo(group);
        assertThat(promised - group).as(row + ": md and LVM keep at most a twentieth of the promise" + seen)
            .isBetween(0L, promised / 20);
    }

    /** @return what the test server has free for its volumes, for the drill's facts */
    private static @NonNull String daystromFree() {
        try {
            String[] df = daystrom.hostCommand("df", "--output=avail", "-B1", "/var/lib/incus").split("\n");
            return "the test server has " + df[df.length - 1].trim() + " bytes free";
        } catch (IOException unread) {
            return "the test server's free space not read: " + unread.getMessage();
        }
    }

    // -- the pool's states ----------------------------------------------------------------------------------------

    /**
     * Makes the pool's start state when it is not there: a healthy pool of d1 to d5 (whatever drives replaced which)
     * holding the film; every pulled drive back first.
     */
    private static void requireHealthyPool(@NonNull Row server) {
        rescan();
        Row pool = pool(server);
        if (pool != null) {
            new DiskPools(SMALL).observe(server, shell);
            settleArrays();
            new DiskPools(SMALL).observe(server, shell);
            if ("healthy".equals(healthToken(server)) && film != null) {
                return;
            }
        }
        clean(server);
        new DiskPools(SMALL).make(server, new DiskPools.Request("tank", serials(POOL), List.of(serial("d5"))), shell,
            DiskPools.Progress.NONE);
        film = shell.require("head -c 52428800 /dev/urandom > /srv/pool/tank/film && sync"
            + " && sha256sum /srv/pool/tank/film | cut -c1-64", 300);
        new DiskPools(SMALL).observe(server, shell);
    }

    /**
     * Takes apart a pool an earlier row left, then proves the row starts from a clean machine: no array of the pool's
     * name (its own or not), volume group, journal, mount or partition on any data disk, and no pool in the models.
     */
    private static void clean(@NonNull Row server) {
        if (!shell.run("true", 60).ok()) {
            restart(true);
        }
        rescan();
        Row left = pool(server);
        if (left != null) {
            new DiskPools(SMALL).takeApart(server, left, Models.get(DiskPoolJournalModel.class)
                .findByPoolId(left.get(DiskPoolModel.ID)), shell, DiskPoolWorks.MAKE);
        }
        requireClean(server, "clean");
    }

    /** Asserts the machine and the models hold nothing of a pool called tank. */
    private static void requireClean(@NonNull Row server, @NonNull String row) {
        String seen = report(server);
        PoolMachine machine = DiskPools.read(shell, "tank", List.of()).machine();
        assertThat(machine).as(row + ": read\n" + seen).isNotNull();
        List<String> found = new ArrayList<>(machine.foreign());
        machine.arrays().forEach((part, array) -> found.add("array " + array));
        if (machine.groupSize() != null) {
            found.add("volume group hoh_tank");
        }
        machine.journals().forEach((journal, size) -> found.add("journal " + journal));
        if (machine.mount() != null) {
            found.add("mounted at " + machine.mount());
        }
        for (String disk : List.of("d1", "d2", "d3", "d4", "d5", "d6", "d7")) {
            PoolMachine.Disk held = machine.disks().get(serial(disk));
            if (held == null || !held.partitions().isEmpty()) {
                found.add(disk + " " + (held == null ? "missing" : "partitions " + held.partitions()));
            }
        }
        assertThat(found).as(row + ": the machine holds nothing of a pool\n" + seen).isEmpty();
        assertThat(Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID)))
            .as(row + ": the models hold no pool").isEmpty();
    }

    /** Makes tank and cuts the power right before {@code boundary}, its journal naming that step. */
    private static void cutBefore(@NonNull Row server, @NonNull String boundary) {
        int at = DiskPoolWorks.making(2).indexOf(DiskPoolSteps.Step.ofToken(boundary));
        int[] asked = {0};
        DiskPools.Progress cut = new DiskPools.Progress() {
            @Override
            public void stepDone(@NonNull String stage, @NonNull Microcopy words) {
            }

            @Override
            public boolean stopRequested() {
                if (asked[0]++ == at) {
                    try {
                        daystrom.hostCommand(120, "incus", "stop", "--force", vm);
                    } catch (IOException failed) {
                        throw new IllegalStateException(failed);
                    }
                }
                return false;
            }
        };
        assertThatThrownBy(() -> new DiskPools(SMALL).make(server, new DiskPools.Request("tank", serials(POOL),
            List.of(serial("d5"))), shell, cut)).as(boundary + ": the power is cut").isInstanceOf(Violations.class)
            .satisfies(refused -> assertThat(said((Violations) refused)).contains(" stopped answering"));
        Row journal = Models.get(DiskPoolJournalModel.class).findByPoolId(pool(server).get(DiskPoolModel.ID));
        assertThat(journal.get(DiskPoolJournalModel.STEP)).as(boundary + ": the journal names it").isEqualTo(boundary);
    }

    /**
     * Asserts that the machine holds the made pool over {@code drives} exactly as the models say, its first
     * {@code built} parts built (the watcher builds parts ahead of the data once a look sees the data reach them).
     */
    private static void requireMade(@NonNull Row server, @NonNull String row, @NonNull List<String> drives,
                                    int built) {
        String seen = "\n" + report(server);
        PoolMachine machine = DiskPools.read(shell, "tank", arrays(server)).machine();
        assertThat(machine).as(row + ": read" + seen).isNotNull();
        assertThat(machine.foreign()).as(row + ": no array of the pool's name but its own" + seen).isEmpty();
        List<Integer> numbers = new ArrayList<>();
        List<String> journals = new ArrayList<>();
        List<String> rows = new ArrayList<>();
        for (int part = 1; part <= 4; part++) {
            if (part <= built) {
                numbers.add(part);
                journals.add("hoh-tank-j" + part);
            }
            rows.add(part + "=" + (part <= built ? "true/hoh-tank-j" + part : "false/null"));
        }
        assertThat(machine.arrays().keySet()).as(row + ": the parts built" + seen).containsExactlyElementsOf(numbers);
        for (int part : numbers) {
            PoolMachine.Array array = machine.arrays().get(part);
            assertThat(array.level()).as(row + ": part " + part + " is RAID 6" + seen).isEqualTo("raid6");
            assertThat(new TreeSet<>(array.members())).as(row + ": part " + part + " over the five" + seen)
                .isEqualTo(new TreeSet<>(drives));
            assertThat(array.journal()).as(row + ": part " + part + " has its journal" + seen).isTrue();
            assertThat(array.degraded()).as(row + ": part " + part + " misses no member" + seen).isZero();
        }
        assertThat(machine.journals().keySet()).as(row + ": the journals" + seen).containsExactlyElementsOf(journals);
        assertThat(machine.segments()).as(row + ": the volume over every built part" + seen).hasSize(built);
        assertThat(machine.filesystem() + " " + machine.label() + " " + machine.mount())
            .as(row + ": the filesystem" + seen).isEqualTo("btrfs tank /srv/pool/tank");
        Row pool = pool(server);
        assertThat(pool.get(DiskPoolModel.STATE)).as(row + ": the model says ready" + seen).isEqualTo("ready");
        assertThat(pool.get(DiskPoolModel.BUILT_BYTES)).as(row + ": the model's size is the machine's" + seen)
            .isEqualTo(machine.groupSize());
        assertThat(Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)))
            .as(row + ": no journal row open").isNull();
        List<String> parts = new ArrayList<>();
        for (Row part : Models.get(DiskPoolPartModel.class).findByPoolId(pool.get(DiskPoolModel.ID))) {
            parts.add(part.get(DiskPoolPartModel.NUMBER) + "=" + part.get(DiskPoolPartModel.BUILT) + "/"
                + part.get(DiskPoolPartModel.JOURNAL_VOLUME));
        }
        assertThat(parts).as(row + ": the parts' models" + seen).containsExactlyElementsOf(rows);
        assertThat(StorageAreas.of(server)).as(row + ": a storage area of the btrfs kind")
            .anySatisfy(area -> assertThat(area.root() + " " + area.kind().token()).startsWith("/srv/pool/tank ")
                .contains("btrfs"));
    }

    /** Makes a healthy pool over all five drives: a reserve row's start, which a pool narrowed onto four cannot be. */
    private static void requireFiveDrives(@NonNull Row server) {
        rescan();
        if (pool(server) != null && members(server).size() < POOL.size()) {
            clean(server);
        }
        requireHealthyPool(server);
    }

    /** Asserts the boot mounted the pool by itself: its mount unit active, the filesystem at its place. */
    private static void requireBootMounted(@NonNull String row) {
        requireBootMounted(row, "tank");
    }

    /** {@link #requireBootMounted(String)} of the pool called {@code name}. */
    private static void requireBootMounted(@NonNull String row, @NonNull String name) {
        HostShell.Result mounted = shell.run("findmnt -n -o SOURCE,FSTYPE /srv/pool/" + name + " && systemctl"
            + " is-active srv-pool-" + name + ".mount && journalctl -b --no-pager -u srv-pool-" + name + ".mount"
            + " | tail -n 3", 60);
        assertThat(mounted.ok()).as(row + ": the boot mounted the pool before any settle\n" + mounted.text()
            + "\n" + shell.run("cat /proc/mdstat; ls -l /etc/systemd/system/srv-pool-" + name + ".mount"
            + " /etc/systemd/system/multi-user.target.wants/ 2>&1 | tail -n 8", 60).text()).isTrue();
    }

    /** Switches a reserve an earlier row left off: a row about mending must not start a rebuild onto it. */
    private static void requireNoReserve(@NonNull Row server) {
        if (Boolean.TRUE.equals(pool(server).get(DiskPoolModel.RESERVE))) {
            new DiskPools(SMALL).reserve(server, "tank", false, false, shell);
        }
    }

    /** @return where byte 20 MiB of the film lies, followed down by the watcher's own arms and arithmetic */
    private static DiskPoolMending.@NonNull Place placeOfFilm(@NonNull Row server) {
        String inode = shell.require("sync; stat -c %i /srv/pool/tank/film", 30).trim();
        String file = DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_MEND, "tank", "file", "5", inode,
            String.valueOf(FILM_BYTE));
        Map<String, String> said = new LinkedHashMap<>();
        for (String line : file.split("\n")) {
            int equals = line.indexOf('=');
            if (equals > 0) {
                said.putIfAbsent(line.substring(0, equals).trim(), line.substring(equals + 1).trim());
            }
        }
        Long logical = DiskPoolMending.logicalOf(said, FILM_BYTE);
        assertThat(logical).as("the film's extent at " + FILM_BYTE + ": " + file).isNotNull();
        String where = DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_MEND, "tank", "where", String.valueOf(logical));
        System.out.println("DRILL FACT the way down from logical " + logical + ":\n" + where);
        return DiskPoolMending.placeOf(where, logical, DiskPools.partsOf(pool(server)));
    }

    /** @return the kernel name of the in-sync member at {@code slot} of the place's part, as pool-mend read says */
    private static @NonNull String nodeOf(@NonNull Row server, DiskPoolMending.@NonNull Place place, int slot) {
        Row part = DiskPools.partsOf(pool(server)).stream()
            .filter(row -> (int) row.get(DiskPoolPartModel.NUMBER) == place.part()).findFirst().orElseThrow();
        String read = DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_MEND, "tank", "read",
            String.valueOf(place.part()), part.get(DiskPoolPartModel.ARRAY_UUID), String.valueOf(place.offset()));
        for (String line : read.split("\n")) {
            if (line.startsWith("SLOT_" + slot + "=")) {
                return line.substring(line.indexOf('=') + 1).trim();
            }
        }
        throw new AssertionError("slot " + slot + " of part " + place.part() + " has no member in sync: " + read);
    }

    /** @return the byte on member {@code node} where the place's page lies: md's data offset added */
    private static long memberByte(@NonNull String node, DiskPoolMending.@NonNull Place place) {
        return Long.parseLong(shell.require("md=$(ls /sys/class/block/" + node + "/holders | head -n 1);"
            + " cat /sys/block/$md/md/dev-" + node + "/offset", 30).trim()) * 512 + place.offset();
    }

    /** @return the digest of the 4 KiB at byte {@code at} of member {@code node}, read past every cache */
    private static @NonNull String memberPage(@NonNull String node, long at) {
        return shell.require("dd if=/dev/" + node + " bs=4096 count=1 skip=" + at / 4096 + " iflag=direct status=none"
            + " | sha256sum | cut -c1-64", 30).trim();
    }

    /** @return the digest of the film's 4 KiB at {@link #FILM_BYTE}, as written */
    private static @NonNull String filmPage() {
        return shell.require("dd if=/srv/pool/tank/film bs=4096 count=1 skip=" + FILM_BYTE / 4096 + " status=none"
            + " | sha256sum | cut -c1-64", 30).trim();
    }

    /** Overwrites the 4 KiB at byte {@code at} of member {@code node} with random bytes, as E9 did, caches dropped. */
    private static void damage(@NonNull String node, long at) {
        shell.require("dd if=/dev/urandom of=/dev/" + node + " bs=4096 count=1 seek=" + at / 4096 + " oflag=direct"
            + " conv=notrunc status=none && echo 3 > /proc/sys/vm/drop_caches", 30);
    }

    private static @Nullable Row journalOf(@NonNull Row server) {
        return Models.get(DiskPoolJournalModel.class).findByPoolId(pool(server).get(DiskPoolModel.ID));
    }

    /** Takes the made pool apart and asserts nothing of it is left. */
    private static void takeApart(@NonNull Row server, @NonNull String row) {
        new DiskPools(SMALL).takeApart(server, pool(server), null, shell, DiskPoolWorks.TAKE_APART);
        requireClean(server, row);
    }

    /** Asserts the film reads back as written, from the drives: the page cache dropped first. */
    private static void requireFilm(@NonNull String row) {
        assertThat(shell.require("sync; echo 3 > /proc/sys/vm/drop_caches; sha256sum /srv/pool/tank/film | cut -c1-64",
            120)).as(row + ": the film").isEqualTo(film);
    }

    /** @return the sectors written to the disk since the machine started, as the kernel counts them */
    private static long sectorsWritten(@NonNull String disk) {
        return Long.parseLong(shell.require("awk '{print $7}' /sys/block/" + node(disk) + "/stat", 30).trim());
    }

    /** Waits until no array of the machine syncs, rebuilds or copies any more. */
    private static void settleArrays() {
        shell.run("for m in /sys/block/md*/md; do d=${m%/md}; mdadm --wait /dev/${d##*/}; done; true", 300);
    }

    /** The drive is pulled as the kernel loses one: its device deleted. */
    private static void pull(@NonNull String disk) {
        shell.require("echo 1 > /sys/block/" + node(disk) + "/device/delete && udevadm settle", 60);
    }

    /** Every pulled drive comes back: each SCSI host scanned again, the kernel names re-read. */
    private static void rescan() {
        shell.run("for h in /sys/class/scsi_host/host*/scan; do echo '- - -' > \"$h\"; done; udevadm settle", 60);
        readSerials();
    }

    /** @return whether the drive is in the machine now */
    private static boolean present(@NonNull String disk) {
        return shell.run("lsblk -dn -o SERIAL | grep -qx " + HostShell.quote(serial(disk)), 30).ok();
    }

    /** Reads which kernel name each disk has now: a drive that came back may have another. */
    private static void readSerials() {
        String listed = shell.require("lsblk -dn -o NAME,SERIAL,TYPE", 60);
        for (String line : listed.split("\n")) {
            String[] columns = line.trim().split("\\s+");
            if (columns.length < 3 || !"disk".equals(columns[2])) {
                continue;
            }
            for (String disk : DISKS.keySet()) {
                if (columns[1].endsWith("_" + disk)) {
                    SERIALS.put(disk, columns[1] + " " + columns[0]);
                }
            }
            if (columns[1].endsWith("_root")) {
                rootSerial = columns[1];
            }
        }
        assertThat(SERIALS).as("every disk has a serial ending in its device name: " + listed)
            .containsOnlyKeys(DISKS.keySet());
    }

    /** @return the pool's health token and words, as recorded now */
    private static @NonNull String health(@NonNull Row server) {
        return health(server, "tank");
    }

    /** {@link #health(Row)} of the pool called {@code name}. */
    private static @NonNull String health(@NonNull Row server, @NonNull String name) {
        Row pool = pool(server, name);
        Map<String, Row> drives = new LinkedHashMap<>();
        for (Row drive : Models.get(HostDriveModel.class).findByServerId(server.get(HostModel.ID))) {
            drives.put(drive.get(HostDriveModel.IDENTITY), drive);
        }
        String token = pool.get(DiskPoolModel.HEALTH);
        List<Row> parts = DiskPools.partsOf(pool);
        return token + " " + said(DiskPools.healthWords(be.elevenways.hohenheim.server.host.StorageHealth
            .ofToken(token), parts, drives, DiskPools.moreWords(pool,
            Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)), parts)));
    }

    private static @Nullable String healthToken(@NonNull Row server) {
        Row pool = pool(server);
        return pool == null ? null : pool.get(DiskPoolModel.HEALTH);
    }

    /** @return every drive any part of the pool holds, as recorded */
    private static @NonNull Set<String> members(@NonNull Row server) {
        Set<String> members = new TreeSet<>();
        for (Row part : DiskPools.partsOf(pool(server))) {
            members.addAll(DiskPools.membersOf(part));
        }
        return members;
    }

    private static @Nullable String latch(@NonNull Row server) {
        Row latch = Models.get(be.elevenways.hohenheim.model.HostAlertLatchModel.class).find().noCache()
            .where(be.elevenways.hohenheim.model.HostAlertLatchModel.SERVER_ID.eq(server.get(HostModel.ID)))
            .where(be.elevenways.hohenheim.model.HostAlertLatchModel.SUBJECT.eq(DiskPools.LATCH + "tank")).first();
        return latch == null ? null : latch.get(be.elevenways.hohenheim.model.HostAlertLatchModel.JUDGED);
    }

    /**
     * Reports a row that would end past {@link #CLASS_SECONDS} as not run, so the teardown always fits the call.
     *
     * @param seconds the most the row takes
     */
    private static void withinTheCall(@NonNull String row, long seconds) {
        long spent = (System.nanoTime() - classStarted) / 1_000_000_000L;
        Assumptions.assumeTrue(spent + seconds <= CLASS_SECONDS, row + " not run: " + spent + " s of the class are"
            + " spent and it takes up to " + seconds + " s, and the teardown deleting " + vm + " must fit the call's"
            + " 600 s; run this row in a call of its own");
    }

    /**
     * @return what the machine holds now, for an assertion's message: pool-read, the kernel's arrays and each part's
     *         detail, the mount and its unit's log, the journal row
     */
    private static @NonNull String report(@NonNull Row server) {
        return report(server, "tank");
    }

    /** {@link #report(Row)} of the pool called {@code name}. */
    private static @NonNull String report(@NonNull Row server, @NonNull String name) {
        Row pool = pool(server, name);
        Row journal = pool == null ? null
            : Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
        return "--- pool-read " + name + ":\n" + DiskPools.read(shell, name, arrays(server, name)).output()
            + "\n--- machine:\n"
            + shell.run("cat /proc/mdstat; ls -l /dev/md/ 2>&1; for m in /sys/block/md*/md; do d=${m%/md};"
                + " mdadm --detail /dev/${d##*/} 2>&1 | grep -vE '^ *(Version|Creation Time|Persistence|Update Time"
                + "|Name|Layout|Chunk Size|Events) :'; done; findmnt /srv/pool/" + name + ";"
                + " systemctl is-active srv-pool-" + name + ".mount; journalctl -b --no-pager -n 15 -u srv-pool-"
                + name + ".mount 2>&1 | tail -n 15", 60).text()
            + "\n--- journal row: " + (journal == null ? "none" : journal.get(DiskPoolJournalModel.OPERATION) + " "
                + journal.get(DiskPoolJournalModel.PHASE) + " " + journal.get(DiskPoolJournalModel.STEP) + " - "
                + journal.get(DiskPoolJournalModel.ABOUT));
    }

    /** @return the pool's arrays as the helper names them, none when there is no pool */
    private static @NonNull List<String> arrays(@NonNull Row server) {
        return arrays(server, "tank");
    }

    /** {@link #arrays(Row)} of the pool called {@code name}. */
    private static @NonNull List<String> arrays(@NonNull Row server, @NonNull String name) {
        Row pool = pool(server, name);
        return pool == null ? List.of() : DiskPools.arraysOf(DiskPools.partsOf(pool));
    }

    /** @return how many parts of tank the records hold built */
    private static int builtParts(@NonNull Row server) {
        return (int) DiskPools.partsOf(pool(server)).stream()
            .filter(part -> Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT))).count();
    }

    /**
     * Restarts the machine, cleanly or by cutting its power first, waits until its boot has ended (every unit started
     * or failed, udev settled) and records what the boot took and what the pool's units took of it.
     */
    private static void restart(boolean wasCut) {
        try {
            if (!wasCut) {
                daystrom.hostCommand(300, "incus", "restart", vm);
            } else {
                shell.cutAt = null;
                quietly("incus", "stop", "--force", vm);
                daystrom.hostCommand(120, "incus", "start", vm);
            }
            waitForAgent();
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
        String booted = shell.run("systemctl is-system-running --wait >/dev/null; udevadm settle;"
            + " systemd-analyze | head -n 1; systemd-analyze blame | grep -E 'srv-pool|mdadm|lvm' | head -n 4", 300)
            .text();
        SECONDS.add((wasCut ? "boot after the cut: " : "clean restart: ") + booted.replaceAll("\\s+", " "));
        readSerials();
    }

    private static void waitForAgent() throws IOException {
        daystrom.hostCommand(330, "timeout", "300", "incus", "wait", vm, "agent", "--interval", "2");
    }

    private static @NonNull Row server() {
        return Models.get(HostModel.class).findByName(vm);
    }

    private static @Nullable Row pool(@NonNull Row server) {
        return pool(server, "tank");
    }

    private static @Nullable Row pool(@NonNull Row server, @NonNull String name) {
        return Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), name);
    }

    private static @NonNull String serial(@NonNull String disk) {
        return SERIALS.get(disk).split(" ")[0];
    }

    private static @NonNull List<String> serials(@NonNull List<String> disks) {
        return disks.stream().map(DiskPoolLiveTest::serial).toList();
    }

    private static @NonNull String node(@NonNull String disk) {
        return SERIALS.get(disk).split(" ")[1];
    }

    /** Runs a command on the test server; the drill fails naming it when it fails. */
    private static void onDaystrom(@NonNull String... command) {
        try {
            daystrom.hostCommand(120, command);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private static void quietly(@NonNull String... command) {
        try {
            daystrom.hostCommand(300, command);
        } catch (IOException ignored) {
            System.out.println("DRILL cleanup: " + String.join(" ", command) + " - " + ignored.getMessage());
        }
    }

    private static @NonNull String seconds(long started) {
        return (System.nanoTime() - started) / 1_000_000_000L + " s";
    }

    private static String said(@NonNull Microcopy words) {
        return words.resolve(ENGLISH, Zenit.getMessageResolver());
    }

    private static String said(@NonNull Violations refused) {
        List<String> said = new ArrayList<>();
        for (Violation violation : refused.all()) {
            said.add(said(violation.message()));
        }
        return String.join(" ", said);
    }

    /**
     * The machine's root shell, reached through {@code incus exec} on the test server: Hohenheim's HostShell seam. A
     * cut armed with {@link #cutAt} pulls the machine's power when a helper arm's arguments hold that text.
     */
    private static final class VmShell implements HostShell {

        private static final String STATUS = "@@status ";

        private String cutAt;

        /** How many calls holding {@link #cutAt} pass before the cut. */
        private int cutSkip;

        /** Run before every helper arm with its script; never for the commands it runs itself. */
        private Consumer<String> beforeArm;

        private boolean hooking;

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            if (this.beforeArm != null && !this.hooking && script.contains("hohenheim-helper' pool-")) {
                this.hooking = true;
                try {
                    this.beforeArm.accept(script);
                } finally {
                    this.hooking = false;
                }
            }
            try {
                if (this.cutAt != null && script.contains(this.cutAt) && this.cutSkip-- <= 0) {
                    daystrom.hostCommand(120, "incus", "stop", "--force", vm);
                    return new Result(255, "the power was cut before: " + this.cutAt);
                }
                String out = daystrom.hostCommand(timeoutSeconds + 30, "incus", "exec", vm, "-T", "--", "sh", "-c",
                    HostShell.quote("( " + script + "\n) </dev/null 2>&1; echo \"" + STATUS + "$?\""));
                int at = out.lastIndexOf(STATUS);
                if (at < 0) {
                    return new Result(255, out);
                }
                return new Result(Integer.parseInt(out.substring(at + STATUS.length()).trim()),
                    out.substring(0, at).trim());
            } catch (IOException | RuntimeException unreached) {
                return new Result(255, String.valueOf(unreached.getMessage()));
            }
        }

        /** @return what a command printed; the drill fails naming it when it fails */
        @NonNull String require(@NonNull String script, long timeoutSeconds) {
            Result result = this.run(script, timeoutSeconds);
            assertThat(result.exitCode()).as("in " + vm + ": " + script.substring(0, Math.min(200, script.length()))
                + " -> " + result.text()).isZero();
            return result.text();
        }
    }

    /**
     * The machine's shell as Hohenheim's service has it on its own machine: its account, under the installer's
     * sandbox, a transient unit per call; privileged work goes through {@code sudo -n} and the helper.
     */
    private static final class ServiceShell implements HostShell {

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            return shell.run("systemd-run --quiet --wait --pipe --collect -p User=hohenheim -p Group=hohenheim"
                + " -p ProtectSystem=full -p PrivateTmp=true -p NoNewPrivileges=false -- sh -c "
                + HostShell.quote(script), timeoutSeconds);
        }

        @Override
        public boolean elevated() {
            return false;
        }
    }
}
