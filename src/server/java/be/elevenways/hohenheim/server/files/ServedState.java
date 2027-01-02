package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * THE serving state of one server: what it serves its computers over SMB and NFS, computed whole from Hohenheim's records
 * (ServedFolders) and written whole by the privileged helper's {@code files-serve} arm, which also prints it back.
 *
 * AIDEV-NOTE: Samba's bind addresses and the firewall's server door are both read from the one value, so they cannot
 * disagree: {@link #addresses} are what Samba binds to, {@link #ranges} and {@link #vpn} who the door lets in on
 * {@link #port}. The VPN's devices reach Samba's own address on the local network through the machine's VPN client:
 * they arrive on its interface with their VPN address as source (measured on Daystrom 2026-12-16), so the door lets
 * them in by that interface and range and Samba stays bound where it is. An account's NT hash is as good as its
 * password: it is written to the helper's stdin alone ({@link #text}), never read back, never in {@link #toString}. A
 * computed account carries no number: the helper gives it one from its window and keeps it, and its read says it
 * ({@link Account#uid}).
 * @param port      the port Samba serves on and the door opens, null for a state serving nothing
 * @param addresses the server's own addresses Samba is bound to
 * @param ranges    the ranges the server door lets reach {@link #port}
 * @param shares    one per served shared folder, by name
 * @param accounts  the accounts that may open any of them, by name
 * @param foreign   what a read found in force that the helper did not write: Samba's own file, or a section of
 *                  Samba's settings by {@code [name]}; none in a computed state
 * @param vpn       the VPN's devices the door lets reach {@link #port} too, by the machine's own VPN client's
 *                  interface and range; null where the machine routes its local network into no VPN, and in a read
 *                  state (the door is the firewall's, never the helper's files-serve)
 * @param nfs       what of the same folders is opened by NFS
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record ServedState(@Nullable Integer port, @NonNull List<String> addresses, @NonNull List<String> ranges,
                          @NonNull List<Share> shares, @NonNull List<Account> accounts,
                          @NonNull List<String> foreign, WorkloadNetworkPolicy.@Nullable Through vpn,
                          @NonNull ServedNfs nfs) {

    /** What an account may be called, as the helper's {@code SERVE_ACCOUNT_RULE} takes it: a Unix account's name. */
    public static final String ACCOUNT_RULE = "^[a-z][a-z0-9_-]{0,30}$";

    private static final Pattern ACCOUNT = Pattern.compile(ACCOUNT_RULE);

    /** What an NT hash is written as: 32 lowercase hex digits. */
    public static final String NT_HASH_RULE = "^[0-9a-f]{32}$";

    private static final Pattern NT_HASH = Pattern.compile(NT_HASH_RULE);

    /** The state of a server that serves nothing. */
    public static final ServedState NOTHING = new ServedState(null, List.of(), List.of(), List.of(), List.of());

    public ServedState {
        addresses = List.copyOf(addresses);
        ranges = List.copyOf(ranges);
        shares = shares.stream().sorted(Comparator.comparing(Share::name)).toList();
        accounts = accounts.stream().sorted(Comparator.comparing(Account::name)).toList();
        foreign = List.copyOf(foreign);
    }

    /** A state as computed without the VPN and NFS, or as in force with nothing foreign. */
    public ServedState(@Nullable Integer port, @NonNull List<String> addresses, @NonNull List<String> ranges,
                       @NonNull List<Share> shares, @NonNull List<Account> accounts) {
        this(port, addresses, ranges, shares, accounts, List.of(), null, ServedNfs.NONE);
    }

    /** A state as a read finds it in force, nothing of it opened by NFS. */
    public ServedState(@Nullable Integer port, @NonNull List<String> addresses, @NonNull List<String> ranges,
                       @NonNull List<Share> shares, @NonNull List<Account> accounts, @NonNull List<String> foreign) {
        this(port, addresses, ranges, shares, accounts, foreign, null, ServedNfs.NONE);
    }

    /** @return this state with {@code nfs} opened by NFS */
    public @NonNull ServedState with(@NonNull ServedNfs nfs) {
        return new ServedState(this.port, this.addresses, this.ranges, this.shares, this.accounts, this.foreign,
            this.vpn, nfs);
    }

    /** @return the server door's rules for this state, none for a state serving nothing */
    public @NonNull List<String> doorRules() {
        List<String> rules = new ArrayList<>();
        if (this.port != null) {
            rules.addAll(WorkloadNetworkPolicy.serverDoorRules(this.port, this.ranges,
                this.vpn == null ? List.of() : List.of(this.vpn)));
        }
        rules.addAll(this.nfs.doorRules());
        return List.copyOf(rules);
    }

    /** @return this state as Samba takes it: without {@link #vpn}, which only the door reads, and {@link #nfs} */
    public @NonNull ServedState forSamba() {
        return new ServedState(this.port, this.addresses, this.ranges, this.shares, this.accounts, this.foreign);
    }

    /**
     * One served shared folder.
     *
     * @param readers the accounts that may only read it
     * @param writers the accounts that may also write it, each a member of its {@link #group}
     */
    public record Share(@NonNull String name, @NonNull String path, int group, @NonNull Set<String> readers,
                        @NonNull Set<String> writers) {

        public Share {
            readers = Set.copyOf(new TreeSet<>(readers));
            writers = Set.copyOf(new TreeSet<>(writers));
        }

        /** @return every account that may open it */
        public @NonNull Set<String> accounts() {
            Set<String> all = new TreeSet<>(this.readers);
            all.addAll(this.writers);
            return all;
        }
    }

    /**
     * One account that may open served folders: a Unix account that cannot log in, in the groups of the folders it
     * writes, known to Samba by its NT hash.
     *
     * @param uid    its number on the server, as the helper's read says it; null in a computed state
     * @param ntHash the MD4 of its password's UTF-16LE bytes, 32 lowercase hex digits; null in a read state
     * @param groups the groups of the folders it writes
     */
    public record Account(@NonNull String name, @Nullable Integer uid, @Nullable String ntHash,
                          @NonNull List<Integer> groups) {

        public Account {
            if (!ACCOUNT.matcher(name).matches()) {
                throw new IllegalArgumentException("not an account name a server takes: " + name);
            }
            if (ntHash != null && !NT_HASH.matcher(ntHash).matches()) {
                throw new IllegalArgumentException("not an NT hash, for " + name);
            }
            groups = groups.stream().sorted().distinct().toList();
        }

        @Override
        public @NonNull String toString() {
            return "Account[" + this.name + " " + this.uid + " " + this.groups + "]";
        }
    }

    /** @return whether it serves any share */
    public boolean serves() {
        return !this.shares.isEmpty();
    }

    /** @return whether a program of it answers computers, over SMB or NFS: what its door stands in front of */
    public boolean answers() {
        return this.serves() || this.nfs.port() != null;
    }

    /** @return the share named so, null for none */
    public @Nullable Share share(@NonNull String name) {
        for (Share share : this.shares) {
            if (share.name().equals(name)) {
                return share;
            }
        }
        return null;
    }

    /**
     * @return whether what a server's read says is in force serves exactly this over SMB: the port, the addresses,
     *         every share with its folder, group and accounts, every account with its groups, and nothing foreign
     *         beside them; numbers and hashes, which a read and a computed state each lack, are not compared
     */
    public boolean inForce(@NonNull ServedState read) {
        return Objects.equals(this.port, read.port) && Set.copyOf(this.addresses).equals(Set.copyOf(read.addresses))
            && this.shares.equals(read.shares) && unnumbered(this.accounts).equals(unnumbered(read.accounts))
            && read.foreign.isEmpty();
    }

    private static @NonNull Map<String, List<Integer>> unnumbered(@NonNull List<Account> accounts) {
        return accounts.stream().collect(Collectors.toMap(Account::name, Account::groups));
    }

    /**
     * The shares of this state, as in force, that the next state takes something from: an account, a writer's write,
     * or the share itself. A reload keeps a removed account's open session (EXPERIMENTS-d2 E6), and a writer that only
     * reads now keeps writing in its open session (measured on Daystrom 2026-12-15), so each is closed.
     *
     * @return their names
     */
    public @NonNull List<String> shrunkIn(@NonNull ServedState next) {
        List<String> shrunk = new ArrayList<>();
        for (Share share : this.shares) {
            Share after = next.share(share.name());
            if (after == null || !after.accounts().containsAll(share.accounts())
                    || !after.writers().containsAll(share.writers())) {
                shrunk.add(share.name());
            }
        }
        return shrunk;
    }

    /** @return the lines the helper's {@code files-serve write} takes on stdin, NT hashes included */
    public @NonNull String text() {
        StringBuilder text = new StringBuilder();
        if (this.port != null) {
            text.append("port ").append(this.port).append('\n');
        }
        Set<String> answering = new LinkedHashSet<>(this.addresses);
        answering.addAll(this.nfs.addresses());
        for (String address : answering) {
            text.append("address ").append(address).append('\n');
        }
        for (Account account : this.accounts) {
            text.append("account ").append(account.name()).append(' ')
                .append(Objects.requireNonNull(account.ntHash(), "a written account's NT hash")).append(' ')
                .append(numbers(account.groups())).append('\n');
        }
        for (Share share : this.shares) {
            text.append("share ").append(share.name()).append(' ').append(share.path()).append(' ')
                .append(share.group()).append(' ').append(names(share.readers())).append(' ')
                .append(names(share.writers())).append('\n');
        }
        if (this.nfs.port() != null) {
            text.append("nfs ").append(this.nfs.port()).append('\n');
        }
        for (ServedNfs.Export export : this.nfs.exports()) {
            text.append("export ").append(export.name()).append(' ').append(export.fsid()).append(' ')
                .append(names(export.reads())).append(' ').append(names(export.writes())).append('\n');
        }
        return text.toString();
    }

    /**
     * @return what a helper's {@code files-serve read} printed: a share only while smbd runs, an account without its
     *         hash, and what it names foreign whether smbd runs or not; what it opens by NFS only while nfsd runs;
     *         lines it does not know (a refusal merged in) are skipped
     */
    public static @NonNull ServedState read(@NonNull String text) {
        boolean running = false;
        Integer port = null;
        List<String> addresses = new ArrayList<>();
        List<Share> shares = new ArrayList<>();
        List<Account> accounts = new ArrayList<>();
        List<String> foreign = new ArrayList<>();
        boolean nfsd = false;
        Integer nfsPort = null;
        List<String> nfsAddresses = new ArrayList<>();
        List<ServedNfs.Export> exports = new ArrayList<>();
        List<String> nfsForeign = new ArrayList<>();
        List<ServedNfs.Client> clients = new ArrayList<>();
        Set<String> forgets = new LinkedHashSet<>();
        for (String line : text.split("\n")) {
            String[] words = line.trim().split("\\s+");
            switch (words[0]) {
                case "smbd" -> running = words.length == 2 && "running".equals(words[1]);
                case "port" -> port = words.length == 2 && words[1].matches("\\d{1,5}") ? Integer.valueOf(words[1])
                    : null;
                case "address" -> {
                    if (words.length == 2) {
                        addresses.add(words[1]);
                    }
                }
                case "account" -> {
                    if (words.length == 4 && words[2].matches("\\d{1,10}") && ACCOUNT.matcher(words[1]).matches()) {
                        accounts.add(new Account(words[1], Integer.valueOf(words[2]), null, numbersOf(words[3])));
                    }
                }
                case "share" -> {
                    if (words.length == 6 && words[3].matches("\\d{1,10}")) {
                        shares.add(new Share(words[1], words[2], Integer.parseInt(words[3]), namesOf(words[4]),
                            namesOf(words[5])));
                    }
                }
                case "foreign" -> {
                    // A section's name may hold spaces: the rest of the line is what is named.
                    if (words.length > 1) {
                        foreign.add(line.trim().substring("foreign".length()).trim());
                    }
                }
                case "nfsd" -> nfsd = words.length == 2 && "running".equals(words[1]);
                case "nfs" -> nfsPort = words.length == 2 && words[1].matches("\\d{1,5}") ? Integer.valueOf(words[1])
                    : null;
                case "nfs-address" -> {
                    if (words.length == 2) {
                        nfsAddresses.add(words[1]);
                    }
                }
                case "export" -> {
                    if (words.length == 7 && words[3].matches("-|\\d{1,10}")) {
                        exports.add(new ServedNfs.Export(words[1], words[2], "-".equals(words[3]) ? -1
                            : Integer.parseInt(words[3]), words[4], new TreeSet<>(namesOf(words[5])),
                            new TreeSet<>(namesOf(words[6]))));
                    }
                }
                case "nfs-foreign" -> {
                    if (words.length > 1) {
                        nfsForeign.add(line.trim().substring("nfs-foreign".length()).trim());
                    }
                }
                case "nfs-client" -> {
                    if (words.length == 5 && words[2].matches("\\d{1,12}")) {
                        clients.add(new ServedNfs.Client(words[1], Instant.ofEpochSecond(Long.parseLong(words[2])),
                            "-".equals(words[3]) ? null : words[3], namesOf(words[4])));
                    }
                }
                case "forgets" -> {
                    if (words.length == 2) {
                        forgets.add(words[1]);
                    }
                }
                default -> {
                    // another line of the helper's, or its refusal merged in: no fact of the state
                }
            }
        }
        ServedNfs nfs = new ServedNfs(nfsd ? nfsPort : null, nfsAddresses, exports, nfsForeign, clients, forgets);
        return (running && !shares.isEmpty() ? new ServedState(port, addresses, List.of(), shares, accounts, foreign)
            : new ServedState(null, List.of(), List.of(), List.of(), accounts, foreign)).with(nfs);
    }

    private static @NonNull String names(@NonNull Set<String> names) {
        return names.isEmpty() ? "-" : String.join(",", new TreeSet<>(names));
    }

    private static @NonNull String numbers(@NonNull List<Integer> numbers) {
        return numbers.isEmpty() ? "-" : numbers.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    private static @NonNull Set<String> namesOf(@NonNull String listed) {
        Set<String> names = new LinkedHashSet<>();
        if (!"-".equals(listed)) {
            for (String name : listed.split(",")) {
                if (!name.isBlank()) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    private static @NonNull List<Integer> numbersOf(@NonNull String listed) {
        List<Integer> numbers = new ArrayList<>();
        if (!"-".equals(listed)) {
            for (String number : listed.split(",")) {
                if (number.matches("\\d{1,10}")) {
                    numbers.add(Integer.valueOf(number));
                }
            }
        }
        return numbers;
    }
}
