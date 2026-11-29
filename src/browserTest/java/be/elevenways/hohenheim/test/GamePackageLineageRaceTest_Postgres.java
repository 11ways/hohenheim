package be.elevenways.hohenheim.test;

import be.elevenways.zenit.test.support.MigratedDatabase;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * PostgreSQL half of the package lineage race: the second writer queues at the lineage's lease, its transaction open.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class GamePackageLineageRaceTest_Postgres extends GamePackageLineageRaceTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app(MigratedDatabase.postgres());
}
