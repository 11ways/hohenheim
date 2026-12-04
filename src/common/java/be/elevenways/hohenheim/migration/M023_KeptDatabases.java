package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.generation.StoredGenerations;
import be.elevenways.zenit.common.orm.migration.ForeignKeyAction;
import be.elevenways.zenit.common.orm.migration.M001_ZenitBaseline;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M022_GuestRestoreJournal, which a deploy publishes.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane adds its own block to up() and down(), kept separable, and
 * down() undoes the blocks in the reverse order. A database kept with the app a move took out of service is in the
 * trash with it (2026-12-04): managed_databases.deleted_at, the soft delete DatabaseModel.SOFT_DELETE adopts, one
 * nullable column, so every stored database stays live, and down() drops it. The drives of a server (lane px-pool,
 * 2026-12-04): one row per whole disk a server's storage sweep read, known by its serial, else its WWN, else (a disk
 * reporting neither) its kernel name ({@code server_drives}, unique per server and identity, gone with its server), a
 * shared kind of its
 * own whose generation is born here, which is why the migration runs outside one transaction after core's baseline
 * (StoredGenerations); a new table, so nothing stored changes, and down() unbirths the kind and drops the table.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M023_KeptDatabases extends HohenheimMigration {

    public M023_KeptDatabases() {
        // Not in one transaction and after core's baseline, as a shared kind's birth step asks (StoredGenerations).
        super("2026_12_04_000004", "kept_databases", false);
        dependsOn(M001_ZenitBaseline.class);
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // A database kept with the app a move took out of service is in the trash with it (2026-12-04).
        builder.alterTable("managed_databases", table -> table.addColumn("deleted_at", ColumnType.DATETIME,
            column -> column.nullable(true)));
        // The drives of a server (lane px-pool, 2026-12-04).
        builder.createTable("server_drives", table -> {
            table.id();
            table.addColumn("server_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("servers", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("identity", ColumnType.STRING, column -> column.nullable(false).maxLength(191));
            table.addColumn("serial", ColumnType.STRING, column -> column.nullable(true).maxLength(128));
            table.addColumn("wwn", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("model", ColumnType.STRING, column -> column.nullable(true).maxLength(128));
            table.addColumn("size_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("logical_sector", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("physical_sector", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("rotational", ColumnType.BOOLEAN, column -> column.nullable(true));
            table.addColumn("node", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("bay_slot", ColumnType.STRING, column -> column.nullable(true).maxLength(128));
            table.addColumn("bay_path", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("holds", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("missing_since", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("short_test_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("long_test_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.timestamps();
            table.unique("server_drives_identity", List.of("server_id", "identity"));
        });
        StoredGenerations.birthStep(builder, "hohenheim:server_drive");
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // The drives of a server (lane px-pool, 2026-12-04).
        StoredGenerations.unbirthStep(builder, "hohenheim:server_drive");
        builder.dropTable("server_drives");
        // A database kept with the app a move took out of service is in the trash with it (2026-12-04).
        builder.alterTable("managed_databases", table -> table.dropColumn("deleted_at"));
    }
}
