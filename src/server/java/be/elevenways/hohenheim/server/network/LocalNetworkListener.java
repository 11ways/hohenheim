package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.dns.DnsAudience;
import be.elevenways.hohenheim.server.dns.DnsForwarder;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastLog;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;

/**
 * Hohenheim answering names on the local networks of this machine whose names are switched on: on the server's own
 * address there, UDP and TCP, on the DNS port ({@link HohenheimSettings.Dns#PORT}), to senders of the network's range
 * alone; and the names of the apps on it written into the private zone while it does.
 *
 * AIDEV-NOTE: where the public listener holds every address on that port, the network's address cannot be bound a
 * second time (measured on Daystrom 2026-12-06 for the VPN address): the network rides that one socket as a side of its
 * audience ({@link DnsAudience}); elsewhere a listener of its own binds the network's address alone. With nothing
 * switched on there is no listener, no side and no row: a deploy changes nothing by itself. The sender check is the
 * only gate on who asks until the host has an input firewall.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LocalNetworkListener {

    /** The listeners of their own, by local network id. */
    private static final Map<Integer, DnsServer> OWN = new HashMap<>();
    /** The address each listener of its own is bound to, by local network id. */
    private static final Map<Integer, String> BOUND = new HashMap<>();
    /** Why a network's listener does not listen, in the listener-down words, by local network id. */
    private static final Map<Integer, Microcopy> FAILED = new HashMap<>();
    /** What each network answered by the last follow, by local network id. */
    private static volatile Map<Integer, LocalNetworkAnswers> answering = Map.of();
    /** One forwarder per list of name servers, so a follow keeps what their cache holds. */
    private static final Map<List<InetSocketAddress>, DnsForwarder> FORWARDERS = new HashMap<>();
    private static @Nullable DnsServer sharing;
    private static volatile Duration timeoutPerServer = DnsForwarder.TIMEOUT_PER_SERVER;
    private static volatile int resolverPort = 53;

    /** The most forwards of every local network that may wait on a name server at once; past it, SERVFAIL at once. */
    public static final int FORWARDS_IN_FLIGHT = 64;
    private static volatile Semaphore inFlight = new Semaphore(FORWARDS_IN_FLIGHT);

    /** How long a refused bind waits before the next try, doubling up to an hour. */
    static final Backoff BIND_BACKOFF = Backoff.exponential(Duration.ofMinutes(1), 2, Duration.ofHours(1));
    /** The failed binds of each network since its last bind, and when the next may run. */
    private static final Map<Integer, Backoff.Attempts> BIND_ATTEMPTS = new HashMap<>();
    private static final Map<Integer, Instant> BIND_NEXT = new HashMap<>();

    private LocalNetworkListener() {
    }

    /**
     * Answers on every local network of this machine whose names are on and whose address is read, and nowhere else;
     * writes the names of their apps into the private zone and takes them out of every other network's.
     */
    public static synchronized void follow() {
        List<Row> networks = Models.get(LocalNetworkModel.class).find().all();
        Map<Integer, Row> servers = new HashMap<>();
        List<Integer> serverIds = new ArrayList<>();
        networks.forEach(network -> serverIds.add(network.get(LocalNetworkModel.SERVER_ID)));
        if (!serverIds.isEmpty()) {
            for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(serverIds)).all()) {
                servers.put(server.get(HostModel.ID), server);
            }
        }
        Map<Integer, LocalNetworkAnswers> now = new LinkedHashMap<>();
        Map<Integer, DnsAudience.Side> sides = new LinkedHashMap<>();
        for (Row network : networks) {
            Row server = servers.get((Integer) network.get(LocalNetworkModel.SERVER_ID));
            IpRanges.Range range = NetworkSubnets.rangeOf(network.get(LocalNetworkModel.RANGE));
            if (!Boolean.TRUE.equals(network.get(LocalNetworkModel.NAMES_ON)) || server == null
                    || !LocalNetworks.onLocalMachine(server) || range == null
                    || network.get(LocalNetworkModel.ADDRESS) == null) {
                continue;
            }
            int id = network.get(LocalNetworkModel.ID);
            LocalNetworkNames.Read read = LocalNetworkNames.read(network, true);
            try {
                publishApps(id, read);
            } catch (RuntimeException unwritten) {
                BlastLog.distinctProblem("local-network-apps-" + id, Duration.ofHours(1).toMillis(), new Object[] {
                    "LOCAL NETWORK: the apps' names of local network", id, "could not be written:",
                    unwritten.getMessage()});
            }
            LocalNetworkAnswers answers = new LocalNetworkAnswers(read, forwarderFor(network),
                String.valueOf((Object) server.get(HostModel.NAME)));
            now.put(id, answers);
            sides.put(id, new DnsAudience.Side(range, answers));
        }
        List<DnsAudience.Side> resolverSides = resolverSides(networks, now);
        removeApps(now.keySet());
        answering = Map.copyOf(now);
        listen(networks, sides, resolverSides);
    }

    /**
     * @return a side per name server a network names, answering it without passing anything on: two servers naming
     *         each other would otherwise pass one name between them for ever; first in the audience, as the first
     *         matching side answers
     */
    private static @NonNull List<DnsAudience.Side> resolverSides(@NonNull List<Row> networks,
                                                                 @NonNull Map<Integer, LocalNetworkAnswers> answering) {
        List<DnsAudience.Side> sides = new ArrayList<>();
        for (Row network : networks) {
            LocalNetworkAnswers answers = answering.get((Integer) network.get(LocalNetworkModel.ID));
            if (answers == null) {
                continue;
            }
            IpRanges.Range range = NetworkSubnets.rangeOf(network.get(LocalNetworkModel.RANGE));
            for (String resolver : LocalNetworkModel.resolversOf(network)) {
                byte[] parsed = IpRanges.parseLiteral(resolver);
                // Only a name server of the network itself: one outside it asks as the world does, never this view.
                IpRanges.Range alone = parsed == null || range == null || !range.matches(parsed) ? null
                    : NetworkSubnets.rangeOf(IpRanges.format(parsed) + (parsed.length == 4 ? "/32" : "/128"));
                if (alone != null) {
                    sides.add(new DnsAudience.Side(alone, answers.unforwarded()));
                }
            }
        }
        return sides;
    }

    /** Binds or rides what each network needs, and stops every listener no network needs any more. */
    private static void listen(@NonNull List<Row> networks, @NonNull Map<Integer, DnsAudience.Side> sides,
                               @NonNull List<DnsAudience.Side> resolverSides) {
        int port = port();
        DnsServer world = ServerMain.getDnsServer();
        boolean ride = world != null && world.holdsEveryAddress() && world.getUdpPort() == port;
        if (sharing != null && sharing != world) {
            sharing.answerSides(List.of());
            sharing = null;
        }
        if (ride) {
            world.answerSides(withResolvers(resolverSides, sides.values()));
            sharing = world;
        } else if (world != null) {
            world.answerSides(List.of());
            sharing = null;
        }
        Set<Integer> wanted = ride ? Set.of() : new HashSet<>(sides.keySet());
        for (Integer id : new ArrayList<>(OWN.keySet())) {
            if (!wanted.contains(id)) {
                OWN.remove(id).stop();
                BOUND.remove(id);
            }
        }
        FAILED.keySet().retainAll(wanted);
        BIND_ATTEMPTS.keySet().retainAll(wanted);
        BIND_NEXT.keySet().retainAll(wanted);
        for (Row network : networks) {
            Integer id = network.get(LocalNetworkModel.ID);
            if (!wanted.contains(id)) {
                continue;
            }
            String address = network.get(LocalNetworkModel.ADDRESS);
            DnsServer own = OWN.get(id);
            List<DnsAudience.Side> audience = withResolvers(resolverSides, List.of(sides.get(id)));
            if (own != null && own.isRunning() && address.equals(BOUND.get(id))) {
                own.answerSides(audience);
                continue;
            }
            Instant next = BIND_NEXT.get(id);
            if (next != null && Now.instant().isBefore(next) && address.equals(BOUND.get(id))) {
                continue;
            }
            if (own != null) {
                own.stop();
            }
            DnsServer listener = DnsServer.answering(audience);
            BOUND.put(id, address);
            Microcopy refused = listener.startQuietlyAt(address, port, HohenheimSettings.Dns.PORT);
            if (refused == null) {
                OWN.put(id, listener);
                if (FAILED.remove(id) != null) {
                    Blast.log("LOCAL NETWORK: names are answered again on", address + ":" + port);
                }
                BIND_ATTEMPTS.remove(id);
                BIND_NEXT.remove(id);
            } else {
                OWN.remove(id);
                // One line when the bind starts failing, none while it keeps failing; the retries back off.
                if (FAILED.put(id, refused) == null) {
                    Blast.log("LOCAL NETWORK: nothing could listen on", address + ":" + port, "-",
                        listener.getStartupDetail());
                }
                Duration wait = BIND_ATTEMPTS.computeIfAbsent(id, ignored -> BIND_BACKOFF.attempts()).next(null);
                BIND_NEXT.put(id, Now.instant().plus(wait));
            }
        }
    }

    /** @return the network sides with each name server's own side before them */
    private static @NonNull List<DnsAudience.Side> withResolvers(@NonNull List<DnsAudience.Side> resolverSides,
                                                                 @NonNull Collection<DnsAudience.Side> sides) {
        List<DnsAudience.Side> all = new ArrayList<>(resolverSides);
        all.addAll(sides);
        return List.copyOf(all);
    }

    /** @return whether it answers on any network or holds any listener, side or failure: false means idle */
    public static synchronized boolean holdsAny() {
        return !answering.isEmpty() || !OWN.isEmpty() || !FAILED.isEmpty() || sharing != null;
    }

    /** Stops every listener and side it holds; idempotent. */
    public static synchronized void stop() {
        for (DnsServer own : OWN.values()) {
            own.stop();
        }
        OWN.clear();
        BOUND.clear();
        FAILED.clear();
        BIND_ATTEMPTS.clear();
        BIND_NEXT.clear();
        if (sharing != null) {
            sharing.answerSides(List.of());
            sharing = null;
        }
        answering = Map.of();
    }

    /** @return the port every local network is answered on: the DNS port */
    public static int port() {
        Integer port = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.PORT);
        return port != null ? port : 53;
    }

    /** @return the port a local network's own listener holds now, -1 when it holds none */
    public static synchronized int boundPort(int localNetworkId) {
        DnsServer own = OWN.get(localNetworkId);
        return own != null && own.isRunning() ? own.getUdpPort() : -1;
    }

    /** @return why a network's listener does not listen, null while it listens or is not asked to */
    public static synchronized @Nullable Microcopy failureOf(int localNetworkId) {
        return FAILED.get(localNetworkId);
    }

    /** @return what every network answering names now answers, by local network id */
    public static @NonNull Map<Integer, LocalNetworkAnswers> answering() {
        return answering;
    }

    /**
     * What a public record's name answers on a local network of this machine answering names now, for the one quiet
     * line under it (board FO162 screen 3).
     *
     * @param localNetworkId the network it answers differently on
     * @param server         the name of that network's server
     * @param address        what it answers there
     */
    public record Inside(int localNetworkId, @NonNull String server, @NonNull String address) {
    }

    /** @return where a whole name answers differently inside, null where it answers alike everywhere */
    public static @Nullable Inside insideAnswerOf(@NonNull String fqdn) {
        Map<Integer, LocalNetworkAnswers> now = answering;
        if (now.isEmpty()) {
            return null;
        }
        String name = DnsNames.canonicalName(fqdn);
        for (Map.Entry<Integer, LocalNetworkAnswers> network : now.entrySet()) {
            LocalNetworkNames.Answered answered = network.getValue().read().answered(name);
            if (answered != null) {
                return new Inside(network.getKey(), network.getValue().server(), answered.address());
            }
        }
        return null;
    }

    /**
     * For tests: how long one name server may take before the next is asked, the port every one is asked on, and the
     * forwards that may wait at once ({@link #FORWARDS_IN_FLIGHT} in production).
     */
    public static synchronized void setForwarding(@NonNull Duration timeout, int port, int forwardsInFlight) {
        timeoutPerServer = timeout;
        resolverPort = port;
        inFlight = new Semaphore(forwardsInFlight);
        FORWARDERS.clear();
    }

    /** @return the port every name server of a local network is asked on (53 in production) */
    static int resolverPort() {
        return resolverPort;
    }

    /** @return how long one name server of a local network may take to answer */
    static @NonNull Duration timeoutPerServer() {
        return timeoutPerServer;
    }

    /** @return the forwarder of the network's name servers, the one already made for that list when there is one */
    private static @NonNull DnsForwarder forwarderFor(@NonNull Row network) {
        List<InetSocketAddress> servers = new ArrayList<>();
        for (String resolver : LocalNetworkModel.resolversOf(network)) {
            InetSocketAddress server = LocalNetworks.resolverAddress(resolver, resolverPort);
            if (server != null) {
                servers.add(server);
            }
        }
        return FORWARDERS.computeIfAbsent(List.copyOf(servers),
            list -> new DnsForwarder(list, timeoutPerServer, inFlight));
    }

    /** Keeps the network's app rows of the private zone to exactly its apps whose address is known. */
    private static void publishApps(int id, LocalNetworkNames.@NonNull Read read) {
        String ending = PrivateNames.ending();
        Map<String, String> wanted = new LinkedHashMap<>();
        for (LocalNetworkNames.Answered name : read.names()) {
            if (name instanceof LocalNetworkNames.AppName app && !app.address().isEmpty()
                    && IpRanges.parseLiteral(app.address()) instanceof byte[] four && four.length == 4) {
                String relative = DnsNames.relative(ending, app.name());
                if (relative != null) {
                    wanted.put(relative, app.address());
                }
            }
        }
        List<Row> owned = owned(Set.of(id));
        if (wanted.isEmpty() && owned.isEmpty()) {
            return;
        }
        int zoneId = OwnNetworks.insideZone(ending).get(DnsZoneModel.ID);
        GeneratedDnsRecords.keepAddresses(attributionOf(id), zoneId, wanted, owned,
            "the names of the apps on local network " + id);
    }

    /** Takes the app rows out of the private zone of every local network not answering names now. */
    private static void removeApps(@NonNull Set<Integer> answeringIds) {
        List<Row> gone = new ArrayList<>();
        for (Row row : owned(null)) {
            if (!answeringIds.contains((Integer) row.get(DnsRecordModel.GENERATED_FOR_ID))) {
                gone.add(row);
            }
        }
        GeneratedDnsRecords.removeAll(gone);
    }

    /** @param ids the local networks whose rows are read, null for every one */
    private static @NonNull List<Row> owned(@Nullable Set<Integer> ids) {
        var query = Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.GENERATED_BY.eq(GeneratedDnsRecords.SOURCE_LOCAL_NETWORK))
            .where(DnsRecordModel.GENERATED_FOR_MODEL.eq(LocalNetworkModel.MODEL_ID.toString()));
        return ids == null ? query.all() : query.where(DnsRecordModel.GENERATED_FOR_ID.in(List.copyOf(ids))).all();
    }

    private static GeneratedDnsRecords.@NonNull Attribution attributionOf(int id) {
        return new GeneratedDnsRecords.Attribution(GeneratedDnsRecords.SOURCE_LOCAL_NETWORK,
            LocalNetworkModel.MODEL_ID.toString(), id);
    }
}
