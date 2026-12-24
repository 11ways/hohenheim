package be.elevenways.hohenheim.test.database;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.task.BackupDatabases;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test for the {@link BackupDatabases} scheduled task: over a live Docker daemon it dumps a running
 * database to the backup target and prunes its stored dumps to the retention setting, skipping a temporary one; over
 * a daemon of its own making a database server falls away while the pass runs. Isolated SQLite.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class BackupDatabasesTaskTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final Path SOCKET = Path.of(DockerClient.DEFAULT_SOCKET);
    private static final String PG_IMAGE = "postgres:17-alpine";

    /** Every look a pass takes at a database it owes a second try, in order, and what happens at it. */
    private static final class Looks extends DatabaseService {

        private final List<String> at = new ArrayList<>();
        private Runnable during = () -> { };

        @Override
        public Look look(String name, LookRound round) {
            this.at.add(name);
            this.during.run();
            return super.look(name, round);
        }
    }

    /**
     * A database server the kernel kills during its first dump costs none of its databases their backup: each has a
     * second try once the server serves again, the last to fail first, and nobody is alerted of a backup that was
     * made. What a second try cannot change has none, a server that stays away is told once, and one somebody stopped
     * is no failed backup.
     *
     * AIDEV-NOTE: found on Robbedoes 2026-12-24: three databases had no backup that night although their server was
     * back 48 seconds after the pass had ended.
     */
    @Test
    void aDatabaseServerThatFallsAwayDuringThePassCostsNoDatabaseItsBackup() throws Exception {
        APP.renewDatabase();
        AccessContext operator = TenantConduits.operator();
        Duration clock = Now.offset();
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        DockerClient.overrideLocalTransportForTest(() -> daemon);
        try (DumpTargetFixture target = DumpTargetFixture.install("night-target")) {
            int host = HostFixtures.admittedDockerHost("night-host", 16_384);
            Row server = server("night-one", host);
            String killed = EngineHandles.plantEngine(server.get(DatabaseEngineModel.ID), "night-one",
                DatabaseModel.ENGINE_POSTGRES, InstanceModel.STATUS_RUNNING, host);
            Row other = server("night-two", host);
            String standing = EngineHandles.plantEngine(other.get(DatabaseEngineModel.ID), "night-two",
                DatabaseModel.ENGINE_POSTGRES, InstanceModel.STATUS_RUNNING, host);
            int crm = shared("nd-crm", server);
            int shop = shared("nd-shop", server);
            int wiki = shared("nd-wiki", server);
            int blog = shared("nd-blog", other);
            int rest = DumpTargetFixture.databaseRow("nd-rest", DatabaseModel.ENGINE_POSTGRES).get(DatabaseModel.ID);
            String stopped = EngineHandles.plant(rest, "nd-rest", DatabaseModel.ENGINE_POSTGRES,
                InstanceModel.STATUS_STOPPED, host);
            List.of(killed, standing, stopped).forEach(daemon::seedRunning);
            daemon.stopOutside(stopped);
            Looks service = new Looks();
            EngineHost engine = EngineHost.ofEngine(server);
            List<String> ready = engine.engine().readyCommand(engine.rootUser(), engine.rootPassword(),
                engine.initDatabase());

            // 1. The server is killed during its first dump, and the next two find it down. While the pass waits it is
            //    started again, and takes a round of looks before it answers: each then has its dump, the one whose
            //    dump took it down last. Red before: one database backed up, three failed.
            daemon.refuseNextExec(137, "");
            daemon.duringNextExec(() -> daemon.stopOutside(killed));
            service.during = () -> {
                if (service.at.size() == 4) {
                    daemon.runs(killed);
                    daemon.answerCommand(killed, ready, 1, "", "starting up");
                } else if (service.at.size() == 7) {
                    daemon.clearCommandAnswers();
                }
            };
            BackupDatabases.Outcome night = BackupDatabases.backupAll(service);
            assertThat(List.of(night.backedUp(), night.failures()))
                .as("step 1: THE ASSERTION, every database has its backup").containsExactly(4, List.of());
            assertThat(service.at).as("step 1: two rounds found it down or starting, the last to fail went first")
                .containsExactly("nd-wiki", "nd-shop", "nd-crm", "nd-wiki", "nd-shop", "nd-crm", "nd-wiki", "nd-shop",
                    "nd-crm");
            assertThat(night.secondTries().stream().map(operator::text).toList())
                .as("step 1: the report says which were made at the second try, and why the first failed")
                .satisfiesExactly(
                    made -> assertThat(made).startsWith("nd-wiki: backed up at the second try. The first failed: ")
                        .contains("is not running"),
                    made -> assertThat(made).startsWith("nd-shop: backed up at the second try. The first failed: ")
                        .contains("is not running"),
                    made -> assertThat(made).startsWith("nd-crm: backed up at the second try. The first failed: ")
                        .contains("stopped before it finished"));
            BackupDatabases task = new BackupDatabases();
            night.reportTo(new DefaultTaskContext(task));
            assertThat(task.getReports()).as("step 1: on the run's own report, which names no failure")
                .isEqualTo(List.copyOf(night.secondTries()));
            String failed = BackupStatus.FAILED.key();
            String complete = BackupStatus.COMPLETE.key();
            assertThat(List.of(ledger(crm), ledger(shop), ledger(wiki), ledger(blog), ledger(rest)))
                .as("step 1: the ledger keeps the failed try and the backup")
                .containsExactly(List.of(failed, complete), List.of(failed, complete), List.of(failed, complete),
                    List.of(complete), List.of());
            assertThat(Models.get(NotificationInboxModel.class).find().all()).as("step 1: nobody is alerted").isEmpty();

            // 2. The other server is down when the pass comes, though nobody stopped it, and stays away for the two
            //    minutes: a failed backup, never left out in silence. A storage that is gone gets no second try. Each
            //    is told once; the one somebody stopped is no failure. Red before: the down server was skipped.
            service.at.clear();
            service.during = () -> Now.setOffset(Now.offset().plusMinutes(2));
            daemon.stopOutside(standing);
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(wiki))
                .assign(DatabaseModel.BACKUP_TARGET_ID, Integer.MAX_VALUE).updateAll();
            BackupDatabases.Outcome next = BackupDatabases.backupAll(service);
            assertThat(next.backedUp()).as("step 2: the rest is backed up").isEqualTo(2);
            assertThat(next.failures()).as("step 2: THE ASSERTION, both are named").satisfiesExactly(
                line -> assertThat(line).startsWith("nd-wiki: "),
                line -> assertThat(line).isEqualTo("Database nd-blog is not running"));
            assertThat(service.at).as("step 2: only the server that may come back is waited for")
                .containsExactly("nd-blog");
            assertThat(Models.get(NotificationInboxModel.class).find().all()).as("step 2: told once each")
                .hasSize(2).allSatisfy(item -> assertThat((Integer) item.get(NotificationInboxModel.REPEATS)).isOne());

            // 3. A run asked to stop while it waits stops waiting, and says what it had.
            service.at.clear();
            BackupDatabases waiting = new BackupDatabases();
            service.during = waiting::requestStop;
            assertThat(BackupDatabases.backupAll(service, new DefaultTaskContext(waiting)).failures())
                .as("step 3: the one it waited for is named").contains("Database nd-blog is not running");
            assertThat(service.at).as("step 3: it looked no second time").containsExactly("nd-blog");
        } finally {
            Now.setOffset(clock);
            DockerClient.overrideLocalTransportForTest(null);
            daemon.close();
        }
    }

    /** A shared PostgreSQL server's record on the host. */
    private static Row server(String name, int host) {
        Row row = Models.get(DatabaseEngineModel.class).createEmptyRow();
        row.set(DatabaseEngineModel.NAME, name);
        row.set(DatabaseEngineModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
        row.set(DatabaseEngineModel.HOST_ID, host);
        row.set(DatabaseEngineModel.ROOT_USER, "root");
        row.set(DatabaseEngineModel.ROOT_PASSWORD, "night-root-password");
        row.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        Models.get(DatabaseEngineModel.class).save(row);
        return row;
    }

    /** @return the id of a database on the shared server */
    private static int shared(String name, Row server) {
        Row row = Models.get(DatabaseModel.class).createEmptyRow();
        row.set(DatabaseModel.NAME, name);
        row.set(DatabaseModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
        row.set(DatabaseModel.DB_NAME, name.replace('-', '_'));
        row.set(DatabaseModel.DB_USER, name.replace('-', '_'));
        row.set(DatabaseModel.DB_PASSWORD, "night-password");
        row.set(DatabaseModel.HOST_ID, server.get(DatabaseEngineModel.HOST_ID));
        row.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_SHARED);
        row.set(DatabaseModel.ENGINE_ID, server.get(DatabaseEngineModel.ID));
        row.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        Models.get(DatabaseModel.class).save(row);
        return row.get(DatabaseModel.ID);
    }

    /** @return the status of every dump of the database, the oldest first */
    private static List<String> ledger(int databaseId) {
        return Models.get(DatabaseDumpModel.class).find().where(DatabaseDumpModel.DATABASE_ID.eq(databaseId))
            .orderBy(DatabaseDumpModel.ID, SortOrder.ASC).all().stream()
            .map(dump -> (String) dump.get(DatabaseDumpModel.STATUS)).toList();
    }

    @Test
    void backsUpRunningDatabaseAndPrunesToRetention() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET),
            "Docker socket not present");
        PrivateNetns netns = PrivateNetns.installEnforcing();
        try {
            LiveLane.require(LiveLane.Need.NETNS, netns != null,
                "no private netns: record-backed provisioning refuses without an enforceable policy");
            backsUpAndPrunes();
        } finally {
            PrivateNetns.uninstall(netns);
        }
    }

    private static void backsUpAndPrunes() throws Exception {
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, PG_IMAGE);

        APP.renewDatabase();
        // A persistent database keeps its data in a Hohenheim folder, which a volume root without quotas refuses; asked
        // after the renewal, so the detection is stored in the database the test runs on.
        LiveLane.requireLocalVolumeRoot();
        DatabaseService service = new DatabaseService();
        Integer previousRetention = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.BACKUP_RETENTION);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_RETENTION, 1);

        String name = "bk" + System.nanoTime();
        String ephemeralName = "bke" + System.nanoTime();
        try (DumpTargetFixture target = DumpTargetFixture.install("nightly-dump-target")) {
            // The backed-up database is durable; the ephemeral one pins the skip.
            service.create(name, ManagedDatabase.Engine.POSTGRES, PG_IMAGE,
                "appuser", "secret123-durable", "appdb", false);
            service.create(ephemeralName, ManagedDatabase.Engine.POSTGRES, PG_IMAGE,
                "appuser", "secret123", "appdb", true);   // ephemeral: tmpfs
            DockerClient.ExecResult seed = docker.exec(EngineHandles.of(name),
                List.of("psql", "-U", "appuser", "-d", "appdb", "-c", "CREATE TABLE notes (id int);"),
                List.of("PGPASSWORD=secret123-durable"));
            assertThat(seed.exitCode()).withFailMessage("seed failed: %s", seed.stderr()).isZero();
            Integer databaseId = Models.get(DatabaseModel.class).findByName(name).get(DatabaseModel.ID);

            // Two nightly runs at retention 1: the newest dump stays, the first leaves the target with its row.
            BackupDatabases.backupAll(service);
            Row first = Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.DATABASE_ID.eq(databaseId)).first();
            Path firstArtifact = target.artifactOf(first);
            assertThat(Files.exists(firstArtifact)).as("the first dump is on the target").isTrue();
            BackupDatabases.backupAll(service);

            List<DatabaseBackups.Stored> dumps = DatabaseBackups.stored(databaseId);
            assertThat(dumps).as("pruned to retention").hasSize(1);
            assertThat(dumps.get(0).id()).as("the fresh dump survived").isGreaterThan(first.get(DatabaseDumpModel.ID));
            assertThat(Files.exists(firstArtifact)).as("the pruned dump left the target").isFalse();
            assertThat(DumpTargetFixture.restoredText(Models.get(DatabaseDumpModel.class).findById(dumps.get(0).id())))
                .as("a real dump").contains("CREATE TABLE");

            // Ephemeral (tmpfs, wiped-on-restart) databases are declared throwaway and are skipped entirely.
            Integer ephemeralId = Models.get(DatabaseModel.class).findByName(ephemeralName).get(DatabaseModel.ID);
            assertThat(Models.get(DatabaseDumpModel.class).find()
                .where(DatabaseDumpModel.DATABASE_ID.eq(ephemeralId)).count())
                .as("ephemeral databases are not dumped").isZero();
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.BACKUP_RETENTION, previousRetention);
            for (String each : List.of(name, ephemeralName)) {
                try {
                    service.destroy(each, true);
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }
    }
}
