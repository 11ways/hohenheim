package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.Collection;
import java.util.List;

/**
 * The turn one backup of an app has from its capture until it was sent, read back and kept: what keeps a second backup
 * of that app, and every removal of the app or its data, away from it once it let go of the app's own claim
 * ({@link InstanceOperationLock}). Nothing else of the app waits for it: it is stopped, changed, released and asked
 * while its backup is sent.
 *
 * AIDEV-NOTE: a lease on the control-plane database, as the claim is, so it excludes a rival controller too and ends by
 * itself with a holder that died.
 *
 * AIDEV-NOTE: lock order. It is TAKEN only while the app's claim is held and free ({@link #take} never waits), and
 * WAITED FOR only while holding nothing ({@link #await}): a restore holds the claim and takes a backup of its own inside
 * it, which a backup that queued for that claim holding the turn would have refused.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class BackupTurn {

    private static final LeaseKeys KEYS = LeaseKeys.declare(HohenheimIds.id("instance_backup"),
        "hohenheim_backup_");

    private BackupTurn() {
    }

    /** @return the app's turn, null while another backup of it has it; the caller holds the app's claim */
    static @Nullable Lease take(int appId) {
        return leases().tryAcquire(KEYS.key(appId));
    }

    /**
     * Waits until no other backup of the app has the turn, taking none.
     *
     * @throws Violations {@code instance_backup_running} when one still has it after {@code atMost}
     */
    static void await(@NonNull Row app, @NonNull Duration atMost) {
        Lease free = leases().acquire(KEYS.key(app.get(InstanceModel.ID)), Math.toIntExact(atMost.toSeconds()));
        if (free == null) {
            throw busy(app);
        }
        free.release();
    }

    /** @return whether a backup of any of these apps has its turn now, on any controller */
    public static boolean anyHeld(@NonNull Collection<Integer> appIds) {
        List<String> keys = appIds.stream().map(KEYS::key).toList();
        return !keys.isEmpty() && leases().anyHeld(keys);
    }

    /** @return the refusal of a second backup of the app while one is made or sent */
    static @NonNull Violations busy(@NonNull Row app) {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("instance_backup_running")
            .withArg("name", InstanceModel.nameOf(app)));
    }

    private static @NonNull Leases leases() {
        return Leases.of(Models.get(InstanceModel.class).getResolvedDatasource());
    }
}
