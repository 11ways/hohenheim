package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.HohenheimHost;
import be.elevenways.hohenheim.server.cli.RehearseMigrationsCommand;
import be.elevenways.hohenheim.server.cli.RestoreControlPlaneCommand;
import be.elevenways.hohenheim.server.cms.PutOnline;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseRestores;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.RunWaits;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.database.DumpTargetFixture;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.orm.SharedPostgres;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import be.elevenways.zenit.server.cli.OfflineCommands;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.orm.PostgresDatasource;
import be.elevenways.zenit.server.orm.crypto.FieldEncryption;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.server.storage.LocalDiskStorageAdapter;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.test.support.EmptyDatabases;
import be.elevenways.zenit.test.support.MigratedDatabase;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A Hohenheim install on PostgreSQL walked from end to end: an app and its website go online on an address, a
 * managed database is dumped and restored, the migration rehearsal copies the live database into an empty scratch
 * one, and the control database's recovery archive restores into an empty database with its secrets readable.
 *
 * AIDEV-NOTE: the SQLite halves of each step have their own journeys (PutOnlineJourneyTest, DatabaseDumpTargetTest,
 * OfflineCommandLaneTest, ControlPlaneBackupTest); this class proves the same lanes hold on the other engine, the
 * steps that differ there (the rehearsal's copy, the restore into an empty database) included. The managed
 * database's engine is a script (DumpTargetFixture), so no daemon is contacted.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class PostgresInstallJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app(MigratedDatabase.postgres());

    @RegisterExtension
    static final EmptyDatabases EMPTY = EmptyDatabases.postgres();

    private static final String PREFIX = "pg-journey-";
    private static final String HOOK_URL = "https://hooks.example.com/services/pg-journey-token-Z9";

    private static String previousKeyFile;
    private static String previousClientDirectory;

    /**
     * AIDEV-NOTE: the class database recorded the served app's own keyring marker at boot, so the journey keeps that
     * keyring: a keyring installed over it would be refused by the snapshot as foreign to the database.
     */
    @BeforeAll
    static void prepare() throws Exception {
        previousKeyFile = ServerSettings.VALUES.getValue(ServerSettings.Database.Encryption.KEY_FILE);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, false);
        // This host's pg_dump and pg_restore may be missing or older than the server: the shared image's own run.
        previousClientDirectory = ServerSettings.VALUES.getValue(ServerSettings.Database.POSTGRES_CLIENT_DIRECTORY);
        SharedPostgres.useContainerClientPrograms(Files.createTempDirectory("hh-pg-journey").resolve("pgclient"));
    }

    @AfterAll
    static void revert() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, true);
        ServerSettings.VALUES.setValue(ServerSettings.Database.POSTGRES_CLIENT_DIRECTORY, previousClientDirectory);
    }

    @Test
    void anAppADumpARehearsalAndAControlDatabaseRestoreAllWorkOnPostgres() throws Exception {
        // 1. A template goes online with an address in one run: the app, its website and the address exist.
        FakeNativeDaemons.register();
        int hostId = HostFixtures.admittedIncusHost(PREFIX + "host");
        Row template = Models.get(InstanceTemplateModel.class).createEmptyRow();
        template.set(InstanceTemplateModel.NAME, PREFIX + "shop");
        template.set(InstanceTemplateModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
        template.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/image")));
        template.set(InstanceTemplateModel.APPROVED_AT, Now.instant());
        template.set(InstanceTemplateModel.APPROVED_BY_USER_ID, TenantConduits.operatorUser().get(UserModel.ID));
        Models.get(InstanceTemplateModel.class).save(template);
        Map<String, Object> form = new LinkedHashMap<>();
        form.put("name", PREFIX + "shop-app");
        form.put(PutOnline.HOSTNAME.getName(), "shop." + PREFIX + "test");
        form.put("hostId", hostId);
        form.put(PutOnline.HTTPS.getName(), PutOnline.HTTPS_LATER);
        form.put("variables", Map.of());
        OperationRun run = RunWaits.ended(RunWaits.runOf(OperationPipeline.invoke(
                OperationRequest.of(PutOnline.PUT_ONLINE, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(TenantConduits.operator()).subjects(List.of(template)).form(form))),
            TenantConduits.operator(), "step 1");
        assertThat(run.status()).as("step 1: the run succeeded (%s)", run.outcome())
            .isEqualTo(OperationRunStatus.SUCCEEDED);
        Row app = Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(PREFIX + "shop-app")).first();
        assertThat(app).as("step 1: the app exists").isNotNull();
        Row website = Models.get(SiteModel.class).find().where(SiteModel.INSTANCE_ID.eq(app.get(InstanceModel.ID)))
            .first();
        assertThat(website).as("step 1: a website serves it").isNotNull();
        assertThat(Models.get(SiteDomainModel.class).find()
                .where(SiteDomainModel.HOSTNAME.eq("shop." + PREFIX + "test")).count())
            .as("step 1: on the address given").isEqualTo(1);

        // 2. A managed database is dumped to a storage and restored from that dump in place.
        DumpTargetFixture.Scripted engine = DumpTargetFixture.scriptedDumps(new AtomicInteger());
        Integer previousRetention = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_RETENTION);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_RETENTION, 10);
        try (DumpTargetFixture target = DumpTargetFixture.install(PREFIX + "dumps")) {
            DumpTargetFixture.databaseRow("pgjourneyshop", DatabaseModel.ENGINE_POSTGRES);
            Row dump = DatabaseBackups.backUp(engine, "pgjourneyshop");
            assertThat((String) dump.get(DatabaseDumpModel.STATUS)).as("step 2: the dump is complete")
                .isEqualTo(BackupStatus.COMPLETE.key());
            assertThat(Files.exists(target.artifactOf(dump))).as("step 2: and lies on the storage").isTrue();
            DatabaseRestores.restoreInPlace(engine, dump.get(DatabaseDumpModel.ID));
            assertThat(engine.loaded()).as("step 2: the restore loaded exactly that dump")
                .containsExactly("pgjourneyshop: " + DumpTargetFixture.DUMP_SQL + "1);\n");
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_RETENTION, previousRetention);
        }

        // 3. A secret the control database holds encrypted, read back after the restore below.
        Row channel = Models.get(NotificationChannelModel.class).createEmptyRow();
        channel.set(NotificationChannelModel.NAME, PREFIX + "hook");
        channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_WEBHOOK);
        channel.set(NotificationChannelModel.FORMAT, NotificationChannelModel.FORMAT_SLACK);
        channel.set(NotificationChannelModel.URL, HOOK_URL);
        Models.get(NotificationChannelModel.class).save(channel);

        // 4. The migration rehearsal copies the live database into an EMPTY scratch database and migrates the copy;
        //    the live database itself is refused, and a scratch database that is not empty is too.
        List<String> said = new ArrayList<>();
        String liveUrl = ServerSettings.VALUES.getValue(ServerSettings.Database.URL);
        assertThatThrownBy(() -> rehearse(liveUrl, said)).as("step 4: the live database is refused")
            .isInstanceOf(OfflineCommandException.class).hasMessageContaining("LIVE");
        PostgresDatasource scratch = EMPTY.fresh();
        rehearse(EMPTY.address(scratch).url(), said);
        assertThat(String.join("\n", said)).as("step 4: the copy is migrated, nothing pending, no drift")
            .contains("Rehearsal complete: 0 applied").contains("no schema drift");
        Db.run(scratch, () -> assertThat(Models.get(SiteModel.class).find()
                .where(SiteModel.ID.eq(website.get(SiteModel.ID))).count())
            .as("step 4: the copy holds the live database's website").isEqualTo(1));
        assertThatThrownBy(() -> rehearse(EMPTY.address(scratch).url(), said))
            .as("step 4: a scratch database that is not empty is refused")
            .isInstanceOf(OfflineCommandException.class).hasMessageContaining("already holds");

        // 5. The control database's recovery archive goes to a storage and restores into an EMPTY database with a
        //    new keyring file through the break-glass command line, as a rebuilt install runs it: the lane opens its
        //    datasource on that database before the command runs. Restoring into that database again is refused.
        Path workspace = Files.createTempDirectory("hh-pg-journey-backup");
        StorageAdapter storage = new LocalDiskStorageAdapter(Files.createDirectories(workspace.resolve("elsewhere")));
        ControlPlaneBackups.Archive archive = ControlPlaneBackups.backupNow(APP.database(),
            FieldEncryption.requireKeyring(), storage, workspace.resolve("staging"), 2, PREFIX + "storage");
        assertThat(storage.storedSha256(archive.key())).as("step 5: the storage holds the verified archive")
            .isEqualTo(archive.sha256());
        Path fetched = workspace.resolve("fetched.zrec");
        Files.copy(workspace.resolve("elsewhere").resolve(archive.key()), fetched);
        PostgresDatasource rebuilt = EMPTY.fresh();
        SharedPostgres.Address address = EMPTY.address(rebuilt);
        Path newKeyring = workspace.resolve("rebuilt/keys.dry");
        String previousUrl = ServerSettings.VALUES.getValue(ServerSettings.Database.URL);
        String previousUser = ServerSettings.VALUES.getValue(ServerSettings.Database.USERNAME);
        String previousPassword = ServerSettings.VALUES.getValue(ServerSettings.Database.PASSWORD);
        try {
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, address.url());
            ServerSettings.VALUES.setValue(ServerSettings.Database.USERNAME, address.username());
            ServerSettings.VALUES.setValue(ServerSettings.Database.PASSWORD, address.password());
            ServerSettings.VALUES.setValue(ServerSettings.Database.Encryption.KEY_FILE, newKeyring.toString());
            List<String> restored = new ArrayList<>();
            assertThat(restoreCommand(fetched, restored)).as("step 5: the restore command claims the run").isTrue();
            assertThat(String.join("\n", restored)).as("step 5: it restored the archive's keys")
                .contains("encryption keys " + String.join(",", archive.manifest().keyIds()));
            assertThat(restored).as("step 5: and left the keyring readable by its owner only")
                .noneMatch(line -> line.startsWith("WARNING: "));
            assertThat(Files.exists(newKeyring)).as("step 5: the keyring is written where the settings say").isTrue();
            assertThatThrownBy(() -> restoreCommand(fetched, restored))
                .as("step 5: a database already restored into is refused").hasMessageContaining("already holds");
        } finally {
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, previousUrl);
            ServerSettings.VALUES.setValue(ServerSettings.Database.USERNAME, previousUser);
            ServerSettings.VALUES.setValue(ServerSettings.Database.PASSWORD, previousPassword);
            ServerSettings.VALUES.setValue(ServerSettings.Database.Encryption.KEY_FILE, previousKeyFile);
        }

        // 6. THE ASSERTION: the rebuilt database holds the install, and its secret decrypts to its exact plaintext.
        Db.run(rebuilt, () -> {
            assertThat(Models.get(SiteModel.class).find().where(SiteModel.ID.eq(website.get(SiteModel.ID))).count())
                .as("step 6: the rebuilt database holds the website").isEqualTo(1);
            Row read = Models.get(NotificationChannelModel.class).find()
                .where(NotificationChannelModel.NAME.eq(PREFIX + "hook")).first();
            assertThat(read).as("step 6: and the channel").isNotNull();
            assertThat((String) read.get(NotificationChannelModel.URL))
                .as("step 6: whose encrypted webhook URL decrypts to its exact plaintext").isEqualTo(HOOK_URL);
        });
    }

    /** Runs the rehearsal lane against the pointer, printing into {@code said}. */
    private static void rehearse(String pointer, List<String> said) {
        new RehearseMigrationsCommand().run(OfflineCommandContext.parse(
            new String[] {RehearseMigrationsCommand.FLAG, pointer}, said::add));
    }

    /** Runs {@code --restore-control-plane} through the host's offline lane, as the entry point dispatches it. */
    private static boolean restoreCommand(Path archive, List<String> said) {
        return OfflineCommands.runIfRequested(new String[] {RestoreControlPlaneCommand.FLAG, archive.toString()},
            said::add, new HohenheimHost());
    }
}
