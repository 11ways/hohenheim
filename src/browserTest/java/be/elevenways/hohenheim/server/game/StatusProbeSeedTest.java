package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.server.instance.OwnedFilePart;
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
import static org.assertj.core.api.Assertions.tuple;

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
            Row backend = starter(made, GameTemplateSeeder.MINECRAFT_BACKEND, GameTemplateSeeder.backendSettings());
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

            // 6. The proxy names the file it takes backends in and ships it; the backend draws from the Minecraft
            //    package asked on loopback ports, says how it takes the proxy's secret per server type and which keys
            //    of its paper-global.yml are Hohenheim's, and asks its online mode with no default instead of
            //    withholding it; both servers can run the jar in their files.
            GameTemplateSeeder.declareProxyAndBackend();
            GameTemplateSeeder.declareOwnedFileParts();
            GamePackage velocity = GamePackages.ofTemplate(fresh(proxy));
            assertThat(velocity.proxy()).as("step 6: the proxy's package names velocity.toml in its data volume")
                .extracting(ProxyConfigFile::volume, ProxyConfigFile::file, ProxyConfigFile::secretKey,
                    ProxyConfigFile::reload)
                .containsExactly("data", "velocity.toml", "forwarding-secret-file", "velocity reload");
            assertThat(Models.get(InstanceTemplateFileModel.class).findByTemplateId(proxy.get(InstanceTemplateModel.ID))
                .stream().map(file -> String.valueOf((Object) file.get(InstanceTemplateFileModel.CONTAINER_PATH)))
                .toList()).as("step 6: and ships it beside its secret file").contains("/data/velocity.toml");
            assertThat(settingsOf(backend)).as("step 6: the backend carries its package, its environment row gone")
                .containsEntry(GamePackages.SETTING, GameTemplateSeeder.BACKEND_PACKAGE)
                .doesNotContainKey(InstanceKindFields.ENVIRONMENT_VARIABLES);
            assertThat(settingsOf(backend).get("published_ports")).as("step 6: asked on loopback ports only")
                .isEqualTo(Map.of("status", "127.0.0.1::25565/tcp", "rcon", "127.0.0.1::25575/tcp"));
            GamePackage behind = GamePackages.ofTemplate(fresh(backend));
            assertThat(behind.facts().keySet()).as("step 6: the Minecraft package's facts, built on")
                .contains("players", "player_names", "version");
            assertThat(behind.asks().get("ping").port()).as("step 6: its ping on the status port").isEqualTo("status");
            assertThat(behind.secretWayFor(Map.of("TYPE", "PAPER")).variable()).as("step 6: Paper's way")
                .isEqualTo("VELOCITY_FORWARDING_SECRET");
            assertThat(behind.secretWayFor(Map.of("TYPE", "FABRIC")).variable()).as("step 6: Fabric's way")
                .isEqualTo("FABRIC_PROXY_SECRET");
            assertThat(behind.secretWayFor(Map.of("TYPE", "CUSTOM"))).as("step 6: none for a jar of its own")
                .isNull();
            assertThat(behind.ownedParts()).as("step 6: Hohenheim owns three keys of Paper's own file, nothing more")
                .extracting(OwnedFilePart::volume, OwnedFilePart::file, OwnedFilePart::owns)
                .containsExactly(tuple("data", "config/paper-global.yml", List.of("proxies.velocity.enabled",
                    "proxies.velocity.online-mode", "proxies.velocity.secret")));
            assertThat(behind.ownedParts().get(0).when().holdsFor(Map.of("TYPE", "CUSTOM")))
                .as("step 6: a server running a jar of its own gets no Paper file").isFalse();
            assertThat(behind.ownedParts().get(0).when().holdsFor(Map.of("TYPE", "PURPUR")))
                .as("step 6: Purpur reads it").isTrue();
            assertThat(velocity.ownedParts()).as("step 6: and two tables of the proxy's")
                .extracting(OwnedFilePart::file, OwnedFilePart::owns)
                .containsExactly(tuple("velocity.toml", List.of("servers", "forced-hosts")));
            assertThat(questionsOf(backend)).as("step 6: online mode asked with no default, the RCON password too")
                .contains("ONLINE_MODE=null", "RCON_PASSWORD=null", "CUSTOM_SERVER=null");
            assertThat(questionValue(backend, "ONLINE_MODE", InstanceTemplateVariableModel.DESCRIPTION))
                .as("step 6: its words state the rule behind a proxy").contains("this template's rule is off");
            assertThat(questionValue(server, "TYPE", InstanceTemplateVariableModel.SETTINGS))
                .as("step 6: the server can run what is already in its files").contains("CUSTOM")
                .contains("Run what is already in its files");
            assertThat(questionsOf(server)).as("step 6: naming the jar it runs").contains("CUSTOM_SERVER=null");
            assertThat(questionsOf(customized)).as("step 6: the edited starter still asks nothing").isEmpty();

            // 7. A server running what is already in its files says its own version: both servers' version is open
            //    to any text while the type is CUSTOM. The backend is asked on the port its server listens on, a
            //    question its owner answers (an import fills its own), which its status port follows; the edited
            //    starter is left as the operator made it.
            GameTemplateSeeder.declareOwnVersionAndPort();
            for (Row each : List.of(server, backend)) {
                assertThat(questionValue(each, "VERSION", InstanceTemplateVariableModel.SETTINGS))
                    .as("step 7: the version opens beside CUSTOM").contains("open_when=TYPE")
                    .contains("open_when_values=[CUSTOM]").contains("1.21.10");
            }
            assertThat(settingsOf(backend).get("published_ports")).as("step 7: the status port follows SERVER_PORT")
                .isEqualTo(Map.of("status", "127.0.0.1::{{SERVER_PORT}}/tcp", "rcon", "127.0.0.1::25575/tcp"));
            assertThat(questionsOf(backend)).as("step 7: asked, the game's own port its default")
                .contains("SERVER_PORT=25565");
            assertThat(settingsOf(server).get("published_ports")).as("step 7: the standalone server's ports stay")
                .isEqualTo(Map.of("game", "25565/tcp", "rcon", "127.0.0.1::25575/tcp"));
            assertThat(questionsOf(customized)).as("step 7: the edited starter still asks nothing").isEmpty();

            // 8. Its RCON the same way: an imported server keeps its own rcon.port, a question its owner answers, and
            //    the RCON port is published on the host's loopback from it, which the package's RCON ask reads; the
            //    standalone server and the edited starter are left as they are.
            GameTemplateSeeder.declareOwnRconPort();
            assertThat(settingsOf(backend).get("published_ports")).as("step 8: THE ASSERTION, RCON follows RCON_PORT")
                .isEqualTo(Map.of("status", "127.0.0.1::{{SERVER_PORT}}/tcp", "rcon", "127.0.0.1::{{RCON_PORT}}/tcp"));
            assertThat(questionsOf(backend)).as("step 8: asked, RCON's own port its default")
                .contains("RCON_PORT=25575");
            assertThat(settingsOf(server).get("published_ports")).as("step 8: the standalone server's ports stay")
                .isEqualTo(Map.of("game", "25565/tcp", "rcon", "127.0.0.1::25575/tcp"));
            assertThat(questionsOf(customized)).as("step 8: the edited starter still asks nothing").isEmpty();

            // 9. The standalone server's Players tab says who is an operator and whether the whitelist is on, read
            //    from its own files, and turns the whitelist on and off: a starter still carrying the package seeded
            //    before gains it; one an operator edited keeps exactly what it holds.
            Map<String, Object> asSeeded = new LinkedHashMap<>(settingsOf(server));
            asSeeded.put(GamePackages.SETTING, GameTemplateSeeder.MINECRAFT_PACKAGE_SNAPSHOT);
            Row seededBefore = starter(made, GameTemplateSeeder.MINECRAFT_SERVER, asSeeded);
            String ownWords = GameTemplateSeeder.MINECRAFT_PACKAGE_SNAPSHOT.replace("\"label\": \"Kick\"",
                "\"label\": \"Boot\"");
            Map<String, Object> ownPackage = new LinkedHashMap<>(asSeeded);
            ownPackage.put(GamePackages.SETTING, ownWords);
            Row editedPackage = starter(made, GameTemplateSeeder.MINECRAFT_SERVER, ownPackage);
            GameTemplateSeeder.declarePlayerFacts();
            assertThat(settingsOf(seededBefore)).as("step 9: THE ASSERTION, the starter as seeded gains today's")
                .containsEntry(GamePackages.SETTING, GameTemplateSeeder.MINECRAFT_PACKAGE);
            GamePackage.PlayerList whitelist = GamePackages.ofTemplate(fresh(seededBefore)).lists().get("whitelist");
            assertThat(List.of(String.valueOf(whitelist.toggle()),
                    GamePackages.ofTemplate(fresh(seededBefore)).lists().get("online").columns()))
                .as("step 9: its whitelist's switch and the operator column of who is online")
                .containsExactly("ListSwitch[fact=whitelisting, on=whitelist_on, off=whitelist_off]",
                    List.of("operators"));
            assertThat(settingsOf(editedPackage)).as("step 9: THE ASSERTION, the operator's own package is left")
                .containsEntry(GamePackages.SETTING, ownWords);
        } finally {
            for (Row row : made) {
                for (Row question : Models.get(InstanceTemplateVariableModel.class)
                        .findByTemplateId(row.get(InstanceTemplateModel.ID))) {
                    HardDeletes.row(Models.get(InstanceTemplateVariableModel.class), question);
                }
                for (Row file : Models.get(InstanceTemplateFileModel.class)
                        .findByTemplateId(row.get(InstanceTemplateModel.ID))) {
                    HardDeletes.row(Models.get(InstanceTemplateFileModel.class), file);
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
