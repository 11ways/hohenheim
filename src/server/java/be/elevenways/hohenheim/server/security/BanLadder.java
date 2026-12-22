package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.setting.SettingDefinition;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;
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
        PROGRAM(2),

        /** A person could have done this; what nobody judged is here too. */
        PERHAPS_A_PERSON(0);

        private final int firstStep;

        Suspect(int firstStep) {
            this.firstStep = firstStep;
        }
    }

    /** How long a ban that ended still counts as an earlier one. */
    static final Duration REMEMBERED = Duration.ofDays(365);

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
    static @NonNull Duration lengthOf(@NonNull Suspect suspect, int step) {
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
