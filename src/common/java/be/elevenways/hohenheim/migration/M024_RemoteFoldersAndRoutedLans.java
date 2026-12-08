package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.migration.ForeignKeyAction;
import be.elevenways.zenit.common.orm.migration.FrozenModel;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M023_KeptDatabases, which a deploy publishes.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane adds its own block at the end of up() and its undo as the
 * first block of down(), kept separable. Its first blocks were added to M023 after origin a7f44daa8 shipped M023 to
 * the live servers (2026-12-06); M023's reconcile could not judge their change of shared_folders.group_id, so the
 * deploy rehearsal of 2026-12-07 refused, and they moved here unchanged, in the same order (2026-12-07). Every block
 * runs after M023 as the live servers hold it: each table it alters is one M023 or an earlier migration made.
 * A server routing its local network into the VPN (lane hh-vr1, wave VR1, 2026-12-06): vpn_connections.lan_server_id,
 * lan_ranges and lan_groups (the operator's choice, null on every stored connection: no server routes), and
 * lan_host_id, lan_left, lan_peer, lan_scoped, lan_group, lan_setup_key, lan_network, lan_router, lan_resources,
 * lan_policies, lan_trouble, lan_trouble_detail, lan_trouble_at, lan_failures, lan_left_trouble and
 * lan_left_trouble_at (what Hohenheim did on servers and made in the VPN for it, and what it met, all null); down()
 * drops all nineteen.
 * A shared folder taken away from a running app (lane hh-sf2, wave SF1, 2026-12-06): shared_folder_uses.taken_away_at,
 * when the folder was taken away from an app that still holds it until its next restart, null on every stored row;
 * down() drops it.
 * Kept image volumes are data everywhere (lane hh-sf2b, wave SF2e, 2026-12-06): instances.old_volumes, the old
 * anonymous volumes a remake kept rather than remove unread, and shared_folders.ledger_refusal, why the folder's
 * machine refused to enter it in its ledger with its own number; null on every stored row; down() drops both.
 * The group numbers this installation's removed shared folders held, until given back (wave SF2f):
 * shared_group_releases, a new table (unique per server and folder path, gone with its server); down() drops it.
 * A shared folder on another machine (lane hh-sfc, wave SFC, 2026-12-06): shared_folders.remote_kind, remote_address,
 * remote_path, remote_version, remote_options, remote_account, remote_password, remote_principal, remote_keytab,
 * remote_uid, host_user_tickets, away_since, remote_seen, remote_seen_at, remote_there_runs and remote_refusal, and
 * servers.kerberos_realm, kerberos_domain, kerberos_kdcs, kerberos_keytab and kerberos_taken_over, null on every
 * stored row, and group_id nullable, as such a folder has no group of its own; down() forgets the folders on other
 * machines, then drops those columns and makes group_id required again.
 * A database on a network of its own (lane hh-dbn1, wave DBN1b, 2026-12-06): network_members.reached_over_vpn, whether
 * a database's engine is reached over the network's VPN way in, and network_members.confirmed_shared, whether its
 * operator confirmed a database server joins with every database on it, both false on every stored row; and
 * managed_databases.left_networks, the networks its engine left when it went to the trash, null on every stored row;
 * down() drops all three.
 * A shared folder's machine by name at an address (lane hh-sfcc, wave SFCc, 2026-12-06): shared_folders.remote_ip,
 * the address an NFS machine given by name is reached at, null on every stored row; down() drops it.
 * How a variable reaches its app, and a folder Hohenheim alone writes (lane hh-kdc1, wave KDC1b, 2026-12-06):
 * instance_variables.delivery (null: the app's environment, as every stored variable), instance_volumes.managed and
 * instance_template_volumes.managed (null: a folder anyone with the files right writes); down() drops all three.
 * Who sets an app's card up inside its guest (lane hh-dbn2, wave DBN2b, 2026-12-07): network_members.manages_card,
 * whether Hohenheim names and sets the card up inside the guest (false on every stored row: those cards are left as
 * they are), and network_members.guest_file_changed, the guest's own file it changed for the card, null on every
 * stored row; down() drops both.
 * Every Docker container removal keeps an app's data (lane hh-sf2g, wave SF2g, 2026-12-07): servers.old_volumes, the
 * old anonymous volumes a removal kept of a container no stored app's row names, and shared_group_releases.left_reason,
 * why a removed shared folder's directory is still on its server; null on every stored row; down() drops both.
 * A card its running guest could not bring up (lane hh-w1, 2026-12-07): network_members.card_waits_since, since when
 * the app's card waits for its next start, null on every stored row; down() drops it.
 * What a server's Kerberos set did with rpcbind (lane hh-w3, wave W3b, 2026-12-07): servers.kerberos_rpcbind, null on
 * every stored row; down() drops it.
 * A card set up by hand inside its guest (lane hh-w2, 2026-12-07): network_members.card_by_hand, whether a virtual
 * machine's card is its operator's to set up inside it (its agent did not answer, or it runs no Linux), false on every
 * stored row; down() drops it.
 * Task sandboxes of an app (lane hh-sb1, wave SB1, 2026-12-07): sandboxes, an app's short-lived confined containers,
 * and sandbox_accesses, the record an app's sandbox key belongs to (one per app), both new tables; down() drops both.
 * Both RESTRICT the delete of the app or server they name: the product destroys a sandbox's container before its row.
 * And instance_variables.system_owned, whether Hohenheim itself wrote the row (an app's sandbox key and address),
 * false on every stored row: what an app holds already stays its own; down() drops it first.
 * The extensions a database was made with (lane hh-pg19d, 2026-12-07): managed_databases.extensions, null on every
 * stored row, which keeps the list every database had then (vector); down() drops it.
 * The name the VPN gives the routing server's device (lane hh-kc2, 2026-12-07): vpn_connections.lan_peer_name, null on
 * every stored row until a round reads it beside the device's id; down() drops it.
 * Computers of an app (lane hh-cc1, 2026-12-08): sandboxes.tier, computer_id, network and disk_gb (null on every
 * stored row: a task sandbox on no network, as every one made before), computer_id RESTRICTing its system container's
 * delete, and instances.owner_app_id, the app a computer belongs to (null on every stored row, cleared when that app's
 * row goes), indexed (instances_owner_app_id_index) so an app's computers are read without a scan; down() drops the
 * index, then all five.
 * Folders an app owns (lane hh-cc3, 2026-12-08): shared_folders.owner_app_id, the app a folder was made for through
 * its sandbox key (null on every stored row: every folder made before belongs to its server alone), RESTRICTing the
 * app's delete for good as its folders go first, indexed (shared_folders_owner_app_id_index) so an app's folders are
 * read without a scan; and a folder's group number unique per server (shared_folders_server_group) in place of M023's
 * installation-wide shared_folders_group, as each machine's ledger hands its own numbers out; down() puts the old
 * index back (refused while two servers hold one number), then drops the owner's index and column, first of all.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M024_RemoteFoldersAndRoutedLans extends HohenheimMigration {

    public M024_RemoteFoldersAndRoutedLans() {
        super("2026_12_07_000001", "remote_folders_and_routed_lans");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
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
        // Who sets an app's card up inside its guest (lane hh-dbn2, wave DBN2b, 2026-12-07).
        builder.alterTable("network_members", table -> {
            table.addColumn("manages_card", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addColumn("guest_file_changed", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
        });
        // Every Docker container removal keeps an app's data (lane hh-sf2g, wave SF2g, 2026-12-07).
        builder.alterTable("servers", table -> table.addColumn("old_volumes", ColumnType.TEXT,
            column -> column.nullable(true)));
        builder.alterTable("shared_group_releases", table -> table.addColumn("left_reason", ColumnType.TEXT,
            column -> column.nullable(true)));
        // A card its running guest could not bring up (lane hh-w1, 2026-12-07).
        builder.alterTable("network_members", table -> table.addColumn("card_waits_since", ColumnType.DATETIME,
            column -> column.nullable(true)));
        // What a server's Kerberos set did with rpcbind (lane hh-w3, wave W3b, 2026-12-07).
        builder.alterTable("servers", table -> table.addColumn("kerberos_rpcbind", ColumnType.STRING,
            column -> column.nullable(true).maxLength(255)));
        // A card set up by hand inside its guest (lane hh-w2, 2026-12-07).
        builder.alterTable("network_members", table -> table.addColumn("card_by_hand", ColumnType.BOOLEAN,
            column -> column.nullable(false).defaultValue(false)));
        // Task sandboxes of an app (lane hh-sb1, wave SB1, 2026-12-07).
        builder.createTable("sandboxes", table -> {
            table.id();
            table.addColumn("instance_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("instances", "id").onDelete(ForeignKeyAction.RESTRICT));
            table.addColumn("server_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("servers", "id").onDelete(ForeignKeyAction.RESTRICT));
            table.addColumn("runtime", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.addColumn("image", ColumnType.STRING, column -> column.nullable(false).maxLength(512));
            table.addColumn("memory_mb", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("cpu_percent", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("pids", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("work_mb", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("capacity_mb", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("state", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("memory_kills", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("last_used_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.timestamps();
            table.addIndex("sandboxes_instance_id_index", List.of("instance_id"));
        });
        builder.createTable("sandbox_accesses", table -> {
            table.addColumn("id", ColumnType.UUID, column -> column.primaryKey());
            table.addColumn("instance_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("instances", "id").onDelete(ForeignKeyAction.RESTRICT));
            table.timestamps();
            table.unique("sandbox_accesses_instance_id_unique", List.of("instance_id"));
        });
        builder.alterTable("instance_variables", table -> table.addColumn("system_owned", ColumnType.BOOLEAN,
            column -> column.nullable(false).defaultValue(false)));
        // The extensions a database was made with (lane hh-pg19d, 2026-12-07).
        builder.alterTable("managed_databases", table -> table.addColumn("extensions", ColumnType.STRING,
            column -> column.nullable(true).maxLength(255)));
        // The name the VPN gives the routing server's device (lane hh-kc2, 2026-12-07).
        builder.alterTable("vpn_connections", table -> table.addColumn("lan_peer_name", ColumnType.STRING,
            column -> column.nullable(true).maxLength(255)));
        // Computers of an app (lane hh-cc1, 2026-12-08).
        builder.alterTable("sandboxes", table -> {
            table.addColumn("tier", ColumnType.STRING, column -> column.nullable(true).maxLength(16));
            table.addColumn("computer_id", ColumnType.INTEGER,
                column -> column.nullable(true).references("instances", "id").onDelete(ForeignKeyAction.RESTRICT));
            table.addColumn("network", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("disk_gb", ColumnType.INTEGER, column -> column.nullable(true));
        });
        builder.alterTable("instances", table -> {
            table.addColumn("owner_app_id", ColumnType.INTEGER,
                column -> column.nullable(true).references("instances", "id").onDelete(ForeignKeyAction.SET_NULL));
            table.addIndex("instances_owner_app_id_index", List.of("owner_app_id"));
        });
        // Folders an app owns (lane hh-cc3, 2026-12-08).
        builder.alterTable("shared_folders", table -> {
            table.addColumn("owner_app_id", ColumnType.INTEGER,
                column -> column.nullable(true).references("instances", "id").onDelete(ForeignKeyAction.RESTRICT));
            table.addIndex("shared_folders_owner_app_id_index", List.of("owner_app_id"));
            // A group number is its machine's, from its helper's ledger: two machines hand the same one out, so it is
            // unique per server, never across the installation (the first folder of a second machine was refused).
            table.dropIndex("shared_folders_group");
            table.unique("shared_folders_server_group", List.of("server_id", "group_id"));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Folders an app owns (lane hh-cc3, 2026-12-08).
        builder.alterTable("shared_folders", table -> {
            table.dropIndex("shared_folders_server_group");
            table.unique("shared_folders_group", List.of("group_id"));
            table.dropIndex("shared_folders_owner_app_id_index");
            table.dropColumn("owner_app_id");
        });
        // Computers of an app (lane hh-cc1, 2026-12-08).
        builder.alterTable("instances", table -> {
            table.dropIndex("instances_owner_app_id_index");
            table.dropColumn("owner_app_id");
        });
        builder.alterTable("sandboxes", table -> {
            for (String added : List.of("tier", "computer_id", "network", "disk_gb")) {
                table.dropColumn(added);
            }
        });
        // The name the VPN gives the routing server's device (lane hh-kc2, 2026-12-07).
        builder.alterTable("vpn_connections", table -> table.dropColumn("lan_peer_name"));
        // The extensions a database was made with (lane hh-pg19d, 2026-12-07).
        builder.alterTable("managed_databases", table -> table.dropColumn("extensions"));
        // Task sandboxes of an app (lane hh-sb1, wave SB1, 2026-12-07).
        builder.alterTable("instance_variables", table -> table.dropColumn("system_owned"));
        builder.dropTable("sandbox_accesses");
        builder.dropTable("sandboxes");
        // A card set up by hand inside its guest (lane hh-w2, 2026-12-07).
        builder.alterTable("network_members", table -> table.dropColumn("card_by_hand"));
        // What a server's Kerberos set did with rpcbind (lane hh-w3, wave W3b, 2026-12-07).
        builder.alterTable("servers", table -> table.dropColumn("kerberos_rpcbind"));
        // A card its running guest could not bring up (lane hh-w1, 2026-12-07).
        builder.alterTable("network_members", table -> table.dropColumn("card_waits_since"));
        // Every Docker container removal keeps an app's data (lane hh-sf2g, wave SF2g, 2026-12-07).
        builder.alterTable("shared_group_releases", table -> table.dropColumn("left_reason"));
        builder.alterTable("servers", table -> table.dropColumn("old_volumes"));
        // Who sets an app's card up inside its guest (lane hh-dbn2, wave DBN2b, 2026-12-07).
        builder.alterTable("network_members", table -> {
            table.dropColumn("guest_file_changed");
            table.dropColumn("manages_card");
        });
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
        builder.data("forget the shared folders on other machines", "1",
            M024_RemoteFoldersAndRoutedLans::forgetRemoteFolders);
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
    }

    /** Deletes every shared folder on another machine, which a schema without them cannot hold: down() only. */
    static void forgetRemoteFolders(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            IntegerField id = IntegerField.builder().name("id").build();
            StringField kind = StringField.builder().name("remote_kind").build();
            new FrozenModel("shared_folders", id, kind).find().where(kind.isNotNull()).delete();
        });
    }
}
