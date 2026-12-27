package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.runtime.GuestCardOutcome;
import be.elevenways.hohenheim.server.runtime.GuestCardRefused;
import be.elevenways.hohenheim.server.runtime.GuestUnreachable;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.TaskBatch;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Brings every member of a network of one's own level with the ranges the network reaches over the VPN: a route inside
 * the member through the network's way in, and for a member whose connection the network is, the server's own table
 * ({@link OwnNetworkState#routeScript}); no member restarts for it.
 *
 * AIDEV-NOTE: a round compares, it is told nothing: what a member was last given stands on its row
 * ({@link NetworkMemberModel#VPN_ROUTES}, written by every path that sets a card up), what it should have follows from
 * the network's ranges. So a change is followed whoever wrote the ranges, a controller that ended in between does it
 * at its first round, and a member that could not be given its route is tried again every round. It runs after the
 * VPN's write lock is let go (VpnWayIns.keepAll): a guest that answers slowly never keeps the VPN's writes waiting.
 * It begins with the applications whose serving release does not hold their cards yet ({@link OwnNetworks#handOver}): a
 * controller that ended between a deploy's switch and its hand-over, or a daemon that refused it, is levelled there.
 *
 * AIDEV-NOTE: a member not given its routes is no failure of the network: the others have theirs, and until it has it
 * reaches what it reached before. Its words are kept in memory ({@link #troublesOf}), found again by the first round
 * after a boot.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VpnRoutes {

    /** The ranges each network's server was last written with here, by network id. */
    private static final Map<Integer, List<String>> WRITTEN = new ConcurrentHashMap<>();

    /** Why members have no route to what their network reaches, by network id and then app id. */
    private static final Map<Integer, Map<Integer, Microcopy>> TROUBLES = new ConcurrentHashMap<>();

    /** Why applications' serving releases have no card on their networks, by app id and then network id. */
    private static final Map<Integer, Map<Integer, Microcopy>> UNPLACED = new ConcurrentHashMap<>();

    private VpnRoutes() {
    }

    /** @return per app of a network that is not on it, or was not given the way to its ranges, why; empty for none */
    public static @NonNull Map<Integer, Microcopy> troublesOf(int networkId) {
        Map<Integer, Microcopy> unrouted = TROUBLES.getOrDefault(networkId, Map.of());
        if (UNPLACED.isEmpty()) {
            return unrouted;
        }
        Map<Integer, Microcopy> troubles = new HashMap<>(unrouted);
        UNPLACED.forEach((app, networks) -> {
            Microcopy words = networks.get(networkId);
            if (words != null) {
                troubles.put(app, words);
            }
        });
        return troubles;
    }

    /** Keeps why an application's serving release has no card yet, by network id; empty when it holds every one. */
    static void handedOver(int app, @NonNull Map<Integer, Microcopy> troubles) {
        Map<Integer, Microcopy> held = troubles.isEmpty() ? UNPLACED.remove(app)
            : UNPLACED.put(app, Map.copyOf(troubles));
        Map<Integer, Microcopy> before = held == null ? Map.of() : held;
        troubles.forEach((network, words) -> {
            if (!words.equals(before.get(network))) {
                Blast.log("OWN NETWORK: the serving release of application", app, "is not on network", network, "-",
                    words);
            }
        });
    }

    /** An application's serving release was given its card on one network by a join. */
    static void placed(int app, int networkId) {
        UNPLACED.computeIfPresent(app, (ignored, networks) -> {
            Map<Integer, Microcopy> left = new HashMap<>(networks);
            left.remove(networkId);
            return left.isEmpty() ? null : Map.copyOf(left);
        });
    }

    /** Follows what every network reaches now into its server and its members. */
    public static void keep(@NonNull TaskBatch batch) {
        handOver(batch);
        Set<Integer> standing = new HashSet<>();
        for (Row network : Models.get(NetworkModel.class).find().all()) {
            int id = network.get(NetworkModel.ID);
            standing.add(id);
            List<Row> members = Models.get(NetworkMemberModel.class).findOf(id);
            boolean reaches = !NetworkModel.vpnReachRangesOf(network).isEmpty();
            if (!reaches && WRITTEN.getOrDefault(id, List.of()).isEmpty()
                    && members.stream().allMatch(member -> member.get(NetworkMemberModel.VPN_ROUTES) == null)) {
                TROUBLES.remove(id);
                continue;
            }
            Map<Integer, Microcopy> before = TROUBLES.getOrDefault(id, Map.of());
            Map<Integer, Microcopy> troubles = follow(network, members, batch);
            troubles.forEach((app, words) -> {
                if (!words.equals(before.get(app))) {
                    Blast.log("OWN NETWORK: app", app, "on network", network.get(NetworkModel.NAME),
                        "has no route to what it reaches over the VPN -", words);
                }
            });
            if (troubles.isEmpty()) {
                TROUBLES.remove(id);
            } else {
                TROUBLES.put(id, Map.copyOf(troubles));
            }
        }
        WRITTEN.keySet().retainAll(standing);
        TROUBLES.keySet().retainAll(standing);
    }

    /**
     * Hands each application's cards to the release that serves it, where another one was last known to hold them; a
     * stopped one gets them with its start.
     */
    private static void handOver(@NonNull TaskBatch batch) {
        Set<Integer> apps = new HashSet<>();
        for (Row member : Models.get(NetworkMemberModel.class).find().all()) {
            apps.add(member.get(NetworkMemberModel.INSTANCE_ID));
        }
        UNPLACED.keySet().retainAll(apps);
        ApplicationReleases.servingOfEach(apps).forEach((app, release) -> {
            if (OwnNetworks.heldBy(app, release.get(InstanceModel.ID))
                    || InstanceModel.STATUS_STOPPED.equals(release.get(InstanceModel.STATUS))) {
                return;
            }
            try {
                Map<Integer, Microcopy> troubles = OwnNetworks.handOver(app).troubles();
                if (troubles.isEmpty()) {
                    batch.succeeded();
                } else {
                    troubles.values().forEach(batch::failed);
                }
            } catch (RuntimeException failed) {
                // One application's rows that cannot be read or written keep no other from its network.
                batch.failed(GuestCardRefused.reasonOf(failed));
            }
        });
    }

    /** @return why each member that could not be given its routes was not */
    private static @NonNull Map<Integer, Microcopy> follow(@NonNull Row network, @NonNull List<Row> members,
                                                           @NonNull TaskBatch batch) {
        OwnNetworkState state = OwnNetworks.stateOf(network);
        Map<Integer, Microcopy> troubles = new HashMap<>();
        Microcopy unwritten = members.isEmpty() ? null : write(state, network, batch);
        for (Row row : members) {
            int app = row.get(NetworkMemberModel.INSTANCE_ID);
            OwnNetworkState.Member member = state.memberOf(app);
            if (member == null || UNPLACED.getOrDefault(app, Map.of()).containsKey(state.networkId())) {
                continue;
            }
            NetworkCard card = state.cardOf(member);
            String wanted = OwnNetworks.rangesOf(card);
            // Read again: an app on two networks had both its cards set up by the first of them.
            Row now = Models.get(NetworkMemberModel.class).findPair(state.networkId(), app);
            String held = now == null ? wanted : now.get(NetworkMemberModel.VPN_ROUTES);
            if (card.takesWayOut()) {
                if (held != null) {
                    OwnNetworks.routesGiven(app, List.of(card));
                }
                if (unwritten != null && !member.opensNothing()) {
                    troubles.put(app, unwritten);
                }
                continue;
            }
            Microcopy trouble = Objects.equals(held, wanted) ? null : give(app, card, batch);
            if (trouble != null) {
                troubles.put(app, trouble);
            }
        }
        return troubles;
    }

    /** Writes the server's table once per change; @return why it could not be written, null when it stands */
    private static @Nullable Microcopy write(@NonNull OwnNetworkState state, @NonNull Row network,
                                             @NonNull TaskBatch batch) {
        if (state.reaches().equals(WRITTEN.get(state.networkId()))) {
            return null;
        }
        try {
            OwnNetworks.applyWhole(state, network);
            WRITTEN.put(state.networkId(), state.reaches());
            batch.succeeded();
            return null;
        } catch (IOException | RuntimeException failed) {
            Microcopy words = notGiven(state.reaches(), failed instanceof OwnNetworks.RangesUnrouted
                ? HohenheimMicrocopy.OWN_NETWORK.of("net_routes_helper_old") : GuestCardRefused.reasonOf(failed));
            batch.failed(words);
            return words;
        }
    }

    /** Sets one app's routes; @return why it was not given what it lacks, null when it holds what it should */
    private static @Nullable Microcopy give(int app, @NonNull NetworkCard card, @NonNull TaskBatch batch) {
        if (!card.managed() && onIncus(app)) {
            return card.routes().isEmpty() ? null : OwnNetworks.routesByHandWords(card);
        }
        try {
            List<NetworkCard> cards = List.copyOf(OwnNetworks.cardsOf(app));
            GuestCardOutcome outcome = OwnNetworks.settleRoutes(app, cards);
            OwnNetworks.cardsSetUp(app, cards.stream().filter(each -> each.setUpInside() || !onIncus(app)).toList(),
                outcome);
            batch.succeeded();
            return outcome.leftAsFound().contains(card.guestName()) && !card.routes().isEmpty()
                ? OwnNetworks.routesByHandWords(card) : null;
        } catch (IOException | RuntimeException failed) {
            Microcopy words = notGiven(card.ranges(), GuestCardRefused.reasonOf(failed));
            // A machine that is off or silent is no fault of the round: it gets its routes once it answers.
            if (AsyncFailures.first(failed, GuestUnreachable.class) == null) {
                batch.failed(words);
            }
            return words;
        }
    }

    /** @return the words for a member not given its routes, or not relieved of them when there are none any more */
    private static @NonNull Microcopy notGiven(@NonNull List<String> ranges, @NonNull Microcopy reason) {
        return ranges.isEmpty() ? HohenheimMicrocopy.OWN_NETWORK.of("net_routes_not_taken").withArg("reason", reason)
            : HohenheimMicrocopy.OWN_NETWORK.of("net_routes_not_given").withArg("ranges", String.join(", ", ranges))
                .withArg("reason", reason);
    }

    /** @return whether an app is an Incus guest, whose card is set up inside it only while Hohenheim manages it */
    private static boolean onIncus(int instanceId) {
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        Row server = app == null ? null : Models.get(HostModel.class).findById(app.get(InstanceModel.HOST_ID));
        return server != null && HostModel.isIncus(server);
    }
}
