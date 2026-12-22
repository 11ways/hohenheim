package be.elevenways.hohenheim.network;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.text.Texts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * How what is on a network of one's own reaches anything beyond it: the one vocabulary its {@code way_out} column,
 * both kernel appliers, its read and its pages read.
 *
 * AIDEV-NOTE: every fact is an exhaustive switch on the member, so a fourth way out refuses to compile until it answers
 * each one. An unknown or missing token reads as {@link #NONE}: nothing leaving is the closed failure.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum NetworkWayOut {

    /** Nothing on it reaches the internet, its server or any other app. */
    NONE("none"),

    /** The internet through its server, and nothing else: never the server, the local network or another app. */
    SERVER("server"),

    /** Everything leaving goes through one app on it, the gateway, and nothing leaves while that app is stopped. */
    APP("app");

    private final @NonNull String token;

    NetworkWayOut(@NonNull String token) {
        this.token = token;
    }

    /** @return the stored token */
    public @NonNull String token() {
        return this.token;
    }

    /** @return whether the server translates what leaves to its own address (the bridge's NAT) */
    public boolean masquerades() {
        return switch (this) {
            case SERVER -> true;
            case NONE, APP -> false;
        };
    }

    /** @return whether a member's own card lets a packet to a public address leave it at all */
    public boolean opensPublic() {
        return switch (this) {
            case SERVER, APP -> true;
            case NONE -> false;
        };
    }

    /** @return whether the network names one of its members as the gateway everything leaves through */
    public boolean needsGateway() {
        return switch (this) {
            case APP -> true;
            case NONE, SERVER -> false;
        };
    }

    /** @return the way out in a few words */
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.OWN_NETWORK.of("net_way_out_" + this.token);
    }

    /** @return what the way out means for the apps on it */
    public @NonNull Microcopy description() {
        return HohenheimMicrocopy.OWN_NETWORK.of("net_way_out_" + this.token + "_detail");
    }

    /** @return its label naming the server: "Through Kumulus" */
    public @NonNull Microcopy labelOn(@NonNull String server) {
        return HohenheimMicrocopy.OWN_NETWORK.of("net_way_out_" + this.token + "_on").withArg("server", server);
    }

    /** @return what it means, naming the server */
    public @NonNull Microcopy descriptionOn(@NonNull String server) {
        return HohenheimMicrocopy.OWN_NETWORK.of("net_way_out_" + this.token + "_detail_on").withArg("server", server);
    }

    /** @return the member stored as {@code token}; NONE for a missing or unknown one */
    public static @NonNull NetworkWayOut fromToken(@Nullable Object token) {
        NetworkWayOut known = StoredEnum.fromStored(values(), way -> way.token, Texts.stringOrNull(token),
            "network way out", "a network");
        return known != null ? known : NONE;
    }

    /** @return the field over this vocabulary, NONE by default */
    public static @NonNull EnumField field() {
        EnumField.Builder builder = EnumField.builder("way_out");
        for (NetworkWayOut way : values()) {
            builder.value(way.token, value -> value.label(way.label()));
        }
        return builder.defaultValue(NONE.token).keepsAValue()
            .label(HohenheimMicrocopy.OWN_NETWORK.of("net_way_out"))
            .help(HohenheimMicrocopy.OWN_NETWORK.of("net_way_out_help")).build();
    }
}
