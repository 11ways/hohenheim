package be.elevenways.hohenheim.test.migration;

import be.elevenways.hohenheim.migration.HohenheimMigration;
import be.elevenways.hohenheim.migration.M032_BansOverEverything;
import be.elevenways.hohenheim.migration.M033_SystemUpdates;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.test.support.SchemaSnapshot;
import be.elevenways.zenit.test.support.TestSqliteFiles;
import org.junit.jupiter.api.Test;

import java.io.File;

import static org.assertj.core.api.Assertions.assertThat;

/** An install whose M032 made the system updates' tables too, once they are M033's. */
class SystemUpdatesMigrationTest {

    /** What the build of origin 8b497ef54 recorded for its M032. */
    private static final String M032_WITH_THE_TABLES = "a827a10af2c41cb8231940b0c19be4e0ca409f6c4c99bf462ac5105077e39d10";

    @Test
    void anInstallThatHoldsTheTablesAlreadyUpgradesAndKeepsAPersonsSwitch() throws Exception {
        String version = new M033_SystemUpdates().getVersion();
        File db = File.createTempFile("hohenheim-system-updates", ".db");
        db.delete();
        db.deleteOnExit();

        // 1. The install as that build left it: every table and column, one version, and a server switched off.
        InstallsAt.migrateThrough(db.toPath(), version);
        SqliteDatasource datasource = new SqliteDatasource(TestSqliteFiles.url(db.toPath()));
        try {
            SchemaSnapshot whole = SchemaSnapshot.of(datasource);
            datasource.rawUpdate("ALTER TABLE server_systems DROP COLUMN first_read_at");
            String ours = "zenit_migrations WHERE stream = '" + HohenheimMigration.STREAM + "' AND version = '";
            assertThat(datasource.rawUpdate("DELETE FROM " + ours + version + "'")).as("step 1").isEqualTo(1);
            assertThat(datasource.rawUpdate(("UPDATE " + ours).replace(" WHERE", " SET checksum = '"
                + M032_WITH_THE_TABLES + "' WHERE") + new M032_BansOverEverything().getVersion() + "'"))
                .as("step 1").isEqualTo(1);
            datasource.rawUpdate("INSERT INTO servers (id, name, security_updates) VALUES (987, 'kept off', 0)");

            // 2. The strict upgrade takes its record of M032 and applies M033 over what is there.
            InstallsAt.Upgrade upgrade = InstallsAt.upgradeTo(datasource, version);
            assertThat(upgrade.applied()).as("step 2").isEqualTo(1 + upgrade.later());
            SchemaSnapshot.assertSame(whole, SchemaSnapshot.of(datasource), "step 2: a fresh install's schema");
            assertThat(datasource.rawQuery("SELECT security_updates AS s FROM servers WHERE id = 987").get(0).get("s"))
                .as("step 2: the switch stays off").hasToString("0");
        } finally {
            datasource.close();
        }
    }
}
