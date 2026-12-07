package be.elevenways.hohenheim.server.stack;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.model.StackServiceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.hohenheim.server.instance.WorkloadLinks;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The wiring between the STACK tier and the canonical runtime-resource contract: every
 * enabled stack service IS an owned {@code hohenheim:stack_service} instance, deployed and
 * destroyed through {@link InstanceService}. The stack records keep the product half --
 * compose-shaped authoring, the dependency graph, deployment history and rollback
 * snapshots -- and no longer talk to the daemon about their own containers.
 *
 * What the tier GAINED by lowering, none of which it had before: fenced outcome writes (a
 * stale controller's deploy cannot stick), the host lease, host capacity booking
 * (charge == cap, a stack service states no reservation -- the pre-lowering tier booked
 * NOTHING, so a host could be overcommitted
 * by stacks invisibly), the port ledger's claim-before-create with its {@code releasing}
 * park and its after-start verification against the daemon's OWN binding, host placement,
 * the reconciler's instance classification, {@code InstanceService}'s verified destroy and
 * {@code InstanceOperationGuard}, backups/snapshots and {@code WorkloadLiveness}.
 *
 * WHAT STAYED IN THE PRODUCT TIER, and why: multi-service ORDERING and its condition
 * gating ({@link StackRuntime}). An instance answers "is this workload running/healthy";
 * "may this workload start yet" is a statement ABOUT OTHER RECORDS, which is exactly the
 * shape the database tier left in the product tier when it kept {@code awaitReady} out of
 * {@code InstanceService}.
 *
 * AIDEV-NOTE: the shared per-stack network is a LINK network -- the mechanism the
 * game-domain and site-database lanes already use -- owned by the STACK record, carrying
 * the same verified kernel policy, and joined between container create and start. Each
 * service ALSO keeps its own private per-workload network, so the lowering ends up with
 * MORE isolation than the pre-lowering single shared bridge, not less.
 */
public final class StackInstances {

    /** The GeneratedRows source token, and the Accountability origin of every write here. */
    public static final String SOURCE = "stack";

    /**
     * The PRE-LOWERING ownership label: the stack NAME, stamped on containers, networks
     * and volumes by the deleted {@code StackDeployer}.
     *
     * AIDEV-NOTE: kept for exactly two readers -- {@link #retireLegacyContainer} (which
     * needs to find such a container) and the reconciler (which must still classify one
     * that has not been adopted yet). Nothing this class CREATES carries it; a lowered
     * stack service container is an instance container with instance owner labels.
     */
    public static final String LEGACY_LABEL_STACK = "be.elevenways.hohenheim.stack";

    private StackInstances() {
    }

    /**
     * Install the shared owned-instance funnel and the stack volume-name refusal (MODULES
     * stage); idempotent.
     */
    public static void install() {
        OwnedInstances.install();
        StackVolumes.install();
    }

    // -- naming ---------------------------------------------------------------

    /** The link handle of the stack's shared network (the {@code -net} suffix is the driver's). */
    public static @NonNull String networkHandle(@NonNull String stackName) {
        return ControllerScope.handle(ControllerScope.KIND_STACK, stackName);
    }

    /**
     * THE materialized name of one declared mount: stack-scoped, so it outlives any instance row.
     *
     * AIDEV-NOTE: ambiguous by construction (both halves may contain '-') and kept as it is,
     * because deployed volumes carry these names; {@link StackVolumes} refuses a new colliding
     * declaration and makes the purge exact instead.
     */
    public static @NonNull String volumeName(@NonNull String stackName,
                                             StackSpec.@NonNull MountSpec mount) {
        return mount.externalName() != null ? mount.externalName()
            : networkHandle(stackName) + "-" + mount.name();
    }

    /** The pre-lowering container name of one service, for retirement only. */
    static @NonNull String legacyContainerName(@NonNull String stackName,
                                               @NonNull String service) {
        return networkHandle(stackName) + "-" + service;
    }

    // -- lookups --------------------------------------------------------------

    /** The service record's owned instance, or null before it has one. */
    public static @Nullable Row owned(int serviceId) {
        return OwnedInstances.soleOwnedBy(StackServiceModel.MODEL_ID, serviceId);
    }

    /** Every live instance owned by any service of the stack, service id to instance row. */
    public static @NonNull Map<Integer, Row> ownedByStack(int stackId) {
        Map<Integer, Row> owned = new LinkedHashMap<>();
        for (Row service : Models.get(StackServiceModel.class).findByStackId(stackId)) {
            Integer serviceId = service.get(StackServiceModel.ID);
            if (serviceId == null) {
                continue;
            }
            Row instance = owned(serviceId);
            if (instance != null) {
                owned.put(serviceId, instance);
            }
        }
        return owned;
    }

    /** Live status of one service's workload; ABSENT when it owns no instance. */
    public static @NonNull InstanceStatus liveStatus(int serviceId) {
        Row instance = owned(serviceId);
        if (instance == null) {
            return new InstanceStatus(ContainerState.ABSENT, null);
        }
        try {
            return new InstanceService().liveStatus(instance.get(InstanceModel.ID));
        } catch (RuntimeException unresolvable) {
            // An unaskable host is UNREACHABLE, never "gone": absent and unreachable stay
            // distinct identities, and only one of them means "nothing is running".
            return new InstanceStatus(ContainerState.UNREACHABLE, null);
        }
    }

    /**
     * Per-server shared-network link handles of every stack that currently owns at least
     * one instance -- the isolation sweep's inventory of stack networks whose kernel
     * chains must exist (a host reboot erases them while the containers restart).
     */
    public static @NonNull Map<Integer, List<String>> liveLinkHandles() {
        Map<Integer, List<String>> byServer = new LinkedHashMap<>();
        for (Row stack : Models.get(StackModel.class).find().all()) {
            Integer stackId = stack.get(StackModel.ID);
            String name = stack.get(StackModel.NAME);
            if (stackId == null || name == null || name.isBlank()
                    || ownedByStack(stackId).isEmpty()) {
                continue;
            }
            byServer.computeIfAbsent(HostModel.canonicalHostId(
                    stack.get(StackModel.HOST_ID)), key -> new ArrayList<>())
                .add(networkHandle(name));
        }
        return byServer;
    }

    // -- convergence ----------------------------------------------------------

    /**
     * Converge ONE service's owned instance onto the spec and deploy it, retiring the
     * pre-lowering {@code hohenheim-{token}-stack-{stack}-{service}} container once.
     *
     * @return the deployed workload's live status
     * @throws IOException when the deploy is refused (quota, capacity, fence, daemon)
     */
    public static @NonNull InstanceStatus deploy(@NonNull StackSpec spec,
                                                 StackSpec.@NonNull ServiceSpec service)
            throws IOException {
        int serviceId = service.serviceId();
        if (serviceId <= 0) {
            throw new IOException("Service '" + service.name() + "' of stack '" + spec.name()
                + "' carries no record id; a snapshot from before the lowering cannot be"
                + " re-deployed onto the instance contract");
        }
        if (Models.get(StackServiceModel.class).findById(serviceId) == null) {
            throw new IOException("Service '" + service.name() + "' of stack '" + spec.name()
                + "' no longer exists; nothing owns the instance it would create");
        }
        int serverId = HostModel.canonicalHostId(
            HostModel.canonicalHostId(spec.serverName()));
        try {
            int instanceId = OwnedInstances.inScope(SOURCE, StackServiceModel.MODEL_ID,
                serviceId, () -> {
                    Row instance = owned(serviceId);
                    if (instance == null) {
                        instance = Models.get(InstanceModel.class).createEmptyRow();
                    }
                    Map<String, Object> settings = desiredSettings(spec, service);
                    // The service's encrypted env never lands in this plain JSON column:
                    // it travels as SECRET variable rows (see StackServiceSecrets).
                    Map<String, String> environment =
                        InstanceVariables.detachEnvironment(settings);
                    instance.set(InstanceModel.NAME, spec.name() + "-" + service.name());
                    instance.set(InstanceModel.KIND, StackServiceKind.ID.toString());
                    instance.set(InstanceModel.HOST_ID, serverId);
                    // The compose restart policy lowers onto the instance tier's CRASH
                    // policy, which is strictly better: it has flap protection and it
                    // re-runs the whole fenced deploy instead of letting the daemon
                    // restart a container whose ledger claims nobody re-verified.
                    instance.set(InstanceModel.CRASH_POLICY,
                        "no".equals(service.restartPolicy())
                            ? InstanceModel.CRASH_NONE : InstanceModel.CRASH_RESTART);
                    instance.set(InstanceModel.SETTINGS, settings);
                    InstanceModel.saveConfiguration(instance);
                    int savedId = instance.get(InstanceModel.ID);
                    new InstanceVariables().storeSecretEnvironment(savedId, environment);
                    return savedId;
                });

            // THE capability refusal, at the runtime funnel: a declaration outside the
            // closed allow-list refuses the DEPLOY by name, before any container exists, in
            // the words every deploy refusal has (instance_deploy_failed, the capability an
            // argument of its reason). The resolved spec degrades to the bare baseline instead
            // of throwing, so the same row stays stoppable and deletable (see StackServiceKind).
            try {
                StackServiceKind.hardeningFor(service.name(), service.capabilities());
            } catch (ContainerHardening.CapabilityRefused refused) {
                throw DeployFailure.refusal(Objects.requireNonNull(owned(serviceId)), refused);
            }
            syncConfigFiles(instanceId, serviceId, service);
            retireLegacyContainer(spec, service.name(), serviceId, instanceId);

            return OwnedInstances.inScope(SOURCE, StackServiceModel.MODEL_ID, serviceId,
                () -> new InstanceService().deploy(instanceId));
        } catch (IOException failed) {
            throw failed;
        } catch (Violations refused) {
            throw new IOException("Service '" + service.name() + "' could not be deployed: "
                + refused.getMessage(), refused);
        } catch (RuntimeException | Error unchecked) {
            throw unchecked;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    /** Stop one service's workload; a service without an instance is a no-op. */
    public static void stop(int serviceId) throws IOException {
        Row instance = owned(serviceId);
        if (instance == null) {
            return;
        }
        int instanceId = instance.get(InstanceModel.ID);
        if (!InstanceModel.STATUS_RUNNING.equals(instance.get(InstanceModel.STATUS))
                && !InstanceModel.STATUS_STARTING.equals(instance.get(InstanceModel.STATUS))) {
            return;
        }
        run(serviceId, () -> new InstanceService().stop(instanceId));
    }

    /**
     * Verified end of life of ONE service's workload, called explicitly (the instance
     * soft-deletes, so nothing else would ever clean it up).
     *
     * @throws IOException when the daemon cannot confirm the teardown
     */
    public static void destroyFor(int serviceId) throws IOException {
        destroyFor(serviceId, UnfinishedDestroys.Policy.AUTOMATIC);
    }

    /**
     * {@link #destroyFor(int)} under {@code policy}: the service's or its stack's requested Delete is the one way to
     * retry a workload whose destroy was left unfinished; a deploy's prune stays automatic.
     *
     * @return the instance destroyed, null when the service had none
     */
    public static @Nullable Integer destroyFor(int serviceId, UnfinishedDestroys.@NonNull Policy policy)
            throws IOException {
        Row instance = owned(serviceId);
        if (instance == null) {
            return null;
        }
        int instanceId = instance.get(InstanceModel.ID);
        run(serviceId, () -> new InstanceService().destroy(instanceId, policy));
        return instanceId;
    }

    /**
     * Removes what a service's destroyed instance kept beside its row, as the stack's delete with its volumes does:
     * the kept volumes of its image and the old volumes its removals kept (InstanceService.removeData); its named
     * volumes are the stack's own ({@link #removeOwnedVolumes}).
     *
     * @throws IOException when the daemon refused a removal; what is left stays named on the instance's row
     */
    static void removeDataOf(int serviceId, int instanceId) throws IOException {
        Row stored = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
        if (stored != null) {
            run(serviceId, () -> InstanceService.removeData(stored));
        }
    }

    private interface Work {
        void run();
    }

    private static void run(int serviceId, @NonNull Work work) throws IOException {
        try {
            OwnedInstances.inScope(SOURCE, StackServiceModel.MODEL_ID, serviceId, () -> {
                work.run();
                return null;
            });
        } catch (Violations refused) {
            throw new IOException(refused.getMessage(), refused);
        } catch (RuntimeException | Error unchecked) {
            throw unchecked;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    // -- the shared stack network ---------------------------------------------

    /**
     * The shared link network a stack service joins before it starts (StackLinkKind), under its SERVICE NAME, which
     * is the DNS alias a sibling dials. A deploy recreates the container and drops every non-primary attachment, so
     * this is asked on every deploy.
     *
     * @throws IOException when the service's settings name no stack network, alias or stack -- a service that cannot
     *         reach its siblings must not start pretending it can
     */
    public static @NonNull List<WorkloadLinks.Membership> memberships(InstanceService.@NonNull Resolved resolved,
                                                                      int instanceId) throws IOException {
        Row row = resolved.row();
        if (!StackServiceModel.MODEL_ID.toString().equals(
                row.get(InstanceModel.GENERATED_FOR_MODEL))) {
            return List.of();
        }
        Map<String, Object> settings = settingsOf(row);
        String handle = trimmed(settings.get(StackServiceKind.STACK_NETWORK.getName()));
        String alias = trimmed(settings.get(StackServiceKind.SERVICE_NAME.getName()));
        Object stackId = settings.get(StackServiceKind.STACK_ID.getName());
        if (handle.isEmpty() || alias.isEmpty() || !(stackId instanceof Number number)) {
            throw new IOException("Instance " + instanceId + " is a stack service but its"
                + " settings name no stack network, service alias or stack id");
        }
        return List.of(new WorkloadLinks.Membership(handle, OwnerLabels.of(StackModel.MODEL_ID, number.intValue()),
            StackServiceKind.EGRESS, List.of(alias), null));
    }

    /**
     * Remove the stack's shared link network and its kernel chains, once every member is
     * gone. Called by the stack destroy path only: the network belongs to the STACK
     * record, not to any one service, so a single service's destroy never takes it down.
     */
    static void removeNetwork(@NonNull String serverName, @NonNull String stackName)
            throws IOException {
        runtimeFor(serverName).removeLinkNetwork(networkHandle(stackName));
    }

    /** A driver over one host, used for the network half (no instance record involved). */
    static @NonNull DockerInstanceRuntime runtimeFor(@NonNull String serverName) {
        return DockerInstanceRuntime.onHost(serverName, Egress.OPEN);
    }

    // -- volumes ---------------------------------------------------------------

    /**
     * Remove the volumes this stack materializes, once its containers are gone.
     * IRREVERSIBLE: this is the one daemon resource whose contents cannot be re-fetched,
     * so callers guard it (the admin action makes the operator type the stack's name).
     *
     * AIDEV-NOTE: EXACT names, never a prefix sweep. The prefix {@code <stack handle>-} of
     * stack "a" is also the prefix of every volume of stack "a-b", so the old sweep deleted
     * another stack's data. The names come from every service record (disabled ones
     * included) plus the given specs, and each volume is removed only when its labels
     * attribute it to this stack ({@link StackVolumes#ownedByStack}). External volumes are
     * never in the set: an adopted volume is not ours to remove.
     *
     * @param alsoDeclared specs whose mounts also count (the teardown spec, the last snapshot)
     * @return the volumes that were removed
     * @throws IOException when the daemon refuses a removal (a volume still attached)
     */
    static @NonNull List<String> removeOwnedVolumes(@NonNull StackSpec spec,
                                                    @NonNull List<StackSpec> alsoDeclared)
            throws IOException {
        List<StackSpec> specs = new ArrayList<>(alsoDeclared);
        specs.add(spec);
        return StackVolumes.purge(new HostService().clientFor(spec.serverName()),
            spec.stackId(), spec.name(), StackVolumes.declaredBy(spec.stackId(), spec.name(), specs));
    }

    // -- the pre-lowering shape ------------------------------------------------

    /**
     * Retire one service's pre-lowering container exactly once: removed if the daemon
     * still attributes it to this service record, keeping every volume it mounts, and the record's own ledger claims
     * are released -- observed when the removal was verified, parked otherwise.
     *
     * AIDEV-NOTE: the SiteInstances/DatabaseInstances retirement shape, including its
     * refusal discipline -- a same-named container the daemon does NOT attribute to this
     * record is never force-removed, it surfaces through the reconciler as an explicit
     * operator decision. The pre-lowering deployer stamped the OWNER pair of the STACK
     * (not the service), so that is the attribution asked for here. What it held on an anonymous volume where its
     * image declares one is carried into the service instance's kept volume (retireOwned), any other anonymous one
     * noted on that instance: a stack deploy never loses what such a volume held. Any other failure fails the deploy
     * (review of 2026-12-07): the old container then runs again as it ran (retire), beside which the service's own
     * would run on its data.
     *
     * @param instanceId the service's instance, which takes the container's place
     * @throws IOException when it could not be retired; it and its volumes stay, running again when it ran
     */
    private static void retireLegacyContainer(@NonNull StackSpec spec, @NonNull String service,
                                              int serviceId, int instanceId) throws IOException {
        try {
            DockerClient docker = new HostService().clientFor(spec.serverName());
            Row instance = Models.get(InstanceModel.class).findById(instanceId);
            boolean removed = DockerInstanceRuntime.retireOwned(docker,
                legacyContainerName(spec.name(), service), StackModel.MODEL_ID, spec.stackId(),
                instance == null ? null : InstanceService.storedSpec(instance),
                DockerInstanceRuntime.roomOn(spec.serverName(), docker), spec.serverName());
            if (removed) {
                PortLedger.releaseOwnerObserved(StackServiceModel.MODEL_ID, serviceId);
                Blast.log("STACK: retired the pre-lowering container of service", service);
            } else if (!PortLedger.claimsOf(StackServiceModel.MODEL_ID, serviceId).isEmpty()) {
                // Claims without a container: unverifiable, park them for the reconciler.
                PortLedger.releaseOwner(StackServiceModel.MODEL_ID, serviceId);
            }
        } catch (OwnerLabels.NotOurs foreign) {
            // A foreign same-named container: the deploy that follows fails loudly on its own collision checks.
            Blast.log("STACK: could not retire the legacy container of service", service,
                "-", foreign.getMessage());
        }
    }

    /**
     * Retire the pre-lowering SHARED NETWORK of a stack, once every service has an owned
     * instance on its own network. Removed only when the daemon still attributes it to
     * this stack record; a network that is not ours is left alone.
     */
    static void retireLegacyNetwork(@NonNull StackSpec spec) {
        String name = networkHandle(spec.name());
        try {
            DockerClient docker = new HostService().clientFor(spec.serverName());
            Map<String, Object> existing = docker.findNetworkByName(name);
            if (existing == null) {
                return;
            }
            Object labels = existing.get("Labels");
            OwnerLabels.Owner owner = labels instanceof Map<?, ?> map
                ? OwnerLabels.parse(map) : null;
            if (!OwnerLabels.matches(owner, StackModel.MODEL_ID, spec.stackId())) {
                return;   // adopted or foreign: we never remove what we did not create
            }
            WorkloadNetworkPolicy.forHost(spec.serverName()).remove(name);
            docker.removeNetwork(name);
            Blast.log("STACK: retired the pre-lowering shared network", name);
        } catch (IOException e) {
            Blast.log("STACK: could not retire the pre-lowering network", name,
                "-", e.getMessage());
        }
    }

    /**
     * Converge the owned instance's config files onto the ones the SPEC declares.
     *
     * AIDEV-NOTE: from the SPEC, never from the {@code stack_files} rows, and that is what
     * keeps ROLLBACK honest -- a rollback re-deploys a stored snapshot, whose file contents
     * are the ones that shipped with that deployment, not whatever the rows say today.
     * {@link InstanceFileModel} is documented as "the StackFileModel mechanism
     * generalized", so the stack rows stay the AUTHORING surface (encrypted at rest, admin
     * editable) and the instance rows are the derived runtime shape, exactly like the
     * service row's env is the author and the instance's SECRET variable rows the derived
     * copy (never {@code instances.settings}, a plain JSON column; see StackServiceSecrets).
     * They carry the GeneratedRows attribution of their stack service, so nothing outside
     * this scope can author one and the sweep can tell them from hand-written files.
     */
    private static void syncConfigFiles(int instanceId, int serviceId,
                                        StackSpec.@NonNull ServiceSpec service) {
        InstanceFileModel files = Models.get(InstanceFileModel.class);
        Map<String, Row> existing = new LinkedHashMap<>();
        for (Row file : files.findByInstanceId(instanceId)) {
            existing.put(String.valueOf((Object) file.get(InstanceFileModel.CONTAINER_PATH)), file);
        }
        for (StackSpec.FileSpec declared : service.files()) {
            Row row = existing.remove(declared.containerPath());
            if (row == null) {
                row = files.createEmptyRow();
                row.set(InstanceFileModel.INSTANCE_ID, instanceId);
                row.set(InstanceFileModel.CONTAINER_PATH, declared.containerPath());
            }
            row.set(InstanceFileModel.CONTENT, declared.content());
            row.set(InstanceFileModel.MODE, declared.mode());
            files.save(row);
        }
        // A file the spec no longer declares must not keep being staged into the
        // container on every deploy; the rows are the desired state, not an append log.
        for (Row stale : existing.values()) {
            files.delete(stale.get(InstanceFileModel.ID));
        }
    }

    /**
     * The documented migration of pre-lowering stacks (binding
     * property "no data migration may lose a running workload"): every ENABLED stack whose
     * services own no instances yet is re-deployed under the contract, onto the SAME
     * stack-scoped volumes, and its pre-lowering containers are retired one by one -- each
     * only when the daemon still attributes it to that stack record.
     *
     * Idempotent and safe to run on every boot: a stack whose services already own
     * instances is skipped entirely, and a host that cannot answer leaves the stack for the
     * next pass rather than abandoning a running container.
     *
     * @return how many stacks were adopted in this pass
     */
    public static int adoptExisting() {
        // First the credential backfill: it is pure database work, and a stack deployed
        // below would seal its own rows anyway -- this reaches the ones nobody redeploys.
        StackServiceSecrets.sealPlaintext();
        int adopted = 0;
        for (Row stack : Models.get(StackModel.class).find()
                .where(StackModel.ENABLED.eq(true)).all()) {
            Integer stackId = stack.get(StackModel.ID);
            String name = stack.get(StackModel.NAME);
            if (stackId == null || name == null || !ownedByStack(stackId).isEmpty()) {
                continue;
            }
            try {
                StackRuntime.get().deploy(stackId, "adoption");
                adopted++;
                Blast.log("STACK: adopted stack", name, "onto the instance runtime contract");
            } catch (Exception e) {
                Blast.log("STACK: could not adopt stack", name,
                    "- it keeps its pre-lowering containers and will be retried:",
                    e.getMessage());
            }
        }
        return adopted;
    }

    // -- settings --------------------------------------------------------------

    /**
     * Map one resolved SERVICE onto the stack_service kind settings.
     *
     * AIDEV-NOTE: written by the kind's own field names and read back by
     * {@link StackServiceKind#specFor} through the SAME fields; the ports are the one published-port vocabulary
     * ({@link StackSpec.PortSpec#published}). The environment is included here and detached by the caller into secret
     * variables.
     */
    static @NonNull Map<String, Object> desiredSettings(@NonNull StackSpec spec,
                                                        StackSpec.@NonNull ServiceSpec service) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put(StackServiceKind.IMAGE.getName(), service.image());
        settings.put(StackServiceKind.COMMAND.getName(), List.copyOf(service.command()));
        settings.put(StackServiceKind.ENVIRONMENT_VARIABLES.getName(),
            Map.copyOf(service.environment()));
        settings.put(StackServiceKind.CAPABILITIES.getName(), List.copyOf(service.capabilities()));

        Map<String, String> volumes = new LinkedHashMap<>();
        List<String> tmpfs = new ArrayList<>();
        for (StackSpec.MountSpec mount : service.mounts()) {
            if (StackServiceModel.MOUNT_TMPFS.equals(mount.type())) {
                tmpfs.add(mount.containerPath());
            } else {
                volumes.put(volumeName(spec.name(), mount), mount.containerPath());
            }
        }
        settings.put(StackServiceKind.VOLUMES.getName(), volumes);
        settings.put(StackServiceKind.TMPFS_PATHS.getName(), tmpfs);

        List<PublishedPort> ports = new ArrayList<>();
        for (StackSpec.PortSpec port : service.ports()) {
            ports.add(port.published());
        }
        settings.put(StackServiceKind.PUBLISHED_PORTS.getName(), PublishedPort.toSettings(ports));

        if (service.healthCmd() != null) {
            settings.put(StackServiceKind.HEALTH_CMD.getName(), service.healthCmd());
            settings.put(StackServiceKind.HEALTH_INTERVAL_SECONDS.getName(),
                service.healthIntervalSeconds());
            settings.put(StackServiceKind.HEALTH_TIMEOUT_SECONDS.getName(),
                service.healthTimeoutSeconds());
            settings.put(StackServiceKind.HEALTH_RETRIES.getName(), service.healthRetries());
            settings.put(StackServiceKind.HEALTH_START_PERIOD_SECONDS.getName(),
                service.healthStartPeriodSeconds());
        }
        if (service.memoryLimitMb() != null) {
            settings.put(StackServiceKind.MEMORY_LIMIT_MB.getName(), service.memoryLimitMb());
        }
        if (service.cpuLimit() != null) {
            settings.put(StackServiceKind.CPU_LIMIT.getName(), service.cpuLimit());
        }
        settings.put(StackServiceKind.STACK_ID.getName(), spec.stackId());
        settings.put(StackServiceKind.STACK_NETWORK.getName(), networkHandle(spec.name()));
        settings.put(StackServiceKind.SERVICE_NAME.getName(), service.name());
        return settings;
    }

    static @NonNull Map<String, Object> settingsOf(@NonNull Row instance) {
        Object stored = instance.get(InstanceModel.SETTINGS);
        if (stored instanceof Map<?, ?> map) {
            Map<String, Object> cast = new LinkedHashMap<>();
            map.forEach((key, value) -> cast.put(String.valueOf(key), value));
            return cast;
        }
        return Map.of();
    }
}
