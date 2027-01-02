package be.elevenways.hohenheim.test.database;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.zenit.test.support.LogLines;
import be.elevenways.zenit.test.support.RecordingStorage;
import be.elevenways.protoblast.common.util.BlastLog;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.backup.BackupStorages;
import be.elevenways.hohenheim.server.cli.RestoreControlPlaneCommand;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import be.elevenways.zenit.server.storage.LocalDiskStorageAdapter;
import be.elevenways.zenit.server.storage.PutOptions;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StorageException;
import be.elevenways.zenit.server.storage.StoredObject;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.backup.RecoveryArchive;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.orm.crypto.KeyringGuard;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.server.security.PassphraseSeal;
import be.elevenways.zenit.server.setting.ServerSettings;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The control-plane wiring over zenit's RecoveryArchive: one archive carrying hohenheim's own
 * database AND the field-encryption keyring, UPLOADED to a configured backup target, restorable
 * back to actual decrypted plaintext from that target.
 *
 * A filesystem target keeps this class hermetic; that it works across a genuinely different
 * machine is {@code LiveControlPlaneOffHostBackupTest}'s job. What IS proven here and matters
 * either way: after a successful backup, nothing of the archive is left on the local disk.
 */
class ControlPlaneBackupTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String HOOK_URL = "https://hooks.example.com/services/cp-backup-token-X1";

    @BeforeAll
    static void installTempKeyring() throws Exception {
        FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(
            Files.createTempDirectory("hh-cp-backup").resolve("keys.dry")));
    }

    @AfterAll
    static void revertKeyring() {
        FieldEncryption.installKeyring(null);
    }

    @Test
    void backupRestoreJourneyThroughAConfiguredTarget() throws Exception {
        Path workspace = Files.createTempDirectory("hh-cp-journey");
        Path dbFile = workspace.resolve("live/hohenheim.db");
        Path keyringFile = workspace.resolve("live/field-encryption.keys");
        Path staging = workspace.resolve("staging");
        Path targetRoot = workspace.resolve("elsewhere");

        // 1. A migrated control-plane database with a real encrypted secret, under a real
        //    keyring file, marker recorded by the boot guard.
        // AIDEV-NOTE: deliberately NOT the served app's class database: the subject is the
        // database FILE at a known location -- step 3 proves nothing was written beside it,
        // step 4 deletes it and step 5 restores it to the path the settings name -- so the
        // journey owns its file and migrates it from empty.
        Files.createDirectories(dbFile.getParent());
        EncryptionKeyring keyring = EncryptionKeyring.loadOrCreate(keyringFile);
        FieldEncryption.installKeyring(keyring);
        SqliteDatasource datasource = new SqliteDatasource("jdbc:sqlite:" + dbFile.toAbsolutePath());
        new MigrationRunner(datasource).migrate().requireSuccess();
        // ONE database per test class: the controller identity (and therefore every
        // daemon resource name) resolves through the CURRENT datasource, and a Db scope
        // is thread-local -- so a second, unregistered database would hand any
        // thread-hopping work a different controller's token than the records came from.
        Datasources.replace(Datasources.DEFAULT, datasource);
        Db.run(datasource, () -> {
            KeyringGuard.runPerRegisteredModels();
            Model channels = Models.get(NotificationChannelModel.class);
            Row channel = channels.createEmptyRow();
            channel.set(NotificationChannelModel.NAME, "cp-backup hook");
            channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_WEBHOOK);
            channel.set(NotificationChannelModel.FORMAT, NotificationChannelModel.FORMAT_SLACK);
            channel.set(NotificationChannelModel.URL, HOOK_URL);
            channels.save(channel);
        });

        // 2. The archive is UPLOADED to the storage, and the storage's own re-hash is what
        //    "verified" means. Three older archives of two days are already there, written as the folder target
        //    of before laid them out, so retention has something to prune -- ON THE STORAGE, which
        //    is the only place they exist; an interrupted SSH-era upload's staged name beside them
        //    is no archive and is neither counted nor pruned. The storage is a folder of this server,
        //    and the log says so, never "off-host" (2026-12-19: a folder storage on a drive of the
        //    same server was logged as verified off-host).
        StorageAdapter target = new LocalDiskStorageAdapter(targetRoot);
        Files.createDirectories(targetRoot.resolve("control-plane"));
        Files.writeString(targetRoot.resolve("control-plane/control-plane-20200101-000000.zrec"),
            "old-1");
        Files.writeString(targetRoot.resolve("control-plane/control-plane-20200102-000000.zrec"),
            "old-2");
        Files.writeString(targetRoot.resolve("control-plane/control-plane-20200102-033000.zrec"),
            "old-2, made again after the night's last backup");
        Files.writeString(targetRoot.resolve("control-plane/control-plane-20200103-000000.zrec.part"),
            "half an upload");

        List<String> logged = new CopyOnWriteArrayList<>();
        BlastLog.LogSink previousSink = BlastLog.getLogSink();
        LogLines.captureInto(logged);
        ControlPlaneBackups.Archive archive;
        try {
            archive = ControlPlaneBackups.backupNow(datasource, keyring, target, staging, 2, "test-target");
        } finally {
            BlastLog.setLogSink(previousSink);
        }
        String onThisServer = "TASK: control-plane backup written to and read back from test-target, on this server: "
            + archive.key() + " ";
        assertThat(logged).as("step 2: the log says the storage is on this server")
            .anyMatch(line -> line.startsWith(onThisServer));

        assertThat(archive.key()).as("step 2: the archive landed under the control-plane prefix")
            .startsWith(ControlPlaneBackups.KEY_PREFIX);
        assertThat(target.storedSha256(archive.key()))
            .as("step 2: and the bytes the TARGET holds hash to what was recorded")
            .isEqualTo(archive.sha256());
        assertThat(BackupStorages.list(target, ControlPlaneBackups.KEY_PREFIX))
            .as("step 2: retention keeps 2 days ON THE TARGET, of a day before this one its last archive alone")
            .containsExactlyInAnyOrder(
                "control-plane/control-plane-20200102-033000.zrec", archive.key());

        // 2b. With the operator's passphrase the archive leaves sealed: the storage holds no SQLite page and no key
        //     of the keyring, only the seal's header and its segments. (Another storage: an archive's key names its
        //     second, so one made in the same second on the same storage would replace the one above.) This one
        //     answers as a storage of a remote kind does, keeping no file of this server: the log says off it.
        char[] passphrase = "a passphrase kept elsewhere".toCharArray();
        Path sealedRoot = Files.createDirectories(workspace.resolve("sealed-elsewhere"));
        StorageAdapter sealedTarget = new RecordingStorage(new LocalDiskStorageAdapter(sealedRoot));
        logged.clear();
        LogLines.captureInto(logged);
        ControlPlaneBackups.Archive sealed;
        try {
            sealed = ControlPlaneBackups.backupNow(datasource, keyring, sealedTarget, staging, 2, "sealed-target",
                passphrase);
        } finally {
            BlastLog.setLogSink(previousSink);
        }
        String offThisServer = "TASK: control-plane backup written to and read back from sealed-target, off this"
            + " server: " + sealed.key() + " ";
        assertThat(logged).as("step 2b: the log says the storage is off this server")
            .anyMatch(line -> line.startsWith(offThisServer));
        byte[] stored = Files.readAllBytes(sealedRoot.resolve(sealed.key()));
        assertThat(PassphraseSeal.isSealed(stored)).as("step 2b: sealed").isTrue();
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).as("step 2b: nothing in the clear")
            .doesNotContain("SQLite format").doesNotContain(keyring.activeKeyId());
        assertThat(sealedTarget.storedSha256(sealed.key())).as("step 2b: verified by the storage too")
            .isEqualTo(sealed.sha256());

        // 2c. A storage that takes the bytes and fails its last step: the refusal names the public category alone, the
        //     log says what the storage answered, each cause once (2026-12-26: a NAS's 500 was kept nowhere).
        StorageAdapter failing = new RecordingStorage(new LocalDiskStorageAdapter(sealedRoot)) {
            @Override
            public @NonNull StoredObject put(@NonNull String key, @NonNull InputStream data,
                                             @NonNull PutOptions options) {
                String answer = "nas: CompleteMultipartUpload " + key + " answered 500 (InternalError)";
                throw new StorageException(StorageException.Kind.IO, key, answer, new IllegalStateException(answer));
            }
        };
        logged.clear();
        LogLines.captureInto(logged);
        Throwable notStored;
        try {
            notStored = catchThrowable(() -> BackupStorages.store(failing, "instance-9/b.hib", keyringFile));
        } finally {
            BlastLog.setLogSink(previousSink);
        }
        assertThat(notStored).as("step 2c: the public category, and no cause to show or keep")
            .isInstanceOfSatisfying(BackupStorages.Failure.class, failure ->
                assertThat(failure.words()).isEqualTo(BackupStorages.unavailable())).hasNoCause();
        assertThat(logged).as("step 2c: the log says what the storage answered").containsExactly(
            "BACKUP: a storage could not store instance-9/b.hib - StorageException: nas: CompleteMultipartUpload"
                + " instance-9/b.hib answered 500 (InternalError)");

        // 3. THE POINT: nothing of the archive is on the local disk. A local copy would die in
        //    the very failure this backup exists for.
        assertThat(archivesUnder(staging))
            .as("step 3: the staging directory holds no archive -- the only copy is on the target")
            .isEmpty();
        assertThat(archivesUnder(workspace.resolve("live")))
            .as("step 3: and none was written beside the database either").isEmpty();

        // 4. Total loss of the working copy: database, sidecars AND keyring.
        datasource.close();
        Files.deleteIfExists(dbFile);
        Files.deleteIfExists(Path.of(dbFile + "-wal"));
        Files.deleteIfExists(Path.of(dbFile + "-shm"));
        Files.deleteIfExists(keyringFile);

        // 5. Restore reads the archive back FROM the target and puts both halves where the
        //    settings say they belong.
        String originalPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.PATH);
        String originalUrl = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.URL);
        // The served class database's own address (database.url) wins over the hohenheim keys: step 5 names none.
        String originalZenitUrl = ServerSettings.VALUES.getValue(ServerSettings.Database.URL);
        String originalKeyFile = ServerSettings.VALUES.getValue(
            ServerSettings.Database.Encryption.KEY_FILE);
        Path fetched = workspace.resolve("fetched.zrec");
        try {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.PATH, dbFile.toString());
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.URL, "");
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, null);
            ServerSettings.VALUES.setValue(
                ServerSettings.Database.Encryption.KEY_FILE, keyringFile.toString());
            BackupStorages.retrieve(sealedTarget, sealed.key(), fetched);
            // A sealed archive asks its passphrase, and a wrong one is refused plainly with nothing replaced.
            assertThat(catchThrowable(() -> ControlPlaneBackups.restore(fetched)))
                .as("step 5: asked for its passphrase").hasMessageContaining("sealed with a passphrase");
            assertThat(catchThrowable(() -> ControlPlaneBackups.restore(fetched, "not it".toCharArray())))
                .as("step 5: a wrong one").hasMessage("The passphrase does not open this recovery archive."
                    + " Nothing was restored.");
            assertThat(Files.exists(keyringFile)).as("step 5: nothing replaced").isFalse();
            // Its folder is closed to writing, as one somebody else put it in is: it is opened elsewhere.
            Path closed = Files.createDirectory(workspace.resolve("closed"));
            Path sealedThere = Files.copy(fetched, closed.resolve("fetched.zrec"));
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("r-x------"));
            // The offline command restores it, the passphrase read from a file as a restore without a console does.
            Path passphraseFile = workspace.resolve("passphrase.txt");
            Files.writeString(passphraseFile, new String(passphrase) + "\n");
            List<String> said = new ArrayList<>();
            String[] asked = {RestoreControlPlaneCommand.FLAG, sealedThere.toString(),
                RestoreControlPlaneCommand.PASSPHRASE_FILE + "=" + passphraseFile};
            // On a machine that is not the archive's own it says what starting it does, and restores nothing until
            // somebody said that the old server is off.
            assertThat(catchThrowable(() -> RestoreControlPlaneCommand.restore(OfflineCommandContext.parse(asked,
                    said::add), sealedThere))).as("step 5: nobody said that the old server is off")
                .isInstanceOf(OfflineCommandException.class).hasMessageStartingWith("Nothing was restored.");
            assertThat(said).as("step 5: what it does is said first").anyMatch(line -> line.contains("acts as that"
                + " server: it reports to its master")).anyMatch(line -> line.contains("the two harm each other"));
            assertThat(Files.exists(keyringFile)).as("step 5: THE ASSERTION, nothing replaced").isFalse();
            String[] answered = {asked[0], asked[1], asked[2], RestoreControlPlaneCommand.OLD_SERVER_IS_OFF};
            RecoveryArchive.Restored restored = RestoreControlPlaneCommand.restore(OfflineCommandContext.parse(
                answered, said::add), sealedThere);
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
            assertThat(restored.manifest().activeKeyId())
                .as("step 5: the restored archive names the key it was made under")
                .isEqualTo(sealed.manifest().activeKeyId());
            assertThat(restored.keyringOwnerOnly())
                .as("step 5: on a filesystem that keeps POSIX permissions the restore reports the keyring owner-only")
                .isTrue();
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(keyringFile)))
                .as("step 5: and the keyring it wrote reads back as its owner's alone, as it reported")
                .isEqualTo("rw-------");
        } finally {
            Files.deleteIfExists(fetched);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.PATH, originalPath);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.URL,
                originalUrl == null ? "" : originalUrl);
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, originalZenitUrl);
            ServerSettings.VALUES.setValue(
                ServerSettings.Database.Encryption.KEY_FILE, originalKeyFile);
        }

        // 6. The restored pair passes the boot guard and the secret reads back as the ACTUAL
        //    decrypted plaintext -- not merely "the file exists".
        FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(keyringFile));
        SqliteDatasource restored = new SqliteDatasource("jdbc:sqlite:" + dbFile.toAbsolutePath());
        try {
            Db.run(restored, () -> {
                KeyringGuard.runPerRegisteredModels();
                List<Row> rows = Models.get(NotificationChannelModel.class).find().all();
                assertThat(rows).as("step 6: the restored database holds the channel").hasSize(1);
                assertThat((String) rows.get(0).get(NotificationChannelModel.URL))
                    .as("step 6: the encrypted webhook URL decrypts to its exact plaintext")
                    .isEqualTo(HOOK_URL);
            });
        } finally {
            restored.close();
        }
    }

    /**
     * No destination and a wrong destination are both loud refusals, and neither degrades to a
     * local write. The positive anchor is the journey above: a configured target works.
     */
    @Test
    void anUnconfiguredOrUnknownDestinationIsRefusedByName() throws Exception {
        Path workspace = Files.createTempDirectory("hh-cp-destination");
        SqlDatasource datasource = APP.renewDatabase();

        String original = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET);
        try {
            Db.run(datasource, () -> {
                Row row = Models.get(BackupTargetModel.class).createEmptyRow();
                row.set(BackupTargetModel.NAME, "somewhere-else");
                row.set(BackupTargetModel.KIND, "hohenheim:filesystem");
                row.set(BackupTargetModel.SETTINGS,
                    java.util.Map.of("path", workspace.resolve("elsewhere").toString()));
                Models.get(BackupTargetModel.class).save(row);

                // 1. Unset: refused, naming the setting and saying there is no local fallback.
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "");
                assertThatThrownBy(ControlPlaneBackups::requireDestination)
                    .as("step 1: an unconfigured destination refuses instead of writing locally")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("control_plane_backup_target")
                    .hasMessageContaining("does not survive losing this host")
                    .hasMessageContaining("somewhere-else");
                assertThat(ControlPlaneBackups.configuredDestinationName())
                    .as("step 1: and the dashboard can see it is unconfigured").isNull();

                // 2. A typo names no target: refused, listing the ones that DO exist, so it
                //    never reads like a product with no backup targets at all.
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "typo");
                assertThatThrownBy(ControlPlaneBackups::requireDestination)
                    .as("step 2: an unknown target name refuses and lists the known ones")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("'typo'")
                    .hasMessageContaining("somewhere-else");

                // 3. The configured one resolves to a live target.
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "somewhere-else");
                assertThat(ControlPlaneBackups.requireDestination())
                    .as("step 3: a correctly named target resolves").isNotNull();

                // 4. A file the command's user cannot open is said to be that, never looked for on the storage; a
                //    name that is on neither says where it was looked for.
                assertThatThrownBy(() -> new RestoreControlPlaneCommand().run(OfflineCommandContext.parse(new String[] {
                    RestoreControlPlaneCommand.FLAG + "=/root/recovery.zrec"}, line -> { })))
                    .as("step 4: a file in a closed folder").isInstanceOf(OfflineCommandException.class)
                    .hasMessageContaining("who cannot open /root/recovery.zrec").hasMessageContaining("as /root is")
                    .hasMessageContaining("Nothing was done");
                assertThatThrownBy(() -> new RestoreControlPlaneCommand().run(OfflineCommandContext.parse(new String[] {
                    RestoreControlPlaneCommand.FLAG + "=recovery.zrec"}, line -> { })))
                    .as("step 4: a bare name").isInstanceOf(OfflineCommandException.class)
                    .hasMessageContaining("No file recovery.zrec can be read in ")
                    .hasMessageContaining("give a file by its full path");
            });
        } finally {
            Zenit.SETTINGS_VALUES.setValue(
                HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET,
                original == null ? "" : original);
        }
    }

    /**
     * The dashboard must say so BEFORE 02:30, and must stay silent once a destination exists.
     * A collector that always fires is the same defect as one that never does.
     */
    @Test
    void theDashboardRaisesAnItemWhileNoDestinationIsConfigured() {
        String original = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET);
        try {
            Zenit.SETTINGS_VALUES.setValue(
                HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "");
            List<AttentionItem> unconfigured = new ArrayList<>();
            AttentionCollector.controlPlaneBackupDestination(unconfigured);
            assertThat(unconfigured)
                .as("step 1: an unconfigured off-host destination is a dashboard item")
                .hasSize(1);
            assertThat(unconfigured.get(0).severity())
                .as("step 1: at error severity -- there is no backup at all").isEqualTo(AttentionSeverity.ERROR);
            assertThat(unconfigured.get(0).target().toUrl())
                .as("step 1: pointing at the settings group where it is fixed")
                .isEqualTo("/admin/settings?section=setting-backups-database#setting-backups-database");

            Zenit.SETTINGS_VALUES.setValue(
                HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "somewhere");
            List<AttentionItem> configured = new ArrayList<>();
            AttentionCollector.controlPlaneBackupDestination(configured);
            assertThat(configured)
                .as("step 2: and it goes silent once a destination is named").isEmpty();
        } finally {
            Zenit.SETTINGS_VALUES.setValue(
                HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET,
                original == null ? "" : original);
        }
    }

    @Test
    void databaseFileResolutionRefusesWhatRestoreCannotReplace() {
        String originalPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.PATH);
        String originalUrl = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.URL);
        // The hohenheim key decides only without zenit's database.url, which the served class database sets.
        String originalZenitUrl = ServerSettings.VALUES.getValue(ServerSettings.Database.URL);
        try {
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, null);
            // A plain sqlite URL resolves to its file, query parameters stripped.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.URL,
                "jdbc:sqlite:/tmp/cp-test.db?foreign_keys=on");
            assertThat(ControlPlaneBackups.databaseFile())
                .isEqualTo(Path.of("/tmp/cp-test.db"));

            // A non-sqlite URL is refused: restore replaces a FILE, it cannot address this.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.URL,
                "jdbc:postgresql://localhost/hh");
            assertThatThrownBy(ControlPlaneBackups::databaseFile)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("jdbc:sqlite:");

            // A memory URL names no file at all.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.URL,
                "jdbc:sqlite::memory:");
            assertThatThrownBy(ControlPlaneBackups::databaseFile)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("FILE");
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.PATH, originalPath);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.URL,
                originalUrl == null ? "" : originalUrl);
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, originalZenitUrl);
        }
    }

    private static List<Path> archivesUnder(Path root) throws java.io.IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (var walk = Files.walk(root)) {
            return walk.filter(path -> path.getFileName().toString().endsWith(".zrec")).toList();
        }
    }
}
