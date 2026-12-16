package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * A pool of drives as it is, as its recorded rows say it: open, closed or open without a drive, each drive where it
 * is, the paths on two drives and the folders on its place. THE one reading of those rows: the server's read lines,
 * its attention item and its page all say what this holds.
 *
 * AIDEV-NOTE: built from rows only, never from the machine: the truth of each fact is what the last look recorded
 * (JoinedPoolType.observe). A drive away that was not lost in use was away when the pool was closed (a start, a
 * restart): its alert says nothing of the last seconds.
 *
 * @param pool      the pool's row
 * @param type      its type, null for a token this build does not know
 * @param openness  open, closed or open without a drive; null while it is made or taken apart
 * @param drives    its drives in the join's order
 * @param conflicts the paths on two drives with other content, as last counted
 * @param folders   the shared folders on its place
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record DiskPoolState(@NonNull Row pool, @Nullable DiskPoolType type, @Nullable Openness openness,
                            @NonNull List<Drive> drives, long conflicts, @NonNull List<Row> folders) {

    /** Whether the pool's place shows its files. */
    public enum Openness {
        /** Joined with every drive. */
        OPEN,
        /** Not joined: a drive is away and its apps wait. */
        CLOSED,
        /** Joined without a drive its operator left out. */
        OPEN_WITHOUT
    }

    /** Where one drive of the pool is. */
    public enum Presence {
        /** There, in the join. */
        THERE,
        /** Away while it is one of the join's: the pool is closed by it. */
        AWAY,
        /** Left out by "Open without it": the pool is open without it. */
        LEFT_OUT
    }

    /**
     * One drive of the pool.
     *
     * @param bay          the bay it was last seen in, its controller port where no slot is known; null for neither
     * @param loose        the files beside its top folders
     * @param outside      the folders at its root beside the pool's own when it was last read mounted: their files
     *                     show in no folder of the pool
     * @param checkedAt    when its last check that read every file ended, null for never
     * @param awaySince    since when it is away, null while it is there
     * @param leftOutAt    when the pool was opened without it, null while it is not left out
     * @param backAt       when it joined again after being left out, null for never
     * @param lostInUse    whether it went away while the pool was open, rather than being away at its start
     * @param check        where its last check stands (DiskPoolMemberModel's CHECK_ tokens), null for never
     * @param checkStarted when its last check started, null for never
     * @param checkPercent how much of it the running check had read when last followed, null for none
     * @param found        what its last check that read every file found, null for none
     * @param errorsSince  the errors its filesystem's counters counted since its last check (since ever, before one),
     *                     as the server's storage was last read
     */
    public record Drive(int number, @NonNull String serial, @Nullable String label, @Nullable String bay,
                        long sizeBytes, long usedBytes, int loose, int outside, @Nullable Instant checkedAt,
                        @NonNull Presence presence, @Nullable Instant awaySince, @Nullable Instant leftOutAt,
                        @Nullable Instant backAt, boolean lostInUse, @Nullable String check,
                        @Nullable Instant checkStarted, @Nullable Integer checkPercent,
                        JoinedPoolChecks.@Nullable Found found, long errorsSince) {

        /** @return a member's row as the drive it is, its bay read off the server's drives by serial */
        static @NonNull Drive of(@NonNull Row member, @NonNull Map<String, Row> drives) {
            String serial = member.get(DiskPoolMemberModel.SERIAL);
            Instant away = member.get(DiskPoolMemberModel.AWAY_SINCE);
            Presence presence = !DiskPoolMemberModel.STATE_IN.equals(member.get(DiskPoolMemberModel.STATE))
                ? Presence.LEFT_OUT : away == null ? Presence.THERE : Presence.AWAY;
            Long read = member.get(DiskPoolMemberModel.ERRORS_READ);
            Long counted = member.get(DiskPoolMemberModel.ERRORS_COUNTED);
            return new Drive(Objects.requireNonNullElse(member.get(DiskPoolMemberModel.NUMBER), 0), serial,
                member.get(DiskPoolMemberModel.LABEL),
                bayOf(drives.get(serial)), Objects.requireNonNullElse(member.get(DiskPoolMemberModel.SIZE_BYTES), 0L),
                Objects.requireNonNullElse(member.get(DiskPoolMemberModel.USED_BYTES), 0L),
                Objects.requireNonNullElse(member.get(DiskPoolMemberModel.LOOSE), 0),
                Objects.requireNonNullElse(member.get(DiskPoolMemberModel.OUTSIDE), 0),
                member.get(DiskPoolMemberModel.CHECKED_AT), presence, away,
                member.get(DiskPoolMemberModel.LEFT_OUT_AT), member.get(DiskPoolMemberModel.BACK_AT),
                member.get(DiskPoolMemberModel.LOST_AT) != null, member.get(DiskPoolMemberModel.CHECK_STATE),
                member.get(DiskPoolMemberModel.CHECK_STARTED_AT), member.get(DiskPoolMemberModel.CHECK_PERCENT),
                JoinedPoolChecks.Found.of(member.get(DiskPoolMemberModel.CHECK_FOUND)),
                read == null ? 0 : Math.max(0, read - Objects.requireNonNullElse(counted, 0L)));
        }

        /** @return whether its last check found a damaged file or block */
        public boolean damaged() {
            return this.found != null && this.found.damage();
        }

        /** @return whether a check of it runs now */
        public boolean checking() {
            return DiskPoolMemberModel.CHECK_RUNNING.equals(this.check);
        }
    }

    /** @return the pool as its rows hold it */
    public static @NonNull DiskPoolState of(@NonNull Row pool, DiskPools.@NonNull Recorded recorded) {
        DiskPoolType type = DiskPoolTypes.of(pool);
        List<Drive> drives = new ArrayList<>();
        for (Row member : recorded.members()) {
            drives.add(Drive.of(member, recorded.drives()));
        }
        Openness openness = switch (DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE))) {
            case READY -> drives.stream().anyMatch(drive -> drive.presence() == Presence.LEFT_OUT)
                ? Openness.OPEN_WITHOUT : Openness.OPEN;
            case NOT_MOUNTED -> Openness.CLOSED;
            case MAKING, TAKING_APART -> null;
            case null -> null;
        };
        return new DiskPoolState(pool, type, openness, List.copyOf(drives),
            Objects.requireNonNullElse(pool.get(DiskPoolModel.CONFLICTS), 0L), List.copyOf(recorded.folders()));
    }

    /** @return the pool's name, never translated */
    public @NonNull String name() {
        return this.pool.get(DiskPoolModel.NAME);
    }

    /** @return where the pool is joined on its server */
    public @NonNull String mount() {
        return this.pool.get(DiskPoolModel.MOUNT_POINT);
    }

    /** @return the drives in a state, in the join's order */
    public @NonNull List<Drive> drives(@NonNull Presence presence) {
        return this.drives.stream().filter(drive -> drive.presence() == presence).toList();
    }

    /** @return the drives in the pool whose last check found damage, in the join's order; a drive left out says none */
    public @NonNull List<Drive> damaged() {
        return this.drives.stream().filter(drive -> drive.presence() != Presence.LEFT_OUT && drive.damaged()).toList();
    }

    /** @return the drives whose filesystem counted errors since their last check, in the join's order */
    public @NonNull List<Drive> counting() {
        return this.drives.stream().filter(drive -> drive.errorsSince() > 0).toList();
    }

    /** @return whether a check of any of its drives ever read every file */
    public boolean checked() {
        return this.drives.stream().anyMatch(drive -> drive.checkedAt() != null);
    }

    /** @return the drives that joined again after being left out, at or after {@code since} */
    public @NonNull List<Drive> backSince(@NonNull Instant since) {
        return this.drives.stream().filter(drive -> drive.backAt() != null && drive.backAt().isAfter(since))
            .toList();
    }

    /** @return the drives that joined again lately, as the pool's health still says it */
    public @NonNull List<Drive> back() {
        return this.backSince(Now.instant().minus(JoinedPoolType.BACK_SAID));
    }

    /** @return the files beside the top folders of every drive */
    public int loose() {
        return this.drives.stream().mapToInt(Drive::loose).sum();
    }

    /** @return the room of the drives whose files show now, or of every drive */
    public long sizeBytes(boolean shownOnly) {
        return this.drives.stream().filter(drive -> !shownOnly || drive.presence() == Presence.THERE)
            .mapToLong(Drive::sizeBytes).sum();
    }

    /** @return the files of the drives whose files show now, or of every drive */
    public long usedBytes(boolean shownOnly) {
        return this.drives.stream().filter(drive -> !shownOnly || drive.presence() == Presence.THERE)
            .mapToLong(Drive::usedBytes).sum();
    }

    /**
     * @return the apps the pool's folders are given to, by name in their order, each once: they wait while it is
     *         closed; two queries however many folders
     */
    public @NonNull List<String> apps() {
        List<Integer> folderIds = this.folders.stream().map(folder -> (Integer) folder.get(SharedFolderModel.ID))
            .toList();
        if (folderIds.isEmpty()) {
            return List.of();
        }
        List<Integer> appIds = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).find()
                .where(SharedFolderUseModel.FOLDER_ID.in(folderIds))
                .where(SharedFolderUseModel.TAKEN_AWAY_AT.isNull()).all()) {
            appIds.add(use.get(SharedFolderUseModel.INSTANCE_ID));
        }
        if (appIds.isEmpty()) {
            return List.of();
        }
        TreeSet<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(appIds)).all()) {
            names.add(InstanceModel.nameOf(app));
        }
        return List.copyOf(names);
    }

    /**
     * @return the pool of a server as its rows hold it now: its members, the shared folders on its place and the
     *         server's drives read for it alone; a pool whose server row is gone holds no folders
     */
    public static @NonNull DiskPoolState read(@Nullable Row server, @NonNull Row pool) {
        return of(pool, new DiskPools.Recorded(List.of(), DiskPools.poolMembers(pool),
            server == null ? List.of() : foldersOf(server, pool), null,
            DiskPools.driveRows(pool.get(DiskPoolModel.SERVER_ID))));
    }

    /** @return the shared folders on the pool's place */
    static @NonNull List<Row> foldersOf(@NonNull Row server, @NonNull Row pool) {
        List<Row> folders = new ArrayList<>();
        for (StorageAreas.Area area : StorageAreas.of(server)) {
            if (area.root().equals(pool.get(DiskPoolModel.MOUNT_POINT))) {
                folders.addAll(SharedFolders.onAreaRows(server, area));
            }
        }
        return folders;
    }

    /** @return the bay a drive was last seen in, its controller port where no slot is known; null for neither */
    static @Nullable String bayOf(@Nullable Row drive) {
        if (drive == null) {
            return null;
        }
        String slot = drive.get(HostDriveModel.BAY_SLOT);
        return slot != null ? slot : drive.get(HostDriveModel.BAY_PATH);
    }
}
