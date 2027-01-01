package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.generation.StoredGenerations;
import be.elevenways.zenit.common.orm.migration.M001_ZenitBaseline;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M034_KeptServers.
 *
 * AIDEV-NOTE: PUBLISHED (the live servers applied it on 2027-01-01): never edited again, its comments aside; a later
 * schema change is a new migration.
 *
 * Backups of other computers (lane hh-backup, 2026-12-31): whether a server takes them, off on every server there is,
 * and on which storage area; what is known of each place and what was seen of each connection; the one drive of a pool
 * a folder stands on.
 *
 * Files backed up beside the archives (lane hh-small, 2026-12-31): the backups of static addresses' own files, the
 * folders of apps whose files never change, and the folders split off a volume.
 *
 * What is started after an SSH sign-in (lane hh-trap, 2026-12-31): who signed in over SSH, what was started after it, and
 * how far each server's recording has come.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M035_BackupPlaces extends HohenheimMigration {

    /** The kind as it stood when this migration was written, whatever its model is called later. */
    private static final String SITE_FILE_BACKUP = "hohenheim:site_file_backup";

    public M035_BackupPlaces() {
        // Not in one transaction and after core's baseline, as a shared kind's birth step asks (StoredGenerations).
        super("2026_12_31_000001", "backup_places", false);
        dependsOn(M001_ZenitBaseline.class);
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Backups of other computers (lane hh-backup, 2026-12-31).
        builder.alterTable("servers", table -> {
            table.addColumn("takes_backups", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addColumn("backups_area", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
        });
        builder.alterTable("instance_volumes",
            table -> table.addColumn("pool_member_id", ColumnType.INTEGER, column -> column.nullable(true)));
        builder.createTable("backup_places", table -> {
            table.id();
            table.addColumn("instance_id", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("repository_id", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("held_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("last_backup_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("tells", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addColumn("opened_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("care_due_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("check_since", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("checked_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("damaged_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("silent_told_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("full_told", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("removed_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("removed_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("removed_of", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("removed_from", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("put_back_to", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("forget_word", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.unique("backup_places_instance_unique", List.of("instance_id"));
        });
        builder.createTable("backup_place_copies", table -> {
            table.id();
            table.addColumn("instance_id", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("taken_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("held_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("freed_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addIndex("backup_place_copies_instance_index", List.of("instance_id"));
        });
        builder.createTable("backup_place_keys", table -> {
            table.id();
            table.addColumn("instance_id", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("fingerprint", ColumnType.STRING, column -> column.nullable(false).maxLength(128));
            table.addColumn("created_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("files_until", ColumnType.DATETIME, column -> column.nullable(true));
            table.unique("backup_place_keys_fingerprint_unique", List.of("fingerprint"));
        });
        builder.createTable("backup_connections", table -> {
            table.id();
            table.addColumn("instance_id", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("outcome", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("began_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("ended_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("exit_code", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("held_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("added_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("told", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("told_files", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("told_removed", ColumnType.INTEGER, column -> column.nullable(true));
            table.addIndex("backup_connections_instance_index", List.of("instance_id", "began_at"));
        });
        builder.createTable("backup_connect_links", table -> {
            table.id();
            table.addColumn("instance_id", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("code", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("code_hash", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("claim_hash", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("made_by", ColumnType.UUID, column -> column.nullable(false));
            table.addColumn("made_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("expires_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("opened_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("opened_from", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("key_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("saved_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("only_files", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addIndex("backup_connect_links_instance_index", List.of("instance_id"));
            table.unique("backup_connect_links_code_unique", List.of("code_hash"));
        });
        // Files backed up beside the archives (lane hh-small, 2026-12-31).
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
        builder.alterTable("instance_template_volumes", table ->
            table.addColumn("write_once", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false)));
        builder.createTable("folder_splits", table -> {
            table.id();
            table.addColumn("instance_id", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("name", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("from_name", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("below", ColumnType.STRING, column -> column.nullable(false).maxLength(1000));
            table.addColumn("area_root", ColumnType.STRING, column -> column.nullable(true).maxLength(1000));
            table.addColumn("used", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addColumn("serves_since", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("files", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("bytes", ColumnType.LONG, column -> column.nullable(true));
            table.timestamps();
            table.addIndex("folder_splits_instance_id_index", List.of("instance_id"));
        });
        StoredGenerations.birthStep(builder, SITE_FILE_BACKUP);
        // What is started after an SSH sign-in (lane hh-trap, 2026-12-31).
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
        // What is started after an SSH sign-in (lane hh-trap, 2026-12-31).
        builder.dropTable("ssh_recorders");
        builder.dropTable("ssh_programs");
        builder.dropTable("ssh_sign_ins");
        // Files backed up beside the archives (lane hh-small, 2026-12-31).
        StoredGenerations.unbirthStep(builder, SITE_FILE_BACKUP);
        builder.dropTable("folder_splits");
        builder.alterTable("instance_template_volumes", table -> table.dropColumn("write_once"));
        builder.alterTable("instance_volumes", table -> table.dropColumn("write_once"));
        builder.dropTable("site_file_backups");
        builder.alterTable("sites", table -> table.dropColumn("files_backup_overdue_at"));
        // Backups of other computers (lane hh-backup, 2026-12-31).
        builder.dropTable("backup_connect_links");
        builder.dropTable("backup_connections");
        builder.dropTable("backup_place_keys");
        builder.dropTable("backup_place_copies");
        builder.dropTable("backup_places");
        builder.alterTable("instance_volumes", table -> table.dropColumn("pool_member_id"));
        builder.alterTable("servers", table -> {
            table.dropColumn("backups_area");
            table.dropColumn("takes_backups");
        });
    }
}
