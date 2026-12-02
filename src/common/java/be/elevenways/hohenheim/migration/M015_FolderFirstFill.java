package be.elevenways.hohenheim.migration;

import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.migration.FrozenModel;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

/**
 * The schema changes after M014, which is published.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it. Each lane adds its own block to up() and down(), kept separable, so a
 * lane that lands second folds its block into the first one's M015 as M014's were folded. Folders filled once (lane
 * hh-k, 2026-12-02): a volume records when its folder's first use was settled ({@code instance_volumes.filled_at}),
 * so the first deploy that mounts it fills it whoever made the row, and a folder emptied on purpose stays empty; and
 * when a fill from the image began ({@code fill_began_at}), so a fill cut off is emptied and given again, while a
 * folder found holding files with no fill begun is its owner's and never poured into. A volume of an app that was
 * ever deployed counts as filled at its row's making (its folder holds the app's data, or was emptied on purpose), so
 * nothing is ever poured into existing data; one of an app never deployed stays unfilled and is filled by its first
 * deploy. Down drops both columns.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M015_FolderFirstFill extends HohenheimMigration {

    public M015_FolderFirstFill() {
        super("2026_12_02_000001", "folder_first_fill");
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Folders filled once (lane hh-k).
        builder.alterTable("instance_volumes", table -> {
            table.addColumn("filled_at", ColumnType.DATETIME, column -> column.nullable(true));
            table.addColumn("fill_began_at", ColumnType.DATETIME, column -> column.nullable(true));
        });
        builder.data("count every folder of an app that was ever deployed as filled", "1",
            M015_FolderFirstFill::fillDeployed);
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Folders filled once (lane hh-k).
        builder.alterTable("instance_volumes", table -> {
            table.dropColumn("fill_began_at");
            table.dropColumn("filled_at");
        });
    }

    /** Stamps every volume of an app that ever ran filled at its row's making, or now for a row that recorded none. */
    private static void fillDeployed(@NonNull Datasource datasource) {
        Db.run(datasource, () -> {
            IntegerField instanceId = IntegerField.builder().name("id").build();
            StringField status = StringField.builder().name("status").build();
            DateTimeField startedAt = DateTimeField.builder().name("started_at").build();
            FrozenModel instances = new FrozenModel("instances", instanceId, status, startedAt);
            Set<Integer> deployed = new HashSet<>();
            for (Row instance : instances.find().all()) {
                if (instance.get(startedAt) != null || !"created".equals(instance.get(status))) {
                    deployed.add(instance.get(instanceId));
                }
            }
            IntegerField volumeId = IntegerField.builder().name("id").build();
            IntegerField owner = IntegerField.builder().name("instance_id").build();
            DateTimeField createdAt = DateTimeField.builder().name("created_at").build();
            DateTimeField filledAt = DateTimeField.builder().name("filled_at").build();
            FrozenModel volumes = new FrozenModel("instance_volumes", volumeId, owner, createdAt, filledAt);
            Instant now = Now.instant();
            for (Row volume : volumes.find().where(filledAt.isNull()).all()) {
                if (!deployed.contains(volume.get(owner))) {
                    continue;
                }
                Instant made = volume.get(createdAt);
                Row written = volumes.createEmptyRow();
                written.set(volumeId, volume.get(volumeId));
                written.set(filledAt, made == null ? now : made);
                volumes.updateExisting(written);
            }
        });
    }
}
