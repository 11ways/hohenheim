package be.elevenways.hohenheim.server;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The controller's boot and shutdown steps are independent: one that throws is logged and the next
 * still runs.
 *
 * AIDEV-NOTE: the steps used to share one lambda, so a throwing proxy stop skipped the
 * Spamservice process-group cleanup (a setsid child that outlives the JVM outside systemd)
 * and the host lease hand-back. ServerMain's stop tears down process-wide singletons, so
 * the declared order and the step runner are what this drives; ShutdownOrderJourneyTest
 * runs the real one.
 */
class ShutdownStepTest {

    @Test
    void aThrowingStepNeverStrandsTheStepsAfterIt() {
        List<String> ran = new ArrayList<>();

        // 1. A step that throws a RuntimeException is contained.
        Throwable escaped = catchThrowable(() -> HostStep.always("failing",
            () -> {
                ran.add("failing");
                throw new IllegalStateException("listener already gone");
            }).stop());
        assertThat(escaped).as("step 1: the failure did not escape the step").isNull();

        // 2. So is an Error, the shape a wedged native resource tends to throw.
        Throwable error = catchThrowable(() -> HostStep.always("erroring",
            () -> {
                ran.add("erroring");
                throw new LinkageError("native half unloaded");
            }).stop());
        assertThat(error).as("step 2: an Error did not escape either").isNull();

        // 3. And the step after both still runs.
        HostStep.always("after", () -> ran.add("after")).stop();
        assertThat(ran).as("step 3: every step ran, in order")
            .containsExactly("failing", "erroring", "after");

        // 4. (S2) A boot step that throws is contained the same way, so the boot thread goes on to the next step and
        //    never ends with an uncaught throw: a step still holding the step lock when the stop ended the runtime
        //    pools submits to a stopped pool, which throws (ServerMain.BOOT_RECOVERY's note).
        Throwable booted = catchThrowable(() -> HostStep.always("submits to a stopped pool", () -> {
            ran.add("submits to a stopped pool");
            throw new IllegalStateException("JobRunner group 'runtime' is stopped: takes no new work");
        }).start());
        assertThat(booted).as("step 4: the boot step's failure did not escape it").isNull();
        HostStep.always("next boot step", () -> ran.add("next boot step")).start();
        assertThat(ran).as("step 4: and the boot step after it still started")
            .endsWith("submits to a stopped pool", "next boot step");
    }

    @Test
    void theDeclaredOrderIsThePinnedOrder() {
        // 1. Boot: the stop is registered first, so a stop during the boot waits for the step starting and no step
        //    starts after it (S1, Starfleet 2026-12-04); the recoveries are queued next, the ingress opens after them
        //    (the inside names on their own step, so a server keeping networks without the DNS role answers them,
        //    then the local networks' names where an operator switched them on, d65e87091), a master is told it is
        //    served again once its address and names are, and the first heartbeat (the helper's ask among it) is asked
        //    last, waiting for nothing (S2).
        assertThat(ServerMain.bootSteps()).extracting(HostStep::name)
            .as("step 1: the steps after the boot stages")
            .containsExactly("shutdown registration", "machine start", "docker probe", "stack recovery",
                "database adoption",
                "instance recovery", "move holds", "build recovery", "database dump recovery",
                "file backup recovery", "release recovery",
                "spamservice",
                "proxy listeners", "keys in kept logs", "dns", "inside names", "local network names", "master told",
                "sftp server",
                "first heartbeat");

        // 2. Stop: the ingress first, so no viewer subscribes to the stats streams after it; what it counted is written
        //    next (traffic totals, 4bc90ff59), then what it feeds, then the workers; an open maintenance window ends
        //    next (R18B N1), a measurement this process follows is stopped and recorded, and the host leases go
        //    last, while the datasource is still open.
        assertThat(ServerMain.stopSteps()).extracting(HostStep::name)
            .as("step 2: the steps of the stop")
            .containsExactly("proxy listeners", "dns listeners", "traffic totals", "instance stats streams",
                "secondary zone replication", "sftp server", "spamservice", "ssh auth watcher", "ssh recorder",
                "ban writer", "stack workers", "maintenance windows", "speed measurements", "host leases");
    }
}
