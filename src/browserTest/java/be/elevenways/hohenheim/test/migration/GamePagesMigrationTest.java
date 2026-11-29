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
 * The live upgrade from the published M009 gives a template's questions a place of their own, unplaced on every
 * existing one (so each is asked where it was until now, by its key, and a seeding step can tell nobody placed them),
 * and an app a description of its own, empty on every app; its rollback drops exactly those columns and keeps every
 * row.
 *
 * AIDEV-NOTE: SQLite alone, as the hosts run (StorageChoicesMigrationTest's reason); the chain on PostgreSQL, M010's
 * down and up included, is MigrationChainEnginesTest's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class GamePagesMigrationTest {

    @Test
    void theUpgradeKeepsTheQuestionsOrderAndTheRollbackDropsOnlyItsColumns() throws Exception {
        File db = File.createTempFile("hohenheim-game-pages", ".db");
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
        // 1. Two templates asking questions, read in their key order until now; one app made from the first.
        datasource.rawUpdate("INSERT INTO instance_templates (id, name, kind, settings) VALUES"
            + " (1, 'Game server', 'hohenheim:docker_container', '{}'),"
            + " (2, 'Shop', 'hohenheim:docker_container', '{}')");
        datasource.rawUpdate("INSERT INTO instance_template_variables (id, template_id, key, type) VALUES"
            + " (1, 1, 'VERSION', 'hohenheim:string'), (2, 1, 'EULA', 'hohenheim:boolean'),"
            + " (3, 1, 'MEMORY', 'hohenheim:string'), (4, 2, 'SHOP_NAME', 'hohenheim:string')");
        datasource.rawUpdate("INSERT INTO instances (id, name, kind, template_id) VALUES"
            + " (1, 'mc', 'hohenheim:docker_container', 1)");
        List<String> questionsBefore = columnsOf(datasource, "instance_template_variables");
        List<String> appsBefore = columnsOf(datasource, "instances");
        assertThat(questionsBefore).as("step 1: the published questions have no order of their own")
            .doesNotContain("position");
        assertThat(appsBefore).as("step 1: the published apps have no description and no card layout")
            .doesNotContain("description", "card_layout");

        // 2. The upgrade applies M010 and what came after it; those later ones are rolled back.
        InstallsAt.Upgrade upgrade = InstallsAt.upgradeTo(datasource, new M010_GamePagesAndProjects().getVersion());
        assertThat(upgrade.applied()).as("step 2: the upgrade applies M010 and its successors")
            .isEqualTo(1 + upgrade.later());

        // 3. No question has a place yet: each is asked where it was, by its key, until someone places it. The app has
        //    no words of its own, so it keeps reading its template's.
        List<String> placed = new ArrayList<>();
        for (var question : datasource.rawQuery("SELECT template_id, key, position FROM instance_template_variables"
                + " ORDER BY template_id, key")) {
            placed.add(question.get("template_id") + ":" + question.get("key") + "@" + question.get("position"));
        }
        assertThat(placed).as("step 3: every question unplaced")
            .containsExactly("1:EULA@null", "1:MEMORY@null", "1:VERSION@null", "2:SHOP_NAME@null");
        assertThat(datasource.rawQuery("SELECT description FROM instances").getFirst().get("description"))
            .as("step 3: the app has no description of its own").isNull();
        assertThat(datasource.rawQuery("SELECT card_layout FROM instances").getFirst().get("card_layout"))
            .as("step 3: its cards stand as its package lays them out").isNull();

        // 4. The rollback drops the two columns and keeps the rows.
        new MigrationRunner(datasource).rollback(List.of(MigrationKey.of(new M010_GamePagesAndProjects())))
            .requireSuccess();
        assertThat(columnsOf(datasource, "instance_template_variables")).as("step 4: the questions table as it was")
            .containsExactlyInAnyOrderElementsOf(questionsBefore);
        assertThat(columnsOf(datasource, "instances")).as("step 4: the apps table as it was")
            .containsExactlyInAnyOrderElementsOf(appsBefore);
        assertThat(((Number) datasource.rawQuery("SELECT COUNT(*) AS c FROM instance_template_variables").get(0)
            .get("c")).longValue()).as("step 4: the questions survive").isEqualTo(4L);
    }

    private static List<String> columnsOf(SqlDatasource datasource, String table) {
        return datasource.rawQuery("SELECT name FROM pragma_table_info('" + table + "')").stream()
            .map(row -> String.valueOf(row.get("name"))).toList();
    }
}
