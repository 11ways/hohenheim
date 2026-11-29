package be.elevenways.hohenheim.migration;

import be.elevenways.zenit.common.orm.migration.M002_ZenitPostSquash;
import be.elevenways.zenit.common.orm.migration.MigrationBuilder;
import be.elevenways.zenit.common.orm.migration.PeerRecordSchema;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The schema and data changes of the round after M010, which is published (applied on two test servers on
 * 2026-11-29), so every later need of the round goes into this one file.
 *
 * AIDEV-NOTE: OPEN until a deploy applies it; each lane of the round adds its own block to up() and down(), kept
 * separable. Shared records (lane unified-4): a shared row leaves its owner without its secrets
 * (StoredDocumentValues.withoutSecrets), and the master keeps none, so every kept model in step is taken again at the
 * next sync (PeerRecordSchema.retakeStep), which drops each secret kept before the rule; a model marked went back
 * keeps its rows until a person decides. Down has every model taken again as well, under whichever rule then runs:
 * a secret the rule dropped is not brought back by a rollback, as it never belonged on the master.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class M011_SharedRowsRetakenWithoutSecrets extends HohenheimMigration {

    public M011_SharedRowsRetakenWithoutSecrets() {
        super("2026_11_29_000002", "shared_rows_retaken_without_secrets");
        // The retake step writes core's kept states (zenit_peer_models), born by its post-squash migration.
        dependsOn(M002_ZenitPostSquash.class);
    }

    @Override
    public void up(@NonNull MigrationBuilder builder) {
        // Shared records (lane unified-4): every kept model in step is taken again, without the secrets kept before.
        PeerRecordSchema.retakeStep(builder, "a shared row leaves its owner without its secrets");
    }

    @Override
    public void down(@NonNull MigrationBuilder builder) {
        // Shared records (lane unified-4): every kept model in step is taken again, under the rule that then runs.
        PeerRecordSchema.retakeStep(builder, "the rule of what a shared row leaves its owner with is rolled back");
    }
}
