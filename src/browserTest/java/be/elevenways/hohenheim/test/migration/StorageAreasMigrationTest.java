package be.elevenways.hohenheim.test.migration;

import be.elevenways.hohenheim.migration.M018_StorageAreas;
import be.elevenways.hohenheim.migration.M020_FirstAreaOfEveryServer;
import be.elevenways.zenit.common.orm.migration.MigrationKey;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.test.support.TestSqliteFiles;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The migrations that give a server its first storage area, on installs as they stood. M018 on one that kept its
 * storage on the server row: every server's volume root becomes its first storage area under its planted default
 * name, of the kind the probe found (none probed yet for a server never probed), every folder names the area of its
 * owner's server, the server row's volume columns go, and the rollback gives them back from the first areas. M020 on a
 * fresh install whose offline first check stored the local server without an area: that server gets one, a server
 * with its own keeps it, and a replay adds none.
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

    @Test
    void aServerStoredWithoutAFirstAreaGetsOneAndAReplayAddsNone() throws Exception {
        String version = new M020_FirstAreaOfEveryServer().getVersion();
        File db = File.createTempFile("hohenheim-first-areas", ".db");
        db.delete();
        db.deleteOnExit();

        // 1. A fresh install of origin efb253d11 holds M001 to M019. Its installer's offline --check-local-host stored
        //    the local server before any boot, so no area was made for it; a server added in the panel has its own.
        InstallsAt.migrateBelow(db.toPath(), version);
        SqliteDatasource datasource = new SqliteDatasource(TestSqliteFiles.url(db.toPath()));
        try {
            datasource.rawUpdate("INSERT INTO servers (id, name) VALUES (1, 'local')");
            datasource.rawUpdate("INSERT INTO servers (id, name) VALUES (2, 'far')");
            datasource.rawUpdate("INSERT INTO storage_areas (host_id, root, kind, kind_detail, volume_root,"
                + " planting_key) VALUES (2, '/data/volumes', 'hohenheim:btrfs', 'path=/data fstype=btrfs', 1,"
                + " 'first')");
            long before = areaGeneration(datasource);

            // 2. The upgrade applies M020: the local server gets a first area, unprobed, under the planted default
            //    name; the other server's area is untouched; the areas' generation moves once.
            InstallsAt.Upgrade upgrade = InstallsAt.upgradeTo(datasource, version);
            assertThat(upgrade.applied()).as("step 2: the upgrade applies M020 and its successors")
                .isEqualTo(1 + upgrade.later());
            assertThat(firstAreas(datasource)).as("step 2: one first area per server")
                .containsExactly("1 null hohenheim:unchecked null first=true name=null planted=first",
                    "2 /data/volumes hohenheim:btrfs path=/data fstype=btrfs first=true name=null planted=first");
            assertThat(areaGeneration(datasource)).as("step 2: the areas' generation moved once")
                .isEqualTo(before + 1);

            // 3. Its rollback runs no step and leaves the areas; the replay finds every server with its own and
            //    writes nothing, so the generation stands.
            new MigrationRunner(datasource).rollback(List.of(MigrationKey.of(new M020_FirstAreaOfEveryServer())))
                .requireSuccess();
            assertThat(firstAreas(datasource)).as("step 3: the rollback leaves both areas").hasSize(2);
            InstallsAt.upgradeTo(datasource, version);
            assertThat(firstAreas(datasource)).as("step 3: the replay adds none")
                .containsExactly("1 null hohenheim:unchecked null first=true name=null planted=first",
                    "2 /data/volumes hohenheim:btrfs path=/data fstype=btrfs first=true name=null planted=first");
            assertThat(areaGeneration(datasource)).as("step 3: and the generation stands").isEqualTo(before + 1);
        } finally {
            datasource.close();
        }
    }

    /** @return every storage area as "host root kind detail first=.. name=.. planted=..", by server */
    private static List<String> firstAreas(SqliteDatasource datasource) {
        return datasource.rawQuery("SELECT host_id, root, kind, kind_detail, volume_root, name, planting_key"
                + " FROM storage_areas ORDER BY host_id").stream()
            .map(row -> row.get("host_id") + " " + row.get("root") + " " + row.get("kind") + " "
                + row.get("kind_detail") + " first=" + truthy(row.get("volume_root")) + " name="
                + row.get("name") + " planted=" + row.get("planting_key"))
            .toList();
    }

    /** @return the stored generation of the storage areas' shared kind */
    private static long areaGeneration(SqliteDatasource datasource) {
        return ((Number) datasource.rawQuery("SELECT generation FROM zenit_model_generations"
            + " WHERE tracked_model = 'hohenheim:storage_area'").get(0).get("generation")).longValue();
    }

    private static List<String> columns(SqliteDatasource datasource, String table) {
        return datasource.rawQuery("SELECT name FROM pragma_table_info('" + table + "')").stream()
            .map(row -> String.valueOf(row.get("name"))).toList();
    }

    private static boolean truthy(Object value) {
        return value instanceof Boolean flag ? flag : value instanceof Number number && number.intValue() != 0;
    }
}
