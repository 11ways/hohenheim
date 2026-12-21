package be.elevenways.hohenheim.server.instance;

import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.testsupport.time.Poll;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * An app's turn to come back, taken on a runner of its own as a server's start order takes it on its lane's, so a
 * test can stop that runner in the middle of it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AppTurns {

    private AppTurns() {
    }

    /**
     * Takes the turn while this process stops: once the turn reaches the app's start, its runner's stop begins, and
     * the start goes on when the turn's thread sees it.
     *
     * @param duringStart runs a body inside the app's next start, on the turn's thread
     * @param scope       runs a body in the test's datasource
     */
    public static void takeWhileStopping(@NonNull InstanceStatusReconciler reconciler, int instanceId,
                                         @NonNull Consumer<Runnable> duringStart, @NonNull Consumer<Runnable> scope) {
        JobRunner lane = JobRunner.create("app-turn-test");
        CompletableFuture<Void> started = new CompletableFuture<>();
        CompletableFuture<Void> ended = new CompletableFuture<>();
        duringStart.accept(() -> {
            started.complete(null);
            Poll.until("the lane's stop began", Duration.ofSeconds(10), JobRunner::currentThreadStopping);
        });
        lane.startBlockingThread(() -> {
            try {
                scope.accept(() -> reconciler.takeTurn(instanceId, null));
                ended.complete(null);
            } catch (Throwable failed) {
                started.completeExceptionally(failed);
                ended.completeExceptionally(failed);
            }
        });
        started.orTimeout(15, TimeUnit.SECONDS).join();
        lane.stop(JobRunnerGroup.StopMode.DRAIN, 15_000);
        ended.orTimeout(15, TimeUnit.SECONDS).join();
    }
}
