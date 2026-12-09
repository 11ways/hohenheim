package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.DeviceHolder;
import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.GuestNameServerChoice;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.server.network.GuestNameServers;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.app.PutOnlineGroup;
import be.elevenways.hohenheim.app.PutOnlineReach;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusMachineImport;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.cache.Cache;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DoubleField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.StringMapField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The second instance kind and the proof the driver seam is real: a SYSTEM CONTAINER
 * on an inventoried Incus host. The kind key rides the same ONE discriminator the
 * Docker kind established ({@code kind}), and {@link #supportedRuntimes()} is what keeps
 * placement honest -- an incus workload only ever lands on a host DECLARING the incus
 * runtime.
 */
public final class SystemContainerKind implements InstanceKindHandler {

    public static final Identifier ID = HohenheimIds.id("system_container");
    public static final Schema SETTINGS_SCHEMA = new Schema();

    /**
     * The DECLARED isolation profiles of this kind, expressed in the seam's hardening
     * vocabulary: the NAME is the declaration ({@code IncusInstanceRuntime} maps the
     * privileged one onto {@code security.privileged=true}), the Docker capability list
     * is empty because it does not apply to an Incus container.
     */
    public static final ContainerHardening.Profile UNPRIVILEGED =
        new ContainerHardening.Profile("incus-unprivileged", List.of());
    public static final ContainerHardening.Profile PRIVILEGED =
        new ContainerHardening.Profile(IncusInstanceRuntime.PROFILE_PRIVILEGED, List.of());

    /**
     * Unprivileged with a range of user numbers of its own ({@link #ISOLATED_IDS}): the NAME is the declaration, which
     * IncusDefinitions maps onto {@code security.idmap.isolated=true}.
     */
    public static final ContainerHardening.Profile ISOLATED =
        new ContainerHardening.Profile(IncusInstanceRuntime.PROFILE_ISOLATED, List.of());

    public static final StringField IMAGE = SETTINGS_SCHEMA.addField(
        StringField.builder().name(InstanceKindFields.IMAGE).label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("incus_image"))
            .help(HohenheimMicrocopy.HELP.of("incus_image")).build());

    /**
     * Where {@link #IMAGE} is resolved: the catalog over simplestreams, or an image
     * already in THIS host's own store (what a template capture publishes).
     *
     * AIDEV-NOTE: deliberately NOT offering {@code install_media}, unlike the VM kind's
     * otherwise identical field. A system container shares the host kernel and has no
     * firmware to boot an ISO with, and the driver refuses that combination by name --
     * an option here could only ever refuse.
     */
    public static final EnumField IMAGE_ORIGIN = SETTINGS_SCHEMA.addField(InstanceKindFields.imageOrigin(false));

    // secret(): redacted on derived surfaces, masked in forms, kept on blank submit.
    public static final StringMapField ENVIRONMENT_VARIABLES = SETTINGS_SCHEMA.addField(
        InstanceKindFields.environmentVariables());

    public static final IntegerField MEMORY_LIMIT_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryLimit());

    public static final IntegerField MEMORY_RESERVED_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryReserved());

    public static final DoubleField CPU_LIMIT = SETTINGS_SCHEMA.addField(InstanceKindFields.cpuLimit());

    /**
     * The container's own rootfs cap in GB; blank inherits the pool default. On btrfs
     * this is a qgroup limit -- real, but invisible to {@code df} inside the guest (see
     * {@link RootDisk}).
     */
    public static final IntegerField ROOT_DISK_GB = RootDisk.addTo(SETTINGS_SCHEMA);

    /**
     * The container's bandwidth ceiling in Mbit/s; blank leaves the wire unshaped. Only
     * the Incus kinds offer it, because only Incus has a per-NIC rate limiter to hand it
     * to (see {@link NetworkBandwidth}).
     */
    public static final IntegerField NETWORK_LIMIT_MBIT = NetworkBandwidth.addTo(SETTINGS_SCHEMA);

    /**
     * ADMIN-DECLARED escape hatch, unprivileged is the default: a privileged system
     * container's root is meaningfully closer to the HOST's root (threat model
     * boundary 1), and the help text says so in as many words. The instance settings
     * form is an admin surface (tenants see name + crash policy only), and templates
     * carry this flag as operator-approved settings.
     */
    public static final BooleanField PRIVILEGED_FLAG = SETTINGS_SCHEMA.addField(
        BooleanField.builder("privileged").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("incus_privileged"))
            .help(HohenheimMicrocopy.HELP.of("incus_privileged")).build());

    /**
     * Containers inside this one (Docker, the Proxmox "nesting" feature), off by default.
     *
     * AIDEV-NOTE: the daemon's {@code security.nesting} alone. Measured on daystrom 2026-12-04 (Incus 7.3, an
     * unprivileged debian/12 container, Docker 20.10): Docker ran hello-world WITH it and, on that host, also without
     * it, because daystrom has no AppArmor (lsm capability,landlock,lockdown,yama,bpf); there the switch only adds
     * the /dev/.lxc/proc and /dev/.lxc/sys mounts a nested Incus needs. On an AppArmor host it is what admits the
     * mounts Docker makes. No {@code security.syscalls.intercept.*} key was needed for Docker, so none is managed.
     * {@code /dev/fuse} and {@code /dev/net/tun} are in every container already (a fuse-overlayfs mount worked
     * unprivileged), so no device is declared for them. AIDEV-NOTE: so the Proxmox "FUSE" feature is no setting here.
     * Measured on daystrom 2026-12-05 (Incus 7.3, debian/12): unprivileged, unprivileged with nesting, privileged and
     * privileged with nesting each have /dev/fuse (the daemon's own optional lxc.mount.entry), and root and a plain
     * user each mounted fuse-overlayfs and read a file through it, no device and no security.syscalls.intercept key
     * set. Daystrom has no AppArmor; the daemon's container profile admits {@code mount fstype=fuse} and
     * {@code fuse.*} unconditionally (Incus internal/server/apparmor/instance_lxc.profile.go, "Handle fuse").
     */
    public static final BooleanField NESTING = SETTINGS_SCHEMA.addField(
        BooleanField.builder("nesting").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("nesting"))
            .help(HohenheimMicrocopy.HELP.of("nesting")).build());

    /**
     * Hidden behind its host (the default) or on its host's local network, the Proxmox shape: the VM's field and gate
     * ({@link GuestNetworkMode}, operator-only through TenantWrites), declared on this kind too.
     */
    public static final EnumField NETWORK_MODE = SETTINGS_SCHEMA.addField(GuestNetworkMode.field());

    /** The main NIC's fixed hardware address, what a LAN router reserves an address by ({@link GuestMacAddress}). */
    public static final StringField MAC_ADDRESS = SETTINGS_SCHEMA.addField(GuestMacAddress.field());

    /** Whether only what LISTED_PORTS lists reaches it while it is on the local network (PortReach). */
    public static final BooleanField ONLY_LISTED = SETTINGS_SCHEMA.addField(InstanceKindFields.onlyListed());

    /** What may reach it on the local network while ONLY_LISTED is on. */
    public static final StringMapField LISTED_PORTS = SETTINGS_SCHEMA.addField(InstanceKindFields.listedPorts());

    /** The Incus storage pool its disks are made on, operator-only and chosen at create ({@link GuestStoragePool}). */
    public static final StringField STORAGE_POOL = SETTINGS_SCHEMA.addField(GuestStoragePool.field());

    /** The swap it may use beyond its memory, the Proxmox container's swap ({@link InstanceKindFields#SWAP_LIMIT_MB}). */
    public static final IntegerField SWAP_LIMIT_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.swapLimit());

    /** Where it comes back after its server started ({@link StartOrder}). */
    public static final IntegerField START_ORDER = SETTINGS_SCHEMA.addField(StartOrder.orderField());

    /** The wait after it came up before the next app starts ({@link StartOrder}). */
    public static final IntegerField START_WAIT = SETTINGS_SCHEMA.addField(StartOrder.waitField());

    /** What contains it: the host's own kernel, the fact {@link #isolation()} answers and its ports' help words. */
    private static final WorkloadIsolation ISOLATION = WorkloadIsolation.SHARED_KERNEL;

    /**
     * The ports it publishes on every address of its host, by name, exactly as a VM's ({@link VmKind#PUBLISHED_PORTS}):
     * each a NAT proxy of the host forwarding to its eth0, pinned to a static address of the bridge for it.
     *
     * AIDEV-NOTE: measured on daystrom 2026-12-06 (Incus 7.3, an alpine/3.22 container): a NAT proxy writes one nft
     * dnat rule for a port and ONE range rule for a run kept on its numbers (per-port rules only for a run moved to
     * other numbers, which PublishedPort refuses), reached from another machine, and its rules go with the device or
     * the container. A NAT proxy listening on 127.0.0.1 is accepted but forwards nothing (route_localnet is 0), so a
     * loopback-only port is refused as for a VM. Pinning eth0 and adding or removing proxies on a RUNNING container
     * is taken at once in one definition write, its processes untouched (IncusInstanceRuntime#updatePublications).
     */
    public static final StringMapField PUBLISHED_PORTS = SETTINGS_SCHEMA.addField(
        InstanceKindFields.publishedPorts(ISOLATION));

    public static final StringField SRV_SERVICE = SETTINGS_SCHEMA.addField(InstanceKindFields.srvService());

    /** The guest's own game package ({@link GamePackages}), asked on its published ports. */
    public static final TextField GAME_PACKAGE = SETTINGS_SCHEMA.addField(GamePackages.field());

    /** The most processes it may hold at once ({@link InstanceKindFields#PROCESS_LIMIT}), in place while it runs. */
    public static final IntegerField PROCESS_LIMIT = SETTINGS_SCHEMA.addField(InstanceKindFields.processLimit());

    /**
     * Its own range of user numbers on its server, so its root is nobody in any other guest given one; off by default,
     * refused beside {@link #PRIVILEGED_FLAG}, {@link #NESTING} and folders of its own (InstanceDeclarations).
     *
     * AIDEV-NOTE: measured on daystrom 2026-12-07 (Incus 7.3, debian/13): each isolated guest takes 65536 numbers of
     * root's delegated range (/etc/subuid and /etc/subgid, root:1000000:1000000000 there, room for about 15000), the
     * first from 1065536 on; once the range is spent a create is refused "Failed creating instance record: Failed
     * initializing instance: Not enough uid/gid available for the container" and every guest made before keeps
     * running and restarting. A guest WITHOUT the switch maps the whole range, those of the isolated guests included,
     * so the wall stands between isolated guests only. Beside a shared folder's {@code gid N N} line it composes: two
     * isolated guests wrote, renamed and removed each other's files there, each reading the other's as nobody, and
     * root of one could not change a file root of the other made. A folder of its own is refused beside it: such a
     * folder is given to the server number of a guest's root before the guest is made, which the daemon picks only
     * when it makes an isolated one (InstanceVolumes.materializeAll).
     */
    public static final BooleanField ISOLATED_IDS = SETTINGS_SCHEMA.addField(
        BooleanField.builder("isolated_ids").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("isolated_ids"))
            .help(HohenheimMicrocopy.HELP.of("isolated_ids")).build());

    /**
     * The name server an imported container is given before its first start ({@link GuestNameServerChoice}), shown
     * only for an import: a made container is never written by it again.
     */
    public static final EnumField NAME_SERVER = SETTINGS_SCHEMA.addField(GuestNameServerChoice.field());

    // A pet box is decided by its image, where that image comes from, what it carries and
    // whether it is privileged; the four ceilings all have "unset means unbounded" and
    // fold under one header. AIDEV-NOTE: after the fields -- membership is validated eagerly.
    static {
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.LIMITS,
            HohenheimFormSections.limitsNote(),
            List.of(MEMORY_RESERVED_MB.getName(), MEMORY_LIMIT_MB.getName(), SWAP_LIMIT_MB.getName(),
                CPU_LIMIT.getName(), ROOT_DISK_GB.getName(), NETWORK_LIMIT_MBIT.getName(), PROCESS_LIMIT.getName())));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.NETWORK,
            IncusSpecs.NIC_SETTINGS));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.PORTS,
            HohenheimFormSections.portsNote(ISOLATION),
            List.of(PUBLISHED_PORTS.getName(), SRV_SERVICE.getName(), GAME_PACKAGE.getName())));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.serverStart());
        SETTINGS_SCHEMA.showWhen(NAME_SERVER.getName(), IMAGE_ORIGIN.getName(), ImageOrigin.IMPORTED.key());
    }

    @Override
    public @NonNull Identifier typeId() { return ID; }

    /** An Incus guest: its rootfs is its state and its folders are disk devices; no Docker volume was ever made. */
    @Override
    public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.NONE; }

    @Override
    public @NonNull String getDisplayName() { return "System container (LXC)"; }

    @Override
    public Icon getIcon() { return Icon.of("cubes"); }

    @Override public PutOnlineGroup putOnlineGroup() { return PutOnlineGroup.MACHINE; }

    /** A system container that publishes ports is a service reached on them; any other is a machine. */
    @Override
    public @NonNull PutOnlineReach reachOf(@NonNull Map<String, Object> settings) {
        return PublishedPort.declaredIn(settings) ? PutOnlineReach.PORTS : PutOnlineReach.NONE;
    }

    /** Put online as a machine, or as a service reached on the ports it publishes, as a VM is. */
    @Override
    public @NonNull List<PutOnlineReach> putOnlineReaches() {
        return List.of(PutOnlineReach.NONE, PutOnlineReach.PORTS);
    }

    /** The published ports, and the network mode that decides whether ports publish at all. */
    @Override
    public @NonNull List<String> portSettings() {
        return List.of(PUBLISHED_PORTS.getName(), NETWORK_MODE.getName());
    }

    @Override
    public @NonNull WorkloadIsolation isolation() { return ISOLATION; }

    /** A whole Linux system from its image ("Linux system, images:debian/12"), LXC beside it. */
    @Override
    public @NonNull Microcopy madeFrom(@NonNull Map<String, Object> settings) {
        return HohenheimMicrocopy.APP_LIST.of("made_from_system")
            .withArg("image", RawValues.trimmed(settings.get(IMAGE.getName())));
    }

    @Override
    public @NonNull Microcopy madeFromNote() {
        return HohenheimMicrocopy.APP_LIST.of("made_from_lxc");
    }

    @Override
    public BadgeColor color() { return ColorHue.GREEN; }

    @Override
    public Schema getSchema() { return SETTINGS_SCHEMA; }

    @Override
    public @NonNull Set<String> supportedRuntimes() { return Set.of(HostModel.RUNTIME_INCUS); }

    /** IncusInstanceRuntime implements DeviceAttachSupport; the Docker driver does not. */
    @Override
    public boolean supportsDevices() { return true; }

    /** The server's drivers: it shares the graphics card and takes USB devices and device files. */
    @Override
    public @NonNull DeviceHolder deviceHolder() { return DeviceHolder.SYSTEM_CONTAINER; }

    /**
     * Its main NIC, its nesting switch and its own range of user numbers reach a running container only by a restart
     * (measured, see NESTING; the daemon maps a changed range at the next start).
     */
    @Override
    public @NonNull Object restartBound(@NonNull Map<String, Object> settings) {
        return List.of(IncusSpecs.GuestNic.of(settings), RawValues.isOn(settings, NESTING),
            RawValues.isOn(settings, ISOLATED_IDS));
    }

    @Override
    public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
        // Incus system containers are the tenant tier: OPEN egress (the workload fetches
        // its own updates and dependencies), the tenant-range denies still apply.
        // The server NAME travels so the driver can read the DAEMON HOST's kernel, not
        // the controller's -- kernel truth and daemon config are independent facts here.
        return new IncusInstanceRuntime(new HostService().incusClientFor(serverName),
            Egress.OPEN, IncusWorkloadType.CONTAINER, serverName, IncusSpecs.lanParentOf(serverName));
    }

    /**
     * Its declared Hohenheim folders are disk devices of the container ({@link InstanceVolumes}), the same folders a
     * container app's volumes are.
     */
    @Override
    public @NonNull InstanceSpec specFor(int instanceId, @NonNull Map<String, Object> settings) {
        boolean privileged = RawValues.isOn(settings, PRIVILEGED_FLAG);
        // No command override (a system container boots its init); its ports are NAT proxies as a VM's are, its
        // folders ride the spec's binds, its rootfs is its own disk.
        return IncusSpecs.spec(instanceId, settings, defaultFootprintMb(settings),
                privileged ? PRIVILEGED : RawValues.isOn(settings, ISOLATED_IDS) ? ISOLATED : UNPRIVILEGED)
            .env(EnvVars.toMap(settings.get(InstanceKindFields.ENVIRONMENT_VARIABLES)))
            .binds(InstanceVolumes.workloadMounts(instanceId))
            .nesting(RawValues.isOn(settings, NESTING))
            .publications(VmKind.publicationsOf(settings, ISOLATION))
            .importedNameServer(ImageOrigin.of(settings) == ImageOrigin.IMPORTED
                ? GuestNameServers.chosenOrNone(instanceId, settings) : null)
            .build();
    }

    /** A system container that declares a folder mounts it; its rootfs stays its own disk. */
    @Override
    public boolean supportsVolumes() {
        return true;
    }

    /** Only an unprivileged one: a privileged one's root remounts a read-only disk writable (InstanceKindHandler). */
    @Override
    public boolean keepsMountsReadOnly(@NonNull Map<String, Object> settings) {
        return !RawValues.isOn(settings, PRIVILEGED_FLAG);
    }

    /** Only a privileged one: an unprivileged one's numbers are shifted on the server (InstanceKindHandler). */
    @Override
    public boolean writesAsServerNumbers(@NonNull Map<String, Object> settings) {
        return RawValues.isOn(settings, PRIVILEGED_FLAG);
    }

    @Override
    public boolean keepsOwnDisk() {
        return true;
    }

    @Override
    public boolean rootIsPoolFolder() {
        return true;
    }

    /**
     * One that declares no folder places on any Incus host, one that declares one needs a quota-capable root, one
     * on the local network a host that can put it there ({@link IncusSpecs#requireLanPlaceable}), and every one a
     * host holding its storage pool with room for its root disk ({@link IncusSpecs#requirePoolPlaceable}).
     */
    @Override
    public void requirePlaceableOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                   boolean declaresVolumes) {
        InstanceKindHandler.requireFolderStorageWhenDeclared(serverName, this.getLabel(), declaresVolumes);
        IncusSpecs.requireLanPlaceable(serverName, settings);
        IncusSpecs.requirePoolPlaceable(serverName, settings);
        if (ImageOrigin.of(settings) == ImageOrigin.IMPORTED) {
            GuestNameServers.chosenFor(Models.get(HostModel.class).findByName(serverName), settings);
        }
    }

    /**
     * Materialize every declared folder, given to the host uid the container's root maps to, before its device; an
     * unprivileged container that writes in a shared folder has the folder's group made mappable for it first
     * ({@link SharedFolders#prepareGuestWriters}), as its id map passes that group through (IncusDefinitions).
     */
    @Override
    public @NonNull Map<String, String> prepareForDeploy(int instanceId, @NonNull String serverName,
                                                         @NonNull Map<String, Object> settings) {
        requireIsolatedWithoutOwnFolders(instanceId, settings);
        if (InstanceVolumes.declaresAny(instanceId)) {
            InstanceVolumes.materializeAll(instanceId, serverName, volumeOwnerUid(instanceId, serverName));
        }
        if (!RawValues.isOn(settings, PRIVILEGED_FLAG)) {
            SharedFolders.prepareGuestWriters(instanceId);
        }
        return Map.of();
    }

    /**
     * THE rule that a guest with its own user numbers has no folder of its own, at its save and at its deploy: such a
     * folder is given to the server number of its root before the guest is made, which the daemon picks only when it
     * makes an isolated one (InstanceVolumes.materializeAll).
     *
     * @param instanceId the record, null before it exists (no folder of its own yet)
     */
    static void requireIsolatedWithoutOwnFolders(@Nullable Integer instanceId, @NonNull Map<String, Object> settings) {
        if (instanceId != null && RawValues.isOn(settings, ISOLATED_IDS) && InstanceVolumes.declaresAny(instanceId)) {
            throw Violations.ofField(InstanceModel.SETTINGS.getName() + "." + ISOLATED_IDS.getName(), true,
                HohenheimMicrocopy.VIOLATIONS.of("isolated_ids_own_folders"));
        }
    }

    /**
     * The host uid of the container's root: an unprivileged container's root is the first uid of the range its host
     * delegates ({@link WorkspaceUids#incusHostUid}), a privileged one's is the host's root, which owns a new folder
     * already.
     *
     * AIDEV-NOTE: the folder's root directory is given to the container's root, so root inside reads and writes it
     * whatever the kernel can idmap; the files the container makes in it keep the host uids its users map to. A restore
     * or a host move gives every carried file to this uid (the workspace contract the hook states), so a folder whose
     * files several of the container's users own comes back owned by its root.
     */
    @Override
    public @Nullable Integer volumeOwnerUid(int instanceId, @NonNull String serverName) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        if (instance == null || RawValues.isOn(InstanceModel.settingsOf(instance), PRIVILEGED_FLAG)) {
            return null;
        }
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null) {
            return null;
        }
        return WorkspaceUids.incusHostUid(0, WorkspaceUids.incusSubuidBase(serverName, HostShell.forHost(server)));
    }

    /** A system container shares the host kernel: its floor is its userland, not a guest OS. */
    @Override
    public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
        return 512;
    }

    /**
     * IncusInstanceRuntime implements ImagePublishSupport, and {@code incus publish}
     * works for both flavours.
     *
     * AIDEV-NOTE: this used to be deliberately absent, because a captured template's
     * prepared alias would be re-resolved against simplestreams and fail by the wrong
     * name while the schema declared no {@code image_origin}. That is what
     * {@link #IMAGE_ORIGIN} and the {@code specFor} plumbing beside it fixed -- the
     * declaration and its enforcement landed together, never the vocabulary alone.
     */
    @Override
    public boolean supportsTemplateCapture() { return true; }

    @Override
    public void requireImageOn(@NonNull String serverName, @NonNull Map<String, Object> settings) {
        // The image-origin setting is a VM-form field today, but the rule is the DRIVER's
        // and it answers for whatever the settings declare -- keeping the two kinds on one
        // call means a prepared container alias needs no second gate later.
        VmKind.requireImageSourceOn(serverName, settings, IncusWorkloadType.CONTAINER);
    }

    /**
     * A Proxmox container backup carries its own configuration first; what the key table takes over from it lands in
     * the settings left at their defaults ({@link ProxmoxContainerConfig}), read through the same judge the create's
     * host verdict asks ({@link VmKind#takeOverImportedOn}).
     */
    @Override
    public @NonNull ImportedSettings takeOverImported(@NonNull String serverName,
                                                      @NonNull Map<String, Object> settings,
                                                      @NonNull AccessContext caller) {
        return VmKind.takeOverImportedOn(serverName, settings, caller, IncusWorkloadType.CONTAINER);
    }

    /** How many imported files' name servers a wizard's walks remember. */
    private static final int ASKED_KEPT = 64;

    /** How long a wizard's walk reads a file's name servers from what it remembers. */
    private static final Duration ASKED_WALK = Duration.ofMinutes(5);

    /**
     * What imported files' guests ask for names, as {@link #importedAsks} read them, by server, real path, file identity,
     * declared root disk and pool: the judge's whole question. Only an answered judge is kept.
     */
    private static final Cache<String, List<String>> ASKED = new Cache<>(ASKED_KEPT, ASKED_WALK.toMillis());

    /** The (server, cause) pairs of judges failing unnamed that were already logged. */
    private static final Cache<String, Boolean> LOGGED = new Cache<>(ASKED_KEPT, 0);

    /**
     * What an imported container's file says its guest asks for names (board FO162 screen 5), read on its server
     * through the judge its create asks ({@link VmKind#judgeImported}), remembered for a wizard's walk.
     *
     * AIDEV-NOTE: a wizard draws its name server step again on every answer, so the file is probed each time (one
     * host command: its identity is the key) and an answered judge is kept per identity within {@link #ASKED_WALK};
     * the create judges it afresh. A judge that refuses, cannot ask its server or fails in a way it does not name is
     * kept for nothing, so the next draw asks again (a pool given room since then is judged anew); one failing unnamed
     * passes over the step and is logged once per server and cause: the create then judges the file in its own words.
     *
     * @return the addresses its configuration names, in order; empty for a file naming none; null for settings that
     *         import no file, or a file that judge refuses or cannot read
     */
    public static @Nullable List<String> importedAsks(@NonNull String serverName,
                                                      @NonNull Map<String, Object> settings) {
        if (ImageOrigin.of(settings) != ImageOrigin.IMPORTED) {
            return null;
        }
        IncusMachineImport.Probed probed = unlessRefused(serverName,
            () -> VmKind.probeImported(serverName, settings, IncusWorkloadType.CONTAINER));
        if (probed == null) {
            return null;
        }
        String key = probed.key() + "\n" + RootDisk.declaredGb(settings) + "\n"
            + GuestStoragePool.declaredIn(settings);
        List<String> asked = ASKED.get(key);
        if (asked != null) {
            return asked;
        }
        IncusMachineImport.Source file = unlessRefused(serverName,
            () -> VmKind.judgeImported(serverName, settings, IncusWorkloadType.CONTAINER));
        if (file == null) {
            return null;
        }
        asked = file.config() == null ? List.of() : file.config().nameServers();
        ASKED.set(key, asked);
        return asked;
    }

    /**
     * @return the import lane's answer; null where it answers none, refuses the file, cannot be asked, or fails in a
     *         way it does not name (logged once per server and cause)
     */
    private static <T> @Nullable T unlessRefused(@NonNull String serverName, @NonNull Supplier<@Nullable T> question) {
        try {
            return question.get();
        } catch (Violations | IllegalStateException unread) {
            return null;
        } catch (RuntimeException failed) {
            String cause = serverName + "|" + failed.getClass().getName() + "|" + failed.getMessage();
            if (!LOGGED.has(cause)) {
                LOGGED.set(cause, Boolean.TRUE);
                Blast.log("INCUS IMPORT: the file of an import on", serverName, "was not read for its name servers -",
                    failed);
            }
            return null;
        }
    }
}
