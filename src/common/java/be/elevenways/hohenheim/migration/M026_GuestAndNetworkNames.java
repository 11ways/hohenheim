package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.ForeignKeyAction;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M025_SandboxesAndComputers, which a deploy publishes.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane adds its own block at the end of up() and its undo as the
 * first block of down(), kept separable, an added table or column only.
 * The name server an operator set in an app's guest (lane hh-n2, 2026-12-08): guest_name_servers, the address
 * "Set it to" wrote and where the guest asked before it (the addresses and the resolver that set them), one row per
 * app, CASCADE with it; a new table, so no stored row changes; down() drops it.
 * A name added to a network of one's own unique on it (lane hh-n2, 2026-12-09): network_names gains the unique index
 * network_names_network_name (network_id, name), as a local network's names have; no stored row holds a network_id
 * yet, so no row is refused; down() drops the index first.
 * The VPN told the sites' names only when switched on (lane hh-v1, 2026-12-09): vpn_connections.send_site_names,
 * false on every stored connection, and site_nameserver_group, the id of the group Hohenheim made for them, null on
 * every stored row; down() drops both first.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M026_GuestAndNetworkNames extends HohenheimMigration {

    public M026_GuestAndNetworkNames() {
        super("2026_12_09_000001", "guest_and_network_names");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // The name server an operator set in an app's guest (lane hh-n2, 2026-12-08).
        builder.createTable("guest_name_servers", table -> {
            table.id();
            table.addColumn("instance_id", ColumnType.INTEGER,
                column -> column.nullable(false).references("instances", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("set_to", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("asked_before", ColumnType.STRING, column -> column.nullable(true).maxLength(255));
            table.addColumn("resolver_before", ColumnType.STRING, column -> column.nullable(false).maxLength(16));
            table.addColumn("set_at", ColumnType.DATETIME, column -> column.nullable(false));
            table.timestamps();
            table.unique("guest_name_servers_instance_id_unique", List.of("instance_id"));
        });
        // A name added to a network of one's own unique on it (lane hh-n2, 2026-12-09).
        builder.alterTable("network_names", table ->
            table.unique("network_names_network_name", List.of("network_id", "name")));
        // The VPN told the sites' names only when switched on (lane hh-v1, 2026-12-09).
        builder.alterTable("vpn_connections", table -> {
            table.addColumn("send_site_names", ColumnType.BOOLEAN,
                column -> column.nullable(false).defaultValue(false));
            table.addColumn("site_nameserver_group", ColumnType.STRING,
                column -> column.nullable(true).maxLength(100));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // The VPN told the sites' names only when switched on (lane hh-v1, 2026-12-09).
        builder.alterTable("vpn_connections", table -> {
            table.dropColumn("site_nameserver_group");
            table.dropColumn("send_site_names");
        });
        // A name added to a network of one's own unique on it (lane hh-n2, 2026-12-09).
        builder.alterTable("network_names", table -> table.dropIndex("network_names_network_name"));
        // The name server an operator set in an app's guest (lane hh-n2, 2026-12-08).
        builder.dropTable("guest_name_servers");
    }
}
