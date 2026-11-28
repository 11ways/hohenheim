package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * SQLite half of the quota ledger's drift and race journeys.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class QuotaDriftReconcileTest_Sqlite extends QuotaDriftReconcileTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();
}
