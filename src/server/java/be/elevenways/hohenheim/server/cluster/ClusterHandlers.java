package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.cluster.CarriedCallRefusal;
import be.elevenways.hohenheim.cluster.ClusterEndpoints;
import be.elevenways.hohenheim.cluster.JoinRefusal;
import be.elevenways.hohenheim.cluster.LinkCallError;
import be.elevenways.hohenheim.cluster.LinkFailure;
import be.elevenways.hohenheim.cluster.LinkProtocol;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.cms.AppStates;
import be.elevenways.hohenheim.server.cms.CertificateStates;
import be.elevenways.hohenheim.server.cms.DatabaseEngineStates;
import be.elevenways.hohenheim.server.cms.DatabaseStates;
import be.elevenways.hohenheim.server.cms.GitConnectionHolds;
import be.elevenways.hohenheim.server.cms.SiteStates;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.host.system.SystemStates;
import be.elevenways.hohenheim.server.speed.SpeedStates;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.typed.Tree;
import be.elevenways.protoblast.common.typed.TypedFormatException;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.auth.server.AccountSight;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.code.CodeBlock;
import be.elevenways.zenit.common.orm.code.CodeWant;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.peer.HeldSubjects;
import be.elevenways.zenit.common.peer.MasterWord;
import be.elevenways.zenit.common.peer.SharedRowsReader;
import be.elevenways.zenit.common.peer.SpokenForPrincipal;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.JsonResult;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.AccountabilityOrigin;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.PermissionChecker;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.security.StoredRecordPrincipal;
import be.elevenways.zenit.server.http.EventStreamResult;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.peer.RelayedChannels;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.peer.SharedRows;
import be.elevenways.zenit.server.peer.SharedRowsPage;
import be.elevenways.zenit.server.peer.HeldRows;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Answers the calls of ClusterEndpoints: join (the code is the credential), and every other call (the link key is).
 *
 * AIDEV-NOTE: an unknown key answers 401, naming nothing. A join's refusal answers its JoinRefusal token: 429 for a
 * spent failure budget, 409 for a server that cannot get a master or is linking another at this moment, 422
 * otherwise. The code is the gate of a join, so its write is system work; a leave runs as the linked server its key
 * names, which holds no permission.
 *
 * AIDEV-NOTE: generations and rows hand out the shared kinds' records and the state kinds (without a secret: core's
 * one rule keeps each home), so they answer the linked server whose row says it is THIS server's master and nobody
 * else: no key, an API key or any other bearer that is no link key,
 * and a wrong key are 401 (only a link key's digest is ever looked up); a server this one manages, presenting its own
 * valid key, is 403. The answer is read as that master (a LinkedInstallPrincipal of the one SharedRowsReader declared
 * here), and core refuses every other principal again. "changed" and "codes" are the opposite way: only a server
 * this one manages may nudge it or be granted code numbers, or at joining the server a valid ticket of this one
 * names. A refusal answers the reason's code alone, never its diagnostic, and nothing of a row is ever logged.
 *
 * AIDEV-NOTE: "call" is the one call that speaks for a person, so it answers this server's master alone, as
 * generations and rows do (401, then 403 for a server this one manages); the call runs on the master's word as the
 * person it names (ClusterCalls). A body that cannot be read is 400, a surface or a call this build does not
 * serve 404, and scopes not admitting the surface 403. "run" is the opposite way, like "changed": only a server this
 * one manages tells it a state of a run, and only of a run carried to that server (404 for any other). "frames"
 * goes the same way: frames of a live view relayed from that server (core RelayedChannels), answered not taken for a
 * view this server does not relay from it.
 *
 * AIDEV-NOTE: "move" goes the way of "run": only a server this one manages, under an order this one gave it
 * (AppMoveOrders). The four steps of a move's transfer (open, part, land, abort) take no link key at all: the server
 * an app moves from calls them straight, and the move's ticket and transfer are their credential (AppMoveReceiver).
 *
 * AIDEV-NOTE: the link protocol (LinkProtocol). Every call but join, status and leave is answered only in this
 * build's protocol ({@link #serve}): another one is refused with 409, {@code other_protocol} and this build's number,
 * before its key or body is read. Join and status carry the numbers themselves, and a leave reads nothing but a key,
 * so two servers in different protocols still learn of each other and can part. An op a call names that this build
 * does not declare is answered 404 {@link LinkCallError#UNKNOWN_CALL} (an unknown call), never read as another op;
 * a known call naming an order, a run or a key that is gone or never was is answered with its own token, so the
 * caller says "update it" only for an unknown call.
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ClusterHandlers {

    private ClusterHandlers() {
    }

    /** The one reader of shared rows in this process, declared at its first use whatever installs the handlers. */
    private static final class Reader {
        static final SharedRowsReader READER = SharedRowsReader.declare(ClusterHandlers.class);
    }

    /**
     * Offers this server's master the state of its apps, sites, addresses, certificates, database servers, databases,
     * the Git connections it holds copies of and how fast its machines are, once however often it is called: every
     * state kind of this module, declared here alone.
     */
    public static void offerStates() {
        AppStates.declare();
        SiteStates.declare();
        CertificateStates.declare();
        DatabaseEngineStates.declare();
        DatabaseStates.declare();
        GitConnectionHolds.declare();
        SpeedStates.declare();
        SystemStates.declare();
    }

    /**
     * Installs the handlers of the cluster calls, the nudge that tells this server's master of a change, the
     * numbering that takes code numbers from it, the carrier of tool calls about its managed servers' things and the
     * state of this server's apps, sites, addresses and certificates it offers its master.
     */
    public static void init() {
        ClusterNudge.install();
        ClusterCodes.install();
        ClusterCalls.install();
        LinkedChallenges.install();
        HeldRows.SEAM.installSole(LinkedServers.SHOWN);
        HeldSubjects.SEAM.installSole(HeldRows.SUBJECTS);
        MovedGrants.install();
        AccountSight.SEAM.installSole(ServerPeople.SIGHT);
        OperationRuns.WORDS.installSole(ServerSight::wordsTold);
        offerStates();
        serve(ClusterEndpoints.GENERATIONS, conduit -> asMaster(conduit, (master, caller) -> {
            Map<String, Object> generations = new LinkedHashMap<>();
            SharedRows.generations(caller)
                .forEach((model, generation) -> generations.put(model.toString(), generation));
            return new JsonResult<>(Map.of("generations", generations));
        }));
        serve(ClusterEndpoints.ROWS, conduit -> asMaster(conduit, (master, caller) -> {
            Map<String, Object> body = bodyOf(conduit);
            Identifier model = body != null && body.get("model") instanceof String id ? Identifier.tryParse(id) : null;
            if (model == null || !(body.get("limit") instanceof Number limit) || limit.longValue() < 1
                    || limit.longValue() > SharedRows.MAX_PAGE) {
                return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
            }
            String after = body.get("after") instanceof String cursor ? cursor : null;
            SharedRowsPage page = SharedRows.rows(caller, model, after, (int) limit.longValue());
            List<Map<String, Object>> rows = new ArrayList<>(page.rows().size());
            for (SharedRow row : page.rows()) {
                Map<String, Object> shared = new LinkedHashMap<>();
                shared.put("key", row.key());
                shared.put("code", row.code());
                shared.put("title", row.title());
                shared.put("document", row.document());
                rows.add(shared);
            }
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("before", page.generationBefore());
            answer.put("after", page.generationAfter());
            answer.put("rows", rows);
            answer.put("next", page.next());
            return new JsonResult<>(answer);
        }));
        serve(ClusterEndpoints.CHANGED, conduit -> {
            Row row = linked(conduit);
            if (row == null) {
                return unknownKey(conduit);
            }
            if (LinkedServers.roleOf(row) != LinkRole.MANAGES) {
                return refusal(conduit, ZenitRefusalReason.FORBIDDEN);
            }
            ClusterRecords.request(row.get(LinkedServerModel.ID));
            return new JsonResult<>(Map.of("asked", true));
        });
        serve(ClusterEndpoints.CODES, ClusterHandlers::codes);
        serve(ClusterEndpoints.CODES_GRANTED, conduit -> asMaster(conduit, (master, caller) -> {
            Map<String, Object> body = bodyOf(conduit);
            Map<String, Long> granted = body == null ? null : ClusterCodes.grantedOf(body);
            if (granted == null) {
                return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
            }
            return new JsonResult<>(Map.of("closed", ExecutionIdentity.supplyAsSystem(
                HohenheimSystemPurposes.CLUSTER_CODES, () -> ClusterCodes.wentBack(master, granted))));
        }));
        serve(ClusterEndpoints.CALL, ClusterHandlers::call);
        // The round of checks from outside asks here only for this server's master, as this server's own work.
        serve(ClusterEndpoints.ASK, conduit -> asMaster(conduit, (master, caller) -> {
            Map<String, Object> body = bodyOf(conduit);
            if (body == null) {
                return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
            }
            return new JsonResult<>(ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.OUTSIDE_CHECKS,
                () -> CheckRounds.answer(body)));
        }));
        // What this server's plate starts from on its master's world map, or its traffic second by second.
        serve(ClusterEndpoints.TRAFFIC, conduit -> asMaster(conduit, (master, caller) -> {
            Map<String, Object> body = bodyOf(conduit);
            if (body == null) {
                return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
            }
            if (TrafficWire.OP_OPENING.equals(body.get(TrafficWire.OP))) {
                return new JsonResult<>(ToldTraffic.opening());
            }
            return TrafficWire.OP_WATCH.equals(body.get(TrafficWire.OP))
                ? held(ToldTraffic.watch(master.get(LinkedServerModel.ID))) : unknownCall(conduit);
        }));
        serve(ClusterEndpoints.RUN, ClusterHandlers::run);
        serve(ClusterEndpoints.FRAMES, ClusterHandlers::frames);
        serve(ClusterEndpoints.MOVE, ClusterHandlers::move);
        serve(ClusterEndpoints.MOVE_OPEN, AppMoveReceiver::open);
        serve(ClusterEndpoints.MOVE_PART, AppMoveReceiver::part);
        serve(ClusterEndpoints.MOVE_LAND, AppMoveReceiver::land);
        serve(ClusterEndpoints.MOVE_LANDING, AppMoveReceiver::landing);
        serve(ClusterEndpoints.MOVE_ABORT, AppMoveReceiver::abort);
        serve(ClusterEndpoints.CONNECTION, ClusterHandlers::connection);
        serve(ClusterEndpoints.CONNECTION_HAND, ConnectionHandOvers::hand);
        // The master asks this server, as a Git connection's home, to renew or drop a holder, or, as a holder, to renew
        // its copies now: as this server's own work, only for its master. An op it does not declare is no renewal.
        serve(ClusterEndpoints.CONNECTION_RENEW, conduit -> asMaster(conduit, (master, caller) -> {
            Map<String, Object> body = bodyOf(conduit);
            if (body == null) {
                return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
            }
            Object op = body.get("op");
            if (ConnectionHandOvers.OP_CHECK.equals(op)) {
                ConnectionHandOvers.renewSoon();
                return new JsonResult<>(Map.of("checking", true));
            }
            if (ConnectionHandOvers.HOME_LEFT.equals(op)) {
                return body.get("home") instanceof String home
                    ? new JsonResult<>(Map.of("adopted", MovedConnections.adoptHeld(home)))
                    : refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
            }
            if (!ConnectionHandOvers.holdersOp(op) && !ConnectionHandOvers.RENEW.equals(op)) {
                return unknownCall(conduit);
            }
            return new JsonResult<>(ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES,
                () -> ConnectionHandOvers.holdersOp(op) ? ConnectionHandOvers.holders(body)
                    : ConnectionHandOvers.renew(body)));
        }));
        // The master asks how a move to this server stands and has what never landed taken back (AppMoveReceiver), or
        // has the addresses of an app that landed repointed in the zones this server is the primary of. A settle names
        // no op (the builds before ops sent none); any op but repoint is one this build does not know.
        serve(ClusterEndpoints.MOVE_SETTLE, conduit -> asMaster(conduit, (master, caller) -> {
            Map<String, Object> body = bodyOf(conduit);
            try {
                if (body != null && AppMoveOrders.OP_REPOINT.equals(body.get("op"))) {
                    return new JsonResult<>(ExecutionIdentity.supplyDetachedAsSystem(
                        HohenheimSystemPurposes.APP_MOVE_SETTLE, () -> AppMoveRepoints.here(body)));
                }
                if (body == null) {
                    return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
                }
                if (body.get("op") != null) {
                    return unknownCall(conduit);
                }
                return new JsonResult<>(AppMoveReceiver.settled(Tree.requiredString(body, "code", "settle"),
                    Tree.requiredString(body, "source", "settle")));
            } catch (TypedFormatException unreadable) {
                return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
            }
        }));
        serve(ClusterEndpoints.CHALLENGE, ClusterHandlers::challenge);
        serve(ClusterEndpoints.RECORDED, ClusterHandlers::recorded);
        serve(ClusterEndpoints.SFTP, ClusterHandlers::sftp);
        // Join, status and leave are answered in any link protocol: join and status say each side's number.
        ClusterEndpoints.JOIN.setHandler(ClusterHandlers::join);
        ClusterEndpoints.STATUS.setHandler(conduit -> {
            // No sign of life here (linked): this is the call the check itself makes, so two servers that each fail to
            // answer the other would ask one another without end.
            Row row = LinkedServers.byKey(keyOf(conduit));
            // A master asking proves it holds the link, so the joining side's row is confirmed; one this side already
            // undid is unknown. A master's own row is confirmed only by an answer to its own call (LinkedServers).
            if (row == null || LinkedServers.roleOf(row) == LinkRole.MANAGED_BY && !LinkedServers.confirmed(row)) {
                return unknownKey(conduit);
            }
            return new JsonResult<>(LinkedServers.ownStatus(row));
        });
        ClusterEndpoints.LEAVE.setHandler(conduit -> {
            Row row = LinkedServers.byKey(keyOf(conduit));
            Principal asker = row == null ? null : StoredRecordPrincipal.resolve(LinkedServers.principalOf(row));
            if (row == null || asker == null) {
                return unknownKey(conduit);
            }
            ExecutionIdentity.run(ExecutionIdentity.caller(AccessContext.detached(asker), linkOf(conduit)),
                () -> LinkedServers.left(row));
            return new JsonResult<>(Map.of("left", true));
        });
    }

    /**
     * Serves a call answered only in this build's link protocol: another one is refused with 409 and this build's
     * number before anything of the call is read, an unreadable one with 400. While this server lets its master only
     * look, a call that does more is refused as unread (MasterReach), 422, or 401 for a key that is no linked server's.
     */
    private static void serve(@NonNull Endpoint<Object> endpoint, Endpoint.@NonNull Handler<Object> handler) {
        endpoint.setHandler(conduit -> {
            LinkFailure theirs = LinkProtocol.compared(conduit.getRequestHeader(LinkProtocol.HEADER));
            if (theirs == null) {
                if (!MasterReach.refuses(endpoint)) {
                    return handler.handle(conduit);
                }
                if (linked(conduit) == null) {
                    return unknownKey(conduit);
                }
                conduit.setResponseStatus(422);
                return new JsonResult<>(Map.of("refusal", CarriedCallRefusal.ONLY_LOOK.token()));
            }
            if (theirs.outage()) {
                return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
            }
            conduit.setResponseStatus(409);
            return new JsonResult<>(LinkProtocol.refusalBody());
        });
    }

    /** What a call only this server's master may make answers, given that master's row and its caller context. */
    private interface MasterCall {
        @NonNull ActionResult<Object> answer(@NonNull Row master, @NonNull AccessContext caller);
    }

    /**
     * Answers a call of this server's master, read as that master: 401 for a key that names no linked server, 403
     * for one that is not this server's master, the refusal's code for what core refuses.
     */
    private static @NonNull ActionResult<Object> asMaster(@NonNull Conduit conduit, @NonNull MasterCall call) {
        Row row = linked(conduit);
        if (row == null) {
            return unknownKey(conduit);
        }
        if (LinkedServers.roleOf(row) != LinkRole.MANAGED_BY) {
            return refusal(conduit, ZenitRefusalReason.FORBIDDEN);
        }
        AccessContext caller = masterCaller(row);
        try {
            return ExecutionIdentity.supply(ExecutionIdentity.caller(caller, linkOf(conduit)),
                () -> call.answer(row, caller));
        } catch (DomainRefusal refused) {
            return refusal(conduit, refused.reason());
        }
    }

    @SuppressWarnings("unchecked")
    private static @NonNull ActionResult<Object> held(@NonNull EventStreamResult answer) {
        return (ActionResult<Object>) (ActionResult<?>) answer;
    }

    /** @return the channel of a call a linked server made with its key: no browser made it */
    private static @NonNull CallerChannel linkOf(@NonNull Conduit conduit) {
        return CallerChannel.ofRequest(conduit, AccountabilityOrigin.API);
    }

    /** @return the caller a call of this server's master is read as: a LinkedInstallPrincipal of the one reader */
    static @NonNull AccessContext masterCaller(@NonNull Row master) {
        return AccessContext.detached(Reader.READER.principal(master.get(LinkedServerModel.ID),
            String.valueOf((Object) master.get(LinkedServerModel.NAME))), PermissionChecker.DENY_ALL);
    }

    /** @return a refusal answered by its reason's status and code alone */
    private static @NonNull ActionResult<Object> refusal(@NonNull Conduit conduit,
                                                         DomainRefusal.@NonNull Reason reason) {
        conduit.setResponseStatus(reason.status());
        return new JsonResult<>(Map.of("refusal", reason.code()));
    }

    private static @Nullable ActionResult<Object> join(@NonNull Conduit conduit) {
        Map<String, Object> body = bodyOf(conduit);
        if (body == null) {
            return refused(conduit, JoinRefusal.UNREADABLE);
        }
        String scope = "address:" + conduit.getRemoteIp();
        LinkedServers.Joined joined = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.CLUSTER_JOIN,
            () -> LinkedServers.acceptJoin(body, scope));
        return switch (joined) {
            case LinkedServers.Accepted accepted -> new JsonResult<>(accepted.answer());
            case LinkedServers.Refused refused -> refused(conduit, refused.refusal());
        };
    }

    /**
     * Grants a server this one manages the code numbers it wants: 401 for a key (or a ticket with it) that names no
     * such server, 403 for this server's own master, 400 for wants that cannot be read or, outside a join, that name a
     * number to lie above (only a joining server's grant is placed above its own numbers).
     */
    private static @NonNull ActionResult<Object> codes(@NonNull Conduit conduit) {
        Map<String, Object> body = bodyOf(conduit);
        String key = keyOf(conduit);
        String peer;
        Principal asker;
        if (body != null && body.get("ticket") instanceof String ticket) {
            peer = ClusterCodes.ticketPeer(ticket, key);
            asker = null;
        } else {
            Row row = LinkedServers.byKey(key);
            if (row != null && LinkedServers.roleOf(row) != LinkRole.MANAGES) {
                return refusal(conduit, ZenitRefusalReason.FORBIDDEN);
            }
            peer = row == null ? null : ClusterRecords.peerKey(row);
            asker = row == null ? null : StoredRecordPrincipal.resolve(LinkedServers.principalOf(row));
            if (asker == null) {
                peer = null;
            }
        }
        if (peer == null) {
            return unknownKey(conduit);
        }
        List<CodeWant> wants = body == null ? null : ClusterCodes.wantsOf(body.get("wants"));
        if (wants == null || asker != null && wants.stream().anyMatch(want -> want.above() > 0)) {
            return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
        }
        String granted = peer;
        // At joining no linked server exists yet to act as: the ticket is the gate, as the join code is for a join,
        // and the grant is void until the add records that server.
        List<CodeBlock> blocks = asker == null ? ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.CLUSTER_JOIN,
            () -> ClusterCodes.grantJoining(granted, wants)) : ExecutionIdentity.supply(ExecutionIdentity.caller(
            AccessContext.detached(asker), linkOf(conduit)), () -> ClusterCodes.grant(granted, wants));
        return new JsonResult<>(Map.of("blocks", ClusterCodes.blocksOnWire(blocks)));
    }

    /** Runs a call this server's master carried, as the person it names; see the class note for each answer. */
    private static @NonNull ActionResult<Object> call(@NonNull Conduit conduit) {
        Row row = linked(conduit);
        if (row == null) {
            return unknownKey(conduit);
        }
        if (LinkedServers.roleOf(row) != LinkRole.MANAGED_BY) {
            return refusal(conduit, ZenitRefusalReason.FORBIDDEN);
        }
        Map<String, Object> body = bodyOf(conduit);
        ClusterCalls.Asked asked = body == null ? null : ClusterCalls.asked(body);
        if (asked == null) {
            return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
        }
        Map<String, Object> answer;
        try {
            answer = ClusterCalls.runHere(row, Reader.READER.principal(row.get(LinkedServerModel.ID),
                String.valueOf((Object) row.get(LinkedServerModel.NAME))), Reader.READER, asked, conduit);
        } catch (DomainRefusal refused) {
            return refusal(conduit, refused.reason());
        }
        if (answer == null) {
            return unknownCall(conduit);
        }
        return new JsonResult<>(Map.of("answer", answer));
    }

    /**
     * Answers a server this one manages asking whether an SFTP login there is one of this server's people (ClusterSftp):
     * 401 for a key that names no linked server, 403 for this server's own master, 400 for a body that is no such ask,
     * 429 for a password ask of a server whose password failure budget is spent.
     */
    private static @NonNull ActionResult<Object> sftp(@NonNull Conduit conduit) {
        Row row = linked(conduit);
        if (row == null) {
            return unknownKey(conduit);
        }
        if (LinkedServers.roleOf(row) != LinkRole.MANAGES) {
            return refusal(conduit, ZenitRefusalReason.FORBIDDEN);
        }
        Map<String, Object> body = bodyOf(conduit);
        Map<String, Object> answer;
        try {
            answer = body == null ? null : ClusterSftp.answer(conduit, row, body);
        } catch (DomainRefusal spent) {
            return refusal(conduit, spent.reason());
        }
        return answer == null ? refusal(conduit, ZenitRefusalReason.BAD_REQUEST) : new JsonResult<>(answer);
    }

    /** @return the person this server's master speaks for, minted by the one reader for that master */
    static @NonNull SpokenForPrincipal spokenFor(@NonNull Row master, @NonNull UUID person, @NonNull String name,
                                                @NonNull MasterWord word) {
        return ClusterCalls.spokenFor(master, Reader.READER.principal(master.get(LinkedServerModel.ID),
            String.valueOf((Object) master.get(LinkedServerModel.NAME))), Reader.READER, person, name, word);
    }

    /** Takes a state of a run this server carried to the server telling it; see the class note for each answer. */
    private static @NonNull ActionResult<Object> run(@NonNull Conduit conduit) {
        Row row = linked(conduit);
        if (row == null) {
            return unknownKey(conduit);
        }
        if (LinkedServers.roleOf(row) != LinkRole.MANAGES) {
            return refusal(conduit, ZenitRefusalReason.FORBIDDEN);
        }
        Map<String, Object> body = bodyOf(conduit);
        UUID invocation = body != null && body.get("invocation") instanceof String id ? Uuids.canonical(id) : null;
        if (invocation == null || !(body.get("state") instanceof Map<?, ?> state)) {
            return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
        }
        if (!CarriedOperations.relayed(ClusterRecords.peerKey(row), invocation, state)) {
            return error(conduit, 404, LinkCallError.NO_SUCH_RUN);
        }
        return new JsonResult<>(Map.of("told", true));
    }

    /** Takes frames of a live view this server relays from the server telling them; see the class note. */
    private static @NonNull ActionResult<Object> frames(@NonNull Conduit conduit) {
        Row row = linked(conduit);
        if (row == null) {
            return unknownKey(conduit);
        }
        if (LinkedServers.roleOf(row) != LinkRole.MANAGES) {
            return refusal(conduit, ZenitRefusalReason.FORBIDDEN);
        }
        Map<String, Object> body = bodyOf(conduit);
        UUID stream = body != null && body.get("stream") instanceof String id ? Uuids.canonical(id) : null;
        if (stream == null || !(body.get("frames") instanceof List<?> frames)
                || frames.size() > RelayedChannels.PER_PUSH || !(body.get("ended") instanceof Boolean ended)) {
            return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
        }
        // A view that ended here, or never was relayed from that server, is answered not taken: that server ends it.
        return new JsonResult<>(Map.of("taken", RelayedChannels.told(ClusterRecords.peerKey(row), stream, frames,
            ended)));
    }

    /**
     * Answers a server this one manages asking a step of a move under an order this one gave it with a call it
     * carried there: 404 {@link LinkCallError#UNKNOWN_CALL} for an op this build does not declare, 404
     * {@link LinkCallError#NO_SUCH_ORDER} for an order it was not given or that is past its life. A settle needs no
     * order: it asks only after the move it settles, whose order may be gone with a restart (AppMoveOrders.settle).
     */
    private static @NonNull ActionResult<Object> move(@NonNull Conduit conduit) {
        Row row = linked(conduit);
        if (row == null) {
            return unknownKey(conduit);
        }
        if (LinkedServers.roleOf(row) != LinkRole.MANAGES) {
            return refusal(conduit, ZenitRefusalReason.FORBIDDEN);
        }
        Map<String, Object> body = bodyOf(conduit);
        if (body == null) {
            return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
        }
        // The body is read here by its shape alone; each step reads its own fields and refuses an unreadable one in
        // words (AppMoveOrders.settle, AppMoveReceiver.receive), so a format error deeper in a move is a failure of
        // its own, logged as one, never a 400.
        if (AppMoveOrders.OP_SETTLE.equals(body.get("op"))) {
            // The master's own work for the server that asked, whose person may be long gone: as the system.
            return new JsonResult<>(ExecutionIdentity.supplyDetachedAsSystem(
                HohenheimSystemPurposes.APP_MOVE_SETTLE, () -> AppMoveOrders.settle(row, body)));
        }
        if (!AppMoveOrders.OP_TICKET.equals(body.get("op"))) {
            return unknownCall(conduit);
        }
        AppMoveOrders.Order order = AppMoveOrders.of(body.get("order") instanceof String id ? id : null,
            String.valueOf((Object) row.get(LinkedServerModel.ID)));
        if (order == null) {
            return error(conduit, 404, LinkCallError.NO_SUCH_ORDER);
        }
        AccessContext person = order.caller();
        return new JsonResult<>(ExecutionIdentity.supply(ExecutionIdentity.caller(person,
            CallerChannel.of(person)), () -> AppMoveOrders.asked(order, body)));
    }

    /**
     * A server this one manages asks for a Git connection to be handed to it, under the order of the carried write it
     * runs (ConnectionHandOvers): as the person that write speaks for; 404 for an order this one did not give it, or
     * one already spent on that connection. A renewal of a copy it holds, or its letting go of one, is its own work
     * and needs no order: the home hands a renewal only to a server it handed the connection to.
     */
    private static @NonNull ActionResult<Object> connection(@NonNull Conduit conduit) {
        Row row = linked(conduit);
        if (row == null) {
            return unknownKey(conduit);
        }
        if (LinkedServers.roleOf(row) != LinkRole.MANAGES) {
            return refusal(conduit, ZenitRefusalReason.FORBIDDEN);
        }
        Map<String, Object> body = bodyOf(conduit);
        if (body != null && (ConnectionHandOvers.RENEW.equals(body.get("op"))
                || ConnectionHandOvers.holdersOp(body.get("op")))) {
            return new JsonResult<>(ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.GIT_CONNECTION_COPIES,
                () -> ConnectionHandOvers.RENEW.equals(body.get("op")) ? ConnectionHandOvers.renewAsked(row, body)
                    : ConnectionHandOvers.holdersAsked(row, body)));
        }
        // The one op an order buys: a connection brought here. Any other is one this build does not know.
        ConnectionHandOvers.Order order = body == null || !ConnectionHandOvers.BRING.equals(body.get("op")) ? null
            : ConnectionHandOvers.of(body.get("order") instanceof String id ? id : null,
                String.valueOf((Object) row.get(LinkedServerModel.ID)), body.get("code"));
        if (order == null) {
            return error(conduit, 404, LinkCallError.NO_SUCH_ORDER);
        }
        AccessContext person = order.caller();
        return new JsonResult<>(ExecutionIdentity.supply(ExecutionIdentity.caller(person, CallerChannel.of(person)),
            () -> ConnectionHandOvers.asked(person, row, body)));
    }

    /**
     * A server this one manages or is managed by asks about, writes or removes an ACME challenge value in a zone this
     * one is the primary of (LinkedChallenges): 401 for a key that names no linked server or a link not confirmed
     * here, 400 for a body that is no challenge call.
     */
    private static @NonNull ActionResult<Object> challenge(@NonNull Conduit conduit) {
        Row row = linked(conduit);
        LinkRole role = row == null ? null : LinkedServers.roleOf(row);
        if (row == null || role == null || role == LinkRole.MANAGED_BY && !LinkedServers.confirmed(row)
                || role == LinkRole.MANAGES && row.get(LinkedServerModel.CONFIRMED_AT) == null) {
            return unknownKey(conduit);
        }
        Map<String, Object> body = bodyOf(conduit);
        Map<String, Object> answer = body == null ? null : LinkedChallenges.answer(body);
        if (answer == null) {
            return refusal(conduit, ZenitRefusalReason.BAD_REQUEST);
        }
        return new JsonResult<>(answer);
    }

    private static @NonNull ActionResult<Object> recorded(@NonNull Conduit conduit) {
        Row row = linked(conduit);
        if (row == null || row.get(LinkedServerModel.CONFIRMED_AT) == null) {
            return unknownKey(conduit);
        }
        Map<String, Object> body = bodyOf(conduit);
        Map<String, Object> answer = body == null ? null : SshRecordLink.answer(row, body);
        return answer == null ? refusal(conduit, ZenitRefusalReason.BAD_REQUEST) : new JsonResult<>(answer);
    }

    private static @NonNull ActionResult<Object> refused(@NonNull Conduit conduit, @NonNull JoinRefusal refusal) {
        conduit.setResponseStatus(refusal.status());
        return new JsonResult<>(Map.of("refusal", refusal.token()));
    }

    private static @NonNull ActionResult<Object> unknownKey(@NonNull Conduit conduit) {
        return error(conduit, 401, LinkCallError.UNKNOWN_KEY);
    }

    /** @return the answer to a call naming a surface or op this build does not declare: 404, an unknown call */
    private static @NonNull ActionResult<Object> unknownCall(@NonNull Conduit conduit) {
        return error(conduit, 404, LinkCallError.UNKNOWN_CALL);
    }

    private static @NonNull ActionResult<Object> error(@NonNull Conduit conduit, int status,
                                                       @NonNull LinkCallError error) {
        conduit.setResponseStatus(status);
        return new JsonResult<>(Map.of(LinkCallError.KEY, error.token()));
    }

    /**
     * @return the linked server whose key the call presents, its call a sign of life ({@link LinkedServers#heard});
     *         null for a key that is none's
     */
    private static @Nullable Row linked(@NonNull Conduit conduit) {
        Row row = LinkedServers.byKey(keyOf(conduit));
        if (row != null) {
            LinkedServers.heard(row);
        }
        return row;
    }

    /** @return the bearer of the request (a link key, or a move's transfer credential), null without one */
    static @Nullable String keyOf(@NonNull Conduit conduit) {
        String header = conduit.getRequestHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        return header.substring(7).trim();
    }

    /** @return the request's JSON object, null when it carries none */
    @SuppressWarnings("unchecked")
    static @Nullable Map<String, Object> bodyOf(@NonNull Conduit conduit) {
        try {
            Object parsed = Zenit.DRY.parseJsonTree(conduit.getBodyAsString());
            return parsed instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
        } catch (RuntimeException unreadable) {
            return null;
        }
    }
}
