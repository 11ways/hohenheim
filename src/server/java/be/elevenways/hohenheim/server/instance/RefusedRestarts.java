package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * When the next automatic start of an app whose restart was refused is due: at the first sweep after the refusal, then
 * spaced by {@link #BACKOFF} for as long as it is refused.
 *
 * AIDEV-NOTE: in memory on purpose. The durable half is the record's own stoppage
 * (InstanceOperationGuard.restartRefused and its moment, which a retry keeps); a Hohenheim that starts tries each
 * once at its first sweep, which is what an update
 * that repaired the refusal's cause wants. There is no last attempt: an app that went down by itself and stays wanted
 * is wanted an hour later too, and a try starts the container it has.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class RefusedRestarts {

    /** The wait after each refused retry. */
    static final Backoff BACKOFF = Backoff.exponential(Duration.ofMinutes(2), 2, Duration.ofHours(1));

    private static final Map<String, Refused> REFUSED = new ConcurrentHashMap<>();

    /** The retries of one stoppage; one of another moment starts over. */
    private record Refused(@Nullable Instant stoppedAt, Backoff.@NonNull Attempts attempts, @NonNull Instant nextAt) {
    }

    private RefusedRestarts() {
    }

    /** @return whether the record's refused restart may be tried again now */
    static boolean due(@NonNull Row app) {
        Refused refused = REFUSED.get(key(app.get(InstanceModel.ID)));
        return refused == null || !Objects.equals(refused.stoppedAt(), app.get(InstanceModel.STOPPAGE_AT))
            || !Now.instant().isBefore(refused.nextAt());
    }

    /** Counts a retry that was refused. */
    static void refusedAgain(@NonNull Row app) {
        Instant stoppedAt = app.get(InstanceModel.STOPPAGE_AT);
        REFUSED.compute(key(app.get(InstanceModel.ID)), (key, before) -> {
            Backoff.Attempts attempts = before != null && Objects.equals(before.stoppedAt(), stoppedAt)
                ? before.attempts() : BACKOFF.attempts();
            return new Refused(stoppedAt, attempts, Now.instant().plus(attempts.next(null)));
        });
    }

    /** The app came back, or is gone. */
    static void forget(int instanceId) {
        REFUSED.remove(key(instanceId));
    }

    private static @NonNull String key(int instanceId) {
        return ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId);
    }
}
