package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SpamserviceUse;
import be.elevenways.hohenheim.server.spamservice.SpamserviceApp;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.hohenheim.server.spamservice.SpamserviceUses;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The words of the spam service's answers and of its one statement while it does not answer, as the screen, the
 * tools and every spam page say them (board FO138 frames 1c and 2b).
 *
 * AIDEV-NOTE: the spam service is named as the board names it: its own app as "the app spam-service", one at an
 * address by the address's host; a reason is one of {@link SpamserviceConnection.Unanswered}'s, never what an
 * exchange threw.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class SpamservicePartWords {

    /** Below this an elapsed time says no "ago": the duration wording has no "just now". */
    private static final Duration SAID_AGO_FROM = Duration.ofMinutes(1);

    private SpamservicePartWords() {
    }

    /**
     * @param shownAs the address's host it asked
     * @param appName its own app's name, which the words name instead of an address; null for one at an address
     * @return one of the four answers
     */
    public static @NonNull Microcopy answer(SpamserviceConnection.@NonNull Answer answer, @NonNull String shownAs,
                                           @Nullable String appName) {
        Microcopy who = appName != null ? HohenheimMicrocopy.SPAMSERVICE.of("who_app").withArg("app", appName)
            : Microcopy.literal(shownAs);
        return switch (answer.kind()) {
            case ACCEPTS -> HohenheimMicrocopy.SPAMSERVICE.of("answer_accepts").withArg("who", who);
            case REFUSES_KEY -> HohenheimMicrocopy.SPAMSERVICE.of("answer_refuses_key").withArg("who", who);
            case NO_ANSWER -> HohenheimMicrocopy.SPAMSERVICE.of("answer_no_answer").withArg("who", who)
                .withArg("reason", reason(answer));
            case TOO_OLD -> HohenheimMicrocopy.SPAMSERVICE.of("answer_too_old").withArg("who", who)
                .withArg("speaks", answer.speaks() == null ? 0 : answer.speaks())
                .withArg("needs", SpamserviceConnection.NEEDED_MANAGEMENT_API);
        };
    }

    /**
     * @return why an answer was no usable one, in the closed set's words
     * @throws IllegalArgumentException for an answer that accepted the key, which has no reason
     */
    public static @NonNull Microcopy reason(SpamserviceConnection.@NonNull Answer answer) {
        return switch (answer.kind()) {
            case ACCEPTS -> throw new IllegalArgumentException("An answer that accepts the key has no reason");
            case REFUSES_KEY -> HohenheimMicrocopy.SPAMSERVICE.of("reason_refused_key");
            case TOO_OLD -> HohenheimMicrocopy.SPAMSERVICE.of("reason_too_old");
            case NO_ANSWER -> reason(answer.reason() != null ? answer.reason()
                : SpamserviceConnection.Unanswered.NOT_REACHED);
        };
    }

    /** @return why an exchange produced no answer, in its words */
    public static @NonNull Microcopy reason(SpamserviceConnection.@NonNull Unanswered why) {
        Microcopy words = HohenheimMicrocopy.SPAMSERVICE.of(why.key());
        return switch (why) {
            case NO_ANSWER_IN_TIME -> words.withArg("seconds", SpamserviceConnection.ANSWER_WITHIN.toSeconds());
            case CONNECTION_REFUSED, NOT_REACHED, ANSWERED_WITH_ERROR -> words;
        };
    }

    /**
     * @return what every spam page says while none is set ({@code not_set}) or the one set does not answer (the
     *         statement of frame 2b); null while it answers
     */
    public static @Nullable Microcopy unavailable() {
        return unavailable(SpamserviceConnection.get().snapshot());
    }

    /** @return {@link #unavailable()} of a snapshot taken already */
    public static @Nullable Microcopy unavailable(SpamserviceConnection.@NonNull Snapshot snapshot) {
        if (!snapshot.set()) {
            return HohenheimMicrocopy.SPAMSERVICE.of("not_set");
        }
        if (!snapshot.notAnswering()) {
            return null;
        }
        Microcopy who = who(snapshot, "who_app", "who_own");
        Long tried = snapshot.lastTriedAt();
        if (tried == null) {
            return HohenheimMicrocopy.SPAMSERVICE.of("not_answering_waiting")
                .withArg("who", who(snapshot, "who_app_inline", "who_own_inline"));
        }
        Long last = snapshot.lastAnsweredAt();
        Microcopy answered;
        if (last == null) {
            answered = HohenheimMicrocopy.SPAMSERVICE.of("answered_never");
        } else {
            Duration ago = Duration.ofMillis(Math.max(0, Now.millis() - last));
            answered = ago.compareTo(SAID_AGO_FROM) < 0
                ? HohenheimMicrocopy.SPAMSERVICE.of("answered_last").withArg("last", Instant.ofEpochMilli(last))
                : HohenheimMicrocopy.SPAMSERVICE.of("answered_last_ago").withArg("last", Instant.ofEpochMilli(last))
                    .withArg("ago", ago);
        }
        SpamserviceConnection.Answer failure = snapshot.lastFailure();
        return HohenheimMicrocopy.SPAMSERVICE.of("not_answering_statement").withArg("who", who)
            .withArg("answered", answered)
            .withArg("tried", Instant.ofEpochMilli(tried))
            .withArg("reason", failure == null || failure.kind().usable()
                ? reason(SpamserviceConnection.Unanswered.NOT_REACHED) : reason(failure));
    }

    /** @return what a page says when the spam service did not answer its read, the reason in the closed set's words */
    public static @NonNull Microcopy readFailed(@NonNull Throwable failure) {
        return HohenheimMicrocopy.SPAMSERVICE.of("read_failed")
            .withArg("reason", reason(SpamserviceConnection.Unanswered.of(failure)));
    }

    /** @return the sentences said as one text, a space between each two */
    public static @NonNull Microcopy sentences(@NonNull List<Microcopy> sentences) {
        List<Microcopy> said = new ArrayList<>();
        for (Microcopy sentence : sentences) {
            if (!said.isEmpty()) {
                said.add(Microcopy.literal(" "));
            }
            said.add(sentence);
        }
        return Microcopy.concat(said);
    }

    /** @return when the key in use was last accepted, said after a refusal of it; null when it never was */
    public static @Nullable Microcopy lastAccepted(SpamserviceConnection.@NonNull Snapshot snapshot) {
        Long last = snapshot.lastAnsweredAt();
        return last == null ? null
            : HohenheimMicrocopy.SPAMSERVICE.of("last_accepted").withArg("at", Instant.ofEpochMilli(last));
    }

    /**
     * @param at when the spam service's own settings were read
     * @return the sentence under the heading of the spam service's own settings: where and when they were read
     */
    public static @NonNull Microcopy ownSettingsRead(@NonNull Instant at) {
        return HohenheimMicrocopy.SPAMSERVICE.of("own_settings_read")
            .withArg("who", who(SpamserviceConnection.get().snapshot(), "who_app_inline", "who_own_inline"))
            .withArg("at", at);
    }

    /**
     * @param appKey the key naming its own app, its {@code app} its name
     * @param ownKey the key naming its own spam service while it has no app
     * @return the spam service in use as the words name it: its own app, else the address's host
     */
    private static @NonNull Microcopy who(SpamserviceConnection.@NonNull Snapshot snapshot, @NonNull String appKey,
                                          @NonNull String ownKey) {
        if (snapshot.use() == SpamserviceUse.OWN) {
            Row app = SpamserviceApp.appOf(snapshot.instanceId());
            return app == null ? HohenheimMicrocopy.SPAMSERVICE.of(ownKey)
                : HohenheimMicrocopy.SPAMSERVICE.of(appKey).withArg("app", String.valueOf((Object) app.get(
                    InstanceModel.NAME)));
        }
        String host = SpamserviceUseOperations.hostOf(snapshot.address());
        return Microcopy.literal(host == null ? "" : host);
    }

    /**
     * The state a read of Settings, Abuse protection opens with (board FO138 frame 4): which spam service, when it last
     * answered, why not now, and the last time of each use Hohenheim learns one of.
     *
     * @return the lines in order; none set says so in one line
     */
    public static @NonNull List<Microcopy> reading(@NonNull AccessContext reader) {
        SpamserviceConnection.Snapshot snapshot = SpamserviceConnection.get().snapshot();
        SpamserviceUse use = snapshot.use();
        if (use == null) {
            return List.of(HohenheimMicrocopy.SPAMSERVICE.of("not_set"));
        }
        List<Microcopy> lines = new ArrayList<>();
        lines.add(switch (use) {
            case OWN -> {
                Row app = SpamserviceApp.appOf(snapshot.instanceId());
                yield app == null ? HohenheimMicrocopy.SPAMSERVICE.of("reading_own_waiting")
                    : HohenheimMicrocopy.SPAMSERVICE.of(SpamserviceApp.running(app) ? "reading_own_running"
                        : "reading_own_stopped").withArg("app", SpamserviceUseOperations.appLabel(app, reader));
            }
            case ADDRESS -> HohenheimMicrocopy.SPAMSERVICE.of("reading_address").withArg("host",
                Objects.requireNonNullElse(SpamserviceUseOperations.hostOf(snapshot.address()), ""));
        });
        Long last = snapshot.lastAnsweredAt();
        lines.add(last == null ? HohenheimMicrocopy.SPAMSERVICE.of("reading_never_answered")
            : HohenheimMicrocopy.SPAMSERVICE.of("reading_last_answered").withArg("at", Instant.ofEpochMilli(last)));
        Microcopy statement = unavailable(snapshot);
        if (statement != null) {
            lines.add(statement);
        }
        for (SpamserviceUses used : SpamserviceUses.values()) {
            Long at = snapshot.lastUses().get(used);
            lines.add(at == null ? HohenheimMicrocopy.SPAMSERVICE.of("reading_use").withArg("use", used.label())
                : HohenheimMicrocopy.SPAMSERVICE.of("reading_use_last").withArg("use", used.label())
                    .withArg("at", Instant.ofEpochMilli(at)));
        }
        return lines;
    }
}
