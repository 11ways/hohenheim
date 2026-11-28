package be.elevenways.hohenheim.test;

import be.elevenways.zenit.test.support.MigratedDatabase;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * PostgreSQL half of the route-claim race: the loser queues at the claim space's lease, its transaction open.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class RouteClaimRaceTest_Postgres extends RouteClaimRaceTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app(MigratedDatabase.postgres());

    @Override
    protected @NonNull String @NonNull [] queuedFrame() {
        return new String[] {"be.elevenways.zenit.common.orm.lease.Leases", "holdUntilTransactionEnds"};
    }
}
