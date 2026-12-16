package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.SystemMirror;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The system mirror on real kernel code and real firmware: a throwaway Incus virtual machine on the test server whose
 * first disk carries Gobelijn's shape (the EFI partition, /boot and an LVM volume group, each an md mirror with a
 * missing half, metadata 1.0 for the EFI one, a booting Debian on them and its boot entry), given its second half by
 * the REAL helper's system-mirror arm through Hohenheim's act, rebuilt in step; then started from the second disk
 * ALONE, the first detached; then the detached half replaced by a third disk that held a filesystem.
 *
 * AIDEV-NOTE: OVMF orders its boot entries by the disks' boot priorities (QEMU's bootindex), whatever BootOrder the
 * helper wrote: the disks are given falling priorities so the firmware tries the first half, then the second, then the
 * third. What starts the machine is read back from the firmware itself (BootCurrent) and from the kernel (what / lies
 * on), never assumed. The machine and its volumes are named {@code d2-<random>} and deleted at the end, also when it
 * fails.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class SystemMirrorLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");

    private static final Pattern BOOT_CURRENT = Pattern.compile("(?m)^BootCurrent: ([0-9A-F]{4})");

    /**
     * Gobelijn's shape on disk a: three partitions, three mirrors with a missing half, the system copied onto them,
     * its boot entry made on a's EFI partition (grub-install cannot make one on an md mirror: it says "Bad address").
     */
    private static final String SHAPE = String.join("\n",
        "set -eu",
        "A=/dev/$(lsblk -dnr -o NAME,SERIAL | awk '$2 == \"incus_a\" { print $1 }')",
        "sgdisk -n1:0:+256M -t1:ef00 -n2:0:+512M -t2:fd00 -n3:0:0 -t3:fd00 $A >/dev/null; udevadm settle",
        "P=$(lsblk -nr -o NAME $A | sed -n 2p | sed 's/1$//')",
        "mdadm --create /dev/md0 --level=1 --raid-devices=2 --metadata=1.0 --run /dev/${P}1 missing",
        "mdadm --create /dev/md1 --level=1 --raid-devices=2 --run /dev/${P}2 missing",
        "mdadm --create /dev/md2 --level=1 --raid-devices=2 --run /dev/${P}3 missing",
        "mkfs.vfat -F32 /dev/md0 >/dev/null; mkfs.ext4 -q /dev/md1; pvcreate -q /dev/md2; vgcreate -q d2vg /dev/md2",
        "lvcreate -q -L 2G -n root d2vg; mkfs.ext4 -q /dev/d2vg/root",
        "mount /dev/d2vg/root /mnt; mkdir -p /mnt/boot; mount /dev/md1 /mnt/boot; mkdir -p /mnt/boot/efi",
        "mount /dev/md0 /mnt/boot/efi; rsync -aAXx --exclude=/boot/efi / /mnt/; mkdir -p /mnt/boot/efi",
        "printf 'UUID=%s / ext4 errors=remount-ro 0 1\\nUUID=%s /boot ext4 defaults 0 2\\nUUID=%s /boot/efi vfat"
            + " umask=0077 0 1\\n' $(blkid -s UUID -o value /dev/d2vg/root) $(blkid -s UUID -o value /dev/md1)"
            + " $(blkid -s UUID -o value /dev/md0) > /mnt/etc/fstab",
        "mdadm --detail --scan > /mnt/etc/mdadm/mdadm.conf",
        "for f in dev proc sys sys/firmware/efi/efivars run; do mount --bind /$f /mnt/$f; done",
        "chroot /mnt grub-install --target=x86_64-efi --efi-directory=/boot/efi --bootloader-id=d2mirror --no-nvram"
            + " >/dev/null 2>&1",
        "chroot /mnt update-initramfs -u -k all >/dev/null 2>&1; chroot /mnt update-grub >/dev/null 2>&1",
        "efibootmgr -q -c -d $A -p 1 -L d2mirror -l '\\EFI\\d2mirror\\grubx64.efi'",
        "sync; umount -R /mnt");

    @Test
    void theSystemMirrorGetsItsSecondHalfStartsFromItAloneAndIsReplaced() throws Exception {
        LiveIncusHost daystrom = LiveIncusHost.requirePrimary();
        String vm = "d2-" + UUID.randomUUID().toString().substring(0, 8);
        List<String> seconds = new ArrayList<>();
        long started = System.nanoTime();
        try {
            daystrom.hostCommand(120, "incus", "storage", "volume", "create", "default", vm + "-s", "--type=block",
                "size=1GiB");
            daystrom.launchMachine(vm, "3GiB", "mdadm lvm2 gdisk rsync grub-efi-amd64 efibootmgr dosfstools", "a", "b",
                "c");
            daystrom.hostCommand(120, "incus", "storage", "volume", "attach", "default", vm + "-s", vm, "s");
            int priority = 10;
            for (String disk : List.of("a", "b", "c")) {
                daystrom.hostCommand(120, "incus", "config", "device", "set", vm, disk, "boot.priority="
                    + priority--);
            }
            daystrom.guestRun(vm, SHAPE, 600);
            restart(daystrom, vm);
            assertThat(daystrom.guestRun(vm, "findmnt -n -o SOURCE /", 30)).as("the machine starts from the"
                + " mirror on a").isEqualTo("/dev/mapper/d2vg-root");
            daystrom.guestRun(vm, "mkfs.ext4 -q -L oldfiles /dev/$(lsblk -dnr -o NAME,SERIAL | awk '$2 == \"incus_c\""
                + " { print $1 }')", 60);
            daystrom.installHelper(vm, "--volume-root /srv/hoh-volumes");
            Db.run(APP.database(), () -> {
                Row server = Models.get(HostModel.class).createEmptyRow();
                server.set(HostModel.NAME, vm);
                server.set(HostModel.MODE, HostModel.MODE_SSH);
                Models.get(HostModel.class).save(server);
            });
            seconds.add("setup " + since(started));
            HostShell shell = daystrom.guestShell(vm);
            HostShell.Shells before = HostShell.SHELLS.installed();
            HostShell.Shells real = HostShell.SHELLS.require();
            HostShell.SHELLS.install(row -> row != null && vm.equals(row.get(HostModel.NAME)) ? shell : real.of(row));
            try {
                Db.run(APP.database(), () -> this.walk(daystrom, vm, shell, seconds));
            } finally {
                HostShell.SHELLS.restoreInstalled(before);
            }
        } finally {
            System.out.println("MIRROR SECONDS " + vm + ": " + String.join(", ", seconds));
            try {
                Db.run(APP.database(), () -> {
                    Row server = Models.get(HostModel.class).findByName(vm);
                    if (server != null) {
                        HardDeletes.row(Models.get(HostModel.class), server);
                    }
                });
            } finally {
                System.out.println("MIRROR LEFT " + vm + ": " + daystrom.removeGuest(vm, vm + "-a", vm + "-b",
                    vm + "-c", vm + "-s"));
            }
        }
    }

    /** The journey on the machine: read, refused, given, started from the second half alone, replaced. */
    private void walk(LiveIncusHost daystrom, String vm, HostShell shell, List<String> seconds) {
        SystemMirrorHalf act = new SystemMirrorHalf(Duration.ofSeconds(2));
        long started = System.nanoTime();

        // 1. The read on real sysfs: one half only, on a, the three mirrors holding /, /boot and /boot/efi.
        SystemMirror.Layout layout = Objects.requireNonNull(SystemMirrorHalf.readNow(server(vm), shell, true));
        System.out.println("MIRROR FACT read: " + SystemMirror.storedTextOf(server(vm)));
        assertThat(layout.shape()).as("step 1: a mirror").isEqualTo(SystemMirror.Shape.MIRROR);
        assertThat(layout.state()).as("step 1: one half only").isEqualTo(SystemMirror.State.ONE_HALF);
        assertThat(Objects.requireNonNull(layout.healthy()).serial()).as("step 1: on a").isEqualTo("incus_a");
        assertThat(layout.arrays().stream().flatMap(array -> array.mounts().stream()).toList())
            .as("step 1: what lies on them").containsExactlyInAnyOrder("/", "/boot", "/boot/efi");

        // 2. Refused on real reads: the system's own drive, one too small, one holding a filesystem not named.
        assertThat(said(act.preview(server(vm), request("incus_a", null), shell))).as("step 2: the system's drive")
            .contains("The drive incus_a holds");
        assertThat(said(act.preview(server(vm), request("incus_s", null), shell))).as("step 2: too small")
            .contains("The drive incus_s holds ").contains("less than the");
        assertThat(said(act.preview(server(vm), new SystemMirrorHalf.Request("incus_c", List.of(), null, List.of()),
            shell))).as("step 2: not named").contains("name incus_c under confirm");

        // 3. b given as the second half through the helper's arm, the rebuild followed until in step; b's boot entry
        //    made after a's.
        String preview = said(act.preview(server(vm), request("incus_b", null), shell));
        System.out.println("MIRROR FACT preview: " + preview);
        assertThat(preview).as("step 3: the plan").contains("becomes the second half of the mirror it runs from"
            + " beside incus_a");
        List<String> stages = new ArrayList<>();
        assertThat(said(act.give(server(vm), request("incus_b", null), shell, progress(stages))))
            .as("step 3: in step").contains("runs from both halves again, incus_a and incus_b, in step");
        assertThat(stages).containsExactly(SystemMirrorHalf.HALF_STAGE, SystemMirrorHalf.REBUILD_STAGE);
        String entries = daystrom.guestRun(vm, "cat /proc/mdstat; efibootmgr -v | grep -v '^ '", 30);
        System.out.println("MIRROR FACT given: " + entries);
        assertThat(entries).as("step 3: b's entry").contains("d2mirror incus_b");
        seconds.add("given " + since(started));

        // 4. a detached; the machine starts from b ALONE: the firmware says which entry started it, the kernel what /
        //    lies on, and the read says one half only, on b.
        started = System.nanoTime();
        command(daystrom, "incus", "stop", vm);
        command(daystrom, "incus", "storage", "volume", "detach", "default", vm + "-a", vm);
        command(daystrom, "incus", "start", vm);
        command(daystrom, "timeout", "300", "incus", "wait", vm, "agent", "--interval", "2");
        String booted = daystrom.guestRun(vm, "efibootmgr -v | grep -v '^ '; findmnt -n -o SOURCE /; lsblk -dn -o"
            + " NAME,SERIAL", 30);
        System.out.println("MIRROR FACT started alone: " + booted);
        Matcher current = BOOT_CURRENT.matcher(booted);
        assertThat(current.find()).as("step 4: the firmware names what started it").isTrue();
        assertThat(booted).as("step 4: started by b's entry, from the mirror")
            .containsPattern("(?m)^Boot" + current.group(1) + "\\* d2mirror incus_b")
            .contains("/dev/mapper/d2vg-root").doesNotContain("incus_a");
        SystemMirror.Layout alone = Objects.requireNonNull(SystemMirrorHalf.readNow(server(vm), shell, true));
        assertThat(alone.state()).as("step 4: one half only").isEqualTo(SystemMirror.State.ONE_HALF);
        assertThat(Objects.requireNonNull(alone.healthy()).serial()).as("step 4: on b").isEqualTo("incus_b");
        seconds.add("started from b alone " + since(started));

        // 5. The detached half replaced by c, which held a filesystem: erased only with its serial named and its
        //    preview's reading; rebuilt in step; c's entry after b's.
        started = System.nanoTime();
        String replace = said(act.preview(server(vm), request("incus_c", null), shell));
        System.out.println("MIRROR FACT replace preview: " + replace);
        Matcher token = Pattern.compile("give reading ([0-9a-f]{12})").matcher(replace);
        assertThat(token.find()).as("step 5: a reading to confirm against: " + replace).isTrue();
        assertThatThrownBy(() -> act.give(server(vm), request("incus_c", "000000000000"), shell,
            progress(new ArrayList<>()))).as("step 5: a reading that is not the drive's")
            .satisfies(refused -> assertThat(said((Violations) refused)).contains("changed since its preview"));
        assertThat(said(act.give(server(vm), request("incus_c", token.group(1)), shell, progress(new ArrayList<>()))))
            .as("step 5: in step").contains("runs from both halves again, incus_b and incus_c, in step");
        String replaced = daystrom.guestRun(vm, "cat /proc/mdstat; efibootmgr -v | grep -v '^ '; lsblk -o"
            + " NAME,SERIAL,FSTYPE,LABEL", 30);
        System.out.println("MIRROR FACT replaced: " + replaced);
        assertThat(replaced).as("step 5: c's entry, no filesystem oldfiles left").contains("incus_c")
            .doesNotContain("oldfiles");
        seconds.add("replaced " + since(started));
    }

    private static Row server(String vm) {
        return Objects.requireNonNull(Models.get(HostModel.class).findByName(vm));
    }

    private static SystemMirrorHalf.Request request(String with, String reading) {
        return new SystemMirrorHalf.Request(with, List.of(with), reading, List.of());
    }

    private static DiskPools.Progress progress(List<String> stages) {
        return new DiskPools.Progress() {
            @Override
            public void stepDone(@NonNull String stage, @NonNull Microcopy words) {
                stages.add(stage);
            }

            @Override
            public void stepSkipped(@NonNull String stage) {
            }

            @Override
            public boolean stopRequested() {
                return false;
            }
        };
    }

    private static void restart(LiveIncusHost daystrom, String vm) throws Exception {
        daystrom.hostCommand(300, "incus", "restart", vm);
        daystrom.hostCommand(330, "timeout", "300", "incus", "wait", vm, "agent", "--interval", "2");
    }

    private static void command(LiveIncusHost daystrom, String... command) {
        try {
            daystrom.hostCommand(330, command);
        } catch (Exception failed) {
            throw new IllegalStateException(String.join(" ", command) + ": " + failed.getMessage(), failed);
        }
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

    private static String since(long started) {
        return (System.nanoTime() - started) / 1_000_000_000L + " s";
    }
}
