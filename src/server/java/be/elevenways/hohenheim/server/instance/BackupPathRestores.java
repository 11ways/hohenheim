package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.borg.BorgBackupTree;
import be.elevenways.hohenheim.server.backup.borg.BorgLists;
import be.elevenways.hohenheim.server.backup.borg.BorgRestores;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * One path of a Borg backup put back (design 7.4, board FO144 4e): "as a copy" beside the present one while the app
 * runs, or "here", a fresh backup first, the path fetched beside, then swapped while the app is stopped, the present
 * one kept aside under a dated name.
 *
 * AIDEV-NOTE: everything is refused BEFORE anything is fetched: a path the read list does not hold, a folder the app no
 * longer declares, a parent that is gone, a path through a link, a managed path, more than the folder's limit or its
 * area's room. The fetch lands in {@code .hohenheim-restore-<token>} at the folder's root, and only the Borg helper
 * binding that folder moves it, by renames on one mount, never a copy (BorgRestores.fetchPathTo, swapPath): a
 * driver's copy would lose owners, modes and times. A mount point or another filesystem is refused before the app
 * stops. Each swap's end is the state the helper established; a state it did not establish is said unknown.
 * A path that IS a declared folder is the one-folder restore, never this.
 *
 * AIDEV-NOTE: paths are the backup's own, as its Files tab and file_read show them: {@code /data/<folder>/<rest>}; the
 * app's place for it is the folder's declared mount path joined with the rest.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BackupPathRestores {

    /** Where a backup holds the app's folders: {@code /data/<folder>}. */
    private static final String DATA = "/data/";

    /** The prefix of the folder a fetch lands in. */
    static final String FETCHED = ".hohenheim-restore-";

    private BackupPathRestores() {
    }

    /**
     * One path put back.
     *
     * @param at       where it stands now in the app
     * @param keptAs   where the present one was kept aside, null when none stood there or for a copy
     * @param before   the fresh backup taken first, null when none was needed
     */
    public record Restored(@NonNull String at, @Nullable String keptAs, @Nullable Integer before) {
    }

    /** @return whether a restore's path names an entry inside one of a backup's folders, not a folder itself */
    public static boolean namesAPath(@Nullable String path) {
        return path != null && path.startsWith(DATA) && path.indexOf('/', DATA.length()) > DATA.length()
            && !path.endsWith("/");
    }

    /** @return the name a copy of {@code name} is put back under: the backup's time beside it */
    public static @NonNull String copyName(@NonNull String name, @NonNull Row backup) {
        Instant taken = backup.get(InstanceBackupModel.CREATED_AT);
        return name + "-" + UtcStamp.beside(Objects.requireNonNullElse(taken, Now.instant()), OfficeZone.office());
    }

    /** @return the name the present {@code name} is kept aside under by a restore here at {@code at} */
    public static @NonNull String keptName(@NonNull String name, @NonNull Instant at) {
        return name + "-before-" + UtcStamp.beside(at, OfficeZone.office());
    }

    /** What every check established about one path, before anything is fetched. */
    private record Target(@NonNull Row backup, int appId, @NonNull String serverName, BorgLists.@NonNull Listed listed,
                          @NonNull String path, @NonNull String folder, @NonNull String folderPath,
                          @NonNull String appPath, @NonNull String appParent, @NonNull String name, boolean present) {
    }

    /**
     * Puts the path back beside the present one as {@code <name>-<dd-mm-yyyy-HHmm>} (the backup's time, {@code -2}
     * when taken); the app keeps running and nothing present is touched.
     *
     * @throws Violations naming why, before anything was fetched or after a fetch that left nothing behind
     */
    public static @NonNull Restored copy(int backupId, @NonNull String path) {
        Target target = checked(backupId, path);
        String copy = target.appParent() + "/" + freeName(target, copyName(target.name(), target.backup()));
        putFetched(target, copy);
        return new Restored(copy, null, null);
    }

    /**
     * Puts the path back where it stood: a fresh backup of the app first, the path fetched beside while the app runs,
     * then, the app stopped, the present one renamed to {@code <name>-before-<dd-mm-yyyy-HHmm>} (the restore's time)
     * and the fetched one into its place, and the app started again. A swap that fails, or a start after it that
     * fails, puts both back and starts the app again. When nothing stands at the path, the fetched one is put there
     * with no stop and no fresh backup.
     *
     * @param checked runs once every check held
     * @throws Violations naming why; nothing changed unless it says the present one was put back
     */
    public static @NonNull Restored here(@NonNull InstanceService instances, @NonNull InstanceBackups backups,
                                         int backupId, @NonNull String path, @NonNull Runnable checked) {
        Row backup = Models.get(InstanceBackupModel.class).findById(backupId);
        Integer appId = backup == null ? null : backup.get(InstanceBackupModel.INSTANCE_ID);
        if (appId == null) {
            throw Violations.ofForm(words("backup_not_restorable").withArg("id", backupId));
        }
        // The list is read before the app is claimed: a long read never keeps the app's other work refused. A row that
        // claims a guest is refused without it (checked), so no Borg call is made for it.
        if (BorgRestores.inRepository(backup) && !BorgBackupTree.claimsGuest(backup)) {
            try {
                BorgLists.await(backup);
            } catch (IOException unread) {
                // Said in the checks' own words, under the claim (checked).
            }
        }
        return instances.operations().exclusive(appId, InstanceOperationLock.Contention.REFUSE,
            () -> hereLocked(instances, backups, backupId, path, checked));
    }

    private static @NonNull Restored hereLocked(@NonNull InstanceService instances, @NonNull InstanceBackups backups,
                                                int backupId, @NonNull String path, @NonNull Runnable checked) {
        Target target = checked(backupId, path);
        checked.run();
        if (target.present()) {
            requireNoMountAt(target);
        }
        if (!target.present()) {
            putFetched(target, target.appPath());
            return new Restored(target.appPath(), null, null);
        }
        // The way back first: taken under this restore's own claim of the app, so nothing is written between.
        int before = backups.backupNow(target.appId());
        String into = fetchFolder();
        String fetched = target.folderPath() + "/" + into + "/" + target.name();
        try {
            BorgRestores.fetchPathBeside(target.backup(), target.listed(), target.path(), target.appId(),
                target.serverName(), target.folder(), hostPath(target), into, inFolder(target, target.appPath()));
        } catch (RuntimeException notFetched) {
            removeFetchFolder(target, fetched);
            throw notFetched;
        }
        String kept = target.appParent() + "/" + freeName(target, keptName(target.name(), Now.instant()));
        InstanceService.Resolved resolved = instances.resolve(target.appId());
        boolean wasRunning = resolved.liveStatus().running();
        String prior = String.valueOf((Object) resolved.row().get(InstanceModel.STATUS));
        InstanceMaintenanceWindow.Plan plan = new InstanceMaintenanceWindow.Plan(InstanceModel.STATUS_RESTORING,
            wasRunning, wasRunning ? InstanceModel.STATUS_STOPPED : prior, wasRunning,
            InstanceMaintenanceWindow.Failure.HAND_BACK);
        boolean[] swapped = {false};
        boolean[] leave = {false};
        try {
            InstanceMaintenanceWindow.run(instances, resolved, plan, () -> {
                BorgRestores.Swapped swap = swap(target, target.appPath(), kept, fetched);
                switch (swap.state()) {
                    case SWAPPED -> swapped[0] = true;
                    case UNCHANGED -> throw Violations.ofForm(words("borg_path_not_swapped")
                        .withArg("path", target.appPath()).withArg("reason", reasonOf(swap)));
                    case KEPT_ASIDE -> {
                        leave[0] = true;
                        throw notPutBack(target, kept, reasonOf(swap));
                    }
                    case UNKNOWN -> {
                        leave[0] = true;
                        throw unknownSwap(target, kept, fetched, reasonOf(swap));
                    }
                }
            });
        } catch (IOException | RuntimeException failed) {
            if (!swapped[0]) {
                // Not swapped, its state said; where nothing stands at the path or the state is not known, the
                // fetched entry stays where it is to be found.
                if (!leave[0]) {
                    removeFetchFolder(target, fetched);
                }
                throw failed instanceof RuntimeException runtime ? runtime : new UncheckedIOException(
                    (IOException) failed);
            }
            // Swapped, then the start failed: the present one goes back, and the app is started with it.
            putBack(instances, plan, target, kept, fetched);
            removeFetchFolder(target, fetched);
            throw Violations.ofForm(words("borg_path_start_failed").withArg("path", target.appPath())
                .withArg("reason", String.valueOf(failed.getMessage())));
        }
        removeFetchFolder(target, fetched);
        return new Restored(target.appPath(), kept, before);
    }

    /**
     * Renames the restored entry back to the fetch folder and the kept one into its place, in a window of its own,
     * by the same swap.
     */
    private static void putBack(@NonNull InstanceService instances, InstanceMaintenanceWindow.@NonNull Plan plan,
                                @NonNull Target target, @NonNull String kept, @NonNull String fetched) {
        try {
            InstanceMaintenanceWindow.run(instances, instances.resolve(target.appId()), plan, () -> {
                BorgRestores.Swapped swap = swap(target, target.appPath(), fetched, kept);
                switch (swap.state()) {
                    case SWAPPED -> { }
                    case UNKNOWN -> throw unknownSwap(target, kept, fetched, reasonOf(swap));
                    case UNCHANGED, KEPT_ASIDE -> throw notPutBack(target, kept, reasonOf(swap));
                }
            });
        } catch (IOException | RuntimeException notPutBack) {
            throw notPutBack instanceof Violations said ? said : notPutBack(target, kept,
                Microcopy.literal(String.valueOf(notPutBack.getMessage())));
        }
    }

    /** @return the refusal saying the present one could not be put back and where it is kept */
    private static @NonNull Violations notPutBack(@NonNull Target target, @NonNull String kept,
                                                  @NonNull Microcopy reason) {
        Blast.log("BACKUP: could not put", kept, "back at", target.appPath(), "of app", target.appId());
        return Violations.ofForm(words("borg_path_not_put_back").withArg("path", target.appPath())
            .withArg("kept", kept).withArg("reason", reason));
    }

    /** @return the swap's state, by the helper binding the target's folder; all three paths are the app's */
    private static BorgRestores.@NonNull Swapped swap(@NonNull Target target, @NonNull String present,
                                                      @NonNull String kept, @NonNull String fetched) {
        return BorgRestores.swapPath(target.backup(), target.appId(), target.serverName(), target.folder(),
            hostPath(target), inFolder(target, present), inFolder(target, kept), inFolder(target, fetched));
    }

    private static @NonNull Microcopy reasonOf(BorgRestores.@NonNull Swapped swap) {
        return Objects.requireNonNullElse(swap.reason(), Microcopy.literal(""));
    }

    /** Refuses, before anything stops, a path where another of the app's folders is mounted or one below it. */
    private static void requireNoMountAt(@NonNull Target target) {
        for (Row volume : Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.eq(target.appId())).all()) {
            String mount = volume.get(InstanceVolumeModel.CONTAINER_PATH);
            String at = mount == null ? "" : mount.replaceAll("/+$", "");
            if (at.equals(target.appPath()) || at.startsWith(target.appPath() + "/")) {
                throw Violations.ofForm(words("borg_path_mount_point")
                    .withArg("path", inFolder(target, target.appPath())).withArg("folder", target.folder()));
            }
        }
    }

    /** @return the refusal saying whether the swap happened is not known, and where to look */
    private static @NonNull Violations unknownSwap(@NonNull Target target, @NonNull String kept,
                                                   @NonNull String fetched, @NonNull Microcopy reason) {
        Blast.log("BACKUP: the swap of", target.appPath(), "of app", target.appId(), "ended without its state");
        return Violations.ofForm(words("borg_path_swap_unknown").withArg("path", target.appPath())
            .withArg("kept", kept).withArg("fetched", fetched).withArg("reason", reason));
    }

    /** @return the refusal of a path put back from a backup holding a guest whole */
    private static @NonNull Violations guestWhole(@NonNull Row backup) {
        return Violations.ofForm(words("borg_path_guest_whole").withArg("at", InstanceBackupModel.title(backup)));
    }

    /** Every check of one path, refused in words before anything is fetched. */
    private static @NonNull Target checked(int backupId, @NonNull String path) {
        Row backup = Models.get(InstanceBackupModel.class).findById(backupId);
        if (backup == null || !InstanceBackupModel.isRestorable(backup) || !BorgRestores.inRepository(backup)) {
            throw Violations.ofForm(words("borg_path_not_borg").withArg("id", backupId));
        }
        Integer appId = backup.get(InstanceBackupModel.INSTANCE_ID);
        Row app = appId == null ? null : Models.get(InstanceModel.class).findById(appId);
        if (appId == null || app == null) {
            throw Violations.ofForm(words("backup_not_restorable").withArg("id", backupId));
        }
        // Ruling B5: nothing is destroyed, so backups and files.write, not the whole restore's destroy authority.
        HohenheimAccess.requireOperationCapability(appId, HohenheimCapabilities.BACKUPS);
        HohenheimAccess.requireOperationCapability(appId, HohenheimCapabilities.FILES_WRITE);
        // A guest held whole comes back whole: nothing is written into a running system from outside it, whatever
        // its paths are named. A row's claim refuses before the list is read, so no failed read says otherwise; the
        // archive's own list judges a row that claims nothing, a found one's untrusted manifest too.
        if (BorgBackupTree.claimsGuest(backup)) {
            throw guestWhole(backup);
        }
        BorgLists.Listed listed;
        try {
            listed = BorgLists.await(backup);
        } catch (BorgLists.NotRead unread) {
            throw Violations.ofForm(unread.body());
        } catch (IOException unread) {
            throw Violations.ofForm(words("borg_path_list_unread").withArg("reason", String.valueOf(unread.getMessage())));
        }
        String guest;
        try {
            guest = BorgBackupTree.guestOf(backup, listed);
        } catch (IOException unread) {
            throw new UncheckedIOException(unread);
        }
        if (guest != null) {
            throw guestWhole(backup);
        }
        if (!namesAPath(path)) {
            throw Violations.ofForm(words("borg_path_not_inside_folder").withArg("path", path));
        }
        BorgLists.Item item;
        try {
            item = listed.stat(path);
        } catch (IOException unread) {
            throw new UncheckedIOException(unread);
        }
        if (item == null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_found"));
        }
        String rest = path.substring(DATA.length());
        String folder = rest.substring(0, rest.indexOf('/'));
        String inFolder = rest.substring(folder.length() + 1);
        Row volume = Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.INSTANCE_ID.eq(appId))
            .where(InstanceVolumeModel.NAME.eq(folder)).first();
        String mount = volume == null ? null : volume.get(InstanceVolumeModel.CONTAINER_PATH);
        if (mount == null || mount.isBlank()) {
            throw Violations.ofForm(words("borg_path_folder_gone").withArg("folder", folder));
        }
        String folderPath = mount.length() > 1 && mount.endsWith("/") ? mount.substring(0, mount.length() - 1) : mount;
        String appPath = folderPath + "/" + inFolder;
        String appParent = appPath.substring(0, appPath.lastIndexOf('/'));
        String name = appPath.substring(appPath.lastIndexOf('/') + 1);
        InstanceFiles files = new InstanceFiles();
        FileRoot root = FileRoot.app(appId);
        files.requireChangeable(root, appPath);
        InstanceFiles.Entry parent = files.stat(root, appParent);
        if (parent == null || !"DIRECTORY".equals(parent.kind())) {
            throw Violations.ofForm(words("borg_path_parent_gone").withArg("path", appParent));
        }
        String serverName = HostModel.nameOf(app.get(InstanceModel.HOST_ID));
        long bytes = item.kind() == FilesystemNodeKind.DIRECTORY
            ? Objects.requireNonNullElse(listed.bytesBelow(path), 0L) : item.size();
        // What is kept aside and every copy stay in the folder and count against its limit (board FO144 4e).
        Long limit = volume.get(InstanceVolumeModel.QUOTA_BYTES);
        if (limit != null && limit > 0) {
            InstanceVolumes.refreshUsage(appId, serverName);
            Row measured = Models.get(InstanceVolumeModel.class).findById(volume.get(InstanceVolumeModel.ID));
            Long used = measured == null ? null : measured.get(InstanceVolumeModel.USED_BYTES);
            if (used == null) {
                throw Violations.ofForm(words("borg_path_use_unknown").withArg("folder", folder));
            }
            if (used + bytes > limit) {
                throw Violations.ofForm(words("borg_path_over_limit").withArg("folder", folder)
                    .withArg("bytes", bytes).withArg("used", used).withArg("limit", limit));
            }
        }
        RestoreCapacity.requireVolumeStorage(app.get(InstanceModel.HOST_ID), appId, bytes);
        return new Target(backup, appId, serverName, listed, path, folder, folderPath, appPath, appParent, name,
            files.stat(root, appPath) != null);
    }

    /**
     * Fetches the target's path and has the helper rename it to {@code at}; the fetch folder goes whatever happened,
     * which never touches {@code at}.
     */
    private static void putFetched(@NonNull Target target, @NonNull String at) {
        String into = fetchFolder();
        try {
            BorgRestores.fetchPathTo(target.backup(), target.listed(), target.path(), target.appId(),
                target.serverName(), target.folder(), hostPath(target), into, inFolder(target, at));
        } finally {
            removeFetchFolder(target, target.folderPath() + "/" + into + "/" + target.name());
        }
    }

    /** @return a new fetch folder's name, at the folder's root */
    private static @NonNull String fetchFolder() {
        return FETCHED + UUID.randomUUID().toString().substring(0, 12);
    }

    private static @NonNull String hostPath(@NonNull Target target) {
        return InstanceVolumes.hostPathFor(target.appId(), target.folder());
    }

    /** @return an app path of the target's folder as a path inside that folder */
    private static @NonNull String inFolder(@NonNull Target target, @NonNull String appPath) {
        return appPath.substring(target.folderPath().length() + 1);
    }

    /** Removes the fetch folder a restore made, whatever it still holds; a failure to is said in the log. */
    private static void removeFetchFolder(@NonNull Target target, @NonNull String fetched) {
        String folder = fetched.substring(0, fetched.lastIndexOf('/'));
        InstanceFiles files = new InstanceFiles();
        try {
            if (files.stat(FileRoot.app(target.appId()), folder) != null) {
                files.delete(FileRoot.app(target.appId()), folder);
            }
        } catch (RuntimeException unremoved) {
            Blast.log("BACKUP: could not remove the fetch folder", folder, "of app", target.appId(), "-",
                unremoved.getMessage());
        }
    }

    /** @return {@code base}, else {@code base-2}, {@code base-3}..., the first name nothing in the parent holds */
    private static @NonNull String freeName(@NonNull Target target, @NonNull String base) {
        InstanceFiles files = new InstanceFiles();
        FileRoot root = FileRoot.app(target.appId());
        for (int count = 1; count <= 100; count++) {
            String name = count == 1 ? base : base + "-" + count;
            if (files.stat(root, target.appParent() + "/" + name) == null) {
                return name;
            }
        }
        throw Violations.ofForm(words("borg_path_no_free_name").withArg("name", base));
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.VIOLATIONS.of(key);
    }
}
