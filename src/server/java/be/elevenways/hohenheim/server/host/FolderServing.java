package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.files.ServedNfs;
import be.elevenways.hohenheim.server.files.ServedState;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.vpn.VpnLanRoute;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * What one server serves its computers over SMB and NFS, through the privileged helper's files-serve arm
 * ({@link PrivilegedHelper.Verb#FILES_SERVE}): the whole state written, and what is in force read back.
 *
 * AIDEV-NOTE: through the helper alone, a root controller too, as a remote folder's mount is: its arm is the one place
 * that decides Samba's settings, the accounts' window and which shares a write closes.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface FolderServing {

    /**
     * What a write did.
     *
     * @param closed     the shares it closed, whose open sessions ended
     * @param nfsRefused why what the state opens by NFS was not set, in the helper's words; null where it was. Samba is
     *                   set all the same: an account taken away ends whatever becomes of NFS
     */
    record Written(@NonNull List<String> closed, @Nullable String nfsRefused) {
    }

    /**
     * Makes the server serve exactly {@code state}; its NT hashes travel on stdin alone.
     *
     * @throws Violations {@code served_folders_refused} in the helper's words, where Samba was not set
     */
    @NonNull Written write(@NonNull ServedState state);

    /**
     * @return what the server serves now, as its helper reads it
     * @throws Violations {@code served_folders_refused} in the helper's words: a read that did not answer is no state
     */
    @NonNull ServedState read();

    /**
     * @return where the VPN's devices arrive on the machine, as its own VPN client says it (VpnLanRoute#through); null
     *         where it says nothing, and nothing of the VPN is let in then
     */
    WorkloadNetworkPolicy.@Nullable Through vpnThrough();

    /**
     * Installs those of the programs that the server lacks through its helper's programs-install arm, as Install what
     * is missing does; one already there is answered without an install.
     *
     * @param commands the programs serving runs, by their commands
     */
    ServerProgramInstall.@NonNull Done install(@NonNull List<String> commands);

    /** Who answers for one server's serving; a test installs a fake one. */
    @FunctionalInterface
    interface Hosts {

        @NonNull FolderServing forHost(@NonNull Row server);
    }

    /** The seam behind {@link #forHost}: the server's helper over its shell. */
    PlatformSeam<Hosts> HOSTS = PlatformSeam.withDefault(Hosts.class, server -> new Shell(HostShell.forHost(server)));

    /** @return the serving of one server */
    static @NonNull FolderServing forHost(@NonNull Row server) {
        return HOSTS.require().forHost(server);
    }

    /** The serving of a server through its helper. */
    final class Shell implements FolderServing {

        /** How long a read is waited for: smbd's state, the accounts and testparm's reading of the settings. */
        private static final long READ_SECONDS = 60;

        /** How long a write is waited for: the accounts, the settings, smbd's and nfsd's restart, the shares' closes. */
        private static final long WRITE_SECONDS = 180;

        private final HostShell shell;

        /** The serving of the server {@code shell} reaches. */
        public Shell(@NonNull HostShell shell) {
            this.shell = shell;
        }

        @Override
        public @NonNull Written write(@NonNull ServedState state) {
            boolean nfs = state.nfs().port() != null;
            HostShell.Result result = this.write(state, nfs ? PrivilegedHelper.NFS_SINCE
                : PrivilegedHelper.Verb.FILES_SERVE.since());
            String tooOld = nfs && !result.ok() && PrivilegedHelper.lacks(result.text())
                ? PrivilegedHelper.saidBy(result.text()) : null;
            if (tooOld != null) {
                // A helper that serves over SMB and knows no NFS yet goes on serving so.
                result = this.write(state.with(ServedNfs.NONE), PrivilegedHelper.Verb.FILES_SERVE.since());
            }
            if (!result.ok()) {
                throw refused(result.text());
            }
            List<String> closed = new ArrayList<>();
            String nfsRefused = tooOld;
            for (String line : result.text().split("\n")) {
                String[] words = line.trim().split("\\s+", 2);
                if (words.length == 2 && words[0].equals("closed")) {
                    closed.add(words[1]);
                } else if (words.length == 2 && words[0].equals("nfs-refused")) {
                    nfsRefused = words[1];
                }
            }
            return new Written(closed, nfsRefused);
        }

        /** The helper's write of a state, asked of a helper at least at version {@code since}. */
        private HostShell.@NonNull Result write(@NonNull ServedState state, int since) {
            return this.shell.runGiving(PrivilegedHelper.throughHelper(this.shell, since,
                PrivilegedHelper.Verb.FILES_SERVE, "write"), state.text(), WRITE_SECONDS);
        }

        @Override
        public @NonNull ServedState read() {
            HostShell.Result result = this.shell.run(PrivilegedHelper.throughHelper(this.shell,
                PrivilegedHelper.Verb.FILES_SERVE, "read"), READ_SECONDS);
            if (!result.ok()) {
                throw refused(result.text());
            }
            return ServedState.read(result.text());
        }

        @Override
        public WorkloadNetworkPolicy.@Nullable Through vpnThrough() {
            return VpnLanRoute.through(this.shell);
        }

        @Override
        public ServerProgramInstall.@NonNull Done install(@NonNull List<String> commands) {
            return ServerProgramInstall.run(this.shell, commands);
        }

        /** @return the helper's refusal in its last words, as the operator reads it */
        private static @NonNull Violations refused(@NonNull String text) {
            String said = PrivilegedHelper.saidBy(text);
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("served_folders_refused").withArg("reason",
                said.isEmpty() ? HohenheimMicrocopy.VIOLATIONS.of("volume_command_ended_silently")
                    : Microcopy.literal(said)));
        }
    }
}
