package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The apps that come back by themselves and wait for the database server they are given: each is refused its start, in
 * words, while that server does not accept connections, and starts once it says it does.
 *
 * AIDEV-NOTE: found 2026-12-30 on Gobelijn, whose power was cut: PostgreSQL recovered for 21 seconds, the three apps
 * beside it exited three times within 17, and the crash loop protection left them down until a person came. So the
 * automatic bring-back (InstanceService.bringUp) asks the server itself first, and a crash while it does not answer
 * is no crash of the app ({@link #holds}, asked before the crash is counted).
 *
 * AIDEV-NOTE: an app that waits is not in error while the wait is young ({@link Alerts#DOWN_AFTER}): its record goes on
 * claiming its workload, every read says it waits ({@link #doubtOf}), and its turn is taken again once the server
 * answers. It read "error" for the seconds a reboot takes before (daystrom 2026-12-30). A wait that lasts becomes the
 * one of an app whose folder is away (AreaData): a refused restart with its words, told.
 * Who waits is kept in memory: a Hohenheim that starts tries every claimed workload and every refused restart at its
 * first sweep, which waits here again. A server that could not be asked holds nobody: that is no answer.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class DatabaseWaits {

    /** The words of a start that waits. */
    private static final String REFUSAL = "instance_database_away";

    /** The time between two questions while the wait is young. */
    private static final Backoff ASKED = Backoff.exponential(Duration.ofSeconds(1), 2, Duration.ofSeconds(5));

    /** The time between two questions once the wait was told. */
    private static final Duration ASKED_LATER = Duration.ofSeconds(30);

    private static final JobRunnerGroup.Member ASKING = asking();

    /** The waits by their database server's workload; guarded by itself, as is each one's set of apps. */
    private static final Map<String, Wait> WAITS = new HashMap<>();

    private DatabaseWaits() {
    }

    /** What waits for one database server. */
    private static final class Wait {

        private final int engineId;

        /** The database server as a reader knows it. */
        private final @NonNull String database;
        private final @NonNull Datasource datasource = Db.currentOrDefault();
        private final @NonNull Instant since = Now.instant();
        private final Backoff.@NonNull Attempts attempts = ASKED.attempts();

        /** The apps, each by its link owner (a release's is its application), and when each was last refused. */
        private final Map<Integer, Instant> apps = new LinkedHashMap<>();

        /** Whether it lasted: its apps are in error from then on, and told. */
        private volatile boolean told;

        /** Whether its apps' turns are being taken. */
        private volatile boolean turning;

        private Wait(int engineId, @NonNull String database) {
            this.engineId = engineId;
            this.database = database;
        }
    }

    private static JobRunnerGroup.@NonNull Member asking() {
        JobRunnerGroup.Member pool = RuntimeJobs.GROUP.member("hh-database-waits", JobRunnerGroup.StopMode.DRAIN);
        pool.whenStopped(() -> {
            synchronized (WAITS) {
                WAITS.clear();
            }
        });
        return pool;
    }

    /**
     * @return whether an app found down is no crash: a database server given to it does not accept connections now, by
     *         its own answer, or it was held for one and nothing was seen of it since
     */
    static boolean holds(@NonNull Row app) {
        return standingOf(app) != null || awayOf(app) != null;
    }

    /** @return whether the app waits here and its wait is too young to be an error */
    static boolean holdsBriefly(@NonNull Row app) {
        Wait wait = standingOf(app);
        return wait != null && !wait.told;
    }

    /** @return what every read says of an app that waits here instead of what its record claims; null for any other */
    static @Nullable StatusDoubt doubtOf(@NonNull Row runtime, boolean delegated) {
        Wait wait = standingOf(runtime);
        if (wait == null) {
            return null;
        }
        String reader = delegated ? "tenant" : "operator";
        String database = delegated ? "" : wait.database;
        return new StatusDoubt(HohenheimMicrocopy.APP_HEALTH.of("waits_for_database"),
            HohenheimMicrocopy.APP_HEALTH.of("read_waits_for_database").withArg("reader", reader)
                .withArg("database", database),
            HohenheimMicrocopy.APP_HEALTH.of("waits_for_database_detail").withArg("reader", reader)
                .withArg("database", database));
    }

    /** @return the wait of an app whose record claims a workload it was refused, null when none holds it */
    private static @Nullable Wait standingOf(@NonNull Row app) {
        synchronized (WAITS) {
            for (Map.Entry<String, Wait> one : WAITS.entrySet()) {
                Instant refused = one.getValue().apps.get(ApplicationReleases.linkOwnerOf(app));
                if (refused != null && inScope(one) && claimsSince(app, refused)) {
                    return one.getValue();
                }
            }
        }
        return null;
    }

    /** @return whether the wait is one of the database this thread reads, whose records its ids name */
    private static boolean inScope(Map.@NonNull Entry<String, Wait> wait) {
        return wait.getKey().equals(ControllerScope.handle(ControllerScope.KIND_INSTANCE, wait.getValue().engineId));
    }

    /** @return whether the record claims a workload, and nothing started or saw one since the moment */
    private static boolean claimsSince(@NonNull Row app, @NonNull Instant refused) {
        Object status = app.get(InstanceModel.STATUS);
        return (InstanceModel.STATUS_RUNNING.equals(status) || InstanceModel.STATUS_STARTING.equals(status))
            && !StatusDoubt.answeredAfter(app, InstanceModel.STARTED_AT, refused)
            && !StatusDoubt.answeredAfter(app, InstanceModel.STATUS_OBSERVED_AT, refused);
    }

    /**
     * Refuses the automatic start of an app while a database server given to it does not accept connections; the app
     * then waits for it.
     *
     * @throws Violations {@code instance_database_away} naming the app and the database server
     */
    static void requireServing(int instanceId) {
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        Row engine = app == null ? null : awayOf(app);
        if (engine != null) {
            throw waiting(app, engine);
        }
    }

    private static @Nullable Row awayOf(@NonNull Row app) {
        for (int engineId : StartNeeds.of(app).engines()) {
            Row engine = Models.get(InstanceModel.class).findById(engineId);
            if (engine != null && servingOf(engine) == InstanceKindHandler.Serving.AWAY) {
                return engine;
            }
        }
        return null;
    }

    private static InstanceKindHandler.@NonNull Serving servingOf(@NonNull Row engine) {
        InstanceKindHandler kind = InstanceKinds.handlerOf(engine);
        return kind == null ? InstanceKindHandler.Serving.UNKNOWN : kind.serving(engine.get(InstanceModel.ID));
    }

    /** @return the refusal of the app's start, which waits for the database server from here on */
    static @NonNull Violations waiting(@NonNull Row app, @NonNull Row engine) {
        int owner = ApplicationReleases.linkOwnerOf(app);
        int engineId = engine.get(InstanceModel.ID);
        String database = OwnedInstances.knownAs(engine).said();
        String key = ControllerScope.handle(ControllerScope.KIND_INSTANCE, engineId);
        synchronized (WAITS) {
            Wait wait = WAITS.get(key);
            if (wait == null) {
                wait = new Wait(engineId, database);
                WAITS.put(key, wait);
                askAgain(key, wait);
            }
            // One wait at a time holds an app: the first of its servers that is away.
            for (Map.Entry<String, Wait> other : WAITS.entrySet()) {
                if (other.getValue() != wait && inScope(other)) {
                    other.getValue().apps.remove(owner);
                }
            }
            wait.apps.put(owner, Now.instant());
        }
        Row named = Objects.requireNonNullElse(Models.get(InstanceModel.class).findById(owner), app);
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(REFUSAL)
            .withArg("app", InstanceModel.nameOf(named)).withArg("database", database));
    }

    /** @return whether a start was refused for a wait here */
    static boolean refusedFor(@NonNull RuntimeException refused) {
        return refused instanceof Violations words && words.all().stream()
            .anyMatch(violation -> REFUSAL.equals(violation.message().key()));
    }

    private static void askAgain(@NonNull String key, @NonNull Wait wait) {
        Duration next = wait.told ? ASKED_LATER : wait.attempts.next(null);
        try {
            ASKING.get().schedule(() -> ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.DATABASE_START,
                () -> HandlerSupport.inScope(wait.datasource, () -> ask(key, wait))), next.toMillis());
        } catch (IllegalStateException stopped) {
            // The runtime stops: the next start's sweep tries what waits again.
            WAITS.remove(key, wait);
        }
    }

    /** One question: starts what waits when the server answers, and goes on asking while anything still waits. */
    private static void ask(@NonNull String key, @NonNull Wait wait) {
        try {
            settle(wait);
        } catch (RuntimeException failed) {
            Blast.log("DATABASE WAIT: the look at database server", wait.engineId, "failed -", failed.getMessage());
        }
        synchronized (WAITS) {
            if (WAITS.get(key) != wait) {
                return;
            }
            if (wait.apps.isEmpty()) {
                WAITS.remove(key);
            } else {
                askAgain(key, wait);
            }
        }
    }

    private static void settle(@NonNull Wait wait) {
        Map<Integer, Instant> apps;
        synchronized (WAITS) {
            apps = new LinkedHashMap<>(wait.apps);
        }
        InstanceOperationLock operations = new InstanceService().operations();
        List<Integer> refused = new ArrayList<>();
        List<Integer> over = new ArrayList<>();
        List<Row> claiming = new ArrayList<>();
        for (int owner : apps.keySet()) {
            Row row = InstanceService.poweredRow(owner);
            if (row == null) {
                over.add(owner);
                continue;
            }
            // One an operation holds may be the very refusal being written: it is asked about next time.
            operations.runIfIdle(row.get(InstanceModel.ID), () -> {
                Row now = InstanceService.poweredRow(owner);
                if (now != null && InstanceOperationGuard.restartRefused(now)) {
                    refused.add(owner);
                } else if (now != null && claimsSince(now, apps.get(owner))) {
                    claiming.add(now);
                } else {
                    over.add(owner);
                }
            });
        }
        Row engine = Models.get(InstanceModel.class).findById(wait.engineId);
        boolean serves = engine == null || servingOf(engine) == InstanceKindHandler.Serving.SERVES;
        synchronized (WAITS) {
            // One refused again meanwhile goes on waiting, and so does one claiming its workload until it was seen.
            over.forEach(owner -> wait.apps.remove(owner, apps.get(owner)));
            if (serves) {
                refused.forEach(owner -> wait.apps.remove(owner, apps.get(owner)));
            }
        }
        if (!serves && Now.instant().isAfter(wait.since.plus(Alerts.DOWN_AFTER))) {
            wait.told = true;
        }
        if (serves || wait.told) {
            // Up, or refused once more: a wait that lasted is an error from now on, which its refusal stamps and tells.
            takeTurns(wait, claiming);
        }
        if (serves && !refused.isEmpty()) {
            Row first = InstanceService.poweredRow(refused.getFirst());
            Row server = first == null ? null : Models.get(HostModel.class).findById(
                HostModel.canonicalHostId(first.get(InstanceModel.HOST_ID)));
            if (server != null) {
                RemoteFolders.startWaiting(refused, wait.database, server, Instant.EPOCH);
            }
        }
    }

    /** Takes the apps' turns one after another in their start order, unless those of an earlier look are under way. */
    private static void takeTurns(@NonNull Wait wait, @NonNull List<Row> apps) {
        if (apps.isEmpty() || wait.turning) {
            return;
        }
        List<Row> ordered = ServerStarts.inStartOrder(apps);
        wait.turning = true;
        try {
            HandlerSupport.inBackground(() -> {
                try {
                    InstanceStatusReconciler reconciler = new InstanceStatusReconciler();
                    for (Row app : ordered) {
                        try {
                            reconciler.takeTurn(app.get(InstanceModel.ID), null);
                        } catch (RuntimeException failed) {
                            Blast.log("DATABASE WAIT: the turn of", InstanceModel.nameOf(app), "failed -",
                                failed.getMessage());
                        }
                    }
                } finally {
                    wait.turning = false;
                }
            });
        } catch (RuntimeException unqueued) {
            wait.turning = false;
            throw unqueued;
        }
    }
}
