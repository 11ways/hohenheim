package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * THE one home of what the apps of a network of one's own reach over the VPN: the choices the VPN offers, the refusal
 * of a range that may not be routed from there, and the ranges and access policies kept each round.
 *
 * AIDEV-NOTE: three columns of the network, three owners. {@code vpn_reaches} is the person's: resource ids, changed by
 * a save alone (and emptied when the connection moves to another VPN, whose ids mean something else).
 * {@code vpn_reach_ranges} is the round's: only what a route leads to now, each with the VPN network holding it, so a
 * resource a list left out is asked by its own id before its route goes. {@code vpn_reach_policies} are the ids of
 * what was made. The way in's shape, its role (GatewayRole) and the members' routes all follow the ranges, never the
 * choice, so a choice the VPN no longer holds carries nothing.
 *
 * AIDEV-NOTE: a range is judged when it is chosen and again when the VPN says another one for it; a range already
 * routed is not judged every minute, as that reads the server's daemons. What cannot be read fails the network's round
 * and changes nothing: an unread server is no reason to open a route, nor to close one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VpnReaches {

    /** What the last round found of each network's chosen resources, by network id. */
    private static final Map<Integer, List<Reached>> REACHED = new ConcurrentHashMap<>();

    /** What each resource was called when the VPN last named it, by its id: what a chosen one is shown as. */
    private static final Map<String, String> NAMED = new ConcurrentHashMap<>();

    /** One of the VPN's networks a network's apps can be given: a resource with an IPv4 range. */
    public record Choice(@NonNull String id, @NonNull String name, @NonNull String network, @NonNull String range) {

        /** @return its name and its range, the range once where the name holds it */
        public @NonNull String label() {
            return labelOf(this.name, this.range);
        }
    }

    /**
     * One chosen resource as the last round found it.
     *
     * @param name    its name in the VPN, null while the VPN does not lead to it
     * @param range   the range the VPN says, null while it says none
     * @param trouble why no route leads there, null while one does
     */
    public record Reached(@NonNull String id, @Nullable String name, @Nullable String range,
                          @Nullable Microcopy trouble) {
    }

    /** Where a resource stands: the VPN network holding it, and the resource as NetBird answered it. */
    private record Found(@NonNull String network, @NonNull Map<?, ?> resource) {
    }

    /** A range routed now, and the VPN network holding its resource. */
    private record Place(@NonNull String network, @NonNull String range) {
    }

    /** The resources of the VPN's networks, each network's read once, when first asked. */
    static final class Held {

        private final NetbirdApi api;
        private final Map<String, Map<?, ?>> networks;
        private final Map<String, Map<String, Map<?, ?>>> resources = new HashMap<>();

        Held(@NonNull NetbirdApi api, @NonNull Map<String, Map<?, ?>> networks) {
            this.api = api;
            this.networks = networks;
        }

        private @NonNull Map<String, Map<?, ?>> in(@NonNull String network) {
            return this.resources.computeIfAbsent(network,
                id -> NetbirdApi.byId(this.api.getNetworkResources(id)));
        }

        /**
         * @param last the VPN network that held it last, null when no route led there
         * @return the resource where it stands, null once its absence is confirmed by its own id
         * @throws NetbirdApi.Refused when a list left out a resource that stands
         */
        private @Nullable Found find(@NonNull String id, @Nullable String last) {
            for (Map.Entry<String, Map<?, ?>> network : this.networks.entrySet()) {
                if (NetbirdApi.ids(network.getValue().get("resources")).contains(id)) {
                    Map<?, ?> resource = this.in(network.getKey()).get(id);
                    if (resource != null) {
                        return new Found(network.getKey(), resource);
                    }
                    this.api.confirmOmission("/networks/" + network.getKey() + "/resources", id,
                        this.in(network.getKey()).keySet());
                }
            }
            if (last != null) {
                this.api.requireGone("/networks", "/networks/" + last + "/resources/" + id);
            }
            return null;
        }
    }

    private VpnReaches() {
    }

    // -- what the screens and the tools read -----------------------------------------------------------------------

    /**
     * Asks the VPN what a network's apps can be given to reach: every resource with an IPv4 range that is switched on,
     * never a network of Hohenheim's own, which the save refuses. One the save would refuse for its range is listed
     * too, as judging it reads the server.
     *
     * @throws Violations while no VPN is connected, or saying why it did not answer
     */
    public static @NonNull List<Choice> choices() {
        return VpnConnections.call(VpnReaches::choicesOf);
    }

    private static @NonNull List<Choice> choicesOf(@NonNull NetbirdApi api) {
        Set<String> own = new HashSet<>();
        for (Row network : Models.get(NetworkModel.class).find().all()) {
            own.add(network.get(NetworkModel.VPN_RESOURCE));
        }
        Map<String, Map<?, ?>> networks = NetbirdApi.byId(api.getList("/networks"));
        Held held = new Held(api, networks);
        List<Choice> choices = new ArrayList<>();
        networks.forEach((id, each) -> {
            if (NetbirdApi.ids(each.get("resources")).isEmpty()) {
                return;
            }
            held.in(id).forEach((resource, answered) -> {
                String range = rangeOf(answered);
                if (range != null && !own.contains(resource)) {
                    choices.add(new Choice(resource, nameOf(answered), String.valueOf(each.get("name")), range));
                }
            });
        });
        choices.forEach(choice -> NAMED.put(choice.id(), choice.label()));
        return List.copyOf(choices);
    }

    /**
     * @return a chosen resource by the name and range the VPN last gave it; before the first round after a boot the
     *         range a network's route has, null for one no network has a route to either
     */
    public static @Nullable String namedLast(@NonNull String id) {
        String named = NAMED.get(id);
        if (named != null) {
            return named;
        }
        for (Row network : Models.get(NetworkModel.class).find().all()) {
            Place place = placesOf(network).get(id);
            if (place != null) {
                return place.range();
            }
        }
        return null;
    }

    /** @return what a network's apps reach, each by its name and range, null for a network that reaches nothing */
    public static @Nullable Microcopy reachedWords(@NonNull Row network) {
        List<Microcopy> names = new ArrayList<>();
        for (String id : NetworkModel.vpnReachesOf(network)) {
            names.add(Microcopy.literal(shownAs(network, id)));
        }
        return names.isEmpty() ? null : Microcopy.list(names, ListStyle.CONJUNCTION);
    }

    /**
     * @return for each chosen one no route leads to, its name and why, then why nothing carries the others there yet
     *         ({@link VpnWayIns#notCarriedWords}); empty while every one is reached
     */
    public static @NonNull List<Microcopy> troubleWords(@NonNull Row network) {
        if (NetworkModel.vpnReachesOf(network).isEmpty()) {
            return List.of();
        }
        List<Microcopy> troubles = new ArrayList<>();
        List<Reached> reached = reachedBy(network.get(NetworkModel.ID));
        for (Reached each : reached) {
            if (each.trouble() != null) {
                troubles.add(HohenheimMicrocopy.OWN_NETWORK.of("net_vpn_reach_trouble")
                    .withArg("name", shownAs(network, each.id())).withArg("reason", each.trouble()));
            }
        }
        if (reached.isEmpty() || troubles.size() < reached.size()) {
            Microcopy notCarried = VpnWayIns.notCarriedWords(network);
            if (notCarried != null) {
                troubles.add(notCarried);
            }
        }
        return troubles;
    }

    /** @return a chosen one's name and range; before the first round after a boot its range, else its id */
    private static @NonNull String shownAs(@NonNull Row network, @NonNull String id) {
        String named = NAMED.get(id);
        Place place = named == null ? placesOf(network).get(id) : null;
        return named != null ? named : place != null ? place.range() : id;
    }

    /** @return each chosen resource of a network as the last round found it, in order; empty while no round read it */
    public static @NonNull List<Reached> reachedBy(int networkId) {
        return REACHED.getOrDefault(networkId, List.of());
    }

    // -- the choice --------------------------------------------------------------------------------------------------

    /**
     * Judges the choice a network's write carries: each one it adds, named by its id, its name, its range or the VPN
     * network it alone stands in, must be one the VPN holds with a range that may be routed from that network's
     * server; its id is what is stored. One it only keeps or takes off asks the VPN nothing, so a choice can always be
     * made smaller.
     *
     * @return whether the choice changes
     * @throws Violations on the field, naming what may not be reached and why
     */
    static boolean judgeChoice(@NonNull Row row, @Nullable Row stored) {
        if (!row.changes(NetworkModel.VPN_REACHES, stored)) {
            return false;
        }
        List<String> asked = NetworkModel.vpnReachesOf(row);
        List<String> kept = stored == null ? List.of() : NetworkModel.vpnReachesOf(stored);
        Set<String> chosen = new LinkedHashSet<>();
        if (kept.containsAll(asked)) {
            chosen.addAll(asked);
        } else {
            Integer server = row.afterWrite(NetworkModel.SERVER_ID, stored);
            String block = row.afterWrite(NetworkModel.SUBNET, stored);
            VpnConnections.call(api -> {
                List<Choice> offered = choicesOf(api);
                for (String each : asked) {
                    if (kept.contains(each)) {
                        chosen.add(each);
                        continue;
                    }
                    Choice added = chosenBy(each, offered);
                    Microcopy trouble = kept.contains(added.id()) ? null : troubleOf(added.range(), server, block);
                    if (trouble != null) {
                        throw Violations.ofField(NetworkModel.VPN_REACHES.getName(), each, trouble);
                    }
                    chosen.add(added.id());
                }
                return null;
            });
        }
        row.set(NetworkModel.VPN_REACHES, chosen.isEmpty() ? null : String.join(",", chosen));
        return row.changes(NetworkModel.VPN_REACHES, stored);
    }

    /** @return the one of the VPN's networks a choice names, by the first of its id, name or range, and VPN network */
    private static @NonNull Choice chosenBy(@NonNull String given, @NonNull List<Choice> offered) {
        List<Predicate<Choice>> ways = List.of(each -> each.id().equals(given),
            each -> each.name().equalsIgnoreCase(given) || each.range().equals(given),
            each -> each.network().equalsIgnoreCase(given));
        List<Choice> named = List.of();
        for (Predicate<Choice> way : ways) {
            if (named.isEmpty()) {
                named = offered.stream().filter(way).toList();
            }
        }
        if (named.size() == 1) {
            return named.getFirst();
        }
        List<Choice> listed = named.isEmpty() ? offered : named;
        Microcopy words = offered.isEmpty() ? HohenheimMicrocopy.VPN.of("vpn_reach_none")
            : HohenheimMicrocopy.VPN.of(named.isEmpty() ? "vpn_reach_unknown" : "vpn_reach_ambiguous")
                .withArg("given", given).withArg("held", Microcopy.list(listed.stream()
                    .map(each -> Microcopy.literal(each.label())).toList(), ListStyle.CONJUNCTION));
        throw Violations.ofField(NetworkModel.VPN_REACHES.getName(), given, words);
    }

    /**
     * @return why a range may not be routed from a network on that server, null when it may: it reaches into a block
     *         no route may lead to (this network, loopback, the VPN's own; the whole internet does), or it overlaps a
     *         network of Hohenheim's or anything the server's machine is on itself
     * @throws Violations when what the server uses could not be read
     */
    private static @Nullable Microcopy troubleOf(@NonNull String range, @Nullable Integer serverId,
                                                 @Nullable String block) {
        for (String refused : VpnLanRoute.REFUSED_BLOCKS) {
            if (VpnLanRoute.overlaps(range, refused)) {
                return HohenheimMicrocopy.VPN.of("vpn_lan_range_refused").withArg("range", range)
                    .withArg("block", refused);
            }
        }
        Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId), "the network's server");
        NetworkSubnets.Used used;
        try {
            used = OwnNetworks.usedWithin(server, block,
                Objects.requireNonNull(AccessRuleModel.parseNetwork(range), range));
        } catch (IOException | IllegalStateException unread) {
            throw Violations.ofField(NetworkModel.VPN_REACHES.getName(), range,
                HohenheimMicrocopy.VIOLATIONS.of("network_machine_unread")
                    .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)))
                    .withArg("reason", String.valueOf(unread.getMessage())));
        }
        return used == null ? null : HohenheimMicrocopy.VPN.of("vpn_reach_overlaps").withArg("range", range)
            .withArg("what", used.what()).withArg("used", IpLiterals.cidr(used.range()));
    }

    // -- the round -----------------------------------------------------------------------------------------------------

    /**
     * Keeps a network's ranges as the VPN says them now and one access policy per range from its way in's group; with
     * nothing chosen, none of either. Under the VPN's write lock, the network's standing ids already confirmed.
     */
    static void keep(@NonNull NetbirdApi api, VpnWayIns.@NonNull Lists lists, @NonNull Held held,
                     @NonNull Row network, @NonNull String group, @NonNull String named) {
        Map<String, Place> before = placesOf(network);
        Map<String, Place> places = new LinkedHashMap<>();
        List<VpnPolicies.Destination> destinations = new ArrayList<>();
        List<Reached> reached = new ArrayList<>();
        for (String id : NetworkModel.vpnReachesOf(network)) {
            Place last = before.get(id);
            Found found = held.find(id, last == null ? null : last.network());
            String range = found == null ? null : rangeOf(found.resource());
            if (range == null) {
                reached.add(new Reached(id, found == null ? null : nameOf(found.resource()), null,
                    HohenheimMicrocopy.VPN.of("vpn_reach_gone")));
                continue;
            }
            Microcopy trouble = last != null && last.range().equals(range) ? null
                : troubleOf(range, network.get(NetworkModel.SERVER_ID), network.get(NetworkModel.SUBNET));
            reached.add(new Reached(id, nameOf(found.resource()), range, trouble));
            NAMED.put(id, labelOf(nameOf(found.resource()), range));
            if (trouble == null) {
                places.put(id, new Place(found.network(), range));
                destinations.add(new VpnPolicies.Destination(id, found.resource().get("type") instanceof String type
                    ? type : VpnPolicies.SUBNET));
            }
        }
        VpnPolicies.keep(api, NetbirdApi.byId(lists.policies()), policiesOf(network), named + " reaches the VPN",
            destinations, List.of(group), ids -> VpnWayIns.keep(network, NetworkModel.VPN_REACH_POLICIES, ids));
        keepRanges(network, places);
        REACHED.put(network.get(NetworkModel.ID), List.copyOf(reached));
    }

    /** Deletes the policies made for a network by their ids, and leaves it no range. */
    static void close(@NonNull NetbirdApi api, @NonNull Row network) {
        VpnPolicies.remove(api, policiesOf(network),
            ids -> VpnWayIns.keep(network, NetworkModel.VPN_REACH_POLICIES, ids));
        forgetRanges(network);
    }

    /**
     * Takes the ranges of what is no longer chosen, whatever the VPN answers: as its save writes the network to its
     * machine, and in each round, so its members' routes go in the same one; the access policy waits for the VPN,
     * kept by its id.
     */
    public static void dropUnchosen(@NonNull Row network) {
        Map<String, Place> places = placesOf(network);
        if (places.keySet().retainAll(NetworkModel.vpnReachesOf(network))) {
            keepRanges(network, places);
        }
    }

    /** Leaves a network no range and nothing known of its choice; the choice itself stays. */
    static void forgetRanges(@NonNull Row network) {
        keepRanges(network, Map.of());
        REACHED.remove((Integer) network.get(NetworkModel.ID));
    }

    /**
     * THE one write of a network's ranges: every change of what its members are routed to passes here. The members
     * themselves follow by comparison once the VPN's write lock is let go (VpnRoutes), never from here.
     */
    private static void keepRanges(@NonNull Row network, @NonNull Map<String, Place> places) {
        VpnWayIns.keep(network, NetworkModel.VPN_REACH_RANGES, places.isEmpty() ? null
            : String.join(",", places.entrySet().stream().map(each -> each.getValue().network() + "/" + each.getKey()
                + "=" + each.getValue().range()).toList()));
    }

    /** @return the ids of the policies made for a network */
    static @NonNull List<String> policiesOf(@NonNull Row network) {
        return LocalNetworkModel.listOf(network.get(NetworkModel.VPN_REACH_POLICIES));
    }

    // -- helpers -------------------------------------------------------------------------------------------------------

    /** @return where a route leads now, by resource id, as {@link NetworkModel#VPN_REACH_RANGES} holds it */
    private static @NonNull Map<String, Place> placesOf(@NonNull Row network) {
        Map<String, Place> places = new LinkedHashMap<>();
        for (String each : LocalNetworkModel.listOf(network.get(NetworkModel.VPN_REACH_RANGES))) {
            int slash = each.indexOf('/');
            int equals = each.indexOf('=');
            places.put(each.substring(slash + 1, equals), new Place(each.substring(0, slash),
                each.substring(equals + 1)));
        }
        return places;
    }

    /** @return the IPv4 range of a resource that is switched on, as {@code address/prefix}; null for a name or IPv6 */
    private static @Nullable String rangeOf(@NonNull Map<?, ?> resource) {
        if (Boolean.FALSE.equals(resource.get("enabled"))) {
            return null;
        }
        IpRanges.Range range = AccessRuleModel.parseNetwork(String.valueOf(resource.get("address")));
        return range == null || range.network().length != 4 ? null : IpLiterals.cidr(range);
    }

    private static @NonNull String labelOf(@NonNull String name, @NonNull String range) {
        return name.contains(range) ? name : name + " (" + range + ")";
    }

    private static @NonNull String nameOf(@NonNull Map<?, ?> resource) {
        return resource.get("name") instanceof String name && !name.isBlank() ? name
            : String.valueOf(resource.get("address"));
    }
}
