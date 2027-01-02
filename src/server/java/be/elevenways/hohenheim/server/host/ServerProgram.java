package be.elevenways.hohenheim.server.host;

import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A program Hohenheim runs by name on a machine, declared once in {@link ServerPrograms} with the Debian package that
 * brings it and the installer step that installs it.
 *
 * AIDEV-NOTE: what NEEDS a program is not a fact of the program but of what is configured on a server: a
 * {@link ProgramUse} names the programs it runs, so a program's "what needs it" is every use naming it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface ServerProgram {

    /** @return the id it is registered under */
    @NonNull Identifier id();

    /** @return the name it is run by, as a shell finds it on the PATH */
    @NonNull String command();

    /** @return the Debian package that brings it */
    @NonNull String debianPackage();

    /** @return the installer step that installs its package */
    @NonNull InstallerStep installedBy();

    /** @return the machine it runs on */
    @NonNull RunsOn runsOn();

    /** Which machine runs a program: the controller's own, or every server it manages through that server's shell. */
    enum RunsOn {

        /** Only the machine this controller runs on (a git checkout, an ssh connection out). */
        CONTROLLER,

        /** Every server, through its own shell (the controller's machine included). */
        SERVER
    }

    /**
     * The step of {@code tools/install-host.sh} that installs a package; ServerProgramsDriftTest binds each member to
     * the installer's text.
     *
     * AIDEV-NOTE: an enum, not a registry: its members are the installer's own steps, and a new one is an edit of the
     * installer that the drift test refuses until both sides name it.
     */
    enum InstallerStep {

        /** {@code BASE_PACKAGES}: on every run, each package only while its command is missing. */
        BASE(null, true),

        /** The Docker engine, with the instances, databases or stacks role. */
        DOCKER("DOCKER", true),

        /** {@code btrfs-progs}, with a btrfs volume root, loop file or Incus pool. */
        BTRFS("BTRFS", true),

        /** {@code xfsprogs}, with an XFS storage area. */
        XFS("XFS", true),

        /** Incus from the Zabbly repository, with an Incus pool. */
        INCUS("INCUS", true),

        /** mdadm, gdisk, lvm2, btrfs-progs and udev, with a disk pool's drives or controller. */
        POOL("POOL", true),

        /**
         * The compositor, the kiosk browser and their tools of a server whose own screen shows a page or nothing:
         * never installed by the installer's run, only by Install what is missing once its screen was chosen.
         */
        SCREEN(null, true),

        /**
         * The NetBird client of a server that routes its local network into the VPN (VpnLanRoute): never installed by
         * the installer's run, only by the helper, from NetBird's own repository at the version the helper pins.
         */
        VPN(null, true),

        /**
         * The NFS client of a server holding a shared folder of another machine: never installed by the installer's
         * run, only by Install what is missing once such a folder was made there.
         */
        REMOTE(null, true),

        /**
         * mergerfs and its tools of a server holding a pool of drives as they are: never installed by the installer's
         * run, only by Install what is missing once such a pool is asked for; mergerfs itself from its own release,
         * the one file the helper pins by version and SHA-256 ({@code MERGERFS_VERSION}, {@code MERGERFS_SHA256}),
         * never from Debian's archive.
         */
        JOIN(null, true),

        /**
         * Samba of a server serving its shared folders to computers, and the NFS server where a folder is opened so:
         * never installed by the installer's run, only by
         * Install what is missing once the server is switched to serve them.
         */
        SERVE(null, true),

        /**
         * The kernel's audit daemon of a server that records what is started after an SSH sign-in: never installed by
         * the installer's run, only once the recording is switched on.
         */
        RECORD(null, true),

        /**
         * Never installed: it comes with the storage it serves (a ZFS pool), which exists before the
         * installer runs; a ZFS place without its tools is refused.
         */
        WITH_ITS_STORAGE(null, false),

        /**
         * Never installed: the SSH server a server is reached through, there before Hohenheim manages it; a machine
         * Hohenheim does not reach over SSH (the controller's own) may have none, and nothing asks it of one.
         */
        WITH_ITS_ACCESS(null, false),

        /** Never installed: one of Debian's required packages, present on every Debian install. */
        DEBIAN(null, false);

        private final @Nullable String flag;

        private final boolean installs;

        InstallerStep(@Nullable String flag, boolean installs) {
            this.flag = flag;
            this.installs = installs;
        }

        /** @return the installer's {@code <FLAG>_MISSING} variable deciding the step, null for a step without one */
        public @Nullable String flag() {
            return this.flag;
        }

        /**
         * @return whether the installer's table ({@code PROGRAM_PACKAGES}) holds the programs of this step, so the
         *         installer and the privileged helper's {@code programs-install} arm install them
         */
        public boolean installs() {
            return this.installs;
        }

        /** @return whether a server is asked for the programs of this step: a required package cannot be missing */
        public boolean checked() {
            return this != DEBIAN;
        }
    }
}
