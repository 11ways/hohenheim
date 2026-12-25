package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The schema changes after M030_VpnReaches.
 *
 * AIDEV-NOTE: PUBLISHED (the live servers applied it on 2026-12-25): never edited again, its comments aside; the next
 * schema change is a new migration.
 *
 * Why an upload was refused (lane hh-edges, 2026-12-24): artifact_operations.release_operation_id, the release
 * operation that says it in words; null for every upload of before, whose reason was kept nowhere; down() drops it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M031_UploadRefusals extends HohenheimMigration {

    public M031_UploadRefusals() {
        super("2026_12_24_000001", "upload_refusals");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Why an upload was refused (lane hh-edges, 2026-12-24).
        builder.alterTable("artifact_operations", table ->
            table.addColumn("release_operation_id", ColumnType.INTEGER, column -> column.nullable(true)));
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Why an upload was refused (lane hh-edges, 2026-12-24).
        builder.alterTable("artifact_operations", table -> table.dropColumn("release_operation_id"));
    }
}
