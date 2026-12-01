package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes of the round after M013, which is published: it opens with the personal dev handles table and
 * the container volume blocks join it.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane of the round adds its own block to up() and down(), kept
 * separable. Personal dev namespaces (lane bundle-split): a person's dev handle and the dev-namespace site it names
 * (dev_handles, one row per account, each handle taken once); down drops it, and the namespace sites it made stay as
 * ordinary dev-namespace sites.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M014_ContainerVolumesOnHostFolders extends HohenheimMigration {

    public M014_ContainerVolumesOnHostFolders() {
        super("2026_12_01_000001", "container_volumes_on_host_folders");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Personal dev namespaces (lane bundle-split): each person's handle and his namespace site.
        builder.createTable("dev_handles", table -> {
            table.id();
            table.addColumn("account_id", ColumnType.UUID, column -> column.nullable(false));
            table.addColumn("handle", ColumnType.STRING, column -> column.nullable(false).maxLength(63));
            table.addColumn("site_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.timestamps();
            table.unique("dev_handles_account_id_unique", List.of("account_id"));
            table.unique("dev_handles_handle_unique", List.of("handle"));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Personal dev namespaces (lane bundle-split).
        builder.dropTable("dev_handles");
    }
}
