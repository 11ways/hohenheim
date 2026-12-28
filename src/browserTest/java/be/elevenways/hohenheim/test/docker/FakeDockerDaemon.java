package be.elevenways.hohenheim.test.docker;

import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.DockerStreamConnection;
import be.elevenways.hohenheim.server.docker.DockerStreamTransport;
import be.elevenways.hohenheim.server.docker.DockerTransport;
import be.elevenways.hohenheim.server.docker.GatewayRole;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.WorkspaceKind;
import be.elevenways.hohenheim.server.runtime.ConsoleStreamSupport;
import be.elevenways.hohenheim.server.runtime.FileStagingSupport;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.FolderFirstUseSupport;
import be.elevenways.hohenheim.server.runtime.GuestCardOutcome;
import be.elevenways.hohenheim.server.runtime.ImageIdentity;
import be.elevenways.hohenheim.server.runtime.ImageIdentitySupport;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.runtime.LinkNetworkSupport;
import be.elevenways.hohenheim.server.runtime.MemoryPressureSupport;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.runtime.NetworkPosture;
import be.elevenways.hohenheim.server.runtime.PreDeploySupport;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.test.instance.FakeNativeDaemons;
import be.elevenways.hohenheim.test.instance.ForwardingKindHandler;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.runtime.CreatedBindingSupport;
import be.elevenways.hohenheim.server.runtime.HostProcesses;
import be.elevenways.hohenheim.server.runtime.ProgramIdentitySupport;
import be.elevenways.hohenheim.server.runtime.VolumeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.WorkloadAttribution;
import be.elevenways.hohenheim.server.runtime.WorkloadLiveness;
import be.elevenways.hohenheim.server.runtime.SignalSupport;
import be.elevenways.hohenheim.server.sandbox.Sandboxes;
import be.elevenways.hohenheim.server.util.ArchiveTree;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.server.util.StreamRead;
import be.elevenways.hohenheim.server.vpn.VpnWayInKind;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.net.IpRanges;
import com.sun.net.httpserver.HttpServer;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;
import java.util.function.Consumer;

/**
 * The hermetic Docker daemon of the site tier: ONE in-memory container/volume/image store
 * with TWO faces onto the same state -- an {@link InstanceRuntime} the release kind deploys
 * through, and a {@link DockerTransport} every {@code new DockerClient()} in the release
 * engine speaks raw HTTP/1.1 to. The two faces must agree, because the product itself
 * reads BOTH: a release deploys through the runtime and the fast-reuse lane
 * ({@code ApplicationReleases.reusableStatus}) inspects the daemon directly.
 *
 * AIDEV-NOTE: this is the FakeIncusTransport doctrine applied to the docker lane, and it
 * generalizes FakeNativeDaemons rather than duplicating it: FakeNativeDaemons fakes a
 * whole KIND of its own (nothing production-shaped points at it), while an application release is
 * always a {@code hohenheim:release}, so the fake has to stand in for that kind's
 * runtime instead -- {@link #install()} re-registers the real kind's identifier with a
 * handler that differs in {@code runtimeFor} alone. An unhandled HTTP path throws loudly
 * rather than answering success: a gap here must fail the test, never hide in a default.
 *
 * EVERY FAKE MUST BE ABLE TO SAY NO. The failures this can produce, each one a real
 * product path: an unhealthy candidate ({@link #answerWithForNextWorkload}), a container
 * the daemon reports RUNNING while its workload is dead ({@link #reportWorkloadDead},
 * which is the daemon's {@code OOMKilled} the reuse lane refuses to reuse), a create
 * that refuses a foreign workload under our handle, a stop the daemon will not
 * settle ({@link #refuseStopOf}, the drain's stop-failure branch) and an exec the engine
 * refuses ({@link #refuseNextExec}) or answers slowly ({@link #duringNextExec}), a streamed exec (a database dump)
 * included.
 *
 * AIDEV-NOTE: the stop-failure knob was DECLINED when this fake was written -- "a knob no
 * test uses is scaffolding" -- and it arrives now WITH the journey that consumes it
 * ({@code aSupersededReleaseWhoseStopFailsNeverTakesTheNewReleaseDownWithIt}). The rule
 * did not change: a fake capability and its first consumer land together or not at all.
 *
 * A container's FILES are a {@link FakeContainerFiles} per handle ({@link #filesOf}), which the runtime face reaches
 * through the REAL driver's archive lane, so what staging sends lands by path with its owner and mode; a container's
 * CONSOLE streams where {@link #streamConsoles} asks it, a line answered as {@link #answerOnConsole} scripts it.
 * What a volume an image declares holds (an anonymous or a kept one) is the volume's: the container sees it where it
 * mounts it, and a removal that takes the volume takes it ({@link #madeBeforeKeptVolumes}, the carry of a remake).
 *
 * What it deliberately does NOT model, so nothing reads its green as total coverage: a
 * running container's real port binding is a real {@link HttpServer} on loopback (so the
 * engine's health probe is a genuine HTTP round trip), but there is no image, no cgroup,
 * no network namespace and no nftables. Its networks are a store of their own (create, list,
 * inspect, remove, with the daemon's pool and overlap refusals) that the runtime face never
 * joins; ApplicationReleaseLiveTest remains the proof of a release on a real network, along
 * with "zero dropped requests through a real proxy".
 */
public final class FakeDockerDaemon implements DockerTransport, DockerStreamTransport {

    /** One fake container; its published port is a REAL loopback listener. */
    static final class Workload {
        final @NonNull String name;
        final @NonNull Map<String, String> labels;
        final @NonNull String image;
        final int containerPort;
        /** The environment the create handed the container. */
        @NonNull Map<String, String> env = Map.of();
        /** The host directories the create bound into the container, host path to container path. */
        @NonNull Map<String, String> binds = Map.of();
        /** The RAM-backed mounts the create asked for, container path to size in bytes. */
        @NonNull Map<String, Long> tmpfs = Map.of();
        /** What the create bound and added, as the real driver derives it (DockerInstanceRuntime.ownedBinds). */
        DockerInstanceRuntime.@NonNull OwnedBinds owned = new DockerInstanceRuntime.OwnedBinds(Set.of(), Set.of());
        /** The user the create ran it as, as the daemon's {@code User} spells it; null for the image's own. */
        @Nullable String user;
        /** Whether it was made as a network's way out, as the hardening policy decides it (GatewayRole.holds). */
        boolean inRole;
        /** The device files and their groups the create gave, as the real driver derives them. */
        @NonNull List<String> devices = List.of();
        @NonNull Set<String> deviceGroups = Set.of();
        /** The HostConfig limits the create gave, as ResourceLimits stamps them. */
        @NonNull Map<String, Object> limits = Map.of();
        boolean running;
        int hostPort;
        /** The host port the spec asked for (a pre-allocated or remembered number), 0 for the kernel's pick. */
        int requestedPort;
        @Nullable HttpServer responder;
        /** Whether it runs until it is stopped (a workload's own container), not a one-shot whose start runs it once. */
        boolean longRunning;

        Workload(@NonNull String name, @NonNull Map<String, String> labels,
                 @NonNull String image, int containerPort) {
            this.name = name;
            this.labels = labels;
            this.image = image;
            this.containerPort = containerPort;
        }
    }

    private final Map<String, Workload> workloads = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> volumes = new LinkedHashMap<>();
    /** container -> the networks of one's own it is on -> its address there. */
    private final Map<String, Map<String, String>> ownCards = new ConcurrentHashMap<>();
    /** Why the next cards given are refused, one each. */
    private final Queue<String> cardRefusals = new ConcurrentLinkedQueue<>();
    /** image reference -> the container paths it declares as volumes; see {@link #declaresVolumes}. */
    private final Map<String, List<String>> imageVolumes = new ConcurrentHashMap<>();
    /** volume name -> the driver options its create sent. */
    private final Map<String, Map<String, String>> volumeOptions = new ConcurrentHashMap<>();
    /** Every anonymous volume a container's create made, in order. */
    private final Set<String> anonymous = new LinkedHashSet<>();
    /** container handle -> the anonymous volumes its create made. */
    private final Map<String, Set<String>> anonymousOf = new LinkedHashMap<>();
    /** container handle -> container path -> the volume (anonymous, kept or a carrier's) mounted there. */
    private final Map<String, Map<String, String>> volumeMounts = new LinkedHashMap<>();
    /** volume -> what it holds while no container mounts it ({@link FakeContainerFiles#takeUnder}). */
    private final Map<String, Map<String, FakeContainerFiles.Node>> volumeFiles = new LinkedHashMap<>();
    /** Whether the next archive read any container is asked for is refused by the daemon. */
    private volatile boolean refuseNextArchiveRead;
    /** Whether the daemon answers its socket at all; false is a stopped Docker, every call refused. */
    private volatile boolean answering = true;
    private final Set<String> images = new LinkedHashSet<>();

    /** What each committed image held at /home/site/app.jar, by the reference it was committed under. */
    private final Map<String, String> committed = new ConcurrentHashMap<>();

    /** The link networks the runtime face holds; see {@link FakeReleaseRuntime#ensureLinkNetwork}. */
    private final Set<String> linkNetworks = new LinkedHashSet<>();

    /** link network -> the container handles joined to it; a recreate leaves every one of them. */
    private final Map<String, Set<String>> linkMembers = new LinkedHashMap<>();

    /** link network -> container handle -> the names it answers to there, as its connect declared them. */
    private final Map<String, Map<String, List<String>>> linkAliases = new LinkedHashMap<>();

    /** Every daemon-facing act in order; the assertable half of "what actually happened". */
    private final List<String> calls = Collections.synchronizedList(new ArrayList<>());

    /** handle -> the HTTP status its loopback responder answers (200 unless scripted). */
    private final Map<String, Integer> health = new LinkedHashMap<>();

    /** handles whose container reports RUNNING while the workload inside it is dead. */
    private final Set<String> workloadDead = new LinkedHashSet<>();

    /** Handles whose container its restart policy restarts in a loop: running between its exits, serving nothing. */
    private final Set<String> restarting = new LinkedHashSet<>();

    /** Handles whose stop the daemon refuses; see {@link #refuseStopOf}. */
    private final Set<String> stopFails = new LinkedHashSet<>();
    /** Handles whose removal the daemon refuses; see {@link #refuseRemovalOf}. */
    private final Set<String> removalFails = ConcurrentHashMap.newKeySet();
    /** Volumes whose removal the daemon refuses as in use; see {@link #refuseVolumeRemovalOf}. */
    private final Set<String> volumeRemovalFails = ConcurrentHashMap.newKeySet();
    /** Device files the host lacks, which a create naming one is refused for; see {@link #lacksDevice}. */
    private final Set<String> missingDevices = ConcurrentHashMap.newKeySet();
    /** Per container, the port a dead predecessor of its handle still holds (killWorkloadHoldingItsPort). */
    private final Map<String, HttpServer> lingering = new ConcurrentHashMap<>();
    /** Per container, the daemon's refusal of its next start through the API: a host port it cannot bind. */
    private final Map<String, String> portTaken = new ConcurrentHashMap<>();

    /** Consumed by the next create: the status that workload's responder will answer. */
    private @Nullable Integer nextHealth;

    /** Consumed by the next start: a writer that appears while the daemon is working. */
    private @Nullable Runnable duringNextStart;

    /** Consumed by the next create of the runtime face: thrown before anything is made, unchecked or as IO. */
    private volatile @Nullable Exception failNextCreate;
    /** Whether the next first use fails halfway through, its folder left holding what it laid in. */
    private volatile boolean failNextFill;

    /** image reference -> the words the daemon's pull of it is refused with (404); see {@link #refusePull}. */
    private final Map<String, String> refusedPulls = new ConcurrentHashMap<>();

    /**
     * owner record ({@code model#id}) -> the most containers its owner labels named at once, sampled after every
     * create and start of either face: the daemon's own count of "never two at once".
     */
    private final Map<String, Integer> peakOwned = new LinkedHashMap<>();

    /** network name -> its inspect payload, for every network a create made or a seed placed. */
    private final Map<String, Map<String, Object>> networks = new LinkedHashMap<>();

    /** How many more networks the daemon's own address pools hand out; see {@link #limitPoolPicks}. */
    private int poolPicksLeft = Integer.MAX_VALUE;

    /** How many networks the daemon's own pools handed out, which numbers the next one's block. */
    private int poolPicks;

    /** One exec the daemon ran inside a container: the container, the command and its environment. */
    public record Exec(@NonNull String handle, @NonNull List<String> command, @NonNull List<String> env) {
    }

    /** What an exec answers: its exit code and the text on each stream. */
    private record ExecAnswer(int exitCode, @NonNull String stdout, @NonNull String stderr) {
    }

    /** Every exec that was started, in order; written from whichever thread drives the engine. */
    private final List<Exec> execs = Collections.synchronizedList(new ArrayList<>());

    /** exec id -> the exec created under it and not yet started. */
    private final Map<String, Exec> createdExecs = new ConcurrentHashMap<>();

    /** exec id -> the exit code its start recorded. */
    private final Map<String, Integer> execExits = new ConcurrentHashMap<>();

    /** Numbers the exec ids. */
    private final AtomicInteger execIds = new AtomicInteger();

    /** The commands whose exec never ends on its own; see {@link #hangCommand}. */
    private final Set<List<String>> hangingCommands = ConcurrentHashMap.newKeySet();

    /** The execs of such a command, which the daemon reads as running. */
    private final Set<String> runningExecs = ConcurrentHashMap.newKeySet();

    /** Name prefixes of containers that run until stopped; see {@link #keepsRunningWhenNamed}. */
    private final Set<String> keptRunning = ConcurrentHashMap.newKeySet();

    /** Consumed by the next exec start: the answer it gives instead of success. */
    private volatile @Nullable ExecAnswer nextExecAnswer;

    /** Consumed by the next exec start: run once the engine took the command, before the daemon answers. */
    private volatile @Nullable Runnable duringNextExec;

    /** What an exec of one command answers until the test says otherwise; the latest that matches wins. */
    private record CommandAnswer(@Nullable String handle, @NonNull List<String> command, @NonNull ExecAnswer answer) {
    }

    /** Every standing command answer, in the order they were given. */
    private final List<CommandAnswer> commandAnswers = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** What one exec read on its stdin: the container, the command and every byte it was handed. */
    public record Stdin(@NonNull String handle, @NonNull List<String> command, byte @NonNull [] bytes) {
    }

    /** Every stdin an exec was handed, in the order the execs ended. */
    private final List<Stdin> stdins = Collections.synchronizedList(new ArrayList<>());

    /** A one-shot (a container created through the daemon API, not the runtime face): what its start answers. */
    private record OneShotAnswer(int exitCode, @NonNull String output, boolean hangs, boolean awaited) {
    }

    /** Consumed by the next container the daemon API starts; unscripted, a one-shot exits 0 and prints nothing. */
    private @Nullable OneShotAnswer nextOneShot;

    /** name -> the create body the daemon API received, as parsed JSON. */
    private final Map<String, Map<String, Object>> createBodies = new LinkedHashMap<>();

    /** network -> container -> the endpoint its connect asked for, as parsed JSON. */
    private final Map<String, Map<String, Map<String, Object>>> connectBodies = new LinkedHashMap<>();

    /** name -> the exit code a finished one-shot reports. */
    private final Map<String, Integer> exitCodes = new LinkedHashMap<>();

    /** name -> what a one-shot printed. */
    private final Map<String, String> outputs = new LinkedHashMap<>();

    /** one-shots that never end by themselves; each inspect of one moves the clock past any time limit. */
    private final Set<String> hanging = new LinkedHashSet<>();

    /** one-shot -> the exit code it ends with once its end is waited for; see {@link #awaitNextOneShot}. */
    private final Map<String, Integer> awaited = new LinkedHashMap<>();

    /** handle -> what the workload printed, read back by a daemon keeping console logs ({@link #keepConsoleLogs}). */
    private final Map<String, String> consoleLogs = new ConcurrentHashMap<>();

    /** Whether the runtime face reads a workload's printed log back; see {@link #keepConsoleLogs}. */
    private volatile boolean keepsConsoleLogs;

    /** Whether the runtime face streams a workload's console; see {@link #streamConsoles}. */
    private volatile boolean streamsConsoles;

    /** handle -> per line, what its console prints after it; kept across the streams opened on it. */
    private final Map<String, Map<String, String>> consoleAnswers = new ConcurrentHashMap<>();

    /** handle -> the console stream the runtime face last opened on it. */
    private final Map<String, FakeNativeDaemons.ScriptedStream> consoles = new ConcurrentHashMap<>();

    /**
     * handle -> the container's files: what was staged and written into it, by path, with owner and mode, behind the
     * archive API the real driver speaks. Kept across a recreate under the handle, as its volumes' files are.
     */
    private final Map<String, FakeContainerFiles> files = new ConcurrentHashMap<>();

    /** Handles whose daemon does not answer: {@code status} says UNREACHABLE, never ABSENT. */
    private final Set<String> unreachable = ConcurrentHashMap.newKeySet();

    // -- scripting ------------------------------------------------------------

    /**
     * The status the NEXT workload created answers with. A release engine mints its own
     * candidate row, so the handle to script does not exist yet when the test decides the
     * candidate must be unhealthy -- this is the only honest way to say it in advance.
     */
    public void answerWithForNextWorkload(int httpStatus) {
        this.nextHealth = httpStatus;
    }

    /**
     * Run {@code work} INSIDE the next start, on the caller's thread and inside its
     * datasource scope: the only honest way to place a rival writer in the middle of an
     * operation, where a real one lands while the daemon spends its minutes.
     */
    public void duringNextStart(@NonNull Runnable work) {
        this.duringNextStart = work;
    }

    /**
     * The NEXT create of the runtime face throws {@code death} before it makes anything. An unchecked one is a
     * controller that dies inside a deploy, which no catch of the deploy stamps (a killed process stamps nothing); an
     * IOException is the daemon or the client refusing the create, as a failure the real driver raised.
     */
    public void failNextCreate(@NonNull Exception death) {
        if (!(death instanceof RuntimeException) && !(death instanceof IOException)) {
            throw new IllegalArgumentException("a create fails unchecked or with an IOException, not " + death);
        }
        this.failNextCreate = death;
    }

    /**
     * The NEXT first use of a folder fails after its first file, and its folder cannot be emptied again: the
     * half-filled folder a real host is left with when the copy and the emptying both fail.
     */
    public void failNextFillHalfway() {
        this.failNextFill = true;
    }

    /** The daemon refuses every pull of {@code reference} ({@code repo:tag}) with a 404 in these words. */
    public void refusePull(@NonNull String reference, @NonNull String message) {
        this.refusedPulls.put(reference, message);
    }

    /**
     * The container under {@code handle} is removed outside Hohenheim (an operator's {@code docker rm}): gone from the
     * daemon with nothing in the control plane told.
     */
    public void removeOutside(@NonNull String handle) {
        Workload workload = this.workloads.remove(handle);
        if (workload == null) {
            throw new IllegalStateException("no workload " + handle);
        }
        unbind(workload);
        // Its log goes with it, as a removed container's does at a real daemon.
        this.consoleLogs.remove(handle);
        leaveLinkNetworks(handle);
        this.calls.add("removed-outside:" + handle);
    }

    /**
     * The most containers this instance record ever owned at once on this daemon, sampled after every create and
     * start; 0 when it never had one.
     */
    public synchronized int peakContainersOf(int instanceId) {
        return this.peakOwned.getOrDefault(InstanceModel.MODEL_ID + "#" + instanceId, 0);
    }

    /** Samples {@link #peakOwned} from the workloads held now. */
    private synchronized void samplePeaks() {
        Map<String, Integer> owned = new LinkedHashMap<>();
        for (Workload workload : List.copyOf(this.workloads.values())) {
            OwnerLabels.Owner owner = OwnerLabels.parse(workload.labels);
            if (owner != null) {
                owned.merge(owner.model() + "#" + owner.id(), 1, Integer::sum);
            }
        }
        owned.forEach((key, count) -> this.peakOwned.merge(key, count, Math::max));
    }

    /** The NEXT one-shot the daemon API starts exits with this code after printing {@code output}. */
    public void answerNextOneShot(int exitCode, @NonNull String output) {
        this.nextOneShot = new OneShotAnswer(exitCode, output, false, false);
    }

    /**
     * The NEXT one-shot the daemon API starts runs at every look and ends, with this code after printing {@code
     * output}, only when its end is waited for through the daemon.
     */
    public void awaitNextOneShot(int exitCode, @NonNull String output) {
        this.nextOneShot = new OneShotAnswer(exitCode, output, false, true);
    }

    /**
     * The NEXT one-shot the daemon API starts never ends by itself and prints {@code output}; each inspect of it moves
     * the clock offset forward 31 minutes, past any one-shot time limit, so a waiter's deadline passes with no real
     * wait. The caller restores the offset.
     */
    public void hangNextOneShot(@NonNull String output) {
        this.nextOneShot = new OneShotAnswer(0, output, true, false);
    }

    /**
     * Let the runtime face read a workload's printed log back, the daemon's own log read behind an app's log tail.
     *
     * AIDEV-NOTE: opt-in, because a runtime with a console face opens a console session at every deploy whose app
     * asks one (a readiness line, a stop command, the restart crash policy); this one keeps a log and streams no
     * console, so its consumer's app declares none of the three.
     */
    public void keepConsoleLogs() {
        this.keepsConsoleLogs = true;
    }

    /**
     * Let the runtime face stream a workload's console: stdin delivered, each line recorded, and what a line is
     * scripted to print ({@link #answerOnConsole}) printed after it. Implies {@link #keepConsoleLogs}.
     *
     * AIDEV-NOTE: opt-in for the reason {@link #keepConsoleLogs} gives: a console face opens a session at every
     * deploy whose app asks one.
     */
    public void streamConsoles() {
        this.keepsConsoleLogs = true;
        this.streamsConsoles = true;
    }

    /**
     * The workload's console prints {@code printed} after {@code line} (empty for nothing) and is then quiet, so a
     * typed line's reader is answered at once ({@link FakeNativeDaemons.ScriptedStream}); {@link #close} puts the
     * moved clock back.
     *
     * @param printed what the console prints, ending in a line break as a server's lines do
     */
    public void answerOnConsole(@NonNull String handle, @NonNull String line, @NonNull String printed) {
        this.consoleAnswers.computeIfAbsent(handle, key -> new ConcurrentHashMap<>()).put(line.strip(), printed);
    }

    /** @return the console stream the runtime face last opened on the workload, null when it opened none */
    public FakeNativeDaemons.@Nullable ScriptedStream consoleOf(@NonNull String handle) {
        return this.consoles.get(handle);
    }

    /**
     * @return the files of the container under this handle, made empty (a root folder) on first use; it runs as the
     *         user its image runs as ({@link #runsAs})
     */
    public @NonNull FakeContainerFiles filesOf(@NonNull String handle) {
        return this.files.computeIfAbsent(handle, key -> {
            Workload workload = this.workloads.get(key);
            return new FakeContainerFiles(key, workload == null ? Map.of() : workload.labels).runsAs(() -> {
                Workload running = this.workloads.get(key);
                return running == null ? "0:0" : running.user == null ? this.userOf(running.image)
                    : running.user.contains(":") ? running.user : running.user + ":0";
            });
        });
    }

    /** The daemon under this handle stops answering: its status reads UNREACHABLE until {@link #answers}. */
    public void unreachable(@NonNull String handle) {
        this.unreachable.add(handle);
    }

    /** The container under this handle reads as made otherwise than its spec declares (a group it was not given). */
    public void drift(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        workload.owned = new DockerInstanceRuntime.OwnedBinds(workload.owned.binds(), Set.of("drifted-group"));
    }

    /** The daemon under this handle answers again. */
    public void answers(@NonNull String handle) {
        this.unreachable.remove(handle);
    }

    /** The workload under {@code handle} prints {@code text}: its log read answers it from then on. */
    public void print(@NonNull String handle, @NonNull String text) {
        this.consoleLogs.merge(handle, text, String::concat);
    }

    /** The create body the daemon API received for this container name; null when none was created. */
    public @Nullable Map<String, Object> createBodyOf(@NonNull String name) {
        return this.createBodies.get(name);
    }

    /** The endpoint a connect of this container to this network asked for; null when none was asked. */
    public synchronized @Nullable Map<String, Object> connectedEndpointOf(@NonNull String network,
                                                                         @NonNull String container) {
        return this.connectBodies.getOrDefault(network, Map.of()).get(container);
    }

    /**
     * The production driver over this daemon's API face in the shared bridge posture: its create body is the real one
     * ({@link #createBodyOf}), the network policy left out, which this fake does not model.
     */
    public @NonNull DockerInstanceRuntime sharedBridgeDriver() {
        return new DockerInstanceRuntime(new DockerClient(this), new WorkloadNetworkPolicy((args, stdin) -> {
            throw new AssertionError("nft must never run for a shared-bridge workload");
        }, () -> true), NetworkPosture.SHARED_BRIDGE, Egress.OPEN);
    }

    /** @return the address a container holds on each network of one's own it is on, by the network's Docker name */
    public @NonNull Map<String, String> cardsOf(@NonNull String handle) {
        return Map.copyOf(this.ownCards.getOrDefault(handle, Map.of()));
    }

    /** The daemon refuses the next card a container is given, once per call, in these words. */
    public void refuseNextCard(@NonNull String reason) {
        this.cardRefusals.add(reason);
    }

    /**
     * Place a container under this name with these owner labels, as a crash left a one-shot behind; created through
     * the daemon API's bookkeeping, so a destroy's sweep can find it.
     */
    public void seedContainer(@NonNull String name, @NonNull Map<String, String> labels) {
        this.workloads.put(name, new Workload(name, Map.copyOf(labels), "fake", 0));
    }

    /**
     * Place a stopped container of that image under this name with these owner labels, as an older Hohenheim's deployer
     * left it: each path given gets that named volume, and each other path the image declares a volume at an anonymous
     * one, which holds what is written there ({@link #filesOf}).
     */
    public synchronized void seedContainer(@NonNull String name, @NonNull Map<String, String> labels,
                                           @NonNull String image, @NonNull Map<String, String> volumeByPath) {
        this.workloads.put(name, new Workload(name, Map.copyOf(labels), image, 0));
        volumeByPath.forEach((path, volume) -> {
            this.volumes.putIfAbsent(volume, Map.of());
            mountVolume(name, path, volume);
        });
        makeAnonymous(name, image, volumeByPath.keySet());
    }

    /** Report this workload as RUNNING with a dead process inside (the OOM-kill shape). */
    public void reportWorkloadDead(@NonNull String handle) {
        this.workloadDead.add(handle);
    }

    /** Report this workload as RUNNING while its daemon restarts it in a loop (Docker's State.Restarting). */
    public void reportRestarting(@NonNull String handle) {
        this.restarting.add(handle);
    }

    /**
     * Refuse every stop of this handle, on BOTH faces: the workload keeps running and the
     * caller gets the daemon's refusal. The real shape is a container the engine cannot
     * settle (a wedged runtime, a busy device); the release that just took traffic must
     * survive it.
     */
    public void refuseStopOf(@NonNull String handle) {
        this.stopFails.add(handle);
    }

    /** The host lacks this device file: a create given it is refused in the daemon's words, as Docker 28.3 says. */
    public void lacksDevice(@NonNull String path) {
        this.missingDevices.add(path);
    }

    /** Let this handle be stopped again; the refusal is per-daemon and must not leak. */
    public void allowStopOf(@NonNull String handle) {
        this.stopFails.remove(handle);
    }

    /** Refuse every removal of this handle, as a daemon that cannot settle the container answers, until allowed. */
    public void refuseRemovalOf(@NonNull String handle) {
        this.removalFails.add(handle);
    }

    /** Let this handle be removed again. */
    public void allowRemovalOf(@NonNull String handle) {
        this.removalFails.remove(handle);
    }

    /** Refuse every removal of this volume on BOTH faces, as a daemon answers for one a container still mounts. */
    public void refuseVolumeRemovalOf(@NonNull String volume) {
        this.volumeRemovalFails.add(volume);
    }

    /** Let this volume be removed again. */
    public void allowVolumeRemovalOf(@NonNull String volume) {
        this.volumeRemovalFails.remove(volume);
    }

    /**
     * The workload's process EXITS with nobody watching: the container is down and its
     * published port is unbound, and no control-plane path was told.
     *
     * AIDEV-NOTE: deliberately not the runtime's {@code stop}, which is what an operator
     * stop calls and therefore what releases the port claims and stamps the record. This is
     * the crash the status reconciler exists for -- the record still says running, the
     * ledger still holds an OBSERVED claim, and only a daemon question can tell.
     */
    public void killWorkload(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        if (workload == null) {
            throw new IllegalStateException("no workload " + handle);
        }
        unbind(workload);
        workload.running = false;
        this.calls.add("killed:" + handle);
    }

    /**
     * The workload's process EXITS as {@link #killWorkload} has it, but the daemon keeps its published port bound for a
     * moment after it said so, as Docker does while it tears the dead container's endpoint down: the next start that
     * asks for that port is refused as the daemon refuses it ("address already in use"), and the port is let go once
     * that refusal was answered. Found on Feeny 2026-12-05, where a crash restart lost to its own dead container.
     */
    public void killWorkloadHoldingItsPort(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        if (workload == null) {
            throw new IllegalStateException("no workload " + handle);
        }
        HttpServer held = workload.responder;
        workload.responder = null;
        if (held != null) {
            this.lingering.put(handle, held);
        }
        workload.running = false;
        this.calls.add("killed:" + handle);
    }

    /** Every recorded act against ONE handle, in order: the workload's whole life. */
    public @NonNull List<String> callsFor(@NonNull String handle) {
        List<String> mine = new ArrayList<>();
        for (String call : List.copyOf(this.calls)) {
            if (call.endsWith(":" + handle)) {
                mine.add(call);
            }
        }
        return mine;
    }

    /** @return the text a commit found at /home/site/app.jar of the image it made under {@code reference}, or null */
    public @Nullable String committedApp(@NonNull String reference) {
        return this.committed.get(reference);
    }

    /** @return whether the daemon holds an image under this reference */
    public boolean hasImage(@NonNull String reference) {
        return this.images.contains(reference);
    }

    /** Every recorded act, in order. */
    public @NonNull List<String> calls() {
        return List.copyOf(this.calls);
    }

    /** How many times one exact recorded act happened. */
    public int callCount(@NonNull String call) {
        int count = 0;
        for (String recorded : List.copyOf(this.calls)) {
            if (recorded.equals(call)) {
                count++;
            }
        }
        return count;
    }

    /**
     * Place a named volume with the given labels, as a controller (or an older build, or a
     * colliding stack) left it; what a purge must tell apart by those labels.
     */
    public void seedVolume(@NonNull String name, @NonNull Map<String, String> labels) {
        this.volumes.put(name, Map.copyOf(labels));
    }

    /** Lays one file in a volume no container mounts, as what an earlier life of the app left there. */
    public synchronized void seedVolumeFile(@NonNull String volume, @NonNull String below, @NonNull String text) {
        Map<String, FakeContainerFiles.Node> held = this.volumeFiles.computeIfAbsent(volume, name -> new TreeMap<>());
        held.putIfAbsent("", new FakeContainerFiles.Node(FakeContainerFiles.Kind.DIRECTORY, new byte[0], "", 0755));
        held.put(below, new FakeContainerFiles.Node(FakeContainerFiles.Kind.FILE,
            text.getBytes(StandardCharsets.UTF_8), "", 0644));
    }

    /**
     * @param below a file's path inside the volume, {@code /} first
     * @return the text of that file in what the volume holds, wherever it is mounted or kept; null when it holds none
     */
    public synchronized @Nullable String volumeText(@NonNull String volume, @NonNull String below) {
        FakeContainerFiles.Node node = this.volumes.containsKey(volume) ? this.viewOf(volume).get(below) : null;
        return node == null ? null : new String(node.content, StandardCharsets.UTF_8);
    }

    /** Whether the daemon still holds a volume under this name. */
    public boolean hasVolume(@NonNull String name) {
        return this.volumes.containsKey(name);
    }

    /** @return the driver options a volume's create sent, empty when it sent none or there is no such volume */
    public @NonNull Map<String, String> volumeOptionsOf(@NonNull String name) {
        return this.volumeOptions.getOrDefault(name, Map.of());
    }

    /**
     * The image declares these container paths as its own volumes (a Dockerfile's VOLUME): a container made from it
     * gets an anonymous volume for each its mounts do not cover, which the daemon removes with the container only when
     * the removal asks it to ({@code v=true}), as a real daemon does.
     */
    public void declaresVolumes(@NonNull String image, @NonNull String... paths) {
        this.imageVolumes.put(image, List.of(paths));
    }

    /** @return the anonymous volumes the daemon still holds, whichever container made them */
    public synchronized @NonNull Set<String> anonymousVolumes() {
        Set<String> held = new LinkedHashSet<>(this.anonymous);
        held.retainAll(this.volumes.keySet());
        return held;
    }

    /** @return the anonymous volumes the container under the handle made, and the daemon still holds */
    public synchronized @NonNull Set<String> anonymousVolumesOf(@NonNull String handle) {
        Set<String> held = new LinkedHashSet<>(this.anonymousOf.getOrDefault(handle, Set.of()));
        held.retainAll(this.volumes.keySet());
        return held;
    }

    /** Makes the anonymous volumes a new container of the image gets for its declared paths no mount covers. */
    private synchronized void makeAnonymous(@NonNull String handle, @NonNull String image,
                                            @NonNull Collection<String> covered) {
        for (String path : this.imageVolumes.getOrDefault(image, List.of())) {
            if (covered.contains(path)) continue;
            String name = String.format("%064x", this.anonymous.size() + 1);
            this.volumes.put(name, Map.of("com.docker.volume.anonymous", ""));
            this.anonymous.add(name);
            this.anonymousOf.computeIfAbsent(handle, key -> new LinkedHashSet<>()).add(name);
            mountVolume(handle, path, name);
        }
    }

    /** A removed container's anonymous volumes go with it when the removal asks ({@code v=true}), else they stay. */
    private synchronized void forgetContainer(@NonNull String handle, boolean withVolumes) {
        Set<String> made = this.anonymousOf.remove(handle);
        if (withVolumes && made != null) {
            made.forEach(this.volumes::remove);
        }
    }

    /**
     * The volume is mounted at the path of the container: what it holds is what the container sees there. A volume
     * another container mounts still (a remake's carrier beside the old container) shows what that one sees.
     */
    private synchronized void mountVolume(@NonNull String handle, @NonNull String path, @NonNull String volume) {
        Map<String, FakeContainerFiles.Node> held = this.volumeFiles.remove(volume);
        if (held == null) {
            held = this.viewOf(volume);
        }
        this.volumeMounts.computeIfAbsent(handle, key -> new LinkedHashMap<>()).put(path, volume);
        this.filesOf(handle).putUnder(path, held);
    }

    /** @return what the volume holds: kept while no container mounts it, else as the first container mounting it sees */
    private synchronized @NonNull Map<String, FakeContainerFiles.Node> viewOf(@NonNull String volume) {
        Map<String, FakeContainerFiles.Node> kept = this.volumeFiles.get(volume);
        if (kept != null) {
            return kept;
        }
        for (Map.Entry<String, Map<String, String>> mounting : this.volumeMounts.entrySet()) {
            for (Map.Entry<String, String> mount : mounting.getValue().entrySet()) {
                if (mount.getValue().equals(volume)) {
                    return this.filesOf(mounting.getKey()).copyUnder(mount.getKey());
                }
            }
        }
        return Map.of();
    }

    /** A removed container's volumes keep what it wrote there, unless they went with it; its files there go. */
    private synchronized void unmountVolumes(@NonNull String handle) {
        Map<String, String> mounted = this.volumeMounts.remove(handle);
        if (mounted == null) {
            return;
        }
        mounted.forEach((path, volume) -> {
            Map<String, FakeContainerFiles.Node> held = this.filesOf(handle).takeUnder(path);
            if (this.volumes.containsKey(volume)) {
                this.volumeFiles.put(volume, held);
            }
        });
    }

    /**
     * The container under the handle is as a Hohenheim before kept image volumes made it: each kept volume it mounts
     * is an anonymous one instead, holding what it held, and the kept one is not on the daemon.
     */
    public synchronized void madeBeforeKeptVolumes(@NonNull String handle) {
        Map<String, String> mounted = this.volumeMounts.get(handle);
        if (mounted == null) {
            return;
        }
        mounted.replaceAll((path, volume) -> {
            if (this.anonymous.contains(volume)) {
                return volume;
            }
            this.volumes.remove(volume);
            String anonymous = String.format("%064x", this.anonymous.size() + 1);
            this.volumes.put(anonymous, Map.of("com.docker.volume.anonymous", ""));
            this.anonymous.add(anonymous);
            this.anonymousOf.computeIfAbsent(handle, key -> new LinkedHashSet<>()).add(anonymous);
            return anonymous;
        });
    }

    /** The daemon refuses the next archive read of any container, as one whose disk failed under it does. */
    public void refuseNextArchiveRead() {
        this.refuseNextArchiveRead = true;
    }

    /** What the Docker data disk has free, as a remake's carry reads it; plenty unless a journey says otherwise. */
    private volatile long dockerRoom = Long.MAX_VALUE / 2;

    /** The Docker data disk has this much free from now on ({@link #dockerRoom}). */
    public void dockerRoomIs(long bytes) {
        this.dockerRoom = bytes;
    }

    /** The daemon stops answering its socket (false), as a stopped Docker does, or answers again (true). */
    public void answering(boolean answers) {
        this.answering = answers;
    }

    /** The next archive read any container is asked for ends after this many bytes of its tar, as a cut stream does. */
    private volatile long shortenNextArchiveRead = -1;

    /** The next archive read ends short ({@link #shortenNextArchiveRead}). */
    public void shortenNextArchiveRead(long bytes) {
        this.shortenNextArchiveRead = bytes;
    }

    /** Whether the next copy a carrier lands holds one file's content altered, its size kept. */
    private volatile boolean alterNextCarry;

    /**
     * The next archive upload into a carrier ({@code <handle>-carry}) lands with the first file that holds anything
     * altered in one byte, its size, owner and mode as sent: a copy only a check of what the files hold tells from the
     * original.
     */
    public void alterNextCarry() {
        this.alterNextCarry = true;
    }

    /** The container under this handle runs, as its own life started it; a start of it runs it again. */
    public synchronized void runs(@NonNull String handle) {
        Workload workload = Objects.requireNonNull(this.workloads.get(handle), handle);
        workload.running = true;
        workload.longRunning = true;
    }

    /** One file an image ships, by its path in the image. */
    private record Shipped(@NonNull String path, @NonNull String text, @NonNull String owner, int mode) {
    }

    /** image reference -> the files it ships; see {@link #ships}. */
    private final Map<String, List<Shipped>> shipped = new ConcurrentHashMap<>();

    /** handle -> the container paths its last create mounted named volumes at. */
    private final Map<String, Set<String>> namedMounts = new ConcurrentHashMap<>();

    /** The image ships this file ({@code owner} "uid:gid"): what a folder's first use lays in at its path. */
    public void ships(@NonNull String image, @NonNull String path, @NonNull String text, @NonNull String owner,
                      int mode) {
        this.shipped.computeIfAbsent(image, key -> new ArrayList<>()).add(new Shipped(path, text, owner, mode));
    }

    /** image reference -> the user ("uid:gid") its image runs as, where that is not root; see {@link #runsAs}. */
    private final Map<String, String> imageUsers = new ConcurrentHashMap<>();

    /** The image runs as {@code user} ("uid:gid") instead of root, as the Velocity proxy's image does; null: root. */
    public void runsAs(@NonNull String image, @Nullable String user) {
        if (user == null) {
            this.imageUsers.remove(image);
        } else {
            this.imageUsers.put(image, user);
        }
    }

    /** @return the user ("uid:gid") the image runs as, named by its reference or by its digest as a release names it */
    private @NonNull String userOf(@NonNull String image) {
        for (Map.Entry<String, String> each : this.imageUsers.entrySet()) {
            if (each.getKey().equals(image) || digestOf(each.getKey()).equals(image)) {
                return each.getValue();
            }
        }
        return "0:0";
    }

    /**
     * The daemon's default address pools hand out {@code count} more networks: a create past that which names no
     * subnet is refused as Docker refuses it, with HTTP 400 "all predefined address pools have been fully subnetted".
     */
    public synchronized void limitPoolPicks(int count) {
        this.poolPicksLeft = count;
    }

    /** Place a network some other tool made on the daemon, holding {@code subnet}. */
    public synchronized void seedNetwork(@NonNull String name, @NonNull String subnet) {
        this.networks.put(name, networkOf(name, Map.of(), subnet, null, false));
    }

    /** Place a network of {@code subnet} with its gateway and labels, as the daemon's own bridge or a release's is. */
    public synchronized void seedNetwork(@NonNull String name, @NonNull Map<String, String> labels,
                                         @NonNull String subnet, @NonNull String gateway) {
        this.networks.put(name, networkOf(name, labels, subnet, gateway, false));
    }

    /** @return the named network's IPv4 subnet, null when the daemon holds no such network */
    public synchronized @Nullable String subnetOf(@NonNull String name) {
        Map<String, Object> network = this.networks.get(name);
        return network == null ? null : String.valueOf(ipamOf(network).get("Subnet"));
    }

    /** @return the named network's gateway, null when the daemon holds no such network */
    public synchronized @Nullable String gatewayOf(@NonNull String name) {
        Map<String, Object> network = this.networks.get(name);
        return network == null ? null : String.valueOf(ipamOf(network).get("Gateway"));
    }

    /** Whether the daemon still holds a container under this handle. */
    public boolean exists(@NonNull String handle) {
        return this.workloads.containsKey(handle);
    }

    /** Whether the container under this handle is running. */
    public boolean isRunning(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        return workload != null && workload.running;
    }

    /** The environment the container under this handle was created with; empty for none. */
    public @NonNull Map<String, String> envOf(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        return workload == null ? Map.of() : workload.env;
    }

    /** The memory limit in bytes the container under this handle was created with, 0 for none. */
    public long memoryLimitOf(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        return workload != null && workload.limits.get("Memory") instanceof Number limit ? limit.longValue() : 0;
    }

    /** The host directories the container under this handle was created with, host path to its path inside. */
    public @NonNull Map<String, String> bindsOf(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        return workload == null ? Map.of() : workload.binds;
    }

    /** The RAM-backed mounts the container under this handle was created with, its path inside to size in bytes. */
    public @NonNull Map<String, Long> tmpfsOf(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        return workload == null ? Map.of() : workload.tmpfs;
    }

    /** The extra groups the container under this handle was created with, as its {@code GroupAdd} names them. */
    public @NonNull Set<String> groupsOf(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        return workload == null ? Set.of() : workload.owned.groups();
    }

    /** The device files the container under this handle was created with, as its {@code Devices} name them. */
    public @NonNull List<String> devicesOf(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        return workload == null ? List.of() : workload.devices;
    }

    /** The extra groups the container under this handle runs in for its device files, as its {@code GroupAdd}. */
    public @NonNull Set<String> deviceGroupsOf(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        return workload == null ? Set.of() : workload.deviceGroups;
    }

    /** The user the container under this handle was created to run as; null for its image's own user. */
    public @Nullable String runUserOf(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        return workload == null ? null : workload.user;
    }

    /**
     * The containers currently joined to one link network. A create REPLACES the container under its handle, and
     * the replacement is joined to nothing, exactly as a real daemon's fresh container sits on its own network only.
     */
    public @NonNull Set<String> linkMembersOf(@NonNull String linkHandle) {
        return Set.copyOf(this.linkMembers.getOrDefault(linkHandle, Set.of()));
    }

    /** The names a member answers to on one link network, as its connect declared them; none for a non-member. */
    public @NonNull List<String> aliasesOf(@NonNull String linkHandle, @NonNull String containerHandle) {
        return this.linkMembersOf(linkHandle).contains(containerHandle)
            ? List.copyOf(this.linkAliases.getOrDefault(linkHandle, Map.of()).getOrDefault(containerHandle, List.of()))
            : List.of();
    }

    /**
     * The names a container answered to on one link network when it joined, whether or not it is still a member: a
     * one-shot's, after it was removed.
     */
    public @NonNull List<String> aliasesJoinedWith(@NonNull String linkHandle, @NonNull String containerHandle) {
        return List.copyOf(this.linkAliases.getOrDefault(linkHandle, Map.of()).getOrDefault(containerHandle,
            List.of()));
    }

    /** A container disconnected from a link network outside Hohenheim (an operator's docker command, a daemon). */
    public void disconnectOutside(@NonNull String linkHandle, @NonNull String containerHandle) {
        this.linkMembers.getOrDefault(linkHandle, new LinkedHashSet<>()).remove(containerHandle);
    }

    /** The link networks one container is currently joined to. */
    public @NonNull Set<String> linkNetworksOf(@NonNull String containerHandle) {
        Set<String> joined = new LinkedHashSet<>();
        this.linkMembers.forEach((network, members) -> {
            if (members.contains(containerHandle)) {
                joined.add(network);
            }
        });
        return joined;
    }

    /**
     * Place a RUNNING container with no published port under this handle, as a controller's earlier deploy left it:
     * the engine an exec runs in when the test planted the engine's instance row without deploying it.
     */
    public void seedRunning(@NonNull String handle) {
        Workload workload = new Workload(handle, Map.of(), "fake", 0);
        workload.running = true;
        workload.longRunning = true;
        this.workloads.put(handle, workload);
    }

    /**
     * {@link #seedRunning(String)} for an instance record: its container labelled as the instance's, as its deploy
     * made it, so a staging or a file write reaches it as Hohenheim's own.
     *
     * @return the container's handle
     */
    public @NonNull String seedRunning(int instanceId) {
        return this.seedRunning(instanceId, 0, 0);
    }

    /**
     * {@link #seedRunning(int)} publishing {@code containerPort} on {@code hostPort}, as a deploy of the record's ports
     * at that time left it; nothing listens there. A container port of 0 publishes nothing. Started again after a stop,
     * the container publishes the same host port, as the daemon keeps a container's binding.
     *
     * @return the container's handle
     */
    public @NonNull String seedRunning(int instanceId, int containerPort, int hostPort) {
        String handle = handleOf(instanceId);
        Map<String, String> labels = Map.copyOf(OwnerLabels.of(InstanceModel.MODEL_ID, instanceId));
        Workload workload = new Workload(handle, labels, "fake", containerPort);
        workload.running = true;
        workload.longRunning = true;
        workload.hostPort = hostPort;
        workload.requestedPort = hostPort;
        this.workloads.put(handle, workload);
        this.filesOf(handle).relabel(labels);
        return handle;
    }

    /**
     * The container under this handle asks the daemon for no host port, as an older Hohenheim created it
     * ({@code "HostPort":""}): started again, it binds whatever port is free (R16 B1).
     */
    public void leaveHostPortToDaemon(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        if (workload == null) {
            throw new IllegalStateException("no workload " + handle);
        }
        workload.requestedPort = 0;
    }

    /** @return the host port the container under this handle is bound on now, 0 when it binds none */
    public int hostPortOf(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        return workload == null || !workload.running ? 0 : workload.hostPort;
    }

    /** @return the image the container under this handle was created from, null when there is none */
    public @Nullable String imageOf(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        return workload == null ? null : workload.image;
    }

    /** The container under this handle stops, as its operator's {@code docker stop} leaves it: still there. */
    public void stopOutside(@NonNull String handle) {
        Workload workload = this.workloads.get(handle);
        if (workload == null) {
            throw new IllegalStateException("no workload " + handle);
        }
        unbind(workload);
        workload.running = false;
        this.calls.add("stopped-outside:" + handle);
    }

    /** The NEXT exec exits with this code and writes {@code stderr}: the engine refusing the command. */
    public void refuseNextExec(int exitCode, @NonNull String stderr) {
        this.nextExecAnswer = new ExecAnswer(exitCode, "", stderr);
    }

    /** The NEXT exec exits zero and prints {@code stdout}: an engine answering a probe. */
    public void answerNextExec(@NonNull String stdout) {
        this.nextExecAnswer = new ExecAnswer(0, stdout, "");
    }

    /**
     * The NEXT exec runs {@code work} after it is recorded (the engine took the command) and before the daemon
     * answers, on the thread that started it: a slow engine another caller can race.
     */
    public void duringNextExec(@NonNull Runnable work) {
        this.duringNextExec = work;
    }

    /**
     * Every exec of exactly this command (in this container, or any when {@code handle} is null) answers so until
     * {@link #clearCommandAnswers}: an engine whose answer to one probe the test decides. A one-shot answer of
     * {@link #refuseNextExec} or {@link #answerNextExec} goes first.
     */
    public void answerCommand(@Nullable String handle, @NonNull List<String> command, int exitCode,
                              @NonNull String stdout, @NonNull String stderr) {
        this.commandAnswers.add(new CommandAnswer(handle, List.copyOf(command), new ExecAnswer(exitCode, stdout,
            stderr)));
    }

    /** Forgets every {@link #answerCommand}. */
    public void clearCommandAnswers() {
        this.commandAnswers.clear();
    }

    /** Every stdin a load exec was handed, in order. */
    public @NonNull List<Stdin> stdins() {
        synchronized (this.stdins) {
            return List.copyOf(this.stdins);
        }
    }

    private @Nullable ExecAnswer commandAnswerFor(@NonNull Exec exec) {
        for (int at = this.commandAnswers.size() - 1; at >= 0; at--) {
            CommandAnswer standing = this.commandAnswers.get(at);
            if ((standing.handle() == null || standing.handle().equals(exec.handle()))
                    && standing.command().equals(exec.command())) {
                return standing.answer();
            }
        }
        return null;
    }

    /** Every exec started inside one container, in order. */
    public @NonNull List<Exec> execsOn(@NonNull String handle) {
        List<Exec> mine = new ArrayList<>();
        synchronized (this.execs) {
            for (Exec exec : this.execs) {
                if (exec.handle().equals(handle)) {
                    mine.add(exec);
                }
            }
        }
        return mine;
    }

    /** Every exec of exactly this command writes what it is answered and then never ends until its reader closes it. */
    public void hangCommand(@NonNull List<String> command) {
        this.hangingCommands.add(List.copyOf(command));
    }

    /**
     * A container created through the Engine API under a name starting with {@code prefix} runs until it is stopped,
     * as one whose first process never ends (a task sandbox's keeper), instead of a one-shot.
     */
    public void keepsRunningWhenNamed(@NonNull String prefix) {
        this.keptRunning.add(prefix);
    }

    /** Release every real loopback listener this daemon opened. */
    public void close() {
        for (Workload workload : this.workloads.values()) {
            unbind(workload);
        }
        this.lingering.values().forEach(held -> held.stop(0));
        this.lingering.clear();
        this.workloads.clear();
        this.consoles.values().forEach(FakeNativeDaemons.ScriptedStream::close);
        FakeNativeDaemons.ScriptedStream.restoreClock();
    }

    // -- the runtime face -----------------------------------------------------

    /** The runtime the release kind deploys through while {@link #install()} is in force. */
    @NonNull InstanceRuntime runtime() {
        return this.keepsConsoleLogs ? new FakeLoggingRuntime() : new FakeReleaseRuntime();
    }

    private class FakeReleaseRuntime implements InstanceRuntime, LinkNetworkSupport, PreDeploySupport,
            ImageIdentitySupport, FileStagingSupport, InstanceFileSupport, VolumeSnapshotSupport,
            FolderFirstUseSupport, WorkloadAttribution, CreatedBindingSupport, SignalSupport, ProgramIdentitySupport,
            MemoryPressureSupport {

        /** A hang-up is a call the journey counts ({@code hangup:<handle>}); the workload keeps running. */
        @Override
        public void hangUp(@NonNull String handle, @NonNull Map<String, String> ownerLabels) throws IOException {
            require(handle);
            FakeDockerDaemon.this.calls.add("hangup:" + handle);
        }

        /**
         * Who the workload's programs run as, read by the production driver over this daemon: its first process's
         * number from the inspect, the tree under it from the local server's shell, as a real server's /proc.
         */
        @Override
        public @Nullable List<HostProcesses.Program> programs(@NonNull InstanceSpec spec) throws IOException {
            return this.production().programs(spec);
        }

        /** Read by the production driver too: the first process's number from the inspect, the rest from the shell. */
        @Override
        public @Nullable Double memoryStalled(@NonNull InstanceSpec spec, @NonNull HostShell server)
                throws IOException {
            return this.production().memoryStalled(spec, server);
        }

        private @NonNull DockerInstanceRuntime production() {
            return new DockerInstanceRuntime(new DockerClient(FakeDockerDaemon.this), WorkloadNetworkPolicy.forHost(
                "local"), NetworkPosture.PRIVATE, Egress.OPEN, null, HostModel.nameOf(HostModel.localHostId()));
        }

        /** The one binding the container was created with: its container port on the host port it asked for. */
        @Override
        public @NonNull List<InstanceStatus.PublishedPort> createdBindings(@NonNull String handle) throws IOException {
            Workload workload = require(handle);
            return workload.containerPort <= 0 ? List.of() : List.of(new InstanceStatus.PublishedPort(
                workload.containerPort, PortPublication.TCP, workload.requestedPort, "127.0.0.1"));
        }

        /** The folders and groups the container was created with, against those a create of the spec would give. */
        @Override
        public boolean createdWithBinds(@NonNull InstanceSpec spec) throws IOException {
            return require(spec.handle()).owned.equals(DockerInstanceRuntime.ownedBinds(spec));
        }

        /** Whether it was made as a network's way out exactly when its app is that now. */
        @Override
        public boolean createdInRole(@NonNull InstanceSpec spec) throws IOException {
            return require(spec.handle()).inRole == GatewayRole.holds(OwnerLabels.instanceIdOf(
                OwnerLabels.parse(spec.ownerLabels())));
        }

        /** The device files and groups the container was created with, against those a create of the spec gives. */
        @Override
        public boolean createdWithDevices(@NonNull InstanceSpec spec) throws IOException {
            Workload workload = require(spec.handle());
            return Set.copyOf(workload.devices).equals(DockerInstanceRuntime.givenDevices(spec, workload.inRole))
                && workload.deviceGroups.equals(DockerInstanceRuntime.deviceGroups(spec));
        }

        /** Whether it is on every network of one's own its spec gives it a card on; link networks a start joins. */
        @Override
        public boolean createdOnNetworks(@NonNull InstanceSpec spec) throws IOException {
            require(spec.handle());
            Set<String> joined = FakeDockerDaemon.this.cardsOf(spec.handle()).keySet();
            return spec.networkCards().stream().allMatch(card -> joined.contains(card.dockerNetwork()));
        }

        /**
         * A card given to or taken off the container as the daemon does it: an address is one RUNNING container's at a
         * time, and a container the daemon does not hold has nothing to change.
         */
        @Override
        public @NonNull GuestCardOutcome changeCard(@NonNull String handle, @Nullable NetworkCard was,
                                                    @Nullable NetworkCard now, @NonNull List<NetworkCard> after)
                throws IOException {
            Workload workload = FakeDockerDaemon.this.workloads.get(handle);
            if (workload == null) {
                return GuestCardOutcome.NONE;
            }
            Map<String, String> held = FakeDockerDaemon.this.ownCards.computeIfAbsent(handle,
                any -> new ConcurrentHashMap<>());
            if (now == null && was != null && held.remove(was.dockerNetwork()) != null) {
                FakeDockerDaemon.this.calls.add("card-off:" + handle + ":" + was.address());
            }
            if (was == null && now != null && !held.containsKey(now.dockerNetwork())) {
                String refusal = FakeDockerDaemon.this.cardRefusals.poll();
                if (refusal != null) {
                    throw new IOException(refusal);
                }
                requireFree(handle, now.dockerNetwork(), now.address(), workload.running);
                held.put(now.dockerNetwork(), now.address());
                FakeDockerDaemon.this.calls.add("card-on:" + handle + ":" + now.address());
            }
            return GuestCardOutcome.NONE;
        }

        /** The ranges a running container was given a route to, as a call the journey reads. */
        @Override
        public @NonNull GuestCardOutcome settleRoutes(@NonNull String handle, @NonNull List<NetworkCard> cards)
                throws IOException {
            require(handle);
            FakeDockerDaemon.this.calls.add("routes:" + handle + ":" + cards.stream()
                .flatMap(card -> card.ranges().stream()).toList());
            return GuestCardOutcome.NONE;
        }

        /** The daemon's own refusal of an address another running container of the network holds. */
        private void requireFree(@NonNull String handle, @NonNull String network, @NonNull String address,
                                 boolean running) throws IOException {
            for (Map.Entry<String, Map<String, String>> other : FakeDockerDaemon.this.ownCards.entrySet()) {
                Workload holder = FakeDockerDaemon.this.workloads.get(other.getKey());
                if (running && holder != null && holder.running && !other.getKey().equals(handle)
                        && address.equals(other.getValue().get(network))) {
                    throw new IOException("failed to set up container networking: Address already in use");
                }
            }
        }

        @Override
        public boolean createdWithLimits(@NonNull InstanceSpec spec) throws IOException {
            return require(spec.handle()).limits.equals(limitsOf(spec));
        }

        @Override
        public boolean createdWithEnvironment(@NonNull InstanceSpec spec) throws IOException {
            return require(spec.handle()).env.entrySet().containsAll(spec.env().entrySet());
        }

        private static @NonNull Map<String, Object> limitsOf(@NonNull InstanceSpec spec) {
            Map<String, Object> limits = new LinkedHashMap<>();
            spec.limits().applyTo(limits);
            limits.put("PidsLimit", ContainerHardening.processesOf(spec.limits().processCap()));
            return limits;
        }

        /** Who the daemon says holds the spec's handle: nobody, the spec's owner, or another record. */
        @Override
        public @NonNull WorkloadClaim claimOf(@NonNull InstanceSpec spec) {
            Workload held = FakeDockerDaemon.this.workloads.get(spec.handle());
            if (held == null) {
                return WorkloadClaim.ABSENT;
            }
            return held.labels.equals(spec.ownerLabels()) ? WorkloadClaim.OURS : WorkloadClaim.FOREIGN;
        }

        /** The image a created workload runs, as the daemon identifies it (its local id). */
        @Override
        public @NonNull ImageIdentity imageIdentity(@NonNull InstanceSpec spec) throws IOException {
            Workload workload = require(spec.handle());
            return new ImageIdentity(workload.image, digestOf(workload.image));
        }

        /** As the Docker driver answers it, from the same daemon-side identity. */
        @Override
        public @Nullable String ownImage(@NonNull InstanceSpec spec) {
            Workload workload = FakeDockerDaemon.this.workloads.get(spec.handle());
            if (workload == null) {
                return null;
            }
            String own = digestOf(workload.image);
            return own.equals(digestOf(spec.image())) ? spec.image() : own;
        }

        @Override
        public void fetchImage(@NonNull InstanceSpec spec) throws IOException {
            new DockerClient(FakeDockerDaemon.this).ensureImage(spec.image(), null);
        }

        /**
         * The one-shot runs through the REAL Docker driver over this daemon's API face, so its container body (the
         * release's spec, the command replaced, no port, no health check) is the production one; the shared bridge
         * posture leaves the network policy out, which this fake does not model.
         */
        @Override
        public PreDeploySupport.@NonNull Outcome runPreDeploy(@NonNull InstanceSpec spec, @NonNull List<String> argv,
                                                             @NonNull Map<String, String> env, long timeoutMs,
                                                             int tailLines, @NonNull BeforeStart beforeStart)
                throws IOException {
            return FakeDockerDaemon.this.sharedBridgeDriver().runPreDeploy(spec, argv, env, timeoutMs, tailLines,
                beforeStart);
        }

        @Override
        public void endPreDeploy(@NonNull InstanceSpec spec) throws IOException {
            FakeDockerDaemon.this.sharedBridgeDriver().endPreDeploy(spec);
        }

        /**
         * A database attachment's link network joins the workload to its engine before start
         * (InstanceDatabaseNetworks): the fake keeps the networks and refuses a member it does not hold, as the
         * daemon refuses a container that does not exist.
         */
        @Override
        public @NonNull String ensureLinkNetwork(@NonNull String linkHandle, @NonNull Map<String, String> ownerLabels,
                                                 @NonNull Egress egress) {
            FakeDockerDaemon.this.linkNetworks.add(linkHandle);
            FakeDockerDaemon.this.calls.add("link-network:" + linkHandle);
            return linkHandle;
        }

        @Override
        public boolean connectToLinkNetwork(@NonNull String linkHandle, @NonNull String containerHandle,
                                            @NonNull List<String> aliases) throws IOException {
            if (!FakeDockerDaemon.this.linkNetworks.contains(linkHandle)) {
                throw new IOException("no link network " + linkHandle);
            }
            require(containerHandle);
            boolean joined = FakeDockerDaemon.this.linkMembers
                .computeIfAbsent(linkHandle, key -> new LinkedHashSet<>()).add(containerHandle);
            if (joined) {
                // A real daemon sets endpoint aliases at connect time only: a member keeps the ones it joined with.
                FakeDockerDaemon.this.linkAliases.computeIfAbsent(linkHandle, key -> new LinkedHashMap<>())
                    .put(containerHandle, List.copyOf(aliases));
            }
            FakeDockerDaemon.this.calls.add("link-connect:" + linkHandle + ":" + containerHandle);
            return joined;
        }

        @Override
        public void removeLinkNetwork(@NonNull String linkHandle) {
            FakeDockerDaemon.this.linkNetworks.remove(linkHandle);
            FakeDockerDaemon.this.linkMembers.remove(linkHandle);
            FakeDockerDaemon.this.linkAliases.remove(linkHandle);
            FakeDockerDaemon.this.calls.add("link-remove:" + linkHandle);
        }

        @Override
        public @NonNull String create(@NonNull InstanceSpec spec) throws IOException {
            OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
            Exception death = FakeDockerDaemon.this.failNextCreate;
            if (death != null) {
                FakeDockerDaemon.this.failNextCreate = null;
                if (death instanceof IOException refused) {
                    throw refused;
                }
                throw (RuntimeException) death;
            }
            if (owner == null) {
                throw new IOException("spec without owner labels");
            }
            // The real driver's own rule: a publication that needs a claimed host port and carries none is refused
            // before anything is made, so a lane that skips the claim is red here as it is on a real daemon.
            DockerInstanceRuntime.requirePublishable(spec);
            Workload existing = FakeDockerDaemon.this.workloads.get(spec.handle());
            if (existing != null) {
                OwnerLabels.Owner held = OwnerLabels.parse(existing.labels);
                if (held == null || !held.model().equals(owner.model())
                        || !held.id().equals(owner.id())) {
                    throw new IOException("REFUSED: foreign workload under " + spec.handle());
                }
                // Its kept volumes take what it held where they mount, through the real driver's remake, which
                // removes it keeping its volumes and notes the anonymous ones it keeps on the app.
                DockerInstanceRuntime.remake(new DockerClient(FakeDockerDaemon.this), spec,
                    DockerInstanceRuntime.keptImageVolumes(spec, FakeDockerDaemon.this.imageVolumes.getOrDefault(
                        spec.image(), List.of())), () -> FakeDockerDaemon.this.dockerRoom, null);
            }
            int containerPort = spec.publications().isEmpty()
                ? 0 : spec.publications().get(0).containerPort();
            Workload created = new Workload(spec.handle(), Map.copyOf(spec.ownerLabels()), spec.image(),
                containerPort);
            created.longRunning = true;
            Integer requested = spec.publications().isEmpty() ? null : spec.publications().get(0).preallocatedPort();
            created.requestedPort = requested == null ? 0 : requested;
            created.env = Map.copyOf(spec.env());
            created.binds = new LinkedHashMap<>(spec.binds());
            created.tmpfs = Map.copyOf(spec.tmpfs());
            created.owned = DockerInstanceRuntime.ownedBinds(spec);
            created.devices = List.copyOf(DockerInstanceRuntime.givenDevices(spec, GatewayRole.holds(
                OwnerLabels.instanceIdOf(owner))));
            created.deviceGroups = Set.copyOf(DockerInstanceRuntime.deviceGroups(spec));
            created.user = spec.runUser() == null ? null : String.valueOf(spec.runUser());
            created.inRole = GatewayRole.holds(OwnerLabels.instanceIdOf(owner));
            created.limits = limitsOf(spec);
            FakeDockerDaemon.this.workloads.put(spec.handle(), created);
            Map<String, String> cards = new ConcurrentHashMap<>();
            spec.networkCards().forEach(card -> cards.put(card.dockerNetwork(), card.address()));
            FakeDockerDaemon.this.ownCards.put(spec.handle(), cards);
            // Made through the runtime face: no daemon-API body of an earlier container under the name is its own.
            FakeDockerDaemon.this.createBodies.remove(spec.handle());
            Set<String> covered = new LinkedHashSet<>(spec.volumes().values());
            covered.addAll(spec.binds().values());
            covered.addAll(spec.tmpfs().keySet());
            // The real driver's own rule: each path the image declares that nothing covers is a kept named volume, made
            // by its first mount (a sibling of the workload mounts the same one), so no anonymous one is made.
            DockerInstanceRuntime.keptImageVolumes(spec, FakeDockerDaemon.this.imageVolumes.getOrDefault(spec.image(),
                List.of())).forEach((name, path) -> {
                    covered.add(path);
                    FakeDockerDaemon.this.volumes.putIfAbsent(name, Map.copyOf(spec.ownerLabels()));
                    mountVolume(spec.handle(), path, name);
                });
            makeAnonymous(spec.handle(), spec.image(), covered);
            // The container's files outlive a recreate under the handle (its volumes'), now labelled as it is; a
            // Hohenheim folder bound where the last container mounted a named volume hides that volume's files.
            FakeContainerFiles held = FakeDockerDaemon.this.filesOf(spec.handle());
            held.relabel(created.labels);
            Set<String> named = FakeDockerDaemon.this.namedMounts.getOrDefault(spec.handle(), Set.of());
            for (String bound : spec.binds().values()) {
                if (named.contains(bound)) {
                    held.emptied(bound);
                }
            }
            FakeDockerDaemon.this.namedMounts.put(spec.handle(), Set.copyOf(spec.volumes().values()));
            // A recreate is what CLEARS the daemon's OOMKilled flag, so a fake that kept
            // it would make the redeploy of a dead workload look like it changed nothing.
            FakeDockerDaemon.this.workloadDead.remove(spec.handle());
            FakeDockerDaemon.this.restarting.remove(spec.handle());
            Integer scripted = FakeDockerDaemon.this.nextHealth;
            if (scripted != null) {
                FakeDockerDaemon.this.health.put(spec.handle(), scripted);
                FakeDockerDaemon.this.nextHealth = null;
            }
            FakeDockerDaemon.this.calls.add("create:" + spec.handle());
            samplePeaks();
            return spec.handle();
        }

        @Override
        public void start(@NonNull String handle) throws IOException {
            Workload workload = require(handle);
            for (Map.Entry<String, String> card : FakeDockerDaemon.this.cardsOf(handle).entrySet()) {
                requireFree(handle, card.getKey(), card.getValue(), true);
            }
            if (workload.containerPort > 0 && workload.responder == null) {
                try {
                    bind(workload);
                } catch (BindException taken) {
                    refuseStartOnTakenPort(handle, workload);
                }
            }
            workload.running = true;
            // As the daemon's own flag, which a kill inside sets and the next start clears.
            FakeDockerDaemon.this.workloadDead.remove(handle);
            FakeDockerDaemon.this.calls.add("start:" + handle);
            samplePeaks();
            Runnable during = FakeDockerDaemon.this.duringNextStart;
            FakeDockerDaemon.this.duringNextStart = null;
            if (during != null) {
                during.run();
            }
        }

        /**
         * Answers a start whose host port is bound elsewhere as the daemon answers it, through the real client over
         * this daemon's API, so the deploy meets the daemon's own refusal; a predecessor of the handle that still
         * held the port lets go of it once the refusal was answered.
         */
        private void refuseStartOnTakenPort(@NonNull String handle, @NonNull Workload workload) throws IOException {
            FakeDockerDaemon.this.portTaken.put(handle, "driver failed programming external connectivity on endpoint "
                + handle + ": failed to bind host port for 127.0.0.1:" + workload.requestedPort + ":"
                + workload.containerPort + "/tcp: address already in use");
            FakeDockerDaemon.this.calls.add("start-refused-port:" + handle);
            try {
                new DockerClient(FakeDockerDaemon.this).startContainer(handle);
            } finally {
                HttpServer released = FakeDockerDaemon.this.lingering.remove(handle);
                if (released != null) {
                    released.stop(0);
                }
            }
            throw new IllegalStateException("the daemon's API face answered a refused start with success");
        }

        @Override
        public void stop(@NonNull String handle, int graceSeconds) throws IOException {
            Workload workload = require(handle);
            if (FakeDockerDaemon.this.stopFails.contains(handle)) {
                FakeDockerDaemon.this.calls.add("stop-refused:" + handle);
                throw new IOException("REFUSED: the daemon will not stop " + handle);
            }
            unbind(workload);
            workload.running = false;
            FakeDockerDaemon.this.calls.add("stop:" + handle);
        }

        /**
         * Removed through the real driver's removal ({@link DockerInstanceRuntime#removeWorkload}), so the daemon sees
         * what it asks: an older container's anonymous volumes carried into the kept ones, the rest kept and noted.
         */
        @Override
        public void destroy(@NonNull String handle) throws IOException {
            DockerInstanceRuntime.removeWorkload(new DockerClient(FakeDockerDaemon.this), handle,
                () -> FakeDockerDaemon.this.dockerRoom, null);
            leaveLinkNetworks(handle);
        }

        @Override
        public void requireAnswers() throws IOException {
            if (!FakeDockerDaemon.this.answering) {
                throw new IOException("Connection refused");
            }
        }

        @Override
        public @NonNull InstanceStatus status(@NonNull String handle) {
            if (FakeDockerDaemon.this.unreachable.contains(handle)) {
                return new InstanceStatus(ContainerState.UNREACHABLE, null);
            }
            Workload workload = FakeDockerDaemon.this.workloads.get(handle);
            if (workload == null) {
                return new InstanceStatus(ContainerState.ABSENT, null);
            }
            if (!workload.running) {
                return new InstanceStatus(ContainerState.STOPPED, null);
            }
            WorkloadLiveness liveness = FakeDockerDaemon.this.workloadDead.contains(handle)
                ? WorkloadLiveness.WORKLOAD_DEAD : FakeDockerDaemon.this.restarting.contains(handle)
                ? WorkloadLiveness.RESTARTING : WorkloadLiveness.SERVING;
            if (workload.containerPort <= 0) {
                return new InstanceStatus(ContainerState.RUNNING, List.of(), liveness);
            }
            return new InstanceStatus(ContainerState.RUNNING,
                List.of(new InstanceStatus.PublishedPort(workload.containerPort,
                    PortPublication.TCP, workload.hostPort, "127.0.0.1")),
                liveness);
        }

        private @NonNull Workload require(@NonNull String handle) throws IOException {
            Workload workload = FakeDockerDaemon.this.workloads.get(handle);
            if (workload == null) {
                throw new IOException("no workload " + handle);
            }
            return workload;
        }

        // -- the container's files: the REAL driver over this container's own archive API ------------------------

        /** The production driver speaking to the container's files, so staging's owners and modes are its own. */
        private @NonNull DockerInstanceRuntime filesDriver(@NonNull String handle) throws IOException {
            require(handle);
            return new DockerInstanceRuntime(new DockerClient(FakeDockerDaemon.this.filesOf(handle)),
                WorkloadNetworkPolicy.forHost("local"));
        }

        @Override
        public void stageFiles(@NonNull String handle, @NonNull List<FileStagingSupport.StagedFile> staged,
                               @NonNull Map<String, String> ownerLabels) throws IOException {
            this.filesDriver(handle).stageFiles(handle, staged, ownerLabels);
        }

        @Override
        public @NonNull List<Entry> listDirectory(@NonNull String handle, @NonNull String path, int maxEntries)
                throws IOException {
            return this.filesDriver(handle).listDirectory(handle, path, maxEntries);
        }

        @Override
        public @NonNull Entry stat(@NonNull String handle, @NonNull String path) throws IOException {
            return this.filesDriver(handle).stat(handle, path);
        }

        @Override
        public byte @NonNull [] readFile(@NonNull String handle, @NonNull String path, long maxBytes)
                throws IOException {
            return this.filesDriver(handle).readFile(handle, path, maxBytes);
        }

        @Override
        public long readFileTo(@NonNull String handle, @NonNull String path, @NonNull Path out, long maxBytes)
                throws IOException {
            return this.filesDriver(handle).readFileTo(handle, path, out, maxBytes);
        }

        @Override
        public <T> T readFileThrough(@NonNull String handle, @NonNull String path, long maxBytes,
                                     @NonNull StreamRead<T> reading) throws IOException {
            return this.filesDriver(handle).readFileThrough(handle, path, maxBytes, reading);
        }

        @Override
        public void writeFile(@NonNull String handle, @NonNull String path, byte @NonNull [] content,
                              @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
            this.filesDriver(handle).writeFile(handle, path, content, mode, ownerLabels);
        }

        @Override
        public void writeFileFrom(@NonNull String handle, @NonNull String path, @NonNull Path source,
                                  @NonNull String mode, @NonNull Map<String, String> ownerLabels) throws IOException {
            this.filesDriver(handle).writeFileFrom(handle, path, source, mode, ownerLabels);
        }

        @Override
        public void writeFileStreamed(@NonNull String handle, @NonNull String path, @NonNull InputStream body,
                                      long size, @NonNull String mode, @NonNull Map<String, String> ownerLabels)
                throws IOException {
            this.filesDriver(handle).writeFileStreamed(handle, path, body, size, mode, ownerLabels);
        }

        @Override
        public void setMode(@NonNull String handle, @NonNull String path, @NonNull String mode,
                            @NonNull Map<String, String> ownerLabels) throws IOException {
            this.filesDriver(handle).setMode(handle, path, mode, ownerLabels);
        }

        @Override
        public void setModified(@NonNull String handle, @NonNull String path, long epochSeconds,
                                @NonNull Map<String, String> ownerLabels) throws IOException {
            this.filesDriver(handle).setModified(handle, path, epochSeconds, ownerLabels);
        }

        @Override
        public void makeDirectory(@NonNull String handle, @NonNull String path,
                                  @NonNull Map<String, String> ownerLabels) throws IOException {
            this.filesDriver(handle).makeDirectory(handle, path, ownerLabels);
        }

        @Override
        public void rename(@NonNull String handle, @NonNull String from, @NonNull String to,
                           @NonNull Map<String, String> ownerLabels) throws IOException {
            this.filesDriver(handle).rename(handle, from, to, ownerLabels);
        }

        @Override
        public void delete(@NonNull String handle, @NonNull String path, boolean recursive,
                           @NonNull Map<String, String> ownerLabels) throws IOException {
            this.filesDriver(handle).delete(handle, path, recursive, ownerLabels);
        }

        @Override
        public void unpack(@NonNull String handle, @NonNull String directory, ArchiveTree.@NonNull Reader tree,
                           @NonNull Map<String, String> ownerLabels, @NonNull LongConsumer progress)
                throws IOException {
            this.filesDriver(handle).unpack(handle, directory, tree, ownerLabels, progress);
        }

        @Override
        public <T> T readTree(@NonNull String handle, @NonNull String directory, long maxBytes,
                              @NonNull TreeRead<T> reading) throws IOException {
            return this.filesDriver(handle).readTree(handle, directory, maxBytes, reading);
        }

        // -- volumes: the REAL driver's archive lane over the container's files ------------------------------------

        @Override
        public @NonNull List<CapturedVolume> captureVolumes(@NonNull InstanceSpec spec,
                                                            @NonNull Map<String, String> logicalVolumes,
                                                            @NonNull Path directory, long maxBytesPerVolume)
                throws IOException {
            return this.filesDriver(spec.handle()).captureVolumes(spec, logicalVolumes, directory,
                maxBytesPerVolume);
        }

        /** The daemon counts no size here: an unknown size, as a bind's is. */
        @Override
        public @Nullable Long volumeBytes(@NonNull InstanceSpec spec, @NonNull Map<String, String> logicalVolumes) {
            return null;
        }

        @Override
        public <T> T readVolume(@NonNull InstanceSpec spec, @NonNull String containerPath,
                                @NonNull StreamRead<T> reading) throws IOException {
            return this.filesDriver(spec.handle()).readVolume(spec, containerPath, reading);
        }

        @Override
        public void restoreVolumes(@NonNull InstanceSpec spec, @NonNull Map<String, String> logicalVolumes,
                                   @NonNull Map<String, Path> tars) throws IOException {
            this.filesDriver(spec.handle()).restoreVolumes(spec, logicalVolumes, tars);
        }

        /** Removes the named volumes mounted at the volumes' paths; a bind is refused as the driver refuses it. */
        @Override
        public void removeVolumesForRestore(@NonNull InstanceSpec spec, @NonNull Map<String, String> logicalVolumes,
                                            @NonNull Collection<String> names) throws IOException {
            for (String name : names) {
                String path = logicalVolumes.get(name);
                if (spec.binds().containsValue(path)) {
                    throw new IOException("Owner-managed bind volumes must be restored through their owner");
                }
                for (Map.Entry<String, String> mounted : spec.volumes().entrySet()) {
                    if (!mounted.getValue().equals(path)) {
                        continue;
                    }
                    if (FakeDockerDaemon.this.volumeRemovalFails.contains(mounted.getKey())) {
                        throw new IOException("remove " + mounted.getKey() + ": volume is in use");
                    }
                    if (FakeDockerDaemon.this.volumes.remove(mounted.getKey()) != null) {
                        FakeDockerDaemon.this.calls.add("volume-remove:" + mounted.getKey());
                    }
                }
                removeKeptImageVolume(spec, name, path);
            }
        }

        /** The kept image volume of a logical name the real driver resolves it to, as the real driver removes it. */
        private void removeKeptImageVolume(@NonNull InstanceSpec spec, @NonNull String name, @Nullable String path) {
            if (path != null && name.equals(DockerInstanceRuntime.keptImageLogical(path))) {
                String kept = DockerInstanceRuntime.keptImageVolumeName(spec.handle(), path);
                if (FakeDockerDaemon.this.volumes.remove(kept) != null) {
                    FakeDockerDaemon.this.volumeFiles.remove(kept);
                    FakeDockerDaemon.this.calls.add("volume-remove:" + kept);
                }
            }
        }

        @Override
        public @NonNull Map<String, String> imageVolumes(@NonNull InstanceSpec spec) throws IOException {
            return this.realDriver().imageVolumes(spec);
        }

        @Override
        public @NonNull List<String> removeImageVolumes(@NonNull InstanceSpec spec) throws IOException {
            return this.realDriver().removeImageVolumes(spec);
        }

        /** The production driver over this daemon's whole API face. */
        private @NonNull DockerInstanceRuntime realDriver() {
            return new DockerInstanceRuntime(new DockerClient(FakeDockerDaemon.this),
                WorkloadNetworkPolicy.forHost("local"));
        }

        /**
         * Lays what the image ships at each path into the container's files, owners and modes kept, as the real
         * driver does: a folder whose fill began is emptied first, and one holding anything with no fill begun is its
         * owner's, answered as filled and never written into. A fill told to fail halfway ({@link
         * #failNextFillHalfway}) lays the first file of the first folder it fills, then fails, its emptying failing
         * too: the half-filled folder a real host can be left with.
         */
        @Override
        public @NonNull Set<String> fillFirstUse(@NonNull InstanceSpec spec,
                                                 @NonNull Collection<String> containerPaths,
                                                 @NonNull Collection<String> unfinished,
                                                 @NonNull FillRecord record) throws IOException {
            FakeContainerFiles held = FakeDockerDaemon.this.filesOf(spec.handle());
            Set<String> filled = new LinkedHashSet<>();
            for (String root : containerPaths) {
                if (unfinished.contains(root)) {
                    held.emptied(root);
                } else if (held.holdsAnythingUnder(root)) {
                    filled.add(root);
                    continue;
                } else {
                    record.began(root);
                }
                FakeDockerDaemon.this.calls.add("first-use:" + root + ":" + spec.handle());
                boolean halfway = FakeDockerDaemon.this.failNextFill;
                for (Shipped shipped : FakeDockerDaemon.this.shipped.getOrDefault(spec.image(), List.of())) {
                    if (shipped.path().startsWith(root + "/")) {
                        held.file(shipped.path(), shipped.text()).owned(shipped.path(), shipped.owner(),
                            shipped.mode());
                        if (halfway) {
                            FakeDockerDaemon.this.failNextFill = false;
                            throw new IOException("the daemon lost the copy into " + root
                                + ", and could not empty it again");
                        }
                    }
                }
                filled.add(root);
            }
            // As the real driver: a folder the host made (root's, or empty) goes to the user an image that runs as
            // its own user runs as, the folder itself only, whatever it holds.
            String user = FakeDockerDaemon.this.imageUsers.get(spec.image());
            for (String root : containerPaths) {
                if (user != null && (!held.exists(root) || "0:0".equals(held.ownerOf(root))
                        || !held.holdsAnythingUnder(root))) {
                    if (!held.exists(root)) {
                        held.directory(root);
                    }
                    held.owned(root, user, 0755);
                }
            }
            return filled;
        }
    }

    /**
     * The runtime face of a daemon that keeps console logs: a log read back, and a streamed console where the daemon
     * streams consoles ({@link #streamConsoles}).
     */
    private final class FakeLoggingRuntime extends FakeReleaseRuntime implements ConsoleStreamSupport {

        @Override
        public @NonNull Console openConsole(@NonNull String handle) throws IOException {
            if (!FakeDockerDaemon.this.streamsConsoles) {
                throw new IOException("this fake keeps " + handle + "'s log and streams no console");
            }
            if (!FakeDockerDaemon.this.workloads.containsKey(handle)) {
                throw new IOException("no workload " + handle);
            }
            FakeNativeDaemons.ScriptedStream stream = new FakeNativeDaemons.ScriptedStream(
                FakeDockerDaemon.this.consoleAnswers.computeIfAbsent(handle, key -> new ConcurrentHashMap<>()));
            FakeDockerDaemon.this.consoles.put(handle, stream);
            return new Console(stream, true, false);
        }

        @Override
        public @NonNull String consoleTail(@NonNull String handle, int lines) throws IOException {
            if (!FakeDockerDaemon.this.workloads.containsKey(handle)) {
                throw new IOException("no workload " + handle);
            }
            List<String> printed = List.of(FakeDockerDaemon.this.consoleLogs.getOrDefault(handle, "").split("\n"));
            return String.join("\n", printed.subList(Math.max(0, printed.size() - lines), printed.size()));
        }

        @Override
        public @Nullable Integer exitCode(@NonNull String handle) throws IOException {
            Workload workload = FakeDockerDaemon.this.workloads.get(handle);
            if (workload == null) {
                throw new IOException("no workload " + handle);
            }
            return workload.running ? null : 0;
        }
    }

    /** A REAL loopback listener, so the engine's health probe is a real HTTP round trip. */
    private void bind(@NonNull Workload workload) throws IOException {
        HttpServer server = HttpServer.create(
            new InetSocketAddress(InetAddress.getLoopbackAddress(), workload.requestedPort), 0);
        server.createContext("/", exchange -> {
            int status = this.health.getOrDefault(workload.name, 200);
            byte[] body = ("release of " + workload.name).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        workload.responder = server;
        workload.hostPort = server.getAddress().getPort();
    }

    private static void unbind(@NonNull Workload workload) {
        HttpServer responder = workload.responder;
        if (responder != null) {
            responder.stop(0);
            workload.responder = null;
        }
    }

    /** The container is gone or replaced: whatever networks the old one had joined, it holds no more. */
    private void leaveLinkNetworks(@NonNull String handle) {
        this.linkMembers.values().forEach(members -> members.remove(handle));
        this.ownCards.remove(handle);
    }

    // -- the kind face --------------------------------------------------------

    /**
     * Point {@code hohenheim:release} and the local daemon at this fake, and
     * return the restore hook. The kind registry maps identifier to handler, so this is a
     * deliberate replace (a plain register of a held id is a conflict) -- and
     * {@link #restore()} puts the production pair back.
     */
    public void install() {
        InstanceKinds.replace(new FakeRuntimeKind(new ReleaseKind(), this));
        DockerClient.overrideLocalTransportForTest(() -> this);
    }

    /**
     * ALSO point {@code hohenheim:docker_container} at this fake, so a NON-release-managed
     * workload can be deployed hermetically.
     *
     * AIDEV-NOTE: opt-in rather than folded into {@link #install()}, because the two
     * existing consumers are release journeys and a fake standing in for a kind their
     * subject never uses would be scaffolding in their environment. It arrives with its
     * first consumer ({@code InstanceUpstreamStalenessTest}), which needs the ONE shape the
     * release kind cannot produce: an ephemeral loopback publication on a record a site
     * points at DIRECTLY, whose host port really moves when the workload restarts.
     */
    public void installContainerKind() {
        InstanceKinds.replace(new FakeRuntimeKind(new DockerContainerKind(), this));
    }

    /** ALSO point {@code hohenheim:vpn_way_in} at this fake: a network's NetBird app, made by its network's round. */
    public void installWayInKind() {
        InstanceKinds.replace(new FakeRuntimeKind(new VpnWayInKind(), this));
    }

    /** ALSO point {@code hohenheim:workspace} at this fake: a workspace on a Docker server. */
    public void installWorkspaceKind() {
        InstanceKinds.replace(new FakeRuntimeKind(new WorkspaceKind(), this));
    }

    /**
     * ALSO point {@code hohenheim:database_container} at this fake, so a managed database's engine instance (a
     * shared engine's or a dedicated record's) is deployed hermetically through the instance contract.
     *
     * AIDEV-NOTE: arrives with its first consumer ({@code DatabaseLinkRejoinTest}): the shape no other kind can
     * produce is a database container REPLACED by a generic deploy while workloads hold link networks to it.
     */
    public void installDatabaseKind() {
        InstanceKinds.replace(new FakeRuntimeKind(new DatabaseContainerKind(), this));
    }

    /** Undo {@link #install()} and every other {@code install...Kind()} here; safe whichever was called. */
    public static void restore() {
        InstanceKinds.replace(new ReleaseKind());
        InstanceKinds.replace(new DockerContainerKind());
        InstanceKinds.replace(new DatabaseContainerKind());
        InstanceKinds.replace(new VpnWayInKind());
        InstanceKinds.replace(new WorkspaceKind());
        DockerClient.overrideLocalTransportForTest(null);
    }

    /**
     * A real kind with its runtime swapped for this fake: schema, spec derivation, publication shape, generated-only
     * refusal, reach and footprint all come from production, so a spec bug still fails here.
     */
    private static final class FakeRuntimeKind extends ForwardingKindHandler {

        private final FakeDockerDaemon daemon;

        FakeRuntimeKind(@NonNull InstanceKindHandler real, @NonNull FakeDockerDaemon daemon) {
            super(real);
            this.daemon = daemon;
        }

        @Override
        public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
            return this.daemon.runtime();
        }
    }

    // -- the transport face ---------------------------------------------------

    @Override
    public byte[] roundTrip(byte[] request, long timeoutMs) throws IOException {
        return roundTrip(request, timeoutMs, Long.MAX_VALUE);
    }

    @Override
    public byte[] roundTrip(byte[] request, long timeoutMs, long maxResponseBytes)
            throws IOException {
        if (!this.answering) {
            throw new IOException("Connection refused");
        }
        String text = new String(request, StandardCharsets.ISO_8859_1);
        int headEnd = text.indexOf("\r\n\r\n");
        String requestLine = text.substring(0, text.indexOf("\r\n"));
        String[] parts = requestLine.split(" ");
        String method = parts[0];
        String target = parts.length > 1 ? parts[1] : "/";
        String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
        String query = target.contains("?") ? target.substring(target.indexOf('?') + 1) : "";
        String body = headEnd < 0 ? "" : text.substring(headEnd + 4);
        return dispatch(method, path, query, body);
    }

    /**
     * The streaming face, for an exec whose output is streamed (a database dump): it answers what {@link #roundTrip}
     * answers the same exec start, from a buffer. A load fed on stdin ({@code ManagedDatabase.Engine
     * .restoreFromStdinCommand}, whose fifth word is the byte count its {@code head -c} takes) answers once that many
     * bytes arrived, as the real client exits only then; what it read is kept for {@link #stdins}. Any other stream is
     * unhandled.
     */
    @Override
    public @NonNull DockerStreamConnection openStream(byte @NonNull [] request, long connectTimeoutMs)
            throws IOException {
        if (!this.answering) {
            throw new IOException("Connection refused");
        }
        String text = new String(request, StandardCharsets.ISO_8859_1);
        String[] parts = text.substring(0, text.indexOf("\r\n")).split(" ");
        String target = parts.length > 1 ? parts[1] : "/";
        // An image's export carries the reference it runs under; its load makes that image known here by its digest.
        if (target.startsWith("/images/") && target.endsWith("/get") && "GET".equals(parts[0])) {
            return exportImage(java.net.URLDecoder.decode(target.substring("/images/".length(),
                target.length() - "/get".length()), StandardCharsets.UTF_8));
        }
        if (target.startsWith("/images/load") && "POST".equals(parts[0])) {
            return new ImageLoad();
        }
        // A container's archive is its files' (FakeContainerFiles), the volumes it mounts included.
        if (target.startsWith("/containers/") && target.contains("/archive?")) {
            String handle = target.substring("/containers/".length(), target.indexOf("/archive?"));
            if ("PUT".equals(parts[0]) && handle.endsWith("-carry") && this.alterNextCarry) {
                this.alterNextCarry = false;
                this.filesOf(handle).alterNextPut();
            }
            if ("GET".equals(parts[0])) {
                this.calls.add("archive-read:" + handle);
                if (this.refuseNextArchiveRead) {
                    this.refuseNextArchiveRead = false;
                    return buffered(json(500, Map.of("message", "error reading from the volume: input/output error")));
                }
                long shorten = this.shortenNextArchiveRead;
                if (shorten >= 0) {
                    this.shortenNextArchiveRead = -1;
                    // The whole answer read, then cut after that many bytes of its body: a stream that ended early.
                    DockerStreamConnection whole = this.filesOf(handle).openStream(request, connectTimeoutMs);
                    ByteArrayOutputStream answer = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    for (int read = whole.read(buffer, 0, buffer.length); read >= 0;
                            read = whole.read(buffer, 0, buffer.length)) {
                        answer.write(buffer, 0, read);
                    }
                    whole.close();
                    byte[] bytes = answer.toByteArray();
                    int head = new String(bytes, StandardCharsets.ISO_8859_1).indexOf("\r\n\r\n") + 4;
                    return buffered(Arrays.copyOf(bytes, (int) Math.min(bytes.length, head + shorten)));
                }
            }
            return this.filesOf(handle).openStream(request, connectTimeoutMs);
        }
        if (!"POST".equals(parts[0]) || !target.startsWith("/exec/") || !target.endsWith("/start")) {
            throw new IOException("FakeDockerDaemon: unhandled stream " + parts[0] + " " + target);
        }
        String execId = target.substring("/exec/".length(), target.length() - "/start".length());
        Exec load = this.createdExecs.get(execId);
        if (load != null && load.command().size() > 4 && "hohenheim-restore".equals(load.command().get(3))) {
            return loadStream(load, Long.parseLong(load.command().get(4)), request, connectTimeoutMs, null);
        }
        if (load != null && load.command().size() == 7 && Sandboxes.PUT_NAME.equals(load.command().get(3))) {
            return sandboxPut(load, request, connectTimeoutMs);
        }
        if (load != null && load.command().size() == 7 && Sandboxes.GET_NAME.equals(load.command().get(3))) {
            this.nextExecAnswer = sandboxGet(load);
            return buffered(roundTrip(request, connectTimeoutMs));
        }
        if (load != null && this.hangingCommands.contains(load.command())) {
            this.runningExecs.add(execId);
            return hangingStream(roundTrip(request, connectTimeoutMs));
        }
        return buffered(roundTrip(request, connectTimeoutMs));
    }

    /**
     * A sandbox's put script run over the container's files as its shell runs it: a missing folder exits 3, a link or
     * a folder where the file goes exits 4, either after taking the whole input; else the input lands as the file,
     * owned by the sandbox's user.
     */
    private @NonNull DockerStreamConnection sandboxPut(@NonNull Exec put, byte @NonNull [] request,
                                                       long connectTimeoutMs) {
        FakeContainerFiles files = this.filesOf(put.handle());
        String target = put.command().get(5) + "/" + put.command().get(6);
        int exit = files.kindOf(put.command().get(5)) != FakeContainerFiles.Kind.DIRECTORY ? 3
            : files.kindOf(target) == null || files.kindOf(target) == FakeContainerFiles.Kind.FILE ? 0 : 4;
        this.nextExecAnswer = new ExecAnswer(exit, "", "");
        return loadStream(put, Long.parseLong(put.command().get(4)), request, connectTimeoutMs, exit != 0 ? null
            : bytes -> files.file(target, bytes).owned(target, Sandboxes.UID + ":" + Sandboxes.UID, 0644));
    }

    /**
     * A sandbox's get script run over the container's files: nothing there exits 3, anything but a regular file 4;
     * else its bytes are the output, which its reader counts against the limit.
     */
    private @NonNull ExecAnswer sandboxGet(@NonNull Exec get) {
        FakeContainerFiles files = this.filesOf(get.handle());
        String target = get.command().get(5) + "/" + get.command().get(6);
        FakeContainerFiles.Kind kind = files.kindOf(target);
        byte[] bytes = files.bytesOf(target);
        return kind == null ? new ExecAnswer(3, "", "")
            : bytes == null ? new ExecAnswer(4, "", "")
            : new ExecAnswer(0, new String(bytes, StandardCharsets.UTF_8), "");
    }

    /**
     * The stream of a command that never ends on its own ({@link #hangCommand}): its answer head and its output at
     * once, then nothing until its reader closes it, as a real exec stream whose process still runs.
     */
    private static @NonNull DockerStreamConnection hangingStream(byte @NonNull [] response) {
        CountDownLatch closed = new CountDownLatch(1);
        ByteArrayInputStream answer = new ByteArrayInputStream(response);
        return new DockerStreamConnection() {
            @Override
            public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
                int read = answer.read(buffer, offset, length);
                if (read > 0) {
                    return read;
                }
                try {
                    // Bounded, so a reader that never closes it fails the test instead of hanging the lane.
                    if (!closed.await(60, TimeUnit.SECONDS)) {
                        throw new IOException("FakeDockerDaemon: a hanging command's stream was never closed");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("FakeDockerDaemon: interrupted in a hanging command", interrupted);
                }
                return -1;
            }

            @Override
            public void write(byte @NonNull [] data) throws IOException {
                throw new IOException("FakeDockerDaemon: a hanging command takes no body");
            }

            @Override
            public void close() {
                closed.countDown();
            }

            @Override
            public boolean isReleased() {
                return closed.getCount() == 0;
            }

            @Override
            public @NonNull String diagnostics() {
                return "";
            }
        };
    }

    /** What an image export of this fake holds before the reference it carries. */
    private static final String IMAGE_EXPORT = "fake-image ";

    /** @return the export of the image of that id or reference: the reference it is known or run under, or a 404 */
    private synchronized @NonNull DockerStreamConnection exportImage(@NonNull String id) {
        List<String> known = new ArrayList<>(this.images);
        this.workloads.values().forEach(workload -> known.add(workload.image));
        for (String reference : known) {
            if (reference.equals(id) || digestOf(reference).equals(id)) {
                this.calls.add("image-save:" + reference);
                return buffered(response(200, IMAGE_EXPORT + reference, "application/x-tar"));
            }
        }
        return buffered(json(404, Map.of("message", "No such image: " + id)));
    }

    /**
     * An image load: once its chunked body ended, the reference an export of a fake daemon carried is known here
     * under its name and its digest, as a real daemon knows a loaded image by its id.
     */
    private final class ImageLoad implements DockerStreamConnection {

        private final ByteArrayOutputStream written = new ByteArrayOutputStream();
        private @Nullable ByteArrayInputStream answer;
        private boolean closed;

        @Override
        public synchronized int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
            long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (this.answer == null && !this.closed) {
                long left = until - System.nanoTime();
                if (left <= 0) {
                    throw new IOException("FakeDockerDaemon: the image load's body never ended");
                }
                try {
                    wait(Math.max(1, left / 1_000_000));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("FakeDockerDaemon: interrupted waiting for the image load", interrupted);
                }
            }
            if (this.answer == null) {
                throw new IOException("FakeDockerDaemon: closed before the image load's body ended");
            }
            return this.answer.read(buffer, offset, length);
        }

        @Override
        public synchronized void write(byte @NonNull [] data) {
            this.written.writeBytes(data);
            byte[] body = FakeContainerFiles.dechunked(this.written.toByteArray());
            if (body == null) {
                return;
            }
            String text = new String(body, StandardCharsets.UTF_8);
            if (!text.startsWith(IMAGE_EXPORT)) {
                this.answer = new ByteArrayInputStream(json(200, Map.of("errorDetail",
                    Map.of("message", "FakeDockerDaemon: not an image this fake exported"))));
            } else {
                String reference = text.substring(IMAGE_EXPORT.length());
                synchronized (FakeDockerDaemon.this) {
                    FakeDockerDaemon.this.images.add(reference);
                    FakeDockerDaemon.this.images.add(digestOf(reference));
                    FakeDockerDaemon.this.calls.add("image-load:" + reference);
                }
                this.answer = new ByteArrayInputStream(json(200, Map.of("stream",
                    "Loaded image ID: " + digestOf(reference) + "\n")));
            }
            notifyAll();
        }

        @Override
        public synchronized void close() {
            this.closed = true;
            notifyAll();
        }

        @Override
        public synchronized boolean isReleased() {
            return this.closed;
        }

        @Override
        public @NonNull String diagnostics() {
            return "";
        }
    }

    /** A streamed exchange whose whole answer is ready and which takes no body. */
    private static @NonNull DockerStreamConnection buffered(byte @NonNull [] response) {
        ByteArrayInputStream answer = new ByteArrayInputStream(response);
        return new DockerStreamConnection() {
            private volatile boolean closed;

            @Override
            public int read(byte @NonNull [] buffer, int offset, int length) {
                return answer.read(buffer, offset, length);
            }

            @Override
            public void write(byte @NonNull [] data) throws IOException {
                throw new IOException("FakeDockerDaemon: a buffered answer takes no body");
            }

            @Override
            public void close() {
                this.closed = true;
            }

            @Override
            public boolean isReleased() {
                return this.closed;
            }

            @Override
            public @NonNull String diagnostics() {
                return "";
            }
        };
    }

    /**
     * The stream of a load fed on stdin: the daemon's answer head at once, as a real daemon starts the exec, and its
     * output once {@code size} bytes arrived, as the client exits only then.
     */
    private @NonNull DockerStreamConnection loadStream(@NonNull Exec load, long size, byte @NonNull [] request,
                                                       long connectTimeoutMs,
                                                       @Nullable Consumer<byte[]> landed) {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        return new DockerStreamConnection() {
            private volatile boolean closed;
            private byte @Nullable [] response;
            private int headEnd;
            private int position;
            private boolean recorded;

            @Override
            public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
                synchronized (received) {
                    if (this.response == null) {
                        this.response = roundTrip(request, connectTimeoutMs);
                        String whole = new String(this.response, StandardCharsets.ISO_8859_1);
                        this.headEnd = whole.indexOf("\r\n\r\n") + 4;
                    }
                    if (this.position >= this.headEnd) {
                        awaitStdin();
                    }
                    int limit = this.position < this.headEnd ? this.headEnd : this.response.length;
                    if (this.position >= limit) {
                        return -1;
                    }
                    int count = Math.min(length, limit - this.position);
                    System.arraycopy(this.response, this.position, buffer, offset, count);
                    this.position += count;
                    return count;
                }
            }

            /** Waits, holding {@code received}'s monitor, until the load's bytes all arrived, then records them. */
            private void awaitStdin() throws IOException {
                long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (received.size() < size && !this.closed) {
                    long left = until - System.nanoTime();
                    if (left <= 0) {
                        throw new IOException("FakeDockerDaemon: the load took " + received.size() + " of its "
                            + size + " bytes");
                    }
                    try {
                        received.wait(Math.max(1, left / 1_000_000));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("FakeDockerDaemon: interrupted waiting for stdin", interrupted);
                    }
                }
                if (!this.recorded) {
                    this.recorded = true;
                    stdins.add(new Stdin(load.handle(), load.command(), received.toByteArray()));
                    if (landed != null && received.size() >= size) {
                        landed.accept(received.toByteArray());
                    }
                }
            }

            @Override
            public void write(byte @NonNull [] data) {
                synchronized (received) {
                    received.writeBytes(data);
                    received.notifyAll();
                }
            }

            @Override
            public void close() {
                this.closed = true;
                synchronized (received) {
                    received.notifyAll();
                }
            }

            @Override
            public boolean isReleased() {
                return this.closed;
            }

            @Override
            public @NonNull String diagnostics() {
                return "";
            }
        };
    }

    private byte[] dispatch(@NonNull String method, @NonNull String path,
                            @NonNull String query, @NonNull String body) throws IOException {
        this.calls.add("api:" + method + " " + path);

        if ("GET".equals(method) && "/_ping".equals(path)) {
            return response(200, "OK", "text/plain");
        }
        if ("GET".equals(method) && ("/version".equals(path) || "/info".equals(path))) {
            return json(200, Map.of("Version", "fake", "ApiVersion", "1.45"));
        }

        // -- images ----------------------------------------------------------
        if ("GET".equals(method) && "/images/json".equals(path)) {
            List<Object> listed = new ArrayList<>();
            for (String image : this.images) {
                listed.add(Map.of("Id", digestOf(image), "RepoTags", List.of(image)));
            }
            return json(200, listed);
        }
        if ("POST".equals(method) && "/images/create".equals(path)) {
            String tagOrDigest = param(query, "tag");
            // A pull by digest names its image as the daemon then knows it: repo@sha256:...
            String reference = param(query, "fromImage") + (tagOrDigest != null && tagOrDigest.startsWith("sha256:")
                ? "@" : ":") + tagOrDigest;
            String refused = this.refusedPulls.get(reference);
            if (refused != null) {
                return json(404, Map.of("message", refused));
            }
            this.images.add(reference);
            return response(200, "{\"status\":\"Downloaded " + reference + "\"}",
                "application/json");
        }
        if ("GET".equals(method) && path.startsWith("/images/") && path.endsWith("/json")) {
            String asked = path.substring("/images/".length(), path.length() - "/json".length());
            // A compose-style pin (repo:tag@sha256:...) is the image of its digest, as the daemon reads it.
            int at = asked.indexOf('@');
            int colon = at < 0 ? -1 : asked.lastIndexOf(':', at);
            String reference = colon > asked.lastIndexOf('/', at) ? asked.substring(0, colon) + asked.substring(at)
                : asked;
            // An image a container of the daemon runs is on the daemon, however that container was made.
            if (!this.images.contains(reference) && !this.images.contains(asked)
                    && this.workloads.values().stream().noneMatch(workload -> asked.equals(workload.image))) {
                return json(404, Map.of("message", "no such image: " + reference));
            }
            List<String> declared = this.imageVolumes.getOrDefault(asked,
                this.imageVolumes.getOrDefault(reference, List.of()));
            Map<String, Object> volumes = new LinkedHashMap<>();
            declared.forEach(declaredPath -> volumes.put(declaredPath, Map.of()));
            return json(200, Map.of("Id", digestOf(reference), "RepoTags", List.of(reference),
                "Config", Map.of("Volumes", volumes)));
        }
        if ("DELETE".equals(method) && path.startsWith("/images/")) {
            this.images.remove(path.substring("/images/".length()));
            return json(200, List.of());
        }
        // A commit makes an image of the container's files under repo:tag; what it held at /home/site/app.jar is kept.
        if ("POST".equals(method) && "/commit".equals(path)) {
            String container = param(query, "container");
            String reference = param(query, "repo") + ":" + param(query, "tag");
            if (!this.workloads.containsKey(container)) {
                return json(404, Map.of("message", "No such container: " + container));
            }
            this.images.add(reference);
            String file = this.filesOf(container).text("/home/site/app.jar");
            this.committed.put(reference, file == null ? "" : file);
            return json(201, Map.of("Id", digestOf(reference)));
        }

        // -- volumes ---------------------------------------------------------
        // What each volume holds, as the daemon counts it: its files' bytes, read where it is mounted or kept.
        if ("GET".equals(method) && "/system/df".equals(path)) {
            List<Object> listed = new ArrayList<>();
            for (String name : this.volumes.keySet()) {
                long size = 0;
                for (FakeContainerFiles.Node node : this.viewOf(name).values()) {
                    size += node.content.length;
                }
                listed.add(Map.of("Name", name, "UsageData", Map.of("Size", size)));
            }
            return json(200, Map.of("Volumes", listed));
        }
        if ("POST".equals(method) && "/volumes/create".equals(path)) {
            Map<String, Object> request = parse(body);
            String name = String.valueOf(request.get("Name"));
            this.volumes.put(name, stringLabels(request.get("Labels")));
            this.volumeOptions.put(name, stringLabels(request.get("DriverOpts")));
            return json(200, Map.of("Name", name, "Mountpoint", "/fake/volumes/" + name));
        }
        if ("GET".equals(method) && "/volumes".equals(path)) {
            List<Object> listed = new ArrayList<>();
            this.volumes.forEach((name, labels) ->
                listed.add(Map.of("Name", name, "Labels", labels)));
            return json(200, Map.of("Volumes", listed));
        }
        if ("GET".equals(method) && path.startsWith("/volumes/")) {
            String name = path.substring("/volumes/".length());
            return this.volumes.containsKey(name)
                ? json(200, Map.of("Name", name, "Mountpoint", "/fake/volumes/" + name,
                    "Labels", this.volumes.get(name)))
                : json(404, Map.of("message", "no such volume: " + name));
        }
        if ("DELETE".equals(method) && path.startsWith("/volumes/")) {
            if (this.volumeRemovalFails.contains(path.substring("/volumes/".length()))) {
                return json(409, Map.of("message", "remove " + path.substring("/volumes/".length())
                    + ": volume is in use"));
            }
            this.volumes.remove(path.substring("/volumes/".length()));
            this.volumeOptions.remove(path.substring("/volumes/".length()));
            this.volumeFiles.remove(path.substring("/volumes/".length()));
            return json(204, Map.of());
        }

        // -- containers ------------------------------------------------------
        if ("GET".equals(method) && "/containers/json".equals(path)) {
            List<Object> listed = new ArrayList<>();
            for (Workload workload : this.workloads.values()) {
                listed.add(Map.of("Id", workload.name, "Names", List.of("/" + workload.name),
                    "Image", workload.image, "Labels", workload.labels,
                    "State", workload.running ? "running" : "exited"));
            }
            return json(200, listed);
        }
        if ("GET".equals(method) && path.startsWith("/containers/") && path.endsWith("/json")) {
            String handle = path.substring("/containers/".length(),
                path.length() - "/json".length());
            Workload workload = this.workloads.get(handle);
            if (workload == null) {
                return json(404, Map.of("message", "No such container: " + handle));
            }
            return json(200, inspectOf(workload));
        }
        if ("POST".equals(method) && path.startsWith("/containers/") && path.endsWith("/stop")) {
            String handle = path.substring("/containers/".length(),
                path.length() - "/stop".length());
            Workload workload = this.workloads.get(handle);
            if (workload == null) {
                return json(404, Map.of("message", "No such container: " + handle));
            }
            // The two faces must AGREE: a refused stop is refused here too, as the
            // daemon's own 500, never a 204 that leaves the caller believing it settled.
            if (this.stopFails.contains(handle)) {
                this.calls.add("stop-refused:" + handle);
                return json(500, Map.of("message",
                    "REFUSED: the daemon will not stop " + handle));
            }
            unbind(workload);
            workload.running = false;
            this.calls.add("stop:" + handle);
            return response(204, "", "application/json");
        }
        if ("POST".equals(method) && "/containers/create".equals(path)) {
            String name = param(query, "name");
            if (this.workloads.containsKey(name)) {
                return json(409, Map.of("message", "Conflict: the name " + name + " is in use"));
            }
            Map<String, Object> request = parse(body);
            if (request.get("HostConfig") instanceof Map<?, ?> asked
                    && asked.get("Devices") instanceof List<?> devices) {
                for (Object device : devices) {
                    Object onHost = device instanceof Map<?, ?> entry ? entry.get("PathOnHost") : null;
                    if (onHost != null && this.missingDevices.contains(String.valueOf(onHost))) {
                        return json(500, Map.of("message", "error gathering device information while adding custom"
                            + " device \"" + onHost + "\": no such file or directory"));
                    }
                }
            }
            Workload created = new Workload(name, stringLabels(request.get("Labels")),
                String.valueOf(request.get("Image")), 0);
            Map<String, String> env = new LinkedHashMap<>();
            for (String entry : strings(request.get("Env"))) {
                int eq = entry.indexOf('=');
                env.put(eq < 0 ? entry : entry.substring(0, eq), eq < 0 ? "" : entry.substring(eq + 1));
            }
            created.env = Map.copyOf(env);
            created.user = request.get("User") == null ? null : String.valueOf(request.get("User"));
            created.longRunning = this.keptRunning.stream().anyMatch(name::startsWith);
            this.workloads.put(name, created);
            List<String> covered = new ArrayList<>();
            if (request.get("HostConfig") instanceof Map<?, ?> host) {
                for (String bind : strings(host.get("Binds"))) {
                    String[] parts = bind.split(":");
                    if (parts.length > 1) covered.add(parts[1]);
                }
                if (host.get("Mounts") instanceof List<?> mounts) {
                    for (Object mount : mounts) {
                        if (mount instanceof Map<?, ?> each && each.get("Target") != null) {
                            covered.add(String.valueOf(each.get("Target")));
                        }
                        // A named volume a mount names is made by that mount when the daemon does not hold it.
                        if (mount instanceof Map<?, ?> each && "volume".equals(each.get("Type"))
                                && each.get("Source") instanceof String source) {
                            mountVolume(name, String.valueOf(each.get("Target")), source);
                            this.volumes.putIfAbsent(source, each.get("VolumeOptions") instanceof Map<?, ?> options
                                ? stringLabels(options.get("Labels")) : Map.of());
                        }
                    }
                }
            }
            makeAnonymous(name, created.image, covered);
            this.createBodies.put(name, request);
            this.calls.add("create:" + name);
            samplePeaks();
            return json(201, Map.of("Id", name));
        }
        if ("POST".equals(method) && path.startsWith("/containers/") && path.endsWith("/start")) {
            String name = path.substring("/containers/".length(), path.length() - "/start".length());
            String taken = this.portTaken.remove(name);
            if (taken != null) {
                return json(500, Map.of("message", taken));
            }
            Workload workload = this.workloads.get(name);
            if (workload == null) {
                return json(404, Map.of("message", "No such container: " + name));
            }
            if (workload.longRunning) {
                // A workload's own container started again runs until it is stopped, as the runtime face starts it.
                workload.running = true;
                this.calls.add("start:" + name);
                return response(204, "", "application/json");
            }
            OneShotAnswer answer = this.nextOneShot != null ? this.nextOneShot : new OneShotAnswer(0, "", false,
                false);
            this.nextOneShot = null;
            this.outputs.put(name, answer.output());
            if (answer.hangs()) {
                workload.running = true;
                this.hanging.add(name);
            } else if (answer.awaited()) {
                workload.running = true;
                this.awaited.put(name, answer.exitCode());
            } else {
                workload.running = false;
                this.exitCodes.put(name, answer.exitCode());
            }
            this.calls.add("start:" + name);
            return response(204, "", "application/json");
        }
        if ("POST".equals(method) && path.startsWith("/containers/") && path.endsWith("/wait")) {
            String name = path.substring("/containers/".length(), path.length() - "/wait".length());
            Workload workload = this.workloads.get(name);
            if (workload == null) {
                return json(404, Map.of("message", "No such container: " + name));
            }
            this.calls.add("wait:" + name);
            Integer ends = this.awaited.remove(name);
            if (ends != null) {
                workload.running = false;
                this.exitCodes.put(name, ends);
            } else if (workload.running) {
                // The daemon answers nothing while it runs: its caller's read times out.
                throw new SocketTimeoutException("FakeDockerDaemon: " + name + " still runs");
            }
            return json(200, Map.of("StatusCode", this.exitCodes.getOrDefault(name, 0)));
        }
        if ("GET".equals(method) && path.startsWith("/containers/") && path.endsWith("/logs")) {
            String name = path.substring("/containers/".length(), path.length() - "/logs".length());
            if (!this.workloads.containsKey(name)) {
                return json(404, Map.of("message", "No such container: " + name));
            }
            return FakeContainerFiles.raw(200, Map.of("Content-Type", "application/vnd.docker.multiplexed-stream"),
                FakeContainerFiles.frame(1, this.outputs.getOrDefault(name, "")));
        }
        if ("DELETE".equals(method) && path.startsWith("/containers/")) {
            String handle = path.substring("/containers/".length());
            if (this.removalFails.contains(handle)) {
                return json(500, Map.of("message", "REFUSED: the daemon will not remove " + handle));
            }
            Workload workload = this.workloads.remove(handle);
            if (workload == null) {
                return json(404, Map.of("message", "No such container: " + handle));
            }
            unbind(workload);
            this.hanging.remove(handle);
            leaveLinkNetworks(handle);
            forgetContainer(handle, "true".equals(param(query, "v")));
            unmountVolumes(handle);
            this.calls.add("destroy:" + handle);
            return response(204, "", "application/json");
        }

        // -- execs -----------------------------------------------------------
        // A container that is absent or stopped refuses an exec the way the daemon does; a started exec answers
        // success with "hohenheim-ok" unless refuseNextExec scripted a refusal.
        if ("POST".equals(method) && path.startsWith("/containers/") && path.endsWith("/exec")) {
            String handle = path.substring("/containers/".length(), path.length() - "/exec".length());
            Workload workload = this.workloads.get(handle);
            if (workload == null) {
                return json(404, Map.of("message", "No such container: " + handle));
            }
            if (!workload.running) {
                return json(409, Map.of("message", "Container " + handle + " is not running"));
            }
            Map<String, Object> spec = parse(body);
            String id = "exec-" + this.execIds.incrementAndGet();
            this.createdExecs.put(id, new Exec(handle, strings(spec.get("Cmd")), strings(spec.get("Env"))));
            return json(201, Map.of("Id", id));
        }
        if ("POST".equals(method) && path.startsWith("/exec/") && path.endsWith("/start")) {
            String id = path.substring("/exec/".length(), path.length() - "/start".length());
            Exec exec = this.createdExecs.remove(id);
            if (exec == null) {
                return json(404, Map.of("message", "No such exec instance: " + id));
            }
            ExecAnswer standing = commandAnswerFor(exec);
            ExecAnswer answer = this.nextExecAnswer != null ? this.nextExecAnswer
                : standing != null ? standing : new ExecAnswer(0, "hohenheim-ok", "");
            this.nextExecAnswer = null;
            this.execs.add(exec);
            this.execExits.put(id, answer.exitCode());
            this.calls.add("exec:" + exec.handle());
            Runnable during = this.duringNextExec;
            this.duringNextExec = null;
            if (during != null) {
                during.run();
            }
            byte[] out = FakeContainerFiles.frame(1, answer.stdout());
            byte[] err = answer.stderr().isEmpty() ? new byte[0] : FakeContainerFiles.frame(2, answer.stderr());
            byte[] stream = new byte[out.length + err.length];
            System.arraycopy(out, 0, stream, 0, out.length);
            System.arraycopy(err, 0, stream, out.length, err.length);
            return FakeContainerFiles.raw(200, Map.of("Content-Type", "application/vnd.docker.raw-stream"), stream);
        }
        if ("GET".equals(method) && path.startsWith("/exec/") && path.endsWith("/json")) {
            String asked = path.substring("/exec/".length(), path.length() - "/json".length());
            if (this.runningExecs.contains(asked)) {
                return json(200, Map.of("Running", true));
            }
            Integer exit = this.execExits.get(asked);
            return exit == null ? json(404, Map.of("message", "No such exec instance"))
                : json(200, Map.of("ExitCode", exit, "Running", false));
        }

        // -- networks --------------------------------------------------------
        if ("/networks".equals(path) || path.startsWith("/networks/")) {
            return networks(method, path, body);
        }

        throw new IOException("FakeDockerDaemon: unhandled " + method + " " + path);
    }

    /** @return the host number a running container's first process has here: one per name, above any kernel's limit */
    public static long pidOf(@NonNull String handle) {
        return 5_000_000L + Math.floorMod(handle.hashCode(), 100_000) * 10L;
    }

    private @NonNull Map<String, Object> inspectOf(@NonNull Workload workload) {
        Map<String, Object> ports = new LinkedHashMap<>();
        if (workload.containerPort > 0 && workload.running) {
            ports.put(workload.containerPort + "/tcp", List.of(Map.of(
                "HostIp", "127.0.0.1", "HostPort", String.valueOf(workload.hostPort))));
        }
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("Running", workload.running);
        // The daemon's own answer to "is the process inside still alive": a container it
        // reports RUNNING with this flag set is exactly what the reuse lane must refuse.
        state.put("OOMKilled", this.workloadDead.contains(workload.name));
        state.put("Restarting", this.restarting.contains(workload.name));
        state.put("ExitCode", this.exitCodes.getOrDefault(workload.name, 0));
        state.put("Pid", workload.running ? pidOf(workload.name) : 0);
        if (this.hanging.contains(workload.name)) {
            Now.setOffset(Now.offset().plus(Duration.ofMinutes(31)));
        }
        Map<String, Object> inspect = new LinkedHashMap<>();
        inspect.put("Id", workload.name);
        inspect.put("Name", "/" + workload.name);
        inspect.put("Image", digestOf(workload.image));
        inspect.put("State", state);
        inspect.put("Config", Map.of("Image", workload.image, "Labels", workload.labels));
        inspect.put("NetworkSettings", Map.of("Ports", ports));
        List<Object> mounts = new ArrayList<>();
        this.volumeMounts.getOrDefault(workload.name, Map.of()).forEach((path, volume) -> mounts.add(Map.of(
            "Type", "volume", "Name", volume, "Destination", path)));
        inspect.put("Mounts", mounts);
        // What a create through the daemon API asked for, as the daemon answers it: what a helper's removal reads.
        Map<String, Object> body = this.createBodies.get(workload.name);
        if (body != null && body.get("HostConfig") != null) {
            inspect.put("HostConfig", body.get("HostConfig"));
        }
        return inspect;
    }

    /** A stable content-addressed identity per reference; the digest pin reads this. */
    public static @NonNull String digestOf(@NonNull String reference) {
        if (reference.startsWith("sha256:")) {
            return reference;
        }
        StringBuilder hex = new StringBuilder("sha256:");
        int hash = reference.hashCode();
        for (int i = 0; i < 8; i++) {
            hex.append(String.format("%08x", hash * (i + 1) + reference.length()));
        }
        return hex.toString();
    }

    @SuppressWarnings("unchecked")
    private static @NonNull Map<String, String> stringLabels(@Nullable Object labels) {
        Map<String, String> copy = new LinkedHashMap<>();
        if (labels instanceof Map<?, ?> map) {
            map.forEach((key, value) -> copy.put(String.valueOf(key), String.valueOf(value)));
        }
        return copy;
    }

    /** @return a JSON array's entries as text, empty for an absent one */
    private static @NonNull List<String> strings(@Nullable Object array) {
        List<String> entries = new ArrayList<>();
        if (array instanceof List<?> list) {
            for (Object entry : list) {
                entries.add(String.valueOf(entry));
            }
        }
        return entries;
    }

    private static @NonNull Map<String, Object> parse(@NonNull String json) throws IOException {
        try {
            return (Map<String, Object>) new Dry().parse(json);
        } catch (Exception malformed) {
            throw new IOException("FakeDockerDaemon: bad JSON body: " + json, malformed);
        }
    }

    /**
     * The network endpoints: a create names its block or takes one of the daemon's pools, and is refused as Docker
     * refuses it when the pools are spent or its block overlaps a network the daemon holds.
     */
    @SuppressWarnings("unchecked")
    private synchronized byte[] networks(@NonNull String method, @NonNull String path, @NonNull String body)
            throws IOException {
        if ("GET".equals(method) && "/networks".equals(path)) {
            return json(200, new ArrayList<>(this.networks.values()));
        }
        if ("POST".equals(method) && "/networks/create".equals(path)) {
            Map<String, Object> spec = parse(body);
            String name = String.valueOf(spec.get("Name"));
            Map<String, Object> asked = spec.get("IPAM") instanceof Map<?, ?> ipam
                && ipam.get("Config") instanceof List<?> configs && !configs.isEmpty()
                && configs.getFirst() instanceof Map<?, ?> config ? (Map<String, Object>) config : null;
            String subnet;
            String gateway;
            if (asked == null) {
                if (this.poolPicksLeft <= 0) {
                    return json(400, Map.of("message", "all predefined address pools have been fully subnetted"));
                }
                this.poolPicksLeft--;
                this.poolPicks++;
                subnet = "172." + (16 + this.poolPicks) + ".0.0/16";
                gateway = "172." + (16 + this.poolPicks) + ".0.1";
            } else {
                subnet = String.valueOf(asked.get("Subnet"));
                gateway = asked.get("Gateway") == null ? null : String.valueOf(asked.get("Gateway"));
                IpRanges.Range block = AccessRuleModel.parseNetwork(subnet);
                for (Map<String, Object> held : this.networks.values()) {
                    IpRanges.Range other = AccessRuleModel.parseNetwork(String.valueOf(ipamOf(held).get("Subnet")));
                    if (block != null && other != null
                            && (block.matches(other.network()) || other.matches(block.network()))) {
                        return json(403, Map.of("message",
                            "invalid pool request: Pool overlaps with other one on this address space"));
                    }
                }
            }
            Map<String, String> labels = spec.get("Labels") instanceof Map<?, ?> given
                ? (Map<String, String>) given : Map.of();
            this.networks.put(name,
                networkOf(name, labels, subnet, gateway, Boolean.TRUE.equals(spec.get("Internal"))));
            return json(201, Map.of("Id", name, "Warning", ""));
        }
        if ("POST".equals(method) && path.startsWith("/networks/") && path.endsWith("/connect")) {
            Map<String, Object> spec = parse(body);
            String network = path.substring("/networks/".length(), path.length() - "/connect".length());
            this.connectBodies.computeIfAbsent(network, any -> new LinkedHashMap<>()).put(
                String.valueOf(spec.get("Container")), spec.get("EndpointConfig") instanceof Map<?, ?> endpoint
                    ? (Map<String, Object>) endpoint : Map.of());
            return response(200, "", "text/plain");
        }
        String name = path.substring("/networks/".length());
        Map<String, Object> network = this.networks.get(name);
        if ("GET".equals(method) || "DELETE".equals(method)) {
            if (network == null) {
                return json(404, Map.of("message", "network " + name + " not found"));
            }
            if ("DELETE".equals(method)) {
                this.networks.remove(name);
                return response(204, "", "text/plain");
            }
            return json(200, network);
        }
        throw new IOException("FakeDockerDaemon: unhandled " + method + " " + path);
    }

    /** One network as the daemon's inspect and list answer it. */
    private static @NonNull Map<String, Object> networkOf(@NonNull String name, @NonNull Map<String, String> labels,
                                                          @NonNull String subnet, @Nullable String gateway,
                                                          boolean internal) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("Subnet", subnet);
        if (gateway != null) {
            config.put("Gateway", gateway);
        }
        Map<String, Object> network = new LinkedHashMap<>();
        network.put("Name", name);
        network.put("Id", name);
        network.put("Driver", "bridge");
        network.put("EnableIPv6", false);
        network.put("Internal", internal);
        network.put("Labels", Map.copyOf(labels));
        network.put("IPAM", Map.of("Driver", "default", "Config", List.of(config)));
        network.put("Containers", Map.of());
        return network;
    }

    private static @NonNull Map<?, ?> ipamOf(@NonNull Map<String, Object> network) {
        return network.get("IPAM") instanceof Map<?, ?> ipam && ipam.get("Config") instanceof List<?> configs
            && !configs.isEmpty() && configs.getFirst() instanceof Map<?, ?> config ? config : Map.of();
    }

    private static @NonNull String param(@NonNull String query, @NonNull String name) {
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return java.net.URLDecoder.decode(pair.substring(eq + 1),
                    StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private static byte[] json(int status, @NonNull Object payload) {
        return response(status, Json.stringify(payload), "application/json");
    }

    private static byte[] response(int status, @NonNull String body,
                                   @NonNull String contentType) {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + (status < 400 ? "OK" : "Error") + "\r\n"
            + "Content-Type: " + contentType + "\r\n"
            + "Content-Length: " + payload.length + "\r\n"
            + "Connection: close\r\n\r\n";
        byte[] headBytes = head.getBytes(StandardCharsets.ISO_8859_1);
        byte[] raw = new byte[headBytes.length + payload.length];
        System.arraycopy(headBytes, 0, raw, 0, headBytes.length);
        System.arraycopy(payload, 0, raw, headBytes.length, payload.length);
        return raw;
    }

    /** The instance handle spelling every assertion here shares. */
    public static @NonNull String handleOf(int instanceId) {
        return be.elevenways.hohenheim.server.ControllerScope.handle(
            be.elevenways.hohenheim.server.ControllerScope.KIND_INSTANCE, instanceId);
    }
}
