package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.generation.StoredGenerations;
import be.elevenways.zenit.common.orm.migration.M001_ZenitBaseline;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The schema changes after M018_StorageAreas, which is published, so every later need goes into this one file.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane of the round adds its own block to up() and down(), kept
 * separable, and down() undoes the blocks in the reverse order. Shared snapshots (lane hh-u8, 2026-12-03): an app's
 * snapshots are data of the app and hold no secret, so a linked master keeps them (docs/cluster.md); their
 * generation is born here, which asks the migration to run outside one transaction and after core's baseline. Nothing
 * stored changes.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class M019_SharedSnapshots extends HohenheimMigration {

    /** The shared snapshots block's kind, as its model id stands when this migration was written. */
    private static final String INSTANCE_SNAPSHOT = "hohenheim:instance_snapshot";

    public M019_SharedSnapshots() {
        // Not in one transaction and after core's baseline, as a shared kind's birth step asks (StoredGenerations).
        super("2026_12_03_000001", "shared_snapshots", false);
        dependsOn(M001_ZenitBaseline.class);
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Shared snapshots (lane hh-u8).
        StoredGenerations.birthStep(builder, INSTANCE_SNAPSHOT);
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Shared snapshots (lane hh-u8).
        StoredGenerations.unbirthStep(builder, INSTANCE_SNAPSHOT);
    }
}
