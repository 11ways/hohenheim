package be.elevenways.hohenheim.spamservice;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.render.settings.SettingsPartForm;
import be.elevenways.zenit.cms.common.render.settings.SettingsPartState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * The spam service this Hohenheim uses, as Settings, Abuse protection draws it (board FO138 frames 1a to 1c): the one
 * choice, what belongs to it, Save, Test and Stop using it, and how it stands.
 *
 * @param chosen       the stored choice's token, "" for none
 * @param picked       the choice drawn picked: the stored one, or the one a refused Save was posted with
 * @param appName      its own app's name, null while it has none
 * @param appUrl       its own app's page, null while it has none
 * @param appLine      its own app's code and state ("AP41, running"), null while it has none
 * @param address      the address of one at an address: the stored one, or the one a refused Save was posted with;
 *                     "" for none
 * @param keyLine      when the key of one at an address was set, null while none is set
 * @param switchToOwn     what a Save of "run one on this Hohenheim" does to the other one, null when it is the stored one
 * @param switchToAddress what a Save of "use one at an address" does to the other one, null when it is the stored one
 * @param answered     the state line ("Last answered today at 09:41."), null while none is set
 * @param uses         what Hohenheim uses it for, each with its last time
 * @param lastTest     the last answer of a Test or a Save, null for none
 * @param lastTestGood whether that answer accepted the key
 * @param refusal      why the last Save was refused, null when it was not
 * @param saveForm     the form Save posts through, with the choice and the address and key
 * @param testForm     the form Test posts through
 * @param stopForm     the form Stop using it posts through
 * @param forms        every form above, drawn outside the settings page's save form
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@HawkeyeClass
public record SpamserviceChoiceState(@NonNull String chosen, @NonNull String picked, @Nullable String appName,
                                     @Nullable String appUrl,
                                     @Nullable Microcopy appLine, @NonNull String address,
                                     @Nullable Microcopy keyLine, @Nullable Microcopy switchToOwn,
                                     @Nullable Microcopy switchToAddress,
                                     @Nullable Microcopy answered, @NonNull List<UseLine> uses,
                                     @Nullable Microcopy lastTest, boolean lastTestGood, @Nullable Microcopy refusal,
                                     @NonNull String saveForm, @NonNull String testForm, @NonNull String stopForm,
                                     @NonNull List<SettingsPartForm> forms) implements SettingsPartState {

    public SpamserviceChoiceState {
        Objects.requireNonNull(chosen, "chosen cannot be null");
        Objects.requireNonNull(picked, "picked cannot be null");
        Objects.requireNonNull(address, "address cannot be null");
        uses = List.copyOf(uses);
        forms = List.copyOf(forms);
    }

    @Override
    public @NonNull Identifier templateId() {
        return HohenheimTemplateIds.SPAMSERVICE_CHOICE;
    }

    /**
     * One use Hohenheim makes of its spam service.
     *
     * AIDEV-NOTE: alwaysBundle, as the lines reach the browser only inside the part's state, which server code builds;
     * no browser code names this type, so its reviver would otherwise never be linked into the bundle.
     *
     * @param label the use's name
     * @param hint  what it is
     * @param last  when it last answered that use, null for never since this Hohenheim started or an untimed use
     * @param timed whether Hohenheim learns that time at all; an untimed use draws no time and no "never"
     */
    @HawkeyeClass(alwaysBundle = true)
    public record UseLine(@NonNull Microcopy label, @NonNull Microcopy hint, @Nullable Microcopy last, boolean timed) {
    }
}
