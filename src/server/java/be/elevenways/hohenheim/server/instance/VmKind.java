package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimFormSections;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.app.PutOnlineGroup;
import be.elevenways.hohenheim.app.PutOnlineReach;
import be.elevenways.hohenheim.instance.DeviceHolder;
import be.elevenways.hohenheim.instance.GuestDrivers;
import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.instance.GuestSystem;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.network.GuestNameServers;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusMachineImport;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.PortPublication;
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
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.security.AccessContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The VM kind: a KVM virtual machine on an inventoried Incus host, THROUGH the same
 * driver as the system-container kind ({@code IncusInstanceRuntime} with the
 * VIRTUAL_MACHINE flavour) -- never a parallel VM path. A VM is kernel-boundary
 * isolation: the one workload flavour rated against a hostile root tenant on shared
 * iron.
 *
 * Where a VM genuinely differs from a container, the difference is DECLARED, not
 * inferred: provisioning is cloud-init user-data (the guest's own first-boot lane;
 * there is no environment.* injection into a VM's init), the schema therefore carries
 * {@code cloud_init} instead of environment variables, and there is no privileged
 * flag because the hypervisor boundary is the point. A prepared template (Windows via
 * Microsoft-signed media included) is a DECLARED image origin through this SAME driver,
 * never a parallel VM path: {@code image_origin}, {@code secure_boot} and
 * {@code guest_agent} are the settings that carry what a prepared image needs that a
 * cloud-init Linux guest does not.
 */
public final class VmKind implements InstanceKindHandler {

    public static final Identifier ID = HohenheimIds.id("vm");
    public static final Schema SETTINGS_SCHEMA = new Schema();

    /**
     * The one declared profile: no Docker capability list (not applicable), no
     * privileged variant (a VM's isolation IS the product; there is nothing this kind
     * would deliberately weaken).
     */
    public static final ContainerHardening.Profile VM =
        new ContainerHardening.Profile("incus-vm", List.of());

    public static final StringField IMAGE = SETTINGS_SCHEMA.addField(
        StringField.builder().name(InstanceKindFields.IMAGE).label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("vm_image"))
            .help(HohenheimMicrocopy.HELP.of("vm_image")).build());

    /**
     * Cloud-init user-data, {@code {{KEY}}} placeholders resolved against the
     * instance's variables at deploy (the config-file substitution shape) -- the
     * template mechanism IS the provisioning vocabulary, secret lane included.
     *
     * AIDEV-NOTE: secret() because nothing ENFORCES the placeholder convention this
     * docblock describes -- the field accepts a literal, and cloud-init user-data is
     * the canonical carrier of ssh_authorized_keys, chpasswd and runcmd bootstrap
     * tokens. It is a JSON sub-field of schemaFrom("kind"), so encrypted() is refused
     * (Schema.refuseEncryptedJsonSubFields) and secret() is the ONLY lever there is:
     * it redacts the value on every derived surface and rides the FormSecrets
     * mask/keep-on-blank/__clear lane, exactly like every sibling env-var map.
     */
    public static final TextField CLOUD_INIT = SETTINGS_SCHEMA.addField(
        TextField.builder().name("cloud_init").label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cloud_init"))
            .help(HohenheimMicrocopy.HELP.of("cloud_init")).secret().build());

    public static final IntegerField MEMORY_LIMIT_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryLimit());

    public static final IntegerField MEMORY_RESERVED_MB = SETTINGS_SCHEMA.addField(InstanceKindFields.memoryReserved());

    public static final DoubleField CPU_LIMIT = SETTINGS_SCHEMA.addField(InstanceKindFields.cpuLimit());

    /**
     * The guest's own root disk in GB; blank inherits the image's size. A VM root is a
     * real block volume, so this is enforced by the hypervisor, not advisory -- and it
     * can only ever GROW (see {@link RootDisk} for the measurements).
     */
    public static final IntegerField ROOT_DISK_GB = RootDisk.addTo(SETTINGS_SCHEMA);

    /**
     * The guest's bandwidth ceiling in Mbit/s; blank leaves the wire unshaped. Enforced
     * by the daemon on every NIC the workload carries (see {@link NetworkBandwidth}).
     */
    public static final IntegerField NETWORK_LIMIT_MBIT = NetworkBandwidth.addTo(SETTINGS_SCHEMA);

    /**
     * The closed set of image origins. The keys come from {@link ImageOrigin} itself --
     * a second spelling of "catalog"/"prepared" here would be a parallel vocabulary the
     * driver and the form could drift apart on.
     */
    public static final EnumField IMAGE_ORIGIN = SETTINGS_SCHEMA.addField(InstanceKindFields.imageOrigin(true));

    /**
     * DECLARED, not hardcoded: this driver always forced {@code security.secureboot=false}
     * because catalog Linux images are unsigned, but a prepared image can genuinely
     * REQUIRE Secure Boot (Microsoft-signed Windows media boots fine with it on). The
     * setting is the image's own declaration, never an inference from the origin.
     */
    public static final BooleanField SECURE_BOOT = SETTINGS_SCHEMA.addField(
        BooleanField.builder("secure_boot").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("secure_boot"))
            .help(HohenheimMicrocopy.HELP.of("secure_boot")).build());

    /**
     * A prepared image may carry no incus guest agent at all; when declared false, an
     * exec-driven operation (install/app-update) REFUSES BY NAME instead of waiting out
     * the ready timeout and reporting a false timeout.
     */
    public static final BooleanField GUEST_AGENT = SETTINGS_SCHEMA.addField(
        BooleanField.builder("guest_agent").defaultValue(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("guest_agent"))
            .help(HohenheimMicrocopy.HELP.of("guest_agent")).build());

    /** What contains a guest: its own kernel behind the hypervisor, the fact {@link #isolation()} answers. */
    private static final WorkloadIsolation ISOLATION = WorkloadIsolation.VIRTUAL_MACHINE;

    /**
     * The ports the guest publishes on every address of its host, by name: each is a NAT proxy of the host forwarding
     * to the guest's eth0, pinned to a static address of the bridge for it (IncusPublishedPorts). A VM hidden behind
     * the isolating bridge is reached from outside through exactly these.
     */
    public static final StringMapField PUBLISHED_PORTS = SETTINGS_SCHEMA.addField(
        InstanceKindFields.publishedPorts(ISOLATION));

    public static final StringField SRV_SERVICE = SETTINGS_SCHEMA.addField(InstanceKindFields.srvService());

    /** The guest's own game package ({@link GamePackages}), asked on its published ports. */
    public static final TextField GAME_PACKAGE = SETTINGS_SCHEMA.addField(GamePackages.field());

    /**
     * Hidden behind its host (the default) or on its host's local network, the Proxmox shape. Operator-only: the
     * delegated panel offers no settings form, a tenant's settings write is frozen (TenantWrites) and a tenant's
     * create that chooses it is refused there by name.
     */
    public static final EnumField NETWORK_MODE = SETTINGS_SCHEMA.addField(GuestNetworkMode.field());

    /** The main NIC's fixed hardware address, operator-only like the mode ({@link GuestMacAddress}). */
    public static final StringField MAC_ADDRESS = SETTINGS_SCHEMA.addField(GuestMacAddress.field());

    /** Whether only what LISTED_PORTS lists reaches it while it is on the local network (PortReach). */
    public static final BooleanField ONLY_LISTED = SETTINGS_SCHEMA.addField(InstanceKindFields.onlyListed());

    /** What may reach it on the local network while ONLY_LISTED is on. */
    public static final StringMapField LISTED_PORTS = SETTINGS_SCHEMA.addField(InstanceKindFields.listedPorts());

    /** The Incus storage pool its disks are made on, operator-only and chosen at create ({@link GuestStoragePool}). */
    public static final StringField STORAGE_POOL = SETTINGS_SCHEMA.addField(GuestStoragePool.field());

    /**
     * A classic BIOS (SeaBIOS) instead of UEFI: the firmware a Proxmox VM boots by default, so an imported disk with
     * no EFI system partition boots as it did there. Secure Boot is off under it.
     */
    public static final BooleanField LEGACY_BIOS = SETTINGS_SCHEMA.addField(
        BooleanField.builder("legacy_bios").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("legacy_bios"))
            .help(HohenheimMicrocopy.HELP.of("legacy_bios")).build());

    /**
     * A TPM 2.0 the guest keeps its secrets in (Windows 11 asks for one), off by default.
     *
     * AIDEV-NOTE: Incus's {@code tpm} device, emulated by {@code swtpm} on the server (refused beforehand where it is
     * missing, see {@link #programsNeeded}). Measured on daystrom 2026-12-05 (Incus 7.3, swtpm 0.10.2, a debian/12
     * guest): the guest sees /dev/tpm0 (TPM 2.0, manufacturer IBM), and an NV index it wrote and its endorsement key
     * were the same after a restart, after an export imported as a new instance (Hohenheim's backup and copy) and
     * after an {@code incus copy}, since the state is a file of the instance ({@code tpm.tpm0/tpm2-00.permall}); a
     * copy therefore carries the SAME TPM identity. The daemon refuses to add or remove the device while the VM runs,
     * and removing it deletes that state.
     */
    public static final BooleanField TPM = SETTINGS_SCHEMA.addField(
        BooleanField.builder("tpm").defaultValue(false)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("tpm"))
            .help(HohenheimMicrocopy.HELP.of("tpm")).build());

    /**
     * What the guest's own system drives without extra drivers ({@link GuestDrivers}): its own virtio drivers, or
     * standard hardware for an installer without them (Windows), its install media then in a USB optical drive, its
     * disks on NVMe and its pointer a USB tablet. Set at create; a running machine takes a change by a restart, the
     * only time the daemon changes its root disk.
     */
    public static final EnumField GUEST_DRIVERS = SETTINGS_SCHEMA.addField(GuestDrivers.field());

    /**
     * The system its guest runs ({@link GuestSystem}), stated by its operator since neither an imported disk nor an
     * install medium says it: a Windows guest is told to its daemon, which then keeps its clock in local time. A
     * running machine takes a change by a restart, the only time the daemon reads it.
     */
    public static final EnumField GUEST_SYSTEM = SETTINGS_SCHEMA.addField(GuestSystem.field());

    /** Where it comes back after its server started ({@link StartOrder}). */
    public static final IntegerField START_ORDER = SETTINGS_SCHEMA.addField(StartOrder.orderField());

    /** The wait after it came up before the next app starts ({@link StartOrder}). */
    public static final IntegerField START_WAIT = SETTINGS_SCHEMA.addField(StartOrder.waitField());

    /** What a TPM needs on the server, and what cannot happen without it. */
    private static final ProgramNeed TPM_NEEDS = new ProgramNeed(ServerPrograms.SWTPM,
        HohenheimMicrocopy.HOST_PROGRAM.of("so_tpm"));

    // A VM is SIZED when it is created, so memory, cores and disk stay visible -- this is
    // the one kind where the ceilings ARE the decision. What folds is the guest half:
    // a first-boot cloud-config nobody pastes while creating, and two image declarations
    // whose defaults suit every catalog image; and the ports, which "Put something online" asks.
    static {
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.GUEST,
            List.of(CLOUD_INIT.getName(), SECURE_BOOT.getName(), GUEST_AGENT.getName(), LEGACY_BIOS.getName(),
                TPM.getName(), GUEST_DRIVERS.getName(), GUEST_SYSTEM.getName())));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.NETWORK,
            IncusSpecs.NIC_SETTINGS));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.collapsed(HohenheimFormSections.PORTS,
            HohenheimFormSections.portsNote(ISOLATION),
            List.of(PUBLISHED_PORTS.getName(), SRV_SERVICE.getName(), GAME_PACKAGE.getName())));
        SETTINGS_SCHEMA.addSection(HohenheimFormSections.serverStart());
    }

    @Override
    public @NonNull Identifier typeId() { return ID; }

    /** An Incus machine: its disks are its own and its folders disk devices; no Docker volume was ever made. */
    @Override
    public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.NONE; }

    @Override
    public @NonNull String getDisplayName() { return "Virtual machine"; }

    @Override
    public Icon getIcon() { return Icon.of("server"); }

    @Override public PutOnlineGroup putOnlineGroup() { return PutOnlineGroup.MACHINE; }

    @Override
    public BadgeColor color() { return ColorHue.PURPLE; }

    @Override
    public Schema getSchema() { return SETTINGS_SCHEMA; }

    @Override
    public @NonNull Set<String> supportedRuntimes() { return Set.of(HostModel.RUNTIME_INCUS); }

    /** IncusInstanceRuntime implements DeviceAttachSupport; the Docker driver does not. */
    @Override
    public boolean supportsDevices() { return true; }

    /** Its own drivers: it takes a device of its server whole. */
    @Override
    public @NonNull DeviceHolder deviceHolder() { return DeviceHolder.VIRTUAL_MACHINE; }

    /** The one kind with firmware to boot an ISO: the driver's ensureCdrom is VM-only. */
    @Override
    public boolean supportsInstallMedia() { return true; }

    /** A VM that publishes ports is a service reached on them; any other is a machine reached on its console. */
    @Override
    public @NonNull PutOnlineReach reachOf(@NonNull Map<String, Object> settings) {
        return PublishedPort.declaredIn(settings) ? PutOnlineReach.PORTS : PutOnlineReach.NONE;
    }

    /** Put online as a machine reached on its console, or as a service reached on the ports it publishes. */
    @Override
    public @NonNull List<PutOnlineReach> putOnlineReaches() {
        return List.of(PutOnlineReach.NONE, PutOnlineReach.PORTS);
    }

    /** The published ports, and the network mode that decides whether ports publish at all (a ports flow's is hidden). */
    @Override
    public @NonNull List<String> portSettings() {
        return List.of(PUBLISHED_PORTS.getName(), NETWORK_MODE.getName());
    }

    /**
     * A VM takes another network mode or MAC address by a restart, which replugs its main NIC while it is off, a TPM
     * turned on or off the same way, and other guest drivers too: the daemon adds or removes that device, and changes
     * its root disk, only while the VM is stopped. Its guest system the daemon reads at a start alone.
     */
    @Override
    public @NonNull Object restartBound(@NonNull Map<String, Object> settings) {
        return List.of(IncusSpecs.GuestNic.of(settings), RawValues.isOn(settings, TPM), GuestDrivers.of(settings),
            GuestSystem.of(settings));
    }

    /** A TPM is emulated by swtpm on the VM's server. */
    @Override
    public @NonNull List<ProgramNeed> programsNeeded(@NonNull Map<String, Object> settings) {
        return RawValues.isOn(settings, TPM) ? List.of(TPM_NEEDS) : List.of();
    }

    /** IncusInstanceRuntime implements ImagePublishSupport (incus publish). */
    @Override
    public boolean supportsTemplateCapture() { return true; }

    /**
     * The one kind that answers anything but {@code SHARED_KERNEL}: a hypervisor boundary
     * is what this kind IS, per the class docblock's "the one workload flavour rated
     * against a hostile root tenant on shared iron".
     */
    @Override
    public @NonNull WorkloadIsolation isolation() { return ISOLATION; }

    @Override
    public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
        // Tenant tier, OPEN egress like the container kind: the workload fetches its
        // own updates; the tenant-range denies still apply on every NIC.
        // The server NAME travels so the driver can read the DAEMON HOST's kernel, not
        // the controller's -- kernel truth and daemon config are independent facts here.
        return new IncusInstanceRuntime(new HostService().incusClientFor(serverName),
            Egress.OPEN, IncusWorkloadType.VIRTUAL_MACHINE, serverName, IncusSpecs.lanParentOf(serverName));
    }

    @Override
    public @NonNull InstanceSpec specFor(int instanceId, @NonNull Map<String, Object> settings) {
        String cloudInit = settings.get("cloud_init") instanceof String text
            && !text.isBlank() ? text : null;
        boolean secureBoot = RawValues.isOn(settings, SECURE_BOOT);
        boolean guestAgent = RawValues.isOn(settings, GUEST_AGENT);
        // No command override (a VM boots its own kernel), no env (nothing injects into a guest's init -- cloud-init
        // is the provisioning lane); attached disks are instance_devices rows, its declared Hohenheim folders shared
        // directories its guest agent mounts.
        return IncusSpecs.spec(instanceId, settings, defaultFootprintMb(settings), VM)
            .cloudInitUserData(cloudInit)
            .secureBoot(secureBoot)
            .guestAgent(guestAgent)
            .legacyBios(RawValues.isOn(settings, LEGACY_BIOS))
            .tpm(RawValues.isOn(settings, TPM))
            .guestDrivers(GuestDrivers.of(settings))
            .guestSystem(GuestSystem.of(settings))
            .publications(publicationsOf(settings, ISOLATION))
            .binds(InstanceVolumes.workloadMounts(instanceId))
            .build();
    }

    /** A VM that declares a folder gets it as a shared directory; its root disk stays its own. */
    @Override
    public boolean supportsVolumes() {
        return true;
    }

    /** Its shared directory is read only on the server's side, whatever the guest remounts (InstanceKindHandler). */
    @Override
    public boolean keepsMountsReadOnly(@NonNull Map<String, Object> settings) {
        return true;
    }

    @Override
    public boolean keepsOwnDisk() {
        return true;
    }

    /**
     * AIDEV-NOTE: a host folder reaches a guest as a shared directory (virtiofs, or 9p where the host has no
     * virtiofsd) that the guest's incus agent mounts at its path. A guest without the agent mounts nothing by itself,
     * so a folder given to it would never appear: it is refused before one is offered, never declared and left absent.
     */
    @Override
    public @Nullable Microcopy foldersRefusal(@NonNull Row instance) {
        return RawValues.isOn(InstanceModel.settingsOf(instance), GUEST_AGENT) ? null
            : HohenheimMicrocopy.VIOLATIONS.of("vm_folders_need_agent")
                .withArg("name", String.valueOf((Object) instance.get(InstanceModel.NAME)));
    }

    /**
     * Materialize every declared folder before its device, after refusing a guest without the agent that would mount
     * them (a template's folders reach a VM without the Volumes tab's refusal).
     */
    @Override
    public @NonNull Map<String, String> prepareForDeploy(int instanceId, @NonNull String serverName,
                                                         @NonNull Map<String, Object> settings) {
        if (!InstanceVolumes.declaresAny(instanceId)) {
            return Map.of();
        }
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        Microcopy refused = instance == null ? null : foldersRefusal(instance);
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
        InstanceVolumes.materializeAll(instanceId, serverName, null);
        return Map.of();
    }

    /**
     * Refuse a host that cannot put a guest on its local network when the settings ask for it
     * ({@link IncusSpecs#requireLanPlaceable}), one without a quota-capable volume root for a guest that declares a
     * folder, and one without the guest's storage pool or room in it for its root disk
     * ({@link IncusSpecs#requirePoolPlaceable}).
     */
    @Override
    public void requirePlaceableOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                   boolean declaresVolumes) {
        InstanceKindHandler.requireFolderStorageWhenDeclared(serverName, this.getLabel(), declaresVolumes);
        IncusSpecs.requireLanPlaceable(serverName, settings);
        InstanceKindHandler.requireProgramsOn(serverName, programsNeeded(settings));
        IncusSpecs.requirePoolPlaceable(serverName, settings);
    }

    /**
     * The publications of an Incus guest, a VM's or a system container's: their ports are NAT proxies on every host
     * address, so one on loopback alone is refused in the guest's own words.
     *
     * @param isolation what contains the guest, whose token words the refusal
     * @return every published port as a public publication
     * @throws Violations naming a port declared on loopback, or any port of a guest whose network mode publishes none
     */
    static @NonNull List<PortPublication> publicationsOf(@NonNull Map<String, Object> settings,
                                                         @NonNull WorkloadIsolation isolation) {
        InstanceDeclarations.requirePortsTheModePublishes(settings);
        List<PortPublication> publications = new ArrayList<>();
        for (PublishedPort port : PublishedPort.of(settings)) {
            if (port.loopback()) {
                throw Violations.ofField("settings." + PublishedPort.FIELD, port.spec(),
                    HohenheimMicrocopy.VIOLATIONS.of("guest_port_loopback").withFilter("workload", isolation.token())
                        .withArg("name", port.name()));
            }
            publications.add(PortPublication.of(port));
        }
        return publications;
    }

    /**
     * A VM boots its own kernel, firmware and page cache before the guest's workload gets
     * anything, so its floor is a whole multiple of a container's. This is also the number
     * Incus itself defaults an unconfigured VM to, which keeps the booking and what the
     * hypervisor actually hands out the same figure.
     */
    @Override
    public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
        return 1024;
    }

    @Override
    public void requireImageOn(@NonNull String serverName, @NonNull Map<String, Object> settings) {
        requireImageSourceOn(serverName, settings, IncusWorkloadType.VIRTUAL_MACHINE);
    }

    /** A qcow2 disk carries no configuration; its create still says when the disk it declares outgrows its pool. */
    @Override
    public @NonNull ImportedSettings takeOverImported(@NonNull String serverName,
                                                      @NonNull Map<String, Object> settings,
                                                      @NonNull AccessContext caller) {
        return takeOverImportedOn(serverName, settings, caller, IncusWorkloadType.VIRTUAL_MACHINE);
    }

    /**
     * What a new imported machine of either Incus kind takes over from its file, judged on {@code serverName} as its
     * create's host verdict judges it: a container backup's configuration, then the warning of a declared disk its
     * pool has no room for.
     *
     * @throws Violations naming the file's fault, or each setting the file gives that the caller may not set
     */
    static @NonNull ImportedSettings takeOverImportedOn(@NonNull String serverName,
                                                        @NonNull Map<String, Object> settings,
                                                        @NonNull AccessContext caller,
                                                        @NonNull IncusWorkloadType type) {
        IncusMachineImport.Source file = judgeImported(serverName, settings, type);
        if (file == null) {
            return ImportedSettings.none(settings);
        }
        ImportedSettings imported = file.config() == null ? ImportedSettings.none(settings)
            : file.config().takeOver(settings, caller);
        // What the backup set as the guest's name server is asked once, from here, when it is this server's or on a
        // network it manages; any other address is not asked.
        List<String> asked = file.config() == null ? List.of() : file.config().nameServers();
        Row server = asked.isEmpty() ? null : Models.get(HostModel.class).findByName(serverName);
        if (server != null && GuestNameServers.noneAnswers(server, asked)) {
            imported = imported.telling(HohenheimMicrocopy.INSTANCE.of("imported_name_server_silent")
                .withArg("servers", String.join(", ", asked)));
        }
        for (Microcopy warning : file.warnings()) {
            imported = imported.telling(warning);
        }
        return imported;
    }

    /**
     * @return the imported machine's file judged on {@code serverName} ({@link IncusMachineImport#judge}), null for
     *         settings that name no file yet
     * @throws Violations in the judge's words
     */
    static IncusMachineImport.@Nullable Source judgeImported(@NonNull String serverName,
                                                                     @NonNull Map<String, Object> settings,
                                                                     @NonNull IncusWorkloadType type) {
        return askImported(serverName, settings, type, (lane, image) -> lane.judge(image,
            RootDisk.declaredGb(settings), GuestStoragePool.declaredIn(settings)));
    }

    /**
     * @return the imported machine's file as its server reads it now ({@link IncusMachineImport#probe}), in one host
     *         command and no daemon call; null for settings that name no file yet
     * @throws Violations in the probe's words
     * @throws IllegalStateException when the server cannot be asked
     */
    static IncusMachineImport.@Nullable Probed probeImported(@NonNull String serverName,
                                                               @NonNull Map<String, Object> settings,
                                                               @NonNull IncusWorkloadType type) {
        return askImported(serverName, settings, type, IncusMachineImport::probe);
    }

    /** One question to the import lane of a server about the file an imported machine names. */
    @FunctionalInterface
    private interface ImportQuestion<T> {
        @NonNull T ask(@NonNull IncusMachineImport lane, @NonNull String image) throws IOException;
    }

    /**
     * @return the answer about the file the settings name, null for settings that name no file yet
     * @throws IllegalStateException when the server cannot be asked
     */
    private static <T> @Nullable T askImported(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                               @NonNull IncusWorkloadType type,
                                               @NonNull ImportQuestion<T> question) {
        String image = RawValues.trimmed(settings.get(IMAGE.getName()));
        if (image.isEmpty()) {
            // A blank image is the create form's refusal to make, not this one's.
            return null;
        }
        try {
            return question.ask(IncusMachineImport.on(serverName, new HostService().incusClientFor(serverName), type),
                image);
        } catch (IOException unaskable) {
            throw new IllegalStateException("Server '" + serverName + "' could not be asked about " + image, unaskable);
        }
    }

    /**
     * An {@code install_media} VM is created EMPTY and installed interactively from an
     * attached ISO -- the one origin whose settings legitimately carry no image at all.
     */
    @Override
    public boolean allowsBlankImage(@NonNull Map<String, Object> settings) {
        return !ImageOrigin.of(settings).carriesImage();
    }

    /**
     * Ask the DRIVER whether this host could build a new workload of these settings from its image: a prepared alias
     * published there, or an imported machine's file judged importable there (IncusMachineImport.judge, the same
     * judgement the create makes).
     *
     * @throws Violations in the driver's words
     */
    static void requireImageSourceOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                     @NonNull IncusWorkloadType type) {
        if (!ImageOrigin.of(settings).namesFile()) {
            requirePreparedImageOn(serverName, settings, type);
            return;
        }
        judgeImported(serverName, settings, type);
    }

    /**
     * Ask the DRIVER's own prepared-image rule whether this host could run these settings.
     *
     * AIDEV-NOTE: shared by both Incus kinds and it calls
     * IncusInstanceRuntime.requirePreparedImagePresent -- the same method create() calls.
     * A second implementation of "is the alias there" living in the chooser is exactly the
     * drift that let placement pick a host whose deploy then refused by name.
     */
    static void requirePreparedImageOn(@NonNull String serverName,
                                       @NonNull Map<String, Object> settings,
                                       @NonNull IncusWorkloadType type) {
        ImageOrigin origin = ImageOrigin.of(settings);
        if (origin != ImageOrigin.PREPARED) {
            return;
        }
        String image = settings.get(IMAGE.getName()) != null
            ? String.valueOf(settings.get(IMAGE.getName())).trim() : "";
        try {
            new IncusInstanceRuntime(new HostService().incusClientFor(serverName),
                Egress.OPEN, type, serverName)
                .requirePreparedImagePresent(image, origin, false);
        } catch (IOException absent) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("host_prepared_image_missing")
                .withArg("name", serverName)
                .withArg("image", image));
        }
    }

    /**
     * A machine's restart asks its system to shut down through the power button and starts the machine anew.
     *
     * AIDEV-NOTE: measured on daystrom 2026-12-05 (Incus 7.3): Hohenheim's stop sends QMP system_powerdown and, once
     * the guest powered off, quit; the start is a new QEMU process, so a setting that waits for a restart takes
     * effect. Whether the system inside starts anew is the guest's: Windows with Fast Startup hibernates its kernel at
     * that shut down and resumes it, which the host cannot see without an agent in the guest, so the words say so.
     */
    @Override
    public @NonNull Microcopy restarted() {
        return HohenheimMicrocopy.INSTANCE.of("restarted_toast_machine");
    }
}
