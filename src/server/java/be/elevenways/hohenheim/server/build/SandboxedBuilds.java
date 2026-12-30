package be.elevenways.hohenheim.server.build;

import be.elevenways.zenit.common.orm.migration.ColumnDefinition;
import be.elevenways.protoblast.common.text.Elision;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.OperationStatus;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.holder.Subscription;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;

/**
 * THE build entry point: one durable operation record and one log stream, shared by
 * every builder kind, around the one sandbox.
 *
 * Durability contract, the {@code InstanceInstalls} shape: the {@code running} row
 * lands BEFORE any daemon work, so a controller that dies mid-build leaves visible
 * evidence rather than a clean-looking absence (settled to {@code interrupted} at the next boot,
 * {@link #recoverInterrupted()}); every ending -- success, non-zero exit,
 * timeout, disk kill, refusal -- stamps a terminal status with its reason and its log;
 * and the credential leases are revoked in a finally block that no path skips.
 *
 * AIDEV-NOTE: a build NEVER promotes a partial artifact. Success requires all three of
 * {@code exited}, {@code exit 0} and {@code artifact read within the cap}
 * ({@link BuildSandbox.Outcome#succeeded()}), and only a succeeded build gets an
 * {@code image_id} -- which is the only column a release may pin. A build killed by a
 * quota therefore has nothing promotable by construction, not by convention.
 */
public final class SandboxedBuilds {

    private final @NonNull DockerClient docker;
    private final @NonNull WorkloadNetworkPolicy policy;

    /** Test seam: runs after the durable running stamp, before any daemon work. */
    private final @NonNull Runnable beforeSandbox;

    /**
     * @param serverName the inventoried host the daemon client points at; the nft policy
     *        must land in THAT host's kernel, so the name travels with the client
     */
    public SandboxedBuilds(@NonNull DockerClient docker, @NonNull String serverName) {
        this(docker, WorkloadNetworkPolicy.forHost(serverName), () -> {});
    }

    public SandboxedBuilds(@NonNull DockerClient docker, @NonNull WorkloadNetworkPolicy policy,
                           @NonNull Runnable beforeSandbox) {
        this.docker = docker;
        this.policy = policy;
        this.beforeSandbox = beforeSandbox;
    }

    /** What a caller needs from a finished build. */
    public record Result(int buildId, boolean succeeded, @Nullable String imageId,
                         @NonNull String tag, @NonNull String status,
                         @Nullable String failureReason) {}

    /**
     * Run one build to completion and record it.
     *
     * @return the outcome; a failed build is a RESULT, not an exception -- the caller
     *         decides whether a site stays on its previous release or refuses to deploy
     */
    public @NonNull Result run(@NonNull BuildRequest request) {
        BuildQuota quota = request.quota();
        // The owner's secret values (an instance's secret variables and its environment's, a preview's application's
        // and its own instance's; ConsoleRedaction.secretsOfOwner names every owner): a build that echoes one,
        // substituted into its environment or its arguments, stores and streams the placeholder instead. An owner
        // whose values cannot be read, or that has no rule, makes the log mask every line (fail closed).
        BuildLog log = new BuildLog(quota.logBytes(),
            ConsoleRedaction.secretsOfOwner(request.forModel(), request.forId()));
        // Live before the running row: an overlapping build is a bug refused here, before any row could be left
        // running; from here a viewer of the owner taps this log while the build writes it.
        Subscription live = LiveBuildLogs.register(request.forModel(), request.forId(), log);
        int buildId;
        try {
            buildId = start(request, quota);
        } catch (RuntimeException unstarted) {
            live.unsubscribe();
            throw unstarted;
        }
        long startedAt = Now.millis();
        Path artifact = null;
        Builders builder = null;
        try {
            this.beforeSandbox.run();
            builder = Builders.forKind(request.builderKind());
            BuildSandbox sandbox = new BuildSandbox(this.docker, this.policy);
            BuildPlan plan = builder.plan(request, buildId, log, sandbox);
            recordDetection(buildId, builder);
            // A builder pre-phase (detection) spends the build's OWN wall clock: the
            // image build gets what remains, so the total stays quota-bound.
            quota = quota.afterElapsed(Now.millis() - startedAt);
            BuildSandbox.Outcome outcome = sandbox
                .run(buildId, plan, quota, request.contextDir(), log);
            artifact = outcome.artifact();
            if (!outcome.succeeded()) {
                String status = switch (outcome.ending()) {
                    case TIMED_OUT -> BuildOperationModel.LIFECYCLE.stored(OperationStatus.TIMED_OUT);
                    case DISK_EXCEEDED, MEMORY_EXCEEDED ->
                        BuildOperationModel.LIFECYCLE.stored(OperationStatus.QUOTA_EXCEEDED);
                    case EXITED -> BuildOperationModel.LIFECYCLE.stored(OperationStatus.FAILED);
                };
                return finish(buildId, request, status, null, outcome.exitCode(),
                    reasonOf(outcome, quota), log, outcome.peakDiskBytes(), outcome.peakMemoryBytes(), 0, startedAt);
            }
            BuildArtifacts.Artifact loaded = BuildArtifacts.load(this.docker, artifact,
                request.tag(), outcome.artifactBytes());
            log.line("[hohenheim] artifact loaded as " + loaded.imageId());
            // Before the record names the new artifact: the predecessors this owner's
            // history still names, minus anything a container holds. A runtime image's own builds are left to the
            // image cleanup, which keeps an older recipe's image while a release records it stands on it.
            if (!RuntimeImageModel.MODEL_ID.equals(request.forModel())) {
                BuildArtifacts.pruneSuperseded(this.docker, request.forModel().toString(),
                    request.forId(), loaded.imageId());
            }
            return finish(buildId, request, BuildOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED),
                loaded.imageId(), 0, null, log, outcome.peakDiskBytes(), outcome.peakMemoryBytes(), loaded.bytes(),
                startedAt);
        } catch (IOException refused) {
            String reason = HohenheimViolations.reasonOf(refused);
            log.line("[hohenheim] " + reason);
            // A refused detection still records what the detector SAW -- "why was this
            // refused" must never be log archaeology.
            recordDetection(buildId, builder);
            return finish(buildId, request, BuildOperationModel.LIFECYCLE.stored(OperationStatus.REFUSED), null, -1,
                reason, log, 0, null, 0, startedAt);
        } catch (RuntimeException unexpected) {
            String reason = HohenheimViolations.reasonOf(unexpected);
            log.line("[hohenheim] build aborted: " + reason);
            finish(buildId, request, BuildOperationModel.LIFECYCLE.stored(OperationStatus.FAILED), null, -1, reason,
                log,
                0, null, 0, startedAt);
            throw unexpected;
        } finally {
            // Unconditional: a credential outliving its build is the leak this lane exists
            // to prevent, and every failure path above runs through here.
            BuildCredentials.revokeAll(buildId);
            BuildSandbox.deleteQuietly(artifact);
            live.unsubscribe();
        }
    }

    /** Work a build does on the daemon itself, with no sandbox: it runs nothing the build's owner wrote. */
    @FunctionalInterface
    public interface DaemonWork {

        /**
         * @param buildId the build's record
         * @return the content-addressed id of the image it made or found
         * @throws IOException naming why the daemon refused it
         */
        @NonNull String imageId(int buildId, @NonNull BuildLog log) throws IOException;
    }

    /**
     * Record one build the daemon does itself ({@link BuildOperationModel#KIND_ARTIFACT}) through the same record, log,
     * live log and prune as {@link #run}, so a release made this way reads, follows and is reclaimed like any other.
     *
     * @return the outcome; a refusal is a RESULT, as {@link #run}'s is
     */
    public @NonNull Result runOnDaemon(@NonNull BuildRequest request, @NonNull DaemonWork work) {
        BuildQuota quota = request.quota();
        BuildLog log = new BuildLog(quota.logBytes(),
            ConsoleRedaction.secretsOfOwner(request.forModel(), request.forId()));
        Subscription live = LiveBuildLogs.register(request.forModel(), request.forId(), log);
        int buildId;
        try {
            buildId = start(request, quota);
        } catch (RuntimeException unstarted) {
            live.unsubscribe();
            throw unstarted;
        }
        long startedAt = Now.millis();
        try {
            String imageId = work.imageId(buildId, log);
            BuildArtifacts.pruneSuperseded(this.docker, request.forModel().toString(), request.forId(), imageId);
            return finish(buildId, request, BuildOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED), imageId,
                0, null, log, 0, null, 0, startedAt);
        } catch (IOException refused) {
            String reason = HohenheimViolations.reasonOf(refused);
            log.line("[hohenheim] " + reason);
            return finish(buildId, request, BuildOperationModel.LIFECYCLE.stored(OperationStatus.REFUSED), null, -1,
                reason, log, 0, null, 0, startedAt);
        } catch (RuntimeException unexpected) {
            String reason = HohenheimViolations.reasonOf(unexpected);
            log.line("[hohenheim] build aborted: " + reason);
            finish(buildId, request, BuildOperationModel.LIFECYCLE.stored(OperationStatus.FAILED), null, -1, reason,
                log, 0, null, 0, startedAt);
            throw unexpected;
        } finally {
            live.unsubscribe();
        }
    }

    /** Persist a builder kind's inspectable detection result onto the operation. */
    private static void recordDetection(int buildId, @Nullable Builders builder) {
        String detection = builder != null ? builder.detection() : null;
        if (detection == null) {
            return;
        }
        BuildOperationModel model = Models.get(BuildOperationModel.class);
        Row row = model.findById(buildId);
        if (row != null) {
            row.set(BuildOperationModel.DETECTION, detection);
            // Pruned by a newer build of the same owner meanwhile: nothing to stamp.
            model.saveWrittenUnlessGone(row);
        }
    }

    /** The durable in-flight mark, written before anything reaches the daemon. */
    private int start(@NonNull BuildRequest request, @NonNull BuildQuota quota) {
        BuildOperationModel model = Models.get(BuildOperationModel.class);
        Row row = model.createEmptyRow();
        row.set(BuildOperationModel.BUILDER_KIND, request.builderKind());
        row.set(BuildOperationModel.FOR_MODEL, request.forModel().toString());
        row.set(BuildOperationModel.FOR_ID, request.forId());
        row.set(BuildOperationModel.STATUS, BuildOperationModel.LIFECYCLE.stored(OperationStatus.RUNNING));
        row.set(BuildOperationModel.SOURCE_REF, request.sourceRef());
        row.set(BuildOperationModel.TAG, request.tag());
        row.set(BuildOperationModel.CPU_LIMIT, quota.cpus());
        row.set(BuildOperationModel.MEMORY_LIMIT_MB, quota.memoryMb());
        row.set(BuildOperationModel.DISK_LIMIT_MB, quota.diskLimitMb());
        row.set(BuildOperationModel.PIDS_LIMIT, quota.effectivePidsLimit());
        row.set(BuildOperationModel.TIMEOUT_SECONDS, quota.timeoutSeconds());
        row.set(BuildOperationModel.STARTED_AT, Now.instant());
        model.save(row);
        return row.get(BuildOperationModel.ID);
    }

    /**
     * Stamp the build's ending once the claim of the record it builds for is let go
     * ({@link InstanceOperationLock#afterRelease}), timed when the build ended: a caller that waits for the build's
     * ending and acts on the record at once is never refused by the deploy that ran it.
     */
    private @NonNull Result finish(int buildId, @NonNull BuildRequest request,
                                   @NonNull String status, @Nullable String imageId,
                                   int exitCode, @Nullable String reason, @NonNull BuildLog log,
                                   long peakDisk, @Nullable Long peakMemory, long artifactBytes, long startedAt) {
        // The output ended: the redactor's held tail is ordinary text now, in the log before it is stored or read.
        log.flush();
        // The reason quotes daemon or builder text, which can echo a secret: redacted through the same secrets as the
        // log, ONCE, here; the row, the server log and the caller's Result all carry this text.
        String safeReason = log.redactedWhole(reason);
        // AIDEV-NOTE: 2026-12-30: a daemon's refusal of 405 characters was refused by the column (its default length), so
        // the build kept reading as running and its deploy failed on that; its log holds the whole of a longer one.
        String reasonLine = Elision.clipped(safeReason, ColumnDefinition.DEFAULT_STRING_LENGTH);
        if (reasonLine != null && !reasonLine.equals(safeReason)) {
            log.line("[hohenheim] " + safeReason);
        }
        BuildOperationModel model = Models.get(BuildOperationModel.class);
        Row row = model.findById(buildId);
        if (row != null) {
            Instant finished = Now.instant();
            // A NARROW write: the row is fully loaded, so a save would rewrite the
            // quotas, the request identity and the detection this build already
            // recorded -- columns this outcome has no business restating.
            row.set(BuildOperationModel.STATUS, status);
            row.set(BuildOperationModel.IMAGE_ID, imageId);
            row.set(BuildOperationModel.EXIT_CODE, exitCode);
            row.set(BuildOperationModel.FAILURE_REASON, reasonLine);
            row.set(BuildOperationModel.LOG, log.text());
            row.set(BuildOperationModel.PEAK_DISK_BYTES, peakDisk);
            row.set(BuildOperationModel.PEAK_MEMORY_BYTES, peakMemory);
            row.set(BuildOperationModel.ARTIFACT_BYTES, artifactBytes);
            row.set(BuildOperationModel.FINISHED_AT, finished);
            row.set(BuildOperationModel.DURATION_MS, (int) (finished.toEpochMilli() - startedAt));
            InstanceOperationLock.production().afterRelease(request.forModel().toString(), request.forId(), () -> {
                // Pruned by a newer build of the same owner meanwhile: nothing to stamp.
                model.saveWrittenUnlessGone(row);
                prune(model, request);
            });
        }
        boolean succeeded = BuildOperationModel.LIFECYCLE.is(status, OperationStatus.SUCCEEDED);
        if (!succeeded) {
            Blast.log("BUILD:", buildId, "for", request.forModel() + " #" + request.forId(),
                "ended", status, "-", safeReason != null ? safeReason : "exit " + exitCode);
        }
        return new Result(buildId, succeeded, imageId, request.tag(), status, safeReason);
    }

    private static @Nullable String reasonOf(BuildSandbox.@NonNull Outcome outcome, @NonNull BuildQuota quota) {
        return switch (outcome.ending()) {
            case TIMED_OUT -> "The build exceeded its wall-clock quota and was killed";
            case DISK_EXCEEDED -> "The build exceeded its disk quota (peak "
                + outcome.peakDiskBytes() + " bytes) and was killed";
            case MEMORY_EXCEEDED -> "The build ran out of memory under its " + quota.memoryMb()
                + " MiB memory quota and was killed; " + (outcome.peakMemoryBytes() == null
                    ? "its memory use was never measured"
                    : "the highest use measured before the kill was " + outcome.peakMemoryBytes() + " bytes");
            case EXITED -> outcome.exitCode() == 0
                ? "The build exited 0 but produced no readable artifact"
                : "The build exited " + outcome.exitCode();
        };
    }

    /**
     * Settle every build of an instance a dead controller left {@code running} to {@code interrupted}, so the deploy
     * refusal that trusts running rows (ApplicationReleases.deployingAmong) never trusts a corpse.
     *
     * AIDEV-NOTE: the authority is the instance's operation claim alone, not LiveBuildLogs (one process's memory, blind
     * to a rival controller's build) and not the clock (a dead controller with a clock ahead of ours would look live).
     * Every build of an instance, a sandboxed one of an application or a workspace's own, runs inside that instance's
     * InstanceOperationLock claim, so a free claim proves none of its builds runs. runIfIdle never waits: a busy claim
     * (a live build here or on a rival) leaves the row to its holder, and one stuck record never delays the others.
     * The row is read again inside the claim. A trashed or removed instance holds no build (its destroy took the
     * claim), so its row settles without one. A build owned by anything else (a preview, a runtime image) has no claim
     * to prove it dead and blocks no deploy: it stays as it is.
     */
    public static void recoverInterrupted() {
        BuildOperationModel model = Models.get(BuildOperationModel.class);
        for (Row build : model.find().where(BuildOperationModel.FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
                .where(BuildOperationModel.STATUS.eq(BuildOperationModel.LIFECYCLE.stored(OperationStatus.RUNNING)))
                .all()) {
            int buildId = build.get(BuildOperationModel.ID);
            Integer instanceId = build.get(BuildOperationModel.FOR_ID);
            try {
                Row instance = instanceId == null ? null : StoredRows.byId(Models.get(InstanceModel.class), instanceId);
                if (instance == null || InstanceModel.SOFT_DELETE.isTrashed(instance)) {
                    settleInterrupted(model, buildId);
                } else {
                    InstanceOperationLock.production().runIfIdle(instanceId, () -> settleInterrupted(model, buildId));
                }
            } catch (RuntimeException e) {
                Blast.log("BUILD: recovery of build", buildId, "failed -", HohenheimViolations.reasonOf(e));
            }
        }
    }

    /** Stamp one build {@code interrupted} when it still reads running; a NARROW write, never a save. */
    private static void settleInterrupted(@NonNull BuildOperationModel model, int buildId) {
        Row row = StoredRows.byId(model, buildId);
        if (row == null || !BuildOperationModel.LIFECYCLE.is(row.get(BuildOperationModel.STATUS),
                OperationStatus.RUNNING)) {
            return;
        }
        row.set(BuildOperationModel.STATUS, BuildOperationModel.LIFECYCLE.stored(OperationStatus.INTERRUPTED));
        row.set(BuildOperationModel.FAILURE_REASON, "Interrupted by a controller restart");
        row.set(BuildOperationModel.FINISHED_AT, Now.instant());
        model.saveWrittenUnlessGone(row);
        Blast.log("BUILD:", buildId, "settled interrupted: its controller stopped mid-build");
    }

    /** Keep the newest N operations per owning record; older rows go. */
    private static void prune(@NonNull BuildOperationModel model, @NonNull BuildRequest request) {
        model.pruneHistory(request.forModel().toString(), request.forId(), historyPerOwner());
    }

    /** The configured history depth, shared with every other writer of this record. */
    public static int historyPerOwner() {
        Integer keep = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Builds.HISTORY_PER_OWNER);
        return keep != null ? keep : 0;
    }
}
