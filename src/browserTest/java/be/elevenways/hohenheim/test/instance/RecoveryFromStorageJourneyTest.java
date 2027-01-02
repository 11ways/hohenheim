package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.backup.BackupKeys;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.files.FileSets;
import be.elevenways.hohenheim.server.backup.files.FileSource;
import be.elevenways.hohenheim.server.cli.ListStorageBackupsCommand;
import be.elevenways.hohenheim.server.cli.RestoreControlPlaneCommand;
import be.elevenways.hohenheim.server.cli.UnpackBackupCommand;
import be.elevenways.hohenheim.server.cluster.ForkedHohenheim;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.database.DumpTargetFixture;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.orm.crypto.EncryptionKeyring;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.setting.DryFileSource;
import be.elevenways.zenit.server.setting.DrySettingsWriter;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.HostProcess;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server is lost the morning after a night of backups: another machine, with nothing but its storage and its recovery
 * archive, unpacks one backup by hand, and becomes that server, knowing every backup that opens and naming each that
 * does not.
 *
 * AIDEV-NOTE: the second installation is a process of its own, the real offline commands and the real boot, with its
 * own folder, database and keyring: what it knows can come from the archive and the storage alone.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
class RecoveryFromStorageJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final Duration COMMAND = Duration.ofMinutes(1);

    @TempDir
    Path tmp;

    private DumpTargetFixture vault;
    private Path settings;

    @AfterEach
    void restoreSettings() {
        Now.setOffset(Duration.ZERO);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "");
        if (this.vault != null) {
            this.vault.close();
        }
        if (this.settings != null) {
            new DrySettingsWriter(this.settings).set(HohenheimSettings.Database.BACKUP_RETENTION, null)
                .setPath("network.port", null).persist();
        }
        BackupLaneFixture.uninstall();
    }

    @Test
    @Timeout(150)
    void anotherMachineBecomesTheLostServerAndKnowsItsLastNight() throws Exception {
        HohenheimEndpoints.init();
        SqlDatasource datasource = APP.database();
        BackupLaneFixture world = BackupLaneFixture.install(datasource);
        Path storage = world.targetRoot;
        InstanceBackups backups = new InstanceBackups();
        String token = ControllerIdentity.token();

        // 1. The evening: an app and a database, each with a backup, and the recovery archive that knows those.
        int shop = BackupLaneFixture.instanceRecord("Shop", world.hostId);
        new InstanceService().deploy(shop);
        int known = backups.backupNow(shop, world.targetId, world.target);
        DumpTargetFixture.Scripted engine = DumpTargetFixture.scriptedDumps(new AtomicInteger());
        this.vault = DumpTargetFixture.install("dump-vault");
        Path dumps = this.vault.root();
        DumpTargetFixture.databaseRow("shopdb", DatabaseModel.ENGINE_POSTGRES);
        String oldDump = DatabaseBackups.backUp(engine, "shopdb").get(DatabaseDumpModel.REMOTE_KEY);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "backup-test-target");
        //    One dump is still on its way when the archive is made, and arrives after it.
        Now.setOffset(Now.offset().plusSeconds(1));
        Row sending = DatabaseBackups.backUp(engine, "shopdb");
        DatabaseDumpModel ledger = Models.get(DatabaseDumpModel.class);
        ledger.find().where(DatabaseDumpModel.ID.eq(sending.get(DatabaseDumpModel.ID)))
            .assign(DatabaseDumpModel.STATUS, BackupStatus.UPLOADING.key())
            .assign(DatabaseDumpModel.SHA256, null).updateAll();
        //    Its settings file says how many backups it keeps and where its panel listens.
        this.settings = ServerZenitRuntime.localSettingsFile();
        new DrySettingsWriter(this.settings).set(HohenheimSettings.Database.BACKUP_RETENTION, 30)
            .setPath("network.port", 3017).persist();
        ControlPlaneBackups.backupNow();
        Path archive = onlyArchive(storage);

        // 2. The night after it: a backup of each, unknown to the archive. Beside them lie a backup sealed with another
        //    Hohenheim's key, one cut short, and one of an app this server had only later, whose folder is a real tar,
        //    a link in it.
        Now.setOffset(Now.offset().plusSeconds(2));
        int newer = backups.backupNow(shop, world.targetId, world.target);
        String newDump = DatabaseBackups.backUp(engine, "shopdb").get(DatabaseDumpModel.REMOTE_KEY);
        Now.setOffset(Duration.ZERO);
        String newerKey = BackupLaneFixture.remoteKeyOf(newer);
        Path sealed = storage.resolve(newerKey);
        byte[] whole = Files.readAllBytes(sealed);
        byte[] foreign = whole.clone();
        foreign[6] = 'Z';
        place(storage, "another-installation/instance-4/20270101-030000-9.hib", foreign);
        place(storage, token + "/instance-" + shop + "/20270101-030000-900.hib", Arrays.copyOf(whole, whole.length / 2));
        String album = token + "/instance-4711/20270101-040000-901.hib";
        Files.createDirectories(storage.resolve(album).getParent());
        albumBackup(storage.resolve(album), new FileSets(world.target, token + "/files/S4711",
            BackupKeys.of(FieldEncryption.requireKeyring())));

        // 3. Another machine with a copy of the archive and no Hohenheim: the offline command lists both storages by
        //    the names in the archive, and unpacks one app's backup and one dump into folders of files.
        Path elsewhere = Files.createDirectories(this.tmp.resolve("elsewhere"));
        Path copy = Files.copy(archive, elsewhere.resolve("recovery.zrec"));
        String listed = offline(elsewhere, 0, ListStorageBackupsCommand.FLAG, "--recovery-archive=" + copy);
        assertThat(listed).as("step 3: what lies there, by its name in the archive")
            .contains("Storage backup-test-target: " + storage).contains("Storage dump-vault: " + dumps)
            .contains("  Shop, app, ").contains("    " + newerKey).contains("  shopdb, database dump, ")
            .contains("    " + newDump).contains("  app number 4711, app, 2027-01-01T04:00:00Z")
            .doesNotContain("    " + ControlPlaneBackups.KEY_PREFIX);
        Path unpacked = elsewhere.resolve("album");
        String said = offline(elsewhere, 0, UnpackBackupCommand.FLAG + "=" + album, "--recovery-archive=" + copy,
            "--into=" + unpacked);
        assertThat(List.of(Files.readString(unpacked.resolve("folders/photos/2026/one.jpg")),
                Files.readSymbolicLink(unpacked.resolve("folders/photos/newest")).toString()))
            .as("step 3: THE ASSERTION, its folder with its files: %s", said)
            .containsExactly("first photo", "2026/one.jpg");
        assertThat(Files.readString(unpacked.resolve("folders/scans/2025/page.txt")))
            .as("step 3: THE ASSERTION, and the folder whose files never change, kept as a list beside it")
            .isEqualTo("a scanned page");
        assertThat(said).as("step 3: and what each part is").contains("App Album, backed up at 2027-01-01T04:00:00Z")
            .contains("folders/photos - its folder /data/photos")
            .contains("folders/scans - its folder /data/scans, whose files never change: 1 files");
        assertThat(Files.readString(unpacked.resolve("settings.json"))).as("step 3: what it was").contains("fake/album");
        try (Stream<Path> left = Files.list(unpacked)) {
            assertThat(left.map(path -> path.getFileName().toString()).sorted().toList())
                .as("step 3: nothing of the work is left").containsExactly("folders", "settings.json");
        }
        Path plain = elsewhere.resolve("dump");
        said = offline(elsewhere, 0, UnpackBackupCommand.FLAG + "=" + newDump, "--recovery-archive=" + copy,
            "--into=" + plain);
        try (Stream<Path> files = Files.list(plain)) {
            Path dump = files.findFirst().orElseThrow();
            assertThat(Files.readString(dump)).as("step 3: THE ASSERTION, the dump's own text").contains("INSERT INTO");
            assertThat(Files.getPosixFilePermissions(dump)).as("step 3: its owner's alone").hasSize(2);
        }
        //    One that does not open says so and leaves nothing; nor is a database or keyring made here.
        said = offline(elsewhere, 1, UnpackBackupCommand.FLAG + "=another-installation/instance-4/20270101-030000-9.hib",
            "--recovery-archive=" + copy, "--into=" + elsewhere.resolve("closed"));
        assertThat(said).as("step 3: another's backup is refused in words").contains("Nothing was unpacked.");
        try (Stream<Path> left = Files.list(elsewhere)) {
            // Hohenheim's program makes its settings folder wherever it runs.
            assertThat(left.map(path -> path.getFileName().toString()).filter(name -> !"settings".equals(name)).sorted()
                .toList()).as("step 3: nothing else was made")
                .containsExactly("album", "dump", "offline.log", "recovery.zrec");
        }

        // 4. That machine becomes the server. Nothing is put back before somebody says that the old one is off.
        Path second = Files.createDirectories(this.tmp.resolve("second"));
        said = offline(second, 1, RestoreControlPlaneCommand.FLAG + "=" + copy);
        assertThat(said).as("step 4: asked first").contains("From its first start, the Hohenheim you put back here acts as"
            + " that server").contains("Nothing was restored.");
        assertThat(second.resolve("settings/field-encryption.keys")).as("step 4: nothing restored").doesNotExist();
        //    With a yes its database, its keys and its settings are there; what its install wrote of the machine stays.
        Path installed = Files.createDirectories(second.resolve("settings")).resolve("local.dry");
        new DrySettingsWriter(installed).set(HohenheimSettings.Database.BACKUP_RETENTION, 7)
            .setPath("network.port", 3999).setPath("hohenheim.storage.volume_root", second.resolve("disk").toString())
            .persist();
        said = offline(second, 0, RestoreControlPlaneCommand.FLAG + "=" + copy,
            RestoreControlPlaneCommand.OLD_SERVER_IS_OFF);
        assertThat(said).as("step 4: said").contains("Put back " + installed + ", the old server's settings");
        Map<String, Object> back = new DryFileSource(installed).snapshot();
        assertThat(((Map<?, ?>) ((Map<?, ?>) back.get("hohenheim")).get("database")).get("backup_retention"))
            .as("step 4: THE ASSERTION, the number of backups to keep is the lost server's").isEqualTo(30);
        assertThat(((Map<?, ?>) back.get("network")).get("port")).as("step 4: its panel's port this machine's")
            .isEqualTo(3999);
        assertThat(((Map<?, ?>) ((Map<?, ?>) back.get("hohenheim")).get("storage")).get("volume_root"))
            .as("step 4: and the disk its install gave it for folders, of which the lost one named none")
            .isEqualTo(second.resolve("disk").toString());

        // 5. It starts, looks through its storages by itself and knows that night's backups, each of its app and
        //    database, at the moment it was made; the later app's has no app. What does not open is named on its
        //    storage and left where it is.
        try (ForkedHohenheim server = ForkedHohenheim.start(second, second.resolve("hohenheim.db"), "Second",
                "master.recovery.test", 9, false)) {
            assertThat(server.ask("stored-backups")).as("step 5: it starts knowing the archive's own")
                .isEqualTo("stored-backups app Shop complete; dump shopdb complete; dump shopdb unchecked");
            server.ask("fire hohenheim:keep_recovery_archive");
            Poll.until("step 5: it looked through its storages", Duration.ofSeconds(30),
                () -> "put-back no".equals(answerOf(server, "put-back")));
            assertThat(server.ask("stored-backups")).as("step 5: THE ASSERTION, every one that opens")
                .isEqualTo("stored-backups app Shop complete; app Shop complete found; app none complete found;"
                    + " dump shopdb complete; dump shopdb complete found; dump shopdb complete found");
            assertThat(server.ask("unopened-files")).as("step 5: THE ASSERTION, and what does not, with why")
                .isEqualTo("unopened-files found_no_key another-installation/instance-4/20270101-030000-9.hib;"
                    + " found_not_whole " + token + "/instance-" + shop + "/20270101-030000-900.hib");

            // 6. The first night there: a new backup of the app with one to keep leaves the found ones standing, and a
            //    found one is restored as a new app.
            assertThat(server.ask("night-after Shop")).as("step 6: THE ASSERTION, retention removes its own alone")
                .isEqualTo("night-after complete; complete found");
            assertThat(server.ask("restore-found Shop Shop-again")).as("step 6: the found backup restores")
                .startsWith("restored ");
        }
        assertThat(List.of(Files.exists(sealed), Files.exists(dumps.resolve(newDump)), Files.exists(dumps.resolve(
                oldDump)), Files.exists(storage.resolve(token + "/instance-" + shop + "/20270101-030000-900.hib"))))
            .as("step 6: nothing found or unopened was removed").containsExactly(true, true, true, true);
        assertThat((Object) Models.get(InstanceBackupModel.class).findById(known).get(InstanceBackupModel.STATUS))
            .as("the lost server's own record is untouched by all this").isEqualTo(BackupStatus.COMPLETE.key());
    }

    /** Runs the server's own program with these arguments in a folder, without a console; answers what it printed. */
    private static @NonNull String offline(@NonNull Path folder, int exit, @NonNull String... arguments)
            throws IOException {
        Map<SettingDefinition<?>, String> settings = new LinkedHashMap<>();
        settings.put(ServerSettings.Database.URL, "jdbc:sqlite:" + folder.resolve("hohenheim.db"));
        Path log = folder.resolve("offline.log");
        ProcessOutcome outcome = HostProcess.run(Subprocess.ofJavaMain(ServerMain.class, arguments), settings, COMMAND,
            log);
        String said = Files.readString(log);
        assertThat(outcome.exitCode()).as(String.join(" ", arguments) + ":\n" + said).isEqualTo(exit);
        return said;
    }

    private static @NonNull Path onlyArchive(@NonNull Path storage) throws IOException {
        try (Stream<Path> files = Files.walk(storage)) {
            return files.filter(ControlPlaneBackups::isArchive).findFirst().orElseThrow();
        }
    }

    private static void place(@NonNull Path storage, @NonNull String key, byte @NonNull [] bytes) throws IOException {
        Path file = storage.resolve(key);
        Files.createDirectories(file.getParent());
        Files.write(file, bytes);
    }

    /**
     * Writes a whole backup of an app named Album, sealed here: its folder photos a tar made by the tar program, and its
     * folder scans, whose files never change, a list that names the folder itself first, as a server's reading does.
     */
    private void albumBackup(@NonNull Path archive, @NonNull FileSets scans) throws IOException {
        Path photos = Files.createDirectories(this.tmp.resolve("album-source/2026"));
        Files.writeString(photos.resolve("one.jpg"), "first photo", StandardCharsets.UTF_8);
        Files.createSymbolicLink(photos.resolveSibling("newest"), Path.of("2026/one.jpg"));
        Path tar = this.tmp.resolve("photos.tar");
        assertThat(Subprocess.of("tar", "-cf", tar.toString(), "-C", photos.getParent().toString(), ".").run()
            .succeeded()).as("the folder's tar").isTrue();
        EncryptionKeyring keyring = FieldEncryption.requireKeyring();
        BackupManifest manifest = new BackupManifest(BackupManifest.FORMAT_VERSION, "2027-01-01T04:00:00Z", "test",
            "Album", FakeNativeDaemons.nativeKind().toString(), BackupManifest.PAYLOAD_VOLUME_TARS,
            Map.of("image", "fake/album"), "fake/album", null, List.of(), List.of(), "", null, "tcp", List.of(),
            List.of(), List.of(new BackupManifest.HostVolumeEntry(new BackupManifest.VolumeDeclaration("photos",
                "/data/photos", null, false, false, false, null), new BackupManifest.PayloadEntry("photos.tar",
                BackupArchive.sha256Of(tar), Files.size(tar)))), null, null);
        FileSets.Made list = scans.send(new Scans(), null, this.tmp.resolve("scans.journal"), new FileSets.Watch() {
            @Override
            public void sent(double part) {
            }

            @Override
            public void listed(FileSets.@NonNull Made made) {
            }
        });
        manifest = manifest.withWriteOnce(List.of(new BackupManifest.WriteOnceEntry(new BackupManifest.VolumeDeclaration(
            "scans", "/data/scans", null, false, false, false, null), list.listKey(), list.listSha(), list.files(),
            list.bytes())));
        BackupArchive.create(manifest, Map.of(BackupArchive.HOST_VOLUME_PREFIX + "photos.tar", tar), archive, keyring);
    }

    private record Scans() implements FileSource {

        private static final byte[] PAGE = "a scanned page".getBytes(StandardCharsets.UTF_8);

        @Override
        public @NonNull List<Found> list() {
            Instant made = Instant.parse("2025-12-01T10:00:00Z");
            return List.of(new Found("./", 0, made, "0:0:755"), new Found("2025/", 0, made, "0:0:755"),
                new Found("2025/page.txt", PAGE.length, made, "0:0:644"));
        }

        @Override
        public @NonNull InputStream open(@NonNull String path) {
            return new ByteArrayInputStream(PAGE);
        }
    }

    private static @NonNull String answerOf(@NonNull ForkedHohenheim server, @NonNull String question) {
        try {
            return server.ask(question);
        } catch (Exception failed) {
            throw new IllegalStateException(question + " was not answered", failed);
        }
    }
}
