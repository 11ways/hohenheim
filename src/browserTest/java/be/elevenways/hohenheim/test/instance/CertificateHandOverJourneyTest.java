package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.CertificateHandOverModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.tls.CertificatePem;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.DnsFixtures;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TlsCertificateTest;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeContainerFiles;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.tls.FakeAcmeServer;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.server.http.RateLimitMiddleware;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A certificate of the server handed to its apps through the real MCP endpoint over the fake Docker daemon: refused in
 * words where it cannot go, written into the app as two files whose key never lands in the app's stored files, read on
 * the app, the certificate and the Network tab, written again on a renewal and followed by a restart or a hang-up as
 * each hand-over asks, a renewal that does not reach an app (or whose server does not answer) said with its time and
 * alerted, taken out of the app by a take-back or by the certificate's removal, a name of a domain the server answers
 * ordered by DNS-01 for the app, and an app run as releases given the files in the release its next deploy makes, a
 * renewal releasing it anew only where a restart was chosen.
 * AIDEV-NOTE: the fake daemon holds files and counts restarts and hang-ups; that a real program in a real container
 * reads the files is CertificateHandOverLiveTest's proof on Daystrom.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class CertificateHandOverJourneyTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "cert-hand-over-";

    @Test
    void aCertificateReachesItsAppsAsFilesAgainAtEveryRenewalUntilItIsTakenBack() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        String name = "vpn." + tag + ".hand-over.test";
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        boolean stepsPassed = false;
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            FakeDockerDaemon daemon = apps.daemon();
            daemon.installContainerKind();
            AccessContext operator = TenantConduits.operator();
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            KeyPair firstKeys = TlsCertificateTest.generateKeyPair();
            Row certificate = certificate(cleanUp, name, firstKeys);
            int certificateId = certificate.get(CertificateModel.ID);
            String certificateCode = McpCalls.code(CertificateModel.MODEL_ID, certificateId, operator);
            int vpn = app(cleanUp, "vpn-" + tag);
            int relay = app(cleanUp, "relay-" + tag);
            String vpnCode = McpCalls.code(InstanceModel.MODEL_ID, vpn, operator);
            String relayCode = McpCalls.code(InstanceModel.MODEL_ID, relay, operator);
            ownFile(vpn, "/etc/vpn.conf", "port 1194");
            ownFile(relay, "/etc/relay.conf", "listen 443");
            McpCalls.deployed(admin, vpnCode, "step 0");
            McpCalls.deployed(admin, relayCode, "step 0");
            FakeContainerFiles vpnFiles = daemon.filesOf(FakeDockerDaemon.handleOf(vpn));
            FakeContainerFiles relayFiles = daemon.filesOf(FakeDockerDaemon.handleOf(relay));
            // Each app's own file as its container now holds it, changed there: a hand-over or a renewal that wrote
            // every file of the app again would put the stored text back.
            vpnFiles.file("/etc/vpn.conf", "port 1194 # changed inside");
            relayFiles.file("/etc/relay.conf", "listen 443 # changed inside");

            // 1. Refused in words before anything changes: a name no certificate of the server covers, a signal to an
            //    app run as releases (no release takes new files while it runs), a renewal choice there is none of,
            //    and a person who manages the app but is no administrator.
            assertRefused(admin.call("app_certificate", Map.of("code", vpnCode, "name", "elsewhere." + name,
                "folder", "/certs")), "step 1: no certificate", "holds no certificate for elsewhere." + name);
            int released = FakeApps.application(PREFIX + "released-" + tag, "v1");
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceModel.class), released));
            String releasedCode = McpCalls.code(InstanceModel.MODEL_ID, released, operator);
            assertRefused(admin.call("app_certificate", Map.of("code", releasedCode, "name", name, "folder", "/certs",
                "on_renewal", "signal")), "step 1: a signal to releases", "never through a signal to the one running");
            assertRefused(admin.call("app_certificate", Map.of("code", vpnCode, "name", name, "folder", "/certs",
                "on_renewal", "reload")), "step 1: an unknown renewal", "must be one of: restart, signal, nothing");
            UUID person = ApiSupport.user(PREFIX + tag + "@hohenheim.local", "Hand-over person");
            cleanUp.push(() -> Models.get(UserModel.class).delete(person));
            RecordGrants.grant(GrantSubjectType.USER, person, InstanceModel.MODEL_ID, vpn,
                HohenheimCapabilities.MANAGE, true);
            McpHttpSession his = McpCalls.presetSession(server, endpoint, person, "Hand-over person");
            assertThat(his.call("app_certificate", Map.of("code", vpnCode, "name", name, "folder", "/certs"))
                .error()).as("step 1: a person who is no administrator is refused").isTrue();
            assertThat(handOvers(vpn)).as("step 1: nothing was handed over").isEmpty();

            // 2. Handed to the running vpn app with the default renewal: the two files are in its container now, the
            //    key readable by its owner alone, and the app's stored files hold neither the chain nor the key.
            McpHttpSession.Answer handed = admin.call("app_certificate", Map.of("code", vpnCode, "name", name,
                "folder", "/certs/"));
            assertThat(handed.error()).as("step 2: " + handed.text()).isFalse();
            assertThat(handed.text()).as("step 2: what it says")
                .contains("/certs/fullchain.pem").contains("/certs/privkey.pem").contains("written into the app now")
                .contains("Restart the app");
            String firstChain = CertificatePem.chainText(certificate.get(CertificateModel.CERTIFICATE_PEM));
            assertThat(vpnFiles.text("/certs/fullchain.pem")).as("step 2: the chain is in the app")
                .isEqualTo(firstChain);
            assertThat(vpnFiles.text("/certs/privkey.pem")).as("step 2: the key is in the app")
                .isEqualTo(CertificatePem.keyText(certificate.get(CertificateModel.PRIVATE_KEY_PEM)));
            assertThat(vpnFiles.modeOf("/certs/privkey.pem")).as("step 2: readable by its owner alone")
                .isEqualTo(0600);
            assertThat(Models.get(InstanceFileModel.class).find().where(InstanceFileModel.INSTANCE_ID.eq(vpn))
                    .where(InstanceFileModel.GENERATED_BY.eq("certificate")).all())
                .as("step 2: two generated rows, neither holding the certificate's text")
                .hasSize(2)
                .allSatisfy(file -> assertThat(Objects.toString(file.get(InstanceFileModel.CONTENT), ""))
                    .doesNotContain("PRIVATE KEY").doesNotContain("BEGIN CERTIFICATE"));
            assertThat(vpnFiles.text("/etc/vpn.conf")).as("step 2: the app's own file was not written again")
                .isEqualTo("port 1194 # changed inside");

            // 3. Handed to the relay app, which reads its files again on a hang-up.
            McpHttpSession.Answer signalled = admin.call("app_certificate", Map.of("code", relayCode, "name", name,
                "folder", "/etc/relay", "on_renewal", "signal"));
            assertThat(signalled.error()).as("step 3: " + signalled.text()).isFalse();
            assertThat(relayFiles.text("/etc/relay/fullchain.pem")).as("step 3: the chain is in the relay app")
                .isEqualTo(firstChain);

            // 4. Read on the app, on the certificate and on the app's Network tab.
            assertThat(admin.call("read", Map.of("codes", List.of(vpnCode))).text()).as("step 4: the app's read")
                .contains("certificates handed").contains("/certs");
            assertThat(admin.call("read", Map.of("codes", List.of(certificateCode))).text())
                .as("step 4: the certificate's read").contains("handed to").contains(vpnCode).contains(relayCode);
            HttpResponse<String> tab = httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, vpn,
                HohenheimSlugs.Tab.NETWORK).toUrl(), sessionToken);
            assertThat(tab.body()).as("step 4: the Network tab's section").contains("data-hh-app-certificates")
                .contains("Certificates handed to it").contains(name).contains("/certs")
                .contains("It restarts when Hohenheim renews it.");

            // 5. A renewal writes the new certificate into both apps, then restarts the vpn app and sends the relay
            //    app a hang-up, which keeps running.
            int vpnStarts = daemon.callCount("start:" + FakeDockerDaemon.handleOf(vpn));
            int relayStarts = daemon.callCount("start:" + FakeDockerDaemon.handleOf(relay));
            KeyPair renewedKeys = TlsCertificateTest.generateKeyPair();
            String renewedPem = TlsCertificateTest.certToPem(
                TlsCertificateTest.generateSelfSignedCert(renewedKeys, name)).trim();
            certificate.set(CertificateModel.CERTIFICATE_PEM, renewedPem);
            certificate.set(CertificateModel.PRIVATE_KEY_PEM, TlsCertificateTest.keyToPem(renewedKeys).trim());
            Models.get(CertificateModel.class).save(certificate);
            String renewedChain = CertificatePem.chainText(renewedPem);
            Poll.until("the renewal reached both apps", Duration.ofSeconds(20),
                () -> renewedChain.equals(vpnFiles.text("/certs/fullchain.pem"))
                    && renewedChain.equals(relayFiles.text("/etc/relay/fullchain.pem"))
                    && daemon.callCount("hangup:" + FakeDockerDaemon.handleOf(relay)) == 1
                    && daemon.callCount("start:" + FakeDockerDaemon.handleOf(vpn)) > vpnStarts);
            assertThat(vpnFiles.text("/certs/privkey.pem")).as("step 5: the new key is in the app")
                .contains("PRIVATE KEY").isNotEqualTo(CertificatePem.keyText(TlsCertificateTest.keyToPem(firstKeys)));
            assertThat(daemon.callCount("start:" + FakeDockerDaemon.handleOf(relay)))
                .as("step 5: the signalled app was not restarted").isEqualTo(relayStarts);
            assertThat(relayFiles.text("/etc/relay.conf")).as("step 5: the relay's own file was not written again")
                .isEqualTo("listen 443 # changed inside");
            Poll.until("step 5: both deliveries settled", Duration.ofSeconds(20),
                () -> handOvers(vpn).getFirst().get(CertificateHandOverModel.WRITTEN_AT) != null
                    && handOvers(relay).getFirst().get(CertificateHandOverModel.RENEWAL_ERROR) == null);

            // 5b. A renewal whose restart of the vpn app fails: the relay app still gets its hang-up, the vpn app's
            //     line says what failed and when, on its Network tab and in both reads, and the operators are
            //     alerted once.
            daemon.failNextCreate(new IOException("the daemon refused the create"));
            KeyPair failedKeys = TlsCertificateTest.generateKeyPair();
            certificate.set(CertificateModel.CERTIFICATE_PEM, TlsCertificateTest.certToPem(
                TlsCertificateTest.generateSelfSignedCert(failedKeys, name)).trim());
            certificate.set(CertificateModel.PRIVATE_KEY_PEM, TlsCertificateTest.keyToPem(failedKeys).trim());
            Models.get(CertificateModel.class).save(certificate);
            Poll.until("step 5b: the vpn app's delivery failed and the relay was signalled", Duration.ofSeconds(20),
                () -> handOvers(vpn).getFirst().get(CertificateHandOverModel.RENEWAL_ERROR) != null
                    && daemon.callCount("hangup:" + FakeDockerDaemon.handleOf(relay)) == 2);
            Row failedHandOver = handOvers(vpn).getFirst();
            assertThat(failedHandOver.get(CertificateHandOverModel.RENEWAL_FAILED_AT)).as("step 5b: when it failed")
                .isNotNull();
            assertThat(handOvers(relay).getFirst().get(CertificateHandOverModel.RENEWAL_ERROR))
                .as("step 5b: the relay's delivery did not fail").isNull();
            String failedLine = "The last renewal did not reach it on ";
            assertThat(httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, vpn,
                    HohenheimSlugs.Tab.NETWORK).toUrl(), sessionToken).body())
                .as("step 5b: the tab's line says it, with when").contains("data-hh-app-certificate-failure")
                .contains(failedLine).contains("Deploy of " + PREFIX + "vpn-" + tag + " failed");
            assertThat(admin.call("read", Map.of("codes", List.of(vpnCode))).text()).as("step 5b: the app's read")
                .contains(failedLine);
            assertThat(admin.call("read", Map.of("codes", List.of(certificateCode))).text())
                .as("step 5b: the certificate's read").contains(failedLine);
            assertThat(Models.get(NotificationInboxModel.class).find().noCache()
                    .where(NotificationInboxModel.REPEAT_KEY.eq(NotificationEvents.CERT_RENEWAL_FAILED.token() + ":"
                        + Alerts.about(CertificateHandOverModel.MODEL_ID,
                            failedHandOver.get(CertificateHandOverModel.ID)))).all())
                .as("step 5b: the operators are alerted").isNotEmpty();
            //     Its next start writes the hand-over's files as it writes every file of the app.
            McpCalls.deployed(admin, vpnCode, "step 5b");
            FakeContainerFiles vpnAgain = daemon.filesOf(FakeDockerDaemon.handleOf(vpn));
            assertThat(vpnAgain.text("/certs/fullchain.pem")).as("step 5b: the started app holds the new chain")
                .isEqualTo(CertificatePem.chainText(certificate.get(CertificateModel.CERTIFICATE_PEM)));

            // 5c. A renewal while the relay app's server does not answer: whether its files hold the certificate is not
            //     known, so its delivery failed, said with why and alerted, never "written later"; the vpn app gets it.
            daemon.unreachable(FakeDockerDaemon.handleOf(relay));
            String unanswered = renew(certificate, name, 60);
            Poll.until("step 5c: the relay's delivery failed and the vpn app holds the renewed chain",
                Duration.ofSeconds(20), () -> handOvers(relay).getFirst().get(CertificateHandOverModel.RENEWAL_ERROR)
                    != null && unanswered.equals(vpnAgain.text("/certs/fullchain.pem")));
            Row unreached = handOvers(relay).getFirst();
            assertThat((String) unreached.get(CertificateHandOverModel.RENEWAL_ERROR))
                .as("step 5c: THE ASSERTION, not known, in words").isEqualTo("The server of app " + PREFIX + "relay-"
                    + tag + " did not answer, so whether the app holds the certificate's files is not known.");
            assertThat(Models.get(NotificationInboxModel.class).find().noCache()
                    .where(NotificationInboxModel.REPEAT_KEY.eq(NotificationEvents.CERT_RENEWAL_FAILED.token() + ":"
                        + Alerts.about(CertificateHandOverModel.MODEL_ID,
                            unreached.get(CertificateHandOverModel.ID)))).all())
                .as("step 5c: the operators are alerted").isNotEmpty();
            daemon.answers(FakeDockerDaemon.handleOf(relay));

            // 6. A take-back takes the files out of the vpn app; a second one is refused in words.
            McpHttpSession.Answer taken = admin.call("app_certificate", Map.of("code", vpnCode, "folder", "/certs",
                "remove", true));
            assertThat(taken.error()).as("step 6: " + taken.text()).isFalse();
            assertThat(vpnAgain.exists("/certs/fullchain.pem") || vpnAgain.exists("/certs/privkey.pem"))
                .as("step 6: both files left the app").isFalse();
            assertThat(handOvers(vpn)).as("step 6: and its hand-over is gone").isEmpty();
            assertRefused(admin.call("app_certificate", Map.of("code", vpnCode, "folder", "/certs", "remove", true)),
                "step 6: nothing to take back", "No certificate is handed to this app in /certs");

            // 7. Removing the certificate takes its last hand-over along, the files out of the relay app with it.
            Models.get(CertificateModel.class).delete(certificateId);
            assertThat(handOvers(relay)).as("step 7: the relay's hand-over went with the certificate").isEmpty();
            Poll.until("the relay's files left it", Duration.ofSeconds(20),
                () -> !relayFiles.exists("/etc/relay/fullchain.pem") && !relayFiles.exists("/etc/relay/privkey.pem"));

            // 8. A name no certificate covers, in a domain this server answers as its primary: the hand-over is kept
            //    while Hohenheim orders it by DNS-01 (the CA holds its answer until the tab was read), the line says
            //    it is being ordered, and once issued its files are written into the app.
            orderedAutomatically(cleanUp, admin, tag, vpn, vpnCode, vpnAgain, relay, relayCode);

            // 10 to 12. An app run as releases of its source.
            handedToReleases(cleanUp, admin, daemon, tag, released, releasedCode);
            stepsPassed = true;
        } finally {
            // A cleanup that fails never hides the step that failed before it.
            RuntimeException cleanupFailed = null;
            while (!cleanUp.isEmpty()) {
                try {
                    cleanUp.pop().run();
                } catch (RuntimeException failed) {
                    cleanupFailed = cleanupFailed == null ? failed : cleanupFailed;
                }
            }
            if (cleanupFailed != null && stepsPassed) {
                throw cleanupFailed;
            }
        }
    }

    /** Steps 8 and 9: a certificate ordered for a hand-over, and an order that fails, said and alerted. */
    private void orderedAutomatically(Deque<Runnable> cleanUp, McpHttpSession admin, String tag, int vpn,
                                      String vpnCode, FakeContainerFiles vpnFiles, int relay, String relayCode)
            throws Exception {
        String zone = tag + ".ordered.test";
        String auto = "auto." + zone;
        Boolean letsEncrypt = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED);
        String directory = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL);
        String email = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL);
        Integer propagation = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.DNS_PROPAGATION_SECONDS);
        ProxyServer previousProxy = ServerMain.getProxyServer();
        DnsServer previousDns = ServerMain.getDnsServer();
        int zoneId = DnsFixtures.createZone(zone);
        DnsZoneStore.INSTANCE.reload();
        ProxyServer proxy = ProxyTestSupport.startProxy();
        DnsServer dns = new DnsServer();
        CountDownLatch tabRead = new CountDownLatch(1);
        try (FakeAcmeServer ca = new FakeAcmeServer()) {
            dns.start("127.0.0.1", 0);
            ServerMain.adoptDnsServer(dns);
            ServerMain.adoptProxyServer(proxy);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, true);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, ca.directoryUrl());
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL, "acme-test@example.com");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_PROPAGATION_SECONDS, 0);
            RateLimitMiddleware.limiter().clear();
            // The CA says yes only to "auto" and only when the zone holds its TXT record, once the tab was read.
            ca.validateDnsWith((token, identifier) -> {
                boolean published = Models.get(DnsRecordModel.class).find().noCache()
                    .where(DnsRecordModel.ZONE_ID.eq(zoneId)).where(DnsRecordModel.NAME.eq("_acme-challenge.auto"))
                    .where(DnsRecordModel.TYPE.eq(DnsRecordModel.TYPE_TXT)).count() > 0;
                try {
                    return published && identifier.equals(auto) && tabRead.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            });

            McpHttpSession.Answer ordering = admin.call("app_certificate", Map.of("code", vpnCode, "name",
                auto.toUpperCase(), "folder", "/certs/auto"));
            assertThat(ordering.error()).as("step 8: " + ordering.text()).isFalse();
            assertThat(ordering.text()).as("step 8: it says the certificate is ordered").contains("ordering:")
                .contains("DNS-01");
            assertThat(handOvers(vpn)).as("step 8: the hand-over is kept, its name in lower case, no certificate yet")
                .singleElement().satisfies(row -> assertThat(List.of(
                    String.valueOf((Object) row.get(CertificateHandOverModel.NAME)),
                    String.valueOf((Object) row.get(CertificateHandOverModel.CERTIFICATE_ID))))
                    .containsExactly(auto, "null"));
            String tab = httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, vpn,
                HohenheimSlugs.Tab.NETWORK).toUrl(), sessionToken).body();
            tabRead.countDown();
            assertThat(tab).as("step 8: the tab says it is being ordered").contains(auto)
                .contains("data-hh-app-certificate-ordering").contains("Its certificate is being ordered");
            Poll.until("step 8: the ordered certificate reached the app", Duration.ofSeconds(30),
                () -> vpnFiles.exists("/certs/auto/fullchain.pem") && vpnFiles.exists("/certs/auto/privkey.pem"));
            Row issued = handOvers(vpn).getFirst();
            Integer certificateId = issued.get(CertificateHandOverModel.CERTIFICATE_ID);
            assertThat(certificateId).as("step 8: the hand-over holds the issued certificate").isNotNull();
            cleanUp.push(() -> {
                if (Models.get(CertificateModel.class).findById(certificateId) != null) {
                    Models.get(CertificateModel.class).delete(certificateId);
                }
            });
            assertThat(vpnFiles.text("/certs/auto/fullchain.pem")).as("step 8: the issued chain is in the app")
                .isEqualTo(CertificatePem.chainText(Models.get(CertificateModel.class).findById(certificateId)
                    .get(CertificateModel.CERTIFICATE_PEM)));
            Poll.until("step 8: the order settled", Duration.ofSeconds(10),
                () -> handOvers(vpn).getFirst().get(CertificateHandOverModel.WRITTEN_AT) != null);
            assertThat(httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, vpn,
                    HohenheimSlugs.Tab.NETWORK).toUrl(), sessionToken).body())
                .as("step 8: the line no longer says it is ordered").contains(auto)
                .doesNotContain("data-hh-app-certificate-ordering");

            // 9. An order the CA refuses: the hand-over stays without files, its line and the app's read say it could
            //    not be ordered and when, and the operators are alerted.
            String refused = "refused." + zone;
            McpHttpSession.Answer failing = admin.call("app_certificate", Map.of("code", relayCode, "name", refused,
                "folder", "/etc/refused"));
            assertThat(failing.error()).as("step 9: " + failing.text()).isFalse();
            Poll.until("step 9: the order failed", Duration.ofSeconds(30),
                () -> handOvers(relay).getFirst().get(CertificateHandOverModel.RENEWAL_ERROR) != null);
            Row failed = handOvers(relay).getFirst();
            assertThat(failed.get(CertificateHandOverModel.CERTIFICATE_ID)).as("step 9: no certificate").isNull();
            String notOrdered = "Its certificate could not be ordered on ";
            assertThat(httpGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, relay,
                    HohenheimSlugs.Tab.NETWORK).toUrl(), sessionToken).body())
                .as("step 9: the tab says it").contains(notOrdered).doesNotContain("data-hh-app-certificate-ordering");
            assertThat(admin.call("read", Map.of("codes", List.of(relayCode))).text()).as("step 9: the app's read")
                .contains(refused).contains(notOrdered);
            assertThat(Models.get(NotificationInboxModel.class).find().noCache()
                    .where(NotificationInboxModel.REPEAT_KEY.eq(NotificationEvents.CERT_RENEWAL_FAILED.token() + ":"
                        + Alerts.about(CertificateHandOverModel.MODEL_ID, failed.get(CertificateHandOverModel.ID))))
                    .all())
                .as("step 9: the operators are alerted").isNotEmpty();
            assertThat(admin.call("app_certificate", Map.of("code", relayCode, "folder", "/etc/refused", "remove",
                true)).error()).as("step 9: taken back").isFalse();
        } finally {
            tabRead.countDown();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, letsEncrypt);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, directory);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL, email);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_PROPAGATION_SECONDS, propagation);
            RateLimitMiddleware.limiter().clear();
            ServerMain.adoptProxyServer(previousProxy);
            ServerMain.adoptDnsServer(previousDns);
            proxy.stop();
            dns.stop();
            // An order the CA refused leaves its failed certificate row, as every refused order does.
            for (Row left : Models.get(CertificateModel.class).find().noCache()
                    .where(CertificateModel.DOMAIN_NAMES_TEXT.eq("refused." + zone)).all()) {
                Models.get(CertificateModel.class).delete((int) left.get(CertificateModel.ID));
            }
            HardDeletes.where(Models.get(DnsRecordModel.class), DnsRecordModel.ZONE_ID.eq(zoneId));
            HardDeletes.byId(Models.get(DnsZoneModel.class), zoneId);
            DnsZoneStore.INSTANCE.reload();
        }
    }

    /** Steps 10 to 12: a certificate handed to an app run as releases of its source, reaching the release it runs. */
    private void handedToReleases(Deque<Runnable> cleanUp, McpHttpSession admin, FakeDockerDaemon daemon, String tag,
                                  int released, String releasedCode) throws Exception {
        cleanUp.push(() -> ApplicationReleases.destroyFor(released));
        String web = "web." + tag + ".hand-over.test";
        Row certificate = certificate(cleanUp, web, TlsCertificateTest.generateKeyPair());
        certificate.set(CertificateModel.EXPIRES_ON, Now.instant().plus(Duration.ofDays(20)));
        Models.get(CertificateModel.class).save(certificate);
        McpCalls.deployed(admin, releasedCode, "step 10");
        int first = ApplicationReleases.ownedServing(released).get(InstanceModel.ID);

        // 10. Handed over with nothing chosen on renewal: the release it runs holds no file, the answer and the app's
        //     read say its next deploy writes them and the app reads as a change not live; deployed, the new release
        //     holds them and nothing more is said.
        McpHttpSession.Answer handed = admin.call("app_certificate", Map.of("code", releasedCode, "name", web,
            "folder", "/certs", "on_renewal", "nothing"));
        assertThat(handed.error()).as("step 10: " + handed.text()).isFalse();
        assertThat(handed.text()).as("step 10: it says the next deploy writes them")
            .contains("not in the running release")
            .contains("keeps the certificate before until its next deploy");
        assertThat(daemon.filesOf(FakeDockerDaemon.handleOf(first)).exists("/certs/fullchain.pem"))
            .as("step 10: the running release holds no file").isFalse();
        String waits = "Its running release does not hold it yet: the app's next deploy writes it.";
        assertThat(admin.call("read", Map.of("codes", List.of(releasedCode))).text()).as("step 10: the app's read")
            .contains(waits);
        assertThat(ApplicationReleases.configPending(Models.get(InstanceModel.class).findById(released)))
            .as("step 10: a change not live").isTrue();
        McpCalls.deployed(admin, releasedCode, "step 10");
        int second = ApplicationReleases.ownedServing(released).get(InstanceModel.ID);
        FakeContainerFiles secondFiles = daemon.filesOf(FakeDockerDaemon.handleOf(second));
        assertThat(List.of(second != first, String.valueOf(secondFiles.text("/certs/fullchain.pem")),
                String.valueOf(secondFiles.modeOf("/certs/privkey.pem"))))
            .as("step 10: THE ASSERTION, the deploy's new release holds the chain, the key readable by its owner")
            .containsExactly(true, CertificatePem.chainText(certificate.get(CertificateModel.CERTIFICATE_PEM)),
                String.valueOf(0600));
        assertThat(admin.call("read", Map.of("codes", List.of(releasedCode))).text())
            .as("step 10: its read says nothing of its release").doesNotContain("Its running release");
        assertThat(ApplicationReleases.configPending(Models.get(InstanceModel.class).findById(released)))
            .as("step 10: nothing not live").isFalse();

        // 11. Renewed while it runs, nothing chosen: no release is made (step 12 counts them), its read says the
        //     release it runs still holds the certificate before and until when that is valid, a change not live.
        renew(certificate, web, 90);
        assertThat(admin.call("read", Map.of("codes", List.of(releasedCode))).text()).as("step 11: the app's read")
            .contains("Its running release still holds the certificate before, valid until ")
            .doesNotContain("a time not known");
        assertThat(ApplicationReleases.configPending(Models.get(InstanceModel.class).findById(released)))
            .as("step 11: a change not live").isTrue();

        // 12. Restart chosen and renewed again: the system makes a new release of what it runs, holding the renewed
        //     files; the renewal of step 11, delivered before this one, made none.
        McpHttpSession.Answer restart = admin.call("app_certificate", Map.of("code", releasedCode, "name", web,
            "folder", "/certs", "on_renewal", "restart"));
        assertThat(restart.error()).as("step 12: " + restart.text()).isFalse();
        assertThat(restart.text()).as("step 12: it says how a renewal reaches it")
            .contains("as a new release of the commit it runs");
        String renewed = renew(certificate, web, 180);
        Poll.until("step 12: a new release holds the renewed chain", Duration.ofSeconds(30), () -> {
            Row serving = ApplicationReleases.ownedServing(released);
            return serving != null && (int) serving.get(InstanceModel.ID) != second && renewed.equals(
                daemon.filesOf(FakeDockerDaemon.handleOf(serving.get(InstanceModel.ID))).text("/certs/fullchain.pem"));
        });
        Poll.until("step 12: the delivery settled", Duration.ofSeconds(20),
            () -> handOvers(released).getFirst().get(CertificateHandOverModel.WRITTEN_AT) != null);
        assertThat(ApplicationReleases.ownedInstances(released).size()
                + ApplicationReleases.destroyedInstances(released).size())
            .as("step 12: THE ASSERTION, three releases: two deploys and this renewal's").isEqualTo(3);
        assertThat(handOvers(released).getFirst().get(CertificateHandOverModel.RENEWAL_ERROR))
            .as("step 12: nothing failed").isNull();
        assertThat(admin.call("read", Map.of("codes", List.of(releasedCode))).text())
            .as("step 12: its read says nothing of its release").doesNotContain("Its running release");
        assertThat(admin.call("app_certificate", Map.of("code", releasedCode, "folder", "/certs", "remove", true))
            .error()).as("step 12: taken back").isFalse();
    }

    /** Renews the certificate with a new key, valid for {@code days}; @return its chain as an app is given it */
    private static String renew(Row certificate, String name, int days) throws Exception {
        KeyPair keys = TlsCertificateTest.generateKeyPair();
        String pem = TlsCertificateTest.certToPem(TlsCertificateTest.generateSelfSignedCert(keys, name)).trim();
        certificate.set(CertificateModel.CERTIFICATE_PEM, pem);
        certificate.set(CertificateModel.PRIVATE_KEY_PEM, TlsCertificateTest.keyToPem(keys).trim());
        certificate.set(CertificateModel.EXPIRES_ON, Now.instant().plus(Duration.ofDays(days)));
        Models.get(CertificateModel.class).save(certificate);
        return CertificatePem.chainText(pem);
    }

    /** Gives the app a file of its own, the operator's: written into its container as it is made. */
    private static void ownFile(int appId, String path, String text) {
        Row file = Models.get(InstanceFileModel.class).createEmptyRow();
        file.set(InstanceFileModel.INSTANCE_ID, appId);
        file.set(InstanceFileModel.CONTAINER_PATH, path);
        file.set(InstanceFileModel.CONTENT, text);
        Models.get(InstanceFileModel.class).save(file);
    }

    private static Row certificate(Deque<Runnable> cleanUp, String name, KeyPair keys) throws Exception {
        CertificateModel certificates = Models.get(CertificateModel.class);
        Row cert = certificates.createEmptyRow();
        cert.set(CertificateModel.NICE_NAME, name);
        cert.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_CUSTOM);
        cert.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
        cert.set(CertificateModel.DOMAIN_NAMES_TEXT, name);
        cert.set(CertificateModel.CERTIFICATE_PEM, TlsCertificateTest.certToPem(
            TlsCertificateTest.generateSelfSignedCert(keys, name)).trim());
        cert.set(CertificateModel.PRIVATE_KEY_PEM, TlsCertificateTest.keyToPem(keys).trim());
        certificates.save(cert);
        int id = cert.get(CertificateModel.ID);
        cleanUp.push(() -> {
            if (certificates.findById(id) != null) {
                certificates.delete(id);
            }
        });
        return cert;
    }

    private static int app(Deque<Runnable> cleanUp, String name) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, PREFIX + name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.HOST_ID, HostModel.localHostId());
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(
            Map.of("image", "alpine", "tag", "latest", "command", "sleep 300")));
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        cleanUp.push(() -> {
            // Its files go first: a file row holds its app, and a hand-over's generated rows go only by a sweep.
            GeneratedRows.sweeping(() -> HardDeletes.where(Models.get(InstanceFileModel.class),
                InstanceFileModel.INSTANCE_ID.eq(id)));
            HardDeletes.byId(Models.get(InstanceModel.class), id);
        });
        return id;
    }

    private static List<Row> handOvers(int appId) {
        return Models.get(CertificateHandOverModel.class).find()
            .where(CertificateHandOverModel.INSTANCE_ID.eq(appId)).all();
    }

    private static void assertRefused(McpHttpSession.Answer answer, String step, String words) {
        assertThat(answer.error()).as(step + ": " + answer.text()).isTrue();
        assertThat(answer.text()).as(step + ": refused in words").contains(words);
    }
}
