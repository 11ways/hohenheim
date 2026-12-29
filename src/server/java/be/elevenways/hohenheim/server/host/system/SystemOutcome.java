package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What came of an install, a repair or a night of a server's own updates.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum SystemOutcome {

    /** It runs, or its end was not read yet. */
    RUNNING("running", null, false),
    /** Everything it took is in and the package database is whole. */
    OK("ok", "ok", false),
    /** Some went in, some failed, or a service did not start again; the package database is whole. */
    PART("part", "part", true),
    /** Every asked package was left out, each with its reason. */
    NOTHING("nothing", "nothing", false),
    /** No room; nothing was installed. */
    FULL("full", "full", true),
    /** The package database is not whole, and mending did not help. */
    BROKEN("broken", "broken", true),
    FAILED("failed", "failed", true),
    /** Another program kept the package database locked to the end of the wait. */
    LOCKED("locked", "locked", true),
    /** Another install of a Hohenheim's kept working to the end of the wait. */
    BUSY("busy", "busy", true),
    /** It stopped in the middle without saying its end: how much went in is not known from it. */
    INTERRUPTED("interrupted", null, true),
    /** The server never got to start it. */
    NOT_STARTED("not-started", null, true),
    /** The night passed without an install, the reason beside it. */
    SKIPPED("skipped", null, false),
    /** An end this Hohenheim does not know. */
    UNKNOWN("unknown", null, true);

    private final String key;
    private final @Nullable String said;
    private final boolean trouble;

    SystemOutcome(@NonNull String key, @Nullable String said, boolean trouble) {
        this.key = key;
        this.said = said;
        this.trouble = trouble;
    }

    public @NonNull String key() {
        return this.key;
    }

    /** @return whether somebody has to look at it */
    public boolean trouble() {
        return this.trouble;
    }

    public @NonNull Microcopy words() {
        return HohenheimMicrocopy.SYSTEM_UPDATES.of("outcome_" + this.key.replace('-', '_'));
    }

    /** @return the outcome a stored key names, {@link #UNKNOWN} for one this build does not know */
    public static @NonNull SystemOutcome ofKey(@Nullable String key) {
        SystemOutcome outcome = StoredEnum.fromStored(values(), SystemOutcome::key, key, "system update outcome",
            "a system update");
        return outcome == null ? UNKNOWN : outcome;
    }

    /** @return the outcome the helper's "end" names by its first word */
    static @NonNull SystemOutcome ofEnd(@NonNull String word) {
        SystemOutcome outcome = BlastCollection.first(values(), each -> word.equals(each.said));
        return outcome == null ? UNKNOWN : outcome;
    }
}
