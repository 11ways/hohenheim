package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The schema changes after M021_AppMoves, which a deploy publishes.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane adds its own block to up() and down(), kept separable, and
 * down() undoes the blocks in the reverse order. An in-place restore and a new app a restore or a copy makes survive
 * a restart (2026-12-04): the restore records its way back (a daemon-side snapshot's name or a controller folder),
 * the status it hands back, whether it restarts, the backup taken before it and whether its data is to be put back
 * (instances.restore_way_back, restore_settled, restore_restart, restore_backup_id, restore_put_back), and a new app
 * whether it is still landing and what a copy made at its server (instances.landing, landing_made), so a restart puts
 * the guest back or takes back exactly what the half-made app made; null and false outside one, so nothing stored
 * changes, and down() drops the seven. The folders and named volumes an in-place restore replaces beside the machine
 * keep their way back in the same journal (instances.restore_made, 2026-12-04, G4), null outside one.
 * A moved app's addresses are forwarded by the server it left (2026-12-04): the record a move away leaves in the
 * trash keeps until when that server's proxy forwards them and the public address it forwards them to
 * (instances.forward_until, forward_to), two nullable columns, so nothing stored changes, and down() drops them.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M022_GuestRestoreJournal extends HohenheimMigration {

    public M022_GuestRestoreJournal() {
        super("2026_12_04_000003", "guest_restore_journal");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // An in-place restore and a new app a restore or a copy makes survive a restart (2026-12-04).
        builder.alterTable("instances", table -> {
            table.addColumn("restore_way_back", ColumnType.STRING, column -> column.nullable(true).maxLength(1024));
            table.addColumn("restore_settled", ColumnType.STRING, column -> column.nullable(true).maxLength(32));
            table.addColumn("restore_restart", ColumnType.BOOLEAN,
                column -> column.nullable(true).defaultValue(false));
            table.addColumn("restore_backup_id", ColumnType.INTEGER, column -> column.nullable(true));
            table.addColumn("restore_put_back", ColumnType.BOOLEAN,
                column -> column.nullable(true).defaultValue(false));
            table.addColumn("landing", ColumnType.BOOLEAN, column -> column.nullable(true).defaultValue(false));
            table.addColumn("landing_made", ColumnType.TEXT, column -> column.nullable(true));
        });
        // The folders and named volumes an in-place restore replaces keep their way back in its journal (G4).
        builder.alterTable("instances", table -> table.addColumn("restore_made", ColumnType.TEXT,
            column -> column.nullable(true)));
        // A moved app's addresses are forwarded by the server it left (2026-12-04).
        builder.alterTable("instances", table -> {
            table.addColumn("forward_until", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("forward_to", ColumnType.STRING, column -> column.nullable(true).maxLength(64));
        });
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // A moved app's addresses are forwarded by the server it left (2026-12-04).
        builder.alterTable("instances", table -> {
            table.dropColumn("forward_to");
            table.dropColumn("forward_until");
        });
        // The folders and named volumes an in-place restore replaces keep their way back in its journal (G4).
        builder.alterTable("instances", table -> table.dropColumn("restore_made"));
        // An in-place restore and a new app a restore or a copy makes survive a restart (2026-12-04).
        builder.alterTable("instances", table -> {
            table.dropColumn("landing_made");
            table.dropColumn("landing");
            table.dropColumn("restore_put_back");
            table.dropColumn("restore_backup_id");
            table.dropColumn("restore_restart");
            table.dropColumn("restore_settled");
            table.dropColumn("restore_way_back");
        });
    }
}
