package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.tls.CertificateOrderBudget;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.CallerBudgets;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A rate-limit budget one test spends is never the next test's: the suite signs every class in as one admin, so the
 * principal-keyed buckets would otherwise carry over (CertificateRequestJourneyTest once met a 429 for a 422).
 *
 * AIDEV-NOTE: the methods run in order on purpose; the second proves the first's spent budget did not reach it.
 *
 * @author Jelle De Loecker
 * @since  0.2.0
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RateLimitBudgetIsolationTest extends HohenheimHttpTestBase {

    private static Boolean letsEncryptWas;
    /** The refusal a certificate order with a malformed email answers, with budget left. */
    private static int refusedAsMalformed;

    @BeforeAll
    static void switchLetsEncryptOn() {
        letsEncryptWas = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED);
        // On, the order reaches the orderer, which refuses the email before it would spend: no CA is asked.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, true);
    }

    @AfterAll
    static void restoreLetsEncrypt() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, letsEncryptWas);
    }

    @Test
    @Order(1)
    void anEarlierTestSpendsTheAdminsCertificateBudget() throws Exception {
        // 1. With budget left, the order is refused for what it is: a malformed email.
        refusedAsMalformed = request().statusCode();
        assertThat(refusedAsMalformed).as("step 1: refused as malformed, not as over budget")
            .isGreaterThanOrEqualTo(400).isNotEqualTo(429);

        // 2. The admin's hour of orders is spent, as the orders of earlier classes of a combined run spend it, and the
        //    same malformed order is now refused 429 before its email is judged.
        AccessContext admin = TenantConduits.operator();
        for (int i = 0; i < CertificateOrderBudget.OPERATOR.requests(); i++) {
            CallerBudgets.spend(CertificateOrderBudget.OPERATOR, admin, "test:spent_by_earlier_orders");
        }
        assertThat(request().statusCode()).as("step 2: the spent budget refuses the admin within this test")
            .isEqualTo(429);
    }

    @Test
    @Order(2)
    void aLaterTestStartsWithABudgetOfItsOwn() throws Exception {
        // 3. THE ASSERTION: the same admin, one test later, is answered as with budget left, never 429.
        assertThat(request().statusCode()).as("step 3: the earlier test's spent budget does not reach this one")
            .isEqualTo(refusedAsMalformed);
    }

    private HttpResponse<String> request() throws Exception {
        return adminPostForm(ApiSupport.requestCertificateTarget(), ApiSupport.form(
            "hostnames", "isolation.rate-limit.test", "name", "rate-limit-isolation", "email", "not-an-email",
            "challenge", "http")
            + "&" + ApiSupport.invokeTransport());
    }
}
