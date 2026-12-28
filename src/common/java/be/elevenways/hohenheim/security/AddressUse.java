package be.elevenways.hohenheim.security;

import be.elevenways.zenit.common.orm.field.StoredEnum;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Who comes through a visitor's address: THE declaring home of what a ban stores of it ({@code BanModel.USED_BY}). What
 * nobody could say is null, never {@link #ONE_VISITOR}.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum AddressUse {

    /** No published list names it: whoever uses it answers for it. */
    ONE_VISITOR("one"),

    /** The exit of a relay or VPN, through which many people come one after another. */
    SHARED_EXIT("exit"),

    /** A server of a delivery network, which carries its customers' visitors and answers what this server asks others. */
    DELIVERY_NETWORK("edge");

    private final String token;

    AddressUse(@NonNull String token) {
        this.token = token;
    }

    /** @return the word a ban stores */
    public @NonNull String token() {
        return this.token;
    }

    /** @return whether many people come through it, so a ban of it is short and refuses one place alone */
    public boolean shared() {
        return switch (this) {
            case ONE_VISITOR -> false;
            case SHARED_EXIT, DELIVERY_NETWORK -> true;
        };
    }

    /** @return the use a stored word names, null for none and for one this build does not know */
    public static @Nullable AddressUse fromToken(@Nullable String token) {
        return token == null ? null
            : StoredEnum.fromStored(values(), use -> use.token, token, "address use", "a ban");
    }
}
