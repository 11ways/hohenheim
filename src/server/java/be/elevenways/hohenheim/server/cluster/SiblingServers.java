package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.hohenheim.server.security.LinkedServerHostnames;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * The other servers of this server's master: a master tells each server it manages, in the answer to its minute's status
 * call, where the others are. A server copies its backups and signs in over SSH to its siblings, which it is not linked
 * to itself, so without this it would refuse them as strangers ({@code LinkedServerHostnames}).
 *
 * AIDEV-NOTE: kept in a file, for a server that starts while its master is away. A server's word is taken as its own
 * administrator's here, as in everything its master orders: a named address is let in by the firewall and never banned.
 * It opens no account: a sibling signs in with its key like anybody.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SiblingServers {

    /** The key of a status answer that names them; a master from before it sends none. */
    static final String KEY = "siblings";

    /** The key of a status answer with the addresses to spare for nobody it names; absent while they are not known. */
    static final String SPARED_KEY = "spared";

    /** More than this is no cluster: the rest is left out. */
    private static final int MOST = 200;

    private SiblingServers() {
    }

    private static @NonNull Path file() {
        return DataDirectory.resolve("sibling-servers.txt");
    }

    private static @NonNull Path sparedFile() {
        return DataDirectory.resolve("spared-addresses.txt");
    }

    /**
     * AIDEV-NOTE: a server kept to chosen people ({@link ServerSight#kept}) is left out: an address says which server
     * answers there, and this cannot know who reads it at the one asking. What it holds is left out by the same list,
     * and what to spare for it goes without a word of whose it is ({@link #sparedFor}).
     *
     * @return the base addresses of the servers this one manages but the one asking, none for one it does not manage
     */
    static @NonNull List<String> toldTo(@Nullable Row asking) {
        return others(asking, false);
    }

    /**
     * What the servers kept to chosen people are never banned by, as bare addresses: nothing of a server, its name or
     * that there is one.
     *
     * @return null while one of them has not been resolved: the one asking then keeps what it knows
     */
    static @Nullable List<String> sparedFor(@Nullable Row asking) {
        Set<String> spared = LinkedServerHostnames.INSTANCE.sparedAt(others(asking, true));
        return spared == null ? null : cleaned(spared);
    }

    /** @return the base addresses of the servers this one manages but the one asking, kept to people or not, sorted */
    private static @NonNull List<String> others(@Nullable Row asking, boolean kept) {
        if (asking == null || LinkedServers.roleOf(asking) != LinkRole.MANAGES) {
            return List.of();
        }
        List<String> others = new ArrayList<>();
        for (Row server : LinkedServers.all()) {
            String address = LinkedServers.baseUrlOrNull(server.get(LinkedServerModel.BASE_URL));
            if (address != null && LinkedServers.roleOf(server) == LinkRole.MANAGES && ServerSight.kept(server) == kept
                && !server.get(LinkedServerModel.ID).equals(asking.get(LinkedServerModel.ID))) {
                others.add(address);
            }
        }
        others.sort(null);
        return others;
    }

    /** @return the single addresses and the IPv6 networks of a /64 or less among these on the internet, sorted */
    private static @NonNull List<String> cleaned(@NonNull Collection<?> entries) {
        return HeldNetworks.onTheInternet(entries.stream())
            .filter(range -> range.prefixLength() >= (range.network().length == 4 ? 32 : IpLiterals.V6_SUBNET_PREFIX))
            .map(IpLiterals::cidr).distinct().sorted().limit(MOST).toList();
    }

    /** Keeps what this server's master told of them; anything but a list says nothing. */
    static void heard(@Nullable Object told) {
        if (!(told instanceof List<?> list)) {
            return;
        }
        Set<String> siblings = new TreeSet<>();
        for (Object entry : list) {
            String address = entry instanceof String text ? LinkedServers.baseUrlOrNull(text) : null;
            if (address != null && siblings.size() < MOST) {
                siblings.add(address);
            }
        }
        keep(file(), siblings);
    }

    /** Keeps the addresses this server's master wants spared; anything but a list leaves what is known. */
    static void heardSpared(@Nullable Object told) {
        if (told instanceof List<?> list) {
            keep(sparedFile(), new TreeSet<>(cleaned(list)));
        }
    }

    private static void keep(@NonNull Path file, @NonNull Set<String> entries) {
        if (entries.equals(read(file))) {
            return;
        }
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            AtomicFiles.writeString(file, String.join("\n", entries) + "\n");
            HohenheimSecurity.linkedServersMoved();
        } catch (IOException notKept) {
            Blast.log("CLUSTER: what the master told of its other servers could not be kept -", notKept.getMessage());
        }
    }

    /** @return their base addresses, none for a server without a master; reads the disk, so never asked on a request */
    public static @NonNull Set<String> addresses() {
        return LinkedServers.master() != null ? read(file()) : Set.of();
    }

    /** @return the addresses its master wants spared, none for a server without a master; reads the disk */
    public static @NonNull Set<String> spared() {
        return LinkedServers.master() != null ? new TreeSet<>(cleaned(read(sparedFile()))) : Set.of();
    }

    private static @NonNull Set<String> read(@NonNull Path file) {
        Set<String> entries = new TreeSet<>();
        try {
            if (Files.exists(file)) {
                Files.readAllLines(file).stream().filter(line -> !line.isBlank()).forEach(entries::add);
            }
        } catch (IOException unreadable) {
            Blast.log("CLUSTER: what the master told of its other servers could not be read -",
                unreadable.getMessage());
        }
        return entries;
    }
}
