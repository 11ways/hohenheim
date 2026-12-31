package be.elevenways.hohenheim.server.backup;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.files.SiteFileBackups;
import be.elevenways.hohenheim.server.files.SiteFiles;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.server.storage.StorageKinds;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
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
        Microcopy closed = closed(storage, server, shell);
        if (closed != null) {
            throw Violations.ofForm(closed);
        }
    }

    /**
     * @return why a stored storage lying on a further area of this machine is closed now, in
     *         {@code backup_target_area_away}'s words; null for one that is open or on no such area
     */
    public static @Nullable Microcopy closedWords(@NonNull Row storage) {
        Row server = HostModel.localHostRow();
        return closed(storage, server, HostShell.forHost(server));
    }

    /**
     * The folder a backup to, or a restore from, a storage does its work in on this machine (a guest's export and
     * disks, the tars a restore writes): for a storage on a further storage area, that area's own work folder beside
     * the backups it holds, so the work lands on the drive the backup is written to anyway; else staging_path.
     *
     * AIDEV-NOTE: the first area (the volume root) keeps staging_path, the operator's own choice on that drive. An
     * area's staging folder that cannot be made this process's own (an older helper) falls back to staging_path, as a
     * dump's staging does, said in the log: a backup is never refused for it.
     *
     * @param storage the storage, null for none (a move, a Borg repository)
     * @throws Violations as {@link #requireThere(Row)}, before anything is made: never under an empty mount point
     */
    public static @NonNull Path workRootOf(@Nullable Row storage) {
        StorageAreas.Area area = storage == null ? null : areaOf(storage);
        if (area == null || area.first()) {
            return InstanceBackups.stagingRoot();
        }
        requireThere(storage);
        Path root = Path.of(area.root());
        return DatabaseBackups.ownsAreaStaging(root) ? DatabaseBackups.areaWorkRoot(root)
            : InstanceBackups.stagingRoot();
    }

    /** How far a storage area of this machine is established as there to stage on ({@link #stagingFooting}). */
    public enum StagingFooting {
        /** Its drive is there: this process may make its staging folder itself. */
        ESTABLISHED,
        /** Not known: the empty mount point of a drive that is away looks the same, so only the helper makes it. */
        UNKNOWN,
        /** The place of a pool that is not open: nothing is staged there. */
        CLOSED
    }

    /**
     * How far a storage area of this machine is established as there to stage on: closed on the place of a pool that
     * is not open ({@link DiskPools#placeAway}), established for the first area or a further one holding a folder only
     * ever made while its drive was mounted (its storage's, {@link #folderOn}, or its staging folder), else unknown.
     *
     * AIDEV-NOTE: unknown is never there. A further area's empty mount point, its drive away, lies on the system disk,
     * where anything made would land; its staging folder is then made only by a helper that judges the mount
     * (DatabaseBackups.ownsAreaStaging). As {@link #requireThere}'s own look, a drive taken away right after it is not
     * caught, nor a staging folder an older build made beneath an empty mount point.
     *
     * @param root the area's mount point; one that is no area of this machine is unknown
     */
    public static @NonNull StagingFooting stagingFooting(@NonNull Path root) {
        Row server = HostModel.localHostRow();
        StorageAreas.Area area = lyingOn(root, StorageAreas.of(server));
        if (area == null || !area.root().equals(root.toString())) {
            return StagingFooting.UNKNOWN;
        }
        if (DiskPools.placeAway(server, area.root()) != null) {
            return StagingFooting.CLOSED;
        }
        return area.first() || Files.isDirectory(folderOn(area), LinkOption.NOFOLLOW_LINKS)
            || Files.isDirectory(root.resolve(PrivilegedHelper.STAGING_FOLDER), LinkOption.NOFOLLOW_LINKS)
            ? StagingFooting.ESTABLISHED : StagingFooting.UNKNOWN;
    }

    /** @return {@link #requireThere}'s refusal in words, null for a storage that is there */
    private static @Nullable Microcopy closed(@NonNull Row storage, @NonNull Row server, @NonNull HostShell shell) {
        Path folder = folderOf(storage);
        StorageAreas.Area area = folder == null ? null : lyingOn(folder, StorageAreas.of(server));
        if (area == null || area.first()) {
            return null;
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
        return away == null ? null : HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_away")
            .withArg("name", String.valueOf((Object) storage.get(BackupTargetModel.NAME)))
            .withArg("area", area.words()).withArg("cause", away);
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
        Unfit unfit = unfit(area, server, id);
        if (unfit != null) {
            throw Violations.ofField(AREA, wanted, unfit.refusal());
        }
        return folder;
    }

    /**
     * Why an area cannot hold a storage, as one judgement in two shapes: the refusal a call naming it gets, and the
     * reason a form's choice of areas draws beside it.
     */
    private record Unfit(@NonNull Microcopy refusal, @NonNull Microcopy reason) {
    }

    /**
     * @param storageId the storage put there, null for a new one: its own folder never takes the area
     * @return why the area cannot hold that storage (shared folders only, closed, another storage's already), null
     *         when it can
     */
    private static @Nullable Unfit unfit(StorageAreas.@NonNull Area area, @NonNull Row server,
                                         @Nullable Object storageId) {
        if (area.kind().sharedFoldersOnly()) {
            return new Unfit(HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_shared_only")
                .withArg("area", area.words()).withArg("kind", area.kind().label()),
                HohenheimMicrocopy.BACKUP_TARGET.of("area_unable_shared_only").withArg("kind", area.kind().label()));
        }
        Microcopy away = DiskPools.placeAway(server, area.root());
        if (away != null) {
            return new Unfit(HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_closed")
                .withArg("area", area.words()).withArg("reason", away),
                HohenheimMicrocopy.BACKUP_TARGET.of("area_unable_closed").withArg("reason", away));
        }
        Path folder = folderOn(area);
        for (Row other : Models.get(BackupTargetModel.class).find().all()) {
            if (!Objects.equals(other.get(BackupTargetModel.ID), storageId) && folder.equals(folderOf(other))) {
                String named = String.valueOf((Object) other.get(BackupTargetModel.NAME));
                return new Unfit(HohenheimMicrocopy.VIOLATIONS.of("backup_target_area_taken")
                    .withArg("area", area.words()).withArg("other", named),
                    HohenheimMicrocopy.BACKUP_TARGET.of("area_unable_taken").withArg("other", named));
            }
        }
        return null;
    }

    /**
     * The storage areas of this machine as a form's choice of where a storage keeps its backups: each by its name, its
     * mount point the value ({@link StorageAreas#named} takes it, unique on the machine), described by what matters to
     * backups alone: its room measured now and what its pool protects against, in the words a pool's kind has. An area
     * that cannot hold the storage is offered disabled, its reason the whole of its words, never left out.
     *
     * @param storageId the storage the form edits, null on a create
     */
    public static @NonNull List<FieldOption<String>> choices(@Nullable Object storageId) {
        Row server = HostModel.localHostRow();
        List<FieldOption<String>> options = new ArrayList<>();
        for (StorageAreas.Area area : StorageAreas.of(server)) {
            FieldOption<String> option = FieldOption.of(area.root(), area.name());
            Unfit unfit = unfit(area, server, storageId);
            if (unfit != null) {
                options.add(option.disabledBecause(unfit.reason()));
                continue;
            }
            Microcopy protects = DiskPools.placeProtects(server, area.root());
            options.add(option.withDescription(HohenheimMicrocopy.BACKUP_TARGET.of("area_choice")
                .withArg("room", StorageAreas.roomWords(StorageAreas.spaceOf(server, area)))
                .withArg("protects", protects != null ? protects
                    : HohenheimMicrocopy.BACKUP_TARGET.of("area_protects_unknown"))));
        }
        return options;
    }

    /**
     * @return the mount point of the area of this machine a storage was put on (its folder the one Hohenheim made
     *         there), null for any other storage, a typed folder lying on an area included
     */
    public static @Nullable String putOnRoot(@NonNull Row storage) {
        Path folder = folderOf(storage);
        StorageAreas.Area area = folder == null ? null : lyingOn(folder, StorageAreas.of(HostModel.localHostRow()));
        return area != null && folder.equals(folderOn(area)) ? area.root() : null;
    }

    /**
     * Refuses a change that takes a stored storage's folder off the further area it lies on, to another folder or
     * another kind: its backups stay where they are, so the change would move none of them.
     *
     * AIDEV-NOTE: refused rather than only said (B2, my decision): its backup rows would name a storage that holds
     * none of their copies, and a restore would read their absence. Another place is a new storage; the first area
     * (the installer's own) keeps the change it always had.
     *
     * @throws Violations {@code backup_target_area_stays} naming the storage, its folder and its area
     */
    public static void requireStays(@NonNull Row storage) {
        Object id = storage.get(BackupTargetModel.ID);
        Row stored = id == null ? null : Models.get(BackupTargetModel.class).findById(id);
        Path had = stored == null ? null : folderOf(stored);
        StorageAreas.Area area = had == null ? null : lyingOn(had, StorageAreas.of(HostModel.localHostRow()));
        if (area == null || area.first() || had.equals(folderOf(storage))) {
            return;
        }
        throw Violations.ofField(BackupTargetModel.SETTINGS.getName(), null, HohenheimMicrocopy.VIOLATIONS
            .of("backup_target_area_stays").withArg("name", String.valueOf((Object) stored.get(BackupTargetModel.NAME)))
            .withArg("folder", had.toString()).withArg("area", area.words()));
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
     * What an app's read and its form say of where its backups go against where the data they hold is: on the same
     * drives, on other drives, on another machine, or not known; derived from the drives behind each place, never a
     * second vocabulary of protection.
     *
     * AIDEV-NOTE: only what a backup holds can be lost with it: an app no schedule backs up and of which no complete
     * backup is kept holds no folder in any backup, so nothing is judged (Gobelijn's Jellyfin, 2026-12-18, read "on
     * the same drives" with no backup at all).
     *
     * @return the words, null for an app with no storage, no kept folder (a backup holds no other, InstanceVolumes),
     *         no backup taken or scheduled, or a storage that is no folder of this machine (where it lies is that
     *         storage's own to know)
     */
    public static @Nullable Microcopy besideData(@NonNull Row app) {
        Integer appId = app.get(InstanceModel.ID);
        if (appId == null || !inABackup(appId)) {
            return null;
        }
        InstanceBackups.Target target = InstanceBackups.targetOf(app);
        return beside(target == null ? null
            : Models.get(BackupTargetModel.class).findById(target.id()), app, InstanceVolumes.keptFor(appId));
    }

    /** @return whether a schedule backs the app up or a complete backup of it is kept */
    private static boolean inABackup(int appId) {
        return !BackupSchedules.of(List.of(appId)).isEmpty() || Models.get(InstanceBackupModel.class).find()
            .where(InstanceBackupModel.INSTANCE_ID.eq(appId))
            .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE)).count() > 0;
    }

    /**
     * {@link #besideData} for a database: the storage its dumps go to (its own, else the installation's default)
     * against the folders of the engine serving it (its own, or its database server's), where its data lies.
     *
     * @return the words, null for a temporary database, one whose dumps no storage takes, or one nothing serves yet
     */
    public static @Nullable Microcopy besideDumps(@NonNull Row database) {
        Integer databaseId = database.get(DatabaseModel.ID);
        if (databaseId == null || Boolean.TRUE.equals(database.get(DatabaseModel.EPHEMERAL))) {
            return null;
        }
        Row engine = DatabaseInstances.owned(databaseId);
        Integer engineId = engine == null ? null : engine.get(InstanceModel.ID);
        return engineId == null ? null : beside(DatabaseBackups.targetRowFor(
            database.get(DatabaseModel.BACKUP_TARGET_ID)), engine, InstanceVolumes.declaredFor(engineId));
    }

    /**
     * {@link #besideData} for a static address's own files: the storage their backups go to against where they stand.
     *
     * @return the words, null when no storage takes them, or it is no folder of this machine and not their own storage
     */
    public static @Nullable Microcopy besideFiles(@NonNull Row site) {
        Row storage = SiteFileBackups.targetOf(site);
        if (storage == null) {
            return null;
        }
        String named = String.valueOf((Object) storage.get(BackupTargetModel.NAME));
        Beside beside = Beside.SAME;
        if (!named.equals(SiteFiles.storageNameOf(RawValues.map(site.get(SiteModel.SETTINGS))))) {
            Path folder = folderOf(storage);
            if (folder == null) {
                return null;
            }
            Path files = SiteFiles.folderOf(site);
            Row local = HostModel.localHostRow();
            StorageAreas.Area area = files == null ? null : lyingOn(files, StorageAreas.of(local));
            beside = files == null ? Beside.UNKNOWN
                : besideOn(folder, local, List.of(area != null ? area.root() : files.toString()));
        }
        return besideWords(beside, named);
    }

    /**
     * What the settings page and its read say of where this Hohenheim's own recovery archive goes against where its
     * database lies, as {@link #besideData} says it of an app.
     *
     * @return the words, null while no storage is chosen or the chosen one is no folder of this machine
     */
    public static @Nullable Microcopy besideRecovery() {
        String name = ControlPlaneBackups.configuredDestinationName();
        Row storage = name == null ? null : Models.get(BackupTargetModel.class).find()
            .where(BackupTargetModel.NAME.eq(name)).first();
        Path folder = storage == null ? null : folderOf(storage);
        if (folder == null) {
            return null;
        }
        Row local = HostModel.localHostRow();
        Beside beside;
        try {
            Path database = ControlPlaneBackups.databaseFile().toAbsolutePath().getParent();
            StorageAreas.Area area = lyingOn(database, StorageAreas.of(local));
            beside = besideOn(folder, local, List.of(area != null ? area.root() : database.toString()));
        } catch (IllegalStateException noFile) {
            // A database that is no file of this machine (another engine): where it lies is not known here.
            beside = Beside.UNKNOWN;
        }
        String key = switch (beside) {
            case SAME -> "recovery_beside_same";
            case OTHER -> "recovery_beside_other";
            case ELSEWHERE, UNKNOWN -> "recovery_beside_unknown";
        };
        return HohenheimMicrocopy.BACKUP_TARGET.of(key).withArg("storage", name);
    }

    /**
     * THE derivation of {@link #besideData} and {@link #besideDumps}.
     *
     * @param holder  the app or engine whose folders hold the data
     * @param volumes the folders whose data the storage keeps copies of
     */
    private static @Nullable Microcopy beside(@Nullable Row storage, @NonNull Row holder,
                                              @NonNull List<Row> volumes) {
        Path folder = storage == null ? null : folderOf(storage);
        if (folder == null || volumes.isEmpty()) {
            return null;
        }
        String named = String.valueOf((Object) storage.get(BackupTargetModel.NAME));
        Integer hostId = holder.get(InstanceModel.HOST_ID);
        Row appServer = hostId == null ? null : HostModel.hostsByStoredId(List.of(hostId)).get(hostId);
        List<String> places = new ArrayList<>();
        if (appServer != null && HostShell.machineOf(appServer) == null) {
            for (Row volume : volumes) {
                places.add(StorageAreas.ofVolume(volume, appServer).root());
            }
        }
        return besideWords(besideOn(folder, appServer, places), named);
    }

    private static @NonNull Microcopy besideWords(@NonNull Beside beside, @NonNull String storage) {
        String key = switch (beside) {
            case SAME -> "backup_beside_same";
            case OTHER -> "backup_beside_other";
            case ELSEWHERE -> "backup_beside_elsewhere";
            case UNKNOWN -> "backup_beside_unknown";
        };
        return HohenheimMicrocopy.INSTANCE.of(key).withArg("storage", storage);
    }

    /** Where a storage folder of this machine lies against the data whose copies it keeps. */
    private enum Beside {
        SAME, OTHER, ELSEWHERE, UNKNOWN
    }

    /**
     * THE derivation of every "beside" sentence: by the storage area and the drives behind each place.
     *
     * @param dataServer the server the data lies on, null when it is not known
     * @param places     the places on that server the data lies in: an area's root, or a folder under none
     */
    private static @NonNull Beside besideOn(@NonNull Path folder, @Nullable Row dataServer,
                                            @NonNull List<String> places) {
        if (dataServer == null) {
            return Beside.UNKNOWN;
        }
        if (HostShell.machineOf(dataServer) != null) {
            return Beside.ELSEWHERE;
        }
        Row local = HostModel.localHostRow();
        StorageAreas.Area storageArea = lyingOn(folder, StorageAreas.of(local));
        Set<String> storageDrives = drivesOf(local, folder.toString());
        boolean known = storageDrives != null;
        for (String place : places) {
            if (storageArea != null && place.equals(storageArea.root())) {
                return Beside.SAME;
            }
            Set<String> dataDrives = drivesOf(dataServer, place);
            if (dataDrives == null || storageDrives == null) {
                known = false;
                continue;
            }
            for (String drive : dataDrives) {
                if (storageDrives.contains(drive)) {
                    return Beside.SAME;
                }
            }
        }
        return known ? Beside.OTHER : Beside.UNKNOWN;
    }

    /**
     * @return the drives behind a path of a server, by serial: the drives of the pool whose place holds it, else of the
     *         filesystem mounted deepest above it, else the server's own system drives; null where they are not known
     *         (no drive read, a drive whose holdings are unread, or a RAID set or volume group of another making
     *         whose mount no read names, which may hold it)
     *
     * AIDEV-NOTE: the inventory names a system drive by its system alone (HostDrives.Holds.SYSTEM: root, boot or
     * swap lies on it), never its mounts, so a path under no other mount is taken as the system drives' together; a
     * drive holding only the boot or swap counts among them.
     */
    static @Nullable Set<String> drivesOf(@NonNull Row server, @NonNull String path) {
        Integer serverId = server.get(HostModel.ID);
        if (serverId == null) {
            return null;
        }
        Row pool = null;
        for (Row each : Models.get(DiskPoolModel.class).findByServerId(serverId)) {
            String place = each.get(DiskPoolModel.MOUNT_POINT);
            if (place != null && under(path, place) && (pool == null
                    || place.length() > String.valueOf((Object) pool.get(DiskPoolModel.MOUNT_POINT)).length())) {
                pool = each;
            }
        }
        List<Row> drives = Models.get(HostDriveModel.class).find().where(HostDriveModel.SERVER_ID.eq(serverId)).all();
        Set<String> behind = new HashSet<>();
        if (pool != null) {
            for (Row drive : drives) {
                if (Objects.equals(drive.get(HostDriveModel.POOL_ID), pool.get(DiskPoolModel.ID))) {
                    behind.add(serialOf(drive));
                }
            }
            return behind.isEmpty() ? null : behind;
        }
        String deepest = null;
        boolean opaque = false;
        for (Row drive : drives) {
            String stored = drive.get(HostDriveModel.HOLDS);
            if (stored == null) {
                return null;
            }
            for (HostDrives.Holding holding : HostDrives.holdsOf(stored)) {
                String mount = holding.mount();
                if (holding.kind() == HostDrives.Holds.FILESYSTEM && mount != null && under(path, mount)
                        && (deepest == null || mount.length() > deepest.length())) {
                    deepest = mount;
                }
                opaque |= holding.kind() == HostDrives.Holds.ARRAY || holding.kind() == HostDrives.Holds.GROUP;
            }
        }
        if (deepest == null && opaque) {
            return null;
        }
        for (Row drive : drives) {
            String stored = String.valueOf((Object) drive.get(HostDriveModel.HOLDS));
            for (HostDrives.Holding holding : HostDrives.holdsOf(stored)) {
                if (deepest != null ? holding.kind() == HostDrives.Holds.FILESYSTEM && deepest.equals(holding.mount())
                        : holding.kind() == HostDrives.Holds.SYSTEM) {
                    behind.add(serialOf(drive));
                }
            }
        }
        return behind.isEmpty() ? null : behind;
    }

    /** @return whether a path is a mount point or lies below it */
    private static boolean under(@NonNull String path, @NonNull String mount) {
        return path.equals(mount) || path.startsWith(mount.endsWith("/") ? mount : mount + "/");
    }

    /** @return a drive by its serial, else by its identity */
    private static @NonNull String serialOf(@NonNull Row drive) {
        String serial = drive.get(HostDriveModel.SERIAL);
        return serial == null || serial.isBlank() ? String.valueOf((Object) drive.get(HostDriveModel.IDENTITY))
            : serial;
    }
}
