package be.elevenways.hohenheim.test.migration;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.migration.M014_ContainerVolumesOnHostFolders;
import be.elevenways.zenit.common.orm.migration.MigrationKey;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.test.support.TestSqliteFiles;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The upgrade from the published M013 creates the personal dev handles table, gives every plain container template its
 * named volumes as volume rows, which its apps get a Hohenheim folder of each from, and takes them out of its settings;
 * another kind's template and an app keep theirs; the rollback writes the rows back into the settings and drops the
 * dev handles table, each block undoing only its own.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ContainerVolumesMigrationTest {

    @Test
    void theUpgradeTurnsAContainerTemplatesNamedVolumesIntoRowsAndTheRollbackBack() throws Exception {
        String version = new M014_ContainerVolumesOnHostFolders().getVersion();
        File db = File.createTempFile("hohenheim-container-volumes", ".db");
        db.delete();
        db.deleteOnExit();

        // 1. A published install holds M001 to M013: a game template with two named volumes, one with a row already
        //    of the same name, a stack-like template of another kind, and an app that kept its named volume.
        InstallsAt.migrateBelow(db.toPath(), version);
        SqliteDatasource datasource = new SqliteDatasource(TestSqliteFiles.url(db.toPath()));
        try {
            datasource.rawUpdate("INSERT INTO instance_templates (id, name, kind, settings) VALUES (1, 'Minecraft',"
                + " 'hohenheim:docker_container', '{\"image\":\"itzg/minecraft-server\",\"volumes\":{\"data\":"
                + "\"/data\","
                + "\"logs\":\"/logs\"}}')");
            datasource.rawUpdate("INSERT INTO instance_templates (id, name, kind, settings) VALUES (2, 'Held',"
                + " 'hohenheim:docker_container', '{\"image\":\"alpine\",\"volumes\":{\"data\":\"/srv\"}}')");
            datasource.rawUpdate("INSERT INTO instance_template_volumes (id, template_id, name, container_path,"
                + " exclusive) VALUES (1, 2, 'data', '/kept', 0)");
            datasource.rawUpdate("INSERT INTO instance_templates (id, name, kind, settings) VALUES (3, 'Workspace',"
                + " 'hohenheim:workspace', '{\"volumes\":{\"data\":\"/data\"}}')");
            datasource.rawUpdate("INSERT INTO instances (id, name, kind, settings) VALUES (1, 'survival',"
                + " 'hohenheim:docker_container', '{\"image\":\"itzg/minecraft-server\",\"volumes\":{\"data\":"
                + "\"/data\"}}')");

            // 2. The upgrade applies M014 and its successors, which are rolled back.
            InstallsAt.Upgrade upgrade = InstallsAt.upgradeTo(datasource, version);
            assertThat(upgrade.applied()).as("step 2: the upgrade applies M014 and its successors")
                .isEqualTo(1 + upgrade.later());

            // 3. The game template's two volumes are rows, no size limit, not exclusive, its settings without them; a
            //    row of the same name is kept; another kind's template and an app are untouched; dev_handles stands
            //    with its two unique indexes.
            assertThat(rows(datasource, 1)).as("step 3: one row per named volume")
                .containsExactly("data=/data quota=null exclusive=false", "logs=/logs quota=null exclusive=false");
            assertThat(settings(datasource, "instance_templates", 1)).as("step 3: the settings lose the key")
                .doesNotContainKey("volumes").containsEntry("image", "itzg/minecraft-server");
            assertThat(rows(datasource, 2)).as("step 3: a row of the same name is kept as it was")
                .containsExactly("data=/kept quota=null exclusive=false");
            assertThat(settings(datasource, "instance_templates", 3)).as("step 3: another kind's template is untouched")
                .containsKey("volumes");
            assertThat(settings(datasource, "instances", 1))
                .as("step 3: an app keeps its named volumes until its move carries their files").containsKey("volumes");
            assertThat(objects(datasource, "dev_handles")).as("step 3: the dev handles table and its unique indexes")
                .containsExactlyInAnyOrder("table dev_handles", "index dev_handles_account_id_unique",
                    "index dev_handles_handle_unique");

            // 4. The rollback writes each container template's rows back into its settings and drops them, and drops
            //    the dev handles table.
            new MigrationRunner(datasource).rollback(List.of(MigrationKey.of(new M014_ContainerVolumesOnHostFolders())))
                .requireSuccess();
            assertThat(RawValues.map(settings(datasource, "instance_templates", 1).get("volumes")))
                .as("step 4: the named volumes are back").containsExactly(Map.entry("data", "/data"),
                    Map.entry("logs", "/logs"));
            assertThat(rows(datasource, 1)).as("step 4: and the rows are gone").isEmpty();
            assertThat(objects(datasource, "dev_handles")).as("step 4: and the dev handles table is dropped")
                .isEmpty();
        } finally {
            datasource.close();
        }
    }

    /** @return "type name" of each table and named index sqlite holds for the table, its auto indexes left out */
    private static List<String> objects(SqliteDatasource datasource, String table) {
        return datasource.rawQuery("SELECT type, name FROM sqlite_master WHERE tbl_name = '" + table
                + "' AND name NOT LIKE 'sqlite_autoindex%'").stream()
            .map(row -> row.get("type") + " " + row.get("name"))
            .toList();
    }

    /** @return each volume row of the template as "name=path quota=.. exclusive=..", in id order */
    private static List<String> rows(SqliteDatasource datasource, int templateId) {
        return datasource.rawQuery("SELECT name, container_path, quota_bytes, exclusive FROM instance_template_volumes"
                + " WHERE template_id = " + templateId + " ORDER BY id").stream()
            .map(row -> row.get("name") + "=" + row.get("container_path") + " quota=" + row.get("quota_bytes")
                + " exclusive=" + String.valueOf(row.get("exclusive")).matches("1|true"))
            .toList();
    }

    private static Map<String, Object> settings(SqliteDatasource datasource, String table, int id) {
        return new LinkedHashMap<>(RawValues.map(RawValues.storedMapCopy(String.valueOf(datasource.rawQuery(
            "SELECT settings FROM " + table + " WHERE id = " + id).get(0).get("settings")))));
    }
}
