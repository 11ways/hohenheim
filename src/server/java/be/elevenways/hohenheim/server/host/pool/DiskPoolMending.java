package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The watcher that mends a disk pool (design 2.3 G1 to G3, 2.8 point 1): every checksum complaint the kernel logged
 * about the pool's filesystem since it last looked is followed down to one page of one stripe of one part, judged by
 * RAID 6's two parities ({@link StripeRepair}) and rewritten when they name one member; and the standing checks: the
 * weekly scrub, whose complaints reach the same log, and each part's monthly array check.
 *
 * AIDEV-NOTE: the way down is Btrfs's (the file's extent from FIEMAP, its logical address through the chunk tree to
 * the volume), LVM's (the volume's segment to a part and its offset there) and md's (the offset to chunk, stripe and
 * slot); each fact comes from the machine through the helper's pool-mend arm, and only the arithmetic is here. The
 * write names the digest of the stripe as it was read, and the helper writes only while md holds the stripe still and
 * it is unchanged. A part with a member missing is never judged: the file is named damaged.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPoolMending {

    /** How often the scrub of a pool starts. */
    public static final Duration SCRUB_EVERY = Duration.ofDays(7);

    /** How often each part's array check starts. */
    public static final Duration CHECK_EVERY = Duration.ofDays(30);

    /** The read path's complaint: a block whose checksum failed when a file was read. */
    static final Pattern READ = Pattern.compile("csum failed root (\\d{1,19}) ino (\\d{1,19}) off (\\d{1,19}) csum"
        + " (0x[0-9a-f]+) expected csum (0x[0-9a-f]+)");

    /** The scrub's complaint: a block of a file at a logical address. */
    static final Pattern SCRUB = Pattern.compile("checksum error at logical (\\d{1,19}) on dev .*? root (\\d{1,19}),"
        + " inode (\\d{1,19}), offset (\\d{1,19}).*?\\(path: (.*)\\)\\s*$");

    private static final String CURSOR = "@@cursor ";

    /**
     * One complaint of the kernel.
     *
     * @param logical  the block's logical address, null until its file says it
     * @param root     its subvolume
     * @param inode    its inode
     * @param offset   its offset in the file
     * @param expected the checksum Btrfs expected, null where it did not say (a scrub)
     * @param path     its file below the pool's mount, null until known
     */
    record Complaint(@Nullable Long logical, long root, long inode, long offset, @Nullable String expected,
                     @Nullable String path) {
    }

    /**
     * Where a block lies on one part.
     *
     * @param part   the part's number
     * @param stripe its stripe
     * @param slot   the slot of the data block that holds it
     * @param offset the offset of its page on each member, from the start of the member's data
     * @param disks  the part's members
     * @param layout md's layout
     */
    record Place(int part, long stripe, int slot, long offset, int disks, int layout) {
    }

    private DiskPoolMending() {
    }

    /**
     * Follows every complaint the kernel logged about the pool since the last look and mends what the parities can
     * decide; records each block mended or each file damaged on the pool's row, and where it stopped reading.
     *
     * @return how many blocks were mended
     */
    static int mend(@NonNull Row pool, @NonNull HostShell shell) {
        String name = pool.get(DiskPoolModel.NAME);
        String cursor = Objects.requireNonNullElse(pool.get(DiskPoolModel.LOG_CURSOR), "-");
        String log = DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_MEND, name, "log", cursor);
        Map<String, Complaint> complaints = new LinkedHashMap<>();
        String next = null;
        for (String line : log.split("\n")) {
            if (line.startsWith(CURSOR)) {
                next = line.substring(CURSOR.length()).trim();
                continue;
            }
            Complaint complaint = parse(line);
            if (complaint != null) {
                complaints.putIfAbsent(complaint.root() + "/" + complaint.inode() + "/" + complaint.offset(),
                    complaint);
            }
        }
        int mended = 0;
        List<Row> parts = DiskPools.partsOf(pool);
        for (Complaint complaint : complaints.values()) {
            try {
                if (mendOne(pool, parts, complaint, shell)) {
                    mended++;
                }
            } catch (IllegalStateException unfollowed) {
                Blast.log("POOLS: a block of", name, "could not be followed -", unfollowed.getMessage());
            }
        }
        if (next != null && next.matches("[A-Za-z0-9=;_-]{1,250}")) {
            pool.set(DiskPoolModel.LOG_CURSOR, next);
            Models.get(DiskPoolModel.class).save(pool);
        }
        return mended;
    }

    /** @return the complaint a kernel line holds, null for any other line */
    static @Nullable Complaint parse(@NonNull String line) {
        Matcher read = READ.matcher(line);
        if (read.find()) {
            return new Complaint(null, Long.parseLong(read.group(1)), Long.parseLong(read.group(2)),
                Long.parseLong(read.group(3)), read.group(5), null);
        }
        Matcher scrub = SCRUB.matcher(line);
        if (scrub.find()) {
            return new Complaint(Long.parseLong(scrub.group(1)), Long.parseLong(scrub.group(2)),
                Long.parseLong(scrub.group(3)), Long.parseLong(scrub.group(4)), null, scrub.group(5));
        }
        return null;
    }

    /** @return whether the block was mended; it is recorded either way */
    private static boolean mendOne(@NonNull Row pool, @NonNull List<Row> parts, @NonNull Complaint complaint,
                                   @NonNull HostShell shell) {
        String name = pool.get(DiskPoolModel.NAME);
        Long logical = complaint.logical();
        String path = complaint.path();
        if (logical == null) {
            String file = DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_MEND, name, "file",
                String.valueOf(complaint.root()), String.valueOf(complaint.inode()),
                String.valueOf(complaint.offset()));
            Map<String, String> said = values(file);
            path = said.get("PATH");
            logical = logicalOf(said, complaint.offset());
        }
        if (logical == null) {
            throw new IllegalStateException("inode " + complaint.inode() + " has no extent at " + complaint.offset());
        }
        String file = path == null ? "#" + complaint.inode() : path;
        Place place = placeOf(DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_MEND, name, "where",
            String.valueOf(logical)), logical, parts);
        Row part = partNumbered(parts, place.part());
        String uuid = part.get(DiskPoolPartModel.ARRAY_UUID);
        String read = DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_MEND, name, "read",
            String.valueOf(place.part()), uuid, String.valueOf(place.offset()));
        Map<String, String> values = values(read);
        int disks = Integer.parseInt(Objects.requireNonNull(values.get("RAID_DISKS"), "no RAID_DISKS"));
        byte[][] pages = new byte[disks][];
        Map<Integer, String> nodes = new TreeMap<>();
        values.forEach((key, value) -> {
            if (key.startsWith("PAGE_") && key.substring(5).matches("\\d{1,3}")) {
                int slot = Integer.parseInt(key.substring(5));
                if (slot < disks && !value.isEmpty()) {
                    pages[slot] = Base64.getDecoder().decode(value);
                }
            } else if (key.startsWith("SLOT_") && key.substring(5).matches("\\d{1,3}")) {
                nodes.put(Integer.parseInt(key.substring(5)), value);
            }
        });
        StripeRepair.Judged judged = StripeRepair.judge(place.stripe(),
            Integer.parseInt(Objects.requireNonNullElse(values.get("LAYOUT"), "-1")), pages);
        String member = judged.slot() < 0 ? null : serialOf(shell, name, parts, place.part(), nodes.get(judged.slot()));
        if (judged.finding() == StripeRepair.Finding.CONSISTENT) {
            byte[] refused = pages[place.slot()];
            if (complaint.expected() == null || refused == null
                    || StripeRepair.matchesBtrfs(refused, complaint.expected())) {
                // Mended already (a scrub's line after the read path's), or a scrub's line, which names no checksum.
                return false;
            }
            // AIDEV-NOTE: the parities agree with a block Btrfs still refuses: they were made around the wrong bytes (a
            // rebuild while it was wrong, E10), so nothing can mend it, and the file is named damaged.
            DiskPools.recordDamage(pool, file, place.part(), null, false, null);
            Blast.log("POOLS: a block of", file, "in", name, "part", place.part(), "is damaged and its parity agrees");
            return false;
        }
        // AIDEV-NOTE: the parities must name the very block Btrfs refused, and what they would write must be what Btrfs
        // expects where it said it: a member named elsewhere (two wrong at one byte can alias to any slot) or other
        // bytes mean the way down or the judgement is not trusted, and nothing is written.
        boolean decided = judged.finding() == StripeRepair.Finding.ONE_WRONG && judged.page() != null
            && judged.slot() == place.slot()
            && (complaint.expected() == null || StripeRepair.matchesBtrfs(judged.page(), complaint.expected()));
        if (!decided) {
            DiskPools.recordDamage(pool, file, place.part(), member, false, null);
            Blast.log("POOLS: a block of", file, "in", name, "part", place.part(), "is damaged and was not mended:",
                judged.finding());
            return false;
        }
        try {
            DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_MEND, name, "write", String.valueOf(place.part()), uuid,
                String.valueOf(place.offset()), String.valueOf(judged.slot()), digestOf(read),
                Base64.getEncoder().encodeToString(Objects.requireNonNull(judged.page())));
        } catch (IllegalStateException refused) {
            // A write the helper refused (the stripe changed meanwhile, another arm held the pool) wrote nothing: the
            // file is named damaged with the helper's reason, and the next complaint about it is mended again.
            DiskPools.recordDamage(pool, file, place.part(), member, false, refusalOf(refused));
            Blast.log("POOLS: the repair of a block of", file, "in", name, "was refused -", refusalOf(refused));
            return false;
        }
        DiskPools.recordDamage(pool, file, place.part(), member, true, null);
        Blast.log("POOLS: mended a block of", file, "in", name, "part", place.part(), "slot", judged.slot());
        return true;
    }

    /** @return the helper's own reason in a refused arm's message, bounded: never the page it was asked to write */
    static @NonNull String refusalOf(@NonNull IllegalStateException refused) {
        String message = Objects.toString(refused.getMessage(), "");
        int at = message.lastIndexOf("refused: ");
        // The arm's message is its verb, its arguments (the page among them) and then what the helper said.
        String reason = message.substring(at < 0 ? message.lastIndexOf(": ") + 2 : at + 9);
        reason = reason.strip();
        return reason.length() > 200 ? reason.substring(0, 200) : reason;
    }

    /** @return the Btrfs logical address of byte {@code offset} of the file whose extent {@code said} names */
    static @Nullable Long logicalOf(@NonNull Map<String, String> said, long offset) {
        String size = said.get("BLOCKSIZE");
        String extent = said.get("EXTENT");
        if (size == null || extent == null || !size.matches("\\d{1,9}")) {
            return null;
        }
        String[] columns = extent.trim().split("\\s+");
        if (columns.length < 2) {
            return null;
        }
        long block = Long.parseLong(size);
        long first = Long.parseLong(columns[0]);
        long physical = Long.parseLong(columns[1]);
        return (physical + offset / block - first) * block + offset % block;
    }

    /**
     * @return where logical address {@code logical} lies: through the chunk that holds it to the volume's offset, the
     *         volume's segment to one of the pool's parts, and md's left-symmetric geometry to its stripe and slot
     */
    static @NonNull Place placeOf(@NonNull String where, long logical, @NonNull List<Row> parts) {
        Map<String, StringBuilder> sections = sections(where);
        Map<String, String> values = values(sections.get("").toString());
        String[] chunk = Objects.requireNonNull(values.get("CHUNK"), "no chunk holds " + logical).trim().split("\\s+");
        long volume = Long.parseLong(chunk[2]) + logical - Long.parseLong(chunk[0]);
        long extent = Long.parseLong(text(sections, "extent").trim());
        Map<String, Long> starts = new LinkedHashMap<>();
        for (String line : text(sections, "pvs").split("\n")) {
            String[] columns = line.trim().split("\\s+");
            if (columns.length == 2) {
                starts.put(columns[0], Long.parseLong(columns[1]));
            }
        }
        String device = null;
        long onDevice = 0;
        for (String line : text(sections, "segments").split("\n")) {
            String[] columns = line.trim().split("\\s+");
            if (columns.length != 3 || !columns[0].matches("\\d+") || !columns[2].matches("/dev/[^:]+:\\d+-\\d+")) {
                continue;
            }
            long start = Long.parseLong(columns[0]);
            long size = Long.parseLong(columns[1]);
            if (start <= volume && volume < start + size) {
                device = columns[2].substring(0, columns[2].indexOf(':'));
                long first = Long.parseLong(columns[2].substring(columns[2].indexOf(':') + 1, columns[2].indexOf('-')));
                onDevice = Objects.requireNonNull(starts.get(device), "no start of " + device) + first * extent
                    + volume - start;
            }
        }
        if (device == null) {
            throw new IllegalStateException("no segment holds volume offset " + volume);
        }
        Integer number = null;
        int disks = 0;
        long chunkSize = 0;
        int layout = -1;
        for (String line : text(sections, "arrays").split("\n")) {
            String[] columns = line.trim().split("\\s+");
            if (columns.length >= 6 && columns[1].equals(device)) {
                Row part = partNumbered(parts, Integer.parseInt(columns[0]));
                if (!columns[2].equals(part.get(DiskPoolPartModel.ARRAY_UUID))) {
                    throw new IllegalStateException(device + " is no array of the pool's records");
                }
                number = Integer.parseInt(columns[0]);
                disks = Integer.parseInt(columns[3]);
                chunkSize = Long.parseLong(columns[4]);
                layout = Integer.parseInt(columns[5]);
            }
        }
        if (number == null || disks < 4 || chunkSize <= 0) {
            throw new IllegalStateException(device + " is no part of the pool");
        }
        long data = disks - 2;
        long chunkNumber = onDevice / chunkSize;
        long stripe = chunkNumber / data;
        int block = (int) (chunkNumber % data);
        long inChunk = onDevice % chunkSize / StripeRepair.PAGE * StripeRepair.PAGE;
        return new Place(number, stripe, StripeRepair.dataSlot(stripe, disks, block), stripe * chunkSize + inChunk,
            disks, layout);
    }

    /**
     * Starts what is due of a server's pools, one thing per pool and run: the weekly scrub, else the monthly check of
     * the next part, never on a pool that is not ready and healthy or while one of its parts syncs.
     *
     * @return what was started, as {@code <pool> scrub} or {@code <pool> check <part>}
     */
    public static @NonNull List<String> runDue(@NonNull Row server, @NonNull HostShell shell, @NonNull Instant now) {
        List<String> started = new ArrayList<>();
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(server.get(
                be.elevenways.hohenheim.model.HostModel.ID))) {
            String name = pool.get(DiskPoolModel.NAME);
            if (DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE)) != DiskPools.State.READY
                    || StorageHealth.ofToken(pool.get(DiskPoolModel.HEALTH)) != StorageHealth.HEALTHY) {
                continue;
            }
            List<Row> parts = DiskPools.partsOf(pool);
            if (parts.stream().anyMatch(part -> part.get(DiskPoolPartModel.SYNC) != null)) {
                continue;
            }
            try {
                if (due(pool.get(DiskPoolModel.SCRUBBED_AT), SCRUB_EVERY, now)) {
                    DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_CHECK, name, "scrub");
                    pool.set(DiskPoolModel.SCRUBBED_AT, now);
                    Models.get(DiskPoolModel.class).save(pool);
                    started.add(name + " scrub");
                    continue;
                }
                for (Row part : parts) {
                    if (Boolean.TRUE.equals(part.get(DiskPoolPartModel.BUILT))
                            && due(part.get(DiskPoolPartModel.CHECKED_AT), CHECK_EVERY, now)) {
                        DiskPools.arm(shell, PrivilegedHelper.Verb.POOL_CHECK, name, "check",
                            String.valueOf((int) part.get(DiskPoolPartModel.NUMBER)),
                            part.get(DiskPoolPartModel.ARRAY_UUID));
                        part.set(DiskPoolPartModel.CHECKED_AT, now);
                        Models.get(DiskPoolPartModel.class).save(part);
                        started.add(name + " check " + part.get(DiskPoolPartModel.NUMBER));
                        break;
                    }
                }
            } catch (IllegalStateException refused) {
                Blast.log("POOLS: a check of", name, "did not start -", refused.getMessage());
            }
        }
        return started;
    }

    /**
     * Records what a part's finished array check found that does not match its parity: once per check, on the
     * pool's row. AIDEV-NOTE: md counts, it does not say where; mending a counted mismatch needs the range halved
     * with sync_min and sync_max down to its stripes (design 2.3 G3), which is not built: the count is said.
     */
    static void recordMismatches(@NonNull Row pool, @NonNull List<Row> parts, @NonNull PoolMachine machine) {
        for (Row part : parts) {
            int number = part.get(DiskPoolPartModel.NUMBER);
            PoolMachine.Array array = machine.arrays().get(number);
            Instant checked = part.get(DiskPoolPartModel.CHECKED_AT);
            if (array == null || checked == null || array.sync() != null || array.mismatch() == null
                    || array.mismatch() <= 0) {
                continue;
            }
            boolean said = DiskPools.damageOf(pool).stream().anyMatch(block -> block.get("mismatch") != null
                && Integer.valueOf(number).equals(((Number) block.get("part")).intValue())
                && ((Number) block.get("at")).longValue() >= checked.getEpochSecond());
            if (!said) {
                DiskPools.recordMismatch(pool, number, array.mismatch());
            }
        }
    }

    private static boolean due(@Nullable Instant last, @NonNull Duration every, @NonNull Instant now) {
        return last == null || !last.plus(every).isAfter(now);
    }

    /** @return the serial of the member at kernel name {@code node} of part {@code number}, null when unknown */
    private static @Nullable String serialOf(@NonNull HostShell shell, @NonNull String name, @NonNull List<Row> parts,
                                             int number, @Nullable String node) {
        if (node == null) {
            return null;
        }
        PoolMachine machine = DiskPools.read(shell, name, DiskPools.arraysOf(parts)).machine();
        if (machine == null) {
            return null;
        }
        for (PoolMachine.Disk disk : machine.disks().values()) {
            if (disk.partitions().containsKey(node)) {
                return disk.serial();
            }
        }
        return null;
    }

    /** @return the digest the helper's write compares: each in-sync slot's page line, by slot */
    static @NonNull String digestOf(@NonNull String read) {
        Map<Integer, String> lines = new TreeMap<>();
        for (String line : read.split("\n")) {
            if (line.startsWith("PAGE_") && line.indexOf('=') > 5 && line.substring(5, line.indexOf('='))
                    .matches("\\d{1,3}")) {
                lines.put(Integer.parseInt(line.substring(5, line.indexOf('='))), line.trim());
            }
        }
        StringBuilder text = new StringBuilder();
        lines.values().forEach(line -> text.append(line).append('\n'));
        return DigestAlgorithm.SHA_256.hex(text.toString().getBytes(StandardCharsets.US_ASCII));
    }

    private static @NonNull Row partNumbered(@NonNull List<Row> parts, int number) {
        for (Row part : parts) {
            if ((int) part.get(DiskPoolPartModel.NUMBER) == number) {
                return part;
            }
        }
        throw new IllegalStateException("the pool has no part " + number);
    }

    private static @NonNull Map<String, String> values(@NonNull String text) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            int equals = line.indexOf('=');
            if (equals > 0) {
                values.putIfAbsent(line.substring(0, equals).trim(), line.substring(equals + 1).trim());
            }
        }
        return values;
    }

    /** @return the text before the first marker under "", and after each {@code @@<name>} line under its name */
    private static @NonNull Map<String, StringBuilder> sections(@NonNull String text) {
        Map<String, StringBuilder> sections = new LinkedHashMap<>();
        StringBuilder current = new StringBuilder();
        sections.put("", current);
        for (String line : text.split("\n")) {
            if (line.startsWith("@@") && !line.contains(" ")) {
                current = sections.computeIfAbsent(line.substring(2).trim(), unused -> new StringBuilder());
            } else {
                current.append(line).append('\n');
            }
        }
        return sections;
    }

    private static @NonNull String text(@NonNull Map<String, StringBuilder> sections, @NonNull String name) {
        StringBuilder section = sections.get(name);
        return section == null ? "" : section.toString();
    }
}
