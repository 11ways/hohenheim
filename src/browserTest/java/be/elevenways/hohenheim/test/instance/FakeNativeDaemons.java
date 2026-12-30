package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.ConsoleKind;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.HostPreparation;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.RuntimeImages;
import be.elevenways.hohenheim.server.runtime.ConsoleStream;
import be.elevenways.hohenheim.server.runtime.ConsoleStreamSupport;
import be.elevenways.hohenheim.server.runtime.DeviceAttachSupport;
import be.elevenways.hohenheim.server.runtime.GuestSwap;
import be.elevenways.hohenheim.server.runtime.GuestAddressSupport;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.FileStagingSupport;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.ImageIdentity;
import be.elevenways.hohenheim.server.runtime.LinkNetworkSupport;
import be.elevenways.hohenheim.server.runtime.LandingCreateSupport;
import be.elevenways.hohenheim.server.runtime.InstallSupport;
import be.elevenways.hohenheim.server.runtime.AppUpdateSupport;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.WorkloadAttribution;
import be.elevenways.hohenheim.server.runtime.WorkloadAttribution.WorkloadClaim;
import be.elevenways.hohenheim.server.runtime.WorkloadLiveness;
import be.elevenways.hohenheim.server.runtime.DockerStatsFeed;
import be.elevenways.hohenheim.server.runtime.StatsFeed;
import be.elevenways.hohenheim.server.runtime.StatsStreamSupport;
import be.elevenways.hohenheim.server.runtime.VolumeSnapshotSupport;
import be.elevenways.hohenheim.test.docker.ContainerFolderRemoval;
import be.elevenways.hohenheim.source.GitProviderRefField;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * The shared in-memory "daemons" every daemon-free instance journey runs against: three
 * fake instance kinds over ONE workload store -- native snapshots + install steps
 * ({@link FakeNativeKind}), controller-side volume snapshots
 * ({@link FakeVolumeSnapshotKind}), and a driver that supports NEITHER
 * ({@link FakeVolumeKind}, the "refused by name" lane) -- whose workloads live in a
 * per-host-name map this class owns.
 *
 * AIDEV-NOTE: shared rather than copied. Kinds register into the ONE global InstanceKinds
 * registry, so two test classes each declaring their own `hohenheim:fake_native` would
 * collide in a shared fork -- the registration here is idempotent and there is exactly
 * one definition of what a fake workload is.
 */
public final class FakeNativeDaemons {

    /** name -> handle -> workload; the fake daemons, keyed by HOST record name. */
    static final Map<String, Map<String, FakeWorkload>> DAEMONS = new ConcurrentHashMap<>();

    /**
     * name -> volume name -> volume; the daemons' NAMED VOLUME stores, keyed by HOST
     * record name. Deliberately separate from the workload map: on the Docker tier a
     * named volume OUTLIVES its container (destroy keeps volumes), and that split is
     * what the volume-transport migration tests must be able to observe.
     */
    static final Map<String, Map<String, FakeVolume>> VOLUME_STORES = new ConcurrentHashMap<>();

    /** Where the fake daemons keep a guest's backup holds: real folders of this machine, which a real helper binds. */
    public static final Path GUEST_HOLDS = Path.of("build", "fake-guest-holds").toAbsolutePath();

    /**
     * Where the fake daemons keep a guest made empty to be filled ({@code createEmpty}): its own real folder, which a
     * real helper fills as root, so the test that fills one removes it (ContainerFolderRemoval).
     */
    public static final Path GUEST_FOLDERS = Path.of("build", "fake-guest-folders").toAbsolutePath();

    /** The idmap the next guest made empty is given instead of {@code []}, once: a test plants a different one. */
    public static final AtomicReference<String> EMPTY_IDMAP = new AtomicReference<>();

    /** Runs once a {@code createEmpty} landed its workload: a test's process death right after it is made. */
    public static final AtomicReference<Runnable> AFTER_EMPTY = new AtomicReference<>();

    /** While above 0, every guest made empty is a virtual machine whose root disk holds this many bytes. */
    public static final AtomicLong EMPTY_MACHINE_BYTES = new AtomicLong();

    /**
     * name -> link handles present; the daemons' LINK NETWORKS, keyed by HOST record
     * name. The fake volume runtime implements {@link LinkNetworkSupport} because the
     * real Docker driver does: without it, a missing pair gate in the migration lane
     * would be masked by {@code game_link_unsupported} in tests while the REAL driver
     * would silently mint a second link network on the destination.
     */
    static final Map<String, Set<String>> LINK_NETWORKS = new ConcurrentHashMap<>();

    /** The database the scripted streams belong to: a fresh one restarts instance ids, so its handles recur. */
    private static @Nullable SqlDatasource streamsDatabase;

    private FakeNativeDaemons() {
    }

    /** Register both fake kinds (idempotent) and make sure this host has a daemon map. */
    public static void register() {
        followDatabase();
        FakeNativeKind.register();
    }

    /** @return the migratable fake kind's id, for fixtures outside this package that store a workload of it */
    public static @NonNull Identifier nativeKind() {
        return FakeNativeKind.ID;
    }

    /**
     * Drops the scripted streams and the daemons' workloads, volumes and link networks of the previous database once
     * a fresh one is in place.
     *
     * AIDEV-NOTE: a fresh database restarts instance ids, so a handle of the last one recurs: a workload a class left
     * on a host of the same name (the same class again in a warm worker, or a sibling sharing its fixture) answered
     * the next one's deploy check and copy as "already exists". The maps are emptied in place, since a runtime holds
     * its host's maps.
     */
    private static synchronized void followDatabase() {
        SqlDatasource current = HohenheimDatabase.datasource();
        if (current != streamsDatabase) {
            streamsDatabase = current;
            resetStreams();
            STARTS.clear();
            DAEMONS.values().forEach(Map::clear);
            VOLUME_STORES.values().forEach(Map::clear);
            LINK_NETWORKS.values().forEach(Set::clear);
        }
    }

    /** The fake daemon of a host record, created on first use. */
    public static Map<String, FakeWorkload> daemonOf(int serverId) {
        followDatabase();
        return DAEMONS.computeIfAbsent(HostModel.nameOf(serverId),
            name -> new ConcurrentHashMap<>());
    }

    /** The handle the fake kinds spell for an instance id. */
    public static String handleOf(int instanceId) {
        followDatabase();
        return "fake-instance-" + instanceId;
    }

    /**
     * Pushes one Docker NDJSON stats reading into the stats stream the hub opened for an instance, for a test in
     * another package or process (a linked server's journey).
     *
     * @return false when the hub holds no stats stream of it
     */
    public static boolean pushStats(int instanceId, @NonNull String reading) {
        ScriptedStream stream = STATS_STREAMS.get(handleOf(instanceId));
        if (stream == null) {
            return false;
        }
        stream.push(reading + "\n");
        return true;
    }

    /** @return whether the hub opened a stats stream of an instance that is still open */
    public static boolean statsOpen(int instanceId) {
        ScriptedStream stream = STATS_STREAMS.get(handleOf(instanceId));
        return stream != null && !stream.isClosed();
    }

    /**
     * Prints text on the console the hub attached to for an instance, for a test in another package or process (a
     * linked server's journey).
     *
     * @return false when the hub holds no console of it
     */
    public static boolean pushConsole(int instanceId, @NonNull String text) {
        ScriptedStream stream = CONSOLE_STREAMS.get(handleOf(instanceId));
        if (stream == null) {
            return false;
        }
        stream.push(text);
        return true;
    }

    /**
     * @return what a file staged into an instance's workload on a host holds, for a test in another package or process
     *         (a linked server's journey); null while nothing is staged at that path
     */
    public static @Nullable String stagedFile(int serverId, int instanceId, @NonNull String path) {
        FakeWorkload workload = daemonOf(serverId).get(handleOf(instanceId));
        return workload == null ? null : workload.files.get(path);
    }

    /** The volume store of a host record, created on first use. */
    public static Map<String, FakeVolume> volumesOf(int serverId) {
        followDatabase();
        return VOLUME_STORES.computeIfAbsent(HostModel.nameOf(serverId),
            name -> new ConcurrentHashMap<>());
    }

    /** The materialized volume name the fake volume kind spells for one logical volume. */
    static String volumeNameOf(int instanceId, String logicalName) {
        return handleOf(instanceId) + "-" + logicalName;
    }

    /** The link networks of a host record, created on first use. */
    static Set<String> linkNetworksOf(int serverId) {
        followDatabase();
        return LINK_NETWORKS.computeIfAbsent(HostModel.nameOf(serverId),
            name -> ConcurrentHashMap.newKeySet());
    }

    public static final class FakeWorkload {
        public final Map<String, String> data = new LinkedHashMap<>();
        public final List<String> snapshots = new ArrayList<>();
        public boolean running;
        boolean statusUnavailable;
        /** How many coming status reads go unanswered (UNREACHABLE) before the daemon answers again. */
        int unansweredStatusReads;
        /** How many coming exit reads still answer that it runs, once it ended: a daemon recording an exit late. */
        int lateExitReads;
        boolean claimUnavailable;
        boolean probeUnavailable;
        int probes;
        /** The kernel OOM-killed the workload while the container kept running (sticky until a start). */
        boolean oomKilled;
        Identifier ownerModel;
        String ownerId;
        /** Created with a pseudo-terminal (the spec's {@code tty}); see {@link #geometry}. */
        boolean tty;
        /** The last {@code cols x rows} a resize set, or null when nobody sized it. */
        String geometry;
        /** Install-media drives, device name to ISO volume: an export carries them, an import lands them. */
        final Map<String, String> cdroms = new LinkedHashMap<>();
        /** Extra network interfaces by device name: an export carries them, an import lands them. */
        final List<String> nics = new ArrayList<>();
        /** The storage pool the spec it was made or imported under named, null for the daemon's default. */
        public String storagePool;
        /** The driver of its pool as its daemon names it: what a backup to a repository judges it by. */
        public String poolDriver = "btrfs";
        /** Whether it is a virtual machine rather than a system container. */
        public boolean machine;
        /**
         * Data disks, device name to the volume (in the host's volume store) they point at; the pool each lies in is
         * its volume's ({@link FakeVolume#pool}).
         */
        public final Map<String, String> disks = new LinkedHashMap<>();
        /** Config files staged into it, container path to content. */
        final Map<String, String> files = new LinkedHashMap<>();
        /** The workload its definition was written for: its own handle, or the stand-in's a refresh copied over it. */
        public String definedFor;
        /** What the daemon measures its export to write, as Incus reads its root disk's use; null for unread. */
        public Long exportBytes;
        /** Its {@code volatile.last_state.idmap} as its daemon answers it. */
        public String idmap = "[]";
        /** A machine's root disk size as its daemon declares it, null for none: its hold's {@code root.img}. */
        public Long rootBytes = 4L << 20;
        /** Its hold's {@code root.img} length when longer than {@link #rootBytes} (a larger template), null for equal. */
        public Long imageBytes;
        /** Whether a machine ran once: only then does its hold carry its firmware variables and TPM state. */
        public boolean ran = true;
        /** The state files of a machine its hold lacks, as a test plants them: none by default. */
        public final Set<String> stateLeftOut = ConcurrentHashMap.newKeySet();
        /**
         * A system container's root size limit as btrfs holds it, its subvolume's referenced limit; null for none. Its
         * helper says it (GuestSwap#ROOM) only while {@link #SUBVOLUME_SWAP} makes its pool btrfs with quotas.
         */
        public Long rootLimit;
        /** What btrfs reads a system container's subvolume to reference, as its helper says it; null for unread. */
        public Long referenced = 4096L;
        /** Files a test plants beside the guest in its hold, as an archive no hold of Incus makes: none by default. */
        public final Set<String> heldBeside = ConcurrentHashMap.newKeySet();
        /** A machine's state files found in its folder at its last start, as Incus would have found them. */
        public final List<String> stateAtStart = new java.util.concurrent.CopyOnWriteArrayList<>();
    }

    /**
     * Handles whose daemon REFUSES TO ANSWER: {@code status} reports UNREACHABLE for
     * them, never ABSENT.
     *
     * AIDEV-NOTE: every fake must be able to say "I do not know", and this one could not.
     * ABSENT and UNREACHABLE are distinct identities on {@link ContainerState} precisely
     * because conflating them is a real defect class -- a status reconciler that
     * downgrades a workload because a host was briefly unaddressable -- and a fake that
     * can only answer ABSENT makes that defect untestable.
     */
    static final Set<String> UNREACHABLE_HANDLES = ConcurrentHashMap.newKeySet();

    /** The servers whose daemon cannot be asked, about a workload or for itself, by name: what the connection says. */
    static final Map<String, String> UNASKED_SERVERS = new ConcurrentHashMap<>();

    /** One named daemon volume: owner labels stamped at create, contents keyed strings. */
    public static final class FakeVolume {
        public final Map<String, String> data = new LinkedHashMap<>();
        Identifier ownerModel;
        String ownerId;
        /** The declared size of a data disk volume; 0 for a named Docker-tier volume. */
        public int sizeGb;
        /** What the daemon says the volume holds, its contents' own size while null; a journey makes it large. */
        Long countedBytes;
        /** The pool it lies in, null for the fake's own ({@link #FAKE_POOL}). */
        public String pool;
    }

    /**
     * Whether the native runtime exports its data disks with a backup; false writes the archive an older build wrote,
     * whose export only names its disks.
     */
    static final AtomicBoolean EXPORTS_DISKS = new AtomicBoolean(true);

    /**
     * Hosts holding this controller's extra-NIC bridge: an extra interface's attach ensures it, and an import whose
     * definition carries one is refused where it is missing, as a real daemon validates every device of an import.
     */
    static final Set<String> EXTRA_BRIDGES = ConcurrentHashMap.newKeySet();

    // -- the observability lanes ----------------------------------------------
    // AIDEV-NOTE: stats and console live HERE rather than in a second fake because they
    // are DRIVER CAPABILITIES of the same workload, exactly as they are on the real
    // drivers: the hub asks the resolved runtime whether it implements the lane, so a
    // separate harness would have to re-fake the whole runtime to be asked at all.
    // FakeVolumeKind deliberately keeps exposing neither, which is what makes "a driver
    // without the lane is refused BY NAME" testable.

    /** handle -> the stream {@code openStats} last handed out; the test pushes into it. */
    public static final Map<String, ScriptedStream> STATS_STREAMS = new ConcurrentHashMap<>();

    /** handle -> the stream {@code openConsole} last handed out. */
    static final Map<String, ScriptedStream> CONSOLE_STREAMS = new ConcurrentHashMap<>();

    /** handle -> per line, what its console prints after it ({@link ScriptedStream}); kept across its streams. */
    static final Map<String, Map<String, String>> CONSOLE_ANSWERS = new ConcurrentHashMap<>();

    /**
     * The instance's console prints {@code printed} after {@code line} (empty for nothing), and is then quiet: a typed
     * line's reader is answered at once, its window passed on the moved clock, which {@link #resetStreams} puts back.
     *
     * @param printed what the console prints, ending in a line break as a server's lines do
     */
    public static void answerOnConsole(int instanceId, @NonNull String line, @NonNull String printed) {
        CONSOLE_ANSWERS.computeIfAbsent(handleOf(instanceId), handle -> new ConcurrentHashMap<>())
            .put(line.strip(), printed);
    }

    /** handles whose stats open must FAIL: a stats read that never answers. */
    static final Set<String> STATS_FAILS = ConcurrentHashMap.newKeySet();

    /** handles whose one-shot console tail must FAIL: the daemon cannot be asked. */
    static final Set<String> TAIL_FAILS = ConcurrentHashMap.newKeySet();

    /** handle -> what the one-shot console tail answers. */
    public static final Map<String, String> TAILS = new ConcurrentHashMap<>();

    /** handle -> the interfaces the daemon reports for the running guest, as a lease or a guest agent gave them. */
    public static final Map<String, List<GuestAddressSupport.GuestInterface>> GUEST_INTERFACES =
        new ConcurrentHashMap<>();

    /** The handles of running guests whose own system reports nothing to the daemon (no guest agent answers). */
    public static final Set<String> SILENT_GUESTS = ConcurrentHashMap.newKeySet();

    /** handle -> the grace the newest stop of that workload gave it, in seconds. */
    static final Map<String, Integer> STOP_GRACES = new ConcurrentHashMap<>();

    /** Whether the fake's console is exclusive, the Incus shape: one console per workload. */
    static volatile boolean exclusiveConsoles;

    /** Whether the fake's console only opens on a running workload, the Incus shape: the watch attaches after start. */
    static volatile boolean deferredConsoles;

    /**
     * Consumed by the next {@code createSnapshot}: a writer that appears while the
     * daemon is taking the capture, on the caller's thread and datasource scope. That
     * window is minutes long in production and the snapshot's note is editable through
     * the admin form for all of it.
     */
    static final AtomicReference<Runnable> DURING_SNAPSHOT = new AtomicReference<>();

    /**
     * Consumed by the next {@code restoreSnapshot}: whatever the daemon's rollback does in
     * the middle of the restore window, on the caller's thread -- a named refusal thrown
     * from here is what must never leave the record {@code restoring}.
     */
    static final AtomicReference<Runnable> DURING_RESTORE = new AtomicReference<>();

    /**
     * Consumed by the next {@code rowDevices}: whatever fails while a restore's device check reads the definition, on
     * the caller's thread (an unforeseen RuntimeException, which the check takes as doubt).
     */
    static final AtomicReference<Runnable> DURING_DEVICE_READ = new AtomicReference<>();

    /**
     * Consumed by the next {@code start}: whatever arrives while the daemon starts the workload, on the caller's
     * thread and inside the operation that started it (a rival asking for the same record).
     */
    public static final AtomicReference<Runnable> DURING_START = new AtomicReference<>();

    /** Every start the fake daemons took, as the handles in the order they were taken. */
    public static final List<String> STARTS = new CopyOnWriteArrayList<>();

    /** Consumed by the next {@code start}: the daemon's refusal of it, thrown before the workload runs. */
    public static final AtomicReference<IOException> FAIL_NEXT_START = new AtomicReference<>();

    /**
     * Handles whose daemon stopped them by going down and leaves their start to Hohenheim, as an Incus daemon told
     * {@code boot.autostart} false keeps {@code volatile.last_state.power} RUNNING (InstanceRuntime.stoppedByItsServer).
     */
    public static final Set<String> STOPPED_BY_SERVER = ConcurrentHashMap.newKeySet();

    /** Every start policy a fake daemon was told, as "server: true" (Hohenheim starts) or "server: false". */
    public static final List<String> START_POLICIES = new CopyOnWriteArrayList<>();

    /** Per handle, whether its last create or converge told the daemon to leave its start to Hohenheim. */
    public static final Map<String, Boolean> CONTROLLER_STARTS = new ConcurrentHashMap<>();

    /** Handles whose workload's health check passes while it runs; a journey adds and clears its own. */
    public static final Set<String> HEALTHY_HANDLES = ConcurrentHashMap.newKeySet();

    /** Handles whose workload runs but never serves (the kind's awaitServing fails); a journey adds and clears its own. */
    public static final Set<String> NEVER_SERVING = ConcurrentHashMap.newKeySet();

    /** Per handle whose serving was awaited, the starts the fake daemons had taken at that moment. */
    public static final Map<String, List<String>> SERVED_AFTER = new ConcurrentHashMap<>();

    /**
     * @return every workload the fake daemon of a server holds, as {@code handle=running} or {@code handle=stopped},
     *         comma-separated in handle order: what outlives a stopped controller, for its next process
     */
    public static @NonNull String stateOf(int serverId) {
        List<String> held = new ArrayList<>();
        daemonOf(serverId).forEach((handle, workload) -> held.add(handle + "=" + (workload.running
            ? "running" : "stopped")));
        held.sort(String::compareTo);
        return String.join(",", held);
    }

    /**
     * The daemon a stopped controller left, as {@link #stateOf} said it, put back for the next controller process:
     * each workload owned by its instance record.
     */
    public static void restore(int serverId, @NonNull String state) {
        Map<String, FakeWorkload> daemon = daemonOf(serverId);
        for (String entry : state.split(",")) {
            if (entry.isBlank()) {
                continue;
            }
            String[] parts = entry.split("=");
            FakeWorkload workload = new FakeWorkload();
            OwnerLabels.Owner owner = OwnerLabels.parse(OwnerLabels.of(InstanceModel.MODEL_ID,
                Integer.parseInt(parts[0].substring("fake-instance-".length()))));
            workload.ownerModel = owner.model();
            workload.ownerId = owner.id();
            workload.running = "running".equals(parts[1]);
            daemon.put(parts[0], workload);
        }
    }

    /** The server went down and came back: every workload its fake daemon holds is stopped, the starts counted anew. */
    public static void serverWentDown(int serverId) {
        daemonOf(serverId).values().forEach(workload -> workload.running = false);
        STARTS.clear();
    }

    /** "host image" pairs whose runtime image the fake host has built; a journey adds and clears its own. */
    public static final Set<String> RUNTIME_IMAGES_BUILT = ConcurrentHashMap.newKeySet();

    /** "host image" pairs whose pull the fake host's daemon refuses; a journey adds and clears its own. */
    public static final Set<String> IMAGES_UNPULLABLE = ConcurrentHashMap.newKeySet();

    /** Consumed by the next runtime image build on a fake host: runs first on the building thread; a throw fails it. */
    public static final AtomicReference<Runnable> DURING_IMAGE_BUILD = new AtomicReference<>();

    /** The handle suffix of an in-place restore's stand-in, the Incus lane's. */
    static final String STAND_IN = NativeSnapshotSupport.STAND_IN_SUFFIX;

    /**
     * Consumed by the next {@code replaceFromBackup}: the step ({@code root}, {@code disk} after the first carried
     * disk, {@code definition}) after which it stops as a process death would, leaving everything as it is.
     */
    static final AtomicReference<String> CUT_OFF_AFTER = new AtomicReference<>();

    /**
     * Consumed by the next {@code replaceFromBackup}: once the stand-in landed and before anything of the workload is
     * replaced, the replace is refused with this, as the root's judgement refuses a backup that does not fit.
     */
    static final AtomicReference<RuntimeException> REFUSE_REPLACE = new AtomicReference<>();

    /** Consumed by the next {@code returnTo}: the daemon refuses to put the way back. */
    static final AtomicBoolean FAIL_RETURN = new AtomicBoolean();

    /**
     * Consumed by the next {@code replaceFromStandIn}: the copy fails half way as a full pool fails Incus's refresh,
     * the workload holding the stand-in's first entry over its own.
     */
    public static final AtomicBoolean FAIL_SWAP = new AtomicBoolean();

    /**
     * Consumed by the next refresh of {@code replaceFromStandIn}: the copy drops the workload's way back snapshot, as
     * a refresh that syncs the source's snapshots over the target's own (no {@code instance_only}) would.
     */
    public static final AtomicBoolean DROP_WAY_BACK = new AtomicBoolean();

    /** While set, the helper says a machine's pools cannot clone without writing, so its swap is a refresh. */
    public static final AtomicBoolean CANNOT_REFLINK = new AtomicBoolean();

    /** While set, the helper's probe does not answer (a helper older than the verb, a host unreached). */
    public static final AtomicBoolean PROBE_UNANSWERED = new AtomicBoolean();

    /** While set, a system container's refresh is not measured (a helper older than 71, a pool not btrfs). */
    public static final AtomicBoolean REFRESH_UNMEASURED = new AtomicBoolean();

    /** While set, a system container's pool is btrfs and its helper (since 72) offers the swap by its subvolume. */
    public static final AtomicBoolean SUBVOLUME_SWAP = new AtomicBoolean();

    /**
     * While set, a system container's server has no privileged helper: its probe and measure answer only the shell's
     * words for that (PrivilegedHelper#MISSING), so they say no room, whatever its pool.
     */
    public static final AtomicBoolean HELPER_MISSING = new AtomicBoolean();

    /**
     * While set, a system container's pool says its count is not kept, so its helper reads none of its root figures
     * ("unread"), and each ask of its pool is counted in {@link #POOL_RECOUNTS}, as IncusRootDiskCount#countsAgain asks
     * it to be counted again.
     */
    public static final AtomicBoolean POOL_UNCOUNTED = new AtomicBoolean();

    /** The pool counts a swap asked for, where {@link #POOL_UNCOUNTED} said its pool's count is not kept. */
    public static final AtomicInteger POOL_RECOUNTS = new AtomicInteger();

    /** @return the pool a swap asks where root figures were not read, as {@link #POOL_UNCOUNTED} says it stands */
    private static GuestSwap.@NonNull PoolCount poolCount() {
        return () -> {
            if (!POOL_UNCOUNTED.get()) {
                return false;
            }
            POOL_RECOUNTS.incrementAndGet();
            return true;
        };
    }

    /**
     * Consumed by the next swap by subvolume: {@code before} fails it before the exchange (the guest as it was, as the
     * helper's exit 5), {@code after} once the exchange was made.
     */
    public static final AtomicReference<String> FAIL_SUBVOLUME = new AtomicReference<>();

    /**
     * The entries Incus's refresh finds alike by their size and modification time, as its rsync's quick check does:
     * a refresh leaves the guest's own content in each, whatever the stand-in holds.
     */
    public static final Set<String> QUICK_CHECK_ALIKE = ConcurrentHashMap.newKeySet();

    /** The handles of the containers whose old subvolume a swap left aside and no drop removed yet. */
    public static final Set<String> ASIDE = ConcurrentHashMap.newKeySet();

    /**
     * The disk whose size the daemon does not answer, {@code root} or a data disk's device; null for none.
     */
    public static final AtomicReference<String> SIZE_UNREAD = new AtomicReference<>();

    /** A state file the helper's probe refuses, as a helper whose list lacks it would (exit 77); null for none. */
    public static final AtomicReference<String> REFUSED_STATE = new AtomicReference<>();

    /**
     * Why the helper's probe says a refresh once the machine's stand-in stands (as for a stand-in whose firmware
     * variables link names no firmware variables file), null for none: the stand-in's files fit its reflink.
     */
    public static final AtomicReference<String> STAND_IN_REFUSED = new AtomicReference<>();

    /**
     * Consumed by the next swap by reflink: {@code before} fails it before the first rename (every part removed, the
     * guest as it was, as the helper's exit 5), {@code after} once every part was renamed over its file.
     */
    public static final AtomicReference<String> FAIL_REFLINK = new AtomicReference<>();

    /**
     * Each swap as the daemon or helper did it: {@code reflink <file>} per file cloned in, {@code refresh <guest>},
     * {@code subvolume <guest>}, and {@code drop <guest>} for the old subvolume removed.
     */
    public static final List<String> SWAPS = new CopyOnWriteArrayList<>();

    /** Consumed by the next {@code copyFrom}: run once the copy's disks and machine exist, on the caller's thread. */
    static final AtomicReference<Runnable> DURING_COPY = new AtomicReference<>();

    /** Consumed by the next {@code copyFrom}: it fails once the copy's disks and machine exist, leaving them. */
    static final AtomicBoolean FAIL_COPY = new AtomicBoolean();

    /** Consumed by the next {@code copyFrom}: run first with the copy's spec, before any name is looked at. */
    static final AtomicReference<Consumer<InstanceSpec>> BEFORE_COPY = new AtomicReference<>();

    /**
     * Consumed by the next landing of a restore to a new app ({@code importBackup}, {@code createLanding}): run first
     * with its spec, before any name is looked at.
     */
    public static final AtomicReference<Consumer<InstanceSpec>> BEFORE_LANDING = new AtomicReference<>();

    /** image -> the container paths it declares as volumes (a Dockerfile's VOLUME), which the volume lane keeps. */
    public static final Map<String, List<String>> IMAGE_VOLUMES = new ConcurrentHashMap<>();

    /**
     * server name -> the build of every image its volume daemon holds: a server whose image of a tag is another
     * build than the other servers' (pulled at another time) reports another identity for it. Unset, one build.
     */
    public static final Map<String, String> IMAGE_BUILDS = new ConcurrentHashMap<>();

    /** The server names whose volume daemon reports no identity for its images, as a driver without one would. */
    public static final Set<String> IMAGE_UNREPORTED = ConcurrentHashMap.newKeySet();

    /** The pool every fake volume a copy makes is noted in: the fake daemon keeps volumes in one map. */
    static final String FAKE_POOL = "default";

    /** Consumed by the next {@code keepWayBack}: run before the way back is kept, on the caller's thread. */
    static final AtomicReference<Runnable> DURING_WAY_BACK = new AtomicReference<>();

    /**
     * Consumed by the next {@code keepWayBack} of an in-place restore (its name {@code hib-restore-...}), never by a
     * backup's hold: the daemon refuses that way back.
     */
    public static final AtomicReference<RuntimeException> REFUSE_RESTORE_WAY_BACK = new AtomicReference<>();

    /** Consumed by the next {@code importBackup}: run before the import lands, on the caller's thread. */
    static final AtomicReference<Runnable> DURING_IMPORT = new AtomicReference<>();

    /** Consumed by the next {@code takeBack} of a stand-in ({@link #STAND_IN}): it is refused, nothing taken back. */
    public static final AtomicReference<IOException> FAIL_TAKE_BACK = new AtomicReference<>();

    /** Where every export, disk export and import of a guest was written or read, in order, for a test to clear. */
    static final List<Path> WORK_PATHS = new CopyOnWriteArrayList<>();

    /** Consumed by the next {@code exportBackup}: run once its file is written, on the caller's thread. */
    static final AtomicReference<Runnable> DURING_EXPORT = new AtomicReference<>();

    /**
     * handle -> how many times a runtime was asked to destroy it since a workload was last created under it (by create
     * or a backup import, both through {@code land}), so a refusal can prove it touched nothing; handles repeat across
     * tests sharing a JVM, so creation restarts the count.
     */
    static final Map<String, Integer> DESTROY_CALLS = new ConcurrentHashMap<>();

    // -- the install lane -----------------------------------------------------

    /**
     * handle -> every install script this daemon ran there, in order. The install
     * workload is a SIBLING of the instance's own: it runs whether or not the workload
     * itself still exists, which is precisely what a clear reinstall depends on.
     */
    public static final Map<String, List<String>> INSTALL_RUNS = new ConcurrentHashMap<>();

    /** handle -> the environment the last install run received (the instance variables). */
    static final Map<String, Map<String, String>> INSTALL_ENV = new ConcurrentHashMap<>();

    /** Handles whose install script must EXIT NON-ZERO: a failing install step. */
    public static final Set<String> INSTALL_FAILS = ConcurrentHashMap.newKeySet();

    /** handle -> every update script an app update ran inside that running workload, in order. */
    static final Map<String, List<String>> UPDATE_RUNS = new ConcurrentHashMap<>();

    /** @return the update scripts app updates ran inside the instance's workload, in order */
    public static List<String> updateRunsOf(int instanceId) {
        return List.copyOf(UPDATE_RUNS.getOrDefault(handleOf(instanceId), List.of()));
    }

    /** Forget every recorded install run; call between journeys. */
    public static void resetInstalls() {
        INSTALL_RUNS.clear();
        INSTALL_ENV.clear();
        UPDATE_RUNS.clear();
        INSTALL_FAILS.clear();
    }

    /** Forget every scripted stream and failure; call between journeys. */
    public static void resetStreams() {
        STATS_STREAMS.values().forEach(ScriptedStream::close);
        CONSOLE_STREAMS.values().forEach(ScriptedStream::close);
        STATS_STREAMS.clear();
        CONSOLE_STREAMS.clear();
        STATS_FAILS.clear();
        TAIL_FAILS.clear();
        TAILS.clear();
        GUEST_INTERFACES.clear();
        SILENT_GUESTS.clear();
        CONSOLE_ANSWERS.clear();
        exclusiveConsoles = false;
        deferredConsoles = false;
        ScriptedStream.restoreClock();
    }

    /**
     * A driver stream whose frames the TEST writes: {@link #push} delivers one chunk to
     * whoever is blocked in {@link #next()}, and {@link #close()} unblocks it the way the
     * real streams do. A console can be scripted per line ({@link #answer}, shared by every stream its daemon opens
     * for that workload): the line's printed text follows it, and then the console is quiet, which the stream says by
     * moving the clock past a typed line's reading window once its pump took that text, so a reader never waits it out
     * in real time ({@link InstanceConsoles#PRINTED_WINDOW}); {@link #restoreClock} puts the clock back.
     */
    public static final class ScriptedStream implements ConsoleStream {

        /** The frame that says the scripted answer is all said: taken by the pump, it moves the clock. */
        private static final byte[] SAID = new byte[] {0};

        /** The clock offset before the first scripted quiet moved it, null while none did. */
        private static Duration offsetBefore;

        private final BlockingQueue<byte[]> frames = new LinkedBlockingQueue<>();
        private final List<String> stdinWrites = new ArrayList<>();
        private final Map<String, String> answers;
        private volatile boolean closed;
        private volatile ConsoleStream.Termination termination = ConsoleStream.Termination.CONSUMER_CLOSED;
        private volatile @Nullable String exitsOn;

        /** A stream answering no line by itself. */
        ScriptedStream() {
            this(Map.of());
        }

        /** @param answers per line (stripped), what the console prints after it; a map its daemon keeps scripting */
        public ScriptedStream(@NonNull Map<String, String> answers) {
            this.answers = answers;
        }

        /** The workload exits once this line reaches its stdin, as a game server does on its stop command. */
        void exitOn(@NonNull String line) {
            this.exitsOn = line;
        }

        /** Deliver one output frame verbatim, chunk boundaries included. */
        public void push(@NonNull String text) {
            this.frames.add(text.getBytes(StandardCharsets.UTF_8));
        }

        boolean isClosed() {
            return this.closed;
        }

        /** Every stdin write so far, each exactly as the bytes arrived. */
        public List<String> stdinWrites() {
            return List.copyOf(this.stdinWrites);
        }

        /** Puts the clock back where it was before a scripted quiet first moved it; safe when none did. */
        public static synchronized void restoreClock() {
            if (offsetBefore != null) {
                Now.setOffset(offsetBefore);
                offsetBefore = null;
            }
        }

        /** Moves the clock past a typed line's reading window: the console said all it will say. */
        private static synchronized void quiet() {
            if (offsetBefore == null) {
                offsetBefore = Now.offset();
            }
            Now.setOffset(Now.offset().plus(InstanceConsoles.PRINTED_WINDOW));
        }

        @Override
        public ConsoleStream.@Nullable Chunk next() {
            while (!this.closed) {
                byte[] frame;
                try {
                    frame = this.frames.poll(50, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                if (frame == null) {
                    continue;
                }
                if (frame == SAID) {
                    // The pump delivered what came before before it asked again: the reader holds it already.
                    quiet();
                    continue;
                }
                if (frame.length == 0) {
                    return null;   // endFromDaemon / loseDaemon
                }
                return new ConsoleStream.Chunk(false, frame);
            }
            return null;
        }

        @Override
        public void writeStdin(byte @NonNull [] data) throws IOException {
            if (this.closed) {
                throw new IOException("stream closed");
            }
            String written = new String(data, StandardCharsets.UTF_8);
            this.stdinWrites.add(written);
            String answer = this.answers.get(written.strip());
            if (answer != null) {
                if (!answer.isEmpty()) {
                    this.push(answer);
                }
                this.frames.add(SAID);
            }
            if (this.exitsOn != null && written.strip().equals(this.exitsOn)) {
                this.endFromDaemon();
            }
        }

        /**
         * The daemon ends the stream in order: the workload exited, which is what drives
         * the hub's crash policy (a close by the consumer never does).
         */
        void endFromDaemon() {
            this.termination = ConsoleStream.Termination.ENDED;
            this.close();
        }

        /** CONSUMER_CLOSED unless {@link #endFromDaemon} ended it. */
        @Override
        public ConsoleStream.@NonNull Termination termination() {
            return this.termination;
        }

        @Override
        public @NonNull String detail() {
            return "";
        }

        @Override
        public void close() {
            this.closed = true;
            this.frames.add(new byte[0]);
        }
    }

    static final class FakeNativeRuntime
            implements InstanceRuntime, NativeSnapshotSupport, StatsStreamSupport,
                       ConsoleStreamSupport, InstallSupport, AppUpdateSupport, DeviceAttachSupport,
                       FileStagingSupport, GuestAddressSupport {

        private final Map<String, FakeWorkload> daemon;
        /** The host's volume store: data disks live here, beside the Docker-tier named volumes. */
        private final Map<String, FakeVolume> volumes;
        private final String serverName;

        FakeNativeRuntime(String serverName) {
            followDatabase();
            this.serverName = serverName;
            this.daemon = DAEMONS.computeIfAbsent(serverName,
                name -> new ConcurrentHashMap<>());
            this.volumes = VOLUME_STORES.computeIfAbsent(serverName,
                name -> new ConcurrentHashMap<>());
        }

        /** The volume name a device's disk has on this host, the Incus lane's {@code <handle>-<device>}. */
        private static String diskVolumeOf(InstanceSpec spec, String deviceName) {
            return spec.handle() + "-" + deviceName;
        }

        private static OwnerLabels.Owner ownerOf(InstanceSpec spec) throws IOException {
            OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
            if (owner == null) {
                throw new IOException("spec without owner labels");
            }
            return owner;
        }

        @Override
        public @NonNull String create(@NonNull InstanceSpec spec) throws IOException {
            OwnerLabels.Owner owner = ownerOf(spec);
            CONTROLLER_STARTS.put(spec.handle(), spec.controllerStarts());
            FakeWorkload existing = this.daemon.get(spec.handle());
            if (existing != null) {
                if (!owner.model().equals(existing.ownerModel)
                        || !owner.id().equals(existing.ownerId)) {
                    throw new IOException("REFUSED: foreign workload under " + spec.handle());
                }
                return spec.handle();   // converge keeps state
            }
            FakeWorkload workload = new FakeWorkload();
            workload.ownerModel = owner.model();
            workload.ownerId = owner.id();
            workload.tty = spec.tty();
            workload.storagePool = spec.storagePool();
            land(spec.handle(), workload);
            return spec.handle();
        }

        /** Puts a new workload under its handle and restarts that handle's destroy count. */
        private void land(@NonNull String handle, @NonNull FakeWorkload workload) {
            this.daemon.put(handle, workload);
            DESTROY_CALLS.remove(handle);
        }

        @Override
        public void start(@NonNull String handle) throws IOException {
            Runnable during = DURING_START.getAndSet(null);
            if (during != null) {
                during.run();
            }
            IOException refused = FAIL_NEXT_START.getAndSet(null);
            if (refused != null) {
                throw refused;
            }
            FakeWorkload workload = require(handle);
            workload.running = true;
            if (workload.machine && Files.isDirectory(GUEST_FOLDERS.resolve(this.serverName).resolve(handle))) {
                Path folder = GUEST_FOLDERS.resolve(this.serverName).resolve(handle);
                workload.stateAtStart.clear();
                for (String file : MACHINE_STATE) {
                    if (Files.isRegularFile(folder.resolve(file))) {
                        workload.stateAtStart.add(file);
                    }
                }
            }
            STARTS.add(handle);
            STOPPED_BY_SERVER.remove(handle);
            workload.oomKilled = false;   // a restart clears the daemon's kill flag
        }

        @Override
        public boolean stoppedByItsServer(@NonNull String handle) {
            FakeWorkload workload = this.daemon.get(handle);
            return workload != null && !workload.running && STOPPED_BY_SERVER.contains(handle);
        }

        @Override
        public void applyServerStartPolicy(boolean controllerStarts) {
            START_POLICIES.add(this.serverName + ": " + controllerStarts);
        }

        @Override
        public void stop(@NonNull String handle, int graceSeconds) throws IOException {
            STOP_GRACES.put(handle, graceSeconds);
            require(handle).running = false;
        }

        @Override
        public void destroy(@NonNull String handle) {
            DESTROY_CALLS.merge(handle, 1, Integer::sum);
            this.daemon.remove(handle);
        }

        @Override
        public @NonNull InstanceStatus observedStatus(@NonNull InstanceSpec spec, boolean probe) {
            InstanceStatus status = InstanceRuntime.super.observedStatus(spec, probe);
            if (!status.running()) return status;
            FakeWorkload guest = this.daemon.get(spec.handle());
            if (probe && guest != null) {
                guest.probes++;
                if (!guest.probeUnavailable) return status;
            }
            return new InstanceStatus(status.state(), status.publishedPorts(), WorkloadLiveness.UNKNOWN, status.health());
        }

        @Override
        public void requireAnswers() throws IOException {
            String refused = UNASKED_SERVERS.get(this.serverName);
            if (refused != null) {
                throw new IOException(refused);
            }
        }

        @Override
        public @NonNull InstanceStatus status(@NonNull String handle) {
            if (UNREACHABLE_HANDLES.contains(handle) || UNASKED_SERVERS.containsKey(this.serverName)) {
                return new InstanceStatus(ContainerState.UNREACHABLE, null);
            }
            FakeWorkload workload = this.daemon.get(handle);
            if (workload == null) {
                return new InstanceStatus(ContainerState.ABSENT, null);
            }
            if (workload.statusUnavailable || workload.unansweredStatusReads-- > 0) {
                return new InstanceStatus(ContainerState.UNREACHABLE, null);
            }
            if (!workload.running) {
                return new InstanceStatus(ContainerState.STOPPED, null);
            }
            return new InstanceStatus(ContainerState.RUNNING, List.of(),
                workload.oomKilled ? WorkloadLiveness.WORKLOAD_DEAD : WorkloadLiveness.SERVING,
                HEALTHY_HANDLES.contains(handle) ? InstanceStatus.HealthState.HEALTHY
                    : InstanceStatus.HealthState.NONE);
        }

        private @NonNull FakeWorkload require(String handle) throws IOException {
            FakeWorkload workload = this.daemon.get(handle);
            if (workload == null) {
                throw new IOException("no workload " + handle);
            }
            return workload;
        }

        // -- NativeSnapshotSupport --------------------------------------------

        @Override
        public void createSnapshot(@NonNull InstanceSpec spec, @NonNull String name)
                throws IOException {
            Runnable during = DURING_SNAPSHOT.getAndSet(null);
            if (during != null) {
                during.run();
            }
            require(spec.handle()).snapshots.add(name);
        }

        @Override
        public boolean snapshotExists(@NonNull InstanceSpec spec, @NonNull String name)
                throws IOException {
            return require(spec.handle()).snapshots.contains(name);
        }

        @Override
        public void restoreSnapshot(@NonNull InstanceSpec spec, @NonNull String name) {
            Runnable during = DURING_RESTORE.getAndSet(null);
            if (during != null) {
                during.run();
            }
        }

        @Override
        public @Nullable Integer snapshotRootDiskGb(@NonNull InstanceSpec spec, @NonNull String name)
                throws IOException {
            if (!require(spec.handle()).snapshots.contains(name)) {
                throw new IOException("no snapshot " + name + " of " + spec.handle());
            }
            return spec.rootDiskGb();
        }

        @Override
        public void deleteSnapshot(@NonNull InstanceSpec spec, @NonNull String name)
                throws IOException {
            require(spec.handle()).snapshots.remove(name);
        }

        @Override
        public long exportBackup(@NonNull InstanceSpec spec, @NonNull Path destination,
                                 long maxBytes, boolean withSnapshots) throws IOException {
            FakeWorkload workload = require(spec.handle());
            StringBuilder text = new StringBuilder();
            workload.data.forEach((key, value) ->
                text.append("data ").append(key).append('=').append(value).append('\n'));
            if (withSnapshots) {
                workload.snapshots.forEach(snapshot ->
                    text.append("snapshot ").append(snapshot).append('\n'));
            }
            workload.cdroms.forEach((name, medium) ->
                text.append("cdrom ").append(name).append('=').append(medium).append('\n'));
            workload.nics.forEach(name -> text.append("nic ").append(name).append('\n'));
            workload.disks.forEach((name, volume) ->
                text.append("disk ").append(name).append('=').append(volume).append('\n'));
            Files.writeString(destination, text.toString());
            WORK_PATHS.add(destination);
            Runnable during = DURING_EXPORT.getAndSet(null);
            if (during != null) {
                during.run();
            }
            return Files.size(destination);
        }

        @Override
        public @Nullable Long exportBytes(@NonNull InstanceSpec spec) throws IOException {
            return require(spec.handle()).exportBytes;
        }

        @Override
        public @Nullable Microcopy judgeExportRoom(@NonNull InstanceSpec spec, @NonNull Microcopy what) {
            return null;
        }

        @Override
        public @NonNull List<ExportedDisk> exportDisks(@NonNull InstanceSpec spec, @NonNull Path directory,
                                                       long maxBytes) throws IOException {
            FakeWorkload workload = require(spec.handle());
            List<ExportedDisk> exported = new ArrayList<>();
            WORK_PATHS.add(directory);
            if (!EXPORTS_DISKS.get()) {
                return exported;
            }
            for (Map.Entry<String, String> disk : workload.disks.entrySet()) {
                FakeVolume volume = this.volumes.get(disk.getValue());
                if (volume == null) {
                    throw new IOException("no volume " + disk.getValue());
                }
                StringBuilder text = new StringBuilder("size " + volume.sizeGb + "\n");
                volume.data.forEach((key, value) ->
                    text.append("data ").append(key).append('=').append(value).append('\n'));
                Path file = directory.resolve("disk-" + (exported.size() + 1) + ".tar");
                Files.writeString(file, text.toString());
                exported.add(new ExportedDisk(disk.getKey(), file, Files.size(file), volume.sizeGb));
            }
            return exported;
        }

        /**
         * As the Incus lane: a handle or a disk volume name something holds refuses the import and is left as it is;
         * each volume and the workload is noted in {@code made} before it lands. {@link #BEFORE_LANDING} runs first.
         */
        @Override
        public @NonNull List<ImportedDevice> importBackup(@NonNull InstanceSpec spec, @NonNull Path archive,
                                                          @NonNull Map<String, Path> disks, boolean extraNics,
                                                          @NonNull Made made)
                throws IOException {
            WORK_PATHS.add(archive);
            Consumer<InstanceSpec> before = BEFORE_LANDING.getAndSet(null);
            if (before != null) {
                before.accept(spec);
            }
            Runnable during = DURING_IMPORT.getAndSet(null);
            if (during != null) {
                during.run();
            }
            if (this.daemon.containsKey(spec.handle())) {
                throw new IOException("Instance '" + spec.handle() + "' already exists at the server and was left as"
                    + " it is");
            }
            if (extraNics) {
                // The Incus lane's one ensure: the extra-NIC bridge exists before the definition naming it lands.
                EXTRA_BRIDGES.add(this.serverName);
            }
            OwnerLabels.Owner owner = ownerOf(spec);
            // The disks land first, as volumes of this workload's own naming owned by it: the Incus lane's order.
            Map<String, String> landed = new LinkedHashMap<>();
            for (Map.Entry<String, Path> disk : disks.entrySet()) {
                String name = diskVolumeOf(spec, disk.getKey());
                if (this.volumes.containsKey(name)) {
                    throw new IOException("Volume '" + name + "' already exists and was left as it is");
                }
                made.volume(new MadeVolume(FAKE_POOL, name));
                FakeVolume volume = new FakeVolume();
                volume.ownerModel = owner.model();
                volume.ownerId = owner.id();
                readVolume(disk.getValue(), volume);
                this.volumes.put(name, volume);
                landed.put(disk.getKey(), name);
            }
            FakeWorkload workload = new FakeWorkload();
            workload.ownerModel = owner.model();
            workload.ownerId = owner.id();
            workload.storagePool = spec.storagePool();
            readExport(archive, workload, landed);
            if (!workload.nics.isEmpty() && !EXTRA_BRIDGES.contains(this.serverName)) {
                landed.values().forEach(this.volumes::remove);
                throw new IOException("Failed creating instance record: Invalid devices: Failed to load network"
                    + " \"hhx-fake\" for project \"default\": Network not found");
            }
            made.workload(spec.handle());
            land(spec.handle(), workload);
            return devicesOf(workload);
        }

        /** The definition's devices in the import's own vocabulary, the shape the Incus lane reads back. */
        private static @NonNull List<ImportedDevice> devicesOf(@NonNull FakeWorkload workload) {
            List<ImportedDevice> devices = new ArrayList<>();
            workload.cdroms.forEach((name, medium) -> devices.add(new ImportedDevice(name, DeviceType.CDROM, medium)));
            workload.nics.forEach(name -> devices.add(new ImportedDevice(name, DeviceType.NIC, null)));
            workload.disks.forEach((name, volume) -> devices.add(new ImportedDevice(name, DeviceType.DISK, volume)));
            return devices;
        }

        /** The definition's devices a row can name, each held as its own kind and source (no other key is kept). */
        @Override
        public @NonNull Map<String, HeldDevice> rowDevices(@NonNull InstanceSpec spec) throws IOException {
            FakeWorkload workload = require(spec.handle());
            Runnable during = DURING_DEVICE_READ.getAndSet(null);
            if (during != null) {
                during.run();
            }
            Map<String, HeldDevice> held = new LinkedHashMap<>();
            for (ImportedDevice device : devicesOf(workload)) {
                held.put(device.name(), new HeldDevice(device, Map.of(device.name(), device), List.of()));
            }
            return held;
        }

        /** Reads an exported disk's size and contents into {@code volume}. */
        private static void readVolume(@NonNull Path file, @NonNull FakeVolume volume) throws IOException {
            for (String line : Files.readAllLines(file)) {
                if (line.startsWith("size ")) {
                    volume.sizeGb = Integer.parseInt(line.substring(5));
                } else if (line.startsWith("data ")) {
                    String[] pair = line.substring(5).split("=", 2);
                    volume.data.put(pair[0], pair.length > 1 ? pair[1] : "");
                }
            }
        }

        /** Reads an export into {@code workload}; a disk it carries is pointed at its {@code landed} volume. */
        private static void readExport(@NonNull Path archive, @NonNull FakeWorkload workload,
                                       @NonNull Map<String, String> landed) throws IOException {
            for (String line : Files.readAllLines(archive)) {
                if (line.startsWith("data ")) {
                    String[] pair = line.substring(5).split("=", 2);
                    workload.data.put(pair[0], pair.length > 1 ? pair[1] : "");
                } else if (line.startsWith("snapshot ")) {
                    workload.snapshots.add(line.substring(9));
                } else if (line.startsWith("cdrom ")) {
                    String[] drive = line.substring(6).split("=", 2);
                    workload.cdroms.put(drive[0], drive[1]);
                } else if (line.startsWith("nic ")) {
                    workload.nics.add(line.substring(4));
                } else if (line.startsWith("disk ")) {
                    // A disk the import carries is re-pointed at its landed volume; one without keeps the source's.
                    String[] disk = line.substring(5).split("=", 2);
                    workload.disks.put(disk[0], landed.getOrDefault(disk[0], disk[1]));
                }
            }
        }

        /** The way back of an in-place restore, by handle (or disk volume) and name: the data as it was kept. */
        private static final Map<String, Map<String, String>> WAY_BACKS = new ConcurrentHashMap<>();

        @Override
        public void keepWayBack(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
            Runnable during = DURING_WAY_BACK.getAndSet(null);
            if (during != null) {
                during.run();
            }
            RuntimeException refused = name.startsWith("hib-restore-") ? REFUSE_RESTORE_WAY_BACK.getAndSet(null)
                : null;
            if (refused != null) {
                throw refused;
            }
            FakeWorkload workload = require(spec.handle());
            workload.snapshots.add(name);
            WAY_BACKS.put(spec.handle() + "@" + name, new LinkedHashMap<>(workload.data));
            for (String volume : workload.disks.values()) {
                WAY_BACKS.put(volume + "@" + name, new LinkedHashMap<>(this.volumes.get(volume).data));
            }
        }

        /** As the Incus lane's: recorded as {@code back <handle>}, then put back as {@link #returnTo} puts it. */
        @Override
        public void returnSwapped(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
            SWAPS.add("back " + spec.handle());
            returnTo(spec, name);
        }

        /** As the Incus lane: the machine with its definition, each disk its way back holds; no stand-in by name. */
        @Override
        public void returnTo(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
            if (FAIL_RETURN.getAndSet(false)) {
                throw new IOException("the daemon refused to restore " + name + " of " + spec.handle());
            }
            FakeWorkload workload = require(spec.handle());
            Map<String, String> kept = WAY_BACKS.get(spec.handle() + "@" + name);
            if (kept != null) {
                workload.data.clear();
                workload.data.putAll(kept);
                workload.definedFor = spec.handle();
                for (String volume : workload.disks.values()) {
                    Map<String, String> disk = WAY_BACKS.get(volume + "@" + name);
                    if (disk != null) {
                        this.volumes.get(volume).data.clear();
                        this.volumes.get(volume).data.putAll(disk);
                    }
                }
            }
        }

        /** As the Incus lane: the machine's way back by its name, then each data disk's. */
        @Override
        public @NonNull List<String> wayBackMissing(@NonNull InstanceSpec spec, @NonNull String name)
                throws IOException {
            FakeWorkload workload = require(spec.handle());
            if (!workload.snapshots.contains(name) || !WAY_BACKS.containsKey(spec.handle() + "@" + name)) {
                return List.of("the snapshot " + name + " of " + spec.handle());
            }
            List<String> missing = new ArrayList<>();
            for (String volume : workload.disks.values()) {
                if (!WAY_BACKS.containsKey(volume + "@" + name)) {
                    missing.add("the snapshot " + name + " of data disk " + volume);
                }
            }
            return missing;
        }

        @Override
        public void forgetWayBack(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
            FakeWorkload workload = require(spec.handle());
            workload.snapshots.remove(name);
            WAY_BACKS.remove(spec.handle() + "@" + name);
            workload.disks.values().forEach(volume -> WAY_BACKS.remove(volume + "@" + name));
        }

        /**
         * The facts as the daemon holds them; each data disk's pool is its volume's, with the guest's own driver (the
         * fake keeps one driver per guest).
         */
        @Override
        public @NonNull GuestFacts guestFacts(@NonNull InstanceSpec spec) throws IOException {
            FakeWorkload workload = require(spec.handle());
            Map<String, String> diskPools = new LinkedHashMap<>();
            List<SizedDisk> disks = new ArrayList<>();
            if (workload.machine) {
                disks.add(new SizedDisk("root", workload.rootBytes));
            }
            workload.disks.forEach((device, name) -> {
                FakeVolume volume = this.volumes.get(name);
                diskPools.putIfAbsent(poolOf(volume), workload.poolDriver);
                if (workload.machine) {
                    disks.add(new SizedDisk(device, volume == null ? null : (long) volume.sizeGb << 30));
                }
            });
            return new GuestFacts(workload.machine, workload.storagePool == null ? "default" : workload.storagePool,
                workload.poolDriver, workload.machine ? null : workload.idmap, diskPools, List.copyOf(disks),
                workload.machine && workload.ran ? MACHINE_STATE : List.of());
        }

        /** @return the pool a volume lies in, the fake's own for none named */
        private static @NonNull String poolOf(@Nullable FakeVolume volume) {
            return volume == null || volume.pool == null ? FAKE_POOL : volume.pool;
        }

        /** @return where the fake keeps the folder of the data disk volume {@code name}, holding its image */
        private @NonNull Path diskFolder(@NonNull String name, @Nullable FakeVolume volume) {
            return GUEST_FOLDERS.resolve(this.serverName).resolve("custom").resolve(poolOf(volume)).resolve(name);
        }

        /** Writes a machine's sparse image of {@code length} bytes, each entry at a block of its own. */
        private static void writeImage(@NonNull Path image, long length, @NonNull Map<String, String> entries)
                throws IOException {
            try (RandomAccessFile file = new RandomAccessFile(image.toFile(), "rw")) {
                file.setLength(length);
                long block = 0;
                for (Map.Entry<String, String> entry : entries.entrySet()) {
                    file.seek(block++ * BorgBackups.MACHINE_BLOCK);
                    file.write((entry.getKey() + "=" + entry.getValue()).getBytes(StandardCharsets.UTF_8));
                }
            }
        }

        /**
         * Holds the guest as a real folder a helper binds: a system container's data as files under {@code rootfs}, a
         * machine's as its sparse {@code root.img}, each data entry at a block of its own, beside its firmware
         * variables and TPM state as Incus keeps them (bar those a test left out), and each of a machine's data disks
         * as a folder of its own holding its image, of its declared size.
         */
        @Override
        public @NonNull BackupHold holdForBackup(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
            FakeWorkload workload = require(spec.handle());
            keepWayBack(spec, name);
            Path folder = Path.of(backupHoldOf(spec, name).guest());
            Files.createDirectories(folder);
            if (workload.machine) {
                writeImage(folder.resolve("root.img"), workload.imageBytes != null ? workload.imageBytes
                    : workload.rootBytes, workload.data);
                for (HeldDisk disk : backupHoldOf(spec, name).disks()) {
                    FakeVolume volume = this.volumes.get(workload.disks.get(disk.device()));
                    if (volume == null || disk.sizeGb() == null) {
                        throw new IOException("no volume of data disk " + disk.device() + " on " + spec.handle());
                    }
                    writeImage(Files.createDirectories(Path.of(disk.folder())).resolve(MACHINE_IMAGE),
                        (long) disk.sizeGb() << 30, volume.data);
                }
                if (workload.ran) {
                    if (!workload.stateLeftOut.contains("qemu.nvram")) {
                        Files.writeString(folder.resolve("OVMF_VARS.4m.fd"), "firmware variables of " + spec.handle());
                        Files.createSymbolicLink(folder.resolve("qemu.nvram"), Path.of("OVMF_VARS.4m.fd"));
                    }
                    Path tpm = Files.createDirectories(folder.resolve("tpm.hohtpm"));
                    if (!workload.stateLeftOut.contains("tpm.hohtpm/tpm2-00.permall")) {
                        Files.writeString(tpm.resolve("tpm2-00.permall"), "tpm state of " + spec.handle());
                    }
                }
            } else {
                Path rootfs = Files.createDirectories(folder.resolve("rootfs"));
                for (Map.Entry<String, String> entry : workload.data.entrySet()) {
                    Files.writeString(rootfs.resolve(entry.getKey()), entry.getValue());
                }
            }
            Files.writeString(folder.resolve("backup.yaml"), "name: " + spec.handle() + "\n");
            for (String beside : workload.heldBeside) {
                Files.writeString(folder.resolve(beside), beside);
            }
            return backupHoldOf(spec, name);
        }

        /** The state files a machine that ran keeps in its folder, as Incus names them (measured on Daystrom). */
        private static final List<String> MACHINE_STATE = List.of("qemu.nvram", "tpm.hohtpm/tpm2-00.permall");

        /** Each of a machine's data disks is held beside the guest, under its volume's name. */
        @Override
        public @NonNull BackupHold backupHoldOf(@NonNull InstanceSpec spec, @NonNull String name) {
            FakeWorkload workload = this.daemon.get(spec.handle());
            List<HeldDisk> disks = new ArrayList<>();
            if (workload != null && workload.machine) {
                workload.disks.forEach((device, volume) -> disks.add(new HeldDisk(device,
                    GUEST_HOLDS.resolve(volume).resolve(name).toString(), sizeOf(this.volumes.get(volume)))));
            }
            return new BackupHold(GUEST_HOLDS.resolve(spec.handle()).resolve(name).toString(), List.copyOf(disks));
        }

        /** @return a data disk volume's declared size in GiB, null for a volume the daemon does not hold */
        private static @Nullable Integer sizeOf(@Nullable FakeVolume volume) {
            return volume == null ? null : volume.sizeGb;
        }

        @Override
        public void releaseBackupHold(@NonNull InstanceSpec spec, @NonNull String name) throws IOException {
            BackupHold hold = backupHoldOf(spec, name);
            forgetWayBack(spec, name);
            for (String folder : hold.folders()) {
                FileTrees.deleteQuietly(Path.of(folder));
            }
        }

        @Override
        public @NonNull List<String> backupHolds(@NonNull InstanceSpec spec) throws IOException {
            return require(spec.handle()).snapshots.stream()
                .filter(name -> name.startsWith(BACKUP_HOLD_PREFIX)).toList();
        }

        /** @return whether the fake daemon still holds the way back {@code name} of a machine or disk volume */
        static boolean holdsWayBack(@NonNull String handleOrVolume, @NonNull String name) {
            return WAY_BACKS.containsKey(handleOrVolume + "@" + name);
        }

        /**
         * The fake's second half of a replace: the stand-in's data copied onto the workload and each disk named; a
         * stand-in a helper filled is read from its folder's {@code rootfs}, each file an entry, as a hold writes one.
         * By reflink the files the archive carries are copied beside their own in the guest's folder first and only
         * then renamed over them, as the helper does.
         */
        @Override
        public void replaceFromStandIn(@NonNull InstanceSpec spec, @NonNull String standIn,
                                       @NonNull Collection<String> devices, @NonNull Collection<String> stateFiles,
                                       GuestSwap.@NonNull Way way) throws IOException {
            FakeWorkload workload = require(spec.handle());
            FakeWorkload landed = require(standIn);
            // A machine's disk a helper filled holds its data in its image, as a hold writes one.
            Map<FakeVolume, Map<String, String>> disks = new LinkedHashMap<>();
            Map<Path, Path> diskImages = new LinkedHashMap<>();
            for (String device : devices) {
                String targetName = workload.disks.get(device);
                FakeVolume target = targetName == null ? null : this.volumes.get(targetName);
                FakeVolume source = this.volumes.get(standIn + "-" + device);
                if (target == null || source == null) {
                    throw new IOException("no disk " + device + " on " + spec.handle() + " or " + standIn);
                }
                Path image = diskFolder(standIn + "-" + device, source).resolve(MACHINE_IMAGE);
                disks.put(target, landed.machine && Files.isRegularFile(image) ? entriesOf(image)
                    : new LinkedHashMap<>(source.data));
                diskImages.put(image, diskFolder(targetName, target).resolve(MACHINE_IMAGE));
            }
            Path standInFolder = Path.of(guestFolder(standIn));
            Path rootfs = standInFolder.resolve("rootfs");
            Map<String, String> filled = new LinkedHashMap<>(landed.data);
            if (landed.machine && Files.isRegularFile(standInFolder.resolve("root.img"))) {
                filled.clear();
                filled.putAll(entriesOf(standInFolder.resolve("root.img")));
            } else if (Files.isDirectory(rootfs)) {
                try (var files = Files.walk(rootfs)) {
                    for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                        filled.put(rootfs.relativize(file).toString(), Files.readString(file));
                    }
                }
            }
            // As the lane's refresh, which judges the root holding the stand-in before anything is replaced.
            RuntimeException refused = way == GuestSwap.Way.REFRESH ? REFUSE_REPLACE.getAndSet(null) : null;
            if (refused != null) {
                throw refused;
            }
            switch (way) {
                case REFLINK -> reflinkFrom(spec.handle(), standInFolder, stateFiles, diskImages);
                case REFRESH -> {
                    SWAPS.add("refresh " + spec.handle());
                    if (DROP_WAY_BACK.getAndSet(false)) {
                        workload.snapshots.removeIf(snapshot -> snapshot.startsWith("hib-restore-"));
                    }
                    QUICK_CHECK_ALIKE.forEach(name -> {
                        if (workload.data.containsKey(name) && filled.containsKey(name)) {
                            filled.put(name, workload.data.get(name));
                        }
                    });
                }
                case SUBVOLUME -> {
                    if ("before".equals(FAIL_SUBVOLUME.get())) {
                        FAIL_SUBVOLUME.set(null);
                        throw new IOException("hohenheim-helper: the subvolumes were not exchanged; " + spec.handle()
                            + " was left as it was (exit " + GuestSwap.UNTOUCHED_EXIT + ")");
                    }
                    ASIDE.add(spec.handle());
                    SWAPS.add("subvolume " + spec.handle());
                }
            }
            disks.forEach((target, data) -> {
                target.data.clear();
                target.data.putAll(data);
            });
            String failing = way == GuestSwap.Way.REFLINK ? FAIL_REFLINK.getAndSet(null)
                : way == GuestSwap.Way.SUBVOLUME ? FAIL_SUBVOLUME.getAndSet(null) : null;
            if (way == GuestSwap.Way.REFRESH && FAIL_SWAP.getAndSet(false) || "after".equals(failing)) {
                Map.Entry<String, String> first = filled.entrySet().iterator().next();
                workload.data.put(first.getKey(), first.getValue());
                throw new IOException(way == GuestSwap.Way.REFRESH ? "Refresh instance: dd: error writing '"
                    + spec.handle() + "/root.img': No space left on device" : "hohenheim-helper: a part was not"
                    + " renamed over its file (exit 6)");
            }
            workload.data.clear();
            workload.data.putAll(filled);
            // Every way keeps the workload's own definition, as the lane's refresh puts it back.
            workload.definedFor = spec.handle();
        }

        /**
         * As the helper's reflink: its image, each data disk's (in its own volume's folder, on its own pool) and each
         * state file cloned beside its own, then all renamed over theirs; {@link #FAIL_REFLINK} {@code before} removes
         * every part and fails (it stays set for {@code after}, which the caller reads).
         *
         * @param diskImages each data disk's image in the stand-in's volume to the one it is cloned over
         */
        private void reflinkFrom(@NonNull String handle, @NonNull Path standInFolder,
                                 @NonNull Collection<String> stateFiles, @NonNull Map<Path, Path> diskImages)
                throws IOException {
            Path folder = Files.createDirectories(Path.of(guestFolder(handle)));
            Path volumes = GUEST_FOLDERS.resolve(this.serverName).resolve("custom");
            List<Path> from = new ArrayList<>(List.of(standInFolder.resolve(MACHINE_IMAGE)));
            List<Path> to = new ArrayList<>(List.of(folder.resolve(MACHINE_IMAGE)));
            List<String> named = new ArrayList<>(List.of(MACHINE_IMAGE));
            for (Map.Entry<Path, Path> image : diskImages.entrySet()) {
                from.add(image.getKey());
                to.add(image.getValue());
                named.add(volumes.relativize(image.getValue()).toString());
            }
            for (String file : stateFiles) {
                from.add(standInFolder.resolve(file));
                to.add(folder.resolve(file));
                named.add(file);
            }
            List<Path> parts = new ArrayList<>();
            for (int at = 0; at < from.size(); at++) {
                Path part = to.get(at).resolveSibling(to.get(at).getFileName() + GuestSwap.PART);
                Files.createDirectories(part.getParent());
                Files.copy(from.get(at), part, StandardCopyOption.REPLACE_EXISTING);
                parts.add(part);
            }
            if ("before".equals(FAIL_REFLINK.get())) {
                FAIL_REFLINK.set(null);
                for (Path part : parts) {
                    Files.deleteIfExists(part);
                }
                throw new IOException("hohenheim-helper: " + named.getLast() + " could not be cloned; " + handle
                    + " was left as it was (exit " + GuestSwap.UNTOUCHED_EXIT + ")");
            }
            for (int at = 0; at < from.size(); at++) {
                Files.move(parts.get(at), to.get(at), StandardCopyOption.REPLACE_EXISTING);
                SWAPS.add("reflink " + named.get(at));
            }
        }

        /**
         * Decides by the controller's own rules (GuestSwap#refreshWhy) from the machine as this daemon holds it, then
         * answers as the helper's probe would from what it was given: unanswered, a state file refused, the stand-in's
         * files refused once it stands, a pool that does not clone, else a reflink.
         */
        @Override
        public GuestSwap.@NonNull Way swapOf(@NonNull InstanceSpec spec, long rootBytes,
                                             @NonNull Map<String, Integer> disksGb,
                                             @NonNull Collection<String> stateFiles) throws IOException {
            FakeWorkload workload = require(spec.handle());
            if (!workload.machine) {
                return HELPER_MISSING.get() ? GuestSwap.probed(spec.handle(), false, PrivilegedHelper.MISSING,
                    GuestSwap.Way.SUBVOLUME, workload.rootLimit != null, poolCount()) : SUBVOLUME_SWAP.get()
                    ? GuestSwap.probed(spec.handle(), true, roomSaid(spec) + "\n" + GuestSwap.SAID
                    + GuestSwap.Way.SUBVOLUME.word(), GuestSwap.Way.SUBVOLUME, workload.rootLimit != null, poolCount())
                    : GuestSwap.Way.REFRESH;
            }
            String pool = workload.storagePool == null ? FAKE_POOL : workload.storagePool;
            Long root = GuestSwap.sizeOf(spec.handle(), "root disk", () -> {
                if ("root".equals(SIZE_UNREAD.get())) {
                    throw new IOException("the daemon did not answer the root volume's state");
                }
                return workload.rootBytes;
            });
            // As the lane: a stand-in's data disks are made in the pool its spec names, the fake's own for none.
            String standInPool = disksGb.isEmpty() ? pool : spec.storagePool() == null ? FAKE_POOL : spec.storagePool();
            Map<String, GuestSwap.HeldDisk> attached = new LinkedHashMap<>();
            for (Map.Entry<String, String> disk : workload.disks.entrySet()) {
                String device = disk.getKey();
                if (!disksGb.containsKey(device)) {
                    continue;
                }
                FakeVolume volume = this.volumes.get(disk.getValue());
                Long bytes = GuestSwap.sizeOf(spec.handle(), "data disk " + device, () -> {
                    if (device.equals(SIZE_UNREAD.get())) {
                        throw new IOException("the daemon did not answer the volume " + disk.getValue());
                    }
                    return volume == null ? null : (long) volume.sizeGb << 30;
                });
                attached.put(device, new GuestSwap.HeldDisk(poolOf(volume),
                    disk.getValue().equals(spec.handle() + "-" + device), bytes));
            }
            if (GuestSwap.refreshWhy(IncusPools.snapshotIsFolder(workload.poolDriver), root, rootBytes,
                    disksGb, attached, standInPool) != null) {
                return GuestSwap.Way.REFRESH;
            }
            String refused = REFUSED_STATE.get();
            String beside = STAND_IN_REFUSED.get();
            if (PROBE_UNANSWERED.get()) {
                return GuestSwap.answered(spec.handle(), false, "the helper did not answer", GuestSwap.Way.REFLINK);
            }
            if (refused != null && stateFiles.contains(refused)) {
                return GuestSwap.answered(spec.handle(), false, "'" + refused + "' is no data disk or state file a"
                    + " machine's archive carries", GuestSwap.Way.REFLINK);
            }
            if (beside != null && Files.isDirectory(Path.of(guestFolder(spec.handle()
                    + NativeSnapshotSupport.STAND_IN_SUFFIX)))) {
                return GuestSwap.answered(spec.handle(), true, GuestSwap.SAID + GuestSwap.Way.REFRESH.word() + " "
                    + beside, GuestSwap.Way.REFLINK);
            }
            return GuestSwap.answered(spec.handle(), true, GuestSwap.SAID + (CANNOT_REFLINK.get()
                ? GuestSwap.Way.REFRESH.word() + " " + pool : GuestSwap.Way.REFLINK.word()), GuestSwap.Way.REFLINK);
        }

        /** As the helper's drop: the old subvolume a swap left aside removed, none being nothing to do. */
        @Override
        public void dropSwapAside(@NonNull String handle) {
            if (ASIDE.remove(handle)) {
                SWAPS.add("drop " + handle);
            }
        }

        /** @return the entries a machine's image holds as a hold writes them: one {@code key=value} per block */
        private static @NonNull Map<String, String> entriesOf(@NonNull Path image) throws IOException {
            Map<String, String> entries = new LinkedHashMap<>();
            byte[] block = new byte[(int) BorgBackups.MACHINE_BLOCK];
            try (RandomAccessFile file = new RandomAccessFile(image.toFile(), "r")) {
                for (long at = 0; at < file.length(); at += block.length) {
                    file.seek(at);
                    int read = file.read(block);
                    int end = 0;
                    while (end < read && block[end] != 0) {
                        end++;
                    }
                    String entry = new String(block, 0, end, StandardCharsets.UTF_8);
                    int split = entry.indexOf('=');
                    if (split < 1) {
                        break;
                    }
                    entries.put(entry.substring(0, split), entry.substring(split + 1));
                }
            }
            return entries;
        }

        /** As the Incus lane: an empty stopped workload noted first, its folder holding Incus's file and an empty root. */
        @Override
        public void createEmpty(@NonNull InstanceSpec spec, @NonNull Made made) throws IOException {
            if (this.daemon.containsKey(spec.handle())) {
                throw new IOException("Instance '" + spec.handle() + "' already exists at the server and was left as"
                    + " it is");
            }
            OwnerLabels.Owner owner = ownerOf(spec);
            FakeWorkload workload = new FakeWorkload();
            workload.ownerModel = owner.model();
            workload.ownerId = owner.id();
            workload.storagePool = spec.storagePool();
            String idmap = EMPTY_IDMAP.getAndSet(null);
            if (idmap != null) {
                workload.idmap = idmap;
            }
            long machineBytes = EMPTY_MACHINE_BYTES.get();
            // As the lane: a machine's data disks are made first, each a new volume of its size under a name nothing
            // holds, in the pool its spec names, its folder holding an empty image.
            Map<String, Integer> dataDisks = machineBytes > 0 ? spec.dataDisksGb() : Map.of();
            for (String device : dataDisks.keySet()) {
                if (this.volumes.containsKey(diskVolumeOf(spec, device))) {
                    throw new IOException("Volume '" + diskVolumeOf(spec, device) + "' already exists and was left as"
                        + " it is; a restore fills a data disk only on a volume it creates");
                }
            }
            for (Map.Entry<String, Integer> disk : dataDisks.entrySet()) {
                String name = diskVolumeOf(spec, disk.getKey());
                FakeVolume volume = new FakeVolume();
                volume.ownerModel = owner.model();
                volume.ownerId = owner.id();
                volume.sizeGb = disk.getValue();
                volume.pool = spec.storagePool();
                made.volume(new MadeVolume(poolOf(volume), name));
                this.volumes.put(name, volume);
                writeImage(Files.createDirectories(diskFolder(name, volume)).resolve(MACHINE_IMAGE),
                    (long) disk.getValue() << 30, Map.of());
                workload.disks.put(disk.getKey(), name);
            }
            made.workload(spec.handle());
            Path folder = Path.of(guestFolder(spec.handle()));
            Files.createDirectories(folder);
            if (machineBytes > 0) {
                workload.machine = true;
                workload.ran = false;
                workload.rootBytes = machineBytes;
                try (RandomAccessFile image = new RandomAccessFile(folder.resolve("root.img").toFile(), "rw")) {
                    image.setLength(machineBytes);
                }
            } else {
                Files.createDirectories(folder.resolve("rootfs"));
            }
            Files.writeString(folder.resolve("backup.yaml"), "name: " + spec.handle() + "\n");
            land(spec.handle(), workload);
            Runnable after = AFTER_EMPTY.getAndSet(null);
            if (after != null) {
                after.run();
            }
        }

        /**
         * As the helper's measure: the bytes of every file of the stand-in's {@code rootfs} (or, for one landed from an
         * export, of its entries) whose content is not the container's own entry of that name, null while
         * {@link #REFRESH_UNMEASURED} is set.
         */
        @Override
        public @Nullable Long refreshBytes(@NonNull InstanceSpec spec) throws IOException {
            FakeWorkload workload = require(spec.handle());
            if (workload.machine) {
                throw new IOException("'" + spec.handle() + "' is no system container");
            }
            if (HELPER_MISSING.get()) {
                return GuestSwap.measured(spec.handle(), false, PrivilegedHelper.MISSING, SUBVOLUME_SWAP.get(),
                    workload.rootLimit != null, poolCount());
            }
            if (REFRESH_UNMEASURED.get()) {
                return GuestSwap.measured(spec.handle(), false, roomSaid(spec) + "\nrsync's dry run named no bytes",
                    SUBVOLUME_SWAP.get(), workload.rootLimit != null, poolCount());
            }
            String standIn = NativeSnapshotSupport.standInOf(spec).handle();
            Path rootfs = Path.of(guestFolder(standIn)).resolve("rootfs");
            long bytes = 0;
            if (!Files.isDirectory(rootfs)) {
                for (Map.Entry<String, String> entry : require(standIn).data.entrySet()) {
                    if (!entry.getValue().equals(workload.data.get(entry.getKey()))) {
                        bytes += entry.getValue().getBytes(StandardCharsets.UTF_8).length;
                    }
                }
                return GuestSwap.measured(spec.handle(), true, roomSaid(spec) + "\n" + GuestSwap.SAID
                    + GuestSwap.WRITTEN + " " + bytes, SUBVOLUME_SWAP.get(), workload.rootLimit != null, poolCount());
            }
            try (var files = Files.walk(rootfs)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    if (!Files.readString(file).equals(workload.data.get(rootfs.relativize(file).toString()))) {
                        bytes += Files.size(file);
                    }
                }
            }
            return GuestSwap.measured(spec.handle(), true, roomSaid(spec) + "\n" + GuestSwap.SAID + GuestSwap.WRITTEN
                + " " + bytes, SUBVOLUME_SWAP.get(), workload.rootLimit != null, poolCount());
        }

        /**
         * The room line the helper (since 73) says of a system container on a btrfs pool with quotas: its stand-in's
         * referenced bytes ({@code -} while none stands), its own, and its root size limit.
         */
        private @NonNull String roomSaid(@NonNull InstanceSpec spec) throws IOException {
            FakeWorkload workload = require(spec.handle());
            FakeWorkload standIn = this.daemon.get(NativeSnapshotSupport.standInOf(spec).handle());
            return GuestSwap.SAID + GuestSwap.ROOM + " " + (standIn == null ? "-" : figure(standIn.referenced)) + " "
                + figure(workload.referenced) + " " + (workload.rootLimit == null ? "none" : workload.rootLimit);
        }

        private static @NonNull String figure(@Nullable Long bytes) {
            return bytes == null || POOL_UNCOUNTED.get() ? "unread" : String.valueOf(bytes);
        }

        @Override
        public @NonNull GuestFolder guestFolder(@NonNull InstanceSpec spec) throws IOException {
            FakeWorkload workload = require(spec.handle());
            Map<String, String> disks = new LinkedHashMap<>();
            Map<String, String> diskPools = new LinkedHashMap<>();
            if (workload.machine) {
                workload.disks.forEach((device, name) -> {
                    FakeVolume volume = this.volumes.get(name);
                    disks.put(device, diskFolder(name, volume).toString());
                    diskPools.put(device, poolOf(volume));
                });
            }
            return new GuestFolder(guestFolder(spec.handle()), !workload.running, disks,
                workload.machine ? List.of("hohtpm") : List.of(), diskPools);
        }

        /** @return where the fake keeps the folder of the guest {@code handle} made empty */
        private @NonNull String guestFolder(@NonNull String handle) {
            return GUEST_FOLDERS.resolve(this.serverName).resolve(handle).toString();
        }

        /**
         * As the Incus lane: the export lands as a stand-in under names nothing holds, each noted in {@code made}
         * before it is made, its root and definition are copied over the workload, each carried disk over the
         * workload's, then the workload's own definition is put back and what was noted goes, its notes withdrawn.
         * {@link #CUT_OFF_AFTER} stops it after the named step as a process death would, leaving all as it is.
         */
        @Override
        public void replaceFromBackup(@NonNull InstanceSpec spec, @NonNull Path archive,
                                      @NonNull Map<String, Path> disks, boolean extraNics, @NonNull Made made)
                throws IOException {
            FakeWorkload workload = require(spec.handle());
            String cutOff = CUT_OFF_AFTER.getAndSet(null);
            String standIn = spec.handle() + STAND_IN;
            if (this.daemon.containsKey(standIn)) {
                throw new IOException("Instance '" + standIn + "' already exists at the server and was left as it is;"
                    + " a restore lands only as a new one");
            }
            List<MadeVolume> standInVolumes = new ArrayList<>();
            for (String device : disks.keySet()) {
                if (this.volumes.containsKey(standIn + "-" + device)) {
                    throw new IOException("Volume '" + standIn + "-" + device + "' already exists and was left as it"
                        + " is; a restore lands a data disk only on a volume it creates");
                }
                standInVolumes.add(new MadeVolume(null, standIn + "-" + device));
            }
            FakeWorkload exported = new FakeWorkload();
            readExport(archive, exported, Map.of());
            exported.ownerModel = workload.ownerModel;
            exported.ownerId = workload.ownerId;
            exported.definedFor = standIn;
            for (Map.Entry<String, Path> disk : disks.entrySet()) {
                FakeVolume landed = new FakeVolume();
                readVolume(disk.getValue(), landed);
                made.volume(new MadeVolume(null, standIn + "-" + disk.getKey()));
                this.volumes.put(standIn + "-" + disk.getKey(), landed);
            }
            made.workload(standIn);
            this.daemon.put(standIn, exported);
            RuntimeException refused = REFUSE_REPLACE.getAndSet(null);
            if (refused != null) {
                removeNoted(standIn, standInVolumes, made);
                throw refused;
            }
            workload.data.clear();
            workload.data.putAll(exported.data);
            workload.definedFor = standIn;
            if ("root".equals(cutOff)) {
                return;
            }
            int copied = 0;
            for (String device : disks.keySet()) {
                FakeVolume volume = this.volumes.get(workload.disks.get(device));
                if (volume == null) {
                    // A failed replace removes what it noted, as the lane's does whatever happened.
                    removeNoted(standIn, standInVolumes, made);
                    throw new IOException("no disk " + device + " on " + spec.handle());
                }
                volume.data.clear();
                volume.data.putAll(this.volumes.get(standIn + "-" + device).data);
                if (++copied == 1 && "disk".equals(cutOff)) {
                    return;
                }
            }
            workload.definedFor = spec.handle();
            if ("definition".equals(cutOff)) {
                return;
            }
            removeNoted(standIn, standInVolumes, made);
        }

        /** Removes the stand-in and its volumes a replace noted, then withdraws their notes. */
        private void removeNoted(@NonNull String standIn, @NonNull List<MadeVolume> standInVolumes,
                                 @NonNull Made made) throws IOException {
            takeBack(standIn, standInVolumes);
            made.notWorkload(standIn);
            standInVolumes.forEach(made::notVolume);
        }

        /**
         * As the Incus lane: the source's machine and data disks copied under {@code spec}'s naming and owner, with a
         * fresh definition, each noted in {@code made} once its name was found free and before it is made; a name
         * something holds refuses the copy and is left as it is. {@link #BEFORE_COPY} runs first with the copy's spec;
         * {@link #DURING_COPY} runs once the copy's disks and machine exist; {@link #FAIL_COPY} then fails it leaving
         * them, so only the controller's own take-back can clear them.
         */
        @Override
        public @NonNull List<ImportedDevice> copyFrom(@NonNull InstanceSpec source, @NonNull InstanceSpec spec,
                                                      boolean extraNics, @NonNull Made made) throws IOException {
            Consumer<InstanceSpec> before = BEFORE_COPY.getAndSet(null);
            if (before != null) {
                before.accept(spec);
            }
            FakeWorkload original = require(source.handle());
            if (this.daemon.containsKey(spec.handle())) {
                throw new IOException("Instance '" + spec.handle() + "' already exists at the server and was left as"
                    + " it is");
            }
            if (extraNics) {
                EXTRA_BRIDGES.add(this.serverName);
            }
            OwnerLabels.Owner owner = ownerOf(spec);
            FakeWorkload copy = new FakeWorkload();
            copy.ownerModel = owner.model();
            copy.ownerId = owner.id();
            copy.storagePool = spec.storagePool();
            copy.definedFor = spec.handle();
            copy.data.putAll(original.data);
            copy.cdroms.putAll(original.cdroms);
            copy.nics.addAll(original.nics);
            for (Map.Entry<String, String> disk : original.disks.entrySet()) {
                FakeVolume from = this.volumes.get(disk.getValue());
                String name = diskVolumeOf(spec, disk.getKey());
                if (this.volumes.containsKey(name)) {
                    throw new IOException("Volume '" + name + "' already exists and was left as it is");
                }
                made.volume(new MadeVolume(FAKE_POOL, name));
                FakeVolume volume = new FakeVolume();
                volume.ownerModel = owner.model();
                volume.ownerId = owner.id();
                volume.sizeGb = from.sizeGb;
                volume.data.putAll(from.data);
                this.volumes.put(name, volume);
                copy.disks.put(disk.getKey(), name);
            }
            made.workload(spec.handle());
            land(spec.handle(), copy);
            Runnable during = DURING_COPY.getAndSet(null);
            if (during != null) {
                during.run();
            }
            if (FAIL_COPY.getAndSet(false)) {
                throw new IOException("the daemon failed the copy of " + source.handle());
            }
            return devicesOf(copy);
        }

        /**
         * As the Incus lane: the noted workload and volumes go exactly, a guest's folder with it, whoever owns what a
         * real helper filled in it (ContainerFolderRemoval only then); absent is success.
         */
        @Override
        public void takeBack(@Nullable String workload, @NonNull List<MadeVolume> volumes) throws IOException {
            IOException refused = workload != null && workload.endsWith(STAND_IN) ? FAIL_TAKE_BACK.getAndSet(null)
                : null;
            if (refused != null) {
                throw refused;
            }
            if (workload != null) {
                this.daemon.remove(workload);
                Path folder = Path.of(guestFolder(workload));
                FileTrees.deleteQuietly(folder);
                ContainerFolderRemoval.remove(folder);
            }
            // A data disk's folder goes with it, whoever owns what a real helper filled in it.
            for (MadeVolume volume : volumes) {
                FakeVolume removed = this.volumes.remove(volume.name());
                if (removed != null) {
                    Path folder = diskFolder(volume.name(), removed);
                    FileTrees.deleteQuietly(folder);
                    ContainerFolderRemoval.remove(folder);
                }
            }
        }

        // -- DeviceAttachSupport: install media, NICs and data disks (resize stays unsupported) -------------

        @Override
        public void ensureDisk(@NonNull InstanceSpec spec, @NonNull String deviceName, int sizeGb)
                throws IOException {
            FakeWorkload workload = require(spec.handle());
            OwnerLabels.Owner owner = ownerOf(spec);
            String name = diskVolumeOf(spec, deviceName);
            FakeVolume volume = this.volumes.computeIfAbsent(name, absent -> {
                FakeVolume created = new FakeVolume();
                created.ownerModel = owner.model();
                created.ownerId = owner.id();
                created.sizeGb = sizeGb;
                return created;
            });
            if (!owner.model().equals(volume.ownerModel) || !owner.id().equals(volume.ownerId)) {
                throw new IOException("volume " + name + " is not this record's");
            }
            workload.disks.put(deviceName, name);
        }

        @Override
        public void resizeDisk(@NonNull InstanceSpec spec, @NonNull String deviceName, int sizeGb)
                throws IOException {
            throw new IOException("the fake native runtime does not resize disks");
        }

        @Override
        public void ensureNic(@NonNull InstanceSpec spec, @NonNull String deviceName) throws IOException {
            List<String> nics = require(spec.handle()).nics;
            EXTRA_BRIDGES.add(this.serverName);
            if (!nics.contains(deviceName)) {
                nics.add(deviceName);
            }
        }

        @Override
        public void ensureCdrom(@NonNull InstanceSpec spec, @NonNull String deviceName,
                                @NonNull String mediaVolume) throws IOException {
            require(spec.handle()).cdroms.put(deviceName, mediaVolume);
        }

        @Override
        public void removeDevice(@NonNull InstanceSpec spec, @NonNull String deviceName, boolean hasVolume)
                throws IOException {
            require(spec.handle()).cdroms.remove(deviceName);
            require(spec.handle()).nics.remove(deviceName);
            require(spec.handle()).disks.remove(deviceName);
            if (hasVolume) {
                deleteVolumes(spec, List.of(deviceName));
            }
        }

        @Override
        public void deleteVolumes(@NonNull InstanceSpec spec, @NonNull List<String> deviceNames) {
            deviceNames.forEach(deviceName -> this.volumes.remove(diskVolumeOf(spec, deviceName)));
        }

        @Override
        public @Nullable Integer diskSizeGb(@NonNull InstanceSpec spec, @NonNull String deviceName) {
            FakeVolume volume = this.volumes.get(diskVolumeOf(spec, deviceName));
            return volume == null ? null : volume.sizeGb;
        }

        @Override
        public @NonNull WorkloadClaim claimOf(@NonNull InstanceSpec spec) throws IOException {
            FakeWorkload workload = this.daemon.get(spec.handle());
            if (workload == null) {
                return WorkloadClaim.ABSENT;
            }
            if (workload.claimUnavailable) {
                throw new IOException("No ownership answer for " + spec.handle());
            }
            OwnerLabels.Owner owner = ownerOf(spec);
            return owner.model().equals(workload.ownerModel)
                && owner.id().equals(workload.ownerId)
                ? WorkloadClaim.OURS : WorkloadClaim.FOREIGN;
        }

        @Override
        public @NonNull ImageIdentity imageIdentity(@NonNull InstanceSpec spec) {
            return new ImageIdentity(spec.image(), "fake-fingerprint");
        }

        // -- InstallSupport ---------------------------------------------------

        /**
         * Run the template's install script in a sibling that shares the instance's
         * volumes. The write into {@code data} IS the script's effect on those volumes,
         * which is what makes "the clear policy wiped them" observable: a destroyed
         * workload took its data with it, so the re-run starts from nothing.
         */
        @Override
        public @NonNull InstallOutcome runInstall(@NonNull InstanceSpec spec,
                                                  @NonNull String installImage,
                                                  @NonNull String script,
                                                  @NonNull Map<String, String> env,
                                                  long timeoutMs) {
            String handle = spec.handle();
            INSTALL_RUNS.computeIfAbsent(handle, key -> new ArrayList<>()).add(script);
            INSTALL_ENV.put(handle, new LinkedHashMap<>(env));
            if (INSTALL_FAILS.contains(handle)) {
                return new InstallOutcome(1, "install script failed");
            }
            FakeWorkload workload = this.daemon.get(handle);
            if (workload != null) {
                workload.data.put("installed", script);
            }
            return new InstallOutcome(0, "install script ok");
        }

        // -- AppUpdateSupport -------------------------------------------------

        /** Runs the update script inside the running workload: the run is recorded, a stopped workload refused. */
        @Override
        public @NonNull InstallOutcome runAppUpdate(@NonNull InstanceSpec spec, @NonNull String script,
                                                    @NonNull Map<String, String> env, long timeoutMs)
                throws IOException {
            requireRunning(spec.handle());
            UPDATE_RUNS.computeIfAbsent(spec.handle(), key -> new ArrayList<>()).add(script);
            return new InstallOutcome(0, "update script ok");
        }

        // -- StatsStreamSupport -----------------------------------------------

        /** The test pushes Docker's NDJSON stats encoding: this fake speaks the Docker driver's wire. */
        @Override
        public @NonNull StatsFeed openStats(@NonNull String handle) throws IOException {
            if (STATS_FAILS.contains(handle)) {
                throw new IOException("the stats stream of " + handle + " did not answer");
            }
            requireRunning(handle);
            ScriptedStream stream = new ScriptedStream();
            STATS_STREAMS.put(handle, stream);
            return new DockerStatsFeed(stream);
        }

        // -- ConsoleStreamSupport ---------------------------------------------

        @Override
        public @NonNull Console openConsole(@NonNull String handle) throws IOException {
            FakeWorkload workload = require(handle);
            ScriptedStream stream = new ScriptedStream(CONSOLE_ANSWERS.computeIfAbsent(handle,
                key -> new ConcurrentHashMap<>()));
            CONSOLE_STREAMS.put(handle, stream);
            return new Console(stream, true, workload.tty);
        }

        @Override
        public boolean consoleExclusive() {
            return exclusiveConsoles;
        }

        @Override
        public boolean attachRequiresRunning() {
            return deferredConsoles;
        }

        @Override
        public void resizeConsole(@NonNull String handle, int cols, int rows) throws IOException {
            FakeWorkload workload = require(handle);
            if (!workload.tty) {
                throw new IOException(handle + " has no pseudo-terminal");
            }
            workload.geometry = cols + "x" + rows;
        }

        @Override
        public @NonNull String consoleTail(@NonNull String handle, int lines)
                throws IOException {
            if (TAIL_FAILS.contains(handle)) {
                throw new IOException("the console of " + handle + " cannot be read");
            }
            // The Incus VM shape: while a console is attached, its log reads empty (the ring buffer is the console's).
            ScriptedStream attached = CONSOLE_STREAMS.get(handle);
            if (deferredConsoles && attached != null && !attached.isClosed()) {
                return "";
            }
            return TAILS.getOrDefault(handle, "");
        }

        @Override
        public @NonNull GuestReport guestAddresses(@NonNull String handle, long timeoutMs) throws IOException {
            return require(handle).running ? new GuestReport(GUEST_INTERFACES.getOrDefault(handle, List.of()),
                SILENT_GUESTS.contains(handle)) : new GuestReport(List.of(), false);
        }

        @Override
        public @Nullable MainCard mainCard(@NonNull String handle) throws IOException {
            // A card on a managed network: no fake guest sits on the local network, where a list is the only way in.
            return this.daemon.containsKey(handle) ? new MainCard(null, null, null) : null;
        }

        @Override
        public @Nullable Integer exitCode(@NonNull String handle) throws IOException {
            FakeWorkload workload = require(handle);
            return workload.running || workload.lateExitReads-- > 0 ? null : 0;
        }

        private @NonNull FakeWorkload requireRunning(@NonNull String handle)
                throws IOException {
            FakeWorkload workload = require(handle);
            if (!workload.running) {
                throw new IOException("workload " + handle + " is not running");
            }
            return workload;
        }

        /**
         * Keeps the staged files on the workload, path to content.
         *
         * AIDEV-NOTE: the real Incus lane stages no files yet; the fake does, so an app carrying a config file (the
         * move between servers' journey) can start on it.
         */
        @Override
        public void stageFiles(@NonNull String handle, @NonNull List<StagedFile> files,
                               @NonNull Map<String, String> ownerLabels) throws IOException {
            FakeWorkload workload = require(handle);
            for (StagedFile file : files) {
                workload.files.put(file.containerPath(), file.content());
            }
        }
    }

    /**
     * The migratable fake kind: native export/import over the in-memory daemons.
     *
     * AIDEV-NOTE: never public. The autoload scan registers every public, no-arg-constructible InstanceKindHandler of
     * the browserTest set at boot, before any class's InstanceKindIsolation snapshot, so a public fake kind stands in
     * every class's kind picker and filter (InstanceSurfacesBrowserTest's stored surfaces caught it). A fixture outside
     * this package names it through {@link #nativeKind()}.
     */
    static final class FakeNativeKind implements InstanceKindHandler {

        @Override public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.NONE; }

        public static final Identifier ID = Identifier.of("hohenheim", "fake_native");
        static final Schema SETTINGS_SCHEMA = new Schema();
        static final StringField IMAGE = SETTINGS_SCHEMA.addField(
            StringField.builder().name("image").build());
        /** The storage pool, declared as the machine kinds declare it, so a move or copy decides it as theirs. */
        static final StringField STORAGE_POOL = SETTINGS_SCHEMA.addField(GuestStoragePool.field());
        /** The fixed MAC address, declared as the machine kinds declare it, so a copy gives it up as theirs. */
        static final StringField MAC_ADDRESS = SETTINGS_SCHEMA.addField(GuestMacAddress.field());
        /** How it stops, declared as the Docker kind declares it (WorkloadStop reads the app's own first). */
        static final StringField STOP_COMMAND = SETTINGS_SCHEMA.addField(InstanceKindFields.stopCommand());
        static final IntegerField STOP_GRACE = SETTINGS_SCHEMA.addField(InstanceKindFields.stopGrace());
        /** The Git connection it builds from, declared as the Git-built kinds declare it, so a move carries it. */
        static final IntegerField GIT_CONNECTION = SETTINGS_SCHEMA.addField(
            GitProviderRefField.builder(GitSourceSchema.PROVIDER_ID).build());
        /** Where it comes back after its server started, declared as every app kind declares it. */
        static final IntegerField START_ORDER = SETTINGS_SCHEMA.addField(StartOrder.orderField());
        static final IntegerField START_WAIT = SETTINGS_SCHEMA.addField(StartOrder.waitField());
        /** The most processes it may hold, declared as the container kinds declare it, so a backup carries it. */
        static final IntegerField PROCESS_LIMIT = SETTINGS_SCHEMA.addField(InstanceKindFields.processLimit());
        /** Whether its backups copy its folders while it runs, declared as the container kinds declare it. */
        static final BooleanField BACKUP_WHILE_RUNNING =
            SETTINGS_SCHEMA.addField(InstanceKindFields.backupWhileRunning());

        static void register() {
            // Each kind on its own: a warm host's registry can hold one of them without the others (the volume kinds
            // were found missing beside a registered native kind, 2026-12-04), and one check for all left them out.
            if (InstanceKinds.getHandler(ID.toString()) == null) {
                InstanceKinds.register(new FakeNativeKind());
            }
            if (InstanceKinds.getHandler(FakeVolumeKind.ID.toString()) == null) {
                InstanceKinds.register(new FakeVolumeKind());
            }
            if (InstanceKinds.getHandler(FakeVolumeSnapshotKind.ID.toString()) == null) {
                InstanceKinds.register(new FakeVolumeSnapshotKind());
            }
        }

        @Override
        public @NonNull Identifier typeId() { return ID; }

        @Override
        public @NonNull String getDisplayName() { return "Fake native"; }

        @Override
        public Icon getIcon() { return Icon.of("flask"); }

        @Override
        public BadgeColor color() { return ColorHue.GRAY; }

        @Override
        public Schema getSchema() { return SETTINGS_SCHEMA; }

        @Override
        public @NonNull Set<String> supportedRuntimes() { return Set.of(HostModel.RUNTIME_INCUS); }

        @Override
        public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
            return new FakeNativeRuntime(serverName);
        }

        @Override
        public @NonNull InstanceSpec specFor(int instanceId,
                                             @NonNull Map<String, Object> settings) {
            // A `container_port` setting declares a PUBLIC publication, exactly as the
            // real port-carrying kinds do. This is the only way a MIGRATABLE (native
            // export/import) spec can carry one: both Incus kinds are structurally
            // publication-free, so the migration refusal would be untestable without it.
            Object port = settings.get("container_port");
            PortPublication publication = port instanceof Number number
                ? new PortPublication(number.intValue(), PortPublication.TCP, true, null, null)
                : null;
            return InstanceSpec.builder("fake-instance-" + instanceId,
                    String.valueOf(settings.getOrDefault("image", "fake/image")),
                    ResourceLimits.none(),
                    new ContainerHardening.Profile("fake", List.of()),
                    OwnerLabels.of(InstanceModel.MODEL_ID, instanceId))
                .publication(publication)
                // The real kinds read the same key off the same vocabulary.
                .tty(ConsoleKind.requireDeclared(settings).interactive())
                .storagePool(GuestStoragePool.declaredIn(settings))
                .build();
        }

        /** Test kinds declare a footprint like any other: the interface has no default. */
        @Override
        public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
            return 128;
        }

        /** Hosts (by name) whose daemon holds no copy of the workload's image; a test adds and clears its own. */
        static final Set<String> IMAGE_MISSING_ON = ConcurrentHashMap.newKeySet();

        /** Refuses a host named in {@link #IMAGE_MISSING_ON} the way a kind refuses a host without its image. */
        @Override
        public void requireImageOn(@NonNull String serverName, @NonNull Map<String, Object> settings) {
            if (IMAGE_MISSING_ON.contains(serverName)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("host_prepared_image_missing")
                    .withArg("name", serverName)
                    .withArg("image", String.valueOf(settings.getOrDefault("image", "fake/image"))));
            }
        }

        /** Serves at once, unless its handle is in {@link #NEVER_SERVING}; records the starts taken before it served. */
        @Override
        public void awaitServing(int instanceId) throws IOException {
            String handle = handleOf(instanceId);
            if (NEVER_SERVING.contains(handle)) {
                throw new IOException(handle + " never answered");
            }
            SERVED_AFTER.put(handle, List.copyOf(STARTS));
        }

        /** Serves, unless its handle is in {@link #NEVER_SERVING}. */
        @Override
        public @NonNull Serving serving(int instanceId) {
            return NEVER_SERVING.contains(handleOf(instanceId)) ? Serving.AWAY : Serving.SERVES;
        }

        /**
         * What a fake host lacks of an app of this kind, in the words and work the real kinds answer: a runtime image
         * not built there is built ({@link RuntimeImages#building}), an image its daemon refuses is pulled and fails.
         */
        @Override
        public @Nullable HostPreparation missingImageOn(@NonNull String serverName,
                                                        @NonNull Map<String, Object> settings,
                                                        @Nullable Row runtimeImage) {
            String image = String.valueOf(settings.getOrDefault("image", "fake/image"));
            if (IMAGES_UNPULLABLE.contains(serverName + " " + image)) {
                return HostPreparation.pull(serverName, image, () -> {
                    throw new IOException("pull access denied for " + image);
                });
            }
            if (runtimeImage == null) {
                return null;
            }
            String built = serverName + " " + runtimeImage.get(RuntimeImageModel.NAME);
            if (RUNTIME_IMAGES_BUILT.contains(built)) {
                return null;
            }
            return RuntimeImages.building(runtimeImage, serverName, () -> {
                Runnable during = DURING_IMAGE_BUILD.getAndSet(null);
                if (during != null) {
                    during.run();
                }
                RUNTIME_IMAGES_BUILT.add(built);
            });
        }

        /** The uid a journey says the app runs as on a host, null by default as for a kind that keeps none. */
        @Override
        public @Nullable Integer volumeOwnerUid(int instanceId, @NonNull String serverName) {
            return VOLUME_OWNER.get();
        }
    }

    /**
     * The VOLUME snapshot lane's kind: {@link VolumeSnapshotSupport} and deliberately NOT
     * {@link NativeSnapshotSupport}, so {@code InstanceSnapshots} takes its controller-side
     * branch -- real tar files under the snapshot root, which is the only lane where a
     * prune has a filesystem payload to fail on.
     */
    static final class FakeVolumeSnapshotKind implements InstanceKindHandler {

        @Override public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.NONE; }

        static final Identifier ID = Identifier.of("hohenheim", "fake_volume_snapshot");

        @Override
        public @NonNull Identifier typeId() { return ID; }

        @Override
        public @NonNull String getDisplayName() { return "Fake volume snapshot"; }

        @Override
        public Icon getIcon() { return Icon.of("flask"); }

        @Override
        public BadgeColor color() { return ColorHue.GRAY; }

        @Override
        public Schema getSchema() { return FakeNativeKind.SETTINGS_SCHEMA; }

        @Override
        public @NonNull Set<String> supportedRuntimes() { return Set.of(HostModel.RUNTIME_INCUS); }

        @Override
        public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
            return new FakeVolumeSnapshotRuntime(serverName);
        }

        @Override
        public @NonNull InstanceSpec specFor(int instanceId,
                                             @NonNull Map<String, Object> settings) {
            // Materialize the DECLARED logical volumes onto the spec the way the real
            // docker kinds do (materialized name -> container path), so create() mints
            // them and the capture/restore seam has something to resolve against.
            Map<String, String> volumes = new LinkedHashMap<>();
            if (settings.get("volumes") instanceof Map<?, ?> declared) {
                declared.forEach((name, path) -> volumes.put(
                    volumeNameOf(instanceId, String.valueOf(name)), String.valueOf(path)));
            }
            // `container_port` declares a PUBLIC publication exactly like FakeNativeKind:
            // the migrate_publication_present refusal is REACHABLE on the volume lane
            // (a real Velocity proxy publishes), so it must be testable there too.
            Object port = settings.get("container_port");
            PortPublication publication = port instanceof Number number
                ? new PortPublication(number.intValue(), PortPublication.TCP, true, null, null)
                : null;
            return InstanceSpec.builder("fake-instance-" + instanceId,
                    String.valueOf(settings.getOrDefault("image", "fake/image")),
                    ResourceLimits.none(),
                    new ContainerHardening.Profile("fake", List.of()),
                    OwnerLabels.of(InstanceModel.MODEL_ID, instanceId))
                .volumes(volumes)
                .publication(publication)
                .build();
        }

        /** Test kinds declare a footprint like any other: the interface has no default. */
        @Override
        public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
            return 128;
        }
    }

    /**
     * The volume lane's runtime: the same in-memory daemon plus a NAMED VOLUME store
     * with Docker's semantics, and the capture half writing REAL files (the payload the
     * snapshot prune must remove is a real directory on the controller). The Docker
     * behaviours the migration lane depends on are modelled faithfully: create MINTS
     * absent volumes and silently REUSES an existing one, destroy keeps volumes,
     * restore MERGES into whatever the volume holds, and removeVolumesForRestore says
     * NO to a volume the daemon does not attribute to this record.
     */
    static final class FakeVolumeSnapshotRuntime
            implements InstanceRuntime, VolumeSnapshotSupport, WorkloadAttribution,
                       LinkNetworkSupport, LandingCreateSupport {

        private final FakeNativeRuntime inner;
        private final Map<String, FakeVolume> volumes;
        private final Set<String> linkNetworks;
        private final String serverName;

        FakeVolumeSnapshotRuntime(String serverName) {
            this.inner = new FakeNativeRuntime(serverName);
            this.volumes = VOLUME_STORES.computeIfAbsent(serverName,
                name -> new ConcurrentHashMap<>());
            this.linkNetworks = LINK_NETWORKS.computeIfAbsent(serverName,
                name -> ConcurrentHashMap.newKeySet());
            this.serverName = serverName;
        }

        // -- LinkNetworkSupport (the Docker driver has it, so this fake must too) ----

        @Override
        public @NonNull String ensureLinkNetwork(@NonNull String linkHandle,
                                                 @NonNull Map<String, String> ownerLabels,
                                                 @NonNull Egress egress) {
            this.linkNetworks.add(linkHandle);
            return "fake-net-" + linkHandle;
        }

        @Override
        public boolean connectToLinkNetwork(@NonNull String linkHandle,
                                            @NonNull String containerHandle,
                                            @NonNull List<String> aliases) throws IOException {
            if (!this.linkNetworks.contains(linkHandle)) {
                throw new IOException("no link network " + linkHandle);
            }
            return false;
        }

        @Override
        public void removeLinkNetwork(@NonNull String linkHandle) {
            this.linkNetworks.remove(linkHandle);
        }

        @Override
        public @NonNull String create(@NonNull InstanceSpec spec) throws IOException {
            String handle = this.inner.create(spec);
            OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
            List<String> made = new ArrayList<>(spec.volumes().keySet());
            made.addAll(keptOf(spec).keySet());
            for (String materialized : made) {
                // Docker's semantics on purpose: an existing volume is REUSED, never
                // recreated -- which is exactly why the migration transport must remove
                // destination debris before restoring, or the restore merges over it.
                this.volumes.computeIfAbsent(materialized, name -> {
                    FakeVolume volume = new FakeVolume();
                    volume.ownerModel = owner.model();
                    volume.ownerId = owner.id();
                    return volume;
                });
            }
            return handle;
        }

        /** The kept volumes of the paths the spec's image declares that nothing covers, by the real driver's rule. */
        private static @NonNull Map<String, String> keptOf(@NonNull InstanceSpec spec) {
            return DockerInstanceRuntime.keptImageVolumes(spec, IMAGE_VOLUMES.getOrDefault(spec.image(), List.of()));
        }

        @Override
        public @NonNull Map<String, String> imageVolumes(@NonNull InstanceSpec spec) {
            Map<String, String> logical = new LinkedHashMap<>();
            keptOf(spec).values().forEach(path -> logical.put(DockerInstanceRuntime.keptImageLogical(path), path));
            return logical;
        }

        /** As the Docker driver: every kept image volume of the handle the record owns, whatever path it held. */
        @Override
        public @NonNull List<String> removeImageVolumes(@NonNull InstanceSpec spec) {
            OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
            List<String> removed = new ArrayList<>();
            this.volumes.entrySet().removeIf(volume -> {
                boolean ours = volume.getKey().matches(Pattern.quote(spec.handle() + "-image-")
                    + "[0-9a-f]{12}") && owner != null && owner.model().equals(volume.getValue().ownerModel)
                    && owner.id().equals(volume.getValue().ownerId);
                if (ours) {
                    removed.add(volume.getKey());
                }
                return ours;
            });
            return removed;
        }

        /**
         * As the Docker driver: a handle or a named volume something holds refuses the landing and is left as it is;
         * each volume and the workload is noted before the create makes them. {@link #BEFORE_LANDING} runs first.
         */
        @Override
        public @NonNull String createLanding(@NonNull InstanceSpec spec, @NonNull Made made,
                                             @NonNull Set<String> landed) throws IOException {
            Consumer<InstanceSpec> before = BEFORE_LANDING.getAndSet(null);
            if (before != null) {
                before.accept(spec);
            }
            if (this.inner.daemon.containsKey(spec.handle())) {
                throw new IOException("Container '" + spec.handle() + "' already exists at the server and was left"
                    + " as it is");
            }
            List<String> lands = new ArrayList<>(spec.volumes().keySet());
            lands.addAll(keptOf(spec).keySet());
            lands.removeAll(landed);
            for (String volume : lands) {
                if (this.volumes.containsKey(volume)) {
                    throw new IOException("Volume '" + volume + "' already exists at the server and was left as it is");
                }
            }
            lands.forEach(volume -> made.volume(new MadeVolume(null, volume)));
            made.workload(spec.handle());
            return create(spec);
        }

        /** Not this fake's: no journey of it lands a volume before its create. */
        @Override
        public @NonNull Set<String> landVolumes(@NonNull InstanceSpec spec, @NonNull Made made) throws IOException {
            throw new IOException("The fake Docker driver makes no volume before its create");
        }

        /** As the Docker driver: the noted container, then the noted volumes; absent is success. */
        @Override
        public void takeBack(@Nullable String workload, @NonNull List<MadeVolume> volumes) {
            if (workload != null) {
                this.inner.destroy(workload);
            }
            volumes.forEach(volume -> this.volumes.remove(volume.name()));
        }

        @Override
        public void start(@NonNull String handle) throws IOException {
            this.inner.start(handle);
        }

        @Override
        public void stop(@NonNull String handle, int graceSeconds) throws IOException {
            this.inner.stop(handle, graceSeconds);
        }

        @Override
        public void destroy(@NonNull String handle) throws IOException {
            // Container only; named volumes survive, exactly like the Docker driver.
            this.inner.destroy(handle);
        }

        @Override
        public void requireAnswers() throws IOException {
            this.inner.requireAnswers();
        }

        @Override
        public @NonNull InstanceStatus status(@NonNull String handle) {
            return this.inner.status(handle);
        }

        @Override
        public @NonNull WorkloadClaim claimOf(@NonNull InstanceSpec spec) throws IOException {
            return this.inner.claimOf(spec);
        }

        private @NonNull FakeVolume requireVolume(@NonNull InstanceSpec spec,
                                                  @NonNull String logicalName)
                throws IOException {
            FakeVolume volume = this.volumes.get(spec.handle() + "-" + logicalName);
            if (volume == null) {
                throw new IOException("no volume " + spec.handle() + "-" + logicalName);
            }
            return volume;
        }

        @Override
        public @NonNull List<CapturedVolume> captureVolumes(
                @NonNull InstanceSpec spec, @NonNull Map<String, String> logicalVolumes,
                @NonNull Path directory, long maxBytesPerVolume) throws IOException {
            this.inner.require(spec.handle());
            List<CapturedVolume> captured = new ArrayList<>();
            for (Map.Entry<String, String> volume : logicalVolumes.entrySet()) {
                FakeVolume payload = requireVolume(spec, volume.getKey());
                Path file = directory.resolve(volume.getKey() + ".tar");
                StringBuilder text = new StringBuilder();
                payload.data.forEach((key, value) ->
                    text.append(key).append('=').append(value).append('\n'));
                Files.writeString(file, text.toString());
                captured.add(new CapturedVolume(volume.getKey(), volume.getValue(),
                    file, Files.size(file)));
            }
            return captured;
        }

        @Override
        public @Nullable Long volumeBytes(@NonNull InstanceSpec spec, @NonNull Map<String, String> logicalVolumes)
                throws IOException {
            long total = 0;
            for (String name : logicalVolumes.keySet()) {
                FakeVolume payload = requireVolume(spec, name);
                if (payload.countedBytes != null) {
                    total += payload.countedBytes;
                    continue;
                }
                StringBuilder text = new StringBuilder();
                payload.data.forEach((key, value) -> text.append(key).append('=').append(value).append('\n'));
                total += text.toString().getBytes(StandardCharsets.UTF_8).length;
            }
            return total;
        }

        @Override
        public void restoreVolumes(@NonNull InstanceSpec spec,
                                   @NonNull Map<String, String> logicalVolumes,
                                   @NonNull Map<String, Path> tars) throws IOException {
            for (Map.Entry<String, Path> tar : tars.entrySet()) {
                FakeVolume volume = requireVolume(spec, tar.getKey());
                // MERGE, not replace: tar extraction over live contents keeps whatever
                // the payload does not name -- the exact hazard removeVolumesForRestore
                // exists to prevent, kept observable here on purpose.
                for (String line : Files.readAllLines(tar.getValue())) {
                    if (line.isBlank()) {
                        continue;
                    }
                    String[] pair = line.split("=", 2);
                    volume.data.put(pair[0], pair.length > 1 ? pair[1] : "");
                }
            }
        }

        @Override
        public void removeVolumesForRestore(@NonNull InstanceSpec spec,
                                            @NonNull Map<String, String> logicalVolumes,
                                            @NonNull Collection<String> names)
                throws IOException {
            OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
            if (owner == null) {
                throw new IOException("spec without owner labels");
            }
            for (String name : names) {
                String materialized = spec.handle() + "-" + name;
                FakeVolume volume = this.volumes.get(materialized);
                if (volume == null) {
                    continue;   // observed absent: create will mint it
                }
                if (!owner.model().equals(volume.ownerModel)
                        || !owner.id().equals(volume.ownerId)) {
                    throw new IOException("REFUSED to remove volume '" + materialized
                        + "': not attributably ours");
                }
                this.volumes.remove(materialized);
            }
        }

        @Override
        public @NonNull ImageIdentity imageIdentity(@NonNull InstanceSpec spec) {
            if (IMAGE_UNREPORTED.contains(this.serverName)) {
                return new ImageIdentity(spec.image(), null);
            }
            String build = IMAGE_BUILDS.get(this.serverName);
            return new ImageIdentity(spec.image(), build == null ? "fake-fingerprint" : "fake-fingerprint-" + build);
        }
    }

    /** A kind whose runtime has NO native export/import: the migrate_unsupported lane. */
    static final class FakeVolumeKind implements InstanceKindHandler {

        @Override public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.NONE; }

        static final Identifier ID = Identifier.of("hohenheim", "fake_volume_only");

        static void register() {
            FakeNativeKind.register();
        }

        @Override
        public @NonNull Identifier typeId() { return ID; }

        @Override
        public @NonNull String getDisplayName() { return "Fake volume-only"; }

        @Override
        public Icon getIcon() { return Icon.of("flask"); }

        @Override
        public BadgeColor color() { return ColorHue.GRAY; }

        @Override
        public Schema getSchema() { return FakeNativeKind.SETTINGS_SCHEMA; }

        @Override
        public @NonNull Set<String> supportedRuntimes() { return Set.of(HostModel.RUNTIME_INCUS); }

        @Override
        public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
            // Same daemon map, but WITHOUT NativeSnapshotSupport on the type.
            FakeNativeRuntime inner = new FakeNativeRuntime(serverName);
            return new InstanceRuntime() {
                @Override
                public @NonNull String create(@NonNull InstanceSpec spec) throws IOException {
                    return inner.create(spec);
                }

                @Override
                public void start(@NonNull String handle) throws IOException {
                    inner.start(handle);
                }

                @Override
                public void stop(@NonNull String handle, int graceSeconds)
                        throws IOException {
                    inner.stop(handle, graceSeconds);
                }

                @Override
                public void destroy(@NonNull String handle) throws IOException {
                    inner.destroy(handle);
                }

                @Override
                public void requireAnswers() throws IOException {
                    inner.requireAnswers();
                }

                @Override
                public @NonNull InstanceStatus status(@NonNull String handle) {
                    return inner.status(handle);
                }
            };
        }

        @Override
        public @NonNull InstanceSpec specFor(int instanceId,
                                             @NonNull Map<String, Object> settings) {
            return InstanceSpec.builder("fake-instance-" + instanceId,
                String.valueOf(settings.getOrDefault("image", "fake/image")),
                ResourceLimits.none(),
                new ContainerHardening.Profile("fake", List.of()),
                OwnerLabels.of(InstanceModel.MODEL_ID, instanceId)).build();
        }

        /** Test kinds declare a footprint like any other: the interface has no default. */
        @Override
        public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
            return 128;
        }
    }

    /** The uid every host of this JVM runs the fake native kind's apps as; a journey sets and clears its own. */
    public static final AtomicReference<Integer> VOLUME_OWNER = new AtomicReference<>();
}
