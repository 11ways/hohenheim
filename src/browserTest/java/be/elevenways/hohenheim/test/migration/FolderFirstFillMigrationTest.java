package be.elevenways.hohenheim.test.migration;

import be.elevenways.hohenheim.migration.M015_FolderFirstFill;
import be.elevenways.zenit.common.orm.migration.MigrationKey;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.test.support.TestSqliteFiles;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The upgrade from the published M014 gives every volume its filled-once facts: a folder of an app that ever ran counts
 * as filled (its data, or a folder emptied on purpose, is never poured into), one of an app never deployed waits for
 * its first deploy, and no fill is under way anywhere; the rollback drops both columns.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class FolderFirstFillMigrationTest {

    @Test
    void theUpgradeCountsADeployedAppsFoldersAsFilledAndTheRollbackDropsTheFact() throws Exception {
        String version = new M015_FolderFirstFill().getVersion();
        File db = File.createTempFile("hohenheim-folder-first-fill", ".db");
        db.delete();
        db.deleteOnExit();

        // 1. A published install holds M001 to M014: an app that ran (stopped now), one whose deploy failed, and one
        //    never deployed, each with a folder.
        InstallsAt.migrateBelow(db.toPath(), version);
        SqliteDatasource datasource = new SqliteDatasource(TestSqliteFiles.url(db.toPath()));
        try {
            datasource.rawUpdate("INSERT INTO instances (id, name, kind, settings, status) VALUES (1, 'ran',"
                + " 'hohenheim:docker_container', '{}', 'stopped')");
            datasource.rawUpdate("INSERT INTO instances (id, name, kind, settings, status) VALUES (2, 'failed',"
                + " 'hohenheim:docker_container', '{}', 'error')");
            datasource.rawUpdate("INSERT INTO instances (id, name, kind, settings, status) VALUES (3, 'fresh',"
                + " 'hohenheim:docker_container', '{}', 'created')");
            for (int instance = 1; instance <= 3; instance++) {
                datasource.rawUpdate("INSERT INTO instance_volumes (id, instance_id, name, container_path, exclusive)"
                    + " VALUES (" + instance + ", " + instance + ", 'data', '/data', 0)");
            }

            // 2. The upgrade applies M015 and its successors, which are rolled back.
            InstallsAt.Upgrade upgrade = InstallsAt.upgradeTo(datasource, version);
            assertThat(upgrade.applied()).as("step 2: the upgrade applies M015 and its successors")
                .isEqualTo(1 + upgrade.later());

            // 3. The folders of the two apps that ran are filled; the never deployed app's waits for its first deploy;
            //    no fill has begun.
            assertThat(filled(datasource)).as("step 3: filled once, per volume, and no fill begun")
                .containsExactly("1=true begun=false", "2=true begun=false", "3=false begun=false");

            // 4. The rollback drops both columns, and only them.
            new MigrationRunner(datasource).rollback(List.of(MigrationKey.of(new M015_FolderFirstFill())))
                .requireSuccess();
            assertThat(datasource.rawQuery("SELECT name FROM pragma_table_info('instance_volumes')").stream()
                    .map(row -> String.valueOf(row.get("name"))).toList())
                .as("step 4: the columns are gone, the volumes stay").doesNotContain("filled_at", "fill_began_at")
                .contains("in_place");
            assertThat(datasource.rawQuery("SELECT COUNT(*) AS c FROM instance_volumes").get(0).get("c"))
                .as("step 4: every volume row survives").hasToString("3");
        } finally {
            datasource.close();
        }
    }

    /** @return "volume id=whether it is filled begun=whether a fill began", in id order */
    private static List<String> filled(SqliteDatasource datasource) {
        return datasource.rawQuery("SELECT id, filled_at, fill_began_at FROM instance_volumes ORDER BY id").stream()
            .map(row -> row.get("id") + "=" + (row.get("filled_at") != null)
                + " begun=" + (row.get("fill_began_at") != null))
            .toList();
    }
}
