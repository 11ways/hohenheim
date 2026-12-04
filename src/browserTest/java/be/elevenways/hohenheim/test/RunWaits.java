package be.elevenways.hohenheim.test;

import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.operation.OperationResult;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A background operation's run, read from its answer and awaited to its end.
 *
 * AIDEV-NOTE: a helper another test class calls lives on a class like this one, never on a test class: protoblast's
 * ClasspathReload refuses to reload an edited test class that another class file names.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class RunWaits {

    private RunWaits() {
    }

    /** @return the run a background answer names */
    public static long runOf(OperationResult<?> answer) {
        Long run = answer.run();
        assertThat(run).as("a background answer names its run").isNotNull();
        return run;
    }

    /** Polls until the run has ended, failing after twenty seconds. */
    public static OperationRun ended(long runId, AccessContext viewer, String step) {
        return ended(runId, viewer, step, Duration.ofSeconds(20));
    }

    /** Polls until the run has ended, failing after {@code budget}: a live daemon's work takes longer than a fake's. */
    public static OperationRun ended(long runId, AccessContext viewer, String step, Duration budget) {
        return Poll.value(step + ": run " + runId + " ends", budget, Duration.ofMillis(50), () -> {
            OperationRun run = OperationRuns.of(runId, viewer);
            return run != null && run.status() != OperationRunStatus.RUNNING ? run : null;
        });
    }
}
