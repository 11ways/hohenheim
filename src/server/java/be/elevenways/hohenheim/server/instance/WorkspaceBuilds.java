package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.OperationStatus;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.build.BuildLog;
import be.elevenways.hohenheim.server.build.BuildQuota;
import be.elevenways.hohenheim.server.build.LiveBuildLogs;
import be.elevenways.hohenheim.server.build.SandboxedBuilds;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.ExecSupport;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.source.DeployStatuses;
import be.elevenways.hohenheim.server.source.GitAccess;
import be.elevenways.hohenheim.server.source.GitCheckout;
import be.elevenways.hohenheim.server.source.GitProviderClient;
import be.elevenways.hohenheim.server.source.GitProviders;
import be.elevenways.hohenheim.server.source.GitRepository;
import be.elevenways.hohenheim.source.GitRefNames;
import be.elevenways.hohenheim.server.source.SiteSources;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.holder.Subscription;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * THE workspace deploy verb: check the source out and build it INSIDE the container, as the
 * workspace's own uid, then restart the workload.
 *
 * AIDEV-NOTE: inside, not beside. An application builds in a sandbox on the control plane
 * because its artifact is an IMAGE; a workspace has no artifact -- the checkout and whatever
 * the build writes are the workspace's own files, in its own home, owned by its own uid. A
 * host-side checkout would have to be copied in and re-owned, and the copy is where the
 * ownership, the .gitignore'd build output and the running process stop agreeing.
 *
 * AIDEV-NOTE: the provider token reaches the clone through the exec ENVIRONMENT and nothing
 * else. {@code GitProviders.access} hands back GIT_CONFIG_* variables carrying an
 * Authorization header, so the credential is never a URL component and never a
 * {@code .git/config} entry -- {@code WorkspaceKindTest} greps the volume after a clone
 * precisely because "the token is not written down" is the kind of claim that rots silently.
 * An SSH key connection is refused here: its key is a file on the controller, never shipped
 * into a tenant's container.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class WorkspaceBuilds {

    /** Where a workspace's source lives inside its home volume. */
    public static final String CHECKOUT_PATH = WorkspaceKind.HOME_PATH + "/app";

    /** What the checkout prints its commit identity behind; see {@link #markedCommit}. */
    static final String COMMIT_MARKER = "hohenheim-commit:";

    /** Hard wall-clock cap on one in-container checkout or build. */
    static final long BUILD_TIMEOUT_MS = 20 * 60 * 1000;

    /** Lines and characters of a command's output a refusal may quote. */
    private static final int EXCERPT_LINES = 3;
    private static final int EXCERPT_CHARS = 300;

    private final @NonNull InstanceService instances;

    public WorkspaceBuilds() {
        this(new InstanceService());
    }

    public WorkspaceBuilds(@NonNull InstanceService instances) {
        this.instances = instances;
    }

    /**
     * What one deploy did, for the surface that asked for it.
     *
     * @param status      the state the workload came back in
     * @param operationId the {@code build_operations} row this deploy is recorded on
     */
    public record Outcome(@Nullable String commitSha, boolean built, @NonNull String output,
                          @NonNull InstanceStatus status, int operationId) {
    }

    /**
     * Whether deploying this record means deploying its SOURCE: a workspace that names a
     * repository. {@link InstanceService#deploy} asks this to pick its lane.
     *
     * A workspace with no repository is NOT a source deploy and stays a plain
     * container up, which is what an operator who wants a bare box asks for.
     */
    public static boolean deploysSource(@Nullable Row instance) {
        InstanceKindHandler handler = instance == null ? null : InstanceKinds.handlerOf(instance);
        return handler != null && handler.deploysSource(instance);
    }

    /**
     * Check the source out, build it, and restart the workspace.
     *
     * AIDEV-NOTE: the workload is brought UP first (and only if it is not already), because
     * the checkout is an exec INSIDE it. That is what makes this the whole deploy of a
     * source-declared workspace rather than only the half a forge webhook needed: the first
     * press of Deploy has no container at all, a push has one that is already serving.
     *
     * AIDEV-NOTE: and only if the TRIGGER may. A webhook deploy of a workspace that is
     * down stops here -- see {@link DeployStartPolicy}. The decision is taken after the
     * durable operation row exists, so a push that changes nothing is still visible as a
     * push that arrived.
     *
     * @param  ref the branch/tag/sha to deploy, or null for the source's declared branch
     * @param  pushedSha the commit a forge push named, which the forge hears about until a checkout lands its own
     * @throws Violations naming the refusal (no repository, declined start, checkout, build)
     */
    public @NonNull Outcome deploy(int instanceId, @Nullable String ref, @Nullable String pushedSha,
                                   @NonNull DeployTrigger trigger) {
        // The whole verb holds the workspace's operation lock: the checkout is an exec into
        // the running container, and a second deploy's restart must not replace the
        // container under it. QUEUED, like the application lane: a push of N+1 during the
        // deploy of N must still deploy N+1.
        return this.instances.operations().exclusive(instanceId,
            InstanceOperationLock.Contention.QUEUE, () -> deployLocked(instanceId, ref, pushedSha, trigger));
    }

    /** {@link #deploy}'s body; the caller holds the workspace's operation lock. */
    private @NonNull Outcome deployLocked(int instanceId, @Nullable String ref, @Nullable String pushedSha,
                                          @NonNull DeployTrigger trigger) {
        // The same admission a power action asks for: a deploy replaces the running
        // process, and a workspace booted without its database credentials looks healthy.
        InstanceService.requireDeployAdmitted(instanceId);

        Resolved resolved = this.instances.resolve(instanceId);
        requireWorkspace(resolved);
        // Before the checkout, which lands in the home of the workspace that runs.
        RuntimeImages.requireDeployable(resolved.row());
        Map<String, Object> settings = resolved.settings();

        if (!SiteSources.hasRepository(settings)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_no_repository"));
        }

        String branch = ref != null && !ref.isBlank() ? ref
            : GitCheckout.branchOf(InstanceModel.MODEL_ID, instanceId, settings);
        // The workspace's own secret values: a checkout or build that echoes one stores and streams the placeholder.
        BuildLog log = new BuildLog(BuildQuota.fromSettings().logBytes(), ConsoleRedaction.secretsOf(instanceId));
        long startedAt = Now.millis();
        // Live before the running row: an overlapping deploy is a bug refused here, before any row could be left
        // running; from here a viewer of the workspace taps this log while the deploy writes it.
        Subscription live = LiveBuildLogs.register(InstanceModel.MODEL_ID, instanceId, log);
        // The durable in-flight mark, SandboxedBuilds' contract verbatim: it lands before
        // any daemon work, so a controller that dies mid-deploy leaves `running` behind as
        // visible evidence instead of a clean-looking absence.
        int operationId;
        try {
            operationId = startOperation(instanceId, branch);
        } catch (RuntimeException unstarted) {
            live.unsubscribe();
            throw unstarted;
        }
        try {
            // The workload's live state, read ONCE: the trigger policy needs it, and so does
            // the bring-up below -- and asking the daemon twice would let the two answers
            // disagree about the very thing being decided.
            ContainerState state = this.instances.liveStatus(instanceId).state();
            Microcopy declined =
                DeployStartPolicy.declineToStart(trigger, state, resolved.row());

            if (declined != null) {
                String message = HohenheimViolations.textOf(declined);
                log.line("[hohenheim] deploying " + branch);
                log.line("[hohenheim] not deployed: " + message);
                // REFUSED, not FAILED: nothing broke. The row is the honest record that the
                // push arrived, which branch it named, and what was decided about it.
                finish(operationId, BuildOperationModel.LIFECYCLE.stored(OperationStatus.REFUSED), null, message, log,
                    startedAt);
                DeployStatuses.deployDeclined(settings, pushedSha, message);
                throw Violations.ofForm(declined);
            }

            // The commit the checkout landed on, kept outside the try: a build that fails after a
            // good checkout still names that commit on its row, never the branch it started from.
            String commitSha = null;
            try {
                DeployStatuses.report(settings, pushedSha, GitProviderClient.StatusState.PENDING,
                    DeployStatuses.CONTEXT_DEPLOY, "Deploying", null);
                log.line("[hohenheim] deploying " + branch);
                // Before the checkout, which lands in the home of the workspace that runs: an image that cannot be
                // built refuses the deploy over a workspace that runs on as it was.
                InstanceService.prepareImage(resolved, instanceId,
                    words -> log.line("[hohenheim] " + HohenheimViolations.textOf(words)));
                ensureRunning(instanceId, state);
                commitSha = checkout(resolved, branch, settings, log);
                boolean built = build(resolved, settings, log);
                // The workload restarts LAST: the files it will serve are on disk and owned by
                // the uid it comes back as, so there is no window where a live process reads a
                // half-written checkout. restartWorkload and not restart: restart re-enters
                // InstanceService.deploy, whose workspace branch is THIS method.
                log.line("[hohenheim] restarting on what was deployed");
                InstanceStatus status = this.instances.restartWorkload(instanceId);
                History.event(Models.get(InstanceModel.class), instanceId,
                    Change.fact(HohenheimActivityAction.DEPLOYED,
                        Map.of(HohenheimActivityAction.TRIGGER_KEY, trigger.word())));
                DeployStatuses.report(settings, commitSha, GitProviderClient.StatusState.SUCCESS,
                    DeployStatuses.CONTEXT_DEPLOY, "Deployed", null);
                finish(operationId, BuildOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED), commitSha, null,
                    log, startedAt);
                return new Outcome(commitSha, built, log.text(), status, operationId);
            } catch (RuntimeException failed) {
                String message = HohenheimViolations.reasonOf(failed);
                // Appended THROUGH the log, so the secrets the checkout registered are redacted
                // out of a refusal that quotes git's own output back.
                log.line("[hohenheim] deploy failed: " + message);
                String stored = finish(operationId, BuildOperationModel.LIFECYCLE.stored(OperationStatus.FAILED),
                    commitSha, message, log, startedAt);
                DeployStatuses.deployFailed(settings, commitSha != null ? commitSha : pushedSha, stored);
                throw failed;
            }
        } finally {
            live.unsubscribe();
        }
    }

    /**
     * Bring the workload up unless it already is: the checkout runs inside it.
     *
     * AIDEV-NOTE: {@code liveStatus} never throws, so an absent container reads as ABSENT
     * and gets deployed rather than blowing up here.
     */
    private void ensureRunning(int instanceId, @NonNull ContainerState state) {
        if (state != ContainerState.RUNNING) {
            this.instances.deployWorkload(instanceId);
        }
    }

    /**
     * Clone or fetch the declared ref into {@link #CHECKOUT_PATH}, inside the container.
     *
     * @return the commit the checkout landed on
     */
    public String checkout(@NonNull Resolved resolved, @NonNull String ref,
                    @NonNull Map<String, Object> settings, @NonNull BuildLog log) {

        String repository = GitProviders.requireCloneUrl(settings);
        // Both reach git's argv inside the container: a ref git would read as an option (or
        // that is no ref at all) and a transport helper URL (ext::) are refused before the
        // script exists, stored values from before the write gate included.
        if (!GitRefNames.isValid(ref)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_ref_invalid"));
        }
        if (!GitRepository.isSupportedCloneUrl(repository)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_repository_url_refused"));
        }

        Map<String, String> credentials = Map.of();

        if (GitProviders.bindingOf(settings) != null) {
            // AIDEV-NOTE: this clone runs inside the workspace's own container, so only an environment-only access
            // can travel there; a key file lives on the controller and is never shipped into a tenant's container.
            try (GitAccess access = GitProviders.access(settings)) {
                if (access != null && !access.portable()) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("workspace_source_key_refused"));
                }
                credentials = access == null ? Map.of() : access.environment();
            } catch (IOException unavailable) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_checkout_failed")
                    .withArg("reason", String.valueOf(unavailable.getMessage())));
            }
        }

        // Registered BEFORE the first append: a builder we do not control decides what it
        // echoes, and git prints a remote's URL back on plenty of ordinary failures. The
        // embedded half covers a raw URL stored before InstanceDeclarations refused those.
        for (String value : credentials.values()) {
            log.redact(value);
        }
        String embedded = GitRepository.embeddedCredential(repository);
        if (embedded != null) {
            log.redact(embedded);
        }

        // AIDEV-NOTE: the URL handed to git carries NO credential, and no `-c` option is
        // passed to `git clone` either -- `git clone -c k=v` PERSISTS the setting into the
        // new repository's config, which is exactly how a token ends up written into the
        // volume this method promises never to write it into. The credential travels only
        // in GIT_CONFIG_* environment variables, which git reads and never records.
        String quotedRef = HostShell.quote(ref);
        String quotedUrl = HostShell.quote(repository);
        String quotedDir = HostShell.quote(CHECKOUT_PATH);
        String script = "set -e\n"
            + "if [ -d " + quotedDir + "/.git ]; then\n"
            + "  git -C " + quotedDir + " remote set-url -- origin " + quotedUrl + "\n"
            + "  git -C " + quotedDir + " fetch --prune --tags -- origin " + quotedRef + "\n"
            + "  git -C " + quotedDir + " checkout --detach FETCH_HEAD\n"
            + "else\n"
            + "  rm -rf " + quotedDir + "\n"
            + "  git clone --branch " + quotedRef + " -- " + quotedUrl + " " + quotedDir + "\n"
            + "fi\n"
            + "echo " + HostShell.quote(COMMIT_MARKER) + "$(git -C " + quotedDir
            + " rev-parse HEAD)\n";

        ExecSupport.ExecOutcome run = exec(resolved, script,
            ExecSupport.ExecOptions.in(WorkspaceKind.HOME_PATH).withEnv(credentials));
        log.append(run.outputTail());

        if (!run.succeeded()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_checkout_failed")
                .withArg("reason", excerpt(run.outputTail())));
        }

        String commit = markedCommit(run.outputTail());

        if (commit.isBlank()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_checkout_failed")
                .withArg("reason", "no commit identity"));
        }

        return commit;
    }

    /**
     * Run the build command inside the checkout.
     *
     * @return whether a build command was declared at all
     */
    public boolean build(@NonNull Resolved resolved, @NonNull Map<String, Object> settings,
                  @NonNull BuildLog log) {

        String command = WorkspaceKind.buildCommandOf(settings,
            RuntimeImages.declaredBy(resolved.row()));

        if (command.isEmpty()) {
            return false;
        }

        // The source's declared build detail: the command's working directory under the
        // checkout, its build-only environment (redacted from the log like any secret),
        // and a timeout that can only shorten the lane's own cap.
        Map<String, String> environment = SourceBuildDetail.environment(settings);
        for (String value : environment.values()) {
            log.redact(value);
        }
        ExecSupport.ExecOutcome run = exec(resolved, command,
            ExecSupport.ExecOptions.in(SourceBuildDetail.workingDirectory(settings, CHECKOUT_PATH))
                .withEnv(environment),
            SourceBuildDetail.timeoutMs(settings, BUILD_TIMEOUT_MS));
        log.append(run.outputTail());

        if (!run.succeeded()) {
            // The exit code, never the output: the whole output is the build log beside the
            // reason, and a pasted npm dump made the reason unreadable on the Deploys tab.
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("workspace_build_failed")
                .withArg("code", run.exitCode()));
        }

        return true;
    }

    /** Run one shell snippet inside the workload, as the workspace's own uid. */
    private ExecSupport.@NonNull ExecOutcome exec(@NonNull Resolved resolved,
                                                  @NonNull String script,
                                                  ExecSupport.@NonNull ExecOptions options) {
        return exec(resolved, script, options, BUILD_TIMEOUT_MS);
    }

    /** {@link #exec(Resolved, String, ExecSupport.ExecOptions)} under an explicit time budget. */
    private ExecSupport.@NonNull ExecOutcome exec(@NonNull Resolved resolved,
                                                  @NonNull String script,
                                                  ExecSupport.@NonNull ExecOptions options,
                                                  long timeoutMs) {
        if (!(resolved.runtime() instanceof ExecSupport support)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("exec_unsupported"));
        }
        try {
            return support.runExec(resolved.spec(), List.of("/bin/bash", "-lc", script),
                options, timeoutMs);
        } catch (IOException failed) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("workspace_exec_failed")
                .withArg("reason", String.valueOf(failed.getMessage())));
        }
    }

    // -- the durable operation record ------------------------------------------

    /**
     * The {@code running} row, written before any daemon work.
     *
     * AIDEV-NOTE: the SAME record every sandboxed build writes, deliberately. "What did my
     * last deploy do and what did it print" is one question whatever ran it, and the
     * Deploys tab reads one table -- a workspace-only history table would be a second
     * vocabulary over one job. What a workspace build does NOT have is an artifact, so
     * image_id/tag/peak_disk stay null by construction and never look like a promotable
     * image.
     */
    private static int startOperation(int instanceId, @NonNull String branch) {
        BuildOperationModel model = Models.get(BuildOperationModel.class);
        Row row = model.createEmptyRow();
        row.set(BuildOperationModel.BUILDER_KIND, BuildOperationModel.KIND_WORKSPACE);
        row.set(BuildOperationModel.FOR_MODEL, InstanceModel.MODEL_ID.toString());
        row.set(BuildOperationModel.FOR_ID, instanceId);
        row.set(BuildOperationModel.STATUS, BuildOperationModel.LIFECYCLE.stored(OperationStatus.RUNNING));
        row.set(BuildOperationModel.SOURCE_REF, branch);
        row.set(BuildOperationModel.TIMEOUT_SECONDS, (int) (BUILD_TIMEOUT_MS / 1000));
        row.set(BuildOperationModel.STARTED_AT, Now.instant());
        model.save(row);
        return row.get(BuildOperationModel.ID);
    }

    /**
     * Stamp the terminal status, the log and the timings once the workspace's claim is let go
     * ({@link InstanceOperationLock#afterRelease}), timed when the deploy ended; a NARROW write, never a save.
     *
     * @return the failure reason as stored: redacted through the log's secrets, since it can quote git or build text
     */
    private @Nullable String finish(int operationId, @NonNull String status,
                                    @Nullable String commitSha, @Nullable String failureReason,
                                    @NonNull BuildLog log, long startedAt) {
        // The output ended: the redactor's held tail is ordinary text now, in the log before it is stored or read.
        log.flush();
        String safeReason = log.redactedWhole(failureReason);
        BuildOperationModel model = Models.get(BuildOperationModel.class);
        Row row = model.findById(operationId);
        if (row == null) {
            return safeReason;
        }
        Instant finished = Now.instant();
        row.set(BuildOperationModel.SOURCE_REF,
            commitSha != null ? commitSha : row.get(BuildOperationModel.SOURCE_REF));
        row.set(BuildOperationModel.STATUS, status);
        row.set(BuildOperationModel.FAILURE_REASON, safeReason);
        row.set(BuildOperationModel.LOG, log.text());
        row.set(BuildOperationModel.FINISHED_AT, finished);
        row.set(BuildOperationModel.DURATION_MS, (int) (finished.toEpochMilli() - startedAt));
        this.instances.operations().afterRelease(row.get(BuildOperationModel.FOR_MODEL),
            row.get(BuildOperationModel.FOR_ID), () -> {
                // Pruned meanwhile: nothing to stamp.
                model.saveWrittenUnlessGone(row);
                model.pruneHistory(InstanceModel.MODEL_ID.toString(),
                    row.get(BuildOperationModel.FOR_ID), SandboxedBuilds.historyPerOwner());
            });
        return safeReason;
    }

    private static void requireWorkspace(@NonNull Resolved resolved) {
        if (!WorkspaceKind.ID.equals(resolved.handler().typeId())) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("workspace_kind_required"));
        }
    }

    /**
     * The commit the checkout printed behind its marker.
     *
     * AIDEV-NOTE: a MARKER, not "the last line". A driver hands back stdout and stderr
     * concatenated in whichever order it collected them, and git writes "Cloning into..."
     * to stderr -- so the last line of a perfectly successful clone was the clone's own
     * progress message, and the commit identity silently became a 32-character sentence.
     */
    static @NonNull String markedCommit(@NonNull String text) {
        for (String line : text.split("\n")) {
            int marker = line.indexOf(COMMIT_MARKER);
            if (marker >= 0) {
                return line.substring(marker + COMMIT_MARKER.length()).strip();
            }
        }
        return "";
    }

    /**
     * The last lines of a command's output, short enough to read inside a sentence.
     *
     * AIDEV-NOTE: a refusal quotes git's own last words ("Remote branch x not found"), and
     * the full output stays in the build log; 2000 characters of it used to land in the
     * reason itself.
     */
    private static @NonNull String excerpt(@NonNull String output) {
        List<String> lines = new ArrayList<>();
        for (String line : output.strip().split("\\R")) {
            if (!line.isBlank()) {
                lines.add(line.strip());
            }
        }
        String text = String.join(" ", lines.subList(Math.max(0, lines.size() - EXCERPT_LINES), lines.size()));
        return text.length() <= EXCERPT_CHARS ? text : "..." + text.substring(text.length() - EXCERPT_CHARS);
    }
}
