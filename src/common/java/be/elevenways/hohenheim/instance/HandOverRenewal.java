package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.orm.field.StorageKeyed;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * What an app a certificate is handed to gets when Hohenheim renews that certificate, after its files are written
 * again.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum HandOverRenewal implements StorageKeyed {

    /** The app starts again and reads the new files as it starts. */
    RESTART("restart"),

    /** The app's own program gets a hang-up signal and reads its files again (an app that does). */
    SIGNAL("signal"),

    /** Nothing: the app watches its files itself. */
    NOTHING("nothing");

    private final @NonNull String key;

    HandOverRenewal(@NonNull String key) {
        this.key = key;
    }

    @Override
    public @NonNull String storageKey() {
        return this.key;
    }

    /** @return the choice's words, as the dialog's card and every read say it */
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.APP_NETWORK.of("certificate_renewal_" + this.key);
    }

    /** @return what happens after a renewal, said as the end of the hand-over's line */
    public @NonNull Microcopy sentence() {
        return HohenheimMicrocopy.APP_NETWORK.of("certificate_renewal_said_" + this.key);
    }

    /** @return the hand-over dialog's sentence of what the app gets, ending in what this choice does at a renewal */
    public @NonNull Microcopy summary(@NonNull String app, @NonNull String name, @NonNull String folder) {
        return HohenheimMicrocopy.APP_NETWORK.of("certificate_hand_over_summary_" + this.key)
            .withArg("app", app).withArg("name", name).withArg("folder", folder);
    }

    /** @return the choice stored under {@code key}, or null for none */
    public static @Nullable HandOverRenewal of(@Nullable String key) {
        return StorageKeyed.findOrNull(Arrays.asList(values()), key);
    }

    /** @return every choice as a card, each with what it is for */
    public static @NonNull List<FieldOption<String>> options() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (HandOverRenewal each : values()) {
            options.add(FieldOption.of(each.key, each.label())
                .withDescription(HohenheimMicrocopy.APP_NETWORK.of("certificate_renewal_" + each.key + "_lead")));
        }
        return options;
    }
}
