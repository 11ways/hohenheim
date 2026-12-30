package be.elevenways.hohenheim.server.proxy.signal;

import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import io.undertow.util.HttpString;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What a visitor asked, read once for every signal.
 *
 * AIDEV-NOTE: any page anywhere can make its readers' browsers ask our sites for "/.env" as a picture. A browser says so
 * in a header no page can change ({@code Sec-Fetch-Site}), so what a page asked for never counts as the visitor's own
 * choice. A scanner that sends the header itself gains only that three of its questions are needed.
 *
 * @param path      the canonical path, before any prefix was taken off it
 * @param rawPath   the path as it was sent
 * @param query     what follows the question mark as it was sent, empty for nothing
 * @param userAgent what the visitor calls its browser, empty for nothing
 * @param byAPage   whether a browser says some page asked for it, not whoever sits before it
 * @param ip        the visitor's address
 *
 * @author Jelle De Loecker
 * @since  0.14.0
 */
public record Asked(@NonNull HttpString method, @NonNull String path, @NonNull String rawPath, @NonNull String query,
                    @NonNull String userAgent, boolean byAPage, @NonNull String ip) {

    private static final HttpString FETCH_SITE = new HttpString("Sec-Fetch-Site");

    /** Reads an exchange nothing was rewritten of yet. */
    public static @NonNull Asked of(@NonNull HttpServerExchange exchange, @NonNull String path, @NonNull String rawPath,
                                    @NonNull String ip) {
        String site = exchange.getRequestHeaders().getFirst(FETCH_SITE);
        return new Asked(exchange.getRequestMethod(), path, rawPath, orEmpty(exchange.getQueryString()),
            orEmpty(exchange.getRequestHeaders().getFirst(Headers.USER_AGENT)),
            site != null && !"none".equalsIgnoreCase(site.trim()), ip);
    }

    private static @NonNull String orEmpty(@Nullable String value) {
        return value == null ? "" : value;
    }
}
