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

    /** Default absolute request lifetime for proxied exchanges. */
    static final int DEFAULT_REQUEST_TIMEOUT_MS = 30_000;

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
    final int requestTimeoutMs;
    /** The idle time after which an exchange on which no byte moved is cut; 0 = none (ExchangeIdleTimeout). */
    final int idleTimeoutMs;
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

    /** @param until when the route stops answering, null for never */
    RouteEntry(SiteRequestHandler handler, String siteName, Row domain,
               @Nullable AccessRuleTree accessTree, List<PathGuard> pathGuards, List<SiteRedirect> redirects,
               Map<String, Object> siteSettings, @Nullable SiteAuthGate authGate,
               @Nullable String authProviderName, boolean globalForce, @Nullable Instant until) {
        this.until = until;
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
        this.stripPath = domain != null && Boolean.TRUE.equals(domain.get(SiteDomainModel.STRIP_PATH));
        this.forceSsl = domain != null && Boolean.TRUE.equals(domain.get(SiteDomainModel.FORCE_SSL));
        this.requestDelayMs = parsePositiveInt(
            siteSettings != null ? siteSettings.get(UpstreamSettings.DELAY) : null);
        this.requestTimeoutMs = parseRequestTimeout(
            siteSettings != null ? siteSettings.get(UpstreamSettings.REQUEST_TIMEOUT) : null);
        this.idleTimeoutMs = parseIdleTimeout(
            siteSettings != null ? siteSettings.get(UpstreamSettings.IDLE_TIMEOUT) : null);
        this.hstsEnabled = domain != null && Boolean.TRUE.equals(domain.get(SiteDomainModel.HSTS_ENABLED));
        this.hstsSubdomains = domain != null && Boolean.TRUE.equals(domain.get(SiteDomainModel.HSTS_SUBDOMAINS));
        this.customHeaders = parseHeaderRules(domain != null ? domain.get(SiteDomainModel.CUSTOM_HEADERS) : null);
        this.responseHeaders = parseHeaderRules(domain != null ? domain.get(SiteDomainModel.RESPONSE_HEADERS) : null);
        this.listenOnAddresses = ListenerAddressMatcher.parse(
            domain != null ? domain.get(SiteDomainModel.LISTEN_ON) : null);
        this.sharing = SharingAnswers.of(siteSettings);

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

    /**
     * request_timeout site setting in seconds: absent/negative = 30s default,
     * 0 = unlimited (streaming/gRPC/WebSocket sites).
     */
    private static int parseRequestTimeout(Object value) {
        if (value instanceof Number number) {
            int seconds = number.intValue();
            if (seconds == 0) return -1;
            if (seconds > 0) return seconds * 1000;
        }
        return DEFAULT_REQUEST_TIMEOUT_MS;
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
