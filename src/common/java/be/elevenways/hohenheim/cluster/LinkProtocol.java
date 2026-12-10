package be.elevenways.hohenheim.cluster;

import java.util.LinkedHashMap;
import java.util.Map;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The one number two linked Hohenheims compare before they work together: whatever their builds, they do as long as
 * they speak the same link protocol.
 *
 * AIDEV-NOTE: raised ONLY when a shape that crosses the link changes so that the other side would MISREAD it; a thing
 * the other side does not know yet is refused by it per call and needs no raise. LinkedServersJourneyTest's
 * theLinkProtocolNumberIsBoundToTheShapesThatCrossTheLink (browserTest, link-protocol.pin) binds the number to every
 * shape that crosses: changing one fails the build until its author
 * states which of the two it is.
 * AIDEV-NOTE: the builds before this number existed send none; they speak {@link #FIRST}, so a silent number is read
 * as that one, never as "unknown".
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LinkProtocol {

    /** The protocol of every build that sends no number: the builds linked on 2026-12-10. */
    public static final int FIRST = 1;

    /**
     * The protocol this build speaks.
     *
     * Version 1: the protocol of the builds linked on 2026-12-10, which compared builds and sent no number.
     */
    public static final int VERSION = 1;

    /** The key of the number in a join's body, a join's answer and a status answer. */
    public static final String KEY = "protocol";

    /**
     * The request header every other link call carries the number in.
     *
     * AIDEV-NOTE: never of the X-Hohenheim- family, which a server's own proxy takes off every request it passes
     * (OwnRequestHeaders): the called panel would then read every call as {@link #FIRST}.
     */
    public static final String HEADER = "Hohenheim-Link-Protocol";

    /** The refusal a called side answers (409) to a call in another protocol, its own number beside it. */
    public static final String REFUSAL = "other_protocol";

    /** @return the body a called side answers (409) to a call in another protocol: the refusal and its own number */
    public static @NonNull Map<String, Object> refusalBody() {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("refusal", REFUSAL);
        answer.put(KEY, VERSION);
        return answer;
    }

    private LinkProtocol() {
    }

    /** @return the protocol a body or header says it speaks: {@link #FIRST} when silent, null when unreadable */
    public static @Nullable Integer said(@Nullable Object said) {
        if (said == null) {
            return FIRST;
        }
        if (said instanceof Number number && number.doubleValue() == number.intValue() && number.intValue() >= FIRST) {
            return number.intValue();
        }
        if (said instanceof String text) {
            try {
                int parsed = Integer.parseInt(text.trim());
                return parsed >= FIRST ? parsed : null;
            } catch (NumberFormatException unreadable) {
                return null;
            }
        }
        return null;
    }

    /**
     * @param said what the other server says it speaks, as {@link #said} reads it
     * @return how the other server's protocol stands to this build's: null when they are the same, {@link
     *         LinkFailure#BAD_ANSWER} when it is unreadable
     */
    public static @Nullable LinkFailure compared(@Nullable Object said) {
        Integer theirs = said(said);
        if (theirs == null) {
            return LinkFailure.BAD_ANSWER;
        }
        return theirs == VERSION ? null : theirs < VERSION ? LinkFailure.OLDER_PROTOCOL : LinkFailure.NEWER_PROTOCOL;
    }

    /** @return the header value this build sends */
    public static @NonNull String header() {
        return String.valueOf(VERSION);
    }
}
