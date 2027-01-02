package be.elevenways.hohenheim.server.cli;

import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.recovery.KeptSettings;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.server.cli.OfflineCommand;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import be.elevenways.zenit.server.orm.backup.RecoveryArchive;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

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

    /** Says beforehand that the server the archive is of is off for good, for a restore run without a console. */
    public static final String OLD_SERVER_IS_OFF = "--old-server-is-off";

    @Override
    public @NonNull String flag() {
        return FLAG;
    }

    @Override
    public @NonNull String describe() {
        return "<path|archive key> [--passphrase-file=<path>] [--old-server-is-off]  restore a control-plane archive over"
            + " this host's database and keyring (offline only, verified before anything is replaced; a sealed archive asks its"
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
                passphrase = ArchiveArguments.passphrase(context);
            }
            // This machine's keyring holds the archive's own key: it is that server, as at the way back from an update.
            boolean own = ControlPlaneBackups.isOfThisInstallation(archive, passphrase);
            if (!own) {
                requireOldServerOff(context);
            }
            RecoveryArchive.Restored restored = ControlPlaneBackups.restore(archive, passphrase);
            if (!own) {
                KeptSettings.putBack(ControlPlaneBackups.keyringFile(), context::print);
            }
            return restored;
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

    /**
     * Says what the restored Hohenheim does from its first start and asks whether the server it is of is off for good.
     *
     * AIDEV-NOTE: asked here and not at the start, so it is asked once, before anything is replaced, by whoever is
     * there to answer. Two that run as one server harm each other: they move the same dynamic names, order the same
     * certificates, answer one master, drive the same other servers and remove each other's backups by their keep rules.
     *
     * @throws OfflineCommandException when it is not said, nothing restored then
     */
    private static void requireOldServerOff(@NonNull OfflineCommandContext context) {
        if (context.has(OLD_SERVER_IS_OFF)) {
            return;
        }
        context.print("This archive is of another machine. From its first start, the Hohenheim you put back here acts as"
            + " that server: it reports to its master, sends its alerts and mails, asks for certificates, answers for its"
            + " domains and moves its dynamic names to this machine, runs its schedules and deploys, drives its other"
            + " servers, and writes to and cleans up the same backup storages.");
        context.print("If the old server still runs, or starts again later, the two harm each other. Switch it off and"
            + " keep it off: disconnect its disk, or its network, if it could start by itself.");
        Console console = System.console();
        String said = console == null ? null : console.readLine("Is the old server off for good? Type yes: ");
        if (said == null || !said.trim().equalsIgnoreCase("yes")) {
            throw new OfflineCommandException("Nothing was restored. Once the old server is off for good, run this again"
                + " and answer yes, or add " + OLD_SERVER_IS_OFF + " where there is no console to answer on.");
        }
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
    static @NonNull String cannotOpen(@NonNull String file) {
        String user = System.getProperty("user.name");
        String folder = System.getProperty("java.io.tmpdir");
        return "This command runs as " + user + ", who cannot open " + file + ": there is no such file, or it or its"
            + " folder is closed to " + user + ", as /root is. Put the file where " + user + " can read it, for instance: cp "
            + file + " " + folder + "/recovery.zrec && chown " + user + ": " + folder + "/recovery.zrec, and give that"
            + " path. Nothing was done.";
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
        context.print("Start the server to boot on the restored database. From its first start it acts as the server the"
            + " archive is of, and looks through the backup storages for backups made after the archive.");
        context.print("On a new or reinstalled server, or a new disk, its apps stay stopped until you say so once: open"
            + " the server in the panel and press \"This disk is new and empty\". Then restore each app's newest backup"
            + " as a new app; the attention list names them. docs/recover-a-server.md says it step by step.");
    }
}
