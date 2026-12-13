package be.elevenways.hohenheim.server.proxy.auth;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.model.SiteAuthProviderModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.cache.Cache;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.Accountability;
import be.elevenways.zenit.common.security.AccountabilityOrigin;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.server.http.TrustedProxies;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Records who signed in to a protected site: one {@code site_signed_in} fact on the site's history per sign-in, its
 * actor the person as the provider named them, with the address and browser they came from.
 *
 * AIDEV-NOTE: the visitor is no account of this installation, so the fact's actor is a label, never a principal
 * (Accountability.of with no token). It is written off the request: a sign-in is never slowed or failed by its log,
 * and a log that cannot be written is said in the server log instead.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SiteSignIns {

    private SiteSignIns() {
    }

    /** How long one person's sign-ins to one site from one address count as one: a cookieless client signs in anew
     *  on every request, and a log is no request counter. */
    static final Duration COALESCE = Duration.ofMinutes(15);

    /** Eviction allows an extra history fact, never the loss of a new sign-in. */
    private static final int MAX_VISITORS = 10_000;

    /**
     * The last recorded sign-in per key, per database: a site id means a site of one database only.
     *
     * AIDEV-NOTE: one map for the process coalesced a sign-in to site 1 of a NEW database with one made minutes
     * earlier on another (every test class boots a fresh database in one JVM), so the second database's history
     * never got its row.
     */
    private static final Map<Datasource, Cache<String, Boolean>> LAST =
        Collections.synchronizedMap(new WeakHashMap<>());

    /** Records that {@code subject} signed in to site {@code siteId} through the provider record {@code providerId}. */
    public static void record(@NonNull HttpServerExchange exchange, int siteId, int providerId,
                              @NonNull String subject) {
        if (siteId <= 0) {
            return;
        }
        String ip = TrustedProxies.clientIpOf(exchange);
        CallerChannel channel = new CallerChannel(AccountabilityOrigin.WEB, ip,
            exchange.getRequestHeaders().getFirst(Headers.USER_AGENT));
        Accountability visitor = Accountability.of((String) null, subject, channel);
        try {
            // Inside the try: with no database to ask (a runtime going down) the window cannot be read either.
            if (!firstInWindow(siteId + "\n" + subject + "\n" + ip)) {
                return;
            }
            HandlerSupport.inBackground(() -> {
                try {
                    Row provider = Models.get(SiteAuthProviderModel.class).findById(providerId);
                    String via = provider == null ? "#" + providerId
                        : String.valueOf((Object) provider.get(SiteAuthProviderModel.NAME));
                    Accountability.runAs(visitor, () -> History.event(Models.get(SiteModel.class), siteId,
                        Change.fact(HohenheimActivityAction.SITE_SIGNED_IN, Map.of(
                            HohenheimActivityAction.NAME_KEY, subject, HohenheimActivityAction.VIA_KEY, via))));
                } catch (RuntimeException unrecorded) {
                    Blast.log("SITE SIGN-IN: could not record", subject, "on site", siteId, "-",
                        unrecorded.getMessage());
                }
            });
        } catch (RuntimeException stopping) {
            // A runtime that is stopping takes no background work and names no database: the sign-in itself stands.
            Blast.log("SITE SIGN-IN: not recorded while stopping -", subject, "on site", siteId);
        }
    }

    /** @return whether this key has not been recorded within {@link #COALESCE}, marking it recorded now */
    static boolean firstInWindow(@NonNull String key) {
        Cache<String, Boolean> last = LAST.computeIfAbsent(Db.currentOrDefault(),
            database -> new Cache<>(MAX_VISITORS, COALESCE.toMillis()));
        synchronized (last) {
            if (last.get(key) != null) return false;
            last.set(key, true);
            return true;
        }
    }
}
