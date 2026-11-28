package be.elevenways.hohenheim.test;

import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * SQLite half of the route-claim race: the loser queues at the datasource's writer gate.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class RouteClaimRaceTest_Sqlite extends RouteClaimRaceTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    @Override
    protected @NonNull String @NonNull [] queuedFrame() {
        return new String[] {"be.elevenways.zenit.server.orm.WriterGate", "enter"};
    }
}
