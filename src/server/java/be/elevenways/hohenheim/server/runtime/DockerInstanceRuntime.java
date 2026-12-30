package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostMode;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.docker.*;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.KeptOldVolumes;
import be.elevenways.hohenheim.server.instance.RestoreCapacity;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.instance.WorkloadStop;
import be.elevenways.hohenheim.server.security.WorkloadNetwork;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.util.PortProbe;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.hohenheim.server.util.ArchiveTree;
import be.elevenways.hohenheim.server.util.PermissionBits;
import be.elevenways.protoblast.server.thread.KeyedLocks;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.http.ProxyTelling;
import be.elevenways.zenit.server.http.TrustedProxies;
import be.elevenways.zenit.server.io.FileOwner;
import be.elevenways.zenit.server.io.FilesystemNodeKind;
import be.elevenways.zenit.server.setting.EnvSettingsSource;
import be.elevenways.zenit.server.setting.ServerSettings;

import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.hohenheim.server.util.StreamRead;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.hohenheim.server.vpn.VpnWayInKind;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.common.util.Uuids;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;

import java.io.BufferedInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The Docker driver of the instance tier: WRAPS {@link DockerClient} (it is not the
 * seam -- Incus is a different transport shape entirely). One container per instance on
 * its OWN private network, owner labels stamped at create on the container, the network
 * AND every named volume, and at most one declared port publication: loopback/tcp rides
 * an ephemeral host port read back after start (record-after), everything else
 * materializes the ledger's pre-allocated claim (see {@link PortPublication}).
 *
 * AIDEV-NOTE: a PUBLIC bind does not weaken the tenant network policy. The
 * WorkloadNetworkPolicy denies are saddr-scoped to the workload's own subnet, inbound
 * player traffic from outside falls through to the chain's accept policy, and a
 * cross-tenant packet aimed at a public port is DNAT'ed (prerouting, before the forward
 * hook) onto the target's PRIVATE subnet address -- where the existing RFC1918 denies
 * drop it. Loopback stays the default and the deliberate posture for everything that
 * does not declare otherwise: the reverse proxy reaches those ports over 127.0.0.1 and
 * the world cannot.
 *
 * AIDEV-NOTE: every PRIVATE-posture workload REFUSES to deploy on a host that cannot
 * enforce the network policy (see {@link WorkloadNetworkPolicy}). That refusal is the
 * whole point: a workload that starts unprotected can reach the host, the cloud
 * metadata service and every other container on the daemon. That
 * covers instances, Docker sites, managed databases and stacks alike -- stack
 * services ARE instances since the stack lowering, so they come through THIS runtime
 * with {@code StackServiceKind} declaring PRIVATE, not through a deployer of their own;
 * the only remaining SHARED_BRIDGE authors are record-less test/preview callers.
 */
public final class DockerInstanceRuntime
        implements InstanceRuntime, VolumeSnapshotSupport, WorkloadAttribution,
                   FileStagingSupport, InstallSupport, PreDeploySupport,
                   ConsoleStreamSupport, LinkNetworkSupport, InstanceFileSupport,
                   StatsStreamSupport, ExecSupport, ExecFollowSupport, PtySupport, FolderFirstUseSupport,
                   CreatedBindingSupport, LandingCreateSupport, SignalSupport, ProgramIdentitySupport,
                   MemoryPressureSupport {

    private final @NonNull DockerClient docker;
    private final @NonNull WorkloadNetworkPolicy policy;
    private final @NonNull NetworkPosture posture;
    private final @NonNull Egress egress;

    /**
     * The daemon transport an interactive shell streams over, or null when the kind that
     * built this runtime offers no shell.
     *
     * AIDEV-NOTE: it is a SEPARATE constructor argument rather than something read off
     * {@link DockerClient} because that client keeps its transport private and is owned by
     * another lane right now. Only kinds whose workloads run as a NON-ROOT uid thread it
     * through (today: WorkspaceKind), and the shell surface's uid gate refuses every other
     * kind before {@link #openPty} could ever be reached -- so a null here is unreachable
     * in production rather than a silent downgrade. {@link #supportsPty()} is what a caller
     * asks, so the absence is still a named refusal and never an exception mid-handshake.
     */
    private final @Nullable DockerTransport ptyTransport;

    /** The server whose daemon this is, null for a runtime built without one (a carry then refuses: no room read). */
    private final @Nullable String serverName;

    public DockerInstanceRuntime(@NonNull DockerClient docker,
                                 @NonNull WorkloadNetworkPolicy policy) {
        this(docker, policy, NetworkPosture.PRIVATE, Egress.OPEN);
    }

    /**
     * @param posture the KIND-declared posture; {@link NetworkPosture#SHARED_BRIDGE} skips
     *        the per-workload network and nft verification entirely, it never degrades a
     *        failed PRIVATE materialization
     * @param egress  the KIND-declared egress posture, materialized into the network
     *        policy alongside the tenant-range denies
     */
    public DockerInstanceRuntime(@NonNull DockerClient docker,
                                 @NonNull WorkloadNetworkPolicy policy,
                                 @NonNull NetworkPosture posture,
                                 @NonNull Egress egress) {
        this(docker, policy, posture, egress, null);
    }

    /**
     * @param ptyTransport the daemon transport an interactive shell streams over; null for
     *        every kind that offers no shell (see the field's note)
     */
    public DockerInstanceRuntime(@NonNull DockerClient docker,
                                 @NonNull WorkloadNetworkPolicy policy,
                                 @NonNull NetworkPosture posture,
                                 @NonNull Egress egress,
                                 @Nullable DockerTransport ptyTransport) {
        this(docker, policy, posture, egress, ptyTransport, null);
    }

    /** @param serverName the server whose daemon this is, whose Docker data disk a remake's carry judges */
    public DockerInstanceRuntime(@NonNull DockerClient docker,
                                 @NonNull WorkloadNetworkPolicy policy,
                                 @NonNull NetworkPosture posture,
                                 @NonNull Egress egress,
                                 @Nullable DockerTransport ptyTransport,
                                 @Nullable String serverName) {
        this.docker = docker;
        this.policy = policy;
        this.posture = posture;
        this.egress = egress;
        this.ptyTransport = ptyTransport;
        this.serverName = serverName;
    }

    /**
     * The driver of a Docker kind on the named host: its private network under the host's policy, and no shell.
     *
     * @param egress the KIND-declared egress posture
     */
    public static @NonNull DockerInstanceRuntime onHost(@NonNull String serverName, @NonNull Egress egress) {
        return new DockerInstanceRuntime(new HostService().clientFor(serverName),
            WorkloadNetworkPolicy.forHost(serverName), NetworkPosture.PRIVATE, egress, null, serverName);
    }

    /** The KIND-declared network posture this runtime was built with. */
    public @NonNull NetworkPosture posture() {
        return this.posture;
    }

    /** The KIND-declared egress posture this runtime materializes into the policy. */
    public @NonNull Egress egress() {
        return this.egress;
    }

    /**
     * The optional spec capabilities this driver DELIVERS; every other requested one is
     * refused by name before anything is created (see {@link SpecFeature}).
     */
    public static final Set<SpecFeature> FEATURES = Collections.unmodifiableSet(EnumSet.of(
        SpecFeature.PSEUDO_TERMINAL, SpecFeature.TMPFS_MOUNTS, SpecFeature.HEALTH_CHECK,
        SpecFeature.WORKDIR, SpecFeature.RUN_USER, SpecFeature.OWN_NETWORK));

    /**
     * @return whether a container's first network is the network of one's own its app's member row makes its
     *         connection, whose rules are its network's (OwnNetworks), so a start verifies no network of its own;
     *         decided by the row, never by the network's name alone
     */
    private boolean onOwnNetwork(@NonNull String handle) throws IOException {
        Map<String, Object> container = this.docker.inspectContainer(handle);
        if (!(container.get("HostConfig") instanceof Map<?, ?> host) || !(host.get("NetworkMode") instanceof String mode)
                || !NetworkCard.isOwnDockerNetwork(mode)) {
            return false;
        }
        OwnerLabels.Owner owner = OwnerLabels.parse(container.get("Config") instanceof Map<?, ?> config
            && config.get("Labels") instanceof Map<?, ?> labels ? labels : null);
        return OwnNetworks.connectionOn(OwnerLabels.instanceIdOf(owner), mode) != null;
    }

    @Override
    public @NonNull String create(@NonNull InstanceSpec spec) throws IOException {
        // The honest refusal, never a silent drop: a spec carrying a capability this driver
        // cannot deliver (cloud-init, a root quota, a bandwidth ceiling, a prepared image)
        // must not start as if it had been honoured.
        SpecFeature.requireSupported(spec, FEATURES, "docker");
        // Replace only a leftover container the daemon attributes to THIS record; a
        // same-named foreign container is a loud refusal, never a force-remove.
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        if (owner == null) {
            throw new IOException("InstanceSpec '" + spec.handle() + "' carries no valid owner"
                + " labels; an unattributable instance container is forbidden by design");
        }
        // Network AND verified kernel policy first: an unenforceable host must not reach
        // the point where an image is pulled, let alone a container created. A
        // SHARED_BRIDGE kind declared no such network, so there is nothing to verify; nor does an app whose
        // connection is a network of one's own, whose rules its network wrote (OwnNetworks) before this create.
        NetworkCard main = NetworkCard.mainOf(spec.networkCards());
        if (main != null && !spec.publications().isEmpty()) {
            throw new DeployFailure.Named(DeployFailure.OWN_NETWORK_PORTS, "REFUSED to publish ports of '"
                + spec.handle() + "': its connection is a network of one's own, which nothing outside it reaches; it"
                + " is reached on its address there.", Map.of("address", main.address()));
        }
        String network = this.posture == NetworkPosture.PRIVATE && main == null
            ? WorkloadNetworks.ensure(this.docker, this.policy, spec.handle(), spec.ownerLabels(),
                this.egress)
            : null;
        this.docker.ensureImage(spec.image(), null);
        Map<String, String> kept = keptImageVolumes(spec);
        // Read before the remake removes it: where the container this create replaces had folders bound, beside where
        // another container of the same app did (a release's predecessor), so a folder bound there no more leaves no
        // mount point its app cannot use.
        Set<String> former = this.formerTargetsLogged(spec.handle(), owner);
        // The container it replaces goes keeping its volumes: what they hold at the kept paths is carried into the
        // kept ones and proven first, and every other anonymous one of it is kept and noted (remake).
        remake(this.docker, spec, kept, this::dockerRoom, this.serverName);
        this.giveMountPointsLogged(spec, owner, former);
        boolean freshVolume = false;
        for (String volume : spec.volumes().keySet()) {
            try {
                this.docker.inspectVolume(volume);
            } catch (DockerClient.ApiException e) {
                if (!e.isNotFound()) {
                    throw e;
                }
                freshVolume = true;
            }
        }
        this.docker.createContainer(spec.handle(), buildSpec(this.numbered(spec), network, kept,
            this.proxyFacts(spec, network)), spec.hardening(), spec.limits().processCap());
        // An extra card joins after the create and before the first start, never as its default route, under the
        // name a card Hohenheim sets up has inside (NetworkCard.nameInside), so its connection stays eth0.
        for (NetworkCard card : spec.networkCards()) {
            if (!card.takesWayOut()) {
                this.docker.connectContainerAt(card.dockerNetwork(), spec.handle(), card.address(),
                    card.ownNames(), card.nameInside());
            }
        }
        if (freshVolume) {
            // A new volume over an empty image directory is root-owned: its root goes to the workload's own user
            // before the first start, through the files sibling (adoptEmptyVolumeRoots), which then goes. An image
            // the sibling cannot run in (no sleep, no shell) starts as it always did: logged, never a refused deploy.
            try {
                this.browsableHandle(spec);
            } catch (IOException unadopted) {
                Blast.log("FILES: could not give the new volumes of", spec.handle(), "to its user -",
                    unadopted.getMessage());
            } finally {
                OwnerLabels.removeHelperIfOwnedBy(this.docker, OneShot.FILES.beside(spec.handle()), owner.model(),
                    owner.id());
            }
        }
        return spec.handle();
    }

    @Override
    public void fetchImage(@NonNull InstanceSpec spec) throws IOException {
        this.docker.ensureImage(spec.image(), null);
    }

    @Override
    public void start(@NonNull String handle) throws IOException {
        // Docker networks survive a host reboot; nftables rules do not. Re-verifying here
        // is what stops a reboot from turning every stopped instance into an unisolated one.
        if (this.posture == NetworkPosture.PRIVATE && !onOwnNetwork(handle)) {
            WorkloadNetworks.ensureForStart(this.docker, this.policy, handle, this.egress);
        }
        // A files sibling a stopped app's file verbs started would sleep on beside the app for up to an hour, on the
        // same volumes: the app's own start ends it, as the app's own handle serves the file verbs from now on.
        try (KeyedLocks.Held held = FILES_SIBLING_LOCKS.hold(OneShot.FILES.beside(handle))) {
            removeBeside(handle, OneShot.FILES);
        }
        this.docker.startContainer(handle);
        // AIDEV-NOTE: a TTY container's pseudo-terminal has NO size until someone resizes
        // it (the daemon only sizes it for an attached CLI client): a TUI that starts
        // before a viewer connects would read 0x0 columns. HostConfig.ConsoleSize would
        // size it at create, but Docker honours that on Linux only from API 1.42, and
        // starfleet's daemon is 20.10 (1.41) -- so the geometry is given right after
        // start, and every viewer re-sizes it to its own terminal on connect.
        if (ttyOf(handle)) {
            this.docker.resizeTty(handle, ConsoleStreamSupport.INITIAL_COLS,
                ConsoleStreamSupport.INITIAL_ROWS);
        }
        this.routeStarted(handle);
    }

    /**
     * Gives a container just started the routes of its cards on networks of one's own, which go with its network
     * namespace at every stop: the app's member rows say them, as they say its connection ({@link #onOwnNetwork}).
     *
     * AIDEV-NOTE: every start of an app's container passes {@link #start} (Hohenheim's containers carry no restart
     * policy of the daemon's; a crash comes back through InstanceConsoles), so the routes need no sweep. Without them
     * the app's packets for a range leave by its own bridge, so a start that cannot write them is stopped and refused.
     * What it sends in the half second before they stand does too. A container started by hand on the server gets them
     * at Hohenheim's next start of it.
     */
    private void routeStarted(@NonNull String handle) throws IOException {
        Map<String, Object> container = this.docker.inspectContainer(handle);
        Integer instanceId = OwnerLabels.instanceIdOf(OwnerLabels.parse(RawValues.map(RawValues.map(
            container.get("Config")).get("Labels"))));
        if (instanceId == null) {
            return;
        }
        int app = OwnNetworks.appOf(instanceId);
        List<NetworkCard> cards = OwnNetworks.cardsHeldBy(app);
        if (app != instanceId && container.get("NetworkSettings") instanceof Map<?, ?> settings
                && settings.get("Networks") instanceof Map<?, ?> joined) {
            // A release beside the one that serves holds no card yet, and is given its routes with it.
            cards = cards.stream().filter(card -> joined.containsKey(card.dockerNetwork())).toList();
        }
        if (cards.isEmpty()) {
            return;
        }
        if (cards.stream().anyMatch(card -> !card.routes().isEmpty())) {
            try {
                this.writeRoutes(handle, cards);
            } catch (IOException | RuntimeException unrouted) {
                try {
                    this.docker.stopContainer(handle, 0);
                } catch (IOException | RuntimeException running) {
                    unrouted.addSuppressed(running);
                }
                throw unrouted;
            }
        }
        OwnNetworks.routesGiven(app, cards);
    }

    /** How long the routes helper may take. */
    private static final long ROUTES_TIMEOUT_MS = 30_000;

    /**
     * Brings the routes in a container's network namespace level with its cards', through a helper in that namespace
     * ({@link ContainerHardening#NETWORK_ROUTES}); a container that does not run has no namespace, and gets them at
     * its start.
     */
    private void writeRoutes(@NonNull String handle, @NonNull List<NetworkCard> cards) throws IOException {
        if (this.status(handle).state() != ContainerState.RUNNING) {
            return;
        }
        OwnerLabels.Owner owner = OwnerLabels.parse(RawValues.map(RawValues.map(
            this.docker.inspectContainer(handle).get("Config")).get("Labels")));
        if (owner == null) {
            throw new IOException("Container '" + handle + "' carries no valid owner labels; its routes are not ours");
        }
        String helper = OneShot.ROUTES.beside(handle);
        String ranges = String.join(", ", cards.stream().flatMap(card -> card.ranges().stream()).distinct().toList());
        PreDeploySupport.Outcome outcome;
        try (KeyedLocks.Held held = FILES_SIBLING_LOCKS.hold(helper)) {
            try {
                // The image of the network's way in, which runs on this same machine; its shell runs as root.
                this.docker.ensureImage(VpnWayInKind.IMAGE, null);
                OwnerLabels.removeHelperIfOwnedBy(this.docker, helper, owner.model(), owner.id());
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("Image", VpnWayInKind.IMAGE);
                body.put("Labels", OwnerLabels.of(owner.model(), owner.id()));
                body.put("Entrypoint", List.of("/bin/sh", "-c"));
                body.put("Cmd", List.of(CardRoutes.script(NetworkCard.routedOnce(cards), false)));
                body.put("HostConfig", new LinkedHashMap<>(Map.of("NetworkMode", "container:" + handle)));
                outcome = this.runToCompletion(helper, body, ContainerHardening.NETWORK_ROUTES, null,
                    ROUTES_TIMEOUT_MS, 20, ignored -> { }, "routes", this::endByDaemon);
            } catch (IOException | RuntimeException failed) {
                if (this.ended(handle)) {
                    return;
                }
                throw new GuestCardRefused(GuestCardRefused.key("guest_card_routes_failed").withArg("ranges", ranges)
                    .withArg("output", String.valueOf(failed.getMessage())), "The routes of '" + handle
                    + "' could not be written: " + failed.getMessage(), failed);
            }
        }
        // An app that ended meanwhile took the namespace with it: its end is judged where every app's is.
        if ((outcome.timedOut() || outcome.exitCode() != 0) && !this.ended(handle)) {
            String output = outcome.timedOut() ? "no answer in " + ROUTES_TIMEOUT_MS / 1000 + " s"
                : outcome.outputTail().trim();
            throw GuestCardRefused.of(GuestCardRefused.key("guest_card_routes_failed").withArg("ranges", ranges)
                .withArg("output", output), "The routes of '" + handle + "' could not be written: " + output);
        }
    }

    /** @return whether a container is known to run no more; false for a daemon that does not answer */
    private boolean ended(@NonNull String handle) throws IOException {
        ContainerState state = this.status(handle).state();
        return state == ContainerState.STOPPED || state == ContainerState.ABSENT;
    }

    /** A container's names are the daemon's to answer, so only its routes are written again ({@link #settleCards}). */
    @Override
    public @NonNull GuestCardOutcome settleRoutes(@NonNull String handle, @NonNull List<NetworkCard> cards)
            throws IOException {
        this.writeRoutes(handle, cards);
        return GuestCardOutcome.NONE;
    }

    /** Whether the daemon created this container with a pseudo-terminal ({@code Config.Tty}). */
    private boolean ttyOf(@NonNull String handle) throws IOException {
        Map<String, Object> inspect = this.docker.inspectContainer(handle);
        return inspect.get("Config") instanceof Map<?, ?> config
            && Boolean.TRUE.equals(config.get("Tty"));
    }

    @Override
    public void stop(@NonNull String handle, int graceSeconds) throws IOException {
        this.docker.stopContainer(handle, graceSeconds);
    }

    @Override
    public void destroy(@NonNull String handle) throws IOException {
        // A one-shot sibling a controller crash or a lost removal left behind dies with its workload, and first: it
        // sits on the workload's network, which the teardown below could not remove while it is attached.
        removeBeside(handle, OneShot.values());
        removeWorkload(this.docker, handle, this::dockerRoom, this.serverName);
        // The network and its kernel chains are OURS and nothing else uses them, so they
        // die with the workload -- unlike a named volume, there is nothing in them to lose.
        if (this.posture == NetworkPosture.PRIVATE) {
            WorkloadNetworks.teardown(this.docker, this.policy, handle);
        }
    }

    /**
     * Removes the workload's container keeping every volume it mounts: an app's goes as a remake's does
     * ({@link #retire}), so an older one's anonymous volumes at the paths its image declares are carried into the
     * kept volumes first (a move, a snapshot or a restore then reads them by their logical name) and every other one
     * is kept and noted; a container this controller cannot attribute to an app is removed keeping its volumes, its
     * anonymous ones noted on the server's own list ({@link #removeKeepingVolumes}).
     *
     * @param server the server whose daemon this is, null for the app's own (where KeptOldVolumes notes them)
     * @throws CarryFailed when an old volume could not be carried; the container and its volumes are as they were,
     *                     running again when it ran
     */
    public static void removeWorkload(@NonNull DockerClient docker, @NonNull String handle, @NonNull CarryRoom room,
                                      @Nullable String server) throws IOException {
        Map<String, Object> inspect;
        try {
            inspect = docker.inspectContainer(handle);
        } catch (DockerClient.ApiException e) {
            if (!e.isNotFound()) {
                throw e;
            }
            return;   // observed absent, which is the outcome destroy exists for
        }
        OwnerLabels.Owner owner = OwnerLabels.parse(labelsOf(inspect));
        if (!OwnerLabels.isOurs(owner) || OwnerLabels.instanceIdOf(owner) == null) {
            removeKeepingVolumes(docker, handle, owner, inspect, server);
            return;
        }
        // By the reference it was made from: a path that image no longer declares keeps its old volume, noted.
        Object reference = RawValues.map(inspect.get("Config")).get("Image");
        InstanceSpec retiring = InstanceSpec.builder(handle, String.valueOf(reference instanceof String named
                && !named.isBlank() ? named : inspect.get("Image")), ResourceLimits.none(),
            ContainerHardening.STRICT, OwnerLabels.of(owner.model(), owner.id())).build();
        retire(docker, handle, owner, inspect, retiring, keptAt(docker, inspect, retiring), room, server);
    }

    /**
     * Removes the container under the name when the daemon attributes it to that record, keeping every volume it
     * mounts: what a predecessor of the app {@code into} (a pre-lowering database engine's or stack service's
     * container, a kept engine's) held at the paths into's image declares is carried into into's kept volumes, its
     * other anonymous volumes noted on that app ({@link #retire}); with no app after it, they are noted on the server's
     * own list.
     *
     * @param into   the app that takes the container's place, live or trashed, as its stored settings make it; null
     *               for none
     * @param server the server whose daemon this is, null for the app's own
     * @return true when a container was removed, false when none held the name
     * @throws OwnerLabels.NotOurs when one does that is not attributably the record's
     * @throws CarryFailed         when an old volume could not be carried; the container and its volumes are as
     *                             they were, running again when it ran
     */
    public static boolean retireOwned(@NonNull DockerClient docker, @NonNull String container,
                                      @NonNull Identifier model, @NonNull Object recordId,
                                      @Nullable InstanceSpec into, @NonNull CarryRoom room, @Nullable String server)
            throws IOException {
        Map<String, Object> inspect = OwnerLabels.inspectOwned(docker, container, model, recordId);
        if (inspect == null) {
            return false;
        }
        OwnerLabels.Owner owner = Objects.requireNonNull(OwnerLabels.parse(labelsOf(inspect)));
        if (into == null) {
            removeKeepingVolumes(docker, container, owner, inspect, server);
        } else {
            retire(docker, container, owner, inspect, into, keptAt(docker, inspect, into), room, server);
        }
        return true;
    }

    /**
     * Removes a container no app takes the place of (an orphan whose record is gone, one another controller made),
     * keeping every volume it mounts: its anonymous ones are noted on the server's own list first, naming it and the
     * record its owner labels name; absent is removed. A removal that fails starts it again when it ran, its notes
     * withdrawn ({@link #undo}).
     *
     * @param server the server whose daemon this is, null for the local one
     */
    public static void removeKeepingVolumes(@NonNull DockerClient docker, @NonNull String container,
                                            @Nullable String server) throws IOException {
        Map<String, Object> inspect;
        try {
            inspect = docker.inspectContainer(container);
        } catch (DockerClient.ApiException e) {
            if (!e.isNotFound()) {
                throw e;
            }
            return;
        }
        removeKeepingVolumes(docker, container, OwnerLabels.parse(labelsOf(inspect)), inspect, server);
    }

    private static void removeKeepingVolumes(@NonNull DockerClient docker, @NonNull String container,
                                             OwnerLabels.@Nullable Owner owner, @NonNull Map<String, Object> inspect,
                                             @Nullable String server) throws IOException {
        Map<String, String> anonymous = new LinkedHashMap<>();
        volumeMountsOf(inspect).forEach((volume, path) -> {
            if (KeptOldVolumes.anonymous(volume)) {
                anonymous.put(volume, path);
            }
        });
        // Noted before anything stops: a crash from here on leaves a note, never a volume nobody names.
        Integer instanceId = OwnerLabels.isOurs(owner) ? OwnerLabels.instanceIdOf(owner) : null;
        List<String> noted = KeptOldVolumes.keep(instanceId, server, container, owner, anonymous, Set.of());
        boolean stopped = running(inspect);
        try {
            if (stopped) {
                try {
                    docker.stopContainer(container, 10);
                } catch (IOException ignored) {
                    // stop is a courtesy; the removal below is the authority
                }
            }
            try {
                docker.removeContainerKeepingVolumes(container, true);
            } catch (DockerClient.ApiException e) {
                if (!e.isNotFound()) {
                    throw e;   // refused: NOT gone
                }
            }
        } catch (IOException | RuntimeException failed) {
            undo(docker, container, stopped, List.of(), instanceId, server, noted);
            throw failed;
        }
    }

    /** @return the owner labels of an inspected container, null when it has none */
    private static @Nullable Map<?, ?> labelsOf(@NonNull Map<String, Object> inspect) {
        return RawValues.map(inspect.get("Config")).get("Labels") instanceof Map<?, ?> labels ? labels : null;
    }

    /**
     * @return the kept image volumes of {@code into}, but for a path the inspected container covers with a named
     *         volume of its own (an older Hohenheim's), which stays as it is and is never copied
     */
    private static @NonNull Map<String, String> keptAt(@NonNull DockerClient docker,
                                                       @NonNull Map<String, Object> inspect,
                                                       @NonNull InstanceSpec into) throws IOException {
        Map<String, String> kept = new LinkedHashMap<>(keptImageVolumes(docker, into));
        volumeMountsOf(inspect).forEach((volume, path) -> {
            if (!KeptOldVolumes.anonymous(volume) && !keptImageVolumeName(into.handle(), path).equals(volume)) {
                kept.values().remove(path);
            }
        });
        return kept;
    }

    /** What a kept image volume's name adds to its workload's handle: {@code <handle>-image-<12 hex of its path>}. */
    static final String KEPT_IMAGE_VOLUME = "-image-";

    /**
     * The volumes the workload's image declares, kept over every remake: the app's data, as its declared volumes are,
     * so they go only with its delete with its data (InstanceService.removeNamedVolumes), never with its container.
     *
     * AIDEV-NOTE: removed by the exact name a kept volume of this handle has ({@code <handle>-image-<12 hex>}) AND the
     * daemon's owner labels of this record, whatever path its image declares now: an image that dropped a VOLUME
     * leaves its volume kept until then.
     */
    @Override
    public @NonNull List<String> removeImageVolumes(@NonNull InstanceSpec spec) throws IOException {
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        if (owner == null) {
            throw new IOException("InstanceSpec '" + spec.handle() + "' carries no valid owner labels; a removal"
                + " cannot verify volume ownership without them");
        }
        // A fresh volume a carry left beside a kept one (CARRY_NEXT) is the app's too: one a crash left goes with it.
        Pattern exact = Pattern.compile(Pattern.quote(spec.handle() + KEPT_IMAGE_VOLUME) + "[0-9a-f]{12}(?:"
            + Pattern.quote(CARRY_NEXT) + ")?");
        List<String> removed = new ArrayList<>();
        for (Object listed : this.docker.listVolumes()) {
            if (listed instanceof Map<?, ?> volume && volume.get("Name") instanceof String name
                    && exact.matcher(name).matches()
                    && OwnerLabels.matches(OwnerLabels.parse(volume.get("Labels") instanceof Map<?, ?> labels
                        ? labels : null), owner)) {
                try {
                    this.docker.removeVolume(name, false);
                } catch (DockerClient.ApiException e) {
                    if (!e.isNotFound()) {
                        throw e;
                    }
                }
                removed.add(name);
            }
        }
        return removed;
    }

    /** The kept image volumes, by the logical name a snapshot, backup or move speaks ({@code image-<12 hex>}). */
    @Override
    public @NonNull Map<String, String> imageVolumes(@NonNull InstanceSpec spec) throws IOException {
        Map<String, String> logical = new LinkedHashMap<>();
        keptImageVolumes(spec).values().forEach(path -> logical.put(keptImageLogical(path), path));
        return logical;
    }

    /** {@link #keptImageVolumes(InstanceSpec, Collection)} of the paths the daemon's image of the spec declares. */
    private @NonNull Map<String, String> keptImageVolumes(@NonNull InstanceSpec spec) throws IOException {
        return keptImageVolumes(this.docker, spec);
    }

    /** {@link #keptImageVolumes(InstanceSpec, Collection)} of the paths that daemon's image of the spec declares. */
    private static @NonNull Map<String, String> keptImageVolumes(@NonNull DockerClient docker,
                                                                 @NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> image;
        try {
            image = docker.inspectImage(spec.image());
        } catch (DockerClient.ApiException e) {
            if (!e.isNotFound()) {
                throw e;
            }
            // Only a daemon that lost the image since ensureImage answers this: its create refuses the spec anyway.
            return Map.of();
        }
        List<String> declared = new ArrayList<>();
        if (image.get("Config") instanceof Map<?, ?> config && config.get("Volumes") instanceof Map<?, ?> volumes) {
            volumes.keySet().forEach(path -> declared.add(String.valueOf(path)));
        }
        return keptImageVolumes(spec, declared);
    }

    /**
     * The named volume per path the spec's image declares a volume at (a Dockerfile's VOLUME) that no mount of the
     * spec covers, by name: kept over every remake of the workload, as an anonymous one is not.
     *
     * AIDEV-NOTE: the daemon gives such a path an ANONYMOUS volume when nothing is mounted there, and a container
     * removed with {@code rm -v} goes with its anonymous volumes ({@code DockerClient.removeContainer}, R14 P6), so
     * whatever an app wrote there was lost at each remake: a moved app's every restart, a shared folder's change, a
     * remake on claims (review of 2026-12-06). A named volume of a fixed name is never removed with a container and is
     * mounted again by name, also by a create a crash interrupted; the daemon fills a new one with what the image holds
     * at the path, as it fills an anonymous one. It is the app's data as its declared volumes are: in the one list of
     * them (InstanceSnapshots.logicalVolumes, by {@link #keptImageLogical}), so snapshots, backups and moves carry it,
     * and it goes only with the app's delete with its data ({@link #removeImageVolumes}), never with a destroy.
     *
     * @param declared the container paths the image declares as volumes
     */
    public static @NonNull Map<String, String> keptImageVolumes(@NonNull InstanceSpec spec,
                                                                @NonNull Collection<String> declared) {
        Set<String> covered = new HashSet<>(spec.volumes().values());
        covered.addAll(spec.binds().values());
        covered.addAll(spec.tmpfs().keySet());
        Map<String, String> kept = new LinkedHashMap<>();
        for (String path : declared) {
            if (!covered.contains(path)) {
                kept.put(keptImageVolumeName(spec.handle(), path), path);
            }
        }
        return kept;
    }

    /** @return the kept volume a workload's image declares at that path ({@link #keptImageVolumes}) */
    public static @NonNull String keptImageVolumeName(@NonNull String handle, @NonNull String path) {
        return handle + "-" + keptImageLogical(path);
    }

    /** @return the logical name of the kept volume at that path, the same whatever the workload's handle */
    public static @NonNull String keptImageLogical(@NonNull String path) {
        return KEPT_IMAGE_VOLUME.substring(1) + DigestAlgorithm.SHA_256.hex(path.getBytes(StandardCharsets.UTF_8))
            .substring(0, 12);
    }

    /** Where a carrier mounts each old volume it copies from: {@code <this>/<n>/<basename of its path>}. */
    private static final String CARRY_SOURCE = "/hohenheim-carry";

    /** What the Docker data disk of a runtime's server has free, the room a carry judges before it copies. */
    @FunctionalInterface
    public interface CarryRoom {
        long freeBytes() throws IOException;
    }

    /** The free room of this runtime's server's Docker data disk; refused for a runtime built without its server. */
    private long dockerRoom() throws IOException {
        return roomOn(this.serverName, this.docker).freeBytes();
    }

    /** @return the free room of that server's Docker data disk, refused for an unknown server when asked */
    public static @NonNull CarryRoom roomOn(@Nullable String serverName, @NonNull DockerClient docker) {
        return () -> {
            if (serverName == null) {
                throw new IOException("the server of this runtime is not known, so the room on its Docker data disk"
                    + " cannot be judged");
            }
            return RestoreCapacity.dockerAvailableBytes(serverName, docker);
        };
    }

    /**
     * Removes the container a create replaces through {@link #retire}, keeping every volume it mounts.
     *
     * @param kept   the new container's kept image volumes, by name ({@link #keptImageVolumes})
     * @param server the server whose daemon this is, null for the app's own (where KeptOldVolumes notes them)
     * @return the old anonymous volumes kept, container path by volume name
     * @throws CarryFailed naming the path whose files could not be carried, or the room the copy lacks; the old
     *                     container and every volume it mounts are as they were, running again when it ran
     */
    public static @NonNull Map<String, String> remake(@NonNull DockerClient docker, @NonNull InstanceSpec spec,
                                                      @NonNull Map<String, String> kept, @NonNull CarryRoom room,
                                                      @Nullable String server) throws IOException {
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        if (owner == null) {
            throw new IOException("InstanceSpec '" + spec.handle() + "' carries no valid owner labels; an"
                + " unattributable instance container is forbidden by design");
        }
        Map<String, Object> old = ownWorkload(docker, spec, owner);
        if (old == null) {
            // None, or another record's under the name: refused, left as it is.
            OwnerLabels.removeIfOwnedBy(docker, spec.handle(), owner.model(), owner.id(), false);
            return Map.of();
        }
        return retire(docker, spec.handle(), owner, old, spec, kept, room, server);
    }

    /**
     * THE removal of an app's container, every one but the delete with its data's: every volume it mounts is kept.
     * What it holds on another volume at a kept path no kept volume is at yet is carried into one and proven first
     * ({@link #copyCarried}), that old volume removed only then; every other anonymous volume of it, and each carried
     * one until it is removed, is noted on the app (KeptOldVolumes, its server's own list when no stored row is the
     * app), logged and named by the app's health, before anything of it stops.
     *
     * AIDEV-NOTE: never {@code rm -v} here (review of 2026-12-06): an anonymous volume holds what the app wrote
     * wherever its image declared a VOLUME that nothing covered when the container was made, and a path a named volume
     * or folder covers now, or one the image no longer declares, would otherwise lose that data unread. A remake, a
     * destroy (a move's source, a snapshot restore, a release's candidate), a predecessor's retirement
     * ({@link #retireOwned}) and so a delete with data all come here; the delete with data then removes the kept
     * volumes and the noted ones (InstanceService.removeData).
     *
     * AIDEV-NOTE: a kept volume already there while the old container still mounts another volume at its path is NEVER
     * removed or copied over (review of 2026-12-07): it may be what the app has run on since, so the old volume is kept
     * beside it and noted as such, and nothing is copied; only a kept volume a cut carry of that very old volume made
     * ({@link #CARRIED_FROM}) is made again. Any failure once the notes are written takes this removal back
     * ({@link #undo}): the container runs again when it ran, so a routine deploy never leaves a running database
     * stopped.
     *
     * @param container the old container's name: the app's handle, or a predecessor's of another shape
     * @param owner     what the old container's owner labels name
     * @param old       the container as the daemon inspects it
     * @param into      the app whose kept volumes receive what it held, and whose row notes the rest
     * @param kept      into's kept image volumes, by name
     * @return the old anonymous volumes kept, container path by volume name
     */
    private static @NonNull Map<String, String> retire(@NonNull DockerClient docker, @NonNull String container,
                                                       OwnerLabels.@NonNull Owner owner,
                                                       @NonNull Map<String, Object> old, @NonNull InstanceSpec into,
                                                       @NonNull Map<String, String> kept, @NonNull CarryRoom room,
                                                       @Nullable String server) throws IOException {
        OwnerLabels.Owner app = Objects.requireNonNull(OwnerLabels.parse(into.ownerLabels()));
        Map<String, String> carried = new LinkedHashMap<>();
        Map<String, String> beside = new LinkedHashMap<>();
        for (Map.Entry<String, String> held : heldAtKeptPaths(old, into, kept).entrySet()) {
            boolean before = keptBefore(docker, keptImageVolumeName(into.handle(), held.getKey()), held.getValue());
            (before ? beside : carried).put(held.getValue(), held.getKey());
        }
        Map<String, String> left = new LinkedHashMap<>();
        volumeMountsOf(old).forEach((volume, path) -> {
            if (!kept.containsValue(path) && KeptOldVolumes.anonymous(volume)) {
                left.put(volume, path);
            }
        });
        Integer instanceId = OwnerLabels.instanceIdOf(app);
        // The claim, before anything stops, a carried volume too until it is removed: a crash from here on leaves a
        // note, never a volume nobody names.
        Map<String, String> noted = new LinkedHashMap<>(left);
        noted.putAll(beside);
        noted.putAll(carried);
        List<String> notedNow = KeptOldVolumes.keep(instanceId, server, container, owner, noted, beside.keySet());
        beside.forEach((volume, path) -> Blast.log("VOLUMES: the kept volume", keptImageVolumeName(into.handle(), path),
            "at", path, "was there before", container, "went, so the old volume", volume,
            "was not copied over it and is kept beside it"));
        boolean stopped = false;
        List<String> made = new ArrayList<>();
        try {
            Map<String, String> sources = carried.isEmpty() ? null : planCarry(docker, into, app, carried, room);
            if (running(old)) {
                stopped = true;
                try {
                    // A store read while it is written is torn; the removal was about to end this container anyway.
                    docker.stopContainer(container, WorkloadStop.carryGraceSeconds(instanceId));
                } catch (IOException failed) {
                    if (sources != null) {
                        throw new CarryFailed(String.join(", ", carried.values()), failed);
                    }
                    // Without a carry the stop is a courtesy; the removal below is the authority.
                }
            }
            if (sources != null) {
                copyCarried(docker, into, app, sources, made);
            }
            OwnerLabels.removeIfOwnedBy(docker, container, owner.model(), owner.id(), false);
        } catch (IOException | RuntimeException failed) {
            undo(docker, container, stopped, made, instanceId, server, notedNow);
            throw failed;
        }
        List<String> removed = new ArrayList<>();
        Map<String, String> unremoved = new LinkedHashMap<>();
        for (Map.Entry<String, String> volume : carried.entrySet()) {
            if (!KeptOldVolumes.anonymous(volume.getKey())) {
                continue;
            }
            try {
                docker.removeVolume(volume.getKey(), false);
                removed.add(volume.getKey());
            } catch (DockerClient.ApiException absent) {
                if (absent.isNotFound()) {
                    removed.add(volume.getKey());
                } else {
                    unremoved.put(volume.getKey(), volume.getValue());
                }
            } catch (IOException | RuntimeException stays) {
                unremoved.put(volume.getKey(), volume.getValue());
            }
        }
        KeptOldVolumes.forget(instanceId, server, removed);
        if (!unremoved.isEmpty()) {
            // Its files are in the kept volume, proven: what stays is a copy no container mounts, still noted as kept.
            Blast.log("VOLUMES: the carried old volumes", unremoved.keySet(), "of", container, "were not removed");
        }
        Map<String, String> all = new LinkedHashMap<>(left);
        all.putAll(beside);
        all.putAll(unremoved);
        return all;
    }

    /**
     * Takes back what a removal did before it failed, each step tried whatever the one before it did: the volumes its
     * carry made go (none ever held the app's data: the old container still mounts what they were copied from), the
     * container is started again when the removal stopped it, and the notes the removal wrote are withdrawn.
     *
     * @param made  the volumes the carry made, or was about to make
     * @param noted the old volumes the removal noted that were not noted before it
     */
    private static void undo(@NonNull DockerClient docker, @NonNull String container, boolean stopped,
                             @NonNull List<String> made, @Nullable Integer instanceId, @Nullable String server,
                             @NonNull List<String> noted) {
        for (String volume : made) {
            try {
                docker.removeVolume(volume, false);
            } catch (DockerClient.ApiException absent) {
                if (!absent.isNotFound()) {
                    Blast.log("VOLUMES: could not remove the unproven volume", volume, "-", absent.getMessage());
                }
            } catch (IOException | RuntimeException left) {
                Blast.log("VOLUMES: could not remove the unproven volume", volume, "-", left.getMessage());
            }
        }
        if (stopped) {
            try {
                docker.startContainer(container);
                Blast.log("VOLUMES: started", container, "again: its removal failed");
            } catch (IOException | RuntimeException left) {
                Blast.log("VOLUMES: could not start", container, "again after its removal failed -", left.getMessage());
            }
        }
        try {
            KeptOldVolumes.forget(instanceId, server, noted);
        } catch (RuntimeException left) {
            Blast.log("VOLUMES: could not withdraw the notes of", container, "-", left.getMessage());
        }
    }

    /** @return whether the inspected container runs */
    private static boolean running(@NonNull Map<String, Object> inspect) {
        return RawValues.map(inspect.get("State")).get("Running") instanceof Boolean running && running;
    }

    /** What a fresh volume a carry fills beside a kept volume's name adds to that name, until it made the kept one. */
    private static final String CARRY_NEXT = "-next";

    /** The label each volume a carry makes carries: the name of the old volume it was copied from. */
    static final String CARRIED_FROM = "be.elevenways.hohenheim.carried_from";

    /**
     * @return whether the kept volume is there and no cut carry of {@code old} made it ({@link #CARRIED_FROM}): one a
     *         removal never removes or copies over
     */
    private static boolean keptBefore(@NonNull DockerClient docker, @NonNull String keptName, @NonNull String old)
            throws IOException {
        Map<String, Object> inspect;
        try {
            inspect = docker.inspectVolume(keptName);
        } catch (DockerClient.ApiException e) {
            if (e.isNotFound()) {
                return false;
            }
            throw e;
        }
        return !(inspect.get("Labels") instanceof Map<?, ?> labels && old.equals(labels.get(CARRIED_FROM)));
    }

    /**
     * Readies a carry before anything stops: every helper of the app mounting an old volume and any carrier left over
     * go, so do the fresh volume and the kept one a carry of the same old volume a crash cut short made, and the room
     * the copies take (each old volume twice, the fresh copy and the kept volume made from it, and
     * {@link DatabaseBackups#DUMP_FREE_RESERVE_BYTES}) must be free on the Docker data disk.
     *
     * @param carried container path by old volume name
     * @return the old volume by container path
     * @throws CarryFailed naming the paths, for want of room or for whatever else failed; nothing was copied
     */
    private static @NonNull Map<String, String> planCarry(@NonNull DockerClient docker, @NonNull InstanceSpec into,
                                                          OwnerLabels.@NonNull Owner owner,
                                                          @NonNull Map<String, String> carried,
                                                          @NonNull CarryRoom room) throws CarryFailed {
        String handle = into.handle();
        String all = String.join(", ", carried.values());
        try {
            OwnerLabels.removeHelperIfOwnedBy(docker, OneShot.CARRY.beside(handle), owner.model(), owner.id());
            for (OneShot helper : OneShot.values()) {
                if (helper != OneShot.CARRY && mountsAny(docker, helper.beside(handle), carried.keySet())) {
                    OwnerLabels.removeHelperIfOwnedBy(docker, helper.beside(handle), owner.model(), owner.id());
                }
            }
            Map<String, String> sources = new LinkedHashMap<>();
            for (Map.Entry<String, String> volume : carried.entrySet()) {
                String keptName = keptImageVolumeName(handle, volume.getValue());
                // Neither ever held the app's data: the old container still mounts the volume they were copied from.
                removeOwnVolume(docker, keptName + CARRY_NEXT, owner, null);
                removeOwnVolume(docker, keptName, owner, volume.getKey());
                sources.put(volume.getValue(), volume.getKey());
            }
            Map<String, Long> sizes = docker.volumeSizes();
            long needed = DatabaseBackups.DUMP_FREE_RESERVE_BYTES;
            for (Map.Entry<String, String> source : sources.entrySet()) {
                needed = Math.addExact(needed, Math.multiplyExact(sizeOf(sizes, source.getValue(), source.getKey()),
                    2));
            }
            long free = room.freeBytes();
            if (free < needed) {
                throw CarryFailed.room(all, needed, free);
            }
            return sources;
        } catch (CarryFailed refused) {
            throw refused;
        } catch (IOException | RuntimeException failed) {
            throw new CarryFailed(all, failed);
        }
    }

    /**
     * Copies each old volume into a fresh volume beside its kept one's name ({@link #CARRY_NEXT}) and proves it, then
     * makes the kept volume from that copy and proves it again, and removes the fresh one; each volume is in
     * {@code made} before it exists, so a failure removes exactly those it made.
     *
     * AIDEV-NOTE: a never-started carrier of the workload's image mounts the source volume itself
     * ({@link #CARRY_SOURCE}) beside the target at its path, both {@code NoCopy}, so a mount nested under the path in
     * the old container is never walked and the image lays nothing under the carried files. The daemon's archive API
     * is the copier, as for a volume move; it carries no xattr but {@code security.capability} (Daystrom 2026-12-06,
     * Docker 29). A copy is proven by every entry's kind, size, owner and mode AND every file's content
     * ({@link Tar.Listing}).
     *
     * AIDEV-NOTE: the kept volume is made only from a whole proven copy, and both carry {@link #CARRIED_FROM}: a crash
     * leaves a fresh volume, or a kept one naming the old volume it came from, which the next carry of that volume
     * removes and makes again ({@link #planCarry}); never a half-filled kept volume a removal takes for one that was
     * there before ({@link #keptBefore}). A fresh volume that outlives its removal goes with the app's delete with its
     * data ({@link #removeImageVolumes}).
     *
     * @param sources old volume by container path
     * @param made    the volumes made, added to before each is
     * @throws CarryFailed naming the path whose copy failed or does not read back the same
     */
    private static void copyCarried(@NonNull DockerClient docker, @NonNull InstanceSpec into,
                                    OwnerLabels.@NonNull Owner owner, @NonNull Map<String, String> sources,
                                    @NonNull List<String> made) throws CarryFailed {
        String carrier = OneShot.CARRY.beside(into.handle());
        Map<String, String> fresh = new LinkedHashMap<>();
        Map<String, String> keptAt = new LinkedHashMap<>();
        sources.keySet().forEach(path -> {
            keptAt.put(path, keptImageVolumeName(into.handle(), path));
            fresh.put(path, keptImageVolumeName(into.handle(), path) + CARRY_NEXT);
        });
        try {
            made.addAll(fresh.values());
            copyProven(docker, into, carrier, sources, fresh, sources);
            made.addAll(keptAt.values());
            copyProven(docker, into, carrier, fresh, keptAt, sources);
        } catch (CarryFailed refused) {
            throw refused;
        } catch (IOException | RuntimeException failed) {
            throw new CarryFailed(String.join(", ", sources.keySet()), failed);
        } finally {
            try {
                OwnerLabels.removeHelperIfOwnedBy(docker, carrier, owner.model(), owner.id());
            } catch (IOException | RuntimeException left) {
                // The next carry or the workload's destroy removes it; it never ran and holds no file of its own.
                Blast.log("VOLUMES: could not remove the carrier", carrier, "-", left.getMessage());
            }
        }
        for (String next : fresh.values()) {
            try {
                docker.removeVolume(next, false);
                made.remove(next);
            } catch (IOException | RuntimeException left) {
                Blast.log("VOLUMES: could not remove the fresh copy", next, "- the app's delete with its data removes it:",
                    left.getMessage());
            }
        }
    }

    /** @return what the daemon says the volume holds, refused when it does not say */
    private static long sizeOf(@NonNull Map<String, Long> sizes, @NonNull String volume, @NonNull String path)
            throws IOException {
        Long size = sizes.get(volume);
        if (size == null || size < 0) {
            throw new IOException("the daemon does not say how much the old volume of " + path + " holds");
        }
        return size;
    }

    /**
     * Copies each source volume into the target volume at its path through one never-started carrier, and proves it.
     *
     * @param sources     source volume by container path
     * @param into        the volume it is copied into by container path, made by the carrier's mount
     * @param carriedFrom the old volume each target's files came from, by container path ({@link #CARRIED_FROM})
     * @throws CarryFailed naming the path whose copy failed or does not read back the same
     */
    private static void copyProven(@NonNull DockerClient docker, @NonNull InstanceSpec spec, @NonNull String carrier,
                                   @NonNull Map<String, String> sources, @NonNull Map<String, String> into,
                                   @NonNull Map<String, String> carriedFrom) throws IOException {
        String handle = spec.handle();
        List<Map<String, Object>> mounts = new ArrayList<>();
        Map<String, String> sourceAt = new LinkedHashMap<>();
        int index = 0;
        for (Map.Entry<String, String> volume : sources.entrySet()) {
            String source = CARRY_SOURCE + "/" + index++ + "/" + PosixPaths.nameOf(volume.getKey());
            sourceAt.put(volume.getKey(), source);
            Map<String, String> labels = new LinkedHashMap<>(spec.ownerLabels());
            labels.put(CARRIED_FROM, carriedFrom.get(volume.getKey()));
            mounts.add(Map.of("Type", "volume", "Source", volume.getValue(), "Target", source,
                "VolumeOptions", Map.of("NoCopy", true)));
            mounts.add(Map.of("Type", "volume", "Source", into.get(volume.getKey()), "Target", volume.getKey(),
                "VolumeOptions", Map.of("NoCopy", true, "Labels", labels)));
        }
        OwnerLabels.Owner owner = Objects.requireNonNull(OwnerLabels.parse(spec.ownerLabels()));
        OwnerLabels.removeHelperIfOwnedBy(docker, carrier, owner.model(), owner.id());
        docker.createContainer(carrier, neverStartedBody(spec, mounts), spec.hardening());
        try {
            for (Map.Entry<String, String> each : sourceAt.entrySet()) {
                String path = each.getKey();
                try {
                    // Rooted at the path's basename (the daemon's envelope), so it lands at the parent, root included.
                    Tar.Listing passed = docker.readArchiveTar(carrier, each.getValue(), Long.MAX_VALUE, in -> {
                        Tar.Passing passing = new Tar.Passing(in);
                        docker.putArchiveStream(carrier, PosixPaths.parentOf(path), passing);
                        if (!passing.whole()) {
                            throw new IOException("the copy ended before the old volume's archive did");
                        }
                        return passing.listing();
                    });
                    Tar.Listing landed = docker.readArchiveTar(carrier, path, Long.MAX_VALUE, Tar::listingOf);
                    Tar.Difference difference = passed.firstDifference(landed);
                    if (difference != null) {
                        throw new Tar.CopyDiffers("the volume copied into", difference);
                    }
                    Blast.log("VOLUMES: carried", passed.entries().size(), "entries,", Tar.fileBytes(passed.entries()),
                        "bytes of", handle, "at", path, "into", into.get(path), ", read back the same, content included");
                } catch (IOException | RuntimeException failed) {
                    throw new CarryFailed(path, failed);
                }
            }
        } finally {
            OwnerLabels.removeHelperIfOwnedBy(docker, carrier, owner.model(), owner.id());
        }
    }

    /**
     * Removes the volume when the daemon attributes it to the owner, and, given {@code carriedFrom}, only when a carry of
     * that old volume made it ({@link #CARRIED_FROM}); absent is removed, any other is refused.
     */
    private static void removeOwnVolume(@NonNull DockerClient docker, @NonNull String name,
                                        OwnerLabels.@NonNull Owner owner, @Nullable String carriedFrom)
            throws IOException {
        Map<String, Object> inspect;
        try {
            inspect = docker.inspectVolume(name);
        } catch (DockerClient.ApiException e) {
            if (e.isNotFound()) {
                return;
            }
            throw e;
        }
        Map<?, ?> labels = inspect.get("Labels") instanceof Map<?, ?> held ? held : Map.of();
        if (!OwnerLabels.matches(OwnerLabels.parse(labels), owner)) {
            throw new IOException("Volume '" + name + "' is not this app's and was left as it is");
        }
        if (carriedFrom != null && !carriedFrom.equals(labels.get(CARRIED_FROM))) {
            throw new IOException("Volume '" + name + "' was there before this carry and was left as it is");
        }
        docker.removeVolume(name, false);
    }

    /** @return whether the named container (a helper of the workload) exists and mounts any of these volumes */
    private static boolean mountsAny(@NonNull DockerClient docker, @NonNull String container,
                                     @NonNull Set<String> volumes) throws IOException {
        try {
            return volumeMountsOf(docker.inspectContainer(container)).keySet().stream().anyMatch(volumes::contains);
        } catch (DockerClient.ApiException e) {
            if (e.isNotFound()) {
                return false;
            }
            throw e;
        }
    }

    /**
     * A removal refused because what the old container held at a path could not be carried into its kept volume, or
     * the Docker data disk has not the room the copy takes; nothing of the old container went, and it runs again when
     * it ran.
     */
    public static final class CarryFailed extends IOException {

        private final @NonNull String path;
        private final long needed;
        private final long available;

        CarryFailed(@NonNull String path, @NonNull Throwable cause) {
            super("Could not carry what the old container held at " + path + " into its kept volume: "
                + cause.getMessage(), cause);
            this.path = path;
            this.needed = -1;
            this.available = -1;
        }

        private CarryFailed(@NonNull String path, long needed, long available) {
            super("The Docker data disk has " + available + " bytes free, and carrying what the old container held at "
                + path + " takes " + needed);
            this.path = path;
            this.needed = needed;
            this.available = available;
        }

        static @NonNull CarryFailed room(@NonNull String path, long needed, long available) {
            return new CarryFailed(path, needed, available);
        }

        /** @return the container path (or paths) whose files were not carried */
        public @NonNull String path() {
            return this.path;
        }

        /** @return whether the copy was refused for want of room, before anything was copied */
        public boolean room() {
            return this.needed >= 0;
        }

        /** @return the bytes the copy takes with its reserve, -1 for a copy that failed */
        public long needed() {
            return this.needed;
        }

        /** @return the bytes the Docker data disk has free, -1 for a copy that failed */
        public long available() {
            return this.available;
        }
    }

    /** @return the workload's container as the daemon inspects it, null when there is none or it is not this record's */
    private static @Nullable Map<String, Object> ownWorkload(@NonNull DockerClient docker, @NonNull InstanceSpec spec,
                                                             OwnerLabels.@NonNull Owner owner) throws IOException {
        Map<String, Object> inspect;
        try {
            inspect = docker.inspectContainer(spec.handle());
        } catch (DockerClient.ApiException e) {
            if (e.isNotFound()) {
                return null;
            }
            throw e;
        }
        // A container of another record under the name is the remake's refusal (removeIfOwnedBy), never read here.
        return OwnerLabels.matches(OwnerLabels.parse(RawValues.map(inspect.get("Config")).get("Labels")
            instanceof Map<?, ?> labels ? labels : null), owner) ? inspect : null;
    }

    /**
     * @param kept the kept image volumes, by name ({@link #keptImageVolumes})
     * @return per kept path, the other volume the inspected container mounts there (an older container's anonymous
     *         one, which holds the app's files until a remake carries them)
     */
    private static @NonNull Map<String, String> heldAtKeptPaths(@NonNull Map<String, Object> inspect,
                                                                @NonNull InstanceSpec spec,
                                                                @NonNull Map<String, String> kept) {
        Map<String, String> held = new LinkedHashMap<>();
        volumeMountsOf(inspect).forEach((name, path) -> {
            if (kept.containsValue(path) && !keptImageVolumeName(spec.handle(), path).equals(name)) {
                held.put(path, name);
            }
        });
        return held;
    }

    /** @return the volumes the inspected container mounts, container path by volume name */
    private static @NonNull Map<String, String> volumeMountsOf(@NonNull Map<String, Object> inspect) {
        Map<String, String> mounted = new LinkedHashMap<>();
        if (inspect.get("Mounts") instanceof List<?> mounts) {
            for (Object listed : mounts) {
                if (listed instanceof Map<?, ?> mount && "volume".equals(mount.get("Type"))
                        && mount.get("Name") instanceof String name && mount.get("Destination") instanceof String path) {
                    mounted.put(name, path);
                }
            }
        }
        return mounted;
    }

    /**
     * The volumes a sibling of the workload (its files sibling, install, pre-deploy) mounts at the paths its image
     * declares: the kept ones its create mounts, except where the workload's container still mounts an older
     * anonymous volume, which holds the app's files until its remake carries them.
     *
     * AIDEV-NOTE: the sibling must see and write what the app runs on; a sibling with nothing at those paths got a
     * fresh anonymous volume of its own, so a stopped app's files view showed an empty /data and a write there was
     * lost with the sibling (review of 2026-12-06).
     *
     * @return container path by volume name, as {@link #keptImageVolumes} answers it
     */
    private @NonNull Map<String, String> siblingImageVolumes(@NonNull InstanceSpec spec) throws IOException {
        Map<String, String> kept = keptImageVolumes(spec);
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        Map<String, Object> workload = kept.isEmpty() || owner == null ? null : ownWorkload(this.docker, spec, owner);
        if (workload == null) {
            return kept;
        }
        Map<String, String> held = heldAtKeptPaths(workload, spec, kept);
        Map<String, String> mounted = new LinkedHashMap<>();
        kept.forEach((name, path) -> mounted.put(held.getOrDefault(path, name), path));
        return mounted;
    }

    // -- LandingCreateSupport -------------------------------------------------

    /**
     * AIDEV-NOTE: never over a container this record's labels name either, which {@link #create} would replace: a
     * new app's handle held at all is a stranger's. Docker mints a named volume a container mounts and silently reuses
     * one that exists, so a volume another makes between this look and the create is reused and noted as made: the
     * one window this lane cannot close. A container name taken in that window answers 409, made nothing, and its
     * notes are withdrawn.
     */
    @Override
    public @NonNull String createLanding(@NonNull InstanceSpec spec, @NonNull Made made, @NonNull Set<String> landed)
            throws IOException {
        if (claimOf(spec) != WorkloadClaim.ABSENT) {
            throw new IOException("Container '" + spec.handle() + "' already exists at the server and was left as it"
                + " is; a restore lands only as a new one");
        }
        List<MadeVolume> volumes = new ArrayList<>();
        for (String volume : landingVolumes(spec)) {
            if (!landed.contains(volume)) {
                requireVolumeAbsent(volume);
                volumes.add(new MadeVolume(null, volume));
            }
        }
        volumes.forEach(made::volume);
        made.workload(spec.handle());
        try {
            return create(spec);
        } catch (DockerClient.ApiException refused) {
            if (refused.status() == 409) {
                made.notWorkload(spec.handle());
                volumes.forEach(made::notVolume);
            }
            throw refused;
        }
    }

    /**
     * AIDEV-NOTE: each made with the workload's owner labels, as its create's mount would make it; the window
     * {@link #createLanding} names is the same here, between the look and the make.
     */
    @Override
    public @NonNull Set<String> landVolumes(@NonNull InstanceSpec spec, @NonNull Made made) throws IOException {
        if (claimOf(spec) != WorkloadClaim.ABSENT) {
            throw new IOException("Container '" + spec.handle() + "' already exists at the server and was left as it"
                + " is; a restore lands only as a new one");
        }
        List<String> volumes = landingVolumes(spec);
        makeEmptyVolumes(spec, volumes, made);
        return new LinkedHashSet<>(volumes);
    }

    /** AIDEV-NOTE: the window {@link #createLanding} names is the same here, between the look and the make. */
    @Override
    public void makeEmptyVolumes(@NonNull InstanceSpec spec, @NonNull Collection<String> names, @NonNull Made made)
            throws IOException {
        for (String volume : names) {
            requireVolumeAbsent(volume);
        }
        for (String volume : names) {
            made.volume(new MadeVolume(null, volume));
            this.docker.createVolume(volume, spec.ownerLabels());
        }
    }

    /**
     * AIDEV-NOTE: the carrier mounts the source at {@link #CARRY_SOURCE} and the target at the volume's own path, both
     * {@code NoCopy}, so the image lays nothing into the target; the target carries {@link #CARRIED_FROM} naming the
     * source, as a carry's does.
     */
    @Override
    public void copyVolumeProven(@NonNull InstanceSpec spec, @NonNull String containerPath, @NonNull String source,
                                 @NonNull String target, @NonNull Made made) throws IOException {
        requireVolumeAbsent(target);
        made.volume(new MadeVolume(null, target));
        copyProven(this.docker, spec, OneShot.CARRY.beside(spec.handle()), Map.of(containerPath, source),
            Map.of(containerPath, target), Map.of(containerPath, source));
    }

    /**
     * @return every named volume a new workload of {@code spec} mounts: its declared ones, then the kept volumes at the
     *         paths its image declares, the app's data as its declared ones are (its image made present first)
     */
    private @NonNull List<String> landingVolumes(@NonNull InstanceSpec spec) throws IOException {
        List<String> volumes = new ArrayList<>(spec.volumes().keySet());
        this.docker.ensureImage(spec.image(), null);
        volumes.addAll(keptImageVolumes(spec).keySet());
        return volumes;
    }

    /** @throws IOException when the daemon holds the volume: a take-back never removes what its landing did not make */
    private void requireVolumeAbsent(@NonNull String volume) throws IOException {
        try {
            this.docker.inspectVolume(volume);
            throw new IOException("Volume '" + volume + "' already exists at the server and was left as it is;"
                + " a restore lands only on volumes it creates");
        } catch (DockerClient.ApiException absent) {
            if (!absent.isNotFound()) {
                throw absent;
            }
        }
    }

    /** The workload first, as a destroy removes it: a volume in use is refused by the daemon. */
    @Override
    public void takeBack(@Nullable String workload, @NonNull List<MadeVolume> volumes) throws IOException {
        if (workload != null) {
            destroy(workload);
        }
        for (MadeVolume volume : volumes) {
            try {
                this.docker.removeVolume(volume.name(), false);
            } catch (DockerClient.ApiException e) {
                if (!e.isNotFound()) {
                    throw e;
                }
            }
        }
    }

    // -- LinkNetworkSupport ---------------------------------------------------

    @Override
    public @NonNull String ensureLinkNetwork(@NonNull String linkHandle,
                                             @NonNull Map<String, String> ownerLabels,
                                             @NonNull Egress egress)
            throws IOException {
        // The SAME create-verify-or-refuse path as a per-instance network: a link network
        // whose kernel policy cannot land never exists to be attached to. The egress is
        // the CALLER'S declaration for the link lane, not this runtime's kind egress. And
        // it is INTERNAL: see WorkloadNetworks.ensure -- a link must never become a
        // member's default route.
        return WorkloadNetworks.ensure(this.docker, this.policy, linkHandle, ownerLabels,
            egress, true);
    }

    @Override
    public boolean connectToLinkNetwork(@NonNull String linkHandle, @NonNull String containerHandle,
                                        @NonNull List<String> aliases) throws IOException {
        String network = WorkloadNetworks.networkName(linkHandle);
        for (String member : linkMembers(network)) {
            if (member.equals(containerHandle)) {
                // Already a member: Docker sets endpoint aliases at CONNECT time only, so
                // re-declaring them here would need a disconnect -- which re-allocates the
                // member's published host port. A membership change that must revise
                // aliases therefore goes through a recreate, which is what every deploy is.
                return false;
            }
        }
        this.docker.connectContainerToNetwork(network, containerHandle,
            aliases.isEmpty() ? null : List.copyOf(aliases));
        return true;
    }

    @Override
    public void removeLinkNetwork(@NonNull String linkHandle) throws IOException {
        String network = WorkloadNetworks.networkName(linkHandle);
        Map<String, Object> existing = this.docker.findNetworkByName(network);
        if (existing != null) {
            for (String member : linkMembers(network)) {
                this.docker.disconnectContainerFromNetwork(network, member, true);
            }
        }
        WorkloadNetworks.teardown(this.docker, this.policy, linkHandle);
    }

    /** Container NAMES currently attached to a network; empty when the network is absent. */
    private @NonNull List<String> linkMembers(@NonNull String network) throws IOException {
        Map<String, Object> inspect;
        try {
            inspect = this.docker.inspectNetwork(network);
        } catch (DockerClient.ApiException e) {
            if (e.isNotFound()) {
                return List.of();
            }
            throw e;
        }
        List<String> names = new ArrayList<>();
        if (inspect.get("Containers") instanceof Map<?, ?> members) {
            for (Object value : members.values()) {
                if (value instanceof Map<?, ?> member
                        && member.get("Name") instanceof String name && !name.isEmpty()) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    @Override
    public void requireAnswers() throws IOException {
        this.docker.version();
    }

    @Override
    public @NonNull InstanceStatus status(@NonNull String handle) {
        return inspectedStatus(handle, null);
    }

    @Override
    public @NonNull InstanceStatus observedStatus(@NonNull InstanceSpec spec, boolean probe) {
        return inspectedStatus(spec.handle(), spec);
    }

    private @NonNull InstanceStatus inspectedStatus(@NonNull String handle, @Nullable InstanceSpec expected) {
        Map<String, Object> inspect;
        try {
            inspect = this.docker.inspectContainer(handle);
        } catch (DockerClient.ApiException e) {
            return new InstanceStatus(e.isNotFound()
                ? ContainerState.ABSENT : ContainerState.UNREACHABLE, null);
        } catch (IOException e) {
            return new InstanceStatus(ContainerState.UNREACHABLE, null);
        }
        // A guest with no owner labels is ours as before; only labels naming another owner make it foreign.
        if (expected != null && OwnerLabels.namesAnother(OwnerLabels.parse(labelsOf(inspect)),
                OwnerLabels.parse(expected.ownerLabels()))) {
            return new InstanceStatus(ContainerState.UNREACHABLE, null);
        }
        Object state = inspect.get("State");
        if (!(state instanceof Map<?, ?> s) || !(s.get("Running") instanceof Boolean running)
                || (expected != null && (Boolean.TRUE.equals(s.get("Paused"))
                    || (!running && Boolean.TRUE.equals(s.get("Restarting")))))) {
            return new InstanceStatus(ContainerState.UNREACHABLE, null);
        }
        if (!running) {
            return new InstanceStatus(ContainerState.STOPPED, null);
        }
        return new InstanceStatus(ContainerState.RUNNING, publishedBindings(inspect),
            liveness(state), health(state));
    }

    /**
     * THE Docker answer to "is the workload inside this running container still alive":
     * {@code State.OOMKilled}, which the daemon sets from runc's cgroup-v2 watcher on an
     * {@code oom_kill} increment -- NOT on {@code max} -- and clears on the next start;
     * else {@code State.Restarting}, true while its restart policy restarts it in a loop.
     *
     * AIDEV-NOTE: it costs no extra daemon call (the inspect is already in hand) and it
     * catches the case the container's own state cannot: a database engine killed as a
     * CHILD of the entrypoint leaves the container Running and this flag true. Measured
     * on Docker 29.6 / cgroup v2: one OOM-killed child gave Running=true, OOMKilled=true,
     * oom_kill=1; 400 MB of reclaim pressure gave max=6091, oom_kill=0, OOMKilled=false.
     */
    private static @NonNull WorkloadLiveness liveness(Object state) {
        if (!(state instanceof Map<?, ?> s)) {
            return WorkloadLiveness.SERVING;
        }
        if (Boolean.TRUE.equals(s.get("OOMKilled"))) {
            return WorkloadLiveness.WORKLOAD_DEAD;
        }
        return Boolean.TRUE.equals(s.get("Restarting")) ? WorkloadLiveness.RESTARTING : WorkloadLiveness.SERVING;
    }

    /**
     * The daemon's verdict on the container's DECLARED healthcheck. A container created
     * without one carries no {@code State.Health} at all, which is NONE -- deliberately
     * not HEALTHY, so a dependency gated on health can never pass on a service that
     * declares no check.
     */
    private static InstanceStatus.@NonNull HealthState health(Object state) {
        if (!(state instanceof Map<?, ?> s) || !(s.get("Health") instanceof Map<?, ?> health)) {
            return InstanceStatus.HealthState.NONE;
        }
        return switch (String.valueOf(health.get("Status"))) {
            case "healthy" -> InstanceStatus.HealthState.HEALTHY;
            case "unhealthy" -> InstanceStatus.HealthState.UNHEALTHY;
            case "starting" -> InstanceStatus.HealthState.STARTING;
            default -> InstanceStatus.HealthState.NONE;
        };
    }

    // -- WorkloadAttribution ----------------------------------------------------

    /**
     * Attribution of the same-named container, from the owner labels stamped at create.
     * OURS demands the full triple (controller, model, id) -- two controllers on one
     * daemon label their respective record #1 identically, so a model+id match alone
     * would attribute a stranger's container to this record (the OwnerLabels lesson).
     */
    @Override
    public @NonNull WorkloadClaim claimOf(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> inspect;
        try {
            inspect = this.docker.inspectContainer(spec.handle());
        } catch (DockerClient.ApiException e) {
            if (e.isNotFound()) {
                return WorkloadClaim.ABSENT;
            }
            throw e;
        }
        OwnerLabels.Owner mine = OwnerLabels.parse(spec.ownerLabels());
        if (mine == null) {
            throw new IOException("InstanceSpec '" + spec.handle() + "' carries no valid"
                + " owner labels; attribution cannot be decided without them");
        }
        OwnerLabels.Owner held = OwnerLabels.parse(labelsOf(inspect));
        return OwnerLabels.matches(held, mine) ? WorkloadClaim.OURS : WorkloadClaim.FOREIGN;
    }

    // -- VolumeSnapshotSupport ------------------------------------------------

    @Override
    public @NonNull List<CapturedVolume> captureVolumes(
            @NonNull InstanceSpec spec, @NonNull Map<String, String> logicalVolumes,
            @NonNull Path directory, long maxBytesPerVolume) throws IOException {
        List<CapturedVolume> captured = new ArrayList<>();
        for (Map.Entry<String, String> volume : logicalVolumes.entrySet()) {
            // Resolving through the SPEC's materialized map (by container path) keeps the
            // volume-naming convention in ONE place -- the kind that materialized it.
            requireMaterialized(spec, volume.getKey(), volume.getValue());
            Path file = directory.resolve(volume.getKey() + ".tar");
            long size = this.docker.getArchiveTar(spec.handle(), volume.getValue(),
                file, maxBytesPerVolume);
            captured.add(new CapturedVolume(volume.getKey(), volume.getValue(), file, size));
        }
        return captured;
    }

    @Override
    public @Nullable Long volumeBytes(@NonNull InstanceSpec spec, @NonNull Map<String, String> logicalVolumes)
            throws IOException {
        if (logicalVolumes.isEmpty()) {
            return 0L;
        }
        Map<String, Long> sizes = null;
        long total = 0;
        for (Map.Entry<String, String> volume : logicalVolumes.entrySet()) {
            String materialized = requireMaterialized(spec, volume.getKey(), volume.getValue());
            if (spec.binds().containsKey(materialized)) {
                // A bind of a host folder: the daemon counts no folder it does not own.
                return null;
            }
            if (sizes == null) {
                sizes = this.docker.volumeSizes();
            }
            Long size = sizes.get(materialized);
            if (size == null) {
                return null;
            }
            total += size;
        }
        return total;
    }

    @Override
    public @NonNull Map<String, String> daemonVolumeNames(@NonNull InstanceSpec spec,
                                                          @NonNull Map<String, String> logicalVolumes)
            throws IOException {
        Map<String, String> names = new LinkedHashMap<>();
        for (Map.Entry<String, String> volume : logicalVolumes.entrySet()) {
            String materialized = requireMaterialized(spec, volume.getKey(), volume.getValue());
            if (spec.binds().containsKey(materialized)) {
                throw new IOException("Volume '" + volume.getKey() + "' of '" + spec.handle() + "' is a bind of a"
                    + " host folder, no named volume of the daemon");
            }
            names.put(volume.getKey(), materialized);
        }
        return names;
    }

    @Override
    public <T> T readVolume(@NonNull InstanceSpec spec, @NonNull String containerPath,
                            @NonNull StreamRead<T> reading) throws IOException {
        requireMaterialized(spec, containerPath);
        return this.docker.readArchiveTar(spec.handle(), containerPath, Long.MAX_VALUE, reading);
    }

    @Override
    public void restoreVolumes(@NonNull InstanceSpec spec,
                               @NonNull Map<String, String> logicalVolumes,
                               @NonNull Map<String, Path> tars) throws IOException {
        for (Map.Entry<String, Path> tar : tars.entrySet()) {
            String containerPath = logicalVolumes.get(tar.getKey());
            if (containerPath == null) {
                throw new IOException("Backup payload names volume '" + tar.getKey()
                    + "' which this instance's settings do not declare; restore refuses a"
                    + " payload it cannot place");
            }
            requireMaterialized(spec, tar.getKey(), containerPath);
            // The captured tar is rooted at the directory's basename (Docker's archive
            // envelope), so it extracts at the PARENT of the mount path.
            this.docker.putArchiveTar(spec.handle(), PosixPaths.parentOf(containerPath), tar.getValue());
        }
    }

    @Override
    public void removeVolumesForRestore(@NonNull InstanceSpec spec,
                                        @NonNull Map<String, String> logicalVolumes,
                                        @NonNull Collection<String> names) throws IOException {
        for (String name : names) {
            if (spec.binds().containsValue(logicalVolumes.get(name))) {
                throw new IOException("Owner-managed bind volumes must be restored through their owner");
            }
        }
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        if (owner == null) {
            throw new IOException("InstanceSpec '" + spec.handle() + "' carries no valid owner"
                + " labels; a restore cannot verify volume ownership without them");
        }
        // A files sibling still sleeping on these volumes would hold them: the daemon refuses to remove a volume in use.
        OwnerLabels.removeHelperIfOwnedBy(this.docker, OneShot.FILES.beside(spec.handle()), owner.model(),
            owner.id());
        for (String name : names) {
            String containerPath = logicalVolumes.get(name);
            if (containerPath == null) {
                continue;
            }
            String materialized = requireMaterialized(spec, name, containerPath);
            Map<String, Object> inspect;
            try {
                inspect = this.docker.inspectVolume(materialized);
            } catch (DockerClient.ApiException e) {
                if (e.isNotFound()) {
                    continue;   // observed absent: nothing to remove, create will mint it
                }
                throw e;
            }
            OwnerLabels.Owner volumeOwner = inspect.get("Labels") instanceof Map<?, ?> labels
                ? OwnerLabels.parse(labels) : null;
            if (!OwnerLabels.matches(volumeOwner, owner)) {
                throw new IOException("REFUSED to remove volume '" + materialized + "' for a"
                    + " restore: the daemon does not attribute it to this record ("
                    + (volumeOwner != null
                        ? "owned by " + volumeOwner.model() + " #" + volumeOwner.id()
                            + " of controller " + volumeOwner.controller()
                        : "no hohenheim owner labels")
                    + "). A same-named foreign volume is a name collision, not restore debris.");
            }
            this.docker.removeVolume(materialized, false);
        }
    }

    @Override
    public @NonNull ImageIdentity imageIdentity(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> inspect = this.docker.inspectContainer(spec.handle());
        Object config = inspect.get("Config");
        String reference = config instanceof Map<?, ?> c && c.get("Image") instanceof String ref
            ? ref : spec.image();
        String id = inspect.get("Image") instanceof String imageId ? imageId : null;
        return new ImageIdentity(reference, id);
    }

    @Override
    public @Nullable String ownImage(@NonNull InstanceSpec spec) throws IOException {
        String own;
        try {
            own = imageIdentity(spec).id();
        } catch (DockerClient.ApiException answered) {
            if (!answered.isNotFound()) {
                throw answered;
            }
            return null;
        }
        if (own == null || own.isBlank() || own.equals(spec.image())) {
            return own == null || own.isBlank() ? null : own;
        }
        try {
            return own.equals(this.docker.inspectImage(spec.image()).get("Id")) ? spec.image() : own;
        } catch (DockerClient.ApiException answered) {
            if (!answered.isNotFound()) {
                throw answered;
            }
            return own;
        }
    }

    /** The container's {@code HostConfig.PortBindings}, a blank host port read as 0 (the daemon's pick). */
    @Override
    public @NonNull List<InstanceStatus.PublishedPort> createdBindings(@NonNull String handle) throws IOException {
        Map<String, Object> inspect = this.docker.inspectContainer(handle);
        Object bindings = inspect.get("HostConfig") instanceof Map<?, ?> hostConfig
            ? hostConfig.get("PortBindings") : null;
        if (!(bindings instanceof Map<?, ?> byPort)) {
            return List.of();
        }
        List<InstanceStatus.PublishedPort> created = new ArrayList<>();
        for (Map.Entry<?, ?> entry : byPort.entrySet()) {
            String[] key = String.valueOf(entry.getKey()).split("/", 2);
            if (!(entry.getValue() instanceof List<?> list) || list.isEmpty()
                    || !(list.get(0) instanceof Map<?, ?> binding)) {
                continue;
            }
            String hostPort = binding.get("HostPort") == null ? "" : binding.get("HostPort").toString();
            try {
                created.add(new InstanceStatus.PublishedPort(Integer.parseInt(key[0]),
                    key.length > 1 ? key[1] : PortPublication.TCP,
                    hostPort.isBlank() ? 0 : Integer.parseInt(hostPort),
                    binding.get("HostIp") != null ? binding.get("HostIp").toString() : null));
            } catch (NumberFormatException notANumber) {
                // Left out: a claimed publication with no binding read holds no claim, and its container is made anew.
                continue;
            }
        }
        return List.copyOf(created);
    }

    // -- FileStagingSupport ---------------------------------------------------

    /**
     * AIDEV-NOTE: each file lands owned as the file it replaces is, else as the nearest folder above it that is there,
     * the folders it needs made with that same owner; the owner is read from the archive API's own header, so a
     * created-but-never-started container is read alike. A config file once landed root-owned in a volume its
     * workload runs as another user in (found 2026-11-30: an imported proxy's velocity.toml went from 1001 to root,
     * a backend's config/paper-global.yml and its folder were made root's).
     *
     * AIDEV-NOTE: a file for the workload (StagedFile.forWorkload, a delivered secret) is owned by the user the
     * container runs as, which the daemon resolves itself (DockerClient.putArchiveEntriesAsRunUser): owned as its
     * place it was root's 0400 under /run/secrets, which an image running as its own user could not read (proven on
     * Daystrom 2026-12-07). One call stages files of one ownership, so its one archive stays all or nothing.
     */
    @Override
    public void stageFiles(@NonNull String handle,
                           @NonNull List<FileStagingSupport.StagedFile> files,
                           @NonNull Map<String, String> ownerLabels) throws IOException {
        if (files.isEmpty()) {
            return;
        }
        boolean forWorkload = files.getFirst().forWorkload();
        if (files.stream().anyMatch(file -> file.forWorkload() != forWorkload)) {
            throw new IllegalArgumentException("One staging of '" + handle + "' mixes files for the workload with"
                + " files owned as their place; stage each in its own call");
        }
        // The materialize-on-change path pushes into a container that already exists,
        // so the container must be attributably OURS: a same-named foreign container
        // is a name collision, never a push target.
        requireOurs(handle, ownerLabels, "stage config files into");
        // One archive for every file, so a refusal partway writes none of them; each entry is owned as its place needs.
        record Entry(@NonNull String path, byte @NonNull [] content, int mode, Tar.@Nullable Owner owner,
                     @NonNull List<String> missing) {
        }
        List<Entry> entries = new ArrayList<>();
        for (FileStagingSupport.StagedFile file : files) {
            List<String> segments = Tar.segmentsOf(file.containerPath().startsWith("/")
                ? file.containerPath().substring(1) : file.containerPath());
            if (segments.isEmpty()) {
                throw new IOException("Refusing config file path '" + file.containerPath() + "'");
            }
            // The folders the file needs that are not there, outermost first, and the owner it takes; a file for the
            // workload takes the daemon's, and the daemon makes its missing folders.
            List<String> missing = new ArrayList<>();
            Tar.Owner owner = null;
            for (int depth = segments.size(); !forWorkload && depth >= 0 && owner == null; depth--) {
                String path = "/" + String.join("/", segments.subList(0, depth));
                owner = this.ownerAt(handle, path);
                if (owner == null && depth > 0 && depth < segments.size()) {
                    missing.addFirst(String.join("/", segments.subList(0, depth)));
                }
            }
            int mode;
            try {
                mode = Integer.parseInt(file.mode(), 8);
            } catch (NumberFormatException error) {
                throw new IOException("Bad file mode '" + file.mode() + "' (expected octal like 0644)");
            }
            entries.add(new Entry(String.join("/", segments), file.content().getBytes(StandardCharsets.UTF_8), mode,
                owner, missing));
        }
        long now = Now.instant().getEpochSecond();
        DockerClient.ArchiveContent content = writer -> {
            Set<String> made = new HashSet<>();
            for (Entry entry : entries) {
                for (String folder : entry.missing()) {
                    if (made.add(folder)) {
                        writer.addDirectory(folder, 0755, now, entry.owner());
                    }
                }
                writer.addFile(entry.path(), entry.content().length, entry.mode(), now,
                    new java.io.ByteArrayInputStream(entry.content()), entry.owner());
            }
        };
        if (forWorkload) {
            this.docker.putArchiveEntriesAsRunUser(handle, "/", content);
        } else {
            this.docker.putArchiveEntries(handle, "/", null, content);
        }
    }

    @Override
    public void hangUp(@NonNull String handle, @NonNull Map<String, String> ownerLabels) throws IOException {
        requireOurs(handle, ownerLabels, "send a signal to");
        this.docker.signalContainer(handle, "HUP");
    }

    /**
     * AIDEV-NOTE: the daemon names the container's first process by its host number (State.Pid); its tree and who each
     * process runs as are read from its server's {@code /proc} (HostProcesses), which a runtime built without its
     * server cannot, and says so.
     */
    @Override
    public @Nullable List<HostProcesses.Program> programs(@NonNull InstanceSpec spec) throws IOException {
        Long first = this.firstProcess(spec, "read the programs of");
        if (first == null) {
            return null;
        }
        HostShell host = this.daemonHost();
        if (host == null) {
            throw new IOException("the server of this Docker daemon is not known, so its processes cannot be read");
        }
        List<HostProcesses.Program> programs = HostProcesses.programsOf(host, first);
        if (programs == null) {
            throw new IOException("the processes of container " + spec.handle() + " could not be read on its server");
        }
        return programs;
    }

    /** A container's cgroup is the one named by its 64-digit id, above any its own init made inside it. */
    @Override
    public @Nullable Double memoryStalled(@NonNull InstanceSpec spec, @NonNull HostShell server) throws IOException {
        Long first = this.firstProcess(spec, "read the memory pressure of");
        return first == null ? null
            : MemoryPressureSupport.read(server, first, "/.*[0-9a-f]\\{64\\}[^/]*");
    }

    /**
     * @param what what the caller does with the container, for the refusal of one that is not this workload's
     * @return the container's first process by its host number, null when it is gone or does not run
     */
    private @Nullable Long firstProcess(@NonNull InstanceSpec spec, @NonNull String what) throws IOException {
        Map<String, Object> inspect;
        try {
            inspect = this.docker.inspectContainer(spec.handle());
        } catch (DockerClient.ApiException refused) {
            if (refused.isNotFound()) {
                return null;
            }
            throw refused;
        }
        Object labels = inspect.get("Config") instanceof Map<?, ?> config ? config.get("Labels") : null;
        OwnerLabels.requireOwned(OwnerLabels.parse(labels instanceof Map<?, ?> map ? map : null), spec.ownerLabels(),
            spec.handle(), what);
        return inspect.get("State") instanceof Map<?, ?> state && Boolean.TRUE.equals(state.get("Running"))
            && state.get("Pid") instanceof Number pid && pid.longValue() > 0 ? pid.longValue() : null;
    }

    /**
     * @return the owner of what is at the path in the container, null when nothing is there
     * @throws IOException when the daemon cannot answer
     */
    private Tar.@Nullable Owner ownerAt(@NonNull String handle, @NonNull String path) throws IOException {
        try {
            this.docker.statArchivePath(handle, path);
        } catch (FileNotFoundException absent) {
            return null;
        }
        // Only the first header is read: a folder's archive is its whole tree, and the read ends there.
        return this.docker.readArchiveTar(handle, path, Long.MAX_VALUE, in -> {
            Tar.Entry first = new Tar.Reader(in).next();
            return first == null ? null : first.owner();
        });
    }

    private static void applyMode(java.nio.file.Path file, String mode) throws IOException {
        try {
            java.nio.file.Files.setPosixFilePermissions(file, PermissionBits.posix(Integer.parseInt(mode, 8)));
        } catch (NumberFormatException error) {
            throw new IOException("Bad file mode '" + mode + "' (expected octal like 0644)");
        } catch (UnsupportedOperationException unsupported) {
            // Non-POSIX staging filesystem: the tar carries default modes instead.
        }
    }

    /** @throws IOException for a mode that is no octal permission bits */
    private static int octalMode(String mode) throws IOException {
        try {
            return Integer.parseInt(mode, 8);
        } catch (NumberFormatException error) {
            throw new IOException("Bad file mode '" + mode + "' (expected octal like 0644)");
        }
    }

    // -- InstanceFileSupport --------------------------------------------------

    /**
     * The ONE shell script the file manager runs, per operation. Every one of them is a
     * CONSTANT: the paths it works on arrive as ENVIRONMENT VARIABLES and are only ever
     * referenced quoted, so no filename can become a command no matter what it contains.
     * A path is never interpolated into these strings.
     *
     * AIDEV-NOTE: list/mkdir/rename/delete go through {@code docker exec} and NOT through
     * the archive API, for two reasons that are both structural. (1) The archive API has
     * no listing, rename or delete verb at all -- a directory GET is a fully RECURSIVE
     * tar, so "list a 20 GiB world directory" would transfer 20 GiB. (2) An exec runs as
     * the container's OWN configured user, so a directory it creates is owned by the
     * workload; a tar extraction lands root-owned, which is exactly how a staged config
     * file once bricked a non-root image. The cost is that these four verbs need a RUNNING
     * workload with a POSIX shell, and that refusal is named and loud (never an empty
     * listing). Read/write/stat deliberately stay on the archive API and work on a
     * STOPPED container.
     *
     * AIDEV-NOTE: the listing stats its entries in BATCHES ({@code -exec ... {} +}, POSIX and busybox alike; GNU's
     * {@code -printf} has no raw st_mode, which the parser reads): one stat per entry made a large directory outlast
     * the bound. The inner {@code exit 0} keeps an entry that vanished between find and stat from failing the
     * whole listing, as one stat per entry never did; a missing or unreadable directory still fails through find.
     * The owner's ids ride each line, as an SFTP client lists them (R3: every file listed as owned by 0).
     */
    private static final String LIST_SCRIPT = "find \"$HH_FM_PATH\" -maxdepth 1 -mindepth 1"
        + " -exec sh -c 'stat -c \"%f %s %Y %u %g %n\" \"$@\"; exit 0' hohenheim-list {} +";
    /** One path's line in the listing's own format ({@link #parseListLine}), what a single stat reads its owner from. */
    private static final String STAT_SCRIPT = "stat -c \"%f %s %Y %u %g %n\" \"$HH_FM_PATH\"";
    /**
     * AIDEV-NOTE: the exec runs as the image's user, root for every image that drops to its own user as it starts, so
     * a folder made in that app's volume was root's and the app could not write in it (found 2026-12-30). It is given
     * to the owner of the folder it is made in, as a written file is; a user who may not give it away keeps it, the
     * app's own.
     */
    private static final String MKDIR_SCRIPT = "mkdir \"$HH_FM_PATH\" || exit 1;"
        + " chown \"$(stat -c '%u:%g' \"$HH_FM_PARENT\")\" \"$HH_FM_PATH\" 2>/dev/null; exit 0";
    /**
     * A rename that never moves anything INTO a folder standing at the target: a plain {@code mv} onto a directory (or a
     * link to one) descends into it, so a folder made there between the caller's check and the move would receive the
     * file, a streamed write's part included. The script refuses a folder at the target with
     * {@link #FOLDER_AT_TARGET_EXIT} ({@link FolderAtTarget}).
     *
     * AIDEV-NOTE: {@code mv -T} closes that race (rename(2) itself never descends), but BusyBox knows {@code -T} only
     * since 1.34 (checked 2026-12-19 in containers: 1.30.1 to 1.33.1 print their usage and exit 1, 1.34.1 to 1.38.0 and
     * GNU coreutils refuse a file over a directory), and an app image may ship an older one. So the test runs in the
     * same shell right before the move and again after a failed {@code mv -T}, whose fallback is a plain {@code mv}:
     * where {@code -T} is known the race is closed, elsewhere it is narrowed to the instant between test and move.
     */
    private static final String RENAME_SCRIPT = "if [ -d \"$HH_FM_TARGET\" ]; then exit 3; fi;"
        + " mv -T -- \"$HH_FM_PATH\" \"$HH_FM_TARGET\" 2>/dev/null && exit 0;"
        + " if [ -d \"$HH_FM_TARGET\" ]; then exit 3; fi; mv -- \"$HH_FM_PATH\" \"$HH_FM_TARGET\"";
    /** {@link #RENAME_SCRIPT}'s exit for a folder at the target; mv itself exits 1 on any failure. */
    private static final int FOLDER_AT_TARGET_EXIT = 3;
    private static final String DELETE_SCRIPT = "rm -f -- \"$HH_FM_PATH\"";
    private static final String DELETE_TREE_SCRIPT = "rm -rf -- \"$HH_FM_PATH\"";
    /** uid:gid of a path, used to write a file owned by whoever owns its directory. */
    private static final String OWNER_SCRIPT = "stat -c '%u:%g' \"$HH_FM_PATH\"";
    /**
     * The service refuses a symlink LEAF before it asks, and chmod has no portable
     * no-follow flag: the leaf race is the class note's in-container TOCTOU, bounded the
     * same way. The mode is permission bits only (no setuid/setgid/sticky), checked by the
     * service, so even a won race cannot mint a setuid binary.
     */
    private static final String CHMOD_SCRIPT = "chmod \"$HH_FM_MODE\" \"$HH_FM_PATH\"";
    /** {@code -h}: the entry's own time, never a link target's; {@code -c}: never creates. */
    private static final String TOUCH_SCRIPT = "touch -h -c -m -d \"$HH_FM_TIME\" \"$HH_FM_PATH\"";

    @Override
    public @NonNull List<Entry> listDirectory(@NonNull String handle, @NonNull String path,
                                              int maxEntries) throws IOException {
        // The long-operation bound: a directory of a big tree (a game world's region files) lists for a while.
        String output = runFileScript(handle, LIST_SCRIPT, Map.of("HH_FM_PATH", path),
            DockerClient.LONG_OP_TIMEOUT_MS);
        List<Entry> entries = new ArrayList<>();
        String prefix = path.endsWith("/") ? path : path + "/";
        for (String line : output.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            Entry entry = parseListLine(line, prefix);
            if (entry == null) {
                // A filename carrying a newline splits into lines that do not parse. Skipping
                // is safe because a listed name is never trusted for a later operation --
                // every path is re-parsed and re-walked from scratch -- so the worst case is
                // an unreachable file, never a wrong one.
                continue;
            }
            if (entries.size() >= maxEntries) {
                throw new IOException("Directory '" + path + "' holds more than " + maxEntries
                    + " entries; refusing to return a truncated listing");
            }
            entries.add(entry);
        }
        return entries;
    }

    /** {@code <hex mode> <size> <mtime> <uid> <gid> <absolute path>}; null when the line is not that. */
    private static Entry parseListLine(@NonNull String line, @NonNull String prefix) {
        String[] fields = line.split(" ", 6);
        if (fields.length < 6) {
            return null;
        }
        String name = fields[5];
        if (!name.startsWith(prefix) || name.indexOf('/', prefix.length()) >= 0) {
            return null;
        }
        long mode;
        long size;
        long modified;
        FileOwner owner;
        try {
            mode = Long.parseLong(fields[0], 16);
            size = Long.parseLong(fields[1]);
            modified = Long.parseLong(fields[2]);
            owner = new FileOwner(Integer.parseInt(fields[3]), Integer.parseInt(fields[4]));
        } catch (NumberFormatException notAnEntry) {
            return null;
        }
        return new Entry(name.substring(prefix.length()), kindOfStatMode(mode), size, modified,
            PermissionBits.octal(mode), owner);
    }

    /** POSIX {@code st_mode} type nibble, as {@code stat -c %f} reports it. */
    private static @NonNull FilesystemNodeKind kindOfStatMode(long mode) {
        return switch ((int) (mode & 0170000)) {
            case 0040000 -> FilesystemNodeKind.DIRECTORY;
            case 0120000 -> FilesystemNodeKind.SYMLINK;
            case 0100000 -> FilesystemNodeKind.FILE;
            default -> FilesystemNodeKind.OTHER;
        };
    }

    /**
     * The archive API's stat, which works on a stopped container: its kind, size, mode and modification time; the
     * owner is read from the listing's own line for that path while the container runs (R3: the time was dropped, and
     * a stat read as 1 Jan 1970; R4: a single file listed as owned by 0 0 while its folder named its owner).
     */
    @Override
    public @NonNull Entry stat(@NonNull String handle, @NonNull String path) throws IOException {
        DockerClient.PathStat stat = this.docker.statArchivePath(handle, path);
        FilesystemNodeKind kind = stat.isSymlink() ? FilesystemNodeKind.SYMLINK
            : stat.isDirectory() ? FilesystemNodeKind.DIRECTORY
            : stat.isRegularFile() ? FilesystemNodeKind.FILE : FilesystemNodeKind.OTHER;
        return new Entry(PosixPaths.nameOf(path), kind, stat.size(), stat.modifiedEpochSeconds(),
            stat.permissions(), ownerOf(handle, path));
    }

    /** @return the path's owner as the listing reads it, null when the container runs no command (stopped) */
    private @Nullable FileOwner ownerOf(@NonNull String handle, @NonNull String path) {
        String parent = PosixPaths.parentOf(path);
        String prefix = parent.endsWith("/") ? parent : parent + "/";
        try {
            String output = runFileScript(handle, STAT_SCRIPT, Map.of("HH_FM_PATH", path),
                DockerClient.LONG_OP_TIMEOUT_MS);
            Entry entry = parseListLine(output.strip(), prefix);
            return entry == null ? null : entry.owner();
        } catch (IOException noCommand) {
            return null;
        }
    }

    @Override
    public byte @NonNull [] readFile(@NonNull String handle, @NonNull String path, long maxBytes)
            throws IOException {
        return this.docker.getArchiveFile(handle, path, maxBytes);
    }

    @Override
    public long readFileTo(@NonNull String handle, @NonNull String path, @NonNull Path out,
                           long maxBytes) throws IOException {
        return this.docker.getArchiveFileTo(handle, path, out, maxBytes);
    }

    @Override
    public <T> T readFileThrough(@NonNull String handle, @NonNull String path, long maxBytes,
                                 @NonNull StreamRead<T> reading) throws IOException {
        return this.docker.readArchiveFile(handle, path, maxBytes, reading);
    }

    /** The file a while-writing read streams: a regular file only, never through a link at its leaf. */
    private static final String CAT_SCRIPT = "test -f \"$HH_FM_PATH\" && ! test -L \"$HH_FM_PATH\""
        + " && exec cat -- \"$HH_FM_PATH\"";

    /** How much of a while-writing read the pipe between its exec and its reader holds. */
    private static final int READ_PIPE_BYTES = 64 * 1024;

    /** Runs the exec of each while-writing read, its bytes handed through a pipe to the reading thread. */
    private static final JobRunner FILE_READERS = JobRunner.createProcessGlobal("docker-file-read");

    /**
     * The file through an exec's {@code cat}, never the archive API: the daemon holds a container's lock for as long
     * as a {@code GET /archive} streams, so an unpack writing into the same container (its execs, its archive PUTs)
     * waited on its own read until the request timed out (seen in SftpJourneyTest on the test daemon, 2026-11-29).
     *
     * AIDEV-NOTE: a file on one of the container's mounts (an app's folder or volume, where an upload lands) is read
     * by the daemon's archive API off a never-started reader container beside it, which mounts the same folders read
     * only ({@link #readThroughReader}): the read then runs in the daemon, outside every container's memory limit,
     * and holds no lock the writes wait on. An exec's {@code cat} runs inside the container's memory limit, which
     * counts the page cache of what it reads; a 2.4 GB world read through the 256 MB files sibling on a loop-file
     * volume root got the sibling killed for memory part way (R12 B1). Only a file in the container's own root
     * filesystem, which no other container sees, is still read by {@code cat}.
     *
     * AIDEV-NOTE: the exec writes into a pipe on a thread of its own and this thread reads it; what the reader leaves
     * of the file is drained so the exec ends, and a reader that fails closes the pipe, which ends the exec's write.
     */
    @Override
    public <T> T readFileWhileWriting(@NonNull String handle, @NonNull String path, long maxBytes,
                                      @NonNull StreamRead<T> reading) throws IOException {
        Map<String, Object> inspect = this.docker.inspectContainer(handle);
        if (!mountsOver(inspect, path).isEmpty()) {
            return this.readThroughReader(handle, inspect, path, maxBytes, reading);
        }
        PipedInputStream in = new PipedInputStream(READ_PIPE_BYTES);
        PipedOutputStream out = new PipedOutputStream(in);
        CompletableFuture<DockerClient.ExecStreamResult> cat = new CompletableFuture<>();
        Thread writer = FILE_READERS.startBlockingThread(() -> {
            // Settled BEFORE the pipe ends, so a reader finding the end early finds the exec's own failure too.
            try {
                cat.complete(this.docker.execStreamed(handle, List.of("/bin/sh", "-c", CAT_SCRIPT),
                    List.of("HH_FM_PATH=" + path), out, maxBytes));
            } catch (Throwable failure) {
                cat.completeExceptionally(failure);
            } finally {
                try {
                    out.close();
                } catch (IOException unclosed) {
                    // the reader's side is gone already
                }
            }
        });
        try (in) {
            T read;
            try {
                read = reading.read(in);
                in.transferTo(OutputStream.nullOutputStream());
            } catch (IOException | RuntimeException readFailed) {
                // An exec that failed ends the pipe early: its own failure is the cause, the cut-short read its echo.
                if (cat.isCompletedExceptionally() && cat.exceptionNow() instanceof IOException execFailed) {
                    execFailed.addSuppressed(readFailed);
                    throw execFailed;
                }
                throw readFailed;
            }
            DockerClient.ExecStreamResult result;
            try {
                result = cat.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while reading '" + path + "' in '" + handle + "'");
            } catch (ExecutionException failed) {
                throw failed.getCause() instanceof IOException io ? io
                    : new IOException("Reading '" + path + "' in '" + handle + "' failed", failed.getCause());
            }
            if (result.exitCode() != 0) {
                throw new IOException("Reading '" + path + "' in '" + handle + "' failed (exit " + result.exitCode()
                    + "): " + result.stderr().trim());
            }
            return read;
        } finally {
            try {
                writer.join(2_000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** @return the container's bind and volume mounts as the daemon reports them, when one of them holds {@code path} */
    private static @NonNull List<Map<String, Object>> mountsOver(@NonNull Map<String, Object> inspect,
                                                                @NonNull String path) {
        List<Map<String, Object>> mounts = new ArrayList<>();
        boolean holds = false;
        if (inspect.get("Mounts") instanceof List<?> listed) {
            for (Object item : listed) {
                Map<String, Object> mount = RawValues.map(item);
                String type = String.valueOf(mount.get("Type"));
                String target = String.valueOf(mount.get("Destination"));
                if (!"bind".equals(type) && !"volume".equals(type)) {
                    continue;
                }
                mounts.add(mount);
                holds |= path.startsWith(target.endsWith("/") ? target : target + "/");
            }
        }
        return holds ? mounts : List.of();
    }

    /**
     * Reads {@code path} through the daemon's archive API off a never-started container of the same image, labels
     * and mounts (read only), removed again after the read: its reads run in the daemon, never inside a container's
     * memory limit, and hold no lock of the container the unpack writes into.
     */
    private <T> T readThroughReader(@NonNull String handle, @NonNull Map<String, Object> inspect,
                                    @NonNull String path, long maxBytes, @NonNull StreamRead<T> reading)
            throws IOException {
        Map<String, Object> config = RawValues.map(inspect.get("Config"));
        Map<String, String> labels = new LinkedHashMap<>();
        RawValues.map(config.get("Labels")).forEach((key, value) -> labels.put(key, String.valueOf(value)));
        OwnerLabels.Owner owner = OwnerLabels.parse(labels);
        if (owner == null) {
            throw new IOException("Container '" + handle + "' carries no valid owner labels; an unattributable"
                + " reader container is forbidden by design");
        }
        String workload = handle.endsWith("-" + OneShot.FILES.suffix)
            ? handle.substring(0, handle.length() - OneShot.FILES.suffix.length() - 1) : handle;
        String reader = OneShot.READER.beside(workload);
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (Map<String, Object> mount : mountsOver(inspect, path)) {
            boolean volume = "volume".equals(mount.get("Type"));
            mounts.add(Map.of("Type", volume ? "volume" : "bind",
                "Source", String.valueOf(volume ? mount.get("Name") : mount.get("Source")),
                "Target", String.valueOf(mount.get("Destination")), "ReadOnly", true));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("Image", config.get("Image"));
        body.put("Labels", labels);
        body.put("Entrypoint", List.of("sleep"));
        body.put("Cmd", List.of("0"));
        body.put("HostConfig", new LinkedHashMap<>(Map.of("NetworkMode", "none", "Mounts", mounts)));
        try (KeyedLocks.Held held = FILES_SIBLING_LOCKS.hold(reader)) {
            OwnerLabels.removeHelperIfOwnedBy(this.docker, reader, owner.model(), owner.id());
            try {
                this.docker.createContainer(reader, body, ContainerHardening.STRICT);
                return this.docker.readArchiveFile(reader, path, maxBytes, reading);
            } finally {
                try {
                    OwnerLabels.removeHelperIfOwnedBy(this.docker, reader, owner.model(), owner.id());
                } catch (IOException | RuntimeException kept) {
                    // The read's own outcome stands; the next read of this app removes the reader first.
                    Blast.log("FILES: the reader container", reader, "stays until the next read -", kept.getMessage());
                }
            }
        }
    }

    @Override
    public void writeFile(@NonNull String handle, @NonNull String path, byte @NonNull [] content,
                          @NonNull String mode, @NonNull Map<String, String> ownerLabels)
            throws IOException {
        requireOurs(handle, ownerLabels, "write a file into");
        String directory = PosixPaths.parentOf(path);
        String name = PosixPaths.nameOf(path);
        Tar.Owner owner = ownerOf(handle, path, directory);

        Path staging = Files.createTempDirectory("hohenheim-file-manager");
        try {
            Path target = staging.resolve(name);
            Files.write(target, content);
            applyMode(target, mode);
            // File entries ONLY (never a directory entry): a tar carrying the target
            // directory re-owns it to root at extraction.
            this.docker.putArchiveFiles(handle, directory, staging, List.of(name), owner);
        } finally {
            FileTrees.deleteQuietly(staging);
        }
    }

    @Override
    public void writeFileFrom(@NonNull String handle, @NonNull String path, @NonNull Path source,
                              @NonNull String mode, @NonNull Map<String, String> ownerLabels)
            throws IOException {
        requireOurs(handle, ownerLabels, "write a file into");
        String directory = PosixPaths.parentOf(path);
        Tar.Owner owner = ownerOf(handle, path, directory);
        applyMode(source, mode);
        // One file entry named after the target, its bytes streamed from the source file.
        this.docker.putArchiveFile(handle, directory, source, PosixPaths.nameOf(path), owner);
    }

    /**
     * AIDEV-NOTE: a container that runs no command (stopped past the files sibling InstanceFiles reaches a stopped
     * app's volumes through, or an image without a shell) cannot move a part into place, so its file would be
     * extracted by the daemon straight at the target: a file already there is refused ({@link StoppedReplaceRefused})
     * rather than left short by a write cut off midway, and a new one is written so, its length read back by the
     * daemon: a short one stands at its path, no command there to remove it ({@link NewFileCutShort}). A running one
     * has its room read
     * first, then gets the part beside the target, the part's length read back, and a rename over the target.
     */
    @Override
    public void writeFileStreamed(@NonNull String handle, @NonNull String path, @NonNull InputStream body, long size,
                                  @NonNull String mode, @NonNull Map<String, String> ownerLabels)
            throws IOException {
        requireOurs(handle, ownerLabels, "write a file into");
        String directory = PosixPaths.parentOf(path);
        String name = PosixPaths.nameOf(path);
        int bits = octalMode(mode);
        Tar.Owner owner = ownerOf(handle, path, directory);
        if (owner == null) {
            if (this.present(handle, path)) {
                throw new StoppedReplaceRefused("No command runs in '" + handle + "', so '" + path
                    + "' is not replaced by a streamed write");
            }
            this.docker.putArchiveStream(handle, directory, body, size, bits, name, null);
            long landed = this.docker.statArchivePath(handle, path).size();
            if (landed != size) {
                throw new NewFileCutShort("The new file '" + path + "' in '" + handle + "' holds " + landed + " of "
                    + size + " bytes", landed, size);
            }
            return;
        }
        InstanceFileSupport.requireRoom(path, this.roomAt(handle, directory), size);
        String part = (directory.endsWith("/") ? directory : directory + "/") + "." + name + "." + Uuids.v7()
            + ".part";
        try {
            this.docker.putArchiveStream(handle, directory, body, size, bits, PosixPaths.nameOf(part), owner);
            Entry landed = parseListLine(runFileScript(handle, STAT_SCRIPT, Map.of("HH_FM_PATH", part)).strip(),
                PosixPaths.parentOf(part).endsWith("/") ? PosixPaths.parentOf(part) : PosixPaths.parentOf(part) + "/");
            if (landed == null || landed.size() != size) {
                throw new InstanceFileSupport.CutShort(path, landed == null ? 0 : landed.size(), size);
            }
            runFileScript(handle, RENAME_SCRIPT, Map.of("HH_FM_PATH", part, "HH_FM_TARGET", path));
        } catch (IOException | RuntimeException failed) {
            try {
                runFileScript(handle, DELETE_SCRIPT, Map.of("HH_FM_PATH", part));
            } catch (IOException | RuntimeException left) {
                failed.addSuppressed(left);
                Blast.log("FILES: the part", part, "in", handle, "stays after a failed write -", left.getMessage());
            }
            throw failed;
        }
    }

    /** @return whether anything is at the path, asked of the daemon (which answers for a stopped container too) */
    private boolean present(@NonNull String handle, @NonNull String path) throws IOException {
        try {
            this.docker.statArchivePath(handle, path);
            return true;
        } catch (FileNotFoundException absent) {
            return false;
        }
    }

    /** df's line for the filesystem holding the path, its fourth column the KiB free to an unprivileged writer. */
    private static final String ROOM_SCRIPT = "df -P -k \"$HH_FM_PATH\" | tail -n 1";

    /**
     * AIDEV-NOTE: a room that cannot be read (no df in the image, a line it does not print as POSIX says) is unknown,
     * neither enough nor none: the write goes on only because the part beside the target makes a full disk harmless.
     *
     * @return the bytes free in the filesystem holding {@code directory}, as df reads it inside the container; null
     *         when it cannot be read
     */
    private @Nullable Long roomAt(@NonNull String handle, @NonNull String directory) {
        try {
            String[] columns = runFileScript(handle, ROOM_SCRIPT, Map.of("HH_FM_PATH", directory)).strip()
                .split("\\s+");
            return columns.length >= 4 ? Math.multiplyExact(Long.parseLong(columns[3]), 1024L) : null;
        } catch (IOException | NumberFormatException | ArithmeticException unread) {
            return null;
        }
    }


    @Override
    public void setMode(@NonNull String handle, @NonNull String path, @NonNull String mode,
                        @NonNull Map<String, String> ownerLabels) throws IOException {
        requireOurs(handle, ownerLabels, "change a file's mode in");
        runFileScript(handle, CHMOD_SCRIPT, Map.of("HH_FM_PATH", path, "HH_FM_MODE", mode));
    }

    @Override
    public void setModified(@NonNull String handle, @NonNull String path, long epochSeconds,
                            @NonNull Map<String, String> ownerLabels) throws IOException {
        requireOurs(handle, ownerLabels, "change a file's time in");
        runFileScript(handle, TOUCH_SCRIPT,
            Map.of("HH_FM_PATH", path, "HH_FM_TIME", "@" + epochSeconds));
    }

    /**
     * The owner a written file lands with: whoever owns the directory it goes into, read BEFORE anything is written, so
     * the daemon's extraction sets it and no chown follows (one run as a non-root workload's own uid cannot re-own the
     * file the extraction made, and failed after the bytes were in place).
     *
     * AIDEV-NOTE: a stopped container has no exec to read the owner with; the file then lands owned as its staging file
     * is (the controller's uid), as every write did before, and that is logged rather than silently skipped.
     *
     * @return the directory's owner, null for a stopped container
     * @throws IOException when the owner cannot be read from a running container; nothing is written then
     */
    private Tar.@Nullable Owner ownerOf(@NonNull String handle, @NonNull String path, @NonNull String directory)
            throws IOException {
        String owner;
        try {
            owner = runFileScript(handle, OWNER_SCRIPT, Map.of("HH_FM_PATH", directory));
        } catch (WorkloadNotBrowsableException stopped) {
            Blast.log("FILES: writing", path, "into stopped container", handle,
                "- its directory's owner cannot be read, so the file keeps the controller's");
            return null;
        }
        Tar.Owner parsed = Tar.Owner.parse(owner);
        if (parsed == null) {
            throw new IOException("The owner of '" + directory + "' in '" + handle + "' reads as '"
                + owner.trim() + "'");
        }
        return parsed;
    }

    @Override
    public void makeDirectory(@NonNull String handle, @NonNull String path,
                              @NonNull Map<String, String> ownerLabels) throws IOException {
        requireOurs(handle, ownerLabels, "create a directory in");
        runFileScript(handle, MKDIR_SCRIPT, Map.of("HH_FM_PATH", path, "HH_FM_PARENT", PosixPaths.parentOf(path)));
    }

    @Override
    public void rename(@NonNull String handle, @NonNull String from, @NonNull String to,
                       @NonNull Map<String, String> ownerLabels) throws IOException {
        requireOurs(handle, ownerLabels, "rename a file in");
        runFileScript(handle, RENAME_SCRIPT, Map.of("HH_FM_PATH", from, "HH_FM_TARGET", to));
    }

    @Override
    public void delete(@NonNull String handle, @NonNull String path, boolean recursive,
                       @NonNull Map<String, String> ownerLabels) throws IOException {
        requireOurs(handle, ownerLabels, "delete a file in");
        // A recursive delete walks a tree of any size, so it gets the long-operation bound.
        runFileScript(handle, recursive ? DELETE_TREE_SCRIPT : DELETE_SCRIPT,
            Map.of("HH_FM_PATH", path), recursive ? DockerClient.LONG_OP_TIMEOUT_MS : FILE_SCRIPT_TIMEOUT_MS);
    }

    /**
     * The most bytes one archive PUT of an unpack carries; the next entries go in the next PUT, so no request outlasts
     * the daemon client's long-operation bound however large the archive.
     */
    private static final long UNPACK_BATCH_BYTES = 1024L * 1024 * 1024;

    /** The most entries one archive PUT of an unpack carries, for the same reason as {@link #UNPACK_BATCH_BYTES}. */
    private static final int UNPACK_BATCH_ENTRIES = 50_000;

    /**
     * AIDEV-NOTE: the daemon extracts each batch as the container's root, every entry owned by the directory's owner
     * as a written file is (read first, so no chown follows). That is the file manager's existing write lane (the
     * class note of InstanceFiles bounds what it can reach: this container's own rootfs and volumes); the archive
     * service has refused every entry that could leave the directory before the first byte is sent.
     */
    @Override
    public void unpack(@NonNull String handle, @NonNull String directory, ArchiveTree.@NonNull Reader tree,
                       @NonNull Map<String, String> ownerLabels, @NonNull LongConsumer progress) throws IOException {
        requireOurs(handle, ownerLabels, "unpack an archive into");
        Tar.Owner owner = ownerOf(handle, directory, directory);
        if (owner == null) {
            // Without the folder's owner nothing is unpacked: the entries would land as root, whatever the app is.
            throw new WorkloadNotBrowsableException("The owner of '" + directory + "' in '" + handle
                + "' cannot be read, so nothing is unpacked");
        }
        ArchiveTree.Entry[] next = {tree.next()};
        long[] written = {0};
        try {
            while (next[0] != null) {
                this.docker.putArchiveEntries(handle, directory, owner, writer -> {
                    long batch = 0;
                    int entries = 0;
                    while (next[0] != null && batch < UNPACK_BATCH_BYTES && entries < UNPACK_BATCH_ENTRIES) {
                        ArchiveTree.Entry entry = next[0];
                        switch (entry.kind()) {
                            case DIRECTORY -> writer.addDirectory(entry.path(), entry.mode(), entry.modified());
                            case SYMLINK -> writer.addSymlink(entry.path(), entry.linkTarget(), entry.modified());
                            case FILE -> writer.addFile(entry.path(), entry.size(), entry.mode(), entry.modified(),
                                tree.body());
                            case HARDLINK, OTHER -> throw new IOException("Refusing archive entry '" + entry.path()
                                + "': only files, folders and links are unpacked");
                        }
                        batch += entry.size();
                        entries++;
                        written[0] += entry.size();
                        progress.accept(written[0]);
                        next[0] = tree.next();
                    }
                });
            }
        } catch (IOException failed) {
            throw this.killedForMemory(handle, failed);
        } finally {
            this.endFilesSibling(handle);
        }
    }

    /**
     * @return {@code failed}, or when the daemon says the container it ran in was killed for lack of memory, an
     *         IOException saying so in the kernel's words ("out of memory"), which the file failure words read
     */
    private @NonNull IOException killedForMemory(@NonNull String handle, @NonNull IOException failed) {
        try {
            Map<String, Object> state = RawValues.map(this.docker.inspectContainer(handle).get("State"));
            if (Boolean.TRUE.equals(state.get("OOMKilled"))) {
                return new IOException("The container '" + handle + "' was killed: out of memory", failed);
            }
        } catch (IOException | RuntimeException uninspected) {
            failed.addSuppressed(uninspected);
        }
        return failed;
    }

    /**
     * Ends the files sibling a long file operation ran in, so it does not sleep on beside a stopped app for up to
     * {@link #FILES_SIBLING_SECONDS} after its work (R12 P6); the next file verb starts one again. A workload's own
     * handle is left alone.
     */
    private void endFilesSibling(@NonNull String handle) {
        if (!handle.endsWith("-" + OneShot.FILES.suffix)) {
            return;
        }
        try (KeyedLocks.Held held = FILES_SIBLING_LOCKS.hold(handle)) {
            try {
                OwnerLabels.Owner owner = OwnerLabels.parse(RawValues.map(RawValues.map(
                    this.docker.inspectContainer(handle).get("Config")).get("Labels")));
                if (owner != null) {
                    OwnerLabels.removeHelperIfOwnedBy(this.docker, handle, owner.model(), owner.id());
                }
            } catch (IOException | RuntimeException kept) {
                Blast.log("FILES: the files container", handle, "stays until it sleeps out -", kept.getMessage());
            }
        }
    }

    /** The daemon's own tar of the directory, which stores a link as a link and never follows it, read as it streams. */
    @Override
    public <T> T readTree(@NonNull String handle, @NonNull String directory, long maxBytes,
                          @NonNull TreeRead<T> reading) throws IOException {
        return this.docker.readArchiveTar(handle, directory, maxBytes, body -> {
            try (ArchiveTree.Reader tree = ArchiveTree.ofTar(new BufferedInputStream(body))) {
                return reading.read(tree);
            }
        });
    }

    /** A workload that cannot be reached by exec right now: stopped, or {@link WorkloadLacksToolsException}. */
    public static class WorkloadNotBrowsableException extends IOException {
        WorkloadNotBrowsableException(String message) {
            super(message);
        }
    }

    /** A streamed write over an existing file refused because no command runs there to move a part into place. */
    public static final class StoppedReplaceRefused extends IOException {
        StoppedReplaceRefused(String message) {
            super(message);
        }
    }

    /** A rename or a streamed write's move refused because a folder stands at the target, nothing moved into it. */
    public static final class FolderAtTarget extends IOException {
        FolderAtTarget(String message) {
            super(message);
        }
    }

    /** A new file written where no command runs that holds fewer bytes than were sent, left at its path. */
    public static final class NewFileCutShort extends IOException {

        private final long landed;
        private final long size;

        NewFileCutShort(String message, long landed, long size) {
            super(message);
            this.landed = landed;
            this.size = size;
        }

        public long landed() {
            return this.landed;
        }

        public long size() {
            return this.size;
        }
    }

    /**
     * A workload whose image lacks the POSIX shell or a tool the file scripts run ({@code find}, {@code stat},
     * {@code mv}): its files are reachable, but not through this lane, which no restart changes.
     */
    public static final class WorkloadLacksToolsException extends WorkloadNotBrowsableException {
        WorkloadLacksToolsException(String message) {
            super(message);
        }
    }

    /** The bound on one file-manager script (list, stat, chmod, rename): the client's own request deadline. */
    private static final long FILE_SCRIPT_TIMEOUT_MS = DockerClient.DEFAULT_TIMEOUT_MS;

    /**
     * Run one of the CONSTANT scripts above with its paths supplied as environment
     * variables, and turn a non-zero exit into a loud failure.
     *
     * @throws WorkloadNotBrowsableException when the container is not running or carries
     *         no {@code /bin/sh} -- a named refusal, never an empty result
     */
    private @NonNull String runFileScript(@NonNull String handle, @NonNull String script,
                                          @NonNull Map<String, String> paths) throws IOException {
        return runFileScript(handle, script, paths, FILE_SCRIPT_TIMEOUT_MS);
    }

    /** {@link #runFileScript(String, String, Map)} within {@code timeoutMs}. */
    private @NonNull String runFileScript(@NonNull String handle, @NonNull String script,
                                          @NonNull Map<String, String> paths, long timeoutMs) throws IOException {
        List<String> env = new ArrayList<>();
        paths.forEach((name, value) -> env.add(name + "=" + value));
        DockerClient.ExecResult result;
        try {
            result = this.docker.exec(handle, List.of("/bin/sh", "-c", script), env, timeoutMs);
        } catch (DockerClient.ApiException e) {
            // 409 = not running; 404 on the exec create = no such container.
            throw new WorkloadNotBrowsableException("The workload '" + handle
                + "' cannot be browsed right now: " + e.getMessage());
        }
        if (result.exitCode() == 126 || result.exitCode() == 127) {
            throw new WorkloadLacksToolsException("The workload '" + handle
                + "' carries no POSIX shell or coreutils, so its files cannot be browsed");
        }
        if (result.exitCode() == FOLDER_AT_TARGET_EXIT && RENAME_SCRIPT.equals(script)) {
            throw new FolderAtTarget("A folder stands at '" + paths.get("HH_FM_TARGET") + "' in '" + handle
                + "', so nothing is moved there");
        }
        if (result.exitCode() != 0) {
            throw new IOException("File operation failed inside '" + handle + "' (exit "
                + result.exitCode() + "): " + result.stderr().trim());
        }
        return result.stdout();
    }

    /** A same-named FOREIGN container is a name collision, never a write target. */
    private void requireOurs(@NonNull String handle, @NonNull Map<String, String> ownerLabels,
                             @NonNull String what) throws IOException {
        Map<String, Object> inspect = this.docker.inspectContainer(handle);
        Object labels = inspect.get("Config") instanceof Map<?, ?> config
            ? config.get("Labels") : null;
        OwnerLabels.requireOwned(OwnerLabels.parse(labels instanceof Map<?, ?> map ? map : null), ownerLabels,
            handle, what);
    }

    // -- ExecSupport ----------------------------------------------------------

    @Override
    public ExecSupport.@NonNull ExecOutcome runExec(@NonNull InstanceSpec spec,
                                                    @NonNull List<String> command,
                                                    ExecSupport.@NonNull ExecOptions options,
                                                    long timeoutMs) throws IOException {
        DockerClient.ExecResult result;
        try {
            // The identity is the WORKLOAD's, never the caller's: an exec into a workspace
            // lands as the same uid its files are owned by, which is what makes a shell
            // there usable at all.
            result = this.docker.exec(spec.handle(), command, execEnv(options), runUserOf(spec),
                options.workdir(), timeoutMs);
        } catch (DockerClient.ApiException e) {
            throw execRefused(spec, e);
        }
        String combined = result.stdout()
            + (result.stderr().isEmpty() ? "" : result.stderr());
        return new ExecSupport.ExecOutcome(result.exitCode(), combined);
    }

    // -- ExecFollowSupport ----------------------------------------------------

    /**
     * Docker's own exit code of an exec whose output stream it lost (its follower's end of the stream closed, then
     * the command printed once more) or that it could not run: never the command's. Measured on Daystrom 2026-12-16
     * (LE4): dockerd logs "exec attach failed ... broken pipe", reads the exec ended with 126 at once, and the command
     * runs on to its own end, which Docker never records.
     */
    static final int DOCKER_LOST_EXEC = 126;

    /** Where in the app a followed command's record lies: its token appended, then .pid, .code and .end. */
    static final String EXEC_RECORD = ExecFollowSupport.RECORD;

    /** The most of a followed command's output its record keeps: the end its words carry. */
    static final int EXEC_RECORD_TAIL = ExecFollowSupport.RECORD_TAIL;

    /** What separates Docker's id of a recorded command from its record's token in the id a run keeps. */
    static final char EXEC_RECORDED = ':';

    /**
     * The shell a followed command runs under in an app that has one ({@link #EXEC_PROBE}): its own exit code and the
     * end of its output kept in the app's {@link #EXEC_RECORD}, written once its output's end is, so a follower that
     * died with Hohenheim reads its real end afterwards ({@link #EXEC_READ}). Its output reaches the follower as it
     * did, both streams on one. $1 is the record's token, the rest the command's own words.
     */
    static final String EXEC_WRAPPER = "f=" + EXEC_RECORD + "$1; shift; echo $$ > \"$f.pid\"; "
        + "{ \"$@\" 2>&1; echo $? > \"$f.rc\"; } | tee /dev/stderr | tail -c " + EXEC_RECORD_TAIL + " > \"$f.end\"; "
        + "c=$(cat \"$f.rc\" 2>/dev/null); [ -n \"$c\" ] && mv -f \"$f.rc\" \"$f.code\"; exit ${c:-" + DOCKER_LOST_EXEC
        + "}";

    /** Whether the app can carry {@link #EXEC_WRAPPER} as the command's user: tee, tail and a /tmp it may write. */
    static final String EXEC_PROBE = "command -v tee >/dev/null && command -v tail >/dev/null"
        + " && : > " + EXEC_RECORD + "probe-$$ && rm -f " + EXEC_RECORD + "probe-$$";

    /**
     * Reads a record: {@code code <n>} once the command ended, {@code running} while its shell lives, {@code gone}
     * for neither; then an empty line and the end of its output.
     */
    static final String EXEC_READ = "f=" + EXEC_RECORD + "$1; if [ -f \"$f.code\" ]; then"
        + " echo \"code $(cat \"$f.code\")\"; elif [ -f \"$f.pid\" ] && kill -0 \"$(cat \"$f.pid\")\" 2>/dev/null; then"
        + " echo running; else echo gone; fi; echo; cat \"$f.end\" 2>/dev/null; true";

    /** How long the probe and the read of a record may take. */
    private static final long EXEC_RECORD_MS = 30_000;

    /**
     * AIDEV-NOTE: a command is followed over Docker's attached stream, which dies with Hohenheim: once it printed
     * after a restart Docker reads it ended with {@link #DOCKER_LOST_EXEC} while it runs on. So in an app that can
     * carry it, the command runs under {@link #EXEC_WRAPPER}, and the id handed to {@code started} names its record
     * too ({@link #EXEC_RECORDED}); an app without a shell, tee, tail or a writable /tmp runs it bare, and a 126
     * read for it after a restart is no exit code at all.
     */
    @Override
    public @NonNull FramedExec followExec(@NonNull InstanceSpec spec, @NonNull List<String> command,
                                          ExecSupport.@NonNull ExecOptions options, long deadlineMs,
                                          @NonNull ExecFrames frames, ExecFollowSupport.@NonNull Started started)
            throws IOException {
        String token = this.recordable(spec, options) ? Uuids.v7().toString() : null;
        List<String> argv = command;
        if (token != null) {
            argv = new ArrayList<>(List.of("/bin/sh", "-c", EXEC_WRAPPER, "hohenheim-exec", token));
            argv.addAll(command);
        }
        try {
            // The workload's identity, exactly as runExec decides it.
            return this.docker.execFramed(spec.handle(), argv, execEnv(options), runUserOf(spec),
                options.workdir(), deadlineMs, frames, (id, letGo) -> started.started(
                    token == null ? id : id + EXEC_RECORDED + token, letGo));
        } catch (DockerClient.ApiException e) {
            throw execRefused(spec, e);
        }
    }

    @Override
    public @NonNull ExecReading readExec(@NonNull InstanceSpec spec, @NonNull String execId) throws IOException {
        int at = execId.indexOf(EXEC_RECORDED);
        DockerClient.ExecState state = this.docker.execState(at < 0 ? execId : execId.substring(0, at));
        if (state == null) {
            return ExecReading.UNKNOWN;
        }
        if (state.running()) {
            return new ExecReading(true, true, null, "");
        }
        if (at < 0) {
            Integer code = state.exitCode();
            return new ExecReading(true, false, code == null || code == DOCKER_LOST_EXEC ? null : code, "");
        }
        // Docker says it ended; its record says whether the command did, and how.
        DockerClient.ExecResult read;
        try {
            read = this.docker.exec(spec.handle(), List.of("/bin/sh", "-c", EXEC_READ, "hohenheim-exec",
                execId.substring(at + 1)), List.of(), runUserOf(spec), null, EXEC_RECORD_MS);
        } catch (DockerClient.ApiException e) {
            throw execRefused(spec, e);
        }
        return read.exitCode() == 0 ? ExecReading.ofRecord(read.stdout()) : new ExecReading(true, false, null, "");
    }

    /** @return whether the app can carry {@link #EXEC_WRAPPER} for a command run as {@code options} say */
    private boolean recordable(@NonNull InstanceSpec spec, ExecSupport.@NonNull ExecOptions options) {
        try {
            return this.docker.exec(spec.handle(), List.of("/bin/sh", "-c", EXEC_PROBE), execEnv(options),
                runUserOf(spec), options.workdir(), EXEC_RECORD_MS).exitCode() == 0;
        } catch (IOException none) {
            // No shell, or no answer: the command runs bare, as it always could.
            return false;
        }
    }

    /**
     * AIDEV-NOTE: the Engine API has no exec kill, so the exec's processes are signalled inside the container, as its
     * own root (the KILL capability every app carries reaches a process of another uid there), by their numbers in
     * its namespace, which its host's {@code /proc} gives for the Pid the daemon names (HostProcesses). A runtime
     * built without its server cannot read that host and establishes nothing. What is established is the command's
     * own process tree as read before each signal: a program that left it (a daemon that forked away and was
     * reparented to the app's init) is no longer the command's and is not ended here.
     */
    @Override
    public boolean endExec(@NonNull InstanceSpec spec, @NonNull String execId, @NonNull Duration grace)
            throws IOException {
        int at = execId.indexOf(EXEC_RECORDED);
        String dockerId = at < 0 ? execId : execId.substring(0, at);
        DockerClient.ExecState state = this.docker.execState(dockerId);
        if (state == null) {
            return false;
        }
        // A recorded command Docker reads ended may run on (its stream was lost): its processes say.
        if (!state.running() && at < 0) {
            return true;
        }
        HostShell host = this.daemonHost();
        if (host == null || state.pid() <= 0) {
            return false;
        }
        List<HostProcesses.Process> tree = new ArrayList<>(HostProcesses.treeOf(host, state.pid()));
        if (tree.isEmpty()) {
            DockerClient.ExecState now = this.docker.execState(dockerId);
            return now != null && !now.running();
        }
        for (String signal : List.of("TERM", "KILL")) {
            // A program the command started since the last read (a shell's next child) is signalled too.
            for (HostProcesses.Process found : HostProcesses.treeOf(host, state.pid())) {
                if (!tree.contains(found)) {
                    tree.add(found);
                }
            }
            Set<Long> running = HostProcesses.running(host, tree);
            if (running == null) {
                return false;
            }
            List<String> numbers = tree.stream().filter(process -> running.contains(process.hostPid()))
                .map(process -> String.valueOf(process.workloadPid())).toList();
            if (numbers.isEmpty()) {
                return true;
            }
            List<String> kill = new ArrayList<>(List.of("sh", "-c", "kill -s \"$0\" \"$@\"", signal));
            kill.addAll(numbers);
            try {
                this.docker.exec(spec.handle(), kill, List.of(), "0", null, EXEC_END_SIGNAL_MS);
            } catch (DockerClient.ApiException refused) {
                return false;
            }
            if (this.awaitGone(host, tree, "TERM".equals(signal) ? grace : EXEC_KILL_SETTLE)) {
                return true;
            }
        }
        return false;
    }

    /** How long one signal sent inside the workload may take to be sent. */
    private static final long EXEC_END_SIGNAL_MS = 30_000;

    /** How long the processes are given to be gone after the kill: the kernel's, so seconds at most. */
    private static final Duration EXEC_KILL_SETTLE = Duration.ofSeconds(5);

    /** How often an ending command's processes are read again. */
    private static final Duration EXEC_END_PACE = Duration.ofMillis(250);

    /** @return whether every process of the tree is gone within {@code within}, read on the host */
    private boolean awaitGone(@NonNull HostShell host, @NonNull List<HostProcesses.Process> tree,
                              @NonNull Duration within) {
        Now.Stopwatch waited = Now.stopwatch();
        while (true) {
            Set<Long> running = HostProcesses.running(host, tree);
            if (running != null && running.isEmpty()) {
                return true;
            }
            if (waited.elapsedNanos() >= within.toNanos()) {
                return false;
            }
            try {
                Pace.sleep(EXEC_END_PACE);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** @return the shell of the machine this daemon runs on, null for a runtime built without its server */
    private @Nullable HostShell daemonHost() {
        if (this.serverName == null) {
            return null;
        }
        Row server = Models.get(HostModel.class).findByName(this.serverName);
        return server == null ? null : HostShell.forHost(server);
    }

    /** @return the run's own variables as the Engine API takes them */
    private static @NonNull List<String> execEnv(ExecSupport.@NonNull ExecOptions options) {
        List<String> env = new ArrayList<>();
        options.env().forEach((name, value) -> env.add(name + "=" + value));
        return env;
    }

    /** @return the uid an exec into the workload runs as, null for its image's own */
    private static @Nullable String runUserOf(@NonNull InstanceSpec spec) {
        return spec.runUser() == null ? null : String.valueOf(spec.runUser());
    }

    /**
     * @return the refusal of an exec the daemon would not start, named so an operator can tell "the workload refused"
     *         (409: not running; 404 on the exec create: no such container) from "the daemon is gone"
     */
    private static @NonNull IOException execRefused(@NonNull InstanceSpec spec,
                                                    DockerClient.@NonNull ApiException e) {
        return new IOException("Exec inside '" + spec.handle() + "' was refused: " + e.getMessage());
    }

    // -- PtySupport -----------------------------------------------------------

    @Override
    public boolean supportsPty() {
        return this.ptyTransport != null;
    }

    @Override
    public PtySupport.@NonNull PtySession openPty(@NonNull InstanceSpec spec,
                                                  @NonNull List<String> command,
                                                  int cols, int rows) throws IOException {
        DockerTransport transport = this.ptyTransport;
        if (transport == null) {
            throw new IOException("This docker runtime was built without a streaming lane;"
                + " an interactive shell inside '" + spec.handle() + "' is unavailable"
                + " (the kind that built it declares no shell)");
        }
        DockerPtyExec.Session session;
        try {
            // The identity is the WORKLOAD's, exactly as runExec decided: a shell lands as
            // the same uid the workspace's files are owned by, and there is no argument by
            // which a caller could ask for another.
            session = DockerPtyExec.open(transport, spec.handle(), command,
                spec.runUser() == null ? null : String.valueOf(spec.runUser()),
                null, Map.of(ConsoleStreamSupport.TERM_VARIABLE, ConsoleStreamSupport.TERM_VALUE), cols, rows);
        } catch (DockerClient.ApiException e) {
            // 409 = not running; 404 = no such container. Named, so an operator can tell
            // "the workload refused" from "the daemon is gone".
            throw new IOException("An interactive shell inside '" + spec.handle()
                + "' was refused: " + e.getMessage());
        }
        return new PtySupport.PtySession() {

            @Override
            public @NonNull ConsoleStream stream() {
                return session.stream();
            }

            @Override
            public void resize(int newCols, int newRows) throws IOException {
                session.resize(newCols, newRows);
            }

            @Override
            public boolean failedToStart() throws IOException {
                return session.failedToStart();
            }

            @Override
            public void close() {
                session.close();
            }
        };
    }

    // -- StatsStreamSupport ---------------------------------------------------

    @Override
    public @NonNull StatsFeed openStats(@NonNull String handle) throws IOException {
        return new DockerStatsFeed(this.docker.followStats(handle));
    }

    // -- ConsoleStreamSupport -------------------------------------------------

    @Override
    public @NonNull Console openConsole(@NonNull String handle) throws IOException {
        // stdinDelivered is an OBSERVED fact off the daemon's inspect, because Docker
        // silently discards attach stdin on a container created without OpenStdin --
        // promising delivery there would be the exact silent-success shape this
        // codebase hunts by name.
        Map<String, Object> inspect = this.docker.inspectContainer(handle);
        boolean stdinOpen = inspect.get("Config") instanceof Map<?, ?> config
            && Boolean.TRUE.equals(config.get("OpenStdin"));
        // The same observed fact decides the attach FRAMING: a TTY container streams raw.
        boolean tty = inspect.get("Config") instanceof Map<?, ?> config
            && Boolean.TRUE.equals(config.get("Tty"));
        return new Console(this.docker.attach(handle, tty), stdinOpen, tty);
    }

    @Override
    public void resizeConsole(@NonNull String handle, int cols, int rows) throws IOException {
        if (!ttyOf(handle)) {
            throw new IOException("Container '" + handle + "' was created without a"
                + " pseudo-terminal; there is no console geometry to set");
        }
        this.docker.resizeTty(handle, cols, rows);
    }

    @Override
    public @NonNull String consoleTail(@NonNull String handle, int lines) throws IOException {
        return this.docker.containerLogs(handle, true, true, lines, ttyOf(handle));
    }

    /**
     * AIDEV-NOTE: the daemon keeps one log for every run of a container, and keeps when the run before this one ended
     * (State.FinishedAt, the year 1 for none): everything printed since is this run's. StartedAt would miss a line
     * printed in the instant before the daemon stamped it.
     */
    @Override
    public boolean printedThisRun(@NonNull String handle, @NonNull String text, @NonNull Duration within)
            throws IOException {
        if (!(this.docker.inspectContainer(handle).get("State") instanceof Map<?, ?> state)
                || !(state.get("StartedAt") instanceof String started)) {
            throw new IOException("Container '" + handle + "' inspect does not say when it started");
        }
        try {
            Instant before = state.get("FinishedAt") instanceof String finished ? Instant.parse(finished) : null;
            return this.docker.containerLogsBetween(handle,
                before == null || before.getEpochSecond() <= 0 ? null : before,
                Instant.parse(started).plus(within), ttyOf(handle)).contains(text);
        } catch (DateTimeParseException unreadable) {
            throw new IOException("Container '" + handle + "' inspect carries no readable start", unreadable);
        }
    }

    @Override
    public @Nullable Integer exitCode(@NonNull String handle) throws IOException {
        Map<String, Object> inspect = this.docker.inspectContainer(handle);
        if (!(inspect.get("State") instanceof Map<?, ?> state)) {
            throw new IOException("Container '" + handle + "' inspect carried no State");
        }
        if (Boolean.TRUE.equals(state.get("Running"))) {
            return null;
        }
        return RawValues.intOr(state.get("ExitCode"), -1);
    }

    // -- one-shot siblings (install, pre-deploy) ---------------------------------

    /** How often the one-shot waiter re-inspects its workload. */
    private static final long ONE_SHOT_POLL_MS = 500;

    /**
     * The one-shot siblings a workload may have: the container-name suffixes {@link #destroy} enumerates.
     *
     * AIDEV-NOTE: a closed driver-internal pair, not a growing vocabulary; a new one-shot is one member here and the
     * destroy sweep covers it.
     */
    private enum OneShot {
        INSTALL("install"),
        PRE_DEPLOY("predeploy"),
        /** The sibling the file verbs reach a stopped or never-created workload's volumes through. */
        FILES("files"),
        /** The never-started container of the workload's image an empty folder's first files are read from. */
        SEED("seed"),
        /** The never-started container of the workload's image a remake carries an old volume's files through. */
        CARRY("carry"),
        /** The never-started container a file on the workload's mounts is read through while it is written. */
        READER("reader"),
        /** The sleeping container of the workload's image its folders' nested mount points are given through. */
        MOUNT_POINTS("mountpoints"),
        /** The helper in the workload's network namespace that writes the routes of its cards. */
        ROUTES("routes");

        private final String suffix;

        OneShot(String suffix) {
            this.suffix = suffix;
        }

        /** @return the sibling's container name beside the workload {@code handle} */
        String beside(String handle) {
            return handle + "-" + this.suffix;
        }
    }

    // -- nested mount points ------------------------------------------------------

    /** Where the mount point sibling binds each folder it reaches: side by side, so none is nested in another. */
    private static final String MOUNT_POINT_ROOT = "/hh-folder-";

    /** How long the mount point sibling sleeps at most: it is removed right after its scripts. */
    private static final int MOUNT_POINT_SECONDS = 300;

    /**
     * Walks {@code $HH_MP_PATH} below {@code $HH_MP_ROOT} as the container's root: makes each directory that is not
     * there and gives each that belongs to root (never what it holds) to {@code $HH_MP_OWNER}; a symbolic link on the
     * way is refused (exit 3) and nothing below it is touched.
     */
    private static final String MOUNT_POINT_SCRIPT = "set -f; d=\"$HH_MP_ROOT\"; IFS=/; for part in $HH_MP_PATH; do"
        + " [ -n \"$part\" ] || continue; d=\"$d/$part\"; if [ -L \"$d\" ]; then echo \"$d is a symbolic link\" >&2;"
        + " exit 3; fi; [ -d \"$d\" ] || mkdir \"$d\" || exit 4; if [ \"$(stat -c %u \"$d\")\" = 0 ]; then"
        + " chown -h \"$HH_MP_OWNER\" \"$d\" || exit 5; fi; done";

    /**
     * A directory inside one of the workload's own folders at which Docker makes, or made, a nested folder's mount
     * point.
     *
     * @param source   the host directory of the folder it lies in
     * @param relative its path below that folder, without a leading slash
     */
    public record MountPoint(@NonNull String source, @NonNull String relative) {
    }

    /**
     * The nested mount points of a workload's folders, now and as a former container bound them.
     *
     * @param binds  host directory to path inside, as a spec carries them
     * @param former paths inside at which a previous container of the workload's app bound a folder
     * @return each path inside one of the workload's own folders (never a shared folder) that is a mount point now, a
     *         folder bound below another, or was one and is bound no more; held by the deepest folder enclosing it
     */
    public static @NonNull List<MountPoint> mountPointsWithin(@NonNull Map<String, String> binds,
                                                              @NonNull Collection<String> former) {
        Map<String, String> folders = new LinkedHashMap<>();
        Set<String> asked = new LinkedHashSet<>();
        binds.forEach((source, target) -> {
            if (target != null && !target.isBlank()) {
                asked.add(PosixPaths.trimmed(target));
                if (InstanceVolumes.instanceOfHostPath(source) != null) {
                    folders.put(PosixPaths.trimmed(target), source);
                }
            }
        });
        for (String target : former) {
            if (target != null && !target.isBlank()) {
                asked.add(PosixPaths.trimmed(target));
            }
        }
        List<MountPoint> points = new ArrayList<>();
        for (String path : asked) {
            String enclosing = null;
            for (String folder : folders.keySet()) {
                if (path.startsWith(folder + "/") && (enclosing == null || folder.length() > enclosing.length())) {
                    enclosing = folder;
                }
            }
            String relative = enclosing == null ? null : path.substring(enclosing.length() + 1);
            if (relative != null && !List.of(relative.split("/")).contains("..")) {
                points.add(new MountPoint(folders.get(enclosing), relative));
            }
        }
        return points;
    }

    /**
     * Where the container this create replaces had folders bound, beside where the release serving the same app did
     * ({@link InstanceVolumes#formerMountTargets}); a read that fails is logged and gives none, as a mount point that
     * cannot be given never fails the create.
     */
    private @NonNull Set<String> formerTargetsLogged(@NonNull String handle, OwnerLabels.@NonNull Owner owner) {
        Set<String> former = new LinkedHashSet<>();
        try {
            former.addAll(this.boundTargets(handle));
            former.addAll(InstanceVolumes.formerMountTargets(OwnerLabels.instanceIdOf(owner)));
        } catch (IOException | RuntimeException unread) {
            Blast.log("FILES: where the former container of", handle, "bound its folders could not be read -",
                unread.getMessage());
        }
        return former;
    }

    /** @return the paths inside at which the container under {@code handle} binds a host directory; none when absent */
    private @NonNull List<String> boundTargets(@NonNull String handle) throws IOException {
        Map<String, Object> inspect;
        try {
            inspect = this.docker.inspectContainer(handle);
        } catch (DockerClient.ApiException e) {
            if (e.isNotFound()) {
                return List.of();
            }
            throw e;
        }
        List<String> targets = new ArrayList<>();
        if (RawValues.map(inspect.get("HostConfig")).get("Mounts") instanceof List<?> mounts) {
            for (Object each : mounts) {
                if (each instanceof Map<?, ?> mount && "bind".equals(mount.get("Type"))
                        && mount.get("Target") != null) {
                    targets.add(String.valueOf(mount.get("Target")));
                }
            }
        }
        return targets;
    }

    /**
     * {@link #giveMountPoints}; a sibling that cannot run or a script that refuses is logged, and the workload is made
     * as it always was, as a fresh volume's root is (create).
     */
    private void giveMountPointsLogged(@NonNull InstanceSpec spec, OwnerLabels.@NonNull Owner owner,
                                       @NonNull Collection<String> former) {
        try {
            this.giveMountPoints(spec, owner, former);
        } catch (IOException | RuntimeException ungiven) {
            Blast.log("FILES: could not give the nested mount points of", spec.handle(), "to its user -",
                ungiven.getMessage());
        }
    }

    /**
     * Gives each nested mount point of a workload that runs as its own user ({@link #mountPointsWithin}) to that
     * user before its container is made, through a sleeping sibling of its image that binds only the enclosing
     * folders, side by side.
     *
     * AIDEV-NOTE: Docker (runc) makes a missing mount target itself at the container's start: a folder bound below
     * another gets its mount point made in the outer folder as root, 0755 (measured on Daystrom, Docker 29.7.1,
     * 2026-12-16). Hidden under the nested mount while it is bound, it is an empty directory the app cannot write once
     * that folder is taken away (Gobelijn, AP26's removed VO17 at /home/site/data/analysis). Made here first, Docker
     * finds it there and leaves it; a root-owned one left by an earlier container is given (the directory only, never
     * what it holds), so one that is not empty keeps its files and their owners. Nothing is removed: the container it
     * replaces may still run with a folder bound there, and a removal would take that mount from it.
     */
    private void giveMountPoints(@NonNull InstanceSpec spec, OwnerLabels.@NonNull Owner owner,
                                 @NonNull Collection<String> former) throws IOException {
        Integer user = spec.runUser();
        List<MountPoint> points = user == null ? List.of() : mountPointsWithin(spec.binds(), former);
        if (points.isEmpty()) {
            return;
        }
        Map<String, String> reached = new LinkedHashMap<>();
        List<Map<String, Object>> mounts = new ArrayList<>();
        for (MountPoint point : points) {
            if (!reached.containsKey(point.source())) {
                String at = MOUNT_POINT_ROOT + reached.size();
                reached.put(point.source(), at);
                mounts.add(Map.of("Type", "bind", "Source", point.source(), "Target", at));
            }
        }
        String sibling = OneShot.MOUNT_POINTS.beside(spec.handle());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("Image", spec.image());
        body.put("Labels", spec.ownerLabels());
        body.put("User", String.valueOf(user));
        body.put("Entrypoint", List.of("sleep"));
        body.put("Cmd", List.of(String.valueOf(MOUNT_POINT_SECONDS)));
        body.put("HostConfig", new LinkedHashMap<>(Map.of("NetworkMode", "none", "Mounts", mounts)));
        OwnerLabels.removeHelperIfOwnedBy(this.docker, sibling, owner.model(), owner.id());
        try {
            this.docker.createContainer(sibling, body, spec.hardening());
            this.docker.startContainer(sibling);
            for (MountPoint point : points) {
                DockerClient.ExecResult given = this.docker.exec(sibling, List.of("/bin/sh", "-c", MOUNT_POINT_SCRIPT),
                    List.of("HH_MP_ROOT=" + reached.get(point.source()), "HH_MP_PATH=" + point.relative(),
                        "HH_MP_OWNER=" + user + ":" + user), "0", null, FILE_SCRIPT_TIMEOUT_MS);
                if (given.exitCode() != 0) {
                    throw new IOException("the mount point " + point.relative() + " in " + point.source()
                        + " was not given (exit " + given.exitCode() + "): " + given.stderr().trim());
                }
            }
        } finally {
            try {
                OwnerLabels.removeHelperIfOwnedBy(this.docker, sibling, owner.model(), owner.id());
            } catch (IOException | RuntimeException kept) {
                Blast.log("FILES: the mount point sibling", sibling, "stays until the next create -",
                    kept.getMessage());
            }
        }
    }

    /** How long a files sibling lives at most: it ends by itself, so a controller that dies leaves nothing running. */
    static final int FILES_SIBLING_SECONDS = 3600;

    /**
     * The most memory a files sibling may use: it only sleeps while the daemon's archive API and short file scripts
     * reach its volumes, so the workload's own limit (gigabytes for a game) is never its to hold.
     */
    static final long FILES_SIBLING_MEMORY_BYTES = 256L * 1024 * 1024;

    /** One lock per files sibling name, so its check-then-start is never raced by a second request. */
    private static final KeyedLocks<String> FILES_SIBLING_LOCKS = new KeyedLocks<>();

    /**
     * The workload's own handle while it runs with every folder and volume its spec mounts; otherwise its files
     * sibling, started when none runs: the workload's own image and identity (its declared run user, else the image's),
     * its volumes and binds, no network, no port, no environment, the image's entrypoint replaced by a sleep.
     *
     * AIDEV-NOTE: the image and user are the workload's so a directory made and a file written land owned as the
     * workload itself would own them, and so an EMPTY named volume first mounted here is filled from the image as the
     * workload's own first start would fill it (the volume root then belongs to the image's user, which an alpine
     * helper running as root would never give). One sibling per workload, under a name derived from its handle, so
     * every request of an SFTP session reuses it; it sleeps out by itself ({@link #FILES_SIBLING_SECONDS}), an exited
     * one is replaced by the next verb, and {@link #destroy} and a volume restore remove it. An image without a shell
     * or sleep refuses by name through the file scripts, as a running workload without one does.
     *
     * AIDEV-NOTE: a folder declared after the running workload was made is no mount of it (Docker gives a container
     * its mounts at its create only), and its path inside it is the image's own directory, or nothing: a write there
     * would land in the container's layer and be gone at the next deploy, or be refused naming that very folder among
     * the app's (Gobelijn, 2026-12-16). Its folder is there from its declaration on, so such a workload's files are
     * reached through the sibling, made with the spec's mounts, until a deploy remakes the workload with it.
     */
    @Override
    public @NonNull String browsableHandle(@NonNull InstanceSpec spec) throws IOException {
        if (this.status(spec.handle()).state() == ContainerState.RUNNING
                && mountsEvery(this.docker.inspectContainer(spec.handle()), spec)) {
            return spec.handle();
        }
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        if (owner == null) {
            throw new IOException("InstanceSpec '" + spec.handle() + "' carries no valid owner"
                + " labels; an unattributable files container is forbidden by design");
        }
        String sibling = OneShot.FILES.beside(spec.handle());
        // Two requests of one session may both find none: one of them starts it, the other reuses it.
        try (KeyedLocks.Held held = FILES_SIBLING_LOCKS.hold(sibling)) {
            return this.filesSibling(spec, owner, sibling);
        }
    }

    /** The running files sibling, started when none runs; under its lock. */
    private @NonNull String filesSibling(@NonNull InstanceSpec spec, OwnerLabels.@NonNull Owner owner,
                                         @NonNull String sibling) throws IOException {
        Map<String, String> imageVolumes = this.siblingImageVolumes(spec);
        if (this.status(sibling).state() == ContainerState.RUNNING) {
            requireOurs(sibling, spec.ownerLabels(), "reach the files through");
            // A sibling of an image or user the app has since left would write as someone the app no longer is, and
            // one on other volumes at the image's paths (made before the app's remake) writes where it no longer runs.
            Map<String, Object> inspect = this.docker.inspectContainer(sibling);
            Map<String, Object> config = RawValues.map(inspect.get("Config"));
            if (spec.image().equals(config.get("Image"))
                    && (spec.runUser() == null || String.valueOf(spec.runUser()).equals(config.get("User")))
                    && volumeMountsOf(inspect).entrySet().containsAll(imageVolumes.entrySet())
                    && mountsEvery(inspect, spec)) {
                return sibling;
            }
        }
        this.docker.ensureImage(spec.image(), null);
        OwnerLabels.removeHelperIfOwnedBy(this.docker, sibling, owner.model(), owner.id());
        Map<String, Object> containerSpec = buildSpec(spec.asOneShot(List.of(String.valueOf(FILES_SIBLING_SECONDS)),
            Map.of()), null, imageVolumes, Map.of());
        containerSpec.put("Entrypoint", List.of("sleep"));
        @SuppressWarnings("unchecked")
        Map<String, Object> hostConfig = (Map<String, Object>) containerSpec.get("HostConfig");
        hostConfig.put("NetworkMode", "none");
        // A sleep has nothing to probe: the image's own healthcheck would only report the sibling unhealthy.
        containerSpec.put("Healthcheck", Map.of("Test", List.of("NONE")));
        hostConfig.remove("MemoryReservation");
        // A limit of 0 is the daemon's "unlimited", never a smaller one. The workload's own swap (MemorySwap, memory
        // plus swap) is dropped with its cap: the sibling keeps the daemon's default of as much swap as its own cap.
        hostConfig.remove("MemorySwap");
        long memory = hostConfig.get("Memory") instanceof Number limit && limit.longValue() > 0
            ? Math.min(limit.longValue(), FILES_SIBLING_MEMORY_BYTES) : FILES_SIBLING_MEMORY_BYTES;
        hostConfig.put("Memory", memory);
        try {
            this.docker.createContainer(sibling, containerSpec, spec.hardening());
        } catch (ContainerHardening.Refused refused) {
            // The workload itself would be refused the same way; the files of it are then unreachable, not a crash.
            throw new IOException("The files of '" + spec.handle() + "' cannot be reached while it is stopped: "
                + refused.getMessage(), refused);
        }
        this.docker.startContainer(sibling);
        this.adoptEmptyVolumeRoots(sibling, spec);
        this.giveRoots(sibling, spec, imageOwnedRoots(spec, spec.binds().values()), FOLDER_ROOT_SCRIPT);
        return sibling;
    }

    /**
     * @return whether the inspected container was made with every folder and named volume the spec mounts, each at
     *         its path (as its create asked: HostConfig.Mounts)
     */
    private static boolean mountsEvery(@NonNull Map<String, Object> inspect, @NonNull InstanceSpec spec) {
        Set<String> targets = new HashSet<>();
        if (RawValues.map(inspect.get("HostConfig")).get("Mounts") instanceof List<?> mounts) {
            for (Object mount : mounts) {
                if (mount instanceof Map<?, ?> each && each.get("Target") != null) {
                    targets.add(String.valueOf(each.get("Target")));
                }
            }
        }
        List<String> asked = new ArrayList<>(spec.binds().values());
        asked.addAll(spec.volumes().values());
        asked.removeIf(path -> path == null || path.isBlank());
        return targets.containsAll(asked);
    }

    /** Asks the workload's identity of the sibling: "uid gid" as {@code id} reads them there. */
    private static final String IDENTITY_SCRIPT = "echo \"$(id -u) $(id -g)\"";

    /** Exits 0 when the folder at {@code $HH_FM_PATH} holds nothing. */
    private static final String EMPTY_SCRIPT = "[ -z \"$(ls -A \"$HH_FM_PATH\")\" ]";

    /** @return whether the folder at {@code root} holds nothing, asked as the container's root */
    private boolean isEmptyIn(@NonNull String sibling, @NonNull String root) throws IOException {
        return this.docker.exec(sibling, List.of("/bin/sh", "-c", EMPTY_SCRIPT), List.of("HH_FM_PATH=" + root), "0",
            null, FILE_SCRIPT_TIMEOUT_MS).exitCode() == 0;
    }

    /**
     * Empties the folder at {@code root}, asked as the container's root.
     *
     * @throws IOException when the daemon could not empty it
     */
    private void emptyIn(@NonNull String sibling, @NonNull String root) throws IOException {
        DockerClient.ExecResult emptied = this.docker.exec(sibling, List.of("/bin/sh", "-c",
            "find \"$HH_FM_PATH\" -mindepth 1 -delete"), List.of("HH_FM_PATH=" + root), "0", null,
            FILE_SCRIPT_TIMEOUT_MS);
        if (emptied.exitCode() != 0) {
            throw new IOException("Could not empty the folder at '" + root + "': " + emptied.stderr().trim());
        }
    }
    /** The most an image may ship at one volume path to be copied into a folder on its first use. */
    static final long SEED_MAX_BYTES = 4L * 1024 * 1024 * 1024;

    /** Gives the named volume at {@code $HH_FM_PATH} to {@code $HH_FM_OWNER} while it holds nothing. */
    private static final String EMPTY_ROOT_SCRIPT =
        "[ -n \"$(ls -A \"$HH_FM_PATH\")\" ] || chown \"$HH_FM_OWNER\" \"$HH_FM_PATH\"";

    /**
     * Gives the folder at {@code $HH_FM_PATH} itself (never what it holds) to {@code $HH_FM_OWNER} while it holds
     * nothing or still belongs to root, as the host made it.
     */
    private static final String FOLDER_ROOT_SCRIPT = "if [ -z \"$(ls -A \"$HH_FM_PATH\")\" ]"
        + " || [ \"$(stat -c %u \"$HH_FM_PATH\")\" = 0 ]; then chown \"$HH_FM_OWNER\" \"$HH_FM_PATH\"; fi";

    /**
     * Gives the root of every EMPTY named volume to the user the workload runs as, the only change this lane makes
     * as the container's root.
     *
     * AIDEV-NOTE: a named volume a container creates is root-owned whenever the image holds nothing at its mount
     * path (seen in SftpJourneyTest on the test daemon, 2026-11-28: a new volume over an EMPTY image directory owned
     * by uid 1001 came out root-owned), so a non-root game image could neither start on nor be filled
     * through a fresh volume. Only an empty root is given: a volume holding files keeps every owner it has, and
     * this never runs on the host (the sibling's root is the container's, bounded by its hardening).
     */
    private void adoptEmptyVolumeRoots(@NonNull String sibling, @NonNull InstanceSpec spec) throws IOException {
        this.giveRoots(sibling, spec, spec.volumes().values(), EMPTY_ROOT_SCRIPT);
    }

    /**
     * Gives each of {@code roots} to the user the sibling runs as, unless that is root, where {@code script} says.
     *
     * AIDEV-NOTE: a Hohenheim folder ({@link #FOLDER_ROOT_SCRIPT}) is made by the host as root, at its declaration,
     * so an image that runs as its own user (the Velocity proxy, uid 100) could write neither it nor anything put in
     * it before its first deploy (R12 B3: "Could not create directory /data/logs"). Its ROOT goes to that user
     * whenever a container of the app's image mounts it while it still belongs to root, whatever it holds: never
     * recursively, so files put in keep the owners they were written with (the folder's owner, which a write and an
     * unpack land as). An image that runs as root, which chowns its data itself (itzg's), is left as it is.
     */
    private void giveRoots(@NonNull String sibling, @NonNull InstanceSpec spec, @NonNull Collection<String> roots,
                           @NonNull String script) throws IOException {
        if (roots.isEmpty()) {
            return;
        }
        String[] identity = runFileScript(sibling, IDENTITY_SCRIPT, Map.of()).trim().split(" ");
        if (identity.length != 2 || !identity[0].matches("\\d+") || !identity[1].matches("\\d+")) {
            throw new IOException("The user of '" + spec.handle() + "' reads as '" + String.join(" ", identity) + "'");
        }
        if ("0".equals(identity[0])) {
            return;
        }
        for (String root : roots) {
            if (root == null || root.isBlank()) {
                continue;
            }
            DockerClient.ExecResult given = this.docker.exec(sibling, List.of("/bin/sh", "-c", script),
                List.of("HH_FM_PATH=" + root, "HH_FM_OWNER=" + identity[0] + ":" + identity[1]), "0", null,
                FILE_SCRIPT_TIMEOUT_MS);
            if (given.exitCode() != 0) {
                throw new IOException("Could not give the folder at '" + root + "' of '" + spec.handle()
                    + "' to its user: " + given.stderr().trim());
            }
        }
    }

    /** @return the folder roots a files sibling may give to the image's own user: those whose owner none declared */
    private static @NonNull List<String> imageOwnedRoots(@NonNull InstanceSpec spec,
                                                         @NonNull Collection<String> roots) {
        Set<String> declared = InstanceVolumes.mountsWithDeclaredOwner(spec.binds());
        List<String> left = new ArrayList<>();
        for (String root : roots) {
            if (!declared.contains(root)) {
                left.add(root);
            }
        }
        return left;
    }

    /**
     * The first use of folders never filled: each one that is empty, or whose fill began and never completed (emptied
     * first), gets what the workload's image ships at its path, the directory's own owner and mode included, as
     * Docker fills a new named volume; one the image ships nothing at goes to the user the workload runs as. One
     * found holding files with no fill begun is its owner's, answered as filled, and never written into.
     *
     * AIDEV-NOTE: run once per folder, until a deploy filled it whole (its fill is recorded by the caller): a folder
     * its owner emptied later stays empty, and a moved or restored folder never gets the image's files under its
     * carried ones. The image's files are read from a never-started container of the image ({@link OneShot#SEED}),
     * made only when a folder is filled, whose path no folder hides, and written by the daemon through a files sibling
     * started for it, which binds the new folders (one started before they existed would not), then goes.
     */
    @Override
    public @NonNull Set<String> fillFirstUse(@NonNull InstanceSpec spec, @NonNull Collection<String> containerPaths,
                                             @NonNull Collection<String> unfinished, @NonNull FillRecord record)
            throws IOException {
        if (containerPaths.isEmpty()) {
            return Set.of();
        }
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        if (owner == null) {
            throw new IOException("InstanceSpec '" + spec.handle() + "' carries no valid owner labels; an"
                + " unattributable seed container is forbidden by design");
        }
        String sibling = OneShot.FILES.beside(spec.handle());
        String seed = OneShot.SEED.beside(spec.handle());
        try (KeyedLocks.Held held = FILES_SIBLING_LOCKS.hold(sibling)) {
            List<String> begun = new ArrayList<>();
            Set<String> filled = new LinkedHashSet<>();
            String started = null;
            try {
                OwnerLabels.removeHelperIfOwnedBy(this.docker, sibling, owner.model(), owner.id());
                started = this.filesSibling(spec, owner, sibling);
                boolean seeded = false;
                for (String root : containerPaths) {
                    if (unfinished.contains(root)) {
                        // A fill that began and never completed: its leftovers go, and it is filled again.
                        begun.add(root);
                        this.emptyIn(started, root);
                    } else if (this.isEmptyIn(started, root)) {
                        record.began(root);
                        begun.add(root);
                    } else {
                        // Its owner's files, put in before its first deploy: never written over.
                        filled.add(root);
                        continue;
                    }
                    if (!seeded) {
                        this.createSeed(spec, owner, seed);
                        seeded = true;
                    }
                    this.copyImageFiles(seed, started, root);
                    filled.add(root);
                }
                this.giveRoots(started, spec, imageOwnedRoots(spec, containerPaths), FOLDER_ROOT_SCRIPT);
                return filled;
            } catch (IOException | RuntimeException failed) {
                // A folder half filled is emptied where the daemon still can; one that is not stays recorded as begun.
                for (String root : begun) {
                    try {
                        this.emptyIn(Objects.requireNonNull(started), root);
                        record.emptied(root);
                    } catch (IOException | RuntimeException kept) {
                        failed.addSuppressed(kept);
                    }
                }
                throw failed;
            } finally {
                // The seed mounts nothing of the app's: the anonymous volumes it was made with are its own, and go.
                OwnerLabels.removeHelperIfOwnedBy(this.docker, seed, owner.model(), owner.id());
                OwnerLabels.removeHelperIfOwnedBy(this.docker, sibling, owner.model(), owner.id());
            }
        }
    }

    /** Creates a never-started container of the workload's image: owner-labelled, no network, no mount. */
    private void createSeed(@NonNull InstanceSpec spec, OwnerLabels.@NonNull Owner owner, @NonNull String seed)
            throws IOException {
        OwnerLabels.removeHelperIfOwnedBy(this.docker, seed, owner.model(), owner.id());
        this.docker.createContainer(seed, neverStartedBody(spec, List.of()), spec.hardening());
    }

    /**
     * The body of a never-started container of the workload's image: owner-labelled, no network, its sleep never run.
     *
     * @param mounts what it mounts, none for a seed
     */
    private static @NonNull Map<String, Object> neverStartedBody(@NonNull InstanceSpec spec,
                                                                 @NonNull List<Map<String, Object>> mounts) {
        Map<String, Object> hostConfig = new LinkedHashMap<>(Map.of("NetworkMode", "none"));
        if (!mounts.isEmpty()) {
            hostConfig.put("Mounts", mounts);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("Image", spec.image());
        body.put("Labels", spec.ownerLabels());
        body.put("Entrypoint", List.of("sleep"));
        body.put("Cmd", List.of("0"));
        body.put("HostConfig", hostConfig);
        return body;
    }

    /**
     * Copies what the image ships at {@code root} (the directory itself, its owner and mode included) into the
     * sibling's folder there; nothing when the image holds no such path.
     */
    private void copyImageFiles(@NonNull String seed, @NonNull String sibling, @NonNull String root)
            throws IOException {
        Path tar = Files.createTempFile("hohenheim-seed-", ".tar");
        try {
            try {
                this.docker.getArchiveTar(seed, root, tar, SEED_MAX_BYTES);
            } catch (DockerClient.ApiException absent) {
                if (absent.isNotFound()) {
                    return;
                }
                throw absent;
            }
            // Rooted at the path's basename (the daemon's envelope), so it lands at the parent, as a restore does.
            this.docker.putArchiveTar(sibling, PosixPaths.parentOf(root), tar);
        } finally {
            Files.deleteIfExists(tar);
        }
    }

    @Override
    public @NonNull InstallOutcome runInstall(@NonNull InstanceSpec spec,
                                              @NonNull String installImage,
                                              @NonNull String script,
                                              @NonNull Map<String, String> env,
                                              long timeoutMs) throws IOException {
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        if (owner == null) {
            throw new IOException("InstanceSpec '" + spec.handle() + "' carries no valid owner"
                + " labels; an unattributable install container is forbidden by design");
        }
        // The install runs INSIDE the instance's private network: it may need egress
        // (downloading server files is the archetypal install step) but must enjoy the
        // same host/metadata/tenant deny policy as the workload itself -- including the
        // kind's declared egress, so a closed-egress kind gets a closed-egress install.
        String network = WorkloadNetworks.ensure(this.docker, this.policy, spec.handle(),
            spec.ownerLabels(), this.egress);
        this.docker.ensureImage(installImage, null);

        String handle = OneShot.INSTALL.beside(spec.handle());
        // Idempotent resume: a leftover install container WE own is replaced; a
        // same-named foreign container stays a refusal inside removeIfOwnedBy.
        OwnerLabels.removeHelperIfOwnedBy(this.docker, handle, owner.model(), owner.id());

        Map<String, Object> containerSpec = new LinkedHashMap<>();
        containerSpec.put("Image", installImage);
        containerSpec.put("Labels", spec.ownerLabels());
        containerSpec.put("Cmd", List.of("/bin/sh", "-c", script));
        containerSpec.put("NetworkingConfig",
            Map.of("EndpointsConfig", Map.of(network, Map.of())));
        List<String> envList = new ArrayList<>();
        env.forEach((name, value) -> envList.add(name + "=" + value));
        if (!envList.isEmpty()) {
            containerSpec.put("Env", envList);
        }
        Map<String, Object> hostConfig = new LinkedHashMap<>();
        hostConfig.put("NetworkMode", network);
        List<Map<String, Object>> mounts = new ArrayList<>();
        spec.volumes().forEach((volumeName, containerPath) -> {
            if (containerPath == null || containerPath.isBlank()) {
                return;
            }
            mounts.add(Map.of(
                "Type", "volume",
                "Source", volumeName,
                "Target", containerPath,
                "VolumeOptions", Map.of("Labels", spec.ownerLabels())));
        });
        mounts.addAll(imageVolumeMounts(spec, this.siblingImageVolumes(spec)));
        addOwnedBinds(spec, mounts, hostConfig);
        if (!mounts.isEmpty()) {
            hostConfig.put("Mounts", mounts);
        }
        containerSpec.put("HostConfig", hostConfig);

        PreDeploySupport.Outcome outcome = runToCompletion(handle, containerSpec, spec.hardening(), null, timeoutMs,
            100, ignored -> { }, "install", this::endByPoll);
        if (outcome.timedOut()) {
            throw new IOException("Install step for '" + spec.handle()
                + "' exceeded its " + timeoutMs + "ms timeout and was removed");
        }
        return new InstallOutcome(outcome.exitCode(), outcome.outputTail());
    }

    @Override
    public PreDeploySupport.@NonNull Outcome runPreDeploy(@NonNull InstanceSpec spec, @NonNull List<String> argv,
                                                         @NonNull Map<String, String> env, long timeoutMs,
                                                         int tailLines, @NonNull BeforeStart beforeStart)
            throws IOException {
        SpecFeature.requireSupported(spec, FEATURES, "docker");
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        if (owner == null) {
            throw new IOException("InstanceSpec '" + spec.handle() + "' carries no valid owner"
                + " labels; an unattributable pre-deploy container is forbidden by design");
        }
        // The release's own network and posture, exactly as create() derives them for the release itself.
        String network = this.posture == NetworkPosture.PRIVATE
            ? WorkloadNetworks.ensure(this.docker, this.policy, spec.handle(), spec.ownerLabels(), this.egress)
            : null;
        this.docker.ensureImage(spec.image(), null);
        String handle = OneShot.PRE_DEPLOY.beside(spec.handle());
        OwnerLabels.removeHelperIfOwnedBy(this.docker, handle, owner.model(), owner.id());
        return runToCompletion(handle,
            buildSpec(spec.asOneShot(argv, env), network, this.siblingImageVolumes(spec), Map.of()),
            spec.hardening(), spec.limits().processCap(), timeoutMs, tailLines, beforeStart, "pre-deploy",
            this::endByPoll);
    }

    @Override
    public void endPreDeploy(@NonNull InstanceSpec spec) throws IOException {
        OwnerLabels.Owner owner = OwnerLabels.parse(spec.ownerLabels());
        if (owner == null) {
            throw new IOException("InstanceSpec '" + spec.handle() + "' carries no valid owner labels");
        }
        OwnerLabels.removeHelperIfOwnedBy(this.docker, OneShot.PRE_DEPLOY.beside(spec.handle()), owner.model(),
            owner.id());
    }

    /** How the end of a started one-shot is waited for: {@link #endByPoll} or {@link #endByDaemon}. */
    @FunctionalInterface
    private interface EndWait {

        PreDeploySupport.@NonNull Outcome of(@NonNull String handle, long timeoutMs, int tailLines,
                                             @NonNull String what) throws IOException;
    }

    /**
     * THE one create, start, wait, tail and remove of a one-shot sibling.
     *
     * @param cap  its own process cap, null for the server's default
     * @param what the one-shot's name in a refusal ("install", "pre-deploy")
     * @param end  how its end is waited for
     * @return the outcome; timed out when the limit passed while it still ran, its tail read before the removal
     */
    private PreDeploySupport.@NonNull Outcome runToCompletion(@NonNull String handle,
                                                             @NonNull Map<String, Object> containerSpec,
                                                             ContainerHardening.@NonNull Profile hardening,
                                                             ContainerHardening.@Nullable ProcessCap cap,
                                                             long timeoutMs, int tailLines,
                                                             @NonNull BeforeStart beforeStart,
                                                             @NonNull String what, @NonNull EndWait end)
            throws IOException {
        this.docker.createContainer(handle, containerSpec, hardening, cap);
        try {
            beforeStart.run(handle);
            this.docker.startContainer(handle);
            return end.of(handle, timeoutMs, tailLines, what);
        } finally {
            try {
                this.docker.removeHelperContainer(handle);
            } catch (IOException ignored) {
                // A leftover one-shot is re-removed by the next attempt's removeIfOwnedBy and by
                // destroy; never mask the run's real outcome with cleanup noise.
            }
        }
    }

    /** Looks at the one-shot again and again: a person ends an install and a pre-deploy by interrupting the wait. */
    private PreDeploySupport.@NonNull Outcome endByPoll(@NonNull String handle, long timeoutMs, int tailLines,
                                                        @NonNull String what) throws IOException {
        Now.Deadline deadline = Now.deadline(Duration.ofMillis(timeoutMs));
        while (true) {
            PreDeploySupport.Outcome ended = this.endedOneShot(handle, tailLines, what);
            if (ended != null) {
                return ended;
            }
            if (deadline.passed()) {
                return new PreDeploySupport.Outcome(true, -1, tailOf(handle, tailLines, what));
            }
            try {
                Pace.sleep(Duration.ofMillis(ONE_SHOT_POLL_MS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(what + " wait interrupted for '" + handle + "'");
            }
        }
    }

    /**
     * Leaves the wait to the daemon, never a paced poll: a join writes its app's routes inside its transaction, where
     * Pace refuses to wait (as BorgHelper.follow does for a helper nobody watches).
     *
     * @throws IOException when the daemon could not be asked while the one-shot still ran
     */
    private PreDeploySupport.@NonNull Outcome endByDaemon(@NonNull String handle, long timeoutMs, int tailLines,
                                                          @NonNull String what) throws IOException {
        Now.Deadline deadline = Now.deadline(Duration.ofMillis(timeoutMs));
        try {
            int exitCode = this.docker.waitContainer(handle, timeoutMs);
            return new PreDeploySupport.Outcome(false, exitCode, tailOf(handle, tailLines, what));
        } catch (IOException unwaited) {
            PreDeploySupport.Outcome ended = this.endedOneShot(handle, tailLines, what);
            if (ended != null) {
                return ended;
            }
            if (deadline.passed()) {
                return new PreDeploySupport.Outcome(true, -1, tailOf(handle, tailLines, what));
            }
            throw unwaited;
        }
    }

    /** @return the outcome of a one-shot that ended, null while it runs */
    private PreDeploySupport.@Nullable Outcome endedOneShot(@NonNull String handle, int tailLines,
                                                            @NonNull String what) throws IOException {
        Map<String, Object> state = RawValues.map(this.docker.inspectContainer(handle).get("State"));
        return Boolean.TRUE.equals(state.get("Running")) ? null : new PreDeploySupport.Outcome(false,
            RawValues.intOr(state.get("ExitCode"), -1), tailOf(handle, tailLines, what));
    }

    /** The one-shot's last output lines; a note in their place when the daemon cannot give them. */
    private @NonNull String tailOf(@NonNull String handle, int tailLines, @NonNull String what) {
        try {
            return this.docker.containerLogs(handle, true, true, tailLines);
        } catch (IOException unreadable) {
            return "(" + what + " output unreadable: " + unreadable.getMessage() + ")";
        }
    }

    /**
     * Remove these one-shot siblings of a workload, ONLY when the daemon attributes each to the very record the
     * workload's handle names; a same-named foreign container is left alone and logged.
     */
    private void removeBeside(@NonNull String handle, @NonNull OneShot... shots) {
        ControllerScope.Scoped scoped = ControllerScope.parse(handle);
        if (scoped == null || !scoped.isOurs() || !ControllerScope.KIND_INSTANCE.equals(scoped.kind())) {
            return;
        }
        for (OneShot shot : shots) {
            String sibling = shot.beside(handle);
            try {
                Map<String, Object> inspect;
                try {
                    inspect = this.docker.inspectContainer(sibling);
                } catch (DockerClient.ApiException e) {
                    if (e.isNotFound()) {
                        continue;
                    }
                    throw e;
                }
                OwnerLabels.Owner owner = OwnerLabels.parse(inspect.get("Config") instanceof Map<?, ?> config
                    && config.get("Labels") instanceof Map<?, ?> labels ? labels : null);
                if (OwnerLabels.matches(owner, InstanceModel.MODEL_ID, scoped.discriminator())) {
                    this.docker.removeHelperContainer(sibling);
                } else {
                    Blast.log("INSTANCE: left container", sibling, "alone beside", handle,
                        "- it is not attributably ours");
                }
            } catch (IOException unremoved) {
                Blast.log("INSTANCE: could not remove the sibling", sibling, "of", handle, "-",
                    unremoved.getMessage());
            }
        }
    }

    /** The materialized named volume or owner-managed bind behind a container path. */
    private static String requireMaterialized(InstanceSpec spec, String containerPath)
            throws IOException {
        return requireMaterialized(spec, null, containerPath);
    }

    /**
     * The materialized named volume, owner-managed bind or kept image volume behind a container path; a kept image
     * volume only by its own logical name ({@link #keptImageLogical}), so an inventory naming another is refused.
     */
    private static String requireMaterialized(InstanceSpec spec, @Nullable String logical, String containerPath)
            throws IOException {
        for (Map.Entry<String, String> entry : spec.volumes().entrySet()) {
            if (entry.getValue().equals(containerPath)) {
                return entry.getKey();
            }
        }
        for (Map.Entry<String, String> entry : spec.binds().entrySet()) {
            if (entry.getValue().equals(containerPath)) {
                return entry.getKey();
            }
        }
        if (logical != null && logical.equals(keptImageLogical(containerPath))) {
            return keptImageVolumeName(spec.handle(), containerPath);
        }
        throw new IOException("Instance '" + spec.handle() + "' declares no volume mounted at '"
            + containerPath + "'; the snapshot inventory and the instance settings disagree");
    }

    /**
     * Refuses a spec with a pre-allocation-shaped publication that carries no claimed host port, as this driver's create
     * refuses it: the one rule every runtime that publishes ports applies, the tests' fake daemon included.
     *
     * AIDEV-NOTE: a HARD refusal, never a silent fall-back to an ephemeral bind -- an ephemeral public port moves under
     * the DNS rows pointing at it, and an ephemeral UDP port could never be read back (publishedPort is tcp-only). The
     * claim must already exist in the ledger (PortPublications.ensureClaimed); a driver only materializes it.
     *
     * @throws IllegalStateException naming the container and the publication
     */
    public static void requirePublishable(@NonNull InstanceSpec spec) {
        for (PortPublication publication : spec.publications()) {
            if (publication.requiresPreallocation() && publication.preallocatedPort() == null) {
                throw new IllegalStateException("Publication of '" + spec.handle()
                    + "' (" + publication.protocol()
                    + (publication.publicExposure() ? ", public" : ", loopback")
                    + ") requires a pre-allocated host port and none was claimed;"
                    + " refusing to create the container");
            }
        }
    }

    /**
     * The one published (host port, bind address) of the inspect payload, or {null, null}
     * (our specs publish at most one port). The bind address is the DAEMON'S report
     * ({@code HostIp}), which is what the exposure verification asserts against.
     */
    private static @NonNull List<InstanceStatus.PublishedPort> publishedBindings(
            Map<String, Object> inspect) {
        Object ports = inspect.get("NetworkSettings") instanceof Map<?, ?> ns
            ? ns.get("Ports") : null;
        if (!(ports instanceof Map<?, ?> portMap)) {
            return List.of();
        }
        List<InstanceStatus.PublishedPort> published = new ArrayList<>();
        for (Map.Entry<?, ?> entry : portMap.entrySet()) {
            // The key is "<containerPort>/<protocol>" -- the identity that lets a
            // multi-publication spec verify each declaration against ITS OWN binding
            // instead of against whichever one the daemon happened to list first.
            String[] key = String.valueOf(entry.getKey()).split("/", 2);
            if (!(entry.getValue() instanceof List<?> list) || list.isEmpty()
                    || !(list.get(0) instanceof Map<?, ?> binding)
                    || binding.get("HostPort") == null) {
                continue;
            }
            try {
                published.add(new InstanceStatus.PublishedPort(Integer.parseInt(key[0]),
                    key.length > 1 ? key[1] : PortPublication.TCP,
                    Integer.parseInt(binding.get("HostPort").toString()),
                    binding.get("HostIp") != null ? binding.get("HostIp").toString() : null));
            } catch (NumberFormatException notANumber) {
                // A binding we cannot read is not a binding we report: the publication
                // verification then refuses the deploy rather than trusting a guess.
                continue;
            }
        }
        return List.copyOf(published);
    }

    /** @return the mounts of the volumes at the paths the image declares, by name ({@link #keptImageVolumes}) */
    private static @NonNull List<Map<String, Object>> imageVolumeMounts(@NonNull InstanceSpec spec,
                                                                         @NonNull Map<String, String> volumes) {
        List<Map<String, Object>> mounts = new ArrayList<>();
        volumes.forEach((volumeName, containerPath) -> mounts.add(Map.of(
            "Type", "volume",
            "Source", volumeName,
            "Target", containerPath,
            "VolumeOptions", Map.of("Labels", spec.ownerLabels()))));
        return mounts;
    }

    /**
     * The spec with a host port of this machine named for each publication that leaves it to the daemon, so the
     * container binds the same one at every start; one on another machine, or without a free number, stays left to it.
     *
     * AIDEV-NOTE: found 2026-12-30 on Gobelijn: a container made with {@code "HostPort":""} got another port at every
     * start, so the first start after its making found it made otherwise than its recorded port and made it anew
     * (InstanceService.startsOtherwise): after a power cut PostgreSQL recovered in a container of four seconds old.
     * Only the kernel of this machine can be asked for a free one.
     */
    private @NonNull InstanceSpec numbered(@NonNull InstanceSpec spec) {
        Row server = this.serverName == null ? null : Models.get(HostModel.class).findByName(this.serverName);
        if (server == null || !HostMode.LOCAL.declaredBy(server)) {
            return spec;
        }
        List<PortPublication> publications = new ArrayList<>();
        for (PortPublication publication : spec.publications()) {
            publications.add(publication.preallocatedPort() != null || publication.portCount() != 1 ? publication
                : numbered(publication, server.get(HostModel.ID)));
        }
        return spec.withPreallocatedPorts(publications);
    }

    /** How many free numbers are asked for before one that no stopped app of this server holds is given up on. */
    private static final int NUMBERS_ASKED = 20;

    private static @NonNull PortPublication numbered(@NonNull PortPublication publication, int serverId) {
        for (int asked = 0; asked < NUMBERS_ASKED; asked++) {
            Integer port = PortProbe.free(publication.hostBindAddress(), publication.protocol());
            if (port != null && PortLedger.conflictingHolder(serverId, publication.ledgerBindAddress(), port,
                    publication.protocol()) == null) {
                return publication.withPreallocatedPort(port);
            }
        }
        return publication;
    }

    /**
     * What a Zenit app has to know of the proxy in front of it, given to every container the proxy can reach, as only
     * its create knows it: the proxy's requests come from the server's own address on the container's network
     * ({@code network.trusted_proxies}), and the proxy takes out what it asks to be told ({@link ProxyTelling}).
     *
     * AIDEV-NOTE: never part of the spec: each release has a network of its own, so the address changes with every
     * create, and a spec holding it would read as changed each time. A value the app sets itself stands.
     */
    private @NonNull Map<String, String> proxyFacts(@NonNull InstanceSpec spec, @Nullable String network)
            throws IOException {
        NetworkCard main = NetworkCard.mainOf(spec.networkCards());
        if (main == null && (network == null || spec.publications().stream()
                .noneMatch(port -> PortPublication.TCP.equals(port.protocol())))) {
            return Map.of();
        }
        String gateway = main != null ? main.gateway()
            : WorkloadNetwork.fromInspect(this.docker.inspectNetwork(network)).ipv4Gateway();
        return Map.of(TRUSTED_PROXIES_VARIABLE, TrustedProxies.DEFAULT_TOKENS + "," + gateway,
            TELL_PROXY_VARIABLE, "true");
    }

    private static final String TRUSTED_PROXIES_VARIABLE = EnvSettingsSource.variableFor(
        ServerZenitRuntime.ENV_PREFIX, ServerSettings.Network.TRUSTED_PROXIES);
    private static final String TELL_PROXY_VARIABLE = EnvSettingsSource.variableFor(
        ServerZenitRuntime.ENV_PREFIX, ServerSettings.SecurityEvents.TELL_PROXY);

    /**
     * @param keptImageVolumes the volumes at the paths the image declares, by name ({@link #imageVolumeMounts})
     * @param proxyFacts       {@link #proxyFacts}
     */
    private static Map<String, Object> buildSpec(InstanceSpec spec, String network,
                                                 Map<String, String> keptImageVolumes,
                                                 Map<String, String> proxyFacts) {
        Map<String, Object> containerSpec = new LinkedHashMap<>();
        containerSpec.put("Image", spec.image());
        containerSpec.put("Labels", spec.ownerLabels());
        // Console stdin: game servers take commands on stdin, and attach stdin is
        // silently DISCARDED unless the container was created with OpenStdin. StdinOnce
        // stays false so console reconnects never half-close the workload's stdin.
        containerSpec.put("OpenStdin", true);
        containerSpec.put("StdinOnce", false);
        // A DECLARED pseudo-terminal (ConsoleKind.TTY): the primary process sees a real
        // terminal on its stdio, so a TUI renders and keystrokes echo. The attach stream
        // is then raw, which openConsole reads back off the same Config.Tty fact.
        if (spec.tty()) {
            containerSpec.put("Tty", true);
        }
        // AIDEV-NOTE: attached in the CREATE body, never with a connect call afterwards.
        // A post-hoc connect leaves the container on the DEFAULT BRIDGE for the interval in
        // between -- a real window of unisolated tenant runtime, next to every other
        // tenant's container. Post-hoc connect is only acceptable for adding a SECOND
        // network to an already-isolated container. A null network is the SHARED_BRIDGE
        // posture: the default bridge IS the declaration, so nothing is attached here.
        NetworkCard main = NetworkCard.mainOf(spec.networkCards());
        if (main != null) {
            // Its connection is a network of one's own: that network is its first, at its fixed address under its
            // names there (so the network's Docker apps find it by name), and its names are asked of the network's
            // own address (Docker's resolver would ask the machine's).
            Map<String, Object> endpoint = new LinkedHashMap<>();
            endpoint.put("IPAMConfig", Map.of("IPv4Address", main.address()));
            if (!main.ownNames().isEmpty()) {
                endpoint.put("Aliases", main.ownNames());
            }
            containerSpec.put("NetworkingConfig", Map.of("EndpointsConfig", Map.of(main.dockerNetwork(), endpoint)));
        } else if (network != null) {
            containerSpec.put("NetworkingConfig",
                Map.of("EndpointsConfig", Map.of(network, Map.of())));
        }
        if (spec.entrypoint() != null && !spec.entrypoint().isEmpty()) {
            containerSpec.put("Entrypoint", spec.entrypoint());
        }
        if (spec.command() != null && !spec.command().isEmpty()) {
            containerSpec.put("Cmd", spec.command());
        }
        if (spec.workdir() != null) {
            containerSpec.put("WorkingDir", spec.workdir());
        }
        // The DECLARED identity, as a bare number. Docker resolves a numeric User with no
        // /etc/passwd entry, which is the whole point: a workspace's uid exists on the host
        // only as the owner of its volume directory, never as an account.
        if (spec.runUser() != null) {
            containerSpec.put("User", String.valueOf(spec.runUser()));
        }
        List<String> env = environmentOf(spec);
        proxyFacts.forEach((name, value) -> {
            if (!spec.env().containsKey(name)) {
                env.add(name + "=" + value);
            }
        });
        if (!env.isEmpty()) {
            containerSpec.put("Env", env);
        }

        Map<String, Object> hostConfig = new LinkedHashMap<>();
        if (main != null) {
            hostConfig.put("NetworkMode", main.dockerNetwork());
            hostConfig.put("Dns", List.of(main.gateway()));
        } else if (network != null) {
            hostConfig.put("NetworkMode", network);
        }
        Map<String, Object> exposed = new LinkedHashMap<>();
        Map<String, Object> bindings = new LinkedHashMap<>();
        requirePublishable(spec);
        for (PortPublication publication : spec.publications()) {
            // A run is one binding per port to the daemon, the same number outside and inside.
            for (int offset = 0; offset < publication.portCount(); offset++) {
                String portKey = (publication.containerPort() + offset) + "/" + publication.protocol();
                String hostPort = publication.preallocatedPort() != null
                    ? String.valueOf(publication.preallocatedPort() + offset) : "";
                exposed.put(portKey, Map.of());
                bindings.put(portKey, List.of(Map.of("HostIp", publication.hostBindAddress(),
                    "HostPort", hostPort)));
            }
        }
        if (!exposed.isEmpty()) {
            containerSpec.put("ExposedPorts", exposed);
            hostConfig.put("PortBindings", bindings);
        }

        if (spec.healthCheck() != null) {
            HealthCheck health = spec.healthCheck();
            containerSpec.put("Healthcheck", Map.of(
                "Test", List.of("CMD-SHELL", health.command()),
                "Interval", health.intervalNanos(),
                "Timeout", health.timeoutNanos(),
                "Retries", health.retries(),
                "StartPeriod", health.startPeriodNanos()));
        }

        // Named volumes carry the owner labels via VolumeOptions at BIRTH -- Docker never
        // relabels an existing volume, so this is the only chance the labels get.
        List<Map<String, Object>> mounts = new ArrayList<>();
        spec.volumes().forEach((volumeName, containerPath) -> {
            if (containerPath == null || containerPath.isBlank()) {
                return;
            }
            mounts.add(Map.of(
                "Type", "volume",
                "Source", volumeName,
                "Target", containerPath,
                "VolumeOptions", Map.of("Labels", spec.ownerLabels())));
        });
        mounts.addAll(imageVolumeMounts(spec, keptImageVolumes));
        addOwnedBinds(spec, mounts, hostConfig);
        // DECLARED discardable storage: RAM-backed, size-capped, gone with the container.
        // There is no daemon-side object to attribute and none is needed, which is
        // exactly why a tmpfs mount can never be orphaned the way a named volume can.
        spec.tmpfs().forEach((containerPath, sizeBytes) -> {
            if (containerPath == null || containerPath.isBlank() || sizeBytes == null) {
                return;
            }
            mounts.add(Map.of(
                "Type", "tmpfs",
                "Target", containerPath,
                "TmpfsOptions", Map.of("SizeBytes", sizeBytes)));
        });
        if (!mounts.isEmpty()) {
            hostConfig.put("Mounts", mounts);
        }
        // A device of the server given to the app (a device file, a shared graphics card's own files) is made into the
        // container at its create: Docker gives a container its devices then and never after.
        if (!spec.deviceFiles().isEmpty()) {
            List<Map<String, Object>> devices = new ArrayList<>();
            for (String path : spec.deviceFiles()) {
                devices.add(ContainerHardening.deviceEntry(path));
            }
            hostConfig.put("Devices", devices);
        }
        spec.limits().applyTo(hostConfig);
        containerSpec.put("HostConfig", hostConfig);
        return containerSpec;
    }

    /**
     * Adds the spec's Hohenheim-owned host directories as bind mounts, and as extra groups the groups of the shared
     * folders its app writes in ({@link #ownedBinds}) and of the device files it is given ({@link #deviceGroups}).
     */
    private static void addOwnedBinds(@NonNull InstanceSpec spec, @NonNull List<Map<String, Object>> mounts,
                                      @NonNull Map<String, Object> hostConfig) {
        OwnedBinds owned = ownedBinds(spec);
        for (OwnedBinds.Bind bind : owned.binds()) {
            Map<String, Object> mount = new LinkedHashMap<>();
            mount.put("Type", "bind");
            mount.put("Source", bind.source());
            mount.put("Target", bind.target());
            if (bind.readOnly()) {
                mount.put("ReadOnly", true);
            }
            mounts.add(mount);
        }
        Set<String> groups = new LinkedHashSet<>(owned.groups());
        groups.addAll(deviceGroups(spec));
        if (!groups.isEmpty()) {
            hostConfig.put("GroupAdd", List.copyOf(groups));
        }
    }

    /**
     * The server's groups owning the device files a create of this spec is given, by number as {@code GroupAdd} spells
     * them: a program running as its own user opens a card's render node, and its compute door, through them.
     *
     * AIDEV-NOTE: Docker makes each device file in the container with the server's owner, group and mode, so the
     * group a container must run in is the server's NUMBER, read on the server (HostDevices.Node), never a name the
     * image may number otherwise. A file the server's read names no group of adds none.
     */
    public static @NonNull Set<String> deviceGroups(@NonNull InstanceSpec spec) {
        Integer instanceId = OwnerLabels.instanceIdOf(OwnerLabels.parse(spec.ownerLabels()));
        if (instanceId == null || spec.deviceFiles().isEmpty()) {
            return Set.of();
        }
        Set<String> groups = new LinkedHashSet<>();
        InstanceDevices.deviceGroupsOf(instanceId).forEach(group -> groups.add(String.valueOf(group)));
        return groups;
    }

    /**
     * The host directories a create binds into a spec's container and the extra groups it runs in, compared as sets.
     *
     * @param binds  each bind: its host path, its path inside, and whether it is read only
     * @param groups the extra groups, as the daemon's {@code GroupAdd} spells them
     */
    public record OwnedBinds(@NonNull Set<Bind> binds, @NonNull Set<String> groups) {

        /** One host directory bound into the container. */
        public record Bind(@NonNull String source, @NonNull String target, boolean readOnly) {
        }
    }

    /**
     * What a create of this spec binds and adds, the ONE derivation the create body and {@link #createdWithBinds} read.
     *
     * AIDEV-NOTE: a bind of a path under a storage area, which ContainerHardening confines; no VolumeOptions, since
     * the directory is the controller's and outlives every container that mounts it. Whether a mount is read only
     * and which groups the workload runs in are read off the app's shared-folder use rows (never the spec), once for
     * every bind, and the funnel checks both against the same rows.
     */
    public static @NonNull OwnedBinds ownedBinds(@NonNull InstanceSpec spec) {
        Integer instanceId = OwnerLabels.instanceIdOf(OwnerLabels.parse(spec.ownerLabels()));
        List<SharedFolders.Mount> shared = instanceId == null || spec.binds().isEmpty() ? List.of()
            : SharedFolders.mountsOf(instanceId);
        Set<OwnedBinds.Bind> binds = new LinkedHashSet<>();
        spec.binds().forEach((hostPath, containerPath) -> {
            if (containerPath != null && !containerPath.isBlank()) {
                binds.add(new OwnedBinds.Bind(hostPath, containerPath, InstanceVolumes.readOnlyMount(hostPath, shared)));
            }
        });
        Set<String> groups = new LinkedHashSet<>();
        for (Integer group : SharedFolders.writerGroupsAmong(shared)) {
            groups.add(String.valueOf(group));
        }
        return new OwnedBinds(Collections.unmodifiableSet(binds), Collections.unmodifiableSet(groups));
    }

    /**
     * The container's {@code HostConfig.Mounts} of type bind and its {@code GroupAdd}, against the spec's; the groups
     * of the device files it was made with and is given now are the devices' ({@link #createdWithDevices}).
     */
    @Override
    public boolean createdWithBinds(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> inspect = this.docker.inspectContainer(spec.handle());
        Map<?, ?> hostConfig = inspect.get("HostConfig") instanceof Map<?, ?> map ? map : Map.of();
        Set<OwnedBinds.Bind> binds = new LinkedHashSet<>();
        if (hostConfig.get("Mounts") instanceof List<?> mounts) {
            for (Object each : mounts) {
                if (each instanceof Map<?, ?> mount && "bind".equals(mount.get("Type"))) {
                    binds.add(new OwnedBinds.Bind(String.valueOf(mount.get("Source")),
                        String.valueOf(mount.get("Target")), Boolean.TRUE.equals(mount.get("ReadOnly"))));
                }
            }
        }
        Set<String> groups = addedGroups(hostConfig);
        OwnedBinds owned = ownedBinds(spec);
        Integer instanceId = OwnerLabels.instanceIdOf(OwnerLabels.parse(spec.ownerLabels()));
        Set<String> devices = new LinkedHashSet<>(deviceGroups(spec));
        if (instanceId != null) {
            InstanceDevices.groupsOfFiles(instanceId, devicePaths(hostConfig))
                .forEach(group -> devices.add(String.valueOf(group)));
        }
        devices.removeAll(owned.groups());
        groups.removeAll(devices);
        return new OwnedBinds(binds, groups).equals(owned);
    }

    /**
     * The device files a container of this spec is given: its rows' own, and the tunnel device where it is made as a
     * network's way out or its way in for the members ({@link GatewayRole}).
     *
     * AIDEV-NOTE: the tunnel is stamped by ContainerHardening and is no device of the spec's. Without it an unchanged
     * app in the role read as changed at every start and was made again, a new device in its VPN each time (measured
     * 2026-12-22).
     */
    public static @NonNull Set<String> givenDevices(@NonNull InstanceSpec spec, boolean inRole) {
        Set<String> given = new LinkedHashSet<>(spec.deviceFiles());
        if (inRole) {
            given.add(GatewayRole.TUNNEL);
        }
        return given;
    }

    /**
     * The container's {@code HostConfig.Devices} and its {@code GroupAdd}, against what a create of the spec is given:
     * a graphics card given, taken back or made to compute since reaches it only when made again. The role's own
     * device is judged with the role ({@link #createdInRole}), so a container holding the role holds it rightly here.
     */
    @Override
    public boolean createdWithDevices(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> inspect = this.docker.inspectContainer(spec.handle());
        Map<?, ?> hostConfig = inspect.get("HostConfig") instanceof Map<?, ?> map ? map : Map.of();
        return devicePaths(hostConfig).equals(givenDevices(spec, GatewayRole.heldBy(hostConfig)))
            && addedGroups(hostConfig).containsAll(deviceGroups(spec));
    }

    /** @return the host paths of a container's {@code HostConfig.Devices} */
    private static @NonNull Set<String> devicePaths(@NonNull Map<?, ?> hostConfig) {
        Set<String> paths = new LinkedHashSet<>();
        if (hostConfig.get("Devices") instanceof List<?> devices) {
            for (Object each : devices) {
                if (each instanceof Map<?, ?> device && device.get("PathOnHost") != null) {
                    paths.add(String.valueOf(device.get("PathOnHost")));
                }
            }
        }
        return paths;
    }

    /** @return a container's {@code HostConfig.GroupAdd} */
    private static @NonNull Set<String> addedGroups(@NonNull Map<?, ?> hostConfig) {
        Set<String> groups = new LinkedHashSet<>();
        if (hostConfig.get("GroupAdd") instanceof List<?> added) {
            added.forEach(group -> groups.add(String.valueOf(group)));
        }
        return groups;
    }

    /** What a create of this spec sets as {@code Env}: the create body and {@link #createdWithEnvironment} read it. */
    private static @NonNull List<String> environmentOf(@NonNull InstanceSpec spec) {
        List<String> env = new ArrayList<>();
        spec.env().forEach((name, value) -> env.add(name + "=" + value));
        // A terminal without a TERM is a terminal every TUI refuses to draw on; the
        // declared environment still wins when it names one.
        if (spec.tty() && !spec.env().containsKey(ConsoleStreamSupport.TERM_VARIABLE)) {
            env.add(ConsoleStreamSupport.TERM_VARIABLE + "=" + ConsoleStreamSupport.TERM_VALUE);
        }
        return env;
    }

    /** The container's {@code Config.Env} against {@link #environmentOf}. */
    @Override
    public boolean createdWithEnvironment(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> inspect = this.docker.inspectContainer(spec.handle());
        return inspect.get("Config") instanceof Map<?, ?> config && config.get("Env") instanceof List<?> env
            ? env.containsAll(environmentOf(spec)) : environmentOf(spec).isEmpty();
    }

    /**
     * The container's {@code HostConfig} limits against those the spec's limits give a create.
     *
     * AIDEV-NOTE: the daemon stores what it made of the body: a cpu limit cut to the host's CPUs
     * (DockerClient.cpusAtHost), and, with no swap declared, as much swap as the memory limit again, or -1 on a kernel
     * that cannot limit swap.
     */
    @Override
    public boolean createdWithLimits(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> inspect = this.docker.inspectContainer(spec.handle());
        Map<?, ?> held = inspect.get("HostConfig") instanceof Map<?, ?> map ? map : Map.of();
        Map<String, Object> given = new LinkedHashMap<>();
        spec.limits().applyTo(given);
        long memory = limitOf(given, "Memory");
        long swap = limitOf(held, "MemorySwap");
        return limitOf(held, "Memory") == memory
            && limitOf(held, "MemoryReservation") == limitOf(given, "MemoryReservation")
            && limitOf(held, "NanoCpus") == this.docker.cpusAtHost(limitOf(given, "NanoCpus"))
            && limitOf(held, "PidsLimit") == ContainerHardening.processesOf(spec.limits().processCap())
            && (given.containsKey("MemorySwap") ? swap == limitOf(given, "MemorySwap")
                : swap <= 0 || swap == 2 * memory);
    }

    /** @return a limit of a {@code HostConfig}, 0 for none */
    private static long limitOf(@NonNull Map<?, ?> hostConfig, @NonNull String key) {
        return hostConfig.get(key) instanceof Number limit ? limit.longValue() : 0;
    }

    /** The networks Docker makes itself, which no one removes. */
    private static final Set<String> DAEMON_NETWORKS = Set.of("bridge", "host", "none");

    /**
     * The container's {@code HostConfig.NetworkMode} against the network a create would make it on, and each network
     * of its {@code NetworkSettings} asked of the daemon by the id it was joined under; its networks of one's own are
     * exactly those it is given a card on, so one it lost, or kept past a leave its create did not see, makes it anew.
     */
    @Override
    public boolean createdOnNetworks(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> inspect = this.docker.inspectContainer(spec.handle());
        NetworkCard main = NetworkCard.mainOf(spec.networkCards());
        String network = main != null ? main.dockerNetwork()
            : this.posture == NetworkPosture.PRIVATE ? WorkloadNetworks.networkName(spec.handle()) : null;
        if (network != null && !(inspect.get("HostConfig") instanceof Map<?, ?> hostConfig
                && network.equals(hostConfig.get("NetworkMode")))) {
            return false;
        }
        if (!(inspect.get("NetworkSettings") instanceof Map<?, ?> settings)
                || !(settings.get("Networks") instanceof Map<?, ?> joined)) {
            return true;
        }
        Set<String> own = joined.keySet().stream().map(String::valueOf)
            .filter(NetworkCard::isOwnDockerNetwork).collect(Collectors.toSet());
        if (!own.equals(spec.networkCards().stream().map(NetworkCard::dockerNetwork).collect(Collectors.toSet()))) {
            return false;
        }
        for (Map.Entry<?, ?> each : joined.entrySet()) {
            // Docker's own networks get another id each time it starts and are found by name, and so is one an endpoint
            // of a container that never ran names no id of.
            if (!DAEMON_NETWORKS.contains(String.valueOf(each.getKey())) && each.getValue() instanceof Map<?, ?> endpoint
                    && endpoint.get("NetworkID") instanceof String id && !id.isBlank()) {
                try {
                    this.docker.inspectNetwork(id);
                } catch (DockerClient.ApiException refused) {
                    if (!refused.isNotFound()) {
                        throw refused;
                    }
                    return false;
                }
            }
        }
        return true;
    }

    /** The container's {@code HostConfig} against what a network's way out is given ({@link GatewayRole}). */
    @Override
    public boolean createdInRole(@NonNull InstanceSpec spec) throws IOException {
        Map<String, Object> inspect = this.docker.inspectContainer(spec.handle());
        Map<?, ?> hostConfig = inspect.get("HostConfig") instanceof Map<?, ?> map ? map : Map.of();
        return GatewayRole.heldBy(hostConfig) == GatewayRole.holds(OwnerLabels.instanceIdOf(
            OwnerLabels.parse(spec.ownerLabels())));
    }

    /**
     * Gives the container a card it joins with, or takes one off, at once, running or stopped; a card that stays has
     * nothing to rewrite, as a container holds no raw socket and no address of its own choosing (ContainerHardening
     * keeps NET_RAW and NET_ADMIN off a member; only a network's way out holds NET_ADMIN, GatewayRole, whose card
     * forwards others' packets, so its own address is the one it is not held to). Its connection is its create's.
     *
     * AIDEV-NOTE: a leaving card's routes are written over BEFORE it goes: a range another network of the app's leads to
     * as well moves there first, and a refusal leaves the app on the network its row still says it is on, its routes put
     * back.
     */
    @Override
    public @NonNull GuestCardOutcome changeCard(@NonNull String handle, @Nullable NetworkCard was,
                                                @Nullable NetworkCard now, @NonNull List<NetworkCard> after)
            throws IOException {
        if (now != null && (was != null || now.takesWayOut())) {
            return GuestCardOutcome.untouched(List.of(now));
        }
        Map<String, Object> container;
        try {
            container = this.docker.inspectContainer(handle);
        } catch (DockerClient.ApiException refused) {
            if (refused.isNotFound()) {
                return GuestCardOutcome.NONE;
            }
            throw refused;
        }
        Map<?, ?> networks = container.get("NetworkSettings") instanceof Map<?, ?> settings
            && settings.get("Networks") instanceof Map<?, ?> held ? held : Map.of();
        if (now != null) {
            boolean joins = !networks.containsKey(now.dockerNetwork());
            if (joins) {
                this.docker.connectContainerAt(now.dockerNetwork(), handle, now.address(), now.ownNames(),
                    now.nameInside());
            }
            if (!now.routes().isEmpty()) {
                try {
                    // A release handed several cards is on the later ones' networks only once they are given too.
                    this.writeRoutes(handle, after.stream().filter(card -> networks.containsKey(card.dockerNetwork())
                        || card.dockerNetwork().equals(now.dockerNetwork())).toList());
                } catch (IOException | RuntimeException unrouted) {
                    if (joins) {
                        // The join is refused, so the container holds no card its rows do not say.
                        this.docker.disconnectContainerFromNetwork(now.dockerNetwork(), handle, true);
                    }
                    throw unrouted;
                }
            }
            return GuestCardOutcome.NONE;
        }
        if (was != null && networks.containsKey(was.dockerNetwork())) {
            if (!was.routes().isEmpty() && after.stream().anyMatch(card -> !card.routes().isEmpty())) {
                this.writeRoutes(handle, after);
            }
            try {
                this.docker.disconnectContainerFromNetwork(was.dockerNetwork(), handle, true);
            } catch (IOException | RuntimeException refused) {
                if (!was.routes().isEmpty()) {
                    List<NetworkCard> held = new ArrayList<>(after);
                    held.add(was);
                    try {
                        this.writeRoutes(handle, held);
                    } catch (IOException | RuntimeException unrouted) {
                        refused.addSuppressed(unrouted);
                    }
                }
                throw refused;
            }
        }
        return GuestCardOutcome.NONE;
    }
}
