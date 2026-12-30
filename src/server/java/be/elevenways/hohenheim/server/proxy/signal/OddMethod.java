package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.spamservice.client.SiteProbes;
import java.util.Locale;
import java.util.Set;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Asking a website to be a relay to elsewhere (CONNECT), or with a method no list has, when it is refused.
 *
 * @author Jelle De Loecker
 * @since  0.14.0
 */
public final class OddMethod implements RequestSignal {

    private static final Outcome ATTACKED = new Outcome(SiteProbes.ATTACK);

    /** The registered methods, and those of caches, devices and Windows' own VPN that programs in good faith send. */
    private static final Set<String> KNOWN = Set.of("GET", "HEAD", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "TRACE",
        "QUERY", "ACL", "BASELINE-CONTROL", "BIND", "CHECKIN", "CHECKOUT", "COPY", "LABEL", "LINK", "LOCK", "MERGE",
        "MKACTIVITY", "MKCALENDAR", "MKCOL", "MKREDIRECTREF", "MKWORKSPACE", "MOVE", "ORDERPATCH", "PRI", "PROPFIND",
        "PROPPATCH", "REBIND", "REPORT", "SEARCH", "UNBIND", "UNCHECKOUT", "UNLINK", "UNLOCK", "UPDATE",
        "UPDATEREDIRECTREF", "VERSION-CONTROL", "PURGE", "BAN", "REFRESH", "NOTIFY", "SUBSCRIBE", "UNSUBSCRIBE",
        "M-SEARCH", "SOURCE", "VIEW", "SSTP_DUPLEX_POST", "RPC_IN_DATA", "RPC_OUT_DATA");

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("odd_method");
    }

    @Override
    public boolean watches(@NonNull Asked asked) {
        // A method in small letters is a careless program's, not an attack.
        return !KNOWN.contains(asked.method().toString().toUpperCase(Locale.ROOT));
    }

    @Override
    public @Nullable Outcome judge(@NonNull Asked asked, @NonNull Answer answer) {
        return answer.given() || answer.elsewhere() ? null : ATTACKED;
    }
}
