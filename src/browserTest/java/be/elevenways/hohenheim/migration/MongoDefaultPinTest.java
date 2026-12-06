package be.elevenways.hohenheim.migration;

import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MongoDB's default moving to 8.0 upgrades nothing stored: the open migration pins every MongoDB database and engine
 * that named no image to the mongo:7 it ran, and leaves a chosen image and other engines alone.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class MongoDefaultPinTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    @Test
    void theMigrationPinsWhatRanTheOldDefault() {
        SqlDatasource datasource = APP.database();
        Db.run(datasource, () -> {
            // 1. Rows as an install holds them before the pin: MongoDB with no image, MongoDB with a chosen one,
            //    MySQL with none; a MongoDB engine with none.
            int blank = database("pin-blank", "mongo", null);
            int chosen = database("pin-chosen", "mongo", "mongo:8.0");
            int mysql = database("pin-mysql", "mysql", null);
            DatabaseEngineModel engines = Models.get(DatabaseEngineModel.class);
            Row engine = engines.createEmptyRow();
            engine.set(DatabaseEngineModel.NAME, "pin-engine");
            engine.set(DatabaseEngineModel.ENGINE, "mongo");
            engine.set(DatabaseEngineModel.ROOT_USER, "root");
            engine.set(DatabaseEngineModel.ROOT_PASSWORD, "secret123");
            engine.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_PROVISIONING);
            engines.save(engine);
            int engineId = engine.get(DatabaseEngineModel.ID);

            // 2. The pin, twice (it is resumable): exactly the blank MongoDB rows now name mongo:7.
            M023_KeptDatabases.pinMongoSeven(datasource);
            M023_KeptDatabases.pinMongoSeven(datasource);
            assertThat(List.of(imageOf(blank), imageOf(chosen), String.valueOf(imageOf(mysql)),
                    String.valueOf((Object) engines.findById(engineId).get(DatabaseEngineModel.IMAGE))))
                .as("step 2: blank MongoDB pinned, a chosen image and MySQL untouched")
                .containsExactly("mongo:7", "mongo:8.0", "null", "mongo:7");
        });
    }

    private static int database(String name, String engine, @Nullable String image) {
        DatabaseModel model = Models.get(DatabaseModel.class);
        Row row = model.createEmptyRow();
        row.set(DatabaseModel.NAME, name);
        row.set(DatabaseModel.ENGINE, engine);
        row.set(DatabaseModel.IMAGE, image);
        row.set(DatabaseModel.DB_USER, "appuser");
        row.set(DatabaseModel.DB_PASSWORD, "secret123");
        row.set(DatabaseModel.DB_NAME, "appdb");
        model.save(row);
        return row.get(DatabaseModel.ID);
    }

    private static @Nullable String imageOf(int databaseId) {
        return Models.get(DatabaseModel.class).findById(databaseId).get(DatabaseModel.IMAGE);
    }
}
