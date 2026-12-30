package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.security.AddressUse;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.setting.SettingDefinition;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * How long an automatic ban lasts: one ladder of four steps, entered by who may be behind the address and climbed one
 * step each time it is banned again within {@link #REMEMBERED}. How often it was banned counts by itself too, so one
 * with many bans from before the ladder stands at the top. That top is a year, never for good: an address gets other
 * owners.
 *
 * AIDEV-NOTE: a ban stores its STEP (BanModel.STEP), never derives it from its length: the lengths are settings, and an
 * operator changing one would otherwise move every address up or down.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class BanLadder {

    /** Who may be behind what an address did. */
    public enum Suspect {

        /** Only a program does this. */
        PROGRAM("program", 2),

        /** A person could have done this; what nobody judged is here too. */
        PERHAPS_A_PERSON("person", 0);

        private final String token;
        private final int firstStep;

        Suspect(String token, int firstStep) {
            this.token = token;
            this.firstStep = firstStep;
        }

        /** @return the word a ban stores ({@code BanModel.SUSPECT}) */
        @NonNull String token() {
            return this.token;
        }

        /** @return the suspect a ban stored, a person for a ban from before it was stored */
        static @NonNull Suspect ofBan(@Nullable String token) {
            return PROGRAM.token.equals(token) ? PROGRAM : PERHAPS_A_PERSON;
        }
    }

    /**
     * What an automatic ban is.
     *
     * @param scope  what it refuses
     * @param length how long it lasts from its making
     */
    record Sentence(@NonNull BanScope scope, @NonNull Duration length) {
    }

    /**
     * THE decision how wide and how long an automatic ban is, over what this server saw and over what others reported
     * alike: everything over what only a program does, else the place it was seen at alone. An address many people come
     * through is never refused more than that place, for an hour and a day when it comes back, whoever did it.
     *
     * AIDEV-NOTE: every such ban is written from this answer and stores what it was given ({@code BanModel.SUSPECT},
     * {@code SEEN_AT}, {@code STEP}), so whatever is learned of an address later is one more fact here and the bans in
     * force follow through {@link BanService#judgeAgain}.
     *
     * @param use     who comes through the address, null where that is not known
     * @param seenAt  where what earned it was seen
     * @param step    its step on the ladder
     */
    static @NonNull Sentence sentenceOf(@Nullable AddressUse use, @NonNull Suspect suspect, @NonNull BanScope seenAt,
                                        int step) {
        if (isShared(use)) {
            return new Sentence(seenAt, lengthOf(Suspect.PERHAPS_A_PERSON, Math.min(step, DAY)));
        }
        return new Sentence(switch (suspect) {
            case PROGRAM -> BanScope.EVERYTHING;
            case PERHAPS_A_PERSON -> seenAt;
        }, lengthOf(suspect, step));
    }

    static boolean isShared(@Nullable AddressUse use) {
        return use != null && use.shared();
    }

    /** @return the step of a ban of an address many people come through: a program's too starts at the lowest */
    static int sharedStep(boolean cameBack) {
        return cameBack ? DAY : 0;
    }

    /** How long a ban that ended still counts as an earlier one. */
    static final Duration REMEMBERED = Duration.ofDays(365);

    /** The first step, where a pause always is: it says nothing of who comes back. */
    static final int PAUSE = 0;

    /** @return whether a pause over something seen at a moment ended by now */
    static boolean isPauseOver(@NonNull Instant seen) {
        return !seen.plus(settingOf(PAUSE)).isAfter(Now.instant());
    }

    /** The second step: a day, for whoever came back and may still be a person. */
    private static final int DAY = 1;

    private static final int TOP = 3;

    private BanLadder() {
    }

    /**
     * @param highest the highest step of the earlier bans that still count, -1 for none
     * @param count   how many of them there are: a ban is never on a lower step than so many climbed from the lowest
     * @return the step of a ban made now
     */
    static int stepOf(@NonNull Suspect suspect, int highest, int count) {
        return Math.min(TOP, Math.max(suspect.firstStep, Math.max(highest + 1, count)));
    }

    /** @return the step of a ban over other servers' evidence, which never climbs */
    static int reportedStep(@NonNull Suspect suspect) {
        return Math.max(DAY, suspect.firstStep);
    }

    /**
     * How long a ban on a step lasts: the first length as its setting says, and past it never shorter than a step
     * climbed before, whatever the settings say.
     */
    private static @NonNull Duration lengthOf(@NonNull Suspect suspect, int step) {
        Duration longest = settingOf(step);
        for (int passed = suspect.firstStep; passed < step; passed++) {
            Duration length = settingOf(passed);
            longest = length.compareTo(longest) > 0 ? length : longest;
        }
        return longest;
    }

    private static @NonNull Duration settingOf(int step) {
        return List.of(Duration.ofHours(atLeastOne(HohenheimSettings.Security.AUTO_BAN_PERSON_HOURS)),
            Duration.ofDays(1),
            Duration.ofHours(atLeastOne(HohenheimSettings.Security.AUTO_BAN_TTL_HOURS)),
            Duration.ofDays(atLeastOne(HohenheimSettings.Security.AUTO_BAN_REPEAT_DAYS))).get(step);
    }

    private static long atLeastOne(@NonNull SettingDefinition<Integer> setting) {
        return Math.max(1, Zenit.SETTINGS_VALUES.getValue(setting));
    }
}
