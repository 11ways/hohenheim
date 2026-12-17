package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.StorageHealthSource.Answer;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The drives of a server ({@link HostDriveModel}): what a drive is known by, the inventory the storage sweep reads of
 * every whole disk (the helper's {@code pool-drives}, {@link PrivilegedHelper#POOL_DRIVES_LINES}), recorded on the
 * sweep, and the words a drive is said in on the server's page and in its read.
 *
 * AIDEV-NOTE: a drive is known by its serial, else its WWN, else (a virtual disk without either) its kernel name: the
 * stated fallback, which a renumbering can still move. The same rule names a drive in the storage reading
 * ({@link StorageHealthSources#SMART}), so a drive's row and its health join by identity. A host whose helper is
 * older than the inventory still lists its drives from the SMART read's own listing, with what that knows (their
 * identity and where they are now).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HostDrives {

    /** The id of the sweep's part that reads the inventory ({@link HostStorage}). */
    public static final String PART = "drives";

    /** The read line of a server's drive, followed by what it is known by. */
    public static final String READ_LINE = "drive ";

    /** The prefix of a fallback identity built from a WWN. */
    static final String WWN = "wwn:";

    /** The mounts that make a disk the server's own. */
    private static final Set<String> SYSTEM_MOUNTS = Set.of("/", "/boot", "/boot/efi", "[SWAP]");

    /** An array Hohenheim's disk pool made: {@code hoh-<pool>-p<part>}. */
    private static final Pattern POOL_PART = Pattern.compile("^hoh-(.+)-p\\d+$");

    /** A controller port in a {@code /dev/disk/by-path} name, by kind. */
    private static final Pattern PORT = Pattern.compile("-(ata|sas-phy|nvme|usb)-?(\\d+)?");

    private static final Pattern NOT_A_DRIVE = Pattern.compile("^(zram|ram|nbd|zd|loop)\\d+$");

    /** What a drive holds: one declared vocabulary, each with its words. */
    public enum Holds {

        /** The server's own system: its root, boot or swap lies on it. */
        SYSTEM,

        /** A part of one of Hohenheim's disk pools. */
        POOL,

        /** A member of another software RAID set. */
        ARRAY,

        /** A physical volume of an LVM volume group. */
        GROUP,

        /** A filesystem, on the disk itself or one of its partitions. */
        FILESYSTEM,

        /** A partition table whose partitions hold nothing a read names. */
        PARTITIONS,

        /**
         * Given whole to an app of the server, named by the holding: derived from the app's device row on every read,
         * never stored by the inventory.
         */
        GIVEN;

        /** @return the stored token */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        /** @return the member a stored token names, null for one this build does not know */
        public static @Nullable Holds ofToken(@Nullable String token) {
            for (Holds holds : values()) {
                if (holds.token().equals(token)) {
                    return holds;
                }
            }
            return null;
        }
    }

    /**
     * One thing a drive holds.
     *
     * @param kind  what it is
     * @param name  its name: a pool's, a RAID set's, a volume group's or a filesystem's label; null for none
     * @param type  a filesystem's type, null for anything else
     * @param mount where a filesystem is mounted, null for none
     */
    public record Holding(@NonNull Holds kind, @Nullable String name, @Nullable String type, @Nullable String mount) {
    }

    /**
     * One whole disk as the inventory read it.
     *
     * @param identity       what it is known by ({@link #identity})
     * @param node           where the kernel put it now
     * @param slot           its enclosure slot, null where the hardware has none
     * @param path           its {@code /dev/disk/by-path} name, null for none
     * @param holds          what it holds, empty for an empty drive
     * @param allowed        whether root allowed a disk pool to erase it at install, null when the inventory did not
     *                       say (a helper older than version 10, or none)
     */
    public record Listed(@NonNull String identity, @NonNull String node, @Nullable String serial, @Nullable String wwn,
                         @Nullable String model, @Nullable Long sizeBytes, @Nullable Integer logicalSector,
                         @Nullable Integer physicalSector, @Nullable Boolean rotational, @Nullable String slot,
                         @Nullable String path, @NonNull List<Holding> holds, @Nullable Boolean allowed) {
    }

    /**
     * One drive of a server as its page and its read say it: its row and its health from the storage reading.
     *
     * @param row    the drive's row
     * @param health its device in the storage reading, null when none is stored under its identity
     * @param readAt when that storage reading was made, null for none
     */
    public record Shown(@NonNull Row row, @Nullable StorageDevice health, @Nullable Instant readAt) {

        /**
         * @return whether it is marked: missing, or in a state other than healthy or not known; never one out of use,
         *         which an operator left alone on purpose
         */
        public boolean marked() {
            return this.row.get(HostDriveModel.OUT_OF_USE_SINCE) == null
                && (this.row.get(HostDriveModel.MISSING_SINCE) != null || this.health != null
                && this.health.state() != StorageHealth.HEALTHY && this.health.state() != StorageHealth.NOT_KNOWN);
        }
    }


    /** @return what a drive holding a member of the md array {@code name} holds: a pool's part, or another RAID set */
    public static @NonNull Holding arrayHolding(@Nullable String name) {
        Matcher pool = name == null ? null : POOL_PART.matcher(name);
        return pool != null && pool.matches() ? new Holding(Holds.POOL, pool.group(1), null, null)
            : new Holding(Holds.ARRAY, name, null, null);
    }
    private HostDrives() {
    }

    /**
     * The disks root allowed a disk pool to erase at install, as the helper's own {@code POOL_DRIVES} and
     * {@code POOL_CONTROLLERS} lines spell them ({@code POOL_DRIVES=('S1' 'S2')}), and those an operator allowed since
     * ({@code POOL_ADMITTED}, PrivilegedHelper.POOL_ADMITTED_FILE), which count as the installer's by serial.
     *
     * @param serials     the drives allowed by serial
     * @param controllers the PCI addresses every drive behind which is allowed
     * @param fast        the volume group the pools' write journals live on, null for none
     */
    public record Allowed(@NonNull List<String> serials, @NonNull List<String> controllers, @Nullable String fast) {

        private static final Pattern WORD = Pattern.compile("'([^']*)'");

        /** @return the allowed disks the lines name */
        public static @NonNull Allowed parse(@NonNull String lines) {
            List<String> serials = new ArrayList<>();
            List<String> controllers = List.of();
            String fast = null;
            for (String line : lines.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("POOL_DRIVES=") || trimmed.startsWith("POOL_ADMITTED=")) {
                    serials.addAll(words(trimmed));
                } else if (trimmed.startsWith("POOL_CONTROLLERS=")) {
                    controllers = words(trimmed);
                } else if (trimmed.startsWith("POOL_FAST=")) {
                    List<String> named = words(trimmed);
                    fast = named.isEmpty() || named.get(0).isEmpty() ? null : named.get(0);
                }
            }
            return new Allowed(List.copyOf(serials), controllers, fast);
        }

        /**
         * @param path the disk's {@code /dev/disk/by-path} name, null for none
         * @return whether a pool may erase the disk: its serial is named, or it hangs off a named controller
         */
        public boolean allows(@Nullable String serial, @Nullable String path) {
            if (serial != null && this.serials.contains(serial)) {
                return true;
            }
            for (String controller : this.controllers) {
                if (path != null && path.startsWith("pci-" + controller + "-")) {
                    return true;
                }
            }
            return false;
        }

        private static @NonNull List<String> words(@NonNull String line) {
            List<String> words = new ArrayList<>();
            Matcher word = WORD.matcher(line);
            while (word.find()) {
                words.add(word.group(1));
            }
            return List.copyOf(words);
        }
    }

    /** @return what a drive is known by: its serial, else {@code wwn:<wwn>}, else its kernel name */
    public static @NonNull String identity(@Nullable String serial, @Nullable String wwn, @NonNull String node) {
        if (serial != null && !serial.isBlank()) {
            return serial.trim();
        }
        return wwn != null && !wwn.isBlank() ? WWN + wwn.trim() : node;
    }

    /** @return the lines of the sweep's inventory part: the helper's {@code pool-drives}, or its text as root */
    public static @NonNull String lines(@NonNull HostShell shell) {
        if (shell.elevated()) {
            return PrivilegedHelper.POOL_DRIVES_LINES;
        }
        return PrivilegedHelper.snippet(PrivilegedHelper.Verb.POOL_DRIVES,
            "{ printf '%s\\n' " + HostShell.quote(PrivilegedHelper.MISSING) + " >&2; false; }");
    }

    /**
     * @param status the exit status of {@link #lines}
     * @return every whole disk the inventory read, null when it could not be read (a helper older than it, none, or
     *         output this build cannot read)
     */
    public static @Nullable List<Listed> parse(@NonNull String output, int status) {
        if (status != 0) {
            return null;
        }
        Map<String, StringBuilder> parts = new LinkedHashMap<>();
        StringBuilder part = null;
        for (String line : output.split("\n")) {
            if (line.startsWith("@@") && !line.contains(" ")) {
                part = parts.computeIfAbsent(line.substring(2).trim(), unused -> new StringBuilder());
            } else if (part != null) {
                part.append(line).append('\n');
            }
        }
        Object document;
        try {
            document = parts.containsKey("lsblk") ? Zenit.DRY.parseJsonTree(parts.get("lsblk").toString()) : null;
        } catch (RuntimeException unreadable) {
            document = null;
        }
        if (!(document instanceof Map<?, ?> tree) || !(tree.get("blockdevices") instanceof List<?> devices)) {
            return null;
        }
        Map<String, String> paths = links(parts.get("paths"), " ", true);
        Map<String, String> slots = links(parts.get("slots"), "\t", false);
        Map<String, String> arrays = links(parts.get("md"), " ", true);
        Map<String, String> groups = new LinkedHashMap<>();
        for (String line : text(parts.get("pvs")).split("\n")) {
            String[] pv = line.trim().split("\\s+");
            if (pv.length == 2 && pv[0].startsWith("/dev/")) {
                groups.put(pv[0].substring("/dev/".length()), pv[1]);
            }
        }
        Allowed allowed = parts.containsKey("allowed") ? Allowed.parse(text(parts.get("allowed"))) : null;
        List<Listed> listed = new ArrayList<>();
        for (Object entry : devices) {
            if (!(entry instanceof Map<?, ?> disk) || !"disk".equals(string(disk.get("type")))) {
                continue;
            }
            String node = string(disk.get("name"));
            if (node == null || NOT_A_DRIVE.matcher(node).matches()) {
                continue;
            }
            String serial = string(disk.get("serial"));
            String wwn = string(disk.get("wwn"));
            Set<Holding> holds = new LinkedHashSet<>();
            boolean partitioned = false;
            if (system(disk)) {
                // The server's own disk is said as that alone: its boot, root and swap are what makes it so.
                holds.add(new Holding(Holds.SYSTEM, null, null, null));
            } else {
                holding(disk, arrays, groups, holds);
                if (disk.get("children") instanceof List<?> children) {
                    for (Object child : children) {
                        if (child instanceof Map<?, ?> partition
                                && "part".equals(string(partition.get("type")))) {
                            partitioned = true;
                            holding(partition, arrays, groups, holds);
                        }
                    }
                }
            }
            if (holds.isEmpty() && partitioned) {
                holds.add(new Holding(Holds.PARTITIONS, null, null, null));
            }
            String model = string(disk.get("model"));
            listed.add(new Listed(identity(serial, wwn, node), node, serial, wwn, model,
                number(disk.get("size")), integer(disk.get("log-sec")), integer(disk.get("phy-sec")),
                bool(disk.get("rota")), slots.get(node), paths.get(node), List.copyOf(holds),
                allowed == null ? null : allowed.allows(serial, paths.get(node))));
        }
        return listed;
    }

    /**
     * Records what a sweep read of a server's drives: the inventory where it was read, else the SMART read's own
     * listing; a drive no longer listed is missing since now, one listed again is not. Writes only rows that changed.
     */
    public static void record(@NonNull Row server, HostStorage.@NonNull Read read, @NonNull Instant now) {
        List<Listed> listed = read.drives();
        if (listed == null) {
            Answer smart = read.answers().get(StorageHealthSources.SMART.id());
            if (smart == null || !smart.answered()) {
                return;
            }
            listed = new ArrayList<>();
            for (StorageDevice device : Objects.requireNonNull(smart.devices())) {
                if (device.name() != null && device.node() != null) {
                    listed.add(new Listed(device.name(), device.node(), null, null, null, null, null, null, null,
                        null, null, List.of(), null));
                }
            }
        }
        boolean inventory = read.drives() != null;
        HostDriveModel drives = Models.get(HostDriveModel.class);
        int serverId = server.get(HostModel.ID);
        Map<String, Row> rows = new LinkedHashMap<>();
        for (Row row : drives.findByServerId(serverId)) {
            rows.put(row.get(HostDriveModel.IDENTITY), row);
        }
        Set<String> seen = new LinkedHashSet<>();
        for (Listed drive : listed) {
            seen.add(drive.identity());
            Row row = rows.get(drive.identity());
            boolean changed = row == null;
            if (row == null) {
                row = drives.createEmptyRow();
                row.set(HostDriveModel.SERVER_ID, serverId);
                row.set(HostDriveModel.IDENTITY, drive.identity());
            }
            changed |= put(row, HostDriveModel.NODE, drive.node());
            changed |= put(row, HostDriveModel.MISSING_SINCE, null);
            if (inventory) {
                changed |= put(row, HostDriveModel.SERIAL, drive.serial());
                changed |= put(row, HostDriveModel.WWN, drive.wwn());
                changed |= put(row, HostDriveModel.DRIVE_MODEL, drive.model());
                changed |= put(row, HostDriveModel.SIZE_BYTES, drive.sizeBytes());
                changed |= put(row, HostDriveModel.LOGICAL_SECTOR, drive.logicalSector());
                changed |= put(row, HostDriveModel.PHYSICAL_SECTOR, drive.physicalSector());
                changed |= put(row, HostDriveModel.ROTATIONAL, drive.rotational());
                changed |= put(row, HostDriveModel.BAY_SLOT, drive.slot());
                changed |= put(row, HostDriveModel.BAY_PATH, drive.path());
                changed |= put(row, HostDriveModel.HOLDS, holdsText(drive.holds()));
                changed |= put(row, HostDriveModel.POOL_ALLOWED, drive.allowed());
            }
            if (changed) {
                // AIDEV-NOTE: one drive whose row the store refuses (a value longer than its column, as the 88
                // character WWN of an Apple NVMe drive was at 64) never stops the reading of the others, the
                // heartbeat or an admission that waits on it: it is logged by name and the reading goes on.
                try {
                    drives.save(row);
                } catch (RuntimeException refused) {
                    Blast.log("HOST DRIVES: drive", drive.identity(), "of server", serverId, "was not recorded:",
                        refused.getMessage());
                }
            }
        }
        for (Row row : rows.values()) {
            if (!seen.contains(row.get(HostDriveModel.IDENTITY))
                    && row.get(HostDriveModel.MISSING_SINCE) == null) {
                row.set(HostDriveModel.MISSING_SINCE, now);
                drives.save(row);
            }
        }
    }

    /** @return one server's drives as its page says them: present ones first, each with its stored health */
    public static @NonNull List<Shown> shown(@NonNull Row server, HostStorage.@Nullable Reading reading,
                                             @NonNull List<Row> rows) {
        Map<String, StorageDevice> health = new LinkedHashMap<>();
        if (reading != null) {
            for (StorageDevice device : reading.shown()) {
                if (device.source().equals(StorageHealthSources.SMART.id()) && device.name() != null) {
                    health.put(device.name(), device);
                }
            }
        }
        List<Shown> shown = new ArrayList<>();
        List<Shown> missing = new ArrayList<>();
        for (Row row : rows) {
            Shown drive = new Shown(row, health.get(row.get(HostDriveModel.IDENTITY)),
                reading == null ? null : reading.measuredAt());
            (row.get(HostDriveModel.MISSING_SINCE) == null ? shown : missing).add(drive);
        }
        shown.addAll(missing);
        return shown;
    }

    /** @return where the drive was last seen in words: its enclosure slot, its controller port, or its path */
    public static @NonNull Microcopy bay(@NonNull Row drive) {
        return orUnknown(placeOf(drive));
    }

    /** @return the words of a drive's place, "Not known" where none was seen */
    public static @NonNull Microcopy orUnknown(@Nullable Microcopy place) {
        return place != null ? place : HohenheimMicrocopy.STORAGE_HEALTH.of("drive_bay_unknown");
    }

    /**
     * THE naming of a drive's bay, the drives table's and every pool page's and sentence's: its enclosure slot, else
     * its controller port in words ("SATA 1"), else its path as seen.
     *
     * @return where the drive was last seen in words; null for no drive, or one seen in no slot and at no path
     */
    public static @Nullable Microcopy placeOf(@Nullable Row drive) {
        if (drive == null) {
            return null;
        }
        String slot = drive.get(HostDriveModel.BAY_SLOT);
        if (slot != null && !slot.isBlank()) {
            return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_bay_slot").withArg("slot", slot);
        }
        String path = drive.get(HostDriveModel.BAY_PATH);
        if (path == null || path.isBlank()) {
            return null;
        }
        Matcher port = PORT.matcher(path);
        if (!port.find()) {
            return Microcopy.literal(path);
        }
        String kind = port.group(1).replace("-phy", "");
        return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_bay_" + kind)
            .withArg("port", Objects.toString(port.group(2), ""));
    }

    /** @return whether a drive recedes on the page: it holds the server's own system or one of its storage areas */
    public static boolean recedes(@NonNull Row drive, @NonNull List<StorageAreas.Area> areas) {
        String stored = drive.get(HostDriveModel.HOLDS);
        if (stored == null) {
            return false;
        }
        for (Holding holding : holdsOf(stored)) {
            if (holding.kind() == Holds.SYSTEM || holding.kind() == Holds.FILESYSTEM
                    && areas.stream().anyMatch(area -> area.root().equals(holding.mount()))) {
                return true;
            }
        }
        return false;
    }

    /** @return what the drive holds in words, joined, "Empty" for nothing; the inventory unread said so */
    public static @NonNull Microcopy holds(@NonNull Row server, @NonNull Row drive,
                                           @NonNull List<StorageAreas.Area> areas) {
        return holds(server, drive, areas, null);
    }

    /**
     * @param givenTo the app the drive is given whole to ({@code HostDevices.givenDrives}), null for none
     * @return what the drive holds in words, joined, "Empty" for nothing; the inventory unread said so
     */
    public static @NonNull Microcopy holds(@NonNull Row server, @NonNull Row drive,
                                           @NonNull List<StorageAreas.Area> areas, @Nullable String givenTo) {
        String stored = drive.get(HostDriveModel.HOLDS);
        List<Microcopy> words = new ArrayList<>();
        if (givenTo != null) {
            words.add(holdingWords(server, new Holding(Holds.GIVEN, givenTo, null, null), areas));
        }
        if (stored == null) {
            return words.isEmpty() ? HohenheimMicrocopy.STORAGE_HEALTH.of("drive_holds_unread") : words.getFirst();
        }
        for (Holding holding : holdsOf(stored)) {
            words.add(holdingWords(server, holding, areas));
        }
        return words.isEmpty() ? HohenheimMicrocopy.STORAGE_HEALTH.of("drive_holds_empty") : Microcopy.list(words);
    }

    /** @return the drive's health in words: its state and reason, or why it is not known; a drive out of use as such */
    public static @NonNull Microcopy health(@NonNull Shown drive) {
        if (drive.row().get(HostDriveModel.OUT_OF_USE_SINCE) != null) {
            return DrivesOutOfUse.words(drive.row(), drive.health(), drive.readAt());
        }
        Microcopy last = drive.health() != null ? drive.health().words()
            : HohenheimMicrocopy.STORAGE_HEALTH.of("drive_health_unread");
        Instant missing = drive.row().get(HostDriveModel.MISSING_SINCE);
        if (missing != null) {
            return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_missing").withArg("since", missing);
        }
        return last;
    }

    /** @return when Hohenheim last started each self-test and what the drive's log says of it, and one that runs */
    public static @NonNull Microcopy tests(@NonNull Shown drive) {
        DriveSmart smart = drive.health() != null ? drive.health().smart() : null;
        Microcopy tests = HohenheimMicrocopy.STORAGE_HEALTH.of("drive_tests")
            .withArg("short", test(drive.row().get(HostDriveModel.SHORT_TEST_AT), smart == null ? null
                : smart.lastShort()))
            .withArg("long", test(drive.row().get(HostDriveModel.LONG_TEST_AT), smart == null ? null
                : smart.lastLong()));
        return smart == null || smart.running() == null ? tests
            : HohenheimMicrocopy.STORAGE_HEALTH.of("drive_test_running").withArg("words", tests)
                .withArg("left", Percent.of(smart.running()));
    }

    private static @NonNull Microcopy test(@Nullable Instant started, DriveSmart.@Nullable SelfTest logged) {
        if (started == null) {
            return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_test_never");
        }
        if (logged == null) {
            return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_test_on").withArg("at", started);
        }
        return logged.passed() ? HohenheimMicrocopy.STORAGE_HEALTH.of("drive_test_passed").withArg("at", started)
            : HohenheimMicrocopy.STORAGE_HEALTH.of("drive_test_failed").withArg("at", started)
                .withArg("where", Percent.of(logged.at()));
    }

    /**
     * The read lines of servers' drives: one per drive, what it is, where, what it holds and its health; two queries
     * however many drives there are.
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return lines;
        }
        Map<Integer, List<Row>> byServer = new LinkedHashMap<>();
        for (Row drive : Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.in(ids)).all()) {
            byServer.computeIfAbsent(drive.get(HostDriveModel.SERVER_ID), unused -> new ArrayList<>()).add(drive);
        }
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()) {
            List<Row> rows = byServer.getOrDefault(server.get(HostModel.ID), List.of());
            if (rows.isEmpty()) {
                continue;
            }
            List<StorageAreas.Area> areas = StorageAreas.of(server);
            // The reader's language and resolver once per server, so the read costs the same however many drives.
            LocaleChain locales = access.getLocales();
            MessageResolver resolver = access.getMessageResolver();
            List<RecordReadLines.Line> said = new ArrayList<>();
            for (Shown drive : shown(server, HostStorage.storedOf(server), rows)) {
                said.add(new RecordReadLines.Line(READ_LINE + drive.row().get(HostDriveModel.IDENTITY),
                    words(server, drive, areas).resolve(locales, resolver)));
            }
            lines.put(String.valueOf((Object) server.get(HostModel.ID)), said);
        }
        return lines;
    }

    /** @return one drive as a read says it: where, its size, model and serial, what it holds, health, self-tests */
    public static @NonNull Microcopy words(@NonNull Row server, @NonNull Shown drive,
                                           @NonNull List<StorageAreas.Area> areas) {
        Row row = drive.row();
        Long size = row.get(HostDriveModel.SIZE_BYTES);
        return HohenheimMicrocopy.STORAGE_HEALTH.of("drive_read_line").withArg("bay", bay(row))
            .withArg("size", size == null ? HohenheimMicrocopy.STORAGE_HEALTH.of("drive_size_unknown")
                : HohenheimMicrocopy.STORAGE_HEALTH.of("drive_size").withArg("bytes", size))
            .withArg("model", Objects.toString(row.get(HostDriveModel.DRIVE_MODEL), "-"))
            .withArg("serial", Objects.toString(row.get(HostDriveModel.SERIAL), "-"))
            .withArg("holds", holds(server, row, areas)).withArg("health", health(drive))
            .withArg("tests", tests(drive)).withArg("pool", poolWords(row));
    }

    /** @return whether root allowed a disk pool to erase the drive, in words */
    public static @NonNull Microcopy poolWords(@NonNull Row drive) {
        Boolean allowed = drive.get(HostDriveModel.POOL_ALLOWED);
        return HohenheimMicrocopy.STORAGE_HEALTH.of(allowed == null ? "drive_pool_unknown"
            : allowed ? "drive_pool_allowed" : "drive_pool_not_allowed");
    }

    private static @NonNull Microcopy holdingWords(@NonNull Row server, @NonNull Holding holding,
                                                   @NonNull List<StorageAreas.Area> areas) {
        return switch (holding.kind()) {
            case SYSTEM -> HohenheimMicrocopy.STORAGE_HEALTH.of("drive_holds_system")
                .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)));
            case POOL, ARRAY, GROUP -> HohenheimMicrocopy.STORAGE_HEALTH.of("drive_holds_" + holding.kind().token())
                .withArg("name", Objects.toString(holding.name(), "-"));
            case FILESYSTEM -> {
                for (StorageAreas.Area area : areas) {
                    if (area.root().equals(holding.mount())) {
                        yield HohenheimMicrocopy.STORAGE_HEALTH.of("drive_holds_area").withArg("name", area.name());
                    }
                }
                yield holding.name() != null && !holding.name().isBlank()
                    ? HohenheimMicrocopy.STORAGE_HEALTH.of("drive_holds_filesystem").withArg("name", holding.name())
                    : HohenheimMicrocopy.STORAGE_HEALTH.of("drive_holds_filesystem_type")
                        .withArg("type", Objects.toString(holding.type(), "-"));
            }
            case PARTITIONS -> HohenheimMicrocopy.STORAGE_HEALTH.of("drive_holds_partitions");
            case GIVEN -> HohenheimMicrocopy.STORAGE_HEALTH.of("drive_holds_given")
                .withArg("name", Objects.toString(holding.name(), "-"));
        };
    }

    /** @return what a disk or partition itself holds, added to {@code holds}; what lies above it is its own */
    private static void holding(@NonNull Map<?, ?> device, @NonNull Map<String, String> arrays,
                                @NonNull Map<String, String> groups, @NonNull Set<Holding> holds) {
        String fstype = string(device.get("fstype"));
        if (fstype == null) {
            return;
        }
        switch (fstype) {
            case "linux_raid_member" -> {
                String name = null;
                if (device.get("children") instanceof List<?> children) {
                    for (Object child : children) {
                        if (child instanceof Map<?, ?> array && string(array.get("name")) != null) {
                            name = arrays.get(string(array.get("name")));
                        }
                    }
                }
                String label = string(device.get("label"));
                if (name == null && label != null) {
                    name = label.substring(label.indexOf(':') + 1);
                }
                holds.add(arrayHolding(name));
            }
            case "LVM2_member" -> holds.add(new Holding(Holds.GROUP, groups.get(string(device.get("name"))), null,
                null));
            default -> holds.add(new Holding(Holds.FILESYSTEM, string(device.get("label")), fstype,
                string(device.get("mountpoint"))));
        }
    }

    /** @return whether the server's own root, boot or swap lies on the device or anything above it */
    private static boolean system(@NonNull Map<?, ?> device) {
        if (SYSTEM_MOUNTS.contains(Objects.toString(string(device.get("mountpoint")), ""))) {
            return true;
        }
        if (device.get("children") instanceof List<?> children) {
            for (Object child : children) {
                if (child instanceof Map<?, ?> above && system(above)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * @param resolved whether each line's second field is a device path ({@code readlink -f})
     * @return the kernel name each line names, to its first field; a partition's path ({@code -part}) names nothing
     */
    private static @NonNull Map<String, String> links(@Nullable StringBuilder part, @NonNull String separator,
                                                     boolean resolved) {
        Map<String, String> links = new LinkedHashMap<>();
        for (String line : text(part).split("\n")) {
            int at = line.indexOf(separator);
            if (at <= 0 || line.substring(0, at).contains("-part")) {
                continue;
            }
            String target = line.substring(at + separator.length()).trim();
            String node = resolved ? target.substring(target.lastIndexOf('/') + 1) : line.substring(0, at);
            String name = resolved ? line.substring(0, at) : target;
            links.putIfAbsent(node, name);
        }
        return links;
    }

    private static @NonNull String text(@Nullable StringBuilder part) {
        return part == null ? "" : part.toString();
    }

    private static @NonNull String holdsText(@NonNull List<Holding> holds) {
        List<Map<String, Object>> stored = new ArrayList<>();
        for (Holding holding : holds) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("kind", holding.kind().token());
            entry.put("name", holding.name());
            entry.put("type", holding.type());
            entry.put("mount", holding.mount());
            stored.add(entry);
        }
        return Zenit.DRY.toJson(stored);
    }

    /** @return the holdings a stored text names; one of a kind this build does not know is left out */
    public static @NonNull List<Holding> holdsOf(@NonNull String stored) {
        List<Holding> holds = new ArrayList<>();
        Object parsed;
        try {
            parsed = Zenit.DRY.parseJsonTree(stored);
        } catch (RuntimeException unreadable) {
            return holds;
        }
        if (parsed instanceof List<?> entries) {
            for (Object entry : entries) {
                if (entry instanceof Map<?, ?> map && Holds.ofToken(string(map.get("kind"))) instanceof Holds kind) {
                    holds.add(new Holding(kind, string(map.get("name")), string(map.get("type")),
                        string(map.get("mount"))));
                }
            }
        }
        return holds;
    }

    private static <T> boolean put(@NonNull Row row, @NonNull Field<T, ?> field, @Nullable T value) {
        if (Objects.equals(row.get(field), value)) {
            return false;
        }
        row.set(field, value);
        return true;
    }

    /** @return a JSON value as text, null for null or an empty or blank string (lsblk pads some values) */
    private static @Nullable String string(@Nullable Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    /** @return a number lsblk printed as a JSON number (util-linux 2.33 and later) or as text (older) */
    private static @Nullable Long number(@Nullable Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        String text = string(value);
        return text != null && text.matches("\\d{1,19}") ? Long.parseLong(text) : null;
    }

    private static @Nullable Integer integer(@Nullable Object value) {
        Long number = number(value);
        return number == null ? null : number.intValue();
    }

    /** @return a flag lsblk printed as a JSON boolean (newer) or as {@code "1"}/{@code "0"} (older) */
    private static @Nullable Boolean bool(@Nullable Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        String text = string(value);
        return "1".equals(text) || "true".equals(text) ? Boolean.TRUE
            : "0".equals(text) || "false".equals(text) ? Boolean.FALSE : null;
    }
}
