package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The schema changes after M028_KnownAddresses, which a deploy publishes.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane adds its own block at the end of up() and its undo as the
 * first block of down(), kept separable, an added table or column only.
 *
 * Since when Hohenheim cannot ask a server (lane hh-screens, 2026-12-22): servers.unanswered_since, null while it
 * answers and for every existing row, whose next failed probe stamps it; down() drops it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M029_UnansweredServers extends HohenheimMigration {

    public M029_UnansweredServers() {
        super("2026_12_22_000002", "unanswered_servers");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Since when Hohenheim cannot ask a server (lane hh-screens, 2026-12-22).
        builder.alterTable("servers", table -> table.addColumn("unanswered_since", ColumnType.DATETIME,
            column -> column.nullable(true)));
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Since when Hohenheim cannot ask a server (lane hh-screens, 2026-12-22).
        builder.alterTable("servers", table -> table.dropColumn("unanswered_since"));
    }
}
