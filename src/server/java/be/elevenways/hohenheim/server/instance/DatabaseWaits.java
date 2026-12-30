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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The apps that come back by themselves and wait for the database server they are given: each is refused its start, in
 * words, while that server does not accept connections, and starts once it says it does.
 *
 * AIDEV-NOTE: found 2026-12-30 on Gobelijn, whose power was cut: PostgreSQL recovered for 21 seconds, the three apps
 * beside it exited three times within 17, and the crash loop protection left them down until a person came. So the
 * automatic bring-back (InstanceService.bringUp) asks the server itself first, and a crash while it does not answer
 * is no crash of the app ({@link #holds}, asked before the crash is counted).
 *
 * AIDEV-NOTE: the waiting state is the one of an app whose folder is away (AreaData): a refused restart with its words.
 * Who waits is kept in memory: a Hohenheim that starts tries every refused restart at its first sweep
 * (RefusedRestarts), which waits here again. A server that could not be asked holds nobody: that is no answer.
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
        private final @NonNull Datasource datasource = Db.currentOrDefault();
        private final @NonNull Instant since = Now.instant();
        private final Backoff.@NonNull Attempts attempts = ASKED.attempts();

        /** The apps, each by its link owner: a release's is its application. */
        private final Set<Integer> apps = new LinkedHashSet<>();
        private volatile boolean told;

        private Wait(int engineId) {
            this.engineId = engineId;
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

    /** @return whether a database server given to the app does not accept connections now, by its own answer */
    static boolean holds(@NonNull Row app) {
        return awayOf(app) != null;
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
        String key = ControllerScope.handle(ControllerScope.KIND_INSTANCE, engineId);
        synchronized (WAITS) {
            Wait wait = WAITS.get(key);
            if (wait == null) {
                wait = new Wait(engineId);
                WAITS.put(key, wait);
                askAgain(key, wait);
            }
            wait.apps.add(owner);
        }
        Row named = Objects.requireNonNullElse(Models.get(InstanceModel.class).findById(owner), app);
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of(REFUSAL)
            .withArg("app", InstanceModel.nameOf(named)).withArg("database", OwnedInstances.knownAs(engine).said()));
    }

    /** @return whether a start was refused for a wait here, which tells the administrators itself once it lasts */
    static boolean tells(@NonNull RuntimeException refused) {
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
        List<Integer> apps;
        synchronized (WAITS) {
            apps = List.copyOf(wait.apps);
        }
        InstanceOperationLock operations = new InstanceService().operations();
        List<Integer> refused = new ArrayList<>();
        List<Integer> over = new ArrayList<>();
        List<Row> waiting = new ArrayList<>();
        for (int owner : apps) {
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
                    waiting.add(now);
                } else {
                    over.add(owner);
                }
            });
        }
        Row engine = Models.get(InstanceModel.class).findById(wait.engineId);
        boolean serves = engine == null || servingOf(engine) == InstanceKindHandler.Serving.SERVES;
        synchronized (WAITS) {
            over.forEach(wait.apps::remove);
            if (serves) {
                refused.forEach(wait.apps::remove);
            }
        }
        if (refused.isEmpty()) {
            return;
        }
        if (serves) {
            Row server = Models.get(HostModel.class).findById(
                HostModel.canonicalHostId(waiting.getFirst().get(InstanceModel.HOST_ID)));
            if (server != null) {
                RemoteFolders.startWaiting(refused, engine == null ? "its database server"
                    : OwnedInstances.knownAs(engine).said(), server, Instant.EPOCH);
            }
            return;
        }
        if (!wait.told && Now.instant().isAfter(wait.since.plus(Alerts.DOWN_AFTER))) {
            wait.told = true;
            waiting.forEach(app -> InstanceOperationGuard.tellRestartRefused(app,
                HohenheimMicrocopy.VIOLATIONS.of(REFUSAL).withArg("app", InstanceModel.nameOf(app))
                    .withArg("database", OwnedInstances.knownAs(engine).said())));
        }
    }
}
