package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The schema changes after M020_FirstAreaOfEveryServer, which is published.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane adds its own block to up() and down(), kept separable, and
 * down() undoes the blocks in the reverse order. Databases move with their app (2026-12-04): a managed database
 * records the server a move with its app is landing it on and, for a shared database, the shared database server
 * there (managed_databases.move_server_id, move_engine_id), so the app move's one rollback and its boot settle find
 * what the move made on that server; two nullable columns, so nothing stored changes, and down() drops them.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M021_AppMoves extends HohenheimMigration {

    public M021_AppMoves() {
        super("2026_12_04_000002", "app_moves");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Databases move with their app (2026-12-04).
        builder.alterTable("managed_databases", table -> {
            table.addColumn("move_server_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("move_engine_id", ColumnType.INTEGER, column -> column.nullable(true));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Databases move with their app (2026-12-04).
        builder.alterTable("managed_databases", table -> {
            table.dropColumn("move_engine_id");
            table.dropColumn("move_server_id");
        });
    }
}
