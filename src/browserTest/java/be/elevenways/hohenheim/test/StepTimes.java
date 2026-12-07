package be.elevenways.hohenheim.test;

import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;

/**
 * How long each numbered step of a journey took, printed as one line when the journey ends, so a slow run names the
 * step its time went to.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class StepTimes {

    private final String journey;
    private final Map<String, Long> took = new LinkedHashMap<>();
    private Now.Stopwatch watch = Now.stopwatch();
    private String current = "before";

    private StepTimes(@NonNull String journey) {
        this.journey = journey;
    }

    /** @return the times of a journey, its first step starting now */
    public static @NonNull StepTimes of(@NonNull String journey) {
        return new StepTimes(journey);
    }

    /** Ends the step running and starts the named one. */
    public void step(@NonNull String name) {
        this.took.merge(this.current, this.watch.realNanos() / 1_000_000L, Long::sum);
        this.current = name;
        this.watch = Now.stopwatch();
    }

    /** Ends the step running and prints every step's milliseconds on one {@code STEP TIMES} line. */
    public void print() {
        this.step("after");
        StringJoiner line = new StringJoiner(", ", "STEP TIMES " + this.journey + " (ms): ", "");
        this.took.forEach((step, ms) -> line.add(step + "=" + ms));
        System.out.println(line);
    }
}
