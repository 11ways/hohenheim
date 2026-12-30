package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.hohenheim.server.security.ProtectedVisitors;
import be.elevenways.hohenheim.server.task.UpdateSystemIpAddresses;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.diagnostic.AtomicFiles;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * The IPv6 addresses other servers of ours say they hold, each with its prefix, by the base address of the server: every
 * server tells it in its status answer, and a master tells the servers it manages of the others ({@link SiblingServers}).
 * A /64 says the network is that server's, a /128 that strangers may have the rest of it, so it decides how much of a
 * /64 is spared a ban ({@code LinkedServerHostnames}).
 *
 * AIDEV-NOTE: kept in a file, so a server that starts while another is away does not take its network for strangers'. A
 * server from before this says nothing, which leaves what is known, and with nothing known its one address is spared.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HeldNetworks {

    /** The key of a status answer that names what the answering server holds. */
    static final String KEY = "holds";

    /** The key of a master's status answer that names what its other servers hold, by their base address. */
    static final String SIBLINGS_KEY = "siblings_hold";

    /** More addresses than this no server holds: the rest is left out. */
    private static final int MOST = 64;

    private HeldNetworks() {
    }

    private static @NonNull Path file() {
        return DataDirectory.resolve("held-networks.txt");
    }

    /** @return what this server holds of IPv6 on the internet, as {@code <address>/<prefix>} */
    static @NonNull List<String> own() {
        UpdateSystemIpAddresses.ensureDiscovered();
        return cleaned(UpdateSystemIpAddresses.held());
    }

    /** @return what the servers this one manages hold but the one asking, none for one it does not manage */
    static @NonNull Map<String, List<String>> toldTo(@Nullable Row asking) {
        Map<String, List<String>> told = new TreeMap<>(byServer());
        told.keySet().retainAll(SiblingServers.toldTo(asking));
        return told;
    }

    /** Keeps what a server answered: what it holds itself and, from a master, what its other servers hold. */
    static void heard(@Nullable String base, @NonNull Map<String, Object> status, boolean fromMaster) {
        Map<String, List<String>> told = new TreeMap<>();
        String server = LinkedServers.baseUrlOrNull(base);
        if (server != null && status.get(KEY) instanceof List<?> own) {
            told.put(server, cleaned(own));
        }
        if (fromMaster && status.get(SIBLINGS_KEY) instanceof Map<?, ?> siblings) {
            siblings.forEach((sibling, holds) -> {
                String address = sibling instanceof String text ? LinkedServers.baseUrlOrNull(text) : null;
                if (address != null && holds instanceof List<?> list) {
                    told.put(address, cleaned(list));
                }
            });
        }
        if (!told.isEmpty()) {
            keep(told);
        }
    }

    private static synchronized void keep(@NonNull Map<String, List<String>> told) {
        Map<String, List<String>> before = byServer();
        Map<String, List<String>> now = new TreeMap<>(before);
        now.putAll(told);
        Set<String> servers = new HashSet<>(SiblingServers.addresses());
        LinkedServers.all().forEach(server -> servers.add(
            LinkedServers.baseUrlOrNull(server.get(LinkedServerModel.BASE_URL))));
        now.keySet().retainAll(servers);
        if (now.equals(before)) {
            return;
        }
        StringBuilder lines = new StringBuilder();
        now.forEach((base, holds) -> lines.append(base).append(' ').append(String.join(" ", holds)).append('\n'));
        try {
            Files.createDirectories(file().toAbsolutePath().getParent());
            AtomicFiles.writeString(file(), lines.toString());
            HohenheimSecurity.linkedServersMoved();
        } catch (IOException notKept) {
            Blast.log("CLUSTER: what the other servers hold could not be kept -", notKept.getMessage());
        }
    }

    /** @return the IPv6 addresses with their prefix among {@code told} that are on the internet, in their own spelling */
    private static @NonNull List<String> cleaned(@NonNull List<?> told) {
        return onTheInternet(told.stream().filter(entry -> entry instanceof String text && text.indexOf('/') > 0))
            .filter(range -> range.network().length == 16)
            .map(range -> IpRanges.format(range.network()) + "/" + range.prefixLength())
            .distinct().sorted().limit(MOST).toList();
    }

    /** @return the addresses and ranges among what a server told that are on the internet; anything else is left out */
    static @NonNull Stream<IpRanges.Range> onTheInternet(@NonNull Stream<?> told) {
        return told.map(entry -> entry instanceof String text && ProtectedVisitors.outside(text)
            ? IpLiterals.entryRange(text) : null).filter(Objects::nonNull);
    }

    /** @return what each server said it holds, by its base address; reads the disk, so never asked for a visitor's request */
    public static @NonNull Map<String, List<String>> byServer() {
        Map<String, List<String>> held = new TreeMap<>();
        try {
            if (Files.exists(file())) {
                for (String line : Files.readAllLines(file())) {
                    String[] parts = line.trim().split(" ");
                    if (!parts[0].isEmpty()) {
                        held.put(parts[0], cleaned(List.of(parts)));
                    }
                }
            }
        } catch (IOException unreadable) {
            Blast.log("CLUSTER: what the other servers hold could not be read -", unreadable.getMessage());
        }
        return held;
    }
}
