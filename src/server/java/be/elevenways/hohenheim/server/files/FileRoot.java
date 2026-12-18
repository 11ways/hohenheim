package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * THE record whose tree of files the file manager reaches: an app's volumes, a site's own stored files, a shared
 * folder of a server, or a Borg backup's archive.
 *
 * AIDEV-NOTE: a closed vocabulary; every fact that differs per member (the capability a verb asks, where the tree
 * lives, what records the activity) is an exhaustive switch over it in {@link InstanceFiles}, so a new member breaks
 * the build until each fact is decided. A site holds one capability, manage, so both of the file manager's verbs ask
 * it there: who manages the site reads and changes its files. A shared folder holds the file manager's two itself,
 * read implied by write, given per person by its grants; whoever manages its server holds both. A backup is read with
 * backups and files.read on its app (ruling B5) and never written: what it holds comes back through a restore.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public sealed interface FileRoot {

    /** An app's own volumes, through its workload's driver. */
    record App(int instanceId) implements FileRoot {
    }

    /** A static-files site's own stored files, through the storage it names. */
    record Site(int siteId) implements FileRoot {
    }

    /** A shared folder's files on its server, through the helper's files arm. */
    record Folder(int folderId) implements FileRoot {
    }

    /** A Borg backup's archive, read only, through its read list (BorgLists). */
    record Backup(int backupId) implements FileRoot {
    }

    /** @return the app's files */
    static @NonNull App app(int instanceId) {
        return new App(instanceId);
    }

    /** @return the site's files */
    static @NonNull Site site(int siteId) {
        return new Site(siteId);
    }

    /** @return the shared folder's files */
    static @NonNull Folder folder(int folderId) {
        return new Folder(folderId);
    }

    /** @return the backup's files */
    static @NonNull Backup backup(int backupId) {
        return new Backup(backupId);
    }

    /** @return the app a backup was taken of, null when its row or its app's id is gone */
    private static @Nullable Integer appOf(int backupId) {
        Row backup = Models.get(InstanceBackupModel.class).findById(backupId);
        return backup == null ? null : backup.get(InstanceBackupModel.INSTANCE_ID);
    }

    /** @return the model whose history records a change of these files */
    default @NonNull Model model() {
        return switch (this) {
            case App app -> Models.get(InstanceModel.class);
            case Site site -> Models.get(SiteModel.class);
            case Folder folder -> Models.get(SharedFolderModel.class);
            case Backup backup -> Models.get(InstanceBackupModel.class);
        };
    }

    /** @return the record's id */
    default int recordId() {
        return switch (this) {
            case App app -> app.instanceId();
            case Site site -> site.siteId();
            case Folder folder -> folder.folderId();
            case Backup backup -> backup.backupId();
        };
    }

    /**
     * Whether the context may use one of the file manager's capabilities here, as the panel asks before drawing.
     *
     * @param capability {@link InstanceFiles#READ} or {@link InstanceFiles#WRITE}
     */
    default boolean permits(@NonNull AccessContext access, @NonNull String capability) {
        return switch (this) {
            case App app -> HohenheimAccess.hasInstanceCapability(access, app.instanceId(), capability);
            case Site site -> HohenheimAccess.canManageSite(access, site.siteId());
            case Folder folder -> HohenheimAccess.hasFolderCapability(access, folder.folderId(), capability);
            case Backup backup -> {
                Integer app = appOf(backup.backupId());
                yield InstanceFiles.READ.equals(capability) && app != null
                    && HohenheimAccess.hasInstanceCapability(access, app, HohenheimCapabilities.BACKUPS)
                    && HohenheimAccess.hasInstanceCapability(access, app, HohenheimCapabilities.FILES_READ);
            }
        };
    }

    /**
     * Measures the stored use of this tree's folders again, as the disk sweep does, after a verb that removed or added
     * much through Hohenheim: a read said an app's folder held a 2.4 GB archive deleted long before (R13 N3). A site's
     * stored files keep no measured use.
     */
    default void measureAgain() {
        switch (this) {
            case App app -> {
                Row instance = Models.get(InstanceModel.class).findById(app.instanceId());
                if (instance != null) {
                    InstanceVolumes.refreshUsage(app.instanceId(),
                        HostModel.canonicalNameOf(instance.get(InstanceModel.HOST_ID)));
                }
            }
            case Site site -> { }
            // A folder's use is read from its area whenever it is asked (SharedFolders.usedBytes): nothing is kept.
            case Folder folder -> { }
            // A backup never changes.
            case Backup backup -> { }
        }
    }

    /**
     * THE service gate of a verb: the work in flight must hold the capability here.
     *
     * @throws be.elevenways.zenit.common.validation.Violations the uniform refusal of its tier
     */
    default void require(@NonNull String capability) {
        switch (this) {
            case App app -> HohenheimAccess.requireOperationCapability(app.instanceId(), capability);
            case Site site -> HohenheimAccess.requireSiteManage(site.siteId());
            case Folder folder -> HohenheimAccess.requireFolderCapability(folder.folderId(), capability);
            case Backup backup -> {
                Integer app = appOf(backup.backupId());
                if (app == null) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("files_not_found"));
                }
                HohenheimAccess.requireOperationCapability(app, HohenheimCapabilities.BACKUPS);
                HohenheimAccess.requireOperationCapability(app, HohenheimCapabilities.FILES_READ);
                if (!InstanceFiles.READ.equals(capability)) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("borg_browse_read_only"));
                }
            }
        }
    }

    /** @return the refusal {@link #require} throws, which SFTP reports as a permission refusal */
    default @NonNull HohenheimRefusalReason refusal() {
        return switch (this) {
            case App app -> HohenheimRefusalReason.INSTANCE_NOT_PERMITTED;
            case Site site -> HohenheimRefusalReason.SITE_FILES_NOT_PERMITTED;
            case Folder folder -> HohenheimRefusalReason.FOLDER_FILES_NOT_PERMITTED;
            case Backup backup -> HohenheimRefusalReason.INSTANCE_NOT_PERMITTED;
        };
    }

    /**
     * @return the mode a new file is written with: a shared folder's is group-writable, so the next writer of its
     *         group changes what one wrote, as the folder's default ACL lets a directory be
     */
    default @NonNull String newFileMode() {
        return switch (this) {
            case App app -> "0644";
            case Site site -> "0644";
            case Folder folder -> "0664";
            // Never written: a backup's tree refuses every write.
            case Backup backup -> "0644";
        };
    }
}
