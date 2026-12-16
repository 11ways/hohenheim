package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * What one server does with the folders of other machines mounted on it: mount one, read what is there, unmount it,
 * each through the privileged helper's remote-mount arm ({@link PrivilegedHelper.Verb#REMOTE_MOUNT}).
 *
 * AIDEV-NOTE: through the helper alone, a root controller too, as a shared folder's group is: its arm is the one place
 * that decides a mount's shape (by address, hard, nosuid, nodev, options of an allowed set) and keeps the empty mount
 * point immutable, so no root-shell copy of it exists; a server without the helper is refused in words.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface RemoteMounts {

    /**
     * What a read found at a folder's mount point.
     *
     * @param known     whether the read ended in time: an unknown read says nothing of whether the folder is there
     * @param mounted   whether the folder is mounted there
     * @param other     whether something else is mounted there (another installation's folder of that number)
     * @param answers   whether its machine answers on its kind's port
     * @param sizeBytes the size of what is mounted, null where it was not read
     * @param freeBytes the room left there, null where it was not read
     * @param owner     the top folder's owner, group and mode ("1000 1000 775"), null where it was not read
     * @param writable  whether this server's root may write there, as the other machine answers
     */
    record Facts(boolean known, boolean mounted, boolean other, boolean answers, @Nullable Long sizeBytes,
                 @Nullable Long freeBytes, @Nullable String owner, boolean writable) {

        /** A read that did not end in time, or a server that did not answer it. */
        public static final Facts UNKNOWN = new Facts(false, false, false, false, null, null, null, false);

        /** @return whether the folder is there for its apps: known, mounted and its machine answering */
        public boolean there() {
            return this.known && this.mounted && this.answers;
        }

        /** @return whether the folder is known to be away: read in time, and not mounted or its machine silent */
        public boolean away() {
            return this.known && !this.there();
        }

        /** @return what its filesystem holds, its size less its room left; null where the read named either none */
        public @Nullable Long usedBytes() {
            return this.sizeBytes == null || this.freeBytes == null ? null
                : Math.max(0L, this.sizeBytes - this.freeBytes);
        }

        /**
         * @return the facts a read printed, one {@code <word> <value>} per line; lines it does not know are skipped,
         *         and a step on the mount that did not end in time ({@code stalled yes}) makes them unknown
         */
        public static @NonNull Facts parse(@NonNull String text) {
            String mounted = "no";
            boolean answers = false;
            boolean known = true;
            Long size = null;
            Long free = null;
            String owner = null;
            boolean writable = false;
            for (String line : text.split("\n")) {
                String[] words = line.trim().split("\\s+", 2);
                String value = words.length == 2 ? words[1].trim() : "";
                switch (words[0]) {
                    case "known" -> known = !"no".equals(value);
                    case "stalled" -> known = known && !"yes".equals(value);
                    case "mounted" -> mounted = value;
                    case "answers" -> answers = "yes".equals(value);
                    case "space" -> {
                        String[] figures = value.split("\\s+");
                        if (figures.length == 2 && figures[0].matches("\\d{1,19}") && figures[1].matches("\\d{1,19}")) {
                            size = Long.parseLong(figures[0]);
                            free = Long.parseLong(figures[1]);
                        }
                    }
                    case "owner" -> owner = value.matches("\\d{1,10} \\d{1,10} [0-7]{3,4}") ? value : null;
                    case "writable" -> writable = "yes".equals(value);
                    default -> {
                        // a helper's other line (its refusal goes to stderr, which the shell merges): not a fact
                    }
                }
            }
            return known ? new Facts(true, "yes".equals(mounted), "other".equals(mounted), answers, size, free, owner,
                writable) : UNKNOWN;
        }

        /** @return these facts as {@link #parse} reads them, to be stored and read again */
        public @NonNull String text() {
            if (!this.known) {
                return "known no\n";
            }
            StringBuilder text = new StringBuilder("mounted ").append(this.mounted ? "yes" : this.other ? "other" : "no")
                .append("\nanswers ").append(this.answers ? "yes" : "no").append('\n');
            if (this.sizeBytes != null && this.freeBytes != null) {
                text.append("space ").append(this.sizeBytes).append(' ').append(this.freeBytes).append('\n');
            }
            if (this.owner != null) {
                text.append("owner ").append(this.owner).append('\n');
            }
            return text.append("writable ").append(this.writable ? "yes" : "no").append('\n').toString();
        }
    }

    /**
     * Mounts the folder at its mount point unless it is mounted there already.
     *
     * @param name      the mount point's name under {@link PrivilegedHelper#REMOTE_ROOT}: {@code sf<id>}
     * @param arguments the kind's mount arguments (RemoteFolderKind.mountArguments)
     * @param password  the account's password for a kind that signs in, handed on stdin alone; null for none
     * @return what is there once mounted
     * @throws Violations {@code shared_folder_remote_refused} in the helper's words: the machine does not answer, the
     *                    mount failed or did not end in time, a value outside the arm's shape
     */
    @NonNull Facts mount(@NonNull String name, @NonNull List<String> arguments, @Nullable String password);

    /**
     * @return what is at the folder's mount point now, read within {@link Shell#READ_SECONDS};
     *         {@link Facts#UNKNOWN} where the read did not end in time or the server did not answer it
     */
    @NonNull Facts read(@NonNull String name, @NonNull List<String> arguments);

    /** Unmounts the folder (lazily once its machine holds the unmount) and removes its mount point. */
    void unmount(@NonNull String name);

    /**
     * A server's Kerberos for its NFS folders.
     *
     * @param realm  the realm, in capitals
     * @param domain the domain owners are mapped by name in (idmapd's Domain)
     * @param kdcs   the KDCs, a comma list of names or addresses with an optional :port
     * @param keytab the host keytab, base64, handed on stdin alone
     */
    record Kerberos(@NonNull String realm, @NonNull String domain, @NonNull String kdcs, @NonNull String keytab) {

        @Override
        public @NonNull String toString() {
            return "Kerberos[" + this.realm + " " + this.domain + " " + this.kdcs + "]";
        }
    }

    /**
     * What the helper says of a server's Kerberos once it set or cleared it.
     *
     * @param takenOver whether Hohenheim holds the server's NFS Kerberos as taken over from another
     * @param rpcbind   what the set did with rpcbind (port 111): {@code closed} or {@code kept <why> [<detail>]}, as
     *                  the helper's {@code rpcbind} line says it; null where it said none or {@code untouched}
     */
    record KerberosFacts(boolean takenOver, @Nullable String rpcbind) {

        /** @return the facts of the helper's remote-kerberos lines; lines it does not know are skipped */
        public static @NonNull KerberosFacts parse(@NonNull String text) {
            boolean takenOver = false;
            String rpcbind = null;
            for (String line : text.split("\n")) {
                String[] words = line.trim().split("\\s+", 2);
                String value = words.length == 2 ? words[1].trim() : "";
                switch (words[0]) {
                    case "taken-over" -> takenOver = "yes".equals(value);
                    case "rpcbind" -> rpcbind = value.isEmpty() || "untouched".equals(value) ? null : value;
                    default -> {
                        // another fact of the helper's (kerberos, gssd), or its refusal merged in: not one of these
                    }
                }
            }
            return new KerberosFacts(takenOver, rpcbind);
        }
    }

    /**
     * Gives the server its Kerberos for NFS (rpc.gssd pointed at its own krb5.conf and keytab, idmapd's domain), or
     * takes it away with null, which is refused while a Kerberos folder is mounted and puts back what the first set
     * changed.
     *
     * @param takeOver whether settings Hohenheim did not write are taken over rather than refused
     * @return what the helper says of it now
     * @throws Violations {@code server_kerberos_refused} in the helper's words, naming what it found
     */
    @NonNull KerberosFacts kerberos(@Nullable Kerberos kerberos, boolean takeOver);

    /**
     * A Kerberos folder's ticket as the helper left it.
     *
     * @param ends         when it ends
     * @param renewalFailed why a new one could not be fetched while this one is still valid; null when none was due
     *                      or it was fetched
     */
    record Ticket(@NonNull Instant ends, @Nullable String renewalFailed) {
    }

    /**
     * Fetches the ticket a Kerberos folder's files are written with into the server's ticket cache of {@code uid}, or
     * keeps the one there while it is not yet halfway through its life, or while it is still valid and no new one
     * can be had.
     *
     * @param hostUser whether {@code uid} may be a user who logs in on the server, whose own cache Hohenheim then owns
     * @return the ticket there now
     * @throws Violations {@code shared_folder_remote_refused} in the helper's words: no valid ticket and none to be
     *                    had (its KDC does not answer, the keytab is refused), or a login user's number
     */
    @NonNull Ticket ticket(@NonNull String name, int uid, @NonNull String principal, @NonNull String keytab,
                           boolean hostUser);

    /**
     * Installs those of the programs its mounts and Kerberos run that the server lacks, through its helper's
     * programs-install arm ({@link ServerProgramInstall#run}); one there is left as it is.
     *
     * @param commands the programs' commands, each a declared program of a step the installer installs
     */
    ServerProgramInstall.@NonNull Done install(@NonNull List<String> commands);

    /** Who answers for one server's remote mounts; a test installs a fake one. */
    @FunctionalInterface
    interface Hosts {

        @NonNull RemoteMounts forHost(@NonNull Row server);
    }

    /** The seam behind {@link #forHost}: the server's helper over its shell. */
    PlatformSeam<Hosts> HOSTS = PlatformSeam.withDefault(Hosts.class, server -> new Shell(HostShell.forHost(server)));

    /** @return the remote mounts of one server */
    static @NonNull RemoteMounts forHost(@NonNull Row server) {
        return HOSTS.require().forHost(server);
    }

    /** The remote mounts of a server through its helper. */
    final class Shell implements RemoteMounts {

        /**
         * How long a read is waited for: the arm's own steps end within about fifteen seconds whatever its machine does
         * (remote_facts), so a read that takes longer did not answer and is unknown.
         */
        static final long READ_SECONDS = 25;

        /** How long a mount, an unmount or a Kerberos change is waited for: past the arm's own bounded steps. */
        private static final long CHANGE_SECONDS = 180;

        /** How long a ticket is waited for: the folder's lock and kinit's own fifteen seconds. */
        private static final long TICKET_SECONDS = 60;

        private final HostShell shell;

        Shell(@NonNull HostShell shell) {
            this.shell = shell;
        }

        @Override
        public @NonNull Facts mount(@NonNull String name, @NonNull List<String> arguments,
                                    @Nullable String password) {
            // The password travels on stdin, never on a command line a process listing or a log would show.
            HostShell.Result result = this.shell.runGiving(this.call(name, "mount", arguments),
                password == null ? "" : password + "\n", CHANGE_SECONDS);
            if (!result.ok()) {
                throw refused(name, result.text());
            }
            return Facts.parse(result.text());
        }

        @Override
        public @NonNull Facts read(@NonNull String name, @NonNull List<String> arguments) {
            HostShell.Result result = this.shell.run(this.call(name, "read", arguments), READ_SECONDS);
            return result.ok() ? Facts.parse(result.text()) : Facts.UNKNOWN;
        }

        @Override
        public void unmount(@NonNull String name) {
            HostShell.Result result = this.shell.run(PrivilegedHelper.throughHelper(this.shell,
                PrivilegedHelper.Verb.REMOTE_MOUNT, name, "unmount"), CHANGE_SECONDS);
            if (!result.ok()) {
                throw refused(name, result.text());
            }
        }

        @Override
        public @NonNull KerberosFacts kerberos(@Nullable Kerberos kerberos, boolean takeOver) {
            HostShell.Result result;
            if (kerberos == null) {
                result = this.shell.run(PrivilegedHelper.throughHelper(this.shell, PrivilegedHelper.Verb.REMOTE_KERBEROS,
                    "clear"), CHANGE_SECONDS);
            } else {
                List<String> args = new ArrayList<>(List.of("set", kerberos.realm(), kerberos.domain(),
                    kerberos.kdcs()));
                if (takeOver) {
                    args.add("take-over");
                }
                result = this.shell.runGiving(PrivilegedHelper.throughHelper(this.shell,
                    PrivilegedHelper.Verb.REMOTE_KERBEROS, args.toArray(String[]::new)),
                    kerberos.keytab().trim() + "\n", CHANGE_SECONDS);
            }
            if (!result.ok()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("server_kerberos_refused")
                    .withArg("reason", said(result.text())));
            }
            return KerberosFacts.parse(result.text());
        }

        @Override
        public @NonNull Ticket ticket(@NonNull String name, int uid, @NonNull String principal,
                                      @NonNull String keytab, boolean hostUser) {
            List<String> args = new ArrayList<>(List.of(name, String.valueOf(uid), principal));
            if (hostUser) {
                args.add("host-user");
            }
            // The keytab travels on stdin, and the helper keeps none of it.
            HostShell.Result result = this.shell.runGiving(PrivilegedHelper.throughHelper(this.shell,
                PrivilegedHelper.Verb.REMOTE_TICKET, args.toArray(String[]::new)), keytab.trim() + "\n",
                TICKET_SECONDS);
            if (!result.ok()) {
                throw refused(name, result.text());
            }
            Instant ends = null;
            String renewal = null;
            for (String line : result.text().split("\n")) {
                String[] words = line.trim().split("\\s+", 2);
                if (words.length == 2 && words[0].equals("ticket") && words[1].matches("\\d{1,12}( .*)?")) {
                    ends = Instant.ofEpochSecond(Long.parseLong(words[1].split(" ")[0]));
                } else if (words.length == 2 && words[0].equals("renewal-failed")) {
                    renewal = words[1];
                }
            }
            if (ends == null) {
                throw refused(name, "");
            }
            return new Ticket(ends, renewal);
        }

        @Override
        public ServerProgramInstall.@NonNull Done install(@NonNull List<String> commands) {
            return ServerProgramInstall.run(this.shell, commands);
        }

        private @NonNull String call(@NonNull String name, @NonNull String verb, @NonNull List<String> arguments) {
            List<String> args = new ArrayList<>(List.of(name, verb));
            args.addAll(arguments);
            return PrivilegedHelper.throughHelper(this.shell, PrivilegedHelper.Verb.REMOTE_MOUNT,
                args.toArray(String[]::new));
        }

        /** @return the helper's refusal in its last words, as the operator reads it */
        private static @NonNull Violations refused(@NonNull String name, @NonNull String text) {
            return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_refused")
                .withArg("path", PrivilegedHelper.REMOTE_ROOT + "/" + name).withArg("reason", said(text)));
        }

        /** @return the helper's last line, its refusal's prefix taken off; its own words when it said nothing */
        static @NonNull Microcopy said(@NonNull String text) {
            String said = "";
            for (String line : text.split("\n")) {
                if (!line.isBlank()) {
                    said = line.trim().replaceFirst("^hohenheim-helper: refused: ", "");
                }
            }
            return said.isEmpty() ? HohenheimMicrocopy.VIOLATIONS.of("volume_command_ended_silently")
                : Microcopy.literal(said);
        }
    }
}
