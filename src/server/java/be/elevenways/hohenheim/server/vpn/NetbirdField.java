package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * One member of a NetBird request body, by the name NetBird's API gives it, and the tool argument that sets it; one
 * argument is one shape and one help wherever a subject takes it.
 *
 * AIDEV-NOTE: the argument is the member's name unless the house rules for tool arguments refuse that name (an
 * {@code _id} suffix for something that is no id of ours, a name opening with a negation); then it is its own.
 *
 * @param name     the member's name in NetBird's API
 * @param argument the tool argument that sets it
 * @param shape    what it takes
 * @param use      when a request sends it
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public record NetbirdField(@NonNull String name, @NonNull String argument, @NonNull NetbirdShape shape,
                           @NonNull Use use) {

    /** A member set by the argument of its own name. */
    public NetbirdField(@NonNull String name, @NonNull NetbirdShape shape, @NonNull Use use) {
        this(name, name, shape, use);
    }

    /** @return what the argument setting it says to an assistant */
    public @NonNull Microcopy help() {
        return help(this.argument);
    }

    /** @return the help of the argument {@code name}, one key per name whichever subject takes it */
    public static @NonNull Microcopy help(@NonNull String name) {
        return HohenheimMicrocopy.VPN.of("vpn_field_" + name);
    }

    /** When a request sends the member. */
    public enum Use {
        /** Always: a create needs it, a change sends the stored value unless given another. */
        REQUIRED,
        /** When given, else a change sends the stored value. */
        OPTIONAL,
        /** Only when given: a value NetBird keeps on its own (a peer's address) is never sent back unasked. */
        GIVEN
    }
}
