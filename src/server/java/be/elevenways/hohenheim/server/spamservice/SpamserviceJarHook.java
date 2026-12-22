package be.elevenways.hohenheim.server.spamservice;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.SystemUsers;
import be.elevenways.hohenheim.server.instance.InstancePreStartHook;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Lays the nested spamservice-server.jar into an app made from the "Spam service" template before each start, and at
 * its first start the database of the child process it replaces ({@link SpamserviceApp}); its keyring and settings lie
 * in the app's data folder ({@link SpamserviceKeyring}).
 *
 * AIDEV-NOTE: a template file carries text only and a new folder's first use carries what the image ships, so the
 * binary jar reaches the CREATED container here, the declared pre-start mechanism every tier owning a start uses.
 *
 * AIDEV-NOTE: the child kept its data in a folder its own unprivileged account ({@link #CHILD_ACCOUNT}) owned, which
 * Hohenheim cannot read itself. The takeover reads it as that account, through the one run-as home
 * ({@link SystemUsers#execution}) and the run-as grant the installer wrote on exactly the hosts that ran the child; a
 * takeover that cannot read it refuses the start in words, so the app never starts empty in its place and nothing is
 * quietly lost. The old folder is left as it was: never chowned or chmodded.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class SpamserviceJarHook implements InstancePreStartHook {

    /** The database files the child process kept, which the app takes over at its first start. */
    private static final List<String> CHILD_DATABASE = List.of(SpamserviceApp.DATABASE_FILE,
        SpamserviceApp.DATABASE_FILE + "-wal", SpamserviceApp.DATABASE_FILE + "-shm");

    /** The system account the child process ran as, which owns its data folder. */
    static final String CHILD_ACCOUNT = "spamservice";

    /** How long reading one file of the child's folder may take. */
    private static final Duration READ_WITHIN = Duration.ofMinutes(10);

    /** The most a spam service's jar may hold. */
    private static final long MOST_JAR_BYTES = 4L * 1024 * 1024 * 1024;

    /** How much of two jars is compared at once. */
    private static final int COMPARED_AT_ONCE = 1024 * 1024;

    /** How the files the child left are read; a test stands in for the host here. */
    public static final PlatformSeam<ChildFiles> CHILD_FILES = PlatformSeam.withDefault(ChildFiles.class,
        SpamserviceJarHook::copyChildFile);

    /** Reads one file of the child's data folder. */
    @FunctionalInterface
    public interface ChildFiles {

        /**
         * Copies {@code file} of the child's data folder to {@code into}.
         *
         * @return false when the folder holds no such file
         * @throws IOException when it may hold one Hohenheim cannot read
         */
        boolean copy(@NonNull Path file, @NonNull Path into) throws IOException;
    }

    public SpamserviceJarHook() {
    }

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("spam_service_jar");
    }

    @Override
    public int weight() {
        return 200;
    }

    @Override
    public @NonNull Map<String, String> environment(@NonNull Row instance) {
        return SpamserviceApp.madeFromTemplate(instance) ? SpamserviceKeyring.environment() : Map.of();
    }

    @Override
    public void beforeReplace(InstanceService.@NonNull Resolved resolved, int instanceId) throws IOException {
        if (SpamserviceApp.madeFromTemplate(resolved.row())) {
            SpamserviceKeyring.moveToFolder(resolved);
        }
    }

    /**
     * Whether the app's container was started with another spam service than the one this Hohenheim carries.
     *
     * @return false too when it holds none or it cannot be told, so only a jar that was read and differs says yes
     */
    static boolean runsAnotherJar(InstanceService.@NonNull Resolved resolved) {
        if (!(resolved.runtime() instanceof InstanceFileSupport files)) {
            return false;
        }
        try {
            return files.readFileThrough(resolved.spec().handle(), SpamserviceApp.JAR_PATH, MOST_JAR_BYTES, held -> {
                try (InputStream nested = SpamserviceApp.openNestedJar()) {
                    return !sameBytes(held, nested);
                }
            });
        } catch (IOException | RuntimeException untold) {
            Blast.log("SPAMSERVICE: which spam service", resolved.spec().handle(), "runs could not be read -",
                untold.getMessage());
            return false;
        }
    }

    private static boolean sameBytes(@NonNull InputStream one, @NonNull InputStream other) throws IOException {
        while (true) {
            byte[] left = one.readNBytes(COMPARED_AT_ONCE);
            if (!Arrays.equals(left, other.readNBytes(COMPARED_AT_ONCE))) {
                return false;
            }
            if (left.length == 0) {
                return true;
            }
        }
    }

    @Override
    public void beforeStart(InstanceService.@NonNull Resolved resolved, int instanceId) throws IOException {
        if (!SpamserviceApp.madeFromTemplate(resolved.row())) {
            return;
        }
        if (!(resolved.runtime() instanceof InstanceFileSupport files)) {
            throw new IOException("The runtime of '" + resolved.spec().handle() + "' cannot take the spam service");
        }
        String handle = resolved.spec().handle();
        Map<String, String> labels = resolved.spec().ownerLabels();
        Path jar = Files.createTempFile("hohenheim-spamservice-", ".jar");
        try {
            try (InputStream nested = SpamserviceApp.openNestedJar()) {
                Files.copy(nested, jar, StandardCopyOption.REPLACE_EXISTING);
            }
            // The launcher sets the database url under the one name this build reads; a jar reading another refuses.
            if (SpamserviceDatabaseEnvironment.of(jar) != SpamserviceDatabaseEnvironment.SETTINGS) {
                throw new IOException("The nested spam service reads its database from another setting");
            }
            files.writeFileFrom(handle, SpamserviceApp.JAR_PATH, jar, "0644", labels);
        } finally {
            Files.deleteIfExists(jar);
        }
        takeOverChildDatabase(files, handle, labels, instanceId);
        SpamserviceKeyring.requireKey(resolved, files);
    }

    /**
     * The child's database and the keyring it was written with into the app's data folder, once: only while the app
     * holds none of its own and the child ever ran here.
     *
     * @throws IOException naming the folder, when the child's data cannot be read: the app is then not started
     */
    private static void takeOverChildDatabase(@NonNull InstanceFileSupport files, @NonNull String handle,
                                              @NonNull Map<String, String> labels, int instanceId)
            throws IOException {
        String database = SpamserviceApp.DATA_PATH + "/" + SpamserviceApp.DATABASE_FILE;
        try {
            files.stat(handle, database);
            return;
        } catch (FileNotFoundException none) {
            // The app holds no database yet: the child's becomes its, if it left one.
        }
        Path child = SpamserviceApp.childDataDirectory();
        if (Files.notExists(child.getParent(), LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path copies = Files.createTempDirectory("hohenheim-spamservice-takeover-");
        try {
            List<String> taken = new ArrayList<>();
            for (String name : CHILD_DATABASE) {
                boolean copied = copiedFromChild(child, child.resolve(name), copies.resolve(name));
                if (!copied && name.equals(SpamserviceApp.DATABASE_FILE)) {
                    return;
                }
                if (copied) {
                    taken.add(name);
                }
            }
            Path keyring = copies.resolve(SpamserviceKeyring.FILE);
            if (copiedFromChild(child, child.resolveSibling("settings").resolve(SpamserviceKeyring.FILE), keyring)) {
                files.writeFileFrom(handle, SpamserviceKeyring.PATH, keyring, "0600", labels);
            }
            // The main database last: its presence in the app is what says the takeover happened, so a write that
            // fails before it leaves the takeover to the next start, never a database without its journal.
            for (String name : taken.reversed()) {
                files.writeFileFrom(handle, SpamserviceApp.DATA_PATH + "/" + name, copies.resolve(name), "0600",
                    labels);
            }
            Blast.log("SPAMSERVICE: app", instanceId, "took over the database of the child process at", child);
        } finally {
            FileTrees.delete(copies);
        }
    }

    /** @throws IOException naming the child's data folder, when it may hold the file and it cannot be read */
    private static boolean copiedFromChild(@NonNull Path child, @NonNull Path file, @NonNull Path into)
            throws IOException {
        try {
            return CHILD_FILES.require().copy(file, into);
        } catch (IOException unreadable) {
            throw new IOException("The data the spam service kept before, in " + child + ", cannot be read: "
                + unreadable.getMessage() + ". The app is not started, so it never starts without that data.",
                unreadable);
        }
    }

    /**
     * The production read: as Hohenheim where it may, else as the child's own account.
     *
     * @throws IOException when neither can read it, in the reader's own words
     */
    private static boolean copyChildFile(@NonNull Path file, @NonNull Path into) throws IOException {
        if (Files.isReadable(file)) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            Files.copy(file, into, StandardCopyOption.REPLACE_EXISTING);
            return true;
        }
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        SystemUsers.RunAsUser account;
        try {
            account = SystemUsers.resolve(CHILD_ACCOUNT);
        } catch (IllegalStateException unknown) {
            throw new IOException(unknown.getMessage(), unknown);
        }
        if (account == null) {
            throw new IOException("no '" + CHILD_ACCOUNT + "' account");
        }
        // Exit 3 says the folder holds no such file, exit 4 that it holds a link, which the child's account could
        // aim anywhere and is never followed; anything else that is no success is the read refused.
        ProcessOutcome outcome;
        try (OutputStream out = Files.newOutputStream(into)) {
            outcome = SystemUsers.execution(account, SystemUsers.safeEnvironment(null), List.of("/bin/sh", "-c",
                    "if [ -L \"$1\" ]; then exit 4; fi; if [ -f \"$1\" ]; then exec /bin/cat -- \"$1\"; fi; exit 3",
                    "sh", file.toString()), false)
                .stdoutTo(out).timeout(READ_WITHIN).run();
        }
        if (outcome.succeeded()) {
            return true;
        }
        Files.deleteIfExists(into);
        if (outcome.exitCode() == 3) {
            return false;
        }
        throw new IOException(outcome.failureText());
    }
}
