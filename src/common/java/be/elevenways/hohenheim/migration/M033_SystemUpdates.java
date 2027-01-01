package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M032_BansOverEverything.
 *
 * AIDEV-NOTE: PUBLISHED (the live servers applied it on 2026-12-29): never edited again, its comments aside; a later
 * schema change is a new migration.
 *
 * The operating system's updates (lane hh-system, 2026-12-28): what each machine last said of them (server_systems),
 * every install (system_update_runs), and on a server its nightly switch, its hour and what its last reading found.
 *
 * AIDEV-NOTE: a database that ran the build of origin 8b497ef54 holds these tables and columns already, made by that
 * build's M032 (which M032 supersedes). Its two tables are made anew, as the shape of a table that is there is not
 * known; they hold only what a machine says again when it is asked. Its columns, a person's switch among them, stay.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M033_SystemUpdates extends HohenheimMigration {

    public M033_SystemUpdates() {
        super("2026_12_29_000001", "system_updates");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // The operating system's updates (lane hh-system, 2026-12-28).
        builder.dropTableIfExists("server_systems");
        builder.createTable("server_systems", table -> {
            table.id();
            table.addColumn("machine", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("first_read_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("read_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("tried_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("said", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("trouble", ColumnType.TEXT, column -> column.nullable(true));
            // Which start of the machine it was said in, and the restart ordered (lane hh-bans, 2026-12-29).
            table.addColumn("read_boot", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("seen_boot", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("restart_boot", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("restart_at", ColumnType.DATETIME, column -> column.nullable(true));
            // Its services that no start brings back, and what failed at a start (lane hh-system, 2026-12-29).
            table.addColumn("services", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("failed", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("failed_boot", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("failed_since", ColumnType.TEXT, column -> column.nullable(true));
            table.timestamps();
            table.unique("server_systems_machine_unique", List.of("machine"));
        });
        builder.dropTableIfExists("system_update_runs");
        builder.createTable("system_update_runs", table -> {
            table.id();
            table.addColumn("machine", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("token", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("trigger", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("choice", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("packages", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("asked_by", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("operation_run_id", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("started_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("ended_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("outcome", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("reason", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("story", ColumnType.TEXT, column -> column.nullable(true));
            table.timestamps();
            table.unique("system_update_runs_token_unique", List.of("token"));
            table.addIndex("system_update_runs_machine_started", List.of("machine", "started_at"));
            table.addIndex("system_update_runs_outcome", List.of("outcome"));
        });
        builder.alterTable("servers", table -> {
            table.addColumn("security_updates", ColumnType.BOOLEAN, column -> column.nullable(true).ifNotExists());
            table.addColumn("security_updates_at", ColumnType.STRING,
                column -> column.nullable(true).maxLength(5).ifNotExists());
            table.addColumn("security_updates_set_at", ColumnType.DATETIME,
                column -> column.nullable(true).ifNotExists());
            table.addColumn("system", ColumnType.TEXT, column -> column.nullable(true).ifNotExists());
        });
        // What a storage area's data is known by, and since when an app waits for it (lane hh-system, 2026-12-29).
        builder.alterTable("storage_areas", table -> {
            table.addColumn("data_identity", ColumnType.STRING,
                column -> column.nullable(true).maxLength(1024).ifNotExists());
            table.addColumn("away_since", ColumnType.DATETIME, column -> column.nullable(true).ifNotExists());
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // What a storage area's data is known by (lane hh-system, 2026-12-29).
        builder.alterTable("storage_areas", table -> {
            table.dropColumn("away_since");
            table.dropColumn("data_identity");
        });
        // The operating system's updates (lane hh-system, 2026-12-28).
        builder.alterTable("servers", table -> {
            table.dropColumn("system");
            table.dropColumn("security_updates_set_at");
            table.dropColumn("security_updates_at");
            table.dropColumn("security_updates");
        });
        builder.dropTable("system_update_runs");
        builder.dropTable("server_systems");
    }
}
