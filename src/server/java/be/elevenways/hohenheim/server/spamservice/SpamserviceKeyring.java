package be.elevenways.hohenheim.server.spamservice;

import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.FileStagingSupport;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.orm.crypto.KeyringMarkerModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.setting.EnvSettingsSource;
import be.elevenways.zenit.server.setting.ServerSettings;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What the own spam service writes beside its database and needs after a restart, its field-encryption keyring and
 * its settings file: both lie in the app's data folder, by the environment the app is always given
 * ({@link #environment()}), so a new container finds them and a backup carries them.
 *
 * AIDEV-NOTE: an app made before 2026-12-22 wrote both into its container's own layer ({@link #FORMER_KEYRING}), so
 * the first container that replaced it minted another key and its spam service refused its own database for good.
 * {@link #moveToFolder} takes them out of the container about to be replaced; the key is judged against the database
 * first, because the container that stands may be the second one, which holds a key that never encrypted anything.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class SpamserviceKeyring {

    /** The keyring's file name. */
    static final String FILE = "field-encryption.keys";

    /** The keyring in the app's data folder. */
    static final String PATH = SpamserviceApp.DATA_PATH + "/" + FILE;

    /** The settings file the spam service writes, in the app's data folder. */
    static final String SETTINGS_PATH = SpamserviceApp.DATA_PATH + "/" + ServerZenitRuntime.LOCAL_SETTINGS_FILE;

    /** Where a container made before wrote each, in its own layer (its working directory is the root). */
    static final String FORMER_KEYRING = "/settings/" + FILE;
    static final String FORMER_SETTINGS = "/" + ServerZenitRuntime.LOCAL_SETTINGS_FILE;

    private static final String KEYRING_VARIABLE = EnvSettingsSource.variableFor(ServerZenitRuntime.ENV_PREFIX,
        ServerSettings.Database.Encryption.KEY_FILE);

    /** The variable every java program reads options from. */
    private static final String JAVA_OPTIONS = "JDK_JAVA_OPTIONS";

    /** The mode of a file that holds secrets. */
    private static final String OWNER_ONLY = "0600";

    /** The most a keyring or a settings file may hold. */
    private static final long MOST_TEXT_BYTES = 1024 * 1024;

    /** The most the database copied to read its key's name may hold. */
    private static final long MOST_DATABASE_BYTES = 64L * 1024 * 1024 * 1024;

    private SpamserviceKeyring() {
    }

    /** What the app is given under everything its operator sets: its keyring and its settings in its data folder. */
    static @NonNull Map<String, String> environment() {
        return Map.of(KEYRING_VARIABLE, PATH,
            JAVA_OPTIONS, "-D" + ServerZenitRuntime.SETTINGS_ROOT_PROPERTY + "=" + SpamserviceApp.DATA_PATH);
    }

    /**
     * Copies what the container about to be replaced keeps in its own layer to the app's data folder: the keyring when
     * the folder holds none that opens the database (a copy cut short among them), the settings file as that
     * container last wrote it. A container that is gone, or that keeps neither, has nothing to move.
     *
     * @throws DeployFailure.Named when a copy failed, or the container's keyring lacks the key the database was
     *         written with; the create is not begun
     */
    static void moveToFolder(InstanceService.@NonNull Resolved resolved) throws IOException {
        if (!(resolved.runtime() instanceof InstanceFileSupport files)
                || !(resolved.runtime() instanceof FileStagingSupport staging)) {
            return;
        }
        // A daemon that does not answer is no container that is gone: the reads below say so and stop the create.
        if (resolved.liveStatus().state() == ContainerState.ABSENT) {
            return;
        }
        String handle = resolved.spec().handle();
        List<FileStagingSupport.StagedFile> moved = new ArrayList<>();
        try {
            if (keptInFolder(resolved) && holds(files, handle, FORMER_KEYRING)) {
                String named = keyOfDatabase(files, handle);
                if (!opens(holds(files, handle, PATH) ? read(files, handle, PATH) : "", named)) {
                    String keyring = read(files, handle, FORMER_KEYRING);
                    if (!opens(keyring, named)) {
                        if (named == null) {
                            throw new IOException(FORMER_KEYRING + " holds no key that can be read");
                        }
                        throw lost(handle, named);
                    }
                    moved.add(new FileStagingSupport.StagedFile(PATH, keyring, OWNER_ONLY));
                }
            }
            if (holds(files, handle, FORMER_SETTINGS)) {
                moved.add(new FileStagingSupport.StagedFile(SETTINGS_PATH, read(files, handle, FORMER_SETTINGS),
                    OWNER_ONLY));
            }
            staging.stageFiles(handle, moved, resolved.spec().ownerLabels());
            for (FileStagingSupport.StagedFile file : moved) {
                if (!file.content().equals(read(files, handle, file.containerPath()))) {
                    throw new IOException(file.containerPath() + " does not read back as it was written");
                }
            }
        } catch (DeployFailure.Named said) {
            throw said;
        } catch (IOException | RuntimeException failed) {
            DeployFailure.Named unmoved = new DeployFailure.Named(DeployFailure.SPAM_SERVICE_KEY_UNMOVED,
                "the keyring and settings of '" + handle + "' could not be copied to its data folder: "
                    + failed.getMessage(), Map.of("reason", HohenheimViolations.reasonOf(failed)));
            unmoved.initCause(failed);
            throw unmoved;
        }
        if (!moved.isEmpty()) {
            Blast.log("SPAMSERVICE: moved out of the container", handle, "to its data folder:",
                moved.stream().map(FileStagingSupport.StagedFile::containerPath).toList());
        }
    }

    /**
     * Refuses the start of an app whose data folder holds a database written with a key and no keyring: its spam
     * service would make a new key and refuse that database.
     *
     * @throws DeployFailure.Named saying what is lost and what to do
     */
    static void requireKey(InstanceService.@NonNull Resolved resolved, @NonNull InstanceFileSupport files)
            throws IOException {
        String handle = resolved.spec().handle();
        if (!keptInFolder(resolved) || holds(files, handle, PATH)) {
            return;
        }
        String named = keyOfDatabase(files, handle);
        if (named != null) {
            throw lost(handle, named);
        }
    }

    /** @return whether the app's keyring is the one in its data folder; an operator's variable may name another */
    private static boolean keptInFolder(InstanceService.@NonNull Resolved resolved) {
        return PATH.equals(resolved.spec().env().get(KEYRING_VARIABLE));
    }

    /**
     * @param named the key the database was written with, null when it cannot be told: any key may be it then
     * @return whether the keyring can be read and holds that key
     */
    private static boolean opens(@NonNull String keyring, @Nullable String named) {
        try {
            List<String> keys = EncryptionKeyring.keyIdsIn(keyring);
            return named == null ? !keys.isEmpty() : keys.contains(named);
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    private static DeployFailure.@NonNull Named lost(@NonNull String handle, @NonNull String named) {
        return new DeployFailure.Named(DeployFailure.SPAM_SERVICE_KEY_LOST, "the database of '" + handle
            + "' was written with field-encryption key " + named + ", which neither its data folder nor its container"
            + " holds", Map.of("key", named, "file", PATH));
    }

    /**
     * The key the app's database says it was written with, read from a copy of it.
     *
     * AIDEV-NOTE: null also when the copy cannot be read (a database being written, or none of ours): what cannot be
     * told refuses nothing here, and the spam service's own boot guard (zenit's KeyringGuard) judges it then.
     *
     * @return null when there is no database, it names no key, or it cannot be told
     */
    private static @Nullable String keyOfDatabase(@NonNull InstanceFileSupport files, @NonNull String handle)
            throws IOException {
        String database = SpamserviceApp.DATA_PATH + "/" + SpamserviceApp.DATABASE_FILE;
        if (!holds(files, handle, database)) {
            return null;
        }
        Path copies = Files.createTempDirectory("hohenheim-spamservice-key-");
        try {
            Path copy = copies.resolve(SpamserviceApp.DATABASE_FILE);
            files.readFileTo(handle, database, copy, MOST_DATABASE_BYTES);
            if (holds(files, handle, database + "-wal")) {
                files.readFileTo(handle, database + "-wal", copies.resolve(SpamserviceApp.DATABASE_FILE + "-wal"),
                    MOST_DATABASE_BYTES);
            }
            return keyNamedIn(copy);
        } catch (IOException | RuntimeException untold) {
            Blast.log("SPAMSERVICE: which key the database of", handle, "was written with could not be read -",
                untold.getMessage());
            return null;
        } finally {
            FileTrees.delete(copies);
        }
    }

    /** @return the key id the database's own marker names ({@link KeyringMarkerModel}), null when it has none */
    private static @Nullable String keyNamedIn(@NonNull Path database) {
        SqliteDatasource copy = new SqliteDatasource("jdbc:sqlite:" + database);
        try {
            // The two columns alone: the copy's table is as its own spam service migrated it, not as this Hohenheim.
            for (Row row : copy.rawQuery("SELECT " + KeyringMarkerModel.SCOPE.getName() + ", "
                    + KeyringMarkerModel.KEY_ID.getName() + " FROM "
                    + Models.get(KeyringMarkerModel.class).getTableName())) {
                if (KeyringMarkerModel.SINGLETON_SCOPE.equals(row.get(KeyringMarkerModel.SCOPE.getName()))
                        && row.get(KeyringMarkerModel.KEY_ID.getName()) instanceof String named && !named.isBlank()) {
                    return named;
                }
            }
            return null;
        } finally {
            copy.close();
        }
    }

    private static boolean holds(@NonNull InstanceFileSupport files, @NonNull String handle, @NonNull String path)
            throws IOException {
        try {
            files.stat(handle, path);
            return true;
        } catch (FileNotFoundException none) {
            return false;
        }
    }

    private static @NonNull String read(@NonNull InstanceFileSupport files, @NonNull String handle,
                                        @NonNull String path) throws IOException {
        return new String(files.readFile(handle, path, MOST_TEXT_BYTES), StandardCharsets.UTF_8);
    }
}
