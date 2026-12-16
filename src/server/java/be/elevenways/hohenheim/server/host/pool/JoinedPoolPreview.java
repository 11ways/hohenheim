package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * A pool of drives as they are judged before anything is touched: every drive asked as its row and pool-join's read
 * say it, with its own refusals, and what a pool of the drives taken would hold. THE one judgement of a reading: the
 * tool's preview sentences, the making and the make page's regions all say what this holds.
 *
 * AIDEV-NOTE: the refusals keep the order the tool has always said them in: the name, no drive, each drive's row in the
 * order asked, the helper, each drive read, the groups another folder holds. A drive asked but not taken (unticked on
 * the make page) keeps its own refusals on its candidate and adds none to the pool's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class JoinedPoolPreview {

    /**
     * One drive asked.
     *
     * @param bay       where it was last seen in words (HostDrives.placeOf); null for nowhere known
     * @param diskBytes the size of the whole drive, null where it was not read
     * @param label     its filesystem's label, null for none or not read
     * @param usedBytes what its filesystem holds, null where it holds none that was read
     * @param refusals  why it cannot be taken, empty when it can
     * @param taken     whether the pool takes it
     */
    public record Candidate(@NonNull String serial, @Nullable Microcopy bay, @Nullable Long diskBytes,
                            @Nullable String label, @Nullable Long usedBytes, @NonNull List<Microcopy> refusals,
                            boolean taken) {

        /** @return whether it cannot be taken */
        public boolean refused() {
            return !this.refusals.isEmpty();
        }
    }

    /**
     * One top folder of the drives taken, however many of them hold it.
     *
     * @param bytes    what it holds on every drive taken, as the read's walk summed it
     * @param by       who writes it, as a sentence says it
     * @param byAlone  who writes it, as a cell of its own says it
     */
    public record Folder(@NonNull String name, long bytes, @NonNull Microcopy by, @NonNull Microcopy byAlone) {
    }

    private final List<Candidate> candidates;
    private final List<Microcopy> refusals;
    private final List<JoinedPoolType.Drive> taken;
    private final long conflicts;
    private final @Nullable Integer group;
    private final List<Integer> inner;
    private final List<Integer> owning;
    private final List<Folder> folders;

    private JoinedPoolPreview(@NonNull List<Candidate> candidates, @NonNull List<Microcopy> refusals,
                              @NonNull List<JoinedPoolType.Drive> taken, long conflicts, @Nullable Integer group,
                              @NonNull List<Integer> inner, @NonNull List<Integer> owning,
                              @NonNull List<Folder> folders) {
        this.candidates = List.copyOf(candidates);
        this.refusals = List.copyOf(refusals);
        this.taken = List.copyOf(taken);
        this.conflicts = conflicts;
        this.group = group;
        this.inner = List.copyOf(inner);
        this.owning = List.copyOf(owning);
        this.folders = List.copyOf(folders);
    }

    /**
     * @return the drives of {@code asked} the helper may read: each named once, known on the server now, allowed for a
     *         pool at install and in no pool yet
     */
    static @NonNull List<String> readable(@NonNull Row server, @NonNull List<String> asked) {
        Map<String, Row> rows = DiskPools.driveRows(server.get(HostModel.ID));
        Set<String> seen = new LinkedHashSet<>();
        List<String> readable = new ArrayList<>();
        for (String serial : asked) {
            if (rowRefusal(server, serial, rows.get(serial), !seen.add(serial)) == null) {
                readable.add(serial);
            }
        }
        return readable;
    }

    /** @return why a drive's row keeps it out of a pool, null when it may be read */
    private static @Nullable Microcopy rowRefusal(@NonNull Row server, @NonNull String serial, @Nullable Row row,
                                                  boolean twice) {
        if (twice) {
            return DiskPools.words("pool_drive_twice").withArg("serial", serial);
        }
        return switch (row == null ? Barred.GONE : barred(row)) {
            case GONE -> DiskPools.words("pool_drive_unknown").withArg("serial", serial)
                .withArg("server", DiskPools.nameOf(server));
            case NOT_ALLOWED -> DiskPools.words("pool_drive_not_allowed").withArg("serial", serial);
            case POOLED -> {
                Row other = Models.get(DiskPoolModel.class).findById(row.get(HostDriveModel.POOL_ID));
                yield DiskPools.words("pool_join_drive_pooled").withArg("serial", serial)
                    .withArg("pool", other == null ? "-" : other.get(DiskPoolModel.NAME));
            }
            case null -> null;
        };
    }

    /** Why a drive's row keeps it out of a new pool. */
    enum Barred {
        /** It is not on the server now. */
        GONE,
        /** It was not allowed for a pool at install. */
        NOT_ALLOWED,
        /** It is in a pool already. */
        POOLED
    }

    /** @return why a drive's row keeps it out of a new pool, null when a pool may take it: THE rule of a candidate */
    static @Nullable Barred barred(@NonNull Row drive) {
        if (drive.get(HostDriveModel.MISSING_SINCE) != null) {
            return Barred.GONE;
        }
        if (!Boolean.TRUE.equals(drive.get(HostDriveModel.POOL_ALLOWED))) {
            return Barred.NOT_ALLOWED;
        }
        return drive.get(HostDriveModel.POOL_ID) != null ? Barred.POOLED : null;
    }

    /**
     * One reason a drive cannot be taken.
     *
     * @param sentence as the tool says it among the pool's refusals, naming the drive
     * @param row      as the drive's own row says it, under its serial
     */
    private record Said(@NonNull Microcopy sentence, @NonNull Microcopy row) {

        /** @return a reason whose row says it as the tool does, after "Refused:" */
        static @NonNull Said plain(@NonNull Microcopy sentence) {
            return new Said(sentence, DiskPools.words("pool_join_row_refused").withArg("words", sentence));
        }
    }

    /** @return why a drive read cannot join a pool, in the order the tool says them; empty when it can */
    private static @NonNull List<Said> readRefusals(JoinedPoolType.@NonNull Drive drive) {
        if (!"btrfs".equals(drive.type)) {
            String key = "-".equals(drive.type) ? "pool_join_no_filesystem" : "pool_join_not_btrfs";
            return List.of(new Said(DiskPools.words(key).withArg("serial", drive.serial).withArg("type", drive.type),
                DiskPools.words(key + "_row").withArg("type", drive.type)));
        }
        List<Said> refused = new ArrayList<>();
        if (!drive.snapshots.isEmpty()) {
            refused.add(new Said(DiskPools.words("pool_join_snapshots").withArg("serial", drive.serial)
                .withArg("count", drive.snapshots.size()).withArg("names", String.join(", ", drive.snapshots)),
                DiskPools.words("pool_join_snapshots_row").withArg("count", drive.snapshots.size())
                    .withArg("names", literals(drive.snapshots))));
        }
        if (!drive.subvolumes.isEmpty()) {
            refused.add(new Said(DiskPools.words("pool_join_subvolumes").withArg("serial", drive.serial)
                .withArg("count", drive.subvolumes.size()).withArg("names", String.join(", ", drive.subvolumes)),
                DiskPools.words("pool_join_subvolumes_row").withArg("count", drive.subvolumes.size())
                    .withArg("names", literals(drive.subvolumes))));
        }
        for (JoinedPoolType.Top top : drive.tops) {
            if (top.name().equals("shared")) {
                refused.add(new Said(DiskPools.words("pool_join_shared_top").withArg("serial", drive.serial),
                    DiskPools.words("pool_join_shared_top_row")));
            }
        }
        return refused;
    }

    /** @return names as one list in the reader's words, each never translated */
    private static @NonNull Microcopy literals(@NonNull Collection<String> names) {
        return Microcopy.list(names.stream().map(Microcopy::literal).toList());
    }

    /**
     * Judges the drives asked from the server's rows and a reading of them, nothing touched.
     *
     * @param name    the pool's name, judged too; null where none is asked yet (the make page before its name)
     * @param asked   every drive asked, in the join's order
     * @param ticked  the drives of them the pool takes, a refused one left out; null to take every one asked, each
     *                refusal then the pool's
     * @param reading what pool-join read of the readable ones, null where it did not answer
     * @param unread  why it did not answer, null where it did or was not asked
     * @return the judgement
     */
    static @NonNull JoinedPoolPreview of(@NonNull Row server, @Nullable String name, @NonNull List<String> asked,
                                         @Nullable Collection<String> ticked, JoinedPoolType.@Nullable Reading reading,
                                         @Nullable Microcopy unread) {
        int serverId = server.get(HostModel.ID);
        List<Microcopy> refusals = new ArrayList<>();
        if (name != null) {
            refusals.addAll(DiskPools.nameRefusals(server, name));
            if (refusals.isEmpty() && Models.get(SharedFolderModel.class).findNamed(serverId, name) != null) {
                refusals.add(DiskPools.words("pool_join_folder_taken").withArg("name", name));
            }
        }
        Map<String, List<Microcopy>> refused = new LinkedHashMap<>();
        Map<String, Row> rows = DiskPools.driveRows(serverId);
        Set<String> seen = new LinkedHashSet<>();
        List<Microcopy> rowRefusals = new ArrayList<>();
        for (String serial : asked) {
            Microcopy row = rowRefusal(server, serial, rows.get(serial), !seen.add(serial));
            if (row != null) {
                refused.computeIfAbsent(serial, any -> new ArrayList<>()).add(Said.plain(row).row());
                if (ticked == null) {
                    rowRefusals.add(row);
                }
            }
        }
        List<Microcopy> readRefusals = new ArrayList<>();
        List<JoinedPoolType.Drive> read = reading == null ? List.of() : reading.drives();
        for (JoinedPoolType.Drive drive : read) {
            for (Said said : readRefusals(drive)) {
                refused.computeIfAbsent(drive.serial, any -> new ArrayList<>()).add(said.row());
                if (ticked == null) {
                    readRefusals.add(said.sentence());
                }
            }
        }
        // Taken: every drive asked, or the ticked ones the page offers (read, not refused).
        Set<String> takenSerials = new LinkedHashSet<>();
        for (String serial : seen) {
            if (ticked == null || ticked.contains(serial) && !refused.containsKey(serial)
                    && reading != null && reading.drive(serial) != null) {
                takenSerials.add(serial);
            }
        }
        if (takenSerials.isEmpty()) {
            refusals.add(DiskPools.words("pool_join_no_drives"));
        }
        refusals.addAll(rowRefusals);
        if (unread != null) {
            refusals.add(unread);
        }
        refusals.addAll(readRefusals);
        List<JoinedPoolType.Drive> taken = new ArrayList<>();
        for (JoinedPoolType.Drive drive : read) {
            if (takenSerials.contains(drive.serial)) {
                taken.add(drive);
            }
        }
        Set<Integer> window = new TreeSet<>();
        Set<Integer> owning = new TreeSet<>();
        Map<String, JoinedPoolType.Top> tops = new LinkedHashMap<>();
        Map<String, Long> bytes = new LinkedHashMap<>();
        for (JoinedPoolType.Drive drive : taken) {
            if (!"btrfs".equals(drive.type)) {
                continue;
            }
            for (JoinedPoolType.Top top : drive.tops) {
                if (inWindow(top.gid())) {
                    window.add(top.gid());
                    owning.add(top.gid());
                }
                if (inWindow(top.uid())) {
                    owning.add(top.uid());
                }
                tops.putIfAbsent(top.name(), top);
                bytes.merge(top.name(), drive.topBytes.getOrDefault(top.name(), 0L), Long::sum);
            }
        }
        for (Row folder : Models.get(SharedFolderModel.class).findOnServer(serverId)) {
            Set<Integer> held = new TreeSet<>(JoinedPoolType.innerGroupsOf(folder));
            if (folder.get(SharedFolderModel.GROUP_ID) != null) {
                held.add(folder.get(SharedFolderModel.GROUP_ID));
            }
            for (int group : window) {
                if (held.contains(group)) {
                    refusals.add(DiskPools.words("pool_join_group_held").withArg("group", String.valueOf(group))
                        .withArg("folder", folder.get(SharedFolderModel.NAME)));
                }
            }
        }
        List<Candidate> candidates = new ArrayList<>();
        for (String serial : seen) {
            JoinedPoolType.Drive drive = reading == null ? null : reading.drive(serial);
            boolean btrfs = drive != null && "btrfs".equals(drive.type);
            candidates.add(new Candidate(serial, HostDrives.placeOf(rows.get(serial)),
                drive == null ? null : drive.size, drive == null ? null : drive.label,
                btrfs ? drive.used : null, List.copyOf(refused.getOrDefault(serial, List.of())),
                takenSerials.contains(serial)));
        }
        List<Folder> folders = new ArrayList<>();
        tops.values().forEach(top -> folders.add(new Folder(top.name(), bytes.getOrDefault(top.name(), 0L),
            top.writtenBy(), top.writtenByAlone())));
        // Largest first, as board FO184 screen 2 lists them; by name where two hold as much.
        folders.sort(Comparator.comparingLong(Folder::bytes).reversed().thenComparing(Folder::name));
        List<Integer> inner = new ArrayList<>(window);
        Integer group = inner.isEmpty() ? null : inner.removeFirst();
        long conflicts = reading == null ? 0 : reading.conflictsAmong(takenSerials);
        return new JoinedPoolPreview(candidates, refusals, taken, conflicts, group, inner, List.copyOf(owning),
            folders);
    }

    /** @return whether a number lies in the shared window, the numbers a shared folder's group is one of */
    private static boolean inWindow(int number) {
        return number >= PrivilegedHelper.SHARED_GROUP_FIRST && number <= PrivilegedHelper.SHARED_GROUP_LAST;
    }

    /** @return every drive asked, in the order asked */
    public @NonNull List<Candidate> candidates() {
        return this.candidates;
    }

    /** @return every reason the pool is not made, empty when it is */
    public @NonNull List<Microcopy> refusals() {
        return this.refusals;
    }

    /** @return the drives taken as read, in the join's order */
    @NonNull List<JoinedPoolType.Drive> taken() {
        return this.taken;
    }

    /** @return how many drives the pool takes */
    public int count() {
        return this.taken.size();
    }

    /** @return the room of the filesystems taken */
    public long sizeBytes() {
        return this.taken.stream().mapToLong(drive -> drive.fsSize).sum();
    }

    /** @return what the filesystems taken hold */
    public long usedBytes() {
        return this.taken.stream().mapToLong(drive -> drive.used).sum();
    }

    /** @return what is free on them, never below nothing */
    public long freeBytes() {
        return Math.max(0, this.sizeBytes() - this.usedBytes());
    }

    /** @return the paths on two of the drives taken with other content */
    public long conflicts() {
        return this.conflicts;
    }

    /** @return the files beside the top folders of the drives taken */
    public int loose() {
        return this.taken.stream().mapToInt(drive -> drive.loose).sum();
    }

    /** @return the names of those files the read named, the first of each drive */
    public @NonNull List<String> looseNames() {
        List<String> named = new ArrayList<>();
        this.taken.forEach(drive -> named.addAll(drive.looseNames));
        return named;
    }

    /** @return the folder's own group: the lowest of the shared window its top folders carry, null for none */
    public @Nullable Integer group() {
        return this.group;
    }

    /** @return the other numbers of the window they carry, its inner groups */
    public @NonNull List<Integer> inner() {
        return this.inner;
    }

    /**
     * @return every number of the shared window owning a top folder, as its user or its group: the machine's helper
     *         never hands one of them out to a folder on the pool (volume-group, since 41)
     */
    public @NonNull List<Integer> owning() {
        return this.owning;
    }

    /** @return the top folders of the drives taken, each once, the largest first */
    public @NonNull List<Folder> folders() {
        return this.folders;
    }
}
