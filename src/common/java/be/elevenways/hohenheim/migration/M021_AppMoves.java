package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M020_FirstAreaOfEveryServer, which is published.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane adds its own block to up() and down(), kept separable, and
 * down() undoes the blocks in the reverse order. Databases move with their app (2026-12-04): a managed database
 * records the server a move with its app is landing it on and, for a shared database, the shared database server
 * there (managed_databases.move_server_id, move_engine_id), so the app move's one rollback and its boot settle find
 * what the move made on that server; two nullable columns, so nothing stored changes, and down() drops them. A
 * notification channel can send by email, and a server's alerts fire once per state (2026-12-04): the address a mail
 * channel writes to and the language it writes in (notification_channels.address, locale), two nullable columns every
 * webhook channel leaves empty, and the last judged state of each thing a server's alerts watch
 * (server_alert_latches, one row per server and subject), a new table down() drops.
 * Apps move between servers of the cluster (2026-12-04): the app moving away records the server it goes to
 * (instances.move_to, its name in move_to_name) and whether it ran (move_restart), the record it lands as the server
 * it came from until it landed (move_from), so a restart settles the move; null and false outside a move, so nothing
 * stored changes, and down() drops the four (a move in flight then settles as none). The record it lands as keeps the
 * server it came from after it landed (moved_from), so this server says how that move ended to that server alone.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M021_AppMoves extends HohenheimMigration {

    public M021_AppMoves() {
        super("2026_12_04_000002", "app_moves");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Databases move with their app (2026-12-04).
        builder.alterTable("managed_databases", table -> {
            table.addColumn("move_server_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("move_engine_id", ColumnType.INTEGER, column -> column.nullable(true));
        });
        // A notification channel sends by email, and a server's alerts fire once per state (2026-12-04).
        builder.alterTable("notification_channels", table -> {
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(true).maxLength(320));
            table.addColumn("locale", ColumnType.STRING, column -> column.nullable(true).maxLength(35));
        });
        builder.createTable("server_alert_latches", table -> {
            table.id();
            table.addColumn("server_id", ColumnType.INTEGER, column -> column.nullable(false));
            table.addColumn("subject", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.addColumn("judged", ColumnType.STRING, column -> column.nullable(false).maxLength(32));
            table.timestamps();
            table.unique("server_alert_latches_server_subject_unique", List.of("server_id", "subject"));
        });
        // Apps move between servers of the cluster (2026-12-04).
        builder.alterTable("instances", table -> {
            table.addColumn("move_to", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("move_to_name", ColumnType.STRING, column -> column.nullable(true).maxLength(191));
            table.addColumn("move_restart", ColumnType.BOOLEAN, column -> column.nullable(true).defaultValue(false));
            table.addColumn("move_from", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
            table.addColumn("moved_from", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Apps move between servers of the cluster (2026-12-04).
        builder.alterTable("instances", table -> {
            table.dropColumn("moved_from");
            table.dropColumn("move_from");
            table.dropColumn("move_restart");
            table.dropColumn("move_to_name");
            table.dropColumn("move_to");
        });
        // A notification channel sends by email, and a server's alerts fire once per state (2026-12-04).
        builder.dropTable("server_alert_latches");
        builder.alterTable("notification_channels", table -> {
            table.dropColumn("locale");
            table.dropColumn("address");
        });
        // Databases move with their app (2026-12-04).
        builder.alterTable("managed_databases", table -> {
            table.dropColumn("move_engine_id");
            table.dropColumn("move_server_id");
        });
    }
}
