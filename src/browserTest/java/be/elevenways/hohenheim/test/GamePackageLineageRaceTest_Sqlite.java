package be.elevenways.hohenheim.test;

import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * SQLite half of the package lineage race: the second writer queues at the datasource's writer gate.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class GamePackageLineageRaceTest_Sqlite extends GamePackageLineageRaceTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();
}
