package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.host.StorageDevice.NotKnown;
import be.elevenways.hohenheim.server.host.StorageHealthSource.Answer;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.DateTimeException;
import java.time.Month;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The registry of the storage a host's health is read for ({@link StorageHealthSource}), and the four Hohenheim reads
 * itself: ZFS pools ({@code zpool status}), btrfs filesystems (the kernel's per-device error counters in sysfs), md
 * arrays ({@code /proc/mdstat}) and the SMART verdict of every whole disk ({@code smartctl -H}, root only).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class StorageHealthSources {

    public static final Registry<StorageHealthSource> REGISTRY =
        Registry.autoLoaded(HohenheimIds.id("storage_health_source"));

    /** What a source's lines print when the kernel side is there and its tool is not: {@code missing <tool>}. */
    static final String MISSING = "missing ";

    public static final StorageHealthSource ZFS = register(new ZfsPools());

    public static final StorageHealthSource BTRFS = register(new BtrfsFilesystems());

    public static final StorageHealthSource MD = register(new MdArrays());

    public static final StorageHealthSource SMART = register(new SmartDrives());

    private StorageHealthSources() {
    }

    private static @NonNull StorageHealthSource register(@NonNull StorageHealthSource source) {
        REGISTRY.add(source.id(), StorageHealthSources.class, source);
        return source;
    }

    /** @return the lines of {@code output}, each trimmed */
    private static @NonNull List<String> linesOf(@NonNull String output) {
        List<String> lines = new ArrayList<>();
        for (String line : output.split("\n")) {
            lines.add(line.trim());
        }
        return lines;
    }

    /** @return the tool a {@link #MISSING} line names, null when the output says no such thing */
    private static @Nullable String missingTool(@NonNull String output) {
        for (String line : linesOf(output)) {
            if (line.startsWith(MISSING)) {
                return line.substring(MISSING.length()).trim();
            }
        }
        return null;
    }

    /**
     * @return why a source's lines read nothing usable before their output is parsed: its tool is missing, it was
     *         refused permission, or its lines ended with an error; null when the output is worth parsing
     */
    private static @Nullable Answer unusable(@NonNull String output, int status) {
        String tool = missingTool(output);
        if (tool != null) {
            return Answer.unread(NotKnown.TOOL_MISSING, tool);
        }
        if (output.contains("Permission denied") || output.contains("must be run as root")) {
            return Answer.unread(NotKnown.DENIED, null);
        }
        return status == 0 ? null : Answer.unread(NotKnown.UNREADABLE, null);
    }

    /** A machine stamp in the C locale's {@code ctime} shape, its weekday optional and its day maybe padded. */
    private static final Pattern CTIME = Pattern.compile("(?:[A-Z][a-z]{2} +)?([A-Z][a-z]{2}) +(\\d{1,2})"
        + " (\\d{2}):(\\d{2}):(\\d{2}) (\\d{4})");

    /**
     * @return the instant a tool printed in the C locale's {@code ctime} text in UTC ({@code Wed Dec 16 07:11:45 2026}),
     *         as {@link ZfsPools#scrubEnd} reads a scrub's end; null for none or a date this build cannot read
     */
    public static @Nullable Instant ctimeOf(@NonNull String text) {
        Matcher stamp = CTIME.matcher(text);
        return stamp.find() ? ZfsPools.scrubEnd(stamp) : null;
    }

    /** A pool's devices, sources of the pool events. */
    private abstract static class PoolSource implements StorageHealthSource {

        private final Identifier id;

        PoolSource(@NonNull String path) {
            this.id = HohenheimIds.id(path);
        }

        @Override public @NonNull Identifier id() { return this.id; }

        @Override
        public @NonNull Microcopy label() {
            return HohenheimMicrocopy.STORAGE_HEALTH.of("source_" + this.id.getPath());
        }

        @Override public @NonNull NotificationEvents troubled() { return NotificationEvents.STORAGE_DEGRADED; }

        @Override public @NonNull NotificationEvents recovered() { return NotificationEvents.STORAGE_RECOVERED; }

        @Override public @NonNull NotificationEvents vanished() { return NotificationEvents.STORAGE_VANISHED; }

        /** A pool source that had pools and goes silent is degraded as a whole: a hung pool tool is a hung pool. */
        @Override public @NonNull StorageHealth whenSilent() { return StorageHealth.DEGRADED; }
    }

    /**
     * ZFS pools from {@code zpool status -p}, read in UTC so a scrub's end reads as one instant: the pool's state, every
     * vdev's state and its read, write and checksum counters, its {@code errors:} line and the end of its last scrub.
     *
     * AIDEV-NOTE: an ONLINE pool is healthy only when every counter is zero, every member is ONLINE (a spare AVAIL or
     * INUSE), its errors line says "No known data errors" (a "Permanent errors have been detected" pool has zero
     * counters) and no resilver runs: during a resilver the pool lacks the redundancy it is rebuilding, so it reads
     * degraded until the resilver ends. A state word this build does not know fails closed as degraded, and a block
     * without a state is unreadable output, never a healthy pool.
     * A scrub's own "with N errors" is not counted: the errors it left are the pool's data errors, counted already.
     */
    static final class ZfsPools extends PoolSource {

        private static final Pattern SCRUB =
            Pattern.compile("scrub repaired \\S+ in .+? with \\d+ errors on \\S+ +(\\S+) +(\\d{1,2}) "
                + "(\\d{2}):(\\d{2}):(\\d{2}) (\\d{4})$");

        private static final Pattern DATA_ERRORS = Pattern.compile("^errors:\\s*(\\d+) data errors");

        private static final String NO_ERRORS = "errors: No known data errors";

        /** The member states that are no trouble: in service, and a spare ready or in use. */
        private static final Set<String> SOUND = Set.of("ONLINE", "AVAIL", "INUSE");

        private static final Pattern STATE_WORD = Pattern.compile("[A-Z]{4,}");

        ZfsPools() {
            super("zfs_pool");
        }

        @Override
        public @NonNull String lines(@NonNull HostShell shell) {
            return "if [ -e /sys/module/zfs ]; then if command -v zpool >/dev/null 2>&1; then "
                + "TZ=UTC LC_ALL=C zpool status -p; else echo '" + MISSING + "zpool'; fi; fi";
        }

        @Override
        public @NonNull Answer answer(@NonNull String output, int status) {
            Answer unusable = unusable(output, status);
            if (unusable != null) {
                return unusable;
            }
            List<Pool> pools = new ArrayList<>();
            Pool pool = null;
            for (String line : linesOf(output)) {
                if (line.startsWith("pool:")) {
                    pool = new Pool(line.substring("pool:".length()).trim());
                    pools.add(pool);
                } else if (pool != null) {
                    pool.read(line);
                }
            }
            if (pools.isEmpty() && !output.isBlank() && !output.contains("no pools available")) {
                return Answer.unread(NotKnown.UNREADABLE, null);
            }
            List<StorageDevice> devices = new ArrayList<>();
            for (Pool each : pools) {
                if (each.state.isEmpty()) {
                    return Answer.unread(NotKnown.UNREADABLE, null);
                }
                devices.add(each.device(this.id()));
            }
            return Answer.of(devices);
        }

        /** One pool's block of the status, as it is read. */
        private static final class Pool {

            private final String name;
            private String state = "";
            private long errors;
            private @Nullable Instant scrubbed;
            private boolean config;
            private boolean resilvering;
            private boolean memberInTrouble;
            private boolean dataInTrouble;

            Pool(@NonNull String name) {
                this.name = name;
            }

            void read(@NonNull String line) {
                if (line.startsWith("state:")) {
                    this.state = line.substring("state:".length()).trim();
                } else if (line.startsWith("scan:")) {
                    this.resilvering = line.contains("resilver in progress");
                    Matcher scrub = SCRUB.matcher(line);
                    if (scrub.find()) {
                        this.scrubbed = scrubEnd(scrub);
                    }
                } else if (line.startsWith("config:")) {
                    this.config = true;
                } else if (line.startsWith("errors:")) {
                    this.config = false;
                    this.dataInTrouble = !NO_ERRORS.equals(line);
                    Matcher data = DATA_ERRORS.matcher(line);
                    if (data.find()) {
                        this.errors += Long.parseLong(data.group(1));
                    }
                } else if (this.config && !line.isEmpty()) {
                    // NAME STATE READ WRITE CKSUM [note]: the header names the columns, a section (logs, spares) has
                    // none, and a spare reads AVAIL or INUSE with no counters.
                    String[] columns = line.split("\\s+");
                    if (columns.length < 2 || "STATE".equals(columns[1])
                            || !STATE_WORD.matcher(columns[1]).matches()) {
                        return;
                    }
                    this.memberInTrouble |= !SOUND.contains(columns[1]);
                    for (int column = 2; column < Math.min(5, columns.length); column++) {
                        if (columns[column].matches("\\d{1,18}")) {
                            this.errors += Long.parseLong(columns[column]);
                        }
                    }
                }
            }

            @NonNull StorageDevice device(@NonNull Identifier source) {
                StorageHealth health = switch (this.state) {
                    case "ONLINE" -> this.errors > 0 || this.memberInTrouble || this.dataInTrouble || this.resilvering
                        ? StorageHealth.DEGRADED : StorageHealth.HEALTHY;
                    case "FAULTED", "UNAVAIL", "SUSPENDED" -> StorageHealth.FAULTED;
                    default -> StorageHealth.DEGRADED;
                };
                return StorageDevice.judged(source, this.name, health, this.errors, this.scrubbed);
            }
        }

        /**
         * The instant a scrub ended, from the C locale's {@code ctime} text {@code zpool} prints in UTC
         * ({@code Sun Nov 30 00:25:03 2025}): a machine stamp, its month an English abbreviation.
         *
         * @return the instant, null for a date this build cannot read
         */
        static @Nullable Instant scrubEnd(@NonNull Matcher scrub) {
            String month = scrub.group(1).toUpperCase(Locale.ROOT);
            for (Month candidate : Month.values()) {
                if (month.length() == 3 && candidate.name().startsWith(month)) {
                    try {
                        return LocalDateTime.of(Integer.parseInt(scrub.group(6)), candidate,
                            Integer.parseInt(scrub.group(2)), Integer.parseInt(scrub.group(3)),
                            Integer.parseInt(scrub.group(4)), Integer.parseInt(scrub.group(5)))
                            .toInstant(ZoneOffset.UTC);
                    } catch (DateTimeException impossible) {
                        return null;
                    }
                }
            }
            return null;
        }
    }

    /**
     * Every mounted btrfs filesystem, from the kernel's own per-device error counters
     * ({@code /sys/fs/btrfs/<uuid>/devinfo/<id>/error_stats}, readable without root) and its missing devices; each named
     * by its label (its UUID when it has none) and standing at its UUID ({@link StorageDevice#node}), by which a pool of
     * drives as they are knows its drives' filesystems.
     *
     * AIDEV-NOTE: the counters only grow until an operator resets them ({@code btrfs device stats -z}), so a
     * filesystem stays degraded after one error until that reset: the counters are the kernel's whole memory of it. A
     * line the read does not know is unreadable output, never a clean filesystem.
     */
    static final class BtrfsFilesystems extends PoolSource {

        private static final Pattern COUNTER = Pattern.compile("^[a-z]+_errs (\\d+)$");

        BtrfsFilesystems() {
            super("btrfs_filesystem");
        }

        @Override
        public @NonNull String lines(@NonNull HostShell shell) {
            return "for f in /sys/fs/btrfs/*/devices; do [ -d \"$f\" ] || continue; d=${f%/devices}; "
                + "echo \"fs ${d##*/} $(cat \"$d/label\" 2>/dev/null)\"; r=0; "
                + "for i in \"$d\"/devinfo/*; do [ -r \"$i/error_stats\" ] || continue; r=1; "
                + "echo \"dev ${i##*/} missing=$(cat \"$i/missing\" 2>/dev/null)\"; cat \"$i/error_stats\"; done; "
                + "[ \"$r\" = 1 ] || echo unreported; done";
        }

        @Override
        public @NonNull Answer answer(@NonNull String output, int status) {
            Answer unusable = unusable(output, status);
            if (unusable != null) {
                return unusable;
            }
            List<StorageDevice> filesystems = new ArrayList<>();
            String name = null;
            String uuid = null;
            long errors = 0;
            boolean missing = false;
            boolean unreported = false;
            for (String line : linesOf(output)) {
                if (line.isEmpty()) {
                    continue;
                }
                if (line.startsWith("fs ")) {
                    if (name != null) {
                        filesystems.add(this.filesystem(name, uuid, errors, missing, unreported));
                    }
                    String[] parts = line.substring("fs ".length()).split(" ", 2);
                    uuid = parts[0];
                    name = parts.length > 1 && !parts[1].isBlank() ? parts[1].trim() : parts[0];
                    errors = 0;
                    missing = false;
                    unreported = false;
                    continue;
                }
                Matcher counter = COUNTER.matcher(line);
                if (name == null) {
                    return Answer.unread(NotKnown.UNREADABLE, null);
                } else if (line.startsWith("dev ")) {
                    missing |= line.endsWith("missing=1");
                } else if ("unreported".equals(line)) {
                    unreported = true;
                } else if (counter.find()) {
                    errors += Long.parseLong(counter.group(1));
                } else {
                    return Answer.unread(NotKnown.UNREADABLE, null);
                }
            }
            if (name != null) {
                filesystems.add(this.filesystem(name, uuid, errors, missing, unreported));
            }
            return Answer.of(filesystems);
        }

        private @NonNull StorageDevice filesystem(@NonNull String name, @Nullable String uuid, long errors,
                                                  boolean missing, boolean unreported) {
            if (unreported) {
                return StorageDevice.notKnown(this.id(), name, NotKnown.UNREPORTED, null).at(uuid);
            }
            return StorageDevice.judged(this.id(), name,
                missing || errors > 0 ? StorageHealth.DEGRADED : StorageHealth.HEALTHY, errors, null).at(uuid);
        }
    }

    /**
     * Linux software RAID from {@code /proc/mdstat}: an inactive array is faulted, one with fewer working members than
     * it has ({@code [2/1]}, which a recovery in progress shows too) or a failed member ({@code (F)}) is degraded.
     *
     * AIDEV-NOTE: an array is named by its md name, the {@code /dev/md/<name>} link udev makes from its superblock
     * (readable without root, {@link #NAMED} lines), and its kernel name ({@code md127}, which may differ after a
     * boot) is only where it is now ({@link StorageDevice#node}); an array without such a link keeps its kernel name.
     * A disk pool's parts ({@code hoh-...}) are read as any array; their pool speaks for them (DiskPools.Spoken).
     */
    static final class MdArrays extends PoolSource {

        private static final Pattern ARRAY = Pattern.compile("^(md\\S*)\\s*:\\s*(\\S+)");

        /** What the lines print for each {@code /dev/md} link: its name and the kernel device it points to. */
        static final String NAMED = "@@md ";

        private static final Pattern MEMBERS = Pattern.compile("\\[(\\d+)/(\\d+)]");

        MdArrays() {
            super("md_array");
        }

        @Override
        public @NonNull String lines(@NonNull HostShell shell) {
            return "[ ! -e /proc/mdstat ] || { cat /proc/mdstat; for l in /dev/md/*; do [ -L \"$l\" ] && echo \""
                + NAMED + "${l##*/} $(readlink \"$l\")\"; done; true; }";
        }

        @Override
        public @NonNull Answer answer(@NonNull String output, int status) {
            Answer unusable = unusable(output, status);
            if (unusable != null) {
                return unusable;
            }
            if (!output.isBlank() && !output.contains("Personalities :")) {
                return Answer.unread(NotKnown.UNREADABLE, null);
            }
            Map<String, StorageHealth> arrays = new LinkedHashMap<>();
            Map<String, String> names = new LinkedHashMap<>();
            String current = null;
            for (String line : linesOf(output)) {
                if (line.startsWith(NAMED)) {
                    String[] link = line.substring(NAMED.length()).trim().split(" ", 2);
                    if (link.length == 2 && !link[0].isEmpty()) {
                        names.put(link[1].substring(link[1].lastIndexOf('/') + 1), link[0]);
                    }
                    continue;
                }
                Matcher array = ARRAY.matcher(line);
                if (array.find()) {
                    current = array.group(1);
                    arrays.put(current, !"active".equals(array.group(2)) ? StorageHealth.FAULTED
                        : line.contains("(F)") ? StorageHealth.DEGRADED : StorageHealth.HEALTHY);
                    continue;
                }
                Matcher members = MEMBERS.matcher(line);
                if (current != null && arrays.get(current) == StorageHealth.HEALTHY && members.find()
                        && Integer.parseInt(members.group(2)) < Integer.parseInt(members.group(1))) {
                    arrays.put(current, StorageHealth.DEGRADED);
                }
            }
            List<StorageDevice> devices = new ArrayList<>();
            arrays.forEach((node, health) -> {
                String name = names.get(node);
                StorageDevice device = StorageDevice.judged(this.id(), name != null ? name : node, health, null, null);
                devices.add(name != null ? device.at(node) : device);
            });
            return Answer.of(devices);
        }
    }

    /**
     * The SMART self-assessment of every whole disk {@code lsblk} lists, which only root may ask: a root shell runs
     * the helper's own lines ({@link PrivilegedHelper#SMART_HEALTH_LINES}), an unprivileged controller calls the
     * helper's {@code smart-health} verb.
     *
     * AIDEV-NOTE: a drive is judged by smartctl's EXIT STATUS as well as its text: bit 3 (the disk is failing) or bit 4
     * (a pre-failure attribute at its threshold) is failing whatever the text says; bit 0 (smartctl could not ask it,
     * such as an unknown USB bridge) and bit 1 (it could not be opened) are not known. A drive asleep is not woken
     * ({@code -n standby}) and keeps the state it was last judged in. The disks are listed without root first, so a
     * host whose helper is missing or too old still names each drive, as not known and why. A zram, ram, nbd or zd (a
     * ZFS volume) device is no drive.
     *
     * AIDEV-NOTE: an NVMe drive is asked for its health log as JSON too ({@link #PARTS} before its answer, helper 8 and
     * later) and judged by the log's parts alone ({@link StorageDevice.HealthLog}): smartctl's FAILED and exit bit 3
     * follow any warning bit, so a worn drive says FAILED for good. An answer without the marker (a helper 7) is
     * judged by the word as before; one with it and no log is not known ({@link NotKnown#NO_LOG}), never failing.
     */
    static final class SmartDrives implements StorageHealthSource {

        private static final Identifier ID = HohenheimIds.id("smart_drive");

        /** What the helper's lines print after each drive's answer: smartctl's exit status. */
        static final String EXIT = "@@exit ";

        /** What the helper's lines print before the answer of a drive asked for its NVMe health log as JSON. */
        static final String PARTS = "@@parts";

        /** What the helper's lines print instead of asking a drive an operator took out of use. */
        static final String LEFT = "@@left";

        /** The object of smartctl's JSON holding an NVMe drive's SMART/Health Information log. */
        private static final String LOG = "nvme_smart_health_information_log";

        private static final Pattern NOT_A_DRIVE = Pattern.compile("^(zram|ram|nbd|zd)\\d+$");

        /** One {@code KEY="value"} pair of an {@code lsblk -P} line (util-linux lsblk(8), its "pairs" output). */
        private static final Pattern PAIR = Pattern.compile("([A-Z][A-Z_-]*)=\"([^\"]*)\"");

        private static final Pattern ASLEEP = Pattern.compile("Device is in (STANDBY|SLEEP)( \\S+)? mode");

        /** A Seagate model as the drive names it: "ST8000VN0022-2EL112", "Seagate BarraCuda ...". */
        private static final Pattern SEAGATE_MODEL = Pattern.compile("^(Seagate\\b|ST\\d{3,}[A-Z]{2})");

        private static final int CANNOT_ASK = 1;

        private static final int CANNOT_OPEN = 1 << 1;

        private static final int FAILING = 1 << 3;

        private static final int PREFAIL_AT_THRESHOLD = 1 << 4;

        @Override public @NonNull Identifier id() { return ID; }

        @Override
        public @NonNull Microcopy label() {
            return HohenheimMicrocopy.STORAGE_HEALTH.of("source_" + ID.getPath());
        }

        @Override public @NonNull NotificationEvents troubled() { return NotificationEvents.DRIVE_FAILING; }

        @Override public @NonNull NotificationEvents recovered() { return NotificationEvents.DRIVE_RECOVERED; }

        @Override public @NonNull NotificationEvents vanished() { return NotificationEvents.DRIVE_VANISHED; }

        /** A smartctl that hangs judges no drive: each keeps what it was last judged in, as not read now. */
        @Override public @Nullable StorageHealth whenSilent() { return null; }

        @Override
        public @NonNull String lines(@NonNull HostShell shell) {
            return this.lines(shell, List.of());
        }

        /**
         * AIDEV-NOTE: a drive out of use is named to the lines by its serial, as their positional parameters, so they
         * print {@link #LEFT} for it and smartctl never opens it; only a helper since
         * {@link PrivilegedHelper.Verb#DRIVE_STOP} takes them, so a server without such a drive asks as before.
         */
        @Override
        public @NonNull String lines(@NonNull HostShell shell, @NonNull List<String> outOfUse) {
            // Each whole disk with what it is (its serial and WWN, readable without root from udev's records), so a
            // drive is named by what it is and its kernel name is only where it is now.
            String listing = "lsblk -dnP -o NAME,TYPE,SERIAL,WWN 2>/dev/null | while read -r l; do case \"$l\" in"
                + " *'TYPE=\"disk\"'*) echo \"disk $l\" ;; esac; done; ";
            if (shell.elevated()) {
                return listing + (outOfUse.isEmpty() ? "" : "set -- " + HostShell.quoteEach(outOfUse) + "; ")
                    + PrivilegedHelper.SMART_HEALTH_LINES;
            }
            return listing + PrivilegedHelper.snippet(PrivilegedHelper.Verb.SMART_HEALTH,
                outOfUse.isEmpty() ? 0 : PrivilegedHelper.Verb.DRIVE_STOP.since(),
                "{ printf '%s\\n' " + HostShell.quote(PrivilegedHelper.MISSING) + " >&2; false; }",
                outOfUse.toArray(String[]::new));
        }

        @Override
        public @NonNull Answer answer(@NonNull String output, int status) {
            Map<String, String> disks = new LinkedHashMap<>();
            Map<String, StringBuilder> answers = new LinkedHashMap<>();
            StringBuilder section = null;
            for (String line : linesOf(output)) {
                if (line.startsWith("disk ")) {
                    Map<String, String> listed = pairs(line.substring("disk ".length()));
                    String disk = listed.isEmpty() ? line.substring("disk ".length()).trim()
                        : listed.getOrDefault("NAME", "");
                    if (!disk.isEmpty() && !NOT_A_DRIVE.matcher(disk).matches()) {
                        disks.put(disk, HostDrives.identity(listed.get("SERIAL"), listed.get("WWN"), disk));
                    }
                } else if (line.startsWith("== ")) {
                    section = answers.computeIfAbsent(line.substring("== ".length()).trim(),
                        name -> new StringBuilder());
                } else if (section != null) {
                    section.append(line).append('\n');
                }
            }
            if (disks.isEmpty() && status != 0) {
                return Answer.unread(NotKnown.UNREADABLE, null);
            }
            String tool = missingTool(output);
            NotKnown all = output.contains(PrivilegedHelper.MISSING) || output.contains(PrivilegedHelper.TOO_OLD)
                ? NotKnown.HELPER : output.contains("sudo: ") ? NotKnown.DENIED
                : tool != null ? NotKnown.TOOL_MISSING : null;
            List<StorageDevice> drives = new ArrayList<>();
            for (Map.Entry<String, String> disk : disks.entrySet()) {
                StringBuilder answer = answers.get(disk.getKey());
                String name = disk.getValue();
                drives.add((all != null ? StorageDevice.notKnown(ID, name, all, tool)
                    : answer == null ? StorageDevice.notKnown(ID, name, NotKnown.UNREADABLE, null)
                    : verdict(name, disk.getKey(), answer.toString())).at(disk.getKey()));
            }
            return Answer.of(drives);
        }

        /** @return the {@code KEY="value"} pairs of one {@code lsblk -P} line, empty for a line without any */
        static @NonNull Map<String, String> pairs(@NonNull String line) {
            Map<String, String> pairs = new LinkedHashMap<>();
            Matcher pair = PAIR.matcher(line);
            while (pair.find()) {
                pairs.put(pair.group(1), pair.group(2).trim());
            }
            return pairs;
        }

        /**
         * @param name what the drive is known by
         * @param node where the kernel put it, which says which kind of drive it is
         * @return the drive as its {@code smartctl -n standby -H} answer and exit status judge it, or, for an answer
         *         asked as JSON, as its NVMe health log or its ATA counters and self-tests judge it
         */
        private static @NonNull StorageDevice verdict(@NonNull String name, @NonNull String node,
                                                      @NonNull String answer) {
            String disk = name;
            Integer exit = null;
            String said = null;
            boolean parts = false;
            StringBuilder json = new StringBuilder();
            boolean left = false;
            for (String line : linesOf(answer)) {
                int colon = line.indexOf(':');
                if (line.startsWith(EXIT)) {
                    String status = line.substring(EXIT.length()).trim();
                    exit = status.matches("\\d{1,3}") ? Integer.valueOf(status) : null;
                } else if (line.equals(PARTS)) {
                    parts = true;
                } else if (line.equals(LEFT)) {
                    left = true;
                } else {
                    json.append(line).append('\n');
                    if (colon > 0 && (line.startsWith("SMART overall-health self-assessment test result")
                            || line.startsWith("SMART Health Status"))) {
                        said = line.substring(colon + 1).trim();
                    }
                }
            }
            int bits = exit == null ? 0 : exit;
            if (left) {
                return StorageDevice.notKnown(ID, disk, NotKnown.OUT_OF_USE, null);
            }
            if (ASLEEP.matcher(answer).find()) {
                return StorageDevice.notKnown(ID, disk, NotKnown.ASLEEP, null);
            }
            if (parts) {
                StorageDevice judged = node.startsWith("nvme") ? logVerdict(disk, json.toString(), bits)
                    : ataVerdict(disk, json.toString(), bits);
                return judged.state() == StorageHealth.NOT_KNOWN ? judged
                    : judged.withTemperature(temperature(json.toString(), judged.log()));
            }
            if ((bits & (FAILING | PREFAIL_AT_THRESHOLD)) != 0) {
                return StorageDevice.judged(ID, disk, StorageHealth.FAILING, null, null);
            }
            if ((bits & CANNOT_ASK) != 0) {
                return StorageDevice.notKnown(ID, disk, NotKnown.NOT_RUN, null);
            }
            if ((bits & CANNOT_OPEN) != 0) {
                return StorageDevice.notKnown(ID, disk, NotKnown.NO_OPEN, null);
            }
            if (said == null) {
                return StorageDevice.notKnown(ID, disk, NotKnown.NO_VERDICT, null);
            }
            return StorageDevice.judged(ID, disk, "PASSED".equals(said) || "OK".equals(said)
                ? StorageHealth.HEALTHY : StorageHealth.FAILING, null, null);
        }

        /**
         * @return the NVMe drive as the parts of its health log in smartctl's JSON judge it, accepted at the media
         *         errors it has now ({@link #since} keeps an earlier count); not known when there is no such log
         */
        private static @NonNull StorageDevice logVerdict(@NonNull String disk, @NonNull String json, int bits) {
            Object document;
            try {
                document = Zenit.DRY.parseJsonTree(json);
            } catch (RuntimeException unreadable) {
                document = null;
            }
            if (!(document instanceof Map<?, ?> read) || !(read.get(LOG) instanceof Map<?, ?> log)
                    || !(log.get("critical_warning") instanceof Number warning)
                    || !(log.get("available_spare") instanceof Number spare)
                    || !(log.get("available_spare_threshold") instanceof Number threshold)
                    || !(log.get("percentage_used") instanceof Number used)
                    || !(log.get("media_errors") instanceof Number errors)) {
                return StorageDevice.notKnown(ID, disk, (bits & CANNOT_OPEN) != 0 ? NotKnown.NO_OPEN : NotKnown.NO_LOG,
                    null);
            }
            return StorageDevice.ofLog(ID, disk, errors.longValue(), new StorageDevice.HealthLog(spare.intValue(),
                threshold.intValue(), used.intValue(), warning.intValue(), errors.longValue()));
        }

        /**
         * @param log the health log an NVMe drive was judged by, null for an ATA drive
         * @return the drive's temperature in its JSON answer, null where it reports none or the answer is unreadable
         */
        private static @Nullable DriveTemperature temperature(@NonNull String json,
                                                              StorageDevice.@Nullable HealthLog log) {
            try {
                return Zenit.DRY.parseJsonTree(json) instanceof Map<?, ?> read ? DriveTemperature.read(read, log)
                    : null;
            } catch (RuntimeException unreadable) {
                return null;
            }
        }

        /**
         * @return the ATA drive as smartctl's {@code -i -A -l selftest -j} answer judges it: failing by its own verdict
         *         or exit status, else by its five counters and its newest short and long self-test
         *         ({@link DriveSmart}); a drive that reports no attributes (a SAS drive) by its verdict alone
         *
         * AIDEV-NOTE: the fields are smartmontools ataprint.cpp's ({@code ata_smart_attributes.table[].id} and
         * {@code raw.value}, {@code ata_smart_self_test_log.standard.table[]} with {@code type.value},
         * {@code status.passed}, {@code status.remaining_percent} and {@code lba},
         * {@code ata_smart_data.self_test.status} and {@code user_capacity.blocks}, read from its source on
         * 2026-12-04); {@code smart_status.passed} is smartctl's own and the log's newest-first order is how smartctl
         * prints it (Num 1 the most recent), neither
         * re-read there. An entry without {@code passed} (an aborted test) judges nothing; a test that ended in an
         * error says how far it came by its first failing block over the drive's blocks, else by what it had left.
         */
        private static @NonNull StorageDevice ataVerdict(@NonNull String disk, @NonNull String json, int bits) {
            if ((bits & (FAILING | PREFAIL_AT_THRESHOLD)) != 0) {
                return StorageDevice.judged(ID, disk, StorageHealth.FAILING, null, null);
            }
            if ((bits & CANNOT_ASK) != 0) {
                return StorageDevice.notKnown(ID, disk, NotKnown.NOT_RUN, null);
            }
            if ((bits & CANNOT_OPEN) != 0) {
                return StorageDevice.notKnown(ID, disk, NotKnown.NO_OPEN, null);
            }
            Object document;
            try {
                document = Zenit.DRY.parseJsonTree(json);
            } catch (RuntimeException unreadable) {
                document = null;
            }
            if (!(document instanceof Map<?, ?> read)) {
                return StorageDevice.notKnown(ID, disk, NotKnown.NO_LOG, null);
            }
            Boolean passed = read.get("smart_status") instanceof Map<?, ?> status
                && status.get("passed") instanceof Boolean said ? said : null;
            if (Boolean.FALSE.equals(passed)) {
                return StorageDevice.judged(ID, disk, StorageHealth.FAILING, null, null);
            }
            if (!(read.get("ata_smart_attributes") instanceof Map<?, ?> attributes)
                    || !(attributes.get("table") instanceof List<?> table)) {
                return passed == null ? StorageDevice.notKnown(ID, disk, NotKnown.NO_VERDICT, null)
                    : StorageDevice.judged(ID, disk, StorageHealth.HEALTHY, null, null);
            }
            Map<DriveCounter, Long> counters = new EnumMap<>(DriveCounter.class);
            Map<DriveCounter, Long> unclear = new EnumMap<>(DriveCounter.class);
            boolean seagate = madeBySeagate(read);
            for (Object entry : table) {
                if (entry instanceof Map<?, ?> attribute && attribute.get("id") instanceof Number id
                        && attribute.get("raw") instanceof Map<?, ?> raw && raw.get("value") instanceof Number value) {
                    DriveCounter counter = DriveCounter.ofAttribute(id.intValue());
                    if (counter != null) {
                        Long count = counter.countIn(value.longValue(), seagate);
                        (count == null ? unclear : counters).put(counter, count == null ? value.longValue() : count);
                    }
                }
            }
            long blocks = read.get("user_capacity") instanceof Map<?, ?> capacity
                && capacity.get("blocks") instanceof Number count ? count.longValue() : 0;
            DriveSmart.SelfTest shortTest = null;
            DriveSmart.SelfTest longTest = null;
            if (read.get("ata_smart_self_test_log") instanceof Map<?, ?> log
                    && log.get("standard") instanceof Map<?, ?> standard
                    && standard.get("table") instanceof List<?> tests) {
                for (Object entry : tests) {
                    if (!(entry instanceof Map<?, ?> test) || !(test.get("type") instanceof Map<?, ?> type)
                            || !(type.get("value") instanceof Number kind)
                            || !(test.get("status") instanceof Map<?, ?> status)
                            || !(status.get("passed") instanceof Boolean ok)) {
                        continue;
                    }
                    int at = ok ? 100 : test.get("lba") instanceof Number lba && blocks > 0
                        ? (int) Math.min(100, lba.longValue() * 100 / blocks)
                        : status.get("remaining_percent") instanceof Number left ? 100 - left.intValue() : 100;
                    // The low seven bits name the test; the top bit says it ran in captive mode.
                    int which = kind.intValue() & 0x7f;
                    if (which == 1 && shortTest == null) {
                        shortTest = new DriveSmart.SelfTest(ok, at);
                    } else if (which == 2 && longTest == null) {
                        longTest = new DriveSmart.SelfTest(ok, at);
                    }
                }
            }
            Integer running = read.get("ata_smart_data") instanceof Map<?, ?> data
                && data.get("self_test") instanceof Map<?, ?> selfTest
                && selfTest.get("status") instanceof Map<?, ?> status
                && status.get("value") instanceof Number value && (value.intValue() >> 4) == 0xf
                && status.get("remaining_percent") instanceof Number left ? left.intValue() : null;
            return StorageDevice.ofSmart(ID, disk, new DriveSmart(counters, counters, null, shortTest, longTest,
                running, unclear));
        }

        /** @return whether the drive names itself one of Seagate's: by smartctl's family, else by its model */
        private static boolean madeBySeagate(@NonNull Map<?, ?> read) {
            return read.get("model_family") instanceof String family && family.startsWith("Seagate")
                || read.get("model_name") instanceof String model && SEAGATE_MODEL.matcher(model).find();
        }

        /**
         * An NVMe drive keeps the media errors it was accepted at, lowered when its count falls; an ATA drive keeps the
         * counters it was accepted at the same way, and when they were first read.
         */
        @Override
        public @NonNull StorageDevice since(@NonNull StorageDevice now, @Nullable StorageDevice before) {
            if (now.smart() != null && now.name() != null) {
                DriveSmart was = before == null ? null : before.smart();
                return StorageDevice.ofSmart(ID, now.name(), now.smart().acceptedFrom(was, Now.instant()))
                    .at(now.node()).withTemperature(now.temperature());
            }
            StorageDevice.HealthLog log = now.log();
            if (log == null || now.name() == null || now.errors() == null) {
                return now;
            }
            StorageDevice.HealthLog was = before == null ? null : before.log();
            long accepted = was == null ? log.accepted() : Math.min(was.accepted(), now.errors());
            return StorageDevice.ofLog(ID, now.name(), now.errors(), log.acceptedAt(accepted)).at(now.node())
                .withTemperature(now.temperature());
        }

        /**
         * A drive judged by its health log or its counters after it was judged by smartctl's word alone did not
         * recover: it was rejudged.
         */
        @Override
        public boolean recovers(@NonNull StorageDevice now, @Nullable StorageDevice before) {
            return (now.log() == null || before != null && before.log() != null)
                && (now.smart() == null || before != null && before.smart() != null);
        }
    }
}
