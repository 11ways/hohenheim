package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import java.util.Locale;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * THE reasons an ask got no answer, each with its long words (the alert's text), its short words (a list's "Answers
 * in" cell) and the status it is counted under in the asks store.
 *
 * AIDEV-NOTE: a failure is counted as {@code 1RF}+1000: R the reason's digit, F the family's (0 for a kind asked over
 * no family), four digits no web status can be, so it lands in the asks store's OTHER class and reads back exactly.
 * Counts stored before 2026-12-05 hold the old {@code 5RF} (510 to 582, in the server error class), which overlapped
 * real web statuses 510 and 511: both still read back ({@link #ofStatus}) and both classes count as failed, which
 * holds no answer since a web answer is never counted at 500 or above ({@link #countedAnswer}). An error page or a
 * wrong status is counted as its reason, its status kept in the outage's detail.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum CheckFailure {

    /** The name does not resolve, or resolves to nothing over the family asked. */
    NO_NAME(1),

    /** The name resolves, but not to the server that serves it. */
    POINTS_ELSEWHERE(2),

    /** Nothing answered: no connection, a timeout, an answer that was no HTTP. */
    NO_ANSWER(3),

    /** The certificate served was refused: expired, or made for another name. */
    CERTIFICATE(4),

    /** An error page: a status of 500 or above where no status was asked for. */
    ERROR_STATUS(5),

    /** Another status than the one asked for. */
    WRONG_STATUS(6),

    /** The page answered without the word it must contain. */
    WORD_MISSING(7),

    /** A thing that reports in by itself stayed silent past its rhythm and grace. */
    NO_REPORT(8);

    /** The status a kind that answers no web status counts an answer under. */
    public static final int ANSWERED = 200;

    /**
     * @return the status an answer is counted under: its own, or {@link #ANSWERED} for an answer of 500 or above that
     *         was asked for (a page that must answer 503), so the server error class holds failures alone
     */
    public static int countedAnswer(int status) {
        return status < 500 ? status : ANSWERED;
    }

    private final int digit;

    CheckFailure(int digit) {
        this.digit = digit;
    }

    /** @return the token it is stored and sent by */
    public @NonNull String token() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    /** The first status of the engine's own failures; below it, every counted status is a web status. */
    public static final int FIRST_STATUS = 1000;

    /** The first status the failures were counted under before they moved past every web status (5RF). */
    private static final int LEGACY_FIRST = 500;

    /** @return the status this failure over {@code family} (null: none) is counted under */
    public int status(@Nullable CheckFamily family) {
        return FIRST_STATUS + this.digit * 10 + (family == null ? 0 : family.digit());
    }

    /**
     * @param detail the addresses a name pointed to, or the status answered
     * @param server the name of the server that serves it, for {@link #POINTS_ELSEWHERE}
     * @return why, worded as the end of the alert's sentence
     */
    public @NonNull Microcopy reason(@Nullable String detail, @Nullable String server) {
        Microcopy words = switch (this) {
            case NO_NAME -> HohenheimMicrocopy.OUTSIDE_CHECK.of("reason_no_name");
            case POINTS_ELSEWHERE -> HohenheimMicrocopy.OUTSIDE_CHECK.of("reason_points_elsewhere");
            case NO_ANSWER -> HohenheimMicrocopy.OUTSIDE_CHECK.of("reason_no_answer");
            case CERTIFICATE -> HohenheimMicrocopy.OUTSIDE_CHECK.of("reason_certificate");
            case ERROR_STATUS -> HohenheimMicrocopy.OUTSIDE_CHECK.of("reason_error_status");
            case WRONG_STATUS -> HohenheimMicrocopy.OUTSIDE_CHECK.of("reason_wrong_status");
            case WORD_MISSING -> HohenheimMicrocopy.OUTSIDE_CHECK.of("reason_word_missing");
            case NO_REPORT -> HohenheimMicrocopy.OUTSIDE_CHECK.of("reason_no_report");
        };
        return words.withArg("detail", detail == null ? "" : detail).withArg("server", server == null ? "" : server);
    }

    /** @return the short words of a list's cell, with the status answered where the reason is one */
    public @NonNull Microcopy shortWords(@Nullable String detail) {
        Microcopy words = switch (this) {
            case NO_NAME -> HohenheimMicrocopy.OUTSIDE_CHECK.of("short_no_name");
            case POINTS_ELSEWHERE -> HohenheimMicrocopy.OUTSIDE_CHECK.of("short_points_elsewhere");
            case NO_ANSWER -> HohenheimMicrocopy.OUTSIDE_CHECK.of("short_no_answer");
            case CERTIFICATE -> HohenheimMicrocopy.OUTSIDE_CHECK.of("short_certificate");
            case ERROR_STATUS, WRONG_STATUS -> HohenheimMicrocopy.OUTSIDE_CHECK.of("short_status");
            case WORD_MISSING -> HohenheimMicrocopy.OUTSIDE_CHECK.of("short_word_missing");
            case NO_REPORT -> HohenheimMicrocopy.OUTSIDE_CHECK.of("short_no_report");
        };
        return words.withArg("detail", detail == null ? "" : detail);
    }

    /** @return the failure a token names, null for none */
    public static @Nullable CheckFailure forToken(@Nullable String token) {
        for (CheckFailure failure : values()) {
            if (failure.token().equals(token)) {
                return failure;
            }
        }
        return null;
    }

    /** @return the failure a counted status stands for, its old 5RF count included; null for an answer's status */
    public static @Nullable CheckFailure ofStatus(int status) {
        int base = status >= FIRST_STATUS ? FIRST_STATUS : status >= LEGACY_FIRST ? LEGACY_FIRST : -1;
        if (base < 0) {
            return null;
        }
        for (CheckFailure failure : values()) {
            if ((status - base) / 10 == failure.digit) {
                return failure;
            }
        }
        return null;
    }
}
