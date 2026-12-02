package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.datasource.ColumnType;
import be.elevenways.zenit.common.orm.generation.StoredGenerations;
import be.elevenways.zenit.common.orm.migration.ForeignKeyAction;
import be.elevenways.zenit.common.orm.migration.M001_ZenitBaseline;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The schema changes after M016_SpamServiceAtAnAddress, which is published, so every later need goes into this one
 * file.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane of the round adds its own block to up() and down(), kept
 * separable, and down() undoes the blocks in the reverse order. App links (lane hh-f43, 2026-12-02): one app may reach
 * another app of its server on named ports of it (instance_links: the app that reaches, the app it reaches, the
 * ports), a new table, so nothing stored changes, and down drops it with every link; an app link is a shared kind
 * (docs/cluster.md), so its generation is born here, which asks the migration to run outside one transaction and after
 * core's baseline.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M017_AppLinks extends HohenheimMigration {

    /** The app-link block's shared kind, as its model id stands when this migration was written. */
    private static final String APP_LINK = "hohenheim:instance_link";

    public M017_AppLinks() {
        // Not in one transaction and after core's baseline, as a shared kind's birth step asks (StoredGenerations).
        super("2026_12_02_000003", "app_links", false);
        dependsOn(M001_ZenitBaseline.class);
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // App links (lane hh-f43).
        builder.createTable("instance_links", table -> {
            table.id();
            table.addColumn("instance_id", ColumnType.INTEGER, column -> column.nullable(false)
                .references("instances", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("target_instance_id", ColumnType.INTEGER, column -> column.nullable(false)
                .references("instances", "id").onDelete(ForeignKeyAction.CASCADE));
            table.addColumn("ports", ColumnType.STRING, column -> column.nullable(false).maxLength(255));
            table.timestamps();
            table.unique("instance_links_pair", List.of("instance_id", "target_instance_id"));
            table.addIndex("instance_links_target", List.of("target_instance_id"));
        });
        StoredGenerations.birthStep(builder, APP_LINK);
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // App links (lane hh-f43).
        StoredGenerations.unbirthStep(builder, APP_LINK);
        builder.dropTable("instance_links");
    }
}
