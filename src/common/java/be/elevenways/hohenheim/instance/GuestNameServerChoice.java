package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.text.Texts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/**
 * Which name server an imported machine is given before its first start (board FO162 screen 5): the one vocabulary of
 * its {@code name_server} setting, which the import's write (GuestNameServers) resolves to an address.
 *
 * AIDEV-NOTE: an unknown or missing token reads as {@link #LEAVE} ({@link #of}): an import changes nothing in the guest
 * unless its operator chose so.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum GuestNameServerChoice {

    /** The server itself, at its address on its local network, which answers names there once switched on. */
    SERVER("server"),

    /** The local network's way out, the router. */
    ROUTER("router"),

    /** The guest keeps the name server its own files name. */
    LEAVE("leave");

    /** The settings key an imported machine's kind declares this vocabulary under. */
    public static final String SETTING = "name_server";

    private final @NonNull String token;

    GuestNameServerChoice(@NonNull String token) {
        this.token = token;
    }

    /** @return the stored settings token */
    public @NonNull String token() {
        return this.token;
    }

    /** @return whether the import writes anything into the guest for it */
    public boolean writes() {
        return switch (this) {
            case SERVER, ROUTER -> true;
            case LEAVE -> false;
        };
    }

    /** @return the choice in a few words, its card's title */
    public @NonNull Microcopy label() {
        return switch (this) {
            case SERVER -> HohenheimMicrocopy.INSTANCE.of("name_server_choice_server");
            case ROUTER -> HohenheimMicrocopy.INSTANCE.of("name_server_choice_router");
            case LEAVE -> HohenheimMicrocopy.INSTANCE.of("name_server_choice_leave");
        };
    }

    /** @return what the choice means for the guest, its card's line */
    public @NonNull Microcopy description() {
        return switch (this) {
            case SERVER -> HohenheimMicrocopy.INSTANCE.of("name_server_choice_server_detail");
            case ROUTER -> HohenheimMicrocopy.INSTANCE.of("name_server_choice_router_detail");
            case LEAVE -> HohenheimMicrocopy.INSTANCE.of("name_server_choice_leave_detail");
        };
    }

    /** @return the member a settings map stores as {@code token}; LEAVE for a missing or unknown one */
    public static @NonNull GuestNameServerChoice fromToken(@Nullable Object token) {
        GuestNameServerChoice known = StoredEnum.fromStored(values(), choice -> choice.token, Texts.stringOrNull(token),
            "guest name server choice", "a guest's settings");
        return known != null ? known : LEAVE;
    }

    /** @return the choice a machine's settings declare under {@link #SETTING} */
    public static @NonNull GuestNameServerChoice of(@NonNull Map<String, ?> settings) {
        return fromToken(settings.get(SETTING));
    }

    /** @return the settings field over this vocabulary, LEAVE by default, drawn as one card per choice */
    public static @NonNull EnumField field() {
        EnumField.Builder builder = EnumField.builder(SETTING);
        for (GuestNameServerChoice choice : values()) {
            builder.value(choice.token, value -> value.label(choice.label()).describe(choice.description()));
        }
        return builder.defaultValue(LEAVE.token).keepsAValue().presentation(Select.Presentation.CARDS)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(SETTING))
            .help(HohenheimMicrocopy.HELP.of(SETTING)).build();
    }
}
