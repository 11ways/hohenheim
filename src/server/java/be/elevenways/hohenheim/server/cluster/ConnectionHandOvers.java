package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.cluster.ClusterEndpoints;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.auth.OperatorTrustedWrites;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.data.RecordSourceRegistry;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.SpokenForPrincipal;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.JsonResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.http.ExternalUrls;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.CodeHomes;
import be.elevenways.zenit.server.peer.HeldWhereUsed;
import be.elevenways.zenit.server.peer.PeerCalls;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The hand-over of a Git connection to a server of the cluster that needs it for an app, inside the write that gives
 * the app that connection: the server the app lives on (the holder) asks its master, the master judges nothing of the
 * secret and carries the order to the connection's home as the person, and the home seals the connection for that one
 * hand-over and sends it to the holder straight.
 *
 * AIDEV-NOTE: the secret never passes a third server. The holder mints a single-use ticket and its half of an X25519
 * agreement (MoveKeys); the master relays only the ticket, the half, the holder's address and controller identity
 * (from its own link row of the holder, never the holder's word), to the home; the home seals the connection's whole
 * wire (MovedConnections.sealable) under the agreement, bound to the ticket and the code, and posts it to the holder,
 * which opens it with its own half. A master that is the home sends it itself; nothing is relayed then.
 *
 * AIDEV-NOTE: the person's right to use the connection is judged at the home, where its grants live, as the master
 * speaks for them: the connection must be one the git connection picker offers that person there (its record source
 * read as them). A copy lands with exactly the reach and the shared flag its home holds (OperatorTrustedWrites.landing),
 * under this server's own keyring, and the home adds the holder to the connection's held_by.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ConnectionHandOvers {

    /** The surface the master carries a hand-over order to a connection's home under. */
    static final Identifier SURFACE = HohenheimIds.id("git_connection_hand_over");

    /** How long a ticket waits for its hand-over, and an order of a carried write for its asks. */
    static final Duration LIFE = Duration.ofMinutes(10);

    /** The largest hand-over body read: one connection's wire, its keys and certificates included. */
    private static final long BODY_BYTES = 256 * 1024;

    private static final Map<String, Order> ORDERS = new ConcurrentHashMap<>();

    private static final Map<String, Ticket> TICKETS = new ConcurrentHashMap<>();

    private ConnectionHandOvers() {
    }

    /**
     * The master's word a carried write runs under: who asked, from which managed server.
     *
     * @param install the managed server the call is carried to, its link's id
     */
    record Order(@NonNull String install, @NonNull AccessContext caller, @NonNull Instant until) {
    }

    /** One hand-over this server asked for: what it waits for and its half of the agreement. */
    private static final class Ticket {
        private final String code;
        private final MoveKeys.Half half;
        private final Instant until;
        private boolean spent;
        private @Nullable Integer landed;

        private Ticket(String code, MoveKeys.Half half, Instant until) {
            this.code = code;
            this.half = half;
            this.until = until;
        }
    }

    /** Serves the master's hand-over orders to this server as a connection's home, and installs this holder's asks. */
    static void serve() {
        if (!PeerCalls.serves(SURFACE)) {
            PeerCalls.serve(SURFACE, ConnectionHandOvers.class, ConnectionHandOvers::carried);
        }
        HeldWhereUsed.SEAM.installSole(BRINGER);
    }

    private static final HeldWhereUsed.Bringer BRINGER = ConnectionHandOvers::bring;
    /** @return the id of the order a carried write to the managed server {@code server} goes with */
    static @NonNull String orderFor(@NonNull Row server, PeerCalls.@NonNull Call call) {
        Instant now = Now.instant();
        ORDERS.values().removeIf(old -> now.isAfter(old.until()));
        String id = SecureTokens.randomToken(24);
        ORDERS.put(id, new Order(String.valueOf((Object) server.get(LinkedServerModel.ID)), call.caller().detach(),
            now.plus(LIFE)));
        return id;
    }

    /** @return the order {@code id} given to {@code install} and still valid, null for any other */
    static @Nullable Order of(@Nullable String id, @NonNull String install) {
        Order order = id == null ? null : ORDERS.get(id);
        return order == null || !order.install().equals(install) || Now.instant().isAfter(order.until()) ? null
            : order;
    }

    /**
     * The holder's side: brings here each Git connection the codes name, from its home, before the write that names
     * it resolves its input; any other kind is not this server's to bring.
     *
     * @throws Violations in words when one cannot be brought; nothing of it was changed then
     */
    static void bring(@NonNull Identifier model, @NonNull Set<String> codes, @NonNull AccessContext caller) {
        if (!GitProviderModel.MODEL_ID.equals(model)) {
            return;
        }
        for (String code : codes) {
            bringOne(code, caller);
        }
    }

    private static void bringOne(@NonNull String code, @NonNull AccessContext caller) {
        String ticketText = SecureTokens.randomToken(32);
        String ticketKey = SecureTokens.sha256Hex(ticketText);
        Ticket ticket = new Ticket(code, MoveKeys.half(), Now.instant().plus(LIFE));
        prune();
        TICKETS.put(ticketKey, ticket);
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("op", "bring");
            body.put("code", code);
            body.put("ticket", ticketText);
            body.put("half", ticket.half.wire());
            Row master = LinkedServers.master();
            Map<String, Object> answer;
            if (master == null) {
                // A server with no master is the master, or alone: the master's part runs here.
                if (LinkedServers.all().isEmpty()) {
                    return;
                }
                answer = asked(caller, null, body);
            } else {
                String order = caller.principal() instanceof SpokenForPrincipal spoken ? spoken.order() : null;
                String masterName = String.valueOf((Object) master.get(LinkedServerModel.NAME));
                if (order == null) {
                    throw Violations.ofForm(words("git_connection_bring_through_master").withArg("code", code)
                        .withArg("master", masterName));
                }
                body.put("order", order);
                LinkCalls.Answer called = LinkCalls.connection(master.get(LinkedServerModel.BASE_URL),
                    master.get(LinkedServerModel.LINK_KEY), body);
                if (!(called instanceof LinkCalls.Answered answered) || answered.status() != 200) {
                    throw Violations.ofForm(words("git_connection_bring_master_silent").withArg("code", code)
                        .withArg("master", masterName));
                }
                answer = answered.body();
            }
            if (answer.get("refusal") instanceof String line) {
                Microcopy said = StoredRefusalWords.read(line);
                throw Violations.ofForm(said != null ? said
                    : words("git_connection_bring_other_build").withArg("code", code)
                        .withArg("server", LinkedServers.ownName()));
            }
            synchronized (ticket) {
                if (ticket.landed == null) {
                    throw Violations.ofForm(words("git_connection_bring_not_taken").withArg("code", code)
                        .withArg("server", String.valueOf(answer.get("home"))));
                }
            }
        } finally {
            TICKETS.remove(ticketKey);
        }
    }

    /**
     * The master's side: has the home of the connection a holder asks for hand it there, as the person the holder's
     * carried call speaks for.
     *
     * @param holder the managed server asking, null for this server itself
     * @return {@code handed} and {@code home} (its name), or {@code refusal}: the words
     */
    static @NonNull Map<String, Object> asked(@NonNull AccessContext caller, @Nullable Row holder,
                                              @NonNull Map<String, Object> body) {
        if (!(body.get("code") instanceof String code) || !(body.get("ticket") instanceof String ticket)
                || !(body.get("half") instanceof String half)) {
            return refusal(words("git_connection_bring_other_build").withArg("code", String.valueOf(body.get("code")))
                .withArg("server", LinkedServers.ownName()));
        }
        String home;
        try {
            home = CodeHomes.peerOf(code);
        } catch (DomainRefusal unknown) {
            return refusal(words("git_connection_bring_unknown").withArg("code", code));
        }
        String holderLink = holder == null ? null : String.valueOf((Object) holder.get(LinkedServerModel.ID));
        if (home != null && home.equals(holderLink)) {
            return refusal(words("git_connection_bring_unknown").withArg("code", code));
        }
        Map<String, Object> give = new LinkedHashMap<>();
        give.put("op", "give");
        give.put("code", code);
        give.put("ticket", ticket);
        give.put("half", half);
        // Where the holder is and who it is: from this master's own link row, never the holder's word.
        give.put("address", holder == null ? ExternalUrls.configuredBase() : holder.get(LinkedServerModel.BASE_URL));
        give.put("token", holder == null ? ControllerIdentity.token() : holder.get(LinkedServerModel.REMOTE_TOKEN));
        give.put("server", holder == null ? LinkedServers.ownName() : holder.get(LinkedServerModel.NAME));
        if (home == null) {
            return give(give, caller);
        }
        Row homeRow = null;
        for (Row server : LinkedServers.all()) {
            if (home.equals(String.valueOf((Object) server.get(LinkedServerModel.ID)))
                    && LinkedServers.roleOf(server) == LinkRole.MANAGES) {
                homeRow = server;
            }
        }
        if (homeRow == null) {
            return refusal(words("git_connection_bring_unknown").withArg("code", code));
        }
        String homeName = String.valueOf((Object) homeRow.get(LinkedServerModel.NAME));
        if (LinkState.of(LinkedServers.askedIfSilent(homeRow), LinkedServers.ownVersion()) != LinkState.REACHABLE) {
            return refusal(words("git_connection_bring_home_silent").withArg("code", code).withArg("server", homeName));
        }
        PeerCalls.Answer carried = PeerCalls.carry(home, new PeerCalls.Call(SURFACE, give, caller, true));
        if (carried instanceof PeerCalls.Answered answered) {
            return answered.body();
        }
        // A home that stopped answering on the way is said as one that does not answer, in this hand-over's words: asked
        // once now, as a person's order asks a server it doubts.
        Row now = LinkedServers.check(homeRow);
        return LinkState.of(now, LinkedServers.ownVersion()) == LinkState.REACHABLE
            ? refusal(((PeerCalls.Refused) carried).words())
            : refusal(words("git_connection_bring_home_silent").withArg("code", code).withArg("server", homeName));
    }

    /** The surface's answer on a connection's home: the hand-over the master ordered, as the person it speaks for. */
    private static @Nullable Map<String, Object> carried(@NonNull Map<String, Object> body,
                                                         @NonNull AccessContext person) {
        return "give".equals(body.get("op")) ? give(body, person) : null;
    }

    /**
     * The home's side: seals the connection the order names for the holder and sends it there straight, when the
     * person may use it here.
     *
     * @return {@code handed} and {@code home}, or {@code refusal}: the words
     */
    static @NonNull Map<String, Object> give(@NonNull Map<String, Object> order, @NonNull AccessContext person) {
        String code = String.valueOf(order.get("code"));
        String server = String.valueOf(order.get("server"));
        if (!(order.get("ticket") instanceof String ticket) || !(order.get("half") instanceof String half)
                || !(order.get("address") instanceof String address) || !(order.get("token") instanceof String token)) {
            return refusal(words("git_connection_bring_other_build").withArg("code", code)
                .withArg("server", LinkedServers.ownName()));
        }
        String key = RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code);
        Row connection = key == null ? null : ExecutionIdentity.supplyAsSystem(
            HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () -> Models.get(GitProviderModel.class).find().noCache()
                .where(GitProviderModel.ID.eq(Integer.valueOf(key))).first());
        // Only the home hands a connection over: a copy held here is never passed on.
        if (connection == null || GitProviderModel.held(connection)) {
            return refusal(words("git_connection_bring_unknown").withArg("code", code));
        }
        // The person's right, judged here where its grants live: the connection must be one the picker offers them.
        RecordSource<?> source = RecordSourceRegistry.INSTANCE.byId(GitProviderModel.MODEL_ID);
        boolean mayUse = source != null && ExecutionIdentity.supply(ExecutionIdentity.caller(person,
            CallerChannel.of(person)), () -> !source.resolveRows(Set.of(key), null, person).isEmpty());
        if (!mayUse) {
            return refusal(words("git_connection_bring_not_yours").withArg("code", code));
        }
        Map<String, Object> wire = MovedConnections.sealable(connection);
        MoveKeys.Half own = MoveKeys.half();
        MoveKeys.Derived keys = MoveKeys.derive(own.own(), half, ticket);
        if (wire == null || keys == null) {
            return refusal(words("git_connection_bring_other_build").withArg("code", code).withArg("server", server));
        }
        String sealed = keys.seal(Zenit.DRY.stringify(wire).getBytes(StandardCharsets.UTF_8), bound(ticket, code));
        Map<String, Object> hand = new LinkedHashMap<>();
        hand.put("code", code);
        hand.put("half", own.wire());
        hand.put("sealed", sealed);
        hand.put("proof", keys.proof(handProof(ticket, code, sealed)));
        LinkCalls.Answer answer = LinkCalls.transfer(address, ClusterEndpoints.CONNECTION_HAND, ticket, hand);
        if (!(answer instanceof LinkCalls.Answered answered) || answered.status() != 200
                || !Boolean.TRUE.equals(answered.body().get("received"))
                || !token.equals(answered.body().get("token"))) {
            // What the holder answered, its status and refusal token alone: never a value of the connection.
            Blast.log("GIT:", code, "was not taken by", server, answer instanceof LinkCalls.Answered said
                ? said.status() + " " + said.body().get("refusal") : "unanswered");
            return refusal(words("git_connection_bring_not_taken").withArg("code", code).withArg("server", server));
        }
        recordHolder(connection.get(GitProviderModel.ID), token);
        Blast.log("GIT:", code, "was handed to", server);
        Map<String, Object> handed = new LinkedHashMap<>();
        handed.put("handed", true);
        handed.put("home", LinkedServers.ownName());
        return handed;
    }

    /** Adds the holder to the servers the connection {@code id} was handed to, once. */
    private static void recordHolder(int id, @NonNull String holder) {
        ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () -> {
            Row stored = Models.get(GitProviderModel.class).find().noCache()
                .where(GitProviderModel.ID.eq(id)).first();
            List<String> holders = new ArrayList<>();
            if (stored != null && stored.get(GitProviderModel.HELD_BY) != null) {
                holders.addAll(stored.get(GitProviderModel.HELD_BY));
            }
            if (!holders.contains(holder)) {
                holders.add(holder);
                Models.get(GitProviderModel.class).find().where(GitProviderModel.ID.eq(id))
                    .assign(GitProviderModel.HELD_BY, holders).updateAll();
            }
            return null;
        });
    }

    /**
     * The holder's side of the wire: takes the connection a home sealed for a ticket this server minted, once, and
     * holds it here as a copy with exactly its home's reach.
     */
    static @NonNull ActionResult<Object> hand(@NonNull Conduit conduit) {
        String ticketText = ClusterHandlers.keyOf(conduit);
        Ticket ticket = ticketText == null ? null : TICKETS.get(SecureTokens.sha256Hex(ticketText));
        if (ticket == null || Now.instant().isAfter(ticket.until)) {
            return refused(conduit, 401, "unknown");
        }
        Map<String, Object> body;
        try {
            Object parsed = Zenit.DRY.parseJsonTree(conduit.getBodyAsString(BODY_BYTES));
            @SuppressWarnings("unchecked")
            Map<String, Object> map = parsed instanceof Map<?, ?> read ? (Map<String, Object>) read : null;
            body = map;
        } catch (RuntimeException unreadable) {
            body = null;
        }
        if (body == null || !(body.get("sealed") instanceof String sealed)) {
            return refused(conduit, 400, "body");
        }
        MoveKeys.Derived keys = MoveKeys.derive(ticket.half.own(),
            body.get("half") instanceof String half ? half : null, ticketText);
        synchronized (ticket) {
            if (ticket.spent) {
                return refused(conduit, 403, "spent");
            }
            if (!ticket.code.equals(body.get("code")) || keys == null || !SecureTokens.constantTimeEquals(
                    keys.proof(handProof(ticketText, ticket.code, sealed)), String.valueOf(body.get("proof")))) {
                return refused(conduit, 403, "proof");
            }
            byte[] opened = keys.open(sealed, bound(ticketText, ticket.code));
            Object wire;
            try {
                wire = opened == null ? null : Zenit.DRY.parse(new String(opened, StandardCharsets.UTF_8));
            } catch (RuntimeException unreadable) {
                wire = null;
            }
            if (!(wire instanceof Map<?, ?> carried) || !ticket.code.equals(carried.get("@code"))) {
                return refused(conduit, 403, "proof");
            }
            ticket.spent = true;
            @SuppressWarnings("unchecked")
            Map<String, Object> connection = (Map<String, Object>) carried;
            try {
                // In one transaction: the copy and the code it adopts land together or not at all.
                ticket.landed = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES,
                    () -> OperatorTrustedWrites.landing(() -> Models.get(GitProviderModel.class)
                        .getResolvedDatasource().inTransaction(() -> MovedConnections.hold(connection, null))));
            } catch (RuntimeException unheld) {
                // Its kind alone: a refusal's words could quote a value of the connection.
                Blast.log("GIT:", ticket.code, "could not be held here:", unheld.getClass().getSimpleName());
                return refused(conduit, 422, "unheld");
            }
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("received", true);
        answer.put("token", ControllerIdentity.token());
        return new JsonResult<>(answer);
    }

    /** @return what one hand-over's sealed connection is bound to: its ticket and code */
    private static @NonNull String bound(@NonNull String ticket, @NonNull String code) {
        return "git connection\n" + ticket + "\n" + code;
    }

    /** @return what the proof of holding a hand-over's keys is made over */
    private static @NonNull String handProof(@NonNull String ticket, @NonNull String code, @NonNull String sealed) {
        return "hand\n" + ticket + "\n" + code + "\n" + SecureTokens.sha256Hex(sealed);
    }

    private static void prune() {
        Instant now = Now.instant();
        TICKETS.values().removeIf(ticket -> now.isAfter(ticket.until));
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.VIOLATIONS.of(key);
    }

    private static @NonNull Map<String, Object> refusal(@NonNull Microcopy words) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("refusal", StoredRefusalWords.line(words));
        return answer;
    }

    private static @NonNull ActionResult<Object> refused(@NonNull Conduit conduit, int status, @NonNull String why) {
        conduit.setResponseStatus(status);
        return new JsonResult<>(Map.of("refusal", why));
    }

    /** Forgets every order and ticket, for tests. */
    static void forgetAll() {
        ORDERS.clear();
        TICKETS.clear();
    }
}
