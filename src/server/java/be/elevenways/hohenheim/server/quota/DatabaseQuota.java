package be.elevenways.hohenheim.server.quota;

import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The per-owner MANAGED DATABASE count quota: one slot per database record, charged through
 * {@link ChargedModel#DATABASES}.
 *
 * WHY it is not redundant with the instance quota, which a database already spends: the
 * engine container IS an instance and IS charged as one ({@code TenantDatabases.allocate}
 * -> {@code DatabaseInstances.reserveEngineRow}, attributed to the database's owner).
 * So a database costs one instance slot -- but an instance slot is a WORKLOAD
 * slot, and an owner spends those on game servers and stacks too, so "five databases per
 * tenant" is not expressible through it and never will be. A managed database is also a
 * different KIND of cost: credentials, a data volume, backups and a restore surface, none
 * of which the instance count knows about. The two dimensions are charged together and
 * both must fit; neither substitutes for the other.
 *
 * AIDEV-NOTE: a database goes to the trash only with the app a move to another server took out of service
 * (DatabaseModel.SOFT_DELETE): that trash transition releases its slot and the untrash with the app claims one again
 * against the owner derived now, as InstanceQuota's does. Every other removal is a HARD delete
 * ({@code DatabaseService.destroy}, and {@code TenantDatabases.abandon}'s criteria delete for a half-finished
 * allocation), whose release lane is the remove pairing.
 *
 * AIDEV-NOTE: the charge happens at the row INSERT, which in the tenant funnel is BEFORE
 * the creator's manage grant is planted -- so the owner is derived from the ACTING context
 * ({@code HohenheimAccess.creationOwnerSubjects}), which is the same answer
 * {@code grantCreatorManage} plants a moment later, deliberately one derivation.
 *
 * Localization: the refusal is a Microcopy-backed violation; bucket keys are machine tokens.
 */
public final class DatabaseQuota {

    /** One slot per live database record; the trash with a moved app releases it, the untrash claims it again. */
    public static final ChargedDimension DATABASES =
        new OwnerDimension("databases", OwnerBudget.DATABASES, DatabaseModel.QUOTA_BUCKET) {

            @Override
            protected long heldAmount(@NonNull Row stored) {
                return 1;
            }

            @Override
            public @Nullable Charge claim(@NonNull Row row, @Nullable Row stored,
                                          @NonNull Transition transition) {
                return switch (transition) {
                    case CREATE, RESTORE -> this.forCreationOwner(1);
                    case REBOOK -> this.held(stored);
                };
            }
        };

    private DatabaseQuota() {
    }
}
