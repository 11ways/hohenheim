package be.elevenways.hohenheim.server.application;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.ConsoleKind;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.build.BuildArtifacts;
import be.elevenways.hohenheim.server.build.BuildQuota;
import be.elevenways.hohenheim.server.build.BuildRequest;
import be.elevenways.hohenheim.server.build.SandboxedBuilds;
import be.elevenways.hohenheim.server.database.DatabaseEnvInjection;
import be.elevenways.hohenheim.server.database.InstanceDatabaseLinks;
import be.elevenways.hohenheim.server.docker.*;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.RestoreWaits;
import be.elevenways.hohenheim.server.instance.StaticSiteKind;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.RuntimeImages;
import be.elevenways.hohenheim.server.instance.RuntimeImageBuilds;
import be.elevenways.hohenheim.server.instance.SourceBuildDetail;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.hohenheim.server.instance.CertificateHandOvers;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.preview.PreviewDeployments;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.source.SiteSources;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.QueryBuilder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The wiring between the APPLICATION record and the canonical runtime-resource contract:
 * every deploy of an application produces an owned {@code hohenheim:release} instance,
 * created/stopped/destroyed through {@link InstanceService}. The application record keeps
 * the source, the build, the variables and the volumes and never owns a container itself.
 *
 * AIDEV-NOTE: this class was {@code SiteInstances} and was keyed to the SITE.
 * The re-key is what makes an application a first-class record: a site is now merely a
 * hostname pointing AT an application ({@code sites.instance_id} + the {@code instance}
 * upstream kind), several sites may point at the same one, and an application with no site
 * at all still deploys, rolls back and keeps its volumes.
 *
 * AIDEV-NOTE: entries here run inside {@code GeneratedRows.as(...)} DELIBERATELY. The
 * application record's own authority gates already judged the write that leads here; the
 * runtime convergence that follows is system work, exactly like the ACME publisher. Without
 * the scope, a tenant deploying their (granted) application would be re-asked for INSTANCE
 * capabilities they structurally cannot hold.
 */
public final class ApplicationReleases {

    /** The GeneratedRows source token, and the Accountability origin of every write here. */
    public static final String SOURCE = "application";

    /** Where a release stores the owner-keyed host directories it must mount. */
    public static final String VOLUME_MOUNTS = "volume_mounts";

    /** Where a release stores the digests of the file secrets it was staged with (ReleaseKind declares it). */
    public static final String FILE_SECRET_DIGESTS = "file_secret_digests";

    /** Where a release stores the digests of its application's config files it was staged with (ReleaseInputs). */
    public static final String CONFIG_FILE_DIGESTS = "config_file_digests";

    /** Where a release stores the expiry of each certificate handed to its application, by folder. */
    public static final String CERTIFICATE_EXPIRIES = "certificate_expiries";

    /**
     * Where a release built from a repository stores the keyed digest of what its image was built from
     * ({@link #buildIdentity}): the same again reuses its image, so a changed setting builds nothing.
     */
    public static final String BUILD_IDENTITY = "build_identity";

    /**
     * Where a release stores the device files of its server its container was made with, each with the server's group
     * owning it (InstanceDevices.madeWithOf): what the records compare a card given, taken back or made to compute
     * with.
     */
    public static final String DEVICE_FILES = "device_files";

    /** Where a release of an application deployed from a file stores that file's path. */
    public static final String ARTIFACT_PATH = "artifact_path";

    /** Where a release stores the user number it runs as, set only for an application that runs as its own user. */
    public static final String RUN_USER = "run_user";

    private ApplicationReleases() {
    }

    /**
     * The outcome of one convergence pass: the release instance and its live status.
     *
     * AIDEV-NOTE: "these settings" in the unchanged words is true because the source fingerprint
     * (ReleaseEngine.sourceIdentity) hashes the resolved settings, which carry the app's variables and its attached
     * databases' injected variables, credentials included (resolvedSettings: InstanceVariables.applyToSettings with
     * DatabaseEnvInjection.envForInstance), and folds each database link's status and last change; a changed one makes
     * a new release, never this answer.
     *
     * @param refused   why the new release never took over while the prior one kept serving (its pre-deploy command or
     *                  its health gate refused it); null when the pass deployed what it was asked to
     * @param unchanged why nothing changed, in words: the release that serves already runs this source with these
     *                  settings, or a roll back pins the app to the release it runs, and it was left running, never
     *                  restarted; null for a pass that deployed or started one
     */
    public record Release(int instanceId, @NonNull InstanceStatus status, @Nullable RuntimeException refused,
                          @Nullable Microcopy unchanged) {

        /** A pass that deployed what it was asked to. */
        public Release(int instanceId, @NonNull InstanceStatus status) {
            this(instanceId, status, null, null);
        }

        /** A pass whose new release was refused while the prior one kept serving. */
        public Release(int instanceId, @NonNull InstanceStatus status, @Nullable RuntimeException refused) {
            this(instanceId, status, refused, null);
        }
    }

    /**
     * The spec a release deploys, beside the build that made its image.
     *
     * @param settings         the release's settings, stored verbatim on its instance row
     * @param buildOperationId the {@code build_operations} row that built the image; null when nothing was built
     * @param reusedFrom       the release whose image built from the same source is used again, nothing built now;
     *                         null when the image was built, pulled or laid over a runtime image now
     */
    public record DesiredSpec(@NonNull Map<String, Object> settings, @Nullable Integer buildOperationId,
                              @Nullable Integer reusedFrom) {
    }

    /**
     * Install the ownership funnel on the instance write pipeline (MODULES stage).
     *
     * AIDEV-NOTE: the mechanics live in {@link OwnedInstances} -- the guard, the
     * generated-only kind refusal and the scope are shared by every owning tier. What keeps
     * {@code release} unwritable from the admin form is {@code ReleaseKind.generatedOnly()},
     * a declaration on the kind rather than a name in a hook.
     */
    public static synchronized void install() {
        OwnedInstances.install();
    }

    /**
     * Converge an application's owned release onto the resolved settings: build the image
     * for a git-sourced application, then deploy ONLY when the desired settings changed or
     * the workload is not running -- an unchanged, running release is reused.
     *
     * AIDEV-NOTE: the whole pass -- read the serving release, resolve/build the spec, flip
     * the roles, schedule the drain -- runs under the application's operation lock
     * ({@link InstanceOperationLock}, which replaced the convergence monitor), and
     * that read-to-flip span is exactly what the lock is for. Without it a webhook and a
     * Deploy button (or two pushes) both read the SAME serving release, both build, and
     * both flip: two rows end up role {@code serving}, {@code ownedServing} picks the
     * newer, and the older runs forever -- no sweeper walks a second serving row, and it
     * keeps its port claim and its booked capacity.
     *
     * AIDEV-NOTE: the second converge WAITS, it does not coalesce. Waiting is the honest
     * default: a push of commit N+1 arriving during the release of N must still deploy
     * N+1, and only the queued caller's own source can answer whether an in-flight
     * converge is equivalent to it. The cost of waiting is already paid for by the fast
     * lane below -- the waiter re-reads the freshly flipped release, finds its source
     * fingerprint equal and returns it without resolving a spec, so a duplicate deploy
     * costs one daemon inspect rather than a second build.
     *
     * The lock is NEVER held across the drain window: {@code scheduleDrain} only hands work
     * to a virtual thread, and that thread sleeps out the drain window after this method
     * (and the lock) has returned -- then takes the lock again for the drain itself.
     *
     * @param overrides source facts resolved outside the record (a fresh checkout's
     *        {@code build_context} and {@code commit_sha}); empty for a plain converge
     * @throws Violations naming the refusal (quota, image, fence, daemon)
     */
    public static @NonNull Release converge(int applicationId,
                                            @NonNull Map<String, Object> overrides) {
        return converge(applicationId, overrides, false);
    }

    /**
     * {@link #converge}, optionally past a rollback pin.
     *
     * @param liftRollbackPin true when a deliberate deploy request asks for the very source a rollback rejected
     *        ({@code DeployTrigger.liftsRollbackPin}); a plain converge keeps the rolled-back release serving
     */
    public static @NonNull Release converge(int applicationId, @NonNull Map<String, Object> overrides,
                                            boolean liftRollbackPin) {
        try {
            return InstanceOperationLock.production().exclusive(applicationId,
                InstanceOperationLock.Contention.QUEUE,
                () -> convergeLocked(applicationId, overrides, liftRollbackPin));
        } finally {
            // Every exit, a throw after the switch included: the containers taking their image from this app follow
            // what serves now (AppImageFollowers reads two rows and queues their restarts on their own claims).
            AppImageFollowers.converge(applicationId);
        }
    }

    /**
     * An image an archive carried, imported here, and what its archive says of the runtime image it was built over.
     *
     * @param id        its content address
     * @param reference the reference that runtime image had, null when the archive names none
     * @param recipe    the digest of that runtime image's recipe, null when the archive does not tell
     */
    public record CarriedImage(@NonNull String id, @Nullable String reference, @Nullable String recipe) {

        /** @return the image of an application's archive */
        public static @NonNull CarriedImage of(@NonNull BackupManifest manifest) {
            BackupManifest.ApplicationEntry entry = Objects.requireNonNull(manifest.application());
            Map<String, Object> runtime = entry.runtimeImage();
            return new CarriedImage(manifest.imageId(),
                runtime == null ? null : Texts.stringOrNull(runtime.get("docker_image")), entry.recipe());
        }
    }

    /**
     * {@link #restore(int, CarriedImage, String, InstanceService.RestoreVolumes)} of an app run from an uploaded
     * artifact.
     */
    public static @NonNull Release restore(int applicationId, @NonNull CarriedImage carried,
                                           InstanceService.@NonNull RestoreVolumes restoreVolumes) {
        return restore(applicationId, carried, null, restoreVolumes);
    }

    /**
     * Restore an imported image and its owner-keyed volumes before the first start.
     *
     * AIDEV-NOTE: recorded as {@link DeployTrigger#SYSTEM} work of whoever asked for the restore: a restore is the
     * control plane rebuilding a record, not a person pressing Deploy on it.
     *
     * @param commit the commit the image was built of, for an app built from its repository that a move carried; null
     *               for one laid over an uploaded artifact, whose source facts the restore planted
     */
    public static @NonNull Release restore(int applicationId, @NonNull CarriedImage carried, @Nullable String commit,
                                           InstanceService.@NonNull RestoreVolumes restoreVolumes) {
        try {
            return DeployAttribution.supply(DeployTrigger.SYSTEM, () -> InstanceOperationLock.production().exclusive(
                applicationId, InstanceOperationLock.Contention.QUEUE,
                () -> restoreLocked(applicationId, carried, commit, restoreVolumes)));
        } finally {
            // A restore makes a NEW app no container can name yet; asked anyway, so every switch door asks.
            AppImageFollowers.converge(applicationId);
        }
    }

    /** {@link #restore}'s body; the caller holds the application's operation lock. */
    private static @NonNull Release restoreLocked(int applicationId, @NonNull CarriedImage carried,
                                                  @Nullable String commit,
                                                  InstanceService.@NonNull RestoreVolumes restoreVolumes) {
        if (ownedServing(applicationId) != null) {
            throw new IllegalStateException("Restore requires a new application and an imported image digest");
        }
        return importedRelease(applicationId, carried, commit, restoreVolumes, false);
    }

    /**
     * The first release of an application from the image a backup carried, imported here, its source facts kept.
     *
     * @param preDeploy whether the app's command before each deploy runs: never for a restore's own start, as for
     *                  every first deploy for a person's deploy of a restored app that waited (RestoreWaits)
     */
    private static @NonNull Release importedRelease(int applicationId, @NonNull CarriedImage carried,
                                                    @Nullable String commit,
                                                    InstanceService.@Nullable RestoreVolumes restoreVolumes,
                                                    boolean preDeploy) {
        if (!ImageIds.isContentAddressed(carried.id())) {
            throw new IllegalStateException("Restore requires a new application and an imported image digest");
        }
        Row application = requireApplication(applicationId);
        // A moved app built from its repository serves the commit its image was built of; its next deploy builds here.
        Map<String, Object> source = resolvedSettings(application, commit == null ? Map.of()
            : Map.of("commit_sha", commit));
        ReleaseEngine.SourceIdentity here = ReleaseEngine.sourceIdentity(applicationId, source);
        // AIDEV-NOTE: what the image was built over, never what this Hohenheim's image is now: recorded as today's, a
        // backup of before an update ran the old browser for good, as no deploy found anything to change (2026-12-24).
        ReleaseEngine.SourceIdentity identity = here.with(
            SourceMarks.imageCarried(source, carried.reference(), carried.recipe()));
        Map<String, Object> imported = new LinkedHashMap<>(source);
        imported.remove("build_context");
        imported.remove(ARTIFACT_PATH);
        imported.remove("tag");
        imported.put(InstanceKindFields.IMAGE, carried.id());
        int serverId = HostModel.canonicalHostId(application.get(InstanceModel.HOST_ID));
        try {
            return inScope(applicationId, () -> {
                DesiredSpec desired = desiredSettings(new HostService().clientFor(serverId),
                        application, imported);
                for (String key : List.of(ARTIFACT_PATH, "commit_sha")) {
                    if (source.containsKey(key)) {
                        desired.settings().put(key, source.get(key));
                    }
                }
                identity.recordIn(desired.settings());
                return ReleaseEngine.initialRelease(applicationId, application.get(InstanceModel.NAME),
                    serverId, desired, identity.fingerprint(), restoreVolumes, preDeploy);
            });
        } catch (RuntimeException unchecked) {
            throw unchecked;
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** {@link #converge}'s body; callers hold the application's operation lock. */
    private static @NonNull Release convergeLocked(int applicationId, @NonNull Map<String, Object> overrides,
                                                   boolean liftRollbackPin) {
        // An application's databases are attached to it, not to the release that runs it: the release's own deploy
        // finds none, so the converge refuses here, in the words of the database that is not ready, before anything
        // is built or started (F52: a release started with its credential family empty).
        InstanceDatabaseLinks.requireReady(applicationId);
        Row application = requireApplication(applicationId);
        // A restored app that waited for its database (RestoreWaits): its first release runs the program the backup
        // carried, imported at its restore, unless the deploy brings a source of its own (an upload, a checkout); the
        // deploy policy let only a person's deploy here.
        CarriedImage held = RestoreWaits.heldImage(application);
        if (held != null && overrides.isEmpty() && ownedServing(applicationId) == null) {
            return importedRelease(applicationId, held, null, null, true);
        }
        Map<String, Object> settings = resolvedSettings(application, overrides);
        String applicationName = application.get(InstanceModel.NAME);
        int serverId = HostModel.canonicalHostId(application.get(InstanceModel.HOST_ID));
        DockerClient docker = new HostService().clientFor(serverId);
        ReleaseEngine.SourceIdentity source = ReleaseEngine.sourceIdentity(applicationId, settings);
        String fingerprint = source.fingerprint();

        try {
            return inScope(applicationId, () -> {
                Row serving = ownedServing(applicationId);

                // A build context WITHOUT a commit identity has no source fingerprint a
                // reload can trust (the content can change under the same path), so it
                // always resolves the spec.
                boolean fingerprintable = trimmed(settings.get("build_context")).isEmpty()
                    || !trimmed(settings.get("commit_sha")).isEmpty();

                // Unchanged source reuses its immutable release without resolving a new spec or rebuilding, once
                // nothing else it is made of changed either (ReleaseInputs): a folder declared, moved or taken away
                // since, or a running container made otherwise than the app is declared now, takes the release lane
                // below. A stopped workload restarts from that same image, its container made anew as declared.
                if (fingerprintable && serving != null
                        && serverId == HostModel.canonicalHostId(serving.get(InstanceModel.HOST_ID))
                        && source.madeFromRecording(serving)) {
                    int servingId = serving.get(InstanceModel.ID);
                    InstanceStatus live =
                        reusableStatus(docker, servingId, storedSettings(serving));
                    if (ReleaseInputs.changedBeyondSource(applicationId, serving, live != null).isEmpty()) {
                        if (live != null) {
                            ReleaseEngine.requireHealthy(servingId, live, storedSettings(serving), serverId);
                            return new Release(servingId, live, null, unchangedWords(applicationName, serving));
                        }
                        // The immutable image and encrypted variable snapshot still represent
                        // this source; restarting needs neither a checkout nor a rebuild.
                        InstanceStatus restarted = new InstanceService().deploy(servingId);
                        ReleaseEngine.requireHealthy(servingId, restarted, storedSettings(serving), serverId);
                        return new Release(servingId, restarted);
                    }
                }

                // Rollback pin: the operator rejected exactly this source, so converge
                // on the ROLLED-BACK release instead of re-releasing the rejected spec --
                // unless the operator now deliberately asks for that source again. What changed beside the source
                // since (ReleaseInputs) is named, never answered as nothing changed: a release of it would be one of
                // the rejected source, which only a person's deploy makes.
                if (!liftRollbackPin && serving != null
                        && ReleaseEngine.pinnedByRollback(applicationId, source)) {
                    int servingId = serving.get(InstanceModel.ID);
                    if (InstanceModel.STATUS_RUNNING.equals(serving.get(InstanceModel.STATUS))) {
                        InstanceStatus live =
                            reusableStatus(docker, servingId, storedSettings(serving));
                        if (live != null) {
                            ReleaseEngine.requireHealthy(servingId, live, storedSettings(serving),
                                HostModel.canonicalHostId(serving.get(InstanceModel.HOST_ID)));
                            List<ReleaseInputs.Input> beyond =
                                ReleaseInputs.changedBeyondSource(applicationId, serving, true);
                            // Nothing restarted: said in its own words, never "Deployed" (S2).
                            return new Release(servingId, live, null, beyond.isEmpty()
                                ? HohenheimMicrocopy.DEPLOYMENTS.of("deploy_pinned").withArg("name", applicationName)
                                : HohenheimMicrocopy.DEPLOYMENTS.of("deploy_pinned_changed")
                                    .withArg("name", applicationName)
                                    .withArg("changed", ReleaseInputs.wordsOf(beyond)));
                        }
                    }
                    InstanceStatus restarted = new InstanceService().deploy(servingId);
                    ReleaseEngine.requireHealthy(servingId, restarted, storedSettings(serving),
                        HostModel.canonicalHostId(serving.get(InstanceModel.HOST_ID)));
                    return new Release(servingId, restarted);
                }

                // Every lane below makes a new release; what serves unchanged was answered above.
                RuntimeImages.requireDeployable(application);

                if (serving == null) {
                    DesiredSpec desired = desiredSettings(docker, application, settings);
                    source.recordIn(desired.settings());
                    return ReleaseEngine.initialRelease(applicationId, applicationName, serverId,
                        desired, fingerprint, null, true);
                }

                // Changed source over an existing release: the health-gated lane.
                return ReleaseEngine.release(docker, applicationName, serverId, serving, source);
            });
        } catch (Violations refused) {
            throw refused;
        } catch (RuntimeException | Error unchecked) {
            throw unchecked;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Live status of the application's SERVING release; null when there is none. */
    public static @Nullable InstanceStatus liveStatus(int applicationId) {
        Row instance = ownedServing(applicationId);
        if (instance == null) {
            return null;
        }
        return new InstanceService().liveStatus(instance.get(InstanceModel.ID));
    }

    /**
     * Stop the application's running releases -- the serving one plus any still-draining
     * retired one. A release that refuses the stop in words (another operation holds it, a deploy still starting it)
     * refuses the application's Stop in those words; any other failure leaves the claims parked by
     * InstanceService.stop and the reconciler surfaces the rest.
     *
     * AIDEV-NOTE: a refusal used to be logged and swallowed, so a Stop pressed while the app was still starting
     * answered as done and did nothing (rehearsal U1.16, 2026-11-30).
     *
     * AIDEV-NOTE: the daemon is asked beside the record: a start that failed halfway (its health probe refused)
     * leaves a record that says otherwise over a container the daemon still runs, which a Stop skipped (RS2).
     *
     * AIDEV-NOTE: a serving release in error with nothing running is the app's state too: skipped, Stop answered
     * "stopped" over an app that stayed in error and kept asking for attention. A retired or in-flight release is not.
     *
     * @return whether the serving release was ended by this stop, so the app itself stopped now
     * @throws DomainRefusal a release's refusal of its stop
     * @throws Violations    a release's refusal of its stop, in its words
     */
    public static boolean stopFor(int applicationId) {
        // Kept past a later release's failure: the app stopped with its serving one.
        boolean[] ended = {false};
        try {
            inScope(applicationId, () -> {
                InstanceService instances = new InstanceService();
                Row serving = ownedServing(applicationId);
                Integer servingId = serving == null ? null : serving.get(InstanceModel.ID);
                for (Row instance : ownedInstances(applicationId)) {
                    int releaseId = instance.get(InstanceModel.ID);
                    boolean serves = Integer.valueOf(releaseId).equals(servingId);
                    if (InstanceModel.STATUS_RUNNING.equals(instance.get(InstanceModel.STATUS))
                            || InstanceModel.STATUS_STARTING.equals(instance.get(InstanceModel.STATUS))
                            || instances.liveStatus(releaseId).running()) {
                        instances.stop(releaseId);
                        ended[0] |= serves;
                    } else if (serves && InstanceModel.STATUS_ERROR.equals(instance.get(InstanceModel.STATUS))) {
                        instances.settleStopped(releaseId);
                        ended[0] = true;
                    }
                }
                return null;
            });
        } catch (DomainRefusal | Violations refused) {
            throw refused;
        } catch (Exception e) {
            Blast.log("APPLICATION: stop of application", applicationId, "failed -",
                e.getMessage());
        } finally {
            ApplicationUpstreams.invalidate(applicationId);
        }
        return ended[0];
    }

    /**
     * Starts the application's serving release again as it stands, its health probed as a converge's restart of it
     * is: never a new release, whatever changed since (what an in-place restore of its folders hands back).
     *
     * @return its status once healthy, null when nothing serves
     * @throws Violations when it does not start or answer healthy
     */
    public static @Nullable InstanceStatus startServing(int applicationId) {
        Row serving = ownedServing(applicationId);
        if (serving == null) {
            return null;
        }
        int servingId = serving.get(InstanceModel.ID);
        InstanceStatus[] started = new InstanceStatus[1];
        inScopeUnchecked(applicationId, () -> started[0] = new InstanceService().deploy(servingId));
        ReleaseEngine.requireHealthy(servingId, started[0], storedSettings(serving),
            HostModel.canonicalHostId(serving.get(InstanceModel.HOST_ID)));
        ApplicationUpstreams.invalidate(applicationId);
        return started[0];
    }

    /**
     * Runs the serving release's command before each deploy on kept folders a restore just put back, while the app
     * stands stopped; nothing for an app without one, or that nothing serves.
     *
     * AIDEV-NOTE: the release stays and its data becomes older than it, which no start makes good: a start of a release
     * runs no command (its own deploy ran it), so a program that migrates its data there refused to start on what it
     * was given back (Gobelijn, 2026-12-24). An app that was stopped too: its later Start runs none either.
     *
     * @throws Violations in the words a deploy refuses with when the command fails or its time is up
     */
    public static void prepareRestored(int applicationId) {
        Row serving = ownedServing(applicationId);
        if (serving == null) {
            return;
        }
        int servingId = serving.get(InstanceModel.ID);
        inScopeUnchecked(applicationId, () -> PreDeployCommand.run(line -> Blast.log("APPLICATION: restore of",
            applicationId, "-", ConsoleRedaction.redactWhole(line, servingId)), servingId, storedSettings(serving)));
    }

    /**
     * Ends the command {@link #prepareRestored} ran when Hohenheim stopped, before its folders are put back again.
     *
     * @throws IllegalStateException when it may still run
     */
    public static void endPreparing(int applicationId) {
        Row serving = ownedServing(applicationId);
        if (serving != null && !trimmed(storedSettings(serving).get(InstanceKindFields.PRE_DEPLOY_COMMAND)).isEmpty()) {
            new InstanceService().endPreDeploy(serving.get(InstanceModel.ID));
        }
    }

    /**
     * Verified end of life, called by the application's delete path. EVERY release dies
     * here -- serving, retained rollback target and any in-flight candidate alike.
     *
     * AIDEV-NOTE: the VOLUMES deliberately survive. The record is soft-deleted and therefore
     * restorable, so removing the directories here would make a restore come back to empty
     * storage; the site tier's own delete path made the same call for the same reason. The
     * reconciler surfaces a soft-deleted owner's volumes as orphans, which is an operator
     * decision with the data still on disk.
     *
     * @throws Violations when the daemon cannot confirm a teardown; the delete is refused
     *         rather than leaving a running container behind a dead record
     */
    public static void destroyFor(int applicationId) {
        destroyFor(applicationId, UnfinishedDestroys.Policy.AUTOMATIC);
    }

    /**
     * {@link #destroyFor(int)}, each release destroyed under {@code policy}: the application's own requested Delete
     * is the one way to retry a release whose destroy was left unfinished (a release takes no Delete of its own).
     */
    public static void destroyFor(int applicationId, UnfinishedDestroys.@NonNull Policy policy) {
        List<Row> owned = ownedInstances(applicationId);
        ApplicationUpstreams.invalidate(applicationId);
        // Previews are releases of THIS application on their own hostnames; they cannot
        // outlive the record whose source they build (the soft delete fires no remove hook
        // that would ever reclaim them).
        PreviewDeployments.destroyForApplication(applicationId, policy);
        if (owned.isEmpty()) {
            return;
        }
        // Captured BEFORE the destroys soft-delete the rows the derivation reads.
        Set<Integer> servers = new LinkedHashSet<>();
        for (Row instance : owned) {
            servers.add(HostModel.canonicalHostId(instance.get(InstanceModel.HOST_ID)));
        }
        try {
            inScope(applicationId, () -> {
                for (Row instance : owned) {
                    int releaseId = instance.get(InstanceModel.ID);
                    try {
                        new InstanceService().destroy(releaseId, policy);
                    } catch (Violations refused) {
                        // The engine's own drain may have removed a superseded release since the list was read:
                        // a release already gone is at its end of life, anything else still refuses.
                        Row stored = StoredRows.byId(Models.get(InstanceModel.class), releaseId);
                        if (stored != null && stored.get(InstanceModel.DELETED_AT) == null) {
                            throw refused;
                        }
                    }
                }
                return null;
            });
            // Every release container is gone, so the application's database link networks
            // have no consumer left to disconnect: remove them all, verified.
            InstanceDatabaseNetworks.sweepFor(applicationId, true, servers);
            // The workload is gone, so nothing holds the build artifacts any more.
            BuildArtifacts.pruneSuperseded(new HostService().clientFor(HostModel.localHostId()),
                InstanceModel.MODEL_ID.toString(), applicationId, "");
        } catch (Violations refused) {
            throw refused;
        } catch (RuntimeException | Error unchecked) {
            throw unchecked;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // -- release ownership ----------------------------------------------------

    /** Whether a deploy of the application is under way: a release operation in flight, or its build running. */
    public static boolean deploying(int applicationId) {
        return deployingAmong(List.of(applicationId)).contains(applicationId);
    }

    /** @return which of these applications (or workspaces) have a deploy under way, read in two queries */
    public static @NonNull Set<Integer> deployingAmong(@NonNull Collection<Integer> applicationIds) {
        Set<Integer> deploying = new LinkedHashSet<>();
        if (applicationIds.isEmpty()) {
            return deploying;
        }
        String owner = InstanceModel.MODEL_ID.toString();
        deploying.addAll(Models.get(ReleaseOperationModel.class).inFlightAmong(owner, applicationIds));
        deploying.addAll(Models.get(BuildOperationModel.class).buildingAmong(owner, applicationIds));
        return deploying;
    }

    /**
     * The application's SERVING release, or null. Newest-first so a crash between the two
     * role-flip writes of a switch (both rows briefly serving) resolves to the row the
     * probe just passed; boot recovery completes the flip.
     */
    public static @Nullable Row ownedServing(int applicationId) {
        return servingReleases()
            .where(InstanceModel.GENERATED_FOR_ID.eq(applicationId))
            .orderBy(InstanceModel.ID, SortOrder.DESC)
            .first();
    }

    /** What of an application its serving release does not run yet. */
    public enum NotLive {

        /** Nothing: a deploy would make the release that serves. */
        NOTHING,

        /** A newer version of its runtime image, which Hohenheim brought: nobody changed the app. */
        NEWER_RUNTIME_IMAGE,

        /**
         * A newer release somebody rolled back, nothing changed since: the older one that serves is what they chose, and
         * a deploy brings the newer one back ({@link ReleaseEngine.RolledBack}).
         */
        ROLLED_BACK,

        /** Something somebody changed since: a setting, a variable, a file, a folder, a database, a device. */
        CHANGES
    }

    /**
     * Whether the application's stored configuration differs from the one its serving release was produced from, so a
     * saved change is not live until the next deploy; false while nothing serves or the release names no fingerprint.
     *
     * AIDEV-NOTE: what a deploy compares (ReleaseInputs), read from the records alone: a folder declared,
     * moved or taken away, a config file or a device of its server given, changed or taken back since the release
     * reads as a change not live, as the deploy releases it. How the container was made (shared folders, host ports,
     * network role) is the daemon's to tell and is no part of this read; a shared folder's change has its own notice
     * (AppHealth.foldersWaitingOr). Which input is said where: ReleaseInputs.changedInRecords.
     */
    public static boolean configPending(@NonNull Row application) {
        int applicationId = application.get(InstanceModel.ID);
        return notLive(application, PendingReads.among(List.of(application)),
            InstanceDevices.madeWithOf(applicationId)) == NotLive.CHANGES;
    }

    /**
     * What of the application is not live yet, over the record reads a page made once for all its applications
     * ({@link PendingReads#among}); {@link NotLive#NOTHING} while nothing serves or the release names no fingerprint.
     *
     * AIDEV-NOTE: what Hohenheim moved by itself since the release (ReleaseComparison) is no change of the owner's,
     * though the next deploy takes it: said as one, every app on a built-in image read "changes not live yet" after an
     * update of Hohenheim (2026-12-24).
     *
     * AIDEV-NOTE: a rolled back app is asked first whether anything changed since the roll back: judged by the release
     * that serves alone it read "changes not live yet" though nobody changed it (an uploaded program's accepted file is
     * the newer one, Nightstrom, 2026-12-24).
     * @param devicesNow what a container of the application made now is given of its server's devices
     *                   (InstanceDevices.madeWithAmong reads it once for a page of apps)
     */
    public static @NonNull NotLive notLive(@NonNull Row application, @NonNull PendingReads reads,
                                           @NonNull Map<String, String> devicesNow) {
        Integer id = application.get(InstanceModel.ID);
        Row serving = reads.serving().get(id);
        ReleaseEngine.RolledBack rolledBack = reads.rolledBack().get(id);
        if (serving == null) {
            return NotLive.NOTHING;
        }
        Map<String, String> configFiles = reads.configFiles().getOrDefault(id, Map.of());
        Map<String, String> mounts = reads.mounts().getOrDefault(id, Map.of());
        boolean recordsDiffer = !ReleaseInputs.changedInRecords(serving, configFiles, mounts, devicesNow).isEmpty();
        if (recordsDiffer && rolledBack == null) {
            return NotLive.CHANGES;
        }
        // Read off the stored column: a fingerprint is never a variable, so no read of the release's variables (LE8).
        boolean unrecorded = trimmed(InstanceModel.settingsOf(serving).get("source_fingerprint")).isEmpty();
        if (unrecorded && rolledBack == null) {
            return NotLive.NOTHING;
        }
        ReleaseEngine.SourceIdentity now = ReleaseEngine.sourceIdentity(id, configuredSettings(application, serving));
        if (rolledBack != null && rolledBack.rejects(overCommitOf(application, now, rolledBack.rejected()))
                && (rolledBack.rejected() == null ? !recordsDiffer : ReleaseInputs.changedSinceRollback(serving,
                    rolledBack.rejected(), configFiles, mounts, devicesNow).isEmpty())) {
            return NotLive.ROLLED_BACK;
        }
        if (recordsDiffer) {
            return NotLive.CHANGES;
        }
        if (unrecorded) {
            return NotLive.NOTHING;
        }
        ReleaseEngine.SourceIdentity made = ReleaseComparison.of(application, serving, now).made();
        if (made == null) {
            return NotLive.CHANGES;
        }
        return made.sameImageAs(now) ? NotLive.NOTHING : NotLive.NEWER_RUNTIME_IMAGE;
    }

    /**
     * @return {@code source} over the commit {@code release} was built of, for an application built from its
     *         repository: which commit a release checked out is no change of the application's configuration
     */
    private static ReleaseEngine.@NonNull SourceIdentity overCommitOf(@NonNull Row application,
                                                                      ReleaseEngine.@NonNull SourceIdentity source,
                                                                      @Nullable Row release) {
        if (release == null || !SiteSources.hasRepository(storedSettings(application))) {
            return source;
        }
        Map<String, Object> settings = new LinkedHashMap<>(source.settings());
        settings.put("commit_sha", InstanceModel.settingsOf(release).get("commit_sha"));
        return source.with(settings);
    }

    /**
     * What {@link #notLive} reads of the records of a page of applications, each in one read whatever their
     * number: their serving releases, their config files' digests, their folders' mounts, which deploy now and which
     * were rolled back.
     *
     * AIDEV-NOTE: the source fingerprint (settings, variables, databases) is still resolved per application asked
     * (ReleaseEngine.sourceIdentity): the deploy's own resolution, two reads of its variables and two of its database
     * links per application, never a page copy of them a deploy could disagree with (LE7, LE8).
     *
     * @param serving     per application, its serving release; one nothing serves is absent
     * @param configFiles per served application holding any, its config files' digests (ReleaseInputs)
     * @param mounts      per served application, its declared folders' mounts (InstanceVolumes.declaredMountsAmong)
     * @param deploying   the applications with a deploy under way ({@link #deployingAmong})
     * @param rolledBack  per served application that was rolled back, the release that was rejected
     */
    public record PendingReads(@NonNull Map<Integer, Row> serving,
                               @NonNull Map<Integer, Map<String, String>> configFiles,
                               @NonNull Map<Integer, Map<String, String>> mounts,
                               @NonNull Set<Integer> deploying,
                               @NonNull Map<Integer, ReleaseEngine.RolledBack> rolledBack) {

        /** @return the reads of these applications: none at all for an empty page */
        public static @NonNull PendingReads among(@NonNull List<Row> applications) {
            if (applications.isEmpty()) {
                return new PendingReads(Map.of(), Map.of(), Map.of(), Set.of(), Map.of());
            }
            List<Integer> ids = new ArrayList<>();
            for (Row application : applications) ids.add(application.get(InstanceModel.ID));
            Set<Integer> deploying = deployingAmong(ids);
            Map<Integer, Row> serving = servingOfEach(ids);
            List<Row> served = new ArrayList<>();
            for (Row application : applications) {
                if (serving.containsKey((Integer) application.get(InstanceModel.ID))) served.add(application);
            }
            if (served.isEmpty()) {
                return new PendingReads(serving, Map.of(), Map.of(), deploying, Map.of());
            }
            return new PendingReads(serving, ReleaseInputs.configFileDigestsAmong(serving.keySet()),
                InstanceVolumes.declaredMountsAmong(served), deploying,
                ReleaseEngine.RolledBack.among(serving.keySet()));
        }
    }

    /**
     * The source fingerprint a deploy of the application's stored configuration would produce over the commit its
     * serving release was built from: the same resolution {@link #converge} fingerprints, the checkout path being
     * volatile and never part of it.
     */
    public static @NonNull String configuredFingerprint(@NonNull Row application, @NonNull Row serving) {
        return ReleaseEngine.sourceFingerprint(application.get(InstanceModel.ID),
            configuredSettings(application, serving));
    }

    /** The resolved settings {@link #configuredFingerprint} fingerprints. */
    private static @NonNull Map<String, Object> configuredSettings(@NonNull Row application, @NonNull Row serving) {
        Map<String, Object> overrides = new LinkedHashMap<>();
        if (SiteSources.hasRepository(storedSettings(application))) {
            overrides.put("build_context", "");
            overrides.put("commit_sha", InstanceModel.settingsOf(serving).get("commit_sha"));
        }
        return resolvedSettings(application, overrides);
    }

    /**
     * The row whose stored status speaks for each instance's runtime, keyed by instance id: an application's serving
     * release, its own record while nothing serves (which never runs), any other instance itself.
     *
     * AIDEV-NOTE: an application's record never runs and nothing stamps its status, so a page that read that status
     * called a live application "Not running" beside the release serving its visitors.
     */
    public static @NonNull Map<Integer, Row> runtimeRows(@NonNull List<Row> instances) {
        Map<Integer, Row> runtimes = new HashMap<>();
        List<Integer> applicationIds = new ArrayList<>();
        for (Row instance : instances) {
            Integer id = instance.get(InstanceModel.ID);
            runtimes.put(id, instance);
            if (InstanceKinds.isReleaseManaged(instance.get(InstanceModel.KIND))) {
                applicationIds.add(id);
            }
        }
        runtimes.putAll(servingOfEach(applicationIds));
        return runtimes;
    }

    /** {@link #runtimeRows} of one instance. */
    public static @NonNull Row runtimeRowOf(@NonNull Row instance) {
        return runtimeRows(List.of(instance)).get((Integer) instance.get(InstanceModel.ID));
    }

    /**
     * The instances whose runtime row ({@link #runtimeRows}) matches {@code onRuntime}: an application through its
     * serving release, every other instance and an application nothing serves through its own row.
     *
     * AIDEV-NOTE: a list filter on a runtime fact (the instance lists' Status) compiles through this, so it keeps
     * exactly the rows whose drawn runtime cell carries the value; filtering the application's own column kept a live
     * application out of "Running".
     */
    public static @NonNull Criteria runtimeMatches(@NonNull Criteria onRuntime) {
        Map<Integer, Row> serving = servingByApplication(servingReleases());
        if (serving.isEmpty()) {
            return onRuntime;
        }
        List<Integer> releaseIds = new ArrayList<>();
        for (Row release : serving.values()) {
            releaseIds.add(release.get(InstanceModel.ID));
        }
        List<Integer> matched = new ArrayList<>();
        for (Row release : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(releaseIds))
                .where(onRuntime).all()) {
            matched.add(release.get(InstanceModel.GENERATED_FOR_ID));
        }
        Criteria own = Criteria.and(InstanceModel.ID.notIn(serving.keySet()), onRuntime);
        return matched.isEmpty() ? own : Criteria.or(own, InstanceModel.ID.in(matched));
    }

    /**
     * The instance whose workload runs for this one: an application's serving release, null while nothing serves it
     * (its own record never runs), any other instance (or a missing one, for its resolve to refuse) itself.
     */
    public static @Nullable Integer workloadIdOf(int instanceId) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        if (instance == null || !InstanceKinds.isReleaseManaged(instance.get(InstanceModel.KIND))) {
            return instanceId;
        }
        Row serving = ownedServing(instanceId);
        return serving == null ? null : serving.get(InstanceModel.ID);
    }

    /**
     * {@link #workloadIdOf}, for a surface that works inside the workload (its console, shell or one-off command).
     *
     * @throws Violations {@code app_not_serving} naming the application when nothing serves it
     */
    public static int requireWorkloadIdOf(int instanceId) {
        Integer workload = workloadIdOf(instanceId);
        if (workload == null) {
            throw HohenheimViolations.instanceRefusal("app_not_serving",
                Objects.requireNonNull(Models.get(InstanceModel.class).findById(instanceId)), null);
        }
        return workload;
    }

    /**
     * {@link #ownedServing} among one application's releases already in hand: a linked server's, which are no rows of
     * this server's table.
     *
     * @return the newest serving release, null when none serves
     */
    public static @Nullable Row servingAmong(@NonNull Collection<? extends Row> releases) {
        Row serving = null;
        int newest = 0;
        for (Row release : releases) {
            int id = release.get(InstanceModel.ID);
            if (InstanceModel.MODEL_ID.toString().equals(release.get(InstanceModel.GENERATED_FOR_MODEL))
                    && InstanceModel.ROLE_SERVING.equals(release.get(InstanceModel.RUNTIME_ROLE))
                    && (serving == null || id > newest)) {
                serving = release;
                newest = id;
            }
        }
        return serving;
    }

    /** Every application's serving releases. */
    private static @NonNull QueryBuilder<Row> servingReleases() {
        return Models.get(InstanceModel.class).find()
            .where(InstanceModel.GENERATED_FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(InstanceModel.RUNTIME_ROLE.eq(InstanceModel.ROLE_SERVING));
    }

    /** The serving release of each application the query reads, keyed by application id. */
    private static @NonNull Map<Integer, Row> servingByApplication(@NonNull QueryBuilder<Row> serving) {
        Map<Integer, Row> byApplication = new HashMap<>();
        // Oldest first, so the newest of a half-flipped switch's two serving rows wins, as in ownedServing.
        for (Row release : serving.orderBy(InstanceModel.ID, SortOrder.ASC).all()) {
            byApplication.put(release.get(InstanceModel.GENERATED_FOR_ID), release);
        }
        return byApplication;
    }

    /** @return the serving release of each of these ids that is an application's with one, by application id */
    public static @NonNull Map<Integer, Row> servingOfEach(@NonNull Collection<Integer> ids) {
        return ids.isEmpty() ? Map.of()
            : servingByApplication(servingReleases().where(InstanceModel.GENERATED_FOR_ID.in(ids)));
    }

    /** Every live release of the application, whatever its role, newest first. */
    public static @NonNull List<Row> ownedInstances(int applicationId) {
        return OwnedInstances.ownedBy(InstanceModel.MODEL_ID, applicationId);
    }

    /**
     * Every release of the application in the trash, newest first: what its destroys verified gone, and what a delete
     * with its data then removes the data of (InstanceService.removeData).
     */
    public static @NonNull List<Row> destroyedInstances(int applicationId) {
        return Models.get(InstanceModel.class).find().onlyTrashed().noCache()
            .where(InstanceModel.GENERATED_FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(InstanceModel.GENERATED_FOR_ID.eq(applicationId))
            .orderBy(InstanceModel.ID, SortOrder.DESC).all();
    }

    /**
     * WHICH record owns the database links and volumes of a deploying workload: a release
     * carries neither, its application carries both.
     *
     * AIDEV-NOTE: this is the site lane's "resolve the serving release" asymmetry, kept but
     * inverted -- the consumer resolves its OWNER instead of the owner resolving its
     * consumer, which is answerable from the row already in hand and needs no query.
     */
    public static int linkOwnerOf(@NonNull Row instance) {
        Integer ownerId = instance.get(InstanceModel.GENERATED_FOR_ID);
        boolean generatedByApplication = ownerId != null
            && InstanceModel.MODEL_ID.toString().equals(
                instance.get(InstanceModel.GENERATED_FOR_MODEL));
        return generatedByApplication ? ownerId : instance.get(InstanceModel.ID);
    }

    /**
     * The instance whose CONTAINER consumes an owner's links: an application's serving
     * release, any other instance itself.
     *
     * @return null when a release-managed owner has nothing serving
     */
    public static @Nullable Integer consumerInstanceOf(int ownerId) {
        // Trashed included: the destroy-time link sweep asks this about a record it just trashed.
        Row owner = StoredRows.byId(Models.get(InstanceModel.class), ownerId);
        if (owner == null) {
            return null;
        }
        if (!InstanceKinds.isReleaseManaged(owner.get(InstanceModel.KIND))) {
            return ownerId;
        }
        Row serving = ownedServing(ownerId);
        return serving == null ? null : serving.get(InstanceModel.ID);
    }

    /** Run {@code work} inside the application's GeneratedRows attribution scope. */
    public static void inScopeUnchecked(int applicationId, @NonNull Runnable work) {
        OwnedInstances.inScopeUnchecked(SOURCE, InstanceModel.MODEL_ID, applicationId, work);
    }

    private static <T> T inScope(int applicationId, OwnedInstances.ScopedWork<T> work)
            throws Exception {
        return OwnedInstances.inScope(SOURCE, InstanceModel.MODEL_ID, applicationId, work);
    }

    // -- the spec -------------------------------------------------------------

    /**
     * The record's stored settings under the release settings its kind fixes ({@code InstanceKindHandler
     * #releaseSettings}): what every deploy lane reads, so a stored value can never override a kind's fixed builder.
     */
    public static @NonNull Map<String, Object> withKindFacts(@NonNull Row application) {
        Map<String, Object> settings = new LinkedHashMap<>(storedSettings(application));
        InstanceKindHandler kind = InstanceKinds.handlerOf(application);
        if (kind != null) {
            settings.putAll(kind.releaseSettings());
        }
        return settings;
    }

    /** Resolve source, runtime defaults and variable precedence before computing identity. */
    public static @NonNull Map<String, Object> resolvedSettings(
            @NonNull Row application, @NonNull Map<String, Object> overrides) {
        int applicationId = application.get(InstanceModel.ID);
        Map<String, Object> settings = withKindFacts(application);
        if (!overrides.containsKey("build_context") && !overrides.containsKey(ARTIFACT_PATH)
                && !settings.containsKey("build_context") && !SiteSources.hasRepository(settings)) {
            settings.putAll(ArtifactDeploys.sourceOverrides(applicationId));
        }
        settings.putAll(overrides);
        settings.put("crash_policy", application.get(InstanceModel.CRASH_POLICY));
        if (application.get(InstanceModel.RUNTIME_IMAGE_ID) != null) {
            Row image = RuntimeImages.declaredBy(application);
            settings.put(SourceMarks.IMAGE_ID, image.get(RuntimeImageModel.ID));
            settings.put("runtime_image_context", image.get(RuntimeImageModel.BUILD_CONTEXT));
            settings.put(SourceMarks.IMAGE_REFERENCE,
                RuntimeImages.referenceFor(image, HostModel.RUNTIME_DOCKER));
            settings.put(SourceMarks.IMAGE_CONTENT, RuntimeImages.contextFingerprint(image));
            settings.put(SourceMarks.IMAGE_WRITTEN, String.valueOf(image.get(RuntimeImageModel.UPDATED_AT)));
            inherit(settings, "command", image.get(RuntimeImageModel.DEFAULT_COMMAND));
            inherit(settings, "container_port", image.get(RuntimeImageModel.DEFAULT_PORT));
            inherit(settings, "workdir", image.get(RuntimeImageModel.WORKDIR));
        }
        settings.put("command_template", trimmed(settings.get("command")));
        InstanceVariables variables = new InstanceVariables();
        // The application's own row names its environment: no second read of it per resolution (LE8).
        return variables.applyToSettings(settings, variables.valuesFor(application),
            DatabaseEnvInjection.envForInstance(applicationId, null));
    }

    private static void inherit(Map<String, Object> settings, String key, Object fallback) {
        if (trimmed(settings.get(key)).isEmpty() && fallback != null) {
            settings.put(key, fallback);
        }
    }

    /**
     * Map the APPLICATION settings onto the release kind settings. Git-sourced applications
     * (a {@code build_context} staged by {@link ApplicationDeploys}) build the image in a
     * SANDBOX here and pin the release to the artifact's DIGEST; an uploaded file is laid over the runtime image its
     * server built once ({@link RuntimeImageBuilds#release}), which the release records it stands on.
     *
     * AIDEV-NOTE: {@code image} is set to the digest, not to the tag. A tag is a mutable
     * pointer: anything that retags at the daemon would change what a tag-pinned release
     * runs without changing a single record.
     *
     * @throws Violations {@code application_never_built} when the application names a
     *         repository but no checkout was staged and no release exists to reuse -- the
     *         honest answer to "route this site" before anybody deployed
     */
    static @NonNull DesiredSpec desiredSettings(@NonNull DockerClient docker,
                                                @NonNull Row application,
                                                @NonNull Map<String, Object> settings) {
        int applicationId = application.get(InstanceModel.ID);
        Map<String, Object> desired = new LinkedHashMap<>();
        Integer buildOperationId = null;
        Integer reusedFrom = null;

        String buildContext = trimmed(settings.get("build_context"));
        String artifactPath = trimmed(settings.get(ARTIFACT_PATH));
        String serverName = HostModel.canonicalNameOf(application.get(InstanceModel.HOST_ID));
        if (!artifactPath.isEmpty()) {
            RuntimeImageBuilds.Composed composed = RuntimeImageBuilds.release(application,
                RuntimeImages.requireFor(application), serverName, docker, Path.of(artifactPath),
                trimmed(settings.get("commit_sha")));
            desired.put(InstanceKindFields.IMAGE, composed.imageId());
            buildOperationId = composed.buildId();
            desired.put("built_image_id", composed.imageId());
            desired.put(RuntimeImageBuilds.RELEASE_BASE, composed.base().imageId());
            desired.put("commit_sha", trimmed(settings.get("commit_sha")));
            desired.put(ARTIFACT_PATH, artifactPath);
        } else if (!buildContext.isEmpty()) {
            String tag = ControllerScope.handle(ControllerScope.KIND_INSTANCE, applicationId)
                + ":latest";
            Path checkout = Path.of(buildContext);
            BuildRequest request = sourceBuild(applicationId, settings, checkout);
            String identity = buildIdentity(request, checkout, settings);
            Row built = releaseBuiltAs(docker, application, identity);
            if (built != null) {
                // RI1's rule for a file, here for a commit: a changed variable or limit builds nothing.
                String imageId = trimmed(InstanceModel.settingsOf(built).get("built_image_id"));
                desired.put(InstanceKindFields.IMAGE, imageId);
                buildOperationId = ReleaseEngine.buildOf(built);
                desired.put("built_image_id", imageId);
                reusedFrom = built.get(InstanceModel.ID);
            } else {
                SandboxedBuilds.Result build = new SandboxedBuilds(docker, serverName).run(request);
                if (!build.succeeded() || build.imageId() == null) {
                    throw Violations.ofField("settings.image", tag,
                        HohenheimMicrocopy.VIOLATIONS.of("application_image_build_failed")
                            .withArg("reason", build.failureReason() != null
                                ? build.failureReason() : build.status()));
                }
                desired.put(InstanceKindFields.IMAGE, build.imageId());
                buildOperationId = build.buildId();
                desired.put("built_image_id", build.imageId());
            }
            desired.put(BUILD_IDENTITY, identity);
            desired.put("commit_sha", trimmed(settings.get("commit_sha")));
        } else {
            String image = trimmed(settings.get(InstanceKindFields.IMAGE));
            String tag = trimmed(settings.get("tag"));
            String ref = tag.isEmpty() || image.contains(":") ? image : image + ":" + tag;
            if (ref.isEmpty()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("application_never_built")
                    .withArg("name", trimmed(application.get(InstanceModel.NAME))));
            }
            // Pin the mutable reference to the content-addressed digest it resolves to
            // RIGHT NOW (pulling once when absent). A retag at the daemon or the registry
            // surfaces as a CHANGED spec (a deliberate release), never as a silent
            // difference between what the record says and what runs.
            if (!ImageIds.isContentAddressed(ref)) {
                desired.put(InstanceKindFields.IMAGE, resolveImageDigest(docker, ref));
                desired.put("image_ref", ref);
            } else {
                desired.put(InstanceKindFields.IMAGE, image);
                if (!tag.isEmpty()) {
                    desired.put("tag", tag);
                }
            }
        }

        desired.putAll(carriedSettings(application, settings));
        // The same for its config files: a file set, changed or taken away since is a changed spec, staged into the new
        // release (InstanceService.stageConfigFiles); an app without config files converges to an unchanged release.
        Map<String, String> configFiles = ReleaseInputs.configFileDigests(applicationId);
        if (!configFiles.isEmpty()) {
            desired.put(CONFIG_FILE_DIGESTS, configFiles);
        }
        // The expiry of each certificate handed to it, by folder: what its reads say the release still runs with after
        // a renewal nobody released (the digests above make that renewal a change not live).
        Map<String, String> certificates = CertificateHandOvers.expiriesFor(applicationId);
        if (!certificates.isEmpty()) {
            desired.put(CERTIFICATE_EXPIRIES, certificates);
        }
        // The device files of its server it is made with, each with its group: what the records say a card given,
        // taken back or made to compute since differs from (ReleaseInputs.changedInRecords).
        Map<String, String> devices = InstanceDevices.madeWithOf(applicationId);
        if (!devices.isEmpty()) {
            desired.put(DEVICE_FILES, devices);
        }

        // The APPLICATION's volume directories, mounted into every release it generates.
        // Resolved here (host directories created, quotas applied, given to its own user when it runs as one) and
        // stored on the release, so a rollback re-mounts exactly what it stored and runs as the user it stored.
        Integer runUser = ApplicationKind.runUserOf(application);
        Map<String, String> mounts = InstanceVolumes.mountsFor(applicationId,
            HostModel.canonicalNameOf(application.get(InstanceModel.HOST_ID)), runUser);
        if (!mounts.isEmpty()) {
            desired.put(VOLUME_MOUNTS, mounts);
        }
        // Every key a release stores is one its schema declares, so every snapshot and diff names it (SpecSnapshots).
        SpecSnapshots.requireDeclared(desired);
        return new DesiredSpec(desired, buildOperationId, reusedFrom);
    }

    /**
     * What a release of these resolved settings carries to its container beside its image, its config files, its folders
     * and its devices: the start command, port and limits, its environment with its databases' variables, its secret
     * files and who it runs as.
     *
     * AIDEV-NOTE: reads only and makes nothing, so what serves is compared with it too (ReleaseComparison); one method
     * for both, so a setting a release is given here is one a backup is refused for.
     */
    static @NonNull Map<String, Object> carriedSettings(@NonNull Row application,
                                                        @NonNull Map<String, Object> settings) {
        int applicationId = application.get(InstanceModel.ID);
        Map<String, Object> desired = new LinkedHashMap<>();
        // Only the template, never the substituted command: InstanceVariables substitutes secrets into "command", and
        // the release spec is stored verbatim (resolvedSettings always sets the template).
        String command = trimmed(settings.get("command_template"));
        if (!command.isEmpty()) {
            desired.put("command", command);
        }
        String workdir = trimmed(settings.get("workdir"));
        if (!workdir.isEmpty()) {
            desired.put("workdir", workdir);
        }
        Object port = settings.get("container_port");
        if (port instanceof Number number && number.intValue() > 0) {
            desired.put("container_port", number.intValue());
        }
        // The console vocabulary travels by TOKEN, read off the same home the release's
        // specFor reads it back from; the default is left implicit so an unchanged
        // application converges to an unchanged release.
        ConsoleKind console = ConsoleKind.requireDeclared(settings);
        if (console != ConsoleKind.PLAIN) {
            desired.put(ConsoleKind.SETTING, console.token());
        }
        String healthPath = trimmed(settings.get("health_path"));
        if (!healthPath.isEmpty()) {
            desired.put("health_path", healthPath);
        }
        // Carried only when set, so an app without them converges to an unchanged release; a changed command is a
        // changed spec, so the next deploy makes a new release and runs it. The limit rides only with a command, so
        // a limit for no command changes no release.
        String preDeploy = trimmed(settings.get(InstanceKindFields.PRE_DEPLOY_COMMAND));
        if (!preDeploy.isEmpty()) {
            desired.put(InstanceKindFields.PRE_DEPLOY_COMMAND, preDeploy);
            Integer preDeployTimeout = RawValues.parsedInt(settings.get(InstanceKindFields.PRE_DEPLOY_TIMEOUT));
            if (preDeployTimeout != null) {
                desired.put(InstanceKindFields.PRE_DEPLOY_TIMEOUT, preDeployTimeout);
            }
        }

        // Already resolved, using InstanceVariables' shared precedence, before fingerprinting.
        Map<String, String> env = EnvVars.toMap(settings.get(InstanceKindFields.ENVIRONMENT_VARIABLES));
        if (!env.isEmpty()) {
            desired.put(InstanceKindFields.ENVIRONMENT_VARIABLES, env);
        }

        // Only digests, and only when it holds any: a new or changed file secret is a changed spec, staged into the
        // new release; an app without file secrets converges to an unchanged release.
        Map<String, String> files = ReleaseEngine.fileSecretDigests(applicationId);
        if (!files.isEmpty()) {
            desired.put(FILE_SECRET_DIGESTS, files);
        }
        Integer runUser = ApplicationKind.runUserOf(application);
        if (runUser != null) {
            desired.put(RUN_USER, runUser);
        }
        ResourceLimits.carry(settings, desired);
        desired.put("crash_policy", settings.getOrDefault("crash_policy", InstanceModel.CRASH_DEFAULT));
        return desired;
    }

    /**
     * The host's build quota with the source's declared {@code build_timeout} applied: the
     * declaration can only SHORTEN the host's cap (SourceBuildDetail.timeoutMs).
     */
    private static @NonNull BuildQuota buildQuotaFor(@NonNull Map<String, Object> settings) {
        BuildQuota host = BuildQuota.fromSettings();
        long timeoutMs = SourceBuildDetail.timeoutMs(settings, host.timeoutMs());
        return timeoutMs == host.timeoutMs() ? host
            : new BuildQuota(host.cpus(), host.memoryMb(), host.diskBytes(), timeoutMs,
                host.pidsLimit(), host.logBytes(), host.artifactBytes());
    }

    /** The build a release of these resolved settings makes of the checkout at {@code checkout}. */
    private static @NonNull BuildRequest sourceBuild(int applicationId, @NonNull Map<String, Object> settings,
                                                     @NonNull Path checkout) {
        return new BuildRequest(InstanceModel.MODEL_ID, applicationId,
            BuildOperationModel.kindOrDefault(settings.get("builder")),
            SourceBuildDetail.buildContext(settings, checkout),
            trimmed(settings.get("dockerfile")), ControllerScope.handle(ControllerScope.KIND_INSTANCE, applicationId)
                + ":latest",
            // The build sees build arguments, never the workload's secret environment.
            EnvVars.toMap(settings.get("build_arguments")),
            trimmed(settings.get("commit_sha")), null, buildQuotaFor(settings),
            new BuildRequest.StaticSite(trimmed(settings.get(StaticSiteKind.BUILD_IMAGE.getName())),
                trimmed(settings.get(GitSourceSchema.BUILD_COMMAND)),
                trimmed(settings.get(GitSourceSchema.BUILD_DIRECTORY)),
                trimmed(settings.get(StaticSiteKind.OUTPUT_DIRECTORY.getName())),
                trimmed(settings.get(StaticSiteKind.NOT_FOUND_PAGE.getName()))));
    }

    /**
     * What a release of these resolved settings ({@link #resolvedSettings}, a checkout's {@code build_context} among
     * them) records its image was built from: equal for two releases whose image one build makes.
     */
    public static @NonNull String buildIdentity(int applicationId, @NonNull Map<String, Object> settings) {
        Path checkout = Path.of(trimmed(settings.get("build_context")));
        return buildIdentity(sourceBuild(applicationId, settings, checkout), checkout, settings);
    }

    /**
     * The keyed digest of what an image built from a repository is made of: the request's content
     * ({@link BuildRequest#contentText}) and what else decides the checkout's content, its repository and whether its
     * submodules come along. Its variables, limits, command, port and the rest of the release's settings are no part
     * of it: they reach the container, never the build.
     */
    private static @NonNull String buildIdentity(@NonNull BuildRequest request, @NonNull Path checkout,
                                                 @NonNull Map<String, Object> settings) {
        return SpecSnapshots.fingerprint(request.contentText(checkout)
            + "\nrepository=" + trimmed(settings.get(GitSourceSchema.REPOSITORY_URL))
            + "\nrepository_name=" + trimmed(settings.get(GitSourceSchema.REPOSITORY))
            + "\nsubmodules=" + RawValues.isOn(settings, GitSourceSchema.SUBMODULES, false));
    }

    /**
     * A live release of the application on its own server whose image was built as {@code identity} says and that the
     * daemon still holds, newest first; null when none, so the image is built.
     *
     * AIDEV-NOTE: an image the daemon cannot be asked about is built again: reuse needs the image established, never
     * assumed. A release made before build identities were recorded records none, so its app builds once more.
     */
    private static @Nullable Row releaseBuiltAs(@NonNull DockerClient docker, @NonNull Row application,
                                                @NonNull String identity) {
        int serverId = HostModel.canonicalHostId(application.get(InstanceModel.HOST_ID));
        for (Row release : ownedInstances(application.get(InstanceModel.ID))) {
            Map<String, Object> made = InstanceModel.settingsOf(release);
            String imageId = trimmed(made.get("built_image_id"));
            if (imageId.isEmpty() || !identity.equals(trimmed(made.get(BUILD_IDENTITY)))
                    || serverId != HostModel.canonicalHostId(release.get(InstanceModel.HOST_ID))) {
                continue;
            }
            try {
                docker.inspectImage(imageId);
                return release;
            } catch (IOException notHeld) {
                Blast.log("RELEASE: the image of release", release.get(InstanceModel.ID), "could not be found,"
                    + " so the application builds it again -", notHeld.getMessage());
            }
        }
        return null;
    }

    /**
     * The live status of an unchanged release, reusable ONLY when the daemon attributes the
     * container to this very instance -- a reuse lane that trusted the NAME would hand the
     * proxy a same-named foreign container.
     *
     * @return a RUNNING status with the published port, or null when anything (absent,
     *         foreign, stopped, unpublished, unreachable) says "deploy instead"
     */
    private static @Nullable InstanceStatus reusableStatus(@NonNull DockerClient docker,
                                                           int instanceId,
                                                           @NonNull Map<String, Object> desired) {
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId);
        try {
            Map<String, Object> inspect = docker.inspectContainer(handle);
            Object config = inspect.get("Config");
            OwnerLabels.Owner owner = OwnerLabels.parse(
                config instanceof Map<?, ?> c && c.get("Labels") instanceof Map<?, ?> labels
                    ? labels : null);
            boolean ours = OwnerLabels.matches(owner, InstanceModel.MODEL_ID, instanceId);
            Map<?, ?> state = inspect.get("State") instanceof Map<?, ?> s ? s : Map.of();
            boolean running = Boolean.TRUE.equals(state.get("Running"));
            // A container whose cgroup lost a process to the OOM killer is NOT reusable,
            // however running it looks: reuse would hand the proxy an upstream whose
            // workload is already dead.
            boolean oomKilled = Boolean.TRUE.equals(state.get("OOMKilled"));
            if (!ours || !running || oomKilled) {
                return null;
            }
            Object port = desired.get("container_port");
            if (!(port instanceof Number number) || number.intValue() <= 0) {
                return new InstanceStatus(ContainerState.RUNNING, null);
            }
            int hostPort = docker.publishedPort(handle, number.intValue());
            return new InstanceStatus(ContainerState.RUNNING, hostPort, "127.0.0.1");
        } catch (IOException notReusable) {
            return null;
        }
    }

    /**
     * The commit a release's own settings column names, trimmed, "" for none.
     *
     * AIDEV-NOTE: read off the stored column alone, never through {@link #storedSettings}: a commit is never an
     * instance variable, and that overlay re-reads the instance row and its variables on every call (a history page
     * reading each row's commit through it paid one instance read per release found).
     */
    public static @NonNull String storedCommit(@NonNull Row instance) {
        return instance.get(InstanceModel.SETTINGS) instanceof Map<?, ?> map ? trimmed(map.get("commit_sha")) : "";
    }

    /** How many characters of a commit the words of an unchanged deploy name, as a short commit reads. */
    private static final int SHORT_COMMIT = 12;

    /**
     * @return why a deploy that found {@code serving} already running this source and these settings changed nothing:
     *         its commit when it names one, else its image, and every input it compared ({@link ReleaseInputs#ALL})
     */
    private static @NonNull Microcopy unchangedWords(@NonNull String applicationName, @NonNull Row serving) {
        String commit = storedCommit(serving);
        Microcopy words = commit.isEmpty()
            ? HohenheimMicrocopy.DEPLOYMENTS.of("deploy_unchanged").withArg("name", applicationName)
            : HohenheimMicrocopy.DEPLOYMENTS.of("deploy_unchanged_commit").withArg("name", applicationName)
                .withArg("commit", commit.substring(0, Math.min(SHORT_COMMIT, commit.length())));
        return words.withArg("compared", ReleaseInputs.compared());
    }

    public static @NonNull Map<String, Object> storedSettings(@NonNull Row instance) {
        Object stored = instance.get(InstanceModel.SETTINGS);
        if (stored instanceof Map<?, ?> map) {
            Map<String, Object> cast = new LinkedHashMap<>();
            map.forEach((key, value) -> cast.put(String.valueOf(key), value));
            if (ReleaseKind.ID.toString().equals(instance.get(InstanceModel.KIND))) {
                cast.put("crash_policy", instance.get(InstanceModel.CRASH_POLICY));
                Map<String, String> snapshot = new InstanceVariables()
                    .valuesFor(instance.get(InstanceModel.ID));
                if (!snapshot.isEmpty()) {
                    Map<String, String> env = new LinkedHashMap<>(
                        EnvVars.toMap(cast.get(InstanceKindFields.ENVIRONMENT_VARIABLES)));
                    env.putAll(snapshot);
                    cast.put(InstanceKindFields.ENVIRONMENT_VARIABLES, env);
                }
            }
            return cast;
        }
        return Map.of();
    }

    /**
     * Number-tolerant deep equality: JSON storage round-trips may change the boxed numeric
     * type, and a spurious "changed" would restart the container on every converge.
     */
    static boolean settingsEqual(@Nullable Object left, @Nullable Object right) {
        if (left instanceof Number a && right instanceof Number b) {
            return a.doubleValue() == b.doubleValue();
        }
        if (left instanceof Map<?, ?> a && right instanceof Map<?, ?> b) {
            if (a.size() != b.size()) {
                return false;
            }
            for (Map.Entry<?, ?> entry : a.entrySet()) {
                if (!b.containsKey(entry.getKey())
                        || !settingsEqual(entry.getValue(), b.get(entry.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        if (left instanceof List<?> a && right instanceof List<?> b) {
            if (a.size() != b.size()) {
                return false;
            }
            for (int i = 0; i < a.size(); i++) {
                if (!settingsEqual(a.get(i), b.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return Objects.equals(left, right);
    }

    /**
     * The local content-addressed identity of a mutable image reference, pulling once when
     * the daemon does not have it yet.
     *
     * @throws Violations naming the image when it cannot be resolved or pulled
     */
    private static @NonNull String resolveImageDigest(@NonNull DockerClient docker,
                                                      @NonNull String ref) {
        try {
            try {
                return String.valueOf(docker.inspectImage(ref).get("Id"));
            } catch (IOException notLocal) {
                docker.ensureImage(ref, null);
                return String.valueOf(docker.inspectImage(ref).get("Id"));
            }
        } catch (IOException unavailable) {
            Blast.log("RELEASE: image", ref, "could not be resolved -", unavailable.getMessage());
            throw Violations.ofField("settings.image", ref,
                HohenheimMicrocopy.VIOLATIONS.of("application_image_unresolvable")
                    .withArg("reason", DeployFailure.reasonOf(unavailable)));
        }
    }

    /**
     * The application record behind an id.
     *
     * @throws Violations when the record is gone, deleted, or not an application
     */
    public static @NonNull Row requireApplication(int applicationId) {
        Row application = Models.get(InstanceModel.class).findById(applicationId);
        if (application == null
                || !InstanceKinds.isReleaseManaged(application.get(InstanceModel.KIND))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("application_not_found")
                .withArg("id", applicationId));
        }
        return application;
    }


}
