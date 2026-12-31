package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.cluster.CarriedCallRefusal;
import be.elevenways.hohenheim.cluster.LinkFailure;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.ManagePanel;
import be.elevenways.hohenheim.server.cms.RememberedReads;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.ai.server.mcp.host.McpCarriedCalls;
import be.elevenways.zenit.ai.server.mcp.host.McpToolSet;
import be.elevenways.zenit.auth.model.ScopedPrincipal;
import be.elevenways.zenit.cms.server.panel.PlacedCreateWrites;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.peer.LinkedInstallPrincipal;
import be.elevenways.zenit.common.peer.MasterWord;
import be.elevenways.zenit.common.peer.SharedRowsReader;
import be.elevenways.zenit.common.peer.SpokenForPrincipal;
import be.elevenways.zenit.common.result.ReaderFact;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.operation.RecordCodeOperations;
import be.elevenways.zenit.server.peer.CarriedReads;
import be.elevenways.zenit.server.peer.HeldRights;
import be.elevenways.zenit.server.peer.PeerCalls;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.peer.RelayedChannels;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hohenheim's link as core's one carrier of calls about things another server owns ({@link PeerCalls}), both ways:
 * the master carries a call (an assistant's tool call, a panel's operation) to the server it manages that owns the
 * thing ({@link #carry}), which runs it on the master's word as the person the master names ({@link #runHere}); a run
 * that call started there tells the master each state it records ({@link #relay}).
 *
 * AIDEV-NOTE: who may speak for a person. Only a master, and only on a server it manages: {@link #runHere} is reached
 * only through ClusterHandlers' call handler, which answers the linked server whose key it is and whose row says it is
 * THIS server's master (a server this one manages, presenting its own valid key, is refused before anything is read).
 * The master is the one place of accounts and rights: it sends the person's id and name as it knows them and its word
 * (MasterWord): every declared permission the caller holds through its credential there, every record capability that
 * credential covers there, and its scopes. The managed server needs no account for the person and decides nothing of
 * their rights: it runs the call as a SpokenForPrincipal holding exactly that word, through the surface's own choke
 * point here (core's operation pipeline, the MCP server's carriedHere), which never carries a call on, and its history
 * names the person by the name the master gave, kept as a record of the master (PeerRecords.keep), through the master.
 * AIDEV-NOTE: rights live on the master: a caller who is no administrator of it is carried only to a server on whose
 * things its grants give them something, and their word names those records alone ({@link #wordOf}). A server that does
 * not read them (an older build) finds no permission in the word and refuses everything.
 * AIDEV-NOTE: a refusal or failure answers in words naming the server, never the master's record of it and never a
 * write here; a call that may change something and got no usable answer says it may or may not have been carried
 * out. After a carried change the master brings its record of that server in step before it answers.
 * AIDEV-NOTE: a relayed run state is pushed, never polled: each recorded state replaces the one still waiting for its
 * invocation, so a burst sends the latest, and an ending state waiting is never replaced by a progress write that
 * raced it. A state the master did not take is not sent again: the master's run then ends after its silence, in words
 * saying it may still run here.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ClusterCalls implements PeerCalls.Carrier {

    private static final ClusterCalls CARRIER = new ClusterCalls();

    private static final JobRunnerGroup.Member RELAYS =
        RuntimeJobs.GROUP.member("hh-cluster-relays", JobRunnerGroup.StopMode.DRAIN, 1);

    private static final Coalesced RELAY = new Coalesced(RELAYS, ClusterCalls::sendRelays);

    /** The latest state of each relayed run not sent yet, by the invocation the master carried it under. */
    private static final Map<UUID, Map<String, Object>> PENDING = new ConcurrentHashMap<>();

    /**
     * The surfaces this server answers as a build without them does (404, an unknown call): none in production.
     *
     * AIDEV-NOTE: a forked test server plays a build before a surface with it (ForkedHohenheim's "speed-older
     * surface"), so its master meets the REAL older answer on the wire; nothing in production adds to it.
     */
    static final Set<Identifier> WITHHELD = ConcurrentHashMap.newKeySet();

    private ClusterCalls() {
    }

    /** Makes this server carry calls about its managed servers' things, and serve the calls its master carries. */
    static void install() {
        PeerCalls.SEAM.installSole(CARRIER);
        CarriedOperations.serve();
        PlacedCreateWrites.serve();
        McpCarriedCalls.serve();
        RelayedChannels.serveCarried();
        AppMoveReceiver.serve();
        ConnectionHandOvers.serve();
        CarriedReads.serveCarried();
    }

    /**
     * Waits for the run states this process relays to be sent, for tests.
     *
     * @return false when one was still on its way after the timeout
     */
    static boolean awaitRelayed(@NonNull Duration timeout) {
        return RELAYS.awaitIdle(timeout);
    }

    @Override
    public boolean reachesOthers() {
        return LinkedServers.managesAny();
    }

    @Override
    public boolean answers(@NonNull String install) {
        UUID id = Uuids.canonical(install);
        Row server = id == null ? null : LinkedServers.byId(id);
        return server != null && LinkedServers.roleOf(server) == LinkRole.MANAGES
            && LinkState.of(server) != LinkState.NOT_ANSWERING;
    }

    @Override
    public boolean carries(@NonNull String install, @NonNull AccessContext caller) {
        UUID id = Uuids.canonical(install);
        Row server = id == null ? null : LinkedServers.byId(id);
        return server != null && refusal(server, caller) == null
            && LinkState.of(server) != LinkState.NOT_ANSWERING;
    }

    @Override
    public @NonNull List<PeerCalls.Install> installs(@NonNull AccessContext caller) {
        List<PeerCalls.Install> installs = new ArrayList<>();
        // One read of the links, whatever their number; a server whose calls this caller is never carried is none.
        for (Row server : LinkedServers.all()) {
            if (refusal(server, caller) != null) {
                continue;
            }
            String name = String.valueOf((Object) server.get(LinkedServerModel.NAME));
            Microcopy silence = LinkState.of(server) != LinkState.NOT_ANSWERING ? null
                : LinkedServers.silentLine(server.get(LinkedServerModel.LAST_SEEN_AT), caller.getReader());
            installs.add(new PeerCalls.Install(ClusterRecords.peerKey(server), name, null, silence));
        }
        return installs;
    }

    /**
     * THE judgement of whom this master speaks for on a server it manages, asked by every carried call and by an SFTP
     * login there (ClusterSftp).
     *
     * @return why a call of the caller about the things of a server is not carried whatever it asks, null when it
     *         may be: a server that is gone, that stopped being sent to, that speaks another link protocol (never
     *         merely another build), a caller who is no account of this server or is given nothing on that one, and
     *         one that lets this server only look (MasterReach)
     */
    static @Nullable CarriedCallRefusal refusal(@Nullable Row server, @NonNull AccessContext caller) {
        if (server == null || LinkedServers.roleOf(server) != LinkRole.MANAGES) {
            return CarriedCallRefusal.GONE;
        }
        // A server this caller is not shown is no server, before anything of its state is said.
        if (!ServerSight.opens(server, caller)) {
            return CarriedCallRefusal.GONE;
        }
        // The person, signed in here or through a key of theirs: an account, its scopes the key's (a session
        // declares none), never a principal that is no account.
        PrincipalRef reference = caller.principal().reference();
        // Anyone else is carried only to a server their grants here reach (the word then names those records alone).
        if (reference == null || !reference.kind().account()) {
            return CarriedCallRefusal.NOT_ADMINISTRATOR;
        }
        if (!HohenheimAccess.isAdmin(caller) && !HeldRights.given(Set.of(ClusterRecords.peerKey(server)), caller)
                .containsKey(ClusterRecords.peerKey(server))) {
            return CarriedCallRefusal.GONE;
        }
        if (LinkedServers.stopsSending(server)) {
            return CarriedCallRefusal.REFUSED;
        }
        CarriedCallRefusal protocol = LinkState.of(server).refusesCalls();
        if (protocol != null) {
            return protocol;
        }
        return MasterReach.onlyLooksAt(server) ? CarriedCallRefusal.ONLY_LOOK : null;
    }

    /**
     * THE word this master gives for a caller on one server: an administrator's permissions, for anybody else what the
     * grants here give on that server's records, with the one permission that opens the panel of a project's person.
     *
     * @param administrator whether the person is one, whatever the credential covers: an SSH key carries files alone
     */
    static @NonNull MasterWord wordOf(@NonNull AccessContext caller, boolean administrator, @NonNull String install,
                                      @NonNull List<String> scopes) {
        MasterWord word = MasterWord.of(caller, scopes);
        return administrator ? word : word.ofRecords(Set.of(ManagePanel.ACCESS.value()),
            HeldRights.given(Set.of(install), caller).getOrDefault(install, Map.of()));
    }

    @Override
    public PeerCalls.@NonNull Answer carry(@NonNull String install, PeerCalls.@NonNull Call call) {
        AccessContext caller = call.caller();
        UUID id = Uuids.canonical(install);
        Row server = id == null ? null : LinkedServers.byId(id);
        CarriedCallRefusal refused = refusal(server, caller);
        String name = server == null ? "" : String.valueOf((Object) server.get(LinkedServerModel.NAME));
        if (refused != null || server == null) {
            CarriedCallRefusal why = Objects.requireNonNullElse(refused, CarriedCallRefusal.GONE);
            return PeerCalls.Refused.beforeDispatch(why.message(why == CarriedCallRefusal.GONE ? "" : name));
        }
        // Core validates a held operation before creating its receipt. Check a stale link at that gate too,
        // without turning the validation into a write (no order, hand-over, sync or uncertain dispatch).
        boolean needsAnswer = call.writes() || CarriedOperations.isValidation(call);
        if (needsAnswer) {
            server = LinkedServers.askedIfSilent(server);
        }
        Principal person = caller.principal();
        PrincipalRef reference = Objects.requireNonNull(person.reference(), "an administrator's account");
        // A change asked of a server already known silent is refused before it is sent, in the words its things'
        // pages say it with: sent, it could only answer "may or may not have been made". A prompt call (a live
        // view's open) is refused so too: sent, it could only wait for its deadline.
        if ((needsAnswer || call.prompt())
                && LinkState.of(server) == LinkState.NOT_ANSWERING) {
            return PeerCalls.Refused.beforeDispatch(HohenheimMicrocopy.LINKED_SERVER.of("linked_server_tool_silent")
                .withArg("name", name).withArg("since", LinkedServers.silentSince(name,
                    server.get(LinkedServerModel.LAST_SEEN_AT), caller.getReader())));
        }
        // A read of a server known silent answers what this server remembers, as its things' pages show it.
        PeerCalls.Answer remembered = LinkState.of(server) == LinkState.NOT_ANSWERING
            ? remembered(server, call) : null;
        if (remembered != null) {
            return remembered;
        }
        MasterWord word = wordOf(caller, HohenheimAccess.isAdmin(caller), install,
            person instanceof ScopedPrincipal scoped ? scoped.scopes() : List.of());
        // The one carried call that moves an app carries the master's order with it: what the managed server can ask
        // its master a step of that move under (AppMoveOrders), made from what this master knows. Every other carried
        // write carries an order the managed server asks a Git connection be handed to it under (ConnectionHandOvers).
        AppMoveOrders.Ordered order = AppMoveOrders.orderFor(server, call);
        if (order.refusal() != null) {
            return PeerCalls.Refused.beforeDispatch(order.refusal());
        }
        String ordered = order.id() != null ? order.id()
            : call.writes() ? ConnectionHandOvers.orderFor(server, call) : null;
        Map<String, Object> body = carriedBody(String.valueOf(reference.id()), person.displayName(),
            ordered == null ? word : word.withOrder(ordered), call.surface(),
            order.id() != null ? AppMoveOrders.bodySent(order.id(), call) : call.body());
        LinkCalls.Answer answer = LinkCalls.carried(server.get(LinkedServerModel.BASE_URL),
            server.get(LinkedServerModel.LINK_KEY), body, caller.locales().tags(), call.prompt());
        if (answer instanceof LinkCalls.Answered) {
            LinkedServers.heard(server);
        }
        CarriedCallRefusal unsure = call.writes() ? CarriedCallRefusal.MAY_HAVE_ARRIVED
            : CarriedCallRefusal.READ_NOT_ANSWERING;
        CarriedCallRefusal silent = call.writes() ? CarriedCallRefusal.NOT_ANSWERING
            : CarriedCallRefusal.READ_NOT_ANSWERING;
        return switch (answer) {
            case LinkCalls.Answered answered when answered.status() == 200 -> {
                if (!(answered.body().get("answer") instanceof Map<?, ?> wire)) {
                    yield refused(unsure, name);
                }
                if (call.writes()) {
                    ClusterRecords.syncNow(id);
                }
                Map<String, Object> carried = new LinkedHashMap<>();
                wire.forEach((key, value) -> carried.put(String.valueOf(key), value));
                yield new PeerCalls.Answered(carried);
            }
            case LinkCalls.Answered answered when answered.status() == 422 -> refused(MasterReach.refusedBy(server,
                answered) ? CarriedCallRefusal.ONLY_LOOK : CarriedCallRefusal.byToken(answered.body().get("refusal")),
                name);
            case LinkCalls.Answered answered when answered.status() == 401 || answered.status() == 403 ->
                refused(CarriedCallRefusal.REFUSED, name);
            // A path, surface, tool, operation or shape that server does not know yet: this call alone is refused.
            case LinkCalls.Answered answered when answered.status() == 404 || answered.status() == 400 ->
                refused(CarriedCallRefusal.NOT_KNOWN, name);
            case LinkCalls.Answered answered when answered.status() == 429 ->
                silentOrRemembered(server, call, silent, name);
            case LinkCalls.Answered answered -> silentOrRemembered(server, call, unsure, name);
            case LinkCalls.Failed failed when !failed.failure().outage() -> {
                // It speaks another link protocol since its last check: said so, and its state says it from now on.
                LinkedServers.failed(server, failed.failure());
                yield refused(Objects.requireNonNull(LinkState.ofFailure(failed.failure()).refusesCalls()), name);
            }
            case LinkCalls.Failed failed when failed.failure() == LinkFailure.UNREACHABLE ->
                silentOrRemembered(server, call, silent, name);
            case LinkCalls.Failed failed -> silentOrRemembered(server, call, unsure, name);
        };
    }

    /** @return what a call the server did not answer gets: a read, what this server remembers; else the refusal */
    private static PeerCalls.@NonNull Answer silentOrRemembered(@NonNull Row server, PeerCalls.@NonNull Call call,
                                                                @NonNull CarriedCallRefusal silent,
                                                                @NonNull String name) {
        PeerCalls.Answer remembered = remembered(server, call);
        return remembered != null ? remembered : refused(silent, name);
    }

    /**
     * A read tool call about a server that does not answer, answered from what this server remembers of the records
     * it names ({@link RememberedReads}), marked so; null for any other call, or a read naming nothing kept here.
     *
     * AIDEV-NOTE: a read was refused here ("nothing can be read from it now") while its pages showed what the master
     * remembers (rehearsal U1.23, 2026-11-30): one memory, said on both.
     */
    private static PeerCalls.@Nullable Answer remembered(@NonNull Row server, PeerCalls.@NonNull Call call) {
        if (call.writes() || call.prompt() || !McpCarriedCalls.SURFACE.equals(call.surface())
                // The shared read tool is named by its operation's verb alone (McpRecordTools).
                || !Objects.requireNonNull(RecordCodeOperations.READ.verb()).key().equals(call.body().get("tool"))
                || !(call.body().get("arguments") instanceof Map<?, ?> arguments)
                || !(arguments.get(McpToolSet.CODES) instanceof List<?> codes)) {
            return null;
        }
        List<String> named = new ArrayList<>();
        for (Object code : codes) {
            named.add(String.valueOf(code).trim());
        }
        String text = RememberedReads.text(ClusterRecords.peerKey(server), named, call.caller());
        if (text == null) {
            return null;
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("text", text);
        answer.put("error", false);
        answer.put("images", List.of());
        return new PeerCalls.Answered(answer);
    }

    @Override
    public boolean relay(@NonNull UUID invocation, @NonNull Map<String, Object> state) {
        if (LinkedServers.master() == null) {
            return false;
        }
        // The latest state replaces the one still waiting, except an ending one: a progress write that raced the
        // run's end never hides how it ended.
        Map<String, Object> told = Map.copyOf(withoutNulls(state));
        PENDING.merge(invocation, told, (waiting, latest) -> ended(waiting) && !ended(latest) ? waiting : latest);
        RELAY.ask();
        return true;
    }

    @Override
    public boolean tell(@NonNull UUID stream, @NonNull List<Object> frames, boolean ended) {
        Row master = LinkedServers.master();
        // A view opened before this server let its master only look ends with its next frame.
        if (master == null || LinkedServers.stopsSending(master) || MasterReach.onlyLooks()) {
            return false;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stream", stream.toString());
        body.put("frames", frames);
        body.put("ended", ended);
        LinkCalls.Answer answer = LinkCalls.frames(master.get(LinkedServerModel.BASE_URL),
            master.get(LinkedServerModel.LINK_KEY), body);
        return answer instanceof LinkCalls.Answered answered && answered.status() == 200
            && Boolean.TRUE.equals(answered.body().get("taken"));
    }

    /** @return whether the state is one a run ends with */
    private static boolean ended(@NonNull Map<String, Object> state) {
        OperationRunStatus status = state.get("status") instanceof String key ? OperationRunStatus.fromKey(key) : null;
        return status != null && status.isTerminal();
    }

    /** Sends every run state waiting to this server's master, each once, the latest of its run. */
    private static void sendRelays() {
        Row master = LinkedServers.master();
        for (UUID invocation : PENDING.keySet()) {
            Map<String, Object> state = PENDING.remove(invocation);
            if (state == null || master == null || LinkedServers.stopsSending(master)) {
                continue;
            }
            LinkCalls.Answer answer = LinkCalls.run(master.get(LinkedServerModel.BASE_URL),
                master.get(LinkedServerModel.LINK_KEY), Map.of("invocation", invocation.toString(), "state", state));
            if (!(answer instanceof LinkCalls.Answered answered) || answered.status() != 200) {
                Blast.log("CLUSTER: the master was not told how a run it carried here goes");
            }
        }
    }

    private static @NonNull Map<String, Object> withoutNulls(@NonNull Map<String, Object> state) {
        Map<String, Object> kept = new LinkedHashMap<>();
        state.forEach((key, value) -> {
            if (value != null) {
                kept.put(key, value);
            }
        });
        return kept;
    }

    /**
     * What a master asked of this server: whom it speaks for, with what word, and the call as its placement sent it.
     *
     * @param person  the person's id on the master
     * @param name    the person's name, as the master names them
     * @param word    what the master says the person may do
     * @param surface the placement the call comes from
     * @param call    the call as that surface's data
     */
    record Asked(@NonNull UUID person, @NonNull String name, @NonNull MasterWord word, @NonNull Identifier surface,
                 @NonNull Map<String, Object> call) {
    }

    /** @return what the body asks, null for a body that cannot be read as a carried call */
    @SuppressWarnings("unchecked")
    static @Nullable Asked asked(@NonNull Map<String, Object> body) {
        MasterWord word = MasterWord.read(body);
        UUID person = body.get("person") instanceof String id ? Uuids.canonical(id) : null;
        Identifier surface = body.get("surface") instanceof String id ? Identifier.tryParse(id) : null;
        if (person == null || !(body.get("name") instanceof String name) || name.isBlank() || word == null
                || surface == null || !(body.get("call") instanceof Map<?, ?> call)) {
            return null;
        }
        return new Asked(person, name, word, surface, (Map<String, Object>) call);
    }

    /**
     * @param person the person's id on the master
     * @param name   the person's name, as the master names them
     * @return the body a master carries a call in: the one shape {@link #asked} reads
     */
    static @NonNull Map<String, Object> carriedBody(@NonNull String person, @NonNull String name,
                                                    @NonNull MasterWord word, @NonNull Identifier surface,
                                                    @NonNull Map<String, Object> call) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("person", person);
        body.put("name", name);
        body.putAll(word.wire());
        body.put("surface", surface.toString());
        body.put("call", call);
        return body;
    }

    /**
     * Runs a call this server's master carried, on the master's word, as the person it names.
     *
     * @param master  this server's master, whose key the call presented
     * @param speaker the principal that master acts as here, minted by {@code reader}
     * @param reader  the one reader of shared rows, which alone speaks for a master's people
     * @param conduit the call's request: it carries the caller's languages, and the person's principal from here on
     * @return the surface's answer, null for a surface or a call this build does not serve
     * @throws be.elevenways.zenit.common.refusal.DomainRefusal FORBIDDEN when the scopes do not admit the surface
     */
    static @Nullable Map<String, Object> runHere(@NonNull Row master, @NonNull LinkedInstallPrincipal speaker,
                                                 @NonNull SharedRowsReader reader, @NonNull Asked asked,
                                                 @NonNull Conduit conduit) {
        if (!PeerCalls.serves(asked.surface()) || WITHHELD.contains(asked.surface())) {
            return null;
        }
        // The person is kept as a record of the master, so history names them by the master's name for them.
        SpokenForPrincipal person = spokenFor(master, speaker, reader, asked.person(), asked.name(), asked.word());
        ReaderFact.installForRequest(conduit, person);
        return PeerCalls.runHere(asked.surface(), asked.call(), AccessContext.of(conduit));
    }

    /**
     * @return the person this server's master speaks for, holding exactly the master's word; kept as a record of the
     *         master, so history and every list name them by the master's name for them
     */
    static @NonNull SpokenForPrincipal spokenFor(@NonNull Row master, @NonNull LinkedInstallPrincipal speaker,
                                                @NonNull SharedRowsReader reader, @NonNull UUID person,
                                                @NonNull String name, @NonNull MasterWord word) {
        UUID kept = PeerRecords.keep(ClusterRecords.peerKey(master), SpokenForPrincipal.KEPT_AS, person.toString(),
            name, "{}");
        return reader.spokenFor(speaker, kept, name, word);
    }

    /** @return the refusal as the carrier's answer */
    private static PeerCalls.@NonNull Answer refused(@NonNull CarriedCallRefusal refusal, @NonNull String name) {
        if (refusal == CarriedCallRefusal.MAY_HAVE_ARRIVED) {
            Blast.log("CLUSTER: a carried call to", name, "may or may not have been carried out");
        }
        return new PeerCalls.Refused(refusal.message(name));
    }
}
