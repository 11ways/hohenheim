package be.elevenways.hohenheim.server.runtime;

import be.elevenways.zenit.common.text.Texts;
import be.elevenways.hohenheim.instance.GuestDrivers;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.instance.GuestSystem;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything a driver needs to create one instance workload. The owner labels ride the
 * spec because they MUST land at create time -- before any port exists (record-after
 * honesty) and before any named volume is born (Docker never relabels a volume).
 *
 * @param handle        the runtime resource name, e.g. {@code hohenheim-instance-7}
 * @param image         image reference (repo[:tag] resolved by the caller)
 * @param command       command override, or null to keep the image's default
 * @param entrypoint    the program run instead of the image's own entrypoint, or null to keep that; a Docker workload's
 *                      alone, declared by a kind of Hohenheim's own and never by an app's author
 * @param workdir       working directory override, or null to keep the image's default
 * @param home          where a command run inside the workload starts and what it sees as HOME (the run user's
 *                      home), or null for whatever the runtime gives its default user; never applied at create, so
 *                      no driver refuses it
 * @param env           environment variables (name to value, ordered)
 * @param volumes       persistent named volumes: volume name to container path
 * @param binds         Hohenheim-OWNED host directories: host path to container path.
 *                      Unlike a named volume, the controller creates, quotas, snapshots
 *                      and removes these itself ({@code InstanceVolumes}), and their
 *                      identity is the OWNER record's, which is what lets a release
 *                      container mount its application's data. Every host path must sit
 *                      under the configured volume root -- {@code ContainerHardening}
 *                      refuses any other bind source, because a bind of an arbitrary host
 *                      path is not an isolation boundary
 * @param publications  the declared port publications, empty for none. Loopback/tcp
 *                      publishes an ephemeral host port recorded AFTER start
 *                      (record-after); UDP, public exposure and fixed host ports ride
 *                      the pre-allocation strategy (see {@link PortPublication}). A
 *                      workload may declare SEVERAL (a web service on 80 and 443 is the
 *                      ordinary case); this is a property of one workload and says
 *                      nothing about any other instance.
 * @param limits        cgroup resource caps
 * @param hardening     the kind's DECLARED capability profile; a required component so a
 *                      new kind cannot inherit isolation by accident (see
 *                      {@link ContainerHardening})
 * @param ownerLabels   the OwnerLabels pair of the owning record
 * @param cloudInitUserData the rendered cloud-init user-data (variables already
 *                      substituted), or null when the kind declares none; a driver that
 *                      cannot deliver it refuses by name, never a silent drop
 * @param imageFingerprint the record's pinned resolved image identity, or null when none
 *                      is recorded yet; a fingerprint-resolving driver recreates an
 *                      ABSENT workload from this pin instead of the mutable alias
 * @param imageOrigin   where the image comes from: the public catalog (fetched by alias)
 *                      or a prepared image an operator already published into the
 *                      daemon's own store (never fetched)
 * @param secureBoot    whether the image DECLARES it requires Secure Boot; a catalog
 *                      Linux image never does (unsigned), a prepared image legitimately
 *                      can (e.g. Microsoft-signed media)
 * @param guestAgent    whether the image carries a guest agent capable of exec; false
 *                      makes an exec-driven operation refuse by name instead of waiting
 *                      out the ready timeout and reporting a false timeout
 * @param tmpfs         RAM-backed scratch mounts: container path to size cap in bytes.
 *                      DECLARED discardable storage -- the content dies with the
 *                      workload and never reaches host disk, which is what an ephemeral
 *                      managed database's data directory is. A driver that cannot
 *                      deliver one refuses by name; it must never silently fall back to
 *                      a persistent volume, because "ephemeral" is then a lie that
 *                      leaves tenant data on disk.
 * @param healthCheck   the DECLARED in-workload health probe, or null when the workload
 *                      declares none; a driver that cannot run one refuses BY NAME rather
 *                      than creating a workload whose declared health nobody evaluates
 * @param rootDiskGb    the DECLARED size of the workload's own root disk in GB, or null
 *                      to inherit whatever the image and the daemon's default profile
 *                      give it. A driver that cannot express a per-workload root quota
 *                      refuses BY NAME (the cloud-init shape): accepting a number it
 *                      would ignore is a paper limit, which is worse than the gap,
 *                      because it reports success while enforcing nothing.
 * @param runUser       the host uid the workload's processes run as, or null to keep
 *                      whatever the image declares. A DECLARED number, never an account:
 *                      there is no unix user on the host behind it, which is what lets a
 *                      workspace own its data directory without a host account existing
 *                      ({@code WorkspaceUids}). A driver that cannot map a uid refuses BY
 *                      NAME -- accepting one it would ignore leaves every file in the
 *                      volume owned by root while the surface claims otherwise.
 * @param networkLimitMbit the DECLARED bandwidth ceiling of the workload's NICs in
 *                      Mbit/s, or null to leave the wire unshaped. Same contract as
 *                      {@code rootDiskGb} and for the same reason: a driver with no
 *                      per-workload rate limiter refuses BY NAME rather than accepting a
 *                      number it cannot enforce (see {@code NetworkBandwidth}).
 * @param tty           whether the primary process runs behind a PSEUDO-TERMINAL
 *                      ({@code ConsoleKind.TTY}): the console echoes, takes keystrokes
 *                      and resize frames, and a full-screen TUI (Alchemy's Janeway)
 *                      renders. False is the plain pipe console. A driver that has no
 *                      pseudo-terminal to give refuses BY NAME rather than attaching a
 *                      pipe and calling it a terminal.
 * @param networkMode   how the guest's main NIC is attached: hidden behind its host's isolating bridge, or on the
 *                      host's local network through its admitted {@code lan_parent}; a driver without that mode
 *                      refuses it by name
 * @param macAddress    the fixed hardware address of the guest's main NIC (lower case, colon separated), or null to
 *                      let the daemon mint one and keep it; a driver that cannot pin one refuses it by name
 * @param nesting       whether the guest may run containers of its own (Docker inside a system container); a driver
 *                      or flavour that cannot nest refuses it by name
 * @param legacyBios    whether a VM boots a classic BIOS instead of UEFI (a disk made under Proxmox's default
 *                      firmware); a guest of no firmware ignores it, as it ignores {@code secureBoot}
 * @param storagePool   the storage pool of its daemon its root disk and data disks are made on, or null for the one
 *                      the daemon's default profile names; a driver without pools refuses it by name
 * @param dataDisksGb   the data disks the record holds, device name to declared size in GB, in attach order: what a
 *                      create must find room for beside the root disk before anything is made
 * @param tpm           whether a VM is given a TPM 2.0 that keeps its state with the guest; a driver or flavour without
 *                      one refuses it by name
 * @param controllerStarts whether its daemon leaves the guest's start after the daemon's own start to Hohenheim, which
 *                      starts its server's apps in their start order (ServerStarts); a daemon that starts nothing
 *                      itself (Docker: no restart policy is ever set) has nothing to leave
 * @param deviceFiles   the server's device files a container is made with (a device file, a shared graphics card's
 *                      own files), host paths in the order its device rows were given; a driver that gives devices
 *                      after the create (Incus) reads its rows instead and ignores these
 * @param guestDrivers  what the guest's own system drives without extra drivers: a VM on standard hardware has its
 *                      install media in a USB optical drive, its disks on NVMe and a USB tablet; a driver or flavour
 *                      without that hardware refuses it by name
 * @param guestSystem   the system the guest runs as its operator states it: a VM whose system is Windows is told so
 *                      to its daemon; a driver or flavour that has no such switch refuses it by name
 * @param networkCards  the cards it has on networks of one's own its operator added it to (NetworkMemberModel), each
 *                      with its fixed address: the one that takes its network's way out is its main card, the others
 *                      extra; a driver reads them, so the guest's settings never name a network. Filled for a create
 *                      and a port update alone (OwnNetworks): a spec as resolved carries none
 * @param importedNameServer the name server written into an imported machine before its first start, null to leave
 *                      its own; a driver that writes no guest file ignores it
 */
public record InstanceSpec(@NonNull String handle,
                           @NonNull String image,
                           @Nullable List<String> command,
                           @Nullable List<String> entrypoint,
                           @NonNull Map<String, String> env,
                           @NonNull Map<String, String> volumes,
                           @NonNull Map<String, String> binds,
                           @NonNull List<PortPublication> publications,
                           @NonNull ResourceLimits limits,
                           ContainerHardening.@NonNull Profile hardening,
                           @NonNull Map<String, String> ownerLabels,
                           @Nullable String cloudInitUserData,
                           @Nullable String imageFingerprint,
                           @NonNull ImageOrigin imageOrigin,
                           boolean secureBoot,
                           boolean guestAgent,
                           @NonNull Map<String, Long> tmpfs,
                           @Nullable HealthCheck healthCheck,
                           @Nullable Integer rootDiskGb,
                           @Nullable Integer networkLimitMbit,
                           @Nullable Integer runUser,
                           boolean tty,
                           @Nullable String workdir,
                           @Nullable String home,
                           @NonNull GuestNetworkMode networkMode,
                           @Nullable String macAddress,
                           boolean nesting,
                           boolean legacyBios,
                           @Nullable String storagePool,
                           @NonNull Map<String, Integer> dataDisksGb,
                           boolean tpm,
                           boolean controllerStarts,
                           @NonNull List<String> deviceFiles,
                           @NonNull GuestDrivers guestDrivers,
                           @NonNull GuestSystem guestSystem,
                           @NonNull List<NetworkCard> networkCards,
                           @Nullable String importedNameServer) {

    /**
     * Every collection component is defensively copied, so a caller that keeps mutating the
     * map it handed over cannot change a spec a driver already accepted.
     *
     * AIDEV-NOTE: the map copies are order-preserving unmodifiable {@link LinkedHashMap}s
     * rather than {@code Map.copyOf}, because {@code env} is DECLARED ordered (the record
     * docblock) and Map.copyOf randomizes iteration order -- an env list is rendered
     * positionally into the daemon payload.
     */
    public InstanceSpec {
        command = command == null ? null : List.copyOf(command);
        entrypoint = entrypoint == null ? null : List.copyOf(entrypoint);
        env = copyOrdered(env);
        volumes = copyOrdered(volumes);
        binds = copyOrdered(binds);
        publications = List.copyOf(publications);
        ownerLabels = copyOrdered(ownerLabels);
        tmpfs = copyOrdered(tmpfs);
        dataDisksGb = copyOrdered(dataDisksGb);
        deviceFiles = List.copyOf(deviceFiles);
        networkCards = List.copyOf(networkCards);
    }

    private static <V> @NonNull Map<String, V> copyOrdered(@NonNull Map<String, V> values) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    /**
     * The one way a kind declares a workload: the five components nothing may omit as
     * arguments, everything else named at the call site.
     *
     * AIDEV-NOTE: this REPLACED a ladder of five positional convenience constructors.
     * They differed only in arity, so adding a component to the record
     * silently re-pointed any call site one argument short at a SHORTER overload: the
     * 17-arg "widest single publication" shape and the 18-arg canonical one differed
     * only in {@code PortPublication} vs {@code List<PortPublication>}, and
     * StackServiceKind bound to the wrong one on the write that introduced
     * {@code networkLimitMbit}. A builder has no arity, so that class of mis-binding
     * cannot be written.
     *
     * The five REQUIRED arguments are deliberate and must stay arguments: {@code handle}
     * and {@code image} identify the workload, {@code limits} is what capacity books,
     * {@code ownerLabels} is the attribution that must land at create time, and
     * {@code hardening} is the isolation profile the record docblock requires be declared
     * "so a new kind cannot inherit isolation by accident" -- a defaulted builder setter
     * would hand exactly that accident back.
     */
    public static @NonNull Builder builder(@NonNull String handle,
                                           @NonNull String image,
                                           @NonNull ResourceLimits limits,
                                           ContainerHardening.@NonNull Profile hardening,
                                           @NonNull Map<String, String> ownerLabels) {
        return new Builder(handle, image, limits, hardening, ownerLabels);
    }

    /**
     * The builder of an instance's workload: its controller handle, the limits its settings book and its owner labels;
     * the kind still declares the image and the hardening.
     */
    public static @NonNull Builder forInstance(int instanceId, @NonNull String image,
                                               @NonNull Map<String, Object> settings, int defaultFootprintMb,
                                               ContainerHardening.@NonNull Profile hardening) {
        return builder(ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId), image,
            ResourceLimits.fromSettings(settings, defaultFootprintMb), hardening,
            OwnerLabels.of(InstanceModel.MODEL_ID, instanceId));
    }

    /** Names every optional component of a spec; see {@link #builder}. */
    public static final class Builder {

        private final @NonNull String handle;
        private final @NonNull String image;
        private final @NonNull ResourceLimits limits;
        private final ContainerHardening.@NonNull Profile hardening;
        private final @NonNull Map<String, String> ownerLabels;

        private @Nullable List<String> command;
        private @Nullable List<String> entrypoint;
        private @NonNull Map<String, String> env = Map.of();
        private @NonNull Map<String, String> volumes = Map.of();
        private @NonNull Map<String, String> binds = Map.of();
        private @NonNull List<PortPublication> publications = List.of();
        private @Nullable String cloudInitUserData;
        private @Nullable String imageFingerprint;
        private @NonNull ImageOrigin imageOrigin = ImageOrigin.CATALOG;
        private boolean secureBoot;
        private boolean guestAgent = true;
        private @NonNull Map<String, Long> tmpfs = Map.of();
        private @Nullable HealthCheck healthCheck;
        private @Nullable Integer rootDiskGb;
        private @Nullable Integer networkLimitMbit;
        private @Nullable Integer runUser;
        private boolean tty;
        private @Nullable String workdir;
        private @Nullable String home;
        private @NonNull GuestNetworkMode networkMode = GuestNetworkMode.HIDDEN;
        private @Nullable String macAddress;
        private boolean nesting;
        private boolean legacyBios;
        private @Nullable String storagePool;
        private @NonNull Map<String, Integer> dataDisksGb = Map.of();
        private boolean tpm;
        private boolean controllerStarts;
        private @NonNull List<String> deviceFiles = List.of();
        private @NonNull GuestDrivers guestDrivers = GuestDrivers.VIRTIO;
        private @NonNull GuestSystem guestSystem = GuestSystem.UNSTATED;
        private @NonNull List<NetworkCard> networkCards = List.of();
        private @Nullable String importedNameServer;

        private Builder(@NonNull String handle, @NonNull String image,
                        @NonNull ResourceLimits limits,
                        ContainerHardening.@NonNull Profile hardening,
                        @NonNull Map<String, String> ownerLabels) {
            this.handle = handle;
            this.image = image;
            this.limits = limits;
            this.hardening = hardening;
            this.ownerLabels = ownerLabels;
        }

        /** @param command null keeps the image's own default */
        public @NonNull Builder command(@Nullable List<String> command) {
            this.command = command;
            return this;
        }

        /** @param entrypoint what runs instead of the image's own entrypoint, null keeps that */
        public @NonNull Builder entrypoint(@Nullable List<String> entrypoint) {
            this.entrypoint = entrypoint;
            return this;
        }

        public @NonNull Builder workdir(@Nullable String workdir) {
            this.workdir = Texts.blankAsNull(workdir);
            return this;
        }

        /** Where a command run inside the workload starts and what it sees as HOME; null keeps the runtime's. */
        public @NonNull Builder home(@Nullable String home) {
            this.home = Texts.blankAsNull(home);
            return this;
        }

        public @NonNull Builder env(@NonNull Map<String, String> env) {
            this.env = env;
            return this;
        }

        public @NonNull Builder volumes(@NonNull Map<String, String> volumes) {
            this.volumes = volumes;
            return this;
        }

        /** Owner-keyed host directories under the volume root; see {@code InstanceVolumes}. */
        public @NonNull Builder binds(@NonNull Map<String, String> binds) {
            this.binds = binds;
            return this;
        }

        /** The single-publication shape every one-port tier declares; null means none. */
        public @NonNull Builder publication(@Nullable PortPublication publication) {
            this.publications = listOf(publication);
            return this;
        }

        public @NonNull Builder publications(@NonNull List<PortPublication> publications) {
            this.publications = List.copyOf(publications);
            return this;
        }

        public @NonNull Builder cloudInitUserData(@Nullable String cloudInitUserData) {
            this.cloudInitUserData = cloudInitUserData;
            return this;
        }

        public @NonNull Builder imageFingerprint(@Nullable String imageFingerprint) {
            this.imageFingerprint = imageFingerprint;
            return this;
        }

        public @NonNull Builder imageOrigin(@NonNull ImageOrigin imageOrigin) {
            this.imageOrigin = imageOrigin;
            return this;
        }

        public @NonNull Builder secureBoot(boolean secureBoot) {
            this.secureBoot = secureBoot;
            return this;
        }

        public @NonNull Builder guestAgent(boolean guestAgent) {
            this.guestAgent = guestAgent;
            return this;
        }

        /**
         * Adds RAM-backed mounts beside those declared before, so a kind's own scratch mounts and the shared memory
         * {@code ContainerSettings.spec} declares both hold.
         *
         * @throws IllegalArgumentException when a path is declared twice
         */
        public @NonNull Builder tmpfs(@NonNull Map<String, Long> tmpfs) {
            Map<String, Long> merged = new LinkedHashMap<>(this.tmpfs);
            for (Map.Entry<String, Long> mount : tmpfs.entrySet()) {
                if (merged.putIfAbsent(mount.getKey(), mount.getValue()) != null) {
                    throw new IllegalArgumentException("tmpfs " + mount.getKey() + " is declared twice");
                }
            }
            this.tmpfs = merged;
            return this;
        }

        public @NonNull Builder healthCheck(@Nullable HealthCheck healthCheck) {
            this.healthCheck = healthCheck;
            return this;
        }

        public @NonNull Builder rootDiskGb(@Nullable Integer rootDiskGb) {
            this.rootDiskGb = rootDiskGb;
            return this;
        }

        public @NonNull Builder networkLimitMbit(@Nullable Integer networkLimitMbit) {
            this.networkLimitMbit = networkLimitMbit;
            return this;
        }

        /** The host uid the workload runs as; null keeps the image's own user. */
        public @NonNull Builder runUser(@Nullable Integer runUser) {
            this.runUser = runUser;
            return this;
        }

        /** Whether the primary process gets a pseudo-terminal; see the record docblock. */
        public @NonNull Builder tty(boolean tty) {
            this.tty = tty;
            return this;
        }

        /** How the guest's main NIC is attached; HIDDEN unless a machine kind declares otherwise. */
        public @NonNull Builder networkMode(@NonNull GuestNetworkMode networkMode) {
            this.networkMode = networkMode;
            return this;
        }

        /** The fixed address of the main NIC, as GuestMacAddress spells it; null lets the daemon pick one. */
        public @NonNull Builder macAddress(@Nullable String macAddress) {
            this.macAddress = macAddress;
            return this;
        }

        /** Whether the guest may run containers of its own. */
        public @NonNull Builder nesting(boolean nesting) {
            this.nesting = nesting;
            return this;
        }

        /** Whether a VM boots a classic BIOS instead of UEFI; see the record docblock. */
        public @NonNull Builder legacyBios(boolean legacyBios) {
            this.legacyBios = legacyBios;
            return this;
        }

        /** The storage pool the disks are made on, as GuestStoragePool reads it; null keeps the daemon's default. */
        public @NonNull Builder storagePool(@Nullable String storagePool) {
            this.storagePool = storagePool;
            return this;
        }

        /** The data disks the record holds, as InstanceDevices.diskSizesOf reads them. */
        public @NonNull Builder dataDisksGb(@NonNull Map<String, Integer> dataDisksGb) {
            this.dataDisksGb = dataDisksGb;
            return this;
        }

        /** Whether a VM is given a TPM; see the record docblock. */
        public @NonNull Builder tpm(boolean tpm) {
            this.tpm = tpm;
            return this;
        }

        /** Whether its daemon leaves its start to Hohenheim; see the record docblock. */
        public @NonNull Builder controllerStarts(boolean controllerStarts) {
            this.controllerStarts = controllerStarts;
            return this;
        }

        /** The server's device files the workload is made with; see the record docblock. */
        public @NonNull Builder deviceFiles(@NonNull List<String> deviceFiles) {
            this.deviceFiles = deviceFiles;
            return this;
        }

        /** What the guest's own system drives without extra drivers; see the record docblock. */
        public @NonNull Builder guestDrivers(@NonNull GuestDrivers guestDrivers) {
            this.guestDrivers = guestDrivers;
            return this;
        }

        /** The system the guest runs; see the record docblock. */
        public @NonNull Builder guestSystem(@NonNull GuestSystem guestSystem) {
            this.guestSystem = guestSystem;
            return this;
        }

        /** The cards on networks of one's own; {@link InstanceSpec#withNetworkCards} also sets the mode they ask. */
        public @NonNull Builder networkCards(@NonNull List<NetworkCard> networkCards) {
            this.networkCards = List.copyOf(networkCards);
            return this;
        }

        /** The name server an imported machine is given before its first start, null to leave its own. */
        public @NonNull Builder importedNameServer(@Nullable String address) {
            this.importedNameServer = address;
            return this;
        }

        public @NonNull InstanceSpec build() {
            return new InstanceSpec(this.handle, this.image, this.command, this.entrypoint, this.env,
                this.volumes, this.binds, this.publications, this.limits, this.hardening,
                this.ownerLabels, this.cloudInitUserData, this.imageFingerprint,
                this.imageOrigin, this.secureBoot, this.guestAgent, this.tmpfs,
                this.healthCheck, this.rootDiskGb, this.networkLimitMbit, this.runUser,
                this.tty, this.workdir, this.home, this.networkMode, this.macAddress, this.nesting, this.legacyBios,
                this.storagePool, this.dataDisksGb, this.tpm, this.controllerStarts, this.deviceFiles,
                this.guestDrivers, this.guestSystem, this.networkCards, this.importedNameServer);
        }
    }

    /**
     * A copy with its cards on networks of one's own; one that takes its network's way out makes the network the
     * guest's connection ({@link GuestNetworkMode#NETWORK}), whatever its settings say.
     */
    public @NonNull InstanceSpec withNetworkCards(@NonNull List<NetworkCard> cards) {
        GuestNetworkMode mode = NetworkCard.mainOf(cards) != null ? GuestNetworkMode.NETWORK
            : this.networkMode == GuestNetworkMode.NETWORK ? GuestNetworkMode.HIDDEN : this.networkMode;
        return new InstanceSpec(this.handle, this.image, this.command, this.entrypoint, this.env, this.volumes,
            this.binds, this.publications, this.limits, this.hardening, this.ownerLabels,
            this.cloudInitUserData, this.imageFingerprint, this.imageOrigin, this.secureBoot,
            this.guestAgent, this.tmpfs, this.healthCheck, this.rootDiskGb,
            this.networkLimitMbit, this.runUser, this.tty, this.workdir, this.home, mode,
            this.macAddress, this.nesting, this.legacyBios, this.storagePool, this.dataDisksGb, this.tpm,
            this.controllerStarts, this.deviceFiles, this.guestDrivers,
            this.guestSystem, cards, this.importedNameServer);
    }

    /** A copy given this environment. */
    public @NonNull InstanceSpec withEnv(@NonNull Map<String, String> given) {
        return new InstanceSpec(this.handle, this.image, this.command, this.entrypoint, given, this.volumes,
            this.binds, this.publications, this.limits, this.hardening, this.ownerLabels,
            this.cloudInitUserData, this.imageFingerprint, this.imageOrigin, this.secureBoot,
            this.guestAgent, this.tmpfs, this.healthCheck, this.rootDiskGb,
            this.networkLimitMbit, this.runUser, this.tty, this.workdir, this.home, this.networkMode,
            this.macAddress, this.nesting, this.legacyBios, this.storagePool, this.dataDisksGb, this.tpm,
            this.controllerStarts, this.deviceFiles, this.guestDrivers,
            this.guestSystem, this.networkCards, this.importedNameServer);
    }

    /**
     * The FIRST declared publication, or null -- the single-publication reading every
     * one-port tier already had. Derived from {@link #publications()}, which stays the
     * one source of truth; there is no second place a publication can be declared.
     */
    public @Nullable PortPublication publication() {
        return this.publications.isEmpty() ? null : this.publications.get(0);
    }

    /**
     * A copy whose publications carry the host ports the pre-allocation step claimed,
     * positionally (the list order is the declaration order and never changes).
     *
     * @throws IllegalStateException when the sizes disagree -- a spec created from a
     *         mismatched claim list would bind ports nobody reserved
     */
    public @NonNull InstanceSpec withPreallocatedPorts(@NonNull List<PortPublication> claimed) {
        if (claimed.size() != this.publications.size()) {
            throw new IllegalStateException("Spec '" + this.handle + "' declares "
                + this.publications.size() + " publications but " + claimed.size()
                + " were claimed");
        }
        return new InstanceSpec(this.handle, this.image, this.command, this.entrypoint, this.env, this.volumes,
            this.binds, List.copyOf(claimed), this.limits, this.hardening,
            this.ownerLabels, this.cloudInitUserData, this.imageFingerprint, this.imageOrigin,
            this.secureBoot, this.guestAgent, this.tmpfs, this.healthCheck, this.rootDiskGb,
            this.networkLimitMbit, this.runUser, this.tty, this.workdir, this.home, this.networkMode,
            this.macAddress, this.nesting, this.legacyBios, this.storagePool, this.dataDisksGb, this.tpm,
            this.controllerStarts, this.deviceFiles, this.guestDrivers,
            this.guestSystem, this.networkCards, this.importedNameServer);
    }

    /** A copy carrying the record's pinned resolved image identity. */
    public @NonNull InstanceSpec withImageFingerprint(@Nullable String fingerprint) {
        return new InstanceSpec(this.handle, this.image, this.command, this.entrypoint, this.env, this.volumes,
            this.binds, this.publications, this.limits, this.hardening, this.ownerLabels,
            this.cloudInitUserData, fingerprint, this.imageOrigin, this.secureBoot,
            this.guestAgent, this.tmpfs, this.healthCheck, this.rootDiskGb,
            this.networkLimitMbit, this.runUser, this.tty, this.workdir, this.home, this.networkMode,
            this.macAddress, this.nesting, this.legacyBios, this.storagePool, this.dataDisksGb, this.tpm,
            this.controllerStarts, this.deviceFiles, this.guestDrivers,
            this.guestSystem, this.networkCards, this.importedNameServer);
    }

    /** A copy made from this image instead: an image id the daemon holds, which a create never pulls. */
    public @NonNull InstanceSpec withImage(@NonNull String image) {
        return new InstanceSpec(this.handle, image, this.command, this.entrypoint, this.env, this.volumes,
            this.binds, this.publications, this.limits, this.hardening, this.ownerLabels,
            this.cloudInitUserData, this.imageFingerprint, this.imageOrigin, this.secureBoot,
            this.guestAgent, this.tmpfs, this.healthCheck, this.rootDiskGb,
            this.networkLimitMbit, this.runUser, this.tty, this.workdir, this.home, this.networkMode,
            this.macAddress, this.nesting, this.legacyBios, this.storagePool, this.dataDisksGb, this.tpm,
            this.controllerStarts, this.deviceFiles, this.guestDrivers,
            this.guestSystem, this.networkCards, this.importedNameServer);
    }

    /**
     * A copy mounting these named volumes instead of its own: the spec under which an app that kept its volumes as
     * named volumes before its kind mounted host folders reaches them, to move or remove them.
     */
    public @NonNull InstanceSpec withVolumes(@NonNull Map<String, String> named) {
        return new InstanceSpec(this.handle, this.image, this.command, this.entrypoint, this.env, named,
            this.binds, this.publications, this.limits, this.hardening, this.ownerLabels,
            this.cloudInitUserData, this.imageFingerprint, this.imageOrigin, this.secureBoot,
            this.guestAgent, this.tmpfs, this.healthCheck, this.rootDiskGb,
            this.networkLimitMbit, this.runUser, this.tty, this.workdir, this.home, this.networkMode,
            this.macAddress, this.nesting, this.legacyBios, this.storagePool, this.dataDisksGb, this.tpm,
            this.controllerStarts, this.deviceFiles, this.guestDrivers,
            this.guestSystem, this.networkCards, this.importedNameServer);
    }

    /** A copy whose daemon leaves (or no longer leaves) its start to Hohenheim, as its server's start order says. */
    public @NonNull InstanceSpec withControllerStarts(boolean starts) {
        return new InstanceSpec(this.handle, this.image, this.command, this.entrypoint, this.env, this.volumes,
            this.binds, this.publications, this.limits, this.hardening, this.ownerLabels,
            this.cloudInitUserData, this.imageFingerprint, this.imageOrigin, this.secureBoot,
            this.guestAgent, this.tmpfs, this.healthCheck, this.rootDiskGb,
            this.networkLimitMbit, this.runUser, this.tty, this.workdir, this.home, this.networkMode,
            this.macAddress, this.nesting, this.legacyBios, this.storagePool, this.dataDisksGb, this.tpm, starts,
            this.deviceFiles, this.guestDrivers, this.guestSystem, this.networkCards, this.importedNameServer);
    }

    /** A copy made on this pool instead: the spec under which a guest lands on another server's default pool. */
    public @NonNull InstanceSpec withStoragePool(@Nullable String pool) {
        return new InstanceSpec(this.handle, this.image, this.command, this.entrypoint, this.env, this.volumes,
            this.binds, this.publications, this.limits, this.hardening, this.ownerLabels,
            this.cloudInitUserData, this.imageFingerprint, this.imageOrigin, this.secureBoot,
            this.guestAgent, this.tmpfs, this.healthCheck, this.rootDiskGb,
            this.networkLimitMbit, this.runUser, this.tty, this.workdir, this.home, this.networkMode,
            this.macAddress, this.nesting, this.legacyBios, pool, this.dataDisksGb, this.tpm,
            this.controllerStarts, this.deviceFiles, this.guestDrivers,
            this.guestSystem, this.networkCards, this.importedNameServer);
    }

    /** A copy holding these data disks: the spec of a restore whose disks were recorded after it was resolved. */
    public @NonNull InstanceSpec withDataDisksGb(@NonNull Map<String, Integer> disks) {
        return new InstanceSpec(this.handle, this.image, this.command, this.entrypoint, this.env, this.volumes,
            this.binds, this.publications, this.limits, this.hardening, this.ownerLabels,
            this.cloudInitUserData, this.imageFingerprint, this.imageOrigin, this.secureBoot,
            this.guestAgent, this.tmpfs, this.healthCheck, this.rootDiskGb,
            this.networkLimitMbit, this.runUser, this.tty, this.workdir, this.home, this.networkMode,
            this.macAddress, this.nesting, this.legacyBios, this.storagePool, disks, this.tpm,
            this.controllerStarts, this.deviceFiles, this.guestDrivers,
            this.guestSystem, this.networkCards, this.importedNameServer);
    }

    /**
     * This workload's spec for a one-shot run beside it: the same image, user, workdir, storage, limits, hardening
     * and owner labels, running {@code command} with {@code env}, publishing no port, with no health check and no
     * pseudo-terminal (nobody attaches to it).
     */
    public @NonNull InstanceSpec asOneShot(@NonNull List<String> command, @NonNull Map<String, String> env) {
        return new InstanceSpec(this.handle, this.image, command, null, env, this.volumes,
            this.binds, List.of(), this.limits, this.hardening, this.ownerLabels,
            this.cloudInitUserData, this.imageFingerprint, this.imageOrigin, this.secureBoot,
            this.guestAgent, this.tmpfs, null, this.rootDiskGb,
            this.networkLimitMbit, this.runUser, false, this.workdir, this.home, this.networkMode,
            this.macAddress, this.nesting, this.legacyBios, this.storagePool, this.dataDisksGb, this.tpm,
            this.controllerStarts, this.deviceFiles, this.guestDrivers,
            this.guestSystem, this.networkCards, this.importedNameServer);
    }

    /**
     * This workload's spec under another handle, holding nothing of its identity on the network: no fixed MAC and no
     * published port, so it may land beside the workload itself while that one keeps both; on the same storage pool.
     *
     * AIDEV-NOTE: it keeps the record's owner labels on purpose: the stand-in's data disks are attributed to the
     * record before the workload's disks take them (IncusDeviceLane.requireOwnedVolume asks exactly that). It is never
     * taken for the record's guest: every Incus reader of a guest (status, files, devices, claim) asks by handle, and
     * no Incus reader lists instances by owner; a leftover one is removed by the boot settle of its restore
     * (InstanceSnapshots.settleInterruptedRestore).
     */
    public @NonNull InstanceSpec asStandIn(@NonNull String standInHandle) {
        // Nor its addresses on networks of one's own: the stand-in is hidden as a guest without them is.
        GuestNetworkMode mode = this.networkMode == GuestNetworkMode.NETWORK ? GuestNetworkMode.HIDDEN
            : this.networkMode;
        return new InstanceSpec(standInHandle, this.image, this.command, this.entrypoint, this.env, this.volumes,
            this.binds, List.of(), this.limits, this.hardening, this.ownerLabels,
            this.cloudInitUserData, this.imageFingerprint, this.imageOrigin, this.secureBoot,
            this.guestAgent, this.tmpfs, this.healthCheck, this.rootDiskGb,
            this.networkLimitMbit, this.runUser, this.tty, this.workdir, this.home, mode,
            null, this.nesting, this.legacyBios, this.storagePool, this.dataDisksGb, this.tpm,
            this.controllerStarts, this.deviceFiles, this.guestDrivers,
            this.guestSystem, List.of(), this.importedNameServer);
    }

    private static @NonNull List<PortPublication> listOf(@Nullable PortPublication one) {
        return one == null ? List.of() : List.of(one);
    }
}
