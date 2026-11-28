package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.model.StackDeploymentModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.model.StackServiceModel;
import be.elevenways.hohenheim.server.docker.DockerReclaim;
import be.elevenways.hohenheim.server.stack.StackInstances;
import be.elevenways.hohenheim.server.stack.StackRuntime;
import be.elevenways.hohenheim.server.task.ReclaimDockerImages;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.Applicability;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The stack entries' verbs as operations: deploying, stopping, rolling back, purging the volumes of and refreshing a
 * stack, the daemon-wide image reclaim, and the stack and service deletes that take their workloads down first.
 *
 * AIDEV-NOTE: the ids are the legacy row and header actions' own. These entries live on /admin only, so every gate is
 * the admin panel's permission. Deploy, stop, rollback and the purge are QUEUED onto the stack's worker and recorded
 * by StackRuntime when they SETTLE, which is why no handler here writes an activity row: the runtime snapshots the
 * caller's attribution and re-enters it on the worker. Refresh is a read and the reclaim is per DAEMON, neither a stack
 * operation to record. Both deletes own their write envelope: their Docker teardown runs outside any transaction,
 * because the stack's worker writes rows of its own while it runs.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class StackOperations {

    /** One stack record. */
    public static final SubjectType<Row> STACK = SubjectType.record(StackModel.REF);

    /** One stack service record. */
    public static final SubjectType<Row> SERVICE = SubjectType.record(StackServiceModel.REF);

    /** Queues a deploy of the stack's desired state. */
    public static final Operation<Row, Void, Void> DEPLOY = Operation.declare(HohenheimIds.id("deploy_stack"))
        .happened(OperationSentences.of("deploy_stack"))
        .label(HohenheimMicrocopy.STACK.of("deploy"))
        .description(HohenheimMicrocopy.STACK.of("deploy_hint"))
        .icon(Icon.of("rocket"))
        .one(STACK)
        .verb(HohenheimVerbs.DEPLOY)
        .gate(HohenheimSources.OPERATOR)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** Queues stopping the stack's containers; applies to an active or degraded stack. */
    public static final Operation<Row, Void, Void> STOP = Operation.declare(HohenheimIds.id("stop_stack"))
        .happened(OperationSentences.of("stop_stack"))
        .label(HohenheimMicrocopy.STACK.of("stop"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("stop_stack_description"))
        .icon(Icon.of("circle-stop"))
        .one(STACK)
        .verb(HohenheimVerbs.STOP)
        .gate(HohenheimSources.OPERATOR)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** Queues redeploying the last successful deployment; applies when one exists. */
    public static final Operation<Row, Void, Void> ROLLBACK = Operation.declare(HohenheimIds.id("rollback_stack"))
        .happened(OperationSentences.of("rollback_stack"))
        .label(HohenheimMicrocopy.STACK.of("rollback"))
        .description(HohenheimMicrocopy.STACK.of("rollback_hint"))
        .icon(Icon.of("clock-rotate-left"))
        .one(STACK)
        .verb(HohenheimVerbs.ROLL_BACK)
        .gate(HohenheimSources.OPERATOR)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** Queues removing the stack's OWNED volumes; external volumes survive it. */
    public static final Operation<Row, Void, Void> PURGE_VOLUMES =
        Operation.declare(HohenheimIds.id("purge_stack_volumes"))
            .happened(OperationSentences.of("purge_stack_volumes"))
            .label(HohenheimMicrocopy.STACK.of("purge_volumes"))
            .description(HohenheimMicrocopy.STACK.of("purge_volumes_hint"))
            .icon(Icon.of("hard-drive"))
            .one(STACK)
            .verb(HohenheimVerbs.PURGE_VOLUMES)
            .gate(HohenheimSources.OPERATOR)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .command(CmsCommands.EXTERNAL)
            .register();

    /** Reads the stack's live state back into its status; the result is that status. */
    public static final Operation<Row, Void, String> REFRESH = Operation.declare(HohenheimIds.id("refresh_stack"))
        .happened(OperationSentences.of("refresh_stack"))
        .label(HohenheimMicrocopy.STACK.of("refresh_status"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("refresh_stack_description"))
        .icon(Icon.of("rotate"))
        .one(STACK)
        .verb(HohenheimVerbs.REFRESH)
        .gate(HohenheimSources.OPERATOR)
        .result(String.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** Starts the image reclaim sweep over every daemon, the nightly ReclaimDockerImages task's own. */
    public static final Operation<Void, Void, Void> RECLAIM_IMAGES =
        Operation.declare(HohenheimIds.id("reclaim_images"))
            .happened(OperationSentences.of("reclaim_images"))
            .label(HohenheimMicrocopy.STACK.of("reclaim_images"))
            .description(HohenheimMicrocopy.STACK.of("reclaim_images_hint"))
            .icon(Icon.of("broom"))
            .noSubject()
            .verb(HohenheimVerbs.RECLAIM_IMAGES)
            .noun(HostModel.REF)
            .gate(HohenheimSources.OPERATOR)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE)
            .command(CmsCommands.EXTERNAL)
            .register();

    /** Removes the stack's owned containers and network (volumes stay), then the stack with its rows. */
    public static final Operation<Row, Void, Integer> DELETE_STACK = Operation.declare(HohenheimIds.id("delete_stack"))
        .happened(OperationSentences.of("delete_stack"))
        .label(CmsMicrocopy.of("delete"))
        .description(HohenheimMicrocopy.HOHENHEIM.of("delete_stack_description"))
        .icon(Icon.TRASH)
        .one(STACK)
        .verb(OperationVerb.DELETE)
        .gate(HohenheimSources.OPERATOR)
        .result(Integer.class)
        .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** Removes the service's owned workload, then the service with its config files. */
    public static final Operation<Row, Void, Integer> DELETE_SERVICE =
        Operation.declare(HohenheimIds.id("delete_stack_service"))
            .happened(OperationSentences.of("delete_stack_service"))
            .label(CmsMicrocopy.of("delete"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("delete_stack_service_description"))
            .icon(Icon.TRASH)
            .one(SERVICE)
            .verb(OperationVerb.DELETE)
            .gate(HohenheimSources.OPERATOR)
            .result(Integer.class)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE)
            .command(CmsCommands.EXTERNAL)
            .register();

    static {
        OperationHandlers.attach(DEPLOY).handle(call -> {
            StackRuntime.get().deployAsync(call.subject().get(StackModel.ID), "manual");
            return null;
        });
        OperationHandlers.attach(STOP)
            .applies(stack -> StackModel.STATUS_ACTIVE.equals(stack.get(StackModel.STATUS))
                || StackModel.STATUS_DEGRADED.equals(stack.get(StackModel.STATUS)))
            .handle(call -> {
                StackRuntime.get().stopAsync(call.subject().get(StackModel.ID));
                return null;
            });
        // A page of stacks counts its rollback targets in one grouped read.
        OperationHandlers.attach(ROLLBACK)
            .applies(Applicability.batch((stacks, access, source) -> {
                Set<Integer> rollbackable = Models.get(StackDeploymentModel.class).withRollbackTarget(stacks.stream()
                    .map(stack -> stack.get(StackModel.ID)).filter(Objects::nonNull).toList());
                return stacks.stream().map(stack -> rollbackable.contains(stack.get(StackModel.ID))).toList();
            }))
            .handle(call -> {
                StackRuntime.get().rollbackAsync(call.subject().get(StackModel.ID));
                return null;
            });
        OperationHandlers.attach(PURGE_VOLUMES).handle(call -> {
            StackRuntime.get().purgeVolumesAsync(call.subject().get(StackModel.ID));
            return null;
        });
        OperationHandlers.attach(REFRESH)
            .handle(call -> StackRuntime.get().refreshStatus(call.subject().get(StackModel.ID)));
        OperationHandlers.attach(RECLAIM_IMAGES).handle(call -> {
            reclaimInBackground();
            return null;
        });
        OperationHandlers.attach(DELETE_STACK).handle(call -> deleteStack(call.subject()));
        OperationHandlers.attach(DELETE_SERVICE).handle(call -> deleteService(call.subject()));
    }

    private StackOperations() {
    }

    /** Loads the class, declaring the operations and attaching their handlers; idempotent. */
    public static void init() {
        // The static initializer did the work.
    }

    /**
     * A sweep visits every daemon and can remove multi-GB images, so it never runs on the request thread; the outcome
     * lands in the server log exactly like the nightly task's, and a runtime stop waits for a sweep under way.
     */
    private static void reclaimInBackground() {
        HandlerSupport.inBackground(() -> {
            Map<String, DockerReclaim.Outcome> outcomes = StackRuntime.get().reclaimImages(
                ReclaimDockerImages.minimumAge(), HohenheimSettings.isOn(HohenheimSettings.Stacks.RECLAIM_UNTRACKED));
            DockerReclaim.Outcome total = outcomes.values().stream()
                .reduce(DockerReclaim.Outcome.EMPTY, DockerReclaim.Outcome::plus);
            Blast.log("DOCKER RECLAIM: manual sweep removed", total.removed(), "images,", total.megabytes(),
                "MiB, skipped", total.skipped());
        });
    }

    /**
     * Tears the stack's containers and network down, then deletes the stack row; the row cascade (services, their
     * files, the deployment history) is the model funnel's (StackCascades), in ONE transaction with the stack row, so a
     * failure mid-sweep never leaves a stack alive with its children gone. The Docker teardown stays outside it.
     *
     * @throws Violations when the runtime teardown fails; the reason goes to the log, the operator reads a stable one
     */
    private static @NonNull Integer deleteStack(@NonNull Row stack) {
        Integer stackId = stack.get(StackModel.ID);
        try {
            StackRuntime.get().destroy(stackId, false, UnfinishedDestroys.Policy.REQUESTED);
        } catch (IOException teardown) {
            Blast.log("STACK: delete of stack", stackId, "refused -- the runtime teardown failed:",
                teardown.getMessage());
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("stack_destroy_failed"));
        }
        boolean[] deleted = new boolean[1];
        Models.get(StackModel.class).getResolvedDatasource().withTransaction(transaction ->
            deleted[0] = Models.get(StackModel.class).delete(stack));
        return deleted[0] ? 1 : 0;
    }

    /**
     * Refuses while a sibling depends on the service, takes its owned workload down, then deletes the service row
     * (its config files, and the refusal while its workload is still live, are the model funnel's: StackCascades).
     *
     * AIDEV-NOTE: the owned instance must die WITH the record: InstanceService.destroy soft-deletes, so no remove hook
     * fires and nothing else would ever take the workload down. The next deploy's prune is the SECOND line, and the
     * funnel's own refusal the LAST (it fires for a direct delete).
     *
     * @throws Violations when a sibling still depends on the service, or its workload cannot be taken down
     */
    private static @NonNull Integer deleteService(@NonNull Row service) {
        Integer serviceId = service.get(StackServiceModel.ID);
        Integer stackId = service.get(StackServiceModel.STACK_ID);
        if (stackId != null) {
            StackParts.refuseWhenDependedUpon(stackId, serviceId, String.valueOf((Object) service.get(
                StackServiceModel.NAME)));
        }
        try {
            StackInstances.destroyFor(serviceId, UnfinishedDestroys.Policy.REQUESTED);
        } catch (IOException undeletable) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("stack_destroy_failed"));
        }
        return Models.get(StackServiceModel.class).delete(service) ? 1 : 0;
    }
}
