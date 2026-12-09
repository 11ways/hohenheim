package be.elevenways.hohenheim.test.migration;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.orm.SharedPostgres;
import be.elevenways.zenit.server.orm.PostgresDatasource;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.EmptyDatabases;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Boot accepts SQLite and PostgreSQL and refuses every other engine, whichever key names it, and the url is resolved
 * ONCE, by the framework's precedence (zenit's database.url, else hohenheim's deprecated path/url fallback), for the
 * server and for the restore lane alike. A SQLite file boot would lose or cannot write is refused before it is opened.
 *
 * AIDEV-NOTE: until 2026-11-28 boot refused everything but SQLite, because the route-claim registry's overlap refusal
 * rode SQLite's single-writer serialization; the claim space now holds a zenit lease on both engines
 * (RouteClaimRaceTest proves the race on each). The other engines stay refused: no suite proves them.
 */
class DatabaseEngineGuardTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    @RegisterExtension
    static final EmptyDatabases POSTGRES = EmptyDatabases.postgres();

    @Test
    void bootAcceptsSqliteAndPostgresRefusesOtherEnginesAndResolvesOneUrlForEveryLane() throws Exception {
        String previousUrl = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.URL);
        String previousZenitUrl = ServerSettings.VALUES.getValue(ServerSettings.Database.URL);
        String previousUsername = ServerSettings.VALUES.getValue(ServerSettings.Database.USERNAME);
        String previousPassword = ServerSettings.VALUES.getValue(ServerSettings.Database.PASSWORD);
        String previousPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.PATH);
        var datasourceBefore = HohenheimDatabase.datasource();
        SqlDatasource bootedOnPostgres = null;

        try {
            // The served class database's address (zenit's database.url) is put back below; step 1 names none.
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, null);
            // 1. A MySQL URL in the deprecated hohenheim key is refused, naming the engines that are proven. The url
            //    carries a password twice (user info and a parameter): the refusal names it in its log form alone.
            String secret = "guard-s3cret-pw";
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.URL,
                "jdbc:mysql://hohenheim:" + secret + "@localhost/hohenheim?password=" + secret);
            assertThatThrownBy(HohenheimDatabase::init)
                .as("step 1: a mysql fallback url must be refused at boot")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MYSQL")
                .hasMessageContaining("SQLite or PostgreSQL")
                .hasMessageContaining("(jdbc:mysql://localhost/hohenheim?...)")
                .hasMessageNotContaining(secret);

            // 1b. A url of a driver no engine knows, carrying a password, is refused by the framework before any
            //     engine is judged; that refusal names the driver prefix alone, as nothing knows where its password sits.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.URL,
                "jdbc:oracle:thin:hohenheim/" + secret + "@localhost:1521/hohenheim");
            assertThatThrownBy(HohenheimDatabase::init)
                .as("step 1b: an unknown driver's url is refused without its password")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No database engine recognizes the JDBC URL scheme: jdbc:oracle:...")
                .hasMessageNotContaining(secret);

            // 2. zenit's own database.url is guarded just the same -- it WINS over the hohenheim fallback, so a guard
            //    reading only the hohenheim key would be bypassed by the key that actually decides.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.URL, "");
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, "jdbc:firebirdsql://localhost/hohenheim");
            assertThatThrownBy(HohenheimDatabase::init)
                .as("step 2: a firebird database.url must be refused at boot")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("FIREBIRD");

            // 3. The guard fired before any datasource was constructed or registered.
            assertThat(HohenheimDatabase.datasource())
                .as("step 3: a refused boot must not have swapped the datasource")
                .isSameAs(datasourceBefore);

            // 3b. A SQLite file in a folder this process cannot write is refused in words before anything is opened:
            //     the installer once left a pre-mounted /opt/hohenheim root-owned (R15).
            Path readOnly = Files.createTempDirectory("hohenheim-read-only");
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r-xr-xr-x"));
            try {
                ServerSettings.VALUES.setValue(ServerSettings.Database.URL,
                    "jdbc:sqlite:" + readOnly.resolve("hohenheim.db"));
                assertThatThrownBy(HohenheimDatabase::init)
                    .as("step 3b: a control database in an unwritable folder is refused at boot")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("cannot write its control database " + readOnly.resolve("hohenheim.db"))
                    .hasMessageContaining("its folder " + readOnly + " is owned by")
                    .hasMessageContaining("Nothing was opened");
            } finally {
                Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("rwx------"));
            }
            assertThat(HohenheimDatabase.datasource())
                .as("step 3b: and the datasource was not swapped").isSameAs(datasourceBefore);

            // 3c. The JVM's performance-data folder /tmp/hsperfdata_<user>, where a JVM started in an unreadable folder
            //     lands (R15: the fallback database in a temporary folder, gone at the next restart), is refused as the
            //     database's folder, in a file: URI too, and as the settings root. Nothing is made there: the refusal
            //     comes before anything is opened.
            Path perfData = Path.of("/tmp", "hsperfdata_hohenheim-guard-test");
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL,
                "jdbc:sqlite:" + perfData.resolve("hohenheim.db"));
            assertThatThrownBy(HohenheimDatabase::init)
                .as("step 3c: a control database in the JVM's performance-data folder is refused at boot")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("would be read from " + perfData + ", the JVM's own performance-data folder")
                .hasMessageContaining("lost at the next restart. Nothing was opened.");
            assertThatThrownBy(() -> HohenheimDatabase.requireDurableFile(
                    "jdbc:sqlite:file:" + perfData.resolve("hohenheim.db") + "?mode=rwc", Path.of("/srv/hohenheim")))
                .as("step 3c: a file: URI there is the same file")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("would be read from " + perfData);
            assertThatThrownBy(() -> HohenheimDatabase.requireDurableFile("jdbc:sqlite:hohenheim.db", perfData))
                .as("step 3c: and so is a settings root there, whatever file the fallback names")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("would be read from " + perfData);
            assertThat(perfData).as("step 3c: and nothing was made there").doesNotExist();
            assertThat(HohenheimDatabase.datasource())
                .as("step 3c: and the datasource was not swapped").isSameAs(datasourceBefore);

            // 4. A PostgreSQL database.url boots: an empty database takes the whole chain, and Hohenheim's models
            //    read through it. The lanes that replace or copy the SQLite FILE say they are not available there.
            SharedPostgres.Address address = POSTGRES.address(POSTGRES.fresh());
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, address.url());
            ServerSettings.VALUES.setValue(ServerSettings.Database.USERNAME, address.username());
            ServerSettings.VALUES.setValue(ServerSettings.Database.PASSWORD, address.password());
            HohenheimDatabase.init();
            bootedOnPostgres = HohenheimDatabase.datasource();
            assertThat(bootedOnPostgres).as("step 4: the booted datasource is PostgreSQL")
                .isInstanceOf(PostgresDatasource.class);
            assertThat(Models.get(SiteModel.class).find().count())
                .as("step 4: the migrated schema answers a Hohenheim read").isZero();
            assertThatThrownBy(ControlPlaneBackups::databaseFile)
                .as("step 4: the file lanes say there is no file on PostgreSQL")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no database FILE on this engine");
            ServerSettings.VALUES.setValue(ServerSettings.Database.USERNAME, previousUsername);
            ServerSettings.VALUES.setValue(ServerSettings.Database.PASSWORD, previousPassword);
            //    A PostgreSQL url carrying a password: the file lanes name it in its log form alone.
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL,
                "jdbc:postgresql://hohenheim:" + secret + "@db.example.test/hohenheim?password=" + secret);
            assertThatThrownBy(ControlPlaneBackups::databaseFile)
                .as("step 4: the file lane's refusal holds no password")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("database.url is 'jdbc:postgresql://db.example.test/hohenheim?...'")
                .hasMessageNotContaining(secret);

            // 5. Precedence, and ONE resolution: a SQLite database.url wins over the hohenheim path, and the restore
            //    lane names exactly that file.
            Path chosen = Files.createTempFile("hohenheim-precedence", ".db");
            Files.deleteIfExists(chosen);
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, "jdbc:sqlite:" + chosen);
            assertThat(HohenheimDatabase.resolution().url())
                .as("step 5: zenit's database.url wins over hohenheim's database.path")
                .isEqualTo("jdbc:sqlite:" + chosen);
            assertThat(ControlPlaneBackups.databaseFile())
                .as("step 5: the file a control-plane restore replaces is the one the server opens")
                .isEqualTo(chosen);

            // 6. Unset, the deprecated hohenheim path is still honoured as the fallback, so an upgraded production
            //    install opens the same file it always did. The path is a plain file, as the installer wrote it until
            //    2026-09-24 (a fresh install now writes zenit's database.url; an existing host is never re-pointed),
            //    while a test database's path also carries its URL parameters.
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, null);
            Path fallback = Files.createTempFile("hohenheim-fallback", ".db");
            Files.deleteIfExists(fallback);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.PATH, fallback.toString());
            assertThat(HohenheimDatabase.resolution().url())
                .as("step 6: without database.url the hohenheim path is the url")
                .isEqualTo("jdbc:sqlite:" + fallback);
            assertThat(ControlPlaneBackups.databaseFile())
                .as("step 6: and the restore lane agrees")
                .isEqualTo(fallback);
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.URL, previousUrl);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.PATH, previousPath);
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, previousZenitUrl);
            ServerSettings.VALUES.setValue(ServerSettings.Database.USERNAME, previousUsername);
            ServerSettings.VALUES.setValue(ServerSettings.Database.PASSWORD, previousPassword);
            // The class's SQLite database comes back whatever failed above, and the PostgreSQL boot's pool closes.
            APP.renewDatabase();
            if (bootedOnPostgres != null) {
                bootedOnPostgres.close();
            }
        }

        // 7. The class's SQLite database boots again after the refusals and the PostgreSQL boot.
        assertThat(HohenheimDatabase.datasource())
            .as("step 7: a sqlite database boots normally after the refusals")
            .isInstanceOf(SqliteDatasource.class)
            .isNotSameAs(datasourceBefore);
    }
}
