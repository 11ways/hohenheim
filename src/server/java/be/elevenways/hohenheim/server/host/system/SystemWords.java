package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    private static final Set<String> REASONS = Set.of("unreachable", SystemUpdates.NOT_OURS,
        "broke-off", "no-answer", "not-read", "fetch",
        "install", "no-copy", "copy", "whole");

    private static final Pattern KERNEL = Pattern.compile("^\\d+(\\.\\d+)+(-\\d+)?(?![\\w.])");

    /** A package named on a line of dpkg's audit or of apt's check: " libc6:amd64   GNU C Library". */
    private static final Pattern NAMED = Pattern.compile("^\\s+([a-z0-9][a-z0-9+.-]+)(?::[a-z0-9]+)?(?:\\s.*)?$");

    /** What both say of an install that stopped halfway, which finishing it mends. */
    private static final Pattern HALFWAY = Pattern.compile("only half (configured|installed)|unpacked but not yet"
        + "|have been triggered|processing of triggers|dpkg was interrupted");

    /** How many packages a sentence names before it counts the others. */
    private static final int NAMES = 4;

    private SystemWords() {
    }

    /** @return whether a server is not read for its account running no helper there, which is no fault of it */
    public static boolean notOurs(@Nullable String trouble) {
        return SystemUpdates.NOT_OURS.equals(trouble);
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

    /** @return a kernel by its number alone: "6.12.122" of 6.12.122+deb13-amd64, "6.1.0-28" of 6.1.0-28-amd64 */
    public static @NonNull String kernel(@NonNull String release) {
        Matcher number = KERNEL.matcher(release);
        return number.find() ? number.group() : release;
    }

    /** @return whether all that is wrong with a package system is an install that stopped halfway */
    public static boolean interrupted(@NonNull List<String> broken) {
        return broken.stream().anyMatch(line -> HALFWAY.matcher(line).find())
            && broken.stream().noneMatch(line -> line.contains("in a mess") || line.contains("parsing file"));
    }

    /** @return the packages its machine names, and what stands wrong with them; its own words where it names none */
    public static @NonNull Microcopy broken(@NonNull List<String> broken) {
        List<String> names = broken.stream().map(NAMED::matcher).filter(Matcher::matches).map(line -> line.group(1))
            .distinct().toList();
        boolean halfway = interrupted(broken);
        if (names.isEmpty()) {
            return halfway ? SystemUpdates.words("broken_halfway")
                : SystemUpdates.words("broken_said").withArg("said", broken.getFirst().strip());
        }
        Microcopy named = Microcopy.literal(String.join(", ", names.subList(0, Math.min(NAMES, names.size()))));
        return SystemUpdates.words(halfway ? "broken_halfway_named" : "broken_named").withArg("count", names.size())
            .withArg("packages", names.size() <= NAMES ? named : SystemUpdates.words("and_others")
                .withArg("packages", named).withArg("count", names.size() - NAMES));
    }

    /** @return a place too full for an install */
    public static @NonNull Microcopy room(SystemRehearsal.@NonNull Room room) {
        return HohenheimMicrocopy.SYSTEM_UPDATES.of("room").withArg("folder", room.folder())
            .withArg("needed", room.needed()).withArg("free", room.free());
    }
}
