package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.cluster.HeldNetworks;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.SiblingServers;
import be.elevenways.protoblast.common.net.IpRanges;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The addresses of every Hohenheim this one is linked to, and of its master's other servers, by the host of their base address: a linked server asks this
 * one all day, and blocking it would cut the link. An IPv6 address is that one address, with what the server itself
 * says it holds around it ({@link HeldNetworks}).
 *
 * AIDEV-NOTE: a linked server that sends from a /64 its own name does not resolve into (a second uplink) is not
 * recognised here; that address belongs in security.never_ban. What it says it holds counts only there, so no linked
 * server can have a network spared that is not its own.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LinkedServerHostnames extends ResolvedHostnames {

    public static final LinkedServerHostnames INSTANCE = new LinkedServerHostnames();

    private LinkedServerHostnames() {
    }

    @Override
    @NonNull Set<String> hostnames() {
        Set<String> hostnames = new LinkedHashSet<>();
        Set<String> bases = new LinkedHashSet<>(SiblingServers.addresses());
        LinkedServers.all().forEach(server -> bases.add(server.get(LinkedServerModel.BASE_URL)));
        for (String base : bases) {
            String host = hostOf(base);
            if (host != null) {
                hostnames.add(host);
            }
        }
        return hostnames;
    }

    private static @Nullable String hostOf(@Nullable String base) {
        String address = LinkedServers.baseUrlOrNull(base);
        return address == null ? null : IpRanges.stripBrackets(URI.create(address).getHost());
    }

    @Override
    @NonNull Set<String> protectedOver(@NonNull Map<String, Set<String>> byHost) {
        Set<String> all = super.protectedOver(byHost);
        HeldNetworks.byServer().forEach((base, held) -> {
            String host = hostOf(base);
            for (String resolved : host == null ? Set.<String>of() : byHost.getOrDefault(host, Set.of())) {
                String network = IpLiterals.subnetKey(resolved);
                held.stream().filter(entry -> Objects.equals(network,
                    IpLiterals.subnetKey(entry.substring(0, entry.indexOf('/'))))).forEach(all::add);
            }
        });
        return all;
    }

    @Override
    @NonNull String kind() {
        return "linked server";
    }
}
