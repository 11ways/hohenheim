package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.SiblingServers;
import be.elevenways.protoblast.common.net.IpRanges;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The addresses of every Hohenheim this one is linked to, and of its master's other servers, by the host of their base address: a linked server asks this
 * one all day, and blocking it would cut the link.
 *
 * AIDEV-NOTE: a linked server that sends from an address its own name does not resolve to (a second uplink) is not
 * recognised here; that address belongs in security.never_ban.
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
            String address = LinkedServers.baseUrlOrNull(base);
            if (address != null) {
                hostnames.add(IpRanges.stripBrackets(URI.create(address).getHost()));
            }
        }
        return hostnames;
    }

    @Override
    @NonNull String kind() {
        return "linked server";
    }
}
