package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M027_SpeedMeasurements, which a deploy publishes.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane adds its own block at the end of up() and its undo as the
 * first block of down(), kept separable, an added table or column only.
 *
 * How long automatic bans last (lane hh-guard, 2026-12-22): bans.step, the step of the ladder a ban was made on, null
 * for every existing row, which counts as the lowest; and known_addresses, the addresses somebody signed in from
 * lately, with nothing about who. A nullable column and a new table, so no stored row changes; down() drops both.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M028_KnownAddresses extends HohenheimMigration {

    public M028_KnownAddresses() {
        super("2026_12_22_000001", "known_addresses");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // How long automatic bans last (lane hh-guard, 2026-12-22).
        builder.alterTable("bans", table -> table.addColumn("step", ColumnType.INTEGER,
            column -> column.nullable(true)));
        builder.createTable("known_addresses", table -> {
            table.id();
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(false).maxLength(64));
            table.addColumn("panel_on", ColumnType.DATE, column -> column.nullable(true));
            table.addColumn("site_on", ColumnType.DATE, column -> column.nullable(true));
            table.unique("known_addresses_address_unique", List.of("address"));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // How long automatic bans last (lane hh-guard, 2026-12-22).
        builder.dropTable("known_addresses");
        builder.alterTable("bans", table -> table.dropColumn("step"));
    }
}
