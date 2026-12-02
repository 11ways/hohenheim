package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimChannels;
import be.elevenways.hohenheim.HohenheimFigureFunctions;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimStatsFunctions;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.LiveFigureState;
import be.elevenways.hohenheim.instance.LiveFigureView;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.game.GameAsk;
import be.elevenways.hohenheim.server.game.GameFactTypes;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.game.GamePatterns;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.util.SerialOutbox;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.ModelChanges;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.live.LiveServer;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;

/**
 * THE live reading of a service: what its game package's asks answer ({@link GamePackage}: "8 of 20 players online",
 * the names online, its version), asked on its published ports while somebody looks at it, ONE round per app per
 * interval however many cards, list cells and overviews show it, fanned out to every viewer, the asking stopped with
 * the last one.
 *
 * The {@link InstanceStats} shape: one session per OBSERVED instance however many tabs and list rows show it, the
 * newest figure held for a joining viewer and nothing else -- no history, no column, no disk. An answered probe is
 * passed off as current) and is asked again on {@link #SILENT_BACKOFF}, so a server that stopped answering is not
 * dialled every few seconds. An instance whose own state says it is not meant to run ({@link InstanceStatus#servable}
 * false: stopped, not deployed yet, being destroyed) is never asked: its figure says that state, read again every
 * {@link #INTERVAL} from the row so a start is followed. At most {@link #MAX_SESSIONS} instances are followed at all
 * and {@link #MAX_PROBES} probes are in flight at once, however many viewers ask.
 *
 * AIDEV-NOTE: the FIRST probe asks the target the subscriber resolved (on the viewer's thread, from the row it already
 * read, so a subscribe costs the probe thread no read); every later probe re-reads the instance as the system first,
 * so a changed probe or port is followed within one interval, and a deleted instance or a removed probe ends the
 * session with a silent figure instead of a frozen one.
 *
 * AIDEV-NOTE: LOCK ORDER, the rule DeployLogHandler keeps: a viewer is never called under a session's monitor. A
 * viewer's submit may wait on a channel link's monitor, and a closing link holds that monitor across its handler's
 * onClose, which detaches from sessions (their monitors). So the order is: the link monitor, then the viewer's own
 * lock (InstanceFigureHandler's), then a session monitor, then an attachment's outbox lock (a leaf). Every figure and
 * end notice is QUEUED on the attachment's {@link SerialOutbox} under the session's monitor, which keeps a joining
 * viewer's held figure ahead of every newer one, and handed over by {@link SerialOutbox#drain} holding no lock: by the
 * subscriber once attach returns, by the asking thread once it recorded. Hence {@link #subscribe} is called holding
 * no lock.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class InstanceFigures {

    /** How long an answered figure stands before the service is asked again. */
    public static final Duration INTERVAL = Duration.ofSeconds(10);

    /**
     * The topic a Players tab's lists hear, keyed by app: announced when a round's list facts differ from the round
     * before, so an open tab reads its rows again and an unchanged one costs no read.
     */
    public static final Identifier LISTS_TOPIC = HohenheimIds.id("game_player_lists");

    /** How long one probe may take, connect and answer together. */
    static final Duration PROBE_WAIT = Duration.ofSeconds(3);

    /**
     * How long one round of an app's asks may take together: asks still waiting when it is spent are not asked that
     * round (their facts are not told), so no package holds a shared probe permit longer, however many asks it has.
     */
    static final Duration ROUND_WAIT = Duration.ofSeconds(6);

    /**
     * How long a tool's read waits for a figure of an app nobody watches: one round, bounded by {@link #ROUND_WAIT}
     * whatever its package declares, with room to spare.
     */
    static final Duration TOLD_WAIT = ROUND_WAIT.plusSeconds(2);

    /** The wait after each unanswered probe: the interval first, doubling to two minutes. */
    static final Backoff SILENT_BACKOFF = Backoff.exponential(INTERVAL, 2, Duration.ofMinutes(2));

    /** The most instances asked at once; a viewer of one more hears no figure for it. */
    static final int MAX_SESSIONS = 256;

    /** The most probes in flight at once across every session. */
    static final int MAX_PROBES = 16;

    private static final Semaphore PROBES = new Semaphore(MAX_PROBES);

    private static final Map<Integer, Session> SESSIONS = new ConcurrentHashMap<>();

    /**
     * The newest figure each instance's sessions recorded, so a session started again within {@link #INTERVAL} of it
     * holds it at once and its first round asks only what is due: a page reopened or a tool reading again never asks
     * the service more often than one watching session would.
     */
    private static final Map<Integer, Figure> KEPT = new ConcurrentHashMap<>();

    /**
     * The askings' threads: a runtime member whose CANCEL stop interrupts an asking still running, which ends its
     * wait and its probe's socket read, as {@code stopLocked} does.
     */
    private static final JobRunnerGroup.Member ASKING =
        RuntimeJobs.GROUP.member("hh-live-figures", JobRunnerGroup.StopMode.CANCEL);

    /**
     * Runs between a subscribe finding a session and attaching to it; the seam a test widens the attach/detach race
     * window with.
     */
    static volatile @Nullable Consumer<Integer> beforeAttach;

    /** Runs as a session's asking starts, before it looks whether it was stopped; the seam a test stops it in. */
    static volatile @Nullable Consumer<Integer> beforeAsk;

    private InstanceFigures() {
    }

    /**
     * One round's outcome, or the instance's own state when it is not meant to run.
     *
     * @param at       when the round finished, epoch millis
     * @param state    {@link LiveFigureState#ANSWERING} (some ask answered), {@link LiveFigureState#SILENT} or
     *                 {@link LiveFigureState#NOT_RUNNING}
     * @param online   the headline count the answer reports, 0 when there is none; never negative
     * @param capacity the headline's maximum, 0 when it names none; never negative
     * @param label    the headline fact's label, null when the round read no headline
     * @param facts    every fact the round read, by name, in its wire shape; empty while not answering
     * @param askedAt  when each fact was last asked, by fact name, so a later round asks it again only once its ask's
     *                 {@code every} passed
     * @param told     the facts whose ask answered when they were last asked, a value read or not: an answer that held
     *                 none (an empty list) is an answer, kept until the fact is due again
     * @param status   the instance's own state a NOT_RUNNING figure says, null otherwise or when unknown
     * @param untold   per fact the round asked and could not tell, why not; never on the wire, a read says it
     * @param cut      per list fact longer than {@link GameFactTypes#MAX_PLAYERS}, how many names the server answered;
     *                 its value holds only the first ones, and a read says how many more there are
     */
    public record Figure(long at, int instanceId, @NonNull LiveFigureState state, int online, int capacity,
                         @Nullable String label, @NonNull Map<String, Object> facts,
                         @NonNull Map<String, Long> askedAt, @NonNull Set<String> told,
                         @Nullable InstanceStatus status, @NonNull Map<String, Untold> untold,
                         @NonNull Map<String, Integer> cut) {

        public Figure {
            online = Math.max(0, online);
            capacity = Math.max(0, capacity);
            facts = Map.copyOf(facts);
            askedAt = Map.copyOf(askedAt);
            told = Set.copyOf(told);
            untold = Map.copyOf(untold);
            cut = Map.copyOf(cut);
        }

        /** A figure no list of which was cut. */
        public Figure(long at, int instanceId, @NonNull LiveFigureState state, int online, int capacity,
                      @Nullable String label, @NonNull Map<String, Object> facts, @NonNull Map<String, Long> askedAt,
                      @NonNull Set<String> told, @Nullable InstanceStatus status, @NonNull Map<String, Untold> untold) {
            this(at, instanceId, state, online, capacity, label, facts, askedAt, told, status, untold, Map.of());
        }

        /**
         * @return how many more names a list fact cut at its bound had than it holds, in the words a list of names
         *         ends with ("490 more"), null for a fact that was not cut or a figure not answering
         */
        public @Nullable Microcopy more(@NonNull String fact) {
            Integer total = this.cut.get(fact);
            if (this.state != LiveFigureState.ANSWERING || total == null
                    || !(this.facts.get(fact) instanceof List<?> names) || total <= names.size()) {
                return null;
            }
            return HohenheimMicrocopy.BAN.of("missed_more").withArg("more", total - names.size());
        }

        /** The wire shape the channel and the page's seed both carry. */
        public @NonNull Map<String, Object> toMap() {
            Map<String, Object> map = HohenheimChannels.INSTANCE_FIGURE_KEYS.frame(this.instanceId);
            map.put(HohenheimStatsFunctions.AT_KEY, this.at);
            map.put(HohenheimFigureFunctions.STATE_KEY, this.state.token());
            if (this.state == LiveFigureState.ANSWERING) {
                if (this.label != null) {
                    map.put(HohenheimFigureFunctions.ONLINE_KEY, this.online);
                    map.put(HohenheimFigureFunctions.CAPACITY_KEY, this.capacity);
                    map.put(HohenheimFigureFunctions.LABEL_KEY, this.label);
                }
                map.put(HohenheimFigureFunctions.FACTS_KEY, new LinkedHashMap<>(this.facts));
            }
            if (this.state == LiveFigureState.NOT_RUNNING && this.status != null) {
                map.put(HohenheimFigureFunctions.STATUS_KEY, this.status.token());
            }
            return map;
        }
    }

    /**
     * Why a round could not tell a fact, so a read of an app whose server reads as silent says what to look at: the
     * port its ask asks on, the host port that port has, and what came back.
     *
     * AIDEV-NOTE: found 2026-11-30 on an imported server: ping and RCON both answered by hand while the read said
     * silent with no reason; its published ports had no host port, so nothing was ever asked.
     *
     * @param why      the reason
     * @param ask      the protocol asked, in words
     * @param port     the published port's name the ask asks on, null for an ask that needs none (the console)
     * @param hostPort the host port that name has, null when it has none
     * @param line     the line the fact sends, null for a fact read from a structured answer
     */
    public record Untold(@NonNull Why why, @NonNull Microcopy ask, @Nullable String port, @Nullable Integer hostPort,
                         @Nullable String line) {

        /** @return the reason in the reader's words */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.INSTANCE_TEMPLATE.of(this.why.key).withArg("ask", this.ask)
                .withArg("port", String.valueOf(this.port)).withArg("host", String.valueOf(this.hostPort))
                .withArg("line", String.valueOf(this.line));
        }
    }

    /** Why a fact was not told; each member names its words. */
    public enum Why {
        /** The ask's port is not published on a host port, so it was never asked. */
        PORT_UNPUBLISHED("game_untold_port_unpublished"),
        /** The ask cannot be made: what it needs (a password) is not set. */
        CANNOT_ASK("game_untold_cannot_ask"),
        /** Asked on its host port, nothing answered. */
        NO_ANSWER("game_untold_no_answer"),
        /**
         * Asked on its host port, nothing answered, and the running workload does not publish that host port: its
         * published ports changed since it was started, and only a deploy puts them in place.
         */
        DEPLOY_OWED("game_untold_deploy_owed"),
        /** Typed into the console, nothing came back. */
        NO_CONSOLE_ANSWER("game_untold_no_console_answer"),
        /** A file of the app's own folder was asked for, and no file was there to read (or it could not be read). */
        NO_FILE("game_untold_no_file"),
        /** The ask answered, but not this fact's line whole within its wait and size bound. */
        LINE_UNANSWERED("game_untold_line_unanswered"),
        /** The round's time was spent before this ask's turn. */
        OUT_OF_TIME("game_untold_out_of_time");

        private final @NonNull String key;

        Why(@NonNull String key) {
            this.key = key;
        }
    }

    /**
     * What a session asks: the app's game package, the host ports its published ports were given by name, the lane
     * that reaches them on the workload's host, and the instance's own state, which decides whether it is asked at
     * all.
     *
     * @param ports     each published TCP port's host port by its name; a port never put online is absent
     * @param status    the instance's own state, null for a token this build does not know (never asked: fail closed)
     * @param variables the secrets the package's asks name (a password, a token), by app variable name, null until the
     *                  asking thread read them; carried as {@link Secret}s, so no print of a target shows one
     */
    public record Target(int instanceId, @NonNull GamePackage gamePackage, @NonNull Map<String, Integer> ports,
                         @NonNull PublishedPortProbe lane, @Nullable InstanceStatus status,
                         @Nullable Map<String, Secret> variables) {

        /** @return whether the instance is meant to be running, the only kind that is ever asked */
        boolean running() {
            return this.status != null && this.status.servable();
        }

        /** @return this target holding the app variables its package's asks name, of the app's {@code read} ones */
        @NonNull Target withVariables(@NonNull Map<String, String> read) {
            Map<String, Secret> named = new HashMap<>();
            for (GamePackage.Ask ask : this.gamePackage.asks().values()) {
                for (String setting : ask.protocol().variableSettings()) {
                    String variable = ask.settings().get(setting);
                    if (variable != null && read.get(variable) != null) {
                        named.put(variable, Secret.of(read.get(variable)));
                    }
                }
            }
            return new Target(this.instanceId, this.gamePackage, this.ports, this.lane, this.status, named);
        }

        /** @return whether the ask can be asked at all: it reaches the server without a port, or its port is published */
        boolean reaches(GamePackage.@NonNull Ask ask) {
            return !ask.protocol().onPort() || this.ports.containsKey(ask.port());
        }

        /**
         * @param lanes the lane for a server id (null for the local host), asked once per instance
         * @return what to ask for this instance, null when it draws from no game package
         */
        static @Nullable Target of(@NonNull Row instance, @Nullable GamePackage gamePackage,
                                   @NonNull Function<@Nullable Integer, PublishedPortProbe> lanes) {
            if (gamePackage == null) {
                return null;
            }
            Map<String, Object> settings = InstanceModel.settingsOf(instance);
            Map<String, Integer> ports = new HashMap<>();
            try {
                for (PublishedPort published : PublishedPort.of(settings)) {
                    if (published.hostPort() != null && published.protocol().equals(PublishedPort.TCP)) {
                        ports.putIfAbsent(published.name(), published.hostPort());
                    }
                }
            } catch (Violations unspelled) {
                // A refused port spelling publishes nothing; the deploy says why.
            }
            return new Target(instance.get(InstanceModel.ID), gamePackage, ports,
                lanes.apply(instance.get(InstanceModel.HOST_ID)),
                InstanceStatus.forToken(instance.get(InstanceModel.STATUS)), null);
        }
    }

    /**
     * The live figure element's data for an instance, read from the row, its package and the hub's memory alone: an
     * instance not meant to run is seeded with its own state, never with a figure from before it stopped.
     *
     * @return null for an instance whose package names no headline
     */
    public static @Nullable LiveFigureView viewOf(@NonNull Row instance, @Nullable GamePackage gamePackage) {
        if (gamePackage == null || gamePackage.headline() == null) {
            return null;
        }
        return new LiveFigureView(instance.get(InstanceModel.ID), seedOf(instance));
    }

    /**
     * @return the figure a page draws an app from before its link delivers one, in its wire shape ({@link #shownOf})
     */
    public static @Nullable Map<String, Object> seedOf(@NonNull Row instance) {
        Figure shown = shownOf(instance);
        return shown == null ? null : shown.toMap();
    }

    /**
     * @return the figure a page draws an app from before its link delivers one: its own state while it is not meant to
     *         run, else the hub's held figure, null when nobody watched it yet
     */
    public static @Nullable Figure shownOf(@NonNull Row instance) {
        int instanceId = instance.get(InstanceModel.ID);
        InstanceStatus status = InstanceStatus.forToken(instance.get(InstanceModel.STATUS));
        if (status == null || !status.servable()) {
            return notRunning(instanceId, status);
        }
        Figure held = last(instanceId);
        return held == null || held.state() == LiveFigureState.NOT_RUNNING ? null : held;
    }

    /** @return {@link #viewOf(Row, GamePackage)} with the app's package read (one query for a template's) */
    public static @Nullable LiveFigureView viewOf(@NonNull Row instance) {
        return viewOf(instance, GamePackages.of(instance));
    }

    /**
     * @return whether a round could send an app variable: an ask names one, some fact is read from that ask and the
     *         port it asks on is published; otherwise nothing of the app's variables is read
     */
    private static boolean needsVariables(@NonNull Target target) {
        GamePackage declared = target.gamePackage();
        for (GamePackage.Ask ask : declared.asks().values()) {
            if (!target.reaches(ask) || declared.factsOf(ask.name()).isEmpty()) {
                continue;
            }
            for (String named : ask.protocol().variableSettings()) {
                if (ask.settings().containsKey(named)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** {@link #subscribe(Collection, Consumer, IntConsumer)} for a viewer that needs no end notice. */
    public static @NonNull Map<Integer, Subscription> subscribe(@NonNull Collection<Row> instances,
                                                                @NonNull Consumer<Figure> viewer) {
        return subscribe(instances, viewer, instanceId -> {
        });
    }

    /** {@link #subscribe(Collection, Consumer, IntConsumer, boolean)} for a viewer that shows no Players lists. */
    public static @NonNull Map<Integer, Subscription> subscribe(@NonNull Collection<Row> instances,
                                                                @NonNull Consumer<Figure> viewer,
                                                                @NonNull IntConsumer ended) {
        return subscribe(instances, viewer, ended, false);
    }

    /**
     * Attach one viewer to the figures of several instances, handing it each held figure first; call holding no lock,
     * since the held figures reach the viewer on the calling thread.
     *
     * The lanes are resolved once per distinct host of the rows, so a list of N rows on one host costs what one costs.
     *
     * @param instances rows the caller already admitted and read
     * @param ended     told once of an instance whose session ended while the viewer was still attached (deleted, its
     *                  probe removed, or {@link #shutdown}), after its last figure; nothing more of it reaches the
     *                  viewer until it subscribes again
     * @param lists     whether the viewer shows the Players tab's lists, whose facts a round asks only while one does
     * @return a handle per instance that declares a probe and got a session; closing it detaches the viewer, and
     *         stops the asking when it was the last one
     */
    public static @NonNull Map<Integer, Subscription> subscribe(@NonNull Collection<Row> instances,
                                                                @NonNull Consumer<Figure> viewer,
                                                                @NonNull IntConsumer ended, boolean lists) {
        Map<Integer, PublishedPortProbe> lanes = new HashMap<>();
        Map<Integer, Subscription> subscriptions = new LinkedHashMap<>();
        Map<Integer, GamePackage> packages = GamePackages.of(instances);
        for (Row instance : instances) {
            Target target = Target.of(instance, packages.get((Integer) instance.get(InstanceModel.ID)),
                serverId -> lanes.computeIfAbsent(serverId, PublishedPortProbe::forHost));
            if (target == null) {
                continue;
            }
            Subscription subscription = subscribe(target, viewer, ended, lists);
            if (subscription != null) {
                subscriptions.put(target.instanceId(), subscription);
            }
        }
        return subscriptions;
    }

    /**
     * @param lists whether the viewer shows the Players tab's lists, so the session asks their facts while it stays
     * @return the handle, or null when {@link #MAX_SESSIONS} instances are asked already
     */
    private static @Nullable Subscription subscribe(@NonNull Target target, @NonNull Consumer<Figure> viewer,
                                                    @NonNull IntConsumer ended, boolean lists) {
        int instanceId = target.instanceId();
        while (true) {
            Session session = SESSIONS.compute(instanceId, (id, existing) ->
                existing != null && !existing.stopped ? existing
                    : SESSIONS.size() >= MAX_SESSIONS + (existing != null ? 1 : 0) ? null : new Session(id));
            if (session == null) {
                Blast.log("FIGURE: no session for instance", instanceId, "-", MAX_SESSIONS, "are asked already");
                return null;
            }
            Consumer<Integer> hook = beforeAttach;
            if (hook != null) {
                hook.accept(instanceId);
            }
            // A session its last viewer stopped between the lookup and here refuses the attach; the next lookup
            // replaces it with a fresh one.
            Attached attached = session.attach(viewer, ended, target, lists);
            if (attached != null) {
                // Outside the session's monitor: the held figure reaches the viewer here (the class's lock order).
                attached.outbox.drain();
                return () -> session.detach(attached);
            }
        }
    }

    /** Detach handle; closing twice is a no-op. */
    @FunctionalInterface
    public interface Subscription extends AutoCloseable {
        @Override void close();
    }

    /** @return the figure held for an instance, null when nobody watches it; never asks the service */
    public static @Nullable Figure last(int instanceId) {
        Session session = SESSIONS.get(instanceId);
        return session == null ? null : session.last;
    }

    private static boolean stopHookInstalled;

    /**
     * Ends an instance's held figure once it stops: every save leaving it not meant to run has its session ask again
     * as soon as that save commits, so its viewers hear its own state at once instead of an interval later, and a
     * just-stopped app never reads as answering.
     */
    public static synchronized void installStopHook() {
        if (stopHookInstalled) {
            return;
        }
        stopHookInstalled = true;
        InstanceModel.SCHEMA.addAfterSaveHook(context -> {
            Row row = context.getRow();
            if (row == null || !row.has(InstanceModel.STATUS.getName())
                    || !(row.get(InstanceModel.ID) instanceof Integer instanceId)) {
                return;
            }
            InstanceStatus status = InstanceStatus.forToken(row.get(InstanceModel.STATUS));
            if (status == null || !status.servable()) {
                Models.get(InstanceModel.class).getResolvedDatasource().afterCommit(() -> restate(instanceId));
            }
        });
    }

    /** Has the instance's session, if it has one, end its wait and ask again now. */
    private static void restate(int instanceId) {
        Session session = SESSIONS.get(instanceId);
        if (session != null) {
            session.nudge.complete(null);
        }
    }

    /** @return how many viewers follow the instance's figure right now */
    public static int viewers(int instanceId) {
        Session session = SESSIONS.get(instanceId);
        return session == null ? 0 : session.viewerCount();
    }

    /** @return whether a session asks the instance right now */
    static boolean asking(int instanceId) {
        Session session = SESSIONS.get(instanceId);
        return session != null && !session.stopped;
    }

    /**
     * The figure of each app a read hands a reader who watches nothing (a tool's read): the held one when it is
     * there, else the one round the hub's asking gives within {@link #TOLD_WAIT}, the Players tab's lists included;
     * nothing is asked that a round within its ask's {@code every} already asked.
     *
     * @param instances rows the caller already admitted and read
     * @return per instance id, its figure; an app with no package, or none told in time, is absent
     */
    public static @NonNull Map<Integer, Figure> told(@NonNull Collection<Row> instances) {
        Map<Integer, GamePackage> packages = GamePackages.of(instances);
        Map<Integer, CompletableFuture<Figure>> pending = new ConcurrentHashMap<>();
        packages.keySet().forEach(id -> pending.put(id, new CompletableFuture<>()));
        Consumer<Figure> viewer = figure -> {
            CompletableFuture<Figure> wanted = pending.get(figure.instanceId());
            GamePackage declared = packages.get(figure.instanceId());
            if (wanted != null && figure.state() != LiveFigureState.WAITING && (figure.state()
                    != LiveFigureState.ANSWERING || declared == null || holdsLists(figure, declared))) {
                wanted.complete(figure);
            }
        };
        Map<Integer, Subscription> subscriptions = subscribe(instances, viewer, id -> {
            CompletableFuture<Figure> ended = pending.get(id);
            if (ended != null) {
                ended.complete(null);
            }
        }, true);
        try {
            pending.keySet().retainAll(subscriptions.keySet());
            Pace.await(CompletableFuture.allOf(pending.values().toArray(CompletableFuture[]::new)), TOLD_WAIT);
        } catch (TimeoutException | ExecutionException waitedOut) {
            // What did not answer in time is said as not told; the rest stands.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            subscriptions.values().forEach(Subscription::close);
        }
        Map<Integer, Figure> told = new HashMap<>();
        pending.forEach((id, figure) -> {
            Figure done = figure.getNow(null);
            if (done != null) {
                told.put(id, done);
            }
        });
        return told;
    }

    /** Stop every session; the test cleanup hook. */
    public static void shutdown() {
        for (Session session : SESSIONS.values()) {
            session.stop();
        }
        SESSIONS.clear();
        KEPT.clear();
    }

    /** {@link #read(Target, Figure, boolean)} asking every fact, the Players tab's lists included. */
    public static @NonNull Figure read(@NonNull Target target, @Nullable Figure previous) {
        return read(target, previous, true);
    }

    /**
     * Asks the target once: each ask with a fact that is due once (one line exchange carrying every line its facts
     * send), every fact read from its ask's answer; an ask whose facts were all asked within its {@code every} keeps
     * what {@code previous} read from it, an answer that held no value included. A fact never asked yet (a Players tab
     * just opened) is due at once. Whatever a port answers, a malformed answer included, reads as a figure.
     *
     * @param lists whether a viewer shows the Players tab's lists: without one, the facts only those lists show are
     *              not asked at all
     */
    public static @NonNull Figure read(@NonNull Target target, @Nullable Figure previous, boolean lists) {
        GamePackage declared = target.gamePackage();
        long now = Now.millis();
        long deadline = now + ROUND_WAIT.toMillis();
        Map<String, Object> facts = new LinkedHashMap<>();
        Map<String, Long> askedAt = new HashMap<>();
        Set<String> told = new HashSet<>();
        Map<String, Untold> untold = new HashMap<>();
        Map<String, Integer> cut = new HashMap<>();
        for (GamePackage.Ask ask : declared.asks().values()) {
            List<GamePackage.Fact> asked = declared.factsOf(ask.name()).stream()
                .filter(fact -> lists || !declared.listOnly(fact.name())).toList();
            if (asked.isEmpty()) {
                continue;
            }
            if (!due(ask, asked, previous, now)) {
                for (GamePackage.Fact fact : asked) {
                    askedAt.put(fact.name(), previous.askedAt().get(fact.name()));
                    if (previous.told().contains(fact.name())) {
                        told.add(fact.name());
                        Object held = previous.facts().get(fact.name());
                        if (held != null) {
                            facts.put(fact.name(), held);
                        }
                        Integer heldCut = previous.cut().get(fact.name());
                        if (heldCut != null) {
                            cut.put(fact.name(), heldCut);
                        }
                    } else if (previous.untold().get(fact.name()) instanceof Untold why) {
                        untold.put(fact.name(), why);
                    }
                }
                continue;
            }
            GameAsk protocol = ask.protocol();
            Integer hostPort = protocol.onPort() ? target.ports().get(ask.port()) : null;
            String port = protocol.onPort() ? ask.port() : null;
            long left = deadline - Now.millis();
            if (left <= 0) {
                // The round's time is spent: this ask waits for the next round, its facts untold and still due.
                asked.forEach(fact -> untold.put(fact.name(), new Untold(Why.OUT_OF_TIME, protocol.label(), port,
                    hostPort, fact.send())));
                continue;
            }
            asked.forEach(fact -> askedAt.put(fact.name(), now));
            if (!target.reaches(ask)) {
                asked.forEach(fact -> untold.put(fact.name(), new Untold(Why.PORT_UNPUBLISHED, protocol.label(), port,
                    null, fact.send())));
                continue;
            }
            List<String> lines = asked.stream().map(GamePackage.Fact::send).filter(Objects::nonNull).distinct()
                .toList();
            List<Pattern> patterns = asked.stream().map(GamePackage.Fact::pattern).filter(Objects::nonNull)
                .distinct().toList();
            Duration wait = Duration.ofMillis(Math.min(PROBE_WAIT.toMillis(), left));
            GameAsk.Asking asking = new GameAsk.Asking(target.instanceId(), target.lane(), hostPort,
                plainSettings(ask), secretsOf(ask, target), lines, patterns, wait);
            if (!protocol.canAsk(asking)) {
                asked.forEach(fact -> untold.put(fact.name(), new Untold(Why.CANNOT_ASK, protocol.label(), port,
                    hostPort, fact.send())));
                continue;
            }
            GameAsk.Answer answer = protocol.ask(asking);
            Why silent = !protocol.onPort() ? protocol.silence()
                : answer == null && deployOwed(target.instanceId(), hostPort) ? Why.DEPLOY_OWED : Why.NO_ANSWER;
            for (GamePackage.Fact fact : asked) {
                if (answer == null) {
                    untold.put(fact.name(), new Untold(silent, protocol.label(), port, hostPort, fact.send()));
                } else if (answer.structure() == null && lineOf(fact, answer, lines) == null) {
                    // One line's answer missing (cut, too large, late) tells nothing of this fact, and hides no other.
                    untold.put(fact.name(), new Untold(Why.LINE_UNANSWERED, protocol.label(), port, hostPort,
                        fact.send()));
                } else {
                    told.add(fact.name());
                    Object value = valueOf(fact, answer, lines);
                    // A list past the bound keeps its first names, and how many there were, so it is said cut.
                    if (fact.type().listsPlayers() && value instanceof List<?> names
                            && names.size() > GameFactTypes.MAX_PLAYERS) {
                        cut.put(fact.name(), names.size());
                        value = List.copyOf(names.subList(0, GameFactTypes.MAX_PLAYERS));
                    }
                    if (value != null) {
                        facts.put(fact.name(), value);
                    }
                }
            }
        }
        if (told.isEmpty()) {
            return new Figure(now, target.instanceId(), LiveFigureState.SILENT, 0, 0, null, Map.of(), askedAt,
                Set.of(), null, untold);
        }
        String headline = declared.headline();
        if (headline != null && facts.get(headline) instanceof Map<?, ?> count
                && count.get(HohenheimFigureFunctions.COUNT_KEY) instanceof Integer online) {
            int capacity = count.get(HohenheimFigureFunctions.MAXIMUM_KEY) instanceof Integer most ? most : 0;
            return new Figure(now, target.instanceId(), LiveFigureState.ANSWERING, online, capacity,
                declared.facts().get(headline).label(), facts, askedAt, told, null, untold, cut);
        }
        return new Figure(now, target.instanceId(), LiveFigureState.ANSWERING, 0, 0, null, facts, askedAt, told,
            null, untold, cut);
    }

    /**
     * Whether the app's running workload publishes nothing on {@code hostPort}, the host port its record names: its
     * published ports changed after it was started (rehearsal R5: a boot step moved them while the container kept its
     * old ones, and the silent server was blamed), and only a deploy puts them in place.
     *
     * @return false when the workload is not running, its runtime reports no publication or cannot be asked
     */
    private static boolean deployOwed(int instanceId, @Nullable Integer hostPort) {
        if (hostPort == null) {
            return false;
        }
        try {
            var live = new InstanceService().resolve(instanceId).liveStatus();
            return live.state() == ContainerState.RUNNING && !live.publishedPorts().isEmpty()
                && live.publishedPorts().stream().noneMatch(published -> published.hostPort() == hostPort);
        } catch (RuntimeException unasked) {
            return false;
        }
    }

    /**
     * @return whether a round asks the ask: no answering figure before it, or one of its facts never asked or asked
     *         longer than its {@code every} ago
     */
    private static boolean due(GamePackage.@NonNull Ask ask, @NonNull List<GamePackage.Fact> asked,
                               @Nullable Figure previous, long now) {
        if (previous == null || previous.state() != LiveFigureState.ANSWERING) {
            return true;
        }
        for (GamePackage.Fact fact : asked) {
            Long last = previous.askedAt().get(fact.name());
            if (last == null || now - last >= ask.every().toMillis()) {
                return true;
            }
        }
        return false;
    }

    /** @return whether the figure was asked every fact the package's Players lists show */
    private static boolean holdsLists(@Nullable Figure figure, @NonNull GamePackage declared) {
        if (figure == null) {
            return false;
        }
        for (GamePackage.PlayerList list : declared.lists().values()) {
            if (!figure.askedAt().containsKey(list.fact())) {
                return false;
            }
        }
        return true;
    }

    /** @return the ask's settings that are no variable's name, as declared */
    private static @NonNull Map<String, String> plainSettings(GamePackage.@NonNull Ask ask) {
        Map<String, String> settings = new HashMap<>(ask.settings());
        settings.keySet().removeAll(ask.protocol().variableSettings());
        return settings;
    }

    /** @return each of the ask's settings that names an app variable, holding that variable's secret value */
    private static @NonNull Map<String, Secret> secretsOf(GamePackage.@NonNull Ask ask, @NonNull Target target) {
        Map<String, Secret> secrets = new HashMap<>();
        for (String named : ask.protocol().variableSettings()) {
            String variable = ask.settings().get(named);
            Secret value = variable == null || target.variables() == null ? null : target.variables().get(variable);
            if (value != null) {
                secrets.put(named, value);
            }
        }
        return secrets;
    }

    /**
     * Sends one line to the app's server by the first ask of its package that answers each line it sends by itself
     * on one of the app's published ports (RCON: lines asked, no pattern needed), and gives back what it answered.
     *
     * AIDEV-NOTE: the app's own variables the ask names (its password) are read as the console's own work, never
     * handed to the caller. Once an ask that can be made is made, the line is the protocol's: a missing reply is said
     * as one and the line is never typed into the console too, since the server may have run it (a line runs once).
     * Only an app no such ask can reach (none declared, its port not published, its secret not set:
     * {@link GameAsk#canAsk}) is the console's.
     *
     * @return the protocol that sent it and the server's reply (untrusted text, bounded by its protocol; null when
     *         none was read); null when no such ask reaches the app or it is not meant to run
     */
    public static InstanceOperations.@Nullable LineSent askLine(@NonNull Row instance, @NonNull String line) {
        Target target = Target.of(instance, GamePackages.of(instance), PublishedPortProbe::forHost);
        if (target == null || !target.running()) {
            return null;
        }
        for (GamePackage.Ask ask : target.gamePackage().asks().values()) {
            GameAsk protocol = ask.protocol();
            if (!protocol.asksLines() || protocol.needsPattern() || !protocol.onPort() || !target.reaches(ask)) {
                continue;
            }
            Target asking = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.INSTANCE_CONSOLE,
                () -> target.withVariables(new InstanceVariables().ownValuesFor(target.instanceId())));
            GameAsk.Asking once = new GameAsk.Asking(target.instanceId(), target.lane(),
                target.ports().get(ask.port()), plainSettings(ask), secretsOf(ask, asking), List.of(line), List.of(),
                PROBE_WAIT);
            if (!protocol.canAsk(once)) {
                continue;
            }
            GameAsk.Answer answer = protocol.ask(once);
            return new InstanceOperations.LineSent(protocol.id(),
                answer == null || answer.lines().isEmpty() ? null : answer.lines().getFirst());
        }
        return null;
    }

    /** @return the answer to the line the fact sends, null when it sends none or that line got none */
    private static @Nullable String lineOf(GamePackage.@NonNull Fact fact, GameAsk.@NonNull Answer answer,
                                           @NonNull List<String> lines) {
        int index = lines.indexOf(fact.send());
        return index < 0 || index >= answer.lines().size() ? null : answer.lines().get(index);
    }

    /** @return the fact's value in its wire shape, read from the answer of its ask; null when it holds none */
    private static @Nullable Object valueOf(GamePackage.@NonNull Fact fact, GameAsk.@NonNull Answer answer,
                                            @NonNull List<String> lines) {
        Object raw;
        Object maximum = null;
        if (answer.structure() != null) {
            raw = pathIn(answer.structure(), fact.read());
            maximum = pathIn(answer.structure(), fact.maximum());
        } else {
            String text = lineOf(fact, answer, lines);
            if (text == null) {
                return null;
            }
            raw = text;
            if (fact.pattern() != null) {
                List<List<String>> finds = GamePatterns.find(fact.pattern(), text, fact.each());
                if (fact.each()) {
                    // Every find is one entry, its groups the entry's parts (a name; a name and its time).
                    return fact.type().value(finds, null);
                }
                if (finds.isEmpty()) {
                    return null;
                }
                raw = finds.getFirst().getFirst();
                maximum = finds.getFirst().size() >= 2 ? finds.getFirst().get(1) : null;
            }
        }
        return fact.type().value(raw, maximum);
    }

    /** @return the value a dotted path names inside a structured answer, null when it names none */
    private static @Nullable Object pathIn(@NonNull Map<String, Object> structure, @Nullable String path) {
        if (path == null) {
            return null;
        }
        Object at = structure;
        for (String step : path.split("\\.")) {
            if (!(at instanceof Map<?, ?> map)) {
                return null;
            }
            at = map.get(step);
        }
        return at;
    }


    /**
     * @return whether the figure's Players list facts (each list's names and the facts its rows show a column of)
     *         differ from the held one's (a first answer counts as one)
     */
    private static boolean listsDiffer(@Nullable Figure held, @NonNull Figure figure, @Nullable Target target) {
        if (target == null || target.gamePackage().lists().isEmpty()) {
            return false;
        }
        for (GamePackage.PlayerList list : target.gamePackage().lists().values()) {
            List<String> shown = new ArrayList<>(list.columns());
            shown.add(list.fact());
            for (String fact : shown) {
                Object before = held == null ? null : held.facts().get(fact);
                if (!Objects.equals(before, figure.facts().get(fact))) {
                    return true;
                }
            }
        }
        return held != null && held.state() != figure.state();
    }
    private static @NonNull Figure silent(@NonNull Target target) {
        return new Figure(Now.millis(), target.instanceId(), LiveFigureState.SILENT, 0, 0, null, Map.of(), Map.of(),
            Set.of(), null, Map.of());
    }

    private static @NonNull Figure notRunning(int instanceId, @Nullable InstanceStatus status) {
        return new Figure(Now.millis(), instanceId, LiveFigureState.NOT_RUNNING, 0, 0, null, Map.of(), Map.of(),
            Set.of(), status, Map.of());
    }

    // -- one instance's asking ------------------------------------------------

    /** One viewer's attachment to one session: its own outbox, so what it hears arrives in order and outside locks. */
    private static final class Attached {

        private final @NonNull SerialOutbox<Runnable> outbox;
        private final @NonNull Consumer<Figure> viewer;
        private final @NonNull IntConsumer ended;
        private final boolean lists;

        Attached(int instanceId, @NonNull Consumer<Figure> viewer, @NonNull IntConsumer ended, boolean lists) {
            this.viewer = viewer;
            this.ended = ended;
            this.lists = lists;
            this.outbox = new SerialOutbox<>(notice -> {
                try {
                    notice.run();
                } catch (RuntimeException viewerFailure) {
                    Blast.log("FIGURE: viewer of instance", instanceId, "threw:", viewerFailure.getMessage());
                }
            });
        }

        void offer(@NonNull Figure figure) {
            this.outbox.offer(() -> this.viewer.accept(figure));
        }

        void offerEnd(int instanceId) {
            this.outbox.offer(() -> this.ended.accept(instanceId));
        }
    }

    /**
     * AIDEV-NOTE: a session is single-use. Attach, detach and stop decide under its monitor, and once stopped (its
     * last viewer left, its instance went, or its loop ended any other way) it never asks again and refuses every
     * attach, so a subscribe racing the last detach makes a fresh session instead of joining a dead one. Nothing is
     * delivered under the monitor, only queued (the class's lock order).
     */
    private static final class Session {

        private final int instanceId;
        private final List<Attached> viewers = new ArrayList<>();

        private volatile @Nullable Target target;
        private volatile @Nullable Figure last;
        private volatile boolean stopped;
        private boolean started;
        private @Nullable Thread thread;

        /**
         * Completed to end the wait after the round in flight at once: a Players tab opened while the held figure
         * holds none of its lists, which the next round then asks (only the asks those lists need are due).
         */
        private volatile @NonNull CompletableFuture<Void> nudge = new CompletableFuture<>();

        Session(int instanceId) {
            this.instanceId = instanceId;
            Figure kept = KEPT.get(instanceId);
            if (kept != null && Now.millis() - kept.at() < INTERVAL.toMillis()) {
                // The figure a session before it recorded a moment ago: held for the first viewer, and its first round
                // asks only what is due since (read's previous).
                this.last = kept;
            }
        }

        synchronized int viewerCount() {
            return this.viewers.size();
        }

        /** @return whether a viewer shows the Players tab's lists, so a round asks their facts */
        synchronized boolean wantsLists() {
            return this.viewers.stream().anyMatch(attached -> attached.lists);
        }

        /**
         * Queues the held figure for the viewer and adds it under the lock the asking records under, starting the
         * asking with the first viewer; the caller drains the attachment once this returns.
         *
         * @return the attachment, null when the session stopped, so the caller looks again
         */
        synchronized @Nullable Attached attach(@NonNull Consumer<Figure> viewer, @NonNull IntConsumer ended,
                                               @NonNull Target target, boolean lists) {
            if (this.stopped) {
                return null;
            }
            if (!this.started) {
                // The asking serves every viewer, so it runs as the system, never as the one whose subscribe started
                // it; on a virtual thread, whose interrupt also ends a probe's blocking socket read (stopLocked). It
                // starts before the viewer is added: a stopped runtime refuses it and the subscribe fails whole.
                ASKING.get().startThread(() -> ExecutionIdentity.runDetachedAsSystem(
                    HohenheimSystemPurposes.LIVE_FIGURE, this::ask));
                this.started = true;
            }
            this.target = target;
            Attached attached = new Attached(this.instanceId, viewer, ended, lists);
            Figure held = this.last;
            if (held != null && held.state() != LiveFigureState.NOT_RUNNING && !target.running()) {
                // Stopped since the figure was held (a criteria update runs no save hook): the viewer hears its own
                // state, never a count from before, and the asking reads the row again now.
                held = notRunning(this.instanceId, target.status());
                this.last = held;
                KEPT.put(this.instanceId, held);
                this.nudge.complete(null);
            }
            if (held != null) {
                attached.offer(held);
            }
            this.viewers.add(attached);
            if (lists && (held == null || held.state() == LiveFigureState.ANSWERING)
                    && !holdsLists(held, target.gamePackage())) {
                // The tab shows the lists at once: the round after the one in flight asks them now, not an interval
                // later. A held figure answering without them is the only case; a silent server keeps its backoff.
                this.nudge.complete(null);
            }
            return attached;
        }

        void detach(@NonNull Attached attached) {
            attached.outbox.close();
            synchronized (this) {
                if (!this.viewers.remove(attached) || !this.viewers.isEmpty()) {
                    return;
                }
                this.stopLocked();
            }
            SESSIONS.remove(this.instanceId, this);
        }

        synchronized void stop() {
            this.stopLocked();
        }

        /**
         * Ends the asking: the wait between probes and a probe in flight are interrupted. The local lane's blocking
         * socket read ends at once because the asking runs on a virtual thread, whose interrupt closes a
         * {@code java.net.Socket} it is blocked on (on a platform thread a read ignores the interrupt, bounded only by
         * its {@code setSoTimeout} within {@link #PROBE_WAIT}); the shell lane's subprocess is stopped.
         */
        private void stopLocked() {
            this.stopped = true;
            Thread asking = this.thread;
            if (asking != null) {
                asking.interrupt();
            }
        }

        /**
         * Hold the figure and queue it for every viewer, under the monitor attach queues the held figure under; a
         * Players list that changed tells the open Players tabs to read again ({@link #LISTS_TOPIC}).
         */
        private @NonNull List<Attached> record(@NonNull Figure figure) {
            boolean listsChanged;
            List<Attached> heard;
            synchronized (this) {
                listsChanged = listsDiffer(this.last, figure, this.target);
                this.last = figure;
                KEPT.put(this.instanceId, figure);
                heard = List.copyOf(this.viewers);
                heard.forEach(attached -> attached.offer(figure));
            }
            if (listsChanged) {
                LiveServer.INVALIDATIONS.changed(LISTS_TOPIC, ModelChanges.Keys.of(this.instanceId));
            }
            return heard;
        }

        /** Ask, hand the figure to every viewer, wait by how it went, until stopped. */
        private void ask() {
            try {
                Consumer<Integer> hook = beforeAsk;
                if (hook != null) {
                    hook.accept(this.instanceId);
                }
                // Inside the try: a session stopped before its asking began still runs the finally, so its viewers
                // hear the end and its admission is released.
                synchronized (this) {
                    if (this.stopped) {
                        return;
                    }
                    this.thread = Thread.currentThread();
                }
                Backoff.Attempts unanswered = SILENT_BACKOFF.attempts();
                boolean first = true;
                while (!this.stopped) {
                    // A fresh nudge per round, made before the round: a Players tab opening during it ends the wait.
                    this.nudge = new CompletableFuture<>();
                    Target aimed = first ? this.target : this.reaim();
                    first = false;
                    if (aimed == null) {
                        // Deleted, or its probe removed: say there is no figure, then end.
                        Target previous = this.target;
                        if (previous != null) {
                            this.deliver(silent(previous));
                        }
                        break;
                    }
                    Figure figure = this.probe(aimed);
                    if (this.stopped) {
                        break;
                    }
                    this.deliver(figure);
                    Duration wait = switch (figure.state()) {
                        case ANSWERING, NOT_RUNNING -> {
                            unanswered.reset();
                            yield INTERVAL;
                        }
                        case SILENT -> unanswered.next(null);
                        // Never recorded by a probe; a full interval claims nothing.
                        case WAITING -> INTERVAL;
                    };
                    try {
                        Pace.await(this.nudge, wait);
                    } catch (TimeoutException | ExecutionException waitedOut) {
                        // The interval passed with no Players tab asking sooner: the next round is due.
                    }
                }
            } catch (InterruptedException interrupted) {
                // stop(): the session ends.
            } finally {
                List<Attached> left;
                synchronized (this) {
                    this.stopped = true;
                    this.thread = null;
                    // Viewers still attached hear that the session ended: their instance went or the hub shut down.
                    left = List.copyOf(this.viewers);
                    left.forEach(attached -> attached.offerEnd(this.instanceId));
                }
                SESSIONS.remove(this.instanceId, this);
                Thread.interrupted();
                left.forEach(attached -> attached.outbox.drain());
            }
        }

        /** @return the instance's target read afresh, null when it is gone or draws from no package any more */
        private @Nullable Target reaim() {
            Target fresh;
            try {
                Row instance = Models.get(InstanceModel.class).findById(this.instanceId);
                fresh = instance == null ? null
                    : Target.of(instance, GamePackages.of(instance), PublishedPortProbe::forHost);
            } catch (RuntimeException unreadable) {
                Blast.log("FIGURE: instance", this.instanceId, "could not be read again:", unreadable.getMessage());
                return this.target;
            }
            if (fresh != null) {
                this.target = fresh;
            }
            return fresh;
        }

        /**
         * One round inside the global bound; anything it throws reads as unanswered. An instance not meant to run is
         * never asked: its figure is its own state, and it takes no probe slot. The app's own variables an ask names
         * (a password) are read here, on the asking thread, never by a subscriber; its environment's never are.
         */
        private @NonNull Figure probe(@NonNull Target aimed) throws InterruptedException {
            if (!aimed.running()) {
                return notRunning(aimed.instanceId(), aimed.status());
            }
            PROBES.acquire();
            try {
                Target asked = needsVariables(aimed)
                    ? aimed.withVariables(new InstanceVariables().ownValuesFor(aimed.instanceId())) : aimed;
                return read(asked, this.last, this.wantsLists());
            } catch (RuntimeException | StackOverflowError failed) {
                Blast.log("FIGURE: probe of instance", this.instanceId, "failed:", failed.getMessage());
                return silent(aimed);
            } finally {
                PROBES.release();
            }
        }

        private void deliver(@NonNull Figure figure) {
            for (Attached attached : this.record(figure)) {
                attached.outbox.drain();
            }
        }
    }
}
