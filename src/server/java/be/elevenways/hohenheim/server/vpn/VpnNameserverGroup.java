package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.RawValues;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The one rule the VPN is told for the installation (design section 6, "WHAT THE VPN IS TOLD"): a nameserver group
 * whose match domain is the ending and whose servers are where the servers that are devices answer, at most three
 * (NetBird's API), kept in step through {@link NetbirdApi}.
 *
 * AIDEV-NOTE: ONE group per installation, kept by the master alone (coordinator's ruling 2026-12-06): a linked server
 * never writes it (VpnDeviceNames). The master names itself first, then each server it manages that answers and
 * reported a VPN listener in its status ({@code LinkedServerModel.VPN_DNS}). The group is Hohenheim's by the id NetBird
 * gave it, stored on the master's connection ({@link VpnConnections#nameserverGroup}), never by its name: an
 * operator's group of the same name is left alone, and one Hohenheim made that an operator deleted is made again. A
 * changed ending moves its match domain instead of making a second group. Nothing is changed or deleted from an
 * answer that is no list: a VPN answering something else says nothing about the group. Its distribution groups are
 * kept as an operator left them; a new group goes to NetBird's group All. The port is the inside port: see
 * VpnDnsListener.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class VpnNameserverGroup {

    /** The group's name in the VPN, for the operator's eyes; it never finds the group. */
    static final String NAME = "Hohenheim private names";

    /** How many servers one nameserver group takes (NetBird's API). */
    static final int MOST_SERVERS = 3;

    /** Held by every write of the group and by the connection's save, so the switch and the group stay in step. */
    static final Object WRITES = new Object();

    private VpnNameserverGroup() {
    }

    /**
     * Makes or changes the group so questions for the ending go to the servers answering them, or deletes it when no
     * server answers them.
     *
     * @param answering where the servers answer, as {@code address:port}, this one first; past three are left out
     * @return the addresses the group names now, as {@code address:port}
     * @throws NetbirdApi.Refused when the VPN answered no list of groups: nothing is changed then
     */
    static @NonNull List<String> keepInStep(@NonNull NetbirdApi api, @NonNull String ending,
                                            @NonNull List<String> answering) {
        String id = VpnConnections.nameserverGroup();
        Map<?, ?> ours = null;
        for (Object each : api.getList("/dns/nameservers")) {
            if (id != null && each instanceof Map<?, ?> group && id.equals(group.get("id"))) {
                ours = group;
                break;
            }
        }
        List<Map<String, Object>> servers = new ArrayList<>();
        for (String each : new LinkedHashSet<>(answering)) {
            int colon = each.lastIndexOf(':');
            Integer port = colon < 0 ? null : RawValues.positiveInt(each.substring(colon + 1));
            if (servers.size() < MOST_SERVERS && port != null) {
                servers.add(server(each.substring(0, colon), port));
            }
        }
        if (servers.isEmpty()) {
            if (ours != null && NetbirdApi.isId(id)) {
                api.delete("/dns/nameservers/" + id);
            }
            VpnConnections.ownNameserverGroup(null);
            return List.of();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", NAME);
        body.put("description", "Kept by Hohenheim: questions for " + ending + " go to the servers answering them");
        body.put("nameservers", servers);
        body.put("enabled", true);
        body.put("groups", ours == null ? List.of(groupAll(api)) : ids(ours.get("groups")));
        body.put("primary", false);
        body.put("domains", List.of(ending));
        body.put("search_domains_enabled", false);
        if (ours == null) {
            Object made = api.post("/dns/nameservers", body).get("id");
            VpnConnections.ownNameserverGroup(made instanceof String text && NetbirdApi.isId(text) ? text : null);
        } else if (!same(ours, body) && NetbirdApi.isId(id)) {
            api.put("/dns/nameservers/" + id, body);
        }
        List<String> named = new ArrayList<>();
        for (Map<String, Object> server : servers) {
            named.add(server.get("ip") + ":" + server.get("port"));
        }
        return List.copyOf(named);
    }

    /**
     * Deletes the group Hohenheim made, by the id NetBird gave it: the switch turned off. A group already gone is gone.
     *
     * @return whether the delete was sent: false for an id NetBird could not have given
     * @throws NetbirdApi.Refused when the VPN refused the delete for any reason but the group being gone
     */
    static boolean remove(@NonNull NetbirdApi api, @NonNull String id) {
        if (!NetbirdApi.isId(id)) {
            return false;
        }
        try {
            api.delete("/dns/nameservers/" + id);
        } catch (NetbirdApi.Refused refused) {
            if (refused.failure() != NetbirdApi.Failure.NOT_FOUND) {
                throw refused;
            }
        }
        return true;
    }

    private static @NonNull Map<String, Object> server(@NonNull String ip, int port) {
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("ip", ip);
        server.put("ns_type", "udp");
        server.put("port", port);
        return server;
    }

    /** @return whether the group as it stands says what the body says */
    private static boolean same(@NonNull Map<?, ?> standing, @NonNull Map<String, Object> body) {
        if (!Objects.equals(standing.get("domains"), body.get("domains"))
                || !Boolean.TRUE.equals(standing.get("enabled")) || Boolean.TRUE.equals(standing.get("primary"))
                || !(standing.get("nameservers") instanceof List<?> servers)) {
            return false;
        }
        List<String> stood = new ArrayList<>();
        for (Object each : servers) {
            if (each instanceof Map<?, ?> server) {
                stood.add(server.get("ip") + ":" + (server.get("port") instanceof Number number ? number.intValue()
                    : 53));
            }
        }
        List<String> wanted = new ArrayList<>();
        for (Object each : (List<?>) body.get("nameservers")) {
            Map<?, ?> server = (Map<?, ?>) each;
            wanted.add(server.get("ip") + ":" + server.get("port"));
        }
        return stood.equals(wanted);
    }

    /** @return the ids of a list NetBird answered as objects or as ids */
    private static @NonNull List<String> ids(@Nullable Object answered) {
        List<String> ids = new ArrayList<>();
        if (answered instanceof List<?> list) {
            for (Object each : list) {
                Object id = each instanceof Map<?, ?> object ? object.get("id") : each;
                if (id instanceof String text) {
                    ids.add(text);
                }
            }
        }
        return ids;
    }

    /** @return the id of NetBird's group All, which every device is in */
    private static @NonNull String groupAll(@NonNull NetbirdApi api) {
        if (api.get("/groups") instanceof List<?> groups) {
            for (Object each : groups) {
                if (each instanceof Map<?, ?> group && "All".equals(group.get("name"))
                        && group.get("id") instanceof String id) {
                    return id;
                }
            }
        }
        throw new NetbirdApi.Refused(NetbirdApi.Failure.NOT_NETBIRD, "GET /groups: no group All");
    }
}
