package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.server.auth.SiteAuthGate;
import be.elevenways.hohenheim.server.proxy.auth.CredentialOwner;
import be.elevenways.hohenheim.server.sitetype.SiteRequestHandler;
import be.elevenways.hohenheim.server.upstream.kinds.UpstreamSettings;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A route entry combines the site handler with domain-level configuration.
 */
final class RouteEntry {

    /**
     * How long nothing may move on an exchange to an address that sets no request timeout.
     *
     * AIDEV-NOTE: unset used to be a 30 s ABSOLUTE lifetime (Undertow's max request time), which cut every response
     * still being sent: Gobelijn's Jellyfin lost up to 159 video streams an hour to UT005027 (2026-12-16), and any long
     * download or upload behind any Hohenheim went the same way. It bounds silence now, as it did for event streams
     * alone before, so a backend that answers nothing still gets its 504 after the same 30 s.
     */
    static final int DEFAULT_REQUEST_TIMEOUT_MS = UpstreamSettings.DEFAULT_REQUEST_TIMEOUT_SECONDS * 1000;

    /** {@link #DEFAULT_REQUEST_TIMEOUT_MS}, unless a test lowered it (SiteDispatcher's seam); read at a route build. */
    private static volatile int defaultRequestTimeoutMs = DEFAULT_REQUEST_TIMEOUT_MS;

    final SiteRequestHandler handler;
    /**
     * The site this route serves, read from its domain row: a handler built as a lambda knows no site id of its own
     * ({@link SiteRequestHandler#getSiteId()} is -1 there). -1 for a route without a domain row.
     */
    final int siteId;
    final String siteName;
    final @Nullable String hostPattern;
    final String path;
    final boolean stripPath;
    final boolean forceSsl;
    /**
     * Whether the global force_https applies here: a pattern, or an exact name a working (loaded) certificate covers.
     */
    final boolean globalForce;
    final int requestDelayMs;
    /** The whole-request limit the address sets, Undertow's max request time; -1 for none (set to 0, or unset). */
    final int requestTimeoutMs;
    /** The silence after which an exchange is cut (ExchangeIdleTimeout); 0 = none. */
    final int idleTimeoutMs;
    /** The silence after which an event stream is cut, which no whole-request limit ends (asksForEventStream). */
    final int streamSilenceMs;
    final boolean hstsEnabled;
    final boolean hstsSubdomains;
    final List<HeaderRule> customHeaders;
    final List<HeaderRule> responseHeaders;
    final List<String> listenOnAddresses;

    // Per-site auth provider gate (identity-level; null when the site has no provider).
    final @Nullable SiteAuthGate authGate;
    final @Nullable String authProviderName;

    // Access list enforcement: the compiled rule tree, or null when the site has no list.
    final @Nullable AccessRuleTree accessTree;

    // Protected-path guards, longest path first; every guard covering a request's path
    // must ALSO pass (additive on top of the site's own list). Never routes: see
    // ProtectedPathModel.
    final List<PathGuard> pathGuards;

    // The site's own redirects, answered before its gates and handler (SiteRedirectModel).
    final List<SiteRedirect> redirects;

    // Credential carriers a Hohenheim gate on this route consumes itself; the forwarding stage
    // strips them so the upstream never receives Hohenheim's own authentication material.
    final boolean ownsAuthorizationHeader;
    final boolean ownsPersistentCookie;

    /** What the route tells browsers: which websites may read its answers, how long its files may be kept. */
    final SharingAnswers sharing;

    /** How much one visitor may ask of the route's site. */
    final VisitorLimit visitorLimit;

    /** When this route stops answering, null for never: the end of a moved app's forward (MovedAppForward). */
    final @Nullable Instant until;

    /** One guarded prefix and the tree it enforces. */
    record PathGuard(String path, AccessRuleTree tree) {

        boolean covers(String requestPath) {
            return pathCovers(this.path, requestPath);
        }
    }

    RouteEntry(SiteRequestHandler handler, String siteName, Row domain,
               @Nullable AccessRuleTree accessTree, List<PathGuard> pathGuards, List<SiteRedirect> redirects,
               Map<String, Object> siteSettings, @Nullable SiteAuthGate authGate,
               @Nullable String authProviderName, boolean globalForce) {
        this(handler, siteName, domain, accessTree, pathGuards, redirects, siteSettings, authGate, authProviderName,
            globalForce, null);
    }

    /**
     * AIDEV-NOTE: a route with an end passes a moved app's visitors on (MovedAppForward), and the server it passes them
     * to shapes the request and its answer by the same hostname entry it holds: so this route strips no path prefix,
     * adds no request or response header and answers no sharing. Shaping here too sent a prefix entry's request on
     * without its prefix, answered there by the plain entry, and stamped both entries' response headers on it.
     *
     * @param until when the route stops answering, null for never
     */
    RouteEntry(SiteRequestHandler handler, String siteName, Row domain,
               @Nullable AccessRuleTree accessTree, List<PathGuard> pathGuards, List<SiteRedirect> redirects,
               Map<String, Object> siteSettings, @Nullable SiteAuthGate authGate,
               @Nullable String authProviderName, boolean globalForce, @Nullable Instant until) {
        this.until = until;
        Row shaping = until == null ? domain : null;
        this.handler = handler;
        Integer domainSiteId = domain != null ? domain.get(SiteDomainModel.SITE_ID) : null;
        this.siteId = domainSiteId != null ? domainSiteId : handler.getSiteId();
        this.globalForce = globalForce;
        this.siteName = siteName;
        this.hostPattern = domain != null ? domain.get(SiteDomainModel.HOSTNAME) : null;
        this.authGate = authGate;
        this.authProviderName = authProviderName;

        this.path = SiteDispatcher.normalizeRoutePath(
            domain != null ? domain.get(SiteDomainModel.PATH) : null);
        this.stripPath = shaping != null && Boolean.TRUE.equals(shaping.get(SiteDomainModel.STRIP_PATH));
        this.forceSsl = domain != null && Boolean.TRUE.equals(domain.get(SiteDomainModel.FORCE_SSL));
        this.requestDelayMs = parsePositiveInt(
            siteSettings != null ? siteSettings.get(UpstreamSettings.DELAY) : null);
        Object requestTimeout = siteSettings != null ? siteSettings.get(UpstreamSettings.REQUEST_TIMEOUT) : null;
        int requestSeconds = requestTimeout instanceof Number number ? number.intValue() : -1;
        int idleMs = parseIdleTimeout(siteSettings != null ? siteSettings.get(UpstreamSettings.IDLE_TIMEOUT) : null);
        if (requestSeconds > 0) {
            this.requestTimeoutMs = requestSeconds * 1000;
            this.idleTimeoutMs = idleMs;
            this.streamSilenceMs = idleMs > 0 ? Math.min(idleMs, this.requestTimeoutMs) : this.requestTimeoutMs;
        } else {
            // 0 removes every limit but the idle time; unset (or a stored negative) bounds silence by default.
            this.requestTimeoutMs = -1;
            this.idleTimeoutMs = requestSeconds == 0 || idleMs > 0 ? idleMs : defaultRequestTimeoutMs;
            this.streamSilenceMs = this.idleTimeoutMs;
        }
        this.hstsEnabled = domain != null && Boolean.TRUE.equals(domain.get(SiteDomainModel.HSTS_ENABLED));
        this.hstsSubdomains = domain != null && Boolean.TRUE.equals(domain.get(SiteDomainModel.HSTS_SUBDOMAINS));
        this.customHeaders = parseHeaderRules(shaping != null ? shaping.get(SiteDomainModel.CUSTOM_HEADERS) : null);
        this.responseHeaders = parseHeaderRules(
            shaping != null ? shaping.get(SiteDomainModel.RESPONSE_HEADERS) : null);
        this.listenOnAddresses = ListenerAddressMatcher.parse(
            domain != null ? domain.get(SiteDomainModel.LISTEN_ON) : null);
        this.sharing = SharingAnswers.of(until == null ? siteSettings : null);
        // A moved app's forward keeps the address's own limits: they shape no request, and this server passes it on.
        this.visitorLimit = new VisitorLimit(this.siteId, siteSettings);

        // AIDEV-NOTE: a NULL/blank satisfy column must never disable the list.
        // hasAccessList() used to be "satisfy != null", so one nullable column
        // switched off ALL of the control. The ROW is the operator's statement that
        // this site is guarded; the compile folds an absent satisfy to the default.
        this.accessTree = accessTree;
        this.pathGuards = pathGuards;
        this.redirects = redirects;

        boolean authorization = authGate instanceof CredentialOwner owner && owner.ownsAuthorizationHeader();
        boolean persistent = authGate instanceof CredentialOwner holder && holder.ownsPersistentCookie();
        if (accessTree != null) {
            authorization |= accessTree.ownsAuthorizationHeader();
            persistent |= accessTree.ownsPersistentCookie();
        }
        for (PathGuard guard : pathGuards) {
            authorization |= guard.tree().ownsAuthorizationHeader();
            persistent |= guard.tree().ownsPersistentCookie();
        }
        this.ownsAuthorizationHeader = authorization;
        this.ownsPersistentCookie = persistent;
    }

    boolean hasAccessList() {
        return this.accessTree != null;
    }

    /** Whether evaluating this route's access control must run off the I/O thread. */
    boolean accessListBlocks() {
        if (this.accessTree != null && this.accessTree.needsBlockingEvaluation()) {
            return true;
        }
        for (PathGuard guard : this.pathGuards) {
            if (guard.tree().needsBlockingEvaluation()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Prefix match with segment boundaries: /api matches /api and /api/x, never /apix.
     */
    boolean matchesPath(String requestPath) {
        return pathCovers(this.path, requestPath);
    }

    /** THE segment-boundary prefix rule, shared with the protected-path guards. */
    static boolean pathCovers(@Nullable String path, String requestPath) {
        if (path == null) return true;
        return requestPath.equals(path) || requestPath.startsWith(path + "/");
    }

    int pathLength() {
        return path == null ? 0 : path.length();
    }

    /**
     * Whether the route answers a request on this listener now.
     *
     * AIDEV-NOTE: a route with an end ({@link #until}) stops answering the moment it passes, so the name falls to
     * what an unknown name answers without waiting for the reload its end schedules.
     */
    boolean acceptsListener(String listenerIp) {
        return (this.until == null || Now.instant().isBefore(this.until))
            && ListenerAddressMatcher.matches(listenOnAddresses, listenerIp);
    }

    /** @param millis the default request timeout the next route build reads; 0 or less restores the real one */
    static void overrideDefaultRequestTimeoutForTests(int millis) {
        defaultRequestTimeoutMs = millis > 0 ? millis : DEFAULT_REQUEST_TIMEOUT_MS;
    }

    /** idle_timeout site setting in seconds: absent, 0 or negative = no idle limit. */
    private static int parseIdleTimeout(Object value) {
        if (value instanceof Number number && number.intValue() > 0) {
            return number.intValue() * 1000;
        }
        return 0;
    }

    private static int parsePositiveInt(Object value) {
        if (value instanceof Integer integer && integer > 0) {
            return integer;
        }

        if (value instanceof Number number) {
            int intValue = number.intValue();
            return Math.max(intValue, 0);
        }

        return 0;
    }

    private static List<HeaderRule> parseHeaderRules(Object value) {
        if (value == null) {
            return List.of();
        }

        List<HeaderRule> result = new ArrayList<>();

        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    result.add(new HeaderRule(String.valueOf(entry.getKey()),
                        entry.getValue() != null ? String.valueOf(entry.getValue()) : ""));
                }
            }
        } else if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    Object name = map.get("name");
                    if (name != null && !String.valueOf(name).isBlank()) {
                        Object headerValue = map.get("value");
                        result.add(new HeaderRule(String.valueOf(name),
                            headerValue != null ? String.valueOf(headerValue) : ""));
                    }
                }
            }
        }

        return List.copyOf(result);
    }
}
