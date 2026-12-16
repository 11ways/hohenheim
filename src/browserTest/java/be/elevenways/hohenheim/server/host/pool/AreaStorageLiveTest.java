package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.backup.AreaStorages;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A storage on a storage area on real kernel code (B1): one throwaway Incus virtual machine on the test server with
 * one small drive made a pool of one drive by the REAL helper, a storage put on its area, the drive detached under it
 * and attached again, every machine fact read back from the machine.
 *
 * AIDEV-NOTE: a folder storage is a folder of the controller's own machine, and the controller here is the test's
 * JVM, so the machine is reached through Hohenheim's shell seam the way the controller reaches its own machine: the
 * service's account under sudo for the helper, root for the kernel's facts. A backup's bytes are written by the
 * service into the folder (the write a folder storage makes); the backup and restore lanes themselves are the
 * hermetic journey's (InstanceBackupsTest). The machine and its volume are named {@code b1-<random>} and deleted at
 * the end of the class, also when it fails.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class AreaStorageLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");

    /** The drive the pool is made of. */
    private static final String DRIVE = "o1";

    private static LiveIncusHost daystrom;
    private static String vm;
    private static VmShell root;
    private static String images;
    private static String serial;

    @BeforeAll
    static void setUp() throws Exception {
        daystrom = LiveIncusHost.requirePrimary();
        System.out.println("B1 FACT the test server: " + daystrom.hostCommand("cat", "/etc/hostname").trim() + "; "
            + daystrom.hostCommand("df", "-h", "/", "/var/lib/incus/storage-pools/default").trim());
        vm = "b1-" + UUID.randomUUID().toString().substring(0, 8);
        images = daystrom.hostCommand("incus", "image", "list", "-f", "csv", "-c", "f");
        daystrom.hostCommand(120, "incus", "storage", "volume", "create", "default", vm + "-" + DRIVE, "--type=block",
            "size=1GiB");
        daystrom.hostCommand(900, "incus", "init", "images:debian/13", vm, "--vm", "-c", "limits.cpu=1", "-c",
            "limits.memory=1GiB", "-c", "security.secureboot=false");
        daystrom.hostCommand(120, "incus", "storage", "volume", "attach", "default", vm + "-" + DRIVE, vm, DRIVE);
        daystrom.hostCommand(120, "incus", "start", vm);
        root = new VmShell();
        daystrom.hostCommand(330, "timeout", "300", "incus", "wait", vm, "agent", "--interval", "2");
        root.require("apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq"
            + " --no-install-recommends gdisk xfsprogs btrfs-progs sudo >/dev/null", 900);
        readSerial();
        root.require("useradd --system --user-group --shell /usr/sbin/nologin hohenheim", 60);
        String installer = Base64.getEncoder().encodeToString(Files.readAllBytes(HostFixtures.INSTALLER));
        root.require(": > /root/install-host.b64", 60);
        for (int at = 0; at < installer.length(); at += 60_000) {
            root.require("printf '%s' '" + installer.substring(at, Math.min(installer.length(), at + 60_000))
                + "' >> /root/install-host.b64", 120);
        }
        root.require("base64 -d /root/install-host.b64 > /root/install-host.sh && bash /root/install-host.sh"
            + " --helper-only --volume-root /srv/hoh-volumes >/dev/null", 300);
        Db.run(APP.database(), () -> {
            Row server = Models.get(HostModel.class).createEmptyRow();
            server.set(HostModel.NAME, vm);
            server.set(HostModel.MODE, HostModel.MODE_SSH);
            Models.get(HostModel.class).save(server);
        });
    }

    @AfterAll
    static void tearDown() {
        if (vm == null) {
            return;
        }
        try {
            Db.run(APP.database(), () -> {
                Row server = Models.get(HostModel.class).findByName(vm);
                if (server != null) {
                    Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(vm)).delete();
                    Models.get(DiskPoolModel.class).find().where(DiskPoolModel.SERVER_ID.eq(server.get(HostModel.ID)))
                        .delete();
                    Models.get(StorageAreaModel.class).find()
                        .where(StorageAreaModel.HOST_ID.eq(server.get(HostModel.ID)))
                        .where(StorageAreaModel.VOLUME_ROOT.eq(false)).delete();
                    HardDeletes.row(Models.get(HostModel.class), server);
                }
            });
        } finally {
            quietly("incus", "delete", "--force", vm);
            quietly("incus", "storage", "volume", "delete", "default", vm + "-" + DRIVE);
            try {
                for (String image : daystrom.hostCommand("incus", "image", "list", "-f", "csv", "-c", "f")
                        .split("\n")) {
                    if (!image.isBlank() && images != null && !images.contains(image.trim())) {
                        quietly("incus", "image", "delete", image.trim());
                    }
                }
                String left = daystrom.hostCommand("incus", "list", "-f", "csv", "-c", "n") + "\n"
                    + daystrom.hostCommand("incus", "storage", "volume", "list", "default", "-f", "csv", "-c", "n");
                System.out.println("B1 LEFT " + vm + ": " + (left.contains(vm) ? "SOMETHING: " + left : "nothing")
                    + "; " + daystrom.hostCommand("df", "-h", "/", "/var/lib/incus/storage-pools/default").trim());
            } catch (IOException unread) {
                System.out.println("B1 LEFT " + vm + ": not read - " + unread.getMessage());
            }
        }
    }

    /**
     * 1. A pool of one drive made, its area registered; a storage put on that area: the helper's backups-own makes
     * its folder at the mount point, the service's own, mode 0700, and the storage is there. 2. A backup written into
     * it by the service. 3. The drive detached: the pool's look closes it (the mount point empty and immutable); the
     * storage is refused in the pool's words, and while the look has not run yet (the pool still recorded open) in
     * the words of its missing folder; the helper refuses to make the folder again; NOTHING lies beneath the mount
     * point and root itself cannot write there. 4. The drive back: open by the look, the storage there again, the
     * first backup the same and a second one written.
     */
    @Test
    void aStorageOnAPoolOfOneDriveClosesWhileItsDriveIsAwayAndNothingLandsBeneath() {
        ServiceShell service = new ServiceShell();
        // Hohenheim reaches the machine wherever it opens the server's shell; every other record keeps its own.
        HostShell.Shells before = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        HostShell.SHELLS.install(row -> row != null && vm.equals(row.get(HostModel.NAME)) ? root : real.of(row));
        try {
            journey(service);
        } finally {
            HostShell.SHELLS.restoreInstalled(before);
        }
    }

    private static void journey(@NonNull ServiceShell service) {
        Db.run(APP.database(), () -> {
            Row server = Objects.requireNonNull(Models.get(HostModel.class).findByName(vm));
            DiskPools pools = new DiskPools(new DiskPools.Sizing(256, 64));

            // 1. The pool of one drive, made by the real helper; the storage put on its area by the area's name.
            String plan = said(pools.preview(server, new DiskPools.Request("b1", List.of(serial), List.of(serial),
                SingleDrivePoolType.ID.getPath()), root));
            System.out.println("B1 FACT the plan: " + plan);
            assertThat(plan).as("step 1: an empty drive, named in the plan").contains("Nothing is on it");
            String made = said(pools.make(server, new DiskPools.Request("b1", List.of(serial), List.of(serial),
                SingleDrivePoolType.ID.getPath()), root, DiskPools.Progress.NONE).words());
            System.out.println("B1 FACT made: " + made);
            StorageAreas.Area area = StorageAreas.named(server, "b1");
            String place = area.root();
            String folder = place + "/" + PrivilegedHelper.BACKUPS_FOLDER;
            Row storage = Models.get(BackupTargetModel.class).createEmptyRow();
            storage.set(BackupTargetModel.NAME, vm);
            AreaStorages.putOn(storage, "b1", server, service);
            Models.get(BackupTargetModel.class).save(storage);
            String owned = root.require("stat -c '%U %a %F' " + folder + "; findmnt -n -o FSTYPE " + place, 30);
            System.out.println("B1 FACT the folder: " + owned);
            assertThat(owned).as("step 1: the service's own folder at the pool's place")
                .isEqualTo("hohenheim 700 directory\nxfs");
            AreaStorages.requireThere(storage, server, service);

            // 2. A backup written by the service into the storage's folder, durably as a storage's put writes one (a
            //    write the filesystem had not yet put on the drive is lost with it: E7, and the first run of this).
            String first = service.require("head -c 1048576 /dev/urandom > " + folder + "/first.hib && sync -f "
                + folder + "/first.hib && sha256sum " + folder + "/first.hib | cut -d' ' -f1", 60);
            Row pool = Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "b1"));

            // 3. The drive detached under the storage.
            daystrom("incus", "storage", "volume", "detach", "default", vm + "-" + DRIVE, vm);
            try {
                root.require("udevadm settle", 60);
                pool = pools.observeOne(server, pool, root);
                String away = root.run("mountpoint " + place + "; lsattr -d " + place + "; ls -A " + place
                    + " | wc -l", 30).text();
                System.out.println("B1 FACT the drive detached: " + pool.get(DiskPoolModel.STATE) + "; " + away);
                assertThat(String.valueOf((Object) pool.get(DiskPoolModel.STATE))).as("step 3: closed")
                    .isEqualTo(DiskPools.State.NOT_MOUNTED.token());
                assertThat(away).as("step 3: the place empty").contains("is not a mountpoint").endsWith("\n0");
                String refused = said(catchThrowable(() -> AreaStorages.requireThere(storage, server, service)));
                System.out.println("B1 FACT the storage while the pool is closed: " + refused);
                assertThat(refused).as("step 3: closed, in the pool's words")
                    .contains(vm + " is closed and nothing was written").contains("b1 is closed");
                // The look has not run yet: the pool still recorded open, the folder's absence alone closes it.
                Models.get(DiskPoolModel.class).find().where(DiskPoolModel.ID.eq(pool.get(DiskPoolModel.ID)))
                    .assign(DiskPoolModel.STATE, DiskPools.State.READY.token()).updateAll();
                String missing = said(catchThrowable(() -> AreaStorages.requireThere(storage, server, service)));
                System.out.println("B1 FACT the storage before the look: " + missing);
                assertThat(missing).as("step 3: closed by its missing folder")
                    .contains("its folder " + folder + " is not there: the area's drive is away");
                HostShell.Result unmade = service.run(PrivilegedHelper.throughHelper(service,
                    PrivilegedHelper.Verb.BACKUPS_OWN, place), 60);
                System.out.println("B1 FACT the helper asked to make it again: " + unmade.exitCode() + " "
                    + unmade.text());
                assertThat(unmade.ok()).as("step 3: the helper makes nothing on the empty mount point").isFalse();
                HostShell.Result written = root.run("mkdir " + folder, 30);
                String beneath = root.run("ls -A " + place + " | wc -l", 30).text().trim();
                System.out.println("B1 FACT root writing beneath: " + written.exitCode() + " " + written.text()
                    + "; entries " + beneath);
                assertThat(written.ok()).as("step 3: not even root writes beneath").isFalse();
                assertThat(beneath).as("step 3: NOTHING beneath the mount point").isEqualTo("0");
                Models.get(DiskPoolModel.class).find().where(DiskPoolModel.ID.eq(pool.get(DiskPoolModel.ID)))
                    .assign(DiskPoolModel.STATE, DiskPools.State.NOT_MOUNTED.token()).updateAll();
                pool = Objects.requireNonNull(Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID)));
            } finally {
                daystrom("incus", "storage", "volume", "attach", "default", vm + "-" + DRIVE, vm, DRIVE);
                root.run("udevadm settle", 60);
                readSerial();
            }

            // 4. The drive back: open, the storage there, the first backup the same, a second one written.
            pool = pools.observeOne(server, pool, root);
            assertThat(String.valueOf((Object) pool.get(DiskPoolModel.STATE))).as("step 4: open again")
                .isEqualTo(DiskPools.State.READY.token());
            // The machine's own unit mounts the place once the drive is back: the kernel's time, waited for there.
            String mounted = root.run("timeout 60 sh -c 'until mountpoint -q " + place + "; do sleep 1; done';"
                + " findmnt -n -o FSTYPE " + place + "; ls -la " + place, 90).text();
            System.out.println("B1 FACT the place once the drive is back: " + mounted);
            AreaStorages.requireThere(storage, server, service);
            String back = service.require("sha256sum " + folder + "/first.hib | cut -d' ' -f1 && head -c 1048576"
                + " /dev/urandom > " + folder + "/second.hib && ls " + folder, 60);
            System.out.println("B1 FACT the drive back: " + back);
            assertThat(back).as("step 4: the first the same, the second written")
                .isEqualTo(first + "\nfirst.hib\nsecond.hib");
        });
    }

    private static void readSerial() {
        String listed = root.require("lsblk -dn -o NAME,SERIAL,TYPE", 60);
        for (String line : listed.split("\n")) {
            String[] columns = line.trim().split("\\s+");
            if (columns.length >= 3 && "disk".equals(columns[2]) && columns[1].endsWith("_" + DRIVE)) {
                serial = columns[1];
            }
        }
        assertThat(serial).as("the drive has a serial ending in its device name: " + listed).isNotNull();
    }

    private static void daystrom(@NonNull String... command) {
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
            System.out.println("B1 cleanup: " + String.join(" ", command) + " - " + ignored.getMessage());
        }
    }

    private static @NonNull String said(@NonNull Object refused) {
        if (refused instanceof Violations violations) {
            List<String> said = new ArrayList<>();
            for (Violation violation : violations.all()) {
                said.add(violation.message().resolve(ENGLISH, Zenit.getMessageResolver()));
            }
            return String.join(" ", said);
        }
        if (refused instanceof be.elevenways.protoblast.common.i18n.Microcopy words) {
            return words.resolve(ENGLISH, Zenit.getMessageResolver());
        }
        return String.valueOf(refused);
    }

    /** The machine's root shell, reached through {@code incus exec} on the test server. */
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

        /** @return what a command printed; the test fails naming it when it fails */
        @NonNull String require(@NonNull String script, long timeoutSeconds) {
            Result result = this.run(script, timeoutSeconds);
            assertThat(result.exitCode()).as("in " + vm + ": " + script.substring(0, Math.min(200, script.length()))
                + " -> " + result.text()).isZero();
            return result.text();
        }
    }

    /**
     * The machine's shell as Hohenheim's service has it on its own machine: its account, a transient unit per call;
     * privileged work goes through {@code sudo -n} and the helper.
     */
    private static final class ServiceShell implements HostShell {

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            return root.run("systemd-run --quiet --wait --pipe --collect -p User=hohenheim -p Group=hohenheim"
                + " -p NoNewPrivileges=false -- sh -c " + HostShell.quote(script), timeoutSeconds);
        }

        @Override
        public boolean elevated() {
            return false;
        }

        @NonNull String require(@NonNull String script, long timeoutSeconds) {
            Result result = this.run(script, timeoutSeconds);
            assertThat(result.exitCode()).as("as the service in " + vm + ": " + script + " -> " + result.text())
                .isZero();
            return result.text();
        }
    }
}
