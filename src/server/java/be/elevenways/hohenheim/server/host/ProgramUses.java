package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.host.VolumeBackendRegistry;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.HohenheimRoles.Role;
import be.elevenways.hohenheim.server.files.NfsOpenings;
import be.elevenways.hohenheim.server.host.pool.DiskPoolType;
import be.elevenways.hohenheim.server.host.pool.DiskPoolTypes;
import be.elevenways.hohenheim.server.outside.CheckKinds;
import be.elevenways.hohenheim.server.source.SiteSources;
import be.elevenways.hohenheim.server.source.SshProviderKind;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.hohenheim.server.vpn.VpnLanRoute;
import be.elevenways.hohenheim.shared.RemoteFolderKind;
import be.elevenways.hohenheim.shared.RemoteFolderKinds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The registry of what runs programs on a server ({@link ProgramUse}), and the uses Hohenheim itself has: each judged
 * from the rows and settings that already say whether it is configured there, never from a second set of flags.
 *
 * AIDEV-NOTE: a use the controller's own machine alone runs (a git checkout, an ssh connection out) is judged on the
 * controller's own server only, whatever server the app it serves runs on: git checks out on the controller.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class ProgramUses {

    public static final Registry<ProgramUse> REGISTRY = Registry.autoLoaded(HohenheimIds.id("program_use"));

    /** An app built from a Git repository: its checkout runs git on the controller. */
    public static final ProgramUse GIT_BUILDS = onController("git_builds", List.of(ServerPrograms.GIT),
        ProgramUses::anAppBuildsFromGit);

    /** A server reached over ssh: its lane, the scan that pins its key, its client key. */
    public static final ProgramUse SSH_SERVERS = onController("ssh_servers",
        List.of(ServerPrograms.SSH, ServerPrograms.SSH_KEYSCAN, ServerPrograms.SSH_KEYGEN),
        () -> anyServer(HostModel::hasSshLane));

    /** A Git connection over SSH. */
    public static final ProgramUse SSH_GIT = onController("ssh_git", List.of(ServerPrograms.SSH),
        () -> Models.get(GitProviderModel.class).find()
            .where(GitProviderModel.KIND.eq(SshProviderKind.ID.toString())).first() != null);

    /** An Incus server reached over HTTPS, whose client certificate the controller makes. */
    public static final ProgramUse INCUS_HTTPS = onController("incus_https", List.of(ServerPrograms.OPENSSL),
        () -> anyServer(HostModel::isIncusHttps));

    /** A machine watched from outside that answers only a ping. */
    public static final ProgramUse OUTSIDE_PING = onController("outside_ping", List.of(ServerPrograms.PING),
        () -> Models.get(WatchedThingModel.class).find()
            .where(WatchedThingModel.KIND.eq(CheckKinds.PING.token())).first() != null);

    /** The SSH brute-force watch of the firewall role. */
    public static final ProgramUse SSH_WATCH = onController("ssh_watch", List.of(ServerPrograms.JOURNALCTL),
        () -> HohenheimRoles.enabled(Role.FIREWALL)
            && HohenheimSettings.isOn(HohenheimSettings.Security.SSH_WATCH_ENABLED));

    /** What is started after an SSH sign-in to this server (SshRecording). */
    public static final ProgramUse SSH_RECORDING = onController("ssh_recording", List.of(ServerPrograms.AUDITD,
        ServerPrograms.AUDITCTL, ServerPrograms.LOGINCTL), SshRecording::wanted);

    /** Bans and per-app firewall rules, on the controller's machine and every server reached over ssh. */
    public static final ProgramUse FIREWALL = everywhere("firewall", List.of(ServerPrograms.NFT),
        server -> HohenheimSettings.isOn(HohenheimSettings.Security.NFTABLES_ENABLED)
            && (ServerPrograms.isController(server) || HostModel.hasSshLane(server)));

    /** Root work through the privileged helper, on a server whose shell is no root's. */
    public static final ProgramUse PRIVILEGED = everywhere("privileged", List.of(ServerPrograms.SUDO),
        server -> !HostShell.forHost(server).elevated());

    /** App folders on the server's storage areas, by what each area's kind runs. */
    public static final ProgramUse STORAGE_AREAS = register(new Use("storage_areas", ProgramUses::areaPrograms,
        ProgramUses::areaProgramsOn));

    /** The health of the drives the server's inventory lists. */
    public static final ProgramUse DRIVE_HEALTH = everywhere("drive_health", List.of(ServerPrograms.SMARTCTL),
        server -> !Models.get(HostDriveModel.class).findByServerId(server.get(HostModel.ID)).isEmpty());

    /** What a drive holds, read where LVM is installed: its absence says no drive holds LVM, so nothing needs it. */
    public static final ProgramUse DRIVE_HOLDINGS = everywhere("drive_holdings", List.of(ServerPrograms.PVS),
        server -> false);

    /** The Docker runtime of a Docker server: on the controller's own one, while a role runs apps on Docker. */
    public static final ProgramUse DOCKER_RUNTIME = everywhere("docker_runtime", List.of(ServerPrograms.DOCKERD),
        server -> !HostModel.isIncus(server)
            && (!ServerPrograms.isController(server) || HohenheimRoles.dockerRequired()));

    /** A Docker server reached over ssh: the daemon is dialled through its client. */
    public static final ProgramUse DOCKER_OVER_SSH = everywhere("docker_over_ssh", List.of(ServerPrograms.DOCKER),
        server -> !HostModel.isIncus(server) && HostModel.hasSshLane(server));

    /** A workspace's runtime image on an Incus server with apps: built with Docker there and imported into Incus. */
    public static final ProgramUse INCUS_IMAGES = everywhere("incus_images",
        List.of(ServerPrograms.INCUS, ServerPrograms.DOCKER), server -> HostModel.isIncus(server) && holdsApps(server));

    /** An operator's import of a compressed backup or a machine's disk: asked only when one is imported. */
    public static final ProgramUse MACHINE_IMPORT = everywhere("machine_import",
        List.of(ServerPrograms.ZSTD, ServerPrograms.QEMU_IMG),
        server -> false);

    /** The check of an app's published ports, on the server it runs on. */
    public static final ProgramUse PORT_PROBES = everywhere("port_probes", List.of(ServerPrograms.CURL),
        ProgramUses::holdsApps);

    /** @return whether any app runs on the server */
    private static boolean holdsApps(@NonNull Row server) {
        return Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.eq(server.get(HostModel.ID)))
            .first() != null;
    }

    /** A disk pool on the server: its arrays, partitions, LVM, filesystem and its mount at boot. */
    public static final ProgramUse DISK_POOLS = everywhere("disk_pools", diskPoolPrograms(),
        server -> aPoolRuns(server, "disk_pools"));

    /** A pool of drives as they are on the server: its join, its members' mounts and their units, their checks. */
    public static final ProgramUse JOINED_POOLS = everywhere("joined_pools", List.of(ServerPrograms.MERGERFS,
        ServerPrograms.RSYNC, ServerPrograms.SETFATTR, ServerPrograms.GETFATTR, ServerPrograms.FUSERMOUNT3,
        ServerPrograms.BTRFS, ServerPrograms.SYSTEMCTL, ServerPrograms.CHATTR, ServerPrograms.LSATTR,
        ServerPrograms.SYSTEMD_RUN),
        server -> aPoolRuns(server, "joined_pools"));

    /** A pool of one drive on the server: its partition, its XFS filesystem with project quotas, its mount's units. */
    public static final ProgramUse SINGLE_DRIVE_POOLS = everywhere("single_drive_pools", List.of(ServerPrograms.SGDISK,
        ServerPrograms.MKFS_XFS, ServerPrograms.XFS_QUOTA, ServerPrograms.XFS_IO, ServerPrograms.UDEVADM,
        ServerPrograms.SYSTEMCTL, ServerPrograms.CHATTR), server -> aPoolRuns(server, "single_drive_pools"));

    /** The server's own system mirror given a half: its arrays, its partition table copied, its boot entry. */
    public static final ProgramUse SYSTEM_MIRROR = everywhere("system_mirror", List.of(ServerPrograms.MDADM,
        ServerPrograms.SGDISK, ServerPrograms.UDEVADM, ServerPrograms.EFIBOOTMGR), SystemMirror::mirrored);

    /**
     * @return whether a pool of the server is of a type whose programs are the use {@code path}: a server with only a
     *         pool of drives as they are is never asked for mdadm, nor one with only RAID 6 pools for mergerfs
     */
    private static boolean aPoolRuns(@NonNull Row server, @NonNull String path) {
        for (Row pool : Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID))) {
            DiskPoolType type = DiskPoolTypes.of(pool);
            if (type != null && type.programs().id().getPath().equals(path)) {
                return true;
            }
        }
        return false;
    }

    /** @return what a disk pool runs */
    private static @NonNull List<ServerProgram> diskPoolPrograms() {
        List<ServerProgram> programs = new ArrayList<>(List.of(ServerPrograms.MDADM, ServerPrograms.SGDISK,
            ServerPrograms.MKFS_BTRFS, ServerPrograms.BTRFS, ServerPrograms.UDEVADM, ServerPrograms.SYSTEMCTL,
            ServerPrograms.FILEFRAG));
        programs.addAll(ServerPrograms.LVM);
        return List.copyOf(programs);
    }

    /** The installer itself and an operator's own look: nothing in Hohenheim runs them. */
    public static final ProgramUse OPERATOR = everywhere("operator", List.of(ServerPrograms.SQLITE3,
        ServerPrograms.GPG, ServerPrograms.UNZIP, ServerPrograms.DIG), server -> false);

    /** A virtual machine given a TPM, on the server it runs on: what its kind says its settings need there. */
    public static final ProgramUse GUEST_TPM = everywhere("guest_tpm", List.of(ServerPrograms.SWTPM),
        server -> anAppNeeds(server, ServerPrograms.SWTPM));

    /**
     * A card given whole to a virtual machine, left alone by the server from its first moment: offered where the
     * server's last device read found a card it can give whole (HostDevices.givesCardsWhole).
     */
    public static final ProgramUse CARDS_APART = everywhere("cards_apart", List.of(ServerPrograms.UPDATE_INITRAMFS,
        ServerPrograms.LSINITRAMFS, ServerPrograms.MODPROBE), HostDevices::givesCardsWhole);

    /** The kernel setting that keeps a card apart, where the firmware offers it and the kernel does not use it yet. */
    public static final ProgramUse KERNEL_SETTING = everywhere("kernel_setting", List.of(ServerPrograms.UPDATE_GRUB),
        HostDevices::needsKernelSetting);

    /** A restart of the server an operator asks, on every server. */
    public static final ProgramUse SERVER_RESTART = everywhere("server_restart", List.of(ServerPrograms.SYSTEMD_RUN),
        server -> true);

    /** The names of its cards, on a server without an Incus daemon to name them (HostDevices). */
    public static final ProgramUse DEVICE_NAMES = everywhere("device_names", List.of(ServerPrograms.LSPCI),
        server -> !HostModel.isIncus(server));

    /**
     * The group and default ACL of a server's shared folders on its own storage (the helper's volume-share), where it
     * holds one; a folder of another machine has no group of Hohenheim's.
     */
    public static final ProgramUse SHARED_FOLDERS = everywhere("shared_folders", List.of(ServerPrograms.SETFACL,
        ServerPrograms.GETFACL),
        server -> Models.get(SharedFolderModel.class).findOnServer(server.get(HostModel.ID)).stream()
            .anyMatch(folder -> folder.get(SharedFolderModel.REMOTE_KIND) == null));

    /**
     * The route table of a network's way out through one of its apps (OwnNetworks), applied under its table's lock,
     * and the probe of whether anything leaves through it (WayOutWatch), where a network leaves so.
     */
    public static final ProgramUse NETWORK_WAY_OUT = everywhere("network_way_out", List.of(ServerPrograms.IP,
        ServerPrograms.FLOCK, ServerPrograms.DIG),
        server -> Models.get(NetworkModel.class).findOnServers(List.of(server.get(HostModel.ID))).stream()
            .anyMatch(network -> network.get(NetworkModel.GATEWAY_INSTANCE_ID) != null));

    /**
     * A server's own screen showing a page or nothing (ServerScreens): the compositor and the terminal switch, the
     * browser for a page, the output switch for nothing; asked only where an operator chose it, never of every server
     * with a display.
     */
    public static final ProgramUse SERVER_SCREEN = register(new Use("server_screen",
        () -> List.of(ServerPrograms.CAGE, ServerPrograms.CHVT, ServerPrograms.FIREFOX, ServerPrograms.WLR_RANDR),
        ProgramUses::screenPrograms));

    /**
     * @return the programs what the server's screen is chosen to show runs there, over all its rows (one showing at
     *         another hour needs them too): the compositor and its switch for any row, the browser for a page, the
     *         switch of every output for nothing
     */
    private static @NonNull List<ServerProgram> screenPrograms(@NonNull Row server) {
        Set<ScreenShows.Helper> helpers = EnumSet.noneOf(ScreenShows.Helper.class);
        for (ScreenProgramme.Row row : ServerScreens.programmeOf(server).readableRows()) {
            helpers.add(Objects.requireNonNull(ServerScreens.choiceOf(row.shows())).shows().helper());
        }
        List<ServerProgram> programs = new ArrayList<>();
        if (!helpers.isEmpty()) {
            programs.addAll(List.of(ServerPrograms.CAGE, ServerPrograms.CHVT));
        }
        if (helpers.contains(ScreenShows.Helper.PAGE)) {
            programs.add(ServerPrograms.FIREFOX);
        }
        if (helpers.contains(ScreenShows.Helper.NOTHING)) {
            programs.add(ServerPrograms.WLR_RANDR);
        }
        return programs;
    }

    /**
     * The server an operator chose to route its local network into the VPN (VpnLanRoute): the NetBird client, and the
     * fetch and check of its repository's key the helper runs before installing it.
     */
    public static final ProgramUse VPN_LAN_ROUTE = everywhere("vpn_lan_route", List.of(ServerPrograms.NETBIRD,
        ServerPrograms.GPG, ServerPrograms.CURL), VpnLanRoute::routes);

    /** A shared folder of another machine on the server: the program its kind mounts with (RemoteFolders). */
    public static final ProgramUse REMOTE_FOLDERS = register(new Use("remote_folders", ProgramUses::remotePrograms,
        ProgramUses::remoteProgramsOn));

    /** A server switched to serve its shared folders to computers (ServedFolders): Samba and its tools. */
    public static final ProgramUse SERVED_FOLDERS = everywhere("served_folders", List.of(ServerPrograms.SMBD,
        ServerPrograms.SMBCONTROL, ServerPrograms.PDBEDIT, ServerPrograms.TESTPARM),
        server -> Boolean.TRUE.equals(server.get(HostModel.SERVES_FOLDERS)));

    /** A server with a shared folder opened by NFS (NfsOpenings): the NFS server of the kernel, set by its one program. */
    public static final ProgramUse NFS_OPENINGS = everywhere("nfs_openings", List.of(ServerPrograms.EXPORTFS),
        NfsOpenings::opensAny);

    /**
     * The addresses Hohenheim never bans kept out of sshd's penalties (SshPenalties), on a server reached over SSH,
     * which has its sshd by that fact; the controller's own machine without one is told nothing (the arm writes none).
     */
    public static final ProgramUse SSH_PENALTIES = everywhere("ssh_penalties", List.of(ServerPrograms.SSHD),
        HostModel::hasSshLane);

    /** The guard that ends one process of a server standing still for memory, on every machine it is not switched off. */
    public static final ProgramUse MEMORY_GUARD = everywhere("memory_guard", List.of(ServerPrograms.PERL,
        ServerPrograms.SYSTEMD_DETECT_VIRT),
        server -> HostReadings.measurable(server) && MemoryGuard.watches(server)
            && MemoryGuard.SWITCH.chosenOf(server).on() && !MemoryGuard.contained(server));

    /** @return the program every kind of a folder on another machine is mounted with, and a server's NFS Kerberos */
    private static @NonNull List<ServerProgram> remotePrograms() {
        Set<ServerProgram> programs = new LinkedHashSet<>();
        for (RemoteFolderKind kind : RemoteFolderKinds.all()) {
            programs.add(Objects.requireNonNull(ServerPrograms.byCommand(kind.mountProgram()), kind.mountProgram()));
        }
        programs.addAll(ServerPrograms.NFS_KERBEROS);
        return new ArrayList<>(programs);
    }

    /** @return the programs the server's folders on other machines are mounted with, and its NFS Kerberos once set */
    private static @NonNull List<ServerProgram> remoteProgramsOn(@NonNull Row server) {
        Set<ServerProgram> programs = new LinkedHashSet<>();
        for (Row folder : Models.get(SharedFolderModel.class).find().where(SharedFolderModel.SERVER_ID.eq(
                server.get(HostModel.ID))).and(SharedFolderModel.REMOTE_KIND.isNotNull()).all()) {
            programs.addAll(RemoteFolders.programsOf(folder));
        }
        if (server.get(HostModel.KERBEROS_REALM) != null) {
            programs.addAll(ServerPrograms.NFS_KERBEROS);
        }
        return new ArrayList<>(programs);
    }

    /** @return whether an app on the server declares settings that make it run {@code program} */
    private static boolean anAppNeeds(@NonNull Row server, @NonNull ServerProgram program) {
        for (Row instance : Models.get(InstanceModel.class).find()
                .where(InstanceModel.HOST_ID.eq(server.get(HostModel.ID))).all()) {
            InstanceKindHandler kind = InstanceKinds.handlerOf(instance);
            if (kind == null) {
                continue;
            }
            for (InstanceKindHandler.ProgramNeed need : kind.programsNeeded(InstanceModel.settingsOf(instance))) {
                if (need.program() == program) {
                    return true;
                }
            }
        }
        return false;
    }

    private ProgramUses() {
    }

    /** One use, its words under {@code use_<path>} and {@code refused_<path>}. */
    private record Use(@NonNull Identifier id, @NonNull Supplier<List<ServerProgram>> declared,
                       @NonNull Function<Row, List<ServerProgram>> needed) implements ProgramUse {

        Use(@NonNull String path, @NonNull Supplier<List<ServerProgram>> declared,
            @NonNull Function<Row, List<ServerProgram>> needed) {
            this(HohenheimIds.id(path), declared, needed);
        }

        @Override
        public @NonNull Microcopy label() {
            return HohenheimMicrocopy.HOST_PROGRAM.of("use_" + this.id.getPath());
        }

        @Override
        public @NonNull Microcopy refused() {
            return HohenheimMicrocopy.HOST_PROGRAM.of("refused_" + this.id.getPath());
        }

        @Override
        public @NonNull List<ServerProgram> programs() {
            return this.declared.get();
        }

        @Override
        public @NonNull List<ServerProgram> neededOn(@NonNull Row server) {
            return this.needed.apply(server);
        }
    }

    private static @NonNull ProgramUse register(@NonNull ProgramUse use) {
        REGISTRY.add(use.id(), ProgramUses.class, use);
        return use;
    }

    /** A use every server it is configured on runs there. */
    private static @NonNull ProgramUse everywhere(@NonNull String path, @NonNull List<ServerProgram> programs,
                                                  @NonNull Predicate<Row> configured) {
        return register(new Use(path, () -> programs, server -> configured.test(server) ? programs : List.of()));
    }

    /** A use the controller's own machine runs, configured install-wide. */
    private static @NonNull ProgramUse onController(@NonNull String path, @NonNull List<ServerProgram> programs,
                                                    @NonNull Supplier<Boolean> configured) {
        return everywhere(path, programs, server -> ServerPrograms.isController(server) && configured.get());
    }

    /** @return whether any server record matches */
    private static boolean anyServer(@NonNull Predicate<Row> matching) {
        for (Row server : Models.get(HostModel.class).find().all()) {
            if (matching.test(server)) {
                return true;
            }
        }
        return false;
    }

    /** @return whether any app's own settings name a Git repository it is built from */
    private static boolean anAppBuildsFromGit() {
        for (Row instance : Models.get(InstanceModel.class).find().all()) {
            Map<String, Object> settings = SiteSources.settingsOfInstance(instance);
            if (settings != null && SiteSources.hasRepository(settings)) {
                return true;
            }
        }
        return false;
    }

    /** @return every program a filesystem kind of a storage area runs */
    private static @NonNull List<ServerProgram> areaPrograms() {
        Set<ServerProgram> programs = new LinkedHashSet<>();
        for (VolumeBackend backend : VolumeBackendRegistry.REGISTRY) {
            if (backend instanceof VolumeBackendKind kind) {
                programs.addAll(kind.programs());
            }
        }
        return new ArrayList<>(programs);
    }

    /** @return the programs the kinds of the server's storage areas run */
    private static @NonNull List<ServerProgram> areaProgramsOn(@NonNull Row server) {
        Set<ServerProgram> programs = new LinkedHashSet<>();
        for (StorageAreas.Area area : StorageAreas.of(server)) {
            if (area.kind() instanceof VolumeBackendKind kind) {
                programs.addAll(kind.programs());
            }
        }
        return new ArrayList<>(programs);
    }
}
