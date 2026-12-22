package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.instance.InstanceResize.Apply;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What a save still owes a live workload ({@link InstanceResize}): brought to it once the record's claim is free, tried
 * again by the status sweep when it was refused, and said on the app's page and in its read until it is there.
 *
 * AIDEV-NOTE: found 2026-12-22 on Merlina: the apply runs as the save's write commits, and an assistant's save is a
 * command that holds the record's claim until its receipt is written (AppKindWrites, outside a transaction), so an
 * apply that refused a held claim lost every time; the panel's save holds none. It waits on a background thread, never
 * on the save's request. A record has at most ONE apply running and ONE waiting: an apply reads the stored settings
 * under its claim, so the waiting one brings every save made while it waits and a later save only widens it.
 *
 * AIDEV-NOTE: in memory on purpose, as {@link RefusedRestarts}: what a Hohenheim that stopped still owed is found again
 * by the sweep, which reads the ceilings a daemon holds where they change in place (elsewhere a deploy brings them).
 * It raises them itself; a ceiling it would LOWER or take away with no save asking now is only said, as a guest above
 * it could be killed for its memory, and one set by hand is somebody's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SavedChanges {

    /** The wait after each refused try. */
    static final Backoff BACKOFF = Backoff.exponential(Duration.ofMinutes(1), 2, Duration.ofHours(1));

    /** How long an apply is under way before the app's page says so: most take less than a second. */
    private static final Duration UNSAID = Duration.ofSeconds(5);

    private static final Map<Key, Owed> OWED = new ConcurrentHashMap<>();

    /** One record of one database. */
    private record Key(@NonNull Datasource datasource, int instanceId) {

        static @NonNull Key of(int instanceId) {
            return new Key(Models.get(InstanceModel.class).getResolvedDatasource(), instanceId);
        }
    }

    private enum State {
        /** Its thread waits for the record's claim. */
        WAITING,
        /** It holds the claim. */
        RUNNING,
        /** It was refused, or never got the claim: the sweep tries it again. */
        REFUSED,
        /** Nobody's save: the daemon holds a ceiling the settings would lower or do not name. */
        DIFFERS
    }

    /**
     * @param since   when it was asked, refused or found
     * @param held    whether another operation kept the claim, so what that one read of the settings is unknown
     * @param refusal why the last try failed, null for none
     */
    private record Owed(@NonNull Apply apply, @NonNull State state, @NonNull Instant since, boolean held,
                        @Nullable Microcopy refusal, Backoff.@NonNull Attempts attempts, @NonNull Instant nextAt) {

        static @NonNull Owed asked(@NonNull Apply apply, Backoff.@NonNull Attempts attempts) {
            return new Owed(apply, State.WAITING, Now.instant(), false, null, attempts, Now.instant());
        }

        @NonNull Owed as(@NonNull Apply apply, @NonNull State state) {
            return new Owed(apply, state, this.since, this.held, this.refusal, this.attempts, this.nextAt);
        }
    }

    /**
     * What is said of a change that is not on the running workload.
     *
     * @param worded    what waits and what happens with it
     * @param technical why the last try failed, for an administrator; null for none
     */
    public record Said(@NonNull Microcopy worded, @Nullable Microcopy technical) {
    }

    private SavedChanges() {
    }

    /** Brings what a save asked to the workload once its record is free; a change that waits already takes it along. */
    static void ask(int instanceId, @NonNull Apply apply) {
        ask(instanceId, apply, BACKOFF.attempts());
    }

    private static void ask(int instanceId, @NonNull Apply apply, Backoff.@NonNull Attempts attempts) {
        Key key = Key.of(instanceId);
        boolean[] queued = {false};
        OWED.compute(key, (asked, before) -> {
            if (before != null && before.state() == State.WAITING) {
                queued[0] = true;
                return before.as(before.apply().with(apply), State.WAITING);
            }
            return Owed.asked(before != null && before.state() == State.REFUSED ? before.apply().with(apply) : apply,
                attempts);
        });
        if (!queued[0]) {
            // SYSTEM work (the trigger says so): the write that asked for it was the gate, and the apply stays that
            // writer's action (runAsSystem keeps its attribution).
            HandlerSupport.inBackground(() -> ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.INSTANCE_RESIZE,
                () -> bring(key)));
        }
    }

    private static void bring(@NonNull Key key) {
        InstanceService service = new InstanceService();
        try {
            service.operations().exclusive(key.instanceId(), InstanceOperationLock.Contention.QUEUE,
                () -> bringHeld(service, key));
        } catch (RuntimeException neverHeld) {
            Blast.log("INSTANCE: a saved change of instance", key.instanceId(), "never got its turn -",
                neverHeld.getMessage());
            refused(key, null, neverHeld);
        }
    }

    /**
     * One apply under the record's claim, how it ended written before the claim is let go, so the apply that waits
     * behind it never meets this one's state.
     */
    private static void bringHeld(@NonNull InstanceService service, @NonNull Key key) {
        int instanceId = key.instanceId();
        // From here a later save is not read any more, so it queues the next apply.
        Owed owed = OWED.computeIfPresent(key, (asked, waiting) -> waiting.as(waiting.apply(), State.RUNNING));
        if (owed == null) {
            return;
        }
        try {
            // AIDEV-NOTE: an app in a move waits each out (MoveWork.waitsOut) and nothing retries it, which is right:
            // the move stopped the app, and each end of it starts it by a deploy that reads the stored settings (the
            // landing's first start there, the take-back's start here).
            InstanceResize.bring(service, instanceId, owed.apply());
            OWED.computeIfPresent(key, (asked, now) -> now.state() == State.RUNNING ? null : now);
        } catch (RuntimeException refused) {
            // This line ties the failure to the SAVE that asked for it; a deploy that failed stamped its record too.
            Blast.log("INSTANCE: applying a saved", owed.apply(), "change of instance", instanceId, "failed -",
                refused.getMessage());
            refused(key, owed.apply(), refused);
        }
    }

    /** @param taken what the claim was held for, null when the claim never came */
    private static void refused(@NonNull Key key, @Nullable Apply taken, @NonNull RuntimeException refused) {
        OWED.computeIfPresent(key, (asked, now) -> taken != null && now.state() == State.WAITING
            ? now.as(now.apply().with(taken), State.WAITING)
            : new Owed(now.apply(), State.REFUSED, Now.instant(), taken == null, HohenheimViolations.wordsOf(refused),
                now.attempts(), Now.instant().plus(now.attempts().next(null))));
    }

    /**
     * The status sweep's door, for a workload its daemon just confirmed running: a refused change is tried again when
     * that is due, and ceilings the daemon holds that differ from the settings are raised or said.
     *
     * @param app  the record as the sweep read it, whose claim the sweep holds: what is asked here waits for it
     * @param live what the daemon answered
     */
    static void swept(@NonNull Row app, @NonNull InstanceStatus live) {
        int instanceId = app.get(InstanceModel.ID);
        Key key = Key.of(instanceId);
        Owed owed = OWED.get(key);
        if (owed != null && startedSince(app.get(InstanceModel.STARTED_AT), owed)) {
            OWED.remove(key, owed);
            owed = null;
        }
        if (owed != null && owed.state() != State.DIFFERS) {
            if (owed.state() == State.REFUSED && !Now.instant().isBefore(owed.nextAt())) {
                ask(instanceId, owed.apply(), owed.attempts());
            }
            return;
        }
        InstanceStatus.Ceilings ceilings = live.ceilings();
        if (ceilings == null) {
            return;
        }
        if (ceilings.declared().capsLike(ceilings.held())) {
            if (owed != null) {
                OWED.remove(key, owed);
            }
        } else if (ceilings.declared().onlyRaise(ceilings.held())) {
            Blast.log("INSTANCE RECONCILE:", app.get(InstanceModel.NAME), "runs with lower ceilings than its settings"
                + " say; they are raised");
            ask(instanceId, Apply.CEILINGS);
        } else if (owed == null) {
            Blast.log("INSTANCE RECONCILE:", app.get(InstanceModel.NAME), "runs with other ceilings than its settings"
                + " say, until it restarts");
            OWED.putIfAbsent(key, Owed.asked(Apply.CEILINGS, BACKOFF.attempts()).as(Apply.CEILINGS, State.DIFFERS));
        }
    }

    /** @return whether the workload was made or started after a try was refused, so on the settings as stored */
    private static boolean startedSince(@Nullable Instant started, @NonNull Owed owed) {
        return owed.state() == State.REFUSED && !owed.held() && started != null && started.isAfter(owed.since());
    }

    /**
     * @param started when the running workload started
     * @return what a page and a read say of the change it has not got, null for none
     */
    public static @Nullable Said saidOf(int instanceId, @Nullable Instant started) {
        Owed owed = OWED.get(Key.of(instanceId));
        if (owed == null || startedSince(started, owed)) {
            return null;
        }
        return switch (owed.state()) {
            case WAITING, RUNNING -> Now.instant().isBefore(owed.since().plus(UNSAID)) ? null
                : new Said(HohenheimMicrocopy.APP_HEALTH.of("saved_change_under_way"), owed.refusal());
            case REFUSED -> new Said(HohenheimMicrocopy.APP_HEALTH.of("saved_change_refused"), owed.refusal());
            case DIFFERS -> new Said(HohenheimMicrocopy.APP_HEALTH.of("saved_change_differs"), null);
        };
    }

    /** The record is gone. */
    static void forget(int instanceId) {
        OWED.remove(Key.of(instanceId));
    }
}
