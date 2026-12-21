package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.generation.StoredGenerations;
import be.elevenways.zenit.common.orm.migration.ForeignKeyAction;
import be.elevenways.zenit.common.orm.migration.M001_ZenitBaseline;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M026_GuestAndNetworkNames, which a deploy publishes.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane adds its own block at the end of up() and its undo as the
 * first block of down(), kept separable, an added table or column only.
 * How fast a machine is (lane hh-bh1, 2026-12-15, board FO178): speed_runs, one row per measurement of a machine
 * (by its key), holding from its start who follows it (the follower token, whose lease says whether that follower
 * lives), what finds and judges it later (the tested folder, the result path, the program's process) and, once it
 * ended, its result file and the summary the Speed tab reads; and speed_weekly, a server's weekly time, one row per
 * server, CASCADE with it. Two new tables, so no stored row changes; down() drops both first.
 * A disk pool's type (lane hh-pool, 2026-12-15, design D1 module 1): disk_pools.type, the token of its type, every
 * existing row a RAID 6 pool through the column's default; an added column only, so down() drops it first.
 * A pool of drives as they are (lane hh-pool, 2026-12-15, design D1 module 2): disk_pool_members, the drives of such a
 * pool (gone with their pool), a shared kind born here; disk_pools.conflicts, the paths on two of its drives with
 * other content; shared_folders.inner_groups, the further groups a folder made from such a pool's drives keeps. A new
 * table and two nullable columns, so no stored row changes; down() drops them first. A drive of such a pool lost while
 * the pool was open (lane hh-pool, 2026-12-15, wave P2b): disk_pool_members.lost_at, in the table this migration makes.
 * A server serving its shared folders to computers (lane hh-smb, 2026-12-15, wave S3a): servers.serves_folders, the
 * switch, false for every existing row through the column's default; an added column only, so down() drops it first.
 * A server keeping its own changing address current (lane hh-ddns, 2026-12-15, wave DD1): dynamic_dns_names, the
 * names a server reports its address for (gone with their server), a shared kind born here. A new table, so no stored
 * row changes; down() drops it first.
 * A member of a pool of drives as they are whose folders lie outside the pool's own (lane hh-gw, 2026-12-16, wave
 * P2d): disk_pool_members.outside, how many lay at its root when it was last read; a nullable column only, so down()
 * drops it first.
 * A dynamic DNS name that reports by its own update address (lane hh-gw, 2026-12-16, wave DD2): dynamic_dns_names.way,
 * how a name reports, every existing row dyndns2 through the column's default, and last_answer lengthened to 255 for
 * an answer in a service's own words; in the table this migration makes, so down() changes nothing more.
 * Where a network leaving through an app asks other names (lane hh-pool, 2026-12-16, wave G3): networks.resolvers, the
 * addresses its way out asks through the gateway app, null for the default; an added nullable column, so no stored row
 * changes; down() drops it first.
 * A shared folder's Repair access (lane hh-gw, 2026-12-16, wave RA1): shared_folders.access_repair, the last repair's
 * state, and access_repaired_at, when it ended; two nullable columns only, so down() drops them first.
 * Who an app's folder is given to (lane hh-pool, 2026-12-16, wave I1a): instance_volumes.owner_uid and owner_gid, null
 * for a folder left as made; two added nullable columns, so no stored row changes; down() drops them first.
 * What a shared folder holds and the switch of a server's SFTP (lane hh-screens, 2026-12-16, wave S3e):
 * shared_folders.used_bytes, its last measure, and servers.serves_sftp, the local server's switch, null until an
 * administrator first moves it; two nullable columns only, so down() drops them first.
 * The checks of a pool of drives as they are (lane hh-gw, 2026-12-16, wave P4): disk_pool_members.check_state,
 * check_started_at, check_percent, check_found, errors_counted and errors_read, where each drive's check stands, what
 * its last one found and its counters then and now; six nullable columns only, so down() drops them first.
 * A shared folder keeping its own access (lane hh-gw, 2026-12-16, wave NA1): shared_folders.keeps_access, the switch,
 * true for every existing row through the column's default, and access_kept, how it keeps it; two added columns only,
 * so down() drops them first.
 * A drive taken out of use (lane hh-drive, 2026-12-16, wave DS1): server_drives.out_of_use_since, stopped_at,
 * woken_count and woken_at, the operator's state of a drive and what Hohenheim last found of its motor; four nullable
 * columns only, so down() drops them first.
 * A folder that is not kept (lane hh-screens, 2026-12-16, wave V1): instance_volumes.kept, true for every existing
 * row through the column's default; an added column only, so down() drops it first.
 * A graphics card several apps use (lane hh-drive, 2026-12-17, wave GP1): instance_devices.computes, whether a shared
 * card's holder is also given the door to computing, false for every existing row through the column's default; an
 * added column only, so down() drops it first.
 * A release's copy of an app's kept folders as a way back (lane hh-drive, 2026-12-17, wave RS1):
 * instance_snapshots.before_release, whether Hohenheim made the snapshot just before a release, false for every
 * existing row through the column's default, and release_operation_id, the release it was made before; two added
 * columns only, so down() drops them first.
 * A release refused before it stops anything (lane hh-gw, 2026-12-17, wave PF1): release_operations.failure_words, the
 * failure in words that name no server, null for every existing row; an added column only, so down() drops it first.
 * A new app restored from a backup that waits for its database (lane hh-drive, 2026-12-17, wave RB2):
 * instances.restore_waits, what it waits for before its first start, null for every existing row; an added column
 * only, so down() drops it first.
 * A Borg repository as a storage (lane hh-gw, 2026-12-17, Borg module 1): backup_targets.repository, what Hohenheim
 * read of the repository a storage names (its id and mode), null for every other storage; and
 * controller_identity.next_repository_key, the key pair the next Borg storage is added with, encrypted, null until
 * first asked; and controller_identity.next_repository_passphrases, the passphrases of repositories Hohenheim created
 * before a storage held them, encrypted, null while none. Three nullable columns only, so down() drops them first.
 * Where a dumped database lived (lane hh-drive, 2026-12-17, wave LE9): database_dumps.database_server_id, the database
 * server it lived on, null for every existing row; an added nullable column only, so down() drops it first.
 * A database dump in a Borg repository (lane hh-screens, 2026-12-17, Borg module 5): database_dumps.summary, what the
 * archive carries beside the row (its id, what it added, whether it was found), null for every existing row; an added
 * nullable column only, so down() drops it first.
 * A backup's stop that owes its app the start (lane hh-gw, 2026-12-17, wave BG2d): instances.capture_restart,
 * whether a capture stopped the running app and has not tried its start yet, false for every existing row through the
 * column's default; an added column only, so down() drops it first.
 * A backup that is overdue told once, and an app a person said needs no backup (lane hh-drive, 2026-12-17, Borg
 * module 6): instances.backup_overdue_at and managed_databases.backup_overdue_at, when the overdue alert was told,
 * null for every existing row; instances.backup_not_needed, false for every existing row through the column's
 * default. Three added columns only, so down() drops them first.
 * A way out through an app that passes nothing (lane hh-pool, 2026-12-19, wave WO1): networks.way_out_restarts, the
 * switch of its automatic restart, true for every existing row through the column's default, and way_out_unanswered,
 * way_out_unanswered_since, way_out_restarted_at and way_out_told_at, what WayOutWatch established, null for every
 * existing row. Five added columns only, so down() drops them first.
 * The folders of deleted sites their storage still holds (lane hh-screens, 2026-12-20): servers.left_site_files, the
 * folders kept on this installation's own server, null for every existing row; an added nullable column only, so
 * down() drops it first.
 *
 * AIDEV-NOTE: what a rollback does with it, as tools/deploy-host.sh does it: --rollback puts back the older jar and
 * settings, and the database copy taken at the deploy's swap (hohenheim.db.at-swap) only where the deploy it undoes
 * reached that swap, and only for the SQLite control database the tool handles; the newer database is kept beside it,
 * never deleted. Where the copy is put back, the older build boots on the schema it knew and these tables, with every
 * run since the swap, stay in that newer database. Started on a database that records this migration, an older build
 * refuses to boot (database.migration_integrity=fail, the default), as it does for every migration it does not know.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M027_SpeedMeasurements extends HohenheimMigration {

    public M027_SpeedMeasurements() {
        // Not in one transaction and after core's baseline, as a shared kind's birth step asks (StoredGenerations):
        // disk_pool_members is a shared kind born here.
        super("2026_12_15_000001", "speed_measurements", false);
        dependsOn(M001_ZenitBaseline.class);
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // How fast a machine is (lane hh-bh1, 2026-12-15).
        builder.createTable("speed_runs", table -> {
            table.id();
            table.addColumn("machine", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("computer", ColumnType.STRING, column -> column.nullable(true).maxLength(100));
            table.addColumn("trigger", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("asked_by", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("without_disk", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addColumn("host_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("follower", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("started_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("ended_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("outcome", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("reason", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("folder", ColumnType.STRING, column -> column.nullable(true).maxLength(1024));
            table.addColumn("result_path", ColumnType.STRING, column -> column.nullable(true).maxLength(1024));
            table.addColumn("pid", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("progress", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("refusal", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("archive", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("summary", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("result", ColumnType.TEXT, column -> column.nullable(true));
            table.timestamps();
            table.addIndex("speed_runs_machine_started", List.of("machine", "started_at"));
            table.addIndex("speed_runs_outcome", List.of("outcome"));
        });
        builder.createTable("speed_weekly", table -> {
            table.id();
            table.addColumn("host_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("servers", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("weekday", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("hour", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("minute", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("set_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.addColumn("set_by", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.timestamps();
            table.unique("speed_weekly_host_id_unique", List.of("host_id"));
        });
        // A disk pool's type (lane hh-pool, 2026-12-15).
        builder.alterTable("disk_pools", table -> table.addColumn("type", ColumnType.STRING,
            column -> column.nullable(true).maxLength(32).defaultValue("raid6")));
        // A pool of drives as they are (lane hh-pool, 2026-12-15).
        builder.createTable("disk_pool_members", table -> {
            table.id();
            table.addColumn("pool_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("disk_pools", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("number", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("serial", ColumnType.STRING, column -> column.nullable(false).maxLength(128));
            table.addColumn("partition_number", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("fs_uuid", ColumnType.STRING, column -> column.nullable(false).maxLength(36));
            table.addColumn("label", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("state", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("size_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("used_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("loose", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("away_since", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("left_out_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("back_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("checked_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("lost_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.timestamps();
            table.unique("disk_pool_members_number", List.of("pool_id", "number"));
        });
        StoredGenerations.birthStep(builder, "hohenheim:disk_pool_member");
        builder.alterTable("disk_pools", table -> table.addColumn("conflicts", ColumnType.LONG,
            column -> column.nullable(true)));
        builder.alterTable("shared_folders", table -> table.addColumn("inner_groups", ColumnType.TEXT,
            column -> column.nullable(true)));
        // A server serving its shared folders to computers (lane hh-smb, 2026-12-15).
        builder.alterTable("servers", table -> table.addColumn("serves_folders", ColumnType.BOOLEAN,
            column -> column.nullable(false).defaultValue(false)));
        // A server keeping its own changing address current (lane hh-ddns, 2026-12-15).
        builder.createTable("dynamic_dns_names", table -> {
            table.id();
            table.addColumn("server_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("servers", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("hostname", ColumnType.STRING, column -> column.nullable(false).maxLength(253));
            table.addColumn("record_type", ColumnType.STRING,
                column -> column.nullable(false).maxLength(8).defaultValue("A"));
            table.addColumn("way", ColumnType.STRING,
                column -> column.nullable(false).maxLength(64).defaultValue("hohenheim:dyndns2"));
            table.addColumn("update_url", ColumnType.STRING, column -> column.nullable(false).maxLength(1024));
            table.addColumn("username", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("token", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("last_answer", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("answered_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("confirmed_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("unconfirmed_since", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("failure", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("attempts", ColumnType.INTEGER, column -> column.nullable(false).defaultValue(0));
            table.addColumn("next_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.timestamps();
            table.unique("dynamic_dns_names_server_name_type", List.of("server_id", "hostname", "record_type"));
        });
        StoredGenerations.birthStep(builder, "hohenheim:dynamic_dns_name");
        // A member whose folders lie outside the pool's own (lane hh-gw, 2026-12-16).
        builder.alterTable("disk_pool_members", table -> table.addColumn("outside", ColumnType.INTEGER,
            column -> column.nullable(true)));
        // Where a network leaving through an app asks other names (lane hh-pool, 2026-12-16).
        builder.alterTable("networks", table -> table.addColumn("resolvers", ColumnType.STRING,
            column -> column.nullable(true).maxLength(512)));
        // A shared folder's Repair access (lane hh-gw, 2026-12-16).
        builder.alterTable("shared_folders", table -> {
            table.addColumn("access_repair", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("access_repaired_at", ColumnType.DATETIME, column -> column.nullable(true));
        });
        // Who an app's folder is given to (lane hh-pool, 2026-12-16, wave I1a).
        builder.alterTable("instance_volumes", table -> {
            table.addColumn("owner_uid", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("owner_gid", ColumnType.INTEGER, column -> column.nullable(true));
        });
        // What a shared folder holds and a server's SFTP switch (lane hh-screens, 2026-12-16).
        builder.alterTable("shared_folders", table -> table.addColumn("used_bytes", ColumnType.LONG,
            column -> column.nullable(true)));
        builder.alterTable("servers", table -> table.addColumn("serves_sftp", ColumnType.BOOLEAN,
            column -> column.nullable(true)));
        // The checks of a pool of drives as they are (lane hh-gw, 2026-12-16, wave P4).
        builder.alterTable("disk_pool_members", table -> {
            table.addColumn("check_state", ColumnType.STRING, column -> column.nullable(true).maxLength(16));
            table.addColumn("check_started_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("check_percent", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("check_found", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("errors_counted", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("errors_read", ColumnType.LONG, column -> column.nullable(true));
        });
        // A shared folder keeping its own access (lane hh-gw, 2026-12-16, wave NA1).
        builder.alterTable("shared_folders", table -> {
            table.addColumn("keeps_access", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(true));
            table.addColumn("access_kept", ColumnType.TEXT, column -> column.nullable(true));
        });
        // A drive taken out of use (lane hh-drive, 2026-12-16, wave DS1).
        builder.alterTable("server_drives", table -> {
            table.addColumn("out_of_use_since", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("stopped_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("woken_count", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("woken_at", ColumnType.DATETIME, column -> column.nullable(true));
        });
        // The name of the network a routed local network keeps in the VPN (lane hh-screens, 2026-12-16, wave LE3).
        builder.alterTable("vpn_connections", table -> table.addColumn("lan_name", ColumnType.STRING,
            column -> column.nullable(true).maxLength(255)));
        // A folder that is not kept (lane hh-screens, 2026-12-16, wave V1).
        builder.alterTable("instance_volumes", table -> table.addColumn("kept", ColumnType.BOOLEAN,
            column -> column.nullable(false).defaultValue(true)));
        // A graphics card several apps use (lane hh-drive, 2026-12-17, wave GP1).
        builder.alterTable("instance_devices", table -> table.addColumn("computes", ColumnType.BOOLEAN,
            column -> column.nullable(false).defaultValue(false)));
        // A release's copy of an app's kept folders as a way back (lane hh-drive, 2026-12-17, wave RS1).
        builder.alterTable("instance_snapshots", table -> {
            table.addColumn("before_release", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addColumn("release_operation_id", ColumnType.INTEGER, column -> column.nullable(true));
        });
        // A release refused before it stops anything (lane hh-gw, 2026-12-17, wave PF1).
        builder.alterTable("release_operations", table -> table.addColumn("failure_words", ColumnType.TEXT,
            column -> column.nullable(true)));
        // A new app restored from a backup that waits for its database (lane hh-drive, 2026-12-17, wave RB2).
        builder.alterTable("instances", table -> table.addColumn("restore_waits", ColumnType.TEXT,
            column -> column.nullable(true)));
        // A Borg repository as a storage (lane hh-gw, 2026-12-17, Borg module 1).
        builder.alterTable("backup_targets", table -> table.addColumn("repository", ColumnType.TEXT,
            column -> column.nullable(true)));
        builder.alterTable("controller_identity", table -> table.addColumn("next_repository_key", ColumnType.TEXT,
            column -> column.nullable(true)));
        builder.alterTable("controller_identity", table -> table.addColumn("next_repository_passphrases",
            ColumnType.TEXT, column -> column.nullable(true)));
        // Where a dumped database lived (lane hh-drive, 2026-12-17, wave LE9).
        builder.alterTable("database_dumps", table -> table.addColumn("database_server_id", ColumnType.INTEGER,
            column -> column.nullable(true)));
        // A database dump in a Borg repository (lane hh-screens, 2026-12-17, Borg module 5).
        builder.alterTable("database_dumps", table -> table.addColumn("summary", ColumnType.TEXT,
            column -> column.nullable(true)));
        // A backup's stop that owes its app the start (lane hh-gw, 2026-12-17, wave BG2d).
        builder.alterTable("instances", table -> table.addColumn("capture_restart", ColumnType.BOOLEAN,
            column -> column.nullable(false).defaultValue(false)));
        // A backup that is overdue told once, and an app that needs no backup (lane hh-drive, 2026-12-17, Borg 6).
        builder.alterTable("instances", table -> {
            table.addColumn("backup_overdue_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("backup_not_needed", ColumnType.BOOLEAN,
                column -> column.nullable(false).defaultValue(false));
        });
        builder.alterTable("managed_databases", table -> table.addColumn("backup_overdue_at", ColumnType.DATETIME,
            column -> column.nullable(true)));
        // A way out through an app that passes nothing (lane hh-pool, 2026-12-19, wave WO1).
        builder.alterTable("networks", table -> {
            table.addColumn("way_out_restarts", ColumnType.BOOLEAN,
                column -> column.nullable(false).defaultValue(true));
            table.addColumn("way_out_unanswered", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("way_out_unanswered_since", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("way_out_restarted_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("way_out_told_at", ColumnType.DATETIME, column -> column.nullable(true));
        });
        // The folders of deleted sites their storage still holds (lane hh-screens, 2026-12-20).
        builder.alterTable("servers", table -> table.addColumn("left_site_files", ColumnType.TEXT,
            column -> column.nullable(true)));
        // A build's measured memory peak beside its disk peak (lane hh-gw, 2026-12-21).
        builder.alterTable("build_operations", table -> table.addColumn("peak_memory_bytes", ColumnType.LONG,
            column -> column.nullable(true)));
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // A build's measured memory peak beside its disk peak (lane hh-gw, 2026-12-21).
        builder.alterTable("build_operations", table -> table.dropColumn("peak_memory_bytes"));
        // The folders of deleted sites their storage still holds (lane hh-screens, 2026-12-20).
        builder.alterTable("servers", table -> table.dropColumn("left_site_files"));
        // A way out through an app that passes nothing (lane hh-pool, 2026-12-19, wave WO1).
        builder.alterTable("networks", table -> {
            table.dropColumn("way_out_told_at");
            table.dropColumn("way_out_restarted_at");
            table.dropColumn("way_out_unanswered_since");
            table.dropColumn("way_out_unanswered");
            table.dropColumn("way_out_restarts");
        });
        // A backup that is overdue told once, and an app that needs no backup (lane hh-drive, 2026-12-17, Borg 6).
        builder.alterTable("managed_databases", table -> table.dropColumn("backup_overdue_at"));
        builder.alterTable("instances", table -> {
            table.dropColumn("backup_not_needed");
            table.dropColumn("backup_overdue_at");
        });
        // A backup's stop that owes its app the start (lane hh-gw, 2026-12-17, wave BG2d).
        builder.alterTable("instances", table -> table.dropColumn("capture_restart"));
        // A database dump in a Borg repository (lane hh-screens, 2026-12-17, Borg module 5).
        builder.alterTable("database_dumps", table -> table.dropColumn("summary"));
        // Where a dumped database lived (lane hh-drive, 2026-12-17, wave LE9).
        builder.alterTable("database_dumps", table -> table.dropColumn("database_server_id"));
        // A Borg repository as a storage (lane hh-gw, 2026-12-17, Borg module 1).
        builder.alterTable("controller_identity", table -> table.dropColumn("next_repository_passphrases"));
        builder.alterTable("controller_identity", table -> table.dropColumn("next_repository_key"));
        builder.alterTable("backup_targets", table -> table.dropColumn("repository"));
        // A new app restored from a backup that waits for its database (lane hh-drive, 2026-12-17, wave RB2).
        builder.alterTable("instances", table -> table.dropColumn("restore_waits"));
        // A release refused before it stops anything (lane hh-gw, 2026-12-17, wave PF1).
        builder.alterTable("release_operations", table -> table.dropColumn("failure_words"));
        // A release's copy of an app's kept folders as a way back (lane hh-drive, 2026-12-17, wave RS1).
        builder.alterTable("instance_snapshots", table -> {
            table.dropColumn("release_operation_id");
            table.dropColumn("before_release");
        });
        // A graphics card several apps use (lane hh-drive, 2026-12-17, wave GP1).
        builder.alterTable("instance_devices", table -> table.dropColumn("computes"));
        // A folder that is not kept (lane hh-screens, 2026-12-16, wave V1).
        builder.alterTable("instance_volumes", table -> table.dropColumn("kept"));
        // The name of the network a routed local network keeps in the VPN (lane hh-screens, 2026-12-16, wave LE3).
        builder.alterTable("vpn_connections", table -> table.dropColumn("lan_name"));
        // A drive taken out of use (lane hh-drive, 2026-12-16, wave DS1).
        builder.alterTable("server_drives", table -> {
            table.dropColumn("woken_at");
            table.dropColumn("woken_count");
            table.dropColumn("stopped_at");
            table.dropColumn("out_of_use_since");
        });
        // A shared folder keeping its own access (lane hh-gw, 2026-12-16, wave NA1).
        builder.alterTable("shared_folders", table -> {
            table.dropColumn("access_kept");
            table.dropColumn("keeps_access");
        });
        // The checks of a pool of drives as they are (lane hh-gw, 2026-12-16, wave P4).
        builder.alterTable("disk_pool_members", table -> {
            table.dropColumn("errors_read");
            table.dropColumn("errors_counted");
            table.dropColumn("check_found");
            table.dropColumn("check_percent");
            table.dropColumn("check_started_at");
            table.dropColumn("check_state");
        });
        // What a shared folder holds and a server's SFTP switch (lane hh-screens, 2026-12-16).
        builder.alterTable("servers", table -> table.dropColumn("serves_sftp"));
        builder.alterTable("shared_folders", table -> table.dropColumn("used_bytes"));
        // Who an app's folder is given to (lane hh-pool, 2026-12-16, wave I1a).
        builder.alterTable("instance_volumes", table -> {
            table.dropColumn("owner_gid");
            table.dropColumn("owner_uid");
        });
        // A shared folder's Repair access (lane hh-gw, 2026-12-16).
        builder.alterTable("shared_folders", table -> {
            table.dropColumn("access_repaired_at");
            table.dropColumn("access_repair");
        });
        // Where a network leaving through an app asks other names (lane hh-pool, 2026-12-16).
        builder.alterTable("networks", table -> table.dropColumn("resolvers"));
        // A member whose folders lie outside the pool's own (lane hh-gw, 2026-12-16).
        builder.alterTable("disk_pool_members", table -> table.dropColumn("outside"));
        // A server keeping its own changing address current (lane hh-ddns, 2026-12-15).
        StoredGenerations.unbirthStep(builder, "hohenheim:dynamic_dns_name");
        builder.dropTable("dynamic_dns_names");
        // A server serving its shared folders to computers (lane hh-smb, 2026-12-15).
        builder.alterTable("servers", table -> table.dropColumn("serves_folders"));
        // A pool of drives as they are (lane hh-pool, 2026-12-15).
        builder.alterTable("shared_folders", table -> table.dropColumn("inner_groups"));
        builder.alterTable("disk_pools", table -> table.dropColumn("conflicts"));
        StoredGenerations.unbirthStep(builder, "hohenheim:disk_pool_member");
        builder.dropTable("disk_pool_members");
        // A disk pool's type (lane hh-pool, 2026-12-15).
        builder.alterTable("disk_pools", table -> table.dropColumn("type"));
        // How fast a machine is (lane hh-bh1, 2026-12-15).
        builder.dropTable("speed_weekly");
        builder.dropTable("speed_runs");
    }
}
