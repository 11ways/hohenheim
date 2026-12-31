package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.generation.StoredGenerations;
import be.elevenways.zenit.common.orm.migration.M001_ZenitBaseline;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The backups of static addresses' own files.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M036_FileBackups extends HohenheimMigration {

    /** The kind as it stood when this migration was written, whatever its model is called later. */
    private static final String SITE_FILE_BACKUP = "hohenheim:site_file_backup";

    public M036_FileBackups() {
        // Not in one transaction and after core's baseline, as a shared kind's birth step asks (StoredGenerations).
        super("2027_01_01_000001", "file_backups", false);
        dependsOn(M001_ZenitBaseline.class);
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        builder.alterTable("sites", table ->
            table.addColumn("files_backup_overdue_at", ColumnType.DATETIME, column -> column.nullable(true)));
        builder.createTable("site_file_backups", table -> {
            table.id();
            table.addColumn("site_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("site_name", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("target_id", ColumnType.INTEGER,
                column -> column.nullable(true).references("backup_targets", "id"));
            table.addColumn("status", ColumnType.STRING,
                column -> column.nullable(true).maxLength(50).defaultValue("failed"));
            table.addColumn("remote_key", ColumnType.STRING, column -> column.nullable(true));
            table.addColumn("sha256", ColumnType.STRING, column -> column.nullable(true));
            table.addColumn("size_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("files", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("sent_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("error", ColumnType.TEXT, column -> column.nullable(true));
            table.timestamps();
            table.addIndex("site_file_backups_site_id_index", List.of("site_id"));
        });
        builder.alterTable("instance_volumes", table ->
            table.addColumn("write_once", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false)));
        StoredGenerations.birthStep(builder, SITE_FILE_BACKUP);
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        StoredGenerations.unbirthStep(builder, SITE_FILE_BACKUP);
        builder.alterTable("instance_volumes", table -> table.dropColumn("write_once"));
        builder.dropTable("site_file_backups");
        builder.alterTable("sites", table -> table.dropColumn("files_backup_overdue_at"));
    }
}
