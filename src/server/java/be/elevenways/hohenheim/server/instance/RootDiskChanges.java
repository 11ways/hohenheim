package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.auth.ThreadScope;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.hohenheim.server.runtime.RootDiskSizeSupport;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Brings a root disk size saved on an existing system container to it in the same save, running or stopped: on a
 * btrfs pool it is judged against what the root references, written and verified on the pool, or the save is refused
 * in words with the root as it was, so the record, the ledger and the pool agree after every save.
 *
 * AIDEV-NOTE: an after-save hook inside the save's one transaction (ChargedModel makes every instance save atomic): the
 * charge has moved by then, so a refusal here hands the ledger move back with the row, and the owner's disk budget
 * gets back exactly the difference of an accepted lowering. The daemon and the pool are asked inside that transaction
 * (as OwnedFileParts writes its file there), but within ONE declared bound, RootDiskSizeSupport.SAVE_BOUND, past which
 * the save is refused and the change undone; no count is waited for here: a pool not counted refuses a lowering and
 * lets anything else through unverified, said (IncusRootLimit's one rule).
 * AIDEV-QUESTION: ruling 6 of 2026-12-08 asks the judging read before the transaction opens; no seam runs before it
 * for both the panel's and the tools' instance update (zenit-cms ResourceMutations offers createAround, no update
 * counterpart), so the read runs inside, under the bound. A framework seam would move it out.
 *
 * AIDEV-NOTE: only a kind whose root is a folder of its pool is asked ({@link InstanceKindHandler#rootIsPoolFolder}):
 * a virtual machine's root is a disk that grows only while it is stopped, at its deploy, and the write refuses its
 * lowering (InstanceRootDiskQuota).
 *
 * AIDEV-NOTE: a save that records a size Incus already holds ({@link #recordHeld}: a native snapshot's restore brought
 * it back) moves the ledger as every save does and asks Incus and the pool nothing, so such a restore works on a
 * server whose helper cannot read a root, as every restore did before (third review of 2026-12-08).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RootDiskChanges {

    /** Context key the before-write hook hands the saved size to the after-save hook under. */
    private static final String CHANGED = "hohenheim.root-disk-changes.changed";

    /** Context key of the size the stored record held before the save, which a refused save keeps. */
    private static final String KEPT = "hohenheim.root-disk-changes.kept";

    /** The saves that record a size Incus already holds: nothing is asked of Incus or of the pool for them. */
    private static final ThreadScope HELD = new ThreadScope();

    private static volatile boolean installed;

    private RootDiskChanges() {
    }

    /**
     * Saves {@code sizeGb} as the app's root size where Incus already holds it (a snapshot's restore brought it
     * back), through the model, so the owner's disk budget is charged or handed back the difference, and without
     * asking Incus or the pool anything.
     *
     * @throws Violations the budget's refusal, the record as it was
     */
    static void recordHeld(int appId, int sizeGb) {
        InstanceModel model = Models.get(InstanceModel.class);
        Row app = Objects.requireNonNull(model.findById(appId), "no app " + appId);
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(app));
        settings.put(RootDisk.SETTING, sizeGb);
        Row written = model.createEmptyRow();
        written.set(InstanceModel.ID, appId);
        written.set(InstanceModel.SETTINGS, settings);
        HELD.run(() -> TenantWrites.inAuthorizedOperation(() -> model.updateExisting(written)));
    }

    /**
     * @param sizeGb the root size Incus is about to hold for the app
     * @param words  the refusal's words, given {@code more}, {@code limit} and {@code left} as sizes here
     * @return those words where the owner's disk budget cannot take the record keeping {@code sizeGb}, null where it
     *         can (a size at or below the record's always can)
     */
    static @Nullable Microcopy overBudget(@NonNull Row app, int sizeGb, @NonNull Microcopy words) {
        Integer recorded = RootDisk.declaredGb(InstanceModel.settingsOf(app));
        long more = sizeGb - (recorded == null ? 0L : recorded);
        if (more <= 0) {
            return null;
        }
        String bucket = Objects.requireNonNull(InstanceRootDiskQuota.ROOT_DISK.held(app)).bucket();
        Long left = OwnerBudget.DISK_GB.leftIn(bucket);
        Integer limit = OwnerBudget.DISK_GB.limitIn(bucket);
        if (left == null || limit == null || more <= left) {
            return null;
        }
        return words.withArg("more", ByteUnit.GIGABYTE.bytes(more)).withArg("limit", ByteUnit.GIGABYTE.bytes(limit))
            .withArg("left", ByteUnit.GIGABYTE.bytes(left));
    }

    /** Installs the hooks on the instance model; idempotent. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        InstanceModel.SCHEMA.addBeforeWriteHook(context -> {
            Row row = context.getRow();
            if (row == null || !row.has(InstanceModel.SETTINGS.getName())) {
                return;
            }
            Row stored = StoredRows.of(Models.get(InstanceModel.class), row);
            if (stored == null) {
                return;
            }
            Integer after = RootDisk.declaredGb(InstanceModel.settingsOf(row));
            Integer before = RootDisk.declaredGb(InstanceModel.settingsOf(stored));
            if (after == null || after.equals(before) || HELD.isActive()) {
                return;
            }
            InstanceKindHandler handler = InstanceKinds.getHandler(row.afterWrite(InstanceModel.KIND, stored));
            if (handler != null && handler.rootIsPoolFolder()) {
                context.setAttribute(CHANGED, after);
                context.setAttribute(KEPT, before);
            }
        });
        InstanceModel.SCHEMA.addAfterSaveHook(context -> {
            if (!(context.getAttribute(CHANGED) instanceof Integer sizeGb) || context.getRow() == null
                    || !(context.getRow().get(InstanceModel.ID) instanceof Integer appId)) {
                return;
            }
            apply(appId, sizeGb, context.getAttribute(KEPT) instanceof Integer kept ? kept : null);
        });
    }

    /** Hands the saved size to the runtime of a live app on an Incus server, within the save's bound. */
    private static void apply(int appId, int sizeGb, @Nullable Integer keptGb) {
        Row app = Models.get(InstanceModel.class).findById(appId);
        if (app == null) {
            return;
        }
        Row server = Models.get(HostModel.class).findById(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)));
        if (server == null || !HostModel.isIncus(server)) {
            return;
        }
        InstanceService.Resolved resolved = new InstanceService().resolve(appId);
        if (!(resolved.runtime() instanceof RootDiskSizeSupport support)) {
            return;
        }
        try {
            support.changeRootDisk(resolved.spec(), sizeGb, keptGb, RootDiskSizeSupport.SAVE_BOUND);
        } catch (IOException failed) {
            if (RootDiskSizeSupport.interrupted(failed)) {
                // A real interrupt stays one: the flag is kept and the save rolls back unworded, as a stopping
                // process expects; a call that ran out of its time is a refusal below.
                Thread.currentThread().interrupt();
                throw new UncheckedIOException(failed);
            }
            throw Violations.ofField(RootDisk.SETTING, sizeGb,
                HohenheimViolations.instanceRefusalText("root_disk_change_failed", app, failed));
        }
    }
}
