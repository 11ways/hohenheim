package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The schema changes of the round after M011, which is published (applied on two test servers), so every later
 * schema change of the round goes into this one file.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane of the round adds its own block to up() and down(), kept
 * separable. Database switch (lane hh-s1): whether a project's people may make databases at all is a stored switch
 * (projects.may_make_databases, true on every project, so each keeps what its ticked servers and own-server flag
 * allowed), written by "What it may use" alone; switching it off keeps the ticked servers, the defaults and the
 * own-server flag. Down drops it: a project switched off is then offered what its servers allow again. Backup
 * duration (the join of the round): an app backup keeps when its capture began and when it ended, completed or
 * failed (instance_backups.started_at and finished_at, null on every row written before), which a read tells as how
 * long it took. Down drops both: a backup then has no duration again.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M012_ProjectDatabaseSwitch extends HohenheimMigration {

    public M012_ProjectDatabaseSwitch() {
        super("2026_11_30_000001", "project_database_switch");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Database switch (lane hh-s1): a project's stored "May make databases".
        builder.alterTable("projects", table -> table.addColumn("may_make_databases", ColumnType.BOOLEAN,
            column -> column.nullable(false).defaultValue(true)));
        // Backup duration (the join): when an app backup's capture began and when it ended.
        builder.alterTable("instance_backups", table -> {
            table.addColumn("started_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("finished_at", ColumnType.DATETIME, column -> column.nullable(true));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Database switch (lane hh-s1).
        builder.alterTable("projects", table -> table.dropColumn("may_make_databases"));
        // Backup duration (the join).
        builder.alterTable("instance_backups", table -> {
            table.dropColumn("finished_at");
            table.dropColumn("started_at");
        });
    }
}
