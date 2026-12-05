package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.zenit.common.Zenit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * What a server's machine holds of one disk pool, as the helper's {@code pool-read} printed it: its disks by serial,
 * its arrays with their members by serial, the write journals, the volume group and the filesystem.
 *
 * AIDEV-NOTE: the shapes parsed are util-linux {@code lsblk -J -b} (2.33 and later print numbers as JSON numbers),
 * {@code mdadm --detail --export} for the array's level, md's own sysfs for its members ({@code
 * MEMBER_<node>=<slot> <state flags>}, as pool-read prints them), LVM's {@code --noheadings --units b --nosuffix}
 * columns and {@code blkid -o export}; the drill DiskPoolLiveTest reads them from Debian 13's tools.
 *
 * @param disks      every whole disk with a serial, by serial
 * @param arrays     the pool's arrays by part number
 * @param fastSize   the size of the fast volume group, null when none was named or it is not there
 * @param fastFree   what is free in it
 * @param journals   the pool's journal volumes on it, by name, with their size
 * @param groupSize  the size of the pool's volume group, null when there is none
 * @param groupFree  what is free in it
 * @param segments   the pool's volume's segments, one line each: volume, start, size, devices
 * @param filesystem the type on the pool's volume, null for none or no volume
 * @param label      its label
 * @param mount      where it is mounted, null for nowhere
 * @param foreign    every array or partition that carries one of the pool's array names under a UUID its records
 *                   do not hold: {@code hoh-<pool>-p<part> (<uuid>) on <device>}
 * @param filesystemMin the least size the mounted filesystem may shrink to (Btrfs's own answer), null when unmounted
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record PoolMachine(@NonNull Map<String, Disk> disks, @NonNull Map<Integer, Array> arrays,
                          @Nullable Long fastSize, @Nullable Long fastFree, @NonNull Map<String, Long> journals,
                          @Nullable Long groupSize, @Nullable Long groupFree, @NonNull List<String> segments,
                          @Nullable String filesystem, @Nullable String label, @Nullable String mount,
                          @NonNull List<String> foreign, @Nullable Long filesystemMin) {

    /**
     * One whole disk.
     *
     * @param serial     its serial
     * @param node       where the kernel put it now
     * @param sizeBytes  its size
     * @param partitions its partitions' labels by kernel name
     */
    public record Disk(@NonNull String serial, @NonNull String node, long sizeBytes,
                       @NonNull Map<String, String> partitions) {
    }

    /**
     * One array of the pool.
     *
     * @param name     {@code hoh-<pool>-p<number>}
     * @param level    its RAID level ({@code raid6})
     * @param members  the serials of its members' disks in slot order, a member being rebuilt included and the target
     *                 of a copy not yet (it joins once the copy is done); one whose disk is gone keeps its kernel name
     * @param journal  whether it has a write journal
     * @param state    md's array state ({@code clean}, {@code active}, {@code read-auto})
     * @param degraded how many members md counts it short of (a member being rebuilt still counts)
     * @param sync     what md does on it ({@code idle}, {@code resync}), with its progress when it does something
     * @param faulty   the serials (or kernel names) of the members md marked faulty and still lists
     * @param pvSize   its size as a physical volume of LVM, null when it is none
     * @param pvUsed   what of that the pool's volume uses, null when it is none
     * @param mismatch what md's last array check counted that did not match its parity, in sectors; null unread
     */
    public record Array(@NonNull String name, @Nullable String level, @NonNull List<String> members, boolean journal,
                        @Nullable String state, int degraded, @Nullable String sync, @NonNull List<String> faulty,
                        @Nullable Long pvSize, @Nullable Long pvUsed, @Nullable Long mismatch) {
    }

    /** The prefix of the lines pool-read prints per member of an array: {@code MEMBER_<node>=<slot> <state>}. */
    private static final String MEMBER = "MEMBER_";

    /** @return what the machine holds of the pool, as {@code output} prints it */
    public static @NonNull PoolMachine parse(@NonNull String output) {
        Map<String, StringBuilder> parts = new LinkedHashMap<>();
        StringBuilder part = null;
        for (String line : output.split("\n")) {
            if (line.startsWith("@@") && !line.startsWith("@@array ") && !line.contains(" ")) {
                part = parts.computeIfAbsent(line.substring(2).trim(), unused -> new StringBuilder());
            } else if (part != null) {
                part.append(line).append('\n');
            }
        }
        Map<String, Disk> disks = new LinkedHashMap<>();
        Map<String, String> serialOf = new LinkedHashMap<>();
        disks(text(parts, "disks"), disks, serialOf);
        Map<Integer, Array> arrays = arrays(text(parts, "md"), serialOf);
        long[] fast = group(text(parts, "fast"));
        long[] group = group(text(parts, "vg"));
        Map<String, Long> journals = new TreeMap<>();
        for (String line : text(parts, "journals").split("\n")) {
            String[] columns = line.trim().split("\\s+");
            if (columns.length == 2 && columns[1].matches("\\d{1,19}")) {
                journals.put(columns[0], Long.parseLong(columns[1]));
            }
        }
        List<String> segments = new ArrayList<>();
        for (String line : text(parts, "segments").split("\n")) {
            if (!line.isBlank()) {
                segments.add(line.trim().replaceAll("\\s+", " "));
            }
        }
        Map<String, String> fs = exported(text(parts, "fs"));
        String mount = null;
        for (String line : text(parts, "mount").split("\n")) {
            String[] columns = line.trim().split(" ");
            if (columns.length >= 1 && !columns[0].isEmpty()) {
                mount = columns[0];
            }
        }
        List<String> foreign = new ArrayList<>();
        for (String line : text(parts, "foreign").split("\n")) {
            String[] columns = line.trim().split("\\s+");
            if (columns.length == 3 && columns[0].matches("\\d{1,3}")) {
                foreign.add("p" + columns[0] + " (" + columns[1] + ") on " + columns[2]);
            }
        }
        String fsMin = text(parts, "fsmin").trim();
        return new PoolMachine(disks, arrays, fast == null ? null : fast[0], fast == null ? null : fast[1], journals,
            group == null ? null : group[0], group == null ? null : group[1], List.copyOf(segments), fs.get("TYPE"),
            fs.get("LABEL"), mount, List.copyOf(foreign), fsMin.matches("\\d{1,19}") ? Long.parseLong(fsMin) : null);
    }

    /** @return whether the pool's filesystem is Btrfs and mounted */
    public boolean mounted() {
        return "btrfs".equals(this.filesystem) && this.mount != null;
    }

    private static void disks(@NonNull String json, @NonNull Map<String, Disk> disks,
                              @NonNull Map<String, String> serialOf) {
        Object document;
        try {
            document = json.isBlank() ? null : Zenit.DRY.parseJsonTree(json);
        } catch (RuntimeException unreadable) {
            return;
        }
        if (!(document instanceof Map<?, ?> tree) || !(tree.get("blockdevices") instanceof List<?> devices)) {
            return;
        }
        for (Object entry : devices) {
            if (!(entry instanceof Map<?, ?> disk) || !"disk".equals(string(disk.get("type")))) {
                continue;
            }
            String serial = string(disk.get("serial"));
            String node = string(disk.get("name"));
            if (serial == null || node == null) {
                continue;
            }
            Map<String, String> partitions = new LinkedHashMap<>();
            if (disk.get("children") instanceof List<?> children) {
                for (Object child : children) {
                    if (child instanceof Map<?, ?> partition && "part".equals(string(partition.get("type")))
                            && string(partition.get("name")) instanceof String name) {
                        partitions.put(name, String.valueOf(partition.get("partlabel") == null ? ""
                            : partition.get("partlabel")));
                        serialOf.put(name, serial);
                    }
                }
            }
            Object size = disk.get("size");
            disks.put(serial, new Disk(serial, node, size instanceof Number number ? number.longValue()
                : size != null && String.valueOf(size).matches("\\d{1,19}") ? Long.parseLong(String.valueOf(size))
                    : 0, Map.copyOf(partitions)));
        }
    }

    private static @NonNull Map<Integer, Array> arrays(@NonNull String text, @NonNull Map<String, String> serialOf) {
        Map<Integer, Array> arrays = new TreeMap<>();
        String name = null;
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : (text + "@@array\n").split("\n")) {
            if (line.startsWith("@@array")) {
                if (name != null) {
                    Array array = array(name, values, serialOf);
                    int at = name.lastIndexOf("-p");
                    if (at > 0 && name.substring(at + 2).matches("\\d{1,3}")) {
                        arrays.put(Integer.parseInt(name.substring(at + 2)), array);
                    }
                }
                name = line.length() > "@@array ".length() ? line.substring("@@array ".length()).trim() : null;
                values = new LinkedHashMap<>();
            } else {
                int equals = line.indexOf('=');
                if (equals > 0) {
                    values.put(line.substring(0, equals), line.substring(equals + 1).trim());
                }
            }
        }
        return arrays;
    }

    private static @NonNull Array array(@NonNull String name, @NonNull Map<String, String> values,
                                        @NonNull Map<String, String> serialOf) {
        Map<Integer, String> bySlot = new TreeMap<>();
        List<String> faulty = new ArrayList<>();
        boolean journal = false;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            if (!entry.getKey().startsWith(MEMBER)) {
                continue;
            }
            // AIDEV-NOTE: md's own sysfs, never mdadm's export: the export calls a faulty member and a journal
            // "spare", gives a copy's target its source's role, and leaves out a member whose disk is gone.
            String node = entry.getKey().substring(MEMBER.length());
            String[] columns = entry.getValue().split(" ", 2);
            Set<String> flags = Set.of(columns.length > 1 ? columns[1].split(",") : new String[0]);
            if ("journal".equals(columns[0]) || flags.contains("journal")) {
                journal = true;
            } else if (flags.contains("faulty")) {
                faulty.add(serialOf.getOrDefault(node, node));
            } else if (columns[0].matches("\\d{1,3}") && !flags.contains("replacement")) {
                bySlot.put(Integer.parseInt(columns[0]), serialOf.getOrDefault(node, node));
            }
        }
        String degraded = values.get("DEGRADED");
        String action = values.get("SYNC_ACTION");
        String completed = values.get("SYNC_COMPLETED");
        String sync = action == null || action.isEmpty() || "idle".equals(action) ? null
            : completed == null || completed.isEmpty() || "none".equals(completed) ? action
                : action + " " + completed;
        return new Array(name, values.get("MD_LEVEL"), List.copyOf(bySlot.values()),
            journal || "journal".equals(values.get("CONSISTENCY")),
            values.get("ARRAY_STATE"), degraded != null && degraded.matches("\\d{1,3}") ? Integer.parseInt(degraded)
                : 0, sync, List.copyOf(faulty), bytes(values.get("PV_SIZE")), bytes(values.get("PV_USED")),
            bytes(values.get("MISMATCH")));
    }

    private static @Nullable Long bytes(@Nullable String value) {
        return value != null && value.matches("\\d{1,19}") ? Long.parseLong(value) : null;
    }

    /** @return the size and free bytes of the one group a {@code vgs} line names, null for none */
    private static long @Nullable [] group(@NonNull String text) {
        for (String line : text.split("\n")) {
            String[] columns = line.trim().split("\\s+");
            if (columns.length == 3 && columns[1].matches("\\d{1,19}") && columns[2].matches("\\d{1,19}")) {
                return new long[] {Long.parseLong(columns[1]), Long.parseLong(columns[2])};
            }
        }
        return null;
    }

    private static @NonNull Map<String, String> exported(@NonNull String text) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            int equals = line.indexOf('=');
            if (equals > 0) {
                values.put(line.substring(0, equals).trim(), line.substring(equals + 1).trim());
            }
        }
        return values;
    }

    private static @NonNull String text(@NonNull Map<String, StringBuilder> parts, @NonNull String name) {
        StringBuilder part = parts.get(name);
        return part == null ? "" : part.toString();
    }

    private static @Nullable String string(@Nullable Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
