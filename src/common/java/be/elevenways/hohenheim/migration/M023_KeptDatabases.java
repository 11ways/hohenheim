package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The schema changes after M022_GuestRestoreJournal, which a deploy publishes.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane adds its own block to up() and down(), kept separable, and
 * down() undoes the blocks in the reverse order. A database kept with the app a move took out of service is in the
 * trash with it (2026-12-04): managed_databases.deleted_at, the soft delete DatabaseModel.SOFT_DELETE adopts, one
 * nullable column, so every stored database stays live, and down() drops it.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M023_KeptDatabases extends HohenheimMigration {

    public M023_KeptDatabases() {
        super("2026_12_04_000004", "kept_databases");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // A database kept with the app a move took out of service is in the trash with it (2026-12-04).
        builder.alterTable("managed_databases", table -> table.addColumn("deleted_at", ColumnType.DATETIME,
            column -> column.nullable(true)));
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // A database kept with the app a move took out of service is in the trash with it (2026-12-04).
        builder.alterTable("managed_databases", table -> table.dropColumn("deleted_at"));
    }
}
