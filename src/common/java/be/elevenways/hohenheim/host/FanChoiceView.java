package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * The one choice of an opened fan's row on a server's page (board FO187 screen 3): what the fan cools, the sentence of
 * each answer shown before it is saved, Save and Cancel.
 *
 * @param label   "What the fan on connector N cools"
 * @param picked  the answer standing when the row opens
 * @param options the picker's answers, value and label each
 * @param answers each answer's sentence and where saving it posts
 * @param forms   the start of the id of each answer's hidden form, its token ending it
 * @param cancel  where Cancel goes: the page with no row open
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record FanChoiceView(String label, String picked, List<Map<String, Object>> options, List<Answer> answers,
                            String forms, String cancel) {

    /**
     * One answer of the choice.
     *
     * @param token    the answer as server_set takes it
     * @param sentence what the fan does with it
     * @param press    where saving it posts: server_set over this fan alone
     * @param refused  why server_set refuses this answer now, in its own words; null where it would not
     */
    @HawkeyeClass
    public record Answer(String token, String sentence, String press, @Nullable String refused) {
    }
}
