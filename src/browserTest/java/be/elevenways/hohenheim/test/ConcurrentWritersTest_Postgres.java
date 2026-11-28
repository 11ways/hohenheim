package be.elevenways.hohenheim.test;

import be.elevenways.zenit.test.support.MigratedDatabase;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * PostgreSQL half of the concurrent-writer races: the rival queues at the path's fence, its transaction open.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ConcurrentWritersTest_Postgres extends ConcurrentWritersTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app(MigratedDatabase.postgres());

    @Override
    protected ServedApp app() {
        return APP;
    }
}
