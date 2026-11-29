package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.server.instance.variable.SecretVariableType;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The starters players connect to directly gained the Minecraft status probe, then their Play page and their
 * environment asked as questions, then their game package in its place, each step only while their settings are still
 * what the step before left: an operator's edit sticks, and this install's own seeded starters carry the package.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class StatusProbeSeedTest extends HohenheimHttpTestBase {

    /** The retired probe's stored key and token, frozen literals as the rows still hold them. */
    private static final String PROBE_SETTING = "status_probe";
    private static final String PROBE = "minecraft_java";

    @Test
    void onlyStartersStillAtTheirSeededSettingsGainTheStatusProbe() {
        List<Row> made = new ArrayList<>();
        try {
            // 1. This install's seeded standalone server draws from the Minecraft package, its probe gone.
            Row seeded = Models.get(InstanceTemplateModel.class).find()
                .where(InstanceTemplateModel.NAME.eq(GameTemplateSeeder.MINECRAFT_SERVER))
                .and(InstanceTemplateModel.SOURCE.eq(InstanceTemplateModel.SOURCE_STARTER))
                .orderBy(InstanceTemplateModel.ID, SortOrder.ASC).first();
            assertThat(seeded).as("step 1: the standalone starter is seeded").isNotNull();
            assertThat(settingsOf(seeded)).as("step 1: and carries the Minecraft package instead of the probe")
                .containsEntry(GamePackages.SETTING, GameTemplateSeeder.MINECRAFT_PACKAGE)
                .doesNotContainKey(PROBE_SETTING);

            // 2. Starters at the shipped baseline gain it; one an operator edited keeps exactly what it holds.
            Row server = starter(made, GameTemplateSeeder.MINECRAFT_SERVER, GameTemplateSeeder.standaloneSettings());
            Row placed = starter(made, GameTemplateSeeder.MINECRAFT_SERVER, GameTemplateSeeder.standaloneSettings());
            Row proxy = starter(made, GameTemplateSeeder.VELOCITY_PROXY, GameTemplateSeeder.velocitySettings());
            Map<String, Object> edited = new LinkedHashMap<>(GameTemplateSeeder.standaloneSettings());
            edited.put("memory_limit_mb", 4096);
            Row customized = starter(made, GameTemplateSeeder.MINECRAFT_SERVER, edited);
            GameTemplateSeeder.declareStatusProbes();
            assertThat(settingsOf(server)).as("step 2: the seeded server declares the probe")
                .containsEntry(PROBE_SETTING, PROBE);
            assertThat(settingsOf(proxy)).as("step 2: so does the seeded proxy")
                .containsEntry(PROBE_SETTING, PROBE);
            assertThat(settingsOf(customized)).as("step 2: an edited starter is left as the operator made it")
                .doesNotContainKey(PROBE_SETTING).containsEntry("memory_limit_mb", 4096);

            // 3. The same rows open on their Play page and ask the Minecraft environment as questions with help: the
            //    environment rows go from their settings, the questions hold the same values as their defaults.
            GameTemplateSeeder.declareStartupQuestions();
            assertThat(settingsOf(server)).as("step 3: the probed server opens on Play, its environment rows gone")
                .containsEntry(InstanceKindFields.PLAY_PAGE, true)
                .doesNotContainKey(InstanceKindFields.ENVIRONMENT_VARIABLES);
            assertThat(questionsOf(server)).as("step 3: and asks them, each with its default")
                .containsExactly("EULA=true", "MEMORY=1G", "TYPE=PAPER", "VERSION=LATEST");
            assertThat(questionValue(server, "VERSION", InstanceTemplateVariableModel.DESCRIPTION))
                .as("step 3: each with its one line of help")
                .isEqualTo("The game version players connect with.");
            assertThat(settingsOf(proxy)).as("step 3: the proxy opens on Play and keeps its own environment")
                .containsEntry(InstanceKindFields.PLAY_PAGE, true)
                .containsKey(InstanceKindFields.ENVIRONMENT_VARIABLES);
            assertThat(questionsOf(proxy)).as("step 3: asking nothing new").isEmpty();
            assertThat(settingsOf(customized)).as("step 3: the edited starter is left as the operator made it")
                .doesNotContainKey(InstanceKindFields.PLAY_PAGE).containsKey(InstanceKindFields.ENVIRONMENT_VARIABLES);
            assertThat(questionsOf(customized)).as("step 3: and asks nothing").isEmpty();
            assertThat(questionsOf(seeded)).as("step 3: this install's own seeded server asks them too")
                .contains("EULA=true", "MEMORY=1G", "TYPE=PAPER", "VERSION=LATEST");

            // 4. The same rows carry their game package in the probe's place: the server asks its RCON on a port only
            //    its host reaches, with a generated password it asks as a question; the edited starter keeps its own.
            GameTemplateSeeder.declareGamePackages();
            assertThat(settingsOf(server)).as("step 4: the server carries a Minecraft package, its probe gone")
                .containsKey(GamePackages.SETTING).doesNotContainKey(PROBE_SETTING);
            assertThat(GamePackages.ofTemplate(fresh(server)).lists()).as("step 4: the first one, with no Players lists")
                .isEmpty();
            assertThat(settingsOf(server).get("published_ports")).as("step 4: its RCON published on loopback only")
                .isEqualTo(Map.of("game", "25565/tcp", "rcon", "127.0.0.1::25575/tcp"));
            assertThat(questionsOf(server)).as("step 4: and it asks the RCON password, generated")
                .contains("RCON_PASSWORD=null");
            assertThat(questionValue(server, "RCON_PASSWORD", InstanceTemplateVariableModel.TYPE))
                .as("step 4: as a secret, never shown").isEqualTo(SecretVariableType.ID.toString());
            assertThat(GamePackages.ofTemplate(fresh(proxy))).as("step 4: the proxy draws from its own package")
                .extracting(GamePackage::name).isEqualTo("Velocity");
            assertThat(settingsOf(customized)).as("step 4: the edited starter is left as the operator made it")
                .doesNotContainKey(GamePackages.SETTING);

            // 5. The servers ask version, server type, memory and the EULA first, then the RCON password; the
            //    edited starter asks nothing to reorder. A starter whose operator placed its questions, even in the
            //    very order of their keys, keeps that order: unplaced is null, never a position.
            var questions = Models.get(InstanceTemplateVariableModel.class);
            List<Row> byKey = questions.findByTemplateId(placed.get(InstanceTemplateModel.ID));
            for (int index = 0; index < byKey.size(); index++) {
                Row question = byKey.get(index);
                question.set(InstanceTemplateVariableModel.POSITION, index);
                questions.save(question);
            }
            GameTemplateSeeder.orderStartupQuestions();
            assertThat(questionsOf(server)).as("step 5: the starter's questions in their order")
                .containsExactly("VERSION=LATEST", "TYPE=PAPER", "MEMORY=1G", "EULA=true", "RCON_PASSWORD=null");
            assertThat(questionsOf(placed)).as("step 5: the operator's placed order stays")
                .containsExactly("EULA=true", "MEMORY=1G", "RCON_PASSWORD=null", "TYPE=PAPER", "VERSION=LATEST");
            GameTemplateSeeder.declarePlayerLists();
            assertThat(settingsOf(server)).as("step 5: the server carries today's Minecraft package")
                .containsEntry(GamePackages.SETTING, GameTemplateSeeder.MINECRAFT_PACKAGE);
            assertThat(GamePackages.ofTemplate(fresh(server)).lists().keySet())
                .as("step 5: with who is online, who is banned and the whitelist")
                .containsExactly("online", "banned", "whitelist");
        } finally {
            for (Row row : made) {
                for (Row question : Models.get(InstanceTemplateVariableModel.class)
                        .findByTemplateId(row.get(InstanceTemplateModel.ID))) {
                    HardDeletes.row(Models.get(InstanceTemplateVariableModel.class), question);
                }
                HardDeletes.row(Models.get(InstanceTemplateModel.class), row);
            }
        }
    }

    /** @return a starter template row as a seed writes it */
    private static Row starter(List<Row> made, String name, Map<String, Object> settings) {
        var templates = Models.get(InstanceTemplateModel.class);
        Row row = templates.createEmptyRow();
        row.set(InstanceTemplateModel.NAME, name);
        row.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
        row.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(settings));
        row.set(InstanceTemplateModel.SOURCE, InstanceTemplateModel.SOURCE_STARTER);
        templates.save(row);
        made.add(row);
        return row;
    }

    /** @return the template's questions as KEY=default, in key order */
    private static List<String> questionsOf(Row template) {
        return Models.get(InstanceTemplateVariableModel.class).findByTemplateId(template.get(InstanceTemplateModel.ID))
            .stream().map(question -> question.get(InstanceTemplateVariableModel.KEY) + "="
                + question.get(InstanceTemplateVariableModel.DEFAULT_VALUE)).toList();
    }

    /** @return what one of the template's questions holds in a column */
    private static String questionValue(Row template, String key, Field<?, ?> column) {
        return Models.get(InstanceTemplateVariableModel.class).findByTemplateId(template.get(InstanceTemplateModel.ID))
            .stream().filter(question -> key.equals(question.get(InstanceTemplateVariableModel.KEY)))
            .map(question -> String.valueOf((Object) question.get(column)))
            .findFirst().orElse("");
    }

    /** @return the template as stored now, not as this test's row last held it */
    private static Row fresh(Row template) {
        return Models.get(InstanceTemplateModel.class).findById(template.get(InstanceTemplateModel.ID));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> settingsOf(Row template) {
        return (Map<String, Object>) fresh(template).get(InstanceTemplateModel.SETTINGS);
    }
}
