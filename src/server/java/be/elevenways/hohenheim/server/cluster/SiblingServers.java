package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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

    /** More than this is no cluster: the rest is left out. */
    private static final int MOST = 200;

    private SiblingServers() {
    }

    private static @NonNull Path file() {
        return DataDirectory.resolve("sibling-servers.txt");
    }

    /** @return the base addresses of the servers this one manages but the one asking, none for one it does not manage */
    static @NonNull List<String> toldTo(@Nullable Row asking) {
        if (asking == null || LinkedServers.roleOf(asking) != LinkRole.MANAGES) {
            return List.of();
        }
        List<String> siblings = new ArrayList<>();
        for (Row server : LinkedServers.all()) {
            String address = LinkedServers.baseUrlOrNull(server.get(LinkedServerModel.BASE_URL));
            if (address != null && LinkedServers.roleOf(server) == LinkRole.MANAGES
                && !server.get(LinkedServerModel.ID).equals(asking.get(LinkedServerModel.ID))) {
                siblings.add(address);
            }
        }
        siblings.sort(null);
        return siblings;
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
        if (siblings.equals(read())) {
            return;
        }
        try {
            Files.createDirectories(file().toAbsolutePath().getParent());
            AtomicFiles.writeString(file(), String.join("\n", siblings) + "\n");
            HohenheimSecurity.linkedServersMoved();
        } catch (IOException notKept) {
            Blast.log("CLUSTER: the other servers of the master could not be kept -", notKept.getMessage());
        }
    }

    /** @return their base addresses, none for a server without a master; reads the disk, so never asked on a request */
    public static @NonNull Set<String> addresses() {
        return LinkedServers.master() != null ? read() : Set.of();
    }

    private static @NonNull Set<String> read() {
        Set<String> siblings = new TreeSet<>();
        try {
            if (Files.exists(file())) {
                Files.readAllLines(file()).stream().filter(line -> !line.isBlank()).forEach(siblings::add);
            }
        } catch (IOException unreadable) {
            Blast.log("CLUSTER: the other servers of the master could not be read -", unreadable.getMessage());
        }
        return siblings;
    }
}
