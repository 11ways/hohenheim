package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;

/**
 * What one server opens by NFS of the folders it serves (ServedState#nfs): computed from the openings (NfsOpenings),
 * written by the privileged helper's {@code files-serve} arm, and read back from nfsd itself.
 *
 * AIDEV-NOTE: NFS 4.2 alone. Every computer that writes lands as the served files' own account in the folder's group
 * (all_squash), so no number of a computer is ever believed, and a file made by any of them is the folder's group's to
 * change, whatever that computer's umask: 4.2 alone leaves the folder's default access to the server.
 *
 * @param port      the port nfsd answers on and the door opens; null while no folder is opened by NFS. Named with no
 *                  export while every opened folder is on a pool that is closed: nfsd then says so to a computer,
 *                  which would wait for it otherwise
 * @param addresses the server's own addresses nfsd listens on
 * @param exports   one per folder opened now, by name
 * @param foreign   what a read found of an NFS server that the helper did not write; none in a computed state
 * @param clients   the computers a read found connected; none in a computed state
 * @param forgets   the folders a read found on a pool's join that forgets what computers hold of it, as one mounted
 *                  by a helper before 92 does; none in a computed state
 * @param away      the addresses and blocks that openings of folders on a closed pool name, which the door lets in as
 *                  before: nfsd tells them that the folder is away, where a closed door would have them wait
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record ServedNfs(@Nullable Integer port, @NonNull List<String> addresses, @NonNull List<Export> exports,
                        @NonNull List<String> foreign, @NonNull List<Client> clients, @NonNull Set<String> forgets,
                        @NonNull Set<String> away) {

    /** A server opening nothing by NFS. */
    public static final ServedNfs NONE = new ServedNfs(null, List.of(), List.of());

    public ServedNfs {
        addresses = List.copyOf(addresses);
        exports = exports.stream().sorted(Comparator.comparing(Export::name)).toList();
        foreign = List.copyOf(foreign);
        clients = List.copyOf(clients);
        forgets = Set.copyOf(forgets);
        away = Set.copyOf(away);
    }

    /** What a server opens, as computed. */
    public ServedNfs(@Nullable Integer port, @NonNull List<String> addresses, @NonNull List<Export> exports) {
        this(port, addresses, exports, List.of(), List.of(), Set.of());
    }

    /** What a server's read says is in force. */
    public ServedNfs(@Nullable Integer port, @NonNull List<String> addresses, @NonNull List<Export> exports,
                     @NonNull List<String> foreign, @NonNull List<Client> clients, @NonNull Set<String> forgets) {
        this(port, addresses, exports, foreign, clients, forgets, Set.of());
    }

    /** @return this with {@link #away} */
    @NonNull ServedNfs withAway(@NonNull Set<String> ranges) {
        return new ServedNfs(this.port, this.addresses, this.exports, this.foreign, this.clients, this.forgets, ranges);
    }

    /**
     * One folder opened by NFS.
     *
     * @param group  the group every computer's files land in; -1 in a read where they do not all land in one
     * @param fsid   the number its computers know it by ({@link #fsidOf})
     * @param reads  the addresses and blocks that may only read it
     * @param writes the addresses and blocks that may write it too
     */
    public record Export(@NonNull String name, @NonNull String path, int group, @NonNull String fsid,
                         @NonNull SortedSet<String> reads, @NonNull SortedSet<String> writes) {

        public Export {
            reads = new TreeSet<>(reads);
            writes = new TreeSet<>(writes);
        }

        /** @return whether it names every one of those addresses and blocks, and there is one */
        boolean letsIn(@NonNull List<String> ranges) {
            return !ranges.isEmpty() && ranges.stream().allMatch(range -> this.reads.contains(range)
                || this.writes.contains(range));
        }
    }

    /**
     * One computer connected to nfsd.
     *
     * @param address its address
     * @param since   when it connected
     * @param name    what it calls itself, null where it says nothing a name can be read from
     * @param folders the folders it used in the last half hour, as nfsd remembers it
     */
    public record Client(@NonNull String address, @NonNull Instant since, @Nullable String name,
                         @NonNull Set<String> folders) {
    }

    /**
     * @return the number a computer knows the folder at {@code path} by, the same for as long as it is there, so what a
     *         computer holds of it stays good when its pool is closed and opened or the server restarts
     */
    public static @NonNull String fsidOf(@NonNull String path) {
        return UUID.nameUUIDFromBytes(("hohenheim:nfs:" + path).getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** @return the folder's export, null where it is not opened */
    public @Nullable Export export(@NonNull String name) {
        for (Export export : this.exports) {
            if (export.name().equals(name)) {
                return export;
            }
        }
        return null;
    }

    /**
     * @return the server door's rules for it: its port from every address an export names and from those of
     *         {@link #away}, dropped from elsewhere
     */
    public @NonNull List<String> doorRules() {
        if (this.port == null) {
            return List.of();
        }
        SortedSet<String> named = new TreeSet<>(this.away);
        for (Export export : this.exports) {
            named.addAll(export.reads());
            named.addAll(export.writes());
        }
        return WorkloadNetworkPolicy.serverDoorRules(this.port, List.copyOf(named));
    }

    /** @return whether what a server's read says is in force opens exactly this, with nothing foreign beside it */
    public boolean inForce(@NonNull ServedNfs read) {
        return Objects.equals(this.port, read.port) && Set.copyOf(this.addresses).equals(Set.copyOf(read.addresses))
            && this.exports.equals(read.exports) && read.foreign.isEmpty();
    }
}
