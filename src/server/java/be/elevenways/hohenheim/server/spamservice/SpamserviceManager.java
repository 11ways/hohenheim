package be.elevenways.hohenheim.server.spamservice;

import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.SpamserviceInstallationModel;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.SystemUsers;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.security.SecurityReportEnv;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.thread.ScheduledJob;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.server.process.Termination;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.KnownValueRedactor;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.security.SecurityEventSinks;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static be.elevenways.hohenheim.RawValues.trimmed;

/** Supervises Hohenheim's one nested local Spamservice distribution. */
public final class SpamserviceManager {

    public static final String ARTIFACT_RESOURCE = "managed-services/spamservice-server.jar";
    /** The name every extracted artifact starts with, ending in its SHA-256 and ".jar". */
    static final String ARTIFACT_PREFIX = "spamservice-server-";
    public static final String INSTALLATION_EXTERNAL_ID = "hohenheim:installation";
    public static final String SITE_EXTERNAL_ID_PREFIX = "hohenheim:site:";
    public static final String EVENTS_PATH = "/v1/events";
    public static final String DEDICATED_SYSTEM_USER = "spamservice";

    static final long MIGRATION_TIMEOUT_MS = 120_000;
    static final long READINESS_TIMEOUT_MS = 30_000;
    static final long STOP_TIMEOUT_MS = 5_000;
    static final long INITIAL_BACKOFF_MS = 1_000;
    static final long MAX_BACKOFF_MS = 60_000;
    static final Backoff RESTART = Backoff.exponential(
            Duration.ofMillis(INITIAL_BACKOFF_MS), 2, Duration.ofMillis(MAX_BACKOFF_MS));
    static final long STABLE_RUNTIME_MS = 60_000;
    static final long OWNERSHIP_TIMEOUT_MS = 20_000;

    private static final Set<PosixFilePermission> OWNER_ONLY = EnumSet.of(
        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE);
    private static final Set<PosixFilePermission> OWNER_WITH_TRAVERSE = EnumSet.of(
        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_EXECUTE,
        PosixFilePermission.OTHERS_EXECUTE);
    private static final Set<PosixFilePermission> READ_ONLY = EnumSet.of(
        PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ,
        PosixFilePermission.OTHERS_READ);
    private static final Set<PosixFilePermission> TRAVERSABLE = EnumSet.of(
        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_READ,
        PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_READ,
        PosixFilePermission.OTHERS_EXECUTE);

    private static final SpamserviceManager INSTANCE = new SpamserviceManager();

    private final Object lock = new Object();
    private final InstallationStore store;
    private final ArtifactSource artifactSource;
    private final ProcessLauncher processLauncher;
    private final ReadinessProbe readinessProbe;
    private final Ownership ownership;
    private final SinkInstaller sinkInstaller;
    private final RuntimeRoot runtimeRoot;
    private final ReporterReconciler reporterReconciler;
    private final PortPreflight portPreflight;
    private final JobRunner lifecycle;

    private volatile boolean booted;
    private volatile boolean shuttingDown;
    private volatile boolean desiredRunning;
    private volatile @Nullable ManagedServiceProcess process;
    private volatile @Nullable Config activeConfig;
    private volatile @Nullable SpamserviceClient client;
    private volatile @Nullable String baseUrl;
    private volatile @Nullable String artifactHash;
    private volatile @Nullable String lastError;
    private volatile SpamserviceState state = SpamserviceState.STOPPED;
    private volatile boolean configurationPresent;
    private volatile boolean configurationEnabled;
    private volatile int consecutiveCrashes;
    private volatile long readyAtMs;
    private long generation;
    private boolean cleanupBlocked;
    /** The pending restart, cleared when it runs or is cancelled. */
    private @Nullable ScheduledJob retry;

    private SpamserviceManager() {
        this(new OrmInstallationStore(), SpamserviceManager::openNestedArtifact,
            ManagedServiceProcess::start,
            SpamserviceManager::probeReadiness, SpamserviceManager::ensureOwned,
            new FrameworkSinkInstaller(), SpamserviceManager::configuredRuntimeRoot,
            SecurityReportEnv::reconcilePersistedReporters, SpamserviceManager::ensurePortAvailable,
            newLifecycleExecutor());
    }

    SpamserviceManager(@NonNull InstallationStore store,
                       @NonNull ArtifactSource artifactSource,
                       @NonNull ProcessLauncher processLauncher,
                       @NonNull ReadinessProbe readinessProbe,
                       @NonNull Ownership ownership,
                       @NonNull SinkInstaller sinkInstaller,
                       @NonNull RuntimeRoot runtimeRoot,
                       @NonNull ReporterReconciler reporterReconciler,
                       @NonNull PortPreflight portPreflight,
                       @NonNull JobRunner lifecycle) {
        this.store = store;
        this.artifactSource = artifactSource;
        this.processLauncher = processLauncher;
        this.readinessProbe = readinessProbe;
        this.ownership = ownership;
        this.sinkInstaller = sinkInstaller;
        this.runtimeRoot = runtimeRoot;
        this.reporterReconciler = reporterReconciler;
        this.portPreflight = portPreflight;
        // AIDEV-NOTE: lifecycle work is the installation's own, never the asking caller's, so the lane must run every
        // job detached; an injected carrying lane would start the service as whoever asked.
        if (lifecycle.callerContext() != JobRunner.CallerContext.DETACHED) {
            throw new IllegalArgumentException("The spamservice lifecycle lane must be DETACHED");
        }
        this.lifecycle = lifecycle;
    }

    public static @NonNull SpamserviceManager get() {
        return INSTANCE;
    }

    /** Queues initial reconciliation and returns immediately. */
    public void boot() {
        long requested;
        synchronized (this.lock) {
            if (this.booted || this.shuttingDown) {
                return;
            }
            this.booted = true;
            this.desiredRunning = true;
            requested = ++this.generation;
        }
        submit(() -> reconcileGeneration(requested, false));
    }

    /** Cancels startup, performs bounded process-group cleanup, and releases the managed sink. */
    public void shutdown() {
        ManagedServiceProcess current;
        synchronized (this.lock) {
            if (this.shuttingDown) {
                return;
            }
            this.shuttingDown = true;
            this.desiredRunning = false;
            ++this.generation;
            cancelRetryLocked();
            current = this.process;
        }
        if (current != null) {
            current.terminate();
        }
        this.lifecycle.shutdownNow();
        if (current != null && !current.stop()) {
            synchronized (this.lock) {
                this.cleanupBlocked = true;
                this.lastError = "Spamservice process-group cleanup was incomplete during shutdown";
                this.state = SpamserviceState.FAILED;
            }
        } else {
            synchronized (this.lock) {
                if (this.process == current) {
                    this.process = null;
                }
                this.state = SpamserviceState.STOPPED;
            }
        }
        this.client = null;
        this.baseUrl = null;
        this.sinkInstaller.uninstall();
    }

    /** Queues reconciliation with the current singleton row and returns immediately. */
    public void reconcile() {
        queueDesiredReconcile(false);
    }

    public void start() {
        queueDesiredReconcile(false);
    }

    public void stop() {
        long requested;
        ManagedServiceProcess current;
        synchronized (this.lock) {
            if (this.shuttingDown) {
                return;
            }
            this.desiredRunning = false;
            requested = ++this.generation;
            cancelRetryLocked();
            this.state = SpamserviceState.STOPPING;
            current = this.process;
        }
        if (current != null) {
            current.terminate();
        }
        submit(() -> stopGeneration(requested, SpamserviceState.STOPPED));
    }

    public void restart() {
        queueDesiredReconcile(true);
    }

    private void queueDesiredReconcile(boolean forceRestart) {
        long requested;
        ManagedServiceProcess current = null;
        synchronized (this.lock) {
            if (this.shuttingDown) {
                throw new IllegalStateException("Spamservice manager is shut down");
            }
            this.desiredRunning = true;
            requested = ++this.generation;
            cancelRetryLocked();
            if (forceRestart) {
                this.state = SpamserviceState.RESTARTING;
                current = this.process;
            }
        }
        if (current != null) {
            current.terminate();
        }
        submit(() -> reconcileGeneration(requested, forceRestart));
    }

    public @Nullable SpamserviceClient client() {
        return this.client;
    }

    public @NonNull SpamserviceClient requireClient() {
        SpamserviceClient available = client();
        if (available == null) {
            throw new IllegalStateException("The local Spamservice runtime is not ready");
        }
        return available;
    }

    public @Nullable String baseUrl() {
        return this.baseUrl;
    }

    /** Returns the configured reporting endpoint even while the managed runtime is starting. */
    public @Nullable String reportingBaseUrl() {
        String ready = this.baseUrl;
        if (ready != null) {
            return ready;
        }
        try {
            Config configured = this.store.load();
            return configured != null && configured.enabled() ? baseUrl(configured.port()) : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    public @NonNull Snapshot snapshot() {
        ManagedServiceProcess current = this.process;
        return new Snapshot(this.configurationPresent, this.configurationEnabled, this.state.token(),
            current != null ? current.pid() : null, this.baseUrl, this.artifactHash,
            this.consecutiveCrashes, this.lastError);
    }

    /** @return whether a restart is scheduled and has neither run nor been cancelled */
    boolean restartPending() {
        synchronized (this.lock) {
            return this.retry != null;
        }
    }

    private void reconcileGeneration(long requested, boolean forceRestart) {
        try {
            ensureCurrent(requested);
            Config loaded = this.store.load();
            synchronized (this.lock) {
                ensureCurrentLocked(requested);
                this.configurationPresent = loaded != null;
                this.configurationEnabled = loaded != null && loaded.enabled();
            }
            if (loaded == null || !loaded.enabled()) {
                synchronized (this.lock) {
                    if (this.generation == requested) {
                        this.desiredRunning = false;
                    }
                }
                stopGeneration(requested, SpamserviceState.DISABLED);
                this.lastError = null;
                return;
            }

            Config config = validate(loaded);
            ManagedServiceProcess current = this.process;
            if (!forceRestart && current != null && current.isAlive()
                    && config.equals(this.activeConfig)) {
                if (this.client == null || !this.state.ready()) {
                    installIntegration(requested, config, baseUrl(config.port()));
                }
                return;
            }
            if (!stopOwnedProcess(requested, SpamserviceState.STOPPED)) {
                return;
            }
            startGeneration(requested, config);
        } catch (Cancelled ignored) {
            stopOwnedProcess(requested, SpamserviceState.STOPPED);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failStart(requested, "Spamservice startup interrupted");
        } catch (Exception e) {
            failStart(requested, HohenheimViolations.reasonOf(e));
        }
    }

    private void startGeneration(long requested, Config original) throws Exception {
        Config config = original;
        setState(requested, SpamserviceState.PREPARING);
        RuntimePaths paths = prepareRuntimePaths(this.runtimeRoot.resolve(), config.runAs(), this.ownership);

        if (config.controllerKey() == null || config.controllerKey().isBlank()) {
            String generated = "spam_" + SecureTokens.randomToken(32);
            config = config.withControllerKey(this.store.persistControllerKey(config.id(), generated));
        }

        ExtractedArtifact artifact = extractArtifact(this.artifactSource, paths.executableDirectory());
        this.artifactHash = artifact.sha256();
        verifyArtifact(artifact);
        SpamserviceDatabaseEnvironment database = SpamserviceDatabaseEnvironment.of(artifact.path());
        synchronized (this.lock) {
            ensureCurrentLocked(requested);
            this.activeConfig = config;
        }

        String controllerKey = Objects.requireNonNull(config.controllerKey());
        // The reporting key derives from the controller key and travels to the child, which may echo it.
        List<String> secrets = List.of(controllerKey, installationReportingKey(controllerKey));
        Map<String, String> migrationEnvironment = environment(config, paths, database, null, false);
        setState(requested, SpamserviceState.MIGRATING);
        ManagedServiceProcess migration = launch(config, paths.instanceDirectory(), migrationEnvironment,
            command(config.maxHeapMb(), artifact.path(), true), secrets, null);
        adoptProcess(requested, migration);
        boolean migrated = migration.waitFor(MIGRATION_TIMEOUT_MS);
        boolean migrationClean = migration.stop();
        if (!migrationClean) {
            blockCleanup(migration, "Spamservice migration process-group cleanup was incomplete");
            return;
        }
        clearProcess(migration);
        ensureCurrent(requested);
        if (!migrated) {
            throw new IllegalStateException("Spamservice migrations timed out");
        }
        if (migration.exitValue() != 0) {
            throw new IllegalStateException("Spamservice migrations failed with exit "
                + migration.exitValue() + outputSuffix(migration.output()));
        }

        verifyArtifact(artifact);
        this.portPreflight.check(config.port());
        String nonce = SecureTokens.randomToken(24);
        Map<String, String> runtimeEnvironment = environment(config, paths, database, nonce, true);
        String runtimeBaseUrl = baseUrl(config.port());
        setState(requested, SpamserviceState.STARTING);
        ManagedServiceProcess started = launch(config, paths.instanceDirectory(), runtimeEnvironment,
            command(config.maxHeapMb(), artifact.path(), false), secrets,
            Objects.requireNonNull(config.controllerKey()));
        adoptProcess(requested, started);
        Config startedConfig = config;
        started.onExit(() -> submit(() -> processExited(started, startedConfig, requested)));

        boolean ready = this.readinessProbe.await(runtimeBaseUrl, started, nonce,
            READINESS_TIMEOUT_MS, () -> !isCurrent(requested));
        ensureCurrent(requested);
        if (!ready) {
            if (!started.stop()) {
                blockCleanup(started, "Spamservice readiness cleanup was incomplete");
                return;
            }
            clearProcess(started);
            throw new IllegalStateException("Spamservice readiness timed out" + outputSuffix(started.output()));
        }

        this.readyAtMs = Now.millis();
        installIntegration(requested, config, runtimeBaseUrl);
    }

    private ManagedServiceProcess launch(Config config, Path workingDirectory,
                                          Map<String, String> environment, List<String> command,
                                          List<String> secrets, @Nullable String stdinLine)
            throws IOException {
        Subprocess process = SystemUsers.execution(config.runAs(), environment, command, true)
            .directory(workingDirectory)
            .stopGrace(Duration.ofMillis(STOP_TIMEOUT_MS));
        return this.processLauncher.launch(process, secrets, stdinLine);
    }

    private void installIntegration(long requested, Config config, String runtimeBaseUrl) {
        try {
            ensureCurrent(requested);
            SpamserviceClient controller = SpamserviceClient.builder(runtimeBaseUrl,
                    Objects.requireNonNull(config.controllerKey()))
                .reputationTtl(reputationTtlMs())
                .build();
            String reportingKey = installationReportingKey(config.controllerKey());
            controller.ensureClient(INSTALLATION_EXTERNAL_ID, "Hohenheim installation", true, reportingKey);
            synchronized (this.lock) {
                ensureCurrentLocked(requested);
                this.baseUrl = runtimeBaseUrl;
                this.client = controller;
                this.lastError = null;
            }
            this.sinkInstaller.install(runtimeBaseUrl + EVENTS_PATH, reportingKey);
            synchronized (this.lock) {
                ensureCurrentLocked(requested);
                this.state = SpamserviceState.READY;
            }
            this.reporterReconciler.reconcile();
        } catch (Cancelled ignored) {
        } catch (RuntimeException e) {
            synchronized (this.lock) {
                if (this.generation != requested) {
                    return;
                }
                this.client = null;
                this.baseUrl = null;
                this.state = SpamserviceState.DEGRADED;
                this.lastError = "Spamservice integration setup failed: " + HohenheimViolations.reasonOf(e);
                scheduleRetryLocked(requested, false);
            }
        }
    }

    private void processExited(ManagedServiceProcess exited, Config config, long requested) {
        boolean cleaned = exited.stop();
        synchronized (this.lock) {
            if (this.process != exited) {
                return;
            }
            if (!cleaned) {
                blockCleanupLocked(exited, "Spamservice exited but its process group remains");
                return;
            }
            this.process = null;
            this.client = null;
            this.baseUrl = null;
            long uptime = this.readyAtMs == 0 ? 0 : Now.millis() - this.readyAtMs;
            this.readyAtMs = 0;
            if (uptime >= STABLE_RUNTIME_MS) {
                this.consecutiveCrashes = 0;
            }
            if (this.generation != requested || this.shuttingDown || !this.desiredRunning
                    || !config.equals(this.activeConfig)) {
                return;
            }
            this.lastError = "Spamservice exited with code " + exited.exitValue()
                + outputSuffix(exited.output());
            this.state = SpamserviceState.BACKOFF;
            scheduleRetryLocked(requested, true);
        }
    }

    private void failStart(long requested, String error) {
        if (!isCurrent(requested)) {
            return;
        }
        if (!stopOwnedProcess(requested, SpamserviceState.BACKOFF)) {
            return;
        }
        synchronized (this.lock) {
            if (this.generation != requested) {
                return;
            }
            this.client = null;
            this.baseUrl = null;
            this.lastError = error;
            this.state = SpamserviceState.BACKOFF;
            if (this.desiredRunning && !this.shuttingDown) {
                scheduleRetryLocked(requested, true);
            }
        }
    }

    private void scheduleRetryLocked(long requested, boolean crash) {
        if (this.retry != null) {
            return;
        }
        if (crash) {
            this.consecutiveCrashes++;
        }
        long delay = RESTART.delayAfter(Math.max(1, this.consecutiveCrashes)).toMillis();
        // The job reads its own handle under the lock this method holds until the handle is stored.
        ScheduledJob[] scheduled = new ScheduledJob[1];
        scheduled[0] = this.lifecycle.schedule(() -> {
            synchronized (this.lock) {
                if (this.retry == scheduled[0]) {
                    this.retry = null;
                }
                if (this.generation != requested || !this.desiredRunning || this.shuttingDown) {
                    return;
                }
            }
            reconcileGeneration(requested, false);
        }, delay);
        this.retry = scheduled[0];
    }

    private void stopGeneration(long requested, SpamserviceState nextState) {
        synchronized (this.lock) {
            if (this.generation != requested || this.shuttingDown) {
                return;
            }
        }
        stopOwnedProcess(requested, nextState);
    }

    private boolean stopOwnedProcess(long requested, SpamserviceState nextState) {
        ManagedServiceProcess current;
        synchronized (this.lock) {
            if (this.generation != requested) {
                return false;
            }
            cancelRetryLocked();
            current = this.process;
            this.client = null;
            this.baseUrl = null;
        }
        if (current != null && !current.stop()) {
            blockCleanup(current, "Spamservice process-group cleanup was incomplete");
            return false;
        }
        synchronized (this.lock) {
            if (this.process == current) {
                this.process = null;
            }
            this.activeConfig = null;
            this.readyAtMs = 0;
            if (this.generation == requested) {
                this.state = nextState;
            }
        }
        return true;
    }

    private void blockCleanup(ManagedServiceProcess current, String error) {
        synchronized (this.lock) {
            blockCleanupLocked(current, error);
        }
    }

    private void blockCleanupLocked(ManagedServiceProcess current, String error) {
        this.process = current;
        this.cleanupBlocked = true;
        this.desiredRunning = false;
        this.client = null;
        this.baseUrl = null;
        this.lastError = error;
        this.state = SpamserviceState.FAILED;
        cancelRetryLocked();
    }

    private void adoptProcess(long requested, ManagedServiceProcess owned) {
        synchronized (this.lock) {
            ensureCurrentLocked(requested);
            if (this.cleanupBlocked) {
                throw new IllegalStateException("Spamservice restart is blocked by incomplete process cleanup");
            }
            this.process = owned;
        }
    }

    private void clearProcess(ManagedServiceProcess owned) {
        synchronized (this.lock) {
            if (this.process == owned) {
                this.process = null;
            }
        }
    }

    private void setState(long requested, SpamserviceState value) {
        synchronized (this.lock) {
            ensureCurrentLocked(requested);
            this.state = value;
        }
    }

    private void cancelRetryLocked() {
        if (this.retry != null) {
            this.retry.cancel();
            this.retry = null;
        }
    }

    private boolean isCurrent(long requested) {
        synchronized (this.lock) {
            return this.generation == requested && this.desiredRunning && !this.shuttingDown;
        }
    }

    private void ensureCurrent(long requested) {
        synchronized (this.lock) {
            ensureCurrentLocked(requested);
        }
    }

    private void ensureCurrentLocked(long requested) {
        if (this.generation != requested || !this.desiredRunning || this.shuttingDown) {
            throw new Cancelled();
        }
    }

    private void submit(Runnable task) {
        // A refusal means shutdown won the race with an on-exit callback or queued request.
        this.lifecycle.offer(task);
    }

    static @NonNull RuntimePaths prepareRuntimePaths(@NonNull Path configuredDataRoot,
                                                     SystemUsers.@NonNull RunAsUser runAs,
                                                     @NonNull Ownership ownership) throws IOException {
        Path dataRoot = configuredDataRoot.toAbsolutePath().normalize();
        createDirectoriesNoSymlinks(dataRoot);
        requireHohenheimControlled(dataRoot, runAs);
        Path managedRoot = dataRoot.resolve("managed-services").resolve("spamservice").normalize();
        if (!managedRoot.startsWith(dataRoot)) {
            throw new IOException("Spamservice managed root escapes the Hohenheim data root");
        }
        createDirectoriesNoSymlinks(managedRoot);
        Files.setPosixFilePermissions(managedRoot, TRAVERSABLE);
        requireHohenheimControlled(managedRoot, runAs);
        Path realDataRoot = dataRoot.toRealPath(LinkOption.NOFOLLOW_LINKS);
        Path realManagedRoot = managedRoot.toRealPath(LinkOption.NOFOLLOW_LINKS);
        if (!realManagedRoot.startsWith(realDataRoot)) {
            throw new IOException("Spamservice managed root resolves outside the Hohenheim data root");
        }

        Path executable = managedRoot.resolve("runtime");
        Path instance = managedRoot.resolve("instance");
        Path data = instance.resolve("data");
        Path settings = instance.resolve("settings");
        Path temp = instance.resolve("tmp");
        createDirectoriesNoSymlinks(executable);
        Files.setPosixFilePermissions(executable, TRAVERSABLE);
        requireHohenheimControlled(executable, runAs);
        List<Path> childDirectories = List.of(instance, data, settings, temp);
        for (Path directory : childDirectories) {
            createDirectoriesNoSymlinks(directory);
        }
        for (Path directory : List.of(data, settings, temp, instance)) {
            Set<PosixFilePermission> permissions = directory.equals(instance)
                ? OWNER_WITH_TRAVERSE : OWNER_ONLY;
            Map<String, Object> attributes = Files.readAttributes(
                directory, "unix:uid,gid", LinkOption.NOFOLLOW_LINKS);
            boolean owned = Integer.valueOf(runAs.uid()).equals(attributes.get("uid"))
                && (runAs.gid() == null || runAs.gid().equals(attributes.get("gid")));
            if (owned) {
                if (!permissions.equals(Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS))) {
                    throw new IOException("Managed Spamservice path has unexpected permissions: " + directory);
                }
                continue;
            }
            requireHohenheimControlled(directory, runAs);
            Files.setPosixFilePermissions(directory, permissions);
            ownership.ensure(directory, runAs);
        }
        return new RuntimePaths(managedRoot, executable, instance, data, settings, temp);
    }

    static @NonNull ExtractedArtifact extractArtifact(@NonNull ArtifactSource source,
                                                       @NonNull Path executableDirectory) throws Exception {
        createDirectoriesNoSymlinks(executableDirectory);
        MessageDigest digest = SecureTokens.sha256();
        Path nominal = executableDirectory.resolve(ARTIFACT_PREFIX + "staged.jar");
        try (AtomicFiles.Staged staged = AtomicFiles.stage(nominal)) {
            try (InputStream input = source.open();
                 FileChannel channel = FileChannel.open(staged.path(), StandardOpenOption.WRITE,
                     StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
                 OutputStream output = Channels.newOutputStream(channel)) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (count > 0) {
                        digest.update(buffer, 0, count);
                        output.write(buffer, 0, count);
                    }
                }
                output.flush();
                channel.force(true);
            }
            String hash = SecureTokens.hex(digest.digest());
            Path target = executableDirectory.resolve(ARTIFACT_PREFIX + hash + ".jar");
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(target) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                        || !hash.equals(sha256(target))) {
                    throw new IOException("Existing Spamservice artifact is not the expected regular file: " + target);
                }
            } else {
                try {
                    staged.commitAs(target);
                } catch (AtomicMoveNotSupportedException e) {
                    throw new IOException("Atomic Spamservice artifact installation is unsupported for "
                        + executableDirectory, e);
                }
            }
            Files.setPosixFilePermissions(target, READ_ONLY);
            cleanupOldArtifacts(executableDirectory, target);
            return new ExtractedArtifact(target, hash);
        }
    }

    static void verifyArtifact(@NonNull ExtractedArtifact artifact) throws Exception {
        if (Files.isSymbolicLink(artifact.path())
                || !Files.isRegularFile(artifact.path(), LinkOption.NOFOLLOW_LINKS)
                || !artifact.sha256().equals(sha256(artifact.path()))) {
            throw new IOException("Spamservice artifact changed after extraction: " + artifact.path());
        }
    }

    static void ensurePortAvailable(int port) throws IOException {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress("127.0.0.1", port));
        } catch (IOException e) {
            throw new IOException("Spamservice port " + port + " is already in use on 127.0.0.1", e);
        }
    }

    private static @NonNull Config validate(@NonNull Config config) {
        if (!DEDICATED_SYSTEM_USER.equals(config.runAs().name()) || config.runAs().uid() == 0) {
            throw new IllegalStateException("Spamservice requires the dedicated non-root 'spamservice' system user");
        }
        if (config.port() < SpamserviceInstallationModel.MIN_PORT
                || config.port() > SpamserviceInstallationModel.MAX_PORT) {
            throw new IllegalStateException("Spamservice port is outside 1024..65535");
        }
        int heap = Math.max(SpamserviceInstallationModel.MIN_HEAP_SIZE_MB,
            Math.min(SpamserviceInstallationModel.MAX_HEAP_SIZE_MB, config.maxHeapMb()));
        return config.withMaxHeapMb(heap);
    }

    static @NonNull Map<String, String> environment(@NonNull Config config,
                                                     @NonNull RuntimePaths paths,
                                                     @NonNull SpamserviceDatabaseEnvironment database,
                                                     @Nullable String launchNonce,
                                                     boolean controllerStdin) {
        Map<String, String> environment = new LinkedHashMap<>(
            SystemUsers.safeEnvironment(config.runAs().home()));
        environment.put("PORT", String.valueOf(config.port()));
        environment.put("SPAMSERVICE_PORT", String.valueOf(config.port()));
        environment.put("ZENIT__NETWORK__PORT", String.valueOf(config.port()));
        environment.put("ZENIT__NETWORK__BIND_ADDRESS", "127.0.0.1");
        // No username or password: SQLite ignores both, and the build's own defaults stay in force.
        database.put(environment, "jdbc:sqlite:" + paths.dataDirectory().resolve("spamservice.db"));
        environment.put("JANEWAY_DISABLED", "1");
        environment.put("TMPDIR", paths.tempDirectory().toString());
        if (controllerStdin) {
            environment.put("SPAMSERVICE_CONTROLLER_STDIN", "1");
        }
        if (launchNonce != null) {
            environment.put("SPAMSERVICE_LAUNCH_NONCE", launchNonce);
        }
        return environment;
    }

    static @NonNull List<String> command(int heapMb, @NonNull Path jar, boolean migrations) {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-Xmx" + heapMb + "m");
        command.add("-jar");
        command.add(jar.toString());
        if (migrations) {
            command.add("--run-migrations");
        }
        return List.copyOf(command);
    }

    public static @NonNull String siteExternalId(int siteId) {
        return SITE_EXTERNAL_ID_PREFIX + siteId;
    }

    static @NonNull String installationReportingKey(@NonNull String controllerKey) {
        return "spam_" + SecureTokens.hmacSha256Hex(controllerKey,
            "hohenheim-installation-security-reporter-v1");
    }

    private static long reputationTtlMs() {
        Integer seconds = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Security.REPUTATION_TTL_SECONDS);
        return Math.max(1, seconds != null ? seconds : 300) * 1000L;
    }

    private static String baseUrl(int port) {
        return "http://127.0.0.1:" + port;
    }

    private static Path configuredRuntimeRoot() {
        return DataDirectory.path();
    }

    private static InputStream openNestedArtifact() throws IOException {
        InputStream input = SpamserviceManager.class.getClassLoader().getResourceAsStream(ARTIFACT_RESOURCE);
        if (input == null) {
            throw new IOException("Nested Spamservice artifact is missing: " + ARTIFACT_RESOURCE);
        }
        return input;
    }

    static boolean probeReadiness(String baseUrl, ManagedServiceProcess process,
                                  String launchNonce, long timeoutMs,
                                  BooleanSupplier cancelled) throws InterruptedException {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/health/ready"))
            .timeout(Duration.ofSeconds(1)).GET().build();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!cancelled.getAsBoolean() && process.isAlive() && System.nanoTime() < deadline) {
            try {
                HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() >= 200 && response.statusCode() < 300
                        && response.headers().firstValue("X-Spamservice-Launch-Nonce")
                            .filter(launchNonce::equals).isPresent()) {
                    return true;
                }
            } catch (IOException ignored) {
                // Binding and bootstrapping are still in progress.
            }
            Pace.sleep(Duration.ofMillis(200));
        }
        return false;
    }

    private static void ensureOwned(Path path, SystemUsers.RunAsUser runAs) throws IOException {
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Managed Spamservice path is not a real directory: " + path);
        }
        Map<String, Object> attributes = Files.readAttributes(path, "unix:uid,gid", LinkOption.NOFOLLOW_LINKS);
        boolean owned = Integer.valueOf(runAs.uid()).equals(attributes.get("uid"))
            && (runAs.gid() == null || runAs.gid().equals(attributes.get("gid")));
        if (owned) {
            return;
        }

        // The narrow helper when the installer put one here, refused in words when it is older than this verb (the
        // installer revoked the broad grant); the legacy chown grant only where no helper is installed.
        // AIDEV-NOTE: bounded and drained concurrently (Subprocess). An inline readAllBytes
        // followed by an unbounded waitFor held the lifecycle thread forever behind a sudo
        // that hung, and no later start, stop or restart could run.
        List<String> command = switch (PrivilegedHelper.localLane(PrivilegedHelper.Verb.SPAMSERVICE_OWN)) {
            case HELPER -> helperOwnershipCommand(path);
            case TOO_OLD -> throw new IOException(PrivilegedHelper.TOO_OLD);
            case LEGACY -> ownershipCommand(path, runAs);
        };
        ProcessOutcome result = SystemUsers.withEnvironment(Subprocess.of(command),
                SystemUsers.safeEnvironment(System.getProperty("user.home")))
            .mergeStderr()
            .collectStdout(8_192)
            .timeout(Duration.ofMillis(OWNERSHIP_TIMEOUT_MS))
            .stopGrace(Duration.ZERO)
            .runChecked();
        if (result.termination() == Termination.TIMED_OUT) {
            throw new IOException("Assigning Spamservice path ownership timed out after "
                + OWNERSHIP_TIMEOUT_MS + " ms");
        }
        String output = result.stdout().text().trim();
        if (!result.succeeded()) {
            throw new IOException("Could not assign Spamservice path ownership"
                + (output.isEmpty() ? "" : ": " + output));
        }

        attributes = Files.readAttributes(path, "unix:uid,gid", LinkOption.NOFOLLOW_LINKS);
        if (!Integer.valueOf(runAs.uid()).equals(attributes.get("uid"))
                || (runAs.gid() != null && !runAs.gid().equals(attributes.get("gid")))) {
            throw new IOException("Spamservice path ownership did not change as requested: " + path);
        }
    }

    /**
     * The ownership hand-off through the privileged helper, which derives the owner from the
     * spamservice account itself and refuses any path but the managed directories.
     */
    static @NonNull List<String> helperOwnershipCommand(@NonNull Path path) {
        return PrivilegedHelper.argv(PrivilegedHelper.Verb.SPAMSERVICE_OWN,
            path.toAbsolutePath().normalize().toString());
    }

    /** The LEGACY ownership hand-off, for a host whose installer predates the helper. */
    static @NonNull List<String> ownershipCommand(@NonNull Path path,
                                                   SystemUsers.@NonNull RunAsUser runAs) {
        String owner = String.valueOf(runAs.uid());
        if (runAs.gid() != null) {
            owner += ":" + runAs.gid();
        }
        return List.of("/usr/bin/sudo", "-n", "--", "/usr/bin/chown", "--no-dereference",
            owner, "--", path.toAbsolutePath().normalize().toString());
    }

    private static void createDirectoriesNoSymlinks(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path current = absolute.getRoot();
        for (Path part : absolute) {
            current = current.resolve(part);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Managed Spamservice path contains a symlink or non-directory: " + current);
                }
            } else {
                Files.createDirectory(current);
            }
        }
    }

    private static void requireHohenheimControlled(Path path, SystemUsers.RunAsUser runAs) throws IOException {
        Map<String, Object> attributes = Files.readAttributes(path, "unix:uid", LinkOption.NOFOLLOW_LINKS);
        if (Integer.valueOf(runAs.uid()).equals(attributes.get("uid"))) {
            throw new IOException("Hohenheim-owned Spamservice path is owned by the child account: " + path);
        }
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        if (permissions.contains(PosixFilePermission.GROUP_WRITE)
                || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
            throw new IOException("Hohenheim-owned Spamservice path is writable outside its owner: " + path);
        }
    }

    private static void cleanupOldArtifacts(Path directory, Path current) throws IOException {
        try (var files = Files.list(directory)) {
            for (Path path : files.toList()) {
                String name = path.getFileName().toString();
                if (!path.equals(current) && name.startsWith(ARTIFACT_PREFIX) && name.endsWith(".jar")
                        && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static JobRunner newLifecycleExecutor() {
        return JobRunner.createDaemonSerial("spamservice-manager", JobRunner.CallerContext.DETACHED);
    }

    /** The artifact's digest, read WITHOUT following a symlink planted in its place. */
    private static String sha256(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            return SecureTokens.sha256Hex(input);
        }
    }

    private static String outputSuffix(String output) {
        String trimmed = trimmed(output);
        if (trimmed.length() > 4_096) {
            trimmed = trimmed.substring(trimmed.length() - 4_096);
        }
        return trimmed.isEmpty() ? "" : ": " + trimmed;
    }

    /**
     * One read of the manager's state; {@code state} stays the {@link SpamserviceState}
     * TOKEN because the admin surfaces render it verbatim.
     */
    public record Snapshot(boolean configured, boolean enabled, @NonNull String state,
                           @Nullable Long pid, @Nullable String baseUrl,
                           @Nullable String artifactHash, int consecutiveCrashes,
                           @Nullable String lastError) {

        /** The state as its vocabulary member, or null for a token no member carries. */
        public @Nullable SpamserviceState runtimeState() {
            return SpamserviceState.fromToken(this.state);
        }

        /** Whether the runtime is ready; an unknown token is never ready. */
        public boolean ready() {
            SpamserviceState parsed = runtimeState();
            return parsed != null && parsed.ready();
        }

        /**
         * Whether an operator should be told: the installation is configured and enabled
         * and its state is not ready (an unknown token included -- fail closed).
         */
        public boolean needsAttention() {
            SpamserviceState parsed = runtimeState();
            return this.configured && this.enabled && (parsed == null || parsed.needsAttention());
        }
    }

    record Config(int id, boolean enabled, int port, SystemUsers.@NonNull RunAsUser runAs,
                  int maxHeapMb, @Nullable String controllerKey) {
        Config withControllerKey(String value) {
            return new Config(id, enabled, port, runAs, maxHeapMb, value);
        }

        Config withMaxHeapMb(int value) {
            return new Config(id, enabled, port, runAs, value, controllerKey);
        }

        /** Never prints the controller key: a record's generated toString would. */
        @Override
        public String toString() {
            return "Config[id=" + id + ", enabled=" + enabled + ", port=" + port + ", runAs=" + runAs
                + ", maxHeapMb=" + maxHeapMb + ", controllerKey=" + KnownValueRedactor.PLACEHOLDER + "]";
        }
    }

    record RuntimePaths(@NonNull Path managedRoot, @NonNull Path executableDirectory,
                        @NonNull Path instanceDirectory, @NonNull Path dataDirectory,
                        @NonNull Path settingsDirectory, @NonNull Path tempDirectory) {}

    record ExtractedArtifact(@NonNull Path path, @NonNull String sha256) {}

    interface InstallationStore {
        @Nullable Config load();
        @NonNull String persistControllerKey(int id, @NonNull String key);
    }

    interface ArtifactSource {
        @NonNull InputStream open() throws IOException;
    }

    interface ProcessLauncher {
        @NonNull ManagedServiceProcess launch(@NonNull Subprocess process,
                                               @NonNull List<String> secrets,
                                               @Nullable String stdinLine) throws IOException;
    }

    interface ReadinessProbe {
        boolean await(@NonNull String baseUrl, @NonNull ManagedServiceProcess process,
                      @NonNull String launchNonce, long timeoutMs,
                      @NonNull BooleanSupplier cancelled) throws InterruptedException;
    }

    interface Ownership {
        void ensure(@NonNull Path path, SystemUsers.@NonNull RunAsUser runAs) throws IOException;
    }

    interface SinkInstaller {
        void install(@NonNull String url, @NonNull String token);
        void uninstall();
    }

    interface RuntimeRoot {
        @NonNull Path resolve();
    }

    interface ReporterReconciler {
        void reconcile();
    }

    interface PortPreflight {
        void check(int port) throws IOException;
    }

    private static final class OrmInstallationStore implements InstallationStore {
        @Override
        public @Nullable Config load() {
            Row row = Models.get(SpamserviceInstallationModel.class).installation();
            if (row == null) {
                return null;
            }
            Integer id = row.get(SpamserviceInstallationModel.ID);
            Integer port = row.get(SpamserviceInstallationModel.PORT);
            Integer userId = row.get(SpamserviceInstallationModel.SYSTEM_USER_ID);
            Integer heap = row.get(SpamserviceInstallationModel.MAX_HEAP_MB);
            if (id == null || port == null) {
                throw new IllegalStateException("Spamservice installation configuration is incomplete");
            }
            if (!Boolean.TRUE.equals(row.get(SpamserviceInstallationModel.ENABLED))) {
                return new Config(id, false, port,
                    new SystemUsers.RunAsUser(DEDICATED_SYSTEM_USER, -1, null, null),
                    heap != null ? heap : 512, row.get(SpamserviceInstallationModel.CONTROLLER_KEY));
            }
            if (userId == null) {
                throw new IllegalStateException("Spamservice requires the dedicated system user");
            }
            SystemUsers.RunAsUser runAs = SystemUsers.resolve(userId);
            if (runAs == null) {
                throw new IllegalStateException("Spamservice requires the dedicated system user");
            }
            return new Config(id, true, port, runAs, heap != null ? heap : 512,
                row.get(SpamserviceInstallationModel.CONTROLLER_KEY));
        }

        @Override
        public @NonNull String persistControllerKey(int id, @NonNull String key) {
            Models.get(SpamserviceInstallationModel.class).find()
                .where(SpamserviceInstallationModel.ID.eq(SpamserviceInstallationModel.SINGLETON_ID))
                .assignIfNull(SpamserviceInstallationModel.CONTROLLER_KEY, key)
                .updateAll();
            Row canonical = Models.get(SpamserviceInstallationModel.class).installation();
            if (canonical == null || canonical.get(SpamserviceInstallationModel.CONTROLLER_KEY) == null) {
                throw new IllegalStateException("Could not persist the Spamservice controller key");
            }
            return canonical.get(SpamserviceInstallationModel.CONTROLLER_KEY);
        }
    }

    private static final class FrameworkSinkInstaller implements SinkInstaller {
        private SecurityEventSinks.@Nullable RemoteOverride override;

        @Override
        public synchronized void install(String url, String token) {
            if (this.override == null) {
                this.override = SecurityEventSinks.installManagedRemote(url, token);
            } else {
                this.override.replace(url, token);
            }
        }

        @Override
        public synchronized void uninstall() {
            if (this.override != null) {
                this.override.close();
                this.override = null;
            }
            SecurityEventSinks.uninstallRemote();
        }
    }

    private static final class Cancelled extends RuntimeException {}
}
