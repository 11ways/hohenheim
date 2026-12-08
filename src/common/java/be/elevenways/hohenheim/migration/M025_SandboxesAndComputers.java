package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.migration.ForeignKeyAction;
import be.elevenways.zenit.common.orm.migration.FrozenModel;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import be.elevenways.zenit.common.orm.migration.RefusedBeforeWriting;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The schema changes after M024_RemoteFoldersAndRoutedLans, which a deploy publishes.
 *
 * AIDEV-NOTE: PUBLISHED and pinned since 2026-12-08 (applied on all live servers), never edited again: a later schema
 * change is a new migration. Each lane added its own block at the end of up() and its undo as the first block of down(),
 * kept separable. Its first blocks were added to M024 after origin 7ac7f702f shipped M024 to
 * the live servers (2026-12-07); they moved here unchanged, in the same order (2026-12-08), because the last of them
 * changes an index, which M024's reconcile could not judge. Every block runs after M024 as the live servers hold it.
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
 * read without a scan; down() drops the index, then the column.
 * A folder's group number unique per server (lane hh-cc3, 2026-12-08): shared_folders_server_group (server_id,
 * group_id) in place of M023's installation-wide shared_folders_group, as each machine's ledger hands its own numbers
 * out; every stored row already meets it, so no row changes. down() first refuses, before it writes anything, while
 * two servers hold one number (the old index could not be made), then puts the old index back.
 * A server's local network and the names added to it (lane hh-n1, 2026-12-08): local_networks, one row per server
 * with a lan_parent (CASCADE with its server; names off on every row it is made with), and network_names, a name added
 * by hand to a local network (CASCADE with it) or later to a network of one's own (network_id, nullable, CASCADE),
 * both new tables; down() drops both first.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M025_SandboxesAndComputers extends HohenheimMigration {

    public M025_SandboxesAndComputers() {
        super("2026_12_08_000001", "sandboxes_and_computers");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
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
        });
        // A folder's group number unique per server (lane hh-cc3, 2026-12-08): two machines hand the same one out.
        builder.alterTable("shared_folders", table -> {
            table.dropIndex("shared_folders_group");
            table.unique("shared_folders_server_group", List.of("server_id", "group_id"));
        });
        // A server's local network and the names added to it (lane hh-n1, 2026-12-08).
        builder.createTable("local_networks", table -> {
            table.id();
            table.addColumn("server_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("servers", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("names_on", ColumnType.BOOLEAN, column -> column.nullable(false).defaultValue(false));
            table.addColumn("resolvers", ColumnType.STRING, column -> column.nullable(true).maxLength(512));
            table.addColumn("range_read", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("address_read", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("gateway_read", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("read_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.timestamps();
            table.unique("local_networks_server_id_unique", List.of("server_id"));
        });
        builder.createTable("network_names", table -> {
            table.id();
            table.addColumn("local_network_id", ColumnType.INTEGER, column -> column.nullable(true)
                .references("local_networks", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("network_id", ColumnType.INTEGER,
                column -> column.nullable(true).references("networks", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("name", ColumnType.STRING, column -> column.nullable(false).maxLength(253));
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("created_by", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.timestamps();
            table.unique("network_names_local_network_name", List.of("local_network_id", "name"));
            table.addIndex("network_names_network_id_index", List.of("network_id"));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // A server's local network and the names added to it (lane hh-n1, 2026-12-08).
        builder.dropTable("network_names");
        builder.dropTable("local_networks");
        // A folder's group number unique per server (lane hh-cc3, 2026-12-08): refused while two servers share one.
        builder.data("refuse while two servers' shared folders hold one group number", "1",
            M025_SandboxesAndComputers::refuseSharedGroupNumbers);
        builder.alterTable("shared_folders", table -> {
            table.dropIndex("shared_folders_server_group");
            table.unique("shared_folders_group", List.of("group_id"));
        });
        // Folders an app owns (lane hh-cc3, 2026-12-08).
        builder.alterTable("shared_folders", table -> {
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
    }

    /**
     * Refuses, writing nothing, while two servers' shared folders hold one group number: down() only.
     *
     * AIDEV-NOTE: it must stay the first step of down(), the one a refusal leaves the migration applied after.
     *
     * @throws RefusedBeforeWriting naming the number and both folders
     */
    static void refuseSharedGroupNumbers(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            IntegerField id = IntegerField.builder().name("id").build();
            IntegerField group = IntegerField.builder().name("group_id").nullable(true).build();
            Map<Integer, Integer> first = new HashMap<>();
            for (Row folder : new FrozenModel("shared_folders", id, group).find().where(group.isNotNull()).all()) {
                Integer number = folder.get(group);
                Integer held = first.putIfAbsent(number, folder.get(id));
                if (held != null) {
                    throw new RefusedBeforeWriting("shared folders " + held + " and " + folder.get(id)
                        + " both hold group number " + number + " on their own servers; one number per installation"
                        + " cannot be restored until one of them is removed");
                }
            }
        });
    }
}
