package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.backup.borg.BorgLists;
import be.elevenways.hohenheim.server.backup.borg.BorgRuns;
import be.elevenways.hohenheim.server.cms.HohenheimFlash;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * The two presses of a backup's Files tab that are no operation (board FO144 4f): read its list again after a read
 * that failed, and stop a read of the repository so that a backup waiting for its turn goes first.
 *
 * AIDEV-NOTE: the two restores of a path are the backup's own placed operations (InstanceFilesPage's backup
 * placement), never posted here. A stop asks backups on the stopped reader's own app, never on the page's.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class BackupFileActions {

    /** The verbs the tab posts. */
    static final String READ_AGAIN = "read_again";
    static final String STOP_DOWNLOAD = "stop_download";

    private BackupFileActions() {
    }

    /** @return the tab drawn again after the verb, its refusal as the tab's flash */
    static @NonNull ActionResult<Object> perform(@NonNull Conduit conduit, FileRoot.@NonNull Backup root,
                                                 @NonNull String verb, @NonNull Map<String, Object> form,
                                                 @NonNull String back) {
        try {
            switch (verb) {
                case READ_AGAIN -> {
                    root.require(InstanceFiles.READ);
                    BorgLists.again(root.backupId());
                }
                case STOP_DOWNLOAD -> stop(AccessContext.of(conduit), String.valueOf(form.getOrDefault("reader", "")));
                default -> throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("borg_browse_read_only"));
            }
        } catch (Violations refused) {
            HohenheimFlash.error(conduit, HandlerSupport.violationMessage(refused));
        }
        return HandlerSupport.redirectUntyped(back);
    }

    /** Ends a download or a list's read holding a repository's turn, for a person with backups on its app. */
    private static void stop(@NonNull AccessContext access, @NonNull String reader) {
        BorgRuns.Reader held = reader.matches("[0-9]{1,18}") ? BorgRuns.reader(Long.parseLong(reader)) : null;
        Row backup = held == null || held.backupId() == null ? null
            : Models.get(InstanceBackupModel.class).findById(held.backupId());
        Integer app = backup == null ? null : backup.get(InstanceBackupModel.INSTANCE_ID);
        if (held == null || app == null || !HohenheimAccess.hasInstanceCapability(access, app,
                HohenheimCapabilities.BACKUPS) || !BorgRuns.stop(held.id())) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("borg_download_gone"));
        }
    }
}
