package be.elevenways.hohenheim.server.preview;

import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PreviewDeploymentModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.preview.PreviewOperations;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.build.BuildQuota;
import be.elevenways.hohenheim.server.build.BuildRequest;
import be.elevenways.hohenheim.server.build.SandboxedBuilds;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ConvergenceLocks;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.application.SpecSnapshots;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.game.GameDomains;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.PlaintextEnvironments;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.SourceBuildDetail;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.hohenheim.server.proxy.ProxyReloadHooks;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.source.DeployStatuses;
import be.elevenways.hohenheim.server.source.SiteSources;
import be.elevenways.hohenheim.server.source.GitProviderClient;
import be.elevenways.hohenheim.server.source.GitCheckout;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.KnownValueRedactor;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.File;
import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The preview-deployment lifecycle: create/refresh one git ref OF AN APPLICATION, serve it
 * on a generated hostname, and RECLAIM -- instance, port claims, generated domain row and
 * DNS rows -- when the bounded lifetime ends, the PR closes, an operator acts, or the
 * owning application dies.
 *
 * AIDEV-NOTE: previews are keyed to the APPLICATION, not to a site. The
 * application is what has a source to build and a spec to run; a site only lends the
 * preview a hostname, because a hostname routes only from some site's domain table. An
 * application no site exposes is refused BY NAME rather than built and left unreachable.
 *
 * A preview deliberately uses the DIRECT deploy lane, not the candidate/probe/switch
 * gate: nothing production-facing is being replaced, so a refused preview is simply a
 * failed preview while production stays untouched. What it DOES reuse from the release
 * engine is everything that made it safe: InstanceService (fenced writes, verified
 * destroy, ledger), the sandboxed digest-pinned build, the release-probe, and the
 * GeneratedRows attribution discipline for every row it materializes.
 *
 * Variable isolation is structural: the desired settings are BUILT here and only
 * {@code preview_environment_variables} ever enters them -- production
 * {@code environment_variables}, injected database credentials and volumes have no
 * code path into a preview spec.
 */
public final class PreviewDeployments {

    private PreviewDeployments() {
    }

    // -- create / refresh ------------------------------------------------------

    /**
     * {@link #deploy} for fire-and-forget callers (webhooks); failures are logged, and
     * a refusal BEFORE the preview row exists (quota reached, unsupported type, no base
     * domain) is additionally reported onto the commit status when a sha is known --
     * without it a capped preview was invisible everywhere but the controller log.
     */
    public static void deployQuietly(int applicationId, @NonNull String ref, @Nullable String sha,
                                     @Nullable Integer prNumber,
                                     @NonNull DeployTrigger trigger) {
        try {
            deploy(applicationId, ref, sha, prNumber, trigger);
        } catch (Exception e) {
            String reason = reasonOf(applicationId, ref, e);
            Blast.log("PREVIEW: deploy of application", applicationId, "ref", ref, "failed -", reason);
            if (e instanceof Violations && sha != null && !sha.isBlank()) {
                reportRefusal(applicationId, sha, reason);
            }
        }
    }

    /**
     * A preview failure's reason as it may be logged or sent: through the preview's secrets once its row exists
     * (its application's and its own instance's), else through its application's.
     *
     * @return the placeholder when not even the preview row could be looked up (fail closed)
     */
    private static @NonNull String reasonOf(int applicationId, @NonNull String ref, @NonNull Throwable failure) {
        Row preview;
        try {
            preview = Models.get(PreviewDeploymentModel.class).find()
                .where(PreviewDeploymentModel.APPLICATION_ID.eq(applicationId))
                .where(PreviewDeploymentModel.GIT_REF.eq(ref))
                .first();
        } catch (RuntimeException unreadable) {
            return KnownValueRedactor.PLACEHOLDER;
        }
        Integer previewId = preview == null ? null : preview.get(PreviewDeploymentModel.ID);
        return previewId != null ? ConsoleRedaction.reasonOf(PreviewDeploymentModel.MODEL_ID, previewId, failure)
            : ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, applicationId, failure);
    }

    /**
     * The manual lane: validate, charge and claim the preview row NOW (so a refusal --
     * quota by name, unsupported type, missing base domain -- reaches the submitting
     * form synchronously), then build in the background exactly like a webhook deploy.
     *
     * AIDEV-NOTE: QUOTA DECISION (applies to ALL creation lanes). The
     * charge is the APPLICATION's manage-grant owner pack, always -- the PreviewQuota
     * before-write hook fires on this row save no matter which surface asked, so
     * charge == cap holds structurally and a manual or branch preview can never ride
     * an uncharged side door. Charging the ACTING operator instead was rejected: the
     * environment lives in the application owner's fleet, and an actor-derived charge would
     * book a bucket the row's release path could not re-derive. At the cap every lane
     * REFUSES BY NAME (preview_quota_reached); eviction of the oldest preview was
     * rejected because it destroys a running environment (possibly a PR under active
     * review) to serve a push nobody is watching.
     *
     * @return the claimed preview row, status deploying
     * @throws Violations naming the refusal
     */
    public static @NonNull Row queue(int applicationId, @NonNull String ref, @Nullable String sha,
                                     @Nullable Integer prNumber,
                                     @NonNull DeployTrigger trigger) throws Exception {
        Row preview;
        synchronized (lockFor(applicationId, ref)) {
            preview = claimLocked(applicationId, ref, prNumber);
        }
        String pinnedSha = sha;
        int previewId = preview.get(PreviewDeploymentModel.ID);
        // The build runs with SYSTEM authority whoever queued it: a preview is the application
        // owner's environment, charged to that owner regardless of who clicks (see above), and
        // the instance it writes is operator-shaped -- no tenant could author it field by field.
        // It stays the queuer's ACTION (runAsSystem keeps the carried caller's attribution): a
        // click is a person's, a verified webhook's queue is already the system's.
        HandlerSupport.inBackground(() -> ExecutionIdentity.runAsSystem(
            HohenheimSystemPurposes.PREVIEW_DEPLOY, () -> {
            try {
                deployClaimed(previewId, pinnedSha, trigger);
            } catch (Exception e) {
                // The row already records status failed + last_error.
                Blast.log("PREVIEW: queued deploy of application", applicationId, "ref", ref,
                    "failed -", ConsoleRedaction.reasonOf(PreviewDeploymentModel.MODEL_ID, previewId, e));
            }
        }));
        return preview;
    }

    /**
     * Create or refresh the preview of one ref: quota-charged row, sandboxed build
     * pinned by digest, attributed instance, generated hostname row and DNS rows,
     * bounded lifetime stamped. Refreshing an existing live preview extends its window.
     *
     * @return the preview row, status running
     * @throws Violations naming the refusal (unsupported type, no base domain, quota,
     *         build failure, probe failure)
     */
    public static @NonNull Row deploy(int applicationId, @NonNull String ref, @Nullable String sha,
                                      @Nullable Integer prNumber,
                                      @NonNull DeployTrigger trigger) throws Exception {
        synchronized (lockFor(applicationId, ref)) {
            return deployLocked(applicationId, ref, sha, prNumber, trigger);
        }
    }

    /**
     * Run the queued claim, never minting a replacement after its teardown won the same convergence lock.
     *
     * @return the deployed row, or null when the exact queued claim has already been reclaimed
     */
    public static @Nullable Row deployClaimed(int previewId, @Nullable String sha,
                                              @NonNull DeployTrigger trigger) throws Exception {
        PreviewDeploymentModel model = Models.get(PreviewDeploymentModel.class);
        Row keyed = model.findById(previewId);
        if (keyed == null) return null;
        int applicationId = keyed.get(PreviewDeploymentModel.APPLICATION_ID);
        String ref = keyed.get(PreviewDeploymentModel.GIT_REF);
        synchronized (lockFor(applicationId, ref)) {
            // AIDEV-NOTE: queue already charged and armed this exact claim. Reclaiming by ref here resurrected it.
            Row preview = model.findById(previewId);
            return preview == null ? null : deployClaimedLocked(applicationId, ref, sha, trigger, preview);
        }
    }

    /**
     * The synchronous half of a deploy: validate the application, mint/refresh the
     * quota-charged row (status deploying) and arm the expiry. Callers hold the
     * per-(application, ref) lock.
     */
    private static @NonNull Row claimLocked(int applicationId, @NonNull String ref,
                                            @Nullable Integer prNumber) {
        Row application = ApplicationReleases.requireApplication(applicationId);
        if (!SiteSources.hasRepository(ApplicationReleases.storedSettings(application))) {
            throw Violations.ofField("application_id", applicationId,
                HohenheimMicrocopy.VIOLATIONS.of("preview_unsupported_type"));
        }
        String baseDomain = trimmed(Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Previews.BASE_DOMAIN));
        if (baseDomain.isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("preview_no_base_domain"));
        }
        // A preview is built from the APPLICATION but must be REACHABLE, and a hostname
        // only routes when it sits in some site's domain table. Refusing here beats
        // building an environment nobody can open.
        Row site = exposingSite(applicationId);
        if (site == null) {
            throw Violations.ofField("application_id", applicationId,
                HohenheimMicrocopy.VIOLATIONS.of("preview_no_exposing_site"));
        }
        PreviewDeploymentModel model = Models.get(PreviewDeploymentModel.class);
        Row preview = model.find()
            .where(PreviewDeploymentModel.APPLICATION_ID.eq(applicationId))
            .where(PreviewDeploymentModel.GIT_REF.eq(ref))
            .first();
        // AIDEV-NOTE: an existing preview keeps the hostname it was minted with, whatever slug fold minted it: a
        // redeploy recomputing it would move a live preview's hostname, its generated domain row and its DNS rows
        // under whoever is reviewing it. Only a new preview derives one.
        String stored = preview == null ? "" : trimmed(preview.get(PreviewDeploymentModel.HOSTNAME));
        String hostname = stored.isEmpty() ? hostnameFor(trimmed(site.get(SiteModel.SLUG)), ref, baseDomain) : stored;
        if (preview == null) {
            // The quota hook charges the application's owner bucket on this save and refuses
            // over-cap creates atomically -- no separate count-then-create window.
            preview = model.createEmptyRow();
            preview.set(PreviewDeploymentModel.APPLICATION_ID, applicationId);
            preview.set(PreviewDeploymentModel.GIT_REF, ref);
        }
        Instant expiresAt = expiry();
        preview.set(PreviewDeploymentModel.PR_NUMBER, prNumber);
        preview.set(PreviewDeploymentModel.HOSTNAME, hostname);
        preview.set(PreviewDeploymentModel.STATUS, PreviewDeploymentModel.STATUS_DEPLOYING);
        preview.set(PreviewDeploymentModel.EXPIRES_AT, expiresAt);
        preview.set(PreviewDeploymentModel.LAST_ERROR, null);
        model.save(preview);
        // Armed BEFORE the build: a preview that fails to build still gets reclaimed
        // at its deadline, exactly like the old sweep's status-blind query did.
        armExpiry(preview.get(PreviewDeploymentModel.ID), expiresAt);
        return preview;
    }

    private static @NonNull Row deployLocked(int applicationId, @NonNull String ref,
                                             @Nullable String sha,
                                             @Nullable Integer prNumber,
                                             @NonNull DeployTrigger trigger) throws Exception {
        Row preview = claimLocked(applicationId, ref, prNumber);
        return deployClaimedLocked(applicationId, ref, sha, trigger, preview);
    }

    private static @NonNull Row deployClaimedLocked(int applicationId, @NonNull String ref,
                                                    @Nullable String sha, @NonNull DeployTrigger trigger,
                                                    @NonNull Row preview) throws Exception {
        PreviewDeploymentModel model = Models.get(PreviewDeploymentModel.class);
        Row application = ApplicationReleases.requireApplication(applicationId);
        Row site = exposingSite(applicationId);
        // One settings map now: the application carries BOTH the source and the spec.
        Map<String, Object> siteSettings = ApplicationReleases.storedSettings(application);
        Map<String, Object> sourceSettings = siteSettings;
        String hostname = trimmed(preview.get(PreviewDeploymentModel.HOSTNAME));
        int previewId = preview.get(PreviewDeploymentModel.ID);

        try {
            DeployStatuses.report(sourceSettings, sha, GitProviderClient.StatusState.PENDING,
                DeployStatuses.CONTEXT_PREVIEW, "Preview deploying", null);

            // 1. Checkout the ref (control-plane clone; the build runs sandboxed).
            File checkout = GitCheckout.directoryFor(PreviewDeploymentModel.MODEL_ID, previewId);
            String commitSha = GitCheckout.materialize(PreviewDeploymentModel.MODEL_ID,
                previewId, ref, sourceSettings, checkout);
            if (sha == null || sha.isBlank()) {
                sha = commitSha;
            }

            // 2. Sandboxed, digest-pinned build of the preview's image.
            // Previews build against the local daemon, so the policy targets "local".
            SandboxedBuilds.Result build = new SandboxedBuilds(new DockerClient(),
                HostModel.LOCAL_HOST_NAME)
                .run(new BuildRequest(PreviewDeploymentModel.MODEL_ID, previewId,
                    BuildOperationModel.kindOrDefault(siteSettings.get("builder")),
                    SourceBuildDetail.buildContext(siteSettings, checkout.toPath()),
                    trimmed(siteSettings.get("dockerfile")).isEmpty()
                        ? null : trimmed(siteSettings.get("dockerfile")),
                    ControllerScope.handle(ControllerScope.KIND_PREVIEW, previewId) + ":latest",
                    EnvVars.toMap(siteSettings.get("build_arguments")),
                    commitSha, null, BuildQuota.fromSettings()));
            if (!build.succeeded() || build.imageId() == null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("preview_build_failed")
                    .withArg("reason", build.failureReason() != null
                        ? build.failureReason() : build.status()));
            }

            // 3. Deploy the attributed instance and probe it.
            Map<String, Object> desired = desiredSettings(siteSettings, sourceSettings,
                build.imageId(), commitSha);
            InstanceStatus status = converge(preview, site, desired, hostname, trigger);
            Integer port = status.publishedPort();
            if (port == null) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("preview_no_published_port"));
            }
            ReleaseEngine.probe(port, ReleaseEngine.healthPathOf(siteSettings));

            // 4. Stamp running; route it.
            preview.set(PreviewDeploymentModel.STATUS, PreviewDeploymentModel.STATUS_RUNNING);
            preview.set(PreviewDeploymentModel.HEAD_SHA, sha);
            model.save(preview);
            ProxyReloadHooks.reload();
            DeployStatuses.report(sourceSettings, sha, GitProviderClient.StatusState.SUCCESS,
                DeployStatuses.CONTEXT_PREVIEW, "Preview ready", "https://" + hostname + "/");
            Blast.log("PREVIEW:", hostname, "ready (application", applicationId + ", ref", ref + ")");
            return preview;
        } catch (Exception failed) {
            // Git, build or daemon text can quote a secret value: the reason is stored and sent to the forge redacted.
            String reason = ConsoleRedaction.reasonOf(PreviewDeploymentModel.MODEL_ID, previewId, failed);
            preview.set(PreviewDeploymentModel.STATUS, PreviewDeploymentModel.STATUS_FAILED);
            preview.set(PreviewDeploymentModel.LAST_ERROR, reason);
            model.save(preview);
            DeployStatuses.report(sourceSettings, sha, GitProviderClient.StatusState.FAILURE,
                DeployStatuses.CONTEXT_PREVIEW, "Preview failed: " + reason, null);
            throw failed;
        }
    }

    /** Best-effort commit-status FAILURE for a refusal that never minted a row. */
    private static void reportRefusal(int applicationId, @NonNull String sha, @NonNull String reason) {
        try {
            Row application = Models.get(InstanceModel.class).findById(applicationId);
            if (application == null) {
                return;
            }
            DeployStatuses.report(ApplicationReleases.storedSettings(application), sha,
                GitProviderClient.StatusState.FAILURE, DeployStatuses.CONTEXT_PREVIEW,
                "Preview refused: " + reason, null);
        } catch (RuntimeException unreported) {
            Blast.log("PREVIEW: could not report refusal for application", applicationId, "-",
                unreported.getMessage());
        }
    }

    // -- teardown --------------------------------------------------------------

    /** {@link #destroy} by (application, ref) for fire-and-forget callers. */
    public static void destroyForRefQuietly(int applicationId, @NonNull String ref,
                                            @NonNull String reason) {
        try {
            Row preview = Models.get(PreviewDeploymentModel.class).find()
                .where(PreviewDeploymentModel.APPLICATION_ID.eq(applicationId))
                .where(PreviewDeploymentModel.GIT_REF.eq(ref))
                .first();
            if (preview != null) {
                destroy(preview.get(PreviewDeploymentModel.ID), reason);
            }
        } catch (Exception e) {
            Blast.log("PREVIEW: teardown of application", applicationId, "ref", ref, "failed -",
                reasonOf(applicationId, ref, e));
        }
    }

    /**
     * Verified end of life: the instance is destroyed through InstanceService (container
     * removed or observed absent, claims released), the generated domain row and DNS
     * rows die BY EXACT ATTRIBUTION, the checkout directory is deleted, and the row
     * soft-deletes (which releases the quota charge and records the hostname's released
     * route claim under the application's owner -- so the same owner's next preview may retake
     * it while a stranger is quarantined).
     *
     * @throws Violations when the daemon cannot confirm the teardown -- the preview then
     *         stays live (status failed, error recorded) rather than lying
     */
    public static void destroy(int previewId, @NonNull String reason) {
        destroy(previewId, reason, UnfinishedDestroys.Policy.AUTOMATIC);
    }

    /** {@link #destroy(int, String)}, the preview's instance destroyed under {@code policy}. */
    public static void destroy(int previewId, @NonNull String reason, UnfinishedDestroys.@NonNull Policy policy) {
        PreviewDeploymentModel model = Models.get(PreviewDeploymentModel.class);
        // Read ONLY to learn the lock key: (application, ref) never change on a row.
        Row keyed = model.findById(previewId);
        if (keyed == null) {
            return;
        }
        int applicationId = RawValues.intOr(keyed.get(PreviewDeploymentModel.APPLICATION_ID), -1);
        synchronized (lockFor(applicationId, trimmed(keyed.get(PreviewDeploymentModel.GIT_REF)))) {
            // AIDEV-NOTE: the row the teardown acts on is read UNDER the lock. It used to be
            // the one read above, before the lock: a PR closed while its first build ran
            // waited here holding a row with no instance_id, then -- once the build had
            // created the container and re-armed the expiry -- destroyed nothing, deleted
            // the expiry schedule and soft-deleted the row, orphaning a running container
            // no reclaim would ever find.
            Row preview = model.findById(previewId);
            if (preview == null) {
                return;
            }
            try {
                inScope(previewId, () -> {
                    Integer instanceId = preview.get(PreviewDeploymentModel.INSTANCE_ID);
                    if (instanceId != null) {
                        if (Models.get(InstanceModel.class).findById(instanceId) != null) {
                            new InstanceService().destroy(instanceId, policy);
                        }
                    }
                    removeGeneratedDomains(previewId);
                    removeGeneratedDns(previewId);
                });
            } catch (Exception failed) {
                preview.set(PreviewDeploymentModel.STATUS,
                    PreviewDeploymentModel.STATUS_FAILED);
                preview.set(PreviewDeploymentModel.LAST_ERROR, "teardown failed: "
                    + ConsoleRedaction.reasonOf(PreviewDeploymentModel.MODEL_ID, previewId, failed));
                model.save(preview);
                if (failed instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new IllegalStateException(failed);
            }
            // Nothing holds the preview's build artifacts any more; keeping NOTHING is
            // correct (the destroyFor precedent) -- without this the per-preview images
            // dangle forever, because a destroyed preview never builds again to prune.
            try {
                be.elevenways.hohenheim.server.build.BuildArtifacts.pruneSuperseded(
                    new DockerClient(), PreviewDeploymentModel.MODEL_ID.toString(),
                    previewId, "");
            } catch (RuntimeException pruneFailed) {
                Blast.log("PREVIEW: artifact prune of preview", previewId, "failed -",
                    ConsoleRedaction.reasonOf(PreviewDeploymentModel.MODEL_ID, previewId, pruneFailed));
            }
            GitCheckout.discard(PreviewDeploymentModel.MODEL_ID, previewId);
            preview.set(PreviewDeploymentModel.STATUS,
                "expired".equals(reason) ? PreviewDeploymentModel.STATUS_EXPIRED
                                         : PreviewDeploymentModel.STATUS_DESTROYED);
            model.save(preview);
            // The soft delete is the behaviour's: it stamps deleted_at through save(), so the
            // quota release and the claim release ride the same transition they always did.
            model.delete(preview);
            // AIDEV-NOTE: soft delete fires no remove hooks, so the one-shot expiry
            // schedule must die here explicitly (the InstanceService.destroy
            // precedent). When THIS destroy was itself fired by that schedule, the
            // chain's later run-row writes match zero deleted rows and slog
            // run_write_fenced -- benign: the record and its history are gone.
            new RecordSchedules(Datasources.getDefault())
                .deleteForRecord(PreviewDeploymentModel.MODEL_ID, previewId);
            ProxyReloadHooks.reload();
            Blast.log("PREVIEW:", preview.get(PreviewDeploymentModel.HOSTNAME),
                "reclaimed (" + reason + ")");
        }
    }

    /**
     * Destroy every live preview whose generated hostname lives on this site.
     *
     * AIDEV-NOTE: a preview belongs to an APPLICATION, which outlives any one site, so this
     * cascade is keyed on the thing the site actually owns -- the generated domain row.
     * Deleting one exposing site of a multi-site application takes only the previews that
     * were reachable through it.
     */
    public static void destroyForSite(int siteId) {
        for (Row preview : Models.get(PreviewDeploymentModel.class).find().all()) {
            int previewId = preview.get(PreviewDeploymentModel.ID);
            for (Row domain : generatedDomainsOf(previewId)) {
                if (Integer.valueOf(siteId).equals(domain.get(SiteDomainModel.SITE_ID))) {
                    destroy(previewId, "site_deleted");
                    break;
                }
            }
        }
    }

    /** Every live preview of one application; the application-delete cascade. */
    public static void destroyForApplication(int applicationId) {
        destroyForApplication(applicationId, UnfinishedDestroys.Policy.AUTOMATIC);
    }

    /**
     * {@link #destroyForApplication(int)}, each preview's instance destroyed under {@code policy}: the application's
     * requested Delete retries a preview instance whose destroy was left unfinished.
     */
    public static void destroyForApplication(int applicationId, UnfinishedDestroys.@NonNull Policy policy) {
        for (Row preview : Models.get(PreviewDeploymentModel.class)
                .findLiveByApplicationId(applicationId)) {
            destroy(preview.get(PreviewDeploymentModel.ID), "application_deleted", policy);
        }
    }

    /**
     * A site that exposes this application, lowest id first so the hostname a preview gets
     * is stable across reloads.
     */
    public static @Nullable Row exposingSite(int applicationId) {
        return Models.get(SiteModel.class).find()
            .where(SiteModel.INSTANCE_ID.eq(applicationId))
            .orderBy(SiteModel.ID, SortOrder.ASC)
            .first();
    }

    /**
     * Arm (or EXTEND) the preview's bounded lifetime as a one-shot record schedule:
     * the framework sweeper runs {@link PreviewOperations#EXPIRE} once at the deadline --
     * stored in the database, so a controller that was down past it still enforces it
     * at its next sweep, delayed but never voided. The {@code expires_at} column is
     * DISPLAY data only; this schedule is the enforcement.
     */
    public static void armExpiry(int previewId, @NonNull Instant expiresAt) {
        new RecordSchedules(Datasources.getDefault()).armOnce(
            PreviewDeploymentModel.MODEL_ID, previewId, "expire",
            expiresAt, PreviewOperations.EXPIRE.id(), null, null);
    }

    /**
     * Boot backfill: move the plaintext environment an older controller copied into a
     * preview instance's settings into that instance's SECRET variables, and strip it.
     *
     * AIDEV-NOTE: the counterpart of the deploy lane's detach (see {@link #converge}); the
     * same boot reconcile shape StackServiceSecrets uses for stack services, and a boot
     * reconcile rather than a migration for the same reason: {@code instances.settings} is a
     * kind-discriminated field whose sub-schema lives in server code. Idempotent -- a sealed
     * row carries no environment and is skipped -- and trashed rows are included, because
     * their settings are credentials at rest too.
     *
     * @return how many preview instances were sealed in this pass
     */
    public static int sealPlaintextEnvironments() {
        return PlaintextEnvironments.seal("PREVIEW", "preview instance(s)",
            InstanceModel.GENERATED_FOR_MODEL.eq(PreviewDeploymentModel.MODEL_ID.toString()), PreviewDomains.SOURCE,
            PreviewDeploymentModel.MODEL_ID, false);
    }

    // -- routing support -------------------------------------------------------

    /** The proxy upstream of one preview, or null when it is not serving. */
    public static @Nullable URI upstreamOf(int previewId) {
        Row preview = Models.get(PreviewDeploymentModel.class).findById(previewId);
        if (preview == null
                || !PreviewDeploymentModel.STATUS_RUNNING.equals(
                    preview.get(PreviewDeploymentModel.STATUS))) {
            return null;
        }
        Integer instanceId = preview.get(PreviewDeploymentModel.INSTANCE_ID);
        if (instanceId == null) {
            return null;
        }
        try {
            InstanceStatus status = new InstanceService().liveStatus(instanceId);
            Integer port = status.publishedPort();
            return status.running() && port != null
                ? URI.create("http://127.0.0.1:" + port + "/") : null;
        } catch (RuntimeException e) {
            Blast.log("PREVIEW: upstream of preview", previewId, "unresolvable -",
                ConsoleRedaction.reasonOf(PreviewDeploymentModel.MODEL_ID, previewId, e));
            return null;
        }
    }

    // -- internals -------------------------------------------------------------

    /**
     * The preview's container spec. Only preview-declared variables enter it; resource
     * limits are inherited (they cap, never leak), volumes and injected database
     * credentials never do.
     */
    private static @NonNull Map<String, Object> desiredSettings(
            @NonNull Map<String, Object> siteSettings,
            @NonNull Map<String, Object> sourceSettings,
            @NonNull String imageDigest, @NonNull String commitSha) {
        Map<String, Object> desired = new LinkedHashMap<>();
        desired.put(InstanceKindFields.IMAGE, imageDigest);
        desired.put("built_image_id", imageDigest);
        desired.put("commit_sha", commitSha);
        Object port = siteSettings.get("container_port");
        if (port instanceof Number number && number.intValue() > 0) {
            desired.put("container_port", number.intValue());
        }
        String healthPath = trimmed(siteSettings.get("health_path"));
        if (!healthPath.isEmpty()) {
            desired.put("health_path", healthPath);
        }
        Map<String, String> env = EnvVars.toMap(
            sourceSettings.get(GitSourceSchema.PREVIEW_ENVIRONMENT_VARIABLES));
        if (!env.isEmpty()) {
            desired.put(InstanceKindFields.ENVIRONMENT_VARIABLES, env);
        }
        ResourceLimits.carry(siteSettings, desired);
        // Every key a release stores is one its schema declares, so every snapshot and diff names it (SpecSnapshots).
        SpecSnapshots.requireDeclared(desired);
        return desired;
    }

    /** Instance + generated domain + DNS rows, all inside the preview's attribution. */
    private static @NonNull InstanceStatus converge(@NonNull Row preview, @NonNull Row site,
                                                    @NonNull Map<String, Object> desired,
                                                    @NonNull String hostname,
                                                    @NonNull DeployTrigger trigger)
            throws Exception {
        int previewId = preview.get(PreviewDeploymentModel.ID);
        int hostSiteId = site.get(SiteModel.ID);
        InstanceStatus[] status = new InstanceStatus[1];
        inScope(previewId, () -> {
            Integer instanceId = preview.get(PreviewDeploymentModel.INSTANCE_ID);
            Row instance = instanceId != null
                ? Models.get(InstanceModel.class).findById(instanceId) : null;
            if (instance == null) {
                instance = Models.get(InstanceModel.class).createEmptyRow();
                instance.set(InstanceModel.NAME, "preview-" + hostname);
                instance.set(InstanceModel.KIND,
                    be.elevenways.hohenheim.server.docker.ReleaseKind.ID.toString());
                instance.set(InstanceModel.HOST_ID, HostModel.localHostId());
                instance.set(InstanceModel.RUNTIME_ROLE, InstanceModel.ROLE_SERVING);
            }
            int freshInstanceId = persistInstance(instance, desired);
            preview.set(PreviewDeploymentModel.INSTANCE_ID, freshInstanceId);
            Models.get(PreviewDeploymentModel.class).save(preview);

            // The trigger travels all the way to the workload: a preview instance an
            // operator stopped is not restarted by the next push to its branch either.
            status[0] = new InstanceService().deploy(freshInstanceId, trigger);

            ensureGeneratedDomain(previewId, hostSiteId, hostname);
            reconcileGeneratedDns(previewId, hostname);
        });
        return status[0];
    }

    /**
     * THE write of a preview's instance row: {@code desired} as its settings MINUS the
     * environment, which is stored as the instance's SECRET variables. The caller runs it
     * inside the preview's attribution.
     *
     * AIDEV-NOTE: never plaintext in instances.settings (a plain JSON column): the release
     * lane's discipline, which the preview lane used to skip. {@link #sealPlaintextEnvironments}
     * is the boot backfill for rows an older controller wrote before this.
     *
     * @return the saved instance's id
     */
    public static int persistInstance(@NonNull Row instance, @NonNull Map<String, Object> desired) {
        Map<String, Object> persisted = new LinkedHashMap<>(desired);
        Map<String, String> environment = InstanceVariables.detachEnvironment(persisted);
        instance.set(InstanceModel.SETTINGS, persisted);
        InstanceModel.saveConfiguration(instance);
        int instanceId = instance.get(InstanceModel.ID);
        new InstanceVariables().storeSecretEnvironment(instanceId, environment);
        return instanceId;
    }

    /**
     * The generated hostname row: standard site_domains write pipeline, so the route
     * conflict scan, the released-claim quarantine and the live_route_key claim all
     * judge it exactly like a hand-authored domain -- the attribution is the only
     * difference, and it is what scopes cleanup.
     */
    private static void ensureGeneratedDomain(int previewId, int hostSiteId,
                                              @NonNull String hostname) {
        var domains = Models.get(SiteDomainModel.class);
        List<Row> owned = generatedDomainsOf(previewId);
        Row keep = null;
        for (Row row : owned) {
            if (hostname.equalsIgnoreCase(trimmed(row.get(SiteDomainModel.HOSTNAME)))
                    && keep == null) {
                keep = row;
            } else {
                domains.delete(row.get(SiteDomainModel.ID));
            }
        }
        if (keep != null) {
            return;
        }
        Row domain = domains.createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, hostSiteId);
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        // Plain HTTP + wildcard-cert SNI: a preview never triggers ACME issuance.
        domain.set(SiteDomainModel.FORCE_SSL, false);
        domain.set(SiteDomainModel.FORCE_SSL_AUTO, false);
        domain.set(SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT, true);
        domains.save(domain);
    }

    /** A/AAAA rows for the hostname when a hosted zone covers it; removed otherwise. */
    private static void reconcileGeneratedDns(int previewId, @NonNull String hostname) {
        var records = Models.get(DnsRecordModel.class);
        List<Row> owned = generatedDnsOf(previewId);
        Row zone = GameDomains.zoneFor(hostname);
        Row server = Models.get(HostModel.class).findById(HostModel.localHostId());
        String v4 = server != null ? trimmed(server.get(HostModel.PUBLIC_IPV4)) : "";
        String v6 = server != null ? trimmed(server.get(HostModel.PUBLIC_IPV6)) : "";
        Set<Integer> touchedZones = new LinkedHashSet<>();
        for (Row row : owned) {
            touchedZones.add(row.get(DnsRecordModel.ZONE_ID));
            records.delete(row.get(DnsRecordModel.ID));
        }
        if (zone != null && (!v4.isEmpty() || !v6.isEmpty())) {
            int zoneId = zone.get(DnsZoneModel.ID);
            String relative = DnsNames.relative(zone.get(DnsZoneModel.ORIGIN), hostname);
            if (relative != null) {
                if (!v4.isEmpty()) {
                    writeDnsRow(records, zoneId, relative, DnsRecordModel.TYPE_A, v4);
                }
                if (!v6.isEmpty()) {
                    writeDnsRow(records, zoneId, relative, DnsRecordModel.TYPE_AAAA, v6);
                }
                touchedZones.add(zoneId);
            }
        }
        for (Integer zoneId : touchedZones) {
            if (zoneId != null) {
                DnsZoneStore.INSTANCE.bumpSerialAndReload(zoneId);
            }
        }
    }

    private static void writeDnsRow(@NonNull DnsRecordModel records, int zoneId,
                                    @NonNull String name, @NonNull String type,
                                    @NonNull String value) {
        Row record = records.createEmptyRow();
        record.set(DnsRecordModel.ZONE_ID, zoneId);
        record.set(DnsRecordModel.NAME, name);
        record.set(DnsRecordModel.TYPE, type);
        record.set(DnsRecordModel.VALUE, value);
        record.set(DnsRecordModel.ENABLED, true);
        records.save(record);
    }

    private static void removeGeneratedDomains(int previewId) {
        var domains = Models.get(SiteDomainModel.class);
        for (Row row : generatedDomainsOf(previewId)) {
            domains.delete(row.get(SiteDomainModel.ID));
        }
    }

    private static void removeGeneratedDns(int previewId) {
        var records = Models.get(DnsRecordModel.class);
        Set<Integer> zones = new LinkedHashSet<>();
        for (Row row : generatedDnsOf(previewId)) {
            zones.add(row.get(DnsRecordModel.ZONE_ID));
            records.delete(row.get(DnsRecordModel.ID));
        }
        for (Integer zoneId : zones) {
            if (zoneId != null) {
                DnsZoneStore.INSTANCE.bumpSerialAndReload(zoneId);
            }
        }
    }

    /** Rows carrying EXACTLY this preview's attribution; nothing else is ever touched. */
    private static @NonNull List<Row> generatedDomainsOf(int previewId) {
        return Models.get(SiteDomainModel.class).find()
            .where(SiteDomainModel.GENERATED_BY.eq(PreviewDomains.SOURCE))
            .where(SiteDomainModel.GENERATED_FOR_MODEL.eq(
                PreviewDeploymentModel.MODEL_ID.toString()))
            .where(SiteDomainModel.GENERATED_FOR_ID.eq(previewId))
            .all();
    }

    private static @NonNull List<Row> generatedDnsOf(int previewId) {
        return Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.GENERATED_BY.eq(PreviewDomains.SOURCE))
            .where(DnsRecordModel.GENERATED_FOR_MODEL.eq(
                PreviewDeploymentModel.MODEL_ID.toString()))
            .where(DnsRecordModel.GENERATED_FOR_ID.eq(previewId))
            .all();
    }

    /**
     * Deterministic generated hostname: {@code <site-slug>--<ref-slug>.<base>}. The
     * double hyphen cannot appear in either slug (single hyphens only), so two
     * different (site, ref) pairs compose to distinct labels -- but a DNS label caps at
     * 63 chars, and plain truncation made every pair sharing a 63-char prefix collide
     * (and a 63+-char site slug truncated the ref away entirely): a cross-tenant denial
     * of preview creation, since refuseRouteConflicts refuses the second row. An
     * over-long label therefore keeps a truncated prefix plus a digest of the FULL
     * composed label, so distinctness survives truncation and the derivation stays a
     * pure function.
     */
    public static @NonNull String hostnameFor(@NonNull String siteSlug, @NonNull String ref,
                                              @NonNull String baseDomain) {
        return composeHostname(labelOf(siteSlug) + "--" + labelOf(ref), baseDomain);
    }

    private static @NonNull String composeHostname(@NonNull String composed,
                                                   @NonNull String baseDomain) {
        String label = composed;
        if (label.length() > 63) {
            String digest = SecureTokens.sha256Hex(label).substring(0, 8);
            String prefix = label.substring(0, 63 - 1 - digest.length());
            while (prefix.endsWith("-")) {
                prefix = prefix.substring(0, prefix.length() - 1);
            }
            label = prefix + "-" + digest;
        }
        return label + "." + baseDomain.toLowerCase(Locale.ROOT);
    }

    /** One DNS-safe label: THE shared slugifier, with a placeholder for an empty result. */
    private static @NonNull String labelOf(@NonNull String value) {
        String label = SlugText.slugify(value);
        return label.isEmpty() ? "x" : label;
    }

    private static @NonNull Instant expiry() {
        return Now.instant().plusSeconds(
            HohenheimSettings.positiveOrDefault(HohenheimSettings.Previews.LIFETIME_MINUTES) * 60L);
    }

    private interface ScopedWork {
        void run() throws Exception;
    }

    private static void inScope(int previewId, @NonNull ScopedWork work) throws Exception {
        GeneratedRows.as(new GeneratedRows.Attribution(PreviewDomains.SOURCE,
            PreviewDeploymentModel.MODEL_ID.toString(), previewId), work::run);
    }

    /**
     * Per-(application, ref) serialization so a webhook burst cannot race itself; the
     * monitor comes from the shared registry the release lane locks on, in its own key
     * space -- a preview build must never block a production deploy.
     */
    private static @NonNull Object lockFor(int applicationId, @NonNull String ref) {
        return ConvergenceLocks.forPreview(applicationId, ref);
    }

}
