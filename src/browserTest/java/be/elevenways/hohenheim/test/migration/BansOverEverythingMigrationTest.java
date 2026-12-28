package be.elevenways.hohenheim.test.migration;

import be.elevenways.hohenheim.migration.M032_BansOverEverything;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.migration.MigrationKey;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.test.support.TestSqliteFiles;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The bans in force on a published install once the version whose bans can be over everything starts. */
class BansOverEverythingMigrationTest {

    @Test
    void theUpgradeWidensEveryProgramsBanInForceAndLeavesPeoplesAndHandMadeOnes() throws Exception {
        String version = new M032_BansOverEverything().getVersion();
        File db = File.createTempFile("hohenheim-bans-over-everything", ".db");
        db.delete();
        db.deleteOnExit();

        // 1. A published install holds every kind of ban.
        InstallsAt.migrateBelow(db.toPath(), version);
        SqliteDatasource datasource = new SqliteDatasource(TestSqliteFiles.url(db.toPath()));
        try {
            ban(datasource, 1, "192.0.2.1", "auto", "proxy.probe", "web", 2, 10);       // both kinds: the longer stays
            ban(datasource, 2, "192.0.2.1", "auto", "ssh.invalid_user", "ssh", 3, 20);
            ban(datasource, 3, "192.0.2.2", "auto", "reputation", "ssh", 2, 10);        // another server's verdict
            ban(datasource, 4, "192.0.2.3", "auto", "reputation", "web", 1, 1);         // spam reported: perhaps a person
            ban(datasource, 5, "192.0.2.4", "auto", "auth.site_login_failed", "web", 0, 1);
            ban(datasource, 6, "192.0.2.4", "auto", "ssh.preauth_abort", "ssh", 2, 10); // beside a person's short one
            ban(datasource, 7, "192.0.2.5", "manual", null, "web", null, 10);           // by hand
            ban(datasource, 8, "192.0.2.6", "auto", "proxy.domain_miss", "web", null, 10); // from before the ladder
            ban(datasource, 9, "192.0.2.7", "auto", "proxy.probe", "web", 2, -1);       // run out, not swept yet
            ban(datasource, 10, "192.0.2.8", "auto", "ssh.invalid_user", "ssh", 0, 1);  // mostly wrong passwords
            datasource.rawUpdate("UPDATE bans SET expires_at = NULL WHERE id = 3");

            // 2. The upgrade applies M032 and its successors.
            InstallsAt.Upgrade upgrade = InstallsAt.upgradeTo(datasource, version);
            assertThat(upgrade.applied()).as("step 2").isEqualTo(1 + upgrade.later());

            // 3. Only programs' bans in force are over everything, one for each address, and nothing reads as lifted.
            assertThat(bans(datasource)).as("step 3").containsExactly("1 web ended", "2 everything", "3 everything",
                "4 web", "5 web", "6 everything", "7 web", "8 everything", "9 web", "10 ssh");
            assertThat(datasource.rawQuery("SELECT COUNT(*) AS c FROM bans WHERE lifted_at IS NOT NULL").get(0).get("c"))
                .as("step 3: nobody lifted one").hasToString("0");

            assertThat(datasource.rawQuery("SELECT id, suspect, seen_at FROM bans WHERE suspect IS NOT NULL ORDER BY id")
                .stream().map(row -> row.get("id") + " " + row.get("suspect") + " " + row.get("seen_at")).toList())
                .as("step 3: what each was decided from").containsExactly("2 program ssh", "3 program ssh",
                    "6 program ssh", "8 program web");

            // 4. The rollback gives each the place it was seen at, which the version before enforces.
            new MigrationRunner(datasource).rollback(List.of(MigrationKey.of(new M032_BansOverEverything())))
                .requireSuccess();
            assertThat(bans(datasource)).as("step 4").containsExactly("1 web ended", "2 ssh", "3 ssh", "4 web", "5 web",
                "6 ssh", "7 web", "8 web", "9 web", "10 ssh");
        } finally {
            datasource.close();
        }
    }

    private static void ban(SqliteDatasource datasource, int id, String ip, String source, String event, String scope,
                            Integer step, int days) {
        String ends = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)
            .format(Now.instant().plus(Duration.ofDays(days)));
        datasource.rawUpdate("INSERT INTO bans (id, ip, source, event_type, scope, step, active, expires_at) VALUES ("
            + id + ", '" + ip + "', '" + source + "', " + (event == null ? "NULL" : "'" + event + "'") + ", '" + scope
            + "', " + step + ", 1, '" + ends + "')");
    }

    private static List<String> bans(SqliteDatasource datasource) {
        return datasource.rawQuery("SELECT id, scope, active FROM bans ORDER BY id").stream()
            .map(row -> row.get("id") + " " + row.get("scope") + ("0".equals(String.valueOf(row.get("active")))
                ? " ended" : "")).toList();
    }
}
