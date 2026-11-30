package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.game.GameDomains;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.game.GameTemplateSeeder;
import be.elevenways.hohenheim.server.game.ProxyConfigFile;
import be.elevenways.hohenheim.server.instance.FileFormat;
import be.elevenways.hohenheim.server.instance.OwnedFileParts;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.FileStagingSupport.StagedFile;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.docker.FakeContainerFiles;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * An app's config files as they are staged when its package owns a part of them, over the real
 * {@code DockerInstanceRuntime} and {@code DockerClient} against an in-memory container filesystem: a file the
 * workload holds keeps every byte but Hohenheim's keys, one it lacks is staged whole, a file nobody owns a part of is
 * staged as it is rendered, and a file that cannot be read, or is no file, is refused with nothing written.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class OwnedFilePartsJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** A package owning one table of a TOML file in the data volume. */
    private static final String TOML_OWNER = """
        {"v": 1, "name": "Owned TOML", "files": [{"volume": "data", "file": "server.toml", "format": "hohenheim:toml",
                                                   "owns": ["rcon"]}]}
        """;

    /** A backend's package owning three keys of Paper's own file in its data volume, a file only Paper reads. */
    private static final String BACKEND = """
        {"v": 1, "name": "Owned parts backend",
         "files": [{"volume": "data", "file": "config/paper-global.yml", "format": "hohenheim:yaml",
                    "owns": ["proxies.velocity.enabled", "proxies.velocity.online-mode", "proxies.velocity.secret"],
                    "when": {"TYPE": ["PAPER"]}}]}
        """;

    /** A proxy operator's own velocity.toml, with entries Hohenheim never made, his comments among them. */
    private static final String OPERATORS = """
        # my network
        bind = "0.0.0.0:25577"

        [servers]
        # the old hub
        lobby = "10.0.0.6:25565"
        ekanite = "10.0.0.5:25565" # survival
        try = ["lobby", "ekanite"]

        [forced-hosts]
        # straight to survival
        "survival.example.com" = ["ekanite"]

        [advanced]
        compression-level = 9
        """;

    /** Paper's file as Paper rewrote it and its owner edited it. */
    private static final String PAPERS = """
        # This is the main configuration file for Paper.
        _version: 31
        chunk-loading-basic:
          player-max-chunk-send-rate: 75.0
        proxies:
          bungee-cord:
            online-mode: true
          velocity:
            enabled: false
            online-mode: false
            secret: ''
        """;

    /** The template's file, rendered with the app's variables: what Hohenheim writes of it. */
    private static final String RENDERED = """
        # Managed by hohenheim: Velocity player-info forwarding.
        proxies:
          velocity:
            enabled: true
            online-mode: true
            secret: "s3cr3t"
        """;

    @Test
    void onlyTheOwnedKeysOfAnOwnersFileAreStaged() {
        Db.run(APP.database(), () -> {
            int id = app("owned-parts-backend", BACKEND, "PAPER");
            Row backend = Models.get(InstanceModel.class).findById(id);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            FakeContainerFiles daemon = new FakeContainerFiles(handle, OwnerLabels.of(InstanceModel.MODEL_ID, id))
                .directory("/data").directory("/data/config").file("/data/config/paper-global.yml", PAPERS);
            DockerInstanceRuntime runtime = new DockerInstanceRuntime(new DockerClient(daemon),
                WorkloadNetworkPolicy.forHost("local"));
            StagedFile paper = new StagedFile("/data/config/paper-global.yml", RENDERED, "0644");
            StagedFile other = new StagedFile("/data/server.properties", "motd=Hi\n", "0644");

            // 1. The owner's file keeps its comment, its settings and bungee-cord's online mode; the three keys
            //    Hohenheim owns take the rendered values. A file no part names is staged as rendered.
            List<StagedFile> staged = carried(backend, runtime, handle, List.of(paper, other));
            assertThat(staged.get(0).content()).as("step 1: THE ASSERTION, only Hohenheim's keys changed")
                .isEqualTo(PAPERS.replace("enabled: false", "enabled: true")
                    .replace("    online-mode: false", "    online-mode: true")
                    .replace("secret: ''", "secret: \"s3cr3t\""));
            assertThat(staged.get(1)).as("step 1: a file nobody owns a part of, as rendered").isEqualTo(other);

            // 2. A workload that holds no such file yet gets the rendered file whole: its starting document.
            FakeContainerFiles fresh = new FakeContainerFiles(handle, OwnerLabels.of(InstanceModel.MODEL_ID, id))
                .directory("/data");
            assertThat(carried(backend, new DockerInstanceRuntime(new DockerClient(fresh),
                    WorkloadNetworkPolicy.forHost("local")), handle, List.of(paper)))
                .as("step 2: staged whole").containsExactly(paper);

            // 3. An owner's file Hohenheim cannot read its keys in is refused by its words, and nothing is staged.
            FakeContainerFiles broken = new FakeContainerFiles(handle, OwnerLabels.of(InstanceModel.MODEL_ID, id))
                .directory("/data").directory("/data/config")
                .file("/data/config/paper-global.yml", "proxies:\n\tvelocity: {}\n");
            Throwable unreadable = catchThrowable(() -> carried(backend, new DockerInstanceRuntime(
                new DockerClient(broken), WorkloadNetworkPolicy.forHost("local")), handle, List.of(paper)));
            assertThat(keyOf(unreadable)).as("step 3: refused by its words, as the owner's file")
                .isEqualTo("config_file_part_unreadable");
            Throwable own = catchThrowable(() -> carried(backend, runtime, handle,
                List.of(new StagedFile("/data/config/paper-global.yml", "proxies:\n\tvelocity: {}\n", "0644"))));
            assertThat(keyOf(own)).as("step 3: a tab in Hohenheim's own copy is said to be its own")
                .isEqualTo("config_file_part_own_unreadable");

            // 4. A link where the file should be is no file of the owner's to write into.
            FakeContainerFiles linked = new FakeContainerFiles(handle, OwnerLabels.of(InstanceModel.MODEL_ID, id))
                .directory("/data").directory("/data/config").file("/etc/shadow", "secret")
                .symlink("/data/config/paper-global.yml", "/etc/shadow");
            assertThat(keyOf(catchThrowable(() -> carried(backend, new DockerInstanceRuntime(
                new DockerClient(linked), WorkloadNetworkPolicy.forHost("local")), handle, List.of(paper)))))
                .as("step 4: refused").isEqualTo("config_file_part_not_a_file");

            // 5. A server type that reads no such file keeps no record of it: the package's when is not held, so the
            //    row goes at its staging, nothing stages it and no file tool refuses it as managed; the file nobody
            //    owns a part of stays.
            int customId = app("owned-parts-custom", BACKEND, "CUSTOM");
            Row custom = Models.get(InstanceModel.class).findById(customId);
            List<Row> rows = new ArrayList<>();
            for (StagedFile each : List.of(paper, other)) {
                Row file = Models.get(InstanceFileModel.class).createEmptyRow();
                file.set(InstanceFileModel.INSTANCE_ID, customId);
                file.set(InstanceFileModel.CONTAINER_PATH, each.containerPath());
                file.set(InstanceFileModel.CONTENT, each.content());
                file.set(InstanceFileModel.MODE, each.mode());
                Models.get(InstanceFileModel.class).save(file);
                rows.add(file);
            }
            assertThat(OwnedFileParts.applicable(custom, rows)).as("step 5: only the file nobody owns a part of")
                .extracting(row -> (String) row.get(InstanceFileModel.CONTAINER_PATH))
                .containsExactly("/data/server.properties");
            assertThat(Models.get(InstanceFileModel.class).findByInstanceId(customId))
                .as("step 5: THE ASSERTION, the Paper-only record is gone")
                .extracting(row -> (String) row.get(InstanceFileModel.CONTAINER_PATH))
                .containsExactly("/data/server.properties");

            // 5b. The server goes back to Paper: the rows are derived from its template each time, so the row the rule
            //     removed is made again from the template's file, no tombstone keeping it away.
            Row paperTemplate = Models.get(InstanceTemplateModel.class).createEmptyRow();
            paperTemplate.set(InstanceTemplateModel.NAME, "owned-parts-backend-template");
            paperTemplate.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
            paperTemplate.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine", "tag",
                "latest", "volumes", Map.of("data", "/data"), GamePackages.SETTING, BACKEND)));
            Models.get(InstanceTemplateModel.class).save(paperTemplate);
            Row shipped = Models.get(InstanceTemplateFileModel.class).createEmptyRow();
            shipped.set(InstanceTemplateFileModel.TEMPLATE_ID, paperTemplate.get(InstanceTemplateModel.ID));
            shipped.set(InstanceTemplateFileModel.CONTAINER_PATH, paper.containerPath());
            shipped.set(InstanceTemplateFileModel.CONTENT, RENDERED);
            shipped.set(InstanceTemplateFileModel.MODE, "0640");
            Models.get(InstanceTemplateFileModel.class).save(shipped);
            Map<String, Object> backToPaper = new LinkedHashMap<>(InstanceModel.settingsOf(custom));
            backToPaper.put(InstanceKindFields.ENVIRONMENT_VARIABLES, Map.of("TYPE", "PAPER"));
            custom.set(InstanceModel.SETTINGS, backToPaper);
            custom.set(InstanceModel.TEMPLATE_ID, paperTemplate.get(InstanceTemplateModel.ID));
            Models.get(InstanceModel.class).save(custom);
            assertThat(OwnedFileParts.applicable(custom, Models.get(InstanceFileModel.class)
                    .findByInstanceId(customId)))
                .as("step 5b: THE ASSERTION, the Paper file's row is back, from the template")
                .extracting(row -> (String) row.get(InstanceFileModel.CONTAINER_PATH))
                .containsExactly("/data/server.properties", "/data/config/paper-global.yml");
            Row back = Models.get(InstanceFileModel.class).find().where(InstanceFileModel.INSTANCE_ID.eq(customId))
                .and(InstanceFileModel.CONTAINER_PATH.eq(paper.containerPath())).first();
            assertThat(List.of((String) back.get(InstanceFileModel.CONTENT), (String) back.get(InstanceFileModel.MODE)))
                .as("step 5b: as the template ships it").containsExactly(RENDERED, "0640");

            // 6. A template whose package owns a TOML table its own copy of the file lacks is refused where that file
            //    is known, its write naming the table, never left to a staging that would skip it without a word.
            Row template = Models.get(InstanceTemplateModel.class).createEmptyRow();
            template.set(InstanceTemplateModel.NAME, "owned-parts-toml");
            template.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
            template.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine", "tag", "latest",
                "volumes", Map.of("data", "/data"), GamePackages.SETTING, TOML_OWNER)));
            Models.get(InstanceTemplateModel.class).save(template);
            Row file = Models.get(InstanceTemplateFileModel.class).createEmptyRow();
            file.set(InstanceTemplateFileModel.TEMPLATE_ID, template.get(InstanceTemplateModel.ID));
            file.set(InstanceTemplateFileModel.CONTAINER_PATH, "/data/server.toml");
            file.set(InstanceTemplateFileModel.CONTENT, "[server]\nport = 25565\n");
            file.set(InstanceTemplateFileModel.MODE, "0644");
            assertThat(keyOf(catchThrowable(() -> Models.get(InstanceTemplateFileModel.class).save(file))))
                .as("step 6: refused, naming the table the file lacks").isEqualTo("game_package_part_placeless");
            file.set(InstanceTemplateFileModel.CONTENT, "[server]\nport = 25565\n\n[rcon]\nenabled = true\n");
            Models.get(InstanceTemplateFileModel.class).save(file);
            assertThat((Object) file.get(InstanceTemplateFileModel.ID)).as("step 6: with the table it is kept")
                .isNotNull();
        });
    }

    @Test
    void aProxyOperatorsEntriesCommentsOwnerAndModeOutliveHohenheimsBackends() {
        Db.run(APP.database(), () -> {
            int id = app("owned-parts-proxy", GameTemplateSeeder.VELOCITY_PACKAGE, null);
            Row proxy = Models.get(InstanceModel.class).findById(id);
            ProxyConfigFile config = GamePackages.of(proxy).proxy();
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            String craftmine = ControllerScope.handle(ControllerScope.KIND_INSTANCE, 9001);
            String beta = ControllerScope.handle(ControllerScope.KIND_INSTANCE, 9002);
            FakeContainerFiles daemon = new FakeContainerFiles(handle, OwnerLabels.of(InstanceModel.MODEL_ID, id))
                .directory("/").directory("/data", "1001:1001").file("/data/velocity.toml", OPERATORS)
                .owned("/data/velocity.toml", "1001:1001", 0640);
            DockerInstanceRuntime runtime = new DockerInstanceRuntime(new DockerClient(daemon),
                WorkloadNetworkPolicy.forHost("local"));

            // 1. Add: Hohenheim's backend and address join the operator's, his entries, comments and try names kept
            //    in place, Hohenheim's tried backend after his; the file keeps its owner and mode.
            String added = staged(proxy, runtime, daemon, handle, config.withBackends(OPERATORS,
                List.of(new ProxyConfigFile.Backend("craftmine", craftmine, 8200, true)),
                List.of(new ProxyConfigFile.ForcedHost("mine.example.com", List.of("craftmine"))), Set.of())
                .document());
            assertThat(added).as("step 1: THE ASSERTION, every entry of his kept, Hohenheim's added")
                .isEqualTo(OPERATORS
                    .replace("try = [\"lobby\", \"ekanite\"]\n", "craftmine = \"" + craftmine
                        + ":8200\"\ntry = [\"lobby\", \"ekanite\", \"craftmine\"]\n")
                    .replace("[\"ekanite\"]\n\n", "[\"ekanite\"]\n\"mine.example.com\" = [\"craftmine\"]\n\n"));
            assertThat(daemon.ownerOf("/data/velocity.toml")).as("step 1: the owner unchanged").isEqualTo("1001:1001");
            assertThat(daemon.modeOf("/data/velocity.toml")).as("step 1: the mode unchanged").isEqualTo(0640);

            // 2. Rename: the old name leaves the file, his entries stay where they were.
            String renamed = staged(proxy, runtime, daemon, handle, config.withBackends(added,
                List.of(new ProxyConfigFile.Backend("april", craftmine, 8200, true)),
                List.of(new ProxyConfigFile.ForcedHost("mine.example.com", List.of("april"))), Set.of())
                .document());
            assertThat(renamed).as("step 2: the rename replaces only Hohenheim's own line and names")
                .isEqualTo(added.replace("craftmine = ", "april = ").replace("\"craftmine\"]", "\"april\"]"));

            // 3. Reorder: Hohenheim's tried backends stand where its first one stood, his names around them.
            List<ProxyConfigFile.Backend> both = List.of(new ProxyConfigFile.Backend("beta", beta, 25565, true),
                new ProxyConfigFile.Backend("april", craftmine, 8200, true));
            List<ProxyConfigFile.ForcedHost> mine = List.of(new ProxyConfigFile.ForcedHost("mine.example.com",
                List.of("april")));
            String reordered = staged(proxy, runtime, daemon, handle, config.withBackends(renamed, both, mine,
                Set.of()).document());
            assertThat(reordered).as("step 3: Hohenheim's order, his names first as they were")
                .contains("try = [\"lobby\", \"ekanite\", \"beta\", \"april\"]\n")
                .contains("# the old hub\nlobby = \"10.0.0.6:25565\"\nekanite = \"10.0.0.5:25565\" # survival\n");

            // 4. His own forced host to a backend of Hohenheim's stays his while that backend does; it goes with the
            //    backend, never left pointing at nothing, and the write names it.
            String his = reordered.replace("\"mine.example.com\"", "\"lan.example.com\" = [\"beta\"]\n"
                + "\"mine.example.com\"");
            assertThat(config.withBackends(his, both, mine, Set.of()).document())
                .as("step 4: his forced host kept as he wrote it").isEqualTo(his);
            ProxyConfigFile.Written betaGone = config.withBackends(his, both.subList(1, 2), mine, Set.of());
            assertThat(betaGone.droppedHosts()).as("step 4: it went with beta, named")
                .containsExactly("lan.example.com");
            String withoutBeta = staged(proxy, runtime, daemon, handle, betaGone.document());
            assertThat(withoutBeta).as("step 4: neither beta nor the host to it left")
                .doesNotContain("lan.example.com").doesNotContain("beta =")
                .contains("try = [\"lobby\", \"ekanite\", \"april\"]\n");

            // 5. Remove: with no backend of Hohenheim's left and its address withdrawn the file is the operator's
            //    again, byte for byte, his owner and mode never touched.
            String removed = staged(proxy, runtime, daemon, handle, config.withBackends(withoutBeta, List.of(),
                List.of(), Set.of("mine.example.com")).document());
            assertThat(removed).as("step 5: THE ASSERTION, the operator's file exactly as he wrote it")
                .isEqualTo(OPERATORS);
            assertThat(daemon.ownerOf("/data/velocity.toml")).as("step 5: the owner unchanged").isEqualTo("1001:1001");
            assertThat(daemon.modeOf("/data/velocity.toml")).as("step 5: the mode unchanged").isEqualTo(0640);

            // 6. A name of his is refused in words, never taken over.
            Throwable taken = catchThrowable(() -> config.withBackends(OPERATORS,
                List.of(new ProxyConfigFile.Backend("lobby", craftmine, 8200, true)), List.of(), Set.of()));
            assertThat(taken).as("step 6: his lobby is his").isInstanceOf(FileFormat.Taken.class);
            assertThat(((FileFormat.Taken) taken).key()).as("step 6: naming it").isEqualTo("lobby");

            // 7. A forced host he wrote into the file itself after Hohenheim's last write is his, byte for byte: a
            //    deploy's staging keeps it, and the next write takes it into Hohenheim's copy, its own withdrawal
            //    the only forced host it takes out.
            String copy = config.withBackends(OPERATORS, List.of(new ProxyConfigFile.Backend("april", craftmine,
                8200, true)), List.of(new ProxyConfigFile.ForcedHost("mine.example.com", List.of("april"))), Set.of())
                .document();
            String his7 = copy.replace("\"mine.example.com\"", "\"lan.example.com\" = [\"april\"]\n"
                + "\"mine.example.com\"");
            FakeContainerFiles held = new FakeContainerFiles(handle, OwnerLabels.of(InstanceModel.MODEL_ID, id))
                .directory("/").directory("/data", "1001:1001").file("/data/velocity.toml", his7);
            DockerInstanceRuntime holding = new DockerInstanceRuntime(new DockerClient(held),
                WorkloadNetworkPolicy.forHost("local"));
            assertThat(staged(proxy, holding, held, handle, copy, false)).as("step 7: THE ASSERTION, a deploy keeps it")
                .isEqualTo(his7);
            String written = config.withBackends(config.withHostsOf(copy, his7), List.of(new ProxyConfigFile.Backend(
                "april", craftmine, 8200, true)), List.of(), Set.of("mine.example.com")).document();
            assertThat(staged(proxy, holding, held, handle, written, true)).as("step 7: the write withdraws its own")
                .isEqualTo(his7.replace("\"mine.example.com\" = [\"april\"]\n", ""));

            // 7b. A forced host Hohenheim withdrew while the proxy's file could not take it (no container then, the
            //     write's staging deferred) is no operator's: its hostname is an address of this install no address
            //     of the proxy declares, so the deploy's staging withdraws it; his own beside it stays his.
            siteDomain("gone.owned-parts.test");
            held.file("/data/velocity.toml", his7.replace("\"lan.example.com\"",
                "\"gone.owned-parts.test\" = [\"april\"]\n\"lan.example.com\""));
            assertThat(staged(proxy, holding, held, handle, copy, false))
                .as("step 7b: THE ASSERTION, the unstaged withdrawal lands, his host stays").isEqualTo(his7);
            String rewritten = config.withHostsOf(copy, his7.replace("\"lan.example.com\"",
                "\"gone.owned-parts.test\" = [\"april\"]\n\"lan.example.com\""));
            assertThat(rewritten).as("step 7b: the next write never takes it into Hohenheim's copy as his")
                .doesNotContain("gone.owned-parts.test").contains("lan.example.com");

            // 8. A renamed backend keeps its line where his entries put it, and the try list keeps its comments.
            String laidOut = OPERATORS.replace("try = [\"lobby\", \"ekanite\"]\n", "try = [\n    \"lobby\", # hub\n"
                + "    # ours\n    \"craftmine\",\n] # tried in order\n").replace("lobby = \"10.0.0.6:25565\"\n",
                "lobby = \"10.0.0.6:25565\"\ncraftmine = \"" + craftmine + ":8200\"\n");
            assertThat(config.withBackends(laidOut, List.of(new ProxyConfigFile.Backend("april", craftmine, 8200,
                true)), List.of(), Set.of()).document()).as("step 8: renamed in place, every comment kept")
                .isEqualTo(laidOut.replace("craftmine = ", "april = ").replace("\"craftmine\",", "\"april\","));

            // 9. The app's data volume moves to /home/container: its secret file's row follows the volume, and the
            //    template's leftover proxy file goes, the one in the volume being the proxy's own; nothing is left to
            //    land in the container's layer at /data.
            for (String path : List.of("/data/velocity.toml", "/data/forwarding.secret")) {
                Row file = Models.get(InstanceFileModel.class).createEmptyRow();
                file.set(InstanceFileModel.INSTANCE_ID, id);
                file.set(InstanceFileModel.CONTAINER_PATH, path);
                file.set(InstanceFileModel.CONTENT, "left by the template\n");
                file.set(InstanceFileModel.MODE, "0644");
                Models.get(InstanceFileModel.class).save(file);
            }
            Map<String, Object> moved = new LinkedHashMap<>(InstanceModel.settingsOf(proxy));
            moved.put("volumes", Map.of("data", "/home/container"));
            proxy.set(InstanceModel.SETTINGS, moved);
            Models.get(InstanceModel.class).save(proxy);
            assertThat(Models.get(InstanceFileModel.class).find().where(InstanceFileModel.INSTANCE_ID.eq(id)).all())
                .as("step 9: THE ASSERTION, the secret under the new mount, no proxy file row left")
                .extracting(row -> (String) row.get(InstanceFileModel.CONTAINER_PATH))
                .containsExactly("/home/container/forwarding.secret");

            // 10. An install whose proxy moved its mount before the rows followed one: an app made from a template
            //     mounting data at /data, its own mount /home/container, its template's rows still at /data. The boot's
            //     one-time sweep moves them as the move would have; nothing is left for the container's layer.
            Row template = Models.get(InstanceTemplateModel.class).createEmptyRow();
            template.set(InstanceTemplateModel.NAME, "owned-parts-velocity-template");
            template.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
            template.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine", "tag",
                "latest", "volumes", Map.of("data", "/data"))));
            Models.get(InstanceTemplateModel.class).save(template);
            int imported = app("owned-parts-imported-proxy", GameTemplateSeeder.VELOCITY_PACKAGE, null);
            Row importedRow = Models.get(InstanceModel.class).findById(imported);
            Map<String, Object> mounted = new LinkedHashMap<>(InstanceModel.settingsOf(importedRow));
            mounted.put("volumes", Map.of("data", "/home/container"));
            importedRow.set(InstanceModel.SETTINGS, mounted);
            importedRow.set(InstanceModel.TEMPLATE_ID, template.get(InstanceTemplateModel.ID));
            Models.get(InstanceModel.class).save(importedRow);
            for (String path : List.of("/data/velocity.toml", "/data/forwarding.secret")) {
                Row file = Models.get(InstanceFileModel.class).createEmptyRow();
                file.set(InstanceFileModel.INSTANCE_ID, imported);
                file.set(InstanceFileModel.CONTAINER_PATH, path);
                file.set(InstanceFileModel.CONTENT, "left by the template\n");
                file.set(InstanceFileModel.MODE, "0644");
                Models.get(InstanceFileModel.class).save(file);
            }
            GameDomains.followTemplateVolumes();
            assertThat(Models.get(InstanceFileModel.class).findByInstanceId(imported))
                .as("step 10: THE ASSERTION, followed at boot as a mount change would have")
                .extracting(row -> (String) row.get(InstanceFileModel.CONTAINER_PATH))
                .containsExactly("/home/container/forwarding.secret");
        });
    }

    /** @return the proxy's file as the container holds it after Hohenheim's copy is staged into it */
    private static String staged(Row proxy, DockerInstanceRuntime runtime, FakeContainerFiles daemon, String handle,
                                 String row) {
        return staged(proxy, runtime, daemon, handle, row, true);
    }

    /** @param withdrawing whether the staging pushes a write made from the file the container holds */
    private static String staged(Row proxy, DockerInstanceRuntime runtime, FakeContainerFiles daemon, String handle,
                                 String row, boolean withdrawing) {
        try {
            runtime.stageFiles(handle, OwnedFileParts.carried(proxy, runtime, handle,
                List.of(new StagedFile("/data/velocity.toml", row, "0644")), withdrawing),
                OwnerLabels.of(InstanceModel.MODEL_ID, proxy.get(InstanceModel.ID)));
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
        return daemon.text("/data/velocity.toml");
    }

    /** Gives this install an address under {@code hostname}, as a site's domain. */
    private static void siteDomain(String hostname) {
        Row site = Models.get(SiteModel.class).createEmptyRow();
        site.set(SiteModel.NAME, hostname);
        site.set(SiteModel.SLUG, hostname.replace('.', '-'));
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        site.set(SiteModel.STATUS, "active");
        site.set(SiteModel.ENABLED, true);
        Models.get(SiteModel.class).save(site);
        Row domain = Models.get(SiteDomainModel.class).createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, site.get(SiteModel.ID));
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        Models.get(SiteDomainModel.class).save(domain);
    }

    private static List<StagedFile> carried(Row app, DockerInstanceRuntime runtime, String handle,
                                            List<StagedFile> rendered) {
        try {
            return OwnedFileParts.carried(app, runtime, handle, rendered, false);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private static String keyOf(Throwable refused) {
        assertThat(refused).as("a refusal is a Violations").isInstanceOf(Violations.class);
        return ((Violations) refused).all().get(0).message().key();
    }

    /**
     * @param type the server type its environment holds, null for none
     * @return the id of a template-less app with its own package and a data volume at /data
     */
    private static int app(String name, String gamePackage, String type) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "alpine");
        settings.put("tag", "latest");
        settings.put("volumes", Map.of("data", "/data"));
        settings.put(GamePackages.SETTING, gamePackage);
        if (type != null) {
            settings.put(InstanceKindFields.ENVIRONMENT_VARIABLES, Map.of("TYPE", type));
        }
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }
}
