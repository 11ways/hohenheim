package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.server.security.VisitorFacts;
import be.elevenways.hohenheim.server.upstream.kinds.SiteVisitorLimits;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.http.InFlightLimiter;
import be.elevenways.zenit.common.http.RateLimitKeys;
import be.elevenways.zenit.common.http.RateLimiter;
import be.elevenways.zenit.common.routing.RateLimitPolicy;
import be.elevenways.zenit.server.http.ExchangeRateLimits;
import be.elevenways.zenit.server.http.RateLimitRefusals;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import io.undertow.util.StatusCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.function.IntSupplier;

/**
 * What one visitor (an IPv4 address or an IPv6 /64) may ask of one route's address: so many requests at once and so
 * many a minute. Every request counts that reaches the address's sign-in gate, access list or app; what is answered
 * before those costs no work (a redirect, a preflight, a path nothing serves) and is not counted.
 *
 * AIDEV-NOTE: a refusal weighs nothing for bans (ThreatScorer, keyed by {@link #POLICY}): loading a heavy page is no
 * hostility. A place in flight is given back when the exchange completes, which every way an exchange can end leads
 * to (BrokenStreams for HTTP/2). A visitor who leaves while the app is silent holds his place until the address's
 * silence bound ends the exchange, for ever at an address that set request_timeout to 0 and no idle_timeout: the app
 * still holds that request. A WebSocket and an event stream give theirs back when their answer starts, because
 * they are held open on purpose. That is read off the ANSWER, never off what the request accepts: a visitor who says
 * he accepts an event stream would otherwise hold a page's work for nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VisitorLimit {

    /** The policy both refusals are reported under. */
    public static final String POLICY = "hohenheim.visitor_limit";

    private static final Duration MINUTE = Duration.ofMinutes(1);

    /** A visitor at his limit may ask again as soon as one of his requests ends. */
    private static final long AT_ONCE_RETRY_SECONDS = 1;

    private static final InFlightLimiter IN_FLIGHT = new InFlightLimiter();

    private final String scope;
    private final Allowance ordinary;
    private final Allowance watched;
    private final Allowance crawler;
    private final Set<String> stricterCountries;

    /**
     * What one class of visitors may ask here, as the settings are now.
     *
     * @param bucket what its minutes are counted under beside the site: a visitor whose class becomes known starts the
     *               new class's minute, its requests in flight are one count
     */
    private record Allowance(@NonNull String bucket, @NonNull IntSupplier atOnce, @NonNull IntSupplier perMinute) {
    }

    /**
     * @param siteId       the site whose visitors are counted, its own count per site
     * @param siteSettings the site's settings, holding the address's own limits; null for a route without a site
     */
    VisitorLimit(int siteId, @Nullable Map<String, Object> siteSettings) {
        this.scope = String.valueOf(siteId);
        this.ordinary = new Allowance(this.scope, SiteVisitorLimits.AT_ONCE.at(siteSettings),
            SiteVisitorLimits.PER_MINUTE.at(siteSettings));
        this.watched = new Allowance(this.scope + ":watched", SiteVisitorLimits.watchedAtOnce(siteSettings),
            SiteVisitorLimits.watchedPerMinute(siteSettings));
        this.crawler = new Allowance(this.scope + ":crawler", SiteVisitorLimits.CRAWLER_AT_ONCE.at(siteSettings),
            SiteVisitorLimits.CRAWLER_PER_MINUTE.at(siteSettings));
        this.stricterCountries = SiteVisitorLimits.stricterCountriesOf(siteSettings);
    }

    /** @return what a visitor of whom this is known may ask; one nothing is known of is an ordinary visitor */
    private @NonNull Allowance allowanceOf(VisitorFacts.@Nullable Facts facts) {
        if (facts == null) {
            return this.ordinary;
        }
        if (facts.agent() != null) {
            return this.crawler;
        }
        return facts.watched() || facts.country() != null && this.stricterCountries.contains(facts.country())
            ? this.watched : this.ordinary;
    }

    /**
     * Counts a request that goes on to the address, and holds its place until it ends: against the crawler limit of a
     * verified crawler, the stricter one of a watched network or of a country the address names, else the ordinary one.
     * Never asked for this installation's own visitors (ProtectedVisitors), who have no limit.
     *
     * @return null when the request may go on; otherwise the seconds until it may
     */
    @Nullable Long refusalOf(@NonNull HttpServerExchange exchange, @NonNull String clientIp) {
        Allowance allowance = this.allowanceOf(VisitorFacts.INSTANCE.of(clientIp));
        int atOnce = allowance.atOnce().getAsInt();
        if (atOnce > 0 && !enters(exchange, clientIp, atOnce)) {
            return AT_ONCE_RETRY_SECONDS;
        }
        int perMinute = allowance.perMinute().getAsInt();
        if (perMinute > 0) {
            RateLimiter.Decision decision = ExchangeRateLimits.tryAcquire(exchange,
                RateLimitPolicy.of(perMinute, MINUTE).keyBy(RateLimitPolicy.KeyBy.IP).named(POLICY),
                allowance.bucket());
            if (!decision.allowed()) {
                return decision.retryAfterSeconds();
            }
        }
        return null;
    }

    private boolean enters(@NonNull HttpServerExchange exchange, @NonNull String clientIp, int limit) {
        String family = POLICY + ":" + this.scope;
        InFlightLimiter.Place place = IN_FLIGHT.tryEnter(
            RateLimitKeys.of(family, RateLimitKeys.clientSubject(clientIp)), limit);
        if (place == null) {
            RateLimitRefusals.report(clientIp, Map.of("bucket", family, "lane", "at_once"), POLICY, false);
            return false;
        }
        try {
            exchange.addExchangeCompleteListener((completed, next) -> {
                place.release();
                next.proceed();
            });
            exchange.addResponseCommitListener(answered -> {
                if (staysOpen(answered)) {
                    place.release();
                }
            });
        } catch (RuntimeException refused) {
            place.release();
            throw refused;
        }
        return true;
    }

    /** Whether the answer now starting is held open on purpose: a WebSocket's upgrade or an event stream. */
    private static boolean staysOpen(@NonNull HttpServerExchange answered) {
        if (answered.getStatusCode() == StatusCodes.SWITCHING_PROTOCOLS) {
            return true;
        }
        String type = answered.getResponseHeaders().getFirst(Headers.CONTENT_TYPE);
        return type != null && BlastString.lower(type).startsWith("text/event-stream");
    }

    /** @return how many visitors hold a place at any address now, so a test can prove that none stays behind */
    public static int visitorsInFlight() {
        return IN_FLIGHT.keys();
    }
}
