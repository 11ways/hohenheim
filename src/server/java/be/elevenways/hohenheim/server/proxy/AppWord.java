package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.server.http.ProxyTelling;
import be.elevenways.zenit.server.http.ProxyTelling.Told;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.AttachmentKey;
import io.undertow.util.HeaderMap;
import io.undertow.util.HttpString;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;
import java.util.List;

/**
 * What an app says itself of the sign-ins and forms of a request, in a header of its answer ({@link ProxyTelling}): the
 * proxy asks every app, takes the header out of every answer, and counts what it said as it counts what WordPress shows.
 *
 * AIDEV-NOTE: an app speaks of the one visitor whose request it answers, so a broken-into one can hold nothing against
 * anybody else, and what it says is a sign-in at a site, never more: no ban and no verdict is read. A visitor's own
 * question is replaced, or they would learn which accounts exist.
 *
 * AIDEV-NOTE: a stream hands a connection on unread, so nothing is taken out there. A plain HTTP port of an app belongs
 * behind an address, never behind a stream: the app cannot tell the two apart.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class AppWord {

    /** What the event's signal detail names for an event an app told of. */
    static final Identifier SIGNAL = HohenheimIds.id("told_by_app");

    private static final HttpString ASK = new HttpString(ProxyTelling.ASK_HEADER);
    private static final HttpString ANSWER = new HttpString(ProxyTelling.ANSWER_HEADER);

    private static final AttachmentKey<String> EVENT_TYPE = AttachmentKey.create(String.class);

    private AppWord() {
    }

    /** Asks the app, in place of whatever the visitor sent under that name. */
    static void ask(@NonNull HeaderMap requestHeaders) {
        requestHeaders.put(ASK, ProxyTelling.ASKED);
    }

    /** Takes what the app said out of its answer, before the answer leaves. */
    static void take(@NonNull HttpServerExchange exchange) {
        Collection<String> said = exchange.getResponseHeaders().remove(ANSWER);
        String type = said == null ? null : eventOf(ProxyTelling.read(said));
        if (type != null) {
            exchange.putAttachment(EVENT_TYPE, type);
        }
    }

    /** @return the event the app told of, null for one that said nothing */
    static @Nullable String eventType(@NonNull HttpServerExchange exchange) {
        return exchange.getAttachment(EVENT_TYPE);
    }

    /**
     * The one event a request counts for: the wrong password that locked an account is one try, and a try that failed
     * weighs over whatever else is said.
     */
    private static @Nullable String eventOf(@NonNull List<Told> told) {
        String event = null;
        for (Told one : told) {
            switch (one.type()) {
                case SecurityEventTypes.AUTH_LOGIN_FAILED -> {
                    return SecurityEventTypes.ACCOUNT_UNKNOWN.equals(one.account())
                        ? SecurityEventTypes.SITE_LOGIN_UNKNOWN_ACCOUNT : SecurityEventTypes.SITE_LOGIN_FAILED;
                }
                case SecurityEventTypes.AUTH_LOCKOUT -> event = SecurityEventTypes.SITE_LOGIN_FAILED;
                case SecurityEventTypes.CSRF_FAILURE, SecurityEventTypes.AUTH_LOGIN_SUCCEEDED ->
                    event = event == null ? one.type() : event;
                default -> {
                    // Whatever a later framework tells of counts for nothing until somebody decides what it is worth.
                }
            }
        }
        return event;
    }
}
