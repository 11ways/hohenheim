package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.model.HostMode;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.PortReach;
import be.elevenways.hohenheim.server.ports.PortHolders;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.CreatedBindingSupport;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.runtime.PublicationsLeftDown;
import be.elevenways.hohenheim.server.util.PortProbe;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The control-plane half of instance port publications: the pre-allocation strategy's
 * claim-before-create step, and the after-start verification that the daemon bound what
 * the declaration said (the "reports published while bound to loopback" defect, hunted
 * by name).
 *
 * AIDEV-NOTE: pre-allocation does not remove the TOCTOU, it adds a second window seconds
 * wide with an image pull inside it. Its honesty conditions
 * are exactly two and both live here: the claim is written BEFORE the container is
 * created (so a crash inside the window leaves a row the reconciler can judge, never an
 * unclaimed bound port), and the daemon's OWN binding is read back after start and
 * compared against the claim -- a mismatch stops the workload rather than reporting a
 * deploy that "succeeded" on a bind nothing declared.
 */
public final class PortPublications {

    private PortPublications() {
    }

    /**
     * Ensure the ledger state matches the spec's declared publication, BEFORE the
     * container is created: a pre-allocation-shaped publication gets its host port
     * claimed (reusing the owner's existing reservation when the shape still matches),
     * a record-after publication asks for the number it was last observed on, and
     * reservations the declaration no longer wants are parked for the reconciler.
     *
     * @return the spec to create the container from (carries the claimed host port)
     * @throws Violations naming the conflict or the exhausted window
     */
    static @NonNull InstanceSpec ensureClaimed(InstanceService.@NonNull Resolved resolved,
                                               int instanceId) {
        List<Row> existing = PortLedger.preallocatedClaimsOf(InstanceModel.MODEL_ID, instanceId);
        Set<Integer> consumed = new HashSet<>();
        InstanceSpec claimed = claimAll(resolved, instanceId, existing, consumed, true);
        // Reservations no publication resolved to end OBSERVED, never silently deleted.
        for (Row claim : existing) {
            Integer id = claim.get(PortAllocationModel.ID);
            if (id != null && !consumed.contains(id)) {
                PortLedger.parkClaim(claim);
            }
        }
        return claimed;
    }

    /**
     * What the workload's claims are before a deploy claims its spec's ports ({@link #ensureClaimed}): each claim's
     * status by its id, so a deploy that fails while the former workload still runs gives back exactly what it changed
     * ({@link #undoAttempt}).
     */
    static @NonNull Map<Integer, String> claimsBefore(int instanceId) {
        Map<Integer, String> before = new HashMap<>();
        for (Row claim : PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId)) {
            before.put(claim.get(PortAllocationModel.ID), claim.get(PortAllocationModel.STATUS));
        }
        return before;
    }

    /**
     * Gives back what a failed deploy's claims changed while a workload of the record still runs: each claim on its
     * host the attempt added, or parked out of held, is settled against what that workload publishes
     * ({@link PortLedger#settleObserved}), so a port it serves stays held and one it does not is released; every other
     * claim is left as it was.
     *
     * AIDEV-NOTE: where what it publishes was not read, nothing is observed: an added claim is parked (the reconciler
     * releases it once its port is seen free) and a parked one is held again, as it was before the attempt, because
     * the former workload that held it is the one that still runs.
     *
     * @param before  {@link #claimsBefore}, read before the attempt claimed anything
     * @param running the workload's status, read running
     */
    static void undoAttempt(InstanceService.@NonNull Resolved resolved, int instanceId,
                            @NonNull Map<Integer, String> before, @NonNull InstanceStatus running) {
        Set<String> published = new HashSet<>();
        for (InstanceStatus.PublishedPort port : running.publishedPorts()) {
            published.add(PortLedger.publishedPort(port.hostPort(), port.protocol()));
        }
        for (Row claim : PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId)) {
            Integer id = claim.get(PortAllocationModel.ID);
            boolean added = !before.containsKey(id);
            boolean parked = PortLedger.isReleasing(claim)
                && PortAllocationModel.STATUS_HELD.equals(before.get(id));
            if (!Integer.valueOf(resolved.serverId()).equals(claim.get(PortAllocationModel.HOST_ID))
                    || (!added && !parked)) {
                continue;
            }
            if (running.publishedKnown()) {
                PortLedger.settleObserved(claim, published);
            } else if (added) {
                PortLedger.parkClaim(claim);
            } else {
                claim.set(PortAllocationModel.STATUS, PortAllocationModel.STATUS_HELD);
                Models.get(PortAllocationModel.class).save(claim);
            }
        }
    }

    /**
     * Claims every pre-allocation-shaped publication of a workload on the host {@code there} names, which is not the
     * host its record is on yet (a move's destination), through the deploy's own claim; the record's claims on its own
     * host are left as they are, and a record-after publication asks the destination's kernel for a port.
     *
     * @return the spec to create the destination's container from
     * @throws Violations naming the conflict or the exhausted window, before anything stopped
     */
    static @NonNull InstanceSpec claimedOn(InstanceService.@NonNull Resolved there, int instanceId) {
        return claimAll(there, instanceId, PortLedger.preallocatedClaimsOf(InstanceModel.MODEL_ID, instanceId),
            new HashSet<>(), false);
    }

    /**
     * The spec as its host ports are held now, read from the ledger and never claimed: each pre-allocation-shaped
     * publication carries the port of the claim recorded for it by name, else its declared one; a reader that must not
     * move a claim (the reach sweep) asks this instead of {@link #ensureClaimed}.
     */
    public static @NonNull InstanceSpec heldSpec(InstanceService.@NonNull Resolved resolved, int instanceId) {
        Map<String, Integer> held = new HashMap<>();
        for (Row claim : PortLedger.preallocatedClaimsOf(InstanceModel.MODEL_ID, instanceId)) {
            String name = claim.get(PortAllocationModel.PORT_NAME);
            Integer port = claim.get(PortAllocationModel.PORT);
            if (name != null && port != null && Objects.equals(claim.get(PortAllocationModel.HOST_ID),
                    resolved.serverId())) {
                held.put(name, port);
            }
        }
        List<PortPublication> publications = new ArrayList<>();
        for (PortPublication publication : resolved.spec().publications()) {
            Integer port = publication.name() == null ? null : held.get(publication.name());
            publications.add(port == null ? publication : publication.withPreallocatedPort(port));
        }
        return resolved.spec().withPreallocatedPorts(publications);
    }

    /**
     * The publications of {@code resolved}'s spec in declaration order, each pre-allocation-shaped one claimed on its
     * host (reusing a matching reservation of the owner there, each at most once) and, when {@code remember}, each
     * record-after one asking for the number it was last observed on.
     */
    private static @NonNull InstanceSpec claimAll(InstanceService.@NonNull Resolved resolved, int instanceId,
                                                  @NonNull List<Row> existing, @NonNull Set<Integer> consumed,
                                                  boolean remember) {
        InstanceSpec spec = resolved.spec();
        // The reusable-claim scan matches ONE publication against the owner's existing reservations, so a
        // multi-publication spec resolves them one at a time and each claim is consumed at most once (two
        // publications of the same shape must never both resolve to the same reserved number). Chosen host ports
        // resolve first, as reserve() does, and each port takes back the claim recorded for it by name (mayServe): an
        // open port scanned before them would take the reservation of a port whose number the settings name (found
        // on daystrom 2026-12-06, a port added to a running container swapped the host ports of two ports).
        List<PortPublication> publications = spec.publications();
        Set<String> declared = namesOf(publications);
        PortPublication[] claimed = new PortPublication[publications.size()];
        List<Row> observed = new ArrayList<>(PortLedger.claimsOf(InstanceModel.MODEL_ID, instanceId));
        observed.removeIf(PortLedger::isPreallocated);
        Set<Integer> remembered = new HashSet<>();
        for (boolean chosen : new boolean[] {true, false}) {
            for (int index = 0; index < claimed.length; index++) {
                PortPublication publication = publications.get(index);
                if ((publication.declaredHostPort() != null) != chosen) {
                    continue;
                }
                claimed[index] = publication.requiresPreallocation()
                    ? claimOne(resolved.serverId(), instanceId, publication, existing, consumed, declared)
                    : remember ? remembered(resolved, publication, observed, remembered, declared) : publication;
            }
        }
        return spec.withPreallocatedPorts(List.of(claimed));
    }

    /** @return the names of the published ports {@code publications} were declared as */
    private static @NonNull Set<String> namesOf(@NonNull List<PortPublication> publications) {
        Set<String> names = new HashSet<>();
        for (PortPublication publication : publications) {
            if (publication.name() != null) {
                names.add(publication.name());
            }
        }
        return names;
    }

    /**
     * Whether {@code claim} may serve {@code publication} in this pass of a two-pass match: the first takes only the
     * claim recorded for this very port, the second one recorded for no port the owner still declares.
     *
     * AIDEV-NOTE: found on daystrom 2026-12-06: matched by shape alone, a port added to a running container took the
     * claim of a port beside it, so two ports swapped their host numbers; a claim made before the port name was
     * recorded (null) is matched by its shape as it always was.
     */
    private static boolean mayServe(@NonNull Row claim, @NonNull PortPublication publication, boolean own,
                                    @NonNull Set<String> declared) {
        String recordedFor = claim.get(PortAllocationModel.PORT_NAME);
        return own ? publication.name() != null && publication.name().equals(recordedFor)
            : recordedFor == null || !declared.contains(recordedFor);
    }

    /**
     * A record-after publication asking for the host port its owner was last observed on, so a restart, a backup's
     * stop and start or a redeploy keeps the number; the kernel picks a new one only when that number is gone.
     *
     * AIDEV-NOTE: the observed claim outlives a settled stop (InstanceService.stopNow) for exactly this, and its
     * number lies in the kernel's ephemeral range, so while the workload is down the daemon may hand it to another
     * container: a local host probes it first (only when this record holds no live workload, whose own bind would
     * read as taken), and that other owner's record-after write supersedes the stale row (PortLedger.recordObservedAll).
     * A remote host has the ledger only; a number taken there fails the start loudly and the failure parks the claim.
     */
    private static @NonNull PortPublication remembered(InstanceService.@NonNull Resolved resolved,
                                                       @NonNull PortPublication publication,
                                                       @NonNull List<Row> observed, @NonNull Set<Integer> taken,
                                                       @NonNull Set<String> declared) {
        for (boolean own : new boolean[] {true, false}) {
            for (Row claim : observed) {
                Integer id = claim.get(PortAllocationModel.ID);
                Integer port = claim.get(PortAllocationModel.PORT);
                if (id == null || port == null || taken.contains(id) || PortLedger.isReleasing(claim)
                        || !mayServe(claim, publication, own, declared)
                        || !Objects.equals(claim.get(PortAllocationModel.HOST_ID), resolved.serverId())
                        || !publication.protocol().equals(claim.get(PortAllocationModel.PROTOCOL))
                        || !publication.ledgerBindAddress().equals(claim.get(PortAllocationModel.HOST_IP))) {
                    continue;
                }
                taken.add(id);
                boolean live = InstanceModel.SERVABLE_STATUSES.contains(resolved.row().get(InstanceModel.STATUS));
                if (!live && isLocalHost(resolved.serverId())
                        && !PortProbe.isFree(publication.ledgerBindAddress(), port, publication.protocol())) {
                    Blast.log("PORTS: host port", port, "of instance", resolved.row().get(InstanceModel.ID),
                        "was taken while it was down; the daemon picks a new one");
                    return publication;
                }
                return publication.withPreallocatedPort(port);
            }
        }
        return publication;
    }

    /**
     * Claims the host port of every publication of an instance that has not started yet, on the host it was placed
     * on, through the same claim the deploy makes: an operator-chosen port is refused when another owner holds it, an
     * open one takes the first free port of the window. The deploy's {@link #ensureClaimed} then reuses each claim.
     *
     * @return the publications, each carrying the host port it was given, in the same order
     * @throws Violations naming a taken port's holder, or the exhausted window
     */
    public static @NonNull List<PortPublication> reserve(int instanceId, int serverId,
                                                         @NonNull List<PortPublication> publications) {
        // Chosen ports first: an open port must never take, from the window, a number a later entry chose.
        PortPublication[] claimed = new PortPublication[publications.size()];
        Set<Integer> consumed = new HashSet<>();
        Set<String> declared = namesOf(publications);
        List<Row> existing = PortLedger.preallocatedClaimsOf(InstanceModel.MODEL_ID, instanceId);
        for (boolean chosen : new boolean[] {true, false}) {
            for (int index = 0; index < claimed.length; index++) {
                PortPublication publication = publications.get(index);
                if ((publication.declaredHostPort() != null) == chosen) {
                    claimed[index] = claimOne(serverId, instanceId, publication, existing, consumed, declared);
                }
            }
        }
        return List.of(claimed);
    }

    /**
     * Claims the host port of each of the instance's published ports through {@link #reserve} and writes the numbers
     * into its settings, so its deploys publish exactly those and its game package's asks, its game address and its
     * Overview read them (a declared {@code "127.0.0.1::25565/tcp"} alone names no port anything can ask on).
     *
     * AIDEV-NOTE: THE step that fixes an app's numbers, put-online's and a create from a template's alike; a container
     * part still naming a variable ({@code {{SERVER_PORT}}}) is claimed as it stands, since the claim reads no
     * container port. Found 2026-11-30: an app made from a template never had host ports, so its game state read
     * silent while its server answered on the ports Docker picked.
     *
     * @param ports the ports to publish, in declaration order; a chosen host port is claimed as chosen
     * @return the ports as written, each with its host port
     * @throws Violations naming a taken port's holder, or the exhausted window
     */
    public static @NonNull List<PublishedPort> publish(@NonNull Row instance, @NonNull List<PublishedPort> ports) {
        if (ports.isEmpty()) {
            return List.of();
        }
        int instanceId = instance.get(InstanceModel.ID);
        List<PortPublication> wanted = new ArrayList<>();
        for (PublishedPort port : ports) {
            wanted.add(PortPublication.claimOf(port));
        }
        List<PortPublication> claimed = reserve(instanceId, HostModel.canonicalHostId(instance.get(
            InstanceModel.HOST_ID)), wanted);
        List<PublishedPort> published = new ArrayList<>();
        for (int index = 0; index < ports.size(); index++) {
            published.add(ports.get(index).withHostPort(
                Objects.requireNonNull(claimed.get(index).preallocatedPort(), "a claimed port")));
        }
        Map<String, Object> settings = new LinkedHashMap<>(RawValues.map(instance.get(InstanceModel.SETTINGS)));
        settings.put(PublishedPort.FIELD, PublishedPort.toSettings(published));
        instance.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(instance);
        return published;
    }

    /**
     * The refusal a new instance's chosen public host port meets on this host, asked before anything is created; the
     * claim itself is {@link #reserve}'s and refuses the same way when a rival got there in between.
     *
     * @return the refusal naming the port (and its holder to a reader who may know it), or null when it is free
     */
    public static @Nullable Violations takenRefusal(int serverId, @NonNull PublishedPort port) {
        int first = Objects.requireNonNull(port.hostPort(), "a chosen host port");
        int last = port.lastPort() == null ? first : port.lastPort();
        Row rival = PortLedger.rivalHolder(serverId, "", first, last, port.protocol(), null, null);
        return rival == null ? null : conflictRefusal(last == first ? first : first + "-" + last, rival,
            PortLedger.describeHolder(rival));
    }

    /**
     * Resolve ONE pre-allocation-shaped publication to a held claim; a run of ports is one claim of the whole run. The
     * claim recorded for this port is reused first, then one of the same shape no other declared port holds.
     */
    private static @NonNull PortPublication claimOne(int serverId,
                                                     int instanceId,
                                                     @NonNull PortPublication publication,
                                                     @NonNull List<Row> existing,
                                                     @NonNull Set<Integer> consumed,
                                                     @NonNull Set<String> declared) {
        String bind = publication.ledgerBindAddress();
        String protocol = publication.protocol();
        Row reusable = null;
        for (boolean own : new boolean[] {true, false}) {
            for (Row claim : existing) {
                Integer id = claim.get(PortAllocationModel.ID);
                if (reusable != null || id == null || consumed.contains(id)
                        || !mayServe(claim, publication, own, declared)) {
                    continue;
                }
                Integer port = claim.get(PortAllocationModel.PORT);
                boolean matches = Objects.equals(claim.get(PortAllocationModel.HOST_ID), serverId)
                    && protocol.equals(claim.get(PortAllocationModel.PROTOCOL))
                    && bind.equals(claim.get(PortAllocationModel.HOST_IP))
                    && Objects.equals(claim.get(PortAllocationModel.LAST_PORT), publication.lastPort())
                    && (publication.declaredHostPort() == null
                        || publication.declaredHostPort().equals(port));
                if (matches) {
                    reusable = claim;
                    consumed.add(id);
                }
            }
        }
        if (reusable != null) {
            int port = reusable.get(PortAllocationModel.PORT);
            // Re-claim (replaces the own row, flipping a releasing park back to held).
            claimPreallocated(serverId, bind, port, publication, protocol, instanceId);
            return publication.withPreallocatedPort(port);
        }

        boolean localHost = isLocalHost(serverId);
        if (publication.declaredHostPort() != null) {
            int port = publication.declaredHostPort();
            claimOrRefuse(serverId, bind, port, publication, protocol, instanceId, localHost);
            return publication.withPreallocatedPort(port);
        }

        int first = windowFirst();
        int count = windowCount();
        for (int port = first; port < first + count; port++) {
            if (PortLedger.conflictingHolder(serverId, bind, port, protocol) != null) {
                continue;
            }
            // AIDEV-NOTE: the OS probe runs AFTER the ledger check and only for the LOCAL
            // daemon -- isPortFree binds a LOCAL socket, so probing for a REMOTE host
            // answers a question about the controller. On a
            // remote host the ledger is the only pre-create evidence; a lie is caught by
            // the daemon's own EADDRINUSE at start, which surfaces as a loud deploy
            // refusal, never a silent success.
            if (localHost && !PortProbe.isFree(bind, port, protocol)) {
                continue;
            }
            try {
                PortLedger.claimNamedPort(serverId, bind, port, port, protocol, InstanceModel.MODEL_ID, instanceId,
                    publication.name());
            } catch (PortLedger.PortConflict lost) {
                continue;   // a rival writer took it between the read and the insert
            }
            return publication.withPreallocatedPort(port);
        }
        throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("port_window_exhausted")
            .withArg("first", first)
            .withArg("count", count));
    }

    /**
     * How long a start waits for a host port it claimed while the daemon still holds it for the container this start
     * replaces: a container that just exited lets go of its published port only once its daemon finished tearing its
     * endpoint down, which can come after the daemon reported the exit.
     */
    static final Duration RELEASE_BUDGET = Duration.ofSeconds(20);

    /** The waits between starts while that port is still held. */
    private static final Backoff RELEASE_PACE = Backoff.exponential(Duration.ofMillis(250), 2, Duration.ofSeconds(2));

    /**
     * Starts the workload's container, starting it again, bounded by {@link #RELEASE_BUDGET}, while the daemon refuses
     * because a host port the spec claimed is still bound; any other refusal, and one still standing when the budget is
     * spent, is thrown as it came.
     *
     * AIDEV-NOTE: found on Feeny 2026-12-05: a crash restart asked for the port its dead container was last observed
     * on, the daemon answered "address already in use" one second after the exit, and the app stayed down for 19 hours;
     * an operator's start a moment later bound the same port at once. A spec whose host ports the daemon picks has no
     * port of its own to wait for, and a thread holding a transaction never waits (Pace refuses it): both refuse at
     * once, as before.
     *
     * @throws IOException the daemon's last refusal of the start
     */
    static void startOnClaims(@NonNull InstanceRuntime runtime, @NonNull String handle, @NonNull InstanceSpec spec)
            throws IOException {
        boolean claims = spec.publications().stream().anyMatch(publication -> publication.preallocatedPort() != null);
        Retry.Attempt<Void, IOException> start = () -> {
            runtime.start(handle);
            return null;
        };
        Retry.of(RELEASE_PACE, Integer.MAX_VALUE).within(RELEASE_BUDGET)
            .judgedBy(failure -> claims && Pace.heldClaim() == null
                && DeployFailure.of(failure) == DeployFailure.PORT_TAKEN ? Retry.Verdict.AGAIN : Retry.Verdict.FINAL)
            .run(new Retry.Observer() {
                private boolean said;

                @Override
                public void retrying(int attempt, @NonNull Duration wait) {
                    if (!this.said) {
                        this.said = true;
                        Blast.log("PORTS: a host port of", handle, "is still held by the container it replaces;"
                            + " starting it again for up to " + RELEASE_BUDGET.toSeconds()
                            + "s while the daemon lets go");
                    }
                }
            }, start);
    }

    /**
     * Whether the container a start would run again publishes every claimed publication of {@code spec} on its claimed
     * host port and declared bind, by its own configuration: a start binds that configuration, never a claim made since.
     *
     * AIDEV-NOTE: a container made with {@code "HostPort":""} (on another machine, or here before 2026-12-30) has the port
     * the daemon then picked recorded as its claim (R16 B1). Started again it binds whatever is free, and the
     * verification after start stopped it at every reboot, crash and restart. Asked before the start, so such a
     * container is made again on its claim
     * instead. A driver that cannot read the configuration is answered true: the verification after start judges it.
     *
     * @throws IOException when the daemon cannot read the container
     */
    static boolean holdsClaims(@NonNull InstanceRuntime runtime, @NonNull InstanceSpec spec) throws IOException {
        if (!(runtime instanceof CreatedBindingSupport support)) {
            return true;
        }
        List<InstanceStatus.PublishedPort> created = support.createdBindings(spec.handle());
        for (PortPublication publication : spec.publications()) {
            if (publication.preallocatedPort() == null) {
                continue;
            }
            // Every port of a run is its own binding to the daemon, at the same offset outside and inside.
            for (int offset = 0; offset < publication.portCount(); offset++) {
                InstanceStatus.PublishedPort binding = null;
                for (InstanceStatus.PublishedPort candidate : created) {
                    if (candidate.containerPort() == publication.containerPort() + offset
                            && candidate.protocol().equals(publication.protocol())) {
                        binding = candidate;
                    }
                }
                if (binding == null || binding.hostPort() != publication.preallocatedPort() + offset
                        || !bindMatches(publication, binding.bind())) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Assert the DAEMON's binding matches the declaration, off its own inspect report:
     * the declared exposure's bind address, and (pre-allocated) the claimed number. A
     * mismatch STOPS the workload -- a loopback-declared workload publicly bound must
     * not keep serving -- and throws.
     *
     * @throws PublicationMismatch naming exactly what the daemon bound versus what was declared
     */
    static void verifyPublished(InstanceService.@NonNull Resolved resolved,
                                @NonNull InstanceSpec spec, @NonNull InstanceStatus status)
            throws IOException {
        // EVERY declared publication is verified, not just the first: a spec that binds
        // two ports and gets one is a half-published workload reporting success.
        for (PortPublication publication : spec.publications()) {
            verifyOne(resolved, spec, status, publication);
        }
    }

    private static void verifyOne(InstanceService.@NonNull Resolved resolved,
                                  @NonNull InstanceSpec spec, @NonNull InstanceStatus status,
                                  @NonNull PortPublication publication) throws IOException {
        String failure = null;
        if (publication.lastPort() != null) {
            failure = runFailure(status, publication);
        } else {
            // A single-publication spec reads the FIRST binding, exactly as before: a status
            // synthesized without container-port identity (fakes, reused releases) has none to
            // match on, and demanding one would refuse deploys that used to work.
            InstanceStatus.PublishedPort observed = spec.publications().size() == 1
                ? (status.publishedPorts().isEmpty() ? null : status.publishedPorts().get(0))
                : status.publishedFor(publication.containerPort(), publication.protocol());
            failure = !status.publishedKnown() ? "the daemon's published ports could not be read"
                : observed == null ? "the daemon reports NO published host port"
                : bindingFailure(publication, observed, publication.preallocatedPort());
        }
        if (failure == null) {
            return;
        }
        try {
            resolved.runtime().stop(spec.handle(), 5);
        } catch (IOException ignored) {
            // the refusal below is the outcome; a still-running mis-bound container is
            // exactly what the thrown message tells the operator to go look at
        }
        throw new PublicationMismatch("Publication of '" + spec.handle() + "' ("
            + publication.containerPort() + "/" + publication.protocol() + ") failed"
            + " verification: " + failure + ". The workload was stopped.");
    }

    /** The daemon bound a workload other than its declaration said, and the workload was stopped for it. */
    public static final class PublicationMismatch extends IOException {

        PublicationMismatch(@NonNull String message) {
            super(message);
        }
    }

    /**
     * Brings a live workload's saved published ports, and its ceilings with them, to its daemon in place: its new ports
     * claimed and who may reach them written first, its daemon's publication verified after; then, refused or not, its
     * claims on its host are settled to what the daemon publishes ({@link PortLedger#settleToPublished}).
     *
     * AIDEV-NOTE: the one rule for proxies a refused write left down (PublicationsLeftDown): they count as not
     * forwarding in this settle, whether or not the driver's removal of them from the definition was written, so
     * their claims are released here. Nothing re-holds them later: the releasing sweep judges only releasing claims,
     * and the next write of the definition replaces every managed proxy.
     *
     * @throws PublicationMismatch when the verification stopped the workload (its claims are its failed deploy's)
     * @throws IOException         the daemon's refusal, the workload running on with what it still publishes
     */
    static void updateInPlace(InstanceService.@NonNull Resolved resolved, int instanceId) throws IOException {
        // With its cards on networks of one's own: the driver leaves the address of the one that is its connection.
        InstanceSpec spec = ensureClaimed(resolved, instanceId)
            .withNetworkCards(OwnNetworks.cardsHeldBy(instanceId));
        InstanceStatus after;
        try {
            PortReach.apply(resolved, instanceId, spec);
            resolved.runtime().updatePublications(spec);
            resolved.runtime().updateCeilings(spec);
            after = resolved.runtime().status(spec.handle());
            verifyPublished(resolved, spec, after);
        } catch (PublicationMismatch stopped) {
            throw stopped;
        } catch (PublicationsLeftDown leftDown) {
            settleToPublished(resolved, instanceId, resolved.runtime().status(spec.handle()), leftDown.down());
            throw leftDown;
        } catch (IOException refused) {
            settleToPublished(resolved, instanceId, resolved.runtime().status(spec.handle()), List.of());
            throw refused;
        }
        settleToPublished(resolved, instanceId, after, List.of());
    }

    /**
     * Settles the workload's claims on its host to the ports its daemon reports while it runs, less those it left
     * down; a status that is not running, or whose published ports could not be read, leaves them as they are and the
     * next observation settles them.
     */
    private static void settleToPublished(InstanceService.@NonNull Resolved resolved, int instanceId,
                                          @NonNull InstanceStatus status,
                                          @NonNull List<InstanceStatus.PublishedPort> leftDown) {
        if (!status.running() || !status.publishedKnown()) {
            return;
        }
        Set<String> published = new HashSet<>();
        for (InstanceStatus.PublishedPort port : status.publishedPorts()) {
            published.add(PortLedger.publishedPort(port.hostPort(), port.protocol()));
        }
        for (InstanceStatus.PublishedPort port : leftDown) {
            published.remove(PortLedger.publishedPort(port.hostPort(), port.protocol()));
        }
        PortLedger.settleToPublished(InstanceModel.MODEL_ID, instanceId, resolved.serverId(), published);
    }

    /** @return what is wrong with one observed binding, null when it is the declared one */
    private static @Nullable String bindingFailure(@NonNull PortPublication publication,
                                                   InstanceStatus.@NonNull PublishedPort observed,
                                                   @Nullable Integer claimed) {
        if (claimed != null && claimed != observed.hostPort()) {
            return "the daemon bound host port " + observed.hostPort() + " instead of the pre-allocated " + claimed;
        }
        if (!bindMatches(publication, observed.bind())) {
            return "the daemon bound address '" + observed.bind() + "' instead of the declared "
                + (publication.publicExposure() ? "public (0.0.0.0)" : "loopback (127.0.0.1)") + " exposure";
        }
        return null;
    }

    /** @return what is wrong with a run's bindings, the first port found wrong, null when every port is bound */
    private static @Nullable String runFailure(@NonNull InstanceStatus status, @NonNull PortPublication run) {
        int first = run.preallocatedPort() == null ? run.containerPort() : run.preallocatedPort();
        for (int offset = 0; offset < run.portCount(); offset++) {
            InstanceStatus.PublishedPort observed = status.publishedFor(run.containerPort() + offset, run.protocol());
            String failure = observed == null
                ? "the daemon reports NO published host port for " + (run.containerPort() + offset)
                : bindingFailure(run, observed, first + offset);
            if (failure != null) {
                return failure;
            }
        }
        return null;
    }

    private static boolean bindMatches(@NonNull PortPublication publication,
                                       @Nullable String reported) {
        if (reported == null) {
            return false;
        }
        if (publication.publicExposure()) {
            return "0.0.0.0".equals(reported) || "::".equals(reported) || reported.isEmpty();
        }
        return "127.0.0.1".equals(reported);
    }

    // ORDER (the ledger doctrine): ledger first (a held claim gives the NAMED
    // refusal), OS probe second (sees consumers no ledger contains), claim last (the
    // unique key backstops the read-claim race with the same named refusal).
    private static void claimOrRefuse(int serverId, @NonNull String bind, int port,
                                      @NonNull PortPublication publication, @NonNull String protocol,
                                      int instanceId, boolean localHost) {
        int last = port + publication.portCount() - 1;
        Object named = last == port ? port : port + "-" + last;
        // The RIVAL is asked for by owner, never read off the first overlapping row: the
        // instance's own row can come back first while a rival's overlapping row survives.
        Row rival = PortLedger.rivalHolder(serverId, bind, port, last, protocol,
            InstanceModel.MODEL_ID, instanceId);
        if (rival != null) {
            throw conflictRefusal(named, rival, PortLedger.describeHolder(rival));
        }
        if (localHost) {
            for (int each = port; each <= last; each++) {
                boolean reclaimingOwnRow = PortLedger.conflictingHolder(serverId, bind, each, protocol) != null;
                if (!reclaimingOwnRow && !PortProbe.isFree(bind, each, protocol)) {
                    throw Violations.ofField("settings.host_port", each,
                        HohenheimMicrocopy.VIOLATIONS.of("port_bound_on_host").withArg("port", each));
                }
            }
        }
        try {
            claimPreallocated(serverId, bind, port, publication, protocol, instanceId);
        } catch (PortLedger.PortConflict conflict) {
            throw conflictRefusal(named, conflict.getHolderClaim(), conflict.getHolder());
        }
    }

    /** The pre-allocated claim of a publication starting at {@code port}: one row for one port or a whole run. */
    private static void claimPreallocated(int serverId, @NonNull String bind, int port,
                                          @NonNull PortPublication publication, @NonNull String protocol,
                                          int instanceId) {
        PortLedger.claimNamedPort(serverId, bind, port, port + publication.portCount() - 1, protocol,
            InstanceModel.MODEL_ID, instanceId, publication.name());
    }

    /**
     * The refusal of a port another owner holds, naming that owner only to a caller who may read it
     * ({@link PortHolders#describedTo}); the full diagnostic goes to the log otherwise.
     *
     * @param port the port, or a run's {@code first-last}
     */
    private static Violations conflictRefusal(@NonNull Object port, @Nullable Row holderClaim,
                                              @NonNull String diagnostic) {
        return conflictRefusal("settings.host_port", port, holderClaim, diagnostic);
    }

    /**
     * {@link #conflictRefusal(Object, Row, String)} on the field that names the port.
     *
     * @param field the field the port was given in ({@code settings.listen_port} for a stream)
     * @param port  the port, or a run's {@code first-last}
     */
    public static @NonNull Violations conflictRefusal(@NonNull String field, @NonNull Object port,
                                                      @Nullable Row holderClaim, @NonNull String diagnostic) {
        String holder = holderClaim == null ? null : PortHolders.describedTo(holderClaim);
        if (holder == null) {
            Blast.log("PORTS: host port", port, "is held by", diagnostic,
                "- refused without naming it to a caller who may not read that owner");
            return Violations.ofField(field, port,
                HohenheimMicrocopy.VIOLATIONS.of("port_conflict_unnamed").withArg("port", String.valueOf(port)));
        }
        return Violations.ofField(field, port,
            HohenheimMicrocopy.VIOLATIONS.of("port_conflict")
                .withArg("port", String.valueOf(port))
                .withArg("holder", holder));
    }

    private static boolean isLocalHost(int serverId) {
        Row server = Models.get(HostModel.class).findById(serverId);
        return HostMode.LOCAL.declaredBy(server);
    }

    /** The configured public window's first port, or the built-in 30000 when unusable. */
    /**
     * The configured first port of the pre-allocation window.
     *
     * AIDEV-NOTE: NO substitution any more. A privileged first port used to be swapped for
     * 30000 (said out loud on every allocation), which gave the operator a window they never
     * asked for: DNS and firewall rules written against their number pointed nowhere. The
     * SettingsRule on HohenheimSettings.Instances now refuses a missing, privileged or
     * overflowing window at every save and at boot, so an out-of-range value cannot reach
     * this read; if one somehow does, the allocation fails loudly instead of guessing.
     *
     * @throws IllegalStateException when the stored value is outside what the rule admits
     */
    private static int windowFirst() {
        Integer first = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Instances.PUBLIC_PORT_FIRST);
        if (first == null || first <= 1024 || first > HohenheimSettings.Instances.MAX_PORT) {
            throw new IllegalStateException("instances.public_port_first = " + first
                + " is outside 1025-" + HohenheimSettings.Instances.MAX_PORT
                + ", which the settings rule refuses at save and at boot");
        }
        return first;
    }

    /**
     * The configured size of the pre-allocation window; see {@link #windowFirst} for why an
     * out-of-range value fails instead of being replaced.
     *
     * @throws IllegalStateException when the stored value is outside what the rule admits
     */
    private static int windowCount() {
        Integer count = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Instances.PUBLIC_PORT_COUNT);
        if (count == null || count < 1) {
            throw new IllegalStateException("instances.public_port_count = " + count
                + " is not a positive window size, which the settings rule refuses at save"
                + " and at boot");
        }
        return count;
    }

}
