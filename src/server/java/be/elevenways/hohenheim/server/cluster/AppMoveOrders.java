package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.mcp.HohenheimDataTools;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpCarriedCalls;
import be.elevenways.zenit.ai.server.mcp.host.McpCodeTool;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.http.ExternalUrls;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.server.peer.PeerCalls;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The master's word for a move between servers: the order it gives with the one carried call that moves an app, and
 * what it does at a managed server's asking under that order (the ticket of the server the app moves to, the
 * repointing of the moved addresses) or after it (how the move stands there).
 *
 * AIDEV-NOTE: an order is made only for a carried call of the move operation itself ({@link #orderFor}), and binds
 * what the master knows: the app's code (its kept record of the asked app), the server the app leaves (the link the
 * call goes to), the server it moves to (as the master resolved the call's input), the app's site addresses (its kept
 * site records) and both servers' public addresses. A ticket is ordered only for exactly that code and target, and a
 * repointing touches only those addresses, from the source's address to the target's. From the source's own words
 * the master trusts only what it cannot know: the app's settings, folders and their measured size, runtime image and
 * half of the move's keys, each judged again by the target. Orders live in this process alone, each buys one ticket
 * and one repointing within {@link #LIFE}; a restarted master forgets them, and a move asked before fails at its
 * ticket, before the app stops.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class AppMoveOrders {

    /** How long an order waits for its ticket and repointing. */
    static final Duration LIFE = Duration.ofMinutes(30);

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
                 @NonNull Set<String> names, @Nullable String fromV4, @Nullable String fromV6,
                 @NonNull Map<String, String> to, @NonNull AtomicBoolean ticketed, @NonNull AtomicBoolean repointed) {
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
        PeerRecords.KeptRecord kept = asked.key() != null ? PeerRecords.read(peer, InstanceModel.MODEL_ID, asked.key())
            : PeerRecords.byCodes(peer, spellings(asked.code())).stream()
                .filter(record -> record.model().equals(InstanceModel.MODEL_ID)).findFirst().orElse(null);
        if (kept == null || kept.code() == null) {
            return new Ordered(null, HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_app_unknown"));
        }
        String key = kept.key();
        KeptRow app = PeerRecords.row(Models.get(InstanceModel.class), peer, kept);
        Target target = target(asked.target());
        String source = String.valueOf((Object) server.get(LinkedServerModel.REMOTE_TOKEN));
        Microcopy refused = targetRefusal(target, asked.target(), source);
        if (refused != null) {
            return new Ordered(null, refused);
        }
        Integer hostId = app.get(InstanceModel.HOST_ID);
        Row host = null;
        for (KeptRow row : PeerRecords.rowsOf(peer, Models.get(HostModel.class))) {
            if (Objects.equals(row.get(HostModel.ID), hostId)) {
                host = row;
            }
        }
        Set<Integer> sites = new HashSet<>();
        for (KeptRow site : PeerRecords.rowsOf(peer, Models.get(SiteModel.class))) {
            if (Objects.equals(site.get(SiteModel.INSTANCE_ID), Integer.valueOf(key))
                    && !SiteModel.SOFT_DELETE.isTrashed(site)) {
                sites.add(site.get(SiteModel.ID));
            }
        }
        Set<String> names = new LinkedHashSet<>();
        for (KeptRow domain : PeerRecords.rowsOf(peer, Models.get(SiteDomainModel.class))) {
            if (sites.contains(domain.get(SiteDomainModel.SITE_ID)) && domain.get(SiteDomainModel.HOSTNAME) != null) {
                names.add(String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME)).toLowerCase(Locale.ROOT));
            }
        }
        String id = remember(new Order(String.valueOf((Object) server.get(LinkedServerModel.ID)),
            call.caller().detach(), Now.instant().plus(LIFE), kept.code(),
            String.valueOf((Object) app.get(InstanceModel.NAME)), String.valueOf((Object) app.get(InstanceModel.KIND)),
            source, Objects.requireNonNull(target), names, host == null ? null : host.get(HostModel.PUBLIC_IPV4),
            host == null ? null : host.get(HostModel.PUBLIC_IPV6), new ConcurrentHashMap<>(), new AtomicBoolean(),
            new AtomicBoolean()));
        return new Ordered(id, null);
    }

    /** The order of a move of this server's own app, from what this server stores; its id is given to "". */
    static @NonNull Ordered own(int appId, @NonNull String named, @NonNull AccessContext caller) {
        Row app = Models.get(InstanceModel.class).findById(appId);
        String code = RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(appId));
        if (app == null || code == null) {
            return new Ordered(null, HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_app_unknown"));
        }
        Target target = target(named);
        Microcopy refused = targetRefusal(target, named, ControllerIdentity.token());
        if (refused != null) {
            return new Ordered(null, refused);
        }
        Row host = Models.get(HostModel.class).findById(app.get(InstanceModel.HOST_ID));
        Set<String> names = new LinkedHashSet<>(MovedSites.hostnames(MovedSites.carry(appId)));
        String id = remember(new Order("", caller.detach(), Now.instant().plus(LIFE), code,
            String.valueOf((Object) app.get(InstanceModel.NAME)), String.valueOf((Object) app.get(InstanceModel.KIND)),
            ControllerIdentity.token(), Objects.requireNonNull(target), names,
            host == null ? null : host.get(HostModel.PUBLIC_IPV4), host == null ? null : host.get(HostModel.PUBLIC_IPV6),
            new ConcurrentHashMap<>(), new AtomicBoolean(), new AtomicBoolean()));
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
     * Answers a step of a move under its order: the ticket once, then the repointing once.
     *
     * @return the step's answer; {@code refusal} with the words for a step this order does not buy
     */
    static @NonNull Map<String, Object> asked(@NonNull Order order, @NonNull Map<String, Object> body) {
        return switch (String.valueOf(body.get("op"))) {
            case "ticket" -> order.ticketed().getAndSet(true) ? refusal("move_server_order_spent")
                : ticket(order, body);
            case "repoint" -> !order.ticketed().get() || order.repointed().getAndSet(true)
                ? refusal("move_server_order_spent") : repoint(order, body);
            default -> refusal("move_server_other_build");
        };
    }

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
        Target asked = target(plan.get("server"));
        if (asked == null || !asked.token().equals(order.target().token())) {
            return refusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_order_other_server")
                .withArg("server", order.target().name()));
        }
        Target target = order.target();
        Map<String, Object> receive = new LinkedHashMap<>();
        for (String trusted : List.of("settings", "declares_volumes", "folder_bytes", "runtime_image", "half")) {
            receive.put(trusted, plan.get(trusted));
        }
        receive.put("op", "receive");
        receive.put("code", order.code());
        receive.put("name", order.name());
        receive.put("kind", order.kind());
        receive.put("hostnames", List.copyOf(order.names()));
        receive.put("source", order.source());
        Map<String, Object> answer = new LinkedHashMap<>();
        if (target.row() == null) {
            answer.putAll(AppMoveReceiver.receive(receive, order.caller()));
        } else {
            Microcopy unavailable = unavailable(target.row());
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
        if (!answer.containsKey("refusal")) {
            putTo(order, "ipv4", answer.get("ipv4"));
            putTo(order, "ipv6", answer.get("ipv6"));
            answer.put("address", target.address());
            answer.put("token", target.token());
        }
        answer.put("server", target.name());
        return answer;
    }

    private static void putTo(@NonNull Order order, @NonNull String family, @Nullable Object address) {
        if (address instanceof String text && !text.isBlank()) {
            order.to().put(family, text);
        }
    }

    /**
     * Repoints the moved addresses on this server and every server it manages, as the order's caller: only names
     * the order holds, from the source's address to the target's as the master knows them.
     *
     * @return {@code repointed}: the names some server repointed; or {@code refusal} naming an address the order
     *         does not hold
     */
    private static @NonNull Map<String, Object> repoint(@NonNull Order order, @NonNull Map<String, Object> body) {
        List<String> names = new ArrayList<>();
        for (String name : MovedSites.strings(body.get("names"))) {
            String spelled = name.toLowerCase(Locale.ROOT);
            if (!order.names().contains(spelled)) {
                return refusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_order_other_address")
                    .withArg("address", name));
            }
            names.add(spelled);
        }
        Map<String, Object> asked = new LinkedHashMap<>();
        asked.put("op", "repoint");
        asked.put("names", names);
        asked.put("from_v4", order.fromV4());
        asked.put("from_v6", order.fromV6());
        asked.put("to_v4", order.to().get("ipv4"));
        asked.put("to_v6", order.to().get("ipv6"));
        AccessContext caller = order.caller();
        Set<String> repointed = new LinkedHashSet<>(MovedSites.strings(AppMoveRepoints.here(asked, caller)
            .get("repointed")));
        for (Row server : LinkedServers.all()) {
            if (LinkedServers.roleOf(server) != LinkRole.MANAGES || unavailable(server) != null) {
                continue;
            }
            PeerCalls.Answer carried = ExecutionIdentity.supply(ExecutionIdentity.caller(caller,
                CallerChannel.of(caller)), () -> PeerCalls.carry(String.valueOf((Object) server.get(
                    LinkedServerModel.ID)), new PeerCalls.Call(AppMoveReceiver.SURFACE, asked, caller, true)));
            if (carried instanceof PeerCalls.Answered answered) {
                repointed.addAll(MovedSites.strings(answered.body().get("repointed")));
            }
        }
        return Map.of("repointed", new ArrayList<>(repointed));
    }

    /**
     * Answers a server this one manages asking how the move of its app {@code code} to {@code server} stands: the
     * target asked, settling it there ({@link AppMoveReceiver#settled}). Needs no order: the source asks after a
     * lost answer or a restart, when its order may be gone; it settles only its own app's move. Landed, the
     * addresses the move's order still owes are repointed here ({@link #repointLeft}).
     *
     * @param source the managed server asking, null for this server
     * @return the target's {@code state} and, landed, its host and addresses and the names repointed; {@code
     *         unanswered} when it could not be asked; or {@code refusal} for an app the source does not hold or a
     *         server this master does not know
     */
    static @NonNull Map<String, Object> settle(@Nullable Row source, @NonNull Map<String, Object> body) {
        String code = body.get("code") instanceof String text ? text : null;
        if (code == null) {
            return refusal("move_server_app_unknown");
        }
        String sourceToken = source == null ? ControllerIdentity.token()
            : String.valueOf((Object) source.get(LinkedServerModel.REMOTE_TOKEN));
        if (source != null && PeerRecords.byCodes(ClusterRecords.peerKey(source), List.of(code)).stream()
                .noneMatch(kept -> kept.model().equals(InstanceModel.MODEL_ID))) {
            return refusal("move_server_app_unknown");
        }
        Target target = target(body.get("server"));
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
                target.row().get(LinkedServerModel.LINK_KEY), Map.of("code", code, "source", sourceToken));
            if (!(answer instanceof LinkCalls.Answered answered) || answered.status() != 200
                    || !(answered.body().get("state") instanceof String)) {
                return Map.of("state", "unanswered");
            }
            settled = answered.body();
        }
        return "landed".equals(settled.get("state")) ? repointLeft(code, sourceToken, target, settled) : settled;
    }

    /**
     * Repoints the addresses of a landed move whose order this master still holds and has not repointed: the master
     * ordered the move, so it repoints from its own order once the target says the app landed, whether or not the
     * source asks again (a source stopped mid-move holds no order after its restart).
     *
     * AIDEV-NOTE: an order lives in memory only ({@link #LIFE}): a master restarted since the move repoints nothing,
     * and the source names the addresses to point by hand.
     *
     * @return the landed answer, with {@code repointed} when this repointed
     */
    private static @NonNull Map<String, Object> repointLeft(@NonNull String code, @NonNull String source,
                                                            @NonNull Target target,
                                                            @NonNull Map<String, Object> landed) {
        Map<String, Object> answer = new LinkedHashMap<>(landed);
        for (Order order : ORDERS.values()) {
            if (order.code().equals(code) && order.source().equals(source)
                    && order.target().token().equals(target.token()) && order.ticketed().get()
                    && !order.repointed().getAndSet(true)) {
                putTo(order, "ipv4", landed.get("ipv4"));
                putTo(order, "ipv6", landed.get("ipv6"));
                answer.put("repointed", repoint(order, Map.of("names", List.copyOf(order.names())))
                    .get("repointed"));
                break;
            }
        }
        return answer;
    }

    /**
     * The servers a move can go to as this master lists them: itself and each server it manages, each with why it
     * cannot be chosen now, null when it can.
     */
    static @NonNull List<AppMoves.Destination> choices() {
        List<AppMoves.Destination> choices = new ArrayList<>();
        choices.add(new AppMoves.Destination(LinkedServers.ownName(), ControllerIdentity.token(), null));
        for (Row server : LinkedServers.all()) {
            if (LinkedServers.roleOf(server) == LinkRole.MANAGES) {
                choices.add(new AppMoves.Destination(String.valueOf((Object) server.get(LinkedServerModel.NAME)),
                    String.valueOf((Object) server.get(LinkedServerModel.REMOTE_TOKEN)), unavailable(server)));
            }
        }
        return choices;
    }

    /** @return why a server this one manages cannot take a move now, in its state's words; null when it can */
    private static @Nullable Microcopy unavailable(@NonNull Row server) {
        LinkState state = LinkState.of(server, LinkedServers.ownVersion());
        if (state == LinkState.REACHABLE) {
            return null;
        }
        return HohenheimMicrocopy.INSTANCE_MIGRATE.of(state == LinkState.OTHER_VERSION
            ? "move_server_other_version" : "move_server_not_reachable")
            .withArg("server", String.valueOf((Object) server.get(LinkedServerModel.NAME)));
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
        return target.row() == null ? null : unavailable(target.row());
    }

    /**
     * A carried call that moves an app to another server: the app by its key (an operation's subject) or its code (the
     * assistant's tool), and the server its input names.
     */
    private record Asked(@Nullable String key, @Nullable String code, @Nullable Object target) {
    }

    /**
     * @return the move a carried call asks, from the two places that carry one (the move operation, and the
     *         assistant's move tool choosing another Hohenheim); null for any other call, a form's validation too
     */
    private static @Nullable Asked askedMove(PeerCalls.@NonNull Call call) {
        Map<String, Object> body = call.body();
        if (call.surface().equals(CarriedOperations.SURFACE)) {
            if (!InstanceOperations.MOVE_TO_SERVER.id().toString().equals(body.get("operation"))
                    || !(body.get("invocation") instanceof String) || !(body.get("subject") instanceof String key)) {
                return null;
            }
            Object named = body.get("input") instanceof Map<?, ?> input
                && input.get("values") instanceof Map<?, ?> values
                ? values.get(InstanceOperations.TARGET_SERVER.getName()) : null;
            return new Asked(key, null, named instanceof List<?> list ? (list.isEmpty() ? null : list.getFirst())
                : named);
        }
        if (call.surface().equals(McpCarriedCalls.SURFACE)
                && HohenheimMcpModule.SERVER_NAME.equals(body.get("server"))
                && HohenheimDataTools.MOVE_TOOL.equals(body.get("tool"))
                && body.get("arguments") instanceof Map<?, ?> arguments
                && HohenheimDataTools.ACROSS_HOHENHEIM.equals(arguments.get(HohenheimDataTools.ACROSS))
                && arguments.get(McpCodeTool.CODE) instanceof String code) {
            return new Asked(null, code, arguments.get(InstanceOperations.TARGET_SERVER.getName()));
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

    /** @return the server named by its name or controller identity: this one or one it manages; null for none */
    private static @Nullable Target target(@Nullable Object named) {
        if (!(named instanceof String asked) || asked.isBlank()) {
            return null;
        }
        String spelled = asked.trim();
        if (spelled.equals(ControllerIdentity.token())
                || spelled.toLowerCase(Locale.ROOT).equals(LinkedServers.ownName().toLowerCase(Locale.ROOT))) {
            return new Target(null, LinkedServers.ownName(), ControllerIdentity.token(), ExternalUrls.configuredBase());
        }
        for (Row server : LinkedServers.all()) {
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

    /** Forgets every order, for tests. */
    static void forgetAll() {
        ORDERS.clear();
    }

}
