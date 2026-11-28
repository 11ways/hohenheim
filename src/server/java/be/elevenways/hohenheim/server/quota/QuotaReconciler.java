package be.elevenways.hohenheim.server.quota;

import be.elevenways.hohenheim.server.quota.ChargedDimension.Charge;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.quota.QuotaLedgerModel;
import be.elevenways.zenit.common.orm.quota.Quotas;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * THE drift correction for every quota dimension {@link ChargedModel} declares -- the
 * instance tier's slot, owner-memory, host-memory and root-disk buckets, and the device,
 * preview, site and database buckets: what the live rows say each bucket holds is the truth,
 * and the ledger is moved to it.
 *
 * AIDEV-NOTE: this class names NO dimension. Truth is every declared dimension's
 * {@link ChargedDimension#reconciled} over its model's live rows -- the very charges the
 * release paths hand back -- and the candidates are every ledger row under a declared
 * dimension's prefix, so a leaked bucket no row names (an owner whose only create failed, a
 * host that is gone) is corrected to zero. A new dimension is reconciled by being declared.
 *
 * AIDEV-NOTE: widened from the instance tier alone on 2026-09-23. A managed-database slot
 * leaked forever when two concurrent creates of one name both reserved and the loser's
 * insert failed (DatabaseService.insertRecord now runs in one transaction, so that shape
 * rolls back), and nothing could ever repair a leak in any dimension but the instance
 * one. Each dimension's truth is computed from the very stamps its release path hands back
 * ({@code quota_bucket}, {@code root_disk_bucket}, a stampless row falling to the operator
 * bucket of the same dimension exactly as the releases do), so a correction can never
 * disagree with what a later delete will release.
 *
 * AIDEV-NOTE: this exists because the charge hook cannot see a refusal that comes AFTER it.
 * Since 2026-09-24 the dimensions of one model share ONE hook ({@link ChargedModel}) that
 * unwinds its own moves when a later dimension refuses -- so the robbedoes shape of
 * 2026-09-01 ({@code owner_mem_mb} exactly 512 MB above the live bookings and
 * {@code instances} 15 against 14 live rows: an owner-side spend followed by a host-side
 * {@code host_capacity_reached}) no longer arises, and since every charged save is one
 * transaction no refusal after the hook leaves a move behind either. What remains is the drift
 * already sitting in a deployed ledger and a hookless write that moves a charge outside one
 * transaction (a set-based soft delete, ChargedModel's class note); this lane covers them.
 *
 * TRUTH, precisely: a bucket's expected value is the sum of the declared dimensions'
 * reconciled charges over LIVE rows only; a live row mid-migration also accounts for its
 * open window's booking on the destination host ({@code migrate_reserved_mb}). Candidates
 * are every ledger row under a declared prefix, so an owner whose last record is gone is
 * corrected to zero rather than left holding a leak no live row could name.
 *
 * AIDEV-NOTE: a bucket is corrected in ONE transaction that first locks the bucket's ledger row
 * (on SQLite the write transaction is the lock) and only then reads the rows again: a create
 * charges its bucket and lands its row in one transaction (ChargedModel makes every charged
 * save atomic), so it either committed before the lock, and the second read counts its row and
 * its charge, or it waits on the lock until the correction committed, and then charges on top
 * of it. The first read only names the candidates. Before, a reconcile read the rows, then the
 * ledger, then wrote, none of it in one transaction: a create landing between the row read
 * and the ledger read was released as a leak, on SQLite too, and an over-release is the shape
 * that ZEROES a bucket and wipes every other live workload's booking in it.
 *
 * Localization: bucket keys are machine tokens and every line here is an operator log.
 */
public final class QuotaReconciler {

    private QuotaReconciler() {
    }

    /** One bucket the ledger disagreed with the live rows about. */
    public record Correction(@NonNull String bucket, long was, long now) {}

    /**
     * The outcome of one reconcile.
     *
     * @param corrections every bucket that was moved, in scan order
     */
    public record Result(@NonNull List<Correction> corrections) {}

    /**
     * Recompute every quota bucket from the rows and correct every one that disagrees.
     *
     * AIDEV-NOTE: the device and root-disk halves of the DISK bucket are one sum: both
     * {@code InstanceDeviceQuota} (a disk device's size, on any device row) and
     * {@code InstanceRootDiskQuota} (a LIVE instance's declared root GB) charge the same
     * owner bucket, so reconciling either alone would "correct" the other half away.
     */
    public static @NonNull Result reconcile() {
        Map<String, Long> candidates = expectedBuckets();
        Map<String, Long> ledger = Quotas.usedOf(candidates.keySet());
        List<Correction> corrections = new ArrayList<>();
        for (Map.Entry<String, Long> entry : candidates.entrySet()) {
            if (entry.getValue().equals(ledger.get(entry.getKey()))) {
                continue;
            }
            Correction correction = correct(entry.getKey());
            if (correction != null) {
                corrections.add(correction);
                Blast.log("QUOTA: reconciled bucket", correction.bucket(), "from", correction.was(), "to",
                    correction.now(), "- the ledger disagreed with the rows");
            }
        }
        return new Result(corrections);
    }

    /**
     * Corrects one bucket under its ledger row's lock, judged on the rows read after the lock.
     *
     * @return the correction, null when the bucket agreed by then
     */
    private static @Nullable Correction correct(@NonNull String bucket) {
        return Models.get(QuotaLedgerModel.class).getResolvedDatasource().inTransaction(() -> {
            Models.get(QuotaLedgerModel.class).find().noCache().where(QuotaLedgerModel.BUCKET_KEY.eq(bucket))
                .forUpdateWhenLockable().first();
            long truth = expectedBuckets().getOrDefault(bucket, 0L);
            long used = Quotas.usedOf(bucket);
            if (used == truth) {
                return null;
            }
            if (used > truth) {
                Quotas.release(bucket, used - truth);
            } else {
                Quotas.reserve(bucket, truth - used, Long.MAX_VALUE);
            }
            return new Correction(bucket, used, truth);
        });
    }

    /** What every reachable bucket of every dimension SHOULD hold. */
    private static @NonNull Map<String, Long> expectedBuckets() {
        Map<String, Long> expected = new LinkedHashMap<>();
        Set<String> prefixes = ChargedModel.prefixes();
        for (Row ledger : Models.get(QuotaLedgerModel.class).find().all()) {
            String key = ledger.get(QuotaLedgerModel.BUCKET_KEY);
            if (key == null) {
                continue;
            }
            for (String prefix : prefixes) {
                if (key.startsWith(prefix)) {
                    expected.putIfAbsent(key, 0L);
                    break;
                }
            }
        }
        for (ChargedModel model : ChargedModel.values()) {
            for (Row row : model.liveRows()) {
                for (ChargedDimension dimension : model.dimensions()) {
                    for (Charge charge : dimension.reconciled(row)) {
                        expected.merge(charge.bucket(), charge.amount(), Long::sum);
                    }
                }
            }
        }
        return expected;
    }
}
