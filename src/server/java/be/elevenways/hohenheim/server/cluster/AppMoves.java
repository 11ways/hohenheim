package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.cluster.ClusterEndpoints;
import be.elevenways.hohenheim.cluster.LinkCallError;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.auth.OperatorTrustedWrites;
import be.elevenways.hohenheim.server.backup.BackupArchive;
import be.elevenways.hohenheim.server.cms.CmsSupport;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.CarriedDatabases;
import be.elevenways.hohenheim.server.files.SiteFiles;
import be.elevenways.hohenheim.server.game.GameDomains;
import be.elevenways.hohenheim.server.instance.AppLinks;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.instance.SiteMoveFacts;
import be.elevenways.hohenheim.server.sandbox.Computers;
import be.elevenways.hohenheim.server.sandbox.Sandboxes;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.protoblast.common.typed.TypedFormatException;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.peer.SpokenForPrincipal;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.RefusalReports;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Moves an app to another server of the cluster, on the server it runs on: checked here and there, stopped, captured
 * as a backup captures it, sent straight to the other server, landed and started there, then taken out of service
 * here and its addresses repointed.
 *
 * AIDEV-NOTE: the master orders a move and is never on its path: this server asks it, under the order that came with
 * the carried call (AppMoveOrders), for the other server's ticket and half of the move's keys, then talks to that
 * server alone, over https with its certificate checked (LinkCalls.transfer). Until the other server answers that the
 * app runs there, every failure takes the move back: the transfer is thrown away there and the app runs here again
 * if it ran.
 *
 * AIDEV-NOTE: a landing whose answer never came is settled, never guessed: from the moment the archive leaves, the
 * record stores where it goes (InstanceModel.MOVE_TO, migrating, as InstanceMigrations stores a host move), and this
 * server asks its master how the move stands there ({@link #settle}). Landed: the app is taken out of service here.
 * Not landed: the other server removes what it holds and the app runs here again. No answer: it stays migrating
 * and is asked again, with a backoff, and at every boot ({@link #recoverInterrupted}), so the app ends on exactly one
 * server. While the other server answers that it still lands the app, it is asked again every {@link #ASK_INTERVAL}.
 *
 * AIDEV-NOTE: no call to the other server lasts as long as the landing: {@code land} orders it and is answered at
 * once, then {@link Run#follow} asks how it stands ({@code landing}) every few seconds, showing the other server's
 * step on the run and since when, for one patience derived from the bytes it loads ({@link #patienceFor}), told to
 * that server with the order. A step standing longer than that server expects of it ({@link #expectedFor}, told as a
 * span so no two clocks are compared) says so and when the move takes itself back. Its end is acted on within one ask
 * of the other server knowing it. A patience that runs out tells that server to take the landing back
 * ({@link Run#abandon}); only its word that nothing of the app is left there starts the app here again, as a failed
 * landing does. No word keeps the app stopped here, said so, and leaves the move to the settle above; the other
 * server takes the landing back by the same patience when the settle asks it (AppMoveReceiver.settled), so a source
 * that restarted meanwhile ends the same way.
 *
 * AIDEV-NOTE: the app's claim is held for the whole move, so nothing else changes it meanwhile; the capture and the
 * stop take the same claim again, which it allows on its own thread (InstanceService.holdingClaim). The in-flight
 * fact is stamped after the capture, which (as every verb) refuses a migrating app.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AppMoves {

    private static final JobRunnerGroup.Member SETTLES =
        RuntimeJobs.GROUP.member("hh-app-move-settle", JobRunnerGroup.StopMode.DRAIN);

    private static final Backoff SETTLE_BACKOFF =
        Backoff.exponential(Duration.ofSeconds(15), 2, Duration.ofMinutes(15));

    /** The longest wait between two asks of how a landing stands, so its end is acted on within it. */
    static final Duration ASK_INTERVAL = Duration.ofSeconds(2);

    /** The waits between asks of how a landing stands: quick at first, for an app that lands in a moment. */
    private static final Backoff ASKS = Backoff.exponential(Duration.ofMillis(250), 2, ASK_INTERVAL);

    /** What every landing is given beside its bytes: the app's start and the check that it runs. */
    static final Duration LANDING_FLOOR = Duration.ofMinutes(10);

    /** The slowest a landing is expected to restore and load its bytes, per second. */
    static final long LANDING_BYTES_PER_SECOND = 4L * 1024 * 1024;

    /**
     * How long a run follows a landing it told to take itself back before it leaves the end to the settle: taking back
     * the workload, folders and databases a landing made is quick once the step that held it ended, and a step that
     * stays held is the settle's to wait out, the app stopped here meanwhile.
     */
    static final Duration ABANDON_WAIT = Duration.ofMinutes(1);

    /**
     * How often the server an app moves to is asked again while it makes ready what the app lands on (a runtime image
     * built there takes minutes); the move's order bounds how long, and each ask is a short call.
     */
    static final Duration PREPARING_ASK_EVERY = Duration.ofSeconds(2);

    /**
     * Test seam: lose a transfer cancellation or landing reply, corrupt it, omit the order, or stop before settling.
     */
    static final AtomicReference<String> LOSE_LAND_ANSWER = new AtomicReference<>();

    private AppMoves() {
    }

    /** @return how long a landing of {@code bytes} (the archive and the databases it loads) is followed at most */
    static @NonNull Duration patienceFor(long bytes) {
        return LANDING_FLOOR.plus(expectedFor(bytes));
    }

    /**
     * How long a step of a landing that works through {@code bytes} (checks, opens or loads them) is expected to take
     * at most: what its bytes add to {@link #patienceFor}; the step that also starts the app is given the floor too.
     */
    static @NonNull Duration expectedFor(long bytes) {
        return Duration.ofSeconds(Math.max(0, bytes) / LANDING_BYTES_PER_SECOND);
    }

    /**
     * One server a move can be asked to, as this server lists them.
     *
     * @param token       its controller identity, which the Move tab posts
     * @param unavailable why it cannot be chosen now, null when it can
     */
    public record Destination(@NonNull String name, @NonNull String token, @Nullable Microcopy unavailable) {
    }

    /**
     * @return the servers an app can be moved to from this server's panel: itself and every server it manages that the
     *         person is shown; empty on a server that manages none they are shown, or has a master of its own (a move is asked from the master's panel)
     */
    public static @NonNull List<Destination> destinations() {
        if (LinkedServers.master() != null || ServerSight.managed().isEmpty()) {
            return List.of();
        }
        return AppMoveOrders.choices();
    }

    /** @return this server's master's name, null for a server without one */
    public static @Nullable String masterName() {
        Row master = LinkedServers.master();
        return master == null ? null : String.valueOf((Object) master.get(LinkedServerModel.NAME));
    }

    /** @return the name of the server holding an app another server holds, as this server knows it; null for none */
    public static @Nullable String serverOf(@NonNull HeldRow held) {
        for (Row server : LinkedServers.all()) {
            if (ClusterRecords.peerKey(server).equals(held.peer())) {
                return String.valueOf((Object) server.get(LinkedServerModel.NAME));
            }
        }
        return null;
    }

    /** The move's handler: what its operation runs, as the person the master spoke for. */
    public static @Nullable Void move(@NonNull OperationCall<Row, InstanceOperations.MoveToServerInput> call) {
        String server = call.input() == null ? null : call.input().hohenheim();
        if (server == null || server.isBlank()) {
            throw Violations.ofField(InstanceOperations.TARGET_SERVER.getName(), server,
                HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_required"));
        }
        int appId = call.subject().get(InstanceModel.ID);
        // An app already moving away, or still arriving, is in a move of its own: this one is refused before it starts.
        Row stored = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(appId)).first();
        Microcopy busy = stored == null ? null : new MoveSubject.App(appId).inMove(stored);
        if (busy != null) {
            throw settledRefusal(busy);
        }
        InstanceService instances = new InstanceService();
        try {
            // The move's own steps pass the refusals of an app in a move (MoveWork): that move is this one, the end
            // its destroy writes once the claim is let go included.
            MoveWork.run(appId, () -> instances.holdingClaim(appId, () -> {
                // A computer stays on its app's machine, and an app that owns one is refused while it does, naming
                // them, decided under the app's lease (Computers.refuseMove, the rule a host migration asks too). Its
                // task sandboxes are no data and do not move: they go first, once a new one is refused (MoveWork),
                // under the app's lease so a make in flight ends first.
                // One its server kept refuses the move. Its key stays: the app keeps its budget on its new server.
                Computers.refuseMove(appId);
                if (!Sandboxes.destroyAllOf(appId)) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("sandboxes_not_removed"));
                }
                new AppMoves.Run(call, instances, appId, server.trim()).move();
                return null;
            }));
        } catch (Unsettled unsettled) {
            throw unsettled.refusal;
        }
        return null;
    }

    /** The addresses of their own whose move runs in this process: a second move or a settle waits for its end. */
    private static final Set<Integer> ADDRESSES_MOVING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * The move of an address of its own: its handler, the same run as an app's, the address the subject. Nothing of
     * it stops: from its last look at the files on, a new upload is refused in the move's words, and it is served here
     * until it is served there.
     */
    public static @Nullable Void moveAddress(@NonNull OperationCall<Row, InstanceOperations.MoveAddressInput> call) {
        String server = call.input() == null ? null : call.input().hohenheim();
        if (server == null || server.isBlank()) {
            throw Violations.ofField(InstanceOperations.TARGET_SERVER.getName(), server,
                HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_required"));
        }
        int siteId = call.subject().get(SiteModel.ID);
        Row site = Models.get(SiteModel.class).find().noCache().where(SiteModel.ID.eq(siteId)).first();
        if (site == null) {
            throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_app_unknown"));
        }
        // One still moving away or arriving is in a move of its own (the app's refusal, both states).
        Microcopy busy = new MoveSubject.Address(siteId).inMove(site);
        if (busy != null || !ADDRESSES_MOVING.add(siteId)) {
            throw settledRefusal(busy != null ? busy : HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_moving")
                .withArg("name", String.valueOf((Object) site.get(SiteModel.NAME))).withArg("server", server.trim()));
        }
        try {
            MoveWork.runSite(siteId, () -> new AppMoves.Run(call, null, site, server.trim()).move());
        } catch (Unsettled unsettled) {
            throw unsettled.refusal;
        } finally {
            ADDRESSES_MOVING.remove(siteId);
        }
        return null;
    }

    /**
     * Boot recovery: settles every move this server's apps were leaving when an earlier process stopped, and takes
     * back what an earlier process left half landed here, its staging swept.
     */
    public static void recoverInterrupted() {
        AppMoveReceiver.recoverInterrupted();
        MoveForwards.recover();
        DatabaseBackups.sweepLeftovers(InstanceBackups.stagingRoot(), "move-out-");
        for (MoveSubject leaving : MoveSubject.leavingAll()) {
            // A container that went along with its app is settled by its app's settle (MovedFollowers.retire and
            // hereAgain): asked on its own while the app still lands there, it was taken back mid-landing there. So is
            // an address that went along with another one, whose code alone the other server landed the move under.
            if (leaving instanceof MoveSubject.App app && MovedFollowers.followsLeaving(app.id())
                    || leaving instanceof MoveSubject.Address address && MovedSharers.followsLeaving(address.id())) {
                continue;
            }
            settleNow(leaving, 0);
        }
    }

    /**
     * Boot, on every server: says when no record here is leaving or arriving (MoveWork.noneFound), so the gates of
     * what a move holds still read nothing on a person's save until a move marks one again.
     */
    public static void judgeHolds() {
        if (MoveSubject.leavingAll().isEmpty() && MoveSubject.arrivals().isEmpty()) {
            MoveWork.noneFound();
        }
    }

    /** What the server an app moves to answered of the move, as its master relayed it. */
    private record Settled(@NonNull String state, @NonNull Map<String, Object> answer) {

        boolean landed() {
            return "landed".equals(this.state);
        }

        boolean gone() {
            return "none".equals(this.state) && this.answer.size() == 1;
        }

        boolean landing() {
            return "landing".equals(this.state);
        }
    }

    /**
     * Asks the master how the move of the app {@code code} to {@code server} stands there, settling it there.
     *
     * @return its state; {@code unanswered} when no one answered
     */
    private static @NonNull Settled ask(@NonNull String code, @NonNull String server) {
        Map<String, Object> body = settleBody(code, server);
        Row master = LinkedServers.master();
        Map<String, Object> answer;
        if (master == null) {
            answer = AppMoveOrders.settle(null, body);
        } else {
            LinkCalls.Answer called = LinkCalls.move(master.get(LinkedServerModel.BASE_URL),
                master.get(LinkedServerModel.LINK_KEY), body);
            answer = called instanceof LinkCalls.Answered answered && answered.status() == 200 ? answered.body()
                : Map.of();
        }
        return new Settled(answer.get("state") instanceof String state ? state : "unanswered", answer);
    }

    /** @return what a source asks its master to settle its move: the op, the app's code and the target's name */
    static @NonNull Map<String, Object> settleBody(@NonNull String code, @NonNull String server) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("op", AppMoveOrders.OP_SETTLE);
        body.put("code", code);
        body.put("server", server);
        return body;
    }

    /**
     * What became of each moved address, as the master's settle answered it.
     *
     * AIDEV-NOTE: an unreadable report (a master of another build) is "not repointed, a person points them", never a
     * reason to keep the app here locked: the app runs there, so the retire goes on.
     *
     * @return null when the answer does not say or cannot be read: the master was not asked, did not answer, or
     *         answered in a shape this build does not read
     */
    private static @Nullable Map<String, Set<AppMoveRepoints.AddressChange>> addressesOf(
            @NonNull Map<String, Object> settled) {
        if (!settled.containsKey("addresses")) {
            return null;
        }
        try {
            return AppMoveRepoints.read(settled);
        } catch (TypedFormatException unreadable) {
            Blast.log("MOVE: the master's report of the moved addresses was not read -", unreadable.getMessage());
            return null;
        }
    }

    /**
     * Settles the move the app or address {@code holder} was leaving on: as the system, when no operation holds it;
     * asked again later while the other server cannot say.
     *
     * @param failed how many asks before this one found no answer
     */
    private static void settleNow(@NonNull MoveSubject holder, int failed) {
        Settling[] outcome = {Settling.UNKNOWN};
        ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.APP_MOVE_SETTLE, () -> {
            switch (holder) {
                case MoveSubject.App app -> {
                    int appId = app.id();
                    InstanceService instances = new InstanceService();
                    boolean ran = MoveWork.supply(appId,
                        () -> instances.settleWhenIdle(appId, () -> outcome[0] = settleStranded(holder)));
                    if (!ran && holder.leaving() == null) {
                        outcome[0] = Settling.SETTLED;
                    }
                }
                case MoveSubject.Address address -> {
                    // A move of it still running here ends it itself; the settle asks again after it.
                    if (ADDRESSES_MOVING.add(address.id())) {
                        try {
                            outcome[0] = MoveWork.supplySite(address.id(), () -> settleStranded(holder));
                        } finally {
                            ADDRESSES_MOVING.remove(address.id());
                        }
                    }
                }
            }
        });
        if (outcome[0] == Settling.LANDING) {
            // A landing that still runs there is no failure: asked again shortly, the backoff left as it was.
            SETTLES.get().scheduleAt(() -> settleNow(holder, failed), Now.instant().plus(ASK_INTERVAL));
        } else if (outcome[0] == Settling.UNKNOWN) {
            // Backoff counts failed attempts from 1: this one is the next.
            SETTLES.get().scheduleAt(() -> settleNow(holder, failed + 1), SETTLE_BACKOFF.nextAt(failed + 1));
        }
    }

    /** Where a settle of a move left it. */
    private enum Settling {
        /** Out of service here, or here again. */
        SETTLED,
        /** The other server still lands it: asked again within {@link #ASK_INTERVAL}. */
        LANDING,
        /** Nobody could say: asked again after the settle's backoff. */
        UNKNOWN
    }

    /** @return where the settle left the move: out of service here or here again, still landing there, or unknown */
    private static @NonNull Settling settleStranded(@NonNull MoveSubject subject) {
        Row record = subject.leaving();
        if (record == null) {
            return Settling.SETTLED;
        }
        String code = subject.code();
        String name = subject.name(record);
        String target = subject.movedToName(record);
        if (code == null) {
            return Settling.UNKNOWN;
        }
        if (subject.trashed(record)) {
            // Out of service already, which its retire does only once it landed: the retire is finished, unasked.
            try {
                Map<String, Object> carried = subject.carried();
                subject.retire(record, code, new LinkedHashSet<>(subject.movedHostnames(carried)), null,
                    MoveForwards.forwards(subject), carried, target, new ArrayList<>());
            } catch (RuntimeException failed) {
                Blast.log("MOVE: finishing the retire of", name, "here failed -", HohenheimViolations.reasonOf(failed));
                return Settling.UNKNOWN;
            }
            Blast.log("MOVE: the retire of", name, "here is finished;", subject.runs(), "on", target);
            return Settling.SETTLED;
        }
        Settled settled = ask(code, Objects.requireNonNull(subject.fact(record, MoveSubject.Fact.MOVE_TO)));
        try {
            if (settled.landed()) {
                // The master repointed the addresses as it answered, from its own records (AppMoveOrders.settle).
                Map<String, Set<AppMoveRepoints.AddressChange>> addresses = addressesOf(settled.answer());
                Map<String, Object> carried = subject.carried();
                List<String> moved = subject.movedHostnames(carried);
                // Forwarded before its sites go, as the move itself does it (Run.retire).
                boolean forwarding = MoveForwards.start(subject, settled.answer(), moved, addresses, settled.answer(),
                    target).forwarding();
                subject.retire(record, code, new LinkedHashSet<>(moved), null, forwarding, carried, target,
                    new ArrayList<>());
                Blast.log("MOVE:", name, subject.runs(), "on", target, "now; it was taken out of service here. Its"
                    + " addresses:", addresses == null ? "not repointed" : String.valueOf(addresses));
                return Settling.SETTLED;
            }
            if (settled.gone()) {
                subject.hereAgain(record, null);
                Blast.log("MOVE:", name, "never landed on", target, "and", subject.runs(), "here again");
                return Settling.SETTLED;
            }
        } catch (RuntimeException failed) {
            Blast.log("MOVE: settling the move of", name, "to", target, "failed -",
                HohenheimViolations.reasonOf(failed));
            return Settling.UNKNOWN;
        }
        if (settled.landing()) {
            return Settling.LANDING;
        }
        Blast.log("MOVE:", target, "cannot say yet whether", name, "landed there; asked again later");
        return Settling.UNKNOWN;
    }

    /** Gives up the code the app held here: it is the code of the app on the server it moved to. */
    static void forgetCode(int appId) {
        Model instances = Models.get(InstanceModel.class);
        InstanceModel.CODE.forget(instances, instances.getResolvedDatasource(), List.of(String.valueOf(appId)));
    }

    /**
     * @return why the app cannot move to another server now, in the words a host move uses, its following of an app
     *         aside; null when it can
     */
    static @Nullable Microcopy unmovable(@NonNull Row app) {
        int id = app.get(InstanceModel.ID);
        if (GameDomains.isPaired(id)) {
            return HohenheimViolations.instanceRefusalText("migrate_game_paired", app, null);
        }
        if (AppLinks.isLinked(id)) {
            return HohenheimViolations.instanceRefusalText("migrate_app_linked", app, null);
        }
        return InstanceBackups.moveRefusal(app);
    }

    /** @return the names each carry gives, every name once, in the order the carries give them */
    private static @NonNull List<String> union(@NonNull List<Map<String, Object>> carries,
                                               @NonNull Function<Map<String, Object>, List<String>> names) {
        Set<String> all = new LinkedHashSet<>();
        for (Map<String, Object> carried : carries) {
            all.addAll(names.apply(carried));
        }
        return List.copyOf(all);
    }

    /** One move, its state as it goes. */
    private static final class Run {

        private final OperationCall<Row, ?> call;
        /** The shared database server the caller named on the other server for an app, null for none. */
        private final @Nullable String databaseServerNamed;
        private final @Nullable InstanceService instances;
        private final int appId;
        /** The address of its own this run moves, null for an app. */
        private final @Nullable Row site;
        /** The record the move's facts and forward are stored on: the app's, or the address's. */
        private final MoveSubject holder;
        /** The addresses of their own that go along with this one, as they serve its names too (MovedSharers). */
        private List<Row> sharers = List.of();
        /** The uploads held of each address that moves since the move's last look at its files. */
        private final List<SiteFiles.Moving> uploadsHeld = new ArrayList<>();
        private final String server;
        private final AccessContext access;
        private final @Nullable Row master;
        private final @Nullable String order;
        private AppMoveOrders.@Nullable Order ownOrder;
        private Row app;
        private String code;
        private boolean stopped;
        private boolean leaving;
        /** Whether the set of access lists that move along was stored on its record (MoveSubject.carryHeld). */
        private boolean held;
        /** The carry that was sent, made under the move's hold of its record; null until it is made. */
        private @Nullable Map<String, Object> sent;
        private boolean landingPossible;
        private @Nullable String statusBefore;
        private @Nullable String transfer;
        private @Nullable String address;
        private CarriedDatabases.Outgoing databases;
        private List<Map<String, Object>> connections = List.of();
        /** The containers that take their image from the app and move with it (MovedFollowers). */
        private List<MovedFollowers.Outgoing> followers = List.of();
        private @Nullable String stepSaid;
        private @Nullable Instant stepSince;
        private @Nullable Microcopy lineShown;

        private Run(OperationCall<Row, InstanceOperations.MoveToServerInput> call, InstanceService instances,
                    int appId, String server) {
            this(call, instances, appId, null, server);
        }

        private Run(OperationCall<Row, InstanceOperations.MoveAddressInput> call,
                    @Nullable InstanceService instances, @NonNull Row site, String server) {
            this(call, instances, -1, site, server);
        }

        private Run(OperationCall<Row, ?> call,
                    @Nullable InstanceService instances, int appId, @Nullable Row site, String server) {
            this.call = call;
            this.databaseServerNamed = call.input() instanceof InstanceOperations.MoveToServerInput input
                ? input.database_server() : null;
            this.instances = instances;
            this.appId = appId;
            this.site = site;
            this.holder = site == null ? new MoveSubject.App(appId) : new MoveSubject.Address(site.get(SiteModel.ID));
            this.server = server;
            this.access = call.subjectAccess();
            this.master = LinkedServers.master();
            this.order = this.access.principal() instanceof SpokenForPrincipal spoken ? spoken.order() : null;
        }

        /** The move of an address of its own: refused in words before it starts, else carried as an app's is. */
        private void moveAddress(@NonNull Row site) {
            this.code = Objects.requireNonNull(RecordCodes.codeUnjudged(SiteModel.MODEL_ID,
                String.valueOf((Object) site.get(SiteModel.ID))), "an address's code");
            if (this.master != null && this.order == null) {
                throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_from_master")
                    .withArg("master", String.valueOf((Object) this.master.get(LinkedServerModel.NAME))));
            }
            try {
                MovedAddress.refuseBeforeStart(site);
                this.sharers = MovedSharers.refuseBeforeStart(site);
            } catch (Violations refusal) {
                throw settledRefusal(refusal.all().get(0).message());
            }
            List<Integer> claimed = new ArrayList<>();
            try {
                // Each is in this move from here on: its own move, or a settle of it, waits for this one's end.
                for (Row sharer : this.sharers) {
                    int sharerId = sharer.get(SiteModel.ID);
                    if (!ADDRESSES_MOVING.add(sharerId)) {
                        throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_moving")
                            .withArg("name", String.valueOf((Object) sharer.get(SiteModel.NAME)))
                            .withArg("server", this.server));
                    }
                    claimed.add(sharerId);
                }
                this.moveHeld(String.valueOf((Object) site.get(SiteModel.NAME)));
            } finally {
                // From its record's move facts on, those refuse its uploads (SiteFiles.requireRoom), a restart too.
                this.uploadsHeld.forEach(SiteFiles.Moving::close);
                claimed.forEach(ADDRESSES_MOVING::remove);
            }
        }

        private void move() {
            if (this.site != null) {
                this.moveAddress(this.site);
                return;
            }
            this.app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(this.appId), "the app");
            this.code = Objects.requireNonNull(RecordCodes.codeUnjudged(InstanceModel.MODEL_ID,
                String.valueOf(this.appId)), "an app's code");
            String name = String.valueOf((Object) this.app.get(InstanceModel.NAME));
            if (this.master != null && this.order == null) {
                throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_from_master")
                    .withArg("master", String.valueOf((Object) this.master.get(LinkedServerModel.NAME))));
            }
            // What it holds that a move does not take along is said now, before anything of it stops.
            try {
                requireMovable();
                this.followers = MovedFollowers.refuseBeforeStop(this.app);
                MovedSharers.refuseBeforeStop(this.app, this.followers);
                MoveLosses.refuseBeforeStop(this.app);
                // The Git connection goes along in the sealed archive: refuse now when it is not here.
                this.connections = MovedConnections.carry(this.app);
                // Measure the databases before holding them until the app is out of service here.
                this.databases = CarriedDatabases.outgoing(this.app);
            } catch (Violations refusal) {
                throw settledRefusal(refusal.all().get(0).message());
            }
            try {
                this.databases.holding(() -> {
                    this.moveHeld(name);
                    return null;
                });
            } catch (IOException failed) {
                throw refused(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_failed")
                    .withArg("reason", HohenheimViolations.reasonOf(failed)));
            }
        }

        /** The move under its databases' leases: ordered there, carried over, landed, and retired here. */
        private void moveHeld(@NonNull String name) {
            if (this.master == null) {
                AppMoveOrders.Ordered own = this.site != null
                    ? AppMoveOrders.ownAddress(this.site.get(SiteModel.ID), this.server, this.access)
                    : AppMoveOrders.own(this.appId, this.server, this.access);
                if (own.refusal() != null) {
                    throw settledRefusal(own.refusal());
                }
                this.ownOrder = AppMoveOrders.of(own.id(), "");
            }
            Map<String, Object> sites = this.holder.carry();
            // A guard this server no longer holds is refused before the other server is asked for a ticket.
            Microcopy dangling = MovedSites.guardMissing(sites, this.server);
            if (dangling != null) {
                throw settledRefusal(dangling);
            }
            MoveKeys.Half half = MoveKeys.half();
            Map<String, Object> plan = this.site != null ? this.addressPlan(half) : this.appPlan(half);
            // The access lists and sign-in providers that guard it, by name: the other server answers which it lacks.
            List<Map<String, Object>> carries = new ArrayList<>(List.of(sites));
            for (MovedFollowers.Outgoing follower : this.followers) {
                Map<String, Object> carried = MovedSites.carry(follower.id);
                Microcopy missing = MovedSites.guardMissing(carried, this.server);
                if (missing != null) {
                    throw settledRefusal(missing);
                }
                carries.add(carried);
            }
            List<String> lists = union(carries, MovedSites::accessListsNeeded);
            if (!lists.isEmpty()) {
                plan.put(MovedSites.ACCESS_LISTS, lists);
            }
            List<String> moving = union(carries, MovedSites::accessListsMoving);
            if (!moving.isEmpty()) {
                plan.put(MovedSites.ACCESS_LISTS_MOVING, moving);
            }
            List<String> providers = union(carries, MovedSites::authProvidersNeeded);
            if (!providers.isEmpty()) {
                plan.put(MovedSites.AUTH_PROVIDERS, providers);
            }
            // What the names route, so the other server judges what it serves by route; one of an earlier build by name.
            List<Map<String, Object>> routes = carries.stream()
                .flatMap(carried -> MovedSites.routes(carried).stream()).toList();
            if (!routes.isEmpty()) {
                plan.put(MovedSites.ROUTES, routes);
            }
            // The slugs a visitor's permission may be named by: the other server refuses one another address holds.
            List<Map<String, Object>> slugs = carries.stream()
                .flatMap(carried -> MovedSites.guardedSlugs(carried).stream()).toList();
            if (!slugs.isEmpty()) {
                plan.put(MovedSites.SLUGS, slugs);
            }

            // -- the master orders the other server, which checks the app may land there, makes ready there what the
            //    app lands on and it does not hold yet while the app still runs here, and mints its ticket ---------
            Map<String, Object> ticket = askMaster(AppMoveOrders.OP_TICKET, plan);
            while (text(ticket.get("preparing")) != null) {
                awaitPreparing(String.valueOf(ticket.get("server")), text(ticket.get("preparing")));
                ticket = askMaster(AppMoveOrders.OP_TICKET, plan);
            }
            continueTicketed(name, sites, half, plan, ticket);
        }

        /** @return the plan of an address of its own: its files counted; the server it leaves needs no room for them */
        private @NonNull Map<String, Object> addressPlan(MoveKeys.@NonNull Half half) {
            Row site = Objects.requireNonNull(this.site);
            List<MovedAddress.Listed> files;
            try {
                files = MovedAddress.files(MovedSharers.group(site, this.sharers));
            } catch (IOException unread) {
                throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_failed")
                    .withArg("reason", HohenheimViolations.reasonOf(unread)));
            }
            Map<String, Object> plan = new LinkedHashMap<>();
            plan.put("server", this.server);
            plan.put("code", this.code);
            plan.put("half", half.wire());
            plan.put(MovedAddress.FILE_COUNT, files.size());
            plan.put(MovedAddress.FILE_BYTES, MovedAddress.bytesOf(files));
            List<Microcopy> checked = new ArrayList<>(List.of(HohenheimMicrocopy.INSTANCE_MIGRATE
                .of("move_address_checked").withArg("count", files.size())
                .withArg("size", MovedAddress.bytesOf(files))));
            Microcopy along = MovedSharers.goingAlong(this.sharers);
            if (along != null) {
                plan.put(MovedSites.SHARERS, this.sharers.stream().map(MovedSharers::codeOf).toList());
                checked.add(along);
            }
            this.call.reportStepDone(Microcopy.sentences(checked));
            return plan;
        }

        /** @return the plan of an app: what only this server knows of it, its databases measured */
        private @NonNull Map<String, Object> appPlan(MoveKeys.@NonNull Half half) {
            long folderBytes = Objects.requireNonNullElse(InstanceVolumes.usedBytesAll(this.appId,
                HostModel.canonicalNameOf(this.app.get(InstanceModel.HOST_ID))), 0L);
            Map<String, Object> plan = new LinkedHashMap<>();
            plan.put("server", this.server);
            plan.put("code", this.code);
            plan.put("settings", InstanceModel.settingsOf(this.app));
            plan.put("declares_volumes", InstanceVolumes.declaresAny(this.appId));
            plan.put("folder_bytes", folderBytes);
            plan.put("runtime_image", InstanceBackups.runtimeImageOf(this.app));
            plan.put("backup_target", BackupTargetModel.nameOf(this.app.get(InstanceModel.BACKUP_TARGET_ID)));
            plan.put("half", half.wire());
            // The archive's format, so the other server refuses one it does not read before anything is made there.
            plan.put(AppMoveReceiver.MANIFEST, InstanceBackups.manifestFormatOf(this.appId));
            plan.put(CarriedDatabases.DATABASES, this.databases.plan());
            plan.put(CarriedDatabases.DATABASE_BYTES, this.databases.bytes());
            plan.put(CarriedDatabases.DATABASE_SERVER, databaseServer());
            List<Microcopy> checked = new ArrayList<>();
            if (this.databases.isEmpty()) {
                checked.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_checked"));
            } else {
                // The dumps are written here beside the app's folders before the archive packs them all.
                AppMoveReceiver.requireStagingRoom(Math.addExact(folderBytes, this.databases.bytes()));
                checked.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_checked_databases")
                    .withArg("size", this.databases.bytes()));
            }
            Microcopy along = MovedFollowers.goingAlong(this.followers);
            if (along != null) {
                checked.add(along);
            }
            this.call.reportStepDone(Microcopy.sentences(checked));
            return plan;
        }

        /** The move once the other server ticketed it: checked again here, carried over, landed, retired here. */
        private void continueTicketed(@NonNull String name, @NonNull Map<String, Object> sites,
                                      MoveKeys.@NonNull Half half, @NonNull Map<String, Object> plan,
                                      @NonNull Map<String, Object> ticket) {
            String ticketText = text(ticket.get("ticket"));
            this.address = text(ticket.get("address"));
            String target = String.valueOf(ticket.get("server"));
            String targetToken = text(ticket.get("token"));
            MoveKeys.Derived keys = ticketText == null ? null
                : MoveKeys.derive(half.own(), text(ticket.get("half")), ticketText);
            if (keys == null || this.address == null || targetToken == null) {
                throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_other_build"));
            }
            // Before anything stops: an archive the other server does not read is refused now. The master refuses
            // that ticket itself (AppMoveOrders.asked); this says it again for a master on a build before it did.
            Microcopy unread = AppMoveReceiver.archiveUnread(target, plan.get(AppMoveReceiver.MANIFEST),
                ticket.get(AppMoveReceiver.READS));
            if (unread != null) {
                throw settledRefusal(unread);
            }
            // Before anything stops: what the server would land unguarded or drop (one of an earlier build, or a
            // guard with no namesake there). The carry goes on as that server lands it.
            sites = judged(sites, ticket, target);
            for (MovedFollowers.Outgoing follower : this.followers) {
                judged(MovedSites.carry(follower.id), ticket, target);
            }
            // Before anything stops: addresses the master cannot point there without the target's IPv4 are said now.
            List<Microcopy> ordered = new ArrayList<>(List.of(HohenheimMicrocopy.INSTANCE_MIGRATE
                .of("move_server_ordered").withArg("server", target).withArg("host", String.valueOf(ticket.get("host")))));
            if (ticket.get("prepared") instanceof List<?> prepared) {
                for (Object line : prepared) {
                    Microcopy done = line instanceof String text ? StoredRefusalWords.read(text) : null;
                    if (done != null) {
                        ordered.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_prepared")
                            .withArg("server", target).withArg("done", done));
                    }
                }
            }
            if (!(MovedSites.hostnames(sites).isEmpty() && MovedFollowers.hostnames(this.followers).isEmpty())
                    && text(ticket.get("ipv4")) == null) {
                ordered.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_target_unaddressed_warning")
                    .withArg("server", target));
            }
            this.call.reportStepDone(Microcopy.sentences(ordered));

            // An app's archive is staged here; an address's is sent from its storages, nothing of it staged here.
            Path folder;
            try {
                folder = this.site != null ? null
                    : DatabaseBackups.ownerOnlyDirectory(InstanceBackups.stagingRoot(), "move-out-");
            } catch (IOException unwritable) {
                throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_failed")
                    .withArg("reason", HohenheimViolations.reasonOf(unwritable)));
            }
            Map<String, Object> landed;
            try {
                landed = carryOver(name, target, targetToken, ticket, ticketText, keys, folder);
            } finally {
                if (folder != null) {
                    FileTrees.deleteQuietly(folder);
                }
            }
            this.call.reportStepDone(HohenheimMicrocopy.INSTANCE_MIGRATE.of(this.site != null ? "move_address_landed"
                    : "move_server_landed")
                .withArg("code", this.code).withArg("server", target));
            retire(target, targetToken, landed, Objects.requireNonNull(this.sent, "the carry that was sent"));
        }

        /**
         * @return the carry as the server it goes to lands it ({@link MovedSites#landedBy})
         * @throws DomainRefusal in words when that server would land a site or path unguarded or drop a part, as its
         *                       ticket {@code answered} says
         */
        private @NonNull Map<String, Object> judged(@NonNull Map<String, Object> carried,
                                                    @NonNull Map<String, Object> answered, @NonNull String target) {
            Map<String, Object> landed = MovedSites.landedBy(carried, answered.get(MovedSites.CARRIES));
            Microcopy dropped = MovedSites.notCarried(landed, answered.get(MovedSites.CARRIES),
                answered.get(MovedSites.ACCESS_LISTS_LACKING), answered.get(MovedSites.AUTH_PROVIDERS_LACKING), target);
            if (dropped != null) {
                throw settledRefusal(dropped);
            }
            return landed;
        }

        /**
         * @return the carry that is sent: made while the move holds its record, from the set of access lists that move
         *         along, which it stores first (MoveSubject.carryHeld), and judged against the ticket again
         */
        private @NonNull Map<String, Object> sentCarry(@NonNull Map<String, Object> answered, @NonNull String target) {
            this.held = true;
            this.sent = judged(this.holder.carryHeld(answered.get(MovedSites.CARRIES)), answered, target);
            return this.sent;
        }

        /**
         * Waits one ask's interval while the other server makes ready what the app lands on, the app running here, its
         * step saying what it makes.
         *
         * AIDEV-NOTE: the run's live progress line and the step's line once done are both the words themselves, read
         * in each viewer's language (OperationCall.reportProgressMessage).
         *
         * @param doing what the other server makes now, as its answer's words line
         * @throws DomainRefusal when the run was asked to stop meanwhile, or its thread to end
         */
        private void awaitPreparing(@NonNull String target, @Nullable String doing) {
            Microcopy words = StoredRefusalWords.read(doing);
            if (words != null) {
                this.call.reportProgressMessage(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_preparing")
                    .withArg("server", target).withArg("doing", words));
            }
            try {
                Pace.sleep(PREPARING_ASK_EVERY, this.call::stopRequested);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_prepare_stopped")
                    .withArg("server", target));
            }
            if (this.call.stopRequested()) {
                throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_prepare_stopped")
                    .withArg("server", target));
            }
        }

        /**
         * Stops the app, captures and sends it, and lands it there; any failure before it landed takes it back.
         *
         * @param answered the other server's ticket answer, which the carry that is sent is judged against again
         * @param folder   the staging folder of an app's archive; null for an address, sent from its storages
         */
        private @NonNull Map<String, Object> carryOver(@NonNull String name, @NonNull String target,
                                                       @NonNull String targetToken,
                                                       @NonNull Map<String, Object> answered, @NonNull String ticket,
                                                       MoveKeys.@NonNull Derived keys, @Nullable Path folder) {
            try {
                if (this.site != null) {
                    return this.sendAndLand(name, target, targetToken, ticket, keys,
                        this.packAddress(name, target, targetToken, answered, ticket, keys));
                }
                Path staging = Objects.requireNonNull(folder, "an app's staging folder");
                boolean wasRunning = InstanceModel.STATUS_RUNNING.equals(this.app.get(InstanceModel.STATUS));
                List<Microcopy> stops = new ArrayList<>();
                if (wasRunning && standsStill()) {
                    this.instances.stop(this.appId);
                    this.stopped = true;
                    stops.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_stopped").withArg("name", name));
                }
                for (MovedFollowers.Outgoing follower : this.followers) {
                    if (InstanceModel.STATUS_RUNNING.equals(follower.row().get(InstanceModel.STATUS))
                            && MovedFollowers.standsStill(follower.id)) {
                        this.instances.stop(follower.id);
                        follower.stopped = true;
                        stops.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_stopped")
                            .withArg("name", follower.name));
                    }
                }
                if (stops.isEmpty()) {
                    this.call.reportStepSkipped();
                } else {
                    this.call.reportStepDone(Microcopy.sentences(stops));
                }
                Path archive = staging.resolve("archive.hib");
                OutgoingArchive outgoing;
                // Held from here, until the stamp after its capture takes over: which access lists move along is
                // stored, then the carry that is sent is made from that set, nothing of it changed by a person since.
                List<MoveWork.Held> holds = new ArrayList<>();
                try (var ignored = MoveWork.hold(this.appId, target)) {
                    for (MovedFollowers.Outgoing follower : this.followers) {
                        holds.add(MoveWork.hold(follower.id, target));
                        follower.held = true;
                        follower.sent = judged(MovedSites.carryHeld(follower.id, answered.get(MovedSites.CARRIES)),
                            answered, target);
                    }
                    Map<String, Object> moved = new LinkedHashMap<>();
                    moved.put("code", this.code);
                    moved.put("sites", this.sentCarry(answered, target));
                    moved.put(CarriedDatabases.DATABASE_SERVER, databaseServer());
                    moved.put(MovedConnections.CONNECTIONS, MovedConnections.told(this.connections,
                        Boolean.TRUE.equals(answered.get(AppMoveReceiver.UNNAMED))));
                    // Its source's reach travels as this server gives it (OperatorTrustedWrites.carriedMark).
                    moved.put(InstanceModel.TARGET_TRUSTED.getName(),
                        OperatorTrustedWrites.carriedMark(InstanceModel.class, this.app));
                    Map<String, Path> dumps = this.databases.dump(staging.resolve("databases"), moved,
                        keys.archive(ticket));
                    // Each follower in an archive of its own, carried in the app's beside its dumps.
                    dumps.putAll(MovedFollowers.capture(this.followers, moved, staging, keys.archive(ticket)));
                    new InstanceBackups().captureForMove(this.appId, (manifest, files) -> {
                        Map<String, Path> carried = new LinkedHashMap<>(files);
                        carried.putAll(dumps);
                        BackupArchive.create(manifest.withMoved(moved), carried, archive, keys.archive(ticket));
                    });
                    outgoing = OutgoingArchive.staged(archive);
                    this.call.reportStepDone(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_archived")
                        .withArg("size", outgoing.size()));
                    // From here the app may end up there: the record says where it goes before a byte leaves.
                    this.statusBefore = this.instances.markMovingAway(this.appId, targetToken, target, this.stopped);
                    this.leaving = true;
                    for (MovedFollowers.Outgoing follower : this.followers) {
                        // Stamped under its own claim, as the app's stamp is under the claim this move holds.
                        MoveWork.run(follower.id, () -> this.instances.holdingClaim(follower.id,
                            () -> this.instances.markMovingAway(follower.id, targetToken, target, follower.stopped)));
                        follower.leaving = true;
                    }
                } finally {
                    holds.forEach(MoveWork.Held::close);
                }
                return this.sendAndLand(name, target, targetToken, ticket, keys, outgoing);
            } catch (IOException | RuntimeException failed) {
                if (failed instanceof Unsettled unsettled) throw unsettled;
                if (this.landingPossible) {
                    Blast.log("MOVE: could not follow", name, "on", target, HohenheimViolations.reasonOf(failed));
                    SETTLES.get().scheduleAt(() -> settleNow(this.holder, 0), Now.instant().plus(ASK_INTERVAL));
                    throw unknownLanding(name, target);
                }
                RuntimeException said = failed instanceof DomainRefusal || failed instanceof Violations
                    ? (RuntimeException) failed : refused(failedWords(failed));
                switch (takeBack(name)) {
                    case WHOLE -> throw said;
                    // Here and stopped is known: the move's words, then that it is here stopped, its start a person's.
                    case STOPPED_HERE -> throw settledRefusal(Microcopy.sentences(List.of(
                        said instanceof DomainRefusal refusal ? refusal.shown()
                            : ((Violations) said).all().get(0).message(),
                        HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_stopped_here").withArg("name", name))));
                    // The other server's word that it dropped the transfer, or the record's word that it is here
                    // again, missing: nothing is established, so the refusal says so and invites no repeat.
                    case UNKNOWN -> throw outcomeUnknown(said);
                }
                throw said;
            }
        }

        /**
         * Measures the archive of the address and those that go along with it: their uploads held from the last look at
         * their files on (SiteFiles.moveStarts, refused in the move's words), their records saying where they go and
         * the carry that is sent made from what they store (MoveSubject.carryHeld), their files packed straight from
         * their storages into the measure, nothing written here.
         *
         * @return the archive, sent and landed as an app's is, packed again from the storages as it is sent
         */
        private @NonNull OutgoingArchive packAddress(@NonNull String name, @NonNull String target,
                                                     @NonNull String targetToken,
                                                     @NonNull Map<String, Object> answered, @NonNull String ticket,
                                                     MoveKeys.@NonNull Derived keys) throws IOException {
            Row asked = Objects.requireNonNull(this.site);
            List<Integer> siteIds = MovedSharers.group(asked, this.sharers).stream()
                .map(site -> (Integer) site.get(SiteModel.ID)).toList();
            if (!MovedSharers.group(asked, MovedSharers.along(asked)).stream()
                    .map(site -> (Integer) site.get(SiteModel.ID)).toList().equals(siteIds)) {
                throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_sharers_changed")
                    .withArg("name", name));
            }
            for (Row site : MovedSharers.group(asked, this.sharers)) {
                this.uploadsHeld.add(SiteFiles.moveStarts(site.get(SiteModel.ID), HohenheimMicrocopy.INSTANCE_MIGRATE
                    .of("move_address_uploads_held").withArg("name", String.valueOf((Object) site.get(SiteModel.NAME)))
                    .withArg("server", target)));
            }
            this.call.reportStepDone(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_held").withArg("name", name));
            // From here it may end up there: its record says where it goes before anything of it is read to be sent,
            // then which access lists move along, from which the carry that is sent is made. Its own record first: a
            // take-back or a settle of it ends the move of those that go along too, whichever were written.
            for (int siteId : siteIds) {
                Map<String, Object> facts = new LinkedHashMap<>();
                facts.put(SiteMoveFacts.MOVE_TO, targetToken);
                facts.put(SiteMoveFacts.MOVE_TO_NAME, target);
                facts.put(SiteMoveFacts.MOVE_WITH, siteId == this.holder.id() ? null : String.valueOf(this.holder.id()));
                SiteMoveFacts.write(siteId, facts);
                this.leaving = true;
            }
            Map<String, Object> sent = this.sentCarry(answered, target);
            // Their last look at their files: read as stored now (a storage move before the hold switched where they are).
            List<MovedAddress.Listed> files = MovedAddress.files(MovedSharers.group(Objects.requireNonNull(
                this.holder.leaving(), "the moving address"), MovedSharers.leaving(this.holder.id())));
            Map<String, Object> moved = new LinkedHashMap<>();
            moved.put("code", this.code);
            moved.put("sites", sent);
            OutgoingArchive outgoing = MovedAddress.outgoing(keys.archive(ticket), moved, files,
                HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_sent_changed").withArg("name", name)
                    .withArg("server", target));
            this.call.reportStepDone(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_archived")
                .withArg("size", outgoing.size()));
            return outgoing;
        }

        /** Sends the archive, orders its landing and follows it to its end; the one transfer of every subject. */
        private @NonNull Map<String, Object> sendAndLand(@NonNull String name, @NonNull String target,
                                                         @NonNull String targetToken, @NonNull String ticket,
                                                         MoveKeys.@NonNull Derived keys,
                                                         @NonNull OutgoingArchive outgoing) throws IOException {
            {
                long size = outgoing.size();
                send(ticket, keys, outgoing);
                this.call.reportStepDone(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_transferred")
                    .withArg("server", target).withArg("size", size));
                String lose = LOSE_LAND_ANSWER.getAndSet(null);
                Duration patience = patienceFor(Math.addExact(size, this.databaseBytes()));
                String checksum = outgoing.sha256();
                // AIDEV-NOTE: even an exception sending the order can follow its acceptance.
                this.landingPossible = true;
                LinkCalls.Answer answer = "unsent".equals(lose) ? null : LinkCalls.transfer(
                    Objects.requireNonNull(this.address), ClusterEndpoints.MOVE_LAND,
                    Objects.requireNonNull(this.transfer), Map.of("sha256", checksum,
                        "patience_ms", patience.toMillis()));
                if ("dropped".equals(lose)) answer = null;
                if ("malformed".equals(lose)) answer = new LinkCalls.Answered(200, Map.of());
                if ("stopped".equals(lose)) throw unknownLanding(name, target);
                if (answer instanceof LinkCalls.Answered answered && answered.status() == 200) {
                    Map<String, Object> body = answered.body();
                    // A legacy peer may answer the landing itself. Only an explicit refusal permits a restart.
                    if (confirmsLanding(body)) return body;
                    checkLandingRefusal(body, Set.of("refusal"));
                }
                // Ordered, or its answer lost on the way: either way the landing is followed there.
                return follow(name, target, targetToken, patience);
            }
        }

        private boolean confirmsLanding(@NonNull Map<String, Object> body) {
            return Boolean.TRUE.equals(body.get("landed")) && this.code.equals(body.get("code"))
                && !body.containsKey("refusal") && !body.containsKey("landing");
        }

        /** A refusal stands alone in a direct reply and beside the state in a landing poll. */
        private void checkLandingRefusal(@NonNull Map<String, Object> body, @NonNull Set<String> fields) {
            if (!body.keySet().equals(fields)) return;
            DomainRefusal refusal = refusedBy(body);
            if (refusal.isFinalReport()) throw notLanded(refusal);
        }

        private @NonNull DomainRefusal notLanded(@NonNull DomainRefusal report) {
            this.landingPossible = false;
            this.transfer = null;
            return report;
        }

        private @NonNull Unsettled unknownLanding(@NonNull String name, @NonNull String target) {
            return new Unsettled(outcomeUnknown(refused(HohenheimMicrocopy.INSTANCE_MIGRATE
                .of("move_server_land_unknown").withArg("server", target).withArg("name", name))));
        }

        /**
         * Follows the landing ordered there by short asks, its step shown on this run, until it ended or the
         * patience ran out, which tells that server to take it back. Landed: its answer. Failed or taken back:
         * refused in its words, what it made there taken back by it. Not heard of there (never ordered, or that
         * server restarted since): settled as a lost answer is.
         *
         * @throws Unsettled when no word came that nothing of the app is left there: the settle follows it from here
         */
        private @NonNull Map<String, Object> follow(@NonNull String name, @NonNull String target,
                                                    @NonNull String targetToken, @NonNull Duration patience) {
            Instant until = Now.instant().plus(patience);
            Map<String, Object> ended;
            try {
                ended = asks(name, target, patience, until);
                if (ended == null) {
                    ended = abandon(name, target, patience);
                }
            } catch (NotHeard unheard) {
                return settleLost(name, target, targetToken);
            }
            Object state = ended.get("state");
            if ("landed".equals(state) && confirmsLanding(ended)) return ended;
            if ("abandoned".equals(state) && ended.size() == 1) {
                throw notLanded(settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_landing_abandoned")
                    .withArg("server", target).withArg("name", name).withArg("waited", patience)));
            }
            if ("failed".equals(state)) checkLandingRefusal(ended, Set.of("state", "refusal"));
            return settleLost(name, target, targetToken);
        }

        /**
         * Asks the other server how the landing stands every few seconds, its step shown on this run, until it ended
         * or {@code within} ran out.
         *
         * @param until when the move takes itself back, said of a step standing longer than expected; null once it
         *              was told to
         * @return the landing's end as that server answers it, null when it still lands
         * @throws NotHeard when that server knows no landing of this transfer, or ended it saying neither: the record
         *                  says how it stands
         */
        private @Nullable Map<String, Object> asks(@NonNull String name, @NonNull String target,
                                                   @NonNull Duration within, @Nullable Instant until) throws NotHeard {
            String address = Objects.requireNonNull(this.address);
            String transfer = Objects.requireNonNull(this.transfer);
            try {
                return Retry.of(ASKS, Integer.MAX_VALUE).within(within)
                    .judgedBy(failure -> failure instanceof StillLanding ? Retry.Verdict.AGAIN : Retry.Verdict.FINAL)
                    .<Map<String, Object>, Unanswered>run(() -> {
                        LinkCalls.Answer asked = LinkCalls.transfer(address, ClusterEndpoints.MOVE_LANDING, transfer,
                            Map.of());
                        if (!(asked instanceof LinkCalls.Answered answered)) {
                            // No answer this time: the landing goes on there whatever this ask met on its way.
                            throw new StillLanding();
                        }
                        if (answered.status() != 200) throw new NotHeard();
                        if ("landing".equals(answered.body().get("state"))) {
                            show(name, target, answered.body(), until);
                            throw new StillLanding();
                        }
                        // Only follow judges terminal evidence; every other shape goes to the master.
                        return answered.body();
                    });
            } catch (StillLanding stillLanding) {
                return null;
            } catch (Unanswered unheard) {
                throw new NotHeard();
            }
        }

        /**
         * Shows on this run the step the landing is at and since when: a step standing longer than the other server
         * expects of it, by more than the one ask this run sees it at, says so and when the move takes itself back; a
         * server of an earlier build tells no expectation. A landing told to take itself back says that.
         */
        private void show(@NonNull String name, @NonNull String target, @NonNull Map<String, Object> answer,
                          @Nullable Instant until) {
            Microcopy line;
            if (Boolean.TRUE.equals(answer.get("abandoning"))) {
                line = HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_abandoning").withArg("server", target)
                    .withArg("name", name);
            } else {
                Microcopy step = answer.get("step") instanceof String said ? StoredRefusalWords.read(said) : null;
                String words = step == null ? null : CmsSupport.resolvedTextOrDefault(step);
                if (words == null) {
                    return;
                }
                Long standing = answer.get("step_for_ms") instanceof Number number ? number.longValue() : null;
                Long expected = answer.get("step_expected_ms") instanceof Number number ? number.longValue() : null;
                if (!words.equals(this.stepSaid)) {
                    this.stepSaid = words;
                    this.stepSince = standing == null ? Now.instant() : Now.instant().minusMillis(standing);
                }
                line = until != null && standing != null && expected != null
                    && standing > expected + ASK_INTERVAL.toMillis()
                    ? HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_landing_late").withArg("step", step)
                        .withArg("since", this.stepSince).withArg("until", until)
                    : HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_landing_since").withArg("step", step)
                        .withArg("since", this.stepSince);
            }
            if (!line.equals(this.lineShown)) {
                this.lineShown = line;
                this.call.reportProgressMessage(line);
            }
        }

        /**
         * Tells the other server, its landing outlasting {@code waited}, to take it back, and follows that a while.
         *
         * AIDEV-NOTE: the app starts here again only on that server's word that nothing of it is left there
         * ({@code abandoned}, or a failure it took back); no word, or no end of it within {@link #ABANDON_WAIT},
         * keeps it stopped here: two copies of one app running is the one outcome worse than the downtime.
         *
         * @return the landing's end as that server answers it
         * @throws Unsettled when that server did not answer, or did not end the landing yet: the settle follows it
         * @throws NotHeard  when that server knows no landing of this transfer, or ended it saying neither
         */
        private @NonNull Map<String, Object> abandon(@NonNull String name, @NonNull String target,
                                                     @NonNull Duration waited) throws NotHeard {
            LinkCalls.Answer told = LinkCalls.transfer(Objects.requireNonNull(this.address),
                ClusterEndpoints.MOVE_ABORT, Objects.requireNonNull(this.transfer), Map.of());
            Map<String, Object> ended = null;
            boolean taking = false;
            if (told instanceof LinkCalls.Answered answered) {
                if (answered.status() != 200) throw new NotHeard();
                if (!"landing".equals(answered.body().get("state"))) return answered.body();
                taking = Boolean.TRUE.equals(answered.body().get("abandoning"));
                ended = asks(name, target, ABANDON_WAIT, null);
            }
            if (ended != null) {
                return ended;
            }
            this.transfer = null;
            Blast.log("MOVE: the landing of", name, "on", target, "outlasted", waited, "-",
                !(told instanceof LinkCalls.Answered) ? "the order to take it back was not answered"
                : taking ? "it is being taken back" : "it still lands", "; the app stays stopped here");
            SETTLES.get().scheduleAt(() -> settleNow(this.holder, 0), Now.instant().plus(ASK_INTERVAL));
            throw new Unsettled(outcomeUnknown(refused(HohenheimMicrocopy.INSTANCE_MIGRATE
                .of(told instanceof LinkCalls.Answered ? "move_server_abandon_pending"
                    : "move_server_abandon_unanswered")
                .withArg("server", target).withArg("name", name).withArg("waited", waited))));
        }

        /**
         * The landing was not heard of there: asks the master how it stands. Landed: its answer. Not landed: taken
         * back here. Unknown: the app stays migrating and the move is settled later.
         */
        private @NonNull Map<String, Object> settleLost(@NonNull String name, @NonNull String target,
                                                        @NonNull String targetToken) {
            Settled settled = ask(this.code, targetToken);
            if (settled.landed()) {
                this.transfer = null;
                Map<String, Object> landed = new LinkedHashMap<>(settled.answer());
                landed.put("landed", true);
                return landed;
            }
            if (settled.gone()) {
                throw notLanded(settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_land_not_landed")
                    .withArg("server", target).withArg("name", name)));
            }
            this.transfer = null;
            SETTLES.get().scheduleAt(() -> settleNow(this.holder, 1), settled.landing()
                ? Now.instant().plus(ASK_INTERVAL) : SETTLE_BACKOFF.nextAt(1));
            throw unknownLanding(name, target);
        }

        /**
         * Opens the transfer with the ticket and sends the archive in parts as it is written, one part held at once.
         *
         * @throws DomainRefusal          when the other server did not take a part: no landing is ordered
         * @throws OutgoingArchive.Changed when the bytes written were not the measured ones (a file changed between
         *                                an address's two packs): no landing is ordered
         */
        private void send(@NonNull String ticket, MoveKeys.@NonNull Derived keys, @NonNull OutgoingArchive outgoing)
                throws IOException {
            String address = Objects.requireNonNull(this.address);
            String source = ControllerIdentity.token();
            Map<String, Object> open = new LinkedHashMap<>();
            open.put("code", this.code);
            open.put("source", source);
            open.put("size", outgoing.size());
            open.put("proof", keys.proof(AppMoveReceiver.openProof(ticket, this.code, source, outgoing.size())));
            LinkCalls.Answer opened = LinkCalls.transfer(address, ClusterEndpoints.MOVE_OPEN, ticket, open);
            if (!(opened instanceof LinkCalls.Answered answered) || answered.status() != 200
                    || text(answered.body().get("transfer")) == null) {
                Blast.log("MOVE: could not confirm the transfer of", this.code, "-",
                    opened instanceof LinkCalls.Answered said ? said.status() + " " + said.body().get("refusal")
                        : String.valueOf(opened));
                throw refused(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_transfer_refused"));
            }
            this.transfer = text(answered.body().get("transfer"));
            Parts parts = new Parts(address, Objects.requireNonNull(this.transfer));
            outgoing.sendTo(parts);
            parts.end();
        }

        /** The transfer's side of the bytes written into it: each part is sent once it is full, the last at its end. */
        private final class Parts extends OutputStream {

            private final @NonNull String address;
            private final @NonNull String transfer;
            private final byte @NonNull [] part = new byte[AppMoveReceiver.PART_BYTES];
            private int filled;
            private long offset;

            Parts(@NonNull String address, @NonNull String transfer) {
                this.address = address;
                this.transfer = transfer;
            }

            @Override
            public void write(int value) {
                this.write(new byte[] {(byte) value}, 0, 1);
            }

            @Override
            public void write(byte @NonNull [] bytes, int offset, int length) {
                while (length > 0) {
                    int taken = Math.min(length, this.part.length - this.filled);
                    System.arraycopy(bytes, offset, this.part, this.filled, taken);
                    this.filled += taken;
                    offset += taken;
                    length -= taken;
                    if (this.filled == this.part.length) {
                        this.sendPart();
                    }
                }
            }

            @Override
            public void close() {
                // A writer that closes its own stream ends nothing here: end() sends the last part.
            }

            /** Sends what is held as the last part. */
            void end() {
                if (this.filled > 0) {
                    this.sendPart();
                }
            }

            private void sendPart() {
                byte[] data = this.filled == this.part.length ? this.part : Arrays.copyOf(this.part, this.filled);
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("offset", this.offset);
                body.put("data", Base64.getEncoder().encodeToString(data));
                LinkCalls.Answer sent = LinkCalls.transfer(this.address, ClusterEndpoints.MOVE_PART, this.transfer,
                    body);
                if (!(sent instanceof LinkCalls.Answered took) || took.status() != 200
                        || !(took.body().get(AppMoveReceiver.RECEIVED) instanceof Number received)
                        || received.longValue() != this.offset + this.filled) {
                    throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_transfer_broke")
                        .withArg("sent", this.offset));
                }
                this.offset += this.filled;
                this.filled = 0;
            }
        }

        /** How far a take-back of a move that did not land got. */
        private enum TakenBack {
            /** Confirmed whole: the transfer dropped there, and here it is as it was. */
            WHOLE,
            /** Here, its record as before and the transfer dropped there, but stopped: its start here failed. */
            STOPPED_HERE,
            /** Not established: the other server did not confirm it dropped the transfer, or the record stays leaving. */
            UNKNOWN
        }

        /** Only confirmed compensation lets a move's refusal stand as a final report. */
        private @NonNull TakenBack takeBack(@NonNull String name) {
            boolean confirmed = true;
            if (this.transfer != null && this.address != null) {
                try {
                    LinkCalls.Answer abort = LinkCalls.transfer(this.address, ClusterEndpoints.MOVE_ABORT,
                        this.transfer, Map.of());
                    confirmed = !"abort".equals(LOSE_LAND_ANSWER.getAndSet(null))
                        && abort instanceof LinkCalls.Answered reply && reply.status() == 200
                        && reply.body().equals(Map.of(AppMoveReceiver.ABORTED, true));
                } catch (RuntimeException unanswered) {
                    Blast.log("MOVE: abort not confirmed for", name, HohenheimViolations.reasonOf(unanswered));
                    confirmed = false;
                }
                this.transfer = null;
            }
            if (this.leaving) {
                try {
                    this.holder.hereAgain(Objects.requireNonNull(this.site != null ? this.site : this.app),
                        Objects.requireNonNullElse(this.statusBefore, InstanceModel.STATUS_STOPPED));
                    this.leaving = false;
                } catch (RuntimeException uncleared) {
                    // Still stored as leaving: the stranded settle's backoff (and the boot's) asks again and, the
                    // landing gone there, clears and restarts it as this would have.
                    Blast.log("MOVE: could not mark", name, "as here again after a failed move -",
                        HohenheimViolations.reasonOf(uncleared));
                    SETTLES.get().scheduleAt(() -> settleNow(this.holder, 1), SETTLE_BACKOFF.nextAt(1));
                    return TakenBack.UNKNOWN;
                }
            } else if (this.held && this.site == null) {
                // Held but never stamped: the set it stored goes, so nothing reads it as a move's.
                try {
                    MovedSites.unhold(this.appId);
                    for (MovedFollowers.Outgoing follower : this.followers) {
                        if (follower.held) {
                            MovedSites.unhold(follower.id);
                        }
                    }
                } catch (RuntimeException uncleared) {
                    Blast.log("MOVE: could not take the stored access lists off", name, "-",
                        HohenheimViolations.reasonOf(uncleared));
                }
            }
            // A move that did not land gives the address back its uploads at once.
            this.uploadsHeld.forEach(SiteFiles.Moving::close);
            this.uploadsHeld.clear();
            if (this.stopped) {
                try {
                    this.instances.start(this.appId, DeployTrigger.SYSTEM);
                } catch (RuntimeException restart) {
                    Blast.log("MOVE: could not start", name, "again after a failed move -",
                        HohenheimViolations.reasonOf(restart));
                    this.call.reportStepUndone(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_not_restarted")
                        .withArg("name", name));
                    return confirmed ? TakenBack.STOPPED_HERE : TakenBack.UNKNOWN;
                }
                this.call.reportStepUndone(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_restarted")
                    .withArg("name", name));
            }
            // A follower the move stopped before any stamp starts again here; a stamped one its app's hereAgain starts.
            for (MovedFollowers.Outgoing follower : this.followers) {
                if (follower.stopped && !follower.leaving) {
                    try {
                        this.instances.start(follower.id, DeployTrigger.SYSTEM);
                    } catch (RuntimeException restart) {
                        Blast.log("MOVE: could not start", follower.name, "again after a failed move -",
                            HohenheimViolations.reasonOf(restart));
                        this.call.reportStepUndone(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_not_restarted")
                            .withArg("name", follower.name));
                        return confirmed ? TakenBack.STOPPED_HERE : TakenBack.UNKNOWN;
                    }
                }
            }
            return confirmed ? TakenBack.WHOLE : TakenBack.UNKNOWN;
        }

        /**
         * Has the master settle the landed move, which repoints its addresses while it still knows them, then takes
         * the app out of service here, and says what remains.
         */
        private void retire(@NonNull String target, @NonNull String targetToken, @NonNull Map<String, Object> landed,
                            @NonNull Map<String, Object> sites) {
            List<String> hostnames = new ArrayList<>(MovedSites.hostnames(sites));
            hostnames.addAll(MovedFollowers.hostnames(this.followers));
            // A master that settled a lost landing repointed already: its answer says what became of each address.
            Map<String, Object> repointing = landed;
            Map<String, Set<AppMoveRepoints.AddressChange>> addresses = addressesOf(landed);
            if (addresses == null && !hostnames.isEmpty()) {
                Settled settled = ask(this.code, targetToken);
                repointing = settled.answer();
                addresses = settled.landed() ? addressesOf(repointing) : null;
                if (addresses == null) {
                    Blast.log("MOVE: the addresses of", this.code, "were not repointed: the master answered",
                        settled.state());
                }
            }
            List<Microcopy> outcome = new ArrayList<>();
            outcome.add(this.site != null ? HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_outcome")
                .withArg("code", this.code).withArg("server", target)
                : HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_outcome").withArg("code", this.code)
                .withArg("server", target).withArg("host", String.valueOf(landed.get("host"))));
            // From here no visitor meets neither server: the forward answers the moved names before their sites go.
            MoveForwards.Started forward = MoveForwards.start(this.holder, landed, hostnames, addresses, repointing,
                target);
            try {
                this.holder.retire(Objects.requireNonNull(this.site != null ? this.site : this.app), this.code,
                    new LinkedHashSet<>(hostnames), this.access, forward.forwarding(), sites, target, outcome);
                if (forward.words() != null) {
                    outcome.add(forward.words());
                }
                this.call.reportStepDone(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_retired")
                    .withArg("server", LinkedServers.ownName()));
            } catch (MoveSubject.Unfinished unfinished) {
                // Out of service, still stored as leaving: the settle's backoff and each boot finish it.
                SETTLES.get().scheduleAt(() -> settleNow(this.holder, 1), SETTLE_BACKOFF.nextAt(1));
                if (forward.words() != null) {
                    outcome.add(forward.words());
                }
                outcome.add(unfinished.words());
                this.call.reportStepUndone(unfinished.words());
            } catch (RuntimeException failed) {
                // Still migrating, its destination stored: the settle finishes what this left.
                SETTLES.get().scheduleAt(() -> settleNow(this.holder, 1), SETTLE_BACKOFF.nextAt(1));
                outcome.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_retire_failed")
                    .withArg("server", LinkedServers.ownName())
                    .withArg("reason", HohenheimViolations.reasonOf(failed)));
                this.call.reportStepUndone(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_retire_failed")
                    .withArg("server", LinkedServers.ownName())
                    .withArg("reason", HohenheimViolations.reasonOf(failed)));
            }
            if (landed.get("replaced") instanceof Boolean replaced) {
                outcome.add(replaced ? this.holder.leftoverReplaced(target)
                    : HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_leftover_kept").withArg("server", target));
            }
            // The pool it landed on, and what failed there after it landed (a finding, never a failed landing).
            for (String said : List.of("pool", "finding")) {
                Microcopy line = landed.get(said) instanceof String text ? StoredRefusalWords.read(text) : null;
                if (line != null) {
                    outcome.add(line);
                }
            }
            // A template link binds to one server's catalog: dropped by design, and said (MoveLosses).
            String template = this.app == null ? null : MoveLosses.templateOf(this.app);
            if (template != null && !Boolean.TRUE.equals(landed.get("template_bound"))) {
                outcome.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_template_not_carried")
                    .withArg("name", String.valueOf((Object) this.app.get(InstanceModel.NAME)))
                    .withArg("template", template).withArg("server", target));
            }
            List<String> pointTo = new ArrayList<>();
            for (String family : List.of("ipv4", "ipv6")) {
                if (text(landed.get(family)) != null) {
                    pointTo.add(String.valueOf(landed.get(family)));
                }
            }
            String to = pointTo.isEmpty() ? target : String.join(" / ", pointTo);
            Map<String, Set<AppMoveRepoints.AddressChange>> said = new LinkedHashMap<>();
            for (String hostname : hostnames) {
                Set<AppMoveRepoints.AddressChange> changes = addresses == null ? null : addresses.get(hostname);
                // A name the master did not answer for is one a person points: it reached no name server here.
                said.put(hostname, changes == null || changes.isEmpty()
                    ? Set.of(AppMoveRepoints.AddressChange.OUTSIDE) : changes);
            }
            String from = text(repointing.get("from_host"));
            outcome.addAll(AppMoveRepoints.lines(said, target, to,
                Objects.requireNonNullElse(from, LinkedServers.ownName()), false));
            // What guards its sites and paths there: the lists that moved along, and the namesakes there, said.
            outcome.addAll(MovedSites.guards(sites, target, LinkedServers.ownName()));
            // The internal name of a site that is another one there: another address held it, or it has its own again.
            List<Map<String, Object>> sent = new ArrayList<>(List.of(sites));
            this.followers.stream().map(follower -> follower.sent).filter(Objects::nonNull).forEach(sent::add);
            for (Map<String, Object> carried : sent) {
                outcome.addAll(MovedSites.slugsChanged(carried, landed.get(MovedSites.LANDED_SLUGS), target,
                    LinkedServers.ownName()));
            }
            long repointed = said.values().stream()
                .filter(changes -> changes.stream().anyMatch(change -> change.repointed)).count();
            if (hostnames.isEmpty()) {
                this.call.reportStepSkipped();
            } else {
                this.call.reportStepDone(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_repointed")
                    .withArg("count", repointed).withArg("of", hostnames.size()));
            }
            this.call.reportOutcome(Microcopy.sentences(outcome));
        }

        /** @return the bytes of the databases the move loads beside its archive, none for an address */
        private long databaseBytes() {
            return this.databases == null ? 0 : this.databases.bytes();
        }

        /** The refusals of an app that cannot move to another server now, each in the words a host move uses. */
        private void requireMovable() {
            Integer followed = this.app.get(InstanceModel.IMAGE_APP_ID);
            if (followed != null) {
                Row followedApp = Models.get(InstanceModel.class).findById(followed);
                throw Violations.ofForm(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_follower_alone")
                    .withArg("name", String.valueOf((Object) this.app.get(InstanceModel.NAME)))
                    .withArg("app", followedApp == null ? String.valueOf(followed)
                        : String.valueOf((Object) followedApp.get(InstanceModel.NAME))));
            }
            Microcopy unmovable = unmovable(this.app);
            if (unmovable != null) {
                throw Violations.ofForm(unmovable);
            }
        }

        /**
         * Whether the app must stand stopped while it is captured: what it writes after its capture would be lost.
         *
         * AIDEV-NOTE: a release-managed app runs an immutable image; only its kept folders, the folders it owns and its
         * databases hold what it writes. One holding none of them keeps serving here until it serves there (an app
         * built from its repository, typically), and a move that fails leaves it serving as it was.
         */
        private boolean standsStill() {
            return !InstanceKinds.isReleaseManaged(this.app.get(InstanceModel.KIND))
                || InstanceVolumes.declaresAny(this.appId) || !this.databases.isEmpty()
                || !Models.get(SharedFolderModel.class).findOwnedBy(List.of(this.appId)).isEmpty();
        }

        /** @return the shared database server the caller named on the other server, null for none */
        private @Nullable String databaseServer() {
            String named = this.databaseServerNamed;
            return named == null || named.isBlank() ? null : named.trim();
        }

        /**
         * Asks the master a step of this move under its order; on the master itself, does it here.
         *
         * @return the master's answer
         * @throws DomainRefusal in the words of a refusal, or of a master that did not answer
         */
        private @NonNull Map<String, Object> askMaster(@NonNull String op, @NonNull Map<String, Object> body) {
            Map<String, Object> asked = new LinkedHashMap<>(body);
            asked.put("op", op);
            Map<String, Object> answer;
            if (this.master == null) {
                answer = AppMoveOrders.asked(Objects.requireNonNull(this.ownOrder, "this server's own order"), asked);
            } else {
                asked.put("order", this.order);
                LinkCalls.Answer called = LinkCalls.move(this.master.get(LinkedServerModel.BASE_URL),
                    this.master.get(LinkedServerModel.LINK_KEY), asked);
                if (called instanceof LinkCalls.Failed failed && !failed.failure().outage()) {
                    // The master speaks another link protocol: said so, naming which of the two to update.
                    throw settledRefusal(Objects.requireNonNull(AppMoveOrders.unavailable(LinkState.ofFailure(
                        failed.failure()), String.valueOf((Object) this.master.get(LinkedServerModel.NAME)))));
                }
                if (called instanceof LinkCalls.Answered unknown && (unknown.status() == 400
                        || unknown.status() == 404 && LinkCallError.byToken(unknown.body().get(LinkCallError.KEY))
                        == LinkCallError.UNKNOWN_CALL)) {
                    // A step or a body the master does not know yet: refused there, nothing changed.
                    throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_other_build"));
                }
                if (called instanceof LinkCalls.Answered gone && gone.status() == 404 && LinkCallError.byToken(
                        gone.body().get(LinkCallError.KEY)) == LinkCallError.NO_SUCH_ORDER) {
                    // A known step whose order the master no longer holds (expired, or forgotten in a restart).
                    throw settledRefusal(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_order_gone")
                        .withArg("master", String.valueOf((Object) this.master.get(LinkedServerModel.NAME))));
                }
                if (!(called instanceof LinkCalls.Answered answered) || answered.status() != 200) {
                    throw refused(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_master_silent")
                        .withArg("master", String.valueOf((Object) this.master.get(LinkedServerModel.NAME))));
                }
                answer = answered.body();
            }
            if (answer.containsKey("refusal")) {
                throw refusedBy(answer);
            }
            return answer;
        }
    }

    /** A move whose landing is not known yet: an outcome-unknown refusal in its words, left migrating to be settled. */
    private static final class Unsettled extends RuntimeException {

        private final DomainRefusal refusal;

        private Unsettled(@NonNull DomainRefusal refusal) {
            super(refusal.getMessage(), null, false, false);
            this.refusal = refusal;
        }
    }

    /** An ask of how a landing stands that brought no end of it. */
    private abstract static class Unanswered extends Exception {

        private Unanswered() {
            super(null, null, false, false);
        }
    }

    /** The landing still runs there, or this ask met no answer: asked again. */
    private static final class StillLanding extends Unanswered {
    }

    /** The other server knows no landing of this transfer: never ordered, or it restarted since. */
    private static final class NotHeard extends Unanswered {
    }

    private static @NonNull DomainRefusal refusedBy(@NonNull Map<String, Object> answer) {
        Microcopy words = StoredRefusalWords.read(text(answer.get("refusal")));
        return words == null ? refused(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_other_build"))
            : settledRefusal(words);
    }

    /** Only a blocked move or a confirmed negative landing ends the invocation. */
    private static @NonNull DomainRefusal settledRefusal(@NonNull Microcopy words) {
        return refused(words).asFinalReport();
    }

    /**
     * The move has not established where its app or address is (a landing's answer lost, a take-back unconfirmed): its
     * words followed by the outcome-unknown words, so its run ends abandoned and its command is never repeated blindly.
     *
     * @param said the move's own refusal or violations
     */
    private static @NonNull DomainRefusal outcomeUnknown(@NonNull RuntimeException said) {
        return RefusalReports.interrupted("move between servers", said);
    }

    private static @NonNull DomainRefusal refused(@NonNull Microcopy words) {
        return new DomainRefusal(HohenheimRefusalReason.APP_MOVE_REFUSED, "app move refused", words);
    }

    /**
     * @return what a failure of the move before it landed is said in: an archive's change in its maker's words (an
     *         address's files changed between its two packs), anything else as the move's failure with its reason
     */
    private static @NonNull Microcopy failedWords(@NonNull Exception failed) {
        if (failed instanceof OutgoingArchive.Changed changed) {
            Microcopy words = changed.words();
            if (words != null) {
                Blast.log("MOVE: the archive was not sent as measured -", changed.getMessage());
                return words;
            }
        }
        return HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_failed")
            .withArg("reason", HohenheimViolations.reasonOf(failed));
    }

    private static @Nullable String text(@Nullable Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }
}
