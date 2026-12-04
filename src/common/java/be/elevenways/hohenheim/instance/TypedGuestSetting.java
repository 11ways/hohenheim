package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.zenit.common.orm.field.StringField;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The form field of a machine setting an operator types as free text and may leave empty, the same for every such
 * setting ({@link GuestMacAddress}, {@link GuestStoragePool}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class TypedGuestSetting {

    private TypedGuestSetting() {
    }

    /** @return the settings field of this key, empty by default, labelled and explained under the key itself */
    static @NonNull StringField field(@NonNull String setting) {
        return StringField.builder().name(setting)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(setting))
            .help(HohenheimMicrocopy.HELP.of(setting)).build();
    }
}
