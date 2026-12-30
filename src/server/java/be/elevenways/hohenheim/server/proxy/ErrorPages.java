package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hawkeye.common.render.RenderBlock;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.text.HtmlEscape;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.setting.ContentLocales;
import be.elevenways.zenit.common.result.RenderDecorators;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.server.http.AcceptLanguageMiddleware;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.HashMap;
import java.util.Map;

/**
 * Renders error responses for the reverse proxy using Hawkeye templates.
 *
 * AIDEV-NOTE: these pages ARE localized, and they are the only public-facing ones in the
 * product -- an anonymous visitor to a misconfigured domain sees them. There is no
 * Conduit here (the proxy answers on the raw Undertow exchange, before any Zenit
 * request), so the locale chain is negotiated from the request's own Accept-Language
 * through the SAME parser the framework middleware uses, falling back to the site's
 * default content locale. The operator-authored {@code proxy.*_message} settings still
 * WIN when set: their whole point is a site owner's own copy, which no catalog can
 * translate. Blank (the shipped default) means "use the localized text".
 */
public final class ErrorPages {

    private static final Identifier ERROR_TEMPLATE =
        HohenheimTemplateIds.ERROR_PAGE;

    static void send404(HttpServerExchange exchange, String hostname) {
        LocaleChain locales = localesOf(exchange);
        String html = render(locales, "404", HohenheimMicrocopy.PROXY_ERROR.of("not_found_title"),
            override(HohenheimSettings.Proxy.NOT_FOUND_MESSAGE, "not_found_message"), hostname);

        exchange.setStatusCode(404);
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/html; charset=UTF-8");
        exchange.getResponseSender().send(html);
    }

    /**
     * Whether a request is one a page at the same name made, as this one does for its styles and script: one load of the
     * page for an unknown name is one miss, not six.
     *
     * AIDEV-NOTE: a visitor can claim this, so it only ever spares a name already counted for the same visitor
     * ({@code ThreatScorer.missedLately}): claiming it hides no other name.
     */
    static boolean isOfAPageAt(@NonNull HttpServerExchange exchange, @NonNull String hostname) {
        String wantedAs = exchange.getRequestHeaders().getFirst("Sec-Fetch-Dest");
        if (wantedAs != null) {
            return !"document".equals(wantedAs) && !"empty".equals(wantedAs);
        }
        String referer = exchange.getRequestHeaders().getFirst(Headers.REFERER);
        int host = referer == null ? -1 : referer.indexOf("://");
        return host > 0 && referer.regionMatches(true, host + 3, hostname, 0, hostname.length());
    }

    /** 503 for a dev-namespace subdomain with no live registration. */
    public static void sendDevOffline(HttpServerExchange exchange, String name) {
        LocaleChain locales = localesOf(exchange);
        String html = render(locales, "503", HohenheimMicrocopy.PROXY_ERROR.of("dev_offline_title"),
            HohenheimMicrocopy.PROXY_ERROR.of("dev_offline_message").withArg("name", name), name);

        exchange.setStatusCode(503);
        exchange.getResponseHeaders().put(Headers.RETRY_AFTER, "5");
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/html; charset=UTF-8");
        exchange.getResponseSender().send(html);
    }

    /** 503 for a force-SSL route while HTTPS termination is down: refuse, never serve cleartext. */
    static void sendHttpsRequired(HttpServerExchange exchange, String hostname) {
        LocaleChain locales = localesOf(exchange);
        String html = render(locales, "503", HohenheimMicrocopy.PROXY_ERROR.of("https_required_title"),
            HohenheimMicrocopy.PROXY_ERROR.of("https_required_message"), hostname);

        exchange.setStatusCode(503);
        exchange.getResponseHeaders().put(Headers.RETRY_AFTER, "30");
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/html; charset=UTF-8");
        exchange.getResponseSender().send(html);
    }

    /**
     * 503 for an app's site while nothing of the app serves: stopped, starting, or copied to another server while it
     * moves there; the visitor's browser is told to try again shortly.
     */
    public static void sendAppUnavailable(HttpServerExchange exchange) {
        LocaleChain locales = localesOf(exchange);
        String hostname = exchange.getHostName();
        String html = render(locales, "503", HohenheimMicrocopy.PROXY_ERROR.of("app_unavailable_title"),
            HohenheimMicrocopy.PROXY_ERROR.of("app_unavailable_message"), hostname);

        exchange.setStatusCode(503);
        exchange.getResponseHeaders().put(Headers.RETRY_AFTER, "30");
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/html; charset=UTF-8");
        exchange.getResponseSender().send(html);
    }

    /**
     * 502 for an upstream the proxy could not reach. The cause is deliberately NOT a
     * parameter: it is an internal exception text (a backend address, a socket path) that an
     * anonymous visitor must never read, so the caller logs it and the page says only what
     * the operator configured or the localized default.
     */
    static void send502(HttpServerExchange exchange) {
        LocaleChain locales = localesOf(exchange);
        String html = render(locales, "502", HohenheimMicrocopy.PROXY_ERROR.of("bad_gateway_title"),
            override(HohenheimSettings.Proxy.UNREACHABLE_MESSAGE, "unreachable_message"), null);

        exchange.setStatusCode(502);
        exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/html; charset=UTF-8");
        exchange.getResponseSender().send(html);
    }

    /**
     * The visitor's negotiated locale chain, terminated by the site default exactly as
     * Conduit.setLocales terminates every framework request chain (this path has no Conduit).
     */
    private static LocaleChain localesOf(HttpServerExchange exchange) {
        return ContentLocales.endingWithDefault(AcceptLanguageMiddleware.parse(
            exchange.getRequestHeaders().getFirst(Headers.ACCEPT_LANGUAGE)));
    }

    /** The operator's own copy when they set one, as their literal words, else the localized default. */
    private static Microcopy override(SettingDefinition<String> setting, String key) {
        String configured = Zenit.SETTINGS_VALUES.getValue(setting);
        return configured != null && !configured.isBlank() ? Microcopy.literal(configured)
            : HohenheimMicrocopy.PROXY_ERROR.of(key);
    }

    /** The page through zenit's server render lifecycle, its words resolved inside the render. */
    private static String render(LocaleChain locales, String statusCode, Microcopy title,
                                 Microcopy message, String hostname) {
        try {
            Map<String, Object> vars = new HashMap<>();
            vars.put("statusCode", statusCode);
            vars.put("title", title);
            vars.put("message", message);
            vars.put("hostname", hostname != null ? hostname : "");

            // AIDEV-NOTE: this render has no Conduit (the proxy answers before any Zenit request), so its setup stamps
            // what a request render's does: the template's Locales.current() for the html lang reads the chain off
            // the context, and the reader's zone is the viewer's stamp, which a proxied site's visitor never carries
            // (unknown, so the reader takes the office zone as not the visitor's own). RenderDecorators.render runs
            // the decorators around it, so the catalog validates once for the page; a word resolved before the
            // render would validate on its own, which is why title and message reach the template unresolved.
            RenderBlock block = RenderDecorators.render(Zenit.getHawkeye().createRenderEngine(), ERROR_TEMPLATE, vars,
                ctx -> {
                    ctx.setLocales(locales);
                    ctx.setMessageResolver(Zenit.getMessageResolver());
                    ctx.setReaderZone(null);
                });
            if (block != null) {
                return block.getAsHtml();
            }
        } catch (Exception e) {
            // Fall through to hardcoded fallback
        }

        return fallback(locales, statusCode, title.resolve(locales, Zenit.getMessageResolver()),
            message.resolve(locales, Zenit.getMessageResolver()));
    }

    private static String fallback(LocaleChain locales, String statusCode, String title,
                                   String message) {
        // The same narrowing the template's {% Locales.current() %} applies: never the raw
        // first preference, which would declare "de" over copy the site does not ship in.
        // Attribute escaping (the double quote too) in every position keeps this page byte-identical to before.
        return "<!DOCTYPE html><html lang=\""
            + HtmlEscape.attribute(ContentLocales.resolve(locales, Zenit.getMessageResolver()).tag())
            + "\"><head><meta charset=\"UTF-8\">"
            + "<title>" + HtmlEscape.attribute(statusCode) + " - " + HtmlEscape.attribute(title)
            + "</title></head>"
            + "<body style=\"font-family:sans-serif;text-align:center;padding:4rem\">"
            + "<h1>" + HtmlEscape.attribute(statusCode) + "</h1>"
            + "<p>" + HtmlEscape.attribute(title) + "</p>"
            + "<p>" + HtmlEscape.attribute(message) + "</p>"
            + "</body></html>";
    }
}
