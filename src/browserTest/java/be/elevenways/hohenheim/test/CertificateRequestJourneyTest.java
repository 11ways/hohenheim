package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.cms.CertificateOperations;
import be.elevenways.hohenheim.server.dns.DelegationCheck;
import be.elevenways.hohenheim.server.dns.DelegationLookup;
import be.elevenways.hohenheim.server.dns.SystemDelegationLookup;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.tls.AcmeProblem;
import be.elevenways.hohenheim.server.tls.CertificateOrderBudget;
import be.elevenways.hohenheim.server.tls.HostnameReach;
import be.elevenways.hohenheim.test.tls.FakeAcmeServer;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.http.RateLimitMiddleware;
import be.elevenways.zenit.server.operation.CallerBudgets;
import be.elevenways.zenit.test.support.OutboundFixture;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.xbill.DNS.SimpleResolver;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Getting a Let's Encrypt certificate from the admin: offered dead while Let's Encrypt is off, refused before any
 * order when the name's own nameservers say it points elsewhere or do not agree, never on what a resolver's cache
 * still holds, the typed input kept, a refused order costing nothing, and failures told as sentences.
 *
 * AIDEV-NOTE: nothing here reaches Let's Encrypt: every step is refused before AcmeService places an order. The
 * name's nameservers are two loopback servers (127.0.0.1 and 127.0.0.2 on one port) its parent delegates to.
 *
 * @author Jelle De Loecker
 * @since  0.2.0
 */
class CertificateRequestJourneyTest extends HohenheimTestBase {

    private static ProxyServer adoptedProxy;

    @BeforeAll
    static void adoptProxy() {
        if (ServerMain.getProxyServer() == null) {
            adoptedProxy = new ProxyServer();
            ServerMain.adoptProxyServer(adoptedProxy);
        }
    }

    @AfterAll
    static void detachProxy() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, true);
        if (adoptedProxy != null) {
            ServerMain.adoptProxyServer(null);
        }
    }

    @Test
    void aCertificateIsRequestedOnlyWhenItCanWork() throws Exception {
        var servers = Models.get(HostModel.class);
        Row local = servers.findById(HostModel.localHostId());
        String declared = local.get(HostModel.PUBLIC_IPV4);
        DelegationLookup lookupWas = DelegationLookup.SEAM.installed();
        FakeNameserver ns1 = null;
        FakeNameserver ns2 = null;
        FakeNameserver parent = null;
        FakeNameserver stub = null;
        try {
            // 1. Let's Encrypt is switched off: the certificate list offers the request dead, with the reason, and a
            //    submit is refused before anything is written.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, false);
            // The shipped sentence is "Let's Encrypt is switched off in Settings."; its apostrophe is escaped on the
            // page.
            String disabled = "is switched off in Settings";
            assertThat(adminGet("/admin/" + HohenheimSlugs.CERTIFICATES).body())
                .as("step 1: the request is offered with the reason it cannot run").contains(disabled);
            HttpResponse<String> off = request("off.request-journey.test");
            assertThat(off.statusCode()).as("step 1: a submit while off is refused").isGreaterThanOrEqualTo(400);
            assertThat(certificateNamed("off.request-journey.test")).as("step 1: and no order was written").isNull();
            // 2. Switched on, a name its own nameservers say points to an address this host does not declare is refused
            //    before an order, with where it points, and the typed name is kept in the redrawn input.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, true);
            local.set(HostModel.PUBLIC_IPV4, "203.0.113.10");
            servers.save(local);
            ns1 = FakeNameserver.started();
            ns2 = FakeNameserver.startedOn("127.0.0.2", ns1.port());
            parent = FakeNameserver.parent("test", "request-journey.test", Map.of(
                "ns1.request-journey.test", "127.0.0.1", "ns2.request-journey.test", "127.0.0.2"));
            FakeDelegationLookup lookup = new FakeDelegationLookup(ns1.port());
            lookup.parents = List.of(parent.address());
            DelegationLookup.SEAM.install(lookup);
            // The order budget is spent to its last order: a refusal that spent one would leave none.
            AccessContext operator = TenantConduits.operator();
            for (int earlier = 1; earlier < CertificateOrderBudget.OPERATOR.requests(); earlier++) {
                CallerBudgets.spend(CertificateOrderBudget.OPERATOR, operator, "test:spent_by_earlier_orders");
            }
            String elsewhereName = "elsewhere.request-journey.test";
            for (FakeNameserver ns : List.of(ns1, ns2)) {
                ns.serveAddresses("request-journey.test", 1, Map.of(elsewhereName, "198.51.100.7"));
            }
            HttpResponse<String> elsewhere = request(elsewhereName);
            assertThat(elsewhere.statusCode()).as("step 2: refused as input").isEqualTo(422);
            assertThat(elsewhere.body()).as("step 2: naming each nameserver with where it says the name points")
                .contains(elsewhereName + " does not point here yet; its nameservers answer ns")
                .contains("ns1.request-journey.test: 198.51.100.7").contains("ns2.request-journey.test: 198.51.100.7");
            assertThat(elsewhere.body()).as("step 2: the refusal says what is left of the hour's orders (R17B N1)")
                .contains("certificate orders of the hour are left; the next is possible now.");
            assertThat(elsewhere.body()).as("step 2: the typed name is redrawn").contains(elsewhereName);
            assertThat(certificateNamed(elsewhereName)).as("step 2: and no order was written").isNull();

            // 2b. A name whose nameservers both answer this host while the host's resolver still holds the old
            //     address (the Feeny move): the pre-check lets it through, and the next check refuses it instead.
            String movedName = "moved.request-journey.test";
            for (FakeNameserver ns : List.of(ns1, ns2)) {
                ns.serveAddresses("request-journey.test", 2, Map.of(movedName, "203.0.113.10"));
            }
            try (OutboundFixture cached = OutboundFixture.route(movedName, 9)) {
                assertThat(HostnameReach.of(movedName).verdict()).as("step 2b: the resolver still says elsewhere")
                    .isEqualTo(HostnameReach.Verdict.POINTS_ELSEWHERE);
                HttpResponse<String> moved = request(movedName);
                assertThat(moved.body()).as("step 2b: not refused for where it points")
                    .doesNotContain("does not point here").contains("does not serve " + movedName);
            }

            // 2c. Nameservers that disagree: refused, naming what each answered.
            String splitName = "split.request-journey.test";
            ns1.serveAddresses("request-journey.test", 3, Map.of(splitName, "203.0.113.10"));
            ns2.serveAddresses("request-journey.test", 3, Map.of(splitName, "198.51.100.7"));
            HttpResponse<String> split = request(splitName);
            assertThat(split.statusCode()).as("step 2c: refused as input").isEqualTo(422);
            assertThat(split.body()).as("step 2c: naming what each answered")
                .contains("The nameservers of " + splitName + " do not give one answer for where it points yet")
                .contains("ns1.request-journey.test: 203.0.113.10").contains("ns2.request-journey.test: 198.51.100.7");

            // 2d. A nameserver that cannot be reached settles nothing, even where the other answers this host:
            //     refused, naming what each answered.
            ns2.stop();
            HttpResponse<String> silent = request(splitName);
            assertThat(silent.statusCode()).as("step 2d: refused as input").isEqualTo(422);
            assertThat(silent.body()).as("step 2d: naming the one that answered and the silent one")
                .contains("ns1.request-journey.test: 203.0.113.10").contains("ns2.request-journey.test: no answer");

            // 2e. THE ASSERTION of the budget: none of these refusals spent an order, so the last one is still there.
            assertThat(CertificateOrderBudget.spent(operator)).as("step 2e: an order is still left").isNull();

            // 2f. B1: the production lookup walks the delegation down from the servers it starts at, recursion off,
            //     beside a resolver that answers no name at all, single-label ones included (systemd-resolved's stub
            //     answers "no such name" for "org."): the zone and its nameservers are still found, and a name they hold
            //     no address for is refused naming each server's answer.
            ns2 = FakeNameserver.startedOn("127.0.0.2", ns1.port());
            for (FakeNameserver ns : List.of(ns1, ns2)) {
                ns.serveAddresses("request-journey.test", 4, Map.of(elsewhereName, "198.51.100.7"));
            }
            stub = FakeNameserver.started();
            DelegationLookup.SEAM.install(new SystemDelegationLookup(List.of(parent.address()), ns1.port(),
                new SimpleResolver(stub.address())));
            HttpResponse<String> walked = request(elsewhereName);
            assertThat(walked.body()).as("step 2f: found by the walk, where it points")
                .contains(elsewhereName + " does not point here yet; its nameservers answer ns")
                .contains("ns1.request-journey.test: 198.51.100.7");
            // A name its zone's servers all say does not exist is ONE line naming the zone, never a line per server
            // (rehearsal R17B N3: thirteen "no address" lines for a domain that does not exist).
            String goneName = "gone.request-journey.test";
            HttpResponse<String> gone = request(goneName);
            assertThat(gone.statusCode()).as("step 2f: refused as input").isEqualTo(422);
            assertThat(gone.body()).as("step 2f: one line naming the zone")
                .contains(goneName + " does not exist: the nameservers of request-journey.test hold no such name.")
                .doesNotContain("ns1.request-journey.test: ");
            assertThat(CertificateOrderBudget.spent(operator)).as("step 2f: still nothing spent").isNull();

            // 2g. A host whose DNS is blocked (the root servers swallow every question) is answered within the one
            //     time limit of the whole question, not a wait per server and level: refused, naming the level that
            //     did not answer, and still nothing spent.
            try (DatagramSocket swallowing = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
                DelegationLookup.SEAM.install(new SystemDelegationLookup(List.of(
                    (InetSocketAddress) swallowing.getLocalSocketAddress()), ns1.port(),
                    new SimpleResolver(stub.address())));
                Now.Stopwatch asking = Now.stopwatch();
                HttpResponse<String> blocked = request(goneName);
                assertThat(Duration.ofNanos(asking.elapsedNanos()))
                    .as("step 2g: THE ASSERTION, answered within the question's limit")
                    .isLessThan(DelegationCheck.ASK_BUDGET.plusSeconds(3));
                assertThat(blocked.statusCode()).as("step 2g: refused as input").isEqualTo(422);
                assertThat(blocked.body()).as("step 2g: naming the level that did not answer")
                    .contains(goneName + " could not be checked, so no order was placed")
                    .contains("the servers for the root did not answer");
            }
            assertThat(CertificateOrderBudget.spent(operator)).as("step 2g: still nothing spent").isNull();

            // 3. A certificate with no manual DNS-01 order waiting offers no "Verify DNS", and says so.
            Row issued = Models.get(CertificateModel.class).createEmptyRow();
            issued.set(CertificateModel.NICE_NAME, "request-journey-issued");
            issued.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_LETSENCRYPT);
            issued.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
            issued.set(CertificateModel.DOMAIN_NAMES_TEXT, "issued.request-journey.test");
            Models.get(CertificateModel.class).save(issued);
            String detail = adminGet("/admin/" + HohenheimSlugs.CERTIFICATES + "/" + issued.get(CertificateModel.ID))
                .body();
            assertThat(detail).as("step 3: the overview says no DNS records wait")
                .contains("No DNS records to publish")
                .doesNotContain("data-action-id=\"" + CertificateOperations.CONTINUE_DNS.id() + "\"");
            String verify = CmsRoutes.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.CERTIFICATES,
                    CertificateOperations.CONTINUE_DNS.id())
                .with(CmsEndpoints.SUBJECT_PARAM, String.valueOf((Object) issued.get(CertificateModel.ID))).toUrl();
            assertThat(adminPostForm(verify, ApiSupport.invokeTransport()).statusCode())
                .as("step 3: and refuses a verify with no order behind it").isGreaterThanOrEqualTo(400);

            // 4. What Let's Encrypt answers is told as the sentence for its problem type, never the raw problem.
            assertThat(AcmeProblem.sentenceFor("Order rejected by CA: type=urn:ietf:params:acme:error:rateLimited,"
                    + " detail=too many certificates").key())
                .as("step 4: a known problem type is its own sentence").isEqualTo("acme_rate_limited");
            assertThat(AcmeProblem.sentenceFor("connection reset").key())
                .as("step 4: anything else points at where the detail is").isEqualTo("acme_other");
        } finally {
            local = servers.findById(HostModel.localHostId());
            local.set(HostModel.PUBLIC_IPV4, declared);
            servers.save(local);
            DelegationLookup.SEAM.restoreInstalled(lookupWas);
            RateLimitMiddleware.limiter().clear();
            for (FakeNameserver ns : Arrays.asList(ns1, ns2, parent, stub)) {
                if (ns != null) ns.stop();
            }
        }
    }

    /** A finished order opens the certificate it wrote at its overview, never at the edit form with its PEM fields. */
    @Test
    void aFinishedOrderOpensTheCertificatesOverview() throws Exception {
        String savedDirectory = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL);
        String savedEmail = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL);
        String host = "landing.request-journey.test";
        try (FakeAcmeServer ca = new FakeAcmeServer()) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, true);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, ca.directoryUrl());
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL, "acme-test@example.com");

            // 1. An address's row orders its certificate ("Get a certificate") with a manual DNS-01 challenge, so
            //    nothing has to reach this host: the order waits for its TXT records.
            Row domain = address(host);
            String invoke = CmsRoutes.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.DOMAINS,
                    CertificateOperations.REQUEST_FOR_DOMAIN.id())
                .with(CmsEndpoints.SUBJECT_PARAM, String.valueOf((Object) domain.get(SiteDomainModel.ID))).toUrl();
            HttpResponse<String> ordered = adminPostForm(invoke, ApiSupport.form("hostnames", host,
                "name", "request-journey-landing", "challenge", CertificateModel.CHALLENGE_DNS,
                "dns_publisher", CertificateModel.DNS_PUBLISHER_MANUAL) + "&" + ApiSupport.invokeTransport());
            Row certificate = certificateNamed(host);
            assertThat(certificate).as("step 1: the order wrote its certificate (answered %s)", ordered.statusCode())
                .isNotNull();
            Object id = certificate.get(CertificateModel.ID);

            // 2. THE ASSERTION: the answer opens that certificate at its front door, never at its record page, which
            //    is the edit form for an operator.
            assertThat(landingOf(ordered)).as("step 2: the order opens the certificate's front door")
                .isEqualTo(CmsRoutes.open(HohenheimSlugs.ADMIN, HohenheimSlugs.CERTIFICATES, id).toUrl());

            // 3. That door is the overview, where the waiting order's TXT records are.
            HttpResponse<String> front = adminGet(landingOf(ordered));
            assertThat(landingOf(front)).as("step 3: the front door is the overview")
                .startsWith(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.CERTIFICATES, id,
                    RecordOverview.SLUG).toUrl());
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, savedDirectory);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL, savedEmail);
        }
    }

    private HttpResponse<String> request(String hostname) throws Exception {
        return adminPostForm(ApiSupport.requestCertificateTarget(), ApiSupport.form(
            "hostnames", hostname, "name", "request-journey", "challenge", "http") + "&"
            + ApiSupport.invokeTransport());
    }

    /** @return a stored address row of a fresh redirect site */
    private static Row address(String hostname) {
        Row site = Models.get(SiteModel.class).createEmptyRow();
        site.set(SiteModel.NAME, "request-journey " + hostname);
        site.set(SiteModel.SLUG, "request-journey-landing");
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:redirect");
        site.set(SiteModel.SETTINGS, Map.of("target", "https://example.com"));
        site.set(SiteModel.STATUS, "active");
        site.set(SiteModel.ENABLED, true);
        Models.get(SiteModel.class).save(site);
        Row domain = Models.get(SiteDomainModel.class).createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, site.get(SiteModel.ID));
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        Models.get(SiteDomainModel.class).save(domain);
        return domain;
    }

    private static Row certificateNamed(String hostname) {
        return Models.get(CertificateModel.class).find()
            .where(CertificateModel.DOMAIN_NAMES_TEXT.eq(hostname)).first();
    }
}
