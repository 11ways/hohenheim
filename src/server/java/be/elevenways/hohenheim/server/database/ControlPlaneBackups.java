package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgDumps;
import be.elevenways.hohenheim.server.cluster.KeptArchive;
import be.elevenways.hohenheim.server.recovery.KeptSettings;
import be.elevenways.hohenheim.server.recovery.PutBack;
import be.elevenways.hohenheim.server.task.BackupDatabases;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.orm.DatabaseEngine;
import be.elevenways.zenit.server.orm.DatasourceFactory;
import be.elevenways.zenit.server.orm.backup.RecoveryArchive;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.security.PassphraseSeal;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.setting.ServerSettings;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Control-plane recovery archives: hohenheim's OWN database plus the field-encryption keyring
 * as one verified unit ({@link RecoveryArchive}), uploaded to a configured storage
 * ({@link BackupStorages}). This is the thin wiring over the zenit mechanism -- distinct from
 * {@link BackupDatabases}, which dumps managed TENANT databases.
 *
 * AIDEV-NOTE: the destination is REQUIRED and it is a target RECORD, never a local directory.
 * This class used to write to {@code database.backup_path} and say in its own docblock that
 * off-host transfer was somebody else's problem -- which meant the archive died in exactly the
 * failure it exists for: one dead disk takes the database, the keyring AND the archive. The
 * local file here is STAGING only and is deleted in a finally block, including when the upload
 * failed: a "backup" nobody can distinguish from a real one, sitting on the doomed disk, is
 * worse than none. An unset or unreachable destination fails the nightly task loudly (which
 * surfaces as a dashboard attention item) instead of quietly writing locally.
 *
 * NOT FIXED BY DEFAULT, AND YOU MUST KNOW IT: the archive contains the field-encryption MASTER
 * KEYS IN THE CLEAR and its manifest is UNSIGNED. Off-host therefore means "the destination host
 * can decrypt every secret in this database and could substitute an archive we would restore".
 * The transport is authenticated (the target's host record is pinned and operator-confirmed) but
 * the artifact at rest is not. Treat the destination like the keyring file itself -- unless the
 * operator turned on the passphrase ({@code database.control_plane_passphrase_on}, off by
 * Jelle's ruling, and needed only while a linked server is kept to chosen people): the archive is then sealed with it ({@link PassphraseSeal}) before it leaves
 * this server, and a restore asks for it.
 *
 * @author Jelle De Loecker
 * @since 0.7.0
 */
public final class ControlPlaneBackups {

    /** Key prefix of control-plane archives on the target; also the retention scope. */
    public static final String KEY_PREFIX = "control-plane/";

    /** How an archive's file is called: this, when it was made, and {@link #ARCHIVE_ENDING}. */
    private static final String ARCHIVE_NAME = "control-plane-";
    private static final String ARCHIVE_ENDING = ".zrec";

    /** Subdirectory of the backup path archives are BUILT in before upload, never kept. */
    public static final String STAGING_SUBDIRECTORY = "control-plane-staging";

    private ControlPlaneBackups() {}

    /** One uploaded, remotely re-hashed archive. */
    public record Archive(@NonNull String key, @NonNull String sha256,
                          RecoveryArchive.@NonNull Manifest manifest) {}

    /**
     * Back up the live control-plane database and keyring to the configured storage.
     *
     * @return the created archive, verified BY THE TARGET before this returns
     * @throws IllegalStateException when no destination is configured
     * @throws Violations when the archive would be in the clear and holds what is kept from some ({@link KeptArchive})
     * @throws IOException when the target is unreachable, or the bytes it holds do not match
     */
    public static @NonNull Archive backupNow() throws IOException {
        String name = destinationName();
        Microcopy unsealed = KeptArchive.refusal();
        if (unsealed != null) {
            throw Violations.ofForm(unsealed);
        }
        int retention = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_RETENTION);
        Row storage = requireDestinationRow(name);
        char[] passphrase = configuredPassphrase();
        try {
            KeptSettings.keep();
        } catch (IOException | RuntimeException unkept) {
            // An archive with older settings, or none, still brings every app back.
            Blast.log("TASK: the settings could not be kept for the recovery archive -", unkept.getMessage());
        }
        // Before the database is read: a backup that ends while it is being read may be missing from the archive.
        Instant began = Now.instant();
        Archive archive = BorgBackups.isBorg(storage)
            ? backupToRepository(HohenheimDatabase.datasource(), FieldEncryption.requireKeyring(), storage,
                stagingDirectory(), passphrase)
            : backupNow(HohenheimDatabase.datasource(), FieldEncryption.requireKeyring(), BackupStorages.of(storage),
                stagingDirectory(), retention, name, passphrase);
        // No record hook runs: what Hohenheim made is no change a person made of the storage.
        Models.get(BackupTargetModel.class).find().where(BackupTargetModel.ID.eq(storage.get(BackupTargetModel.ID)))
            .assign(BackupTargetModel.RECOVERY_MADE_AT, began)
            .assign(BackupTargetModel.RECOVERY_KEY, archive.key())
            .assign(BackupTargetModel.RECOVERY_SEALED, passphrase != null).updateAll();
        return archive;
    }

    /**
     * @return when the newest archive on the configured storage read the database, so it knows every backup that had
     *         ended by then; null when that storage got none (or none since this was kept)
     */
    public static @Nullable Instant newestMadeAt() {
        String name = configuredDestinationName();
        Row storage = name == null ? null : Models.get(BackupTargetModel.class).find().noCache()
            .where(BackupTargetModel.NAME.eq(name)).first();
        return storage == null ? null : storage.get(BackupTargetModel.RECOVERY_MADE_AT);
    }

    /**
     * Backs the database and keyring up into a Borg repository as one archive of their own (BorgDumps), sealed with
     * the passphrase as for any storage; the repository's keep rule keeps them.
     *
     * AIDEV-NOTE: refused, before anything is snapshotted, while the repository's passphrase was never shown to a
     * person (FO144 6): that passphrase lives in the database this archive carries, so a lost server would take the
     * only way to open it with it.
     *
     * @throws Violations             the refusal in the board's words, naming where the passphrase is shown
     * @throws BackupStorages.Failure in words when it is not in the repository whole
     */
    public static @NonNull Archive backupToRepository(@NonNull Datasource datasource,
                                                      @NonNull EncryptionKeyring keyring, @NonNull Row storage,
                                                      @NonNull Path stagingDirectory,
                                                      char @Nullable [] passphrase) throws IOException {
        Microcopy refused = BorgDumps.recoveryRefusal(storage);
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
        Files.createDirectories(stagingDirectory);
        String fileName = ARCHIVE_NAME + UtcStamp.now() + ARCHIVE_ENDING;
        Path staged = stagingDirectory.resolve(fileName);
        Path sealed = stagingDirectory.resolve(fileName + ".sealed");
        try {
            RecoveryArchive.Manifest manifest = RecoveryArchive.create(datasource, keyring, staged);
            Path upload = sealedIfAsked(staged, sealed, passphrase);
            String sha256 = SecureTokens.sha256Hex(upload);
            BorgDumps.Stored stored = BorgDumps.sendRecovery(storage, upload);
            Blast.log("TASK: control-plane backup sent to Borg repository", String.valueOf((Object) storage.get(
                BackupTargetModel.NAME)), "and found there whole as", stored.archive());
            return new Archive(stored.archive(), sha256, manifest);
        } finally {
            Files.deleteIfExists(staged);
            Files.deleteIfExists(sealed);
        }
    }

    /** @return the archive to send: sealed with the passphrase into {@code sealed}, or {@code staged} without one */
    private static @NonNull Path sealedIfAsked(@NonNull Path staged, @NonNull Path sealed,
                                               char @Nullable [] passphrase) throws IOException {
        if (passphrase == null) {
            return staged;
        }
        try (InputStream in = Files.newInputStream(staged);
             OutputStream out = Files.newOutputStream(sealed)) {
            PassphraseSeal.seal(passphrase, in, out);
        }
        return sealed;
    }

    /**
     * @return the passphrase the archive is sealed with, or null while the switch is off
     * @throws IllegalStateException when the switch is on and no passphrase is set: refused loudly, never an
     *         archive in the clear the operator believes sealed
     */
    static char @Nullable [] configuredPassphrase() {
        SettingDefinition<Boolean> on = HohenheimSettings.Database.CONTROL_PLANE_PASSPHRASE_ON;
        SettingDefinition<String> held = HohenheimSettings.Database.CONTROL_PLANE_PASSPHRASE;
        if (!Boolean.TRUE.equals(Zenit.SETTINGS_VALUES.getValue(on))) {
            return null;
        }
        String passphrase = Zenit.SETTINGS_VALUES.getValue(held);
        if (passphrase == null || passphrase.isEmpty()) {
            throw new IllegalStateException("Setting " + on.getPath() + " is on but " + held.getPath()
                + " is empty: set the passphrase, or turn the switch off; no archive was made");
        }
        return passphrase.toCharArray();
    }

    /** {@link #backupNow(Datasource, EncryptionKeyring, StorageAdapter, Path, int, String, char[])} in the clear. */
    public static @NonNull Archive backupNow(@NonNull Datasource datasource,
                                             @NonNull EncryptionKeyring keyring,
                                             @NonNull StorageAdapter target,
                                             @NonNull Path stagingDirectory,
                                             int retention,
                                             @NonNull String destinationName) throws IOException {
        return backupNow(datasource, keyring, target, stagingDirectory, retention, destinationName, null);
    }

    /**
     * Back up one datasource + keyring pair to a target and prune old archives THERE.
     *
     * Ordering inside the archive is load-bearing and unchanged: the database is snapshotted
     * first and the keyring read second, so the archived keyring is never older than the
     * archived database.
     *
     * @param retention  of how many days to keep archives on the target ({@link #prune}); 0 or less keeps everything
     * @param passphrase what the archive is sealed with before it is uploaded, null to upload it in the clear
     * @return the created archive, re-hashed by the target before this returns
     */
    public static @NonNull Archive backupNow(@NonNull Datasource datasource,
                                             @NonNull EncryptionKeyring keyring,
                                             @NonNull StorageAdapter target,
                                             @NonNull Path stagingDirectory,
                                             int retention,
                                             @NonNull String destinationName,
                                             char @Nullable [] passphrase) throws IOException {
        // Before the snapshot: a storage that fails at store time already spent the capture.
        BackupStorages.requireUsable(target);

        Files.createDirectories(stagingDirectory);
        String fileName = ARCHIVE_NAME + UtcStamp.now() + ARCHIVE_ENDING;
        Path staged = stagingDirectory.resolve(fileName);
        String key = KEY_PREFIX + fileName;

        RecoveryArchive.Manifest manifest;
        String localSha;
        Path sealed = stagingDirectory.resolve(fileName + ".sealed");
        try {
            manifest = RecoveryArchive.create(datasource, keyring, staged);
            Path upload = sealedIfAsked(staged, sealed, passphrase);
            localSha = SecureTokens.sha256Hex(upload);
            BackupStorages.store(target, key, upload);
        } finally {
            // Always: a surviving local .zrec is indistinguishable from a real backup while
            // being the one thing this class exists to stop producing.
            Files.deleteIfExists(staged);
            Files.deleteIfExists(sealed);
        }

        String remoteSha = BackupStorages.storedSha256(target, key);
        if (!remoteSha.equals(localSha)) {
            BackupStorages.delete(target, key);
            throw new IOException("Control-plane archive " + key + " does not match on the target"
                + " (uploaded sha256 " + localSha + ", the target holds " + remoteSha
                + "); the artifact was removed and nothing was kept locally");
        }

        int pruned = prune(target, retention);

        Blast.log("TASK: control-plane backup written to and read back from", destinationName + placeOf(target, key)
            + ":", key, "(db", manifest.databaseSize(), "bytes, keyring", manifest.keyIds().size(), "keys,",
            pruned, "old archives pruned)");
        return new Archive(key, remoteSha, manifest);
    }

    /**
     * Where the storage keeps the archive, as the storage itself says it ({@link BackupStorages#localFile}): a file of
     * this server, or kept elsewhere.
     *
     * @return {@code ", on this server"}, {@code ", off this server"}, or nothing when the storage could not say
     */
    private static @NonNull String placeOf(@NonNull StorageAdapter target, @NonNull String key) {
        try {
            return BackupStorages.localFile(target, key).isPresent() ? ", on this server" : ", off this server";
        } catch (IOException unknown) {
            return "";
        }
    }

    /**
     * Keeps every archive of the newest day that has one and the last of each day before it, {@code days} days in all,
     * and deletes the others.
     *
     * AIDEV-NOTE: by the day and no longer by the archive since several are made in one night (KeepRecoveryArchive): a
     * count of 7 would have kept three nights. The day is the key's own, in UTC.
     *
     * The keys are timestamp-suffixed, so lexicographic order IS chronological order.
     *
     * @return how many were removed
     */
    private static int prune(@NonNull StorageAdapter target, int days) throws IOException {
        if (days <= 0) {
            return 0;
        }
        List<String> keys = new ArrayList<>(BackupStorages.list(target, KEY_PREFIX));
        keys.sort(Comparator.reverseOrder());
        int pruned = 0;
        Set<String> kept = new LinkedHashSet<>();
        for (String key : keys) {
            String day = dayOf(key);
            boolean newestDay = kept.isEmpty() || (kept.size() == 1 && kept.contains(day));
            if (newestDay || (kept.size() < days && !kept.contains(day))) {
                kept.add(day);
                continue;
            }
            BackupStorages.delete(target, key);
            pruned++;
        }
        return pruned;
    }

    /** @return the day in an archive's key; a key of another form is a day of its own */
    private static @NonNull String dayOf(@NonNull String key) {
        String start = KEY_PREFIX + ARCHIVE_NAME;
        int end = key.indexOf('-', Math.min(start.length(), key.length()));
        return key.startsWith(start) && end > 0 ? key.substring(start.length(), end) : key;
    }

    /** @return the archives the configured target currently holds, newest first */
    public static @NonNull List<String> listBackups() throws IOException {
        Row storage = requireDestinationRow(destinationName());
        if (BorgBackups.isBorg(storage)) {
            return BorgDumps.recoveryArchives(storage);
        }
        List<String> keys = new ArrayList<>(BackupStorages.list(BackupStorages.of(storage), KEY_PREFIX));
        keys.sort(Comparator.reverseOrder());
        return keys;
    }

    /**
     * The configured destination, resolved through the backup-target record and its kind.
     *
     * @throws IllegalStateException when the setting is unset or names no target record; the
     *         message lists the targets that DO exist, because a typo must not read like a
     *         product that has no backups
     */
    // AIDEV-NOTE: resolution is BY NAME and is deterministic only because
    // backup_targets.name carries the backup_targets_name_unique index (M001_HohenheimBaseline).
    // The chain never constrained it, so two targets could legitimately share a name and
    // this .first() picked whichever the store happened to return -- silently uploading the
    // control-plane archive (master keys in the clear) to an arbitrary one of them, while
    // BackupTargetModel's delete refusal protected the other. The name is KEPT rather than
    // swapped for a record id: it is what an operator writes into a settings file and reads
    // back on the dashboard, and the unique index makes it a real identity. If that index
    // ever goes, this must become an id.
    public static @NonNull StorageAdapter requireDestination() {
        return BackupStorages.of(requireDestinationRow(destinationName()));
    }

    /** @return the configured destination's record, as {@link #requireDestination} names its refusals */
    private static @NonNull Row requireDestinationRow(@NonNull String name) {
        Row row = Models.get(BackupTargetModel.class).find()
            .where(BackupTargetModel.NAME.eq(name)).first();
        if (row == null) {
            throw new IllegalStateException(
                "Setting " + HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET.getPath()
                + " names backup target '" + name + "', which does not exist. Configured targets: "
                + knownTargetNames());
        }
        return row;
    }

    /**
     * @throws IllegalStateException when no destination is configured at all -- the deliberate
     *         breaking change: there is no local fallback to degrade to
     */
    private static @NonNull String destinationName() {
        String name = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET);
        if (name == null || name.isBlank()) {
            throw new IllegalStateException(
                "No control-plane backup destination is configured: set "
                + HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET.getPath()
                + " to the name of a backup target. There is deliberately no local default --"
                + " an archive of this database and its keyring on this host's own disk does not"
                + " survive losing this host, which is the only failure it exists for."
                + " Configured targets: " + knownTargetNames());
        }
        return name;
    }

    private static @NonNull String knownTargetNames() {
        List<String> names = new ArrayList<>();
        for (Row row : Models.get(BackupTargetModel.class).find().all()) {
            names.add(String.valueOf((Object) row.get(BackupTargetModel.NAME)));
        }
        return names.isEmpty() ? "(none configured)" : String.join(", ", names);
    }

    /** @return whether a file is a recovery archive, by the name every one is given */
    public static boolean isArchive(@NonNull Path file) {
        String name = String.valueOf(file.getFileName());
        return name.startsWith(ARCHIVE_NAME) && name.contains(ARCHIVE_ENDING);
    }

    /** Where archives are built before upload; never a resting place. */
    public static @NonNull Path stagingDirectory() {
        return DatabaseBackups.backupRoot().resolve(STAGING_SUBDIRECTORY);
    }

    /**
     * Download an archive from the configured target into a private temporary directory,
     * WITHOUT restoring it.
     *
     * LIMITATION, stated rather than papered over: resolving the target reads a backup-target
     * row and its {@code servers} host record, so this needs a READABLE control-plane database.
     * It covers a lost keyring, a bad upgrade or a rollback -- NOT a lost host. In a total loss
     * the operator copies the artifact down themselves (the destination is an ordinary ssh host)
     * and restores it with {@code --restore-control-plane <path>}. Making the destination
     * resolvable without the database would mean a second, weaker authority over which remote
     * host we trust, which the host-record design deliberately refuses.
     *
     * AIDEV-NOTE: fetching and restoring are two calls on purpose: the restore must run with
     * NO datasource open. Swapping the SQLite file under an open pool lets the pool's close()
     * checkpoint its WAL onto the freshly restored file -- the corruption
     * RestoreControlPlaneCommand's note describes, which the old one-call restoreFromTarget
     * walked straight into. The caller fetches (the target is read through the database),
     * closes the datasource, then calls {@link #restore}.
     *
     * @param key the archive key as {@link #listBackups} reports it
     * @return the fetched archive; the caller removes it with {@link #deleteFetched}
     */
    public static @NonNull Path fetchFromTarget(@NonNull String key) throws IOException {
        Row storage = requireDestinationRow(destinationName());
        Path staging = Files.createTempDirectory("hohenheim-control-plane-restore");
        Path fetched = staging.resolve("archive.zrec");
        try {
            if (BorgBackups.isBorg(storage)) {
                // Read back out of the repository, its size and checksum compared with its own record.
                BorgDumps.fetchRecovery(storage, key, fetched);
            } else {
                BackupStorages.retrieve(BackupStorages.of(storage), key, fetched);
            }
            return fetched;
        } catch (IOException | RuntimeException failed) {
            deleteFetched(fetched);
            throw failed;
        }
    }

    /** Remove an archive {@link #fetchFromTarget} downloaded, and its private directory. */
    public static void deleteFetched(@NonNull Path fetched) throws IOException {
        Files.deleteIfExists(fetched);
        Files.deleteIfExists(fetched.getParent());
    }

    /**
     * Restore a recovery archive onto the CONFIGURED database and keyring. Offline only: must run before the
     * datasource is opened (the {@code --restore-control-plane} boot argument), never against a live server.
     *
     * AIDEV-NOTE: on SQLite the archive REPLACES the database file ({@link #databaseFile}); on every other engine it
     * fills the EMPTY database {@code database.url} names (zenit's {@code RecoveryArchive.restoreInto}, which refuses a
     * database holding any table and a keyring lacking an archived key): a server database cannot be replaced from
     * here, so its operator creates the empty database and points the url at it, as on a new install.
     *
     * @return the archive's manifest, and whether the keyring the restore wrote is readable by its owner only
     *         ({@link RecoveryArchive.Restored#keyringOwnerOnly}); false is no failure, the restore is whole, but its
     *         caller must tell the operator that the master keys are readable by others
     */
    public static RecoveryArchive.@NonNull Restored restore(@NonNull Path archive) {
        return restore(archive, null);
    }

    /** @return whether the archive is sealed with a passphrase, so its restore asks for one */
    public static boolean isSealed(@NonNull Path archive) throws IOException {
        try (InputStream in = Files.newInputStream(archive)) {
            return PassphraseSeal.isSealed(in.readNBytes(PassphraseSeal.magicLength()));
        }
    }

    /**
     * An archive ready to be read: the file itself when it is in the clear, else what its passphrase opened, in a
     * private file that goes when this is closed.
     *
     * @param copy whether the file is such a private one
     */
    public record Opened(@NonNull Path file, boolean copy) implements AutoCloseable {
        @Override
        public void close() {
            if (this.copy) {
                deleteQuietly(this.file);
            }
        }
    }

    /**
     * Opens an archive that may be sealed: with the passphrase into a private file in the JVM's own temporary folder,
     * never beside the archive, whose folder may be closed to this user.
     *
     * @param passphrase what the archive was sealed with; null for an archive in the clear
     * @throws IllegalStateException in plain words when the archive is sealed and no passphrase or a wrong one was
     *         given, or it cannot be opened
     */
    public static @NonNull Opened open(@NonNull Path archive, char @Nullable [] passphrase) {
        Path opened = null;
        boolean whole = false;
        try {
            if (!isSealed(archive)) {
                return new Opened(archive, false);
            }
            if (passphrase == null) {
                throw new IllegalStateException("This recovery archive is sealed with a passphrase: give it to"
                    + " restore. Nothing was restored.");
            }
            opened = Files.createTempFile("hohenheim-opened-", ".zrec");
            try (InputStream in = Files.newInputStream(archive);
                 OutputStream out = Files.newOutputStream(opened)) {
                PassphraseSeal.open(passphrase, in, out);
            } catch (PassphraseSeal.WrongPassphraseException wrong) {
                throw new IllegalStateException("The passphrase does not open this recovery archive."
                    + " Nothing was restored.");
            }
            whole = true;
            return new Opened(opened, true);
        } catch (IOException unreadable) {
            throw new IllegalStateException("The recovery archive cannot be opened: " + unreadable.getMessage()
                + ". Nothing was restored.", unreadable);
        } finally {
            if (!whole) {
                deleteQuietly(opened);
            }
        }
    }

    /**
     * @return whether the archive is of the installation on this machine: the keyring here holds the key the archive
     *         was made under, as at the way back from an update; never true where there is no keyring yet
     */
    public static boolean isOfThisInstallation(@NonNull Path archive, char @Nullable [] passphrase) {
        Path keyring = keyringFile();
        if (!Files.isRegularFile(keyring)) {
            return false;
        }
        try (Opened opened = open(archive, passphrase)) {
            return EncryptionKeyring.loadOrCreate(keyring).containsKey(
                RecoveryArchive.verify(opened.file()).activeKeyId());
        }
    }

    /**
     * {@link #restore(Path)} of an archive that may be sealed ({@link #open}); nothing is replaced when it does not
     * open.
     *
     * @param passphrase what the archive was sealed with; null for an archive in the clear
     * @throws IllegalStateException in plain words as {@link #open} says
     */
    public static RecoveryArchive.@NonNull Restored restore(@NonNull Path archive, char @Nullable [] passphrase) {
        DatasourceFactory.Resolution configured = HohenheimDatabase.resolution();
        boolean file = DatabaseEngine.forUrl(configured.url()) == DatabaseEngine.SQLITE;
        Path database = file ? databaseFile() : null;
        Path keyring = keyringFile();
        RecoveryArchive.Restored restored;
        try (Opened opened = open(archive, passphrase)) {
            restored = database != null ? RecoveryArchive.restore(opened.file(), database, keyring)
                : restoreInto(opened.file(), configured, keyring);
        }
        RecoveryArchive.Manifest manifest = restored.manifest();
        try {
            PutBack.mark(manifest.created());
        } catch (IOException unmarked) {
            // Everything is restored: what is lost is that the first start looks for later backups by itself.
            Blast.log("RECOVERY: the restore could not be marked, so the first start does not look through the"
                + " storages by itself -", unmarked.getMessage());
        }
        Blast.log("Restored control-plane recovery archive", archive.toString(),
            "-> database", database != null ? database.toString() : "the empty one database.url names",
            "+ keyring", keyring.toString(),
            "(created", manifest.created() + ", keys", String.join(",", manifest.keyIds())
                + ", keyring owner-only", restored.keyringOwnerOnly() + ")");
        return restored;
    }

    /** Restores the archive into the empty database a resolution names, through a pool of its own. */
    private static RecoveryArchive.@NonNull Restored restoreInto(@NonNull Path archive,
                                                                 DatasourceFactory.@NonNull Resolution database,
                                                                 @NonNull Path keyring) {
        SqlDatasource target = database.create();
        try {
            return RecoveryArchive.restoreInto(archive, target, keyring);
        } finally {
            target.close();
        }
    }

    /**
     * Copies a live control-plane database into an EMPTY database of its engine: a fresh recovery archive of the
     * live one, restored into the empty one, then removed. The live database is only read; its keyring file already
     * holds every archived key, so it is left exactly as it is.
     *
     * @throws IllegalStateException in plain words when the copy cannot be made: the target holds tables, or is of
     *         another engine, or the live database cannot be snapshotted; nothing was written to the target then
     */
    public static void copyInto(@NonNull Datasource live, @NonNull SqlDatasource empty) throws IOException {
        Path staging = Files.createTempDirectory("hohenheim-control-plane-copy");
        Path archive = staging.resolve("copy.zrec");
        try {
            EncryptionKeyring keyring = FieldEncryption.requireKeyring();
            RecoveryArchive.write(live, keyring, archive);
            RecoveryArchive.restoreInto(archive, empty, keyring.getFile());
        } finally {
            deleteQuietly(archive);
            deleteQuietly(staging);
        }
    }

    private static void deleteQuietly(@Nullable Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException leftover) {
            Blast.log("Could not remove the opened recovery archive", file.toString(), leftover.getMessage());
        }
    }

    /**
     * The control-plane SQLite file the settings point at.
     *
     * AIDEV-NOTE: only SQLite's lanes are file operations (the restore REPLACES the file, the migration rehearsal
     * migrates a byte copy of it); on any other engine the restore fills an empty database ({@link #restore}) and the
     * rehearsal migrates a copy made by {@link #copyInto}, so nothing there asks for a file.
     *
     * @throws IllegalStateException when the resolved url is not a plain SQLite file URL
     *         (restore replaces a FILE; it cannot address URL extras)
     */
    public static @NonNull Path databaseFile() {
        // THE resolution the server opens (zenit's database.url, else hohenheim's fallback);
        // a second copy of that precedence here is how a restore replaces the wrong file.
        // A url that is no SQLite file is named in its log form alone: it may carry a password.
        DatasourceFactory.Resolution resolved = HohenheimDatabase.resolution();
        String url = resolved.url();
        if (!url.startsWith("jdbc:sqlite:")) {
            throw new IllegalStateException(
                "database.url is '" + resolved.loggableUrl() + "', which is not a jdbc:sqlite: file URL;"
                + " there is no database FILE on this engine: its restore fills an empty database and its"
                + " rehearsal copies the live one into an empty scratch database");
        }
        Path file = HohenheimDatabase.sqliteFile(url);
        if (file == null) {
            throw new IllegalStateException(
                "database.url '" + resolved.loggableUrl() + "' does not name a SQLite FILE; a control-plane"
                + " restore needs a file path to replace");
        }
        return file;
    }

    /**
     * The keyring file the zenit encryption settings point at, resolved against the settings root as zenit loads it
     * (a relative path used to resolve against the working directory, another file under a rehearsal's settings root).
     */
    public static @NonNull Path keyringFile() {
        return ServerZenitRuntime.settingsFile(
            ServerSettings.VALUES.getValue(ServerSettings.Database.Encryption.KEY_FILE));
    }

    /** @return whether a destination is configured at all (the dashboard's question) */
    public static @Nullable String configuredDestinationName() {
        return Texts.trimmedOrNull(Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET));
    }

    /**
     * @return why the configured destination takes no recovery archive now in words (FO144 6: a Borg repository
     *         whose passphrase was never shown; an archive in the clear while a linked server is kept to chosen
     *         people, {@link KeptArchive}), null when it may or when no destination is configured
     */
    public static @Nullable Microcopy destinationRefusal() {
        String name = configuredDestinationName();
        Row storage = name == null ? null : Models.get(BackupTargetModel.class).find()
            .where(BackupTargetModel.NAME.eq(name)).first();
        Microcopy unsealed = storage == null ? null : KeptArchive.refusal();
        return unsealed != null || storage == null ? unsealed : BorgDumps.recoveryRefusal(storage);
    }
}
