package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.test.host.LiveRemoteHost;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.orm.crypto.KeyringGuard;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.setting.ServerSettings;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The guarantee a local directory could never meet: the control-plane
 * recovery archive -- this controller's own database AND the field-encryption keyring -- lands
 * on a GENUINELY DIFFERENT machine, and a controller that has lost both halves gets them back
 * from there with the encrypted values still decrypting.
 *
 * The proof that the archive really left this machine is not the target object's word: an
 * INDEPENDENT ssh exchange re-hashes the committed artifact and reports the remote's
 * {@code uname -n}, and the local staging directory is asserted to hold nothing, so the bytes
 * the restore reads could only have crossed the wire.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class LiveControlPlaneOffHostBackupTest {

    private static final String REMOTE_HOST_NAME = "offhost-control-plane-host";
    private static final String HOOK_URL = "https://hooks.example.com/services/off-host-token-Z9";

    private static LiveRemoteHost remote;
    private static String remoteBase;
    /** An independent ssh lane to the remote, never through the backup target. */
    private static LiveRemoteHost.Shell shell;
    private static int remoteServerId;
    private static Path workspace;
    private static SqliteDatasource datasource;
    /** The control-plane database that is OPEN right now, or null inside the total-loss window. */
    private static SqliteDatasource controlPlane;
    /** The JVM's default registration before this class replaced it, handed back in tearDown. */
    private static Datasource previousDefault;
    private static String previousBackupTarget;
    private static String previousDataPath;
    private static Path dbFile;
    private static Path keyringFile;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveRemoteHost.requireAvailable();

        previousDefault = Datasources.getDefault();
        previousBackupTarget = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET);
        previousDataPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        workspace = Files.createTempDirectory("hh-offhost-control-plane");
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, workspace.resolve("data").toString());
        dbFile = workspace.resolve("live/hohenheim.db");
        keyringFile = workspace.resolve("live/field-encryption.keys");
        Files.createDirectories(dbFile.getParent());

        FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(keyringFile));
        datasource = new SqliteDatasource("jdbc:sqlite:" + dbFile.toAbsolutePath());
        new MigrationRunner(datasource).migrate().requireSuccess();
        Datasources.replace(Datasources.DEFAULT, datasource);
        controlPlane = datasource;

        shell = remote.verifiedShell();

        Db.run(datasource, () -> {
            Row host = remote.enrol(REMOTE_HOST_NAME);
            HostKeys.ScanResult scan = HostKeys.scanAndPin(host);
            assertThat(scan.fingerprint())
                .as("setup: the scanned key is the one the operator read on the host itself")
                .isEqualTo(remote.fingerprint());
            HostKeys.confirm(Models.get(HostModel.class).findByName(REMOTE_HOST_NAME));
            remoteServerId = Models.get(HostModel.class)
                .findByName(REMOTE_HOST_NAME).get(HostModel.ID);
        });
    }

    /**
     * Remove the remote run directory, close what this class opened, and hand the JVM its
     * default datasource back.
     *
     * AIDEV-NOTE: the remote cleanup runs INSIDE the open control-plane database. The pinned
     * ssh seam keys its known_hosts store on the controller identity, which is a row in that
     * database; this class used to leave the restored database CLOSED and registered as the
     * JVM default, so the cleanup resolved the identity through a closed datasource. That only
     * ever worked while a closed SQLite datasource silently reopened (zenit refuses that now).
     */
    @AfterAll
    static void tearDown() throws IOException {
        if (workspace == null) {
            return;
        }
        try {
            if (remote != null && remoteBase != null) {
                if (controlPlane != null) {
                    IOException[] failed = new IOException[1];
                    Db.run(controlPlane, () -> {
                        try {
                            shell.removeBackupDirectory();
                        } catch (IOException e) {
                            failed[0] = e;
                        }
                    });
                    if (failed[0] != null) {
                        throw failed[0];
                    }
                } else {
                    System.out.println("=== cleanup: the run died between the total loss and the"
                        + " restore, so no controller identity can pin the remote; "
                        + remoteBase + " is left on " + remote.target());
                }
            }
        } finally {
            if (controlPlane != null) {
                controlPlane.close();
            }
            if (datasource != null && datasource != controlPlane) {
                datasource.close();
            }
            if (previousDefault != null) {
                Datasources.replace(Datasources.DEFAULT, previousDefault);
            } else {
                Datasources.unregister(Datasources.DEFAULT);
            }
            FieldEncryption.installKeyring(null);
            // The destination setting is JVM-global: left set, it changes every later class's attention items.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET,
                previousBackupTarget);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, previousDataPath);
            deleteTree(workspace);
        }
    }

    @Test
    void theControlPlaneArchiveLivesOnAnotherMachineAndRestoresFromIt() throws Exception {
        EncryptionKeyring keyring = FieldEncryption.requireKeyring();

        // 1. A control-plane database holding a real encrypted secret.
        Db.run(datasource, () -> {
            KeyringGuard.runPerRegisteredModels();
            Model channels = Models.get(NotificationChannelModel.class);
            Row channel = channels.createEmptyRow();
            channel.set(NotificationChannelModel.NAME, "off-host hook");
            channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_WEBHOOK);
            channel.set(NotificationChannelModel.FORMAT, NotificationChannelModel.FORMAT_SLACK);
            channel.set(NotificationChannelModel.URL, HOOK_URL);
            channels.save(channel);
        });

        // 2. The destination is the ENROLLED remote host, walked through the real ceremony in
        //    setUp: scan, out-of-band confirm, pin. Never a typed-in user@host.
        remoteBase = shell.createBackupDirectory();
        // The archive contains the enrolled client identity AND its keyring. Only sealed bytes may leave the test.
        char[] passphrase = SecureTokens.randomToken(32).toCharArray();
        String[] key = new String[1];
        String[] recordedSha = new String[1];
        Path staging = workspace.resolve("staging");
        Db.run(datasource, () -> {
            Row targetRow = Models.get(BackupTargetModel.class).createEmptyRow();
            targetRow.set(BackupTargetModel.NAME, "control-plane-offhost");
            targetRow.set(BackupTargetModel.KIND, "hohenheim:ssh");
            targetRow.set(BackupTargetModel.SETTINGS, Map.of(
                "server", HostModel.registryKeyOf(remoteServerId),
                "path", remoteBase));
            Models.get(BackupTargetModel.class).save(targetRow);
            assertThat((String) Models.get(HostModel.class).findById(remoteServerId)
                    .get(HostModel.ADMISSION))
                .as("step 2: the destination is a STORAGE host -- trusted and confirmed, never"
                    + " ADMITTED for placement, and it does not need to be")
                .isEqualTo(HostModel.ADMISSION_BLOCKED);

            Zenit.SETTINGS_VALUES.setValue(
                HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "control-plane-offhost");
            StorageAdapter target = ControlPlaneBackups.requireDestination();

            // 3. Back up. Completion means the REMOTE re-hashed the committed artifact.
            ControlPlaneBackups.Archive archive = run(() -> ControlPlaneBackups.backupNow(
                datasource, keyring, target, staging, 2, "control-plane-offhost", passphrase));
            key[0] = archive.key();
            recordedSha[0] = archive.sha256();
            assertThat(recordedSha[0]).as("step 3: with a remote-computed sha256")
                .matches("[0-9a-f]{64}");
        });

        // 3b. FIRST, before believing anything about the remote: nothing of the archive stayed
        //     here. A "successful" backup whose bytes are all still on this disk is the exact
        //     defect this rework exists to kill, and it must fail HERE, not later.
        assertThat(archivesUnder(workspace))
            .as("step 3b: no copy of the control-plane archive remains on the controller's own"
                + " disk -- the only copy is on the other machine")
            .isEmpty();

        // 4. The artifact is on the OTHER machine. This exchange is independent of the target
        //    object: its own ssh, its own sha256sum, and it names the host it ran on.
        String remoteFile = remoteBase + "/" + key[0];
        String[] answer = shell.exec("uname -n; sha256sum -b " + HostShell.quote(remoteFile)
            + " | cut -d' ' -f1; stat -c %s " + HostShell.quote(remoteFile)).split("\\s+");
        assertThat(answer[0])
            .as("step 4: the control-plane archive lives on a machine that is not this one")
            .isNotEqualTo(LiveRemoteHost.localHostname());
        assertThat(answer[1]).as("step 4: and its bytes there hash to what was recorded")
            .isEqualTo(recordedSha[0]);
        assertThat(Long.parseLong(answer[2]))
            .as("step 4: with real bytes, not an empty committed name").isGreaterThan(0L);
        assertThat(shell.backupFiles())
            .as("step 4: only the committed archive, no staging debris").isEqualTo(key[0]);

        // 5. Materialise the independent SSH pin while the controller identity is still available.
        LiveRemoteHost.Fetch fetch = shell.prepareFetch(remoteFile);

        // 6. Total loss of the controller: database, sidecars and keyring.
        datasource.close();
        controlPlane = null;
        Files.deleteIfExists(dbFile);
        Files.deleteIfExists(Path.of(dbFile + "-wal"));
        Files.deleteIfExists(Path.of(dbFile + "-shm"));
        Files.deleteIfExists(keyringFile);
        assertThat(Files.exists(dbFile)).as("step 6: the database is gone").isFalse();
        assertThat(Files.exists(keyringFile)).as("step 6: and so is the keyring").isFalse();

        // 7. A fresh controller pulls both halves back ACROSS THE WIRE and reads the secret.
        //    The fetch runs through the INDEPENDENT ssh helper, not the backup target: the
        //    target resolves its destination from a `servers` row, which lives in the database
        //    that is gone. That is the honest total-loss order (and the documented limitation
        //    on restoreFromTarget) -- and it makes the bytes provably free of any local state.
        String originalPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.PATH);
        String originalUrl = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.URL);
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
            fetch.into(fetched);
            assertThat(SecureTokens.sha256Hex(fetched)).as("step 7: the same bytes came back").isEqualTo(recordedSha[0]);
            assertThat(ControlPlaneBackups.isSealed(fetched)).as("step 7: the archive is sealed").isTrue();
            assertThat(ControlPlaneBackups.databaseFile()).isEqualTo(dbFile);
            assertThat(ControlPlaneBackups.keyringFile()).isEqualTo(keyringFile);
            ControlPlaneBackups.restore(fetched, passphrase);
        } finally {
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, originalZenitUrl);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.PATH, originalPath);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.URL,
                originalUrl == null ? "" : originalUrl);
            ServerSettings.VALUES.setValue(
                ServerSettings.Database.Encryption.KEY_FILE, originalKeyFile);
            Files.deleteIfExists(fetched);
        }

        FieldEncryption.installKeyring(EncryptionKeyring.loadOrCreate(keyringFile));
        // The restored database IS the controller now (its identity row came back with it),
        // and it stays open until tearDown has cleaned the remote through it.
        SqliteDatasource restored = new SqliteDatasource("jdbc:sqlite:" + dbFile.toAbsolutePath());
        Datasources.replace(Datasources.DEFAULT, restored);
        controlPlane = restored;
        Db.run(restored, () -> {
            KeyringGuard.runPerRegisteredModels();
            List<Row> rows = Models.get(NotificationChannelModel.class).find().all();
            assertThat(rows).as("step 7: the restored database holds the channel").hasSize(1);
            assertThat((String) rows.get(0).get(NotificationChannelModel.URL))
                .as("step 7: and its encrypted webhook URL decrypts to its exact plaintext,"
                    + " from bytes that only ever existed on the other machine")
                .isEqualTo(HOOK_URL);
        });
    }

    // -- plumbing -------------------------------------------------------------

    private static List<Path> archivesUnder(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (var walk = Files.walk(root)) {
            List<Path> found = new ArrayList<>();
            walk.filter(path -> path.getFileName().toString().endsWith(".zrec"))
                .forEach(found::add);
            return found;
        }
    }

    private interface ThrowingSupplier<T> {
        T get() throws IOException;
    }

    private static <T> T run(ThrowingSupplier<T> supplier) {
        try {
            return supplier.get();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            List<Path> paths = new ArrayList<>(walk.toList());
            for (int index = paths.size() - 1; index >= 0; index--) {
                Files.deleteIfExists(paths.get(index));
            }
        } catch (IOException ignored) {
            // a leftover temp directory is not worth failing a green run over
        }
    }
}
