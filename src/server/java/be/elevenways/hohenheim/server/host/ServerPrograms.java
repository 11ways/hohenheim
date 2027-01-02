package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.host.ServerProgram.InstallerStep;
import be.elevenways.hohenheim.server.host.ServerProgram.RunsOn;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * THE home of the programs Hohenheim runs by name on a machine ({@link ServerProgram}): each with the Debian package
 * that brings it and the installer step that installs it, and the one refusal of work whose program is missing.
 *
 * AIDEV-NOTE: tools/install-host.sh's package lists and docs/deploy-native.md's table are bound to this registry both
 * ways by ServerProgramsDriftTest, which also reads every command the privileged helper and the heartbeat's read run.
 * A program from one of Debian's required packages ({@link InstallerStep#DEBIAN}) is declared for that audit only: no
 * server is asked for it. Programs run inside a container or a guest (a database dump, a workspace's own git) are no
 * server's programs and are not declared here.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class ServerPrograms {

    public static final Registry<ServerProgram> REGISTRY = Registry.autoLoaded(HohenheimIds.id("server_program"));

    /** Checking out a Git source on the controller. */
    public static final ServerProgram GIT = controller("git", "git", InstallerStep.BASE);

    /** Every ssh connection out: a server's lane, a Git remote over SSH. */
    public static final ServerProgram SSH = controller("ssh", "openssh-client", InstallerStep.BASE);

    /** Making a server's ssh client key. */
    public static final ServerProgram SSH_KEYGEN = controller("ssh-keygen", "openssh-client", InstallerStep.BASE);

    /** Reading the keys a server offers, to pin one. */
    public static final ServerProgram SSH_KEYSCAN = controller("ssh-keyscan", "openssh-client", InstallerStep.BASE);

    /** Making an Incus client certificate. */
    public static final ServerProgram OPENSSL = controller("openssl", "openssl", InstallerStep.BASE);

    /** Asking a machine that answers only a ping. */
    public static final ServerProgram PING = controller("ping", "iputils-ping", InstallerStep.BASE);

    /** Following sshd's journal for brute force. */
    public static final ServerProgram JOURNALCTL = controller("journalctl", "systemd", InstallerStep.BASE);

    /** Who an SSH sign-in is that began before its recorder did. */
    public static final ServerProgram LOGINCTL = controller("loginctl", "systemd", InstallerStep.BASE);

    /** An operator's look into the control database. */
    public static final ServerProgram SQLITE3 = controller("sqlite3", "sqlite3", InstallerStep.BASE);

    /** The installer's check of a repository key, and the helper's check of NetBird's before its repository is added. */
    public static final ServerProgram GPG = server("gpg", "gnupg", InstallerStep.BASE);

    /** Taking the installer out of the jar on a machine without Java yet. */
    public static final ServerProgram UNZIP = controller("unzip", "unzip", InstallerStep.BASE);

    /** An operator's look at what a name resolves to, and the probe of a network's way out on its machine. */
    public static final ServerProgram DIG = server("dig", "dnsutils", InstallerStep.BASE);

    /** Asking an app's published port over HTTP. */
    public static final ServerProgram CURL = server("curl", "curl", InstallerStep.BASE);

    /** Reading a zstd-compressed machine backup. */
    public static final ServerProgram ZSTD = server("zstd", "zstd", InstallerStep.BASE);

    /** Reading each drive's health. */
    public static final ServerProgram SMARTCTL = server("smartctl", "smartmontools", InstallerStep.BASE);

    /** Hohenheim's own nftables tables: bans and per-app rules. */
    public static final ServerProgram NFT = server("nft", "nftables", InstallerStep.BASE);

    /** Root work through the privileged helper, and an app's children under their own user. */
    public static final ServerProgram SUDO = server("sudo", "sudo", InstallerStep.BASE);

    /** Marking a btrfs folder to be overwritten in place. */
    public static final ServerProgram CHATTR = server("chattr", "e2fsprogs", InstallerStep.BASE);

    /** Reading that mark. */
    public static final ServerProgram LSATTR = server("lsattr", "e2fsprogs", InstallerStep.BASE);

    /** The Docker daemon a Docker server runs its apps on. */
    public static final ServerProgram DOCKERD = server("dockerd", "docker-ce", InstallerStep.DOCKER);

    /** The Docker client: a daemon reached over ssh, a runtime image built on an Incus server. */
    public static final ServerProgram DOCKER = server("docker", "docker-ce-cli", InstallerStep.DOCKER);

    /** Folders, limits and snapshots on btrfs. */
    public static final ServerProgram BTRFS = server("btrfs", "btrfs-progs", InstallerStep.BTRFS);

    /** Limits on XFS. */
    public static final ServerProgram XFS_QUOTA = server("xfs_quota", "xfsprogs", InstallerStep.XFS);

    /** A folder's project on XFS. */
    public static final ServerProgram XFS_IO = server("xfs_io", "xfsprogs", InstallerStep.XFS);

    /** The filesystem of a pool of one drive. */
    public static final ServerProgram MKFS_XFS = server("mkfs.xfs", "xfsprogs", InstallerStep.XFS);

    /** The Incus client on an Incus server: importing a runtime image. */
    public static final ServerProgram INCUS = server("incus", "incus", InstallerStep.INCUS);

    /** Folders, limits and snapshots on ZFS. */
    public static final ServerProgram ZFS = server("zfs", "zfsutils-linux", InstallerStep.WITH_ITS_STORAGE);

    /** A ZFS pool's health. */
    public static final ServerProgram ZPOOL = server("zpool", "zfsutils-linux", InstallerStep.WITH_ITS_STORAGE);

    /** Which drives hold LVM volumes, and a disk pool's physical volumes. */
    public static final ServerProgram PVS = server("pvs", "lvm2", InstallerStep.POOL);

    /** A disk pool's arrays. */
    public static final ServerProgram MDADM = server("mdadm", "mdadm", InstallerStep.POOL);

    /** A disk pool's partitions. */
    public static final ServerProgram SGDISK = server("sgdisk", "gdisk", InstallerStep.POOL);

    /** A disk pool's filesystem. */
    public static final ServerProgram MKFS_BTRFS = server("mkfs.btrfs", "btrfs-progs", InstallerStep.POOL);

    /** Waiting for the kernel's devices of a disk pool to settle. */
    public static final ServerProgram UDEVADM = server("udevadm", "udev", InstallerStep.POOL);

    /** Where a file's block lies in a disk pool's filesystem, for the watcher that mends it. */
    public static final ServerProgram FILEFRAG = server("filefrag", "e2fsprogs", InstallerStep.POOL);

    /** The boot entry of a system mirror's new half (the helper's system-mirror arm). */
    public static final ServerProgram EFIBOOTMGR = server("efibootmgr", "efibootmgr", InstallerStep.POOL);

    /** A disk pool's mount at boot. */
    public static final ServerProgram SYSTEMCTL = server("systemctl", "systemd", InstallerStep.BASE);

    /** A disk pool's LVM: its physical volumes, volume groups and logical volumes. */
    public static final List<ServerProgram> LVM = List.of(PVS, server("pvcreate", "lvm2", InstallerStep.POOL),
        server("pvremove", "lvm2", InstallerStep.POOL), server("vgcreate", "lvm2", InstallerStep.POOL),
        server("vgextend", "lvm2", InstallerStep.POOL), server("vgremove", "lvm2", InstallerStep.POOL),
        server("vgs", "lvm2", InstallerStep.POOL), server("lvcreate", "lvm2", InstallerStep.POOL),
        server("lvextend", "lvm2", InstallerStep.POOL), server("lvremove", "lvm2", InstallerStep.POOL),
        server("lvs", "lvm2", InstallerStep.POOL), server("pvmove", "lvm2", InstallerStep.POOL),
        server("vgreduce", "lvm2", InstallerStep.POOL), server("lvreduce", "lvm2", InstallerStep.POOL));

    /** The TPM a virtual machine on an Incus server is given: Incus runs one swtpm per such guest. */
    public static final ServerProgram SWTPM = server("swtpm", "swtpm", InstallerStep.INCUS);

    /** A restart of the server, scheduled through systemd by its privileged helper. */
    public static final ServerProgram SYSTEMD_RUN = server("systemd-run", "systemd", InstallerStep.BASE);

    /** Loading vfio-pci for a card set aside now. */
    public static final ServerProgram MODPROBE = server("modprobe", "kmod", InstallerStep.BASE);

    /** The rebuild of the initramfs that leaves a card given whole alone from the server's first moment. */
    public static final ServerProgram UPDATE_INITRAMFS = server("update-initramfs", "initramfs-tools",
        InstallerStep.INCUS);

    /** Reading back what an initramfs carries. */
    public static final ServerProgram LSINITRAMFS = server("lsinitramfs", "initramfs-tools-core", InstallerStep.INCUS);

    /** GRUB's configuration with the kernel setting that keeps a card apart. */
    public static final ServerProgram UPDATE_GRUB = server("update-grub", "grub2-common", InstallerStep.INCUS);

    /** The names of a server's cards from its own id database, where no Incus daemon names them. */
    public static final ServerProgram LSPCI = server("lspci", "pciutils", InstallerStep.BASE);

    /** The kiosk compositor that draws a page on a server's own screen, or holds it switched off. */
    public static final ServerProgram CAGE = server("cage", "cage", InstallerStep.SCREEN);

    /** The browser a page on a server's own screen is shown in, in kiosk mode. */
    public static final ServerProgram FIREFOX = server("firefox-esr", "firefox-esr", InstallerStep.SCREEN);

    /** Switching a server's screen to the terminal its page is drawn on, and back to its console. */
    public static final ServerProgram CHVT = server("chvt", "kbd", InstallerStep.SCREEN);

    /** Switching every output of a server's screen off when it shows nothing. */
    public static final ServerProgram WLR_RANDR = server("wlr-randr", "wlr-randr", InstallerStep.SCREEN);

    /** A shared folder's group and default ACL, given by the privileged helper's volume-share arm. */
    public static final ServerProgram SETFACL = server("setfacl", "acl", InstallerStep.BASE);

    /** The default ACLs Repair access reads of a shared folder's entries, in batches (the volume-repair arm's walk). */
    public static final ServerProgram GETFACL = server("getfacl", "acl", InstallerStep.BASE);

    /** The route table of a network's way out through one of its apps (the helper's network-route arm). */
    public static final ServerProgram IP = server("ip", "iproute2", InstallerStep.BASE);

    /** The NetBird client of a server routing its local network into the VPN. */
    public static final ServerProgram NETBIRD = server("netbird", "netbird", InstallerStep.VPN);

    /** Mounting a shared folder of another machine over NFS, by the privileged helper's remote-mount arm. */
    public static final ServerProgram MOUNT_NFS = server("mount.nfs", "nfs-common", InstallerStep.REMOTE);

    /** Mounting a shared folder of another machine over SMB 3, by the privileged helper's remote-mount arm. */
    public static final ServerProgram MOUNT_CIFS = server("mount.cifs", "cifs-utils", InstallerStep.REMOTE);

    /** A Kerberos NFS folder's ticket, fetched from its keytab by the helper's remote-ticket arm. */
    public static final ServerProgram KINIT = server("kinit", "krb5-user", InstallerStep.REMOTE);

    /** Whether a Kerberos NFS folder's ticket is still halfway fresh, and a keytab's check (remote-kerberos). */
    public static final ServerProgram KLIST = server("klist", "krb5-user", InstallerStep.REMOTE);

    /** Forgetting the owner names an NFS client mapped before the domain changed (remote-kerberos). */
    public static final ServerProgram NFSIDMAP = server("nfsidmap", "nfs-common", InstallerStep.REMOTE);

    /** The NFS client's Kerberos daemon, pointed at Hohenheim's own krb5.conf and keytab (remote-kerberos). */
    public static final ServerProgram RPC_GSSD = server("rpc.gssd", "nfs-common", InstallerStep.REMOTE);
    /** Which RPC programs are registered with rpcbind, read before it is closed beside Kerberos (remote-kerberos). */
    public static final ServerProgram RPCINFO = server("rpcinfo", "rpcbind", InstallerStep.REMOTE);

    /**
     * A server's Kerberos for NFS folders, beside the NFS mount: a ticket's fetch and check, the owner names,
     * rpc.gssd and rpcbind's own listing, which a Kerberos set and a Kerberos folder's mount install first where
     * they are missing.
     */
    public static final List<ServerProgram> NFS_KERBEROS = List.of(MOUNT_NFS, KINIT, KLIST, NFSIDMAP, RPC_GSSD,
        RPCINFO);

    /** Reading what an imported qcow2 disk unpacks to before it is copied (IncusMachineImport). */
    public static final ServerProgram QEMU_IMG = server("qemu-img", "qemu-utils", InstallerStep.INCUS);

    /**
     * The lock a measurement holds on its machine for its program's life (SpeedProgram), from a required package: a
     * machine without it cannot be measured, which the measurement itself asks.
     */
    public static final ServerProgram FLOCK = server("flock", "util-linux", InstallerStep.DEBIAN);

    /** The join of a pool of drives as they are, from its own pinned release (InstallerStep.JOIN). */
    public static final ServerProgram MERGERFS = server("mergerfs", "mergerfs", InstallerStep.JOIN);

    /** A drive's files copied onto the others of a pool of drives as they are, when it is taken out. */
    public static final ServerProgram RSYNC = server("rsync", "rsync", InstallerStep.JOIN);

    /** A member joined to, or set apart in, a mounted join of a pool of drives as they are (pool-join). */
    public static final ServerProgram SETFATTR = server("setfattr", "attr", InstallerStep.JOIN);

    /** The members and FUSE passthrough of a mounted join read back (pool-join). */
    public static final ServerProgram GETFATTR = server("getfattr", "attr", InstallerStep.JOIN);

    /** FUSE's own mount and unmount, which mergerfs runs through. */
    public static final ServerProgram FUSERMOUNT3 = server("fusermount3", "fuse3", InstallerStep.JOIN);

    /** The SMB server of a server serving its shared folders to computers (the helper's files-serve arm). */
    public static final ServerProgram SMBD = server("smbd", "samba", InstallerStep.SERVE);

    /** Samba's settings reloaded and a share closed while computers have it open (files-serve). */
    public static final ServerProgram SMBCONTROL = server("smbcontrol", "samba-common-bin", InstallerStep.SERVE);

    /** The NT hashes of the served folders' accounts, imported into Samba and removed (files-serve). */
    public static final ServerProgram PDBEDIT = server("pdbedit", "samba", InstallerStep.SERVE);

    /** Samba's settings as Samba reads them, files-serve's read of what is in force. */
    public static final ServerProgram TESTPARM = server("testparm", "samba-common-bin", InstallerStep.SERVE);

    /** The NFS server's folders, set while it runs, of a server opening shared folders by NFS (files-serve). */
    public static final ServerProgram EXPORTFS = server("exportfs", "nfs-kernel-server", InstallerStep.SERVE);

    /** Writes down what is started after an SSH sign-in, in a unit of Hohenheim's own (ssh-recording). */
    public static final ServerProgram AUDITD = server("auditd", "auditd", InstallerStep.RECORD);

    /** Sets what auditd is told, and says how it stands (ssh-recording). */
    public static final ServerProgram AUDITCTL = server("auditctl", "auditd", InstallerStep.RECORD);

    /**
     * The SSH server whose per-source penalties exempt the addresses Hohenheim never bans (the helper's ssh-penalties
     * arm checks its configuration with it and reads back what it answers).
     */
    public static final ServerProgram SSHD = server("sshd", "openssh-server", InstallerStep.WITH_ITS_ACCESS);

    /**
     * The memory guard, one small process of its own on a server (MemoryGuard), and the walk of a shared folder's
     * Repair access (the volume-repair arm).
     */
    public static final ServerProgram PERL = server("perl", "perl-base", InstallerStep.BASE);

    /** Whether a server is a container itself, which gets no memory guard and whose sshd is left as it is. */
    public static final ServerProgram SYSTEMD_DETECT_VIRT = server("systemd-detect-virt", "systemd",
        InstallerStep.BASE);

    static {
        // Debian's required packages: every Debian install has them, so no server is asked for them; declared for the
        // audit of what the helper and the heartbeat run (ServerProgramsDriftTest).
        for (String command : List.of("base64", "basename", "cat", "chmod", "chown", "cp", "cut", "dd", "df",
                "dirname", "head", "ls", "mkdir", "mktemp", "mv", "readlink", "rm", "rmdir", "sleep", "sort", "stat",
                "sync", "timeout", "tr", "wc", "sha256sum", "tail", "date", "ln", "chcon", "id", "comm")) {
            server(command, "coreutils", InstallerStep.DEBIAN);
        }
        for (String command : List.of("blkid", "findmnt", "lsblk", "mountpoint", "prlimit", "setpriv",
                "setsid", "wipefs", "partx", "nsenter", "dmesg", "renice", "ionice")) {
            server(command, "util-linux", InstallerStep.DEBIAN);
        }
        server("sh", "dash", InstallerStep.DEBIAN);
        for (String command : List.of("apt", "apt-cache", "apt-config", "apt-mark")) {
            server(command, "apt", InstallerStep.DEBIAN);
        }
        server("dpkg", "dpkg", InstallerStep.DEBIAN);
        server("dpkg-query", "dpkg", InstallerStep.DEBIAN);
        server("bash", "bash", InstallerStep.DEBIAN);
        // The account of a server's own screen (the screen-show arm): made, given its groups, read. usermod also gives
        // root a shared folder's group in /etc/subgid (the volume-group arm's map), shadow's lock taken.
        server("useradd", "passwd", InstallerStep.DEBIAN);
        server("usermod", "passwd", InstallerStep.DEBIAN);
        server("getent", "libc-bin", InstallerStep.DEBIAN);
        server("install", "coreutils", InstallerStep.DEBIAN);
        // The screen's unit starts its program through env --default-signal, unblocking the TERM cage blocks.
        server("env", "coreutils", InstallerStep.DEBIAN);
        server("awk", "mawk", InstallerStep.DEBIAN);
        server("grep", "grep", InstallerStep.DEBIAN);
        server("sed", "sed", InstallerStep.DEBIAN);
        server("tar", "tar", InstallerStep.DEBIAN);
        server("umount", "mount", InstallerStep.DEBIAN);
        // The helper's loop-direct arm: a storage root in a loop file, put on direct I/O.
        server("losetup", "mount", InstallerStep.DEBIAN);
        server("gzip", "gzip", InstallerStep.DEBIAN);
        server("zcat", "gzip", InstallerStep.DEBIAN);
        // The privileged helper's programs-install arm runs the package manager of the one distribution the installer
        // supports.
        server("apt-get", "apt", InstallerStep.DEBIAN);
        // A shared folder's group, given by the helper's volume-share arm.
        server("chgrp", "coreutils", InstallerStep.DEBIAN);
        server("find", "findutils", InstallerStep.DEBIAN);
        server("xargs", "findutils", InstallerStep.DEBIAN);
        // A shared folder of another machine, mounted by the helper's remote-mount arm (mount.nfs is its own program).
        server("mount", "mount", InstallerStep.DEBIAN);
        // The remote-mount arm's block of /etc/hosts: rewritten only when it changed, read beside the machine's name.
        server("cmp", "diffutils", InstallerStep.DEBIAN);
        server("diff", "diffutils", InstallerStep.DEBIAN);
        server("uname", "coreutils", InstallerStep.DEBIAN);
        // A shared folder's files as SFTP reaches them (the volume-files arm): a time set on the entry, never through
        // a link.
        server("touch", "coreutils", InstallerStep.DEBIAN);
        // The accounts and the groups of a server's served shared folders, made and removed by files-serve.
        server("userdel", "passwd", InstallerStep.DEBIAN);
        server("groupadd", "passwd", InstallerStep.DEBIAN);
        server("groupdel", "passwd", InstallerStep.DEBIAN);
    }

    private ServerPrograms() {
    }

    /** One declared program. */
    private record Declared(@NonNull Identifier id, @NonNull String command, @NonNull String debianPackage,
                            @NonNull InstallerStep installedBy, @NonNull RunsOn runsOn) implements ServerProgram {
    }

    private static @NonNull ServerProgram controller(@NonNull String command, @NonNull String debianPackage,
                                                     @NonNull InstallerStep step) {
        return register(command, debianPackage, step, RunsOn.CONTROLLER);
    }

    private static @NonNull ServerProgram server(@NonNull String command, @NonNull String debianPackage,
                                                 @NonNull InstallerStep step) {
        return register(command, debianPackage, step, RunsOn.SERVER);
    }

    private static @NonNull ServerProgram register(@NonNull String command, @NonNull String debianPackage,
                                                   @NonNull InstallerStep step, @NonNull RunsOn runsOn) {
        // An id path holds lowercase letters, digits and underscores: ssh-keygen is registered as program/ssh_keygen.
        ServerProgram program = new Declared(HohenheimIds.id("program/" + command.replaceAll("[^a-z0-9_]", "_")),
            command, debianPackage, step, runsOn);
        REGISTRY.add(program.id(), ServerPrograms.class, program);
        return program;
    }

    /** @return the program run by {@code command}, null for one this home does not declare */
    public static @Nullable ServerProgram byCommand(@NonNull String command) {
        for (ServerProgram program : REGISTRY) {
            if (program.command().equals(command)) {
                return program;
            }
        }
        return null;
    }

    /**
     * @return the programs a server is asked for: those every server runs, and on the controller's own server those
     *         only it runs too; never a required package's
     */
    public static @NonNull List<ServerProgram> checkedOn(@NonNull Row server) {
        boolean controller = isController(server);
        List<ServerProgram> programs = new ArrayList<>();
        for (ServerProgram program : REGISTRY) {
            if (program.installedBy().checked() && (controller || program.runsOn() == RunsOn.SERVER)) {
                programs.add(program);
            }
        }
        return programs;
    }

    /** @return whether the record is the controller's own machine's, where the controller's own programs run */
    public static boolean isController(@NonNull Row server) {
        return Objects.equals(server.get(HostModel.ID), HostModel.localHostId());
    }

    /** @return how a server is named to a person: the controller's own by this server's name, any other by its own */
    public static @NonNull String nameOf(@NonNull Row server) {
        return nameOf(server, HostModel.localHostId());
    }

    /**
     * {@link #nameOf(Row)} for a caller naming many servers, which reads the controller's own record once.
     *
     * @param controllerId the controller's own record's id (HostModel.localHostId)
     */
    public static @NonNull String nameOf(@NonNull Row server, int controllerId) {
        return Objects.equals(server.get(HostModel.ID), controllerId) ? LinkedServers.ownName()
            : String.valueOf((Object) server.get(HostModel.NAME));
    }

    /** @return how the server record named {@code serverName} is named to a person ({@link #nameOf(Row)}) */
    public static @NonNull String nameOf(@NonNull String serverName) {
        Row server = Models.get(HostModel.class).findByName(serverName);
        return server == null ? serverName : nameOf(server);
    }

    /**
     * Refuses work on the controller's own machine that runs {@code program} when it is not installed there, asked
     * now through that machine's shell.
     *
     * @param consequence what cannot happen without it, after "so": "the source cannot be checked out"
     * @throws DomainRefusal {@link HohenheimRefusalReason#HOST_PROGRAM_MISSING} in those words
     */
    public static void requireOnController(@NonNull ServerProgram program, @NonNull Microcopy consequence) {
        Row controller = Models.get(HostModel.class).findById(HostModel.localHostId());
        if (controller != null) {
            require(controller, HostShell.forHost(controller), program, consequence);
        }
    }

    /**
     * Refuses work on {@code server} that runs {@code program} when its shell says it is not installed; a shell that
     * does not answer refuses nothing here, and the work fails its own way.
     *
     * @param consequence what cannot happen without it, after "so": "the source cannot be checked out"
     * @throws DomainRefusal {@link HohenheimRefusalReason#HOST_PROGRAM_MISSING} in those words
     */
    public static void require(@NonNull Row server, @NonNull HostShell shell, @NonNull ServerProgram program,
                               @NonNull Microcopy consequence) {
        if (missing(shell, program)) {
            throw refusal(program, nameOf(server), consequence);
        }
    }

    /** @return whether {@code shell} says {@code program} is not installed now; false when it did not answer */
    public static boolean missing(@NonNull HostShell shell, @NonNull ServerProgram program) {
        return Boolean.FALSE.equals(ServerProgramCheck.ask(shell, List.of(program)).get(program.command()));
    }

    /** @return the refusal of work that needs {@code program}, missing on the server named {@code server} */
    public static @NonNull DomainRefusal refusal(@NonNull ServerProgram program, @NonNull String server,
                                                 @NonNull Microcopy consequence) {
        return new DomainRefusal(HohenheimRefusalReason.HOST_PROGRAM_MISSING,
            program.command() + " is not installed on " + server, null, missingWords(program, server, consequence));
    }

    /**
     * @return the words of work refused for a missing program: "git is not installed on Merlina, so the source cannot
     *         be checked out. Install it with Install what is missing on the page of Merlina." for one the privileged
     *         helper installs, the installer's words for one it does not
     */
    public static @NonNull Microcopy missingWords(@NonNull ServerProgram program, @NonNull String server,
                                                  @NonNull Microcopy consequence) {
        return program.installedBy().installs()
            ? HohenheimMicrocopy.HOST_PROGRAM.of("install_refusal").withArg("program", program.command())
                .withArg("server", server).withArg("consequence", consequence).withArg("action", INSTALL_ACTION)
            : HohenheimMicrocopy.HOST_PROGRAM.of("refusal").withArg("program", program.command())
                .withArg("server", server).withArg("consequence", consequence);
    }

    /** The name of the operation that installs what a server lacks, as its button and every sentence naming it say. */
    public static final Microcopy INSTALL_ACTION = HohenheimMicrocopy.HOHENHEIM.of("install_missing_programs");
}
