package be.elevenways.hohenheim.server.cli;

import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.server.cli.OfflineCommand;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import be.elevenways.zenit.server.orm.backup.RecoveryArchive;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.Console;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Break-glass: restore a control-plane recovery archive over this host's database and
 * field-encryption keyring, named either by local path or by key on the configured target.
 *
 * AIDEV-NOTE: restore is OFFLINE BY DESIGN -- it REPLACES the SQLite file, so it must never
 * run while a server has it open, and the archive is fully checksum-verified before either
 * half is touched. The offline lane opens a datasource for every command, and letting a
 * pool's close() checkpoint a WAL onto a freshly restored file is exactly the corruption
 * this ordering exists to prevent -- so the datasource is CLOSED before the file is
 * replaced, on BOTH branches. The target-key branch needs the database only to resolve the
 * target (the backup_targets row and its host record), so it FETCHES first, closes, and
 * then restores the local copy; until 2026-09-23 it restored with the pool still open.
 * Total loss is covered by copying the artifact down by hand and restoring it by PATH.
 *
 * AIDEV-NOTE: an archive sealed with the operator's passphrase is opened with one asked on the console, never taken
 * from an argument a process listing shows; without a console, {@link #PASSPHRASE_FILE} names a file holding it.
 *
 * @author Jelle De Loecker
 * @since 0.7.0
 */
public final class RestoreControlPlaneCommand implements OfflineCommand {

    public static final String FLAG = "--restore-control-plane";

    /** Names a file holding the passphrase of a sealed archive, for a restore run without a console. */
    public static final String PASSPHRASE_FILE = "--passphrase-file";

    @Override
    public @NonNull String flag() {
        return FLAG;
    }

    @Override
    public @NonNull String describe() {
        return "<path|archive key> [--passphrase-file=<path>]  restore a control-plane archive over this host's"
            + " database and keyring (offline only, verified before anything is replaced; a sealed archive asks its"
            + " passphrase)";
    }

    @Override
    public void run(@NonNull OfflineCommandContext context) {
        String pointer = context.require(FLAG);

        if (isLocalFile(pointer)) {
            HohenheimDatabase.closeDatasource();
            report(context, restore(context, Path.of(pointer)), ControlPlaneBackups.keyringFile());
            return;
        }
        // A backup's key on a storage is never a full path: that names a file, which this user cannot open.
        if (isFullPath(pointer)) {
            throw new OfflineCommandException(cannotOpen(pointer));
        }

        Path fetched;
        try {
            fetched = ControlPlaneBackups.fetchFromTarget(pointer);
        } catch (IOException | IllegalStateException error) {
            throw new OfflineCommandException("No file " + pointer + " can be read in "
                + Path.of("").toAbsolutePath() + ", where this command runs (give a file by its full path), and it was"
                + " not fetched from the backup storage either: " + error.getMessage());
        }
        try {
            HohenheimDatabase.closeDatasource();
            report(context, restore(context, fetched), ControlPlaneBackups.keyringFile());
        } finally {
            try {
                ControlPlaneBackups.deleteFetched(fetched);
            } catch (IOException leftover) {
                context.print("Could not remove the fetched archive " + fetched + ": "
                    + leftover.getMessage());
            }
        }
    }

    /**
     * Restores the archive, asking for its passphrase when it is sealed: what the command does once the pool is
     * closed, which its caller did.
     *
     * @throws OfflineCommandException in plain words for a sealed archive without a passphrase, or a wrong one
     */
    public static RecoveryArchive.@NonNull Restored restore(@NonNull OfflineCommandContext context,
                                                           @NonNull Path archive) {
        char[] passphrase = null;
        try {
            if (ControlPlaneBackups.isSealed(archive)) {
                passphrase = passphrase(context);
            }
            return ControlPlaneBackups.restore(archive, passphrase);
        } catch (IOException unreadable) {
            throw new OfflineCommandException("The recovery archive cannot be read: " + unreadable.getMessage());
        } catch (IllegalStateException refused) {
            throw new OfflineCommandException(refused.getMessage());
        } finally {
            if (passphrase != null) {
                Arrays.fill(passphrase, '\0');
            }
        }
    }

    /** @return the passphrase from {@link #PASSPHRASE_FILE}, else asked on the console */
    private static char @NonNull [] passphrase(@NonNull OfflineCommandContext context) throws IOException {
        String file = context.option(PASSPHRASE_FILE);
        if (file != null) {
            // Only the file's line end goes: the passphrase is the setting's value exactly, spaces included.
            return Files.readString(Path.of(file)).replaceFirst("\\r?\\n$", "").toCharArray();
        }
        Console console = System.console();
        char[] typed = console == null ? null : console.readPassword("Passphrase of the recovery archive: ");
        if (typed == null || typed.length == 0) {
            throw new OfflineCommandException("This recovery archive is sealed with a passphrase: run the restore"
                + " on a console to type it, or name a file holding it with " + PASSPHRASE_FILE + "=<path>."
                + " Nothing was restored.");
        }
        return typed;
    }

    /** A pointer that is not a readable local file is treated as a key on the target, unless it is a full path. */
    private static boolean isLocalFile(@NonNull String pointer) {
        try {
            return Files.isRegularFile(Path.of(pointer)) && Files.isReadable(Path.of(pointer));
        } catch (InvalidPathException notAPath) {
            return false;
        }
    }

    private static boolean isFullPath(@NonNull String pointer) {
        try {
            return Path.of(pointer).isAbsolute();
        } catch (InvalidPathException notAPath) {
            return false;
        }
    }

    /**
     * AIDEV-NOTE: the command runs as the service's user (hohenheim-offline), to whom a folder of root's is closed: a
     * file put in /root, where root lands, read as "no such backup on the storage" (test of 2026-12-31).
     */
    private static @NonNull String cannotOpen(@NonNull String file) {
        String user = System.getProperty("user.name");
        String folder = System.getProperty("java.io.tmpdir");
        return "This command runs as " + user + ", who cannot open " + file + ": there is no such file, or it or its"
            + " folder is closed to " + user + ", as /root is. Put the file where " + user + " can read it, for instance: cp "
            + file + " " + folder + "/recovery.zrec && chown " + user + ": " + folder + "/recovery.zrec, and give that"
            + " path. Nothing was restored.";
    }

    /**
     * What the restore did, in the operator's words; a keyring it left readable by others is a WARNING line in zenit's
     * own words ({@link RecoveryArchive.Restored#warning}), as zenit's {@code --restore-backup} prints it.
     *
     * @param keyring where the restore wrote the keyring
     */
    static void report(@NonNull OfflineCommandContext context, RecoveryArchive.@NonNull Restored restored,
                       @NonNull Path keyring) {
        RecoveryArchive.Manifest manifest = restored.manifest();
        context.print("Restored control-plane archive created " + manifest.created()
            + " (encryption keys " + String.join(",", manifest.keyIds()) + ").");
        Microcopy warning = restored.warning(keyring);
        if (warning != null) {
            context.warn(warning);
        }
        context.print("Start the server to boot on the restored database.");
        context.print("On a new or reinstalled server, or a new disk, its apps stay stopped until you say so once: open"
            + " the server in the panel and press \"This disk is new and empty\". Then restore each app's newest backup"
            + " as a new app; the attention list names them. docs/recover-a-server.md says it step by step.");
    }
}
