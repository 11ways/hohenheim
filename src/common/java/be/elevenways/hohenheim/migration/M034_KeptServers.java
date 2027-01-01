package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M033_SystemUpdates.
 *
 * AIDEV-NOTE: PUBLISHED (the live servers applied it on 2026-12-31): never edited again, its comments aside; a later
 * schema change is a new migration.
 *
 * Since when a linked server is kept to chosen people (lane hh-sight, 2026-12-30): empty for every server there is,
 * so an upgrade hides nothing. And the names of the servers that were kept when they were removed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M034_KeptServers extends HohenheimMigration {

    public M034_KeptServers() {
        super("2026_12_30_000001", "kept_servers");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Who sees a linked server (lane hh-sight, 2026-12-30).
        builder.alterTable("linked_servers", table ->
            table.addColumn("kept_since", ColumnType.DATETIME, column -> column.nullable(true)));
        builder.createTable("kept_server_names", table -> {
            table.id();
            table.addColumn("name", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.unique("kept_server_names_name_unique", List.of("name"));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Who sees a linked server (lane hh-sight, 2026-12-30).
        builder.dropTable("kept_server_names");
        builder.alterTable("linked_servers", table -> table.dropColumn("kept_since"));
    }
}
