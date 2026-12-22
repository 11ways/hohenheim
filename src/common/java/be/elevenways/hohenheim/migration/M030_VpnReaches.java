package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M029_UnansweredServers, which a deploy publishes.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane adds its own block at the end of up() and its undo as the
 * first block of down(), kept separable, an added table or column only.
 *
 * What a network's apps reach over the VPN (lane hh-guard, 2026-12-22): networks.vpn_reaches, the ids of the VPN's
 * resources a person chose; networks.vpn_reach_ranges, the range of each as the VPN last said it; and
 * networks.vpn_reach_policies, the ids of the access policies Hohenheim made for them; and
 * network_members.vpn_routes, the ranges an app on it was last given a route to. All four are null for every existing
 * network and app, which reach nothing; down() drops them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M030_VpnReaches extends HohenheimMigration {

    public M030_VpnReaches() {
        super("2026_12_22_000003", "vpn_reaches");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // What a network's apps reach over the VPN (lane hh-guard, 2026-12-22).
        builder.alterTable("networks", table -> {
            for (String added : List.of("vpn_reaches", "vpn_reach_ranges", "vpn_reach_policies")) {
                table.addColumn(added, ColumnType.TEXT, column -> column.nullable(true));
            }
        });
        builder.alterTable("network_members", table ->
            table.addColumn("vpn_routes", ColumnType.TEXT, column -> column.nullable(true)));
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // What a network's apps reach over the VPN (lane hh-guard, 2026-12-22).
        builder.alterTable("network_members", table -> table.dropColumn("vpn_routes"));
        builder.alterTable("networks", table -> {
            for (String added : List.of("vpn_reach_policies", "vpn_reach_ranges", "vpn_reaches")) {
                table.dropColumn(added);
            }
        });
    }
}
