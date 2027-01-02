package be.elevenways.hohenheim.server.cli;

import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.recovery.ArchivedStorages;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import be.elevenways.zenit.server.storage.StorageFact;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.server.storage.StorageOwner;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.Console;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * What the offline commands that read a recovery archive take alike: the archive, its passphrase and a storage's name.
 *
 * AIDEV-NOTE: a passphrase is asked on the console or read from a file, never an argument: a process listing shows
 * those. The storages' own keys come out of the archive, so none is ever asked.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class ArchiveArguments {

    /** The recovery archive, a file on this machine. */
    private static final String ARCHIVE = "--recovery-archive";

    /** One storage by its name, where the archive knows several. */
    private static final String STORAGE = "--storage";

    /** How the commands spell them in their descriptions. */
    static final String SPELLED = ARCHIVE + "=<file> [" + RestoreControlPlaneCommand.PASSPHRASE_FILE + "=<file>] ["
        + STORAGE + "=<name>]";

    private ArchiveArguments() {
    }

    /** Opens the archive the command names, apart from this machine's own Hohenheim. */
    static @NonNull ArchivedStorages open(@NonNull OfflineCommandContext context) throws IOException {
        Path file = Path.of(context.require(ARCHIVE));
        if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
            throw new OfflineCommandException(RestoreControlPlaneCommand.cannotOpen(file.toString()));
        }
        char[] passphrase = null;
        try {
            if (ControlPlaneBackups.isSealed(file)) {
                passphrase = passphrase(context);
            }
            ArchivedStorages archive = ArchivedStorages.open(file, passphrase);
            context.print("Recovery archive made at " + archive.madeAt() + ".");
            return archive;
        } finally {
            if (passphrase != null) {
                Arrays.fill(passphrase, '\0');
            }
        }
    }

    /** @return the passphrase from its file, else asked on the console */
    static char @NonNull [] passphrase(@NonNull OfflineCommandContext context) throws IOException {
        String file = context.option(RestoreControlPlaneCommand.PASSPHRASE_FILE);
        if (file != null) {
            // Only the file's line end goes: the passphrase is the setting's value exactly, spaces included.
            return Files.readString(Path.of(file)).replaceFirst("\\r?\\n$", "").toCharArray();
        }
        Console console = System.console();
        char[] typed = console == null ? null : console.readPassword("Passphrase of the recovery archive: ");
        if (typed == null || typed.length == 0) {
            throw new OfflineCommandException("This recovery archive is sealed with a passphrase: run this on a console"
                + " to type it, or name a file holding it with " + RestoreControlPlaneCommand.PASSPHRASE_FILE
                + "=<path>. Nothing was done.");
        }
        return typed;
    }

    /** @return the storages the command is about: the one it names, else all the archive knows */
    static @NonNull List<Row> storages(@NonNull OfflineCommandContext context, @NonNull ArchivedStorages archive) {
        String name = context.option(STORAGE);
        List<Row> storages = archive.storages(name);
        if (storages.isEmpty()) {
            throw new OfflineCommandException(name == null ? "The archive knows no storage."
                : "The archive knows no storage named " + name + ", but " + String.join(", ",
                    archive.storages(null).stream().map(each -> String.valueOf((Object) each.get(
                        BackupTargetModel.NAME))).toList()) + ".");
        }
        return storages;
    }

    /** @return where a storage is, each fact its kind shows of it: an address, a bucket, a folder; never a secret */
    static @NonNull String placeOf(@NonNull Row storage) {
        return String.join(", ", StorageKinds.facts(HohenheimStorages.declarationOf(storage, StorageOwner.OPERATOR))
            .stream().map(StorageFact::value).toList());
    }
}
