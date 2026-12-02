package be.elevenways.hohenheim.test.migration;

import be.elevenways.hohenheim.migration.M018_StorageAreas;
import be.elevenways.zenit.common.orm.migration.MigrationKey;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.test.support.TestSqliteFiles;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M018 on an install that kept its storage on the server row: every server's volume root becomes its first storage
 * area under its planted default name, of the kind the probe found (none probed yet for a server never probed), every
 * folder names the area of its owner's server, the server row's volume columns go, and the rollback gives them back
 * from the first areas.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class StorageAreasMigrationTest {

    @Test
    void theUpgradeMakesEachVolumeRootAFirstAreaAndTheRollbackGivesTheServerRowItBack() throws Exception {
        String version = new M018_StorageAreas().getVersion();
        File db = File.createTempFile("hohenheim-storage-areas", ".db");
        db.delete();
        db.deleteOnExit();

        // 1. A published install holds M001 to M017: the controller's own server probed as btrfs, a linked one probed
        //    as XFS with project quota, and one never probed; an app with a folder on each.
        InstallsAt.migrateBelow(db.toPath(), version);
        SqliteDatasource datasource = new SqliteDatasource(TestSqliteFiles.url(db.toPath()));
        try {
            datasource.rawUpdate("INSERT INTO servers (id, name, volume_backend, volume_root, volume_backend_detail)"
                + " VALUES (1, 'local', 'btrfs', '/srv/volumes', 'path=/srv fstype=btrfs')");
            datasource.rawUpdate("INSERT INTO servers (id, name, volume_backend, volume_root, volume_backend_detail)"
                + " VALUES (2, 'far', 'xfs_prjquota', '/data/volumes', 'path=/data fstype=xfs')");
            datasource.rawUpdate("INSERT INTO servers (id, name) VALUES (3, 'never')");
            datasource.rawUpdate("INSERT INTO instances (id, name, kind, settings, status, server_id)"
                + " VALUES (1, 'here', 'hohenheim:docker_container', '{}', 'running', NULL)");
            datasource.rawUpdate("INSERT INTO instances (id, name, kind, settings, status, server_id)"
                + " VALUES (2, 'there', 'hohenheim:docker_container', '{}', 'running', 2)");
            datasource.rawUpdate("INSERT INTO instances (id, name, kind, settings, status, server_id)"
                + " VALUES (3, 'unprobed', 'hohenheim:docker_container', '{}', 'created', 3)");
            for (int instance = 1; instance <= 3; instance++) {
                datasource.rawUpdate("INSERT INTO instance_volumes (id, instance_id, name, container_path, exclusive)"
                    + " VALUES (" + instance + ", " + instance + ", 'data', '/data', 0)");
            }

            // 2. The upgrade applies M018 and its successors, which are rolled back.
            InstallsAt.Upgrade upgrade = InstallsAt.upgradeTo(datasource, version);
            assertThat(upgrade.applied()).as("step 2: the upgrade applies M018 and its successors")
                .isEqualTo(1 + upgrade.later());

            // 3. Each server's volume root is its first area, under the planted default name every reader reads in
            //    their own language, of the kind and with the evidence its row held; the never probed one has no root
            //    until its first probe. Each folder names its server's first area (an app on no server is on the
            //    controller's own), and the server row keeps no volume column.
            assertThat(datasource.rawQuery("SELECT host_id, root, kind, kind_detail, volume_root, name, planting_key"
                    + " FROM storage_areas ORDER BY host_id").stream()
                    .map(row -> row.get("host_id") + " " + row.get("root") + " " + row.get("kind") + " "
                        + row.get("kind_detail") + " first=" + truthy(row.get("volume_root")) + " name="
                        + row.get("name") + " planted=" + row.get("planting_key"))
                    .toList())
                .as("step 3: a first area per server, named by its planted default")
                .containsExactly("1 /srv/volumes btrfs path=/srv fstype=btrfs first=true name=null planted=first",
                    "2 /data/volumes xfs_prjquota path=/data fstype=xfs first=true name=null planted=first",
                    "3 null unchecked null first=true name=null planted=first");
            assertThat(datasource.rawQuery("SELECT v.id AS id, a.host_id AS host FROM instance_volumes v"
                    + " LEFT JOIN storage_areas a ON a.id = v.area_id ORDER BY v.id").stream()
                    .map(row -> row.get("id") + "@" + row.get("host")).toList())
                .as("step 3: each folder on its server's first area")
                .containsExactly("1@1", "2@2", "3@3");
            assertThat(columns(datasource, "servers"))
                .as("step 3: the server row's volume columns are gone")
                .doesNotContain("volume_backend", "volume_root", "volume_backend_detail", "volume_probed_at")
                .contains("name");

            // 4. The rollback gives the server rows their volume root and kind back from their first areas and drops
            //    the areas and the folders' area.
            new MigrationRunner(datasource).rollback(List.of(MigrationKey.of(new M018_StorageAreas())))
                .requireSuccess();
            assertThat(datasource.rawQuery("SELECT id, volume_backend, volume_root, volume_backend_detail FROM servers"
                    + " ORDER BY id").stream()
                    .map(row -> row.get("id") + " " + row.get("volume_backend") + " " + row.get("volume_root") + " "
                        + row.get("volume_backend_detail"))
                    .toList())
                .as("step 4: each server's volume columns as its first area held them")
                .containsExactly("1 btrfs /srv/volumes path=/srv fstype=btrfs",
                    "2 xfs_prjquota /data/volumes path=/data fstype=xfs", "3 unchecked null null");
            assertThat(columns(datasource, "instance_volumes")).as("step 4: the folders name no area")
                .doesNotContain("area_id").contains("name");
            assertThat(datasource.rawQuery("SELECT name FROM sqlite_master WHERE name = 'storage_areas'"))
                .as("step 4: the areas are gone").isEmpty();
        } finally {
            datasource.close();
        }
    }

    private static List<String> columns(SqliteDatasource datasource, String table) {
        return datasource.rawQuery("SELECT name FROM pragma_table_info('" + table + "')").stream()
            .map(row -> String.valueOf(row.get("name"))).toList();
    }

    private static boolean truthy(Object value) {
        return value instanceof Boolean flag ? flag : value instanceof Number number && number.intValue() != 0;
    }
}
