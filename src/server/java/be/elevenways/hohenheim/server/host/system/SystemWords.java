package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Set;

/**
 * The words of a server's updates that more than one screen and the assistant say.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SystemWords {

    /** Why the helper leaves a package out (updates_choose, updates_work). */
    private static final Set<String> LEFT = Set.of("kept", "held", "removes", "pulls-kept", "needs", "together",
        "fetch", "failed");

    /** Why a night passed without an install. */
    private static final Set<String> SKIPPED = Set.of("backup", "dump", "deploy", "silent");

    /** Why something came to nothing, where the helper or this Hohenheim says it by a word of its own. */
    private static final Set<String> REASONS = Set.of("unreachable", "broke-off", "no-answer", "not-read", "fetch",
        "install", "no-copy", "copy", "whole");

    private SystemWords() {
    }

    /** @return a reason in words: one of {@link #REASONS}, else what the machine printed */
    public static @NonNull Microcopy reason(@NonNull String reason) {
        return REASONS.contains(reason) ? SystemUpdates.words("why_" + reason.replace('-', '_'))
            : Microcopy.literal(reason);
    }

    /** @return why a package was left out or did not go in, one this build does not know in the machine's own words */
    public static @NonNull Microcopy left(SystemRehearsal.@NonNull Left left) {
        return SystemUpdates.words("left_" + (LEFT.contains(left.why()) ? left.why().replace('-', '_') : "other"))
            .withArg("package", left.name()).withArg("detail", left.detail());
    }

    /** @return what came of an install, with the reason its machine or this Hohenheim gave */
    public static @NonNull Microcopy ended(@NonNull SystemOutcome outcome, @Nullable String reason) {
        if (outcome == SystemOutcome.SKIPPED && reason != null && SKIPPED.contains(reason)) {
            return SystemUpdates.words("skipped_" + reason);
        }
        return reason == null || reason.isBlank() ? outcome.words()
            : SystemUpdates.words("ended_because").withArg("outcome", outcome.words())
                .withArg("reason", reason(reason));
    }

    /** @return a place too full for an install */
    public static @NonNull Microcopy room(SystemRehearsal.@NonNull Room room) {
        return HohenheimMicrocopy.SYSTEM_UPDATES.of("room").withArg("folder", room.folder())
            .withArg("needed", room.needed()).withArg("free", room.free());
    }
}
