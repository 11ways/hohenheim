package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.constateur.words.BenchWords;
import be.elevenways.constateur.Outcome;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.ui.BadgeVariant;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * How a measurement ended as Hohenheim saw it: the program's own outcomes, and what only Hohenheim can say.
 *
 * AIDEV-NOTE: the program's four outcomes of a run carry their {@link Outcome} (its two of a sending never end a
 * Hohenheim run) and take its key, so they never spell it again; {@link #of} maps back exhaustively. A run is
 * RUNNING while its program, proven by its result path, lives on the
 * machine; it ends as what Hohenheim saw it end as, and everything else, Hohenheim's own failure included, is
 * {@link #OUTCOME_UNKNOWN}, never "failed" and never "measured".
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum SpeedOutcome {

    RUNNING("running", BadgeVariant.SECONDARY),
    MEASURED(Outcome.MEASURED, BadgeVariant.SUCCESS),
    MEASURED_IN_PART(Outcome.MEASURED_IN_PART, BadgeVariant.WARNING),
    STOPPED(Outcome.STOPPED, BadgeVariant.OUTLINE),
    COULD_NOT_RUN(Outcome.COULD_NOT_RUN, BadgeVariant.DESTRUCTIVE),
    /** This attempt did not start: the machine did not answer, the program could not be unpacked or is missing. */
    NOT_STARTED("not-started", BadgeVariant.DESTRUCTIVE),
    /** A fact about the machine keeps the program from running there: another system, no shell. */
    CANNOT_MEASURE("cannot-measure", BadgeVariant.DESTRUCTIVE),
    OUTCOME_UNKNOWN("outcome-unknown", BadgeVariant.OUTLINE),
    /** A weekly run not started, with why. */
    SKIPPED("skipped", BadgeVariant.OUTLINE);

    private final String key;
    private final @Nullable Outcome program;
    private final BadgeVariant variant;

    SpeedOutcome(@NonNull String key, @NonNull BadgeVariant variant) {
        this.key = key;
        this.program = null;
        this.variant = variant;
    }

    SpeedOutcome(@NonNull Outcome program, @NonNull BadgeVariant variant) {
        this.key = program.key();
        this.program = program;
        this.variant = variant;
    }

    public @NonNull String key() {
        return this.key;
    }

    /** @return the badge variant the run list draws it with */
    public @NonNull BadgeVariant variant() {
        return this.variant;
    }

    /** @return whether a run that ended so may hold a result: the program said it measured something */
    public boolean measuredSomething() {
        return this.program != null && this.program.written();
    }

    public @NonNull Microcopy words() {
        return HohenheimMicrocopy.SPEED.of("speed_outcome_" + BenchWords.token(this.key));
    }

    /**
     * @return the outcome the program's own one is; a sending's (sent, not sent) is no measurement's ending, which
     *         Hohenheim's runs never ask for, so it reads as outcome unknown
     */
    public static @NonNull SpeedOutcome of(@NonNull Outcome program) {
        return switch (program) {
            case MEASURED -> MEASURED;
            case MEASURED_IN_PART -> MEASURED_IN_PART;
            case STOPPED -> STOPPED;
            case COULD_NOT_RUN -> COULD_NOT_RUN;
            case SENT, NOT_SENT -> OUTCOME_UNKNOWN;
        };
    }

    /** @return the outcome of a stored key; one this build does not know is outcome unknown, logged once */
    public static @NonNull SpeedOutcome ofKey(@Nullable String key) {
        SpeedOutcome known = StoredEnum.fromStored(values(), outcome -> outcome.key, key,
            "speed outcome", "a speed run");
        return known != null ? known : OUTCOME_UNKNOWN;
    }
}
