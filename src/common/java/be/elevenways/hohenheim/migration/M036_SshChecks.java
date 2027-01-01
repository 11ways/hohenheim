package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M035_BackupPlaces.
 *
 * What a model finds in what was started after an SSH sign-in (lane hh-trap, 2027-01-01): one row a look, its outcome
 * on the sign-in and on each line, and whether a linked server lets its lines be judged where the copy is.
 *
 * The folders inside a volume of files that never change that are left out of its backups or do change, and when a split
 * volume was kept (lane hh-countries, 2027-01-02).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M036_SshChecks extends HohenheimMigration {

    public M036_SshChecks() {
        super("2027_01_01_000001", "ssh_checks");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        builder.alterTable("ssh_sign_ins", table -> {
            table.addColumn("unchecked_since", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("found", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("found_kind", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("found_sure", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("found_told_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("said_fine_by", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("said_fine_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addIndex("ssh_sign_ins_unchecked_index", List.of("unchecked_since"));
        });
        builder.alterTable("ssh_programs", table -> {
            table.addColumn("found", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("points", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addColumn("same", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addIndex("ssh_programs_same_index", List.of("same"));
        });
        builder.alterTable("ssh_recorders", table ->
            table.addColumn("may_be_checked", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false)));
        builder.createTable("ssh_checks", table -> {
            table.addColumn("id", ColumnType.UUID, column -> column.primaryKey());
            table.addColumn("server_id", ColumnType.UUID, column -> column.nullable(true));
            table.addColumn("sign_in_id", ColumnType.UUID, column -> column.nullable(false));
            table.addColumn("first_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("last_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("sent", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("usual", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("found", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("kind", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("sure", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("why", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("model", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("checked_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("said_fine_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addIndex("ssh_checks_sign_in_index", List.of("sign_in_id"));
            table.addIndex("ssh_checks_checked_at_index", List.of("checked_at"));
        });
        for (String volumes : List.of("instance_volumes", "instance_template_volumes")) {
            builder.alterTable(volumes, table -> {
                table.addColumn("left_out", ColumnType.JSON, column -> column.nullable(true));
                table.addColumn("changing", ColumnType.JSON, column -> column.nullable(true));
            });
        }
        builder.alterTable("instance_volumes", table ->
            table.addColumn("split_kept_at", ColumnType.DATETIME, column -> column.nullable(true)));
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        builder.alterTable("instance_volumes", table -> table.dropColumn("split_kept_at"));
        for (String volumes : List.of("instance_volumes", "instance_template_volumes")) {
            builder.alterTable(volumes, table -> {
                table.dropColumn("changing");
                table.dropColumn("left_out");
            });
        }
        builder.dropTable("ssh_checks");
        builder.alterTable("ssh_recorders", table -> table.dropColumn("may_be_checked"));
        builder.alterTable("ssh_programs", table -> {
            table.dropIndex("ssh_programs_same_index");
            table.dropColumn("same");
            table.dropColumn("points");
            table.dropColumn("found");
        });
        builder.alterTable("ssh_sign_ins", table -> {
            table.dropIndex("ssh_sign_ins_unchecked_index");
            for (String column : List.of("said_fine_at", "said_fine_by", "found_told_at", "found_sure", "found_kind", "found",
                    "unchecked_since")) {
                table.dropColumn(column);
            }
        });
    }
}
