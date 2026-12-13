package be.elevenways.hohenheim.server.database;

import be.elevenways.protoblast.testsupport.thread.Racers;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Holds the same engine claim as a logical password change while a rival request runs. */
public final class EngineContention {
    private EngineContention() {
    }

    @FunctionalInterface
    public interface Request {
        void run() throws Exception;
    }

    public static void whileHeld(int engineId, @NonNull Request request) throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Racers racers = Racers.named("shared database engine")) {
            Racers.Running<Object> holder = racers.start("password change", () -> DatabaseEngines.underLock(engineId,
                () -> {
                    held.countDown();
                    try {
                        assertThat(release.await(5, TimeUnit.SECONDS)).as("request did not queue").isTrue();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    return null;
                }));
            try {
                assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
                request.run();
            } finally {
                release.countDown();
            }
            assertThat(holder.await(Duration.ofSeconds(5)).failure()).isNull();
        }
    }
}
