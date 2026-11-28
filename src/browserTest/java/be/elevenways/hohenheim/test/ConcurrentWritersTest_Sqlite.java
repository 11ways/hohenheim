package be.elevenways.hohenheim.test;

import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * SQLite half of the concurrent-writer races: the rival queues at the writer gate.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ConcurrentWritersTest_Sqlite extends ConcurrentWritersTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    @Override
    protected ServedApp app() {
        return APP;
    }
}
