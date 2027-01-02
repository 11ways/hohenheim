package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.ForeignKeyAction;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M035_BackupPlaces.
 *
 * What a model finds in what was started after an SSH sign-in (lane hh-trap, 2027-01-01): one row a look, its outcome
 * on the sign-in and on each line, and whether a linked server lets its lines be judged where the copy is.
 *
 * The folders inside a volume of files that never change that are left out of its backups or do change, whether its app
 * deletes files of its own there, and when a split volume was kept (2027-01-02).
 *
 * The SSH trap of a server (lane hh-trap, 2027-01-02): how it stands, who got in, what they did and the names they tried.
 *
 * The newest recovery archive on a storage (lane hh-trap, 2027-01-02): when it was made, its name and its seal. What a
 * look through a storage found there, and the backups that got their record from it. Who keeps its recovery sheet,
 * and the settings files of this server, which its recovery archive then holds.
 *
 * The computers a shared folder is opened to by NFS (lane hh-countries, 2027-01-02).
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
                table.addColumn("app_deletes", ColumnType.BOOLEAN,
                    column -> column.nullable(false).defaultValue(false));
            });
        }
        builder.alterTable("instance_volumes", table ->
            table.addColumn("split_kept_at", ColumnType.DATETIME, column -> column.nullable(true)));
        builder.createTable("ssh_traps", table -> {
            table.addColumn("id", ColumnType.UUID, column -> column.primaryKey());
            table.addColumn("standing", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("since", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("made_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("program", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("door", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("read_file", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("read_offset", ColumnType.LONG, column -> column.nullable(false).defaultValue(0));
            table.addColumn("unreadable", ColumnType.LONG, column -> column.nullable(false).defaultValue(0));
        });
        builder.createTable("ssh_trap_visits", table -> {
            table.addColumn("id", ColumnType.UUID, column -> column.primaryKey());
            table.addColumn("session", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("name", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("client", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("tries", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("banned_since", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("began_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("last_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("ended_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("ended_why", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("typed", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("fetched", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("passed", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("uploads", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("upload_bytes", ColumnType.LONG, column -> column.nullable(false).defaultValue(0));
            table.addColumn("planted", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("by_hand", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.unique("ssh_trap_visits_session_unique", List.of("session"));
            table.addIndex("ssh_trap_visits_last_at_index", List.of("last_at"));
        });
        builder.createTable("ssh_trap_lines", table -> {
            table.addColumn("id", ColumnType.UUID, column -> column.primaryKey());
            table.addColumn("visit_id", ColumnType.UUID, column -> column.nullable(false));
            table.addColumn("seq", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("kind", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("text", ColumnType.TEXT, column -> column.nullable(false));
            table.addColumn("answer", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("detail", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addIndex("ssh_trap_lines_visit_id_seq_index", List.of("visit_id", "seq"));
            table.addIndex("ssh_trap_lines_at_index", List.of("at"));
        });
        builder.createTable("ssh_trap_tries", table -> {
            table.addColumn("id", ColumnType.UUID, column -> column.primaryKey());
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("name", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("way", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("password", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("times", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("first_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("last_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("let_in", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addColumn("ours", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("ours_told", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addIndex("ssh_trap_tries_address_name_index", List.of("address", "name"));
            table.addIndex("ssh_trap_tries_last_at_index", List.of("last_at"));
        });
        builder.alterTable("backup_targets", table -> {
            table.addColumn("recovery_made_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("recovery_key", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("recovery_sealed", ColumnType.BOOLEAN, column -> column.nullable(true));
            table.addColumn("looked", ColumnType.JSON, column -> column.nullable(true));
            table.addColumn("sheet_kept_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("sheet_kept_by", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("sheet_kept_of", ColumnType.TEXT, column -> column.nullable(true));
        });
        builder.alterTable("controller_identity", table ->
            table.addColumn("kept_settings", ColumnType.TEXT, column -> column.nullable(true)));
        for (String backups : List.of("instance_backups", "database_dumps", "site_file_backups")) {
            builder.alterTable(backups, table ->
                table.addColumn("found_at", ColumnType.DATETIME, column -> column.nullable(true)));
        }
        builder.createTable("nfs_openings", table -> {
            table.addColumn("id", ColumnType.UUID, column -> column.primaryKey());
            table.addColumn("folder_id", ColumnType.INTEGER, column -> column.nullable(false)
                .references("shared_folders", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("open_to", ColumnType.TEXT, column -> column.nullable(false));
            table.addColumn("writes", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.timestamps();
            table.addIndex("nfs_openings_folder_id_index", List.of("folder_id"));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        builder.dropTable("nfs_openings");
        builder.alterTable("controller_identity", table -> table.dropColumn("kept_settings"));
        for (String backups : List.of("instance_backups", "database_dumps", "site_file_backups")) {
            builder.alterTable(backups, table -> table.dropColumn("found_at"));
        }
        builder.alterTable("backup_targets", table -> {
            table.dropColumn("sheet_kept_of");
            table.dropColumn("sheet_kept_by");
            table.dropColumn("sheet_kept_at");
            table.dropColumn("looked");
            table.dropColumn("recovery_sealed");
            table.dropColumn("recovery_key");
            table.dropColumn("recovery_made_at");
        });
        builder.alterTable("instance_volumes", table -> table.dropColumn("split_kept_at"));
        for (String volumes : List.of("instance_volumes", "instance_template_volumes")) {
            builder.alterTable(volumes, table -> {
                table.dropColumn("app_deletes");
                table.dropColumn("changing");
                table.dropColumn("left_out");
            });
        }
        for (String table : List.of("ssh_trap_tries", "ssh_trap_lines", "ssh_trap_visits", "ssh_traps")) {
            builder.dropTable(table);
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
