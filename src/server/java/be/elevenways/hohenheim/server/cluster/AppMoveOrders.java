package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.application.AppImageFollowers;
import be.elevenways.hohenheim.server.database.CarriedDatabases;
import be.elevenways.hohenheim.server.mcp.HohenheimDataTools;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.typed.Tree;
import be.elevenways.protoblast.common.typed.TypedFormatException;
import be.elevenways.zenit.ai.server.mcp.host.McpCarriedCalls;
import be.elevenways.zenit.ai.server.mcp.host.McpCodeTool;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.http.ExternalUrls;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.server.peer.PeerCalls;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * The master's word for a move between servers: the order it gives with the one carried call that moves an app, what
 * it does at a managed server's asking under that order (the ticket of the server the app moves to), and how the move
 * stands there once asked, the moved addresses repointed when it landed.
 *
 * AIDEV-NOTE: an order is made only for a carried call of the move operation itself ({@link #orderFor}), and binds
 * what the master knows: the app's code (its kept record of the asked app), the server the app leaves (the link the
 * call goes to), the server it moves to (as the master resolved the call's input), the app's site addresses (its kept
 * site records). A ticket is ordered only for exactly that code and target. From the source's own words the master
 * trusts only what it cannot know: the app's settings, folders and their measured size, runtime image and half of
 * the move's keys, each judged again by the target. Orders live in this process alone, each buys one ticket within
 * {@link #LIFE}; a restarted master forgets them, and a move asked before fails at its ticket, before the app stops.
 * The repointing needs no order ({@link #settle}): it is made from the master's own records of the app and both
 * servers, and the target's word that the app landed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class AppMoveOrders {

    /** How long an order waits for its ticket. */
    static final Duration LIFE = Duration.ofMinutes(30);

    /** The op of a source asking its master for the ticket of a move under the order. */
    static final String OP_TICKET = "ticket";

    /** The op of a source asking its master how its move stands, settling it there. */
    static final String OP_SETTLE = "settle";

    /** The op of a master asking a server it manages to repoint a landed move's addresses in its zones. */
    static final String OP_REPOINT = "repoint";

    private static final Map<String, Order> ORDERS = new ConcurrentHashMap<>();

    private AppMoveOrders() {
    }

    /**
     * One order: who asked, and what the master knows of the move.
     *
     * @param install the managed server the app leaves, its link's id; empty for this server's own app
     * @param source  that server's controller identity
     * @param names   the app's site addresses as the master knows them, lowercased
     */
    record Order(@NonNull String install, @NonNull AccessContext caller, @NonNull Instant until, @NonNull String code,
                 @NonNull String name, @NonNull String kind, @NonNull String source, @NonNull Target target,
                 @NonNull Set<String> names, @NonNull AtomicBoolean ticketed, boolean address) {

        /** @return the target's name as the app's server is told it: a kept one is told to this master's own alone */
        @NonNull String targetTold() {
            return this.install.isEmpty() || this.target.row() == null ? this.target.name()
                : ServerSight.nameToOthers(this.target.row());
        }
    }

    /**
     * What the master knows of an app on the server it leaves, from its own records.
     *
     * @param names its site addresses, lowercased
     * @param v4    the public IPv4 address of the host it runs on, null for none
     * @param v6    that host's public IPv6 address, null for none
     */
    private record Known(@NonNull String name, @NonNull String kind, @NonNull Set<String> names, @Nullable String v4,
                         @Nullable String v6) {
    }

    /**
     * What a carried call gets: the id of the order made for it, none, or why it is refused before it is carried.
     *
     * @param id      the order's id, null for a call that is no move
     * @param refusal the words a move is refused in, null when it may go
     */
    record Ordered(@Nullable String id, @Nullable Microcopy refusal) {
    }

    /**
     * Makes the order a carried call to the managed server {@code server} goes with: only for a run of the move
     * operation itself, from what this master knows of the app and both servers.
     */
    static @NonNull Ordered orderFor(@NonNull Row server, PeerCalls.@NonNull Call call) {
        Asked asked = askedMove(call);
        if (asked == null) {
            return new Ordered(null, null);
        }
        String peer = ClusterRecords.peerKey(server);
        PeerRecords.KeptRecord kept = asked.key() != null ? PeerRecords.read(peer, asked.model(), asked.key())
            : PeerRecords.byCodes(peer, spellings(asked.code())).stream()
                .filter(record -> MOVED_MODELS.contains(record.model())).findFirst().orElse(null);
        if (kept == null || kept.code() == null) {
            return new Ordered(null, HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_app_unknown"));
        }
        Target target = target(asked.target(), ServerSight.managed(call.caller()));
        String source = String.valueOf((Object) server.get(LinkedServerModel.REMOTE_TOKEN));
        Microcopy refused = targetRefusal(target, asked.target(), source);
        if (refused != null) {
            return new Ordered(null, refused);
        }
        boolean address = kept.model().equals(SiteModel.MODEL_ID);
        Known known = known(peer, kept);
        Microcopy unaddressed = sourceUnaddressed(known, String.valueOf((Object) server.get(LinkedServerModel.NAME)));
        if (unaddressed != null) {
            return new Ordered(null, unaddressed);
        }
        String id = remember(new Order(String.valueOf((Object) server.get(LinkedServerModel.ID)),
            call.caller().detach(), Now.instant().plus(LIFE), kept.code(), known.name(), known.kind(), source,
            Objects.requireNonNull(target), known.names(), new AtomicBoolean(), address));
        return new Ordered(id, null);
    }

    /**
     * @return the words a move is refused in before it starts when a zone of the cluster holds an address record of a
     *         moving name whose family the server it leaves has no known public address in: only that address tells
     *         whether the record is that server's, so the landed move would leave it, and the name, there; null else
     */
    private static @Nullable Microcopy sourceUnaddressed(@NonNull Known known, @NonNull String server) {
        if (known.names().isEmpty() || known.v4() != null && known.v6() != null) {
            return null;
        }
        Microcopy words = AppMoveRepoints.sourceUnaddressed(known.names(), server, known.v4(), known.v6(),
            Models.get(DnsZoneModel.class).find().noCache().all(),
            Models.get(DnsRecordModel.class).find().noCache().all());
        for (Row managed : LinkedServers.all()) {
            if (words == null && LinkedServers.roleOf(managed) == LinkRole.MANAGES) {
                String peer = ClusterRecords.peerKey(managed);
                words = AppMoveRepoints.sourceUnaddressed(known.names(), server, known.v4(), known.v6(),
                    PeerRecords.rowsOf(peer, Models.get(DnsZoneModel.class)),
                    PeerRecords.rowsOf(peer, Models.get(DnsRecordModel.class)));
            }
        }
        return words;
    }

    /** The models a move between servers moves: an app, and an address of its own. */
    private static final Set<Object> MOVED_MODELS = Set.of(InstanceModel.MODEL_ID, SiteModel.MODEL_ID);

    /**
     * @return what the master keeps of the app or address of its own {@code kept} on the server it knows as
     *         {@code peer}: its name, kind, the names its sites serve and the public addresses of the host serving it
     */
    private static @NonNull Known known(@NonNull String peer, PeerRecords.@NonNull KeptRecord kept) {
        MoveSubject subject = MoveSubject.of(kept.model(), Integer.parseInt(kept.key()));
        KeptRow record = PeerRecords.row(subject.records(), peer, kept);
        Row host = null;
        for (KeptRow row : PeerRecords.rowsOf(peer, Models.get(HostModel.class))) {
            if (subject.servedFrom(record, row)) {
                host = row;
            }
        }
        // An app's sites, and those of the containers that take its image from it and move with it (MovedFollowers).
        Set<Integer> followers = subject instanceof MoveSubject.App app
            ? MovedFollowers.among(app.id(), PeerRecords.rowsOf(peer, Models.get(InstanceModel.class))) : Set.of();
        Set<Integer> sites = new HashSet<>();
        for (KeptRow site : PeerRecords.rowsOf(peer, Models.get(SiteModel.class))) {
            // An address of its own serves no app: its INSTANCE_ID is null, which an immutable set refuses to look up.
            Integer servedApp = site.get(SiteModel.INSTANCE_ID);
            if (subject.servedBy(site) || servedApp != null && followers.contains(servedApp)
                    && !SiteModel.SOFT_DELETE.isTrashed(site)) {
                sites.add(site.get(SiteModel.ID));
            }
        }
        // The addresses of their own that serve one of its names go along with it: DNS follows every name of them.
        Set<Integer> moving = subject instanceof MoveSubject.Address ? MovedSharers.with(sites,
            PeerRecords.rowsOf(peer, Models.get(SiteModel.class)),
            PeerRecords.rowsOf(peer, Models.get(SiteDomainModel.class))) : sites;
        Set<String> names = new LinkedHashSet<>();
        for (KeptRow domain : PeerRecords.rowsOf(peer, Models.get(SiteDomainModel.class))) {
            if (moving.contains(domain.get(SiteDomainModel.SITE_ID)) && domain.get(SiteDomainModel.HOSTNAME) != null) {
                names.add(String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME)).toLowerCase(Locale.ROOT));
            }
        }
        return new Known(subject.name(record), subject.kind(record), names,
            host == null ? null : host.get(HostModel.PUBLIC_IPV4), host == null ? null : host.get(HostModel.PUBLIC_IPV6));
    }

    /** @return what this server stores of its own app or address of its own, null for none */
    private static @Nullable Known known(@NonNull MoveSubject subject) {
        Row record = subject.records().findById(subject.id());
        if (record == null) {
            return null;
        }
        Row host = Models.get(HostModel.class).findById(subject.hostId(record));
        return new Known(subject.name(record), subject.kind(record),
            new LinkedHashSet<>(hostnamesOf(subject)),
            host == null ? null : host.get(HostModel.PUBLIC_IPV4), host == null ? null : host.get(HostModel.PUBLIC_IPV6));
    }

    /** @return the names the sites of this server's own subject serve, an app's followers' sites included */
    private static @NonNull List<String> hostnamesOf(@NonNull MoveSubject subject) {
        List<String> names = new ArrayList<>(MovedSites.hostnames(subject.carry()));
        if (subject instanceof MoveSubject.App app) {
            for (Row follower : AppImageFollowers.followersAmong(List.of(app.id())).getOrDefault(app.id(),
                    List.of())) {
                names.addAll(MovedSites.hostnames(MovedSites.carry(follower.get(InstanceModel.ID))));
            }
        }
        return names;
    }

    /** The order of a move of this server's own app, from what this server stores; its id is given to "". */
    static @NonNull Ordered own(int appId, @NonNull String named, @NonNull AccessContext caller) {
        return own(new MoveSubject.App(appId), named, caller);
    }

    /** {@link #own(int, String, AccessContext)} of this server's own address of its own. */
    static @NonNull Ordered ownAddress(int siteId, @NonNull String named, @NonNull AccessContext caller) {
        return own(new MoveSubject.Address(siteId), named, caller);
    }

    private static @NonNull Ordered own(@NonNull MoveSubject subject, @NonNull String named,
                                        @NonNull AccessContext caller) {
        Known known = known(subject);
        String code = subject.code();
        if (known == null || code == null) {
            return new Ordered(null, HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_app_unknown"));
        }
        Target target = target(named, ServerSight.managed(caller));
        Microcopy refused = targetRefusal(target, named, ControllerIdentity.token());
        if (refused != null) {
            return new Ordered(null, refused);
        }
        Microcopy unaddressed = sourceUnaddressed(known, LinkedServers.ownName());
        if (unaddressed != null) {
            return new Ordered(null, unaddressed);
        }
        String id = remember(new Order("", caller.detach(), Now.instant().plus(LIFE), code, known.name(),
            known.kind(), ControllerIdentity.token(), Objects.requireNonNull(target), known.names(),
            new AtomicBoolean(), subject instanceof MoveSubject.Address));
        return new Ordered(id, null);
    }

    /** @return the id the order is remembered under, the orders past their life forgotten */
    private static @NonNull String remember(@NonNull Order order) {
        Instant now = Now.instant();
        ORDERS.values().removeIf(old -> now.isAfter(old.until()));
        String id = SecureTokens.randomToken(24);
        ORDERS.put(id, order);
        return id;
    }

    /** @return the order {@code id} given to {@code install} and still valid, null for any other */
    static @Nullable Order of(@Nullable String id, @NonNull String install) {
        Order order = id == null ? null : ORDERS.get(id);
        if (order == null || !order.install().equals(install) || Now.instant().isAfter(order.until())) {
            return null;
        }
        return order;
    }

    /**
     * Answers a step of a move under its order: the ticket, once. A check the other server answers "preparing" buys
     * no ticket yet: the source asks it again until the other server mints one or refuses. Neither does a ticket of a
     * target that does not read the archive the source announced: the order stays unspent and passes nothing.
     *
     * AIDEV-NOTE: a target on this build refuses that archive itself before it makes anything; one on a build before
     * archive formats were announced ignores the announcement, mints, and may have made ready what the app lands on
     * (its ticket's end sweeps that). The master refuses its ticket here, so nothing stops on the source.
     *
     * @return the step's answer; {@code refusal} with the words for a step this order does not buy
     */
    static @NonNull Map<String, Object> asked(@NonNull Order order, @NonNull Map<String, Object> body) {
        if (!OP_TICKET.equals(body.get("op"))) {
            return refusal("move_server_other_build");
        }
        // One ask of an order at a time, so no two of them mint a ticket.
        synchronized (order) {
            if (order.ticketed().get()) {
                return refusal("move_server_order_spent");
            }
            Map<String, Object> answer = ticket(order, body);
            if (answer.get("ticket") != null) {
                Microcopy unread = AppMoveReceiver.archiveUnread(order.targetTold(),
                    body.get(AppMoveReceiver.MANIFEST), answer.get(AppMoveReceiver.READS));
                if (unread != null) {
                    return refusal(unread);
                }
                order.ticketed().set(true);
                PASSES.put(passKey(order.source(), order.target().token(), order.code()),
                    new Pass(Now.instant().plus(PASS_LIFE), ConcurrentHashMap.newKeySet()));
            }
            return answer;
        }
    }

    /**
     * What the master passes on of a source's plan to the target, only the source knowing it: with the order's own
     * keys ({@link #ticket}) the one shape a target's receive reads.
     */
    static final List<String> FROM_SOURCE = List.of("settings", "declares_volumes", "folder_bytes", "runtime_image",
        "half", "backup_target", CarriedDatabases.DATABASES, CarriedDatabases.DATABASE_BYTES,
        CarriedDatabases.DATABASE_SERVER, AppMoveReceiver.MANIFEST);

    /** What the master passes on of a source's plan of an address of its own: the keys' half and its files. */
    static final List<String> FROM_ADDRESS_SOURCE = List.of("half", MovedAddress.FILE_COUNT,
        MovedAddress.FILE_BYTES);

    /**
     * What the master passes on of either plan only when the source gave it, so a plan without it is the shape it
     * always was: the access lists and sign-in providers the carried sites, paths and rules need by name, which the
     * target answers it lacks or holds; what each moved name routes, which the target judges against what it serves;
     * the codes of the addresses that go along, whose leftovers there are the move's own; and the slugs a visitor's
     * permission may be named by, which the target refuses when another address there holds one.
     */
    static final List<String> FROM_SOURCE_WHEN_GIVEN = List.of(MovedSites.ACCESS_LISTS,
        MovedSites.ACCESS_LISTS_MOVING, MovedSites.AUTH_PROVIDERS, MovedSites.ROUTES, MovedSites.SHARERS,
        MovedSites.SLUGS);

    /**
     * Orders the order's target to check the app may land there and mint its ticket, as the order's caller: only for
     * the order's app and target, with the names, name and kind the master knows.
     *
     * @param plan what only the source knows (settings, folders, runtime image, half of the keys), and the app and
     *             server it asks for, which must be the order's
     * @return the target's ticket, half of the keys and host, with its address and identity; or {@code refusal}
     */
    private static @NonNull Map<String, Object> ticket(@NonNull Order order, @NonNull Map<String, Object> plan) {
        if (!order.code().equals(plan.get("code"))) {
            return refusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_order_other_app")
                .withArg("code", order.code()));
        }
        // A source not told where its app goes says so back; its order alone names it.
        Target asked = !order.targetTold().equals(order.target().name()) && order.targetTold().equals(
            plan.get("server")) ? order.target() : target(plan.get("server"), LinkedServers.all());
        if (asked == null || !asked.token().equals(order.target().token())) {
            return refusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_order_other_server")
                .withArg("server", order.targetTold()));
        }
        Target target = order.target();
        Map<String, Object> receive = new LinkedHashMap<>();
        for (String trusted : order.address() ? FROM_ADDRESS_SOURCE : FROM_SOURCE) {
            receive.put(trusted, plan.get(trusted));
        }
        for (String given : FROM_SOURCE_WHEN_GIVEN) {
            if (plan.get(given) != null) {
                receive.put(given, plan.get(given));
            }
        }
        receive.put("op", order.address() ? AppMoveReceiver.OP_RECEIVE_ADDRESS : AppMoveReceiver.OP_RECEIVE);
        receive.put("code", order.code());
        receive.put("name", order.name());
        receive.put("kind", order.kind());
        receive.put("hostnames", List.copyOf(order.names()));
        receive.put("source", order.source());
        // The two talk straight to each other from here on: each is told by its master that the other hears no name.
        if (!order.targetTold().equals(target.name())) {
            receive.put(AppMoveReceiver.UNNAMED, true);
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        if (target.row() == null) {
            answer.putAll(order.address() ? AppMoveReceiver.receiveAddress(receive, order.caller())
                : AppMoveReceiver.receive(receive, order.caller()));
        } else {
            Microcopy unavailable = unavailable(LinkState.of(LinkedServers.askedIfSilent(target.row())),
                order.targetTold());
            if (unavailable != null) {
                return refusal(unavailable);
            }
            PeerCalls.Answer carried = PeerCalls.carry(String.valueOf((Object) target.row().get(LinkedServerModel.ID)),
                new PeerCalls.Call(AppMoveReceiver.SURFACE, receive, order.caller(), true));
            switch (carried) {
                case PeerCalls.Answered answered -> answer.putAll(answered.body());
                case PeerCalls.Refused refused -> answer.put("refusal", StoredRefusalWords.line(refused.words()));
            }
        }
        if (!order.targetTold().equals(target.name())) {
            withoutName(answer, Objects.requireNonNull(target.row()));
        }
        Map<String, Object> passed = passedOn(answer, target.address(), target.token(), order.targetTold());
        Row source = order.install().isEmpty() ? null : LinkedServers.byId(UUID.fromString(order.install()));
        passed.put(AppMoveReceiver.UNNAMED, source != null && ServerSight.kept(source));
        return passed;
    }

    /**
     * Takes a kept target's name out of what it answered a source: its machine's name, and its own in the words of a
     * refusal or of what it makes ready.
     */
    private static void withoutName(@NonNull Map<String, Object> answer, @NonNull Row server) {
        answer.computeIfPresent("host", (key, host) -> ServerSight.UNNAMED);
        for (String key : List.of("refusal", "preparing")) {
            Microcopy said = answer.get(key) instanceof String line ? StoredRefusalWords.read(line) : null;
            if (said != null) {
                answer.put(key, StoredRefusalWords.line(ServerSight.wordsToOthers(server, said)));
            }
        }
    }

    /**
     * @return the body of the carried call the order {@code id} goes with, as the source is sent it: naming a target
     *         it is not told as "another server"
     */
    static @NonNull Map<String, Object> bodySent(@NonNull String id, PeerCalls.@NonNull Call call) {
        Order order = Objects.requireNonNull(ORDERS.get(id), "the order just made");
        if (order.targetTold().equals(order.target().name())) {
            return call.body();
        }
        String within = call.surface().equals(CarriedOperations.SURFACE) ? "input" : "arguments";
        Map<String, Object> body = new LinkedHashMap<>(call.body());
        Map<String, Object> given = copied(body.get(within));
        body.put(within, given);
        if (within.equals("input")) {
            Map<String, Object> values = copied(given.get("values"));
            given.put("values", values);
            given = values;
        }
        String field = InstanceOperations.TARGET_SERVER.getName();
        given.put(field, given.get(field) instanceof List<?> ? List.of(ServerSight.UNNAMED) : ServerSight.UNNAMED);
        return body;
    }

    private static @NonNull Map<String, Object> copied(@Nullable Object map) {
        Map<String, Object> copy = new LinkedHashMap<>();
        ((Map<?, ?>) Objects.requireNonNull(map, "what the asked move was read from")).forEach((key, value) ->
            copy.put(String.valueOf(key), value));
        return copy;
    }

    /** @return the target's ticket answer as the master passes it on: its address, identity and name beside it */
    static @NonNull Map<String, Object> passedOn(@NonNull Map<String, Object> targetAnswer, @Nullable String address,
                                                 @NonNull String token, @NonNull String name) {
        Map<String, Object> answer = new LinkedHashMap<>(targetAnswer);
        if (!answer.containsKey("refusal")) {
            answer.put("address", address);
            answer.put("token", token);
        }
        answer.put("server", name);
        return answer;
    }

    /**
     * Answers a server this one manages asking how the move of its app {@code code} to {@code server} stands: the
     * target asked, settling it there ({@link AppMoveReceiver#settled}). Needs no order: the source asks once the
     * app landed, after a lost answer or after a restart, when its order may be gone; it settles only its own app's
     * move. Landed, the moved addresses are repointed on every server of the cluster ({@link #repoint}), each time.
     *
     * @param source the managed server asking, null for this server
     * @return the target's {@code state} and, landed, its host and addresses and what became of each moved address
     *         ({@code addresses}); {@code unanswered} when it could not be asked; or {@code refusal} for an app the
     *         source does not hold or a server this master does not know
     */
    static @NonNull Map<String, Object> settle(@Nullable Row source, @NonNull Map<String, Object> body) {
        String code;
        try {
            code = Tree.requiredString(body, "code", "settle");
        } catch (TypedFormatException unreadable) {
            return refusal("move_server_other_build");
        }
        String sourceToken = source == null ? ControllerIdentity.token()
            : String.valueOf((Object) source.get(LinkedServerModel.REMOTE_TOKEN));
        Known known;
        boolean address = MovedAddress.namesAddress(code);
        Identifier model = address ? SiteModel.MODEL_ID : InstanceModel.MODEL_ID;
        if (source == null) {
            String key = RecordCodes.keyOfCode(model, code);
            known = key == null ? null : known(MoveSubject.of(model, Integer.parseInt(key)));
        } else {
            String peer = ClusterRecords.peerKey(source);
            PeerRecords.KeptRecord kept = PeerRecords.byCodes(peer, List.of(code)).stream()
                .filter(record -> record.model().equals(model)).findFirst().orElse(null);
            known = kept == null ? null : known(peer, kept);
        }
        if (known == null) {
            return refusal("move_server_app_unknown");
        }
        Target target = target(body.get("server"), LinkedServers.all());
        if (target == null) {
            return refusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_unknown")
                .withArg("server", String.valueOf(body.get("server"))));
        }
        Map<String, Object> settled;
        if (target.row() == null) {
            settled = AppMoveReceiver.settled(code, sourceToken);
        } else if (unavailable(target.row()) != null) {
            return Map.of("state", "unanswered");
        } else {
            LinkCalls.Answer answer = LinkCalls.settleMove(target.row().get(LinkedServerModel.BASE_URL),
                target.row().get(LinkedServerModel.LINK_KEY), settleAsked(code, sourceToken));
            if (!(answer instanceof LinkCalls.Answered answered) || answered.status() != 200
                    || !(answered.body().get("state") instanceof String)) {
                return Map.of("state", "unanswered");
            }
            settled = answered.body();
        }
        if (!"landed".equals(settled.get("state"))) {
            return settled;
        }
        Map<String, Object> answer = new LinkedHashMap<>(settled);
        String sourceAddress = source == null ? ExternalUrls.configuredBase() : source.get(LinkedServerModel.BASE_URL);
        answer.put("addresses", repoint(code, address ? SiteModel.MODEL_ID : InstanceModel.MODEL_ID, known,
            source, sourceAddress, target, settled));
        answer.put("from_host", hostOf(sourceAddress));
        if (source != null && target.row() != null && ServerSight.kept(target.row())) {
            withoutName(answer, target.row());
        }
        return answer;
    }

    /** @return what a master asks a move's target to settle it: the app's code and the identity of the server it left */
    static @NonNull Map<String, Object> settleAsked(@NonNull String code, @NonNull String source) {
        Map<String, Object> asked = new LinkedHashMap<>();
        asked.put("code", code);
        asked.put("source", source);
        return asked;
    }

    /**
     * Repoints the moved addresses of a landed move on this server and every server it manages, from what this master
     * knows: the names and the old host's addresses from its own records, the new host's addresses from the target's
     * word that the app landed there, and both servers' names from their links. A name a person must still change
     * reaches the administrators as an alert, the same words the move's outcome says.
     *
     * AIDEV-NOTE: repeated on every settle that ends landed, so a master restarted since the move, or a source that
     * settles after its own restart, still has the addresses repointed; a second repointing changes nothing.
     *
     * @return what became of each moved address, as {@link AppMoveRepoints#report} says it
     */
    private static @NonNull List<Map<String, Object>> repoint(@NonNull String code, @NonNull Identifier model,
                                                              @NonNull Known known, @Nullable Row source,
                                                              @Nullable String sourceAddress,
                                                              @NonNull Target target,
                                                              @NonNull Map<String, Object> landed) {
        Map<String, Set<AppMoveRepoints.AddressChange>> changes = new LinkedHashMap<>();
        for (String name : known.names()) {
            changes.put(name, new LinkedHashSet<>());
        }
        if (changes.isEmpty()) {
            return List.of();
        }
        Map<String, Object> asked = repointAsked(List.copyOf(known.names()), known.v4(), known.v6(),
            hostOf(sourceAddress), landed.get("ipv4") instanceof String text && !text.isBlank() ? text : null,
            landed.get("ipv6") instanceof String text && !text.isBlank() ? text : null, hostOf(target.address()));
        // As whoever settles: the person whose move this master runs itself, or the system settling one it was asked.
        Map<String, Object> repointedHere = AppMoveRepoints.here(asked);
        AppMoveRepoints.merge(changes, repointedHere);
        Map<String, Integer> ttls = new LinkedHashMap<>();
        AppMoveRepoints.mergeTtls(ttls, repointedHere);
        // The names and both servers' addresses go to no third server while either is kept to chosen people: a record of
        // theirs in a zone of another linked server is changed by hand.
        Set<Object> ends = new HashSet<>();
        boolean kept = false;
        for (Row end : Stream.of(source, target.row()).filter(Objects::nonNull).toList()) {
            ends.add(end.get(LinkedServerModel.ID));
            kept |= ServerSight.kept(end);
        }
        for (Row server : LinkedServers.all()) {
            if (LinkedServers.roleOf(server) != LinkRole.MANAGES || unavailable(server) != null
                    || kept && !ends.contains(server.get(LinkedServerModel.ID))) {
                continue;
            }
            Map<String, Object> repoint = new LinkedHashMap<>(asked);
            repoint.put("op", OP_REPOINT);
            LinkCalls.Answer answer = LinkCalls.settleMove(server.get(LinkedServerModel.BASE_URL),
                server.get(LinkedServerModel.LINK_KEY), repoint);
            try {
                if (answer instanceof LinkCalls.Answered answered && answered.status() == 200) {
                    AppMoveRepoints.merge(changes, answered.body());
                    AppMoveRepoints.mergeTtls(ttls, answered.body());
                }
            } catch (TypedFormatException unreadable) {
                Blast.log("MOVE:", server.get(LinkedServerModel.NAME), "answered a repointing unreadably -",
                    unreadable.getMessage());
            }
        }
        List<Map<String, Object>> report = AppMoveRepoints.report(changes, ttls);
        Map<String, Set<AppMoveRepoints.AddressChange>> said = AppMoveRepoints.read(Map.of("addresses", report));
        String to = String.join(" / ", Stream.of(asked.get("to_v4"), asked.get("to_v6")).filter(Objects::nonNull)
            .map(String::valueOf).toList());
        String from = String.valueOf(Objects.requireNonNullElse(asked.get("from_host"), known.name()));
        List<Microcopy> lines = AppMoveRepoints.lines(said, target.name(), to.isEmpty() ? target.name() : to, from,
            true);
        if (!lines.isEmpty()) {
            Alerts.trySendOf(Stream.of(source, target.row()).filter(Objects::nonNull).toList(),
                NotificationEvents.APP_MOVE_ADDRESSES, Alerts.about(model, code),
                HohenheimMicrocopy.ALERT.of("app_move_addresses_subject").withArg("code", code)
                    .withArg("server", target.name()), Microcopy.sentences(lines));
        }
        return report;
    }

    /**
     * @return what a landed move's repointing asks of each server (AppMoveRepoints.here): the names, and both hosts'
     *         addresses and names; the op is added for a server this master manages
     */
    static @NonNull Map<String, Object> repointAsked(@NonNull List<String> names, @Nullable String fromV4,
                                                     @Nullable String fromV6, @Nullable String fromHost,
                                                     @Nullable String toV4, @Nullable String toV6,
                                                     @Nullable String toHost) {
        Map<String, Object> asked = new LinkedHashMap<>();
        asked.put("names", names);
        asked.put("from_v4", fromV4);
        asked.put("from_v6", fromV6);
        asked.put("from_host", fromHost);
        asked.put("to_v4", toV4);
        asked.put("to_v6", toV6);
        asked.put("to_host", toHost);
        return asked;
    }

    /** @return the host name of a server's address, null for none */
    private static @Nullable String hostOf(@Nullable String address) {
        if (address == null || address.isBlank()) {
            return null;
        }
        try {
            String host = URI.create(address.trim()).getHost();
            return host == null ? null : host.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
    }

    /**
     * The servers a move can go to as this master lists them: itself and each server it manages, each with why it
     * cannot be chosen now, null when it can.
     */
    static @NonNull List<AppMoves.Destination> choices() {
        List<AppMoves.Destination> choices = new ArrayList<>();
        choices.add(new AppMoves.Destination(LinkedServers.ownName(), ControllerIdentity.token(), null));
        for (Row server : ServerSight.managed()) {
            choices.add(new AppMoves.Destination(String.valueOf((Object) server.get(LinkedServerModel.NAME)),
                String.valueOf((Object) server.get(LinkedServerModel.REMOTE_TOKEN)), unavailable(server)));
        }
        return choices;
    }

    /**
     * @return why a server this one manages cannot take a move now, in its state's words; null when it can. A
     *         person's order passes the row {@link LinkedServers#askedIfSilent} answered, never a mark alone.
     */
    private static @Nullable Microcopy unavailable(@NonNull Row server) {
        return unavailable(LinkState.of(server), String.valueOf((Object) server.get(LinkedServerModel.NAME)));
    }

    /** @return why a server in {@code state} cannot take a step of a move now, in its words; null when it can */
    static @Nullable Microcopy unavailable(@NonNull LinkState state, @NonNull String server) {
        String key = switch (state) {
            case REACHABLE -> null;
            case OLDER_PROTOCOL, NEWER_PROTOCOL -> "move_server_" + state.token();
            case JOINING, NOT_CHECKED, NOT_ANSWERING, REFUSING, OTHER_SERVER, RESTORED -> "move_server_not_reachable";
        };
        return key == null ? null : HohenheimMicrocopy.INSTANCE_MIGRATE.of(key).withArg("server", server);
    }

    /** @return why a move from the server {@code source} to {@code target} is refused before it starts, null for none */
    private static @Nullable Microcopy targetRefusal(@Nullable Target target, @Nullable Object named,
                                                     @NonNull String source) {
        if (target == null) {
            return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_unknown")
                .withArg("server", String.valueOf(named));
        }
        if (target.token().equals(source)) {
            return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_same").withArg("server", target.name());
        }
        return target.row() == null ? null : unavailable(LinkedServers.askedIfSilent(target.row()));
    }

    /**
     * A carried call that moves an app to another server: the app by its key (an operation's subject) or its code (the
     * assistant's tool), and the server its input names.
     */
    private record Asked(@Nullable String key, @Nullable String code, @Nullable Object target,
                         @NonNull Identifier model) {
    }

    /**
     * @return the move a carried call asks, from the two places that carry one (the move operation, and the
     *         assistant's move tool choosing another Hohenheim); null for any other call, a form's validation too
     */
    private static @Nullable Asked askedMove(PeerCalls.@NonNull Call call) {
        Map<String, Object> body = call.body();
        if (call.surface().equals(CarriedOperations.SURFACE)) {
            boolean address = InstanceOperations.MOVE_ADDRESS_TO_SERVER.id().toString().equals(body.get("operation"));
            if (!address && !InstanceOperations.MOVE_TO_SERVER.id().toString().equals(body.get("operation"))
                    || !(body.get("invocation") instanceof String) || !(body.get("subject") instanceof String key)) {
                return null;
            }
            Object named = body.get("input") instanceof Map<?, ?> input
                && input.get("values") instanceof Map<?, ?> values
                ? values.get(InstanceOperations.TARGET_SERVER.getName()) : null;
            return new Asked(key, null, named instanceof List<?> list ? (list.isEmpty() ? null : list.getFirst())
                : named, address ? SiteModel.MODEL_ID : InstanceModel.MODEL_ID);
        }
        if (call.surface().equals(McpCarriedCalls.SURFACE)
                && HohenheimMcpModule.SERVER_NAME.equals(body.get("server"))
                && HohenheimDataTools.MOVE_TOOL.equals(body.get("tool"))
                && body.get("arguments") instanceof Map<?, ?> arguments
                && HohenheimDataTools.ACROSS_HOHENHEIM.equals(arguments.get(HohenheimDataTools.ACROSS))
                && arguments.get(McpCodeTool.CODE) instanceof String code) {
            return new Asked(null, code, arguments.get(InstanceOperations.TARGET_SERVER.getName()),
                InstanceModel.MODEL_ID);
        }
        return null;
    }

    /** @return a code as typed and as an allocated code spells it */
    private static @NonNull List<String> spellings(@Nullable String code) {
        String typed = code == null ? "" : code.trim();
        return List.copyOf(new LinkedHashSet<>(List.of(typed, typed.toUpperCase(Locale.ROOT))));
    }

    /**
     * A server a move can go to.
     *
     * @param row its link, null for this server
     */
    record Target(@Nullable Row row, @NonNull String name, @NonNull String token, @Nullable String address) {
    }

    /**
     * @param among the linked servers it may be: for a person's order those the person is shown, so any other is
     *              refused as a name nobody has; for a step a linked server asks, every one
     * @return the server named by its name or controller identity: this one or one it manages; null for none
     */
    static @Nullable Target target(@Nullable Object named, @NonNull List<Row> among) {
        if (!(named instanceof String asked) || asked.isBlank()) {
            return null;
        }
        String spelled = asked.trim();
        if (spelled.equals(ControllerIdentity.token())
                || spelled.toLowerCase(Locale.ROOT).equals(LinkedServers.ownName().toLowerCase(Locale.ROOT))) {
            return new Target(null, LinkedServers.ownName(), ControllerIdentity.token(), ExternalUrls.configuredBase());
        }
        for (Row server : among) {
            String name = String.valueOf((Object) server.get(LinkedServerModel.NAME));
            String token = String.valueOf((Object) server.get(LinkedServerModel.REMOTE_TOKEN));
            if (LinkedServers.roleOf(server) == LinkRole.MANAGES
                    && (spelled.equals(token) || spelled.equalsIgnoreCase(name))) {
                return new Target(server, name, token, server.get(LinkedServerModel.BASE_URL));
            }
        }
        return null;
    }

    private static @NonNull Map<String, Object> refusal(@NonNull String key) {
        return refusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of(key));
    }

    private static @NonNull Map<String, Object> refusal(@NonNull Microcopy words) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("refusal", StoredRefusalWords.line(words));
        return answer;
    }

    /** How long the Git connections a ticketed move carries may be passed on to its target: a long landing included. */
    private static final Duration PASS_LIFE = Duration.ofDays(1);

    /** The moves this master ticketed, by source, target and app: what their Git connections may be passed on in. */
    private static final Map<String, Pass> PASSES = new ConcurrentHashMap<>();

    /** A ticketed move's passing on of Git connections: until when, and the connections already passed in it. */
    private record Pass(@NonNull Instant until, @NonNull Set<String> spent) {
    }

    private static @NonNull String passKey(@NonNull String source, @NonNull String target, @NonNull String app) {
        return source + "\n" + target + "\n" + app;
    }

    /**
     * @return whether the server {@code source} may tell a connection's home that it passed the connection
     *         {@code connection} on to {@code target}: only inside a move this master ticketed, of that app from that
     *         server to that one, and once per connection ({@link #passSpent})
     */
    static boolean passable(@NonNull String source, @NonNull String target, @NonNull String app,
                            @NonNull String connection) {
        Pass pass = PASSES.get(passKey(source, target, app));
        return pass != null && !Now.instant().isAfter(pass.until()) && !pass.spent().contains(connection);
    }

    /** Spends the passing on of {@code connection} in that move: its home heard it, so it is not told again. */
    static void passSpent(@NonNull String source, @NonNull String target, @NonNull String app,
                          @NonNull String connection) {
        Instant now = Now.instant();
        PASSES.values().removeIf(old -> now.isAfter(old.until()));
        Pass pass = PASSES.get(passKey(source, target, app));
        if (pass != null) {
            pass.spent().add(connection);
        }
    }

    /** Forgets every order and passing on, for tests. */
    static void forgetAll() {
        ORDERS.clear();
        PASSES.clear();
    }

}
