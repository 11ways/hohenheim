package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.cluster.CarriedCallRefusal;
import be.elevenways.hohenheim.cluster.ClusterEndpoints;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.auth.OperatorTrustedWrites;
import be.elevenways.hohenheim.source.GitConnectionPicks;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The hand-over of a Git connection to a server of the cluster that needs it for an app, inside the write that gives
 * the app that connection, and again whenever its home changes or deletes it: the server the app lives on (the
 * holder) asks its master, the master judges nothing of the secret and carries the order to the connection's home,
 * and the home seals the connection for that one hand-over and sends it to the holder straight.
 *
 * AIDEV-NOTE: the secret never passes a third server. The holder mints a single-use ticket and its half of an X25519
 * agreement (MoveKeys); the master relays only the ticket, the half, the holder's address and controller identity
 * (from its own link row of the holder, never the holder's word), to the home; the home seals the connection's whole
 * wire (MovedConnections.sealable) under the agreement, bound to the ticket, the code and its own controller identity,
 * and posts it to the holder, which opens it with its own half. A master that is the home sends it itself.
 *
 * AIDEV-NOTE: the holder lands a hand-over only once its master's answer names the server that sent it: the
 * connection's home as the master's own link row says (home_token). A sealed connection from any other server,
 * another holder of a copy included, is refused in words and never stored.
 *
 * AIDEV-NOTE: the person's right to use the connection is judged at the home, where its grants live, as the master
 * speaks for them: the connection must be one the git connection picker offers that person there (its record source
 * read as them). A carried write's order brings only the connections that write names, each once. A copy lands with
 * exactly the reach and the shared flag its home holds (OperatorTrustedWrites.landing), under this server's own
 * keyring, and the home adds the holder to the connection's held_by; a renewal (renew) is handed only to a server
 * held_by names, and only when the version it holds is not the home's any more.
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

    /** The pool the renewals a change at a home starts run on, so the change's own answer waits for none of them. */
    private static final JobRunnerGroup.Member RENEWALS =
        RuntimeJobs.GROUP.member("hh-git-renewals", JobRunnerGroup.StopMode.DRAIN, 2);

    private static final Map<String, Order> ORDERS = new ConcurrentHashMap<>();

    private static final Map<String, Ticket> TICKETS = new ConcurrentHashMap<>();

    /** How long a word a home did not hear waits before it is told again: from a minute check to half an hour. */
    private static final Backoff RETOLD = Backoff.exponential(Duration.ofMinutes(1), 2, Duration.ofMinutes(30));

    /** The words this server told a home that it did not hear, by op, code and server passed to: told again. */
    private static final Map<String, Unheard> UNHEARD = new ConcurrentHashMap<>();

    private ConnectionHandOvers() {
    }

    /**
     * The master's word a carried write runs under: who asked, from which managed server, and the Git connections that
     * write names, each of which it may have brought once.
     *
     * @param install the managed server the call is carried to, its link's id
     * @param codes   the codes of the connections the write names, each removed once it is asked for
     */
    record Order(@NonNull String install, @NonNull AccessContext caller, @NonNull Instant until,
                 @NonNull Set<String> codes) {
    }

    /** One hand-over this server asked for: what it waits for, its half of the agreement and what it was handed. */
    private static final class Ticket {
        private final String code;
        private final MoveKeys.Half half;
        private final Instant until;
        private boolean spent;
        private @Nullable Map<String, Object> handed;

        private Ticket(String code, MoveKeys.Half half, Instant until) {
            this.code = code;
            this.half = half;
            this.until = until;
        }
    }

    /** What a holder's ask came back with: the master's answer and what the home handed, or the refusal's words. */
    private record Asked(@NonNull Map<String, Object> answer, @Nullable Map<String, Object> handed,
                         @Nullable Microcopy refusal) {
    }

    /**
     * A word to a connection's home that the home (or the master between) did not hear, told again at the minute
     * check once it is due, until it is heard.
     *
     * @param to  the server a copy was passed on to, null for a let-go
     * @param app the code of the app whose move passed it on, null for a let-go
     */
    private record Unheard(@NonNull String op, @NonNull String code, @Nullable String to, @Nullable String app,
                           Backoff.@NonNull Attempts attempts, @NonNull Instant due) {

        /** @return the same word, due again after its next wait */
        @NonNull Unheard later() {
            Instant next = Now.instant().plus(this.attempts.next(null));
            return new Unheard(this.op, this.code, this.to, this.app, this.attempts, next);
        }
    }

    /** Whether the hooks passing a change of a connection on to its holders are installed. */
    private static boolean hooked;

    /**
     * Serves the master's hand-over orders to this server as a connection's home, installs this holder's asks, and
     * has a change or a delete of a connection this master is the home of reach its holders.
     */
    static synchronized void serve() {
        if (!PeerCalls.serves(SURFACE)) {
            PeerCalls.serve(SURFACE, ConnectionHandOvers.class, ConnectionHandOvers::carried);
        }
        HeldWhereUsed.SEAM.installSole(BRINGER);
        GitConnectionPicks.SEAM.installSole(GitPicks.INSTANCE);
        if (!hooked) {
            hooked = true;
            GitProviderModel.SCHEMA.addAfterSaveHook(save -> {
                Row row = save.getRow();
                if (row != null && !GitProviderModel.held(row) && !holders(row).isEmpty()) {
                    changedHere();
                }
            });
            GitProviderModel.SCHEMA.addAfterRemoveHook(removal -> changedHere());
        }
    }

    /**
     * Passes a change of a connection this server is the home of on to its holders once it committed: a master tells
     * them at once; a managed server's master hears of it at its sync, which tells them (ClusterRecords).
     */
    private static void changedHere() {
        if (LinkedServers.master() == null && !LinkedServers.all().isEmpty()) {
            Models.get(GitProviderModel.class).getResolvedDatasource().afterCommit(ConnectionHandOvers::changed);
        }
    }

    private static final HeldWhereUsed.Bringer BRINGER = ConnectionHandOvers::bring;

    /**
     * @return the id of the order a carried write to the managed server {@code server} goes with, null when the write
     *         names no Git connection and so can bring none
     */
    static @Nullable String orderFor(@NonNull Row server, PeerCalls.@NonNull Call call) {
        Set<String> codes = ConcurrentHashMap.newKeySet();
        collectCodes(call.body(), codes);
        if (codes.isEmpty()) {
            return null;
        }
        Instant now = Now.instant();
        ORDERS.values().removeIf(old -> now.isAfter(old.until()));
        String id = SecureTokens.randomToken(24);
        ORDERS.put(id, new Order(String.valueOf((Object) server.get(LinkedServerModel.ID)), call.caller().detach(),
            now.plus(LIFE), codes));
        return id;
    }

    /**
     * Spends the order {@code id} given to {@code install} on the connection {@code code}: once per connection the
     * write names, while the order lasts.
     *
     * @return the order, null for any other order, server or connection, and for one already brought under it
     */
    static @Nullable Order of(@Nullable String id, @NonNull String install, @Nullable Object code) {
        Order order = id == null ? null : ORDERS.get(id);
        String spelled = code instanceof String text ? canonicalCode(text) : null;
        return order == null || spelled == null || !order.install().equals(install)
            || Now.instant().isAfter(order.until()) || !order.codes().remove(spelled) ? null : order;
    }

    /** Adds every text of a call's arguments, nested ones included, that spells a Git connection's code. */
    private static void collectCodes(@Nullable Object value, @NonNull Set<String> codes) {
        if (value instanceof String text) {
            String spelled = canonicalCode(text);
            if (spelled != null) {
                codes.add(spelled);
            }
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(nested -> collectCodes(nested, codes));
        } else if (value instanceof Iterable<?> list) {
            list.forEach(nested -> collectCodes(nested, codes));
        }
    }

    /** @return the code as the cluster spells it when the text names a Git connection, null for any other text */
    private static @Nullable String canonicalCode(@NonNull String text) {
        Long number = GitProviderModel.CODE.number(text.strip());
        return number == null ? null : GitProviderModel.CODE.spell(number);
    }

    // --- The holder ---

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
        Row master = LinkedServers.master();
        if (master == null && LinkedServers.all().isEmpty() || MasterReach.onlyLooks()) {
            // Alone, or under a master that may bring nothing here: the code names nothing here, as it always did.
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("op", BRING);
        if (master != null) {
            String order = caller.principal() instanceof SpokenForPrincipal spoken ? spoken.order() : null;
            if (order == null) {
                throw Violations.ofForm(words("git_connection_bring_through_master").withArg("code", code)
                    .withArg("master", String.valueOf((Object) master.get(LinkedServerModel.NAME))));
            }
            body.put("order", order);
        }
        Asked asked = ask(code, body, caller);
        if (asked.refusal() != null) {
            throw Violations.ofForm(asked.refusal());
        }
        if (asked.handed() == null) {
            // A bring always hands one: deleted or current is an answer to a renewal only.
            throw Violations.ofForm(words("git_connection_bring_not_taken").withArg("code", code)
                .withArg("server", String.valueOf(asked.answer().get("home"))));
        }
        Microcopy unheld = land(code, asked);
        if (unheld != null) {
            throw Violations.ofForm(unheld);
        }
        // What the home said it handed is held here now under its code, or the write is refused in words that say so.
        if (!RecordCodes.namingNoRecord(GitProviderModel.MODEL_ID, Set.of(code)).isEmpty()) {
            Blast.log("GIT:", code, "was handed by", asked.answer().get("home"), "but is not held here");
            throw Violations.ofForm(words("git_connection_bring_nothing").withArg("code", code)
                .withArg("server", String.valueOf(asked.answer().get("home"))));
        }
        Blast.log("GIT:", code, "was brought here from", asked.answer().get("home"));
    }

    /**
     * Renews every copy this server holds from its home, after removing the copies nothing here names any more
     * (MovedConnections.dropUnheld): a copy whose version is not its home's any more is handed again whole, one its
     * home deleted is marked so (MovedConnections.markDeleted). Asked at every minute check, and at once when a
     * master says a connection changed.
     *
     * AIDEV-NOTE: one ask per held copy, each waiting at most a tool call's deadline; a copy whose home or master is
     * silent keeps what it holds until the next check.
     */
    static void renewHeld() {
        tellUnheard();
        MovedConnections.dropUnheld();
        List<Row> held = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () ->
            Models.get(GitProviderModel.class).find().noCache().where(GitProviderModel.HOME_TOKEN.isNotNull())
                .and(GitProviderModel.HOME_DELETED_AT.isNull()).and(GitProviderModel.LANDED_WITH.isNull()).all());
        for (Row copy : held) {
            String code = RecordCodes.codeUnjudged(GitProviderModel.MODEL_ID,
                String.valueOf((Object) copy.get(GitProviderModel.ID)));
            if (code != null) {
                renewOne(code, copy);
            }
        }
    }

    private static void renewOne(@NonNull String code, @NonNull Row copy) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("op", RENEW);
        body.put("version", copy.get(GitProviderModel.HOME_VERSION));
        Asked asked = ask(code, body, null);
        if (asked.refusal() != null) {
            // Its words, never a value of the connection: the copy stays as it is until the next check.
            Blast.log("GIT:", code, "was not renewed -", asked.refusal().key());
            return;
        }
        if (Boolean.TRUE.equals(asked.answer().get("deleted"))) {
            MovedConnections.markDeleted(copy.get(GitProviderModel.ID));
            Blast.log("GIT:", code, "was deleted on its home; the copy here is marked so");
            return;
        }
        if (asked.handed() != null) {
            Microcopy unheld = land(code, asked);
            Blast.log("GIT:", code, unheld == null ? "was renewed from its home" : "could not be renewed here");
        }
    }

    /**
     * Asks this server's master (or runs the master's part here when this server is the master) for the connection
     * {@code code}, under a fresh single-use ticket: the home hands it to this server straight while the ask waits.
     *
     * @param body   the op and what it asks with besides the ticket (an order, a version)
     * @param caller the person a bring runs for, null for this server's own renewal
     */
    private static @NonNull Asked ask(@NonNull String code, @NonNull Map<String, Object> body,
                                      @Nullable AccessContext caller) {
        String ticketText = SecureTokens.randomToken(32);
        String ticketKey = SecureTokens.sha256Hex(ticketText);
        Ticket ticket = new Ticket(code, MoveKeys.half(), Now.instant().plus(LIFE));
        prune();
        TICKETS.put(ticketKey, ticket);
        try {
            outsideTransactions();
            body.put("code", code);
            body.put("ticket", ticketText);
            body.put("half", ticket.half.wire());
            Row master = LinkedServers.master();
            Map<String, Object> answer;
            if (master == null) {
                answer = caller != null ? asked(caller, null, body) : ExecutionIdentity.supplyAsSystem(
                    HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () -> renewAsked(null, body));
            } else {
                String masterName = String.valueOf((Object) master.get(LinkedServerModel.NAME));
                LinkCalls.Answer called = LinkCalls.connection(master.get(LinkedServerModel.BASE_URL),
                    master.get(LinkedServerModel.LINK_KEY), body);
                if (!(called instanceof LinkCalls.Answered answered) || answered.status() != 200) {
                    return new Asked(Map.of(), null, words("git_connection_bring_master_silent")
                        .withArg("code", code).withArg("master", masterName));
                }
                answer = answered.body();
            }
            if (answer.get("refusal") instanceof String line) {
                Microcopy said = StoredRefusalWords.read(line);
                return new Asked(answer, null, said != null ? said : words("git_connection_bring_other_build")
                    .withArg("code", code).withArg("server", LinkedServers.ownName()));
            }
            Map<String, Object> handed;
            synchronized (ticket) {
                handed = ticket.handed;
                ticket.handed = null;
            }
            Microcopy stranger = handed == null ? null : notFromHome(code, handed, answer);
            if (stranger != null) {
                return new Asked(answer, null, stranger);
            }
            if (handed == null && !Boolean.TRUE.equals(answer.get("deleted"))
                    && !Boolean.TRUE.equals(answer.get("current"))) {
                return new Asked(answer, null, words("git_connection_bring_not_taken").withArg("code", code)
                    .withArg("server", String.valueOf(answer.get("home"))));
            }
            if (handed != null) {
                // The name its copy keeps is the one the master told, never the one its home gives itself.
                handed = new LinkedHashMap<>(handed);
                handed.put("@home_name", answer.get("home"));
            }
            return new Asked(answer, handed, null);
        } finally {
            TICKETS.remove(ticketKey);
        }
    }

    /**
     * @return the refusal of a handed connection that came from another server than the home the master names
     *         ({@code home_token}, from its own link row), null when it came from that home
     */
    static @Nullable Microcopy notFromHome(@NonNull String code, @NonNull Map<String, Object> handed,
                                           @NonNull Map<String, Object> answer) {
        Object named = answer.get("home_token");
        return named instanceof String home && home.equals(handed.get("@home")) ? null
            : words("git_connection_bring_not_from_home").withArg("code", code)
                .withArg("server", String.valueOf(answer.get("home")));
    }

    /**
     * Holds here what the home handed: in one transaction, inside a landing's scope, so the copy keeps its home's
     * reach; a home told it was taken while it could not be stored is told this server let go of it again.
     *
     * @return the refusal's words when it could not be stored, null once it is held
     */
    private static @Nullable Microcopy land(@NonNull String code, @NonNull Asked asked) {
        Map<String, Object> handed = Objects.requireNonNull(asked.handed(), "a handed connection");
        try {
            ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES,
                () -> OperatorTrustedWrites.landing(() -> Models.get(GitProviderModel.class)
                    .getResolvedDatasource().inTransaction(() -> MovedConnections.hold(handed, null))));
            heldAgain(code);
            return null;
        } catch (RuntimeException unheld) {
            // Its kind alone: a refusal's words could quote a value of the connection.
            Blast.log("GIT:", code, "could not be held here:", unheld.getClass().getSimpleName());
            letGo(List.of(code));
            return words("git_connection_bring_not_taken").withArg("code", code)
                .withArg("server", LinkedServers.ownName());
        }
    }

    /**
     * Tells each home of the connections the codes name that this server holds no copy of it any more, so its
     * held_by follows: through the master, or straight when this server is the master.
     */
    static void letGo(@NonNull List<String> codes) {
        tellHomes(HOLDER_LEFT, codes, null, null);
    }

    /**
     * Tells each home of the connections the codes name that this server, which holds them (as their home or a
     * holder), passed them on to the server {@code to} inside the move of the app {@code app} it landed, so that
     * server renews them too; the master lets it through only for a move it ticketed (AppMoveOrders.passable).
     */
    static void passed(@NonNull List<String> codes, @NonNull String to, @NonNull String app) {
        tellHomes(HOLDER_ADDED, codes, to, app);
    }

    /** The op of a holder telling a home it let go of its copy. */
    static final String HOLDER_LEFT = "let_go";

    /** The op of a holder telling a home it passed its copy on to another server. */
    static final String HOLDER_ADDED = "pass";

    private static void tellHomes(@NonNull String op, @NonNull List<String> codes, @Nullable String to,
                                  @Nullable String app) {
        for (String code : codes) {
            String key = op + "\n" + code + "\n" + to + "\n" + app;
            if (told(op, code, to, app)) {
                UNHEARD.remove(key);
                continue;
            }
            Backoff.Attempts attempts = RETOLD.attempts();
            UNHEARD.put(key, new Unheard(op, code, to, app, attempts, Now.instant().plus(attempts.next(null))));
            Blast.log("GIT: the home of", code, "did not hear what became of it here -", op,
                "- told again at a later check");
        }
    }

    /** Tells again each word a home did not hear whose wait is over; one still unheard waits longer. */
    private static void tellUnheard() {
        Instant now = Now.instant();
        for (Map.Entry<String, Unheard> entry : List.copyOf(UNHEARD.entrySet())) {
            Unheard word = entry.getValue();
            if (now.isBefore(word.due())) {
                continue;
            }
            if (told(word.op(), word.code(), word.to(), word.app())) {
                UNHEARD.remove(entry.getKey(), word);
                Blast.log("GIT: the home of", word.code(), "heard what became of it here -", word.op());
            } else {
                UNHEARD.replace(entry.getKey(), word, word.later());
            }
        }
    }

    /**
     * Drops a let-go of the connection {@code code} not heard yet: this server holds a copy of it again, so telling
     * its home it let go would take this server out of its held_by while it holds one.
     */
    static void heldAgain(@NonNull String code) {
        UNHEARD.remove(HOLDER_LEFT + "\n" + code + "\n" + null + "\n" + null);
    }

    /** @return whether the connection's home heard the word: through the master, or straight on the master */
    private static boolean told(@NonNull String op, @NonNull String code, @Nullable String to, @Nullable String app) {
        if (Pace.heldClaim() != null) {
            // Never a call to another server inside a transaction: told again at the next check, outside it.
            return false;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("op", op);
        body.put("code", code);
        if (to != null) {
            body.put("to", to);
            body.put("app", app);
        }
        Row master = LinkedServers.master();
        if (master == null) {
            return LinkedServers.all().isEmpty() || !Boolean.TRUE.equals(ExecutionIdentity.supplyAsSystem(
                HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () -> holdersAsked(null, body)).get(UNHEARD_MARK));
        }
        LinkCalls.Answer said = LinkCalls.connection(master.get(LinkedServerModel.BASE_URL),
            master.get(LinkedServerModel.LINK_KEY), body);
        return said instanceof LinkCalls.Answered answered && answered.status() == 200
            && !Boolean.TRUE.equals(answered.body().get(UNHEARD_MARK));
    }

    /** The mark of the master's answer to a word for a home it could not pass on: the home did not hear it. */
    private static final String UNHEARD_MARK = "unheard";

    /** @return whether the op is one of a holder telling a home who holds a connection */
    static boolean holdersOp(@Nullable Object op) {
        return HOLDER_LEFT.equals(op) || HOLDER_ADDED.equals(op);
    }

    /**
     * The holder's side of the wire: takes the connection a home sealed for a ticket this server minted, once, for
     * the ask that minted it to land after its master named the sender as the connection's home.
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
        if (body == null || !(body.get("sealed") instanceof String sealed)
                || !(body.get("from") instanceof String from)) {
            return refused(conduit, 400, "body");
        }
        MoveKeys.Derived keys = MoveKeys.derive(ticket.half.own(),
            body.get("half") instanceof String half ? half : null, ticketText);
        synchronized (ticket) {
            if (ticket.spent) {
                return refused(conduit, 403, "spent");
            }
            if (!ticket.code.equals(body.get("code")) || keys == null || !SecureTokens.constantTimeEquals(
                    keys.proof(handProof(ticketText, ticket.code, from, sealed)), String.valueOf(body.get("proof")))) {
                return refused(conduit, 403, "proof");
            }
            byte[] opened = keys.open(sealed, bound(ticketText, ticket.code, from));
            Object wire;
            try {
                wire = opened == null ? null : Zenit.DRY.parse(new String(opened, StandardCharsets.UTF_8));
            } catch (RuntimeException unreadable) {
                wire = null;
            }
            // The sender's identity is sealed with it: a wire naming another home than the one that sealed it is none.
            if (!(wire instanceof Map<?, ?> carried) || !ticket.code.equals(carried.get("@code"))
                    || !from.equals(carried.get("@home"))) {
                return refused(conduit, 403, "proof");
            }
            ticket.spent = true;
            @SuppressWarnings("unchecked")
            Map<String, Object> connection = (Map<String, Object>) carried;
            ticket.handed = connection;
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("received", true);
        answer.put("token", ControllerIdentity.token());
        return new JsonResult<>(answer);
    }

    // --- The master ---

    /**
     * The master's side: has the home of the connection a holder asks for hand it there, as the person the holder's
     * carried call speaks for.
     *
     * @param holder the managed server asking, null for this server itself
     * @return {@code handed}, {@code home} (its name) and {@code home_token} (its controller identity, from this
     *         master's own link row), or {@code refusal}: the words
     */
    static @NonNull Map<String, Object> asked(@NonNull AccessContext caller, @Nullable Row holder,
                                              @NonNull Map<String, Object> body) {
        Map<String, Object> give = forHome(holder, body, "give");
        if (give.containsKey("refusal")) {
            return give;
        }
        Row homeRow = homeRow(String.valueOf(body.get("code")), holder, caller);
        if (homeRow == null) {
            return named(give(give, caller), null, holder);
        }
        if (homeRow.get(LinkedServerModel.ID) == null) {
            return refusal(words("git_connection_bring_unknown").withArg("code", String.valueOf(body.get("code"))));
        }
        String code = String.valueOf(body.get("code"));
        String homeName = homeName(homeRow, holder);
        LinkState home = LinkState.of(LinkedServers.askedIfSilent(homeRow));
        CarriedCallRefusal protocol = home.refusesCalls();
        if (protocol != null) {
            // The home speaks another link protocol: said in the words of every call carried there.
            return refusal(protocol.message(homeName));
        }
        if (home != LinkState.REACHABLE) {
            return refusal(words("git_connection_bring_home_silent").withArg("code", code).withArg("server", homeName));
        }
        PeerCalls.Answer carried = PeerCalls.carry(String.valueOf((Object) homeRow.get(LinkedServerModel.ID)),
            new PeerCalls.Call(SURFACE, give, caller, true));
        if (carried instanceof PeerCalls.Answered answered) {
            return named(answered.body(), homeRow, holder);
        }
        // A home that stopped answering on the way is said as one that does not answer, in this hand-over's words:
        // asked once now, as a person's order asks a server it doubts.
        Row now = LinkedServers.check(homeRow);
        return LinkState.of(now) == LinkState.REACHABLE
            ? refusal(holder == null ? ((PeerCalls.Refused) carried).words()
                : ServerSight.wordsToOthers(homeRow, ((PeerCalls.Refused) carried).words()))
            : refusal(words("git_connection_bring_home_silent").withArg("code", code).withArg("server", homeName));
    }

    /**
     * The master's side of a holder's renewal: asks the connection's home, as this master's own work, whether the
     * version the holder holds is still its own, and has it hand the connection over again when not.
     *
     * @param holder the managed server asking, null for this server itself
     * @return {@code current}, {@code deleted} or {@code handed}, with {@code home} and {@code home_token}; or
     *         {@code refusal}
     */
    static @NonNull Map<String, Object> renewAsked(@Nullable Row holder, @NonNull Map<String, Object> body) {
        Map<String, Object> renew = forHome(holder, body, RENEW);
        if (renew.containsKey("refusal")) {
            return renew;
        }
        renew.put("version", body.get("version"));
        String code = String.valueOf(body.get("code"));
        Row homeRow = homeRow(code, holder, null);
        if (homeRow == null) {
            return named(renew(renew), null, holder);
        }
        if (homeRow.get(LinkedServerModel.ID) == null) {
            return refusal(words("git_connection_bring_unknown").withArg("code", code));
        }
        LinkCalls.Answer said = LinkCalls.renewal(homeRow.get(LinkedServerModel.BASE_URL),
            homeRow.get(LinkedServerModel.LINK_KEY), renew);
        if (!(said instanceof LinkCalls.Answered answered) || answered.status() != 200) {
            return refusal(words("git_connection_bring_home_silent").withArg("code", code)
                .withArg("server", homeName(homeRow, holder)));
        }
        return named(answered.body(), homeRow, holder);
    }

    /**
     * The master's side of a holder telling a home who holds a connection: it let go of its copy, or passed it on to
     * another server of this cluster. The holder's identity is this master's link row's, never its word; the server
     * it passed a copy to must be one this master knows.
     */
    static @NonNull Map<String, Object> holdersAsked(@Nullable Row holder, @NonNull Map<String, Object> body) {
        String op = HOLDER_ADDED.equals(body.get("op")) ? HOLDER_ADDED : HOLDER_LEFT;
        Map<String, Object> told = forHome(holder, body, op);
        if (told.containsKey("refusal")) {
            return told;
        }
        if (op.equals(HOLDER_ADDED)) {
            // Only inside a move this master ticketed, of that app from that server to that one, once per connection:
            // anything else would let a holder add any server as one the home renews its secret for.
            String from = holder == null ? ControllerIdentity.token()
                : String.valueOf((Object) holder.get(LinkedServerModel.REMOTE_TOKEN));
            if (!(body.get("to") instanceof String to) || !knownServer(to) || !(body.get("app") instanceof String app)
                    || !AppMoveOrders.passable(from, to, app, String.valueOf(body.get("code")))) {
                return refusal(words("git_connection_pass_unknown").withArg("code", String.valueOf(body.get("code")))
                    .withArg("server", String.valueOf(told.get("server"))));
            }
            told.put("to", to);
            told.put("app", app);
        }
        Row homeRow = homeRow(String.valueOf(body.get("code")), null, null);
        Map<String, Object> heard;
        if (homeRow == null) {
            heard = holders(told);
        } else if (homeRow.get(LinkedServerModel.ID) == null) {
            return Map.of("held", false);
        } else {
            LinkCalls.Answer said = LinkCalls.renewal(homeRow.get(LinkedServerModel.BASE_URL),
                homeRow.get(LinkedServerModel.LINK_KEY), told);
            if (!(said instanceof LinkCalls.Answered answered) || answered.status() != 200) {
                return Map.of("held", false, UNHEARD_MARK, true);
            }
            heard = answered.body();
        }
        if (op.equals(HOLDER_ADDED)) {
            AppMoveOrders.passSpent(String.valueOf(told.get("token")), String.valueOf(told.get("to")),
                String.valueOf(told.get("app")), String.valueOf(body.get("code")));
        }
        return heard;
    }

    /** @return whether the controller identity is this server's or one of a server it is linked to */
    private static boolean knownServer(@NonNull String token) {
        if (token.equals(ControllerIdentity.token())) {
            return true;
        }
        for (Row server : LinkedServers.all()) {
            if (token.equals(server.get(LinkedServerModel.REMOTE_TOKEN))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tells each server this master manages that holds copies to renew them now, and renews this master's own: a
     * connection of the cluster changed (a sync took a changed kind of Git connections, or one of this master's own
     * changed). Runs in the background; a server that does not answer renews at its next minute check.
     */
    static void changed() {
        try {
            RENEWALS.get().runAsync(() -> {
                for (Row server : LinkedServers.all()) {
                    if (LinkedServers.roleOf(server) == LinkRole.MANAGES && !LinkedServers.stopsSending(server)) {
                        LinkCalls.renewal(server.get(LinkedServerModel.BASE_URL),
                            server.get(LinkedServerModel.LINK_KEY), Map.of("op", OP_CHECK));
                    }
                }
                renewHeld();
            });
        } catch (IllegalStateException stopping) {
            Blast.log("GIT: the runtime stops; the holders renew at their next minute check");
        }
    }

    /** Has this server, as a holder, renew its copies in the background: its master said a connection changed. */
    static void renewSoon() {
        try {
            RENEWALS.get().runAsync(ConnectionHandOvers::renewHeld);
        } catch (IllegalStateException stopping) {
            Blast.log("GIT: the runtime stops; the copies here renew at the next minute check");
        }
    }

    /**
     * @return what the master sends a home for a holder's ask, the holder's address and identity from this master's
     *         own link row (this server's own for itself); or {@code refusal} for an ask it cannot read
     */
    private static @NonNull Map<String, Object> forHome(@Nullable Row holder, @NonNull Map<String, Object> body,
                                                        @NonNull String op) {
        boolean letGo = holdersOp(op);
        if (!(body.get("code") instanceof String code) || (!letGo && (!(body.get("ticket") instanceof String)
                || !(body.get("half") instanceof String)))) {
            return refusal(words("git_connection_bring_other_build").withArg("code", String.valueOf(body.get("code")))
                .withArg("server", LinkedServers.ownName()));
        }
        Map<String, Object> sent = new LinkedHashMap<>();
        sent.put("op", op);
        sent.put("code", code);
        if (!letGo) {
            sent.put("ticket", body.get("ticket"));
            sent.put("half", body.get("half"));
            // Where the holder is and who it is: from this master's own link row, never the holder's word.
            sent.put("address", holder == null ? ExternalUrls.configuredBase()
                : holder.get(LinkedServerModel.BASE_URL));
        }
        sent.put("token", holder == null ? ControllerIdentity.token() : holder.get(LinkedServerModel.REMOTE_TOKEN));
        sent.put("server", holder == null ? LinkedServers.ownName() : ServerSight.nameToOthers(holder));
        return sent;
    }

    /**
     * @param asker the person it is asked for, null for the servers' own renewals
     * @return the managed server that is the home of the connection {@code code}: null when this master is its home,
     *         and the same for one on a server the asker is not shown, so it is answered here as a code naming
     *         nothing; an empty row for a code no linked server (or the asking holder itself) can be the home of
     */
    private static @Nullable Row homeRow(@NonNull String code, @Nullable Row holder, @Nullable AccessContext asker) {
        String home;
        try {
            home = asker == null ? CodeHomes.peerOf(code) : CodeHomes.peerOf(code, asker);
        } catch (DomainRefusal unknown) {
            return Models.get(LinkedServerModel.class).createEmptyRow();
        }
        if (home == null) {
            return null;
        }
        String holderLink = holder == null ? null : String.valueOf((Object) holder.get(LinkedServerModel.ID));
        for (Row server : LinkedServers.all()) {
            if (home.equals(String.valueOf((Object) server.get(LinkedServerModel.ID))) && !home.equals(holderLink)
                    && LinkedServers.roleOf(server) == LinkRole.MANAGES) {
                return server;
            }
        }
        return Models.get(LinkedServerModel.class).createEmptyRow();
    }

    /** @return the name of a connection's home, as this master tells the server asking; null asks for this master */
    private static @NonNull String homeName(@NonNull Row homeRow, @Nullable Row holder) {
        return holder == null ? homeRow.get(LinkedServerModel.NAME) : ServerSight.nameToOthers(homeRow);
    }

    /**
     * @return the home's answer, with the home's name and controller identity as this master knows them; a refusal the
     *         home said without a name the server asking is not told
     */
    private static @NonNull Map<String, Object> named(@NonNull Map<String, Object> answer, @Nullable Row homeRow,
                                                      @Nullable Row holder) {
        Map<String, Object> named = new LinkedHashMap<>(answer);
        named.put("home", homeRow == null ? LinkedServers.ownName() : homeName(homeRow, holder));
        if (homeRow != null && holder != null && answer.get("refusal") instanceof String line) {
            Microcopy said = StoredRefusalWords.read(line);
            if (said != null) {
                named.put("refusal", StoredRefusalWords.line(ServerSight.wordsToOthers(homeRow, said)));
            }
        }
        named.put("home_token", homeRow == null ? ControllerIdentity.token()
            : homeRow.get(LinkedServerModel.REMOTE_TOKEN));
        return named;
    }

    // --- The home ---

    /** The surface's answer on a connection's home: the hand-over the master ordered, as the person it speaks for. */
    private static @Nullable Map<String, Object> carried(@NonNull Map<String, Object> body,
                                                         @NonNull AccessContext person) {
        return "give".equals(body.get("op")) ? give(body, person) : null;
    }

    /**
     * The home's side: seals the connection the order names for the holder and sends it there straight, when the
     * person may use it here.
     *
     * @return {@code handed}, or {@code refusal}: the words
     */
    static @NonNull Map<String, Object> give(@NonNull Map<String, Object> order, @NonNull AccessContext person) {
        String code = String.valueOf(order.get("code"));
        Row connection = ownConnection(code);
        if (connection == null) {
            return refusal(words("git_connection_bring_unknown").withArg("code", code));
        }
        // The person's right, judged here where its grants live: the connection must be one the picker offers them.
        String key = String.valueOf((Object) connection.get(GitProviderModel.ID));
        RecordSource<?> source = RecordSourceRegistry.INSTANCE.byId(GitProviderModel.MODEL_ID);
        boolean mayUse = source != null && ExecutionIdentity.supply(ExecutionIdentity.caller(person,
            CallerChannel.of(person)), () -> !source.resolveRows(Set.of(key), null, person).isEmpty());
        if (!mayUse) {
            return refusal(words("git_connection_bring_not_yours").withArg("code", code));
        }
        return handTo(connection, order);
    }

    /**
     * The home's side of a renewal: the connection again when the holder, one it handed it to, holds another version
     * of it; {@code current} when it holds this one, {@code deleted} when this server holds it no more.
     */
    static @NonNull Map<String, Object> renew(@NonNull Map<String, Object> order) {
        String code = String.valueOf(order.get("code"));
        Row stored = storedConnection(code);
        if (stored == null && RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code) != null) {
            // Its code named a connection of this server, whose row is gone: deleted here. Who held it is gone with
            // its row, so this is said to whoever asks; it tells only that the code once named one here.
            return Map.of("deleted", true);
        }
        // One answer for every server it was not handed to, whether the code names nothing here, a copy held here or
        // a connection of this server: it tells nothing of where the code is or who holds it.
        if (stored == null || GitProviderModel.held(stored)
                || !holders(stored).contains(String.valueOf(order.get("token")))) {
            return refusal(words("git_connection_renew_not_holder").withArg("code", code)
                .withArg("server", LinkedServers.ownName()));
        }
        Row connection = stored;
        Map<String, Object> wire = MovedConnections.sealable(connection);
        if (wire != null && Objects.equals(wire.get("@version"), order.get("version"))) {
            return Map.of("current", true);
        }
        return handTo(connection, order);
    }

    /**
     * The home's side of a holder telling who holds a connection: a holder that let go leaves its held_by; a server a
     * holder (or this home) passed it on to joins it, so it is renewed too.
     */
    static @NonNull Map<String, Object> holders(@NonNull Map<String, Object> order) {
        Row connection = ownConnection(String.valueOf(order.get("code")));
        if (connection == null) {
            return Map.of("held", false);
        }
        String token = String.valueOf(order.get("token"));
        List<String> holders = new ArrayList<>(holders(connection));
        boolean changed;
        if (HOLDER_ADDED.equals(order.get("op"))) {
            // Only a server that holds it (or this home itself) passes it on.
            String to = String.valueOf(order.get("to"));
            boolean holds = holders.contains(token) || token.equals(ControllerIdentity.token());
            changed = holds && !to.equals(ControllerIdentity.token()) && !holders.contains(to) && holders.add(to);
        } else {
            changed = holders.remove(token);
        }
        if (changed) {
            ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () ->
                Models.get(GitProviderModel.class).find()
                    .where(GitProviderModel.ID.eq(connection.get(GitProviderModel.ID)))
                    .assign(GitProviderModel.HELD_BY, holders).updateAll());
        }
        return Map.of("held", changed);
    }

    /** @return the connection this server is the home of that the code names, null for none or a copy held here */
    private static @Nullable Row ownConnection(@NonNull String code) {
        Row connection = storedConnection(code);
        // Only the home hands a connection over: a copy held here is never passed on.
        return connection == null || GitProviderModel.held(connection) ? null : connection;
    }

    /** @return the connection or copy stored here under the code, null for none */
    private static @Nullable Row storedConnection(@NonNull String code) {
        String key = RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code);
        return key == null ? null : ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES,
            () -> Models.get(GitProviderModel.class).find().noCache()
                .where(GitProviderModel.ID.eq(Integer.valueOf(key))).first());
    }

    /**
     * Seals the connection for the holder the order names and posts it there straight, then records that holder.
     *
     * @return {@code handed}, or {@code refusal} when the holder did not take it
     */
    private static @NonNull Map<String, Object> handTo(@NonNull Row connection, @NonNull Map<String, Object> order) {
        outsideTransactions();
        String code = String.valueOf(order.get("code"));
        String server = String.valueOf(order.get("server"));
        if (!(order.get("ticket") instanceof String ticket) || !(order.get("half") instanceof String half)
                || !(order.get("address") instanceof String address) || !(order.get("token") instanceof String token)) {
            return refusal(words("git_connection_bring_other_build").withArg("code", code)
                .withArg("server", LinkedServers.ownName()));
        }
        Map<String, Object> wire = MovedConnections.sealable(connection);
        MoveKeys.Half own = MoveKeys.half();
        MoveKeys.Derived keys = MoveKeys.derive(own.own(), half, ticket);
        if (wire == null || keys == null) {
            return refusal(words("git_connection_bring_other_build").withArg("code", code).withArg("server", server));
        }
        // The holder keeps the name its master tells it for this home, and is sent none from here.
        wire.remove("@home_name");
        String from = ControllerIdentity.token();
        String sealed = keys.seal(Zenit.DRY.stringify(wire).getBytes(StandardCharsets.UTF_8),
            bound(ticket, code, from));
        Map<String, Object> hand = new LinkedHashMap<>();
        hand.put("code", code);
        hand.put("from", from);
        hand.put("half", own.wire());
        hand.put("sealed", sealed);
        hand.put("proof", keys.proof(handProof(ticket, code, from, sealed)));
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
        return Map.of("handed", true);
    }

    /** @return the controller identities of the servers the connection was handed to, in the order it was */
    static @NonNull List<String> holders(@NonNull Row connection) {
        List<String> held = connection.get(GitProviderModel.HELD_BY);
        return held == null ? List.of() : List.copyOf(new LinkedHashSet<>(held));
    }

    /** Adds the holder to the servers the connection {@code id} was handed to, once. */
    private static void recordHolder(int id, @NonNull String holder) {
        ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES, () -> {
            Row stored = Models.get(GitProviderModel.class).find().noCache()
                .where(GitProviderModel.ID.eq(id)).first();
            List<String> holders = new ArrayList<>(stored == null ? List.of() : holders(stored));
            if (!holders.contains(holder)) {
                holders.add(holder);
                Models.get(GitProviderModel.class).find().where(GitProviderModel.ID.eq(id))
                    .assign(GitProviderModel.HELD_BY, holders).updateAll();
            }
            return null;
        });
    }

    /** @return what one hand-over's sealed connection is bound to: its ticket, its code and the home that sealed it */
    private static @NonNull String bound(@NonNull String ticket, @NonNull String code, @NonNull String from) {
        return "git connection\n" + ticket + "\n" + code + "\n" + from;
    }

    /** @return what the proof of holding a hand-over's keys is made over */
    private static @NonNull String handProof(@NonNull String ticket, @NonNull String code, @NonNull String from,
                                             @NonNull String sealed) {
        return "hand\n" + ticket + "\n" + code + "\n" + from + "\n" + SecureTokens.sha256Hex(sealed);
    }

    private static void prune() {
        Instant now = Now.instant();
        TICKETS.values().removeIf(ticket -> now.isAfter(ticket.until));
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.VIOLATIONS.of(key);
    }

    /**
     * @throws IllegalStateException while this thread holds a transaction (Pace.heldClaim): a call to another server
     *         never runs inside one, which would hold its rows and locks for as long as that server takes
     */
    private static void outsideTransactions() {
        String claim = Pace.heldClaim();
        if (claim != null) {
            throw new IllegalStateException("A Git connection's hand-over calls another server while holding " + claim);
        }
    }

    /**
     * The master's side of a server leaving the cluster: tells every server it still manages that the server whose
     * controller identity is {@code home} left, so each makes the copies it holds of that server's connections its
     * own (MovedConnections.adoptHeld); the master's own copies became its own as the link ended. Asked after the
     * link's removal committed; a server that does not hear it keeps its copies as they are, read-only, and they keep
     * building.
     *
     * @return how many servers heard it
     */
    static int homeLeft(@NonNull String home) {
        int heard = 0;
        for (Row server : LinkedServers.all()) {
            if (LinkedServers.roleOf(server) == LinkRole.MANAGES && !LinkedServers.stopsSending(server)
                    && !home.equals(server.get(LinkedServerModel.REMOTE_TOKEN))) {
                LinkCalls.Answer said = LinkCalls.renewal(server.get(LinkedServerModel.BASE_URL),
                    server.get(LinkedServerModel.LINK_KEY), Map.of("op", HOME_LEFT, "home", home));
                if (said instanceof LinkCalls.Answered answered && answered.status() == 200) {
                    heard++;
                } else {
                    Blast.log("GIT:", server.get(LinkedServerModel.NAME), "did not hear that a home left the cluster;"
                        + " its copies stay read-only and keep building");
                }
            }
        }
        return heard;
    }

    /** The op of a master telling a server it manages that a home of connections left the cluster. */
    static final String HOME_LEFT = "home_left";

    /** The op of a holder asking its master to have a connection brought to it, under a carried write's order. */
    static final String BRING = "bring";

    /** The op of a holder asking its master to have its copy renewed, and of the master asking the home to renew it. */
    static final String RENEW = "renew";

    /** The op of a master asking a server it manages to renew the copies it holds now. */
    static final String OP_CHECK = "check";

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
        UNHEARD.clear();
    }
}
