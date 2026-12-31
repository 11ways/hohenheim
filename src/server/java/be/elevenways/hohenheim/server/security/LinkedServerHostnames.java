package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.cluster.HeldNetworks;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.cluster.SiblingServers;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The addresses of every Hohenheim this one is linked to, and of its master's other servers, by the host of their base
 * address: a linked server asks this one all day, and blocking it would cut the link. An IPv6 address is that one
 * address, with what the server itself says it holds around it ({@link HeldNetworks}). A server kept to chosen people
 * is spared like any other, and what is spared for such a one alone is told apart ({@link #nameless}).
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

    /** What of the resolved addresses only a server kept to chosen people stands for, here or at this one's master. */
    private volatile Set<String> nameless = Set.of();

    /** Which linked server each resolved address is, those kept to chosen people left out. */
    private volatile Map<String, UUID> serverAt = Map.of();

    private LinkedServerHostnames() {
    }

    @Override
    @NonNull Set<String> hostnames() {
        Set<String> hostnames = hostsOf(false);
        hostnames.addAll(hostsOf(true));
        return hostnames;
    }

    /** @return the hosts of the servers kept to chosen people, or of all the others, the master's other servers too */
    private static @NonNull Set<String> hostsOf(boolean kept) {
        Set<String> bases = kept ? new LinkedHashSet<>() : new LinkedHashSet<>(SiblingServers.addresses());
        for (Row server : LinkedServers.all()) {
            if (ServerSight.kept(server) == kept) {
                bases.add(server.get(LinkedServerModel.BASE_URL));
            }
        }
        return bases.stream().map(LinkedServerHostnames::hostOf).filter(Objects::nonNull)
            .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static @Nullable String hostOf(@Nullable String base) {
        String address = LinkedServers.baseUrlOrNull(base);
        return address == null ? null : IpRanges.stripBrackets(URI.create(address).getHost());
    }

    @Override
    @NonNull Set<String> protectedOver(@NonNull Map<String, Set<String>> byHost) {
        Map<String, List<String>> held = HeldNetworks.byServer();
        Set<String> known = sparedOver(hostsOf(false), byHost, held);
        Set<String> all = new HashSet<>(known);
        all.addAll(sparedOver(hostsOf(true), byHost, held));
        all.addAll(SiblingServers.spared());
        Set<String> alone = new HashSet<>(all);
        alone.removeAll(known);
        this.nameless = Set.copyOf(alone);
        Map<String, UUID> at = new HashMap<>();
        for (Row server : LinkedServers.all()) {
            String host = ServerSight.kept(server) ? null : hostOf(server.get(LinkedServerModel.BASE_URL));
            for (String address : host == null ? Set.<String>of() : byHost.getOrDefault(host, Set.of())) {
                at.put(address, server.get(LinkedServerModel.ID));
            }
        }
        this.serverAt = Map.copyOf(at);
        return all;
    }

    /** @return what these hosts resolved to, each with what its server holds in the same /64 */
    private static @NonNull Set<String> sparedOver(@NonNull Set<String> hosts, @NonNull Map<String, Set<String>> byHost,
                                                   @NonNull Map<String, List<String>> heldByBase) {
        Set<String> spared = new HashSet<>();
        hosts.forEach(host -> spared.addAll(byHost.getOrDefault(host, Set.of())));
        heldByBase.forEach((base, held) -> {
            String host = hostOf(base);
            for (String resolved : host == null || !hosts.contains(host) ? Set.<String>of()
                    : byHost.getOrDefault(host, Set.of())) {
                String network = IpLiterals.subnetKey(resolved);
                held.stream().filter(entry -> Objects.equals(network,
                    IpLiterals.subnetKey(entry.substring(0, entry.indexOf('/'))))).forEach(spared::add);
            }
        });
        return spared;
    }

    /**
     * The addresses among {@link #resolved} that are spared for a server kept to chosen people and for nothing else.
     *
     * AIDEV-NOTE: never banned like any linked server's, and nothing else is ever said of them: whatever draws, counts
     * or names our own servers treats who comes from one as any visitor, since anybody may be reading.
     */
    @NonNull Set<String> nameless() {
        return this.nameless;
    }

    /** @return the linked server that answers at this address, null for none and, the same, for one kept to people */
    public @Nullable UUID serverAt(@NonNull String address) {
        return this.serverAt.get(address);
    }

    /**
     * What the servers at these base addresses are spared by, as last resolved: read by a status answer, so it never
     * resolves anything.
     *
     * @return null while one of them has not been resolved, which says nothing of them
     */
    public @Nullable Set<String> sparedAt(@NonNull Collection<String> bases) {
        Map<String, Set<String>> byHost = new HashMap<>();
        for (String base : bases) {
            String host = hostOf(base);
            Set<String> resolved = host == null ? null : this.resolvedOf(host);
            if (resolved == null) {
                return null;
            }
            byHost.put(host, resolved);
        }
        return sparedOver(byHost.keySet(), byHost, HeldNetworks.byServer());
    }

    @Override
    @NonNull String kind() {
        return "linked server";
    }
}
