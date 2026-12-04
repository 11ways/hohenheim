package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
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
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The drill of a disk pool on real kernel code: one throwaway Incus virtual machine on the test server with five small
 * sparse disks of mixed sizes and one standing for the fast mirror, the REAL helper installed into it by
 * install-host.sh, and Hohenheim making the pool through its host shell seam; then a power cut before every step of
 * the making, each finished by its journal, a restart of a made pool, and a cut with a drive gone, taken back.
 *
 * AIDEV-NOTE: nothing pool-related ever runs on the test server itself: every md, LVM, Btrfs and partitioning command
 * runs inside the machine through {@code incus exec}, which is how the drill hands Hohenheim's HostShell seam the
 * machine. The machine and its volumes are named {@code pxn-<random>} and deleted at the end of the class, also when
 * it fails; a Debian image the class pulled is deleted too. Every row prints its measured seconds.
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

    /** The machine's disks, by device name, with their sizes: four of 2 GiB, one of 3 GiB, the fast one of 1 GiB. */
    private static final Map<String, String> DISKS = new LinkedHashMap<>();

    static {
        DISKS.put("d1", "2GiB");
        DISKS.put("d2", "2GiB");
        DISKS.put("d3", "2GiB");
        DISKS.put("d4", "2GiB");
        DISKS.put("d5", "3GiB");
        DISKS.put("fast", "1GiB");
    }

    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");

    private static LiveIncusHost daystrom;
    private static String vm;
    private static VmShell shell;
    private static String images;
    private static final Map<String, String> SERIALS = new LinkedHashMap<>();
    private static String rootSerial;
    private static final List<String> SECONDS = new ArrayList<>();

    /**
     * The latest a row may start, in seconds after the class did: a row takes about 80 s and the teardown that deletes
     * the machine must still fit the test call's 600 s, so a later row is reported as not run instead.
     */
    private static final long LAST_ROW_START_SECONDS = 440;

    private static long classStarted;

    @BeforeAll
    static void setUp() throws Exception {
        classStarted = System.nanoTime();
        daystrom = LiveIncusHost.requirePrimary();
        String[] df = daystrom.hostCommand("df", "--output=avail", "-B1", "/var/lib/incus").split("\n");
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
                + " --no-install-recommends mdadm lvm2 btrfs-progs gdisk sudo >/dev/null", 900);
            // The disks by serial: the virtual machine names each after its device.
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
            // What the operator prepares: the fast volume group on its own drive, and a filesystem on d5 to be erased.
            shell.require("pvcreate -q /dev/" + node("fast") + " && vgcreate -q hoh_fast /dev/" + node("fast")
                + " && mkfs.ext4 -q -L films3 /dev/" + node("d5"), 120);
            // The REAL installer, run as root would at install, allowing the five data disks by serial.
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
            for (String disk : List.of("d1", "d2", "d3", "d4", "d5")) {
                install.append(" --pool-drive ").append(serial(disk));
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
     * machine holds exactly what the models say. 4. A file written and read. 5. A restart: assembled, mounted, the
     * file the same. 6. Taken apart to nothing (the drill's reset, and the next wave's seam).
     */
    @Test
    @Order(1)
    void aPoolIsMadeOnRealKernelCodeAndComesBackAfterARestart() {
        long started = System.nanoTime();
        Db.run(APP.database(), () -> {
            Row server = server();
            clean(server);
            DiskPools pools = new DiskPools(SMALL);
            List<String> data = List.of(serial("d1"), serial("d2"), serial("d3"), serial("d4"), serial("d5"));
            DiskPools.Request tank = new DiskPools.Request("tank", data, List.of(serial("d5")));

            // 1. The preview: three parts' worth usable, protection, and why the upper GiB of d5 waits.
            assertThat(said(pools.preview(server, tank, shell))).as("step 1: the plan")
                .startsWith("tank: 3.2 GB usable, two drives may fail (2.1 GB set aside for that). 1.1 GB on 1 drive"
                    + " waits for 3 more drives of at least 2.1 GB. 4 parts are planned and 2 are built now; their"
                    + " write journals take 128 MB of the fast drives now");

            // 2. Refused in words before anything is touched: d5's filesystem unnamed, the system disk, three drives.
            assertThat(said(pools.preview(server, new DiskPools.Request("tank", data, List.of()), shell)))
                .as("step 2: a drive holding a filesystem").contains("The drive " + serial("d5")
                    + " holds A filesystem called films3; name it under confirm to have it erased.");
            assertThat(said(pools.preview(server, new DiskPools.Request("tank", List.of(serial("d1"), serial("d2"),
                serial("d3"), rootSerial), List.of(rootSerial)), shell))).as("step 2: the system disk")
                .contains("The drive " + rootSerial + " was not allowed for a disk pool")
                .contains("The drive " + rootSerial + " holds " + vm + " itself and is never erased.");
            assertThat(said(pools.preview(server, new DiskPools.Request("tank", data.subList(0, 3), List.of()),
                shell))).as("step 2: three drives").contains("A pool needs at least 4 drives; 3 were chosen.");
            assertThat(shell.require("lsblk -nr -o NAME,FSTYPE,LABEL /dev/" + node("d5"), 30))
                .as("step 2: nothing touched").contains("films3");

            // 3. Made: the machine holds exactly what the models say.
            DiskPools.Made made = pools.make(server, tank, shell, DiskPools.Progress.NONE);
            assertThat(said(made.words())).as("step 3: made").startsWith("tank is made on " + vm + ": ");
            requireMade(server, "step 3");

            // 4. A file written and read back.
            String written = shell.require("head -c 52428800 /dev/urandom > /srv/pool/tank/film && sync"
                + " && sha256sum /srv/pool/tank/film | cut -c1-64", 300);
            assertThat(written).as("step 4: written").hasSize(64);

            // 5. A clean restart: the arrays assembled with their journals, the pool mounted, the file the same.
            restart(false);
            Row pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tank");
            pools.observeOne(server, pool, shell);
            requireMade(server, "step 5");
            assertThat(shell.require("sha256sum /srv/pool/tank/film | cut -c1-64", 120)).as("step 5: the same file")
                .isEqualTo(written);

            // 6. Taken apart to nothing: no array, volume group or journal; the drives empty; the area given up.
            takeApart(server, "step 6");
        });
        SECONDS.add("made, restarted, taken apart " + seconds(started));
    }

    /** @return the step boundaries of a making while its drives are cut and its arrays built */
    static Stream<String> arrayBoundaries() {
        return boundariesOf(DiskPoolSteps.Stage.CLAIM, DiskPoolSteps.Stage.PARTS);
    }

    /** @return the step boundaries of a making while its volume is made, joined and registered */
    static Stream<String> volumeBoundaries() {
        return boundariesOf(DiskPoolSteps.Stage.VOLUME, DiskPoolSteps.Stage.REGISTER);
    }

    /** @return every boundary of a making of two built parts whose step belongs to one of {@code stages} */
    private static Stream<String> boundariesOf(DiskPoolSteps.@NonNull Stage... stages) {
        List<DiskPoolSteps.Stage> wanted = List.of(stages);
        return DiskPoolSteps.making(2).stream().filter(step -> wanted.contains(step.kind().stage()))
            .map(DiskPoolSteps.Step::token);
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
    @Order(2)
    void aMakingCutByPowerWhileItsArraysAreBuiltIsFinishedByItsJournal(String boundary) {
        cutAndSettle(boundary);
    }

    /** The same power cut right before each step that makes, joins or registers the volume. */
    @ParameterizedTest(name = "power cut before {0}")
    @MethodSource("volumeBoundaries")
    @Order(3)
    void aMakingCutByPowerWhileItsVolumeIsMadeIsFinishedByItsJournal(String boundary) {
        cutAndSettle(boundary);
    }

    /** One row: a clean machine, the making cut before {@code boundary}, the start, the settle, the made pool. */
    private static void cutAndSettle(@NonNull String boundary) {
        long started = System.nanoTime();
        withinTheCall("power cut before " + boundary);
        Db.run(APP.database(), () -> {
            Row server = server();
            clean(server);
            cutBefore(server, boundary);
            restart(true);
            List<Microcopy> settled = new DiskPools(SMALL).settle(server, shell);
            assertThat(settled).as(boundary + ": one pool settled").hasSize(1);
            assertThat(said(settled.get(0))).as(boundary + ": finished").startsWith("tank is made on " + vm + ": ");
            requireMade(server, boundary);
            takeApart(server, boundary);
        });
        SECONDS.add(boundary + " " + seconds(started));
    }

    /** A power cut before the second part with d3 gone when the machine comes back: taken apart, without a person. */
    @Test
    @Order(4)
    void aMakingCutWithADriveGoneIsTakenApart() throws IOException {
        long started = System.nanoTime();
        withinTheCall("cut with d3 gone");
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
                PoolMachine machine = DiskPools.read(shell, "tank").machine();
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
            }
        });
        SECONDS.add("cut with d3 gone " + seconds(started));
    }

    /**
     * Takes apart a pool an earlier row left, then proves the row starts from a clean machine: no array, volume group,
     * journal, mount or partition of the pool on any data disk, and no pool in the models.
     */
    private static void clean(@NonNull Row server) {
        if (!shell.run("true", 60).ok()) {
            restart(true);
        }
        Row left = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tank");
        if (left != null) {
            new DiskPools(SMALL).takeApart(server, left, Models.get(DiskPoolJournalModel.class)
                .findByPoolId(left.get(DiskPoolModel.ID)), shell);
        }
        String seen = report();
        PoolMachine machine = DiskPools.read(shell, "tank").machine();
        assertThat(machine).as("clean: read\n" + seen).isNotNull();
        List<String> found = new ArrayList<>();
        machine.arrays().forEach((part, array) -> found.add("array " + array));
        if (machine.groupSize() != null) {
            found.add("volume group hoh_tank");
        }
        machine.journals().forEach((journal, size) -> found.add("journal " + journal));
        if (machine.mount() != null) {
            found.add("mounted at " + machine.mount());
        }
        for (String disk : List.of("d1", "d2", "d3", "d4", "d5")) {
            PoolMachine.Disk held = machine.disks().get(serial(disk));
            if (held == null || !held.partitions().isEmpty()) {
                found.add(disk + " " + (held == null ? "missing" : "partitions " + held.partitions()));
            }
        }
        assertThat(found).as("clean: the machine holds nothing of a pool\n" + seen).isEmpty();
        assertThat(Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID)))
            .as("clean: the models hold no pool").isEmpty();
    }

    /** Reports a row past {@link #LAST_ROW_START_SECONDS} as not run, so the teardown always fits the call. */
    private static void withinTheCall(@NonNull String row) {
        long spent = (System.nanoTime() - classStarted) / 1_000_000_000L;
        Assumptions.assumeTrue(spent < LAST_ROW_START_SECONDS, row + " not run: " + spent + " s of the call are spent,"
            + " and the teardown deleting " + vm + " must fit its 600 s; run this row in a call of its own");
    }

    /** @return what the machine holds now, for an assertion's message: pool-read, the kernel's arrays, the mount */
    private static @NonNull String report() {
        return "--- pool-read tank:\n" + DiskPools.read(shell, "tank").output() + "\n--- machine:\n"
            + shell.run("cat /proc/mdstat; ls -l /dev/md/ 2>&1; findmnt /srv/pool/tank;"
                + " systemctl is-active srv-pool-tank.mount; journalctl -b --no-pager -n 15 -u srv-pool-tank.mount"
                + " 2>&1 | tail -n 15", 60).text();
    }

    /** Makes tank and cuts the power right before {@code boundary}, its journal naming that step. */
    private static void cutBefore(@NonNull Row server, @NonNull String boundary) {
        int at = DiskPoolSteps.making(2).indexOf(DiskPoolSteps.Step.ofToken(boundary));
        int[] asked = {0};
        DiskPools.Progress cut = new DiskPools.Progress() {
            @Override
            public void stepDone(DiskPoolSteps.@NonNull Stage stage, @NonNull Microcopy words) {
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
        List<String> data = List.of(serial("d1"), serial("d2"), serial("d3"), serial("d4"), serial("d5"));
        assertThatThrownBy(() -> new DiskPools(SMALL).make(server, new DiskPools.Request("tank", data,
            List.of(serial("d5"))), shell, cut)).as(boundary + ": the power is cut").isInstanceOf(Violations.class)
            .satisfies(refused -> assertThat(said((Violations) refused)).contains(" stopped answering"));
        Row pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tank");
        Row journal = Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
        assertThat(journal.get(DiskPoolJournalModel.STEP)).as(boundary + ": the journal names it").isEqualTo(boundary);
    }

    /** Asserts that the machine holds the made pool exactly as the models say; a failure shows what it holds. */
    private static void requireMade(@NonNull Row server, @NonNull String row) {
        String seen = "\n" + report();
        PoolMachine machine = DiskPools.read(shell, "tank").machine();
        assertThat(machine).as(row + ": read" + seen).isNotNull();
        Set<String> members = new TreeSet<>(List.of(serial("d1"), serial("d2"), serial("d3"), serial("d4"),
            serial("d5")));
        assertThat(machine.arrays().keySet()).as(row + ": two parts built" + seen).containsExactly(1, 2);
        for (int part : List.of(1, 2)) {
            PoolMachine.Array array = machine.arrays().get(part);
            assertThat(array.level()).as(row + ": part " + part + " is RAID 6" + seen).isEqualTo("raid6");
            assertThat(new TreeSet<>(array.members())).as(row + ": part " + part + " over the five" + seen)
                .isEqualTo(members);
            assertThat(array.journal()).as(row + ": part " + part + " has its journal" + seen).isTrue();
            assertThat(array.degraded()).as(row + ": part " + part + " misses no member" + seen).isZero();
        }
        assertThat(machine.journals().keySet()).as(row + ": the journals" + seen).containsExactly("hoh-tank-j1",
            "hoh-tank-j2");
        assertThat(machine.groupSize()).as(row + ": the volume group" + seen).isNotNull();
        assertThat(machine.segments()).as(row + ": the volume over both parts" + seen).hasSize(2);
        assertThat(machine.filesystem() + " " + machine.label() + " " + machine.mount())
            .as(row + ": the filesystem" + seen).isEqualTo("btrfs tank /srv/pool/tank");
        Row pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tank");
        assertThat(pool).as(row + ": the model holds the pool").isNotNull();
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
        assertThat(parts).as(row + ": the parts' models" + seen).containsExactly("1=true/hoh-tank-j1",
            "2=true/hoh-tank-j2", "3=false/null", "4=false/null");
        assertThat(StorageAreas.of(server)).as(row + ": a storage area of the btrfs kind")
            .anySatisfy(area -> assertThat(area.root() + " " + area.kind().token()).startsWith("/srv/pool/tank ")
                .contains("btrfs"));
    }

    /** Takes the made pool apart and asserts nothing of it is left. */
    private static void takeApart(@NonNull Row server, @NonNull String row) {
        Row pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tank");
        new DiskPools(SMALL).takeApart(server, pool, null, shell);
        String seen = "\n" + report();
        PoolMachine machine = DiskPools.read(shell, "tank").machine();
        assertThat(machine.arrays()).as(row + ": no array left" + seen).isEmpty();
        assertThat(machine.groupSize()).as(row + ": no volume group left" + seen).isNull();
        assertThat(machine.journals()).as(row + ": no journal left" + seen).isEmpty();
        for (String disk : List.of("d1", "d2", "d3", "d4", "d5")) {
            assertThat(machine.disks().get(serial(disk)).partitions()).as(row + ": " + disk + " empty" + seen)
                .isEmpty();
        }
        assertThat(StorageAreas.of(server)).as(row + ": the area given up")
            .noneMatch(area -> area.root().equals("/srv/pool/tank"));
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
    }

    private static void waitForAgent() throws IOException {
        daystrom.hostCommand(330, "timeout", "300", "incus", "wait", vm, "agent", "--interval", "2");
    }

    private static @NonNull Row server() {
        return Models.get(HostModel.class).findByName(vm);
    }

    private static @NonNull String serial(@NonNull String disk) {
        return SERIALS.get(disk).split(" ")[0];
    }

    private static @NonNull String node(@NonNull String disk) {
        return SERIALS.get(disk).split(" ")[1];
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

    /** The machine's root shell, reached through {@code incus exec} on the test server: Hohenheim's HostShell seam. */
    private static final class VmShell implements HostShell {

        private static final String STATUS = "@@status ";

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            try {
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
}
