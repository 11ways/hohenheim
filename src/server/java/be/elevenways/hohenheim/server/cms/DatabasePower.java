package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.InstanceOperations.PowerResult;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.server.database.DatabaseEngines;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.server.operation.Applicability;
import be.elevenways.zenit.server.operation.Availability;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Start, stop and restart of a database server and of a dedicated database's own server: an app's power verbs
 * ({@link InstanceOperations#START}, {@link InstanceOperations#STOP}, {@link InstanceOperations#RESTART}) on the
 * records a person powers them by, run through the instance funnel on the engine instance each owns
 * (DatabaseInstances).
 *
 * AIDEV-NOTE: the engine instance is generated (OwnedInstances), so the instance verbs apply to none
 * ({@link InstanceOperationHandlers#authored}) and no list or tool names it; until 2026-12-02 a stopped server stayed
 * down until an unrelated resize recreated it (R14). Each declaration here is the instance verb's own (label, icon,
 * verb, facts, result) on another subject, never re-spelled; only the gate is the database tier's operator gate.
 *
 * AIDEV-NOTE: the panel places each verb's background twin ({@link InstanceOperations#asRun}): a start answers once
 * its engine serves and a stop takes its grace, both longer than the panel's own address keeps a silent exchange open.
 * An assistant's call runs the verb itself.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DatabasePower {

    /** One power verb on both records it is offered on, and the background twin the panel places on each. */
    private record Verb(@NonNull Operation<Row, Void, PowerResult> server,
                        @NonNull Operation<Row, Void, PowerResult> database,
                        @NonNull Operation<Row, Void, Void> serverRun,
                        @NonNull Operation<Row, Void, Void> databaseRun) {

        /** @param step the twins' one step, its words' key too */
        Verb(@NonNull Operation<Row, Void, PowerResult> server, @NonNull Operation<Row, Void, PowerResult> database,
             OperationSteps.@NonNull Step step) {
            this(server, database, InstanceOperations.asRun(server, step), InstanceOperations.asRun(database, step));
        }
    }

    private static final Verb START = new Verb(like(InstanceOperations.START, DatabaseParts.ENGINE,
        "start_database_server", "power_start_description"), like(InstanceOperations.START, DatabaseParts.DATABASE,
        "start_database", "power_start_description"), step("start", "power_start_step"));

    private static final Verb STOP = new Verb(like(InstanceOperations.STOP, DatabaseParts.ENGINE,
        "stop_database_server", "power_stop_description"), like(InstanceOperations.STOP, DatabaseParts.DATABASE,
        "stop_database", "power_stop_description"), step("stop", "power_stop_step"));

    private static final Verb RESTART = new Verb(like(InstanceOperations.RESTART, DatabaseParts.ENGINE,
        "restart_database_server", "power_restart_description"), like(InstanceOperations.RESTART,
        DatabaseParts.DATABASE, "restart_database", "power_restart_description"),
        step("restart", "power_restart_step"));

    /** Start of a database server. */
    public static final Operation<Row, Void, PowerResult> START_SERVER = START.server();
    /** Stop of a database server. */
    public static final Operation<Row, Void, PowerResult> STOP_SERVER = STOP.server();
    /** Restart of a database server. */
    public static final Operation<Row, Void, PowerResult> RESTART_SERVER = RESTART.server();
    /** Start of a dedicated database's own server. */
    public static final Operation<Row, Void, PowerResult> START_DATABASE = START.database();
    /** Stop of a dedicated database's own server. */
    public static final Operation<Row, Void, PowerResult> STOP_DATABASE = STOP.database();
    /** Restart of a dedicated database's own server. */
    public static final Operation<Row, Void, PowerResult> RESTART_DATABASE = RESTART.database();
    /** The panel's Start of a database server, a background run. */
    public static final Operation<Row, Void, Void> START_SERVER_NOW = START.serverRun();
    /** The panel's Stop of a database server, a background run. */
    public static final Operation<Row, Void, Void> STOP_SERVER_NOW = STOP.serverRun();
    /** The panel's Restart of a database server, a background run. */
    public static final Operation<Row, Void, Void> RESTART_SERVER_NOW = RESTART.serverRun();

    static {
        attach(START, false, "power_started", (host, call, server) -> DatabaseInstances.start(host, trigger(call)));
        attach(STOP, false, "power_stopped", (host, call, server) ->
            stopped(call, server, DatabaseInstances.stop(host)));
        attach(RESTART, true, "power_restarted", (host, call, server) ->
            DatabaseInstances.restart(host, trigger(call)));
    }

    private DatabasePower() {
    }

    /** Forces the class to load, so its operations and handlers are attached before boot verifies them. */
    public static void init() {
        // The static initializer above does the work.
    }

    /** What a power verb does to the host record's engine. */
    @FunctionalInterface
    private interface Powering {
        @NonNull PowerResult power(@NonNull EngineHost host, @NonNull OperationCall<Row, Void> call, boolean server)
            throws Exception;
    }

    private static OperationSteps.@NonNull Step step(@NonNull String id, @NonNull String said) {
        return OperationSteps.step(id, HohenheimMicrocopy.DATABASE_ENGINE.of(said));
    }

    /**
     * @param verb      the instance verb this one is, on another subject
     * @param described the description's key, one per verb for both records
     */
    private static @NonNull Operation<Row, Void, PowerResult> like(@NonNull Operation<Row, Void, PowerResult> verb,
                                                                  @NonNull SubjectType<Row> subject, @NonNull String id,
                                                                  @NonNull String described) {
        return Operation.declare(HohenheimIds.id(id))
            .happened(Objects.requireNonNull(verb.happened(), "the instance verb says what happened"))
            .label(verb.label())
            .description(HohenheimMicrocopy.HOHENHEIM.of(described))
            .icon(Objects.requireNonNull(verb.icon(), "the instance verb has its icon"))
            .one(subject)
            .verb(Objects.requireNonNull(verb.verb(), "the instance verb names its verb"))
            .gate(HohenheimSources.OPERATOR)
            .result(PowerResult.class)
            .facts(verb.facts().toArray(OperationFact[]::new))
            .command(OperationCommand.perVerbAndSubject().execution(verb.retrySafe()
                ? CommandExecution.OUTSIDE_TRANSACTION_RETRY_SAFE : CommandExecution.OUTSIDE_TRANSACTION))
            .register();
    }

    /**
     * Attaches the verb and its background twin on both records they are offered on.
     *
     * @param done the words of a twin's step once the verb ran, given the record's name
     */
    private static void attach(@NonNull Verb verb, boolean restarts, @NonNull String done,
                               @NonNull Powering powering) {
        attach(verb.server(), verb.serverRun(), true, restarts, done, powering);
        attach(verb.database(), verb.databaseRun(), false, restarts, done, powering);
    }

    private static void attach(@NonNull Operation<Row, Void, PowerResult> verb, @NonNull Operation<Row, Void, Void> run,
                               boolean server, boolean restarts, @NonNull String done, @NonNull Powering powering) {
        offered(verb, server, restarts).handle(call -> powered(call, server, powering));
        offered(run, server, restarts).handle(call -> {
            InstanceOperationHandlers.powerInRun(call, HohenheimMicrocopy.DATABASE_ENGINE.of(done)
                .withArg("name", named(call.subject(), server)), () -> powered(call, server, powering));
            return null;
        });
    }

    /**
     * Offered on a server or a dedicated database that owns an engine instance not being destroyed. A start of one
     * that runs and a stop of one that does not answer success, changing nothing, as an app's do; only a restart of
     * one that does not run is refused, in the words an app's button reads.
     *
     * @param restarts whether this is the restart, the one verb refused where it would do nothing
     */
    private static <R> OperationHandlers.@NonNull Attachment<Row, Void, R> offered(
            @NonNull Operation<Row, Void, R> operation, boolean server, boolean restarts) {
        OperationHandlers.Attachment<Row, Void, R> attached = OperationHandlers.attach(operation)
            .applies(Applicability.batch((rows, access, source) -> {
                Map<Integer, Row> engines = enginesOf(rows, server);
                List<Boolean> verdicts = new ArrayList<>(rows.size());
                for (Row row : rows) {
                    Row engine = engines.get(idOf(row, server));
                    verdicts.add(engine != null && !InstanceModel.isTerminating(engine));
                }
                return verdicts;
            }));
        if (restarts) {
            attached = attached.availability(Availability.batch((rows, access) -> {
                Function<Row, @Nullable Microcopy> idle = idle(rows, server, false);
                List<@Nullable Microcopy> reasons = new ArrayList<>(rows.size());
                for (Row row : rows) reasons.add(idle.apply(row));
                return reasons;
            }));
        }
        // A shared database owns no engine of its own: a call naming one by its code is refused naming the server that
        // powers it (R17 P3: "Nothing here is named DB118" for a database that exists); its row offers no verb.
        return server ? attached : attached.notApplicable(DatabasePower::notPowered);
    }

    private static @NonNull PowerResult powered(@NonNull OperationCall<Row, Void> call, boolean server,
                                                @NonNull Powering powering) {
        EngineHost host = server ? EngineHost.ofEngine(call.subject()) : EngineHost.dedicated(call.subject());
        try {
            return powering.power(host, call, server);
        } catch (IOException neverServed) {
            // Only a start (or a restart's start) waits for its engine to serve: it did not, so it is refused in the
            // words a database on it is failed with.
            Violations words = Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("database_engine_not_started")
                .withArg("name", host.name()).withArg("reason", DeployFailure.storedReason(neverServed)));
            words.initCause(neverServed);
            throw words;
        } catch (RuntimeException refused) {
            throw refused;
        } catch (Exception unexpected) {
            throw new IllegalStateException(unexpected);
        }
    }

    /** @return the server's or the database's name as people read it */
    private static @NonNull String named(@NonNull Row subject, boolean server) {
        return server ? String.valueOf((Object) subject.get(DatabaseEngineModel.NAME))
            : Objects.requireNonNullElse(PageShownNames.ofDatabase(subject),
                String.valueOf((Object) subject.get(DatabaseModel.NAME)));
    }

    /**
     * @return why a database's power verb does not apply to it: a shared one is powered through its server, named by
     *     its code; a dedicated one whose own server is gone or being removed has none to power
     */
    private static @NonNull DomainRefusal notPowered(@NonNull Row database) {
        String code = RecordCodes.codeUnjudged(DatabaseModel.MODEL_ID, String.valueOf((Object) database.get(
            DatabaseModel.ID)));
        Integer engineId = database.get(DatabaseModel.ENGINE_ID);
        if (DatabaseModel.isShared(database) && engineId != null) {
            Row engine = Models.get(DatabaseEngineModel.class).findById(engineId);
            String serverCode = RecordCodes.codeUnjudged(DatabaseEngineModel.MODEL_ID, String.valueOf(engineId));
            return new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "database " + code
                + " is shared, powered through its server " + serverCode,
                HohenheimMicrocopy.DATABASE.of("power_shared_database").withArg("code", code)
                    .withArg("server", serverCode).withArg("name", engine == null ? serverCode
                        : String.valueOf((Object) engine.get(DatabaseEngineModel.NAME))));
        }
        return new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "database " + code
            + " has no server of its own to power", HohenheimMicrocopy.DATABASE.of("power_no_own_server")
            .withArg("code", code));
    }

    /**
     * As an app's buttons judge it: a failed one may start, only a running one stops or restarts.
     *
     * @param starts whether the verb is a start (idle while it runs) or a stop or restart (idle while it does not)
     * @return per row, the words the verb reads where it would do nothing, else null
     */
    private static @NonNull Function<Row, @Nullable Microcopy> idle(@NonNull List<? extends Row> rows, boolean server,
                                                                    boolean starts) {
        Map<Integer, Row> engines = enginesOf(rows, server);
        return row -> {
            Row engine = engines.get(idOf(row, server));
            InstanceStatus status = engine == null ? null : InstanceStatus.forToken(engine.get(InstanceModel.STATUS));
            boolean offered = status != null && (starts ? status.startable() : status.stoppable());
            return offered ? null : HohenheimMicrocopy.INSTANCE.of(starts ? "start_running" : "power_not_running");
        };
    }

    /** @return per subject id, the engine instance serving it: a server's own, a dedicated database's own */
    private static @NonNull Map<Integer, Row> enginesOf(@NonNull List<? extends Row> rows, boolean server) {
        if (server) {
            return DatabaseInstances.servingAmong(EngineHost.placementsOfEngines(rows)).instances();
        }
        List<Row> dedicated = new ArrayList<>();
        for (Row row : rows) {
            if (!DatabaseModel.isShared(row)) dedicated.add(row);
        }
        return dedicated.isEmpty() ? Map.of()
            : DatabaseInstances.servingAmong(EngineHost.placementsOf(dedicated)).instances();
    }

    private static @Nullable Integer idOf(@NonNull Row row, boolean server) {
        return server ? row.get(DatabaseEngineModel.ID) : row.get(DatabaseModel.ID);
    }

    private static @NonNull DeployTrigger trigger(@NonNull OperationCall<Row, Void> call) {
        return InstanceOperationHandlers.triggerOf(call.surface());
    }

    /** Tells the caller, once it is stopped, the databases and apps that cannot reach it now. */
    private static @NonNull PowerResult stopped(@NonNull OperationCall<Row, Void> call, boolean server,
                                                @NonNull PowerResult result) {
        if (!result.unchanged()) {
            Losing losing = losing(call.subject(), server);
            if (!losing.databases().isEmpty()) OperationTold.tell(losing.told());
        }
        return result;
    }

    // -- what a stop takes away ---------------------------------------------------------------------------------------

    /**
     * The databases a stop leaves unreachable and the apps that use them, by the names people see.
     *
     * @param databases the databases on the server, or the dedicated database itself
     * @param apps      the live apps attached to any of them
     */
    record Losing(@NonNull List<String> databases, @NonNull List<String> apps) {

        /** @return the stop dialog's words for the record named {@code name} */
        @NonNull Microcopy confirm(@NonNull HohenheimMicrocopy scope, @NonNull String name) {
            String key = this.databases.isEmpty() ? "power_stop_confirm_unused"
                : this.apps.isEmpty() ? "power_stop_confirm_unattached" : "power_stop_confirm";
            return scope.of(key).withArg("name", name).withArg("databases", DeleteImpact.join(this.databases))
                .withArg("apps", DeleteImpact.join(this.apps));
        }

        /** @return what a stop tells its caller: what cannot be reached until it starts again */
        @NonNull Microcopy told() {
            return HohenheimMicrocopy.DATABASE_ENGINE.of(this.apps.isEmpty() ? "power_stopped_unattached"
                    : "power_stopped_losing")
                .withArg("databases", DeleteImpact.join(this.databases)).withArg("apps", DeleteImpact.join(this.apps));
        }
    }

    /** @return what stopping this server, or this dedicated database's own server, takes away */
    static @NonNull Losing losing(@NonNull Row subject, boolean server) {
        List<Row> databases = server ? DatabaseEngines.databasesOn(subject.get(DatabaseEngineModel.ID))
            : List.of(subject);
        List<String> names = new ArrayList<>();
        Set<String> apps = new LinkedHashSet<>();
        for (Row database : databases) {
            names.add(Objects.requireNonNullElse(PageShownNames.ofDatabase(database),
                String.valueOf((Object) database.get(DatabaseModel.NAME))));
            for (Row app : DeleteImpact.liveInstancesOf(database.get(DatabaseModel.ID))) {
                apps.add(String.valueOf((Object) app.get(InstanceModel.NAME)));
            }
        }
        return new Losing(names, List.copyOf(apps));
    }

    // -- placements ---------------------------------------------------------------------------------------------------

    /** @return Start, Stop and Restart on a database server's row and page */
    static @NonNull List<PanelAction<Row>> serverActions() {
        return actions(START.serverRun(), STOP.serverRun(), RESTART.serverRun(), HohenheimMicrocopy.DATABASE_ENGINE,
            true);
    }

    /** @return Start, Stop and Restart on a dedicated database's row and page */
    static @NonNull List<PanelAction<Row>> databaseActions() {
        return actions(START.databaseRun(), STOP.databaseRun(), RESTART.databaseRun(), HohenheimMicrocopy.DATABASE,
            false);
    }

    /**
     * In the record's More menu, as an app's Stop and Restart are, each landing on the record's front door, which
     * follows its run; Stop confirmed as a destructive act naming what loses the server, Restart confirmed as a
     * routine one. Start and Stop are dead where they would do nothing, as an app's buttons are: presentation, read
     * once per page, since their call answers success there.
     */
    private static @NonNull List<PanelAction<Row>> actions(@NonNull Operation<Row, Void, Void> start,
                                                          @NonNull Operation<Row, Void, Void> stop,
                                                          @NonNull Operation<Row, Void, Void> restart,
                                                          @NonNull HohenheimMicrocopy scope, boolean server) {
        ConfirmationSpec stopping = ConfirmationSpec.verb(stop.label(), scope.of("power_stop_confirm_generic"),
            ActionStyle.DESTRUCTIVE);
        ConfirmationSpec restarting = ConfirmationSpec.verb(restart.label(),
            scope.of("power_restart_confirm_generic"), ActionStyle.DEFAULT);
        return List.of(
            PanelAction.<Row, Void>placesRun(start, ActionPlacement.ROW)
                .startedRunOpens(Row.class, row -> null)
                .inlineInRow(false)
                .disabledWhenAmong((rows, access) -> idle(rows, server, true))
                .build(),
            PanelAction.<Row, Void>placesRun(stop, ActionPlacement.ROW)
                .startedRunOpens(Row.class, row -> null)
                .inlineInRow(false)
                .disabledWhenAmong((rows, access) -> idle(rows, server, false))
                .inDestructiveTail(false)
                .confirmation(stopping)
                .dynamicConfirmation(row -> stopping.withBody(losing(row, server).confirm(scope, named(row, server))))
                .build(),
            PanelAction.<Row, Void>placesRun(restart, ActionPlacement.ROW)
                .startedRunOpens(Row.class, row -> null)
                .inlineInRow(false)
                .confirmation(restarting)
                .dynamicConfirmation(row -> restarting.withBody(scope.of("power_restart_confirm")
                    .withArg("name", named(row, server))))
                .build());
    }

    // -- an app's read ------------------------------------------------------------------------------------------------

    /**
     * What a read of apps says of each database it uses that does not serve (its server stopped, failed or gone): the
     * database by code, then its state and why, in the one verdict's words; only of databases the reader may name.
     *
     * @return per app key, its lines; none for an app whose databases all serve
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> appLines(@NonNull List<Row> apps,
                                                                           @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new HashMap<>();
        List<Integer> appIds = new ArrayList<>();
        for (Row app : apps) {
            if (app.get(InstanceModel.ID) != null) appIds.add(app.get(InstanceModel.ID));
        }
        if (appIds.isEmpty()) return lines;
        List<Row> links = Models.get(InstanceDatabaseModel.class).find()
            .where(InstanceDatabaseModel.INSTANCE_ID.in(appIds)).all();
        if (links.isEmpty()) return lines;
        Set<Integer> databaseIds = new LinkedHashSet<>();
        for (Row link : links) databaseIds.add(link.get(InstanceDatabaseModel.DATABASE_ID));
        List<Row> databases = Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.in(databaseIds)).all();
        Function<Row, DatabaseVerdict> verdicts = DatabaseVerdict.ofDatabases(databases);
        List<String> keys = databases.stream().map(row -> String.valueOf((Object) row.get(DatabaseModel.ID))).toList();
        Map<String, String> codes = RecordCodes.codes(DatabaseModel.MODEL_ID, keys, access);
        Map<Integer, RecordReadLines.Line> down = new LinkedHashMap<>();
        for (Row database : databases) {
            DatabaseVerdict verdict = verdicts.apply(database);
            String code = codes.get(String.valueOf((Object) database.get(DatabaseModel.ID)));
            if (verdict.serves() || code == null) continue;
            String state = access.text(verdict.state().label());
            down.put(database.get(DatabaseModel.ID), new RecordReadLines.Line("database " + code,
                verdict.reason() == null ? state : state + ": " + access.text(verdict.reason())));
        }
        for (Row link : links) {
            RecordReadLines.Line line = down.get(link.get(InstanceDatabaseModel.DATABASE_ID));
            if (line != null) {
                lines.computeIfAbsent(String.valueOf((Object) link.get(InstanceDatabaseModel.INSTANCE_ID)),
                    key -> new ArrayList<>()).add(line);
            }
        }
        return lines;
    }
}
