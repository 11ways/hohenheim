package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.database.DatabaseServerMoves;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.game.GameDomains;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.server.network.OwnNetworkMachine;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.PortReach;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.DeviceAttachSupport;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.LandingSupport;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.VolumeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.WorkloadAttribution;
import be.elevenways.hohenheim.server.runtime.WorkloadAttribution.WorkloadClaim;
import be.elevenways.hohenheim.server.sandbox.Computers;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * COLD migration of one instance between hosts, and the host DRAIN built on it.
 *
 * AIDEV-NOTE: THE migration-policy decision. Cold --
 * stop, whole-instance export, import on the destination, start -- is the chosen
 * policy; live migration is REJECTED for now:
 * incus stateful transfer needs migration.stateful set before start,
 * CRIU for containers and matched CPU flags for VMs, plus a daemon-to-daemon trust
 * relationship this product deliberately does not hold. The TRANSPORT is
 * controller-mediated either way (daemon A -> controller staging -> daemon B) and
 * comes in two shapes behind ONE orchestration (see {@link Transport}): the native
 * whole-instance export/import pair (Incus -- carries re-attribution, the MAC strip,
 * the isolation rejoin and the pool-resident snapshots), and the volume transport
 * (Docker, 2026-08-12 -- cold capture of the DECLARED logical volumes, recreate from
 * the spec on the destination, restore into the freshly minted volumes; daemon-side
 * state that is not a declared volume does not travel, exactly like a backup of the
 * same kind). Incus's own cross-host copy stays rejected: it would be a second
 * transfer path riding a daemon-to-daemon trust relationship that exists nowhere
 * else in the product.
 *
 * AIDEV-NOTE: ownership discipline. The record's server_id is THE single pointer,
 * and every step keeps it truthful: the source host stays the data authority until
 * the source copy is verified gone, then ONE guarded statement (the handoff) repoints
 * the record and re-bases the fence into the destination's lease domain. Every crash
 * window settles deterministically from (server_id, migrate_target_id) plus daemon
 * attribution -- see {@link #settle}. The source is stopped for the whole window
 * (STATUS_MIGRATING refuses deploy/stop), so the two copies can never diverge and a
 * rollback loses nothing.
 */
public final class InstanceMigrations {



    private final @NonNull InstanceService instances;

    /**
     * Test seam: invoked with a step name after each daemon-side milestone
     * ("stopped", "databases_copied", "databases_switched", "exported", "imported", "source_destroyed",
     * "source_removed", "flipped", "databases_retired"). A hook that
     * throws an {@link Error} simulates a controller killed at that point -- it escapes
     * the failure net (IOException and RuntimeException, since a named refusal can land
     * mid-window), so no in-process settle runs and the record is left exactly as a dead
     * controller would leave it. A RuntimeException from the hook is a mid-window failure
     * and IS settled in-process.
     */
    private final @NonNull Consumer<String> checkpoint;

    /** Destination-headroom gate; the production one is {@link RestoreCapacity#require}. */
    public interface CapacityCheck {
        void require(int serverId, long requiredBytes);
    }

    private final @NonNull CapacityCheck capacity;

    /** The database service every database of a moving app is dumped, landed and retired through. */
    private final @NonNull DatabaseService databaseService = new DatabaseService();

    public InstanceMigrations() {
        this(new InstanceService(), step -> {});
    }

    public InstanceMigrations(@NonNull InstanceService instances,
                              @NonNull Consumer<String> checkpoint) {
        this(instances, checkpoint, RestoreCapacity::require);
    }

    /** Test seam: daemon-free tests replace the capacity probe, nothing else. */
    public InstanceMigrations(@NonNull InstanceService instances,
                              @NonNull Consumer<String> checkpoint,
                              @NonNull CapacityCheck capacity) {
        this.instances = instances;
        this.checkpoint = checkpoint;
        this.capacity = capacity;
    }

    // -- destination survey (the operator surface) ------------------------------

    /**
     * One candidate host as the migrate surface renders it.
     *
     * @param eligible whether every pre-flight this survey can ask WITHOUT touching a
     *                 daemon passed; {@link #migrateTo} remains the gate
     * @param refusal  the named reason an ineligible host was excluded, else null
     */
    public record Destination(int serverId, @NonNull String name, boolean eligible,
                              @Nullable Microcopy refusal, int bookedMb, int bookableMb) {}

    /**
     * Every host this instance could be told to move to, each either eligible or carrying
     * the NAMED reason it is not.
     *
     * AIDEV-NOTE: an ADVISORY projection, deliberately CALLING the same gates rather than
     * restating them -- the InstancePlacement lesson one file over (a re-stated eligible set
     * silently drifts from the authority it imitates). It skips exactly the checks that
     * touch a daemon or move capacity (the destination workload claim, the memory window),
     * so a host listed eligible here can still be refused BY NAME at submit; that is the
     * documented split, never a success toast over a refusal.
     *
     * @throws Violations when the instance itself cannot be resolved, or is made of releases ({@link #releasesRefusal})
     */
    public @NonNull List<Destination> destinationsFor(int instanceId) {
        Resolved resolved = this.movable(instanceId);
        boolean sourceTransportable = hasTransport(resolved.runtime());
        List<Destination> destinations = new ArrayList<>();
        for (Row server : Models.get(HostModel.class).find().all()) {
            Integer serverId = server.get(HostModel.ID);
            if (serverId == null || serverId == resolved.serverId()) {
                continue;
            }
            String name = String.valueOf((Object) server.get(HostModel.NAME));
            Microcopy refusal = refusalFor(serverId, name, resolved, sourceTransportable);
            Long budget = InstanceCapacity.budgetMbOf(server);
            destinations.add(new Destination(serverId, name, refusal == null, refusal,
                Math.clamp(InstanceCapacity.bookedMbOn(serverId), 0, Integer.MAX_VALUE),
                budget == null ? 0
                    : Math.clamp(InstanceCapacity.bookableMbOn(serverId, budget), 0, Integer.MAX_VALUE)));
        }
        return destinations;
    }

    /**
     * The first named reason this host cannot receive the workload, or null.
     *
     * The instance-scoped gates (devices, game pairing, publication) are re-asked here
     * even though their answer is the same for every host, because the survey's contract
     * is a NAMED reason beside every ineligible destination -- an empty eligible list
     * with no reason is exactly the illegible surface the Incus-only refusal never was.
     */
    private @Nullable Microcopy refusalFor(int serverId,
                                           @NonNull String name,
                                           @NonNull Resolved resolved,
                                           boolean sourceTransportable) {
        // A container that takes its image from an app first: no host but its app's can run it, whatever it offers.
        Microcopy followsApp = followsAppRefusal(resolved);
        if (followsApp != null) {
            return followsApp;
        }
        Microcopy sending = sendingRefusal(resolved.row());
        if (sending != null) {
            return sending;
        }
        // The kind-on-host verdict FIRST of the host's own, as migrateTo asks it: a host of the wrong runtime is
        // never asked for a client below. It judges the settings the guest would land with there.
        Microcopy placement = InstancePlacement.kindRefusalOn(serverId, resolved.handler(),
            resolved.row().get(InstanceModel.QUOTA_BUCKET), InstancePlacement.poolOnArrival(serverId,
                resolved.serverId(), InstanceModel.settingsOf(resolved.row())).settings(),
            InstanceVolumes.declaresAny(resolved.row().get(InstanceModel.ID)));
        if (placement != null) {
            return placement;
        }
        // Through the ONE named-refusal funnel (InstanceService.runtimeFor): client
        // construction fails closed for an unpinned SSH host, and letting that throw
        // escape here 500ed the whole page over ONE unaddressable host in the estate
        // (found by the full suite 2026-08-12 over another class's fixture host).
        InstanceRuntime targetRuntime;
        try {
            targetRuntime = InstanceService.runtimeFor(resolved.handler(), name);
        } catch (Violations unaddressable) {
            List<Violation> named = unaddressable.all();
            return named.isEmpty()
                ? HohenheimMicrocopy.VIOLATIONS.of("instance_host_unreachable").withArg("name", name)
                    .withArg("reason", "client construction failed")
                : named.get(0).message();
        }
        if (!sourceTransportable || !hasTransport(targetRuntime)) {
            return HohenheimViolations.instanceRefusalText("migrate_unsupported", resolved.row(), null);
        }
        Microcopy deviceRefusal = deviceRefusal(resolved, targetRuntime);
        if (deviceRefusal != null) {
            return deviceRefusal;
        }
        if (GameDomains.isPaired(resolved.row().get(InstanceModel.ID))) {
            return HohenheimViolations.instanceRefusalText("migrate_game_paired", resolved.row(), null);
        }
        Microcopy machineBound = machineBoundRefusal(resolved.row());
        if (machineBound != null) {
            return machineBound;
        }
        if (resolved.spec().publication() != null) {
            return HohenheimViolations.instanceRefusalText("migrate_publication_present", resolved.row(), null);
        }
        // The databases move with the app; a server with several shared database servers of a kind is no refusal
        // here, since the move's form names the one.
        return new DatabaseServerMoves(this.databaseService).refusal(resolved.row(), serverId, null, true);
    }

    /**
     * Why an app made of releases (an application, a static site) moves to no other host of its server: its containers
     * come out of its deploys on the host it is set to, and none of them is moved. A move to a linked server takes the
     * app whole and deploys it there (cluster AppMoves), so the words name it.
     *
     * AIDEV-NOTE: the reason is the app's, the same for every host, so the Move tab says it once instead of surveying:
     * the survey resolves the app's own container first, which such a kind refuses ("An application never runs a
     * container itself"), and that refusal answered the whole tab 422 (2026-12-23).
     *
     * @return null for an app that is its own container, and for an unknown kind
     */
    public static @Nullable Microcopy releasesRefusal(@NonNull Row app) {
        return InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND))
            ? HohenheimViolations.instanceRefusalText("migrate_releases_stay", app, null) : null;
    }

    /**
     * @return the app resolved to the container a move between hosts takes along
     * @throws Violations for an app that cannot be resolved, or that is made of releases
     */
    private @NonNull Resolved movable(int instanceId) {
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        Microcopy releases = app == null ? null : releasesRefusal(app);
        if (releases != null) {
            throw Violations.ofForm(releases);
        }
        return this.instances.resolve(instanceId);
    }

    /**
     * @return why an app is bound to its machine: it is a computer or owns one (Computers.moveRefusal), or it reaches
     *         an app link or a network of one's own over a network of that machine alone, named; null when nothing
     *         binds it
     */
    public static @Nullable Microcopy machineBoundRefusal(@NonNull Row app) {
        Microcopy computers = Computers.moveRefusal(app);
        if (computers != null) {
            return computers;
        }
        int appId = app.get(InstanceModel.ID);
        if (AppLinks.isLinked(appId)) {
            return HohenheimViolations.instanceRefusalText("migrate_app_linked", app, null);
        }
        String network = OwnNetworks.networkOf(appId);
        if (network != null) {
            return HohenheimViolations.instanceRefusalText("migrate_network_member", app, null)
                .withArg("network", network);
        }
        // A shared folder lives on its machine alone, as a network of one's own does.
        List<String> shared = SharedFolders.usedBy(appId);
        return shared.isEmpty() ? null : HohenheimViolations.instanceRefusalText("migrate_shared_folder_use", app,
            null).withArg("count", shared.size()).withArg("folders", String.join(", ", shared));
    }

    /**
     * @return why an app does not move while a backup of it is being sent to a Borg repository, null when none is: a
     *         guest's is read from a snapshot of it, which Incus removes with the guest it leaves (design BG8 2d)
     */
    private static @Nullable Microcopy sendingRefusal(@NonNull Row app) {
        return BorgBackups.sending(app.get(InstanceModel.ID)) ? HohenheimMicrocopy.VIOLATIONS.of(
            "borg_backup_sending_move").withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME))) : null;
    }

    /**
     * A container that takes its image from an app runs only on that app's server (the image is a local id of that
     * daemon), so it is refused by name and keeps running where it is; moving the two together is not offered.
     *
     * @return the refusal, or null for a container with an image of its own
     */
    private static @Nullable Microcopy followsAppRefusal(@NonNull Resolved resolved) {
        Integer applicationId = resolved.row().get(InstanceModel.IMAGE_APP_ID);
        if (applicationId == null) {
            return null;
        }
        Row app = Models.get(InstanceModel.class).findById(applicationId);
        return HohenheimViolations.instanceRefusalText("migrate_follows_app", resolved.row(), null)
            .withArg("app", app == null ? String.valueOf(applicationId) : String.valueOf((Object) app.get(
                InstanceModel.NAME)));
    }

    // -- single-instance migration ---------------------------------------------

    /**
     * Migrate to a destination the placement chooser picks (admitted, posture-
     * accepting, same runtime, never the current host) -- the drain lane's shape.
     *
     * @return the destination host id
     * @throws Violations naming the refusal or failure
     */
    public int migrate(int instanceId) {
        Resolved resolved = this.movable(instanceId);
        // Before the placement chooser, so an evacuation names the container by this refusal, never by "no host".
        Microcopy followsApp = followsAppRefusal(resolved);
        if (followsApp != null) {
            throw Violations.ofForm(followsApp);
        }
        String bucket = resolved.row().get(InstanceModel.QUOTA_BUCKET);
        int target = InstancePlacement.chooseForBucket(bucket == null ? "" : bucket,
            InstancePlacement.Workload.of(resolved.handler(), resolved.row()),
            resolved.serverId());
        migrateTo(instanceId, target);
        return target;
    }

    /**
     * Cold-migrate one instance to the named host: stop on the source, export the
     * whole instance (snapshots included), import on the destination, verify, remove
     * the source copy, hand the record over, and start it again if it was running.
     *
     * @throws Violations naming the refusal or failure
     */
    public void migrateTo(int instanceId, int targetServerId) {
        migrateTo(instanceId, targetServerId, null);
    }

    /**
     * {@link #migrateTo(int, int)} with the app's databases: each moves with it (DatabaseServerMoves), a shared one
     * onto the target's shared database server of its kind, the named one where the target has several.
     *
     * @param databaseServerId the target's shared database server the caller named, null for none
     * @return what the move's run says beside it, each its own step: the guest landed on another storage pool than it
     *         named, the old container's last output could not be kept; empty when neither
     * @throws Violations naming the refusal or failure
     */
    public @NonNull List<Microcopy> migrateTo(int instanceId, int targetServerId, @Nullable Integer databaseServerId) {
        // Operator-only for the same reason restore-to-new is: this lane bypasses the
        // tenant creation funnel and decides placement -- both operator authorities.
        if (TenantWrites.isTenantOriginated()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("migrate_operator_only"));
        }
        return this.instances.operations().exclusive(instanceId, InstanceOperationLock.Contention.REFUSE,
            () -> migrateToLocked(instanceId, targetServerId, databaseServerId));
    }

    /** The operation source projects only the id; read the current placement at the holder. */
    static void checkTarget(int instanceId, int targetServerId, @Nullable Integer databaseServerId) {
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        if (app == null) throw InstanceOperationLock.notFound(instanceId);
        requireDifferentHost(app, targetServerId);
        // The plan only reads; the move plans again under the app lock before acquiring database leases.
        new DatabaseServerMoves(new DatabaseService()).plan(app, targetServerId, databaseServerId);
    }

    private static void requireDifferentHost(@NonNull Row app, int targetServerId) {
        if (targetServerId == HostModel.canonicalHostId(app.get(InstanceModel.HOST_ID))) {
            throw Violations.ofField(InstanceOperations.TARGET_HOST.name(), targetServerId,
                HohenheimViolations.instanceRefusalText("migrate_same_host", app, null));
        }
    }

    /** {@link #migrateTo}'s body; the caller holds the instance's operation lock. */
    private @NonNull List<Microcopy> migrateToLocked(int instanceId, int targetServerId,
                                                     @Nullable Integer databaseServerId) {
        Resolved resolved = this.movable(instanceId);
        // A destination may create the workload from its spec.
        resolved.requireImage();
        RuntimeImages.requireDeployable(resolved.row());
        InstanceOperationGuard.requireOperable(resolved.row());
        if (InstanceModel.INSTALL_INSTALLING.equals(
                resolved.row().get(InstanceModel.INSTALL_STATE))) {
            throw Violations.ofForm(HohenheimViolations.instanceRefusalText("instance_busy", resolved.row(), null)
                .withArg("status", InstanceModel.INSTALL_INSTALLING));
        }
        requireDifferentHost(resolved.row(), targetServerId);
        // The one host a container that takes its image from an app can run on is its app's.
        Microcopy followsApp = followsAppRefusal(resolved);
        if (followsApp != null) {
            throw Violations.ofForm(followsApp);
        }
        // Before anything is asked of a server: what a backup being sent reads must stay where it is.
        Microcopy sending = sendingRefusal(resolved.row());
        if (sending != null) {
            throw Violations.ofForm(sending);
        }
        // THE kind-on-host verdict the survey shows beside this host (destinationsFor), so the two cannot disagree,
        // judging the settings the guest lands with there (InstancePlacement.poolOnArrival).
        InstancePlacement.Arrival arrival = InstancePlacement.poolOnArrival(targetServerId, resolved.serverId(),
            InstanceModel.settingsOf(resolved.row()));
        Microcopy placement = InstancePlacement.kindRefusalOn(targetServerId, resolved.handler(),
            resolved.row().get(InstanceModel.QUOTA_BUCKET), arrival.settings(),
            InstanceVolumes.declaresAny(resolved.row().get(InstanceModel.ID)));
        if (placement != null) {
            throw Violations.ofForm(placement);
        }

        String targetName = HostModel.nameOf(targetServerId);
        // The named-refusal funnel: an unaddressable destination (unpinned SSH host)
        // answers instance_host_unreachable, never a raw HostTrustException 500.
        InstanceRuntime targetRuntime = InstanceService.runtimeFor(resolved.handler(),
            targetName);
        Transport transport = transportFor(resolved, targetRuntime, targetServerId, arrival.told() != null);
        if (transport == null) {
            throw HohenheimViolations.instanceRefusal("migrate_unsupported", resolved.row(), null);
        }
        // A data disk and an extra NIC travel with a native transfer (the disk's volume exported beside the instance
        // and landed first on the destination, the NIC's bridge ensured by the import); install media is refused by
        // name -- see deviceRefusal.
        Microcopy deviceRefusal = deviceRefusal(resolved, targetRuntime);
        if (deviceRefusal != null) {
            throw Violations.ofForm(deviceRefusal);
        }
        // A game-domain mapping binds this instance to its proxy/backend PARTNER over a
        // host-local link network (GameDomains refuses a cross-host mapping by the same
        // name), so moving either side alone would violate the exact invariant the
        // create path refuses. Refused BY NAME until a pair-coherent move exists;
        // severing the mapping first is the operator's explicit decision, never this
        // lane's silent side effect.
        if (GameDomains.isPaired(instanceId)) {
            throw HohenheimViolations.instanceRefusal("migrate_game_paired", resolved.row(), null);
        }
        // A computer and an app that owns one stay on their machine, decided under the app's lease so a make in
        // flight ends first (Computers.refuseMove); an app link and a network of one's own ride a network of one
        // machine: refused by name until both apps can move together.
        Computers.refuseMove(instanceId);
        Microcopy machineBound = machineBoundRefusal(resolved.row());
        if (machineBound != null) {
            throw Violations.ofForm(machineBound);
        }
        // A port publication is a host-scoped reservation (DNS may point at it); moving
        // one silently would strand the claim -- refused by name until a consumer needs it.
        // AIDEV-NOTE: since the volume transport (2026-08-12) this gate is REACHABLE:
        // docker kinds are migratable and several publish. The Velocity game proxy is
        // refused one gate earlier as game-paired when it carries mappings, and lands
        // HERE when it does not -- its public port claim is what cannot move.
        if (resolved.spec().publication() != null) {
            throw HohenheimViolations.instanceRefusal("migrate_publication_present", resolved.row(), null);
        }
        // Every database moves with the app: each refusal (another app uses it, no shared database server of its kind
        // there, a name or user taken there or held by its engine unrecorded, no room for a dedicated one, nowhere to
        // back it up) is asked here, before anything stops, and its content lease is taken before the stop too, so a
        // database busy with a dump, restore or another move refuses the move.
        DatabaseServerMoves databases = new DatabaseServerMoves(this.databaseService);
        DatabaseServerMoves.Plan plan = databases.plan(resolved.row(), targetServerId, databaseServerId);
        // Where each folder lands there, as the move's dialog said it before: read before the move pins them.
        List<Microcopy> folders = InstanceVolumes.landingWords(instanceId, targetServerId);
        Microcopy outputNotKept;
        try {
            outputNotKept = plan.holding(() -> moveHeld(instanceId, targetServerId, resolved, targetName,
                targetRuntime, transport, databases, plan, arrival));
        } catch (IOException unexpected) {
            // moveHeld turns every failure of its own into a refusal; only the leases' IOException signature is left.
            throw HohenheimViolations.instanceRefusal("instance_migrate_failed", resolved.row(), unexpected);
        }
        List<Microcopy> told = new ArrayList<>();
        if (arrival.told() != null) {
            told.add(arrival.told());
        }
        if (!folders.isEmpty()) {
            told.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("migrate_folders_landed").withArg("to", targetName)
                .withArg("folders", Microcopy.list(folders)));
        }
        if (outputNotKept != null) {
            told.add(outputNotKept);
        }
        return List.copyOf(told);
    }

    /**
     * {@link #migrateToLocked} past every refusal, holding the leases of the databases that move with the app: the
     * window, the copy and the handoff.
     *
     * @return why the source container's last output could not be kept, null when it was or there was none: never a
     *         reason for the move to fail
     */
    private @Nullable Microcopy moveHeld(int instanceId, int targetServerId, @NonNull Resolved resolved,
                                         @NonNull String targetName, @NonNull InstanceRuntime targetRuntime,
                                         @NonNull Transport transport, @NonNull DatabaseServerMoves databases,
                                         DatabaseServerMoves.@NonNull Plan plan,
                                         InstancePlacement.@NonNull Arrival arrival) {
        // The plan asked again under its leases: what changed since (an app attached, a name made on the target)
        // refuses before anything stops.
        databases.requireCurrent(plan, resolved.row());

        String handle = resolved.spec().handle();
        ContainerState source = resolved.runtime().observedStatus(resolved.spec(), false).state();
        // An ABSENT source (a record whose container is gone) moves as before; only an unanswered or foreign one
        // is refused, since the move ends by removing the source.
        if (source == ContainerState.UNREACHABLE) {
            throw HohenheimViolations.instanceRefusal("instance_migrate_failed", resolved.row(),
                new IOException("Cannot verify source workload " + handle));
        }
        boolean wasRunning = source == ContainerState.RUNNING;
        this.instances.leases().requireFence(resolved.serverId());
        this.instances.leases().requireFence(targetServerId);

        // The destination pre-flight: a FOREIGN same-named workload is the handle-
        // collision hazard and refuses the whole migration; an OURS leftover is a
        // previous attempt's debris (the record still points at the source, which
        // holds the authoritative data) and is removed before the fresh import.
        // AIDEV-NOTE: native snapshots include attribution; volume transports require it explicitly.
        if (targetRuntime instanceof WorkloadAttribution targetAttribution) {
            try {
                WorkloadClaim claim = targetAttribution.claimOf(resolved.spec());
                if (claim == WorkloadClaim.FOREIGN) {
                    throw Violations.ofForm(HohenheimViolations.instanceRefusalText("migrate_destination_occupied",
                            resolved.row(), null)
                        .withArg("server", targetName));
                }
                if (claim == WorkloadClaim.OURS) {
                    removeMigrationCopy(targetRuntime, resolved, targetName);
                }
            } catch (IOException unreachable) {
                throw HohenheimViolations.instanceRefusal("instance_migrate_failed", resolved.row(), unreachable);
            }
        }

        // The destination's MEMORY headroom, and the last refusal before anything moves:
        // migrateTo names its own host, so nothing else on this lane asks whether the
        // workload fits there (the chooser does it for the drain lane, RestoreCapacity
        // answers for DISK only). The booking is held for the whole window and settled by
        // the fenced write that ends it -- see InstanceCapacity.openMigrationWindow.
        // The destination's host ports, claimed as a deploy claims them BEFORE anything stops: a number another owner
        // holds there refuses the move while the app runs on.
        try {
            transport.claimOnTarget();
        } catch (RuntimeException refused) {
            // A later publication refused after an earlier one was claimed: what this call claimed there goes.
            releaseClaimsOn(instanceId, targetServerId);
            throw refused;
        }
        long reservedMb;
        try {
            reservedMb = InstanceCapacity.openMigrationWindow(instanceId, targetServerId);
        } catch (RuntimeException refused) {
            releaseClaimsOn(instanceId, targetServerId);
            throw refused;
        }
        try {
            InstanceOperationGuard.stampMigrating(this.instances.leases(), instanceId,
                resolved.serverId(), targetServerId, reservedMb,
                InstanceModel.nameOf(resolved.row()));
        } catch (RuntimeException notOurs) {
            // The window never opened, so no settle will ever close it. The EXACT
            // reservation comes back, never a recompute of the row's current booking.
            InstanceCapacity.release(targetServerId, reservedMb);
            releaseClaimsOn(instanceId, targetServerId);
            throw notOurs;
        }
        Path staging = InstanceBackups.stagingRoot().resolve("migrate-" + instanceId + "-"
            + UtcStamp.now());
        Microcopy outputNotKept;
        try {
            if (resolved.runtime().observedStatus(resolved.spec(), false).state() != source) {
                throw new IOException("Source workload changed before stop: " + handle);
            }
            InstanceConsoles.markStopExpected(instanceId);
            InstanceConsoles.closeSession(instanceId);
            InstanceShell.closeSessionsOf(instanceId, InstanceShell.EndReason.WORKLOAD_ENDED);
            resolved.runtime().stop(handle, 10);
            PortLedger.releaseOwnerObserved(InstanceModel.MODEL_ID, instanceId);
            this.checkpoint.accept("stopped");
            // The databases first: fingerprinted, backed up, made on the destination, loaded and fingerprinted there
            // while the app is stopped; what this makes there is stamped on each record, so the settle below removes it
            // on a failure.
            databases.copyAll(plan);
            this.checkpoint.accept("databases_copied");
            // Switched to their new copies before the app lands there: its deploy joins only its own server's databases.
            DatabaseServerMoves.switchAll(resolved.row(), targetServerId);
            this.checkpoint.accept("databases_switched");

            Files.createDirectories(staging);
            long size = transport.exportFromSource(staging);
            // The declared host-directory volumes travel beside either transport, through the host's volume storage.
            String sourceName = HostModel.nameOf(resolved.serverId());
            boolean carryHostVolumes = !InstanceVolumes.sameStorage(sourceName, targetName);
            List<InstanceVolumes.Archived> hostVolumes = carryHostVolumes
                ? InstanceVolumes.archiveAll(instanceId, sourceName,
                    Files.createDirectories(staging.resolve("host-volumes")), RestoreCapacity.roomIn(staging))
                : List.of();
            this.checkpoint.accept("exported");

            this.capacity.require(targetServerId, size);
            Map<String, Path> hostContents = new LinkedHashMap<>();
            long hostBytes = 0;
            for (InstanceVolumes.Archived volume : hostVolumes) {
                hostContents.put(volume.name(), volume.file());
                hostBytes = Math.addExact(hostBytes, volume.size());
            }
            RestoreCapacity.requireVolumeStorage(targetServerId, instanceId, hostBytes);
            if (carryHostVolumes) {
                // An earlier attempt's directories would make the unpack a merge over stale data.
                InstanceVolumes.removeFrom(instanceId, targetName);
                InstanceVolumes.restoreAll(instanceId, targetName, hostContents,
                    resolved.handler().volumeOwnerUid(instanceId, targetName));
            }
            InstanceSpec landing = transport.importOnTarget();
            this.checkpoint.accept("imported");
            // Refuse while the source still holds the app if a password changed while its database copied.
            databases.requireUnchanged(plan);

            requireStoppedSource(resolved);
            // The source container's last output is kept before it goes, as a redeploy keeps the run it replaces:
            // the destination's container is a new one with no output of its own (S1, F52). Best effort: a write that
            // fails is said in the move's run and the move goes on (S2).
            outputNotKept = InstanceConsoles.keepReplacedOutput(resolved, instanceId);
            requireLanded(targetRuntime, landing, targetName);
            requireStoppedSource(resolved);
            // Who may reach its ports goes from the source's machine before its copy does: a chain left there would
            // filter the next holder of the port. A move within one machine keeps the chain its import wrote.
            if (!OwnNetworkMachine.sameMachine(Objects.requireNonNull(Models.get(HostModel.class)
                    .findById(resolved.serverId())), Objects.requireNonNull(Models.get(HostModel.class)
                    .findById(targetServerId)))) {
                PortReach.remove(instanceId, resolved.serverId());
            }
            resolved.runtime().destroy(handle);
            if (resolved.runtime().observedStatus(resolved.spec(), false).state() != ContainerState.ABSENT) {
                throw new IOException("Source copy of '" + handle + "' still exists on '"
                    + HostModel.nameOf(resolved.serverId())
                    + "' after its removal was accepted");
            }
            // The source's claims end with its copy, once it is seen gone; the destination's, made for this move,
            // stay with the app.
            releaseClaimsOn(instanceId, resolved.serverId());
            this.checkpoint.accept("source_destroyed");
            // What the source host holds BESIDE the container (data disks, named volumes, host-directory
            // volumes) goes with it: tenant data left on the old host, and a later
            // migration BACK would merge-restore over the stale copy.
            removeRemnants(resolved.runtime(), resolved, sourceName, targetName);
            this.checkpoint.accept("source_removed");
            // The databases' old copies stay until the app's start on the new server was attempted (below).

            InstanceOperationGuard.handoff(this.instances.leases(), instanceId,
                resolved.serverId(), targetServerId,
                InstanceModel.STATUS_STOPPED, InstanceModel.nameOf(resolved.row()),
                arrival.told() == null ? null : arrival.settings(), InstanceService.imageOf(targetRuntime, landing));
            this.checkpoint.accept("flipped");
        } catch (IOException | RuntimeException error) {
            // The same deterministic settle a killed controller gets at boot; it
            // decides rollback vs forward-completion from daemon truth, so a failure
            // after the source copy is gone still lands on the destination.
            //
            // AIDEV-NOTE: RuntimeException is in the net because a NAMED refusal can land
            // mid-window -- the destination's disk check (RestoreCapacity.require) is a
            // Violations, and so is a fenced-out stamp. Catching IOException alone left the
            // record `migrating` and the workload stopped until the next boot's settle,
            // with every power verb refusing the protected status meanwhile. A named
            // refusal is rethrown UNCHANGED so its identity survives.
            boolean settled = settleQuietly(instanceId);
            if (settled && wasRunning) {
                Row row = Models.get(InstanceModel.class).findById(instanceId);
                if (row != null && InstanceModel.STATUS_STOPPED
                        .equals(row.get(InstanceModel.STATUS))
                        && resolved.serverId() == HostModel.canonicalHostId(
                            row.get(InstanceModel.HOST_ID))
                        && resolved.runtime().observedStatus(resolved.spec(), false).state() == ContainerState.STOPPED) {
                    redeployBestEffort(instanceId);
                }
            }
            if (error instanceof RuntimeException unchecked) {
                throw unchecked;
            }
            throw HohenheimViolations.instanceRefusal("instance_migrate_failed", resolved.row(), error);
        } finally {
            FileTrees.deleteQuietly(staging);
        }

        // Handed over: each folder's row now names the area it was restored on there (StorageAreas.ofVolume).
        InstanceVolumes.pinAreas(instanceId, targetServerId);

        Blast.log("MIGRATE: moved", handle, "from",
            HostModel.nameOf(resolved.serverId()), "to", targetName);
        recordMigration(instanceId, HostModel.nameOf(resolved.serverId()), targetName);
        try {
            if (wasRunning) {
                TenantWrites.inAuthorizedOperation(() -> this.instances.deploy(instanceId));
            }
        } finally {
            // LAST: the old copies of the databases go only once the app's start on the new server was attempted.
            databases.retireAll(resolved.row(), targetServerId);
            this.checkpoint.accept("databases_retired");
        }
        return outputNotKept;
    }

    // -- drain -------------------------------------------------------------------

    /** One drained-or-refused workload in a {@link DrainReport}. */
    public record DrainEntry(int instanceId, @NonNull String name, @NonNull String detail) {}

    /** The per-instance outcome of one drain pass; {@code complete} = host holds none. */
    public record DrainReport(@NonNull List<DrainEntry> moved,
                              @NonNull List<DrainEntry> refused,
                              boolean complete) {}

    /**
     * Drain a CORDONED host: migrate every live instance elsewhere; a workload that
     * cannot move is REFUSED BY NAME and left exactly as it was -- drain is operator
     * convenience, never authority to stop or destroy a tenant's workload, so an
     * incomplete drain ends loudly incomplete with the host still cordoned.
     *
     * @throws Violations {@code drain_requires_cordon} when the host is not cordoned
     */
    public @NonNull DrainReport drain(int serverId) {
        if (TenantWrites.isTenantOriginated()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("migrate_operator_only"));
        }
        Row server = Models.get(HostModel.class).findById(serverId);
        if (server == null || !HostModel.ADMISSION_CORDONED
                .equals(server.get(HostModel.ADMISSION))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("drain_requires_cordon")
                .withArg("name", server != null
                    ? String.valueOf((Object) server.get(HostModel.NAME))
                    : String.valueOf(serverId)));
        }
        List<DrainEntry> moved = new ArrayList<>();
        List<DrainEntry> refused = new ArrayList<>();
        for (Row instance : instancesOn(serverId)) {
            int id = instance.get(InstanceModel.ID);
            String name = String.valueOf((Object) instance.get(InstanceModel.NAME));
            try {
                int target = migrate(id);
                moved.add(new DrainEntry(id, name, HostModel.nameOf(target)));
            } catch (Violations refusal) {
                refused.add(new DrainEntry(id, name, refusal.getMessage()));
            }
        }
        boolean complete = instancesOn(serverId).isEmpty();
        Blast.log("DRAIN:", HostModel.nameOf(serverId), "moved", moved.size(),
            "refused", refused.size(), complete ? "- host holds none" : "- INCOMPLETE");
        // The drain itself is an operator act on the HOST, distinct from the per-instance
        // rows recordMigration wrote: an incomplete drain must be as answerable as a
        // complete one, so this is recorded on both outcomes.
        History.event(Models.get(HostModel.class), serverId, Change.fact(HohenheimActivityAction.DRAINED, Map.of(
            HohenheimActivityAction.MOVED_KEY, moved.size(), HohenheimActivityAction.REFUSED_KEY, refused.size(),
            HohenheimActivityAction.COMPLETE_KEY, complete)));
        return new DrainReport(moved, refused, complete);
    }

    /**
     * Record the completed move on the INSTANCE record.
     *
     * AIDEV-NOTE: explicit, and in the authority rather than in the CMS row action, for
     * the same reason {@link InstanceSnapshots#recordRestore} is: a migration writes its
     * whole state through {@code InstanceOperationGuard.stampMigrating}/{@code handoff},
     * which are set-based {@code updateAll} calls whose captured fields (the status, the host) are recorded as
     * changes without saying why. Traced 2026-08-07.
     */
    private static void recordMigration(int instanceId, String sourceName, String targetName) {
        History.event(Models.get(InstanceModel.class), instanceId, Change.fact(HohenheimActivityAction.MIGRATED,
            Map.of(HohenheimActivityAction.FROM_KEY, sourceName, HohenheimActivityAction.TO_KEY, targetName)));
    }

    private static @NonNull List<Row> instancesOn(int serverId) {
        var query = Models.get(InstanceModel.class).find();
        if (serverId == HostModel.localHostId()) {
            query = query.where(Criteria.or(
                InstanceModel.HOST_ID.isNull(), InstanceModel.HOST_ID.eq(serverId)));
        } else {
            query = query.where(InstanceModel.HOST_ID.eq(serverId));
        }
        return query.all();
    }

    // -- interrupted-migration recovery -------------------------------------------

    /**
     * Boot recovery: settle every record a killed controller left mid-migration.
     * Rules, in order, all decided from daemon attribution:
     * the record's host still holds the workload -> ROLL BACK (delete an OURS
     * destination copy, close the window at the observed power); the record's host holds nothing
     * but the destination holds OURS -> COMPLETE the handoff (the copies were equal
     * by construction -- the source was stopped before export); neither holds it ->
     * ERROR, loudly. An unreachable daemon or foreign source defers the settle to the next boot rather
     * than manufacturing a verdict. Never auto-started: recovery restores a single
     * truthful owner, an operator restores service.
     */
    public static void recoverInterrupted() {
        List<Row> stuck = Models.get(InstanceModel.class).find()
            .where(InstanceModel.STATUS.eq(InstanceModel.STATUS_MIGRATING))
            .all();
        InstanceMigrations migrations = new InstanceMigrations();
        for (Row row : stuck) {
            int id = row.get(InstanceModel.ID);
            Integer serverId = row.get(InstanceModel.HOST_ID);
            try {
                // The same borrowed-lease discipline InstanceService.recoverInterrupted
                // documents: settle() drives the SOURCE host, so an unguarded sweep
                // would seize (and keep) the lease of every host a stuck record sits on --
                // including hosts a rival controller is actively driving.
                // And only a record nobody holds: a live migration's claim makes the window its own.
                Runnable settle = () -> {
                    boolean idle = migrations.instances.operations().runIfIdle(id, () -> {
                        if (!migrations.settle(id)) {
                            Blast.log("MIGRATE: could not settle interrupted migration of",
                                id, "- a daemon did not answer; retried at the next boot");
                        }
                    });
                    if (!idle) {
                        Blast.log("MIGRATE: migration of", id, "is held by a live operation; left to it");
                    }
                };
                if (serverId == null) {
                    settle.run();
                } else {
                    BootSettle.underBorrowedHostLease(
                        migrations.instances.leases(), serverId, settle);
                }
            } catch (RuntimeException error) {
                Blast.log("MIGRATE: settling interrupted migration of", id,
                    "failed:", error.getMessage());
            }
        }
        // The databases' old copies a stamp still names past its window (a controller killed after the handoff, a
        // removal that failed, an engine change killed before its old engine went), each under the borrowed lease of
        // the server that copy is on.
        DatabaseServerMoves databases = new DatabaseServerMoves(migrations.databaseService);
        for (Row database : DatabaseServerMoves.leftBehind()) {
            int oldServer = HostModel.canonicalHostId(database.get(DatabaseModel.MOVE_SERVER_ID));
            try {
                BootSettle.underBorrowedHostLease(migrations.instances.leases(), oldServer,
                    () -> databases.retireLeftBehind(database));
            } catch (RuntimeException error) {
                Blast.log("MIGRATE: retiring the old copy of database", database.get(DatabaseModel.NAME),
                    "failed:", error.getMessage());
            }
        }
    }

    /**
     * Settle one mid-migration record (see {@link #recoverInterrupted} for the rules).
     *
     * @return true when the record was settled, false when a daemon did not answer
     */
    boolean settle(int instanceId) {
        Resolved resolved = this.instances.resolve(instanceId);
        Row row = resolved.row();
        Integer targetId = row.get(InstanceModel.MIGRATE_TARGET_ID);
        if (!InstanceModel.STATUS_MIGRATING.equals(row.get(InstanceModel.STATUS))
                || targetId == null) {
            return true;   // nothing mid-flight
        }
        ContainerState source = resolved.runtime().observedStatus(resolved.spec(), false).state();
        if (source == ContainerState.UNREACHABLE) return false;
        String targetName = HostModel.nameOf(targetId);
        // Same funnel as the submit lane: a thrown Violations reaches settle's callers
        // as the loud "settling failed" log line instead of a raw HostTrustException.
        InstanceRuntime targetRuntime = InstanceService.runtimeFor(resolved.handler(),
            targetName);
        if (!(targetRuntime instanceof WorkloadAttribution targetAttribution)) {
            return false;
        }

        WorkloadClaim targetClaim;
        try {
            targetClaim = targetAttribution.claimOf(resolved.spec());
        } catch (IOException unreachable) {
            return false;   // refusing to answer is not evidence; defer
        }

        this.instances.leases().requireFence(resolved.serverId());
        String handle = resolved.spec().handle();
        if (source == ContainerState.STOPPED || source == ContainerState.RUNNING) {
            // Roll back: the record's host is the data authority and still holds it. Host-directory volumes the
            // window landed there go too, unless the destination now holds a foreign workload.
            try {
                if (targetClaim == WorkloadClaim.OURS) {
                    removeMigrationCopy(targetRuntime, resolved, targetName);
                } else if (targetClaim == WorkloadClaim.ABSENT
                        && !InstanceVolumes.sameStorage(HostModel.nameOf(resolved.serverId()), targetName)) {
                    InstanceVolumes.removeFrom(instanceId, targetName);
                }
            } catch (IOException | RuntimeException undeletable) {
                Blast.log("MIGRATE: rollback of", handle, "could not remove the"
                    + " destination copy on", targetName, ":", undeletable.getMessage());
                return false;
            }
            // The databases the window copied go back to their old copies; what it made on the destination goes, as
            // the app's copy did.
            if (!new DatabaseServerMoves(this.databaseService).rollBackAll(row, targetId)) {
                return false;
            }
            releaseClaimsOn(instanceId, targetId);
            InstanceOperationGuard.clearMigration(this.instances.leases(), instanceId,
                resolved.serverId(), targetId,
                source == ContainerState.RUNNING ? InstanceModel.STATUS_RUNNING : InstanceModel.STATUS_STOPPED,
                InstanceModel.nameOf(row), null);
            Blast.log("MIGRATE: rolled back interrupted migration of", handle,
                "- source host keeps it");
            return true;
        }
        // A foreign source is not proof of removal. Preserve both copies and their claims for inspection.
        if (source != ContainerState.ABSENT) return false;
        if (targetClaim == WorkloadClaim.OURS) {
            // Forward: the only copy lives on the destination; complete the handoff. What the source host holds beside
            // the removed workload (data disks, named volumes, host-directory volumes) is the remnant the window may
            // have left: tenant data on the old host.
            this.instances.leases().requireFence(targetId);
            InstancePlacement.Arrival arrival = InstancePlacement.poolOnArrival(targetId, resolved.serverId(),
                InstanceModel.settingsOf(row));
            InstanceSpec landing = landingSpec(resolved, arrival.told() != null);
            // What the copy runs there is pinned by the handoff, read before anything is changed.
            String image;
            try {
                requireLanded(targetRuntime, landing, targetName);
                image = InstanceService.imageOf(targetRuntime, landing);
                removeRemnants(resolved.runtime(), resolved, HostModel.nameOf(resolved.serverId()), targetName);
            } catch (IOException undeletable) {
                Blast.log("MIGRATE: completing", handle, "could not read the destination's image or remove the"
                    + " source's remnants on", HostModel.nameOf(resolved.serverId()), ":", undeletable.getMessage());
                return false;
            }
            releaseClaimsOn(instanceId, resolved.serverId());
            // The databases were copied and checked before the source copy went: they finish their switch with the
            // record, and their old copies are retired last, once the record is handed over.
            DatabaseServerMoves.switchAll(row, targetId);
            InstanceOperationGuard.handoff(this.instances.leases(), instanceId,
                resolved.serverId(), targetId,
                InstanceModel.STATUS_STOPPED, InstanceModel.nameOf(row),
                arrival.told() == null ? null : arrival.settings(), image);
            new DatabaseServerMoves(this.databaseService).retireAll(row, targetId);
            InstanceVolumes.pinAreas(instanceId, targetId);
            Blast.log("MIGRATE: completed interrupted migration of", handle,
                "onto", targetName);
            return true;
        }
        // Neither daemon holds an attributable copy: loud, never silent. The record stays
        // where it is, so the window's destination booking goes back like a rollback's, and so do its databases.
        if (!new DatabaseServerMoves(this.databaseService).rollBackAll(row, targetId)) {
            return false;
        }
        releaseClaimsOn(instanceId, targetId);
        InstanceOperationGuard.clearMigration(this.instances.leases(), instanceId,
            resolved.serverId(), targetId,
            InstanceModel.STATUS_ERROR, InstanceModel.nameOf(row), HohenheimActivityAction.WORKLOAD_COPY_LOST);
        Blast.log("MIGRATE: interrupted migration of", handle, "found NO copy on either"
            + " host; the record is stamped error for the operator");
        return true;
    }

    /**
     * The catch-path settle: never masks the original failure with its own. Its outcome is written at once (not at
     * the claim's release), since the caller reads it to decide the redeploy.
     */
    private boolean settleQuietly(int instanceId) {
        try {
            boolean settled = settle(instanceId);
            this.instances.operations().settle(instanceId);
            return settled;
        } catch (RuntimeException settleFailed) {
            Blast.log("MIGRATE: could not settle", instanceId, "after a failed step:",
                settleFailed.getMessage());
            return false;
        }
    }

    private void redeployBestEffort(int instanceId) {
        try {
            TenantWrites.inAuthorizedOperation(() -> this.instances.deploy(instanceId));
        } catch (RuntimeException redeployFailed) {
            Blast.log("MIGRATE: could not restart instance", instanceId,
                "after a rolled-back migration:", redeployFailed.getMessage());
        }
    }

    // -- the transport seam -------------------------------------------------------

    /**
     * One cold-transfer transport: how the payload leaves the source daemon and lands on
     * the destination. The orchestration around it (window, fences, ledger, settle) is
     * transport-agnostic by design -- see the class AIDEV-NOTEs.
     */
    private interface Transport {

        /** Claim what the workload holds of the destination host before anything stops; nothing by default. */
        default void claimOnTarget() {
        }

        /** Stage the whole payload into {@code staging}; returns the total bytes staged. */
        long exportFromSource(@NonNull Path staging) throws IOException;

        /** Materialize the staged payload on the destination as a STOPPED workload. */
        @NonNull InstanceSpec importOnTarget() throws IOException;
    }

    private static @NonNull InstanceSpec landingSpec(@NonNull Resolved resolved, boolean toDefaultPool) {
        return toDefaultPool ? resolved.spec().withStoragePool(null) : resolved.spec();
    }

    private static void requireStoppedSource(@NonNull Resolved resolved) throws IOException {
        if (!resolved.runtime().observedStatus(resolved.spec(), false).state().confirmedDown()) {
            throw new IOException("Cannot verify stopped or absent source workload " + resolved.spec().handle());
        }
    }

    /** An accepted import is not proof that the destination holds our workload. */
    private static void requireLanded(@NonNull InstanceRuntime runtime, @NonNull InstanceSpec spec,
                                      @NonNull String server) throws IOException {
        ContainerState state = runtime.observedStatus(spec, false).state();
        if (state != ContainerState.STOPPED && state != ContainerState.RUNNING) {
            throw new IOException("Cannot verify ownership and presence of '" + spec.handle()
                + "' on '" + server + "' after import (" + state + ")");
        }
    }

    /** Deletes every port claim the app holds on one host: what a move leaves behind on the host it is not on. */
    private static void releaseClaimsOn(int instanceId, int serverId) {
        PortLedger.releaseOwnerOnHost(InstanceModel.MODEL_ID, instanceId, serverId);
    }

    /** Whether a runtime can carry a cold transfer at all (either transport shape). */
    private static boolean hasTransport(@NonNull InstanceRuntime runtime) {
        return runtime instanceof NativeSnapshotSupport
            || (runtime instanceof VolumeSnapshotSupport
                && runtime instanceof WorkloadAttribution);
    }

    /**
     * The transport this source/destination pair can carry, or null for the named
     * {@code migrate_unsupported} refusal. Native (whole-instance export/import, the
     * Incus tier) when BOTH ends speak it; else the volume transport (cold capture of
     * the declared logical volumes + recreate-and-restore, the Docker tier), which
     * additionally demands {@link WorkloadAttribution} on both ends -- the pre-flight
     * claim and the crash settle are what make the move safe, so a driver that cannot
     * answer the ownership question does not get to move data.
     */
    private @Nullable Transport transportFor(@NonNull Resolved resolved,
                                             @NonNull InstanceRuntime targetRuntime, int targetServerId,
                                             boolean toDefaultPool) {
        if (resolved.runtime() instanceof NativeSnapshotSupport sourceNative
                && targetRuntime instanceof NativeSnapshotSupport targetNative) {
            return new NativeTransport(resolved, sourceNative, targetNative, toDefaultPool);
        }
        if (resolved.runtime() instanceof VolumeSnapshotSupport sourceVolumes
                && resolved.runtime() instanceof WorkloadAttribution
                && targetRuntime instanceof VolumeSnapshotSupport targetVolumes
                && targetRuntime instanceof WorkloadAttribution) {
            return new VolumeTransport(this.instances, resolved, sourceVolumes, targetVolumes, targetRuntime,
                targetServerId);
        }
        return null;
    }

    /**
     * The daemon's own whole-instance export/import (snapshots ride along), with each data disk's volume exported
     * beside it and landed first on the destination under the same device-volume naming.
     */
    private static final class NativeTransport implements Transport {

        private final @NonNull Resolved resolved;
        private final @NonNull NativeSnapshotSupport source;
        private final @NonNull NativeSnapshotSupport target;
        private final @NonNull Map<String, Path> disks = new LinkedHashMap<>();
        private final boolean toDefaultPool;
        private @Nullable Path export;

        /** @param toDefaultPool whether the guest lands on the destination's default pool, its own not being there */
        NativeTransport(@NonNull Resolved resolved, @NonNull NativeSnapshotSupport source,
                        @NonNull NativeSnapshotSupport target, boolean toDefaultPool) {
            this.resolved = resolved;
            this.source = source;
            this.target = target;
            this.toDefaultPool = toDefaultPool;
        }

        @Override
        public long exportFromSource(@NonNull Path staging) throws IOException {
            Microcopy slower = this.source.judgeExportRoom(this.resolved.spec(),
                InstanceBackups.exportSubject(this.resolved.row()));
            if (slower != null) {
                OperationTold.tell(slower);
            }
            this.export = staging.resolve("instance.tar");
            long total = this.source.exportBackup(this.resolved.spec(), this.export,
                InstanceSnapshots.maxArchiveBytes(), true);
            Path diskDirectory = Files.createDirectories(staging.resolve("disks"));
            for (NativeSnapshotSupport.ExportedDisk disk : this.source.exportDisks(this.resolved.spec(),
                    diskDirectory, InstanceSnapshots.maxArchiveBytes())) {
                this.disks.put(disk.device(), disk.file());
                // A disk claims its declared size on the destination, as a restored one does.
                total = Math.addExact(total, NativeSnapshotSupport.ExportedDisk.claimedBytes(disk.sizeGb()));
            }
            return total;
        }

        @Override
        public @NonNull InstanceSpec importOnTarget() throws IOException {
            if (this.export == null) {
                throw new IOException("importOnTarget before exportFromSource");
            }
            // The extra interfaces are read off the record's rows, so the destination's bridge comes through the
            // import's one ensure before the daemon validates the definition naming it.
            InstanceSpec landing = landingSpec(this.resolved, this.toDefaultPool);
            this.target.importBackup(landing, this.export, this.disks,
                !InstanceDevices.extraNicsOf(this.resolved.row().get(InstanceModel.ID)).isEmpty(),
                LandingSupport.Made.UNNOTED);
            return landing;
        }
    }

    /**
     * The volume transport: cold capture of the DECLARED logical volumes, recreate the workload from its spec on the
     * destination through the deploy's own container path, its host ports claimed there, and restore the payloads into
     * the freshly minted volumes. What travels is exactly what a backup of this kind captures -- the declared volumes
     * plus the record's own configuration (the deploy funnel re-stages config files and re-attaches links on the
     * destination).
     */
    private static final class VolumeTransport implements Transport {

        private final @NonNull InstanceService instances;
        private final @NonNull Resolved resolved;
        private final @NonNull VolumeSnapshotSupport source;
        private final @NonNull VolumeSnapshotSupport target;
        private final @NonNull Resolved there;
        private final @NonNull Map<String, String> volumes;
        private final @NonNull Map<String, Path> tars = new LinkedHashMap<>();
        private @Nullable InstanceSpec claimed;

        VolumeTransport(@NonNull InstanceService instances, @NonNull Resolved resolved,
                        @NonNull VolumeSnapshotSupport source, @NonNull VolumeSnapshotSupport target,
                        @NonNull InstanceRuntime targetRuntime, int targetServerId) {
            this.instances = instances;
            this.resolved = resolved;
            this.source = source;
            this.target = target;
            // The record as the destination makes it: its runtime and host, the same spec and settings.
            this.there = new Resolved(resolved.row(), resolved.handler(), targetRuntime, resolved.spec(),
                targetServerId, resolved.variables(), resolved.settings(), resolved.imageRefusal());
            this.volumes = InstanceSnapshots.logicalVolumes(resolved);
        }

        @Override
        public void claimOnTarget() {
            this.claimed = PortPublications.claimedOn(this.there, this.resolved.row().get(InstanceModel.ID));
        }

        @Override
        public long exportFromSource(@NonNull Path staging) throws IOException {
            long total = 0;
            for (var captured : this.source.captureVolumes(this.resolved.spec(),
                    this.volumes, staging, RestoreCapacity.roomIn(staging))) {
                this.tars.put(captured.name(), captured.file());
                total += captured.size();
            }
            return total;
        }

        @Override
        public @NonNull InstanceSpec importOnTarget() throws IOException {
            InstanceSpec spec = Objects.requireNonNull(this.claimed, "importOnTarget before claimOnTarget");
            // Leftover same-named volumes on the destination (an earlier attempt's
            // debris the container-claim pre-flight cannot see) would make the
            // extraction a MERGE over stale data -- the lie shaped like a success.
            // removeVolumesForRestore removes OURS, no-ops on absent and REFUSES a
            // foreign same-named volume, which is exactly the collision gate needed.
            this.target.removeVolumesForRestore(spec, this.volumes, this.volumes.keySet());
            this.instances.createPrepared(this.there, this.resolved.row().get(InstanceModel.ID), spec);
            this.target.restoreVolumes(spec, this.volumes, this.tars);
            return spec;
        }
    }

    /**
     * Remove a same-record migration copy from a daemon: the container and what its host holds beside it
     * ({@link #removeRemnants}). The caller has already established the claim is OURS.
     * Package-visible for {@code InstanceService.destroy}'s abandon-ship cleanup.
     */
    static void removeMigrationCopy(@NonNull InstanceRuntime runtime, @NonNull Resolved resolved,
                                    @NonNull String serverName) throws IOException {
        runtime.destroy(resolved.spec().handle());
        removeRemnants(runtime, resolved, serverName, HostModel.nameOf(resolved.serverId()));
    }

    /**
     * Remove what one host holds of a record BESIDE its workload: the volumes of its device rows (a native copy's
     * data disks), the named volumes a volume-transport runtime keeps through a destroy, and the host-directory
     * volumes; the declarations stay with the record. Nothing host-directory goes when the other end of the move
     * shares this host's storage, since the paths name the one copy.
     *
     * AIDEV-NOTE: ONE list of remnants for the verified move, the boot settle's forward completion and a rollback's
     * destination copy. The settle used to remove only the disk volumes, so a Docker move interrupted after the
     * source container's removal and completed at boot left the source's named volumes behind (round r2r).
     *
     * @param otherEnd the move's other host
     */
    static void removeRemnants(@NonNull InstanceRuntime runtime, @NonNull Resolved resolved,
                               @NonNull String serverName, @NonNull String otherEnd) throws IOException {
        InstanceDevices.deleteVolumesOn(runtime, resolved);
        if (runtime instanceof VolumeSnapshotSupport volumes) {
            Map<String, String> logical = InstanceSnapshots.logicalVolumes(resolved, runtime);
            volumes.removeVolumesForRestore(resolved.spec(), logical, logical.keySet());
        }
        try {
            if (!InstanceVolumes.sameStorage(serverName, otherEnd)) {
                InstanceVolumes.removeFrom(resolved.row().get(InstanceModel.ID), serverName);
            }
        } catch (RuntimeException refused) {
            throw new IOException("Host volumes of '" + resolved.spec().handle() + "' on '" + serverName
                + "' could not be removed: " + HohenheimViolations.reasonOf(refused), refused);
        }
    }

    /**
     * The named refusal the record's device rows raise for a move between these runtimes, or null when every device
     * travels: a data disk and an extra NIC ride a native transfer between hosts that attach devices; install media
     * is a volume of the source host only, so a drive holding an ISO refuses, naming it.
     *
     * AIDEV-NOTE: install media is refused rather than carried (decided round r2q): the ISO is operator-published
     * shared state on ONE host, and carrying only the reference would land a definition the destination's daemon
     * refuses unless that host happens to hold a same-named volume, which may be a different image. An unknown
     * device type fails closed.
     */
    private static @Nullable Microcopy deviceRefusal(@NonNull Resolved resolved,
                                                     @NonNull InstanceRuntime targetRuntime) {
        int instanceId = resolved.row().get(InstanceModel.ID);
        List<Row> rows = InstanceDevices.devicesOf(instanceId);
        if (rows.isEmpty()) {
            return null;
        }
        if (!carriesDevices(resolved.runtime()) || !carriesDevices(targetRuntime)) {
            return HohenheimViolations.instanceRefusalText("migrate_devices_present", resolved.row(), null)
                .withArg("count", rows.size());
        }
        for (Row device : rows) {
            Object token = device.get(InstanceDeviceModel.TYPE);
            DeviceType type = DeviceType.parse(token);
            if (type == null) {
                return HohenheimMicrocopy.VIOLATIONS.of("device_type_unknown").withArg("type", String.valueOf(token));
            }
            // Exhaustive: a new device type does not compile here until it says whether it travels.
            Microcopy refusal = switch (type) {
                case DISK, NIC -> null;
                case CDROM -> HohenheimViolations.instanceRefusalText("migrate_install_media_present",
                        resolved.row(), null)
                    .withArg("media", String.join(", ", InstanceDevices.installMediaOf(instanceId)));
                // A device of its server stays with its server.
                case GPU, CARD, USB, DRIVE, DEVICE_FILE -> InstanceDevices.heldDevicesLoss(resolved.row());
            };
            if (refusal != null) {
                return refusal;
            }
        }
        return null;
    }

    /** Whether a runtime can hand a record's devices over in a migration: a native transfer of attachable devices. */
    private static boolean carriesDevices(@NonNull InstanceRuntime runtime) {
        return runtime instanceof NativeSnapshotSupport && runtime instanceof DeviceAttachSupport;
    }


}
