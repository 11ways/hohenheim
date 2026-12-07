package be.elevenways.hohenheim.server.tls;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.TlsCertificateTest;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolvers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.activity.FactShape;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Let's Encrypt certificate whose renewal fails: its public chain downloads from its page without the key, the
 * proxy loads it even where its stored text also holds the key, the failure is stored with its moment and read in
 * plain words on the list and the page, the certificate it still holds keeps being served and counted as working, and
 * the page's health band offers "Renew now", which runs the renewal again.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class CertificateRenewalFailureJourneyTest extends HohenheimTestBase {

    private static final String HOST = "renewfail-journey.example";

    private Integer certId;

    /** The proxy this class adopted when the fork runs none; nothing here contacts a CA. */
    private static ProxyServer adoptedProxy;

    @BeforeAll
    static void adoptAProxy() {
        if (ServerMain.getProxyServer() == null) {
            adoptedProxy = new ProxyServer();
            ServerMain.adoptProxyServer(adoptedProxy);
        }
    }

    @AfterAll
    static void releaseTheProxy() {
        if (adoptedProxy != null) {
            ServerMain.adoptProxyServer(null);
            adoptedProxy = null;
        }
    }

    @AfterEach
    void removeTheCertificate() {
        if (this.certId != null) {
            Models.get(CertificateModel.class).delete(this.certId);
        }
    }

    @Test
    void aFailingRenewalSaysWhyAndWhenAndOffersRenewNow() throws Exception {
        KeyPair keys = TlsCertificateTest.generateKeyPair();
        String certPem = TlsCertificateTest.certToPem(TlsCertificateTest.generateSelfSignedCert(keys, HOST)).trim();
        String keyPem = TlsCertificateTest.keyToPem(keys).trim();
        CertificateModel certificates = Models.get(CertificateModel.class);
        Row cert = certificates.createEmptyRow();
        cert.set(CertificateModel.NICE_NAME, HOST);
        cert.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_LETSENCRYPT);
        cert.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
        cert.set(CertificateModel.DOMAIN_NAMES_TEXT, HOST);
        cert.set(CertificateModel.CHALLENGE_TYPE, CertificateModel.CHALLENGE_HTTP);
        cert.set(CertificateModel.AUTO_RENEW, true);
        cert.set(CertificateModel.CERTIFICATE_PEM, certPem);
        cert.set(CertificateModel.PRIVATE_KEY_PEM, keyPem);
        certificates.save(cert);
        this.certId = cert.get(CertificateModel.ID);
        String recordPage = "/admin/certificates/" + this.certId + "/page/overview";

        // 1. A working certificate's page offers its public chain, and the chain carries no key, even where the stored
        //    certificate text holds one. The proxy serves it, and loads it from such a text too: the chain is the
        //    text's certificate blocks, the key comes from the key column.
        CertificateStore served = new CertificateStore();
        served.loadFromDatabase();
        assertThat(served.holds(this.certId)).as("step 1: the proxy serves the working certificate").isTrue();
        navigateToApp(recordPage);
        waitForHydration();
        assertThat(page.locator("body").textContent()).as("step 1: the page offers the chain")
            .contains("Download certificate chain");
        cert.set(CertificateModel.CERTIFICATE_PEM, certPem + "\n" + keyPem);
        certificates.save(cert);
        HttpResponse<String> chain = adminGet("/certificates/" + this.certId + "/chain");
        assertThat(chain.statusCode()).as("step 1: the chain downloads").isEqualTo(200);
        assertThat(chain.body()).as("step 1: the certificate block and nothing of the key")
            .contains(certPem).doesNotContain("PRIVATE KEY");
        served.loadFromDatabase();
        assertThat(served.holds(this.certId)).as("step 1: the proxy loads a text that also holds the key").isTrue();
        cert.set(CertificateModel.CERTIFICATE_PEM, certPem);
        certificates.save(cert);
        assertThat(page.locator("body").textContent())
            .as("step 1: a working certificate offers no renewal").doesNotContain("Renew now");

        // 2. The renewal sweep's own path fails it: this installation serves no such name. The failure is stored with
        //    its moment on the certificate itself.
        ServerMain.getProxyServer().getAcmeService().renewCertificate(cert, certificates);
        Instant failedAt = certificates.findById(this.certId).get(CertificateModel.RENEWAL_FAILED_AT);
        assertThat(failedAt).as("step 2: the failure is stored with its moment").isNotNull();
        served.loadFromDatabase();
        assertThat(served.holds(this.certId))
            .as("step 2: the certificate it still holds keeps being served until it expires").isTrue();
        assertThat(CertificateCoverage.workingNames(null))
            .as("step 2: without a proxy's store, the stored rows count it as working by the same rule").contains(HOST);

        // 2b. Its history keeps why as words, never one language's text: the fact's stored reason revives as the
        //     admin's sentence, which an English and a Dutch reader each read in their own language; a fact stored
        //     before as plain text reads as it was stored.
        List<RecordedChanges.Recorded> failures = RecordedChanges.withFact(certificates, this.certId,
            HohenheimActivityAction.RENEWAL_FAILED);
        assertThat(failures).as("step 2b: the failure is in the certificate's history").hasSize(1);
        String storedReason = String.valueOf(failures.getFirst().fact(HohenheimActivityAction.RENEWAL_FAILED)
            .get(HohenheimActivityAction.REASON_KEY));
        assertThat(StoredRefusalWords.read(storedReason)).as("step 2b: THE ASSERTION, stored as words").isNotNull();
        FactShape.Key reason = Objects.requireNonNull(
            HohenheimActivityAction.RENEWAL_FAILED.shape().key(HohenheimActivityAction.REASON_KEY));
        assertThat(((Microcopy) reason.worded(storedReason)).resolve(LocaleChain.ofTags("en"),
                MessageResolvers.getDefault()))
            .as("step 2b: an English reader reads the admin's sentence").startsWith("This installation does not serve "
                + HOST);
        assertThat(((Microcopy) reason.worded(storedReason)).resolve(LocaleChain.ofTags("nl"),
                MessageResolvers.getDefault()))
            .as("step 2b: a Dutch reader reads it in Dutch").startsWith("Deze installatie bedient " + HOST);
        assertThat(String.valueOf(reason.worded("acme: urn:ietf:params:acme:error:dns")))
            .as("step 2b: a reason stored as text before reads as stored")
            .isEqualTo("acme: urn:ietf:params:acme:error:dns");

        // 2c. Its first failure alerts the administrators in the same keyed words, never the CA's raw text, which
        //     stays on the certificate.
        String rawError = certificates.findById(this.certId).get(CertificateModel.RENEWAL_ERROR);
        List<Row> alerted = Models.get(NotificationInboxModel.class).find()
            .where(NotificationInboxModel.REPEAT_KEY.eq(NotificationEvents.CERT_RENEWAL_FAILED.token() + ":"
                + Alerts.about(CertificateModel.MODEL_ID, this.certId))).all();
        assertThat(alerted).as("step 2c: the first failure reached an administrator's inbox").isNotEmpty();
        assertThat((String) alerted.getFirst().get(NotificationInboxModel.BODY))
            .as("step 2c: THE ASSERTION, the alert says the admin's sentence")
            .contains("This installation does not serve " + HOST)
            .as("step 2c: never the CA's raw text").doesNotContain(rawError);

        // 3. The list says why in plain words, and when.
        navigateToApp("/admin/certificates");
        waitForHydration();
        assertThat(page.locator("body").textContent()).as("step 3: the list's state line")
            .contains("The last renewal failed on")
            .contains("This installation does not serve " + HOST);

        // 4. The page's health band says the same and offers Renew now; the raw refusal is its technical detail.
        navigateToApp(recordPage);
        waitForHydration();
        String band = page.locator("[data-cms-record-health]").textContent();
        assertThat(band).as("step 4: the band's reason and moment")
            .contains("The last renewal failed on").contains("This installation does not serve " + HOST);
        assertThat(page.locator("[data-cms-record-health-fixes]").textContent())
            .as("step 4: the band offers the renewal").contains("Renew now");

        // 5. Renew now, confirmed, runs the renewal again: it is refused, and stored as a second failure.
        HttpResponse<String> renewed = adminPostForm(
            "/admin/certificates/invoke/hohenheim.renew_certificate?ids=" + this.certId, confirmed(""));
        assertThat(renewed.statusCode()).as("step 5: answered, its refusal flashed back to the page")
            .isIn(302, 303, 422);
        Row after = certificates.findById(this.certId);
        assertThat((Integer) after.get(CertificateModel.ERROR_COUNT)).as("step 5: counted").isEqualTo(2);
        assertThat((Instant) after.get(CertificateModel.RENEWAL_FAILED_AT)).as("step 5: at its own moment")
            .isAfterOrEqualTo(failedAt);
    }
}
