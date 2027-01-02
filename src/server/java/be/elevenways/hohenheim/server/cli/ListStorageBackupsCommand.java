package be.elevenways.hohenheim.server.cli;

import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.recovery.ArchivedStorages;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.server.cli.OfflineCommand;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.List;

/**
 * Lists what lies in the storages a recovery archive knows, without putting any Hohenheim back: each backup of an app,
 * dump of a database and backup of an address's files, with the name {@link UnpackBackupCommand} takes.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ListStorageBackupsCommand implements OfflineCommand {

    public static final String FLAG = "--list-storage-backups";

    @Override
    public @NonNull String flag() {
        return FLAG;
    }

    @Override
    public @NonNull String describe() {
        return ArchiveArguments.SPELLED + "  list the backups and dumps in the storages a recovery archive knows; nothing"
            + " of this machine is read or changed";
    }

    @Override
    public @NonNull Needs needs() {
        return Needs.SETTINGS;
    }

    @Override
    public void run(@NonNull OfflineCommandContext context) {
        try (ArchivedStorages archive = ArchiveArguments.open(context)) {
            boolean unread = false;
            for (Row storage : ArchiveArguments.storages(context, archive)) {
                context.print("");
                context.print("Storage " + storage.get(BackupTargetModel.NAME) + ": "
                    + ArchiveArguments.placeOf(storage));
                if (BorgBackups.isBorg(storage)) {
                    context.print("  A Borg repository, which Borg itself lists and opens: " + UnpackBackupCommand.FLAG
                        + " writes a sheet with the commands and its passphrase into a folder.");
                    continue;
                }
                List<ArchivedStorages.Kept> kept;
                try {
                    kept = archive.list(storage);
                } catch (IOException | RuntimeException failed) {
                    // The others are still listed; the command ends as failed.
                    unread = true;
                    context.print("  It could not be read, so what it holds is not known: " + failed.getMessage());
                    continue;
                }
                if (kept.isEmpty()) {
                    context.print("  It was read and holds no backup.");
                }
                for (ArchivedStorages.Kept each : kept) {
                    context.print("  " + each.of() + ", " + switch (each.name().what()) {
                        case APP -> "app";
                        case DUMP -> "database dump";
                        case SITE -> "files of an address";
                    } + ", " + each.name().made() + ", " + each.size() + " bytes");
                    context.print("    " + each.name().key());
                }
            }
            if (unread) {
                throw new OfflineCommandException("Not every storage could be read.");
            }
        } catch (IOException | IllegalStateException unopened) {
            throw new OfflineCommandException(String.valueOf(unopened.getMessage()));
        }
    }
}
