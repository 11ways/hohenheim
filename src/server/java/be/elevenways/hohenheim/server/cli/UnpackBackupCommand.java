package be.elevenways.hohenheim.server.cli;

import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.StoredName;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.recovery.ArchivedStorages;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.server.cli.OfflineCommand;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Unpacks one backup of an app, one dump or one backup of an address's files from its storage into a folder, with no
 * more than a recovery archive: for who needs the files and not the server.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class UnpackBackupCommand implements OfflineCommand {

    public static final String FLAG = "--unpack-backup";

    /** The folder it is unpacked into. */
    private static final String INTO = "--into";

    /** Leaves an app's folders as the tar files the backup holds, with the owner of each file. */
    private static final String AS_TARS = "--as-tars";

    @Override
    public @NonNull String flag() {
        return FLAG;
    }

    @Override
    public @NonNull String describe() {
        return "<name as " + ListStorageBackupsCommand.FLAG + " gives it, or a Borg storage's own name> "
            + ArchiveArguments.SPELLED + " " + INTO + "=<empty folder> [" + AS_TARS + "]  unpack one backup or dump into"
            + " a folder; nothing of this machine's Hohenheim is read or changed";
    }

    @Override
    public @NonNull Needs needs() {
        return Needs.SETTINGS;
    }

    @Override
    public void run(@NonNull OfflineCommandContext context) {
        String asked = context.require(FLAG);
        Path into = Path.of(context.require(INTO));
        try (ArchivedStorages archive = ArchiveArguments.open(context)) {
            StoredName name = StoredName.of(asked);
            List<Row> storages = ArchiveArguments.storages(context, archive);
            if (name == null) {
                for (Row storage : storages) {
                    if (asked.equals(storage.get(BackupTargetModel.NAME)) && BorgBackups.isBorg(storage)) {
                        archive.writeBorgSheet(storage, into, context::print);
                        return;
                    }
                }
                throw new OfflineCommandException("\"" + asked + "\" is no backup's name. "
                    + ListStorageBackupsCommand.FLAG + " lists them, each with the name to give here.");
            }
            List<String> unread = new ArrayList<>();
            for (Row storage : storages) {
                if (BorgBackups.isBorg(storage)) {
                    continue;
                }
                boolean there;
                try {
                    there = BackupStorages.exists(BackupStorages.of(storage), asked);
                } catch (IOException | RuntimeException failed) {
                    unread.add(storage.get(BackupTargetModel.NAME) + " (" + failed.getMessage() + ")");
                    continue;
                }
                if (there) {
                    archive.unpack(storage, name, into, context.has(AS_TARS), context::print);
                    return;
                }
            }
            throw new OfflineCommandException("No storage that could be read holds " + asked + "."
                + (unread.isEmpty() ? "" : " Not read, so it may lie there: " + String.join(", ", unread) + ".")
                + " Nothing was unpacked.");
        } catch (IOException | IllegalStateException unopened) {
            throw new OfflineCommandException(unopened.getMessage() + " Nothing was unpacked.");
        }
    }
}
