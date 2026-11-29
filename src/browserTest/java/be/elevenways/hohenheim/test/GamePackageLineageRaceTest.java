package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.game.GameTemplateSeeder;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The package lineage check with concurrent writers: a base template dropping a card and a new template building on
 * it that removes that very card never both land, on every engine Hohenheim runs on (the {@code _Sqlite} and
 * {@code _Postgres} classes): the second writer waits for the first one's commit and is judged against it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
abstract class GamePackageLineageRaceTest {

    private static final String PREFIX = "lineage-race-";

    /** Opened per test: a Racers is single-use after close(). */
    private Racers racers;

    @BeforeEach
    void openRacers() {
        this.racers = Racers.named("package lineage writers");
    }

    @AfterEach
    void cleanUp() {
        ParkedWrites.clear();
        this.racers.close();
    }

    @Test
    void aBaseDroppingACardAndAVariantRemovingItNeverBothLand() throws Exception {
        Model templates = Models.get(InstanceTemplateModel.class);

        // 1. A base template carrying the Minecraft package, World card included.
        int baseId = template(PREFIX + "base", GameTemplateSeeder.MINECRAFT_PACKAGE);
        String baseCode = RecordCodes.codeUnjudged(InstanceTemplateModel.MODEL_ID, String.valueOf(baseId));

        // 2. Writer A drops the base's World card and is parked inside its transaction, past its lineage check: no
        //    package builds on the base yet.
        ParkedWrites.Parking parking = ParkedWrites.at(InstanceTemplateModel.SCHEMA, ParkedWrites.Tier.BEFORE_WRITE);
        Racers.Running<Object> dropping = this.racers.start("the base dropping its World card", () -> {
            parking.hold(Thread.currentThread());
            Row base = templates.findById(baseId);
            base.set(InstanceTemplateModel.SETTINGS, Map.of("image", "itzg/minecraft-server", GamePackages.SETTING,
                GameTemplateSeeder.MINECRAFT_PACKAGE.replaceAll(
                    ",\\s*\\{\"widget\": \"hohenheim:game_facts\", \"title\": \"World\"[^}]*}", "")));
            templates.save(base);
            return null;
        });
        parking.awaitParked();

        // 3. Writer B saves a variant building on the base that removes the World card. Its check cannot see A's
        //    unwritten drop, so only the lineage's own exclusion keeps the invariant: B waits for A.
        String variant = """
            {
              "v": 1,
              "name": "Without the world",
              "extends": "%s",
              "remove": {"cards": ["World"]}
            }
            """.formatted(baseCode);
        Racers.Running<Integer> building = this.racers.start("a variant removing the World card",
            () -> template(PREFIX + "variant", variant));
        ParkedWrites.awaitQueued(templates.getResolvedDatasource(), building.thread(),
            "step 3: the variant waits for the base's drop, never deciding beside it");

        // 4. A commits; B is judged against it and refused: its base has no World card left to remove.
        parking.release();
        assertThat(dropping.await(Duration.ofSeconds(15)).failure()).as("step 4: the base's drop lands").isNull();
        assertThat(building.await(Duration.ofSeconds(15)).failure()).as("step 4: the variant is refused")
            .isInstanceOf(Violations.class);

        // 5. THE invariant: no stored package fails to read.
        assertThat(templates.find().where(InstanceTemplateModel.NAME.eq(PREFIX + "variant")).count())
            .as("step 5: no variant whose base lacks what it removes").isZero();
    }

    /** @return a container template carrying {@code text} as its game package, saved as a row */
    private static int template(String name, String text) {
        Row row = Models.get(InstanceTemplateModel.class).createEmptyRow();
        row.set(InstanceTemplateModel.NAME, name);
        row.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
        row.set(InstanceTemplateModel.SETTINGS, Map.of("image", "itzg/minecraft-server", GamePackages.SETTING, text));
        Models.get(InstanceTemplateModel.class).save(row);
        return row.get(InstanceTemplateModel.ID);
    }
}
