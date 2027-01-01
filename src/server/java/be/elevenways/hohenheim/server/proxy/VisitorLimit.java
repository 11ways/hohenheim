package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.server.proxy.auth.ProxyAuthThrottle;
import be.elevenways.hohenheim.server.security.CountryGate;
import be.elevenways.hohenheim.server.security.VisitorFacts;
import be.elevenways.hohenheim.server.upstream.kinds.SiteVisitorLimits;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.http.InFlightLimiter;
import be.elevenways.zenit.common.http.RateLimitKeys;
import be.elevenways.zenit.common.http.RateLimiter;
import be.elevenways.zenit.common.routing.RateLimitPolicy;
import be.elevenways.zenit.server.http.ExchangeInFlightLimits;
import be.elevenways.zenit.server.http.ExchangeRateLimits;
import be.elevenways.zenit.server.http.RateLimitRefusals;
import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.StatusCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.function.IntSupplier;

/**
 * What one visitor (an IPv4 address or an IPv6 /64) may ask of one route's address: so many requests at once and so
 * many a minute. Every request counts that reaches the address's sign-in gate, access list or app; what is answered
 * before those costs no work (a redirect, a preflight, a path nothing serves) and is not counted. Past the minute's
 * number a request is refused; past the number at once it waits its turn, in the order they came.
 *
 * AIDEV-NOTE: waiting, because a browser asks a whole page over one HTTP/2 connection in one go and never asks a
 * refused stylesheet or picture again: a reader's page of 83 files lost two to a limit of 50 at once (Merlina,
 * 2026-12-22). What reaches the app stays at the limit, which is what protects a small site.
 *
 * AIDEV-NOTE: a refusal weighs nothing for bans (ThreatScorer, keyed by {@link #POLICY}): loading a heavy page is no
 * hostility. When a place is given back, and to whom it never belongs, is ExchangeInFlightLimits' rule; BrokenStreams
 * completes the HTTP/2 exchanges Undertow leaves open. A visitor who leaves while the app is silent holds his place
 * until the address's silence bound ends the exchange, for ever at an address that set request_timeout to 0 and no
 * idle_timeout: the app still holds that request.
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

    /**
     * How far one visitor's requests wait at one address.
     *
     * AIDEV-NOTE: 150 waiting beside whatever limit is in force, so a page of 150 files never meets a refusal, not even
     * where an address allows one at once, and a scan of 200 at once meets some at the settings' own limits.
     * AIDEV-NOTE: ten seconds without one of his places coming free, not ten in all: a place is held until the visitor
     * took its answer in, so on a slow line a page's first files may take longer than that together.
     */
    static final InFlightLimiter.Patience PATIENCE =
        new InFlightLimiter.Patience(150, Duration.ofSeconds(10), Duration.ofSeconds(60));

    /**
     * Requests that wait over all visitors together, which bounds the memory they take: 13 visitors asking all they
     * may fill it. Past it a request over its limit is refused, as each was before any waited.
     */
    private static final int MOST_WAITING = 2_000;

    private static final InFlightLimiter IN_FLIGHT = new InFlightLimiter(MOST_WAITING);

    private final String scope;
    private final Allowance ordinary;
    private final Allowance watched;
    private final Allowance crawler;
    private final Set<String> stricterCountries;
    private final Set<String> refusedCountries;
    private final @Nullable Instant uncountedUntil;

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
        this.refusedCountries = SiteVisitorLimits.refusedCountriesOf(siteSettings);
        this.uncountedUntil = SiteVisitorLimits.uncountedUntilOf(siteSettings);
        CountryGate.INSTANCE.need(this.refusedCountries);
    }

    /** @return whether nothing asked at the address now counts against whoever asks it, which ends by itself */
    boolean countsNothing() {
        return this.uncountedUntil != null && Now.instant().isBefore(this.uncountedUntil);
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
     * Counts a request that goes on to the address, and goes on with it while it holds one of its visitor's places:
     * against the crawler limit of a verified crawler, the stricter one of a watched network or of a country the
     * address names, else the ordinary one. Never asked for this installation's own visitors (ProtectedVisitors), who
     * have no limit. A visitor from a country the address refuses is answered 403 before anything is counted.
     *
     * @param uncounted whether the request counts for nothing, as decided at the route's choice: the address counts
     *                  nothing now ({@link #countsNothing}) and the name asked is its own
     * @param admitted  goes on with the request, in this call or, once it waited, on its own IO thread
     */
    void admit(@NonNull HttpServerExchange exchange, @NonNull String clientIp, boolean uncounted,
               @NonNull HttpHandler admitted) throws Exception {
        if (CountryGate.INSTANCE.refusesAt(clientIp, this.refusedCountries)) {
            exchange.setStatusCode(StatusCodes.FORBIDDEN);
            exchange.endExchange();
            return;
        }
        if (uncounted) {
            admitted.handleRequest(exchange);
            return;
        }
        Allowance allowance = this.allowanceOf(VisitorFacts.INSTANCE.of(clientIp));
        int perMinute = allowance.perMinute().getAsInt();
        if (perMinute > 0) {
            // Before the place: a request the minute refuses never waits for one.
            RateLimiter.Decision decision = ExchangeRateLimits.tryAcquire(exchange,
                RateLimitPolicy.of(perMinute, MINUTE).keyBy(RateLimitPolicy.KeyBy.IP).named(POLICY),
                allowance.bucket());
            if (!decision.allowed()) {
                refuse(exchange, decision.retryAfterSeconds());
                return;
            }
        }
        int atOnce = allowance.atOnce().getAsInt();
        if (atOnce <= 0) {
            admitted.handleRequest(exchange);
            return;
        }
        String family = POLICY + ":" + this.scope;
        ExchangeInFlightLimits.admit(exchange, IN_FLIGHT,
            RateLimitKeys.of(family, RateLimitKeys.clientSubject(clientIp)), atOnce, PATIENCE, admitted, refused -> {
                RateLimitRefusals.report(clientIp, Map.of("bucket", family, "lane", "at_once"), POLICY, false);
                refuse(refused, AT_ONCE_RETRY_SECONDS);
            });
    }

    private static void refuse(@NonNull HttpServerExchange exchange, long retryAfterSeconds) {
        SiteDispatcher.applySiteAuthDecision(exchange, ProxyAuthThrottle.refusal(exchange, retryAfterSeconds));
    }

    /** Refuses every request that waits, for a proxy that stops. */
    static void refuseWaiting() {
        IN_FLIGHT.refuseWaiting();
    }

    /** @return how many visitors hold a place at any address now, so a test can prove that none stays behind */
    public static int visitorsInFlight() {
        return IN_FLIGHT.keys();
    }

    /** @return how many requests wait at any address now, so a test can prove that none stays behind */
    public static int requestsWaiting() {
        return IN_FLIGHT.waiting();
    }
}
