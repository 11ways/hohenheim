package be.elevenways.hohenheim.server.network;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.net.IpLiterals;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.zenit.common.task.TaskBatch;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.DuplicateKeyException;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * THE rules of a server's local network and the names added to it: one row stands while its server has a
 * {@code lan_parent}, its range and address are read from the server through the one reader
 * ({@link NetworkSubnets#readLocalNetwork}) and kept on it, names are switched on only on this machine with name
 * servers to ask that are none of the server's own, and an added name is a DNS name answered with an address,
 * never a name Hohenheim answers there itself.
 *
 * AIDEV-NOTE: every write lane (the page's dialogs, the tools, a direct save) passes the model's hooks here; a change
 * makes the listener follow once the write committed ({@link LocalNetworkListener#follow}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LocalNetworks {

    /** One DNS label, as a name typed without a dot is. */
    static final Pattern LABEL = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$");

    private static volatile boolean installed;

    /** The attribute a save switching names off carries to its after-save, the network as it was. */
    private static final String SWITCHED_OFF = "hohenheim.local-network.switched-off";

    private LocalNetworks() {
    }

    /** Installs the rules on the write pipelines; idempotent. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        HostModel.SCHEMA.addAfterSaveHook(context -> {
            Row server = context.getRow();
            if (server != null && server.get(HostModel.ID) != null) {
                keepRowOf(server);
            }
        });
        LocalNetworkModel.SCHEMA.addBeforeValidateHook(LocalNetworks::beforeNetworkWrite);
        LocalNetworkModel.SCHEMA.addAfterSaveHook(context -> {
            // Names switched off: the guests an operator set to ask this server are said, nothing is refused.
            if (context.getAttribute(SWITCHED_OFF) instanceof Row was) {
                GuestNameServers.tellStillAsking(was);
            }
            followAfterCommit();
        });
        // The network going (its server's lan_parent cleared): the same guests are said.
        LocalNetworkModel.SCHEMA.addBeforeRemoveHook(context -> context.eachDoomedRow(
            GuestNameServers::tellStillAsking));
        NetworkNameModel.SCHEMA.addBeforeValidateHook(LocalNetworks::beforeNameWrite);
        NetworkNameModel.SCHEMA.addAfterSaveHook(context -> {
            // A name added to a network of one's own is OwnNetworkNames' to follow.
            if (context.getRow() == null || context.getRow().get(NetworkNameModel.LOCAL_NETWORK_ID) != null) {
                followAfterCommit();
            }
        });
        NetworkNameModel.SCHEMA.addAfterRemoveHook(context -> followAfterCommit());
    }

    /** How long a stored read of a network stands: older, its page reads again; a write of unchanged facts waits. */
    public static final Duration READ_STANDS = Duration.ofHours(1);

    /** How long a refused read waits before the next try, doubling up to an hour. */
    static final Backoff READ_BACKOFF = Backoff.exponential(Duration.ofMinutes(1), 2, Duration.ofHours(1));

    /** Each network's failed reads since its last answer, when the next may run, and why the last one failed. */
    private static final Map<Integer, Backoff.Attempts> READ_ATTEMPTS = new ConcurrentHashMap<>();
    private static final Map<Integer, Instant> READ_NEXT = new ConcurrentHashMap<>();
    private static final Map<Integer, Microcopy> READ_FAILED = new ConcurrentHashMap<>();

    /**
     * The keep every minute: every server with a {@code lan_parent} has its local network and no other server has one;
     * a network answering names on this machine is followed (read, written only when a fact changed); the listener
     * follows while anything answers or is held. A network whose machine's screen draws its address (ServerScreens,
     * ScreenShows#readsLocalNetwork) is read once its stored read is older than {@link #READ_STANDS}.
     *
     * AIDEV-NOTE: any other network with names off is inert by the clock: no host command, no write, no log line. Its
     * page reads it on demand ({@link #readOnDemand}).
     */
    public static @NonNull TaskBatch keep() {
        TaskBatch batch = new TaskBatch();
        LocalNetworkModel networks = Models.get(LocalNetworkModel.class);
        Map<Integer, Row> byServer = new HashMap<>();
        for (Row network : networks.find().all()) {
            byServer.put(network.get(LocalNetworkModel.SERVER_ID), network);
        }
        boolean anyOn = false;
        List<Row> servers = Models.get(HostModel.class).find().all();
        for (Row server : servers) {
            Row network = byServer.remove((Integer) server.get(HostModel.ID));
            String parent = server.get(HostModel.LAN_PARENT);
            if (parent == null || parent.isBlank()) {
                if (network != null) {
                    networks.delete(network);
                }
                continue;
            }
            if (network == null) {
                network = keepRowOf(server);
            }
            if (network == null) continue;
            boolean answering = Boolean.TRUE.equals(network.get(LocalNetworkModel.NAMES_ON)) && onLocalMachine(server);
            anyOn |= answering;
            int id = network.get(LocalNetworkModel.ID);
            if (answering ? due(id) : ServerScreens.chosen(server, servers).shows().readsLocalNetwork()
                    && needsRead(network, READ_STANDS)) {
                if (read(network, server)) {
                    batch.succeeded();
                } else {
                    batch.failed(unreadable(server));
                }
            }
        }
        if (anyOn || LocalNetworkListener.holdsAny()) {
            LocalNetworkListener.follow();
        }
        return batch;
    }

    /**
     * Reads a network for its page or its dialog when the stored read is absent or older than {@code freshFor}, as
     * the backoff of a refused read allows; a failure is kept for the page ({@link #readFailureOf}).
     *
     * AIDEV-NOTE: the one write a view of the page makes: the network's range, address and gateway, past the hooks
     * ({@link #read}), at most once per {@code freshFor}; the page and its guests' column are judged by them. Its
     * host read has its own timeout, outside the bound of the guests' reads (GuestNameServers#VIEW_READS_WITHIN).
     *
     * @return the network as stored after it
     */
    public static @NonNull Row readOnDemand(@NonNull Row network, @NonNull Duration freshFor) {
        Integer id = network.get(LocalNetworkModel.ID);
        if (!needsRead(network, freshFor)) {
            return network;
        }
        Row server = Models.get(HostModel.class).findById(network.get(LocalNetworkModel.SERVER_ID));
        if (server == null || !read(network, server)) {
            return network;
        }
        return Objects.requireNonNullElse(Models.get(LocalNetworkModel.class).findById(id), network);
    }

    /** @return why the last read of the network failed, null after an answer or before any read */
    public static @Nullable Microcopy readFailureOf(int localNetworkId) {
        return READ_FAILED.get(localNetworkId);
    }

    private static boolean needsRead(@NonNull Row network, @NonNull Duration freshFor) {
        Instant read = network.get(LocalNetworkModel.READ_AT);
        return (read == null || read.isBefore(Now.instant().minus(freshFor))) && due(network.get(LocalNetworkModel.ID));
    }

    private static boolean due(int localNetworkId) {
        Instant next = READ_NEXT.get(localNetworkId);
        return next == null || !Now.instant().isBefore(next);
    }

    private static @NonNull Microcopy unreadable(@NonNull Row server) {
        return HohenheimMicrocopy.LOCAL_NETWORK.of("ln_read_failed")
            .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)));
    }

    /**
     * Reads the server's local network through its {@code lan_parent} and writes what it answered on the row when a
     * fact changed (the time alone at most every {@link #READ_STANDS}); a silent host leaves the last read standing,
     * said in the log once when it falls silent and once when it answers again.
     *
     * @return whether the host answered
     */
    public static boolean read(@NonNull Row network, @NonNull Row server) {
        String parent = server.get(HostModel.LAN_PARENT);
        int id = network.get(LocalNetworkModel.ID);
        if (parent == null || parent.isBlank()) {
            return false;
        }
        NetworkSubnets.LocalNetworkRead read;
        try {
            read = NetworkSubnets.readLocalNetwork(OwnNetworkMachine.of(server).shell(), parent.trim());
        } catch (IOException | RuntimeException silent) {
            Microcopy failure = unreadable(server);
            if (READ_FAILED.put(id, failure) == null) {
                Blast.log("LOCAL NETWORK: the network of", server.get(HostModel.NAME), "could not be read:",
                    silent.getMessage());
            }
            Duration wait = READ_ATTEMPTS.computeIfAbsent(id, ignored -> READ_BACKOFF.attempts()).next(null);
            READ_NEXT.put(id, Now.instant().plus(wait));
            return false;
        }
        if (READ_FAILED.remove(id) != null) {
            Blast.log("LOCAL NETWORK: the network of", server.get(HostModel.NAME), "is read again");
        }
        READ_ATTEMPTS.remove(id);
        READ_NEXT.remove(id);
        Instant at = network.get(LocalNetworkModel.READ_AT);
        boolean changed = !Objects.equals(read.range(), network.get(LocalNetworkModel.RANGE))
            || !Objects.equals(read.address(), network.get(LocalNetworkModel.ADDRESS))
            || !Objects.equals(read.gateway(), network.get(LocalNetworkModel.GATEWAY));
        if (!changed && at != null && !at.isBefore(Now.instant().minus(READ_STANDS))) {
            return true;
        }
        // The read is no one's change: written past the hooks, so it files no history and moves nothing by itself.
        Models.get(LocalNetworkModel.class).find().where(LocalNetworkModel.ID.eq(id))
            .assign(LocalNetworkModel.RANGE, read.range())
            .assign(LocalNetworkModel.ADDRESS, read.address())
            .assign(LocalNetworkModel.GATEWAY, read.gateway())
            .assign(LocalNetworkModel.READ_AT, Now.instant())
            .updateAll();
        return true;
    }

    /** @return the server's local network, made when it has a {@code lan_parent} and none; removed when it has none */
    static @Nullable Row keepRowOf(@NonNull Row server) {
        LocalNetworkModel networks = Models.get(LocalNetworkModel.class);
        Row network = networks.findOfServer(server.get(HostModel.ID));
        String parent = server.get(HostModel.LAN_PARENT);
        if (parent == null || parent.isBlank()) {
            if (network != null) {
                networks.delete(network);
            }
            return null;
        }
        if (network != null) {
            return network;
        }
        network = networks.createEmptyRow();
        network.set(LocalNetworkModel.SERVER_ID, server.get(HostModel.ID));
        network.set(LocalNetworkModel.NAMES_ON, false);
        networks.save(network);
        return network;
    }

    /**
     * THE local network of a machine: the one a server's own {@code lan_parent} joins, else the one another record of
     * its machine holds (the first by id), so a Docker row serves to the network its machine's Incus row holds.
     *
     * AIDEV-NOTE: only an Incus row takes a {@code lan_parent} (SpecFeature), so on a machine of two rows the network
     * is the Incus row's; a fact of the machine, never typed twice.
     *
     * @param records every record of one machine (ServerMachines#recordsOf), the asking server first
     * @return its row, null when no record of the machine has one
     */
    public static @Nullable Row ofMachine(@NonNull List<Row> records) {
        List<Integer> ids = new ArrayList<>();
        records.forEach(record -> ids.add(record.get(HostModel.ID)));
        if (ids.isEmpty()) {
            return null;
        }
        Map<Integer, Row> byServer = new HashMap<>();
        for (Row network : Models.get(LocalNetworkModel.class).find().noCache()
                .where(LocalNetworkModel.SERVER_ID.in(ids)).all()) {
            byServer.put(network.get(LocalNetworkModel.SERVER_ID), network);
        }
        for (Integer id : ids) {
            Row network = byServer.get(id);
            if (network != null) {
                return network;
            }
        }
        return null;
    }

    /** @return whether the server runs on the machine this process runs on, where its listener can bind */
    public static boolean onLocalMachine(@NonNull Row server) {
        return OwnNetworkMachine.LOCAL.equals(OwnNetworkMachine.keyOf(server));
    }

    /** @return the name server a list entry names, on that port; null for one that is no address */
    static @Nullable InetSocketAddress resolverAddress(@NonNull String resolver, int port) {
        byte[] parsed = IpRanges.parseLiteral(resolver.trim());
        if (parsed == null) {
            return null;
        }
        try {
            return new InetSocketAddress(InetAddress.getByAddress(parsed), port);
        } catch (IOException unreadable) {
            return null;
        }
    }

    /** @return "the local network of Kumulus" for each local network these private-zone rows were written for */
    static @NonNull Map<Integer, Microcopy> namesOf(@NonNull List<Row> records) {
        Set<Integer> ids = new HashSet<>();
        for (Row record : records) {
            if (GeneratedDnsRecords.SOURCE_LOCAL_NETWORK.equals(record.get(DnsRecordModel.GENERATED_BY))
                    && record.get(DnsRecordModel.GENERATED_FOR_ID) instanceof Integer id) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<Row> networks = Models.get(LocalNetworkModel.class).find()
            .where(LocalNetworkModel.ID.in(List.copyOf(ids))).all();
        return wordsOf(networks);
    }

    /** @return "the local network of Kumulus" for each of these local networks by id, their servers read at once */
    public static @NonNull Map<Integer, Microcopy> wordsOf(@NonNull List<Row> networks) {
        List<Integer> serverIds = new ArrayList<>();
        networks.forEach(network -> serverIds.add(network.get(LocalNetworkModel.SERVER_ID)));
        Map<Integer, String> servers = new HashMap<>();
        if (!serverIds.isEmpty()) {
            for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(serverIds)).all()) {
                servers.put(server.get(HostModel.ID), String.valueOf((Object) server.get(HostModel.NAME)));
            }
        }
        Map<Integer, Microcopy> words = new HashMap<>();
        for (Row network : networks) {
            words.put(network.get(LocalNetworkModel.ID), HohenheimMicrocopy.LOCAL_NETWORK.of("ln_network_of")
                .withArg("server", servers.getOrDefault((Integer) network.get(LocalNetworkModel.SERVER_ID), "")));
        }
        return words;
    }

    /** Lets the listener follow once the write committed, at once outside a transaction. */
    private static void followAfterCommit() {
        Datasource datasource = Models.get(LocalNetworkModel.class).getResolvedDatasource();
        if (datasource.hasActiveTransaction()) {
            datasource.afterCommit(LocalNetworkListener::follow);
        } else {
            LocalNetworkListener.follow();
        }
    }

    private static void beforeNetworkWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        Row stored = StoredRows.of(Models.get(LocalNetworkModel.class), row);
        if (stored != null && row.changes(LocalNetworkModel.SERVER_ID, stored)) {
            throw Violations.ofField(LocalNetworkModel.SERVER_ID.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("local_network_fixed"));
        }
        if (stored != null && Boolean.TRUE.equals(stored.get(LocalNetworkModel.NAMES_ON))
                && !Boolean.TRUE.equals(row.afterWrite(LocalNetworkModel.NAMES_ON, stored))) {
            context.setAttribute(SWITCHED_OFF, stored);
        }
        Integer serverId = row.afterWrite(LocalNetworkModel.SERVER_ID, stored);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        if (server == null) {
            throw Violations.ofField(LocalNetworkModel.SERVER_ID.getName(), serverId,
                HohenheimMicrocopy.VIOLATIONS.of("local_network_no_server"));
        }
        String resolvers = row.afterWrite(LocalNetworkModel.RESOLVERS, stored);
        List<String> listed = LocalNetworkModel.listOf(resolvers);
        // AIDEV-NOTE: a list is judged when it is written or names go on, never on a switch-off: an operator may always
        // stop answering, even where the stored list has since become a loop (the machine took a resolver's address).
        boolean judged = stored == null || row.changes(LocalNetworkModel.RESOLVERS, stored)
            || Boolean.TRUE.equals(row.afterWrite(LocalNetworkModel.NAMES_ON, stored));
        Set<String> own = judged ? ownAddresses(row.afterWrite(LocalNetworkModel.ADDRESS, stored), server) : Set.of();
        for (String resolver : judged ? listed : List.<String>of()) {
            byte[] parsed = resolverAddress(LocalNetworkModel.RESOLVERS.getName(), resolvers, resolver);
            if (asksItself(parsed) || own.contains(IpRanges.format(parsed))) {
                throw Violations.ofField(LocalNetworkModel.RESOLVERS.getName(), resolvers,
                    HohenheimMicrocopy.VIOLATIONS.of("local_network_resolver_loop").withArg("resolver", resolver)
                        .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))));
            }
        }
        row.set(LocalNetworkModel.RESOLVERS, listed.isEmpty() ? null : String.join(", ", listed));
        if (!Boolean.TRUE.equals(row.afterWrite(LocalNetworkModel.NAMES_ON, stored))) {
            return;
        }
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        if (!onLocalMachine(server)) {
            throw Violations.ofField(LocalNetworkModel.NAMES_ON.getName(), true,
                HohenheimMicrocopy.VIOLATIONS.of("local_network_names_remote").withArg("server", name));
        }
        if (row.afterWrite(LocalNetworkModel.ADDRESS, stored) == null) {
            throw Violations.ofField(LocalNetworkModel.NAMES_ON.getName(), true,
                HohenheimMicrocopy.VIOLATIONS.of("local_network_unread").withArg("server", name));
        }
        if (listed.isEmpty()) {
            throw Violations.ofField(LocalNetworkModel.RESOLVERS.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("local_network_resolvers_needed"));
        }
        // An app named <app>.local.<ending> here would answer as a name of the network labelled local.
        if (stored == null || !Boolean.TRUE.equals(stored.get(LocalNetworkModel.NAMES_ON))) {
            Row taken = Models.get(NetworkModel.class).find().where(NetworkModel.LABEL.eq(PrivateNames.LOCAL)).first();
            if (taken != null) {
                throw Violations.ofField(LocalNetworkModel.NAMES_ON.getName(), true,
                    HohenheimMicrocopy.VIOLATIONS.of("local_network_label_taken")
                        .withArg("network", String.valueOf((Object) taken.get(NetworkModel.NAME))));
            }
        }
    }

    /**
     * @return a resolver of a list as an address, for every list of resolvers an operator writes
     * @throws Violations on the list's field when it is no IP address
     */
    static byte @NonNull [] resolverAddress(@NonNull String field, @Nullable String list, @NonNull String resolver) {
        byte[] parsed = IpRanges.parseLiteral(resolver);
        if (parsed == null || !(IpLiterals.isIpv4(resolver) || IpLiterals.isIpv6(resolver))) {
            throw Violations.ofField(field, list,
                HohenheimMicrocopy.VIOLATIONS.of("local_network_resolver_invalid").withArg("resolver", resolver));
        }
        return parsed;
    }

    /** @return whether asking a resolver at that address asks the asking machine itself: a loopback or no address */
    static boolean asksItself(byte @NonNull [] address) {
        return IpRanges.matchesAny(IpRanges.LOOPBACK, address) || IpRanges.matchesAny(IpRanges.UNSPECIFIED, address);
    }

    /** @return every address of the server: on the network, its public ones, and this machine's own when it is it */
    private static @NonNull Set<String> ownAddresses(@Nullable String onNetwork, @NonNull Row server) {
        Set<String> own = new HashSet<>();
        for (String address : new String[] {onNetwork, server.get(HostModel.PUBLIC_IPV4),
                server.get(HostModel.PUBLIC_IPV6)}) {
            byte[] parsed = address == null ? null : IpRanges.parseLiteral(address.trim());
            if (parsed != null) {
                own.add(IpRanges.format(parsed));
            }
        }
        if (onLocalMachine(server)) {
            try {
                for (NetworkInterface card : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    for (InetAddress address : Collections.list(card.getInetAddresses())) {
                        own.add(IpRanges.format(address.getAddress()));
                    }
                }
            } catch (SocketException unreadable) {
                Blast.log("LOCAL NETWORK: this machine's addresses could not be read:", unreadable.getMessage());
            }
        }
        return own;
    }

    private static void beforeNameWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        Row stored = StoredRows.of(Models.get(NetworkNameModel.class), row);
        Integer networkId = row.afterWrite(NetworkNameModel.LOCAL_NETWORK_ID, stored);
        if (networkId == null && row.afterWrite(NetworkNameModel.NETWORK_ID, stored) != null) {
            // A name added to a network of one's own: OwnNetworkNames judges it.
            return;
        }
        Row network = networkId == null ? null : Models.get(LocalNetworkModel.class).findById(networkId);
        if (network == null || row.afterWrite(NetworkNameModel.NETWORK_ID, stored) != null
                || stored != null && row.changes(NetworkNameModel.LOCAL_NETWORK_ID, stored)) {
            throw Violations.ofField(NetworkNameModel.LOCAL_NETWORK_ID.getName(), networkId,
                HohenheimMicrocopy.VIOLATIONS.of("local_name_no_network"));
        }
        String typed = DnsNames.canonicalName(Objects.requireNonNullElse(
            row.afterWrite(NetworkNameModel.NAME, stored), ""));
        boolean whole = typed.contains(".");
        if (whole ? DnsNames.normalizeOrigin(typed) == null || typed.length() > 253 : !LABEL.matcher(typed).matches()) {
            throw Violations.ofField(NetworkNameModel.NAME.getName(), typed,
                HohenheimMicrocopy.VIOLATIONS.of("local_name_invalid").withArg("name", typed));
        }
        row.set(NetworkNameModel.NAME, typed);
        String address = Objects.requireNonNullElse(row.afterWrite(NetworkNameModel.ADDRESS, stored), "").trim();
        if (!IpLiterals.isIpv4(address) && !IpLiterals.isIpv6(address)) {
            throw Violations.ofField(NetworkNameModel.ADDRESS.getName(), address,
                HohenheimMicrocopy.VIOLATIONS.of("local_name_address_invalid").withArg("address", address));
        }
        row.set(NetworkNameModel.ADDRESS, IpRanges.format(Objects.requireNonNull(IpRanges.parseLiteral(address))));
        String fqdn = LocalNetworkNames.wholeOf(typed, PrivateNames.ending());
        AddedNames.requireFree(row, fqdn);
        for (LocalNetworkNames.Answered answered : LocalNetworkNames.read(network, false).names()) {
            String taken = !answered.answers(fqdn) ? null : switch (answered) {
                case LocalNetworkNames.SiteName site -> "local_name_is_site";
                case LocalNetworkNames.AppName app -> "local_name_is_app";
                // Every network's added names, this one's included, are AddedNames' to judge.
                case LocalNetworkNames.AddedName added -> null;
            };
            if (taken != null) {
                throw Violations.ofField(NetworkNameModel.NAME.getName(), typed,
                    HohenheimMicrocopy.VIOLATIONS.of(taken).withArg("name", fqdn));
            }
        }
    }

    /**
     * The words of a name added to a local network that lost a race to the network's unique index.
     *
     * @return the check's refusal, null for a duplicate of another index
     */
    public static @Nullable Violations lostRace(@NonNull DuplicateKeyException lost, @Nullable Object typed) {
        return AddedNames.lostRace(lost, true, LocalNetworkNames.wholeOf(typed == null ? null : String.valueOf(typed),
            PrivateNames.ending()));
    }
}
