package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.model.SharedGroupReleaseModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolType;
import be.elevenways.hohenheim.server.runtime.GuestGroup;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.hohenheim.server.sandbox.SandboxFolders;
import be.elevenways.hohenheim.shared.RemoteFolderKind;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.server.thread.KeyedLocks;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * THE rules of shared folders ({@link SharedFolderModel}) and the apps using them ({@link SharedFolderUseModel}),
 * installed on both schemas so the panel, the tools and an app's teardown answer to one set, and what the container
 * drivers ask of them: the mounts an app's uses add, whether a mount is read only and which groups a writer runs in.
 *
 * AIDEV-NOTE: a folder lives at {@code <area root>/shared/<name>}: its first segment is never all digits, so
 * {@link InstanceVolumes#instanceOfHostPath} never reads it as an app's folder, and the one permit
 * {@link InstanceVolumes#requireMountableBy} adds for it is a use row of the mounting app (or of the application a
 * release was generated for), answered by {@link #readOnlyFor}.
 *
 * AIDEV-NOTE: a folder's place is claimed per MACHINE, never per record (ServerMachines): every Incus host is two
 * records of one machine (its Docker one and its Incus one) whose areas lie in one place, so a namesake made on the
 * other record named the same directory and its delete removed the first folder's files (R2 defect 1, 2026-12-15).
 * A make is refused while any record's folder of the machine holds the path, and a delete, the settling and a
 * destroy leave a path another record's folder holds whole. Two INSTALLATIONS on one machine are not covered: their
 * rows are not here, so only the helper's ledger knows the place is taken (it hands the same number out again).
 *
 * AIDEV-NOTE: whose files: one group per folder, from {@link PrivilegedHelper#SHARED_GROUP_FIRST} up, handed out by
 * the machine's helper from its ledger (volume-group), so two installations on one machine never share one, and given
 * with the
 * setgid bit and a default ACL by the helper's volume-share arm, so what one writer makes the next may change whatever
 * umask either has; who OWNS a file is whoever wrote it, and nothing relies on it. Measured on Daystrom 2026-12-06: a
 * Docker container with the group as an extra group writes and renames another writer's files, one without it is
 * refused; an unprivileged Incus container given {@code raw.idmap "gid N N"} (with {@code root:N:1} in /etc/subgid,
 * which the same arm writes) writes with the folder's group and every other container's map stays as it was
 * (IncusDefinitions.applySharedGroups).
 *
 * AIDEV-NOTE: a use reaches an app when its workload is next MADE, which every restart and start of Hohenheim does
 * (InstanceService.deployWorkloadNow; an unmoved Docker app's own container is made again when the folders and groups
 * it was made with differ, InstanceService.madeOtherwise); the mount, its read-only flag, the Docker groups and the
 * Incus id map are all
 * fixed for a workload's life. So a use taken away from an app that runs is kept, marked {@code taken_away_at} and
 * mounting nothing, until that app's next workload is made ({@link #settleTakenAway}), and {@link #waits} says which
 * change a running app has not got yet; the app's health asks for the restart that brings it (AppHealth).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SharedFolders {

    /** The folder under a storage area's root that holds its shared folders. */
    public static final String SHARED_DIRECTORY = "shared";

    /** What a shared folder may be called: a plain segment every filesystem, ZFS and SMB take, never all digits. */
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$");

    /** The longest stored name {@link #NAME} takes. */
    private static final int NAME_MAX = 64;

    /**
     * The stored name of a folder an app owns: {@code a}, the app's id, a dot, then the app's own name for it
     * ({@link #ownedName}); kept from every other folder, so an app's names are its own on a server where names are
     * unique (M023 shared_folders_name).
     */
    private static final Pattern OWNED = Pattern.compile("^a[0-9]+\\..*$", Pattern.CASE_INSENSITIVE);

    /** Where no folder is mounted: in place of the guest's own system, which it would not start or run without. */
    private static final Set<String> SYSTEM_PATHS = Set.of("/bin", "/boot", "/dev", "/etc", "/home", "/lib", "/lib32",
        "/lib64", "/proc", "/root", "/run", "/sbin", "/sys", "/tmp", "/usr", "/var");

    /** Where no folder is mounted inside either: the kernel's and the init's own trees. */
    private static final List<String> SYSTEM_TREES = List.of("/boot", "/dev", "/proc", "/run", "/sys");

    /** Per thread, while one app's list of uses is written (judgedTogether): each listed folder's path as it leaves it. */
    private static final ThreadLocal<Map<Integer, String>> JUDGED_TOGETHER = new ThreadLocal<>();

    private static final String DOOMED = "hohenheim.shared-folder.doomed";

    private static final String CLAIMED = "hohenheim.shared-folder.claimed";

    private static final String LIMIT_CHANGED = "hohenheim.shared-folder.limit-changed";

    /**
     * One lock per machine and folder directory, which a folder's create of its directory and a removed folder's
     * destroy of it both take, so a destroy never takes a directory a folder made since, on any record of the machine.
     */
    private static final KeyedLocks<String> DIRECTORY_LOCKS = new KeyedLocks<>();

    /** The directories ({@link #directoryKey}) a folder's save made or claimed, until that save committed or not. */
    private static final Set<String> BEING_MADE = ConcurrentHashMap.newKeySet();

    private static volatile boolean installed;

    private SharedFolders() {
    }

    /** Installs the rules on both schemas; idempotent. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        SharedFolderModel.SCHEMA.addBeforeValidateHook(SharedFolders::beforeFolderWrite);
        SharedFolderModel.SCHEMA.addAfterSaveHook(SharedFolders::afterFolderSave);
        SharedFolderModel.SCHEMA.addBeforeRemoveHook(SharedFolders::beforeFolderRemove);
        SharedFolderModel.SCHEMA.addAfterRemoveHook(SharedFolders::afterFolderRemove);
        SharedFolderUseModel.SCHEMA.addBeforeValidateHook(SharedFolders::beforeUseWrite);
    }

    // -- where a folder lives --------------------------------------------------------

    /** @return the folder's directory on its server: {@code <area root>/shared/<name>}, or its mount point there */
    public static @NonNull String hostPathOf(@NonNull Row folder) {
        if (RemoteFolders.isRemote(folder)) {
            return RemoteFolders.pointOf(folder);
        }
        Row server = Objects.requireNonNull(serverOf(folder), "a shared folder's server");
        return pathOn(areaOf(folder, server), folder.get(SharedFolderModel.NAME));
    }

    /** @return where a folder of that name lives on that area */
    public static @NonNull String pathOn(StorageAreas.@NonNull Area area, @NonNull String name) {
        return area.root() + "/" + SHARED_DIRECTORY + "/" + name;
    }

    /** @return the stored name of the folder an app calls {@code own}: what keeps its names its own on a server */
    public static @NonNull String ownedName(int appId, @NonNull String own) {
        return "a" + appId + "." + own;
    }

    /**
     * @return the app's own name for a folder it owns stored as {@code stored} ({@link #ownedName} the other way), null
     *         when the stored name is not of that app's shape
     */
    public static @Nullable String ownName(int appId, @NonNull String stored) {
        String prefix = ownedName(appId, "");
        return stored.regionMatches(true, 0, prefix, 0, prefix.length()) ? stored.substring(prefix.length()) : null;
    }

    /** @return the longest own name an app may give a folder, the stored name's rule less its {@link #ownedName} part */
    public static int ownNameMax(int appId) {
        return NAME_MAX - ownedName(appId, "").length();
    }

    /** @return the area a folder lives on: the one its row names, else its server's first */
    public static StorageAreas.@NonNull Area areaOf(@NonNull Row folder, @NonNull Row server) {
        // StorageAreas.of refuses a server without its first area, so the rule always finds one here.
        return Objects.requireNonNull(picked(folder, StorageAreas.of(server)));
    }

    /**
     * {@link #areaOf} for many folders, every server's areas read in one query.
     *
     * @return per folder on its server's own storage (by id), the area it lives on; none for another machine's folder
     *         or one whose server has no area
     */
    public static @NonNull Map<Integer, StorageAreas.Area> areasOf(@NonNull Collection<Row> folders) {
        Set<Integer> servers = new LinkedHashSet<>();
        for (Row folder : folders) {
            if (!RemoteFolders.isRemote(folder)) servers.add(folder.get(SharedFolderModel.SERVER_ID));
        }
        Map<Integer, List<StorageAreas.Area>> areas = StorageAreas.ofServers(servers);
        Map<Integer, StorageAreas.Area> found = new HashMap<>();
        for (Row folder : folders) {
            if (RemoteFolders.isRemote(folder)) continue;
            Integer serverId = folder.get(SharedFolderModel.SERVER_ID);
            StorageAreas.Area area = picked(folder, areas.getOrDefault(serverId, List.of()));
            if (area != null) found.put(folder.get(SharedFolderModel.ID), area);
        }
        return found;
    }

    /** @return THE rule of where a folder lives among its server's areas: the one its row names, else the first */
    private static StorageAreas.@Nullable Area picked(@NonNull Row folder, @NonNull List<StorageAreas.Area> areas) {
        Integer areaId = folder.get(SharedFolderModel.AREA_ID);
        StorageAreas.Area first = null;
        for (StorageAreas.Area area : areas) {
            if (areaId != null && area.id() == areaId) return area;
            if (area.first()) first = area;
        }
        return first;
    }

    /** @return the server a folder lives on, null for one that went */
    public static @Nullable Row serverOf(@NonNull Row folder) {
        Integer serverId = folder.get(SharedFolderModel.SERVER_ID);
        return serverId == null ? null : Models.get(HostModel.class).findById(serverId);
    }

    /** @return the shared folders living on that area of that server, by name */
    public static @NonNull List<String> onArea(@NonNull Row server, StorageAreas.@NonNull Area area) {
        List<String> names = new ArrayList<>();
        for (Row folder : onAreaRows(server, area)) {
            names.add(folder.get(SharedFolderModel.NAME));
        }
        return names;
    }

    /** @return the shared folders living on that area of that server */
    public static @NonNull List<Row> onAreaRows(@NonNull Row server, StorageAreas.@NonNull Area area) {
        List<Row> folders = new ArrayList<>();
        for (Row folder : Models.get(SharedFolderModel.class).findOnServer(server.get(HostModel.ID))) {
            if (!RemoteFolders.isRemote(folder) && areaOf(folder, server).id() == area.id()) {
                folders.add(folder);
            }
        }
        return folders;
    }

    // -- what an owner app's backup carries ----------------------------------------------

    /**
     * One folder an app owns as its backup read it.
     *
     * @param name      the app's own name for it ({@link #ownName}), its stored name for one stored before that part was
     * @param uses      its uses by the app's computers, taken away ones left out
     * @param usedBytes what it held as its storage counts it against its size limit, read once its snapshot was
     *                  taken; null where the storage could not say
     */
    public record ArchivedFolder(@NonNull String name, @Nullable Long quotaBytes, @Nullable Integer group,
                                 @NonNull List<BackupManifest.FolderUse> uses, @NonNull Path file, long size,
                                 @Nullable Long usedBytes) {
    }

    /**
     * Reads every folder an app owns from a read-only snapshot of each, taken now while its computers run (one
     * mechanism with a declared volume's, InstanceVolumes.Held), into {@code directory}: each tar bounded by
     * {@code maxBytes}, the folder's own content by its size limit. The snapshots go once read, whatever came of it.
     *
     * AIDEV-NOTE: consistent per folder, never across folders nor with the app's own data: btrfs and ZFS snapshot a
     * folder atomically while its writers run; on XFS the helper's snapshot is a reflink copy (cp -a), file by file, so
     * a file written during the copy may be read half old, half new (its own volumes' copy is taken with the app
     * stopped instead, SnapshotInstant). No computer is stopped for a folder.
     *
     * @param folders the app's folders, as SharedFolderModel.findOwnedBy read them
     * @throws Violations {@code instance_backup_folder_failed} naming the folder that could not be snapshotted or read
     */
    public static @NonNull List<ArchivedFolder> archiveOwned(@NonNull List<Row> folders, @NonNull Path directory,
                                                             long maxBytes) {
        if (folders.isEmpty()) {
            return List.of();
        }
        List<ArchivedFolder> archived = new ArrayList<>();
        try (HeldFolders held = holdOwned(folders)) {
            for (InstanceVolumes.Held.Read read : held.held.read(directory, HeldFolders.PREFIX, maxBytes,
                    SharedFolders::folderFailed)) {
                archived.add(held.archived(read.row(), read.file(), read.size()));
            }
        }
        return archived;
    }

    /**
     * Holds every folder an app owns as {@link #archiveOwned} does, for a backup that reads each snapshot straight
     * into its archive ({@link HeldFolders#streams}); the caller closes it once the archive is written.
     *
     * @throws Violations {@code instance_backup_folder_failed} naming the folder that could not be snapshotted; the
     *                    snapshots taken before it are let go
     */
    public static @NonNull HeldFolders holdOwned(@NonNull List<Row> folders) {
        HeldFolders held = new HeldFolders(keptUses(folders));
        try {
            for (Row folder : folders) {
                Row server = serverOf(folder);
                try {
                    if (server == null || RemoteFolders.isRemote(folder)) {
                        throw new IllegalStateException("its server is gone");
                    }
                    StorageAreas.Area area = areaOf(folder, server);
                    held.held.take(folder, pathOn(area, folder.get(SharedFolderModel.NAME)),
                        StorageAreas.operations(server, area), "backup");
                } catch (RuntimeException unheld) {
                    throw folderFailed(folder, unheld);
                }
                held.used.put(folder.get(SharedFolderModel.ID), usedBytes(folder));
            }
        } catch (RuntimeException failed) {
            held.close();
            throw failed;
        }
        return held;
    }

    /** An app's folders held at one instant each for its backup, their snapshots let go on close. */
    public static final class HeldFolders implements AutoCloseable {

        /** What each folder's payload is named by, its position (from 1) and {@code .tar} following. */
        static final String PREFIX = "folder-";

        private final InstanceVolumes.Held held = new InstanceVolumes.Held();
        private final Map<Integer, List<BackupManifest.FolderUse>> uses;
        private final Map<Integer, Long> used = new HashMap<>();

        private HeldFolders(@NonNull Map<Integer, List<BackupManifest.FolderUse>> uses) {
            this.uses = uses;
        }

        /**
         * @return each folder as a payload its archive reads from the folder's snapshot as it is written, each tar
         *         bounded by {@code maxBytes}
         */
        public @NonNull List<InstanceVolumes.Held.Stream> streams(long maxBytes) {
            return this.held.streams(PREFIX, maxBytes, SharedFolders::folderFailed);
        }

        /** @return the folder as its backup's manifest lists it, its payload {@code file} of {@code size} bytes */
        public @NonNull ArchivedFolder archived(@NonNull Row folder, @NonNull Path file, long size) {
            Integer owner = folder.get(SharedFolderModel.OWNER_APP_ID);
            String stored = folder.get(SharedFolderModel.NAME);
            String own = owner == null ? null : ownName(owner, stored);
            Integer id = folder.get(SharedFolderModel.ID);
            return new ArchivedFolder(own == null ? stored : own, limitOf(folder),
                folder.get(SharedFolderModel.GROUP_ID), this.uses.getOrDefault(id, List.of()), file, size,
                this.used.get(id));
        }

        @Override
        public void close() {
            this.held.close();
        }
    }

    /**
     * @return every folder an app owns as a hold under {@code label} would hold it, its copy's place fixed by the label
     * @throws Violations {@code instance_backup_folder_failed} naming a folder whose server is gone
     */
    public static @NonNull List<InstanceVolumes.Planned> plannedHolds(@NonNull List<Row> folders,
                                                                    @NonNull String label) {
        List<InstanceVolumes.Planned> planned = new ArrayList<>();
        for (Row folder : folders) {
            Row server = serverOf(folder);
            try {
                if (server == null || RemoteFolders.isRemote(folder)) {
                    throw new IllegalStateException("its server is gone");
                }
                StorageAreas.Area area = areaOf(folder, server);
                String hostPath = pathOn(area, folder.get(SharedFolderModel.NAME));
                VolumeOperations operations = StorageAreas.operations(server, area);
                planned.add(new InstanceVolumes.Planned(folder, hostPath, operations.holdPath(hostPath, label), label,
                    operations));
            } catch (RuntimeException unheld) {
                throw folderFailed(folder, unheld);
            }
        }
        return planned;
    }

    /** @return the name a folder an app owns carries in its backup: the app's own name for it, else its stored one */
    public static @NonNull String backupNameOf(@NonNull Row folder) {
        Integer owner = folder.get(SharedFolderModel.OWNER_APP_ID);
        String stored = folder.get(SharedFolderModel.NAME);
        String own = owner == null ? null : ownName(owner, stored);
        return own == null ? stored : own;
    }

    /** @return the folders' uses as a backup's manifest names them, each by its computer, in one read per table */
    public static @NonNull Map<Integer, List<BackupManifest.FolderUse>> usesOf(@NonNull List<Row> folders) {
        return folders.isEmpty() ? Map.of() : keptUses(folders);
    }

    /** @return what a folder holds as its storage counts it against its size limit, null where it cannot say */
    public static @Nullable Long usedBytesOf(@NonNull Row folder) {
        return usedBytes(folder);
    }

    /** @return a folder's size limit as its backup carries it, null for none */
    public static @Nullable Long limitOfFolder(@NonNull Row folder) {
        return limitOf(folder);
    }

    /** @return the backup's refusal naming the folder it could not read and why */
    private static @NonNull RuntimeException folderFailed(@NonNull Row folder, @NonNull RuntimeException failed) {
        Integer owner = folder.get(SharedFolderModel.OWNER_APP_ID);
        String stored = folder.get(SharedFolderModel.NAME);
        String own = owner == null ? null : ownName(owner, stored);
        Violations refused = Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_backup_folder_failed")
            .withArg("name", own == null ? stored : own).withArg("reason", HohenheimViolations.reasonOf(failed)));
        refused.initCause(failed);
        return refused;
    }

    /** @return per folder, its uses not taken away, each by its computer's name, in one read of each table */
    private static @NonNull Map<Integer, List<BackupManifest.FolderUse>> keptUses(@NonNull List<Row> folders) {
        List<Integer> ids = folders.stream().map(folder -> (Integer) folder.get(SharedFolderModel.ID)).toList();
        List<Row> uses = Models.get(SharedFolderUseModel.class).find().noCache()
            .where(SharedFolderUseModel.FOLDER_ID.in(ids)).all();
        if (uses.isEmpty()) {
            return Map.of();
        }
        Set<Integer> computers = new LinkedHashSet<>();
        uses.forEach(use -> computers.add(use.get(SharedFolderUseModel.INSTANCE_ID)));
        Map<Integer, String> names = new HashMap<>();
        for (Row computer : Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.ID.in(List.copyOf(computers))).all()) {
            names.put(computer.get(InstanceModel.ID), computer.get(InstanceModel.NAME));
        }
        Map<Integer, List<BackupManifest.FolderUse>> kept = new HashMap<>();
        for (Row use : uses) {
            String computer = names.get((Integer) use.get(SharedFolderUseModel.INSTANCE_ID));
            if (computer != null && use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null) {
                kept.computeIfAbsent(use.get(SharedFolderUseModel.FOLDER_ID), ignored -> new ArrayList<>())
                    .add(new BackupManifest.FolderUse(computer, use.get(SharedFolderUseModel.CONTAINER_PATH),
                        Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES))));
            }
        }
        return kept;
    }

    /**
     * A line of an app's restore journal: the read-only copy a put back took of a folder it owns before it became its
     * backup's content, "folder-back-on FOLDERID SERVER PATH", journaled before the copy exists.
     */
    static final String FOLDER_BACK = "folder-back-on";

    /** The label of that copy: fixed by the restore's stamp, so its place is known before it exists. */
    private static final String BACK_LABEL = "restore-back-";

    /**
     * Fills a folder made just now with its archived content, under the directory's lock, refused into a folder that
     * holds anything; the folder is given its group again, as its make gives it.
     *
     * AIDEV-NOTE: an archive file's tar carries owners, groups and modes, never ACLs: the folder itself gets its
     * default ACL back here, a directory inside it keeps its setgid bit and group but not the default ACL it inherited.
     */
    public static void fill(@NonNull Row folder, @NonNull String own, InstanceVolumes.@NonNull Filler filler) {
        Row server = Objects.requireNonNull(serverOf(folder), "a shared folder's server");
        StorageAreas.Area area = areaOf(folder, server);
        VolumeOperations operations = StorageAreas.operations(server, area);
        String path = pathOn(area, folder.get(SharedFolderModel.NAME));
        try (KeyedLocks.Held held = DIRECTORY_LOCKS.hold(directoryKey(server, path))) {
            filler.fill(own, path, operations);
            operations.share(path, folder.get(SharedFolderModel.GROUP_ID));
        }
    }

    /**
     * Fetches a standing folder's archived content beside it, with the folder's size limit, and keeps it as a
     * read-only copy where the folder's copies lie: what {@link #swapIn} puts the folder back from. Nothing of the
     * folder changes; what this made is removed when it fails.
     *
     * AIDEV-NOTE: journaled on the owning app's restore with the folder's server (InstanceVolumes.UNPACKING_ON,
     * UNPACKED_ON) before each exists, so the caller began the restore (InstanceSnapshots.beginRestore) and a restart
     * removes them (InstanceVolumes.removeUnpacked).
     *
     * @param stamp the restore's own, naming the folder beside: {@code <path>@unpack-<stamp>}
     * @return the host path of the copy, on the folder's server
     */
    public static @NonNull String fetchBeside(int appId, @NonNull Row folder, @NonNull String own,
                                              @NonNull String stamp, InstanceVolumes.@NonNull Filler filler) {
        Row server = Objects.requireNonNull(serverOf(folder), "a shared folder's server");
        StorageAreas.Area area = areaOf(folder, server);
        VolumeOperations operations = StorageAreas.operations(server, area);
        String path = pathOn(area, folder.get(SharedFolderModel.NAME));
        Long limit = limitOf(folder);
        return InstanceVolumes.fillBeside(appId, server.get(HostModel.NAME), own, path + "@unpack-" + stamp,
            operations, filler, beside -> {
                if (limit != null) {
                    operations.setQuota(beside, limit);
                }
            });
    }

    /**
     * Replaces a standing folder's content by the copy {@link #fetchBeside} made, under the directory's lock: what it
     * holds now is copied first (its way back, journaled on the app's restore before it exists), then the folder
     * becomes the copy's content and gets its size limit and group again.
     *
     * @return the copy of what the folder held, kept until {@link #dropWayBack} or {@link #swapBack}
     * @throws Violations {@code shared_folder_place_taken} for a place another record's folder of the machine holds,
     *                    before anything changes; a failure after the folder's copy stands puts it back from that copy
     */
    public static @NonNull String swapIn(int appId, @NonNull Row folder, @NonNull String copy, @NonNull String stamp) {
        Row server = Objects.requireNonNull(serverOf(folder), "a shared folder's server");
        StorageAreas.Area area = areaOf(folder, server);
        VolumeOperations operations = StorageAreas.operations(server, area);
        String path = pathOn(area, folder.get(SharedFolderModel.NAME));
        try (KeyedLocks.Held held = DIRECTORY_LOCKS.hold(directoryKey(server, path))) {
            // A place another record's folder of the machine holds too (rows from before places were the machine's)
            // is never replaced for this one's backup.
            Row holder = holderOnMachine(server, path, folder.get(SharedFolderModel.ID));
            if (holder != null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("shared_folder_place_taken")
                    .withArg("path", path).withArg("folder", named(holder)).withArg("server", serverNameOf(holder)));
            }
            String back = operations.holdPath(path, BACK_LABEL + stamp);
            RecordJournal.append(appId, InstanceModel.RESTORE_MADE, FOLDER_BACK,
                String.valueOf((Object) folder.get(SharedFolderModel.ID)), server.get(HostModel.NAME), back);
            operations.hold(path, BACK_LABEL + stamp);
            try {
                becomes(folder, operations, path, copy);
            } catch (RuntimeException failed) {
                try {
                    becomes(folder, operations, path, back);
                    operations.deleteSnapshot(back);
                } catch (RuntimeException notBack) {
                    failed.addSuppressed(notBack);
                }
                throw failed;
            }
            return back;
        }
    }

    /** Puts a folder {@link #swapIn} replaced back as its way back holds it and lets go of that copy. */
    public static void swapBack(@NonNull Row folder, @NonNull String back) {
        Row server = Objects.requireNonNull(serverOf(folder), "a shared folder's server");
        StorageAreas.Area area = areaOf(folder, server);
        VolumeOperations operations = StorageAreas.operations(server, area);
        String path = pathOn(area, folder.get(SharedFolderModel.NAME));
        try (KeyedLocks.Held held = DIRECTORY_LOCKS.hold(directoryKey(server, path))) {
            becomes(folder, operations, path, back);
            operations.deleteSnapshot(back);
        }
    }

    /** Lets go of a way back {@link #swapIn} kept: the folder's put back stands. */
    public static void dropWayBack(@NonNull Row folder, @NonNull String back) {
        Row server = Objects.requireNonNull(serverOf(folder), "a shared folder's server");
        StorageAreas.operations(server, areaOf(folder, server)).deleteSnapshot(back);
    }

    /** @return the bytes free on a folder's area for what is fetched beside it, -1 where it cannot be read */
    public static long freeBeside(@NonNull Row folder) {
        Row server = Objects.requireNonNull(serverOf(folder), "a shared folder's server");
        StorageAreas.Area area = areaOf(folder, server);
        // Of the area, never of the folder, which only its group may enter.
        return StorageAreas.operations(server, area).availableBytes(area.root());
    }

    /** Removes a copy {@link #fetchBeside} made, logged when its server keeps it. */
    public static void dropCopy(@NonNull Row folder, @NonNull String copy) {
        try {
            Row server = Objects.requireNonNull(serverOf(folder), "a shared folder's server");
            StorageAreas.operations(server, areaOf(folder, server)).deleteSnapshot(copy);
        } catch (RuntimeException left) {
            Blast.log("SHARED: could not remove the fetched copy", copy, "-", left.getMessage());
        }
    }

    /** The folder becomes what {@code from} holds, with its size limit and group again. */
    private static void becomes(@NonNull Row folder, @NonNull VolumeOperations operations, @NonNull String path,
                                @NonNull String from) {
        operations.revert(path, from);
        Long limit = limitOf(folder);
        if (limit != null) {
            operations.setQuota(path, limit);
        }
        operations.share(path, folder.get(SharedFolderModel.GROUP_ID));
    }

    /**
     * Settles the folders an interrupted restore of the app replaced ({@link #FOLDER_BACK}): with a put back owed,
     * each folder whose way back stands is put back from it; either way those copies go.
     *
     * @return the paths that could not be put back or removed, each logged
     */
    static @NonNull List<String> settleSwaps(int appId, @Nullable String journal, boolean owed) {
        List<String> left = new ArrayList<>();
        for (RecordJournal.Line line : RecordJournal.lines(journal)) {
            List<String> values = line.values(3);
            if (!FOLDER_BACK.equals(line.kind()) || values.size() != 3) {
                continue;
            }
            String back = values.get(2);
            try {
                Row folder = Models.get(SharedFolderModel.class).findById(Integer.valueOf(values.get(0)));
                if (folder == null) {
                    continue;
                }
                Row server = Objects.requireNonNull(serverOf(folder), "a shared folder's server");
                VolumeOperations operations = StorageAreas.operations(server, areaOf(folder, server));
                if (Boolean.FALSE.equals(operations.present(back))) {
                    // Cut off before its copy stood: the folder was never replaced. Not known (its area's data is away)
                    // is no such thing: what follows is refused then, and stays owed.
                    continue;
                }
                if (owed) {
                    swapBack(folder, back);
                } else {
                    operations.deleteSnapshot(back);
                }
            } catch (RuntimeException unsettled) {
                left.add(back);
                Blast.log("SHARED: could not settle the way back", back, "of app", appId, "-",
                    unsettled.getMessage());
            }
        }
        return left;
    }


    // -- what the drivers ask --------------------------------------------------------------

    /**
     * One app's use of a folder as a mount: the folder's directory, where it is inside the app, whether it writes, the
     * folder's group (null for a folder on another machine, whose numbers are that machine's), its inner groups (a
     * folder made from a pool of drives as they are: the groups its top folders came with) and the folder's id.
     */
    public record Mount(@NonNull String hostPath, @NonNull String containerPath, boolean writes,
                        @Nullable Integer group, @NonNull List<Integer> inner, int folderId) {
    }

    /**
     * The mounts an app's uses add, a release's those of the application it was generated for, read in one query of
     * its uses and one of their folders.
     *
     * AIDEV-NOTE: a use that only reads mounts nothing on a workload whose kind cannot keep a mount read only (a
     * privileged system container's root remounts it writable, InstanceKindHandler.keepsMountsReadOnly): never
     * mounted writable instead. Such a use can only be one written before that rule (2026-12-06); the app's health
     * names it with what to do ({@link #unmountedAmong}), and the workload starts without it.
     *
     * @return in the order the uses were made
     */
    public static @NonNull List<Mount> mountsOf(int instanceId) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        int owner = instance == null ? instanceId : ApplicationReleases.linkOwnerOf(instance);
        // Judged on the app the uses belong to, as a use's own write is: a release runs its application's kind.
        boolean keepsReadOnly = keepsReadOnly(instance == null || owner == instanceId ? instance
            : Models.get(InstanceModel.class).findById(owner));
        List<Row> uses = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOfApp(owner)) {
            if (use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null
                    && (Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES)) || keepsReadOnly)) {
                uses.add(use);
            }
        }
        if (uses.isEmpty()) {
            return List.of();
        }
        Map<Integer, Row> folders = foldersOf(uses);
        Map<Integer, Row> servers = new HashMap<>();
        List<Mount> mounts = new ArrayList<>();
        for (Row use : uses) {
            Row folder = folders.get((Integer) use.get(SharedFolderUseModel.FOLDER_ID));
            Integer serverId = folder == null ? null : folder.get(SharedFolderModel.SERVER_ID);
            if (serverId == null) {
                continue;
            }
            if (!servers.containsKey(serverId)) {
                servers.put(serverId, Models.get(HostModel.class).findById(serverId));
            }
            Row server = servers.get(serverId);
            if (server == null) {
                continue;
            }
            mounts.add(new Mount(RemoteFolders.isRemote(folder) ? RemoteFolders.pointOf(folder)
                    : pathOn(areaOf(folder, server), folder.get(SharedFolderModel.NAME)),
                use.get(SharedFolderUseModel.CONTAINER_PATH), Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES)),
                RemoteFolders.isRemote(folder) ? null : folder.get(SharedFolderModel.GROUP_ID),
                RemoteFolders.isRemote(folder) ? List.of() : JoinedPoolType.innerGroupsOf(folder),
                folder.get(SharedFolderModel.ID)));
        }
        return mounts;
    }

    /** @return whether a workload of this instance keeps a read-only mount read only; false for none */
    private static boolean keepsReadOnly(@Nullable Row instance) {
        InstanceKindHandler handler = instance == null ? null : InstanceKinds.handlerOf(instance);
        return handler != null && handler.keepsMountsReadOnly(InstanceModel.settingsOf(instance));
    }

    /** @return the folders these uses name, by id, in one query */
    private static @NonNull Map<Integer, Row> foldersOf(@NonNull Collection<Row> uses) {
        Set<Integer> ids = new LinkedHashSet<>();
        uses.forEach(use -> ids.add(use.get(SharedFolderUseModel.FOLDER_ID)));
        Map<Integer, Row> folders = new HashMap<>();
        for (Row folder : Models.get(SharedFolderModel.class).find().noCache()
                .where(SharedFolderModel.ID.in(List.copyOf(ids))).all()) {
            folders.put(folder.get(SharedFolderModel.ID), folder);
        }
        return folders;
    }

    /**
     * Whether an app's mount of a shared folder's directory is read only, the one permit the containment rule adds.
     *
     * @return null when the path is no folder this app holds a use of (the caller refuses it), else whether the mount
     *         is read only
     */
    public static @Nullable Boolean readOnlyFor(@NonNull String hostPath, int instanceId) {
        try {
            return readOnlyAmong(mountsOf(instanceId), hostPath);
        } catch (RuntimeException unreadable) {
            // "Cannot verify" and "permitted" are never the same answer here (InstanceVolumes.mayMountVolumesOf).
            return null;
        }
    }

    /** @return {@link #readOnlyFor} answered from mounts read once ({@link #mountsOf}) */
    public static @Nullable Boolean readOnlyAmong(@NonNull List<Mount> mounts, @NonNull String hostPath) {
        for (Mount mount : mounts) {
            if (mount.hostPath().equals(hostPath)) {
                return !mount.writes();
            }
        }
        return null;
    }

    /** @return the groups of the folders an app may write in, which its workload runs in as extra groups */
    public static @NonNull Set<Integer> writerGroupsOf(int instanceId) {
        return writerGroupsAmong(mountsOf(instanceId));
    }

    /** @return {@link #writerGroupsOf} answered from mounts read once ({@link #mountsOf}) */
    public static @NonNull Set<Integer> writerGroupsAmong(@NonNull List<Mount> mounts) {
        Set<Integer> groups = new LinkedHashSet<>();
        for (Mount mount : mounts) {
            if (mount.writes() && mount.group() != null) {
                groups.add(mount.group());
                groups.addAll(mount.inner());
            }
        }
        return groups;
    }

    /** @return the app whose uses a workload carries: a release's application, else itself */
    private static int ownerOf(int instanceId) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        return instance == null ? instanceId : ApplicationReleases.linkOwnerOf(instance);
    }

    /** @return the folders an app uses, by name, so a move can name what it would lose */
    public static @NonNull List<String> usedBy(int instanceId) {
        List<Row> held = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOfApp(instanceId)) {
            if (use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null) {
                held.add(use);
            }
        }
        return namesByApp(held).getOrDefault(instanceId, List.of());
    }

    /**
     * The read-only uses of these apps that mount nothing, as their workloads cannot keep a mount read only
     * ({@link #mountsOf}), read in two queries for a page of apps.
     *
     * @return per app id with any, those folders' names in the order the uses were made
     */
    public static @NonNull Map<Integer, List<String>> unmountedAmong(@NonNull Collection<Row> apps) {
        List<Integer> asked = new ArrayList<>();
        for (Row app : apps) {
            Integer id = app.get(InstanceModel.ID);
            if (id != null && !keepsReadOnly(app)) {
                asked.add(id);
            }
        }
        if (asked.isEmpty()) {
            return Map.of();
        }
        List<Row> unmounted = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOfApps(asked)) {
            if (use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null
                    && !Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES))) {
                unmounted.add(use);
            }
        }
        return namesByApp(unmounted);
    }

    /** @return per app id, the names of the folders these uses name, in the order of the uses; one folder query */
    private static @NonNull Map<Integer, List<String>> namesByApp(@NonNull List<Row> uses) {
        if (uses.isEmpty()) {
            return Map.of();
        }
        Map<Integer, Row> folders = foldersOf(uses);
        Map<Integer, List<String>> byApp = new HashMap<>();
        for (Row use : uses) {
            Row folder = folders.get((Integer) use.get(SharedFolderUseModel.FOLDER_ID));
            if (folder != null) {
                byApp.computeIfAbsent(use.get(SharedFolderUseModel.INSTANCE_ID), id -> new ArrayList<>())
                    .add(folder.get(SharedFolderModel.NAME));
            }
        }
        return byApp;
    }

    /**
     * Lets unprivileged system containers map the group of each folder this one writes in before it is made: the
     * helper's map, which writes the machine's {@code /etc/subgid} line for that group only for a folder such a
     * guest writes in (the line goes again when the folder's number is released).
     */
    public static void prepareGuestWriters(int instanceId) {
        List<Row> writing = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOfApp(ownerOf(instanceId))) {
            if (use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null
                    && Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES))) {
                writing.add(use);
            }
        }
        for (Row folder : writing.isEmpty() ? List.<Row>of() : foldersOf(writing).values()) {
            Row server = serverOf(folder);
            if (server != null && !RemoteFolders.isRemote(folder)) {
                StorageAreas.Area area = areaOf(folder, server);
                String path = pathOn(area, folder.get(SharedFolderModel.NAME));
                StorageAreas.operations(server, area).mapGroup(path);
                for (int inner : JoinedPoolType.innerGroupsOf(folder)) {
                    StorageAreas.operations(server, area).mapInnerGroup(path, inner);
                }
            }
        }
    }

    /** @return the name a folder's group has inside the guests that write in it, from the folder's code alone */
    public static @NonNull String guestGroupName(@NonNull String folderCode) {
        return GuestGroup.PREFIX + folderCode.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * The groups a computer's own database holds for the folders it writes in on its own machine, each under
     * {@link #guestGroupName}, so a user of it its owner adds to one writes there too.
     *
     * AIDEV-NOTE: a computer's alone (an app's system container, InstanceModel.OWNER_APP_ID): an operator's system
     * container keeps its group database as it is. A use that only reads gets no group: the folder's default ACL lets
     * everyone read what is written in it (d:o::rx, the helper's volume-share).
     *
     * @return null for a workload that is no computer, else its groups, empty for none
     */
    public static @Nullable List<GuestGroup> guestGroupsOf(int instanceId) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        if (instance == null || instance.get(InstanceModel.OWNER_APP_ID) == null) {
            return null;
        }
        List<Row> writing = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOfApp(instanceId)) {
            if (use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null
                    && Boolean.TRUE.equals(use.get(SharedFolderUseModel.WRITES))) {
                writing.add(use);
            }
        }
        List<Row> folders = new ArrayList<>();
        for (Row folder : writing.isEmpty() ? List.<Row>of() : foldersOf(writing).values()) {
            if (!RemoteFolders.isRemote(folder) && folder.get(SharedFolderModel.GROUP_ID) != null) {
                folders.add(folder);
            }
        }
        Map<String, String> codes = folders.isEmpty() ? Map.of() : RecordCodes.codesUnjudged(SharedFolderModel.MODEL_ID,
            folders.stream().map(folder -> String.valueOf((Object) folder.get(SharedFolderModel.ID))).toList());
        List<GuestGroup> groups = new ArrayList<>();
        for (Row folder : folders) {
            String code = codes.get(String.valueOf((Object) folder.get(SharedFolderModel.ID)));
            groups.add(new GuestGroup(folder.get(SharedFolderModel.GROUP_ID), guestGroupName(Objects.requireNonNull(code,
                "a shared folder's code"))));
        }
        return groups;
    }

    // -- what reaches a running app -----------------------------------------------------------

    /**
     * Takes a folder away from an app: one whose workload runs keeps it until that workload is next made, so its row
     * stays, marked taken away and mounting nothing; any other app's row goes at once.
     *
     * @return whether the app still holds the folder until it restarts
     */
    public static boolean takeAway(@NonNull Row use) {
        Integer appId = use.get(SharedFolderUseModel.INSTANCE_ID);
        Row app = appId == null ? null : Models.get(InstanceModel.class).findById(appId);
        if (app != null && holdsWorkload(ApplicationReleases.runtimeRows(List.of(app)).getOrDefault(appId, app))) {
            if (use.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null) {
                use.set(SharedFolderUseModel.TAKEN_AWAY_AT, Now.instant());
                Models.get(SharedFolderUseModel.class).save(use);
            }
            return true;
        }
        Models.get(SharedFolderUseModel.class).delete(use);
        return false;
    }

    /**
     * Deletes the uses taken away from an app once a workload of it is made without them and no other workload of it
     * still runs, any of which may have been made with them.
     *
     * AIDEV-NOTE: since a folder taken away became a change a deploy releases (2026-12-16), an app's restart makes a
     * new release BESIDE the one serving, which keeps the folder bound through its drain, or for good when the new one
     * is refused. The use was let go of at the new release's create, so the app held a folder no row said it held and
     * the folder could be deleted under it. The release's drain lets it go once it stopped the old one
     * (ReleaseEngine.drain).
     *
     * @param instanceId the workload just made, or the one serving once the others stopped
     */
    public static void settleTakenAway(int instanceId) {
        int owner = ownerOf(instanceId);
        if (owner != instanceId) {
            for (Row release : ApplicationReleases.ownedInstances(owner)) {
                if (!Objects.equals(release.get(InstanceModel.ID), instanceId) && holdsWorkload(release)) {
                    return;
                }
            }
        }
        SharedFolderUseModel model = Models.get(SharedFolderUseModel.class);
        for (Row use : model.findOfApp(owner)) {
            if (use.get(SharedFolderUseModel.TAKEN_AWAY_AT) != null) {
                model.delete(use);
            }
        }
    }

    /**
     * Whether a use waits for its app's next restart: the app's workload runs, and the use was taken away, given or
     * changed after that workload started.
     *
     * @param runtime the row whose status speaks for the app's workload (ApplicationReleases.runtimeRows), null for
     *                none
     */
    public static boolean waits(@NonNull Row use, @Nullable Row runtime) {
        if (runtime == null || !holdsWorkload(runtime)) {
            return false;
        }
        if (use.get(SharedFolderUseModel.TAKEN_AWAY_AT) != null) {
            return true;
        }
        Instant started = runtime.get(InstanceModel.STARTED_AT);
        Instant changed = Objects.requireNonNullElse(use.get(SharedFolderUseModel.UPDATED_AT),
            use.get(SharedFolderUseModel.CREATED_AT));
        return started != null && changed != null && changed.isAfter(started);
    }

    /**
     * The folders whose change each of these apps has not got yet ({@link #waits}), read in two queries for a page of
     * apps.
     *
     * @param runtimes per app id, the row whose status speaks for its workload
     * @return per app id with any, the waiting folders' names in the order the uses were made
     */
    public static @NonNull Map<Integer, List<String>> waitingAmong(@NonNull Map<Integer, Row> runtimes) {
        List<Row> waiting = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOfApps(List.copyOf(runtimes.keySet()))) {
            if (waits(use, runtimes.get((Integer) use.get(SharedFolderUseModel.INSTANCE_ID)))) {
                waiting.add(use);
            }
        }
        return namesByApp(waiting);
    }

    /** @return whether a runtime row's workload runs, which a restart takes down and makes anew */
    private static boolean holdsWorkload(@NonNull Row runtime) {
        InstanceStatus status = InstanceStatus.forToken(runtime.get(InstanceModel.STATUS));
        return status != null && status.stoppable();
    }

    /** @return how much the folder holds now, null where its area cannot say */
    public static @Nullable Long usedBytes(@NonNull Row folder) {
        Row server = serverOf(folder);
        if (server == null || RemoteFolders.isRemote(folder)) {
            return null;
        }
        try {
            StorageAreas.Area area = areaOf(folder, server);
            long used = StorageAreas.operations(server, area).usage(pathOn(area, folder.get(SharedFolderModel.NAME)));
            return used < 0 ? null : used;
        } catch (RuntimeException unmeasured) {
            return null;
        }
    }

    /**
     * Records what every shared folder on its server's own storage holds ({@link #usedBytes}), so a list says it from a
     * stored fact and never measures a disk per row: the folders' reading of the disk sweep (ObserveInstanceDisk).
     *
     * AIDEV-NOTE: a measure that could not say stores null, so a list shows nothing rather than an older number; a
     * folder on another machine keeps none, its minute's watch saying what is there (RemoteFolders.seen).
     */
    public static void refreshAllUsage() {
        for (Row folder : Models.get(SharedFolderModel.class).find().all()) {
            if (RemoteFolders.isRemote(folder)) {
                continue;
            }
            Models.get(SharedFolderModel.class).find()
                .where(SharedFolderModel.ID.eq(folder.get(SharedFolderModel.ID)))
                .assign(SharedFolderModel.USED_BYTES, usedBytes(folder)).updateAll();
        }
    }

    /** A shared folder's files as its area reaches them: the tree and the folder's place on its server, its handle. */
    public record Files(@NonNull InstanceFileSupport tree, @NonNull String place) {
    }

    /**
     * @return the files of a folder on its server's own storage
     * @throws Violations {@code folder_files_not_permitted} for a folder that is gone or lives on another machine,
     *                    which is opened on that machine: the same answer as for one the caller may not open
     */
    public static @NonNull Files filesOf(int folderId) {
        Row folder = Models.get(SharedFolderModel.class).findById(folderId);
        Row server = folder == null || RemoteFolders.isRemote(folder) ? null : serverOf(folder);
        if (folder == null || server == null) {
            throw Violations.ofForm(HohenheimRefusalReason.FOLDER_FILES_NOT_PERMITTED.message());
        }
        StorageAreas.Area area = areaOf(folder, server);
        return new Files(StorageAreas.operations(server, area).folderFiles(),
            pathOn(area, folder.get(SharedFolderModel.NAME)));
    }

    // -- the folder's rules -------------------------------------------------------------------

    private static void beforeFolderWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        SharedFolderModel model = Models.get(SharedFolderModel.class);
        Row stored = StoredRows.of(model, row);
        if (stored != null) {
            for (Field<?, ?> fixed : List.<Field<?, ?>>of(SharedFolderModel.SERVER_ID, SharedFolderModel.NAME,
                    SharedFolderModel.AREA_ID, SharedFolderModel.GROUP_ID, SharedFolderModel.REMOTE_KIND,
                    SharedFolderModel.REMOTE_ADDRESS, SharedFolderModel.REMOTE_IP, SharedFolderModel.REMOTE_PATH,
                    SharedFolderModel.REMOTE_VERSION,
                    SharedFolderModel.REMOTE_OPTIONS, SharedFolderModel.REMOTE_ACCOUNT,
                    SharedFolderModel.REMOTE_PRINCIPAL, SharedFolderModel.REMOTE_UID,
                    SharedFolderModel.HOST_USER_TICKETS, SharedFolderModel.OWNER_APP_ID,
                    SharedFolderModel.INNER_GROUPS)) {
                if (row.changes(fixed, stored)) {
                    throw Violations.ofField(fixed.getName(), null,
                        HohenheimMicrocopy.VIOLATIONS.of("shared_folder_fixed"));
                }
            }
            Violations secrets = RemoteFolders.secretsRefused(row);
            if (!secrets.isEmpty()) {
                throw secrets;
            }
            // Only a save that changes the size limit reaches the folder's filesystem (afterFolderSave).
            context.setAttribute(LIMIT_CHANGED, !Objects.equals(limitOf(row), limitOf(stored)));
            return;
        }
        // An owner is written by the sandbox side alone, at the folder's make: never by an operator or a tenant.
        if (row.get(SharedFolderModel.OWNER_APP_ID) != null && !SandboxFolders.writesOwners()) {
            throw Violations.ofField(SharedFolderModel.OWNER_APP_ID.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_owner_kept"));
        }
        Integer serverId = row.get(SharedFolderModel.SERVER_ID);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        if (server == null) {
            throw Violations.ofField(SharedFolderModel.SERVER_ID.getName(), serverId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_no_server"));
        }
        String name = Objects.requireNonNullElse(row.get(SharedFolderModel.NAME), "").trim();
        Integer owner = row.get(SharedFolderModel.OWNER_APP_ID);
        String own = owner == null ? name : ownName(owner, name);
        if (!NAME.matcher(name).matches() || own == null || !NAME.matcher(own).matches()
                || own.chars().allMatch(Character::isDigit)) {
            throw Violations.ofField(SharedFolderModel.NAME.getName(), name,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_name_invalid"));
        }
        if (owner == null && OWNED.matcher(name).matches()) {
            throw Violations.ofField(SharedFolderModel.NAME.getName(), name,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_name_reserved"));
        }
        for (Row other : model.findOnServer(serverId)) {
            if (name.equalsIgnoreCase(other.get(SharedFolderModel.NAME))) {
                throw Violations.ofField(SharedFolderModel.NAME.getName(), name,
                    HohenheimMicrocopy.VIOLATIONS.of("shared_folder_name_taken").withArg("name", name)
                        .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))));
            }
        }
        row.set(SharedFolderModel.NAME, name);
        // A folder on another machine has no area, size limit or group of this server: its mount, run in the background
        // once this save committed (afterFolderSave), is all of it here.
        if (row.get(SharedFolderModel.REMOTE_KIND) != null) {
            RemoteFolders.checkNew(row);
            return;
        }
        Integer areaId = row.get(SharedFolderModel.AREA_ID);
        if (areaId != null) {
            StorageAreas.Area area = StorageAreas.byId(server, areaId);
            if (area == null) {
                throw Violations.ofField(SharedFolderModel.AREA_ID.getName(), areaId,
                    HohenheimMicrocopy.VIOLATIONS.of("shared_folder_area_unknown")
                        .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))));
            }
            if (area.first()) {
                row.set(SharedFolderModel.AREA_ID, null);
            }
        }
        // The machine's helper hands the number out from its ledger, whichever installation asks (VolumeOperations),
        // for a folder that is there, so the folder is made first; both are given back when this save does not
        // commit: nothing is left holding a number for a folder that is not. Made under the directory's lock, and
        // marked being made until the save's outcome, so no destroy of a removed folder's directory takes it.
        StorageAreas.Area area = areaOf(row, server);
        Claimed claimed = new Claimed(server, StorageAreas.operations(server, area), pathOn(area, name),
            new AtomicBoolean(), new AtomicInteger());
        String directory = directoryKey(server, claimed.path());
        try (KeyedLocks.Held held = DIRECTORY_LOCKS.hold(directory)) {
            // A folder's place is its MACHINE's, not its record's: an Incus host is two records of one machine whose
            // areas lie in one place, so a namesake on the other record would be the same directory (R2 defect 1).
            refuseTakenPlace(server, claimed.path(), directory);
            context.setAttribute(CLAIMED, claimed);
            BEING_MADE.add(directory);
            model.getResolvedDatasource().afterTransactionOutcome(committed -> {
                try {
                    if (!committed) {
                        claimed.giveBack();
                    }
                } finally {
                    BEING_MADE.remove(directory);
                }
            });
            claimed.made().set(claimed.operations().create(claimed.path()));
        }
        // A folder its owner's backup makes again asks back the number it had, so the files it puts back keep their
        // group; that number is the sandbox side's alone to ask (SandboxFolders.restore), never an operator's.
        Integer asked = owner != null && SandboxFolders.writesOwners() ? row.get(SharedFolderModel.GROUP_ID) : null;
        claimed.number().set(claimed.operations().claimGroup(claimed.path(), asked));
        row.set(SharedFolderModel.GROUP_ID, claimed.number().get());
    }

    /**
     * @return the key of a folder directory on a machine, for {@link #DIRECTORY_LOCKS} and {@link #BEING_MADE}: its
     *         machine's ({@link ServerMachines#keyOf}), never its record's, and its path as {@link #holderOnMachine}
     *         compares it
     */
    private static @NonNull String directoryKey(@NonNull Row server, @NonNull String path) {
        return ServerMachines.keyOf(server) + "\t" + path.toLowerCase(Locale.ROOT);
    }

    /**
     * Refuses a new folder whose directory a folder of any record of its server's machine holds or is making.
     *
     * @throws Violations {@code shared_folder_place_taken} naming the folder holding it, or
     *                    {@code shared_folder_place_making}
     */
    private static void refuseTakenPlace(@NonNull Row server, @NonNull String path, @NonNull String directory) {
        Row holder = holderOnMachine(server, path, null);
        if (holder != null) {
            throw Violations.ofField(SharedFolderModel.NAME.getName(), PosixPaths.nameOf(path),
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_place_taken").withArg("path", path)
                    .withArg("folder", named(holder)).withArg("server", serverNameOf(holder)));
        }
        if (BEING_MADE.contains(directory)) {
            throw Violations.ofField(SharedFolderModel.NAME.getName(), PosixPaths.nameOf(path),
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_place_making").withArg("path", path));
        }
    }

    /**
     * Destroys a removed folder's directory, unless a folder holds it again: one stored on any record of its machine,
     * or one whose save is making it, looked at under the lock that save's create takes, right before the destroy.
     *
     * @return false when a folder holds the directory again, which then is left as it is
     */
    private static boolean destroyUnheld(@NonNull Row server, StorageAreas.@NonNull Area area, @NonNull String path) {
        String directory = directoryKey(server, path);
        try (KeyedLocks.Held held = DIRECTORY_LOCKS.hold(directory)) {
            if (BEING_MADE.contains(directory) || holderOnMachine(server, path, null) != null) {
                return false;
            }
            StorageAreas.operations(server, area).destroy(path);
            return true;
        }
    }

    /**
     * The stored folder living at a path of a machine: a folder of any record of the server's machine
     * ({@link ServerMachines#recordsOf}), never one on another machine, its path compared without case as the per
     * record name rule (M023 shared_folders_name) compares names.
     *
     * @param besides a folder left out (one being removed), null for none
     * @return that folder, null when none holds the path
     */
    private static @Nullable Row holderOnMachine(@NonNull Row server, @NonNull String path, @Nullable Integer besides) {
        List<Integer> records = new ArrayList<>();
        for (Row record : ServerMachines.recordsOf(server)) {
            records.add(record.get(HostModel.ID));
        }
        List<Row> folders = new ArrayList<>();
        for (Row folder : Models.get(SharedFolderModel.class).find().noCache()
                .where(SharedFolderModel.SERVER_ID.in(records)).all()) {
            if (!RemoteFolders.isRemote(folder) && !Objects.equals(folder.get(SharedFolderModel.ID), besides)) {
                folders.add(folder);
            }
        }
        Map<Integer, StorageAreas.Area> areas = areasOf(folders);
        for (Row folder : folders) {
            StorageAreas.Area area = areas.get(folder.get(SharedFolderModel.ID));
            if (area != null && path.equalsIgnoreCase(pathOn(area, folder.get(SharedFolderModel.NAME)))) {
                return folder;
            }
        }
        return null;
    }

    /** @return a folder as a sentence names it: its code and its name */
    private static @NonNull String named(@NonNull Row folder) {
        String code = RecordCodes.codeUnjudged(SharedFolderModel.MODEL_ID,
            String.valueOf((Object) folder.get(SharedFolderModel.ID)));
        String name = folder.get(SharedFolderModel.NAME);
        return code == null ? name : code + " " + name;
    }

    /** @return the name of the server a folder lives on, blank for one that went */
    private static @NonNull String serverNameOf(@NonNull Row folder) {
        Row server = serverOf(folder);
        return server == null ? "" : String.valueOf((Object) server.get(HostModel.NAME));
    }

    /**
     * A number claimed for a folder being made, and whether its save made the folder's directory.
     *
     * AIDEV-NOTE: the save runs in a transaction (SharedFolderModel saves atomically), so a refusal after the claim (a
     * later hook, the insert, the folder's group in {@link #afterFolderSave}) rolls the row back and lands here: the
     * directory goes only when this save made it, and the number only once the directory is gone, as the helper's
     * release refuses while it is there. A number not given back now (a helper older than
     * PrivilegedHelper.GROUP_RELEASE_SINCE, a server not answering) is recorded as a removed folder's
     * (SharedGroupReleaseModel), so the settling gives it back later, its directory removed first where it stayed.
     *
     * @param number the number the claim answered, 0 before it answered
     */
    private record Claimed(@NonNull Row server, @NonNull VolumeOperations operations, @NonNull String path,
                           @NonNull AtomicBoolean made, @NonNull AtomicInteger number) {

        void giveBack() {
            boolean left = this.made.get();
            try (KeyedLocks.Held held = DIRECTORY_LOCKS.hold(directoryKey(this.server, this.path))) {
                if (left) {
                    this.operations.destroy(this.path);
                    left = false;
                }
                if (this.number.get() > 0) {
                    this.operations.releaseGroup(this.path);
                }
            } catch (RuntimeException failed) {
                // After the transaction, with nobody left to tell: the settling takes over what stays.
                Blast.log("SHARED FOLDER: the number claimed for", this.path, "was not given back yet -",
                    failed.getMessage());
                if (this.number.get() > 0) {
                    recordRelease(this.server.get(HostModel.ID), this.path, this.number.get(),
                        left ? LeftReason.NOT_REMOVED : null);
                }
            }
        }
    }

    /**
     * Records the number a removed folder held on its server until the settling gives it back, replacing an older
     * record of the same path.
     *
     * @param left why its directory is still there, null once it is gone
     */
    private static void recordRelease(int serverId, @NonNull String path, @Nullable Integer group,
                                      @Nullable LeftReason left) {
        SharedGroupReleaseModel releases = Models.get(SharedGroupReleaseModel.class);
        releases.find().where(SharedGroupReleaseModel.SERVER_ID.eq(serverId))
            .where(SharedGroupReleaseModel.HOST_PATH.eq(path)).delete();
        Row release = releases.createEmptyRow();
        release.set(SharedGroupReleaseModel.SERVER_ID, serverId);
        release.set(SharedGroupReleaseModel.HOST_PATH, path);
        release.set(SharedGroupReleaseModel.GROUP_ID, group);
        release.set(SharedGroupReleaseModel.LEFT_REASON, left == null ? null : left.name());
        releases.save(release);
    }

    /**
     * Gives a folder just made its size limit and its group (made in {@link #beforeFolderWrite}), and follows a changed
     * size limit; a save that changes no limit never touches the filesystem. The area's own operations refuse in words
     * what its filesystem cannot do.
     */
    private static void afterFolderSave(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        Row server = Objects.requireNonNull(serverOf(row), "a shared folder's server");
        if (RemoteFolders.isRemote(row)) {
            // Mounted after every save that committed, in the background, which does nothing while it is mounted: what
            // came of it is stored on the folder, never waited for here (RemoteFolders).
            RemoteFolders.mountAfterSave(row.get(SharedFolderModel.ID));
            return;
        }
        boolean made = context.getAttribute(CLAIMED) instanceof Claimed;
        if (!made && !Boolean.TRUE.equals(context.getAttribute(LIMIT_CHANGED))) {
            return;
        }
        StorageAreas.Area area = areaOf(row, server);
        VolumeOperations operations = StorageAreas.operations(server, area);
        String path = pathOn(area, row.get(SharedFolderModel.NAME));
        Long limit = limitOf(row);
        if (made) {
            if (limit != null) {
                operations.setQuota(path, limit);
            }
            operations.share(path, row.get(SharedFolderModel.GROUP_ID));
        } else {
            operations.setQuota(path, limit);
        }
    }

    /**
     * Makes a folder that went with its storage again, empty, with its size limit and its group, because a person says
     * so: its files can then be copied back and the apps using it may start. It starts none of them itself.
     *
     * @throws Violations {@code shared_folder_there} for one that is not gone, {@code shared_folder_unread} where its
     *                    server did not say
     */
    public static @NonNull Microcopy makeAgain(@NonNull Row folder) {
        Row server = Objects.requireNonNull(serverOf(folder), "a shared folder's server");
        String name = folder.get(SharedFolderModel.NAME);
        StorageAreas.Area area = areaOf(folder, server);
        String path = pathOn(area, name);
        try (KeyedLocks.Held held = DIRECTORY_LOCKS.hold(directoryKey(server, path))) {
            Boolean gone = AreaData.gone(folder, server);
            if (!Boolean.TRUE.equals(gone)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(gone == null ? "shared_folder_unread"
                    : "shared_folder_there").withArg("folder", name));
            }
            VolumeOperations operations = StorageAreas.operations(server, area);
            boolean made = operations.create(path);
            try {
                int group = operations.claimGroup(path, folder.get(SharedFolderModel.GROUP_ID));
                Long limit = limitOf(folder);
                if (limit != null) {
                    operations.setQuota(path, limit);
                }
                operations.share(path, group);
            } catch (RuntimeException failed) {
                // A folder left without its group would let its apps start on it.
                if (made) {
                    operations.destroy(path);
                }
                throw failed;
            }
        }
        return HohenheimMicrocopy.SHARED_FOLDER.of("sf_made_again").withArg("folder", name);
    }

    /** @return the folder's size limit in bytes, null for none */
    private static @Nullable Long limitOf(@NonNull Row folder) {
        Long quota = folder.get(SharedFolderModel.QUOTA_BYTES);
        return quota == null || quota <= 0 ? null : quota;
    }

    /**
     * Settles every shared folder of this installation against its machine's ledger, at boot and daily
     * (SettleSharedGroups): each folder is entered with its OWN number, and each number a removed folder of this
     * installation held and its removal could not give back (SharedGroupReleaseModel) is given back.
     *
     * AIDEV-NOTE: the claim names the row's number, so a machine whose ledger or folder says another, or where
     * another folder holds it, refuses; that refusal is the folder's own (its ledger_refusal, said on its page), as
     * nothing here can choose between the two numbers. A server whose helper does not do the verb yet is asked again
     * at a later run. Only a line this installation recorded, still in the ledger with the number it recorded, is
     * released, each on its own; the helper refuses while its folder is there or its storage area is not mounted.
     */
    public static void settleLedgers() {
        SharedFolderModel model = Models.get(SharedFolderModel.class);
        Map<Integer, List<Row>> byServer = new LinkedHashMap<>();
        for (Row folder : model.find().noCache().all()) {
            Integer serverId = folder.get(SharedFolderModel.SERVER_ID);
            // A folder of another machine holds no number of the ledger.
            if (serverId != null && !RemoteFolders.isRemote(folder)) {
                byServer.computeIfAbsent(serverId, id -> new ArrayList<>()).add(folder);
            }
        }
        // A path a folder of ANY record of a machine holds is never given back or destroyed by another record's
        // settling: an Incus host's two records share their areas (R2 defect 1).
        List<Row> servers = Models.get(HostModel.class).find().noCache().all();
        Map<String, Set<String>> heldOnMachines = new HashMap<>();
        for (Row server : servers) {
            Set<String> held = heldOnMachines.computeIfAbsent(ServerMachines.keyOf(server),
                key -> new LinkedHashSet<>());
            for (Row folder : byServer.getOrDefault((Integer) server.get(HostModel.ID), List.of())) {
                held.add(hostPathOf(folder));
            }
        }
        for (Row server : servers) {
            if (PrivilegedHelperCheck.verbRefusal(PrivilegedHelperCheck.askedForVerb(server,
                    PrivilegedHelper.Verb.VOLUME_GROUP), PrivilegedHelper.Verb.VOLUME_GROUP) != null) {
                continue;
            }
            for (Row folder : byServer.getOrDefault((Integer) server.get(HostModel.ID), List.of())) {
                String path = hostPathOf(folder);
                String refusal = null;
                try {
                    StorageAreas.operations(server, areaOf(folder, server)).claimGroup(path,
                        folder.get(SharedFolderModel.GROUP_ID));
                } catch (RuntimeException refused) {
                    refusal = HohenheimViolations.reasonOf(refused);
                }
                if (!Objects.equals(refusal, folder.get(SharedFolderModel.LEDGER_REFUSAL))) {
                    model.find().where(SharedFolderModel.ID.eq(folder.get(SharedFolderModel.ID)))
                        .assign(SharedFolderModel.LEDGER_REFUSAL, refusal).updateAll();
                }
            }
            giveBackReleases(server, heldOnMachines.getOrDefault(ServerMachines.keyOf(server), Set.of()));
        }
    }

    /**
     * Gives back each number a removed folder of this installation held on the server, recorded at its removal:
     * each line on its own, a refusal (the folder there, its area not mounted) logged and kept for the next settling.
     * A folder whose directory its removal could not destroy ({@link SharedGroupReleaseModel#LEFT_REASON}) is
     * destroyed first; until it is gone it stays named on the server's page and its number stays held, also while a
     * folder made since holds its path again (which its note then says).
     *
     * @param held the paths this installation's rows of the server's machine hold now, any record's, never released
     */
    private static void giveBackReleases(@NonNull Row server, @NonNull Set<String> held) {
        SharedGroupReleaseModel releases = Models.get(SharedGroupReleaseModel.class);
        List<Row> recorded = releases.find().noCache()
            .where(SharedGroupReleaseModel.SERVER_ID.eq(server.get(HostModel.ID))).all();
        if (recorded.isEmpty()) {
            return;
        }
        List<Row> destroyed = new ArrayList<>();
        for (Row release : recorded) {
            String path = release.get(SharedGroupReleaseModel.HOST_PATH);
            if (release.get(SharedGroupReleaseModel.LEFT_REASON) == null) {
                destroyed.add(release);
                continue;
            }
            try {
                StorageAreas.Area area = held.contains(path) ? null : areaHolding(server, path);
                if (held.contains(path) || (area != null && !destroyUnheld(server, area, path))) {
                    leftBecause(release, LeftReason.IN_USE_AGAIN);
                    Blast.log("SHARED FOLDER:", path, "on", server.get(HostModel.NAME), "is left: a folder made since",
                        "holds it again, with what its removed folder held");
                } else if (area == null) {
                    leftBecause(release, LeftReason.AREA_GONE);
                    Blast.log("SHARED FOLDER:", path, "on", server.get(HostModel.NAME), "is left: no storage area of",
                        "the server holds it any more");
                } else {
                    leftBecause(release, null);
                    destroyed.add(release);
                    Blast.log("SHARED FOLDER: removed", path, "on", server.get(HostModel.NAME),
                        "- its folder's removal had left it");
                }
            } catch (RuntimeException still) {
                leftBecause(release, LeftReason.NOT_REMOVED);
                Blast.log("SHARED FOLDER:", path, "on", server.get(HostModel.NAME), "is still left -",
                    still.getMessage());
            }
        }
        if (destroyed.isEmpty()) {
            return;
        }
        // A helper older than the release keeps every recorded number for a later settling, quietly: the server's
        // helper check is what says to run the installer, never a log line per row per run (review of 2026-12-08).
        if (PrivilegedHelperCheck.verbRefusal(PrivilegedHelperCheck.askedForVerb(server,
                PrivilegedHelper.Verb.VOLUME_GROUP, PrivilegedHelper.GROUP_RELEASE_SINCE),
                PrivilegedHelper.Verb.VOLUME_GROUP, PrivilegedHelper.GROUP_RELEASE_SINCE) != null) {
            return;
        }
        Map<String, Integer> ledger;
        VolumeOperations operations;
        try {
            operations = StorageAreas.operations(server, StorageAreas.first(server));
            ledger = operations.sharedGroups();
        } catch (RuntimeException unread) {
            Blast.log("SHARED FOLDER: the ledger of", server.get(HostModel.NAME), "was not read -",
                unread.getMessage());
            return;
        }
        for (Row release : destroyed) {
            String path = release.get(SharedGroupReleaseModel.HOST_PATH);
            Integer group = release.get(SharedGroupReleaseModel.GROUP_ID);
            try {
                if (!held.contains(path) && Objects.equals(ledger.get(path), group)) {
                    operations.releaseGroup(path);
                    Blast.log("SHARED FOLDER: gave back number", group, "of", path, "on",
                        server.get(HostModel.NAME), "- its folder is gone");
                }
                // Given back now, held by a row of the path again, or no longer named with this number in the
                // ledger: nothing is left to give back.
                releases.find().where(SharedGroupReleaseModel.ID.eq(release.get(SharedGroupReleaseModel.ID)))
                    .delete();
            } catch (RuntimeException kept) {
                Blast.log("SHARED FOLDER: the number of", path, "on", server.get(HostModel.NAME),
                    "was not given back yet -", kept.getMessage());
            }
        }
    }

    /**
     * Why a removed folder's directory is still on its server, as its release row keeps it
     * ({@link SharedGroupReleaseModel#LEFT_REASON}): each member names its words, the server's own text going to the
     * log only. A stored value no member has reads as {@link #NOT_REMOVED}.
     */
    public enum LeftReason {

        /** The server did not remove it, or could not be asked. */
        NOT_REMOVED("shared_folder_left_not_removed"),

        /** No storage area of the server holds its path any more. */
        AREA_GONE("shared_folder_left_area_gone"),

        /** A folder made since holds its path again, and with it what the removed folder held. */
        IN_USE_AGAIN("shared_folder_left_in_use_again");

        private final @NonNull String key;

        LeftReason(@NonNull String key) {
            this.key = key;
        }

        /** @return the reason in its reader's words */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of(this.key);
        }

        /** @return the member a stored value names */
        static @NonNull LeftReason of(@NonNull String stored) {
            LeftReason known = StoredEnum.fromStored(values(), LeftReason::name, stored,
                "left reason", "a folder's release");
            return known != null ? known : NOT_REMOVED;
        }
    }

    /**
     * A removed folder whose directory is still on its server.
     *
     * @param path   its directory there
     * @param reason why it is still there, as its removal or the last settling met it
     */
    public record Left(@NonNull String path, @NonNull LeftReason reason) {
    }

    /** @return the removed folders whose directory is still on the server, oldest first */
    public static @NonNull List<Left> leftOn(@NonNull Row server) {
        List<Left> left = new ArrayList<>();
        for (Row release : Models.get(SharedGroupReleaseModel.class).find().noCache()
                .where(SharedGroupReleaseModel.SERVER_ID.eq(server.get(HostModel.ID)))
                .where(SharedGroupReleaseModel.LEFT_REASON.isNotNull()).all()) {
            left.add(new Left(release.get(SharedGroupReleaseModel.HOST_PATH),
                LeftReason.of(release.get(SharedGroupReleaseModel.LEFT_REASON))));
        }
        return left;
    }

    /** Records why the release's folder directory is still there, null once it is gone. */
    private static void leftBecause(@NonNull Row release, @Nullable LeftReason reason) {
        Models.get(SharedGroupReleaseModel.class).find()
            .where(SharedGroupReleaseModel.ID.eq(release.get(SharedGroupReleaseModel.ID)))
            .assign(SharedGroupReleaseModel.LEFT_REASON, reason == null ? null : reason.name()).updateAll();
    }

    /** @return the server's storage area a shared folder of that path lives on, null when none holds it any more */
    private static StorageAreas.@Nullable Area areaHolding(@NonNull Row server, @NonNull String path) {
        for (StorageAreas.Area area : StorageAreas.of(server)) {
            if (pathOn(area, PosixPaths.nameOf(path)).equals(path)) {
                return area;
            }
        }
        return null;
    }

    private static void beforeFolderRemove(@NonNull RemoveFromDatasource context) {
        List<Gone> doomed = new ArrayList<>();
        context.eachDoomedRow(row -> {
            Integer id = row.get(SharedFolderModel.ID);
            if (id == null) {
                return;
            }
            requireUnused(row);
            Row server = serverOf(row);
            if (server != null) {
                boolean remote = RemoteFolders.isRemote(row);
                StorageAreas.Area area = remote ? null : areaOf(row, server);
                Row pool = area == null ? null : DiskPools.keepingPoolAt(server, area.root());
                if (pool != null && DiskPools.State.ofToken(pool.get(DiskPoolModel.STATE))
                        != DiskPools.State.TAKING_APART) {
                    // Its files are the drives' own: removing it would delete them, and the helper refuses it, so it
                    // goes only with its pool (whose release gives its numbers back), refused here before anything.
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("shared_folder_pool_drives")
                        .withArg("name", String.valueOf((Object) row.get(SharedFolderModel.NAME)))
                        .withArg("pool", String.valueOf((Object) pool.get(DiskPoolModel.NAME))));
                }
                if (pool != null) {
                    // Taken apart: the machine let go of it and its numbers already; only its row goes.
                    return;
                }
                String path = remote ? RemoteFolders.nameOf(row)
                    : pathOn(Objects.requireNonNull(area), row.get(SharedFolderModel.NAME));
                // Before the statement, said to the caller beside the delete's answer: a place another record of the
                // machine holds stays whole, and a directory that is no longer there is said gone before, never
                // claimed as removed now (an operation claims only what it established).
                Row holder = remote ? null : holderOnMachine(server, path, id);
                boolean absent = !remote && holder == null
                    && Boolean.FALSE.equals(presentOn(server, Objects.requireNonNull(area), path));
                String name = row.get(SharedFolderModel.NAME);
                if (holder != null) {
                    OperationTold.tell(HohenheimMicrocopy.SHARED_FOLDER.of("shared_folder_gone_held")
                        .withArg("name", name).withArg("path", path).withArg("folder", named(holder))
                        .withArg("server", serverNameOf(holder)));
                } else if (absent) {
                    OperationTold.tell(HohenheimMicrocopy.SHARED_FOLDER.of("shared_folder_gone_absent")
                        .withArg("name", name).withArg("path", path));
                }
                doomed.add(new Gone(server, area, path, row.get(SharedFolderModel.GROUP_ID), id, holder != null,
                    absent));
            }
        });
        context.setAttribute(DOOMED, List.copyOf(doomed));
    }

    /**
     * Refuses taking a folder away while an app uses it, naming the apps.
     *
     * @throws Violations {@code shared_folder_in_use}
     */
    public static void requireUnused(@NonNull Row folder) {
        List<String> apps = new ArrayList<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOf(folder.get(SharedFolderModel.ID))) {
            Row app = Models.get(InstanceModel.class).findById(use.get(SharedFolderUseModel.INSTANCE_ID));
            apps.add(app == null ? String.valueOf((Object) use.get(SharedFolderUseModel.INSTANCE_ID))
                : InstanceModel.nameOf(app));
        }
        if (!apps.isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("shared_folder_in_use")
                .withArg("name", String.valueOf((Object) folder.get(SharedFolderModel.NAME)))
                .withArg("count", apps.size()).withArg("apps", String.join(", ", apps)));
        }
    }

    /**
     * Whether a folder's directory is on its machine, as its area's storage answers without privilege.
     *
     * @return null when that cannot be told: never read as absent
     */
    private static @Nullable Boolean presentOn(@NonNull Row server, StorageAreas.@NonNull Area area,
                                               @NonNull String path) {
        try {
            return StorageAreas.operations(server, area).present(path);
        } catch (RuntimeException unknown) {
            Blast.log("SHARED FOLDER: whether", path, "is on", server.get(HostModel.NAME), "is not known -",
                unknown.getMessage());
            return null;
        }
    }

    /**
     * One folder a removal takes, kept from before its statement to after it; no area for one on another machine.
     *
     * @param kept   another record's folder of the machine holds its place, which the removal leaves whole, its
     *               number included
     * @param absent its directory was no longer there, so nothing is destroyed and only its number is given back
     */
    private record Gone(@NonNull Row server, StorageAreas.@Nullable Area area, @NonNull String path,
                        @Nullable Integer group, int id, boolean kept, boolean absent) {
    }

    /**
     * Records the number each removed folder held (SharedGroupReleaseModel) with the removal of its row, and once that
     * committed deletes the folder and its files on its area and gives the number back, forgetting the record: a
     * removal rolled back keeps the folder its row still names, and a give-back that failed is the settling's.
     */
    private static void afterFolderRemove(@NonNull RemoveFromDatasource context) {
        if (!(context.getAttribute(DOOMED) instanceof List<?> doomed) || doomed.isEmpty()) {
            return;
        }
        SharedGroupReleaseModel releases = Models.get(SharedGroupReleaseModel.class);
        for (Object each : doomed) {
            if (each instanceof Gone gone) {
                if (gone.area() == null || gone.kept()) {
                    // A folder of another machine held no number of the ledger; a place another record's folder
                    // holds keeps its number with it.
                    continue;
                }
                recordRelease(gone.server().get(HostModel.ID), gone.path(), gone.group(), null);
            }
        }
        Models.get(SharedFolderModel.class).getResolvedDatasource().afterTransactionOutcome(committed -> {
            if (!committed) {
                return;
            }
            for (Object each : doomed) {
                if (each instanceof Gone gone && gone.area() == null) {
                    // Forgotten: its mount goes, nothing on the other machine is touched.
                    RemoteFolders.forget(gone.server(), gone.path(), gone.id());
                } else if (each instanceof Gone gone && !gone.kept()) {
                    LeftReason left = null;
                    try {
                        if (!gone.absent() && !destroyUnheld(gone.server(), gone.area(), gone.path())) {
                            left = LeftReason.IN_USE_AGAIN;
                        }
                    } catch (RuntimeException failed) {
                        left = LeftReason.NOT_REMOVED;
                        Blast.log("SHARED FOLDER: left", gone.path(), "on", gone.server().get(HostModel.NAME), "-",
                            failed.getMessage());
                    }
                    if (left != null) {
                        // A removal never waits on its machine: the release row says the folder is left, the server's
                        // page names it, and the next settling (settleLedgers) removes it, then gives its number back.
                        releases.find().where(SharedGroupReleaseModel.SERVER_ID.eq(gone.server().get(HostModel.ID)))
                            .where(SharedGroupReleaseModel.HOST_PATH.eq(gone.path()))
                            .assign(SharedGroupReleaseModel.LEFT_REASON, left.name()).updateAll();
                        continue;
                    }
                    try {
                        // Given back only once the folder is gone: a number still on disk stays held on its machine.
                        StorageAreas.operations(gone.server(), gone.area()).releaseGroup(gone.path());
                        releases.find().where(SharedGroupReleaseModel.SERVER_ID.eq(gone.server().get(HostModel.ID)))
                            .where(SharedGroupReleaseModel.HOST_PATH.eq(gone.path())).delete();
                    } catch (RuntimeException failed) {
                        // The folder is gone; the number recorded is given back by the next settling (settleLedgers).
                        Blast.log("SHARED FOLDER: the number of", gone.path(), "on",
                            gone.server().get(HostModel.NAME), "was not given back yet -", failed.getMessage());
                    }
                }
            }
        });
    }

    // -- the uses' rules ----------------------------------------------------------------------

    private static void beforeUseWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        SharedFolderUseModel model = Models.get(SharedFolderUseModel.class);
        Row stored = StoredRows.of(model, row);
        if (stored != null && (row.changes(SharedFolderUseModel.FOLDER_ID, stored)
                || row.changes(SharedFolderUseModel.INSTANCE_ID, stored))) {
            throw Violations.ofField(SharedFolderUseModel.INSTANCE_ID.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_fixed"));
        }
        Integer folderId = row.afterWrite(SharedFolderUseModel.FOLDER_ID, stored);
        Row folder = folderId == null ? null : Models.get(SharedFolderModel.class).findById(folderId);
        if (folder == null) {
            throw Violations.ofField(SharedFolderUseModel.FOLDER_ID.getName(), folderId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_no_folder"));
        }
        Integer appId = row.afterWrite(SharedFolderUseModel.INSTANCE_ID, stored);
        Row app = appId == null ? null : Models.get(InstanceModel.class).findById(appId);
        if (app == null) {
            throw Violations.ofField(SharedFolderUseModel.INSTANCE_ID.getName(), appId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_no_app"));
        }
        String folderName = String.valueOf((Object) folder.get(SharedFolderModel.NAME));
        String appName = InstanceModel.nameOf(app);
        if (HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID))
                != HostModel.canonicalHostId(folder.get(SharedFolderModel.SERVER_ID))) {
            throw Violations.ofField(SharedFolderUseModel.INSTANCE_ID.getName(), appId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_other_server").withArg("app", appName)
                    .withArg("folder", folderName));
        }
        InstanceKindHandler handler = InstanceKinds.handlerOf(app);
        if (handler == null || !handler.supportsVolumes()) {
            throw Violations.ofField(SharedFolderUseModel.INSTANCE_ID.getName(), appId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_no_folders").withArg("app", appName));
        }
        // Read only is the mount, so it is offered only where the app's root cannot undo it (a privileged system
        // container's can): such an app reads and writes, or does without.
        if (!Boolean.TRUE.equals(row.afterWrite(SharedFolderUseModel.WRITES, stored))
                && !handler.keepsMountsReadOnly(InstanceModel.settingsOf(app))) {
            throw Violations.ofField(SharedFolderUseModel.WRITES.getName(), false,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_reads_undone").withArg("app", appName)
                    .withArg("folder", folderName));
        }
        // A folder an app owns is used by that app's computers alone, whoever writes the use, an operator included.
        Integer owner = folder.get(SharedFolderModel.OWNER_APP_ID);
        if (owner != null && !owner.equals(app.get(InstanceModel.OWNER_APP_ID))) {
            throw Violations.ofField(SharedFolderUseModel.INSTANCE_ID.getName(), appId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_not_owners").withArg("app", appName)
                    .withArg("folder", folderName));
        }
        // An app whose numbers are shifted on the server writes as a number the other machine does not know, where
        // that machine stores what is written under the writer's numbers (NFS by address; measured on daystrom).
        RemoteFolderKind remote = RemoteFolders.kindOf(folder);
        if (remote != null && remote.storesWritersNumbers()
                && Boolean.TRUE.equals(row.afterWrite(SharedFolderUseModel.WRITES, stored))
                && !handler.writesAsServerNumbers(InstanceModel.settingsOf(app))) {
            throw Violations.ofField(SharedFolderUseModel.WRITES.getName(), true,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_remote_numbers").withArg("app", appName)
                    .withArg("folder", folderName));
        }
        Row pair = stored != null ? stored : model.findPair(folderId, appId);
        if (pair != null && pair.get(SharedFolderUseModel.TAKEN_AWAY_AT) != null) {
            // Taken away while it ran: the app holds it until its next restart, and the row says so until then.
            throw Violations.ofField(SharedFolderUseModel.INSTANCE_ID.getName(), appId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_leaving").withArg("app", appName)
                    .withArg("folder", folderName));
        }
        if (stored == null && pair != null) {
            throw Violations.ofField(SharedFolderUseModel.INSTANCE_ID.getName(), appId,
                HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_twice").withArg("app", appName)
                    .withArg("folder", folderName));
        }
        String inside = Objects.requireNonNullElse(row.afterWrite(SharedFolderUseModel.CONTAINER_PATH,
            stored), "").trim();
        // A path is judged when it is written, never again: a use stored before a stricter rule keeps its path, saves,
        // converges and starts as before until its path itself changes.
        if (stored == null || !inside.equals(stored.get(SharedFolderUseModel.CONTAINER_PATH))) {
            Microcopy refused = pathRefusal(inside);
            if (refused != null) {
                throw Violations.ofField(SharedFolderUseModel.CONTAINER_PATH.getName(), inside, refused);
            }
            Map<Integer, String> together = JUDGED_TOGETHER.get();
            for (Row other : model.findOfApp(appId)) {
                Integer otherFolder = other.get(SharedFolderUseModel.FOLDER_ID);
                String otherPath = together != null && together.containsKey(otherFolder) ? together.get(otherFolder)
                    : other.get(SharedFolderUseModel.CONTAINER_PATH);
                if (!Objects.equals(other.get(SharedFolderUseModel.ID), row.get(SharedFolderUseModel.ID))
                        && other.get(SharedFolderUseModel.TAKEN_AWAY_AT) == null && nested(inside, otherPath)) {
                    throw Violations.ofField(SharedFolderUseModel.CONTAINER_PATH.getName(), inside,
                        HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_path_nested").withArg("path", inside)
                            .withArg("other", otherPath));
                }
            }
        }
        row.set(SharedFolderUseModel.CONTAINER_PATH, inside);
    }

    /**
     * Writes one app's uses as one list: while it runs, each use's path is judged against the others' paths as the
     * list leaves them (by folder), so two uses may swap paths.
     *
     * AIDEV-NOTE: the caller has judged the list itself (no two of it at the same or nested paths); a use of the app
     * outside the list is judged at its stored path.
     */
    public static <T> T judgedTogether(@NonNull Map<Integer, String> pathsByFolder, @NonNull Supplier<T> writes) {
        Map<Integer, String> before = JUDGED_TOGETHER.get();
        JUDGED_TOGETHER.set(Map.copyOf(pathsByFolder));
        try {
            return writes.get();
        } finally {
            JUDGED_TOGETHER.set(before);
        }
    }

    /**
     * THE rule of where a use mounts its folder inside the app: an absolute path of plain segments, never the root, a
     * directory of the guest's own system or a path inside the kernel's trees.
     *
     * @return why the path is refused, null for a path a folder may be mounted at
     */
    public static @Nullable Microcopy pathRefusal(@NonNull String inside) {
        if (!inside.startsWith("/") || inside.equals("/") || inside.contains("//") || inside.endsWith("/")
                || List.of(inside.split("/")).stream().anyMatch(part -> part.equals("..") || part.equals("."))) {
            return HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_path_invalid");
        }
        if (SYSTEM_PATHS.contains(inside) || SYSTEM_TREES.stream().anyMatch(tree -> inside.startsWith(tree + "/"))) {
            return HohenheimMicrocopy.VIOLATIONS.of("shared_folder_use_path_system").withArg("path", inside);
        }
        return null;
    }

    /** @return whether two mount paths are the same or one lies inside the other */
    public static boolean nested(@NonNull String one, @Nullable String other) {
        return other != null && (one.equals(other) || one.startsWith(other + "/") || other.startsWith(one + "/"));
    }

    /** @return the uses of one folder by app id, for a page that lists them */
    public static @NonNull Map<Integer, Row> usesByApp(int folderId) {
        Map<Integer, Row> uses = new LinkedHashMap<>();
        for (Row use : Models.get(SharedFolderUseModel.class).findOf(folderId)) {
            uses.put(use.get(SharedFolderUseModel.INSTANCE_ID), use);
        }
        return uses;
    }

    /**
     * @return whether an app (a release: its application) uses a folder that may be away, taken away or not: one on
     *         another machine, or one whose place is a pool of its server, which closes while a drive is away; or keeps
     *         a folder of its own on a file system mounted on its own ({@link AreaData#mayBeAway})
     */
    public static boolean usesFolderThatMayBeAway(int instanceId) {
        if (AreaData.mayBeAway(instanceId)) {
            return true;
        }
        List<Row> uses = Models.get(SharedFolderUseModel.class).findOfApp(ownerOf(instanceId));
        if (uses.isEmpty()) {
            return false;
        }
        for (Row folder : foldersOf(uses).values()) {
            Row server = RemoteFolders.isRemote(folder) ? null : serverOf(folder);
            if (RemoteFolders.isRemote(folder) || server != null && DiskPools.isPlace(server,
                    areaOf(folder, server).root())) {
                return true;
            }
        }
        return false;
    }

    /** @return the folders of this server a workload of the app mounts ({@link #mountsOf}), in its uses' order */
    static @NonNull List<Row> localFoldersMountedBy(int instanceId) {
        List<Row> folders = new ArrayList<>();
        for (Mount mount : mountsOf(instanceId)) {
            if (mount.group() != null) {
                Row folder = Models.get(SharedFolderModel.class).findById(mount.folderId());
                if (folder != null) {
                    folders.add(folder);
                }
            }
        }
        return folders;
    }

    /** @return the folders on other machines a workload of the app mounts ({@link #mountsOf}), in its uses' order */
    static @NonNull List<Row> remoteFoldersMountedBy(int instanceId) {
        String prefix = PrivilegedHelper.REMOTE_ROOT + "/sf";
        List<Row> folders = new ArrayList<>();
        for (Mount mount : mountsOf(instanceId)) {
            if (mount.group() == null && mount.hostPath().startsWith(prefix)) {
                Row folder = Models.get(SharedFolderModel.class).findById(
                    Integer.parseInt(mount.hostPath().substring(prefix.length())));
                if (folder != null) {
                    folders.add(folder);
                }
            }
        }
        return folders;
    }
}
