package be.elevenways.hohenheim.migration;

import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.generation.StoredGenerations;
import be.elevenways.zenit.common.orm.migration.ForeignKeyAction;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.migration.FrozenModel;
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
 * Checks from outside (2026-12-04, K4): the things a person watches that are no site (watched_things), and
 * site_outages becomes the history of outages: a row per open watch (open_key, unique among open rows, null on a
 * closed one) and one closed row per told outage (ended_at), with the family, reason, detail and askers it was told
 * with, the reminder's once-only stamp and a report-in thing's last report; site_id turns nullable (a watched thing's
 * rows name none) and loses its uniqueness (a site keeps its closed outages). Every existing row is an open inside
 * reading and gets its key in a data step. A linked master keeps the watched things, so their generation is born here
 * too. Its down() deletes the closed
 * rows and those of watched things first, so site_id can be required and unique again, then undoes the rest in
 * reverse. The disk pools of a server (lane px-pool, wave N2a, 2026-12-04): a drive row says whether root allowed a
 * pool to erase it and its role in one (three nullable columns of server_drives); a server's pools (disk_pools,
 * unique per server and name, gone with their server) and their parts (disk_pool_parts, gone with their pool), both
 * shared kinds born here, and an operation's journal (disk_pool_journals, one per pool at most); down() undoes them
 * first.
 * A Git connection held where it is used (lane px-git, 2026-12-04): git_providers.home_token and home_name name the
 * home of a copy, two nullable columns, so every stored connection stays its server's own, and down() drops them
 * first of all. A connection's home names the servers it handed a copy to (held_by), and a copy notes the arrival
 * whose landing made it (landed_with) until that landing ended, so a take-back removes only what it made.
 * The slow limit of an own address (lane px-checks, wave K6, 2026-12-04): site_domains.slow_millis, one nullable
 * column (none is 500 ms); down() drops it before the Git connection's columns.
 * A disk pool lives (lane px-pool, wave N3, 2026-12-04): a pool's health (disk_pools.health) and per part the UUID its
 * array is made with and what the last look found of its members (disk_pool_parts.array_uuid, member_state), three
 * nullable columns added after the pool's tables were born; down() drops them before everything else.
 * What a copy holds of its home's connection (lane px-git, C1d, 2026-12-04): the home's version of it
 * (git_providers.home_version) and when its home answered it deleted it (home_deleted_at), two nullable columns.
 * Where a stack comes back after its server started (lane px-guest2, 2026-12-05): stacks.start_order and
 * start_wait_seconds, two nullable columns, so every stored stack keeps coming back as before; down() drops them first.
 * A pool's spare reserve (lane px-pool2, wave N4, 2026-12-05): whether it keeps one and what it lacks
 * (disk_pools.reserve, reserve_missing), where its watcher stopped reading the kernel's log (log_cursor), the blocks
 * it mended or found damaged lately (damage) and when its scrub and each part's array check last started
 * (scrubbed_at, disk_pool_parts.checked_at): six nullable columns; down() drops them first.
 * The one server a watched thing is asked from (lane px-checks2, wave K8, 2026-12-05): watched_things.asked_from, one
 * nullable column (none: every server that can); down() drops it first.
 * The unit a pool's drives are counted in (lane px-pool3, wave N6, 2026-12-05): disk_pools.unit_mib, one nullable
 * column (null: a GiB); a part's slice is kept in MiB (slice_lo_mib, slice_hi_mib) so a drill's smaller unit fits.
 * The configuration an app imported from a Proxmox backup carried (lane px-import2, wave C4, 2026-12-05):
 * instances.imported_config, one nullable column (null: no backup configuration), so every stored app stays as it
 * was; down() drops it first.
 * A device of the server given to an app (lane px-devices, wave P1, 2026-12-05): instance_devices.host_device names
 * the device a given row holds as the server's read prints it, one nullable column (null: the app's own disk, network
 * card or install media), so every stored device stays as it was; down() drops it right after the screen's.
 * What a server's own screen is chosen to show (lane px-screen, wave P3, 2026-12-05): servers.screen, one nullable
 * column (null: its console), so every stored server keeps showing its console; down() drops it before every other.
 * A run of ports held as one claim, and a certificate handed to an app (lane hh-v1, wave V1, 2026-12-06):
 * port_allocations.last_port, one nullable column (null: one port), so every stored claim stays the one port it held;
 * certificate_hand_overs, a new table (an app, a certificate of this server or none while it is ordered for it, the
 * name asked, the folder in the app, what a renewal does, when its files were last written, why and when its order or
 * last renewal failed), one per app and folder, gone with its app or its certificate. down() drops both right after
 * the networks.
 * A network of one's own (lane hh-net1, wave F4, 2026-12-06): networks (one server's, unique per server and name,
 * gone with its server) and network_members (an app's fixed address and name on one, unique per network and app and
 * per network and address, gone with its network), both shared kinds born here; dns_zones.inside_only marks the one
 * zone answered only on the inside listener, a column false for every stored zone; down() undoes them right after
 * the VPN connection.
 * The one VPN connection (lane hh-v3, wave V3, 2026-12-06): vpn_connections, a new table (the management address, the
 * access token encrypted, when it was set, when the VPN last answered and how many devices it knew, since when it
 * refuses the token or does not answer), a shared kind whose generation is born here; down() unbirths it and drops the
 * table before every other block.
 * Private names under a real zone (lane hh-v2, wave V2, 2026-12-06): dns_zones.private_names, the one label under a
 * zone where the private names live, null on every stored zone; vpn_connections.nameserver_group, the id of the group
 * Hohenheim made in the VPN, and linked_servers.vpn_dns, where a linked server answers its VPN devices, both null on
 * every stored row; down() drops all three before every other block.
 * Which declared port a claim is for (lane hh-p4, wave P4, 2026-12-06): port_allocations.port_name, the name of the
 * published port in its owner's settings, one nullable column (null: a claim no named port made, which a redeploy
 * matches by its shape as before); down() drops it before every other block.
 * The VPN told only when switched on (lane hh-v2b, wave V2b, 2026-12-06): vpn_connections.send_private_names, whether
 * the VPN's devices are sent to Hohenheim for the private names, false on every stored connection; down() drops it
 * before every other block.
 * The VPN's way in (lane hh-b1b, wave B1b, 2026-12-06): vpn_connections.open_networks, whether ticked networks are
 * opened to the VPN, false on every stored connection; networks.vpn_group, vpn_setup_key, vpn_network, vpn_resource,
 * vpn_router and vpn_nameserver_group, the ids NetBird gave what Hohenheim made for a network, null on every stored
 * row; down() drops all seven before every other block.
 * Shared folders (lane hh-sf1, wave SF1, 2026-12-06): shared_folders (one server's folder on one of its storage areas,
 * unique per server and name and per group number, gone with its server) and shared_folder_uses (an app's use of one,
 * where inside the app and whether it writes, unique per folder and app, gone with its folder or its app), two new
 * tables, so nothing stored changes; down() drops both before every other block.
 * A server routing its local network into the VPN (lane hh-vr1, wave VR1, 2026-12-06): vpn_connections.lan_server_id,
 * lan_ranges and lan_groups (the operator's choice, null on every stored connection: no server routes), and
 * lan_host_id, lan_left, lan_peer, lan_scoped, lan_group, lan_setup_key, lan_network, lan_router, lan_resources,
 * lan_policies, lan_trouble, lan_trouble_detail, lan_trouble_at, lan_failures, lan_left_trouble and
 * lan_left_trouble_at (what Hohenheim did on servers and made in the VPN for it, and what it met, all null); down()
 * drops all nineteen before every other block.
 * A shared folder taken away from a running app (lane hh-sf2, wave SF1, 2026-12-06): shared_folder_uses.taken_away_at,
 * when the folder was taken away from an app that still holds it until its next restart, null on every stored row;
 * down() drops it before every other block.
 * Kept image volumes are data everywhere (lane hh-sf2b, wave SF2e, 2026-12-06): instances.old_volumes, the old
 * anonymous volumes a remake kept rather than remove unread, and shared_folders.ledger_refusal, why the folder's
 * machine refused to enter it in its ledger with its own number; null on every stored row; down() drops both before
 * every other block.
 * A shared folder on another machine (lane hh-sfc, wave SFC, 2026-12-06): shared_folders.remote_kind, remote_address,
 * remote_path, remote_version, remote_options, remote_account, remote_password, remote_principal, remote_keytab,
 * remote_uid, host_user_tickets, away_since, remote_seen, remote_seen_at, remote_there_runs and remote_refusal, and
 * servers.kerberos_realm, kerberos_domain, kerberos_kdcs, kerberos_keytab and kerberos_taken_over, null on every
 * stored row, and group_id nullable, as such a folder has no group of its own; down() forgets the folders on other
 * machines, then drops those columns and makes group_id required again, before every other block.
 * A database on a network of its own (lane hh-dbn1, wave DBN1b, 2026-12-06): network_members.reached_over_vpn, whether
 * a database's engine is reached over the network's VPN way in, and network_members.confirmed_shared, whether its
 * operator confirmed a database server joins with every database on it, both false on every stored row; and
 * managed_databases.left_networks, the networks its engine left when it went to the trash, null on every stored row;
 * down() drops all three before every other block.
 * A shared folder's machine by name at an address (lane hh-sfcc, wave SFCc, 2026-12-06): shared_folders.remote_ip,
 * the address an NFS machine given by name is reached at, null on every stored row; down() drops it before every other
 * block.
 * How a variable reaches its app, and a folder Hohenheim alone writes (lane hh-kdc1, wave KDC1b, 2026-12-06):
 * instance_variables.delivery (null: the app's environment, as every stored variable), instance_volumes.managed and
 * instance_template_volumes.managed (null: a folder anyone with the files right writes); down() drops all three
 * before every other block.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M023_KeptDatabases extends HohenheimMigration {

    /** The watched things' kind, as its model id stands when this migration was written. */
    private static final String WATCHED_THING = "hohenheim:watched_thing";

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
            // AIDEV-NOTE: 255, not 64: the kernel's WWN of an NVMe drive spells its serial and model in hex
            // ("nvme.106b-<40 hex>-<40 hex>-00000001" is 88 characters, and may reach about 140). An install that
            // made the column at 64 is widened by the open migration's reconcile (a varchar only lengthened).
            table.addColumn("wwn", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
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
        // Checks from outside (2026-12-04, K4).
        builder.createTable("watched_things", table -> {
            table.addColumn("id", ColumnType.UUID, column -> column.primaryKey());
            table.addColumn("name", ColumnType.STRING, column -> column.nullable(true).maxLength(100));
            table.addColumn("kind", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(true).maxLength(2048));
            table.addColumn("port", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("expected_status", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("word", ColumnType.STRING, column -> column.nullable(true).maxLength(200));
            table.addColumn("method", ColumnType.STRING, column -> column.nullable(true).maxLength(8));
            table.addColumn("header_name", ColumnType.STRING, column -> column.nullable(true).maxLength(100));
            table.addColumn("header_value", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("slow_millis", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("expected_address", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("rhythm_minutes", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("report_digest", ColumnType.STRING, column -> column.nullable(true).maxLength(128));
            table.addColumn("enabled", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(true));
            table.addColumn("created_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("updated_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.unique("watched_things_report_digest_unique", List.of("report_digest"));
        });
        builder.alterTable("site_outages", table -> {
            table.dropIndex("site_outages_site_id_unique");
            table.changeColumn("site_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("open_key", ColumnType.STRING, column -> column.nullable(true).maxLength(2100));
            table.addColumn("watched_thing_id", ColumnType.UUID, column -> column.nullable(true));
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(true).maxLength(2048));
            table.addColumn("family", ColumnType.STRING, column -> column.nullable(true).maxLength(8));
            table.addColumn("reason", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("detail", ColumnType.STRING, column -> column.nullable(true).maxLength(512));
            table.addColumn("asked_by", ColumnType.STRING, column -> column.nullable(true).maxLength(512));
            table.addColumn("ended_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("reminded_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("reported_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.unique("site_outages_open_key_unique", List.of("open_key"));
            table.addIndex("site_outages_ended_at_index", List.of("ended_at"));
        });
        builder.resumableData("give every outage row the key of the open inside reading it is", "1",
            M023_KeptDatabases::keyOpenRows);
        StoredGenerations.birthStep(builder, WATCHED_THING);
        // The disk pools of a server, their parts and an operation's journal (lane px-pool, wave N2a, 2026-12-04).
        builder.alterTable("server_drives", table -> {
            table.addColumn("pool_allowed", ColumnType.BOOLEAN, column -> column.nullable(true));
            table.addColumn("pool_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("pool_role", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
        });
        builder.createTable("disk_pools", table -> {
            table.id();
            table.addColumn("server_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("servers", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("name", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("mount_point", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("state", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("planned_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("built_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("part_mib", ColumnType.LONG, column -> column.nullable(false));
            table.addColumn("journal_mib", ColumnType.LONG, column -> column.nullable(false));
            table.addColumn("read_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.timestamps();
            table.unique("disk_pools_name", List.of("server_id", "name"));
        });
        builder.createTable("disk_pool_parts", table -> {
            table.id();
            table.addColumn("pool_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("disk_pools", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("number", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("slice_lo_mib", ColumnType.LONG, column -> column.nullable(false));
            table.addColumn("slice_hi_mib", ColumnType.LONG, column -> column.nullable(false));
            table.addColumn("lo_mib", ColumnType.LONG, column -> column.nullable(false));
            table.addColumn("hi_mib", ColumnType.LONG, column -> column.nullable(false));
            table.addColumn("members", ColumnType.TEXT, column -> column.nullable(false));
            table.addColumn("built", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addColumn("journal_volume", ColumnType.STRING, column -> column.nullable(true).maxLength(128));
            table.addColumn("state", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("sync", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.timestamps();
            table.unique("disk_pool_parts_number", List.of("pool_id", "number"));
        });
        builder.createTable("disk_pool_journals", table -> {
            table.id();
            table.addColumn("pool_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("disk_pools", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("operation", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("phase", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("step", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("about", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("plan", ColumnType.TEXT, column -> column.nullable(false));
            table.addColumn("before", ColumnType.TEXT, column -> column.nullable(true));
            table.timestamps();
            table.unique("disk_pool_journals_pool", List.of("pool_id"));
        });
        StoredGenerations.birthStep(builder, "hohenheim:disk_pool");
        StoredGenerations.birthStep(builder, "hohenheim:disk_pool_part");
        // A Git connection is one thing of the whole cluster: a copy held where an app uses it names its home (C1).
        builder.alterTable("git_providers", table -> {
            table.addColumn("home_token", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("home_name", ColumnType.STRING, column -> column.nullable(true).maxLength(100));
            table.addColumn("held_by", ColumnType.JSON, column -> column.nullable(true));
            table.addColumn("landed_with", ColumnType.INTEGER, column -> column.nullable(true));
        });
        // The slow limit of an own address (lane px-checks, wave K6, 2026-12-04).
        builder.alterTable("site_domains", table -> table.addColumn("slow_millis", ColumnType.INTEGER,
            column -> column.nullable(true)));
        // A disk pool lives: its health, each part's array UUID and its members' state (lane px-pool, wave N3).
        builder.alterTable("disk_pools", table ->
            table.addColumn("health", ColumnType.STRING, column -> column.nullable(true).maxLength(32)));
        builder.alterTable("disk_pool_parts", table -> {
            table.addColumn("array_uuid", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("member_state", ColumnType.TEXT, column -> column.nullable(true));
        });
        // What a copy holds of its home's connection: its version, and when its home deleted it (C1d).
        builder.alterTable("git_providers", table -> {
            table.addColumn("home_version", ColumnType.STRING, column -> column.nullable(true).maxLength(128));
            table.addColumn("home_deleted_at", ColumnType.DATETIME, column -> column.nullable(true));
        });
        // Where a stack comes back after its server started (lane px-guest2, 2026-12-05).
        builder.alterTable("stacks", table -> {
            table.addColumn("start_order", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("start_wait_seconds", ColumnType.INTEGER, column -> column.nullable(true));
        });
        // A pool's spare reserve, the blocks its watcher mended or found damaged, and its checks (lane px-pool2, N4).
        builder.alterTable("disk_pools", table -> {
            table.addColumn("reserve", ColumnType.BOOLEAN, column -> column.nullable(true));
            table.addColumn("reserve_missing", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("log_cursor", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("damage", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("scrubbed_at", ColumnType.DATETIME, column -> column.nullable(true));
        });
        builder.alterTable("disk_pool_parts", table ->
            table.addColumn("checked_at", ColumnType.DATETIME, column -> column.nullable(true)));
        // The one server a watched thing is asked from (lane px-checks2, wave K8, 2026-12-05).
        builder.alterTable("watched_things", table -> table.addColumn("asked_from", ColumnType.STRING,
            column -> column.nullable(true).maxLength(100)));
        // The unit a pool's drives are counted in, smaller than a GiB only for a drill (lane px-pool3, N6).
        builder.alterTable("disk_pools", table -> table.addColumn("unit_mib", ColumnType.LONG,
            column -> column.nullable(true)));
        // The configuration an app imported from a Proxmox backup carried (lane px-import2, wave C4, 2026-12-05).
        builder.alterTable("instances", table -> table.addColumn("imported_config", ColumnType.TEXT,
            column -> column.nullable(true)));
        // A device of the server given to an app (lane px-devices, wave P1, 2026-12-05).
        builder.alterTable("instance_devices", table -> table.addColumn("host_device", ColumnType.STRING,
            column -> column.nullable(true).maxLength(255)));
        // What a server's own screen is chosen to show (lane px-screen, wave P3, 2026-12-05).
        builder.alterTable("servers", table -> table.addColumn("screen", ColumnType.TEXT,
            column -> column.nullable(true)));
        // A run of ports held as one claim, and a certificate handed to an app (lane hh-v1, wave V1, 2026-12-06).
        builder.alterTable("port_allocations", table -> table.addColumn("last_port", ColumnType.INTEGER,
            column -> column.nullable(true)));
        builder.createTable("certificate_hand_overs", table -> {
            table.id();
            table.addColumn("instance_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("instances", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("certificate_id", ColumnType.INTEGER,
                column -> column.nullable(true).references("certificates", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("name", ColumnType.STRING, column -> column.nullable(false).maxLength(253));
            table.addColumn("folder", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("on_renewal", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("written_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("renewal_error", ColumnType.STRING, column -> column.nullable(true).maxLength(1000));
            table.addColumn("renewal_failed_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.timestamps();
            table.unique("certificate_hand_overs_folder", List.of("instance_id", "folder"));
        });
        // A network of one's own and its apps, and the zone answered only inside (lane hh-net1, wave F4, 2026-12-06).
        builder.createTable("networks", table -> {
            table.id();
            table.addColumn("server_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("servers", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("name", ColumnType.STRING, column -> column.nullable(false).maxLength(100));
            table.addColumn("label", ColumnType.STRING, column -> column.nullable(false).maxLength(63));
            table.addColumn("subnet", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("way_out", ColumnType.STRING, column -> column.nullable(false).maxLength(16)
                .defaultValue("none"));
            table.addColumn("gateway_instance_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("vpn", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.timestamps();
            table.unique("networks_name", List.of("server_id", "name"));
        });
        builder.createTable("network_members", table -> {
            table.id();
            table.addColumn("network_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("networks", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("instance_id", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("label", ColumnType.STRING, column -> column.nullable(false).maxLength(63));
            table.addColumn("takes_way_out", ColumnType.BOOLEAN,
                column -> column.nullable(false).defaultValue(false));
            table.timestamps();
            table.unique("network_members_app", List.of("network_id", "instance_id"));
            table.unique("network_members_address", List.of("network_id", "address"));
            table.unique("network_members_label", List.of("network_id", "label"));
        });
        StoredGenerations.birthStep(builder, "hohenheim:network");
        StoredGenerations.birthStep(builder, "hohenheim:network_member");
        builder.alterTable("dns_zones", table -> table.addColumn("inside_only", ColumnType.BOOLEAN,
            column -> column.nullable(false).defaultValue(false)));
        // The one VPN connection (lane hh-v3, wave V3, 2026-12-06).
        builder.createTable("vpn_connections", table -> {
            table.id();
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(true).maxLength(500));
            table.addColumn("access_token", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("token_set_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("answered_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("devices", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("refused_since", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("unanswered_since", ColumnType.DATETIME, column -> column.nullable(true));
            table.timestamps();
        });
        StoredGenerations.birthStep(builder, "hohenheim:vpn_connection");
        // Private names under a real zone (lane hh-v2, wave V2, 2026-12-06).
        builder.alterTable("dns_zones", table -> table.addColumn("private_names", ColumnType.STRING,
            column -> column.nullable(true).maxLength(63)));
        builder.alterTable("vpn_connections", table -> table.addColumn("nameserver_group", ColumnType.STRING,
            column -> column.nullable(true).maxLength(100)));
        builder.alterTable("linked_servers", table -> table.addColumn("vpn_dns", ColumnType.STRING,
            column -> column.nullable(true).maxLength(100)));
        // Which declared port a claim is for (lane hh-p4, wave P4, 2026-12-06).
        builder.alterTable("port_allocations", table -> table.addColumn("port_name", ColumnType.STRING,
            column -> column.nullable(true).maxLength(255)));
        // The VPN told only when switched on (lane hh-v2b, wave V2b, 2026-12-06).
        builder.alterTable("vpn_connections", table -> table.addColumn("send_private_names", ColumnType.BOOLEAN,
            column -> column.nullable(false).defaultValue(false)));
        // The VPN's way in (lane hh-b1b, wave B1b, 2026-12-06).
        builder.alterTable("vpn_connections", table -> table.addColumn("open_networks", ColumnType.BOOLEAN,
            column -> column.nullable(false).defaultValue(false)));
        builder.alterTable("networks", table -> {
            for (String made : List.of("vpn_group", "vpn_setup_key", "vpn_network", "vpn_resource", "vpn_router",
                    "vpn_nameserver_group")) {
                table.addColumn(made, ColumnType.STRING, column -> column.nullable(true).maxLength(100));
            }
        });
        // Shared folders (lane hh-sf1, wave SF1, 2026-12-06).
        builder.createTable("shared_folders", table -> {
            table.id();
            table.addColumn("server_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("servers", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("name", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("area_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("quota_bytes", ColumnType.LONG, column -> column.nullable(true));
            table.addColumn("group_id", ColumnType.INTEGER, column -> column.nullable(false));
            table.timestamps();
            table.unique("shared_folders_name", List.of("server_id", "name"));
            table.unique("shared_folders_group", List.of("group_id"));
        });
        builder.createTable("shared_folder_uses", table -> {
            table.id();
            table.addColumn("folder_id", ColumnType.INTEGER, column -> column.nullable(false)
                .references("shared_folders", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("instance_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("instances", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("container_path", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("writes", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.timestamps();
            table.unique("shared_folder_uses_app", List.of("folder_id", "instance_id"));
        });
        // MongoDB's default became 8.0 (lane hh-m8d, 2026-12-06): what ran the old default keeps it.
        builder.resumableData("pin the MongoDB databases and engines that ran the default to mongo:7", "1",
            M023_KeptDatabases::pinMongoSeven);
        // A server routing its local network into the VPN (lane hh-vr1, wave VR1, 2026-12-06).
        builder.alterTable("vpn_connections", table -> {
            table.addColumn("lan_server_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("lan_ranges", ColumnType.STRING, column -> column.nullable(true).maxLength(500));
            table.addColumn("lan_groups", ColumnType.STRING, column -> column.nullable(true).maxLength(500));
            table.addColumn("lan_host_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("lan_left", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("lan_peer", ColumnType.STRING, column -> column.nullable(true).maxLength(100));
            table.addColumn("lan_scoped", ColumnType.TEXT, column -> column.nullable(true));
            for (String made : List.of("lan_group", "lan_setup_key", "lan_network", "lan_router")) {
                table.addColumn(made, ColumnType.STRING, column -> column.nullable(true).maxLength(100));
            }
            for (String made : List.of("lan_resources", "lan_policies")) {
                table.addColumn(made, ColumnType.TEXT, column -> column.nullable(true));
            }
            table.addColumn("lan_trouble", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("lan_trouble_detail", ColumnType.STRING, column -> column.nullable(true).maxLength(500));
            table.addColumn("lan_trouble_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("lan_failures", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("lan_left_trouble", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("lan_left_trouble_at", ColumnType.DATETIME, column -> column.nullable(true));
        });
        // A shared folder taken away from a running app (lane hh-sf2, wave SF1, 2026-12-06).
        builder.alterTable("shared_folder_uses", table -> table.addColumn("taken_away_at", ColumnType.DATETIME,
            column -> column.nullable(true)));
        // Kept image volumes are data everywhere (lane hh-sf2b, wave SF2e, 2026-12-06).
        builder.alterTable("instances", table -> table.addColumn("old_volumes", ColumnType.TEXT,
            column -> column.nullable(true)));
        builder.alterTable("shared_folders", table -> table.addColumn("ledger_refusal", ColumnType.TEXT,
            column -> column.nullable(true)));
        // The group numbers this installation's removed shared folders held, until given back (wave SF2f).
        builder.createTable("shared_group_releases", table -> {
            table.id();
            table.addColumn("server_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("servers", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("host_path", ColumnType.STRING, column -> column.nullable(false).maxLength(512));
            table.addColumn("group_id", ColumnType.INTEGER, column -> column.nullable(false));
            table.timestamps();
            table.unique("shared_group_releases_path", List.of("server_id", "host_path"));
        });
        // A shared folder on another machine (lane hh-sfc, wave SFC, 2026-12-06).
        builder.alterTable("shared_folders", table -> {
            table.addColumn("remote_kind", ColumnType.STRING, column -> column.nullable(true).maxLength(16));
            table.addColumn("remote_address", ColumnType.STRING, column -> column.nullable(true).maxLength(253));
            table.addColumn("remote_path", ColumnType.STRING, column -> column.nullable(true).maxLength(1024));
            table.addColumn("remote_version", ColumnType.STRING, column -> column.nullable(true).maxLength(8));
            table.addColumn("remote_options", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("remote_account", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("remote_password", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("remote_principal", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("remote_keytab", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("remote_uid", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("host_user_tickets", ColumnType.BOOLEAN, column -> column.nullable(true));
            table.addColumn("away_since", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("remote_seen", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("remote_seen_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("remote_there_runs", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("remote_refusal", ColumnType.TEXT, column -> column.nullable(true));
            table.changeColumn("group_id", ColumnType.INTEGER, column -> column.nullable(true));
        });
        builder.alterTable("servers", table -> {
            table.addColumn("kerberos_realm", ColumnType.STRING, column -> column.nullable(true).maxLength(253));
            table.addColumn("kerberos_domain", ColumnType.STRING, column -> column.nullable(true).maxLength(253));
            table.addColumn("kerberos_kdcs", ColumnType.STRING, column -> column.nullable(true).maxLength(1024));
            table.addColumn("kerberos_keytab", ColumnType.TEXT, column -> column.nullable(true));
            table.addColumn("kerberos_taken_over", ColumnType.BOOLEAN, column -> column.nullable(true));
        });
        // A database on a network of its own (lane hh-dbn1, wave DBN1b, 2026-12-06).
        builder.alterTable("network_members", table -> {
            table.addColumn("reached_over_vpn", ColumnType.BOOLEAN,
                column -> column.nullable(false).defaultValue(false));
            table.addColumn("confirmed_shared", ColumnType.BOOLEAN,
                column -> column.nullable(false).defaultValue(false));
        });
        builder.alterTable("managed_databases", table -> table.addColumn("left_networks", ColumnType.TEXT,
            column -> column.nullable(true)));
        // A shared folder's machine by name at an address (lane hh-sfcc, wave SFCc, 2026-12-06).
        builder.alterTable("shared_folders", table -> table.addColumn("remote_ip", ColumnType.STRING,
            column -> column.nullable(true).maxLength(45)));
        // How a variable reaches its app, and a folder Hohenheim alone writes (lane hh-kdc1, wave KDC1b, 2026-12-06).
        builder.alterTable("instance_variables", table -> table.addColumn("delivery", ColumnType.STRING,
            column -> column.nullable(true).maxLength(16)));
        builder.alterTable("instance_volumes", table -> table.addColumn("managed", ColumnType.BOOLEAN,
            column -> column.nullable(true)));
        builder.alterTable("instance_template_volumes", table -> table.addColumn("managed", ColumnType.BOOLEAN,
            column -> column.nullable(true)));
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // How a variable reaches its app, and a folder Hohenheim alone writes (lane hh-kdc1, wave KDC1b, 2026-12-06).
        builder.alterTable("instance_template_volumes", table -> table.dropColumn("managed"));
        builder.alterTable("instance_volumes", table -> table.dropColumn("managed"));
        builder.alterTable("instance_variables", table -> table.dropColumn("delivery"));
        // A shared folder's machine by name at an address (lane hh-sfcc, wave SFCc, 2026-12-06).
        builder.alterTable("shared_folders", table -> table.dropColumn("remote_ip"));
        // A database on a network of its own (lane hh-dbn1, wave DBN1b, 2026-12-06).
        builder.alterTable("managed_databases", table -> table.dropColumn("left_networks"));
        builder.alterTable("network_members", table -> {
            table.dropColumn("confirmed_shared");
            table.dropColumn("reached_over_vpn");
        });
        // A shared folder on another machine (lane hh-sfc, wave SFC, 2026-12-06): those folders are forgotten first.
        builder.data("forget the shared folders on other machines", "1", M023_KeptDatabases::forgetRemoteFolders);
        builder.alterTable("shared_folders", table -> {
            table.changeColumn("group_id", ColumnType.INTEGER, column -> column.nullable(false));
            for (String added : List.of("remote_kind", "remote_address", "remote_path", "remote_version",
                    "remote_options", "remote_account", "remote_password", "remote_principal", "remote_keytab",
                    "remote_uid", "host_user_tickets", "away_since", "remote_seen", "remote_seen_at",
                    "remote_there_runs", "remote_refusal")) {
                table.dropColumn(added);
            }
        });
        builder.alterTable("servers", table -> {
            for (String added : List.of("kerberos_realm", "kerberos_domain", "kerberos_kdcs", "kerberos_keytab",
                    "kerberos_taken_over")) {
                table.dropColumn(added);
            }
        });
        // The group numbers this installation's removed shared folders held, until given back (wave SF2f).
        builder.dropTable("shared_group_releases");
        // Kept image volumes are data everywhere (lane hh-sf2b, wave SF2e, 2026-12-06).
        builder.alterTable("shared_folders", table -> table.dropColumn("ledger_refusal"));
        builder.alterTable("instances", table -> table.dropColumn("old_volumes"));
        // A shared folder taken away from a running app (lane hh-sf2, wave SF1, 2026-12-06).
        builder.alterTable("shared_folder_uses", table -> table.dropColumn("taken_away_at"));
        // A server routing its local network into the VPN (lane hh-vr1, wave VR1, 2026-12-06).
        builder.alterTable("vpn_connections", table -> {
            for (String column : List.of("lan_server_id", "lan_ranges", "lan_groups", "lan_host_id", "lan_left",
                    "lan_peer", "lan_scoped", "lan_group", "lan_setup_key", "lan_network", "lan_router",
                    "lan_resources", "lan_policies", "lan_trouble", "lan_trouble_detail", "lan_trouble_at",
                    "lan_failures", "lan_left_trouble", "lan_left_trouble_at")) {
                table.dropColumn(column);
            }
        });
        // MongoDB's default became 8.0 (lane hh-m8d): the pin stays, as mongo:7 named is what those rows ran.
        // Shared folders (lane hh-sf1, wave SF1, 2026-12-06).
        builder.dropTable("shared_folder_uses");
        builder.dropTable("shared_folders");
        // The VPN's way in (lane hh-b1b, wave B1b, 2026-12-06).
        builder.alterTable("networks", table -> {
            for (String made : List.of("vpn_group", "vpn_setup_key", "vpn_network", "vpn_resource", "vpn_router",
                    "vpn_nameserver_group")) {
                table.dropColumn(made);
            }
        });
        builder.alterTable("vpn_connections", table -> table.dropColumn("open_networks"));
        // The VPN told only when switched on (lane hh-v2b, wave V2b, 2026-12-06).
        builder.alterTable("vpn_connections", table -> table.dropColumn("send_private_names"));
        // Which declared port a claim is for (lane hh-p4, wave P4, 2026-12-06).
        builder.alterTable("port_allocations", table -> table.dropColumn("port_name"));
        // Private names under a real zone (lane hh-v2, wave V2, 2026-12-06).
        builder.alterTable("linked_servers", table -> table.dropColumn("vpn_dns"));
        builder.alterTable("vpn_connections", table -> table.dropColumn("nameserver_group"));
        builder.alterTable("dns_zones", table -> table.dropColumn("private_names"));
        // The one VPN connection (lane hh-v3, wave V3, 2026-12-06).
        StoredGenerations.unbirthStep(builder, "hohenheim:vpn_connection");
        builder.dropTable("vpn_connections");
        // A network of one's own and its apps, and the zone answered only inside (lane hh-net1, wave F4).
        builder.alterTable("dns_zones", table -> table.dropColumn("inside_only"));
        StoredGenerations.unbirthStep(builder, "hohenheim:network_member");
        StoredGenerations.unbirthStep(builder, "hohenheim:network");
        builder.dropTable("network_members");
        builder.dropTable("networks");
        // A run of ports held as one claim, and a certificate handed to an app (lane hh-v1, wave V1, 2026-12-06).
        builder.dropTable("certificate_hand_overs");
        builder.alterTable("port_allocations", table -> table.dropColumn("last_port"));
        // What a server's own screen is chosen to show (lane px-screen, wave P3, 2026-12-05).
        builder.alterTable("servers", table -> table.dropColumn("screen"));
        // A device of the server given to an app (lane px-devices, wave P1, 2026-12-05).
        builder.alterTable("instance_devices", table -> table.dropColumn("host_device"));
        // The configuration an app imported from a Proxmox backup carried (lane px-import2, wave C4, 2026-12-05).
        builder.alterTable("instances", table -> table.dropColumn("imported_config"));
        // The unit a pool's drives are counted in (lane px-pool3, N6).
        builder.alterTable("disk_pools", table -> table.dropColumn("unit_mib"));
        // The one server a watched thing is asked from (lane px-checks2, wave K8, 2026-12-05).
        builder.alterTable("watched_things", table -> table.dropColumn("asked_from"));
        // A pool's spare reserve, its mended blocks and its checks (lane px-pool2, N4).
        builder.alterTable("disk_pool_parts", table -> table.dropColumn("checked_at"));
        builder.alterTable("disk_pools", table -> {
            table.dropColumn("scrubbed_at");
            table.dropColumn("damage");
            table.dropColumn("log_cursor");
            table.dropColumn("reserve_missing");
            table.dropColumn("reserve");
        });
        // Where a stack comes back after its server started (lane px-guest2, 2026-12-05).
        builder.alterTable("stacks", table -> {
            table.dropColumn("start_wait_seconds");
            table.dropColumn("start_order");
        });
        // What a copy holds of its home's connection (C1d).
        builder.alterTable("git_providers", table -> {
            table.dropColumn("home_deleted_at");
            table.dropColumn("home_version");
        });
        // A disk pool lives (lane px-pool, wave N3).
        builder.alterTable("disk_pool_parts", table -> {
            table.dropColumn("member_state");
            table.dropColumn("array_uuid");
        });
        builder.alterTable("disk_pools", table -> table.dropColumn("health"));
        // The slow limit of an own address (lane px-checks, wave K6, 2026-12-04).
        builder.alterTable("site_domains", table -> table.dropColumn("slow_millis"));
        // A Git connection is one thing of the whole cluster (C1).
        builder.alterTable("git_providers", table -> {
            table.dropColumn("landed_with");
            table.dropColumn("held_by");
            table.dropColumn("home_name");
            table.dropColumn("home_token");
        });
        // The disk pools of a server, their parts and an operation's journal (lane px-pool, wave N2a, 2026-12-04).
        StoredGenerations.unbirthStep(builder, "hohenheim:disk_pool_part");
        StoredGenerations.unbirthStep(builder, "hohenheim:disk_pool");
        builder.dropTable("disk_pool_journals");
        builder.dropTable("disk_pool_parts");
        builder.dropTable("disk_pools");
        builder.alterTable("server_drives", table -> {
            table.dropColumn("pool_role");
            table.dropColumn("pool_id");
            table.dropColumn("pool_allowed");
        });
        // Checks from outside (2026-12-04, K4).
        StoredGenerations.unbirthStep(builder, WATCHED_THING);
        builder.data("drop the closed outage rows and those of watched things before site_id is unique again", "1",
            M023_KeptDatabases::dropHistory);
        builder.alterTable("site_outages", table -> {
            table.dropIndex("site_outages_ended_at_index");
            table.dropIndex("site_outages_open_key_unique");
            table.dropColumn("reported_at");
            table.dropColumn("reminded_at");
            table.dropColumn("ended_at");
            table.dropColumn("asked_by");
            table.dropColumn("detail");
            table.dropColumn("reason");
            table.dropColumn("family");
            table.dropColumn("address");
            table.dropColumn("watched_thing_id");
            table.dropColumn("open_key");
            table.changeColumn("site_id", ColumnType.INTEGER, column -> column.nullable(false));
            table.unique("site_outages_site_id_unique", List.of("site_id"));
        });
        builder.dropTable("watched_things");
        // The drives of a server (lane px-pool, 2026-12-04).
        StoredGenerations.unbirthStep(builder, "hohenheim:server_drive");
        builder.dropTable("server_drives");
        // A database kept with the app a move took out of service is in the trash with it (2026-12-04).
        builder.alterTable("managed_databases", table -> table.dropColumn("deleted_at"));
    }

    /**
     * Writes mongo:7 into every MongoDB database and engine row that names no image, so the default moving to 8.0
     * never upgrades a stored engine's data files behind its operator's back.
     *
     * AIDEV-NOTE: resumable: it only fills blank images, which nothing writes for MongoDB once the default is 8.0
     * and a blank is no longer the old default's.
     */
    static void pinMongoSeven(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            for (String table : List.of("managed_databases", "database_engines")) {
                IntegerField id = IntegerField.builder().name("id").build();
                StringField engine = StringField.builder().name("engine").build();
                StringField image = StringField.builder().name("image").build();
                FrozenModel rows = new FrozenModel(table, id, engine, image);
                for (Row row : rows.find().where(engine.eq("mongo")).all()) {
                    String stored = row.get(image);
                    if (stored == null || stored.isBlank()) {
                        rows.find().where(id.eq(row.get(id))).assign(image, "mongo:7").updateAll();
                    }
                }
            }
        });
    }

    /** Deletes every shared folder on another machine, which a schema without them cannot hold: down() only. */
    static void forgetRemoteFolders(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            IntegerField id = IntegerField.builder().name("id").build();
            StringField kind = StringField.builder().name("remote_kind").build();
            new FrozenModel("shared_folders", id, kind).find().where(kind.isNotNull()).delete();
        });
    }

    /**
     * Each existing outage row is the open inside reading of its site: its key says so.
     *
     * AIDEV-NOTE: resumable, as a reconcile of an install that ran an earlier body replays it over the rows written
     * since: only a row with a site, still open and without a key is one this step keys (every row on its first run,
     * none the code writes, which keys every open row and clears the key of a closed one), so the body version stays.
     */
    private static void keyOpenRows(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            IntegerField id = IntegerField.builder().name("id").build();
            IntegerField siteId = IntegerField.builder().name("site_id").build();
            StringField openKey = StringField.builder().name("open_key").build();
            DateTimeField endedAt = DateTimeField.builder().name("ended_at").build();
            DateTimeField updatedAt = DateTimeField.builder().name("updated_at").build();
            FrozenModel outages = new FrozenModel("site_outages", id, siteId, openKey, endedAt, updatedAt);
            for (Row row : outages.find().where(openKey.isNull()).and(endedAt.isNull()).and(siteId.isNotNull())
                    .all()) {
                outages.find().where(id.eq(row.get(id))).assign(openKey, "site:" + row.get(siteId))
                    .assign(updatedAt, Now.instant()).updateAll();
            }
        });
    }

    /** Leaves only open outage rows of sites, one per site, as M004's table held them. */
    private static void dropHistory(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            IntegerField id = IntegerField.builder().name("id").build();
            IntegerField siteId = IntegerField.builder().name("site_id").build();
            StringField openKey = StringField.builder().name("open_key").build();
            FrozenModel outages = new FrozenModel("site_outages", id, siteId, openKey);
            for (Row row : outages.find().all()) {
                String key = row.get(openKey);
                if (key != null && !key.startsWith("site:")) {
                    outages.find().where(id.eq(row.get(id))).delete();
                }
            }
            outages.find().where(siteId.isNull()).delete();
            outages.find().where(openKey.isNull()).delete();
        });
    }
}
