package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.app.PutOnlineGroup;
import be.elevenways.hohenheim.app.PutOnlineReach;
import be.elevenways.hohenheim.instance.ConsoleKind;
import be.elevenways.hohenheim.instance.DeviceHolder;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.docker.CapabilitiesField;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.ContainerSettings;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.server.util.CommandWords;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DoubleField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.StringMapField;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The first instance kind: a Docker container on an inventoried host. The kind key is
 * deliberately {@code docker_container}, not {@code docker} -- kind is the ONE
 * discriminator, so it must leave room for {@code system_container} and {@code vm}
 * without a second runtime field.
 */
public final class DockerContainerKind implements InstanceKindHandler {

    public static final Identifier ID = HohenheimIds.id("docker_container");
    public static final Schema SETTINGS_SCHEMA = new Schema();

    /**
     * The DECLARED isolation profile of this kind: drop ALL, add back the five
     * capabilities an ordinary published image needs to chown its data directory and
     * drop to a service user.
     *
     * AIDEV-NOTE: a capability profile is an IMAGE-SHAPE declaration, not a trust
     * declaration -- read it that way or the next reader will conclude we decided
     * tenants are trusted. This kind runs generic tenant-supplied images and it declares
     * the same profile as stacks, managed databases and Docker sites for exactly one
     * reason: ordinary container images are all built the same way. Measured 2026-08-03:
     * postgres:17-alpine as an instance under STRICT dies at entrypoint with
     * "chmod: /var/lib/postgresql/data: Operation not permitted" / "error: failed
     * switching to 'postgres': operation not permitted", which is the archetypal
     * game-server image shape this tier exists to run. The trust-independent floor is
     * unchanged and is where the tenant-vs-operator boundary actually lives: drop-ALL as
     * the base, no-new-privileges, the pids cap, and the structural refusals in
     * {@link ContainerHardening#PERMITTED_KEYS} (Privileged, host namespaces, host bind
     * mounts, devices, sysctls, UsernsMode). The rest of that boundary -- per-tenant
     * network policy -- is NOT BUILT; do not read this constant as a substitute for it.
     * A future kind whose image shape is genuinely narrower declares its own profile
     * here rather than widening or narrowing this one to make one image work.
     */
    public static final ContainerHardening.Profile HARDENING = ContainerHardening.SERVICE;

    // A container never builds: its image and tag say so in their own words, not the shared build-aware ones.
    public static final StringField IMAGE = SETTINGS_SCHEMA.addField(
        InstanceKindFields.image(HohenheimMicrocopy.HELP.of("docker_container_image")));

    public static final StringField TAG = SETTINGS_SCHEMA.addField(
        StringField.builder().name("tag").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("image_tag"))
            .help(HohenheimMicrocopy.HELP.of("docker_container_image_tag")).build());

    public static final StringField COMMAND = SETTINGS_SCHEMA.addField(
        StringField.builder().name("command").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("container_command"))
            .help(HohenheimMicrocopy.HELP.of("container_command")).validator(CommandWords::refuseUnbalanced).build());

    // The port requirement lives HERE, in the kind settings (and therefore in every
    // template's settings baseline): container_port names the port, the two enums below
    // declare its protocol and exposure, host_port optionally fixes the host-side number.
    public static final IntegerField CONTAINER_PORT = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("container_port").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("container_port"))
            .help(HohenheimMicrocopy.HELP.of("instance_container_port")).build());

    /** {@link #PORT_EXPOSURE}: published on 127.0.0.1 only (the default, the safe posture). */
    public static final String EXPOSURE_LOOPBACK = "loopback";

    /** {@link #PORT_EXPOSURE}: published on 0.0.0.0 -- a DELIBERATE, declared decision. */
    public static final String EXPOSURE_PUBLIC = "public";

    // Loopback/tcp/no-fixed-port = record-after ephemeral (unchanged behaviour); any
    // other combination derives the PRE-ALLOCATION strategy (claim before create).
    public static final EnumField PORT_PROTOCOL = SETTINGS_SCHEMA.addField(
        EnumField.builder("port_protocol").inputName("protocol")
            .value("tcp", v -> v.displayName("TCP").icon("right-left")
                .label(HohenheimMicrocopy.PORT_PROTOCOL.of("tcp")))
            .value("udp", v -> v.displayName("UDP").icon("paper-plane")
                .label(HohenheimMicrocopy.PORT_PROTOCOL.of("udp")))
            .defaultValue("tcp")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("port_protocol"))
            .help(HohenheimMicrocopy.HELP.of("port_protocol"))
            .build());

    public static final EnumField PORT_EXPOSURE = SETTINGS_SCHEMA.addField(
        EnumField.builder("port_exposure")
            .value(EXPOSURE_LOOPBACK, v -> v.displayName("Loopback only").icon("house-lock")
                .label(HohenheimMicrocopy.PORT_EXPOSURE.of("loopback"))
                .color(ColorHue.TEAL))
            .value(EXPOSURE_PUBLIC, v -> v.displayName("Public").icon("globe")
                .label(HohenheimMicrocopy.PORT_EXPOSURE.of("public"))
                .color(ColorHue.ORANGE))
            .defaultValue(EXPOSURE_LOOPBACK)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("port_exposure"))
            .help(HohenheimMicrocopy.HELP.of("port_exposure"))
            .build());

    // Optional fixed host port; declaring one always pre-allocates it in the ledger.
    public static final IntegerField HOST_PORT = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("host_port").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("host_port"))
            .help(HohenheimMicrocopy.HELP.of("host_port")).build());

    // The ports a service publishes on every address of its host, by name (a game server's game and query ports);
    // a template declares them, putting it online writes the host port each was given.
    public static final StringMapField PUBLISHED_PORTS = SETTINGS_SCHEMA.addField(InstanceKindFields.publishedPorts());

    public static final StringField SRV_SERVICE = SETTINGS_SCHEMA.addField(InstanceKindFields.srvService());

    /** The app's own game package ({@link GamePackages}); absent, it draws from its template's. */
    public static final TextField GAME_PACKAGE = SETTINGS_SCHEMA.addField(GamePackages.field());

    // secret(): redacted on derived surfaces, masked in forms, kept on blank submit.
    public static final StringMapField ENVIRONMENT_VARIABLES = SETTINGS_SCHEMA.addField(
        InstanceKindFields.environmentVariables());

    public static final IntegerField MEMORY_LIMIT_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryLimit());

    public static final IntegerField MEMORY_RESERVED_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryReserved());

    public static final DoubleField CPU_LIMIT = SETTINGS_SCHEMA.addField(InstanceKindFields.cpuLimit());

    /** Which console the primary process gets; {@link ConsoleKind} is the vocabulary's home. */
    public static final EnumField CONSOLE_KIND = SETTINGS_SCHEMA.addField(InstanceKindFields.consoleKind());

    /** Whether the app opens on its Play page ({@link InstanceKindFields#PLAY_PAGE}), a game template's declaration. */
    public static final BooleanField PLAY_PAGE = SETTINGS_SCHEMA.addField(InstanceKindFields.playPage());

    /** How the app stops gracefully, set on the app ({@link WorkloadStop} reads it before its template's). */
    public static final StringField STOP_COMMAND = SETTINGS_SCHEMA.addField(InstanceKindFields.stopCommand());

    public static final IntegerField STOP_GRACE = SETTINGS_SCHEMA.addField(InstanceKindFields.stopGrace());

    /** The swap it may use beyond its memory, Docker's own {@code --memory-swap} ({@link InstanceKindFields}). */
    public static final IntegerField SWAP_LIMIT_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.swapLimit());

    /** Where it comes back after its server started ({@link StartOrder}). */
    public static final IntegerField START_ORDER = SETTINGS_SCHEMA.addField(StartOrder.orderField());

    /** The wait after it came up before the next app starts ({@link StartOrder}). */
    public static final IntegerField START_WAIT = SETTINGS_SCHEMA.addField(StartOrder.waitField());

    /** What its image needs beyond {@link #HARDENING} to start ({@link CapabilitiesField}), a stack service's field. */
    public static final CapabilitiesField CAPABILITIES = SETTINGS_SCHEMA.addField(CapabilitiesField.field(HARDENING));

    /** The size of its /dev/shm inside its memory, a tmpfs mounted there ({@code ResourceLimits.sharedMemory}). */
    public static final IntegerField SHM_SIZE_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.shmSize());

    /**
     * The most processes it may hold, stamped by {@code ContainerHardening} also above the server's default; the last
     * field, so the fields before it keep their places.
     */
    public static final IntegerField PROCESS_LIMIT = SETTINGS_SCHEMA.addField(
        InstanceKindFields.processLimit(HohenheimMicrocopy.HELP.of("container_process_limit")));

    /** Whether its backups and snapshots copy its folders while it runs ({@link BackupWhileRunning}). */
    public static final BooleanField BACKUP_WHILE_RUNNING =
        SETTINGS_SCHEMA.addField(InstanceKindFields.backupWhileRunning());

    // Image, tag, command, port and what the container carries are the create decisions;
    // HOW the port is published and what it may consume have safe defaults and fold.
    // AIDEV-NOTE: after the fields -- Schema.addSection validates membership eagerly.
    static {
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.PORTS,
            HohenheimFormSections.portsNote(WorkloadIsolation.SHARED_KERNEL),
            List.of(PORT_PROTOCOL.getName(), PORT_EXPOSURE.getName(), HOST_PORT.getName(), PUBLISHED_PORTS.getName(),
                SRV_SERVICE.getName())));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.LIMITS,
            HohenheimFormSections.limitsNote(),
            List.of(MEMORY_RESERVED_MB.getName(), MEMORY_LIMIT_MB.getName(), SWAP_LIMIT_MB.getName(),
                SHM_SIZE_MB.getName(), CPU_LIMIT.getName(), PROCESS_LIMIT.getName())));
        // The console shape has a working default (plain); a TUI workload opts in. A game opens on its Play page. How
        // it stops has a working default too (its stop signal, then the default grace).
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.RUNTIME,
            List.of(CONSOLE_KIND.getName(), PLAY_PAGE.getName(), GAME_PACKAGE.getName(), STOP_COMMAND.getName(),
                STOP_GRACE.getName(), CAPABILITIES.getName())));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.serverStart());
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.backups());
    }

    @Override
    public @NonNull Identifier typeId() { return ID; }

    /** An older Hohenheim mounted its settings' volumes as named volumes {@code <handle>-vol-<name>}. */
    @Override
    public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.MOVED; }

    @Override
    public @NonNull String getDisplayName() { return "Docker container"; }

    @Override
    public Icon getIcon() { return Icon.of("box"); }

    @Override public PutOnlineGroup putOnlineGroup() { return PutOnlineGroup.OWN_CODE; }

    /** An image's name and tag ("Image nginx:1.27"), Docker beside it. */
    @Override
    public @NonNull Microcopy madeFrom(@NonNull Map<String, Object> settings) {
        String image = trimmed(settings.get(IMAGE.getName()));
        String tag = trimmed(settings.get(TAG.getName()));
        return HohenheimMicrocopy.APP_LIST.of("made_from_image")
            .withArg("image", tag.isEmpty() ? image : image + ":" + tag);
    }

    @Override
    public @NonNull Microcopy madeFromNote() {
        return HohenheimMicrocopy.APP_LIST.of("made_from_docker");
    }

    @Override
    public BadgeColor color() { return ColorHue.BLUE; }

    @Override
    public Schema getSchema() { return SETTINGS_SCHEMA; }

    /** A published container port is exposable through a site's {@code instance} upstream. */
    @Override public boolean supportsSiteUpstream() { return true; }

    /** Its {@code container_port}: the one port the routing tier reaches, published or on its own network. */
    @Override
    public @Nullable Integer appPort(@NonNull Map<String, Object> settings) {
        return settings.get(CONTAINER_PORT.getName()) instanceof Number port && port.intValue() > 0
            ? port.intValue() : null;
    }

    /** Made by Docker with the server's device files: a shared graphics card and device files, at its next restart. */
    @Override
    public @NonNull DeviceHolder deviceHolder() { return DeviceHolder.PROGRAM_CONTAINER; }

    /** A container that publishes ports of its own is a service reached on them; any other is a website. */
    @Override
    public @NonNull PutOnlineReach reachOf(@NonNull Map<String, Object> settings) {
        return PublishedPort.declaredIn(settings) ? PutOnlineReach.PORTS : PutOnlineReach.WEBSITE;
    }

    /** A container image is put online as a website, or as a service reached on ports it publishes. */
    @Override
    public @NonNull List<PutOnlineReach> putOnlineReaches() {
        return List.of(PutOnlineReach.WEBSITE, PutOnlineReach.PORTS);
    }

    @Override
    public @NonNull List<String> portSettings() {
        return List.of(CONTAINER_PORT.getName(), PORT_PROTOCOL.getName(), PORT_EXPOSURE.getName(), HOST_PORT.getName(),
            PUBLISHED_PORTS.getName());
    }

    /** Its named published ports and its one container port's publication, which a running app takes when saved. */
    @Override
    public @Nullable Object publishedPorts(@NonNull Map<String, Object> settings) {
        Object single;
        try {
            single = publicationOf(settings);
        } catch (Violations halfDeclared) {
            single = List.of(String.valueOf(settings.get(PORT_PROTOCOL.getName())),
                String.valueOf(settings.get(PORT_EXPOSURE.getName())), String.valueOf(settings.get(HOST_PORT.getName())));
        }
        return Arrays.asList(InstanceKindHandler.super.publishedPorts(settings), single);
    }

    @Override
    public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
        return DockerInstanceRuntime.onHost(serverName, Egress.OPEN);
    }
    /**
     * Its volumes are its declared host folders ({@link InstanceVolumes}), bound into the container; it keeps the
     * owners its files carry, so the folders are never given to one uid. An app whose connection is a network of one's
     * own publishes no app port: the routing tier reaches its container port on its address there.
     */
    @Override
    public @NonNull InstanceSpec specFor(int instanceId, @NonNull Map<String, Object> settings) {
        return ContainerSettings.spec(instanceId, settings, defaultFootprintMb(settings),
                CapabilitiesField.resolved(HARDENING, "app " + instanceId, settings))
            .binds(InstanceVolumes.workloadMounts(instanceId))
            .deviceFiles(InstanceDevices.deviceFilesOf(instanceId))
            .publications(publicationsOf(settings, OwnNetworks.connectionOf(instanceId) != null))
            .build();
    }

    /** Its volumes mount into its container; placement demands quota only for an app that declares one. */
    @Override public boolean supportsVolumes() { return true; }

    /** Its root holds no CAP_SYS_ADMIN to remount with (ContainerHardening). */
    @Override public boolean keepsMountsReadOnly(@NonNull Map<String, Object> settings) { return true; }
    @Override public boolean writesAsServerNumbers(@NonNull Map<String, Object> settings) { return true; }

    /**
     * A container app that declares no volume places on any host; one that declares a volume needs a host whose volume
     * root can quota and snapshot (coordinator's ruling 2026-12-01).
     */
    @Override
    public void requirePlaceableOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                   boolean declaresVolumes) {
        InstanceKindHandler.requireFolderStorageWhenDeclared(serverName, this.getLabel(), declaresVolumes);
    }

    /**
     * Materialize every declared volume on the host before the container binds it, after refusing an app whose named
     * volumes are not moved yet ({@link ContainerVolumeMoves}) or whose declared capabilities no deploy could honour.
     *
     * @return the folders never filled from the image, whoever made them (a template, volume_set, the Volumes tab):
     *     their first use is this deploy's, once (the volume's recorded fill)
     */
    @Override
    public @NonNull Map<String, String> prepareForDeploy(int instanceId, @NonNull String serverName,
                                                         @NonNull Map<String, Object> settings) {
        ContainerVolumeMoves.requireMoved(this, instanceId, settings);
        CapabilitiesField.requireDeclarable(HARDENING, settings);
        InstanceVolumes.materializeAll(instanceId, serverName, null);
        return InstanceVolumes.unfilled(instanceId);
    }

    /** Its image built there when it names a built-in runtime image this Hohenheim packages. */
    @Override
    public boolean prepareImage(int instanceId, @NonNull String serverName, @NonNull Map<String, Object> settings,
                                @NonNull Consumer<Microcopy> said) {
        Row builtin = RuntimeImages.builtinFor(ContainerSettings.imageReference(settings));
        if (builtin != null) {
            RuntimeImages.ensurePresent(builtin, serverName, HostModel.RUNTIME_DOCKER, said);
        }
        return builtin != null;
    }

    /**
     * Its image pulled onto the host's daemon, as the container's create pulls it, when that daemon lacks it; a built-in
     * runtime image's built there from its packaged context ({@link #prepareImage}), which no registry serves.
     */
    @Override
    public @Nullable HostPreparation missingImageOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                                    @Nullable Row runtimeImage) {
        String reference = ContainerSettings.imageReference(settings);
        Row builtin = RuntimeImages.builtinFor(reference);
        return builtin != null ? RuntimeImages.missingOn(builtin, serverName, HostModel.RUNTIME_DOCKER)
            : HostPreparation.dockerImage(serverName, reference);
    }

    /**
     * The routing tier's single publication, then every published port; an app reached on its own network publishes
     * no single port of the plain shape (TCP on loopback, no host port of its choosing), which is its app port there.
     *
     * AIDEV-NOTE: any other shape stays a publication on such an app, and its deploy refuses it in words
     * (DeployFailure.OWN_NETWORK_PORTS): a public, UDP or fixed host port promises a reach from outside the network
     * that nothing gives it.
     *
     * @param onItsNetwork whether its connection is a network of one's own ({@link OwnNetworks#connectionOf})
     * @throws Violations naming a half-declared single port or a published port that is no port spelling
     */
    static @NonNull List<PortPublication> publicationsOf(@NonNull Map<String, Object> settings,
                                                         boolean onItsNetwork) {
        List<PortPublication> publications = new ArrayList<>();
        PortPublication single = publicationOf(settings);
        if (single != null && !(onItsNetwork && reachedOnItsNetwork(single))) {
            publications.add(single);
        }
        for (PublishedPort port : PublishedPort.of(settings)) {
            publications.add(PortPublication.of(port));
        }
        return publications;
    }

    /** @return whether the single port is of the plain shape, which its own network's address serves as well */
    private static boolean reachedOnItsNetwork(@NonNull PortPublication single) {
        return !single.publicExposure() && PortPublication.TCP.equals(single.protocol())
            && single.declaredHostPort() == null;
    }

    @Override
    public @NonNull List<PortPublication> publishedOutsideItsNetwork(@NonNull Map<String, Object> settings) {
        List<PortPublication> publications = new ArrayList<>();
        PortPublication single = publicationOf(settings);
        if (single != null && !reachedOnItsNetwork(single)) {
            publications.add(single);
        }
        publications.addAll(InstanceKindHandler.super.publishedOutsideItsNetwork(settings));
        return publications;
    }

    /** An application container: its own userland and heap, nothing underneath it. */
    @Override
    public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
        return 512;
    }

    /**
     * Derive the declared publication from the kind settings.
     *
     * @throws Violations when protocol/exposure/host_port are declared without a
     *         container port -- half a declaration silently publishing nothing is the
     *         reports-success shape this codebase hunts by name
     */
    static @Nullable PortPublication publicationOf(@NonNull Map<String, Object> settings) {
        Object port = settings.get("container_port");
        Integer containerPort = port instanceof Number number && number.intValue() > 0
            ? number.intValue() : null;
        String protocol = trimmed(settings.get("port_protocol"));
        String exposure = trimmed(settings.get("port_exposure"));
        Object host = settings.get("host_port");
        Integer hostPort = host instanceof Number number && number.intValue() > 0
            ? number.intValue() : null;
        if (containerPort == null) {
            boolean declaresShape = "udp".equals(protocol)
                || EXPOSURE_PUBLIC.equals(exposure) || hostPort != null;
            if (declaresShape) {
                throw Violations.ofField("settings.container_port", null,
                    HohenheimMicrocopy.VIOLATIONS.of("port_shape_without_port"));
            }
            return null;
        }
        return new PortPublication(containerPort,
            "udp".equals(protocol) ? PortPublication.UDP : PortPublication.TCP,
            EXPOSURE_PUBLIC.equals(exposure), hostPort, null);
    }
}
