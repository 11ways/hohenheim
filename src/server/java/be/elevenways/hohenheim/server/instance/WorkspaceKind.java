package be.elevenways.hohenheim.server.instance;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.app.PutOnlineGroup;
import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.instance.ConsoleKind;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NetworkPosture;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.source.SiteSources;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DoubleField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.StringMapField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * A persistent development box: one container per workspace, on Docker or Incus, started
 * from a RUNTIME IMAGE, with a Hohenheim-owned host directory as its {@code /home/site}
 * and everything outside it disposable.
 *
 * AIDEV-NOTE: this is NOT {@link SystemContainerKind} with a mount. A system container is a
 * rootfs-persistent pet box (Proxmox-style) and stays its own kind; a workspace's rootfs is
 * DISPOSABLE and only its data volume survives, which is a different promise to the person
 * using it and a different reclaim story for the operator.
 *
 * AIDEV-NOTE: the identity a workspace runs as is a NUMBER and nothing else
 * ({@link WorkspaceUids}). Docker carries it in the container's {@code User} field, where it
 * is a HOST uid; Incus reaches it through the image's {@code hohenheim-init}, where it is a
 * NAMESPACE id and the host-side owner of the volume is {@code WorkspaceUids.incusHostUid}
 * of it. That difference is the runtimes', not a choice: the two AIDEV-NOTEs on
 * {@code IncusDefinitions.applyRunUser} record what was measured and why parity was
 * not worth what it costs the rest of the host.
 */
public final class WorkspaceKind implements InstanceKindHandler {

    public static final Identifier ID = HohenheimIds.id("workspace");
    // Previews build applications only (PreviewQuota refuses any other owner), so a workspace offers none.
    public static final Schema SETTINGS_SCHEMA = GitSourceSchema.addTo(new Schema(),
        EnumSet.of(GitSourceSchema.Offer.BUILD_COMMAND, GitSourceSchema.Offer.BUILD_ENVIRONMENT));

    /** The one declared volume of every workspace, named in {@code instance_volumes}. */
    public static final String HOME_VOLUME = "home";

    /** Where {@link #HOME_VOLUME} is mounted; everything outside it is disposable. */
    public static final String HOME_PATH = "/home/site";

    /** What a workspace runs when it has no service to run; see {@link #startCommandOf}. */
    public static final String IDLE_COMMAND = "sleep infinity";

    /**
     * The DECLARED isolation profile: the same one every ordinary published image runs
     * under ({@link DockerContainerKind#HARDENING} documents why a capability profile is an
     * image-shape declaration, not a trust declaration).
     */
    public static final ContainerHardening.Profile HARDENING = ContainerHardening.SERVICE;

    /** Incus's spelling of the same declaration; the name IS the declaration there. */
    public static final ContainerHardening.Profile INCUS_HARDENING =
        new ContainerHardening.Profile("incus-unprivileged", List.of());

    /** Overrides the runtime image's default command; blank = the image decides. */
    public static final StringField START_COMMAND = SETTINGS_SCHEMA.addField(
        StringField.builder().name("start_command")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("start_command"))
            .help(HohenheimMicrocopy.HELP.of("start_command")).build());

    /** The port the workspace's process listens on, for readiness and for exposure. */
    public static final IntegerField CONTAINER_PORT = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("container_port")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("container_port"))
            .help(HohenheimMicrocopy.HELP.of("instance_container_port")).build());

    // AIDEV-NOTE: there is deliberately no build_command field HERE. GitSourceSchema
    // already declares one and this schema is built from it, so a second declaration is a
    // duplicate key the schema refuses at class load. What the workspace adds is the
    // MEANING: buildCommandOf falls back to the runtime image's default_build_command.

    /** Size cap of the home volume in MB; blank leaves the declaration's own quota. */
    public static final IntegerField HOME_QUOTA_MB = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("home_quota_mb")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("home_quota"))
            .help(HohenheimMicrocopy.HELP.of("home_quota")).byteSize(ByteUnit.MEGABYTE).build());

    // secret(): redacted on derived surfaces, masked in forms, kept on blank submit.
    public static final StringMapField ENVIRONMENT_VARIABLES = SETTINGS_SCHEMA.addField(
        InstanceKindFields.environmentVariables());

    public static final IntegerField MEMORY_LIMIT_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryLimit());

    public static final IntegerField MEMORY_RESERVED_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryReserved());

    public static final DoubleField CPU_LIMIT = SETTINGS_SCHEMA.addField(InstanceKindFields.cpuLimit());

    /** Which console the start command gets; {@link ConsoleKind} is the vocabulary's home. */
    public static final EnumField CONSOLE_KIND = SETTINGS_SCHEMA.addField(InstanceKindFields.consoleKind());

    /** On an Incus server, the storage pool its disk is made on, chosen at create ({@link GuestStoragePool}). */
    public static final StringField STORAGE_POOL = SETTINGS_SCHEMA.addField(GuestStoragePool.field());

    /** Where it comes back after its server started ({@link StartOrder}). */
    public static final IntegerField START_ORDER = SETTINGS_SCHEMA.addField(StartOrder.orderField());

    /** The wait after it came up before the next app starts ({@link StartOrder}). */
    public static final IntegerField START_WAIT = SETTINGS_SCHEMA.addField(StartOrder.waitField());

    /**
     * On a Docker server, the size of its /dev/shm inside its memory; a server of another runtime is refused
     * ({@link InstanceDeclarations#requireNoShmOnIncus}).
     */
    public static final IntegerField SHM_SIZE_MB = SETTINGS_SCHEMA.addField(
        InstanceKindFields.shmSize(HohenheimMicrocopy.HELP.of("workspace_shm_size")));

    /**
     * The most processes it may hold: on a Docker server also above that server's default, on an Incus server its
     * {@code limits.processes}. The last field, so the fields before it keep their places.
     */
    public static final IntegerField PROCESS_LIMIT = SETTINGS_SCHEMA.addField(
        InstanceKindFields.processLimit(HohenheimMicrocopy.HELP.of("workspace_process_limit")));

    /** Whether its backups and snapshots copy its folders while it runs ({@link BackupWhileRunning}). */
    public static final BooleanField BACKUP_WHILE_RUNNING =
        SETTINGS_SCHEMA.addField(InstanceKindFields.backupWhileRunning());

    // What a person DECIDES when creating a workspace is where the code comes from, what
    // builds it, what starts it and which port it serves. Everything else has a working
    // default, so it folds -- in NAMED sections, because a fold whose header says "Build"
    // is browsable and one that says "Advanced" is a drawer. The home cap folds WITH the
    // other ceilings: blank means the declaration's own quota, which makes it a limit and
    // not a decision, and it was the only ceiling in the form rendered outside a fold.
    //
    // AIDEV-NOTE: declared here, after the fields, because Schema.addSection validates
    // membership against the fields declared SO FAR. The git half's members come from
    // GitSourceSchema's own groups, so a field added there lands in the same fold for
    // every kind that hosts it.
    static {
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.open(HohenheimFormSections.SOURCE, List.of(
            GitSourceSchema.REPOSITORY_URL, GitSourceSchema.PROVIDER_ID, GitSourceSchema.REPOSITORY,
            GitSourceSchema.BRANCH, GitSourceSchema.BUILD_COMMAND)));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.open(HohenheimFormSections.START, List.of(
            START_COMMAND.getName(), CONTAINER_PORT.getName())));
        SETTINGS_SCHEMA.addSection(
            HohenheimFormSections.collapsed(HohenheimFormSections.BUILD, GitSourceSchema.BUILD_DETAIL));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.DEPLOYMENT,
            HohenheimFormSections.join(GitSourceSchema.DELIVERY, GitSourceSchema.PREVIEWS)));
        SETTINGS_SCHEMA.addSection(
            HohenheimFormSections.collapsed(HohenheimFormSections.RUNTIME,
                HohenheimFormSections.limitsNote(), List.of(
                HOME_QUOTA_MB.getName(), ENVIRONMENT_VARIABLES.getName(),
                MEMORY_RESERVED_MB.getName(), MEMORY_LIMIT_MB.getName(), SHM_SIZE_MB.getName(), CPU_LIMIT.getName(),
                PROCESS_LIMIT.getName(), CONSOLE_KIND.getName(), STORAGE_POOL.getName())));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.serverStart());
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.backups());
    }

    @Override public @NonNull Identifier typeId() { return ID; }

    /** Its home has been a Hohenheim folder since the kind exists; never a named volume. */
    @Override public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.NONE; }

    @Override public @NonNull String getDisplayName() { return "Workspace"; }

    @Override public Icon getIcon() { return Icon.of("code"); }

    @Override public PutOnlineGroup putOnlineGroup() { return PutOnlineGroup.MACHINE; }

    /** A workspace that names a repository deploys that code: checkout, build, restart (WorkspaceBuilds). */
    @Override public boolean deploysSource(@NonNull Row instance) {
        return instance.get(InstanceModel.SETTINGS) instanceof Map<?, ?> map
            && SiteSources.hasRepository(RawValues.map(map));
    }

    /** Its source checks out and builds inside its own container, never as a release. */
    @Override public @NonNull GitSourceLane gitSourceLane() { return GitSourceLane.IN_PLACE; }

    @Override public BadgeColor color() { return ColorHue.VIOLET; }

    @Override public Schema getSchema() { return SETTINGS_SCHEMA; }

    /** The operator picks the runtime; the kind runs on both. */
    @Override public @NonNull Set<String> supportedRuntimes() {
        return Set.of(HostModel.RUNTIME_DOCKER, HostModel.RUNTIME_INCUS);
    }

    /** A userland plus an editor's language server: measurably more than a bare service. */
    @Override public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
        return 1024;
    }

    /** Mounts every declared volume plus its {@code home}; placement demands quota for them. */
    @Override public boolean supportsVolumes() { return true; }

    /** A Docker container or an unprivileged system container: neither root may remount (InstanceKindHandler). */
    @Override public boolean keepsMountsReadOnly(@NonNull Map<String, Object> settings) { return true; }
    @Override public boolean writesAsServerNumbers(@NonNull Map<String, Object> settings) { return true; }

    /**
     * The volume root's quota, and on an Incus server its storage pool ({@link IncusSpecs#requirePoolPlaceable}); a
     * pool named for a Docker server is refused, since a Docker server has none, and a shared memory size for an Incus
     * server, whose driver mounts none.
     */
    @Override
    public void requirePlaceableOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                   boolean declaresVolumes) {
        InstanceKindHandler.super.requirePlaceableOn(serverName, settings, declaresVolumes);
        if (HostModel.RUNTIME_INCUS.equals(runtimeOf(serverName))) {
            IncusSpecs.requirePoolPlaceable(serverName, settings);
            InstanceDeclarations.requireNoShmOnIncus(serverName, settings);
        } else if (GuestStoragePool.declaredIn(settings) != null) {
            throw Violations.ofField(InstanceModel.SETTINGS.getName() + "." + GuestStoragePool.SETTING,
                GuestStoragePool.declaredIn(settings),
                HohenheimMicrocopy.VIOLATIONS.of("storage_pool_not_incus").withArg("server", serverName));
        }
    }

    /** Runs inside a runtime image; {@link RuntimeImages#requireFor} refuses without one. */
    @Override public boolean usesRuntimeImage() { return true; }

    /** And it is not optional: there is nothing for a workspace to run inside otherwise. */
    @Override public boolean requiresRuntimeImage() { return true; }

    /** Its container port is exposable through a site's {@code instance} upstream. */
    @Override public boolean supportsSiteUpstream() { return true; }

    /**
     * Docker or Incus, decided by the HOST's declared runtime -- the one kind that reads it,
     * because it is the one kind that runs on both.
     */
    @Override
    public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {

        if (HostModel.RUNTIME_INCUS.equals(runtimeOf(serverName))) {
            // OPEN egress and the tenant-range denies, the SystemContainerKind stance: a
            // workspace fetches its own dependencies by definition.
            return new IncusInstanceRuntime(new HostService().incusClientFor(serverName),
                Egress.OPEN, IncusWorkloadType.CONTAINER, serverName);
        }

        // AIDEV-NOTE: the STREAMING transport is threaded in only here, and only for this
        // kind, because this is the one kind whose workloads run as a non-root uid -- the
        // gate that makes an interactive shell defensible at all (see InstanceShell). Every
        // other Docker kind runs as root in its container and its shell is refused by name
        // long before a runtime could be asked for a pseudo-terminal.
        HostService servers = new HostService();
        return new DockerInstanceRuntime(servers.clientFor(serverName),
            WorkloadNetworkPolicy.forHost(serverName),
            NetworkPosture.PRIVATE, Egress.OPEN, servers.transportFor(serverName), serverName);
    }

    @Override
    public @NonNull InstanceSpec specFor(int instanceId, @NonNull Map<String, Object> settings) {

        Row instance = requireInstance(instanceId);
        Row image = RuntimeImages.declaredBy(instance);
        String serverName = HostModel.canonicalNameOf(instance.get(InstanceModel.HOST_ID));
        String runtime = runtimeOf(serverName);
        boolean incus = HostModel.RUNTIME_INCUS.equals(runtime);

        int uid = WorkspaceUids.forInstance(instanceId);
        String startCommand = startCommandOf(settings, image);

        Map<String, String> env = new LinkedHashMap<>(
            EnvVars.toMap(settings.get(ENVIRONMENT_VARIABLES.getName())));

        // AIDEV-NOTE: the mounted SET is derived here and MATERIALIZED in prepareForDeploy,
        // both from InstanceVolumes.declaredMounts -- one derivation, so a volume the
        // operator declares is a volume the container actually mounts. Until 2026-08-23
        // this was a hardcoded single-entry map while prepareForDeploy created, quota'd and
        // chowned every declaration and threw the result away: every volume but `home` was
        // listed in the Volumes tab with a usage figure while the container wrote to its
        // ephemeral rootfs at that path, and lost it on the next deploy.
        //
        // AIDEV-NOTE: `home` IS an ordinary declared row (ensureHomeDeclared), but it is
        // ensured in prepareForDeploy, which the deploy funnel calls AFTER it resolved the
        // spec -- so a workspace's FIRST deploy has no home row yet and the union below is
        // what makes the home mount unconditional. It is added last on purpose: the kind
        // decides where home lives (HOHENHEIM_WORKDIR, the checkout path and the shell all
        // spell HOME_PATH), so an edited container_path on that row never moves it.
        Map<String, String> binds = InstanceVolumes.workloadMounts(instanceId);
        InstanceVolumes.addMount(binds,
            InstanceVolumes.hostPathOrPlacement(instanceId, HOME_VOLUME), HOME_PATH);

        InstanceSpec.Builder spec = InstanceSpec.forInstance(instanceId, RuntimeImages.referenceFor(image, runtime),
                settings, defaultFootprintMb(settings), incus ? INCUS_HARDENING : HARDENING)
            .binds(binds)
            .publication(publicationOf(settings, image))
            .runUser(uid)
            .home(HOME_PATH)
            .tty(ConsoleKind.requireDeclared(settings).interactive())
            // A write refuses it for an Incus server; one that got past is refused by name by its driver (SpecFeature).
            .tmpfs(ResourceLimits.fromSettings(settings).sharedMemory());

        if (incus) {
            // The image lives in the HOST's own store (RuntimeImages converts it there),
            // so it is never fetched from simplestreams -- an origin of CATALOG would send
            // the daemon looking for `hohenheim/...` on the public image server.
            spec.imageOrigin(ImageOrigin.PREPARED);
            // Incus execs /sbin/init, so the start command and the identity travel in the
            // container environment for the image's hohenheim-init to read. The driver
            // turns runUser() into the raw.idmap and the init.cmd override.
            env.put("HOHENHEIM_START_COMMAND", startCommand);
            env.put(IncusInstanceRuntime.RUN_UID_VARIABLE, String.valueOf(uid));
            env.put("HOHENHEIM_WORKDIR", HOME_PATH);
        } else {
            // Docker starts the command itself, under the image's tini entrypoint.
            spec.command(List.of("bash", "-lc", startCommand));
        }

        return spec.env(env).storagePool(GuestStoragePool.declaredIn(settings))
            .dataDisksGb(incus ? InstanceDevices.diskSizesOf(instanceId) : Map.of()).build();
    }

    /**
     * Its handle and its owner labels: its home is a folder, so a removal reads nothing more of its spec.
     *
     * AIDEV-NOTE: never {@link #specFor}, which reads the live record and its runtime image: a record in the trash is
     * not live, and names no image any more once that was deleted (InstanceCatalogGuards). Found on Feeny 2026-12-24:
     * a deleted workspace's delete for good was refused "App #21 does not exist (or was deleted)", so it stayed in
     * the trash for ever.
     */
    @Override
    public @NonNull InstanceSpec storedSpecFor(int instanceId, @NonNull Map<String, Object> settings) {
        return InstanceSpec.forInstance(instanceId, "", settings, defaultFootprintMb(settings), HARDENING).build();
    }

    /**
     * Materialize every declared volume with its quota and its ownership.
     *
     * AIDEV-NOTE: the funnel calls this BETWEEN resolving the spec and creating the
     * container ({@code InstanceService.deployWorkloadNow}), which is the ordering the
     * mounts depend on: a bind whose source does not exist yet is created root-owned by the
     * daemon, so every directory the spec names must exist, be quota'd and be chowned
     * before the create. The returned map is deliberately not re-read here -- specFor
     * derives the identical set from the same declarations. A workspace's home is its own uid's and takes no image
     * files, so no folder is reported made.
     */
    @Override
    public @NonNull Map<String, String> prepareForDeploy(int instanceId, @NonNull String serverName,
                                                         @NonNull Map<String, Object> settings) {

        requireInstance(instanceId);

        ensureHomeDeclared(instanceId, settings);
        InstanceVolumes.mountsFor(instanceId, serverName, volumeOwnerUid(instanceId, serverName));
        return Map.of();
    }

    /** Its runtime image built on the host when that lacks it. */
    @Override
    public boolean prepareImage(int instanceId, @NonNull String serverName, @NonNull Map<String, Object> settings,
                                @NonNull Consumer<Microcopy> said) {
        RuntimeImages.ensurePresent(RuntimeImages.declaredBy(requireInstance(instanceId)), serverName,
            runtimeOf(serverName), said);
        return true;
    }

    /** Its runtime image built on the host, as {@link #prepareImage} builds it there, when the host lacks it. */
    @Override
    public @Nullable HostPreparation missingImageOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                                    @Nullable Row runtimeImage) {
        return runtimeImage == null ? null : RuntimeImages.missingOn(runtimeImage, serverName, runtimeOf(serverName));
    }

    @Override
    public @NonNull Integer volumeOwnerUid(int instanceId, @NonNull String serverName) {
        int uid = WorkspaceUids.forInstance(instanceId);
        if (HostModel.RUNTIME_INCUS.equals(runtimeOf(serverName))) {
            // The uid the WORKLOAD runs as is a namespace id there; the directory on the
            // host has to belong to the host uid that namespace id maps to.
            Row server = Models.get(HostModel.class).findByName(serverName);
            if (server != null) {
                return WorkspaceUids.incusHostUid(uid,
                    WorkspaceUids.incusSubuidBase(serverName, HostShell.forHost(server)));
            }
        }
        return uid;
    }

    /**
     * Declare the {@code home} volume if it is not declared yet, and keep its quota in step
     * with the settings.
     *
     * AIDEV-NOTE: the home volume is a REAL {@code instance_volumes} row, not a special
     * case in the mount code. That is what gives a workspace the volumes tab, the usage
     * figure, the snapshot and the quota every other volume has, with nothing written twice.
     */
    public static void ensureHomeDeclared(int instanceId, @NonNull Map<String, Object> settings) {
        Long quota = null;
        if (settings.get("home_quota_mb") instanceof Number number && number.intValue() > 0) {
            quota = ByteUnit.MEGABYTE.bytes(number.longValue());
        }
        InstanceVolumes.declare(instanceId, HOME_VOLUME, HOME_PATH, quota, true);
    }

    /**
     * The command the workspace supervises: the instance's override, else the image's.
     *
     * AIDEV-NOTE: a workspace that DECLARES a repository runs its command IN THE CHECKOUT,
     * and idles until there is one. Both halves are load-bearing. The build command already
     * runs in {@code WorkspaceBuilds.CHECKOUT_PATH}, so a start command left one directory
     * up would build the app in one place and start it in another; and the deploy's own
     * checkout is an exec INSIDE this container, so a first start that ran the declared
     * command against an empty home would exit and take the container -- and the exec about
     * to fill it -- with it. A workspace with no repository is untouched: it starts exactly
     * what it always did, in the image's own workdir.
     */
    public static @NonNull String startCommandOf(@NonNull Map<String, Object> settings,
                                          @NonNull Row image) {
        String command = declaredStartCommandOf(settings, image);
        if (!SiteSources.hasRepository(settings)) {
            return command;
        }
        String checkout = HostShell.quote(WorkspaceBuilds.CHECKOUT_PATH);
        // exec, twice, because PID 1 is the process a stop signals: a non-interactive bash
        // waiting on a forked child never forwards SIGTERM to it, so every graceful stop
        // would be a hard kill wearing a ten-second delay. The inner `bash -lc` is what the
        // command already ran under, so a compound command behaves exactly as it did.
        return "if [ ! -d " + checkout + " ]; then exec " + IDLE_COMMAND + "; fi;"
            + " cd " + checkout + "; exec /bin/bash -lc "
            + HostShell.quote(command);
    }

    /** What the record and the image say to run, before the source lane wraps it. */
    private static @NonNull String declaredStartCommandOf(@NonNull Map<String, Object> settings,
                                                          @NonNull Row image) {
        String declared = trimmed(settings.get("start_command"));
        if (!declared.isEmpty()) {
            return declared;
        }
        String fromImage = trimmed(image.get(RuntimeImageModel.DEFAULT_COMMAND));
        // A runtime image with no default command is a userland to live in, not a service:
        // it idles so the shell and the files tab have something to attach to.
        return fromImage.isEmpty() ? IDLE_COMMAND : fromImage;
    }

    /** The build command run inside the workspace: the instance's override, else the image's. */
    public static @NonNull String buildCommandOf(@NonNull Map<String, Object> settings,
                                          @NonNull Row image) {
        String declared = trimmed(settings.get(GitSourceSchema.BUILD_COMMAND));
        if (!declared.isEmpty()) {
            return declared;
        }
        return trimmed(image.get(RuntimeImageModel.DEFAULT_BUILD_COMMAND));
    }

    /** Loopback publication of the declared port, else the runtime image's default port. */
    static @Nullable PortPublication publicationOf(@NonNull Map<String, Object> settings,
                                                   @NonNull Row image) {
        Integer port = null;
        if (settings.get("container_port") instanceof Number number && number.intValue() > 0) {
            port = number.intValue();
        } else if (image.get(RuntimeImageModel.DEFAULT_PORT) instanceof Integer fallback
                && fallback > 0) {
            port = fallback;
        }
        return port == null
            ? null : new PortPublication(port, PortPublication.TCP, false, null, null);
    }

    /** The instance record, or the same refusal every other lookup of it gives. */
    private static @NonNull Row requireInstance(int instanceId) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        if (instance == null) {
            throw InstanceOperationLock.notFound(instanceId);
        }
        return instance;
    }

    /** The DECLARED runtime of a host; an unknown host folds to Docker, as resolve does. */
    static @NonNull String runtimeOf(@NonNull String serverName) {
        Row server = Models.get(HostModel.class).findByName(serverName);
        return server == null ? HostModel.RUNTIME_DOCKER : HostModel.runtimeOf(server);
    }
}
