package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.migration.M002_ZenitPostSquash;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import be.elevenways.zenit.common.orm.migration.PeerRecordSchema;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The schema and data changes of the round after M012, which is published, so every later need of the round goes into
 * this one file.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane of the round adds its own block to up() and down(), kept
 * separable. Named list bases (the join of 2026-11-30): a shared row now tells the named bases it is in (zenit:bases,
 * SharedRows.BASES), and a master lists a held row under a named base only when told; the rows a master kept before
 * carry no told bases and would list nothing there, so every kept model in step is taken again at the next sync
 * (PeerRecordSchema.retakeStep), whose digest compare rewrites each row with its bases. Down has every model taken
 * again as well, under whichever rule then runs.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M013_KeptRowsRetakenWithBases extends HohenheimMigration {

    public M013_KeptRowsRetakenWithBases() {
        super("2026_11_30_000002", "kept_rows_retaken_with_bases");
        // The retake step writes core's kept states (zenit_peer_models), born by its post-squash migration.
        dependsOn(M002_ZenitPostSquash.class);
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Named list bases (the join): every kept model in step is taken again, now with the bases each row is in.
        PeerRecordSchema.retakeStep(builder, "a shared row tells the named bases it is in");
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Named list bases (the join): every kept model in step is taken again, under the rule that then runs.
        PeerRecordSchema.retakeStep(builder, "the bases a shared row tells are rolled back");
    }
}
