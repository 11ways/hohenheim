package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What a server runs from: the md mirrors its own mounts lie on (/, /boot, /boot/efi and its swap), read on the storage
 * sweep's one round trip without root, stored on the server record and said in its read, each mirror's halves by drive
 * and its state in words; ONE HALF ONLY and a failed half raise one attention item and alert once, cleared by
 * themselves once both halves are in step again.
 *
 * AIDEV-NOTE: unknown layouts fail CLOSED: only a machine started through EFI whose every system mount lies on exactly
 * one md RAID1 of two devices, /boot/efi among them, and whose mirrors lie on at most two drives is a mirror Hohenheim
 * gives a half (SystemMirrorHalf). A system on no md at all is said as that; anything else (a RAID 5, a mount on no
 * mirror beside mirrored ones, nested arrays, a BIOS start) is said as a layout Hohenheim does not recognise and is
 * offered nothing.
 *
 * AIDEV-NOTE: a mirror being rebuilt raises no item of its own and moves no latch: the alert of losing a half was
 * sent, and its recovery is sent once both halves are in step. The md arrays the mirror holds raise no item or alert of
 * their own on the md source either ({@link #covers}): the mirror speaks for them once.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SystemMirror {

    /** The sweep's part and the capabilities key the read's text is stored under, stamped as the facts are. */
    public static final String PART = "system_mirror";

    /** The latch subject of the server's system mirror. */
    public static final String LATCH = "system_mirror";

    /** The read line of the whole, then one per mirror: {@code system md0}. */
    public static final String READ_LINE = "system";

    /** The system mounts, swap apart. */
    private static final List<String> MOUNTS = List.of("/", "/boot", "/boot/efi");

    /** The mount whose mirror holds the boot entry's partition. */
    private static final String EFI_MOUNT = "/boot/efi";

    /** What the read calls a swap device's mount. */
    private static final String SWAP = "[SWAP]";

    /** The sectors past the last partition a copied GPT table needs: its backup header and entries. */
    private static final long BACKUP_SECTORS = 33;

    /**
     * The read, POSIX sh and no root: whether the machine started through EFI, each system mount's device and what it
     * lies on ({@code lsblk -s}), each md array's sysfs state and its members, and each member drive's serial, size and
     * partitions, all in sectors of 512 bytes.
     */
    static final String LINES = "if [ -d /sys/firmware/efi ]; then echo '@@efi yes'; else echo '@@efi no'; fi;"
        + " for m in / /boot /boot/efi; do s=$(findmnt -n -o SOURCE -M \"$m\" 2>/dev/null) || continue;"
        + " [ -n \"$s\" ] || continue; echo \"@@mount $m $s\";"
        + " lsblk -nrs -o NAME,TYPE \"$s\" 2>/dev/null | sed \"s|^|@@under $m |\"; done;"
        + " awk 'NR > 1 && $1 ~ /^\\/dev\\// { print $1 }' /proc/swaps 2>/dev/null | while read -r s; do"
        + " echo \"@@mount [SWAP] $s\"; lsblk -nrs -o NAME,TYPE \"$s\" 2>/dev/null | sed \"s|^|@@under [SWAP] |\";"
        + " done; ds=;"
        + " for d in /sys/block/md*/md; do [ -d \"$d\" ] || continue; k=${d%/md}; k=${k##*/};"
        + " echo \"@@md $k $(cat \"$d/level\" 2>/dev/null) $(cat \"$d/raid_disks\" 2>/dev/null)"
        + " $(cat \"$d/degraded\" 2>/dev/null || echo 0) $(cat \"$d/sync_action\" 2>/dev/null || echo idle)"
        + " $(cat \"/sys/block/$k/size\" 2>/dev/null || echo 0) $(cat \"$d/sync_speed\" 2>/dev/null || echo none)"
        + " $(cat \"$d/sync_completed\" 2>/dev/null || echo none)\";"
        + " for v in \"$d\"/dev-*; do [ -d \"$v\" ] || continue; p=${v##*/dev-};"
        + " x=$(lsblk -dnr -o PKNAME \"/dev/$p\" 2>/dev/null); ds=\"$ds $x\";"
        + " echo \"@@member $k $p $(cat \"$v/state\" 2>/dev/null) $x\"; done; done;"
        + " for x in $(printf '%s\\n' $ds | sort -u); do [ -n \"$x\" ] || continue;"
        + " echo \"@@disk $x $(cat \"/sys/block/$x/size\" 2>/dev/null)"
        + " $(lsblk -dnr -o SERIAL \"/dev/$x\" 2>/dev/null)\";"
        + " for q in /sys/block/$x/$x*/partition; do [ -f \"$q\" ] || continue; y=${q%/partition};"
        + " echo \"@@part $x $(cat \"$q\") $(cat \"$y/start\") $(cat \"$y/size\")\"; done; done; true";

    private SystemMirror() {
    }

    /** What a server's system lies on, as a fact. */
    public enum Shape {

        /** Every system mount on one md mirror of two drives: the shape Hohenheim gives a half. */
        MIRROR,

        /** No system mount on any md array. */
        PLAIN,

        /** Anything else: nothing is offered for it. */
        UNKNOWN
    }

    /** A mirror's state, its alert latch's token and the severity of being in it. */
    public enum State implements HostAlerts.Judged {

        /** Both halves in step. */
        IN_STEP,

        /** A half being brought into step: rebuilt onto, or waiting its turn. */
        REBUILDING,

        /** One half only, the other missing. */
        ONE_HALF,

        /** A half marked failed. */
        HALF_FAILED;

        @Override
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        @Override
        public @Nullable AttentionSeverity severity() {
            return switch (this) {
                case IN_STEP, REBUILDING -> null;
                case ONE_HALF, HALF_FAILED -> AttentionSeverity.ERROR;
            };
        }

        /** @return the state a token names; one this build does not know fails closed as a failed half */
        static @NonNull State ofToken(@NonNull String token) {
            State known = StoredEnum.fromStored(values(), State::token, token,
                "system mirror state", "a server's alert");
            return known != null ? known : HALF_FAILED;
        }

        /** @return how bad it is: the worst state of a mirror's arrays is the mirror's */
        int rank() {
            return switch (this) {
                case IN_STEP -> 0;
                case REBUILDING -> 1;
                case ONE_HALF -> 2;
                case HALF_FAILED -> 3;
            };
        }
    }

    /**
     * One member of an array.
     *
     * @param part  its kernel name ({@code nvme0n1p3})
     * @param state md's own state words, comma separated ({@code in_sync}, {@code spare}, {@code faulty})
     * @param disk  the kernel name of the drive it lies on, empty when not read
     */
    public record Member(@NonNull String part, @NonNull String state, @NonNull String disk) {

        /** @return whether md marked it failed */
        public boolean failed() {
            return List.of(this.state.split(",")).contains("faulty");
        }

        /** @return whether it is in step */
        public boolean inStep() {
            return !this.failed() && List.of(this.state.split(",")).contains("in_sync");
        }
    }

    /**
     * One md array of the machine.
     *
     * @param sectors   its size in sectors of 512 bytes
     * @param speed     its rebuild's speed in KiB a second, {@code none} when none runs
     * @param completed its rebuild's {@code <done> / <total>} sectors, {@code delayed} or {@code none}
     * @param mounts    the system mounts that lie on it
     */
    public record Array(@NonNull String kernel, @NonNull String level, int raidDisks, int degraded,
                        @NonNull String action, long sectors, @NonNull String speed, @NonNull String completed,
                        @NonNull List<Member> members, @NonNull List<String> mounts) {

        /** @return its state: a failed member, a rebuild running or waiting, a missing half, or in step */
        public @NonNull State state() {
            if (this.members.stream().anyMatch(Member::failed)) {
                return State.HALF_FAILED;
            }
            if ("recover".equals(this.action) || "resync".equals(this.action)) {
                return State.REBUILDING;
            }
            return this.degraded > 0 || this.members.stream().filter(Member::inStep).count() < 2 ? State.ONE_HALF
                : State.IN_STEP;
        }

        /** @return the sectors its rebuild has done, 0 while it waits its turn */
        long done() {
            String[] parts = this.completed.split("\\s*/\\s*");
            return parts.length == 2 ? Math.max(0, number(parts[0])) : 0;
        }

        /** @return the sectors its rebuild covers: what md says, else the array's size */
        long total() {
            String[] parts = this.completed.split("\\s*/\\s*");
            return parts.length == 2 ? Math.max(0, number(parts[1])) : this.sectors;
        }

        /** @return its rebuild's speed in KiB a second, 0 when none runs */
        long speedKib() {
            return Math.max(0, number(this.speed));
        }
    }

    /**
     * One drive a mirror's members lie on.
     *
     * @param sectors its size in sectors of 512 bytes
     * @param ends    the sector after its last partition, 0 for none
     */
    public record Disk(@NonNull String name, @Nullable String serial, long sectors, long ends) {

        /** @return the bytes a drive needs to be cut as this one: its partitions and a copied table's backup */
        public long neededBytes() {
            return (this.ends + BACKUP_SECTORS) * 512;
        }
    }

    /**
     * What a server's system lies on.
     *
     * @param arrays the mirrors its system mounts lie on, by kernel name; empty for any shape but a mirror
     * @param disks  the drives the mirrors' members lie on, by kernel name; for a plain system, the drives under its
     *               mounts with no serial known
     * @param why    for a layout Hohenheim does not recognise, why, in words; null otherwise
     */
    public record Layout(@NonNull Shape shape, @NonNull List<Array> arrays, @NonNull Map<String, Disk> disks,
                         @Nullable Microcopy why) {

        /** @return the mirror's state: the worst of its arrays'; in step for any other shape */
        public @NonNull State state() {
            State worst = State.IN_STEP;
            for (Array array : this.arrays) {
                if (array.state().rank() > worst.rank()) {
                    worst = array.state();
                }
            }
            return worst;
        }

        /** @return the drive whose member is in step in every mirror, null when none is */
        public @Nullable Disk healthy() {
            for (Disk disk : this.disks.values()) {
                boolean everywhere = !this.arrays.isEmpty();
                for (Array array : this.arrays) {
                    everywhere &= array.members().stream().anyMatch(member -> member.inStep()
                        && member.disk().equals(disk.name()));
                }
                if (everywhere) {
                    return disk;
                }
            }
            return null;
        }

        /** @return the mirror's other drive: the one that is not {@link #healthy}, null when it has none */
        public @Nullable Disk other() {
            Disk healthy = this.healthy();
            for (Disk disk : this.disks.values()) {
                if (healthy == null || !disk.name().equals(healthy.name())) {
                    return disk;
                }
            }
            return null;
        }

        /** @return the drive of the first failed member, null when none failed */
        public @Nullable Disk failed() {
            for (Array array : this.arrays) {
                for (Member member : array.members()) {
                    if (member.failed()) {
                        return this.disks.get(member.disk());
                    }
                }
            }
            return null;
        }

        /** @return the share of the rebuilding arrays' sectors done, 0 to 1 */
        double done() {
            long done = 0;
            long total = 0;
            for (Array array : this.arrays) {
                if (array.state() == State.REBUILDING) {
                    done += array.done();
                    total += array.total();
                }
            }
            return total == 0 ? 0 : Math.min(1, (double) done / total);
        }

        /** @return how long the rebuild still takes at its speed now, null while no array rebuilds at a speed */
        @Nullable Duration left() {
            long left = 0;
            long speed = 0;
            for (Array array : this.arrays) {
                if (array.state() == State.REBUILDING) {
                    left += Math.max(0, array.total() - array.done());
                    speed += array.speedKib();
                }
            }
            return speed == 0 ? null : Duration.ofSeconds(left * 512 / (speed * 1024));
        }
    }

    /** @return the part of the storage sweep that reads what the server runs from */
    public static @NonNull String lines() {
        return LINES;
    }

    /**
     * @return what the read's lines say, null for output this build cannot read (no {@code @@efi} line: the part did
     *         not run)
     */
    public static @Nullable Layout parse(@NonNull String text) {
        Boolean efi = null;
        Map<String, List<String[]>> under = new LinkedHashMap<>();
        Map<String, String[]> mds = new LinkedHashMap<>();
        Map<String, List<Member>> members = new LinkedHashMap<>();
        Map<String, Disk> disks = new LinkedHashMap<>();
        Map<String, Long> ends = new LinkedHashMap<>();
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            String[] word = line.split("\\s+");
            switch (word[0]) {
                case "@@efi" -> efi = word.length > 1 && "yes".equals(word[1]);
                case "@@mount" -> {
                    if (word.length >= 2) {
                        under.computeIfAbsent(word[1], unused -> new ArrayList<>());
                    }
                }
                case "@@under" -> {
                    if (word.length >= 4) {
                        under.computeIfAbsent(word[1], unused -> new ArrayList<>()).add(new String[] {word[2],
                            word[3]});
                    }
                }
                case "@@md" -> {
                    if (word.length >= 8) {
                        mds.put(word[1], line.split("\\s+", 9));
                    }
                }
                case "@@member" -> {
                    if (word.length >= 4) {
                        members.computeIfAbsent(word[1], unused -> new ArrayList<>()).add(new Member(word[2], word[3],
                            word.length >= 5 ? word[4] : ""));
                    }
                }
                case "@@disk" -> {
                    if (word.length >= 3) {
                        disks.put(word[1], new Disk(word[1], word.length >= 4 ? word[3] : null,
                            number(word[2]), 0));
                    }
                }
                case "@@part" -> {
                    if (word.length >= 5) {
                        ends.merge(word[1], number(word[3]) + number(word[4]),
                            Math::max);
                    }
                }
                default -> {
                }
            }
        }
        if (efi == null) {
            return null;
        }
        disks.replaceAll((name, disk) -> new Disk(name, disk.serial(), disk.sectors(), ends.getOrDefault(name, 0L)));
        // What each system mount lies on: no array, or exactly one mirror.
        Map<String, String> arrayOf = new LinkedHashMap<>();
        Set<String> plainDrives = new LinkedHashSet<>();
        boolean plain = false;
        for (Map.Entry<String, List<String[]>> mount : under.entrySet()) {
            List<String> raids = new ArrayList<>();
            for (String[] device : mount.getValue()) {
                if (device[1].startsWith("raid")) {
                    if (!"raid1".equals(device[1])) {
                        return unknown(words("mirror_why_level").withArg("mount", mount.getKey())
                            .withArg("name", device[0]).withArg("type", device[1]));
                    }
                    raids.add(device[0]);
                } else if ("disk".equals(device[1])) {
                    plainDrives.add(device[0]);
                }
            }
            if (raids.size() > 1) {
                return unknown(words("mirror_why_nested").withArg("mount", mount.getKey()));
            }
            if (raids.isEmpty()) {
                plain = true;
            } else {
                arrayOf.put(mount.getKey(), raids.getFirst());
            }
        }
        if (arrayOf.isEmpty()) {
            Map<String, Disk> drives = new LinkedHashMap<>();
            for (String drive : plainDrives) {
                drives.put(drive, new Disk(drive, null, 0, 0));
            }
            return new Layout(Shape.PLAIN, List.of(), drives, null);
        }
        if (plain) {
            for (String mount : under.keySet()) {
                if (!arrayOf.containsKey(mount)) {
                    return unknown(words("mirror_why_part").withArg("mount", mount));
                }
            }
        }
        if (!efi) {
            return unknown(words("mirror_why_efi"));
        }
        if (!arrayOf.containsKey(EFI_MOUNT)) {
            return unknown(words("mirror_why_no_efi"));
        }
        List<Array> arrays = new ArrayList<>();
        Set<String> drives = new LinkedHashSet<>();
        for (String kernel : new LinkedHashSet<>(arrayOf.values())) {
            String[] md = mds.get(kernel);
            if (md == null) {
                return unknown(words("mirror_why_unread").withArg("name", kernel));
            }
            int raidDisks = (int) number(md[3]);
            if (raidDisks != 2) {
                return unknown(words("mirror_why_wide").withArg("name", kernel).withArg("count", raidDisks));
            }
            List<String> mounts = new ArrayList<>();
            arrayOf.forEach((mount, on) -> {
                if (on.equals(kernel)) {
                    mounts.add(mount);
                }
            });
            List<Member> its = members.getOrDefault(kernel, List.of());
            its.forEach(member -> drives.add(member.disk()));
            arrays.add(new Array(kernel, md[2], raidDisks, (int) number(md[4]), md[5],
                number(md[6]), md[7], md.length > 8 ? md[8] : "none", List.copyOf(its), mounts));
        }
        if (drives.size() > 2) {
            return unknown(words("mirror_why_drives").withArg("count", drives.size()));
        }
        Map<String, Disk> its = new LinkedHashMap<>();
        for (String drive : drives) {
            its.put(drive, disks.getOrDefault(drive, new Disk(drive, null, 0, 0)));
        }
        return new Layout(Shape.MIRROR, List.copyOf(arrays), its, null);
    }

    private static @NonNull Layout unknown(@NonNull Microcopy why) {
        return new Layout(Shape.UNKNOWN, List.of(), Map.of(), why);
    }

    /** Records a read's text on the row, stamped {@code at}, without saving it. */
    public static void record(@NonNull Row server, @NonNull String text, @NonNull Instant at) {
        HostPreflight.recordKeyed(server, Map.of(PART, text), at);
    }

    /** @return the server's stored read's text, null when it was never read */
    public static @Nullable String storedTextOf(@NonNull Row server) {
        return server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities
            && capabilities.get(PART) instanceof String text ? text : null;
    }

    /** @return what the server's stored read says it runs from, null when it was never read or cannot be read */
    public static @Nullable Layout storedOf(@NonNull Row server) {
        String text = storedTextOf(server);
        return text == null ? null : parse(text);
    }

    /** @return whether the server's stored read found the mirror Hohenheim gives a half */
    public static boolean mirrored(@NonNull Row server) {
        Layout layout = storedOf(server);
        return layout != null && layout.shape() == Shape.MIRROR;
    }

    /** @return whether a device of the md source is one of the arrays the server's system mirror speaks for */
    public static boolean covers(@Nullable Layout layout, @NonNull StorageDevice device) {
        if (layout == null || !device.source().equals(StorageHealthSources.MD.id())) {
            return false;
        }
        for (Array array : layout.arrays()) {
            if (array.kernel().equals(device.node()) || array.kernel().equals(device.name())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Moves the server's mirror latch by what a read found: losing a half or a half failing alerts once, both halves
     * in step again once; a rebuild and any shape but a mirror move nothing.
     */
    public static void alertChange(HostAlerts.@NonNull Latches latches, @NonNull Row server, @NonNull Layout layout) {
        if (layout.shape() != Shape.MIRROR || layout.state() == State.REBUILDING) {
            return;
        }
        String host = String.valueOf((Object) server.get(HostModel.NAME));
        List<Row> rows = driveRows(server);
        Microcopy said = summary(server, layout, rows);
        latches.judge(LATCH, layout.state(), State::ofToken, Alerts.about(HostModel.MODEL_ID,
                server.get(HostModel.ID) + "/" + LATCH),
            () -> new HostAlerts.Alarm(NotificationEvents.STORAGE_DEGRADED, HohenheimMicrocopy.ALERT
                .of("mirror_trouble_subject").withArg("host", host), HohenheimMicrocopy.ALERT
                .of("storage_change_body").withArg("words", said).withArg("host", host)),
            () -> new HostAlerts.Alarm(NotificationEvents.STORAGE_RECOVERED, HohenheimMicrocopy.ALERT
                .of("mirror_recovered_subject").withArg("host", host), HohenheimMicrocopy.ALERT
                .of("storage_change_body").withArg("words", said).withArg("host", host)));
    }

    /**
     * The attention item a server's mirror raises.
     *
     * @param severity its state's own severity
     * @param words    what it runs from, in words
     */
    public record Trouble(@NonNull AttentionSeverity severity, @NonNull Microcopy words) {
    }

    /** @return the attention item the server's mirror raises, null when its state raises none */
    public static @Nullable Trouble trouble(@NonNull Row server) {
        Layout layout = storedOf(server);
        AttentionSeverity severity = layout == null || layout.shape() != Shape.MIRROR ? null
            : layout.state().severity();
        return severity == null ? null : new Trouble(severity, summary(server, Objects.requireNonNull(layout),
            driveRows(server)));
    }

    /** @return the server's drive rows: one query */
    private static @NonNull List<Row> driveRows(@NonNull Row server) {
        return Models.get(HostDriveModel.class).findByServerId(server.get(HostModel.ID));
    }

    /** @return a drive of the read in words: its serial and bay, else its kernel name */
    static @NonNull Microcopy drive(@Nullable Disk disk, @NonNull List<Row> rows) {
        if (disk == null) {
            return words("mirror_drive_none");
        }
        // By its serial; a drive the read names by its kernel name alone, by where a present row stands now.
        Row row = null;
        for (Row each : rows) {
            boolean found = disk.serial() != null ? disk.serial().equals(each.get(HostDriveModel.IDENTITY))
                : disk.name().equals(each.get(HostDriveModel.NODE)) && each.get(HostDriveModel.MISSING_SINCE) == null;
            if (found) {
                row = each;
                break;
            }
        }
        String serial = disk.serial() != null ? disk.serial() : row != null ? row.get(HostDriveModel.IDENTITY) : null;
        return serial == null ? Microcopy.literal(disk.name()) : words("mirror_drive").withArg("serial", serial)
            .withArg("bay", HostDrives.orUnknown(HostDrives.placeOf(row)));
    }

    /** @return the whole of what the server runs from, in words */
    static @NonNull Microcopy summary(@NonNull Row server, @NonNull Layout layout, @NonNull List<Row> rows) {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        return switch (layout.shape()) {
            case PLAIN -> {
                List<Microcopy> drives = new ArrayList<>();
                layout.disks().values().forEach(disk -> drives.add(drive(disk, rows)));
                yield words("mirror_plain").withArg("server", name).withArg("drives", Microcopy.list(drives));
            }
            case UNKNOWN -> words("mirror_unknown").withArg("server", name)
                .withArg("why", Objects.requireNonNull(layout.why()));
            case MIRROR -> {
                Microcopy healthy = drive(layout.healthy(), rows);
                Microcopy other = drive(layout.other(), rows);
                yield switch (layout.state()) {
                    case IN_STEP -> words("mirror_in_step").withArg("server", name).withArg("first", healthy)
                        .withArg("second", other);
                    case REBUILDING -> {
                        Duration left = layout.left();
                        yield words("mirror_rebuilding").withArg("server", name).withArg("healthy", healthy)
                            .withArg("other", other)
                            .withArg("done", Percent.share(Math.round(layout.done() * 1000), 1000, 0))
                            .withArg("left", left == null ? words("mirror_left_unknown")
                                : words("mirror_left").withArg("left", left));
                    }
                    case ONE_HALF -> words("mirror_one_half").withArg("server", name).withArg("healthy", healthy);
                    case HALF_FAILED -> words("mirror_half_failed").withArg("server", name).withArg("healthy", healthy)
                        .withArg("failed", drive(layout.failed(), rows));
                };
            }
        };
    }

    /** @return one mirror in words: what it holds, its state, and each half */
    static @NonNull Microcopy arrayWords(@NonNull Layout layout, @NonNull Array array,
                                         @NonNull List<Row> rows) {
        List<Microcopy> halves = new ArrayList<>();
        for (Member member : array.members()) {
            halves.add(words("mirror_member").withArg("drive", drive(layout.disks().get(member.disk()), rows))
                .withArg("state", words(member.failed() ? "mirror_member_failed" : member.inStep()
                    ? "mirror_member_in_step" : "mirror_member_rebuilding")));
        }
        Microcopy state = switch (array.state()) {
            case IN_STEP -> words("mirror_array_in_step");
            case REBUILDING -> array.speedKib() == 0 ? words("mirror_array_waiting")
                : words("mirror_array_rebuilding").withArg("done",
                    Percent.share(array.done(), Math.max(1, array.total()), 0));
            case ONE_HALF -> words("mirror_array_one_half");
            case HALF_FAILED -> words("mirror_array_failed");
        };
        return words("mirror_array").withArg("name", array.kernel()).withArg("mounts", String.join(", ",
            array.mounts())).withArg("state", state).withArg("halves", Microcopy.list(halves));
    }

    /**
     * The read lines of what each server runs from: the whole, then each mirror; one query per server's drives.
     *
     * @return per server id, its lines
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return lines;
        }
        LocaleChain locales = access.getLocales();
        MessageResolver resolver = access.getMessageResolver();
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()) {
            String text = storedTextOf(server);
            if (text == null) {
                continue;
            }
            Layout layout = parse(text);
            List<RecordReadLines.Line> said = new ArrayList<>();
            if (layout == null) {
                said.add(new RecordReadLines.Line(READ_LINE, words("mirror_unread").withArg("server",
                    String.valueOf((Object) server.get(HostModel.NAME))).resolve(locales, resolver)));
            } else {
                List<Row> rows = driveRows(server);
                Instant at = HostPreflight.factMeasuredAt(server, PART);
                Microcopy summary = summary(server, layout, rows);
                said.add(new RecordReadLines.Line(READ_LINE, (at != null && !HostPreflight.measuredRecently(at)
                    ? words("mirror_as_read").withArg("words", summary).withArg("at", at) : summary)
                    .resolve(locales, resolver)));
                for (Array array : layout.arrays()) {
                    said.add(new RecordReadLines.Line(READ_LINE + " " + array.kernel(),
                        arrayWords(layout, array, rows).resolve(locales, resolver)));
                }
            }
            lines.put(String.valueOf((Object) server.get(HostModel.ID)), said);
        }
        return lines;
    }

    /** @return a word of the system mirror */
    static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.STORAGE_HEALTH.of(key);
    }

    /** @return the number a read's word names, 0 for none */
    private static long number(@Nullable String word) {
        Long parsed = RawValues.parsedLong(word);
        return parsed == null ? 0 : parsed;
    }
}
