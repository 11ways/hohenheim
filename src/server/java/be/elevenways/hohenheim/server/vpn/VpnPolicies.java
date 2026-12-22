package be.elevenways.hohenheim.server.vpn;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static be.elevenways.hohenheim.server.vpn.NetbirdApi.body;
import static be.elevenways.hohenheim.server.vpn.NetbirdApi.madeId;

/**
 * THE one home of the access policies Hohenheim makes in the VPN: one per resource it leads to, from the groups named,
 * kept by the id NetBird gave it in its owner's column (the routing server's connection, a network of one's own) and
 * deleted by that id alone. One that still reads so is left as it is; any other of Hohenheim's is deleted, and only
 * what is missing is made.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class VpnPolicies {

    /** What NetBird calls a resource of a block, the kind the routing server's ranges are made as. */
    static final String SUBNET = "subnet";

    /**
     * A resource a policy leads to.
     *
     * @param type the resource's kind as NetBird names it ({@code subnet}, {@code host})
     */
    record Destination(@NonNull String resource, @NonNull String type) {
    }

    private VpnPolicies() {
    }

    /**
     * Confirms, before anything is written, that each of Hohenheim's the list left out is gone, and that each one it
     * holds reads whole.
     *
     * @param ours     the ids Hohenheim keeps
     * @param standing the policies the VPN holds, by id
     */
    static void confirm(@NonNull NetbirdApi api, @NonNull List<String> ours,
                        @NonNull Map<String, Map<?, ?>> standing) {
        api.confirmOmissions("/policies", ours, standing.keySet());
        for (String id : ours) {
            Map<?, ?> policy = standing.get(id);
            if (policy != null) NetbirdApi.requireCompletePolicy(policy);
        }
    }

    /**
     * Keeps one access policy per destination from the groups named, and none with no group named.
     *
     * @param standing the policies the VPN holds, by id; each of {@code ours} they leave out is confirmed gone
     *                 ({@link #confirm})
     * @param kept     takes the ids to store, joined by commas (null for none), as each write lands, so a round
     *                 failing half-way never leaves one of Hohenheim's unknown
     */
    static void keep(@NonNull NetbirdApi api, @NonNull Map<String, Map<?, ?>> standing, @NonNull List<String> ours,
                     @NonNull String named, @NonNull List<Destination> destinations, @NonNull List<String> sources,
                     @NonNull Consumer<@Nullable String> kept) {
        Map<String, Destination> wanted = new LinkedHashMap<>();
        if (!sources.isEmpty()) {
            destinations.forEach(each -> wanted.put(each.resource(), each));
        }
        List<String> held = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        for (String id : ours) {
            Map<?, ?> policy = standing.get(id);
            String leadsTo = policy == null ? null : leadsTo(policy, sources);
            (leadsTo != null && wanted.remove(leadsTo) != null ? held : stale).add(id);
        }
        for (String id : stale) {
            api.deleteGone("/policies/" + id);
        }
        kept.accept(joined(held));
        for (Destination each : wanted.values()) {
            Map<String, Object> rule = body("name", named, "enabled", true, "action", "accept", "bidirectional", false,
                "protocol", "all", "sources", sources,
                "destinationResource", body("id", each.resource(), "type", each.type()));
            held.add(madeId(api.post("/policies", body("name", named, "description", "Kept by Hohenheim", "enabled",
                true, "rules", List.of(rule)))));
            kept.accept(joined(held));
        }
    }

    /** Deletes every policy of {@code ours} by its id, then forgets them. */
    static void remove(@NonNull NetbirdApi api, @NonNull List<String> ours,
                       @NonNull Consumer<@Nullable String> kept) {
        for (String id : ours) {
            if (NetbirdApi.isId(id)) {
                api.deleteGone("/policies/" + id);
            }
        }
        kept.accept(null);
    }

    /** @return the resource a policy of one enabled rule from exactly these groups leads to, null when it is not so */
    private static @Nullable String leadsTo(@NonNull Map<?, ?> policy, @NonNull List<String> sources) {
        if (!Boolean.TRUE.equals(policy.get("enabled")) || !(policy.get("rules") instanceof List<?> rules)
                || rules.size() != 1 || !(rules.getFirst() instanceof Map<?, ?> rule)
                || !Boolean.TRUE.equals(rule.get("enabled"))
                || !Set.copyOf(NetbirdApi.ids(rule.get("sources"))).equals(Set.copyOf(sources))
                || !(rule.get("destinationResource") instanceof Map<?, ?> destination)
                || !(destination.get("id") instanceof String resource)) {
            return null;
        }
        return resource;
    }

    private static @Nullable String joined(@NonNull List<String> ids) {
        return ids.isEmpty() ? null : String.join(",", ids);
    }
}
