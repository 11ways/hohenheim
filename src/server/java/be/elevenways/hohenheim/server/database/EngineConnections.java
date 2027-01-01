package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostAlertLatchModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.instance.ConsoleRedaction;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.i18n.wording.ListStyle;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The connections of a shared database server: how many it is set to take, how many the running one takes and who
 * holds them (asked every minute), the alert before none is free, and the words of an app that was refused one.
 *
 * AIDEV-NOTE: the last look of each server is kept in memory, never stored: a read or a page draws it and dials
 * nothing, and one older than {@link #FRESH} is no answer any more. A server that does not answer is unknown, neither
 * full nor roomy. Whether an alert was told is the server's stored latch ({@link HostAlerts}), so a restart of
 * Hohenheim tells nothing twice.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class EngineConnections {

    /**
     * The free connections under which a server is short of them: what one busy app opens (zenit's pools: 24), since
     * every deploy runs the app twice for a while and its second copy needs them.
     */
    static final int ROOM = 24;

    /**
     * How many minutes in a row a server must be short before it is told, and roomy before it may be told again.
     *
     * AIDEV-NOTE: a deploy's second copy is gone, and an app's pools rest again (zenit: after 2 idle minutes), well
     * within five, so a deploy's peak is never told.
     */
    static final int READINGS = 5;

    /** How long a look answers for: three of the minute sweep's. */
    private static final Duration FRESH = Duration.ofMinutes(3);

    /** How many of those that hold most an alert names. */
    private static final int NAMED = 3;

    /** The latch subject of one server's connections, before its id. */
    private static final String LATCH = "database_connections:";

    private static final Map<Integer, Look> LOOKS = new ConcurrentHashMap<>();
    private static final Map<Integer, Streak> STREAKS = new ConcurrentHashMap<>();

    private EngineConnections() {
    }

    /** The connections one user of a server holds; a database's user is its own (docs/shared-database-engines.md). */
    public record Holder(@NonNull String user, int count) {
    }

    /**
     * What a running server answered.
     *
     * @param limit    the connections it takes
     * @param reserved how many of those it keeps for administrators
     * @param cacheMb  the memory (MB) it keeps its data in, null for an engine that is not asked
     * @param holders  who holds one now, those that hold most first
     */
    public record Reading(int limit, int reserved, @Nullable Integer cacheMb, @NonNull List<Holder> holders) {

        /** @return how many connections are held now */
        public int used() {
            return this.holders.stream().mapToInt(Holder::count).sum();
        }

        /** @return how many connections apps may hold together */
        public int ordinary() {
            return Math.max(0, this.limit - this.reserved);
        }

        /** @return how many connections an app may still open */
        int free() {
            return Math.max(0, this.ordinary() - this.used());
        }

        /** @return the free connections under which it is short: {@link #ROOM}, a quarter of a small server's */
        int line() {
            return Math.min(ROOM, (this.ordinary() + 3) / 4);
        }
    }

    /** One look at a server: what it answered (null: unknown), or that it refused even an administrator. */
    private record Look(@NonNull Instant at, @Nullable Reading reading, boolean full) {
    }

    /** How many looks in a row found a server short, and how many found it roomy. */
    private record Streak(int tight, int roomy) {
    }

    /** What a latch stores of a server's connections. */
    private enum Room implements HostAlerts.Judged {

        ENOUGH("enough", null), SHORT("short", AttentionSeverity.WARNING);

        private final String token;
        private final @Nullable AttentionSeverity severity;

        Room(@NonNull String token, @Nullable AttentionSeverity severity) {
            this.token = token;
            this.severity = severity;
        }

        @Override
        public @NonNull String token() {
            return this.token;
        }

        @Override
        public @Nullable AttentionSeverity severity() {
            return this.severity;
        }

        /** @return the member a stored token names; one this build does not know was no alert it told */
        static @NonNull Room of(@NonNull String token) {
            return SHORT.token.equals(token) ? SHORT : ENOUGH;
        }
    }

    /**
     * A shared server's number of connections and the memory it keeps its data in, as set and as it runs.
     *
     * @param set      the number a person set, null for the one worked out from its memory
     * @param declared the number its next restart starts it with
     * @param advised  the number worked out from its memory
     * @param memoryMb the memory it may use
     * @param cacheMb  the memory (MB) its next restart keeps its data in, null for an engine Hohenheim sets none for
     * @param reading  what the running server answered last, null while that is unknown
     */
    public record State(@Nullable Integer set, int declared, int advised, int memoryMb, @Nullable Integer cacheMb,
                        @Nullable Reading reading) {

        /** @return whether the running server is known to take another number than its next start gives it */
        public boolean waitsForRestart() {
            return this.reading != null && this.reading.limit() != this.declared;
        }

        /** @return whether the running server is known to keep its data in other memory than its next start gives it */
        public boolean cacheWaitsForRestart() {
            return this.cacheMb != null && this.reading != null && this.reading.cacheMb() != null
                && !this.cacheMb.equals(this.reading.cacheMb());
        }

        /** @return that the memory for data leaves too little for the work itself, in words; null when it does not */
        public @Nullable Microcopy cacheBeyondMemory() {
            return this.cacheMb == null || this.cacheMb <= Math.max(this.memoryMb / 2, DatabaseContainerKind.OWN_CACHE_MB)
                ? null : HohenheimMicrocopy.DATABASE_ENGINE.of("cache_beyond_memory")
                    .withArg("cache", ByteUnit.MEGABYTE.bytes(this.cacheMb))
                    .withArg("memory", ByteUnit.MEGABYTE.bytes(this.memoryMb));
        }

        /** @return that the number set is more than the memory carries, in words; null when it is not */
        public @Nullable Microcopy beyondMemory() {
            return this.set == null || this.set <= this.advised ? null
                : HohenheimMicrocopy.DATABASE_ENGINE.of("connections_beyond_memory").withArg("set", this.set)
                    .withArg("advised", this.advised).withArg("memory", ByteUnit.MEGABYTE.bytes(this.memoryMb));
        }
    }

    // -- the setting --------------------------------------------------------------------------------------------------

    /**
     * Refuses a number an engine does not start with, or any number for an engine whose number Hohenheim does not set.
     *
     * @throws Violations {@code connection_limit_range} or {@code connection_limit_not_taken} on the entry
     */
    static void requireTaken(ManagedDatabase.@NonNull Engine engine, @NonNull String image, @Nullable Integer limit) {
        if (limit == null) {
            return;
        }
        String name = DatabaseContainerKind.CONNECTION_LIMIT.getName();
        ManagedDatabase.ConnectionRules rules = engine.connectionRules(image);
        if (rules == null) {
            throw Violations.ofField(name, limit, HohenheimMicrocopy.VIOLATIONS.of("connection_limit_not_taken"));
        }
        if (limit < rules.least() || limit > rules.most()) {
            throw Violations.ofField(name, limit, HohenheimMicrocopy.VIOLATIONS.of("connection_limit_range")
                .withArg("least", rules.least()).withArg("most", rules.most()));
        }
    }

    /**
     * Refuses an amount of memory for data a server does not start with, or any for an engine that is told none.
     *
     * @throws Violations {@code cache_mb_range} or {@code cache_mb_not_taken} on the entry
     */
    static void requireCacheTaken(ManagedDatabase.@NonNull Engine engine, @Nullable Integer cacheMb) {
        String name = DatabaseContainerKind.CACHE_MB.getName();
        if (cacheMb != null && !engine.takesCache()) {
            throw Violations.ofField(name, cacheMb, HohenheimMicrocopy.VIOLATIONS.of("cache_mb_not_taken"));
        }
        if (cacheMb != null && (cacheMb < 1 || cacheMb > DatabaseContainerKind.MOST_CACHE_MB)) {
            throw Violations.ofField(name, cacheMb, HohenheimMicrocopy.VIOLATIONS.of("cache_mb_range")
                .withArg("most", DatabaseContainerKind.MOST_CACHE_MB));
        }
    }

    /** @return a number a person set on a server, null for the one worked out from its memory */
    static @Nullable Integer setOn(@NonNull EngineHost host, @NonNull IntegerField number) {
        Row instance = DatabaseInstances.ownedBy(host);
        return instance == null ? null
            : RawValues.parsedInt(InstanceModel.settingsOf(instance).get(number.getName()));
    }

    /** {@link #setOn(EngineHost, IntegerField)} of a stored server; null for a row whose engine this build does not know. */
    public static @Nullable Integer setOn(@NonNull Row engine, @NonNull IntegerField number) {
        return engine.get(DatabaseEngineModel.ID) == null
            || ManagedDatabase.Engine.forToken(engine.get(DatabaseEngineModel.ENGINE)) == null ? null
            : setOn(EngineHost.ofEngine(engine), number);
    }

    /** @return a shared server's number of connections; null for an engine that has none, or a server with no engine */
    public static @Nullable State stateOf(@NonNull Row engine) {
        if (engine.get(DatabaseEngineModel.ID) == null
                || ManagedDatabase.Engine.forToken(engine.get(DatabaseEngineModel.ENGINE)) == null) {
            return null;
        }
        Row instance = DatabaseInstances.ownedBy(EngineHost.ofEngine(engine));
        if (instance == null) {
            return null;
        }
        Map<String, Object> settings = InstanceModel.settingsOf(instance);
        ManagedDatabase.ConnectionRules rules = DatabaseContainerKind.connectionRules(settings);
        Integer declared = DatabaseContainerKind.connections(settings);
        if (rules == null || declared == null) {
            return null;
        }
        int memoryMb = DatabaseContainerKind.memoryMb(settings);
        return new State(RawValues.parsedInt(settings.get(DatabaseContainerKind.CONNECTION_LIMIT.getName())), declared,
            DatabaseContainerKind.workedOut(rules, settings), memoryMb, DatabaseContainerKind.cacheMb(settings),
            InstanceModel.STATUS_RUNNING.equals(instance.get(InstanceModel.STATUS))
                ? lastReading(engine.get(DatabaseEngineModel.ID)) : null);
    }

    // -- the reading --------------------------------------------------------------------------------------------------

    /** @return what the server answered last, null while that is unknown or too old to go by */
    private static @Nullable Reading lastReading(int engineId) {
        Look look = LOOKS.get(engineId);
        return look == null || look.at().plus(FRESH).isBefore(Now.instant()) ? null : look.reading();
    }

    /** Forgets what a server answered, as it was started anew: unknown until the next look. */
    static void forget(int engineId) {
        LOOKS.remove(engineId);
        STREAKS.remove(engineId);
    }

    /** Looks at every running shared server that takes a number of connections, and tells of one that runs short. */
    public static void sweep() {
        Set<Integer> seen = new LinkedHashSet<>();
        for (Row engine : Models.get(DatabaseEngineModel.class).find()
                .where(DatabaseEngineModel.STATUS.eq(DatabaseModel.STATUS_ACTIVE)).all()) {
            int id = engine.get(DatabaseEngineModel.ID);
            // One server that cannot be looked at never stops the others' looks.
            try {
                if (look(engine)) {
                    seen.add(id);
                }
            } catch (RuntimeException unsettled) {
                Blast.log("DB-CONNECTIONS: could not look at engine", id, "-",
                    ConsoleRedaction.reasonOf(DatabaseEngineModel.MODEL_ID, id, unsettled));
            }
        }
        LOOKS.keySet().retainAll(seen);
        STREAKS.keySet().retainAll(seen);
    }

    /** @return whether the server runs and takes a number of connections, so it was looked at */
    private static boolean look(@NonNull Row engine) {
        if (ManagedDatabase.Engine.forToken(engine.get(DatabaseEngineModel.ENGINE)) == null) {
            return false;
        }
        EngineHost host = EngineHost.ofEngine(engine);
        Row instance = DatabaseInstances.ownedBy(host);
        if (instance == null || !InstanceModel.STATUS_RUNNING.equals(instance.get(InstanceModel.STATUS))
                || host.engine().connectionRules(host.resolvedImage()) == null) {
            return false;
        }
        settle(engine, ask(host));
        return true;
    }

    /** Asks a running server; one that refuses even an administrator for want of a connection is full. */
    private static @NonNull Look ask(@NonNull EngineHost host) {
        String handle = DatabaseInstances.handleOf(host);
        if (handle == null) {
            return new Look(Now.instant(), null, false);
        }
        try {
            DockerClient.ExecResult result = new HostService().clientFor(host.serverId()).exec(handle,
                host.engine().connectionsCommand(host.rootUser()), host.engine().fingerprintEnv(host.rootPassword()));
            if (result.exitCode() != 0) {
                boolean full = host.engine().saysNoneFree(result.stderr());
                if (!full) {
                    Blast.log("DB-CONNECTIONS: engine", host.name(), "did not answer, exit", result.exitCode());
                }
                return new Look(Now.instant(), full ? lastReading(host.ownerId()) : null, full);
            }
            return new Look(Now.instant(), parse(result.stdout()), false);
        } catch (IOException | RuntimeException unasked) {
            Blast.log("DB-CONNECTIONS: engine", host.name(), "could not be asked -",
                ConsoleRedaction.reasonOf(DatabaseEngineModel.MODEL_ID, host.ownerId(), unasked));
            return new Look(Now.instant(), null, false);
        }
    }

    /**
     * @param answer what {@link ManagedDatabase.Engine#connectionsCommand} printed
     * @return the reading, null when it is not one: half an answer is none
     */
    static @Nullable Reading parse(@NonNull String answer) {
        List<String> lines = answer.lines().map(String::trim).filter(line -> !line.isEmpty()).toList();
        if (lines.isEmpty() || !lines.getFirst().matches("[0-9]{1,9} [0-9]{1,9}( [0-9]{1,9})?")) {
            return null;
        }
        String[] numbers = lines.getFirst().split(" ");
        List<Holder> holders = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            int split = line.lastIndexOf(' ');
            if (split < 1 || !line.substring(split + 1).matches("[0-9]{1,9}")) {
                return null;
            }
            holders.add(new Holder(line.substring(0, split), Integer.parseInt(line.substring(split + 1))));
        }
        return new Reading(Integer.parseInt(numbers[0]), Integer.parseInt(numbers[1]),
            numbers.length > 2 ? Integer.valueOf(numbers[2]) : null, List.copyOf(holders));
    }

    // -- the alert ----------------------------------------------------------------------------------------------------

    /**
     * Keeps a look and tells once when the server has been short of connections for {@link #READINGS} looks in a row;
     * it may be told again only after as many looks found half as much again free. An unknown look counts for neither.
     */
    private static void settle(@NonNull Row engine, @NonNull Look look) {
        int id = engine.get(DatabaseEngineModel.ID);
        LOOKS.put(id, look);
        Reading reading = look.reading();
        if (!look.full() && reading == null) {
            return;
        }
        boolean tight = look.full() || reading.free() < reading.line();
        boolean roomy = !tight && reading.free() >= reading.line() + reading.line() / 2;
        Streak streak = STREAKS.merge(id, new Streak(tight ? 1 : 0, roomy ? 1 : 0),
            (was, now) -> new Streak(tight ? was.tight() + 1 : 0, roomy ? was.roomy() + 1 : 0));
        if (streak.tight() < READINGS && streak.roomy() < READINGS) {
            return;
        }
        Row server = Models.get(HostModel.class).findById(HostModel.canonicalHostId(
            engine.get(DatabaseEngineModel.HOST_ID)));
        if (server == null) {
            return;
        }
        HostAlerts.Latches latches = HostAlerts.of(server);
        String subject = LATCH + id;
        if (tight || latches.judged(subject) != null) {
            latches.judge(subject, tight ? Room.SHORT : Room.ENOUGH, Room::of,
                Alerts.about(DatabaseEngineModel.MODEL_ID, id), () -> new HostAlerts.Alarm(
                    NotificationEvents.DATABASE_CONNECTIONS_SHORT, HohenheimMicrocopy.ALERT
                        .of("database_connections_short_subject").withArg("name", nameOf(engine)),
                    shortWords(engine, reading)), null);
        }
    }

    /** @return how many are in use, who holds most and what helps; without the numbers where they are unknown */
    private static @NonNull Microcopy shortWords(@NonNull Row engine, @Nullable Reading reading) {
        if (reading == null) {
            return HohenheimMicrocopy.ALERT.of("database_connections_full_body").withArg("name", nameOf(engine));
        }
        List<Microcopy> most = holdersOf(engine, reading).stream().limit(NAMED).map(Held::words).toList();
        return HohenheimMicrocopy.ALERT.of("database_connections_short_body").withArg("name", nameOf(engine))
            .withArg("used", reading.used()).withArg("ordinary", reading.ordinary())
            .withArg("holders", Microcopy.list(most, ListStyle.CONJUNCTION));
    }

    private static @NonNull String nameOf(@NonNull Row engine) {
        return String.valueOf((Object) engine.get(DatabaseEngineModel.NAME));
    }

    /**
     * @return the shared servers told to be short of connections and not roomy since, each with what an attention item
     *         says of it
     */
    public static @NonNull Map<Row, Microcopy> runningShort() {
        Map<Row, Microcopy> found = new LinkedHashMap<>();
        for (Row latch : Models.get(HostAlertLatchModel.class).find().noCache()
                .where(HostAlertLatchModel.JUDGED.eq(Room.SHORT.token())).all()) {
            String subject = latch.get(HostAlertLatchModel.SUBJECT);
            Integer id = subject.startsWith(LATCH) ? RawValues.parsedInt(subject.substring(LATCH.length())) : null;
            Row engine = id == null ? null : Models.get(DatabaseEngineModel.class).findById(id);
            // One that does not run holds nothing: its item goes with it, and its next looks settle the latch.
            Row instance = engine == null ? null : DatabaseInstances.ownedBy(EngineHost.ofEngine(engine));
            if (instance != null && InstanceModel.STATUS_RUNNING.equals(instance.get(InstanceModel.STATUS))) {
                found.put(engine, shortWords(engine, lastReading(id)));
            }
        }
        return found;
    }

    // -- who holds them -----------------------------------------------------------------------------------------------

    /**
     * What holds connections of a server, as a person knows it.
     *
     * @param who   the apps using the database whose user it is, else that database, else the user
     * @param count how many it holds
     */
    public record Held(@NonNull Microcopy who, int count) {

        /** @return both in words, for a sentence */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.DATABASE_ENGINE.of("connections_holder").withArg("who", this.who)
                .withArg("count", this.count);
        }
    }

    /**
     * Who holds a server's connections, those that hold most first.
     *
     * AIDEV-NOTE: told by database, as each has its own user: of two apps on one database the server cannot say which
     * holds how many, so both are named together, and an app on two databases once, with both counts. For
     * administrators alone: it names every project's apps.
     */
    public static @NonNull List<Held> holdersOf(@NonNull Row engine, @NonNull Reading reading) {
        Map<String, Row> byUser = new LinkedHashMap<>();
        for (Row database : DatabaseEngines.databasesOn(engine.get(DatabaseEngineModel.ID))) {
            byUser.put(database.get(DatabaseModel.DB_USER), database);
        }
        Map<Integer, List<Row>> apps = InstanceDatabaseLinks.liveInstancesByDatabase();
        String root = engine.get(DatabaseEngineModel.ROOT_USER);
        Map<String, Held> held = new LinkedHashMap<>();
        for (Holder holder : reading.holders()) {
            Row database = byUser.get(holder.user());
            List<Row> using = database == null ? List.of() : apps.getOrDefault(database.get(DatabaseModel.ID), List.of());
            Microcopy who;
            String key = "user " + holder.user();
            if (!using.isEmpty()) {
                key = "apps " + using.stream().map(app -> String.valueOf((Object) app.get(InstanceModel.ID))).sorted()
                    .toList();
                who = Microcopy.list(using.stream().map(app -> Microcopy.literal(
                    String.valueOf((Object) app.get(InstanceModel.NAME)))).toList(), ListStyle.CONJUNCTION);
            } else if (database != null) {
                who = HohenheimMicrocopy.DATABASE_ENGINE.of("connections_of_database")
                    .withArg("name", TenantDatabases.shownName(database));
            } else if (Objects.equals(root, holder.user())) {
                who = HohenheimMicrocopy.DATABASE_ENGINE.of("connections_of_administration");
            } else {
                who = Microcopy.literal(holder.user());
            }
            held.merge(key, new Held(who, holder.count()),
                (one, other) -> new Held(one.who(), one.count() + other.count()));
        }
        return held.values().stream().sorted(Comparator.comparingInt(Held::count).reversed()).toList();
    }

    // -- an app that was refused one ----------------------------------------------------------------------------------

    /**
     * Whether a workload's own lines say its database server had no free connection, and that in words with what helps.
     *
     * AIDEV-NOTE: said only of a database the app uses whose engine speaks these very words, never of a server
     * Hohenheim does not run. Its reader may be a project's own person, so it names that app's databases and neither
     * their server nor who holds its connections: an administrator's alert and the server's page do.
     *
     * @param workloadId the workload, or the release or candidate of the app
     * @param printed    what it printed
     * @return null when its lines say no such thing
     */
    public static @Nullable Microcopy refusedWords(int workloadId, @NonNull String printed) {
        Row workload = Models.get(InstanceModel.class).findById(workloadId);
        if (workload == null) {
            return null;
        }
        List<Microcopy> names = new ArrayList<>();
        for (Row link : Models.get(InstanceDatabaseModel.class)
                .findByInstanceId(ApplicationReleases.linkOwnerOf(workload))) {
            Row database = Models.get(DatabaseModel.class).findById(link.get(InstanceDatabaseModel.DATABASE_ID));
            ManagedDatabase.Engine engine = database == null ? null
                : ManagedDatabase.Engine.forToken(database.get(DatabaseModel.ENGINE));
            if (engine != null && engine.saysNoneFree(printed)) {
                names.add(Microcopy.literal(String.valueOf(TenantDatabases.shownName(database))));
            }
        }
        return names.isEmpty() ? null : HohenheimMicrocopy.VIOLATIONS.of("database_connections_refused")
            .withArg("databases", Microcopy.list(names, ListStyle.CONJUNCTION));
    }
}
