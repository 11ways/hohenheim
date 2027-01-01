package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.cms.CertificateOperations;
import be.elevenways.hohenheim.server.dns.DelegationLookup;
import be.elevenways.hohenheim.server.dns.SystemDelegationLookup;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.tls.AcmeService;
import be.elevenways.hohenheim.server.tls.CertificateAuthority;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.test.tls.FakeAcmeServer;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.flash.FlashNotice;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.server.http.RateLimitMiddleware;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.RecordCodes;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static be.elevenways.hohenheim.test.McpCalls.codeIn;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A new address gets its certificate as the "Put online" wizard gives one, by hostname_set and by the panel's own
 * "Add address" form alike, through the wizard's orderer against the fake CA: ordered by default and then HTTPS works,
 * none for "Not now", each said in the toast or the answer; a person who manages the site but is no administrator
 * gets the address and no certificate, as the wizard gives him no address at all; a name that does not point here, or
 * one the CA refuses by its policy, never keeps reaching the CA.
 *
 * AIDEV-NOTE: the proxy runs for real with HTTPS on a free port, so "works" is the handshake's own answer
 * (CertificateCoverage.handshakeNames); a first certificate is ordered before step 1 so HTTPS terminates from then
 * on. The zone's own nameserver points the names at the address the local host declares (PointedNames): an order
 * Hohenheim places by itself needs that (OrderPreCheck).
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class AddressHttpsJourneyBrowserTest extends HohenheimTestBase {

    @Test
    void aNewAddressGetsTheWizardsCertificateByToolAndByPanel() throws Exception {
        String tag = McpCalls.letters();
        String zone = tag + ".address-https.test";
        ProxyServer previous = ServerMain.getProxyServer();
        Integer httpsPort = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.HTTPS_PORT);
        Boolean letsEncrypt = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED);
        String directory = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL);
        String email = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL);
        List<String> hostnames = new ArrayList<>();
        Row site = null;
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTPS_PORT, 0);
        ProxyServer proxy = ProxyTestSupport.startProxy();
        ServerMain.adoptProxyServer(proxy);
        try (FakeAcmeServer ca = new FakeAcmeServer(); PointedNames names = new PointedNames(zone, "203.0.113.30")) {
            ca.validateHttpWith((token, identifier) ->
                proxy.getAcmeService().getChallengeResponse(token, identifier) != null);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, true);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, ca.directoryUrl());
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL, "acme-test@example.com");
            String typo = "typo." + zone;
            names.point(List.of("tool." + zone, "panel." + zone, "later." + zone, "his." + zone, "policy." + zone),
                Map.of(typo, "198.51.100.9"));
            RateLimitMiddleware.limiter().clear();
            site = ProxyTestSupport.setupSite("hohenheim:static", "Address HTTPS " + tag, "address-https-" + tag,
                Map.<String, Object>of("root_path", "/tmp"));
            int siteId = site.get(SiteModel.ID);
            String siteCode = Objects.requireNonNull(RecordCodes.codeUnjudged(SiteModel.MODEL_ID,
                String.valueOf(siteId)));
            String warm = "warm." + zone;
            hostnames.add(warm);
            ProxyTestSupport.addDomain(site, warm, "exact", null, false);
            assertThat(proxy.getAcmeService().requestCertificate(List.of(warm), warm, null,
                CertificateAuthority.Requester.SYSTEM).issued()).as("the first certificate").isTrue();
            proxy.reload();
            assertThat(proxy.isHttpsTerminationAvailable()).as("HTTPS terminates").isTrue();
            URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
            McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");

            // 1. hostname_set with the wizard's default: the certificate is ordered and the answer says HTTPS works,
            //    by the certificate's code.
            String byTool = "tool." + zone;
            hostnames.add(byTool);
            McpHttpSession.Answer ordered = admin.call("hostname_set", Map.of("address", siteCode, "hostname", byTool));
            assertThat(ordered.error()).as("step 1: " + ordered.text()).isFalse();
            assertThat(ordered.text()).as("step 1: HTTPS works").containsPattern("HTTPS works: certificate C\\d+ covers"
                + " it\\.");
            Row toolCert = CertificateCoverage.coveringCertificate(byTool);
            assertThat(toolCert).as("step 1: the certificate exists").isNotNull();
            assertThat((Object) toolCert.get(CertificateModel.STATUS)).as("step 1: and works")
                .isEqualTo(CertificateModel.STATUS_ACTIVE);

            // 2. The panel's "Add address" form shows the wizard's certificate choice, Automatic first: added so, its
            //    toast says the address is added and HTTPS works, by the certificate's name.
            String byPanel = "panel." + zone;
            hostnames.add(byPanel);
            navigateToApp(CmsRoutes.createUnder(HohenheimSlugs.ADMIN, HohenheimSlugs.DOMAINS, siteId).toUrl());
            waitForHydration();
            assertThat(page.locator("[name='https']").count()).as("step 2: the certificate choice").isPositive();
            assertThat(page.content()).as("step 2: in the wizard's words, Automatic chosen")
                .contains("Automatic (Let").contains("Not now");
            page.locator("pl-input[name='" + SiteDomainModel.HOSTNAME.getInputName() + "'] input").fill(byPanel);
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/address-https-create.png"))
                .setFullPage(true));
            page.locator(".cms-form-actions pl-button[type='submit']").click();
            String toast = "pl-toast[data-flash-toast][open]";
            page.waitForSelector(toast, new Page.WaitForSelectorOptions().setTimeout(30_000));
            assertThat(page.locator(toast).textContent()).as("step 2: the toast")
                .contains("Address " + byPanel + " is added.")
                .contains("HTTPS works: certificate " + byPanel + " covers it.");

            // 3. "Not now": added without a certificate, nothing asked of the CA, and the toast says how to get one,
            //    in both languages.
            String later = "later." + zone;
            hostnames.add(later);
            int asked = ca.requests().size();
            HttpResponse<String> made = adminPostForm(CmsRoutes.createUnder(HohenheimSlugs.ADMIN,
                    HohenheimSlugs.DOMAINS, siteId).toUrl(),
                SiteDomainModel.SITE_ID.getInputName() + "=" + siteId + "&"
                    + SiteDomainModel.HOSTNAME.getInputName() + "=" + URLEncoder.encode(later, StandardCharsets.UTF_8)
                    + "&https=later&" + PanelResourceCalls.createEnvelope());
            assertThat(made.statusCode()).as("step 3: the create lands").isIn(302, 303);
            FlashNotice none = popFlash(made);
            assertThat(none).as("step 3: a toast").isNotNull();
            assertThat(toastText(none, "en")).as("step 3: in English")
                .isEqualTo("Address " + later + " is added. It has no certificate yet: use Get a certificate on its"
                    + " row.");
            assertThat(toastText(none, "nl")).as("step 3: in Dutch")
                .isEqualTo("Adres " + later + " is toegevoegd. Het heeft nog geen certificaat: gebruik Certificaat"
                    + " aanvragen op de rij.");
            assertThat(CertificateCoverage.coveringCertificate(later)).as("step 3: no certificate").isNull();
            assertThat(ca.requests()).as("step 3: the CA was not asked").hasSize(asked);

            // 4. A person who manages the site but is no administrator adds an address by tool: it is made, no
            //    certificate is ordered (certificates are installation administration, and the wizard gives him no
            //    address at all), and the answer says so in plain words; the choice and the order are refused him.
            UUID managerId = ApiSupport.user("address-https-" + tag + "@surface.test", "Address Manager");
            RecordGrants.grant(GrantSubjectType.USER, managerId, SiteModel.MODEL_ID, siteId,
                HohenheimCapabilities.MANAGE, true);
            McpHttpSession manager = McpCalls.presetSession(server, endpoint, managerId, "Address Manager");
            String his = "his." + zone;
            hostnames.add(his);
            asked = ca.requests().size();
            McpHttpSession.Answer added = manager.call("hostname_set", Map.of("address", siteCode, "hostname", his));
            assertThat(added.error()).as("step 4: " + added.text()).isFalse();
            assertThat(added.text()).as("step 4: no certificate, said plainly")
                .contains("It has no certificate yet: an administrator gets one for it.");
            Row hisAddress = Models.get(SiteDomainModel.class).find().where(SiteDomainModel.HOSTNAME.eq(his)).first();
            assertThat(hisAddress).as("step 4: the address is his").isNotNull();
            assertThat(CertificateCoverage.coveringCertificate(his)).as("step 4: no certificate").isNull();
            assertThat(ca.requests()).as("step 4: the CA was not asked").hasSize(asked);
            McpHttpSession.Answer chosen = manager.call("hostname_set", Map.of("address", siteCode, "hostname",
                "chosen." + zone, "https", "later"));
            assertThat(chosen.error()).as("step 4: the choice is an administrator's " + chosen.text()).isTrue();
            assertThat(chosen.text()).as("step 4: named").contains("https");
            McpHttpSession.Answer order = manager.call("certificate_order", Map.of("address", codeIn(added.text(),
                "D")));
            assertThat(order.error()).as("step 4: no order of his own " + order.text()).isTrue();
            assertThat(ca.requests()).as("step 4: still nothing asked").hasSize(asked);

            // 4b. Somebody who manages the subdomains of the domain too ("Manage subdomains") gets the certificate of a
            //     name under it at once, as an administrator does, out of their own few orders of the hour. Where the
            //     name does not point here yet they order it once it does, by the tool or on the address's row.
            int domain = DnsFixtures.createZone(zone);
            UUID holderId = ApiSupport.user("address-https-" + tag + "@holder.test", "Domain Holder");
            for (Map.Entry<Identifier, Integer> held : Map.of(SiteModel.MODEL_ID, siteId, DnsZoneModel.MODEL_ID,
                    domain).entrySet()) {
                RecordGrants.grant(GrantSubjectType.USER, holderId, held.getKey(), held.getValue(),
                    HohenheimCapabilities.MANAGE, true);
            }
            McpHttpSession holder = McpCalls.presetSession(server, endpoint, holderId, "Domain Holder");
            List<String> theirs = List.of("own." + zone, "wait." + zone, "row." + zone);
            hostnames.addAll(theirs);
            names.point(List.of(theirs.get(0), "policy." + zone), Map.of(typo, "198.51.100.9", theirs.get(1),
                "198.51.100.9", theirs.get(2), "198.51.100.9"));
            McpHttpSession.Answer own = holder.call("hostname_set", Map.of("address", siteCode, "hostname", theirs.get(0)));
            assertThat(own.text()).as("step 4b: THE ASSERTION -- it has its certificate")
                .contains("HTTPS works: a certificate covers it.").contains("4 of your 5 certificate orders of the hour are left");
            assertThat(CertificateModel.requesterOf(CertificateCoverage.coveringCertificate(theirs.get(0))))
                .as("step 4b: ordered as them").isEqualTo(PrincipalRef.account(holderId));
            List<String> unordered = new ArrayList<>();
            for (String name : theirs.subList(1, 3)) {
                McpHttpSession.Answer early = holder.call("hostname_set", Map.of("address", siteCode, "hostname", name));
                assertThat(early.text()).as("step 4b: why none was ordered, and how they order it")
                    .contains("as none was ordered: " + name + " does not point here yet")
                    .contains("order one with certificate_order hostname=D");
                unordered.add(codeIn(early.text(), "D"));
            }
            names.point(List.of(theirs.get(0), theirs.get(1), theirs.get(2), "policy." + zone),
                Map.of(typo, "198.51.100.9"));
            asked = ca.requests().size();
            for (Map<String, Object> notTheirs : List.<Map<String, Object>>of(
                    Map.of("hostname", unordered.get(0), "email", "me@example.com"),
                    Map.of("hostname", unordered.get(0), "hostnames", List.of("elsewhere.example.com")),
                    Map.of("hostname", unordered.get(0), "hostnames", List.of("*." + zone), "challenge", "dns"),
                    Map.of("hostnames", List.of(theirs.get(1))))) {
                assertThat(holder.call("certificate_order", notTheirs).error()).as("step 4b: not theirs: " + notTheirs)
                    .isTrue();
            }
            assertThat(ca.requests()).as("step 4b: nothing asked for those").hasSize(asked);
            assertThat(holder.call("certificate_order", Map.of("hostname", unordered.get(0))).error())
                .as("step 4b: ordered by the tool").isFalse();
            assertThat(CertificateCoverage.coveringCertificate(theirs.get(1))).as("step 4b: and made").isNotNull();
            Row last = Models.get(SiteDomainModel.class).find().where(SiteDomainModel.HOSTNAME.eq(theirs.get(2))).first();
            assertThat(InstanceOperationHandlers.offered(CertificateOperations.REQUEST_FOR_SUBDOMAIN,
                AccessContext.detached(new UserPrincipal(managerId, "Address Manager")), last))
                .as("step 4b: not offered to who manages the address alone").isFalse();
            OperationPipeline.invoke(OperationRequest.of(CertificateOperations.REQUEST_FOR_SUBDOMAIN,
                ZenitPlacementSurface.HTTP_API).caller(AccessContext.detached(new UserPrincipal(holderId,
                "Domain Holder"))).subjects(List.of(last)).form(Map.of()));
            assertThat(CertificateCoverage.coveringCertificate(theirs.get(2))).as("step 4b: and from its row").isNotNull();
            Models.get(DnsZoneModel.class).delete(Models.get(DnsZoneModel.class).findById(domain));

            // 5. B2: a hostname whose nameservers point elsewhere is made, but no order is placed: the CA is not
            //    asked, no certificate is written, and the answer says in words that none was ordered, why, how to
            //    order one later and what is left of the hour's orders.
            hostnames.add(typo);
            asked = ca.requests().size();
            McpHttpSession.Answer typed = admin.call("hostname_set", Map.of("address", siteCode, "hostname", typo));
            assertThat(typed.error()).as("step 5: the address is made " + typed.text()).isFalse();
            assertThat(typed.text()).as("step 5: none ordered, why and how")
                .contains("It has no certificate yet, as none was ordered: " + typo
                    + " does not point here yet; its nameservers answer ns1." + zone + ": 198.51.100.9. Once that is"
                    + " solved, order one with"
                    + " certificate_order hostname=D")
                .contains("certificate orders of the hour are left; the next is possible now.");
            assertThat(Models.get(CertificateModel.class).find()
                .where(CertificateModel.DOMAIN_NAMES_TEXT.eq(typo)).first()).as("step 5: no certificate row").isNull();
            assertThat(ca.requests()).as("step 5: the CA was not asked").hasSize(asked);

            // 5b. On a host whose DNS is blocked (the root servers swallow every question) the hostname is still made
            //     within the question's time limit, and its answer says no certificate was ordered as it could not be
            //     checked, naming the level that did not answer.
            String unchecked = "unchecked." + zone;
            hostnames.add(unchecked);
            DelegationLookup pointed = DelegationLookup.SEAM.installed();
            McpHttpSession.Answer uncheckedAnswer;
            try (DatagramSocket swallowing = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
                DelegationLookup.SEAM.install(new SystemDelegationLookup(List.of(
                    (InetSocketAddress) swallowing.getLocalSocketAddress()), 53, null));
                uncheckedAnswer = admin.call("hostname_set", Map.of("address", siteCode, "hostname", unchecked));
            } finally {
                DelegationLookup.SEAM.restoreInstalled(pointed);
            }
            assertThat(uncheckedAnswer.error()).as("step 5b: the address is made " + uncheckedAnswer.text()).isFalse();
            assertThat(uncheckedAnswer.text()).as("step 5b: THE ASSERTION, none ordered as it could not be checked")
                .contains("It has no certificate yet, as none was ordered: " + unchecked
                    + " could not be checked, so no order was placed")
                .contains("the servers for the root did not answer");
            assertThat(ca.requests()).as("step 5b: the CA was not asked").hasSize(asked);

            // 6. A name that points here but that the CA refuses by its policy is ordered once: its certificate stops
            //    trying by itself and its read says no retry changes it, so the renewal sweep never takes it again.
            String policy = "policy." + zone;
            hostnames.add(policy);
            ca.refuseOrdersByPolicy(true);
            McpHttpSession.Answer refused = admin.call("hostname_set", Map.of("address", siteCode, "hostname",
                policy));
            ca.refuseOrdersByPolicy(false);
            assertThat(refused.text()).as("step 6: the CA's refusal in words")
                .contains("Let's Encrypt does not issue certificates for one of these names.");
            Row stopped = Objects.requireNonNull(Models.get(CertificateModel.class).find()
                .where(CertificateModel.DOMAIN_NAMES_TEXT.eq(policy)).first(), "step 6: the refused order's row");
            assertThat(List.of(String.valueOf((Object) stopped.get(CertificateModel.AUTO_RENEW)),
                    String.valueOf((Object) stopped.get(CertificateModel.NEXT_ATTEMPT_AT))))
                .as("step 6: no retry by itself, none scheduled").containsExactly("false", "null");
            assertThat(AcmeService.findRenewalCandidates(Models.get(CertificateModel.class), Now.instant().plusSeconds(
                    86_400 * 3)).stream().map(row -> String.valueOf((Object) row.get(CertificateModel.ID))).toList())
                .as("step 6: the sweep never takes it")
                .doesNotContain(String.valueOf((Object) stopped.get(CertificateModel.ID)));
            String stoppedCode = Objects.requireNonNull(RecordCodes.codeUnjudged(CertificateModel.MODEL_ID,
                String.valueOf((Object) stopped.get(CertificateModel.ID))));
            assertThat(admin.call("read", Map.of("codes", List.of(stoppedCode))).text())
                .as("step 6: its read says no retry changes it").contains("None: Let's Encrypt refuses these names");

            // 7. A certificate that never issued and failed for a name that now points elsewhere waits instead of
            //    reaching the CA on the sweep's next attempt, its next attempt moved on.
            Row waiting = Models.get(CertificateModel.class).createEmptyRow();
            waiting.set(CertificateModel.NICE_NAME, typo);
            waiting.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_LETSENCRYPT);
            waiting.set(CertificateModel.STATUS, CertificateModel.STATUS_ERROR);
            waiting.set(CertificateModel.DOMAIN_NAMES_TEXT, typo);
            waiting.set(CertificateModel.CHALLENGE_TYPE, CertificateModel.CHALLENGE_HTTP);
            waiting.set(CertificateModel.AUTO_RENEW, true);
            waiting.set(CertificateModel.ERROR_COUNT, 1);
            waiting.set(CertificateModel.RENEWAL_ERROR, "urn:ietf:params:acme:error:unauthorized");
            Models.get(CertificateModel.class).save(waiting);
            asked = ca.requests().size();
            assertThat(AcmeService.deferredByPreCheck(waiting, Models.get(CertificateModel.class)))
                .as("step 7: the attempt waits").isTrue();
            Row moved = Models.get(CertificateModel.class).findById(waiting.get(CertificateModel.ID));
            assertThat((Instant) moved.get(CertificateModel.NEXT_ATTEMPT_AT)).as("step 7: its next attempt moved on")
                .isAfter(Now.instant());
            assertThat(ca.requests()).as("step 7: the CA was not asked").hasSize(asked);
            HardDeletes.byId(Models.get(CertificateModel.class), waiting.get(CertificateModel.ID));
            HardDeletes.byId(Models.get(CertificateModel.class), stopped.get(CertificateModel.ID));
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, letsEncrypt);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, directory);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL, email);
            for (String hostname : hostnames) {
                Row cert = CertificateCoverage.coveringCertificate(hostname);
                if (cert != null) HardDeletes.byId(Models.get(CertificateModel.class), cert.get(CertificateModel.ID));
            }
            if (site != null) HardDeletes.byId(Models.get(SiteModel.class), site.get(SiteModel.ID));
            ServerMain.adoptProxyServer(previous);
            proxy.stop();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTPS_PORT, httpsPort);
        }
    }
}
