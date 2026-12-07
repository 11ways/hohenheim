package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.AttentionSubject;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.proxy.OutsideRotation;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.proxy.RoutingProblem;
import be.elevenways.hohenheim.server.proxy.SiteDispatcher;
import be.elevenways.hohenheim.server.proxy.StreamBindFailure;
import be.elevenways.hohenheim.server.sitetype.SiteHealth;
import be.elevenways.hohenheim.server.tls.AcmeService;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.tls.CertificateExpiry;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static be.elevenways.hohenheim.server.cms.AttentionItems.item;
import static be.elevenways.hohenheim.server.cms.AttentionItems.literal;
import static be.elevenways.hohenheim.HohenheimSlugs.ADMIN;

/**
 * The PROXY role's attention items: certificates, listeners, force-SSL, site health, routing and a log rotated twice.
 *
 * Every projection reads in-memory proxy state or stored rows; nothing here dials an upstream.
 * The collectors are public so a test proves each projection directly, positive and negative,
 * instead of asserting against whatever the whole dashboard happens to hold.
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class ProxyAttention {

    private ProxyAttention() {
    }

    /**
     * A dead or degraded proxy listener, REGARDLESS of force_ssl population. The Aug 04
     * 2026 port-443 outage stayed invisible for six days partly because the only listener
     * attention item required force_ssl sites; this one fires on listener state alone.
     *
     * AIDEV-NOTE: a failed HTTPS listener is the ROOT of every site sent to HTTPS refusing plain HTTP: it is about the
     * installation's HTTPS ({@link AttentionSubject#httpsTermination()}), which those sites' verdicts name as their
     * cause, says what it holds back, and {@link #httpsUnavailableWithForceSsl} stays silent while it does, so the one
     * cause is one item.
     */
    public static void failedProxyListeners(List<AttentionItem> items) {
        var proxy = ServerMain.getProxyServer();
        if (proxy == null) return;
        if (proxy.getHttpState() == ProxyServer.State.FAILED) {
            items.add(item(AttentionSeverity.ERROR, "sitemap",
                HohenheimMicrocopy.ATTENTION_TITLE.of("proxy_http_listener"),
                proxy.getHttpFailure(),
                CmsRoutes.list(ADMIN, SettingsPage.DEFAULT_SLUG),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_settings")));
        }
        if (proxy.getHttpsState() == ProxyServer.State.FAILED) {
            items.add(item(AttentionSeverity.ERROR, "certificate",
                HohenheimMicrocopy.ATTENTION_TITLE.of("proxy_https_listener"),
                proxy.getHttpsFailure(),
                CmsRoutes.list(ADMIN, HohenheimSlugs.CERTIFICATES),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_certificates"))
                .about(AttentionSubject.httpsTermination(), refusedOverHttp(proxy)));
        } else if (httpsDegraded(proxy)) {
            // Partial mode: passthrough listens but termination failed, so the listener
            // reads healthy while every force_ssl vhost answers 503.
            items.add(item(AttentionSeverity.ERROR, "certificate",
                HohenheimMicrocopy.ATTENTION_TITLE.of("proxy_https_degraded"),
                literal(proxy.getHttpsFailureReason()),
                CmsRoutes.list(ADMIN, HohenheimSlugs.CERTIFICATES),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_certificates"))
                .about(AttentionSubject.httpsTermination(), refusedOverHttp(proxy)));
        }
        // A stream port the proxy could not open forwards nothing: which port, who holds it and what to do.
        for (StreamBindFailure failure : proxy.getStreamFailures()) {
            String name = AppDirectory.nameOfSite(failure.siteId(), failure.name());
            items.add(item(AttentionSeverity.ERROR, "sitemap",
                HohenheimMicrocopy.ATTENTION_TITLE.of("stream_not_forwarding").withArg("name", name)
                    .withArg("port", String.valueOf(failure.port())),
                failure.words(),
                SiteParts.recordRoute(ADMIN, failure.siteId()),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_fix_on").withArg("name", name)));
        }
    }

    /** @return whether the HTTPS listener runs while its termination failed (passthrough only) */
    private static boolean httpsDegraded(@NonNull ProxyServer proxy) {
        return proxy.getHttpsState() == ProxyServer.State.RUNNING && proxy.getHttpsFailureReason() != null;
    }

    /**
     * Let's Encrypt is off here, so no site's certificate is requested on its own: one quiet line on this server's
     * page naming the setting and the assistant's tool that switch it on. Never changed by this; it only says so.
     *
     * AIDEV-NOTE: install-host.sh leaves it off by design where no admin e-mail was given (Let's Encrypt asks one for
     * its account), and a fresh server then said nothing of it (found 2026-12-07).
     */
    public static void letsEncryptOff(@NonNull List<AttentionItem> items) {
        if (HohenheimSettings.isOn(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED)) {
            return;
        }
        Row server = Models.get(HostModel.class).findById(HostModel.localHostId());
        if (server == null) {
            return;
        }
        HohenheimSettingsSections section = HohenheimSettingsSections.offering(HohenheimSettings.Ssl.GROUP);
        items.add(item(AttentionSeverity.INFO, "certificate",
            HohenheimMicrocopy.ATTENTION_TITLE.of("lets_encrypt_off").withArg("server", ServerPrograms.nameOf(server)),
            HohenheimMicrocopy.ATTENTION_DETAIL.of("lets_encrypt_off")
                .withArg("setting", HohenheimSettings.Ssl.LETSENCRYPT_ENABLED.getInputName())
                .withArg("email", HohenheimSettings.Ssl.LETSENCRYPT_EMAIL.getInputName())
                .withArg("tool", section.writeTool()),
            CmsRoutes.settingsAnchor(ADMIN, SettingsPage.DEFAULT_SLUG, section.anchorOf(HohenheimSettings.Ssl.GROUP)),
            HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_settings"))
            .about(AttentionSubject.host(server.get(HostModel.ID)), null));
    }

    /**
     * HTTPS cannot be served while sites are sent to HTTPS: those sites answer plain HTTP with an error page (the
     * fail-closed force_ssl gate in SiteDispatcher), so the operator must SEE it instead of a control that silently
     * stopped mattering. The detail says why nothing can be served; what it holds back names each site by what sends it
     * to HTTPS (its own Force HTTPS, or the global setting), never claiming a site forces what the setting forces.
     *
     * AIDEV-NOTE: raised only while no listener item speaks: with the listener failed or degraded, that item is the
     * root and names the same sites. What remains is a listener with nothing to terminate with: no certificate could
     * be loaded.
     */
    public static void httpsUnavailableWithForceSsl(List<AttentionItem> items) {
        var proxy = ServerMain.getProxyServer();
        if (proxy == null || proxy.isHttpsTerminationAvailable()
                || proxy.getHttpState() != ProxyServer.State.RUNNING
                || proxy.getHttpsState() == ProxyServer.State.FAILED || httpsDegraded(proxy)) {
            return;
        }
        Microcopy refused = refusedOverHttp(proxy);
        if (refused == null) {
            return;
        }
        long served = Models.get(CertificateModel.class).find()
            .where(CertificateModel.servedCriteria()).count();
        items.add(item(AttentionSeverity.ERROR, "certificate",
            HohenheimMicrocopy.ATTENTION_TITLE.of("https_unavailable"),
            served == 0 ? HohenheimMicrocopy.ATTENTION_DETAIL.of("https_no_certificate")
                : HohenheimMicrocopy.ATTENTION_DETAIL.of("https_certificates_unloaded").withArg("count", served),
            CmsRoutes.list(ADMIN, HohenheimSlugs.CERTIFICATES),
            HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_certificates"))
            .about(AttentionSubject.httpsTermination(), refused));
    }

    /**
     * @return whose visitors get an error page over plain HTTP while HTTPS cannot be served, each named by what sends
     *         it to HTTPS; null when no site is sent there or plain HTTP is not served at all
     */
    private static @Nullable Microcopy refusedOverHttp(@NonNull ProxyServer proxy) {
        if (proxy.getHttpState() != ProxyServer.State.RUNNING) {
            return null;
        }
        SiteDispatcher.ForcedSites forced = proxy.getDispatcher().forcedSites();
        String own = appNames(forced.own());
        String bySetting = appNames(forced.bySetting());
        if (forced.isEmpty()) {
            return null;
        }
        if (forced.bySetting().isEmpty()) {
            return HohenheimMicrocopy.ATTENTION_DETAIL.of("https_refused_forced").withArg("sites", own);
        }
        return forced.own().isEmpty() ? HohenheimMicrocopy.ATTENTION_DETAIL.of("https_refused_setting")
            .withArg("sites", bySetting)
            : HohenheimMicrocopy.ATTENTION_DETAIL.of("https_refused_both").withArg("forced", own)
                .withArg("sent", bySetting);
    }

    /**
     * One item per name that forces HTTPS while no working certificate covers it: its visitors get an error page
     * (a 503, or a redirect into a handshake with no certificate for the name). New names are no longer forced before
     * a certificate works (ForceSslLatch), so this finds what earlier rows and explicit choices left behind.
     *
     * AIDEV-NOTE: silent while HTTPS termination is down: {@link #httpsUnavailableWithForceSsl} then names every
     * refusing site at once, and repeating each name would bury the cause.
     */
    public static void forcedWithoutCertificate(List<AttentionItem> items) {
        if (!AppHealth.httpsTerminates()) {
            return;
        }
        Set<String> working = AppHealth.workingNames();
        for (Row domain : Models.get(SiteDomainModel.class).find()
                .where(SiteDomainModel.FORCE_SSL.eq(true)).all()) {
            String hostname = domain.get(SiteDomainModel.HOSTNAME);
            if (!SiteDomainModel.MATCH_EXACT.equals(
                    SiteDomainModel.effectiveMatchType(hostname, domain.get(SiteDomainModel.MATCH_TYPE)))
                    || CertificateCoverage.covers(working, hostname)) {
                continue;
            }
            Row site = Models.get(SiteModel.class).findById(domain.get(SiteDomainModel.SITE_ID));
            if (site == null || !Boolean.TRUE.equals(site.get(SiteModel.ENABLED))
                    || site.get(SiteModel.DELETED_AT) != null) {
                continue;
            }
            // The address is the root of its site's error page (the site verdict's cause), so that item folds here.
            items.add(item(AttentionSeverity.ERROR, "lock",
                HohenheimMicrocopy.ATTENTION_TITLE.of("forced_without_certificate").withArg("hostname", hostname),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("forced_without_certificate"),
                SiteParts.recordRoute(ADMIN, site.get(SiteModel.ID)),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_fix_on").withArg("name", AppDirectory.nameOf(site)))
                .about(AttentionSubject.address(domain.get(SiteDomainModel.ID)), null));
        }
    }

    /**
     * Protected paths on live sites whose access list lets every visitor through: they read as protection and guard
     * nothing. New writes cannot create one ({@link ProtectedPathInvariant}); these are the ones stored before.
     */
    public static void openProtectedPaths(List<AttentionItem> items) {
        for (Row path : Models.get(ProtectedPathModel.class).find().all()) {
            Row site = Models.get(SiteModel.class).findById(path.get(ProtectedPathModel.SITE_ID));
            if (site == null || !Boolean.TRUE.equals(site.get(SiteModel.ENABLED))
                    || site.get(SiteModel.DELETED_AT) != null || !ProtectedPathInvariant.isOpen(path)) {
                continue;
            }
            items.add(item(AttentionSeverity.ERROR, "lock-open",
                HohenheimMicrocopy.ATTENTION_TITLE.of("open_protected_path")
                    .withArg("path", path.get(ProtectedPathModel.PATH)).withArg("site", AppDirectory.nameOf(site)),
                HohenheimMicrocopy.ATTENTION_DETAIL.of("open_protected_path"),
                CmsRoutes.detail(ADMIN, HohenheimSlugs.PROTECTED_PATHS, path.get(ProtectedPathModel.ID)),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_protect_path")
                    .withArg("path", path.get(ProtectedPathModel.PATH))));
        }
    }

    /**
     * Working certificates that expire within the expiry alert's window ({@code CERT_EXPIRING}, the same rows the alert
     * fires for): an upload never renews itself and a Let's Encrypt certificate this close is one whose renewal is
     * stuck, so the condition stays here until it is renewed or replaced, where the alert said it once. A failed one
     * is {@link #errorCertificates}'s item.
     */
    public static void expiringCertificates(List<AttentionItem> items) {
        Instant cutoff = Now.instant().plus(AcmeService.EXPIRY_ALERT_DAYS, ChronoUnit.DAYS);
        for (Row cert : Models.get(CertificateModel.class).findExpiringSoon(cutoff)) {
            Instant expires = cert.get(CertificateModel.EXPIRES_ON);
            if (expires == null || !CertificateModel.STATUS_ACTIVE.equals(cert.get(CertificateModel.STATUS))) {
                continue;
            }
            String renewalError = cert.get(CertificateModel.RENEWAL_ERROR);
            boolean renews = Boolean.TRUE.equals(cert.get(CertificateModel.AUTO_RENEW))
                && CertificateModel.PROVIDER_LETSENCRYPT.equals(cert.get(CertificateModel.PROVIDER));
            Microcopy detail = renewalError != null && !renewalError.isBlank()
                ? HohenheimMicrocopy.ATTENTION_DETAIL.of("certificate_renewal_failing").withArg("reason", renewalError)
                : HohenheimMicrocopy.ATTENTION_DETAIL.of(renews ? "certificate_renewal_late"
                    : "certificate_never_renews");
            AttentionSeverity severity = CertificateExpiry.daysLeft(expires) < 0 ? AttentionSeverity.ERROR
                : AttentionSeverity.WARNING;
            items.add(item(severity, "certificate",
                HohenheimMicrocopy.ATTENTION_TITLE.of("certificate_expiring")
                    .withArg("name", cert.get(CertificateModel.NICE_NAME))
                    .withArg("expiry", CertificateExpiry.inSentence(expires)),
                detail,
                CmsRoutes.detail(ADMIN, HohenheimSlugs.CERTIFICATES, cert.get(CertificateModel.ID)),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_certificate")));
        }
    }

    /** Certificates whose last renewal failed, linked to their detail page. */
    public static void errorCertificates(List<AttentionItem> items) {
        List<Row> rows = Models.get(CertificateModel.class).find()
            .where(CertificateModel.STATUS.eq(CertificateModel.STATUS_ERROR))
            .all();
        for (Row row : rows) {
            items.add(item(AttentionSeverity.ERROR, "certificate",
                HohenheimMicrocopy.ATTENTION_TITLE.of("certificate")
                    .withArg("name", row.get(CertificateModel.NICE_NAME)),
                literal(row.get(CertificateModel.RENEWAL_ERROR)),
                CmsRoutes.detail(ADMIN, HohenheimSlugs.CERTIFICATES, row.get(CertificateModel.ID)),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_certificate")));
        }
    }

    /**
     * Enabled sites whose live handler reports DOWN or DEGRADED (the handler's own health, no probe), each worded like
     * every other item: what visitors get, why in the app verdict's own words, and the way to the site.
     *
     * AIDEV-NOTE: a site the proxy turns away over its settings is DOWN too, and its routing-problem item already says
     * so with the proxy's own reason; it is not drawn twice. A down site's detail is its verdict's reason
     * ({@link AppHealth}, an error page at that point), so the band and the site's problem band give the same reason;
     * a verdict with no reason of its own, and a degraded site, read the item's plain sentence. A site names the cause
     * its verdict names (the host holding its app back, its workload that does not run, its address forced to HTTPS
     * without a certificate), so the dashboard folds it under that record's own item while that item is shown.
     */
    static void unhealthySites(List<AttentionItem> items) {
        var proxy = ServerMain.getProxyServer();
        if (proxy == null) {
            return;
        }
        Set<Integer> refused = new HashSet<>();
        for (RoutingProblem problem : proxy.getDispatcher().routingProblems()) {
            if (problem.reason().refusesEveryVisitor()) {
                refused.add(problem.siteId());
            }
        }
        List<Row> sites = Models.get(SiteModel.class).find()
            .where(SiteModel.ENABLED.eq(true))
            .all();
        for (Row site : sites) {
            Integer siteId = site.get(SiteModel.ID);
            if (siteId == null || refused.contains(siteId)) {
                continue;
            }
            SiteHealth health = proxy.getDispatcher().healthOf(siteId);
            if (health == SiteHealth.DOWN || health == SiteHealth.DEGRADED) {
                boolean down = health == SiteHealth.DOWN;
                String key = down ? "site_down" : "site_degraded";
                AppHealth.Verdict verdict = down ? AppHealth.siteReading(site) : null;
                Microcopy reason = verdict != null ? verdict.health().detail() : null;
                items.add(item(down ? AttentionSeverity.ERROR : AttentionSeverity.WARNING, "globe",
                    HohenheimMicrocopy.ATTENTION_TITLE.of(key).withArg("name", AppDirectory.nameOf(site)),
                    reason != null ? reason : HohenheimMicrocopy.ATTENTION_DETAIL.of(key),
                    SiteParts.recordRoute(ADMIN, siteId),
                    HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_app").withArg("name", AppDirectory.nameOf(site)))
                    .causedBy(verdict != null ? verdict.cause() : null));
            }
        }
    }

    /** The running proxy's routing problems; nothing when no proxy runs in this process. */
    public static void routingProblems(List<AttentionItem> items) {
        var proxy = ServerMain.getProxyServer();
        if (proxy == null) {
            return;
        }
        routingProblems(items, proxy.getDispatcher().routingProblems());
    }

    /**
     * One item per enabled site the last route load could not route as configured.
     *
     * AIDEV-NOTE: these used to reach the log only, so an enabled site could vanish from
     * routing (every hostname it owns answering 404) or answer 503 for every request while
     * this panel said "All clear". The two shapes get different titles off
     * {@link RoutingProblem.Reason#unrouted()}; missing from routing or refusing every visitor is an error (the
     * site's verdict is broken either way), refusing only some requests a warning. The detail sentence is keyed by
     * the reason's own name under the {@code routing_problem} scope, so the reason vocabulary keeps its one home on
     * the enum; RoutingProblemsTest binds every member to a shipped sentence in en and nl.
     *
     * @param problems the dispatcher's recorded problems, injectable so the projection is testable
     */
    public static void routingProblems(@NonNull List<AttentionItem> items,
                                       @NonNull List<RoutingProblem> problems) {
        for (RoutingProblem problem : problems) {
            boolean unrouted = problem.reason().unrouted();
            String name = AppDirectory.nameOfSite(problem.siteId(), problem.siteName());
            // A site that turns every visitor away is as broken as one missing from routing (its app row's glyph).
            boolean broken = unrouted || problem.reason().refusesEveryVisitor();
            items.add(item(broken ? AttentionSeverity.ERROR : AttentionSeverity.WARNING, "route",
                HohenheimMicrocopy.ATTENTION_TITLE.of(unrouted ? "site_unrouted" : "site_refusing")
                    .withArg("name", name),
                reasonOf(problem),
                SiteParts.recordRoute(ADMIN, problem.siteId()),
                HohenheimMicrocopy.ATTENTION_ACTION.of("act_fix_on").withArg("name", name)));
        }
    }

    /**
     * A log Hohenheim rotates by day that another program rotates too (an older install's logrotate rule): the lines
     * that rotation copies away never reach a day the Access log tab reads. Hohenheim does not own that rule, so the
     * item names the file to remove, or says to find it when no rule could be read.
     */
    public static void outsideLogRotations(@NonNull List<AttentionItem> items) {
        for (OutsideRotation.Finding found : OutsideRotation.found()) {
            Microcopy detail = found.rule() == null
                ? HohenheimMicrocopy.ATTENTION_DETAIL.of("outside_log_rotation_unnamed")
                : HohenheimMicrocopy.ATTENTION_DETAIL.of("outside_log_rotation")
                    .withArg("rule", found.rule().toString());
            items.add(item(AttentionSeverity.WARNING, "file-lines",
                HohenheimMicrocopy.ATTENTION_TITLE.of("outside_log_rotation").withArg("file", found.log().toString()),
                detail.withArg("copy", found.copy())));
        }
    }

    /** @return these sites by the names of the apps they belong to ({@link AppDirectory#nameOf}), joined */
    private static @NonNull String appNames(@NonNull List<Integer> siteIds) {
        List<String> names = new ArrayList<>(siteIds.size());
        for (int siteId : siteIds) {
            names.add(AppDirectory.nameOfSite(siteId, "#" + siteId));
        }
        return String.join(", ", names);
    }

    /** The localized sentence for a problem's reason, carrying its specific cause (in words when it has them). */
    static @NonNull Microcopy reasonOf(@NonNull RoutingProblem problem) {
        Microcopy sentence = HohenheimMicrocopy.ROUTING_PROBLEM.of(problem.reason().name().toLowerCase(Locale.ROOT));
        // Words when the problem has them, else its technical detail as the text it is.
        return problem.cause() != null ? sentence.withArg("detail", problem.cause())
            : sentence.withArg("detail", problem.detail() != null ? problem.detail() : "-");
    }
}
