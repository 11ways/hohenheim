package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.auth.ThreadScope;
import be.elevenways.hohenheim.server.quota.ChargedDimension;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.hohenheim.server.quota.OwnerQuota;
import be.elevenways.hohenheim.server.runtime.RootDiskSizeSupport;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.server.thread.KeyedLocks;
import be.elevenways.zenit.cms.common.resource.RowWriteCall;
import be.elevenways.zenit.cms.common.resource.RowWriter;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Brings a root disk size saved on an existing system container to it in the same save, running or stopped: on a
 * btrfs pool it is judged against what the root references, written and verified on the pool, or the save is refused
 * in words with the root as it was, so the record, the ledger and the pool agree after every save.
 *
 * AIDEV-NOTE: a save through the instance resource (the panel's form, its cells, the assistant's app tools through
 * ResourceWrites.update) asks the daemon and the pool BEFORE its write transaction opens ({@link #aroundUpdate}, the
 * resource's wrapped update), so no other write of the database waits on another machine; the row is written after,
 * and a write that then fails (a hook's or the ledger's refusal, a save that landed meanwhile, a failed commit) puts
 * back what Incus held before. A save that reaches the model without the resource (a direct Models save) is still
 * brought to Incus by the after-save hook inside its transaction, within ONE declared bound,
 * RootDiskSizeSupport.SAVE_BOUND, past which the save is refused and the change undone; the charge has moved by
 * then, so a refusal there hands the ledger move back with the row. No count is waited for either way: a pool not
 * counted refuses a lowering and lets anything else through unverified, said (IncusRootLimit's one rule).
 * AIDEV-NOTE: ruling 6 of 2026-12-08 asked the judging read before the transaction opens; zenit-cms
 * RowBuilder.updateAround is the seam that does it for every resource writer (it answers the AIDEV-QUESTION that
 * stood here). The wrapped path judges the owner's disk budget for a raise first, in the ledger's own words, as an
 * undo of a raise is a lowering that a pool which cannot be read refuses.
 *
 * AIDEV-NOTE: the review of F2 (2026-12-09): the wrapped saves of ONE app go one at a time, the outside work and the
 * row write together ({@link #SAVING}), and each judges the record as it is stored once its turn comes, so two
 * overlapping saves end with the record and Incus equal. An undo puts back only the size its own save wrote; one
 * that fails is said in the refusal itself (that the root stays at its size on the server and saving the size again
 * applies it). A save that changes the app's kind or server with the size does no outside work: what Incus is asked
 * is resolved from the record, so it goes the after-save hook's way, as on origin. A direct model save cannot take
 * {@link #SAVING}: it holds the row inside its transaction, which a wrapped save waits for while holding the lock.
 *
 * AIDEV-NOTE: only a kind whose root is a folder of its pool is asked ({@link InstanceKindHandler#rootIsPoolFolder}):
 * a virtual machine's root is a disk that grows only while it is stopped, at its deploy, and the write refuses its
 * lowering (InstanceRootDiskQuota).
 *
 * AIDEV-NOTE: a save that records a size Incus already holds ({@link #recordHeld}: a native snapshot's restore brought
 * it back; {@link #aroundUpdate}: its change was made before the transaction) moves the ledger as every save does and
 * asks Incus and the pool nothing, so such a restore works on a server whose helper cannot read a root, as every
 * restore did before (third review of 2026-12-08).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RootDiskChanges {

    /** Context key the before-write hook hands the saved size to the after-save hook under. */
    private static final String CHANGED = "hohenheim.root-disk-changes.changed";

    /** Context key of the size the stored record held before the save, which a refused save keeps. */
    private static final String KEPT = "hohenheim.root-disk-changes.kept";

    /** The apps whose save on this thread records a size Incus already holds: nothing is asked of Incus for them. */
    private static final ThreadScope.Keyed<Integer> HELD = new ThreadScope.Keyed<>();

    /** One wrapped save of an app at a time, per app id: its outside work, its row write and its undo together. */
    private static final KeyedLocks<Integer> SAVING = new KeyedLocks<>();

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
        HELD.run(appId, () -> TenantWrites.inAuthorizedOperation(() -> model.updateExisting(written)));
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
        OwnerQuota.Shortfall full = OwnerBudget.DISK_GB.shortIn(bucket, more);
        if (full == null) {
            return null;
        }
        return words.withArg("more", ByteUnit.GIGABYTE.bytes(more))
            .withArg("limit", ByteUnit.GIGABYTE.bytes(full.limit()))
            .withArg("left", ByteUnit.GIGABYTE.bytes(full.left()));
    }

    /**
     * The instance resource's wrapped update: once no other wrapped save of the app runs, a root size saved on a
     * system container is judged against the owner's disk budget, then brought to Incus and its pool before the
     * write's transaction opens, then the row is written as Incus already holding it; a write that throws puts back
     * what Incus held before and passes the throw on, said to hold an undo that failed.
     *
     * @return the key the framework's write answered
     * @throws Violations the budget's or the root's refusal, nothing written
     */
    public static @NonNull Object aroundUpdate(@NonNull RowWriteCall call, @NonNull RowWriter framework) {
        Row loaded = Objects.requireNonNull(call.record(), "an update has its record");
        if (!(loaded.get(InstanceModel.ID) instanceof Integer appId)) {
            return framework.write(call);
        }
        try (KeyedLocks.Held held = SAVING.hold(appId)) {
            // Judged on the record as stored now, its turn come: a save that landed while this one waited is what
            // this one changes from (the write itself refuses a stale entry).
            Row stored = StoredRows.byId(Models.get(InstanceModel.class), appId);
            if (stored == null) {
                return framework.write(call);
            }
            OperationInput.Values merged = call.mergedOver(stored);
            if (!resolvedAsStored(stored, merged)) {
                return framework.write(call);
            }
            Integer sizeGb = changedSize(stored, RawValues.map(merged.get(InstanceModel.SETTINGS)),
                stored.get(InstanceModel.KIND));
            if (sizeGb == null) {
                return framework.write(call);
            }
            Integer keptGb = RootDisk.declaredGb(InstanceModel.settingsOf(stored));
            requireBudget(stored, sizeGb, keptGb);
            RootDiskSizeSupport.Undo undo = apply(appId, sizeGb, keptGb);
            AtomicReference<Object> written = new AtomicReference<>();
            try {
                HELD.run(appId, () -> written.set(framework.write(call)));
            } catch (RuntimeException failed) {
                Microcopy unput = undo(stored, undo, failed);
                throw unput == null ? failed : saying(failed, unput);
            } catch (Error failed) {
                undo(stored, undo, failed);
                throw failed;
            }
            return Objects.requireNonNull(written.get(), "the framework's update answers its key");
        }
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
            if (stored == null || HELD.isActive(stored.get(InstanceModel.ID))) {
                return;
            }
            Integer after = changedSize(stored, InstanceModel.settingsOf(row),
                row.afterWrite(InstanceModel.KIND, stored));
            if (after != null) {
                context.setAttribute(CHANGED, after);
                context.setAttribute(KEPT, RootDisk.declaredGb(InstanceModel.settingsOf(stored)));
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

    /**
     * @param settings the settings the save leaves on the app
     * @param kind     the kind the save leaves the app of
     * @return the root size a save of {@code settings} over {@code stored} brings to its pool, null where it changes
     *         no size there
     */
    private static @Nullable Integer changedSize(@NonNull Row stored, @NonNull Map<String, Object> settings,
                                                 @Nullable String kind) {
        Integer after = RootDisk.declaredGb(settings);
        if (after == null || after.equals(RootDisk.declaredGb(InstanceModel.settingsOf(stored)))) {
            return null;
        }
        InstanceKindHandler handler = InstanceKinds.getHandler(kind);
        return handler != null && handler.rootIsPoolFolder() ? after : null;
    }

    /**
     * @return whether the save leaves the app of the kind and on the server it is stored with, so that what Incus is
     *         asked before the write, resolved from the stored record, is what the save leaves
     */
    private static boolean resolvedAsStored(@NonNull Row stored, OperationInput.@NonNull Values merged) {
        Object kind = merged.get(InstanceModel.KIND);
        Object host = merged.get(InstanceModel.HOST_ID);
        return (kind == null || String.valueOf(kind).equals(stored.get(InstanceModel.KIND)))
            && (host == null || HostModel.canonicalHostId(host)
                == HostModel.canonicalHostId(stored.get(InstanceModel.HOST_ID)));
    }

    /**
     * Refuses a raise the owner's disk budget cannot take, as the save's ledger would, before Incus is asked.
     *
     * @throws Violations the budget's refusal
     */
    private static void requireBudget(@NonNull Row stored, int sizeGb, @Nullable Integer keptGb) {
        ChargedDimension.Charge held = InstanceRootDiskQuota.ROOT_DISK.held(stored);
        if (held != null) {
            OwnerBudget.DISK_GB.requireRoom(held.bucket(), sizeGb - (keptGb == null ? 0L : keptGb));
        }
    }

    /**
     * Hands the saved size to the runtime of a live app on an Incus server, within the save's bound.
     *
     * @return how to put back what Incus held before
     */
    private static RootDiskSizeSupport.@NonNull Undo apply(int appId, int sizeGb, @Nullable Integer keptGb) {
        Row app = Models.get(InstanceModel.class).findById(appId);
        if (app == null) {
            return RootDiskSizeSupport.Undo.NOTHING;
        }
        Row server = Models.get(HostModel.class).findById(HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID)));
        if (server == null || !HostModel.isIncus(server)) {
            return RootDiskSizeSupport.Undo.NOTHING;
        }
        InstanceService.Resolved resolved = new InstanceService().resolve(appId);
        if (!(resolved.runtime() instanceof RootDiskSizeSupport support)) {
            return RootDiskSizeSupport.Undo.NOTHING;
        }
        try {
            return support.changeRootDisk(resolved.spec(), sizeGb, keptGb, RootDiskSizeSupport.SAVE_BOUND);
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

    /**
     * Puts back what Incus held before a wrapped save whose row was not written; where that fails, what Incus and the
     * record hold is logged and returned.
     *
     * @return the words of an undo that failed, null once Incus holds what it held before or was left as another
     *         writer left it
     */
    private static @Nullable Microcopy undo(@NonNull Row stored, RootDiskSizeSupport.@NonNull Undo undo,
                                            @NonNull Throwable failed) {
        Microcopy unput;
        try {
            unput = undo.undo();
        } catch (InterruptedIOException interrupted) {
            Thread.currentThread().interrupt();
            failed.addSuppressed(interrupted);
            Blast.log("ROOT DISK: the root size of", InstanceModel.nameOf(stored), "was not put back after its save"
                + " failed - interrupted");
            return null;
        }
        if (unput != null) {
            Blast.log("ROOT DISK: the root size of", InstanceModel.nameOf(stored), "was not put back after its save"
                + " failed -", HohenheimViolations.textOf(unput));
        }
        return unput;
    }

    /**
     * The save's own failure, carrying the words of its undo that failed after its own, so the operator reads where
     * the root stays and how to apply it wherever the refusal is shown: a refusal keeps its reason, a violation list
     * gains a form line, and any other failure becomes a form refusal in its words caused by it.
     */
    private static @NonNull RuntimeException saying(@NonNull RuntimeException failed, @NonNull Microcopy unput) {
        if (failed instanceof DomainRefusal refusal) {
            DomainRefusal said = new DomainRefusal(refusal.raisedBy(), refusal.reason(),
                String.valueOf(refusal.getMessage()), refusal.field(),
                Microcopy.concat(List.of(refusal.shown(), Microcopy.literal(" "), unput)), refusal.subject());
            said.initCause(refusal);
            return said;
        }
        Violations said = failed instanceof Violations refused ? refused
            : Violations.ofForm(HohenheimViolations.wordsOf(failed));
        said.addAll(Violations.ofForm(unput));
        if (said != failed) {
            said.initCause(failed);
        }
        return said;
    }
}
