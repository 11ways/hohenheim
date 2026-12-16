package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.ListedPort;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.ObjIntConsumer;

/**
 * THE way a saved settings change reaches a LIVE workload: new {@code memory_limit_mb} or {@code cpu_limit} ceilings
 * and new published ports are applied (in place where its runtime updates them so, else by making the workload anew),
 * and a setting its kind declares restart-bound ({@link InstanceKindHandler#restartBound}) restarts it.
 *
 * AIDEV-NOTE: this exists because the two tiers disagreed, and only one of them was
 * right. Saving a Memory limit on {@code /admin/databases} reprovisions
 * (the {@code DatabaseParts} update -> {@code provisionInBackground} -> recreate), while
 * saving the same number on an INSTANCE persisted the setting and MOVED THE BOOKING --
 * both ledgers, host and owner, through the write hooks -- while the daemon kept applying
 * the old {@code HostConfig.Memory} until somebody happened to press Restart. That breaks
 * the invariant the whole capacity design rests on ({@code ResourceLimits}: "a workload
 * physically cannot exceed its own booking"): for the length of that gap the charge was
 * the new number and the cap was the old one. Proven on production robbedoes 2026-09-01,
 * where the activity log for such a save reads as a lone {@code update hohenheim:instance}.
 *
 * AIDEV-NOTE: whether new ceilings need the workload made anew is the RUNTIME's fact
 * ({@link InstanceRuntime#updatesCeilingsInPlace}), asked when they are applied: a Docker cgroup ceiling is stamped
 * at create, an Incus container's moves while it runs (measured on daystrom 2026-12-04, process ids and uptime
 * unchanged). A restart-bound setting is the KIND's fact: on Incus a NIC's new MAC is hot-plugged with the guest's
 * interface left down (measured: eth0 DOWN, no address) and {@code security.nesting} is accepted on a running
 * container and only takes effect at its next start, so either is applied by a restart, which converges the
 * definition while the workload is off. A restart applies the ceilings too, so it wins over them.
 *
 * AIDEV-NOTE: published ports used to wait for somebody's restart as the ceilings once did: the save stored them and
 * nothing claimed or published them. Whether they reach a running workload in place is the RUNTIME's fact as well
 * ({@link InstanceRuntime#updatesPublicationsInPlace}); the ports apply brings moved ceilings along, so a save moving
 * both is one apply.
 *
 * The rule, and it is the DATABASE tier's rule verbatim: an unchanged setting is a no-op
 * (a recreate drops every live connection, so "the operator pressed Save" must never mean
 * "bounce the workload"), and a STOPPED workload only persists -- it has no container
 * carrying a stale definition, and the next start reads the stored settings anyway.
 * AIDEV-NOTE: a root disk size is not applied here but in the save itself (RootDiskChanges): a system container's on
 * a btrfs pool is changed and verified on its pool before the save stands, running or stopped, so a refusal refuses
 * the save.
 *
 *
 * Localization: nothing here is user-facing text; the consequence is NAMED on the form by the limits section's note,
 * the Ports section's note ({@code HohenheimFormSections.portsNote}) and by each restart-bound setting's help.
 */
public final class InstanceResize {

    /** What a save asks of the live workload. */
    public enum Apply {

        /** Nothing the running workload carries moved, or nothing runs. */
        NONE,

        /** The memory or cpu ceiling moved. */
        CEILINGS,

        /** The published ports moved, and maybe the ceilings with them: the apply brings both. */
        PORTS,

        /** A setting the workload takes only by a restart moved. */
        RESTART,

        /** Only who may reach it moved: the kernel's rules, applied without touching the workload (PortReach). */
        REACH
    }

    /**
     * The stored statuses that mean a container exists and is carrying the OLD definition.
     *
     * AIDEV-NOTE: {@code error} is deliberately absent. A record in error may or may not
     * have a container, its status says nothing about which, and an automatic deploy of a
     * workload an operator is already looking at a failure on is a surprise rather than a
     * fix -- the Deploy row action is right there.
     */
    private static final Set<String> LIVE_STATUSES =
        Set.of(InstanceModel.STATUS_RUNNING, InstanceModel.STATUS_STARTING);

    /**
     * THE apply lane, as a seam so a hermetic test can observe the decision without a
     * daemon; production always holds {@link #applyNow}.
     */
    private static volatile ObjIntConsumer<Apply> applier = InstanceResize::applyNow;

    private InstanceResize() {
    }

    /**
     * What the saved settings ask of the live workload.
     *
     * AIDEV-NOTE: a changed {@code memory_reserved_mb} alone is NOT a ceiling change, by the owner's rule: the
     * reservation is what the host books, which the write moves at once, and the Docker soft limit it also sets reaches
     * a running container only at its next deploy or restart. The form section and the field's help say exactly that.
     *
     * @param before       the settings map the stored row carried
     * @param after        the settings map the write is landing
     * @param storedStatus the status of the STORED row -- what the daemon is running now
     * @param kind         the workload's kind, which reads what of the settings it takes only by a restart
     */
    public static @NonNull Apply applyOf(@Nullable Map<String, Object> before, @Nullable Map<String, Object> after,
                                         @Nullable String storedStatus, @Nullable InstanceKindHandler kind) {
        if (!isLive(storedStatus)) {
            return Apply.NONE;
        }
        Map<String, Object> old = before == null ? Map.of() : before;
        Map<String, Object> fresh = after == null ? Map.of() : after;
        if (kind != null && !Objects.equals(kind.restartBound(old), kind.restartBound(fresh))) {
            return Apply.RESTART;
        }
        if (kind != null && !Objects.equals(withoutSources(kind.publishedPorts(old)),
                withoutSources(kind.publishedPorts(fresh)))) {
            return Apply.PORTS;
        }
        boolean reach = kind != null && (!Objects.equals(kind.publishedPorts(old), kind.publishedPorts(fresh))
            || !Objects.equals(old.get(ListedPort.FIELD), fresh.get(ListedPort.FIELD))
            || ListedPort.onlyListed(old) != ListedPort.onlyListed(fresh));
        ResourceLimits oldLimits = ResourceLimits.fromSettings(old);
        ResourceLimits freshLimits = ResourceLimits.fromSettings(fresh);
        boolean ceilings = !(Objects.equals(oldLimits.memoryMb(), freshLimits.memoryMb())
            && Objects.equals(oldLimits.cpus(), freshLimits.cpus())
            && Objects.equals(oldLimits.swapMb(), freshLimits.swapMb())
            && Objects.equals(oldLimits.processes(), freshLimits.processes())
            && Objects.equals(oldLimits.shmMb(), freshLimits.shmMb()));
        // Who may reach it alone is the kernel's, applied in place; with a ceiling, the ports apply brings both.
        return reach ? (ceilings ? Apply.PORTS : Apply.REACH) : ceilings ? Apply.CEILINGS : Apply.NONE;
    }

    /** @return the kind's published ports as their numbers alone, who may reach each left out, nested lists too */
    private static @Nullable Object withoutSources(@Nullable Object ports) {
        if (ports instanceof PublishedPort published) {
            return published.withFrom(null);
        }
        if (!(ports instanceof List<?> list)) {
            return ports;
        }
        List<Object> numbers = new ArrayList<>(list.size());
        for (Object port : list) {
            numbers.add(withoutSources(port));
        }
        return numbers;
    }

    /** @return whether {@code status} means a workload is running the definition it was last given */
    public static boolean isLive(@Nullable String status) {
        return LIVE_STATUSES.contains(status);
    }

    /**
     * Apply what the save asks of the live workload once the caller's write has COMMITTED.
     *
     * AIDEV-NOTE: afterCommit, for the reason ProvisionedRecords#resize records: the
     * deploy reads the row on its own connection, so one scheduled from inside the CMS
     * mutation transaction would apply the OLD definition it was fired to replace. The work
     * itself then rides a virtual thread because it is live daemon work and the operator's
     * form submit must not hold on it -- a failed deploy or restart stamps the record
     * {@code error} with its named refusal, which is what the list badge, the detail page
     * and AttentionCollector already read.
     *
     * @param kind the record's kind, whose restart-bound settings are asked
     */
    public static void applyAfterCommit(int instanceId, @Nullable String kind,
                                        @Nullable Map<String, Object> before,
                                        @Nullable Map<String, Object> after,
                                        @Nullable String storedStatus) {
        InstanceKindHandler handler = kind == null ? null : InstanceKinds.getHandler(kind);
        Apply apply = applyOf(before, after, storedStatus, handler);
        if (apply == Apply.NONE) {
            return;
        }
        Models.get(InstanceModel.class).getResolvedDatasource()
            .afterCommit(() -> applier.accept(apply, instanceId));
    }

    /**
     * Restarts a live workload once the caller's write has committed, as a restart-bound setting does: a change its
     * workload takes only when it is made anew (its connection to a network of its own). A workload not live takes
     * it at its next start.
     */
    public static void restartAfterCommit(int instanceId) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        if (row == null || !isLive(row.get(InstanceModel.STATUS))) {
            return;
        }
        Models.get(InstanceModel.class).getResolvedDatasource()
            .afterCommit(() -> applier.accept(Apply.RESTART, instanceId));
    }

    /**
     * A SNAPSHOT of a row's settings; a SchemaField answers Object.
     *
     * AIDEV-NOTE: a copy on purpose. The caller reads this BEFORE applying the submitted
     * values and compares it AFTER, and a live view of the row's own map would answer the
     * new value to both reads -- a resize that then silently never applied anything.
     */
    public static @NonNull Map<String, Object> settingsOf(@Nullable Row row) {
        return new LinkedHashMap<>(InstanceModel.settingsOf(row));
    }

    private static void applyNow(@NonNull Apply apply, int instanceId) {
        // SYSTEM work (the trigger says so): the write that asked for it was the gate, and the
        // apply stays that writer's action (runAsSystem keeps its attribution).
        HandlerSupport.inBackground(() -> ExecutionIdentity.runAsSystem(
            HohenheimSystemPurposes.INSTANCE_RESIZE, () -> {
            try {
                // AIDEV-NOTE: an app in a move waits both out (MoveWork.waitsOut) and nothing retries them, which is
                // right: the move stopped the app, and each end of it starts it by a deploy that reads the stored
                // settings (the landing's first start there, the take-back's start here), applying the saved change.
                InstanceService service = new InstanceService();
                switch (apply) {
                    case NONE -> { }
                    case CEILINGS -> service.applyCeilings(instanceId);
                    case PORTS -> service.applyPublications(instanceId);
                    case RESTART -> service.restart(instanceId, DeployTrigger.SYSTEM);
                    case REACH -> service.applyReach(instanceId);
                }
            } catch (RuntimeException refused) {
                // The service already stamped the record and named the refusal; this line
                // ties the failure to the SAVE that asked for it.
                Blast.log("INSTANCE: applying a saved", apply, "change of instance",
                    instanceId, "failed -", refused.getMessage());
            }
        }));
    }

    /** Replace the apply lane; tests only, and they must restore it. */
    public static void setApplierForTesting(@NonNull ObjIntConsumer<Apply> replacement) {
        applier = replacement;
    }

    /** Restore the production apply lane. */
    public static void resetApplierForTesting() {
        applier = InstanceResize::applyNow;
    }
}
