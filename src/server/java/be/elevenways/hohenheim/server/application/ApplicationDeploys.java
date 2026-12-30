package be.elevenways.hohenheim.server.application;

import be.elevenways.zenit.common.orm.migration.ColumnDefinition;
import be.elevenways.protoblast.common.text.Elision;
import be.elevenways.hohenheim.model.OperationStatus;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.DeployStartPolicy;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.source.DeployStatuses;
import be.elevenways.hohenheim.server.source.GitCheckout;
import be.elevenways.hohenheim.server.source.GitProviderClient;
import be.elevenways.hohenheim.server.source.SiteSources;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.File;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * THE deploy verb of an application: check the source out, then converge a release.
 *
 * AIDEV-NOTE: this replaces the whole deleted host-slot deploy lane
 * ({@code GitSiteRequestHandler} + {@code GitDeployment} + {@code GitDeploymentQueue} +
 * the {@code deployments} table). That lane cloned into a numbered slot beside the site,
 * built on the HOST as a claimed unix uid, and swapped a symlink -- a second, weaker
 * blue/green implementation of what the release engine already does with health gating,
 * digest pinning and rollback. It had been unreachable since {@code sites.source}
 * was dropped; nothing here is a port of it.
 *
 * AIDEV-NOTE: an image-sourced application deploys too. It simply has no checkout, so the
 * verb collapses to the converge -- which is what re-resolves a moved tag to a fresh digest
 * and gates the new image behind the health probe like any other release.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class ApplicationDeploys {

    private ApplicationDeploys() {
    }

    /**
     * Deploy an application: fresh checkout when it is git-sourced, then a converge.
     *
     * AIDEV-NOTE: the trigger policy runs FIRST, before the checkout. A push that may not
     * start this application spends no clone, no sandbox build and no image; what it does
     * spend is a durable {@code build_operations} row saying it arrived and was refused --
     * the same visibility the workspace lane gives, and the reason this is not a silent
     * skip.
     *
     * @param  ref the branch/tag/sha to deploy, or null for the source's declared branch
     * @param  pushedSha the commit a forge push named, which the forge hears about until a checkout lands its own
     * @return the release that ends up serving
     * @throws Violations naming the refusal (declined start, no repository, checkout,
     *         build, probe)
     */
    public static ApplicationReleases.@NonNull Release deploy(int applicationId,
                                                              @Nullable String ref,
                                                              @Nullable String pushedSha,
                                                              @NonNull DeployTrigger trigger) {
        return deploy(applicationId, ref, pushedSha, DeployAttribution.of(trigger));
    }

    /**
     * {@link #deploy(int, String, String, DeployTrigger)} attributed to a named principal rather than this thread's
     * (a build hook names itself while its work runs as the system).
     */
    public static ApplicationReleases.@NonNull Release deploy(int applicationId,
                                                              @Nullable String ref,
                                                              @Nullable String pushedSha,
                                                              @NonNull DeployAttribution attribution) {
        return deploy(applicationId, ref, pushedSha, attribution, DeployStartGate.OPEN);
    }

    /** {@link #deploy(int, String, String, DeployAttribution)} asking the caller's gate right before it starts. */
    private static ApplicationReleases.@NonNull Release deploy(int applicationId,
                                                               @Nullable String ref,
                                                               @Nullable String pushedSha,
                                                               @NonNull DeployAttribution attribution,
                                                               @NonNull DeployStartGate gate) {
        DeployTrigger trigger = attribution.trigger();
        // AIDEV-NOTE: the WHOLE verb -- checkout, converge, the durable records -- runs
        // under the application's operation lock. The checkout used to run OUTSIDE the
        // convergence lock, so two pushes (or a push and the Deploy button) fetched and
        // hard-reset the same working tree under each other: one converge built a tree the
        // other was tearing, and the commit_sha it recorded was not what it built. QUEUED,
        // like the converge lock this replaces: a push of N+1 during the release of N must
        // still deploy N+1. The admission is asked BEFORE queueing too, so a refused caller
        // is told at once instead of after the running operation finishes.
        InstanceService.requireDeployAdmitted(applicationId);
        // Every release operation the verb creates records this trigger and the attributed principal.
        return DeployAttribution.supply(attribution, () -> InstanceOperationLock.production().exclusive(applicationId,
            InstanceOperationLock.Contention.QUEUE,
            () -> deployLocked(applicationId, ref, pushedSha, trigger, gate)));
    }

    /**
     * Admit a deploy on the CALLER's thread, then run it on a background thread; for
     * surfaces that answer before the build finishes (the automation API).
     *
     * AIDEV-NOTE: the admission MUST run here and not only inside the background deploy:
     * the power half of it reads the request's tenant identity, which a virtual thread does
     * not carry, so a check made only over there passes for everybody -- the hole the API
     * deploy lane had while the HTML lane asked for power. The background deploy asks
     * again (databases can change while it waits), and its own refusals are logged.
     *
     * @throws Violations {@code instance_not_permitted} or {@code database_not_ready},
     *         before anything is queued
     */
    public static void deployInBackground(int applicationId, @Nullable String ref,
                                          @NonNull DeployTrigger trigger) {
        deployInBackground(applicationId, ref, DeployAttribution.of(trigger));
    }

    /** {@link #deployInBackground(int, String, DeployTrigger)} attributed to a named principal. */
    public static void deployInBackground(int applicationId, @Nullable String ref,
                                          @NonNull DeployAttribution attribution) {
        deployInBackground(applicationId, ref, attribution, DeployStartGate.OPEN);
    }

    /**
     * {@link #deployInBackground(int, String, DeployAttribution)} asking {@code gate} under the application's lock,
     * right before the deploy starts; the gate is settled by the background deploy once it runs, or here when the
     * deploy is refused or never handed off.
     *
     * AIDEV-NOTE: settling is guaranteed by ownership, not by catching: this call owns the gate until the hand-off
     * returned, so a refusal, an Error or a hand-off that failed to start its thread settles it in the finally below;
     * from then on the background work owns it and settles it in its own finally, an Error included. HookStart's
     * settle is CAS-guarded, so the gate's own early settle (at start) and these never release a slot twice.
     */
    public static void deployInBackground(int applicationId, @Nullable String ref,
                                          @NonNull DeployAttribution attribution, @NonNull DeployStartGate gate) {
        boolean handedOff = false;
        try {
            ApplicationReleases.requireApplication(applicationId);
            InstanceService.requireDeployAdmitted(applicationId);
            HandlerSupport.inBackgroundLogged("APPLICATION: deploy of application " + applicationId, () -> {
                try {
                    deploy(applicationId, ref, null, attribution, gate);
                } finally {
                    gate.settled();
                }
            });
            handedOff = true;
        } finally {
            if (!handedOff) {
                gate.settled();
            }
        }
    }

    /** {@link #deploy}'s body; the caller holds the application's operation lock. */
    private static ApplicationReleases.@NonNull Release deployLocked(int applicationId,
                                                                     @Nullable String ref,
                                                                     @Nullable String pushedSha,
                                                                     @NonNull DeployTrigger trigger,
                                                                     @NonNull DeployStartGate gate) {
        // The admission every deploy lane shares (power on a tenant-originated call, every
        // attached database ready), asked HERE so the API, the forge webhook and the button
        // cannot differ -- see InstanceService.requireDeployAdmitted.
        InstanceService.requireDeployAdmitted(applicationId);
        Row application = ApplicationReleases.requireApplication(applicationId);
        Map<String, Object> settings = ApplicationReleases.withKindFacts(application);
        Map<String, Object> overrides = new LinkedHashMap<>();
        String commitSha = null;

        // THE policy, on the STORED status of the release the operator's stop settled on.
        // An application owns no container of its own, so the daemon has nothing to
        // report about it -- and the daemon could not tell a stop from a crash anyway.
        // The caller's gate is asked last, so it sees a deploy that starts unless it declines.
        Microcopy declined = DeployStartPolicy.declineToStartStored(trigger,
            ApplicationReleases.ownedServing(applicationId), application);
        if (declined == null) {
            declined = gate.declineToStart();
        }

        if (declined != null) {
            String message = HohenheimViolations.textOf(declined);
            recordRefusal(applicationId, settings, ref, message);
            DeployStatuses.deployDeclined(settings, pushedSha, message);
            throw Violations.ofForm(declined);
        }

        if (SiteSources.hasRepository(settings)) {
            File checkout = GitCheckout.directoryFor(InstanceModel.MODEL_ID, applicationId);
            try {
                String branch = ref != null && !ref.isBlank() ? ref
                    : GitCheckout.branchOf(InstanceModel.MODEL_ID, applicationId, settings);
                DeployStatuses.report(settings, pushedSha, GitProviderClient.StatusState.PENDING,
                    DeployStatuses.CONTEXT_DEPLOY, "Deploying", null);
                commitSha = GitCheckout.materialize(InstanceModel.MODEL_ID, applicationId,
                    branch, settings, checkout);
            } catch (Violations refused) {
                DeployStatuses.deployFailed(settings, pushedSha,
                    ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, applicationId, refused));
                throw refused;
            } catch (DomainRefusal refused) {
                // A program the checkout needs is missing: refused in its own words before anything was cloned.
                DeployStatuses.deployFailed(settings, pushedSha, HohenheimViolations.textOf(refused.shown()));
                throw refused;
            } catch (Exception failed) {
                // Git or daemon text can quote a secret value: the reason leaves (forge status, refusal) redacted.
                String reason = ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, applicationId, failed);
                DeployStatuses.deployFailed(settings, pushedSha, reason);
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_checkout_failed")
                    .withArg("reason", reason));
            }
            overrides.put("build_context", checkout.getAbsolutePath());
            overrides.put("commit_sha", commitSha);
        }

        try {
            ApplicationReleases.Release release =
                ApplicationReleases.converge(applicationId, overrides, trigger.liftsRollbackPin());
            // The SAME action word every other instance deploy is recorded under -- a
            // second spelling would split one verb across two vocabularies.
            History.event(Models.get(InstanceModel.class), applicationId, Change.fact(HohenheimActivityAction.DEPLOYED,
                Map.of(HohenheimActivityAction.TRIGGER_KEY, trigger.word())));
            if (commitSha != null) {
                DeployStatuses.report(settings, commitSha,
                    GitProviderClient.StatusState.SUCCESS, DeployStatuses.CONTEXT_DEPLOY,
                    "Deployed", null);
            }
            return release;
        } catch (RuntimeException failed) {
            DeployStatuses.deployFailed(settings, commitSha,
                ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, applicationId, failed));
            throw failed;
        }
    }

    /**
     * The durable record of a deploy that was REFUSED before anything was spent.
     *
     * AIDEV-NOTE: one terminal row rather than the workspace lane's running-then-finished
     * pair, because the decision is taken before any daemon work: there is no in-flight
     * window for a dying controller to leave behind. The status is REFUSED and never
     * FAILED -- nothing broke, something was decided -- and the reason is the sentence a
     * person reads on the Deploys tab, not a violation key. Saved once the application's claim is let go, like every
     * terminal record of an operation (InstanceOperationLock.afterRelease).
     */
    private static void recordRefusal(int applicationId, @NonNull Map<String, Object> settings,
                                      @Nullable String ref, @NonNull String message) {
        BuildOperationModel model = Models.get(BuildOperationModel.class);
        Row row = model.createEmptyRow();
        // No repository is asked for a refusal: an undeclared branch is recorded as the repository's default.
        String branch = ref != null && !ref.isBlank() ? ref : GitSourceSchema.declaredBranch(settings);
        Instant now = Now.instant();
        row.set(BuildOperationModel.BUILDER_KIND,
            BuildOperationModel.kindOrDefault(settings.get("builder")));
        row.set(BuildOperationModel.FOR_MODEL, InstanceModel.MODEL_ID.toString());
        row.set(BuildOperationModel.FOR_ID, applicationId);
        row.set(BuildOperationModel.STATUS, BuildOperationModel.LIFECYCLE.stored(OperationStatus.REFUSED));
        row.set(BuildOperationModel.SOURCE_REF, branch);
        row.set(BuildOperationModel.FAILURE_REASON, Elision.clipped(message, ColumnDefinition.DEFAULT_STRING_LENGTH));
        row.set(BuildOperationModel.LOG, "[hohenheim] deploying "
            + (branch != null ? branch : "the repository's default branch")
            + "\n[hohenheim] not deployed: " + message + "\n");
        row.set(BuildOperationModel.STARTED_AT, now);
        row.set(BuildOperationModel.FINISHED_AT, now);
        row.set(BuildOperationModel.DURATION_MS, 0);
        InstanceOperationLock.production().afterRelease(applicationId, () -> model.save(row));
    }
}
