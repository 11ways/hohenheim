package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Who signed in over SSH, what was started after it, and how far each server's recording has come.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M037_SshRecordings extends HohenheimMigration {

    public M037_SshRecordings() {
        super("2027_01_02_000001", "ssh_recordings");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        builder.createTable("ssh_sign_ins", table -> {
            table.addColumn("id", ColumnType.UUID, column -> column.primaryKey());
            table.addColumn("server_id", ColumnType.UUID, column -> column.nullable(true));
            table.addColumn("seq", ColumnType.LONG, column -> column.nullable(false));
            table.addColumn("account", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("way", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("key_name", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("news", ColumnType.STRING, column -> column.nullable(false).maxLength(64).defaultValue(""));
            table.addColumn("session", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("process", ColumnType.LONG, column -> column.nullable(false).defaultValue(0));
            table.addColumn("recorded", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addColumn("times", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(1));
            table.addColumn("signed_in_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("last_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("ended_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("started", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("files", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("not_kept", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addIndex("ssh_sign_ins_signed_in_at_index", List.of("signed_in_at"));
            table.addIndex("ssh_sign_ins_seq_index", List.of("server_id", "seq"));
        });
        builder.createTable("ssh_programs", table -> {
            table.addColumn("id", ColumnType.UUID, column -> column.primaryKey());
            table.addColumn("server_id", ColumnType.UUID, column -> column.nullable(true));
            table.addColumn("sign_in_id", ColumnType.UUID, column -> column.nullable(false));
            table.addColumn("seq", ColumnType.LONG, column -> column.nullable(false));
            table.addColumn("kind", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("ran_as", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("command", ColumnType.TEXT, column -> column.nullable(false));
            table.addColumn("digest", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("times", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(1));
            table.addColumn("first_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("last_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addIndex("ssh_programs_sign_in_index", List.of("sign_in_id", "digest"));
            table.addIndex("ssh_programs_seq_index", List.of("server_id", "seq"));
            table.addIndex("ssh_programs_last_at_index", List.of("last_at"));
        });
        builder.createTable("ssh_recorders", table -> {
            table.addColumn("id", ColumnType.UUID, column -> column.primaryKey());
            table.addColumn("server_id", ColumnType.UUID, column -> column.nullable(true));
            table.addColumn("state", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("read_to", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("logged_to", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("have", ColumnType.LONG, column -> column.nullable(false).defaultValue(0));
            table.addColumn("dropped", ColumnType.LONG, column -> column.nullable(false).defaultValue(0));
            table.addColumn("heard_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("told", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("kept_on", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        builder.dropTable("ssh_recorders");
        builder.dropTable("ssh_programs");
        builder.dropTable("ssh_sign_ins");
    }
}
