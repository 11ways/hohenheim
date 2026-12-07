package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.RemoteMounts;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerProgramInstall;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The folders of other machines a server mounts, played in memory and installed on {@link RemoteMounts#HOSTS}: a
 * machine answers unless a test names it {@link #AWAY}, a mount of one that does not is refused as the helper refuses
 * it, and every call is written to {@link #SEEN} as {@code <verb> <server> <name> <arguments>}.
 *
 * AIDEV-NOTE: the helper's own shape checks are RemoteMountConfinementTest's and what a real mount does is the
 * Daystrom proof (RemoteFolders); this plays only what a server answers. A {@link #STUCK} machine's read holds until a
 * read of the {@link #releaser} machine lets it go, or answers unknown after {@link #STUCK_SECONDS}, as a helper read
 * whose steps timed out does: a watch that looked at its folders one after another would see it unknown.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class FakeRemoteMounts implements RemoteMounts.Hosts {

    /** How long a stuck machine's read holds before it answers unknown. */
    public static final long STUCK_SECONDS = 3;

    /** Every call, in order. */
    public static final List<String> SEEN = new CopyOnWriteArrayList<>();

    /** The machines (their address as stored) that do not answer now. */
    public static final Set<String> AWAY = ConcurrentHashMap.newKeySet();

    /** The machines whose reads do not end in time: unknown, never away. */
    public static final Set<String> UNKNOWN = ConcurrentHashMap.newKeySet();

    /** The machines whose read holds until a read of {@link #releaser} (see the class note). */
    public static final Set<String> STUCK = ConcurrentHashMap.newKeySet();

    /** The machine whose read lets a stuck read go; null for none. */
    public static volatile @Nullable String releaser;

    /** The password each mount was handed on stdin, by {@code <server> <name>}. */
    public static final Map<String, String> PASSWORDS = new ConcurrentHashMap<>();

    /** The principals no new ticket can be had for now (their KDC away). */
    public static final Set<String> NO_TICKET = ConcurrentHashMap.newKeySet();

    /** The principals whose ticket on the server is still valid, a renewal failing or not. */
    public static final Set<String> VALID_TICKET = ConcurrentHashMap.newKeySet();

    /** The numbers of users who log in on every server, refused a ticket without host-user. */
    public static final Set<Integer> LOGIN_UIDS = ConcurrentHashMap.newKeySet();

    /** The servers (by name) whose NFS Kerberos is another's: a set is refused unless it takes it over. */
    public static final Set<String> FOREIGN_KERBEROS = ConcurrentHashMap.newKeySet();

    /** The keytab each ticket was fetched with, by {@code <server> <uid> <principal>}. */
    public static final Map<String, String> KEYTABS = new ConcurrentHashMap<>();

    /** The keytab each Kerberos set handed its server, by server. */
    public static final Map<String, String> SERVER_KEYTABS = new ConcurrentHashMap<>();

    /** What each server's helper says a Kerberos set did with rpcbind, by server; none says untouched. */
    public static final Map<String, String> RPCBIND = new ConcurrentHashMap<>();

    /** The programs each server lacks, by {@code <server> <command>}: an install brings one unless it is FAILING. */
    public static final Set<String> MISSING = ConcurrentHashMap.newKeySet();

    /** The programs whose package the package manager cannot install now, by command. */
    public static final Set<String> FAILING = ConcurrentHashMap.newKeySet();

    /** What is mounted, by {@code <server> <name>}: the machine it came from. */
    private static final Map<String, String> MOUNTED = new ConcurrentHashMap<>();

    /** Lets a stuck machine's read go. */
    private static volatile CountDownLatch release = new CountDownLatch(1);

    private FakeRemoteMounts() {
    }

    /** Installs a fresh one: nothing mounted, every machine answering. */
    public static void install() {
        SEEN.clear();
        AWAY.clear();
        UNKNOWN.clear();
        STUCK.clear();
        PASSWORDS.clear();
        NO_TICKET.clear();
        VALID_TICKET.clear();
        LOGIN_UIDS.clear();
        FOREIGN_KERBEROS.clear();
        KEYTABS.clear();
        SERVER_KEYTABS.clear();
        RPCBIND.clear();
        MISSING.clear();
        FAILING.clear();
        MOUNTED.clear();
        release = new CountDownLatch(1);
        releaser = null;
        RemoteMounts.HOSTS.install(new FakeRemoteMounts());
    }

    public static void uninstall() {
        RemoteMounts.HOSTS.uninstall();
    }

    /** Holds the next stuck read again until another machine's read. */
    public static void holdStuck() {
        release = new CountDownLatch(1);
    }

    /** @return whether the server has that folder mounted now */
    public static boolean mounted(@NonNull String server, @NonNull String name) {
        return MOUNTED.containsKey(server + " " + name);
    }

    /** Takes a mount away as a machine's restart does, the folder's row untouched. */
    public static void lose(@NonNull String server, @NonNull String name) {
        MOUNTED.remove(server + " " + name);
    }

    @Override
    public @NonNull RemoteMounts forHost(@NonNull Row server) {
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        return new RemoteMounts() {
            @Override
            public @NonNull Facts mount(@NonNull String name, @NonNull List<String> arguments,
                                        @Nullable String password) {
                SEEN.add("mount " + serverName + " " + name + " " + String.join(" ", arguments));
                String machine = arguments.get(1);
                if (!MOUNTED.containsKey(serverName + " " + name)) {
                    if (AWAY.contains(machine)) {
                        throw refused(name, machine + " does not answer on port 2049 (nfs); nothing was mounted");
                    }
                    if (password != null) {
                        PASSWORDS.put(serverName + " " + name, password);
                    }
                    MOUNTED.put(serverName + " " + name, machine);
                }
                return this.facts(name, machine);
            }

            @Override
            public @NonNull Facts read(@NonNull String name, @NonNull List<String> arguments) {
                String machine = arguments.get(1);
                SEEN.add("read " + serverName + " " + name);
                if (STUCK.contains(machine)) {
                    try {
                        if (!release.await(STUCK_SECONDS, TimeUnit.SECONDS)) {
                            return Facts.UNKNOWN;
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return Facts.UNKNOWN;
                    }
                } else if (machine.equals(releaser)) {
                    release.countDown();
                }
                return UNKNOWN.contains(machine) ? Facts.UNKNOWN : this.facts(name, machine);
            }

            private @NonNull Facts facts(@NonNull String name, @NonNull String machine) {
                boolean answers = !AWAY.contains(machine);
                boolean mounted = MOUNTED.containsKey(serverName + " " + name);
                return new Facts(true, mounted, false, answers, mounted && answers ? 7_200_000_000_000L : null,
                    mounted && answers ? 4_100_000_000_000L : null, mounted && answers ? "1026 100 775" : null,
                    mounted && answers);
            }

            @Override
            public RemoteMounts.@NonNull KerberosFacts kerberos(RemoteMounts.@Nullable Kerberos kerberos,
                                                               boolean takeOver) {
                SEEN.add("kerberos " + serverName + " " + (kerberos == null ? "clear"
                    : kerberos.realm() + " " + kerberos.domain() + " " + kerberos.kdcs()
                    + (takeOver ? " take-over" : "")));
                if (kerberos != null && FOREIGN_KERBEROS.contains(serverName) && !takeOver) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("server_kerberos_refused")
                        .withArg("reason", "this machine's NFS Kerberos is not Hohenheim's: rpc.gssd runs with settings"
                            + " Hohenheim did not write; nothing was changed (take_over takes it over)"));
                }
                if (kerberos != null) {
                    SERVER_KEYTABS.put(serverName, kerberos.keytab());
                }
                return new KerberosFacts(kerberos != null && FOREIGN_KERBEROS.contains(serverName),
                    kerberos == null ? null : RPCBIND.get(serverName));
            }

            @Override
            public @NonNull Ticket ticket(@NonNull String name, int uid, @NonNull String principal,
                                          @NonNull String keytab, boolean hostUser) {
                SEEN.add("ticket " + serverName + " " + name + " " + uid + " " + principal
                    + (hostUser ? " host-user" : ""));
                if (LOGIN_UIDS.contains(uid) && !hostUser) {
                    throw refused(name, "number " + uid + " is someone, who logs in on this machine, so its ticket"
                        + " cache is that user's own; no ticket was fetched (host_user_tickets lets Hohenheim own it)");
                }
                Instant ends = Now.instant().plusSeconds(36_000);
                if (NO_TICKET.contains(principal)) {
                    if (!VALID_TICKET.contains(principal)) {
                        throw refused(name, "no ticket for " + principal + ": Cannot contact any KDC for realm");
                    }
                    return new Ticket(ends, "Cannot contact any KDC for realm");
                }
                KEYTABS.put(serverName + " " + uid + " " + principal, keytab);
                VALID_TICKET.add(principal);
                return new Ticket(ends, null);
            }

            @Override
            public ServerProgramInstall.@NonNull Done install(@NonNull List<String> commands) {
                SEEN.add("programs " + serverName + " " + String.join(" ", commands));
                List<ServerProgramInstall.Outcome> outcomes = new ArrayList<>();
                for (String command : commands) {
                    ServerProgram program = Objects.requireNonNull(ServerPrograms.byCommand(command), command);
                    ServerProgramInstall.Said said = !MISSING.contains(serverName + " " + command)
                        ? ServerProgramInstall.Said.PRESENT : FAILING.contains(command)
                        ? ServerProgramInstall.Said.FAILED : ServerProgramInstall.Said.INSTALLED;
                    if (said == ServerProgramInstall.Said.INSTALLED) {
                        MISSING.remove(serverName + " " + command);
                    }
                    outcomes.add(new ServerProgramInstall.Outcome(program, said,
                        said == ServerProgramInstall.Said.FAILED
                            ? "E: Unable to locate package " + program.debianPackage() : ""));
                }
                return new ServerProgramInstall.Done(outcomes, null, false);
            }

            @Override
            public void unmount(@NonNull String name) {
                SEEN.add("unmount " + serverName + " " + name);
                MOUNTED.remove(serverName + " " + name);
            }
        };
    }

    private static @NonNull Violations refused(@NonNull String name, @NonNull String reason) {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("shared_folder_remote_refused")
            .withArg("path", name).withArg("reason", reason));
    }
}
