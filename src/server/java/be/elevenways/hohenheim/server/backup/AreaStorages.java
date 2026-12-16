package be.elevenways.hohenheim.server.backup;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.server.storage.StorageKinds;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * THE folder storages kept on a storage area of this machine: the area a storage lies on, the folder Hohenheim makes
 * for one there, whether that area is there to be written on, what keeps an area in use, and whether a storage shares
 * drives with an app's data.
 *
 * AIDEV-NOTE: a folder storage is a folder of the controller's own machine, so only the local server's areas count,
 * and its area is READ OFF its folder (the area whose mount point it lies below), never stored twice. While that
 * area's pool is closed or its folder is not there (the empty mount point of a drive that is away), the storage is
 * closed and never opened: opening a folder storage makes its folder, which would land on the system disk beneath the
 * mount point. The folder is made only when an operator puts a storage on an area, through the helper's backups-own,
 * which refuses an area that is not mounted. The first area (the volume root) is the installer's own and never away.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AreaStorages {

    /** The entry and argument naming the storage area a storage is put on, by name or mount point. */
    public static final String AREA = "area";

    /** How long making an area's folder may take: one helper call. */
    private static final long MAKE_SECONDS = 60;

    private AreaStorages() {
    }

    /** @return the folder a storage keeps its backups in on this machine, null for a storage of any other kind */
    public static @Nullable Path folderOf(@NonNull Row storage) {
        Identifier kind;
        try {
            kind = HohenheimStorages.kindOf(storage);
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
        if (!LocalFolderStorageKind.ID.equals(kind)) {
            return null;
        }
        return StorageKinds.localFolder(kind, HohenheimStorages.readableSettings(storage));
    }

    /** @return the folder Hohenheim keeps a storage's backups in on an area */
    public static @NonNull Path folderOn(StorageAreas.@NonNull Area area) {
        return Path.of(area.root(), PrivilegedHelper.BACKUPS_FOLDER);
    }

    /** @return the area of the server a folder lies on (the deepest whose mount point holds it), null for none */
    static StorageAreas.@Nullable Area lyingOn(@NonNull Path folder, @NonNull List<StorageAreas.Area> areas) {
        String path = folder.toString();
        StorageAreas.Area deepest = null;
        for (StorageAreas.Area area : areas) {
            boolean holds = path.equals(area.root()) || path.startsWith(area.root() + "/");
            if (holds && (deepest == null || area.root().length() > deepest.root().length())) {
                deepest = area;
            }
        }
        return deepest;
    }

    /** @return the area of this machine a storage lies on, null for none or a storage that is no folder of it */
    public static StorageAreas.@Nullable Area areaOf(@NonNull Row storage) {
        Path folder = folderOf(storage);
        return folder == null ? null : lyingOn(folder, StorageAreas.of(HostModel.localHostRow()));
    }

    /**
     * Refuses a storage whose area of this machine is not there: {@link #requireThere(Row, Row, HostShell)} on the
     * controller's own machine.
     */
    public static void requireThere(@NonNull Row storage) {
        Row server = HostModel.localHostRow();
        requireThere(storage, server, HostShell.forHost(server));
    }

    /**
     * Refuses a folder storage lying on a further area of {@code server} while that area's pool is closed or its
     * folder is not there; a storage on no such area passes. Nothing is made or written.
     *
     * @param shell the shell of the machine the storage's folder is on
     * @throws Violations {@code backup_target_area_away} naming the storage, its area and why, or for a storage not
     *                    yet stored whose typed folder is not there {@code backup_target_area_choose}: such a folder
     *                    is the area's, made only by putting the storage on the area
     */
    public static void requireThere(@NonNull Row storage, @NonNull Row server, @NonNull HostShell shell) {
        Path folder = folderOf(storage);
        StorageAreas.Area area = folder == null ? null : lyingOn(folder, StorageAreas.of(server));
        if (area == null || area.first()) {
            return;
        }
        Microcopy away = DiskPools.placeAway(server, area.root());
        if (away == null) {
            HostShell.Result probed = shell.run(probe(folder));
            String said = probed.text().trim();
            if (!probed.ok() || !(said.equals(THERE) || said.equals(MISSING))) {
                // The machine did not answer: whether the folder is there is not known, so nothing is opened, and
                // the refusal says it is not known, never that the drive is away.
                away = HohenheimMicrocopy.BACKUP_TARGET.of("area_folder_unknown").withArg("folder", folder.toString())
                    .withArg("detail", said.isEmpty() ? "exit " + probed.exitCode() : said);
            } else if (said.equals(MISSING)) {
                if (storage.get(BackupTargetModel.ID) == null) {
                    throw Violations.ofField(AREA, null, HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_choose")
                        .withArg("folder", folder.toString()).withArg("area", area.words())
                        .withArg("name", area.name()));
                }
                away = HohenheimMicrocopy.BACKUP_TARGET.of("area_folder_missing").withArg("folder", folder.toString());
            }
        }
        if (away != null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_away")
                .withArg("name", String.valueOf((Object) storage.get(BackupTargetModel.NAME)))
                .withArg("area", area.words()).withArg("reason", away));
        }
    }

    /** What {@link #probe} prints for a folder that is there. */
    private static final String THERE = "there";

    /** What {@link #probe} prints for a folder that is not. */
    private static final String MISSING = "missing";

    /** @return the script printing whether a folder is a directory of its own, never a link */
    private static @NonNull String probe(@NonNull Path folder) {
        return "if " + there(folder) + "; then echo " + THERE + "; else echo " + MISSING + "; fi";
    }

    /** @return the test that a folder is a directory of its own, never a link */
    private static @NonNull String there(@NonNull Path folder) {
        String quoted = HostShell.quote(folder.toString());
        return "[ -d " + quoted + " ] && [ ! -L " + quoted + " ]";
    }

    /**
     * Puts a storage on an area of this machine: {@link #putOn(Row, String, Row, HostShell)} on the controller's own.
     */
    public static void putOn(@NonNull Row storage, @NonNull String wanted) {
        Row server = HostModel.localHostRow();
        putOn(storage, wanted, server, HostShell.forHost(server));
    }

    /**
     * Puts a storage on the area of {@code server} a caller names: its kind the folder on this server, its folder the
     * area's {@link PrivilegedHelper#BACKUPS_FOLDER}, made there and given to the service when missing. A storage on
     * that area already stays where it is.
     *
     * @param wanted the area by its name or mount point, as volume_set and shared_folder_set name one
     * @throws Violations naming why, before anything is made: an unknown area, another kind or another folder given,
     *                    a stored storage moving to another area (its backups would stay behind), an area holding
     *                    shared folders only, a closed one, one another storage keeps its backups on, or a folder the
     *                    machine did not make (its words)
     */
    public static void putOn(@NonNull Row storage, @NonNull String wanted, @NonNull Row server,
                             @NonNull HostShell shell) {
        Path folder = judged(storage, wanted, server);
        StorageAreas.Area area = StorageAreas.named(server, wanted);
        HostShell.Result made = shell.run(making(area, folder, shell), MAKE_SECONDS);
        if (!made.ok()) {
            throw Violations.ofField(AREA, wanted, HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_unmade")
                .withArg("folder", folder.toString()).withArg("area", area.words())
                .withArg("reason", made.text().isBlank() ? "exit " + made.exitCode() : made.text().trim()));
        }
        storage.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
        storage.set(BackupTargetModel.SETTINGS, Map.of(LocalFolderStorageKind.FOLDER.getName(), folder.toString()));
    }

    /**
     * @return the folder a storage keeps its backups in on the area named, judged as {@link #putOn} refuses
     * @throws Violations as {@link #putOn} refuses, but for a folder the machine did not make
     */
    private static @NonNull Path judged(@NonNull Row storage, @NonNull String wanted, @NonNull Row server) {
        StorageAreas.Area area = StorageAreas.named(server, wanted);
        Path folder = folderOn(area);
        Object kind = storage.get(BackupTargetModel.KIND);
        if (kind != null && !String.valueOf(kind).isBlank()) {
            Identifier named;
            try {
                named = HohenheimStorages.kindOf(storage);
            } catch (IllegalArgumentException unknown) {
                named = null;
            }
            if (!LocalFolderStorageKind.ID.equals(named)) {
                throw Violations.ofField(BackupTargetModel.KIND.getName(), kind,
                    HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_other_kind").withArg("area", area.words()));
            }
        }
        Object id = storage.get(BackupTargetModel.ID);
        Row stored = id == null ? null : Models.get(BackupTargetModel.class).findById(id);
        Path had = stored == null ? null : folderOf(stored);
        if (had != null && !had.equals(folder)) {
            throw Violations.ofField(AREA, wanted, HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_moves_nothing")
                .withArg("name", String.valueOf((Object) stored.get(BackupTargetModel.NAME)))
                .withArg("folder", had.toString()).withArg("area", area.words()));
        }
        Path given = folderOf(storage);
        if (given != null && !given.equals(folder) && !given.equals(had)) {
            throw Violations.ofField(AREA, wanted, HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_folder_given")
                .withArg("area", area.words()).withArg("folder", folder.toString()));
        }
        if (area.kind().sharedFoldersOnly()) {
            throw Violations.ofField(AREA, wanted, HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_shared_only")
                .withArg("area", area.words()).withArg("kind", area.kind().label()));
        }
        Microcopy away = DiskPools.placeAway(server, area.root());
        if (away != null) {
            throw Violations.ofField(AREA, wanted, HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_closed")
                .withArg("area", area.words()).withArg("reason", away));
        }
        for (Row other : Models.get(BackupTargetModel.class).find().all()) {
            if (!Objects.equals(other.get(BackupTargetModel.ID), id) && folder.equals(folderOf(other))) {
                throw Violations.ofField(AREA, wanted, HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_taken")
                    .withArg("area", area.words())
                    .withArg("other", String.valueOf((Object) other.get(BackupTargetModel.NAME))));
            }
        }
        return folder;
    }

    /**
     * The script making an area's folder the service's own, then judging it so: a root shell makes it itself once a
     * further area reads mounted; the service asks the helper's backups-own, which judges the same; a machine with no
     * helper (a test's) makes it as the service may.
     *
     * AIDEV-NOTE: a folder that is already the caller's is left as it is, so putting a storage on its own area again
     * asks no helper. The no-helper branch judges no mount: it is reached only where no further area can be kept (a
     * service without the helper cannot register one, StorageAreas.register), so in production only a test's machine
     * takes it, its areas plain folders.
     */
    private static @NonNull String making(StorageAreas.@NonNull Area area, @NonNull Path folder,
                                          @NonNull HostShell shell) {
        String quoted = HostShell.quote(folder.toString());
        String own = there(folder) + " && [ -O " + quoted + " ]";
        String make;
        if (shell.elevated()) {
            make = (area.first() ? "" : "mountpoint -q -- " + HostShell.quote(area.root()) + " || { echo "
                + HostShell.quote(area.root() + " is not mounted: its drive is away, so nothing is made there")
                + "; exit 3; }; ") + "mkdir -- " + quoted + " && chmod 0700 -- " + quoted;
        } else {
            make = "if [ -x " + HostShell.quote(PrivilegedHelper.PATH) + " ]; then "
                + PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.BACKUPS_OWN, area.root())
                + "; else mkdir -- " + quoted + " && chmod 0700 -- " + quoted + "; fi";
        }
        return "if ! { " + own + "; }; then " + make + "; fi && " + own + " && [ -w " + quoted + " ]";
    }

    /** @return the names of the storages kept on an area of a server; none for another machine's server */
    public static @NonNull List<String> keptOn(@NonNull Row server, StorageAreas.@NonNull Area area) {
        if (!Objects.equals(server.get(HostModel.ID), HostModel.localHostId())) {
            return List.of();
        }
        List<StorageAreas.Area> areas = StorageAreas.of(server);
        List<String> kept = new ArrayList<>();
        for (Row storage : Models.get(BackupTargetModel.class).find().all()) {
            Path folder = folderOf(storage);
            StorageAreas.Area on = folder == null ? null : lyingOn(folder, areas);
            if (on != null && on.id() == area.id()) {
                kept.add(String.valueOf((Object) storage.get(BackupTargetModel.NAME)));
            }
        }
        return kept;
    }

    /**
     * What an app's read and its form say of where its backups go against where its data is: on the same drives, on
     * other drives, on another machine, or not known; derived from the areas and the drives of their pools, never a
     * second vocabulary of protection.
     *
     * @return the words, null for an app with no storage, no folder of its own, or a storage that is no folder of
     *         this machine (where it lies is that storage's own to know)
     */
    public static @Nullable Microcopy besideData(@NonNull Row app) {
        InstanceBackups.Target target = InstanceBackups.targetOf(app);
        Row storage = target == null ? null : Models.get(BackupTargetModel.class).findById(target.id());
        Path folder = storage == null ? null : folderOf(storage);
        Integer appId = app.get(InstanceModel.ID);
        if (folder == null || appId == null) {
            return null;
        }
        List<Row> volumes = Models.get(InstanceVolumeModel.class).findByInstanceId(appId);
        if (volumes.isEmpty()) {
            return null;
        }
        String named = Objects.requireNonNull(target, "a storage was found by its target").name();
        Integer hostId = app.get(InstanceModel.HOST_ID);
        Row appServer = hostId == null ? null : HostModel.hostsByStoredId(List.of(hostId)).get(hostId);
        if (appServer == null) {
            return HohenheimMicrocopy.INSTANCE.of("backup_beside_unknown").withArg("storage", named);
        }
        if (HostShell.machineOf(appServer) != null) {
            return HohenheimMicrocopy.INSTANCE.of("backup_beside_elsewhere").withArg("storage", named);
        }
        Row local = HostModel.localHostRow();
        StorageAreas.Area storageArea = lyingOn(folder, StorageAreas.of(local));
        Set<String> storageDrives = storageArea == null ? null : drivesOf(local, storageArea);
        boolean known = storageDrives != null;
        for (Row volume : volumes) {
            StorageAreas.Area dataArea = StorageAreas.ofVolume(volume, appServer);
            if (storageArea != null && dataArea.root().equals(storageArea.root())) {
                return HohenheimMicrocopy.INSTANCE.of("backup_beside_same").withArg("storage", named);
            }
            Set<String> dataDrives = drivesOf(appServer, dataArea);
            if (dataDrives == null || storageDrives == null) {
                known = false;
                continue;
            }
            for (String drive : dataDrives) {
                if (storageDrives.contains(drive)) {
                    return HohenheimMicrocopy.INSTANCE.of("backup_beside_same").withArg("storage", named);
                }
            }
        }
        return HohenheimMicrocopy.INSTANCE.of(known ? "backup_beside_other" : "backup_beside_unknown")
            .withArg("storage", named);
    }

    /**
     * @return the drives an area of a server lies on, by serial: its pool's drives where it is a pool's place; null
     *         where they are not known (an area that is no pool's, a pool naming no drive)
     */
    static @Nullable Set<String> drivesOf(@NonNull Row server, StorageAreas.@NonNull Area area) {
        Integer serverId = server.get(HostModel.ID);
        if (serverId == null) {
            return null;
        }
        Map<Integer, Row> pools = new LinkedHashMap<>();
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(serverId)) {
            if (area.root().equals(pool.get(DiskPoolModel.MOUNT_POINT))) {
                pools.put(pool.get(DiskPoolModel.ID), pool);
            }
        }
        if (pools.isEmpty()) {
            return null;
        }
        Set<String> drives = new HashSet<>();
        for (Row drive : Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(serverId))
                .where(HostDriveModel.POOL_ID.in(List.copyOf(pools.keySet()))).all()) {
            String serial = drive.get(HostDriveModel.SERIAL);
            drives.add(serial == null || serial.isBlank() ? String.valueOf((Object) drive.get(HostDriveModel.IDENTITY))
                : serial);
        }
        return drives.isEmpty() ? null : drives;
    }
}
