package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.KeyedRegistry;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Set;

/**
 * THE registry of the kinds of ask, by token; a token it does not hold is no kind, so a thing of a kind this build does
 * not know is never asked (it fails closed: no reading, no alert).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CheckKinds {

    private static final KeyedRegistry<String, CheckKind> KINDS = KeyedRegistry.create(HohenheimIds.id("check_kind"));

    /** The kind every own address of an enabled site is asked as. */
    public static final WebCheck WEB = register(new WebCheck());
    public static final PortCheck PORT = register(new PortCheck());
    public static final NameCheck NAME = register(new NameCheck());
    public static final PingCheck PING = register(new PingCheck());
    public static final ReportsInCheck REPORTS_IN = register(new ReportsInCheck());

    private CheckKinds() {
    }

    private static <K extends CheckKind> @NonNull K register(@NonNull K kind) {
        KINDS.add(kind.token(), kind);
        return kind;
    }

    /** @return the kind of a token, null for none */
    public static @Nullable CheckKind get(@Nullable String token) {
        return KINDS.get(token);
    }

    /** @return every kind's token */
    public static @NonNull Set<String> tokens() {
        return KINDS.keys();
    }
}
