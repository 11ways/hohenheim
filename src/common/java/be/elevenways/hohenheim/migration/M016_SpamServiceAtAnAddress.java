package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.migration.ForeignKeyAction;
import be.elevenways.zenit.common.orm.migration.FrozenModel;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The schema and data changes after M015_FolderFirstFill, which is published (applied on Daystrom on 2026-12-02), so
 * every later need goes into this one file.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane of the round adds its own block to up() and down(), kept
 * separable; down() undoes the blocks in the reverse order. The spam service at an address (lane hh-spam, 2026-12-01,
 * board FO138): the installation row says which spam service is used ({@code use}: own or address, none without a
 * value), the address and when its key was set, and the app Hohenheim runs its own as; the child process's own
 * columns (enabled, port, system user, heap) go. An installation that ran the child becomes "own" with no app yet:
 * the boot puts its app online with the child's data and its key (SpamserviceConnection). Down gives the child's
 * columns back, an "own" row enabled; an address and its key are lost (the key column stays, as it always held the
 * child's key).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M016_SpamServiceAtAnAddress extends HohenheimMigration {

    private static final String TABLE = "spamservice_installations";

    /** The stored token of Hohenheim's own spam service, as it stands when this migration was written. */
    private static final String OWN = "own";

    public M016_SpamServiceAtAnAddress() {
        super("2026_12_02_000002", "spam_service_at_an_address");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // The spam service at an address (lane hh-spam).
        builder.alterTable(TABLE, table -> {
            table.addColumn("use", ColumnType.STRING, column -> column.nullable(true).maxLength(16));
            table.addColumn("address", ColumnType.STRING, column -> column.nullable(true).maxLength(512));
            table.addColumn("key_set_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("instance_id", ColumnType.INTEGER,
                column -> column.nullable(true).references("instances", "id").onDelete(ForeignKeyAction.SET_NULL));
        });
        builder.data("an installation that ran the spam service as a child runs its own as an app", "1",
            M016_SpamServiceAtAnAddress::childToOwn);
        builder.alterTable(TABLE, table -> table.dropColumn("enabled"));
        builder.alterTable(TABLE, table -> table.dropColumn("port"));
        builder.alterTable(TABLE, table -> table.dropColumn("system_user_id"));
        builder.alterTable(TABLE, table -> table.dropColumn("max_heap_mb"));
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // The spam service at an address (lane hh-spam): the child's columns come back, an own one enabled.
        builder.alterTable(TABLE, table -> {
            table.addColumn("enabled", ColumnType.BOOLEAN, column -> column.nullable(true).defaultValue(false));
            table.addColumn("port", ColumnType.INTEGER, column -> column.nullable(true).defaultValue(8095));
            table.addColumn("system_user_id", ColumnType.INTEGER, column -> column.nullable(true)
                .references("system_users", "id").onDelete(ForeignKeyAction.RESTRICT));
            table.addColumn("max_heap_mb", ColumnType.INTEGER, column -> column.nullable(true).defaultValue(512));
        });
        builder.data("an installation running its own spam service runs it as the child again", "1",
            M016_SpamServiceAtAnAddress::ownToChild);
        builder.alterTable(TABLE, table -> table.dropColumn("instance_id"));
        builder.alterTable(TABLE, table -> table.dropColumn("key_set_at"));
        builder.alterTable(TABLE, table -> table.dropColumn("address"));
        builder.alterTable(TABLE, table -> table.dropColumn("use"));
    }

    private static void childToOwn(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            Rows rows = new Rows();
            FrozenModel before = new FrozenModel(TABLE, rows.id, rows.enabled, rows.use);
            for (Row row : before.find().all()) {
                if (Boolean.TRUE.equals(row.get(rows.enabled))) {
                    row.set(rows.use, OWN);
                    before.updateExisting(row);
                }
            }
        });
    }

    private static void ownToChild(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            Rows rows = new Rows();
            FrozenModel after = new FrozenModel(TABLE, rows.id, rows.enabled, rows.use);
            for (Row row : after.find().all()) {
                row.set(rows.enabled, OWN.equals(row.get(rows.use)));
                after.updateExisting(row);
            }
        });
    }

    /** The installation's columns this migration reads, at this schema point. */
    private static final class Rows {
        final IntegerField id = IntegerField.builder().name("id").build();
        final BooleanField enabled = BooleanField.builder("enabled").build();
        final StringField use = StringField.builder().name("use").build();
    }
}
