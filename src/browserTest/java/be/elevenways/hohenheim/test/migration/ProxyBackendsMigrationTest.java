package be.elevenways.hohenheim.test.migration;

import be.elevenways.hohenheim.migration.M010_GamePagesAndProjects;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.migration.MigrationKey;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.test.support.TestSqliteFiles;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M010's game-proxy block: the live upgrade from the published M009 gives every proxy the backends its file names,
 * under the names the file gives them, and moves the port onto them; its rollback puts the ports back on the game
 * addresses and drops the table and the fallbacks.
 *
 * AIDEV-NOTE: SQLite alone, as the hosts run: the installs it upgrades are SQLite files ({@link InstallsAt}); the
 * chain on PostgreSQL, M010's down and up included, is MigrationChainEnginesTest's. The other lanes' blocks of M010
 * are no subject here.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ProxyBackendsMigrationTest {

    @Test
    void theUpgradeNamesEachRoutedBackendAsTheFileDidAndTheRollbackGivesThePortsBack() throws Exception {
        File db = File.createTempFile("hohenheim-proxy-backends", ".db");
        db.delete();
        db.deleteOnExit();
        // A published install holds M001 to M009 as the live hosts applied them.
        InstallsAt.migrateBelow(db.toPath(), new M010_GamePagesAndProjects().getVersion());
        SqliteDatasource datasource = new SqliteDatasource(TestSqliteFiles.url(db.toPath()));
        try {
            upgradeAndRollBack(datasource);
        } finally {
            datasource.close();
        }
    }

    private static void upgradeAndRollBack(SqlDatasource datasource) {
        // 1. One proxy (10) with three apps behind it as the file names them: app 11 by two addresses (the second on
        //    port 25570, the port the file carries), app 12 by one, app 13 by a switched-off address only, which no
        //    file named; and an address whose domain row is gone.
        datasource.rawUpdate("INSERT INTO instances (id, name) VALUES (10, 'velocity'), (11, 'lobby'),"
            + " (12, 'creative'), (13, 'gypsum')");
        datasource.rawUpdate("INSERT INTO sites (id, name) VALUES (1, 'Blackblock')");
        datasource.rawUpdate("INSERT INTO site_domains (id, site_id, hostname) VALUES"
            + " (1, 1, 'lobby.blackblock.rocks'), (2, 1, 'hub.blackblock.rocks'), (3, 1, 'creative.blackblock.rocks'),"
            + " (4, 1, 'gypsum.blackblock.rocks')");
        datasource.rawUpdate("INSERT INTO game_domains (id, site_domain_id, backend_instance_id, proxy_instance_id,"
            + " backend_port, enabled) VALUES (1, 1, 11, 10, 25565, 1), (2, 3, 12, 10, 25565, 1),"
            + " (3, 2, 11, 10, 25570, 1), (4, 4, 13, 10, 25565, 0), (5, 99, 13, 10, 25565, 1)");
        List<String> before = columnsOf(datasource, "game_domains");
        assertThat(before).as("step 1: the published addresses carry the port").contains("backend_port")
            .doesNotContain("fallbacks");

        // 2. The upgrade, under the strict integrity posture the hosts run, applies M010 and what came after it.
        InstallsAt.Upgrade upgrade = InstallsAt.upgradeTo(datasource, new M010_GamePagesAndProjects().getVersion());
        assertThat(upgrade.applied()).as("step 2: the upgrade applies M010 and its successors")
            .isEqualTo(1 + upgrade.later());

        // 3. The proxy's backends are the ones its file named, under the names it gave them, in its order, on the
        //    ports it carried, all tried; the switched-off and the domain-less addresses made none. The port left
        //    the addresses, which may name fallbacks now and name none yet.
        List<String> rows = new ArrayList<>();
        for (var backend : datasource.rawQuery("SELECT proxy_instance_id, backend_instance_id, name, port, tried,"
                + " position, parent_id FROM game_proxy_backends ORDER BY position")) {
            rows.add(backend.get("proxy_instance_id") + " " + backend.get("backend_instance_id") + " "
                + backend.get("name") + " " + backend.get("port") + " " + truthy(backend.get("tried")) + " "
                + backend.get("position") + " " + backend.get("parent_id"));
        }
        assertThat(rows).as("step 3: the backends, as the file named them")
            .containsExactly("10 11 backend-11 25570 true 0 null", "10 12 backend-12 25565 true 1 null");
        assertThat(columnsOf(datasource, "game_domains")).as("step 3: the addresses' columns")
            .contains("fallbacks").doesNotContain("backend_port").hasSize(before.size());
        Object unset = datasource.rawQuery("SELECT COUNT(*) AS c FROM game_domains WHERE fallbacks IS NOT NULL")
            .get(0).get("c");
        assertThat(((Number) unset).longValue()).as("step 3: no fallbacks yet").isEqualTo(0L);

        // 4. The rollback gives each address of a backend its port back, the rest the old default, and keeps
        //    every address.
        new MigrationRunner(datasource).rollback(List.of(MigrationKey.of(new M010_GamePagesAndProjects())))
            .requireSuccess();
        assertThat(columnsOf(datasource, "game_domains")).as("step 4: the addresses' table is as it was")
            .containsExactlyInAnyOrderElementsOf(before);
        List<String> ports = new ArrayList<>();
        for (var mapping : datasource.rawQuery("SELECT id, backend_port FROM game_domains ORDER BY id")) {
            ports.add(mapping.get("id") + ":" + mapping.get("backend_port"));
        }
        assertThat(ports).as("step 4: the ports back on the addresses")
            .containsExactly("1:25570", "2:25565", "3:25570", "4:25565", "5:25565");
        assertThat(datasource.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'"
            + " AND name = 'game_proxy_backends'")).as("step 4: the backends' table is gone").isEmpty();
    }

    private static List<String> columnsOf(SqlDatasource datasource, String table) {
        return datasource.rawQuery("SELECT name FROM pragma_table_info('" + table + "')").stream()
            .map(row -> String.valueOf(row.get("name"))).toList();
    }

    private static boolean truthy(Object stored) {
        return stored instanceof Number number ? number.intValue() != 0 : Boolean.TRUE.equals(stored);
    }
}
