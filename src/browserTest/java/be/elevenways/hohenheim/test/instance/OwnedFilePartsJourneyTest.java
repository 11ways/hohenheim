package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.files.InstanceSftpRealm;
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
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.SftpTestClient;
import be.elevenways.hohenheim.test.docker.FakeContainerFiles;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.auth.server.SshKeys;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static be.elevenways.hohenheim.test.TestAccessContexts.contextFor;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.groups.Tuple.tuple;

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
                "latest", GamePackages.SETTING, BACKEND)));
            Models.get(InstanceTemplateModel.class).save(paperTemplate);
            TestWorkloads.declareTemplateVolumes(paperTemplate.get(InstanceTemplateModel.ID), Map.of("data", "/data"));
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
                GamePackages.SETTING, TOML_OWNER)));
            Models.get(InstanceTemplateModel.class).save(template);
            TestWorkloads.declareTemplateVolumes(template.get(InstanceTemplateModel.ID), Map.of("data", "/data"));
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
            //    deploy's staging keeps it, and the next write splices the file as the proxy holds it, its own
            //    withdrawal the only forced host it takes out.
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
            String written = config.withBackends(his7, List.of(new ProxyConfigFile.Backend("april", craftmine, 8200,
                true)), List.of(), Set.of("mine.example.com")).document();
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
            String withGone = his7.replace("\"lan.example.com\"", "\"gone.owned-parts.test\" = [\"april\"]\n"
                + "\"lan.example.com\"");
            String rewritten = config.withBackends(withGone, List.of(new ProxyConfigFile.Backend("april", craftmine,
                8200, true)), List.of(new ProxyConfigFile.ForcedHost("mine.example.com", List.of("april"))),
                config.unstagedIn(withGone, Set.of("mine.example.com"))).document();
            assertThat(rewritten).as("step 7b: the next write never keeps it as his")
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
                templateCopy(id, path);
            }
            remount(id, "data", "/home/container");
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
                "latest")));
            Models.get(InstanceTemplateModel.class).save(template);
            TestWorkloads.declareTemplateVolumes(template.get(InstanceTemplateModel.ID), Map.of("data", "/data"));
            int imported = app("owned-parts-imported-proxy", GameTemplateSeeder.VELOCITY_PACKAGE, null);
            remount(imported, "data", "/home/container");
            Row importedRow = Models.get(InstanceModel.class).findById(imported);
            importedRow.set(InstanceModel.TEMPLATE_ID, template.get(InstanceTemplateModel.ID));
            Models.get(InstanceModel.class).save(importedRow);
            for (String path : List.of("/data/velocity.toml", "/data/forwarding.secret")) {
                templateCopy(imported, path);
            }
            GameDomains.followTemplateVolumes();
            assertThat(Models.get(InstanceFileModel.class).findByInstanceId(imported))
                .as("step 10: THE ASSERTION, followed at boot as a mount change would have")
                .extracting(row -> (String) row.get(InstanceFileModel.CONTAINER_PATH))
                .containsExactly("/home/container/forwarding.secret");

            // 11. K4: the template ships velocity.toml naming forwarding.secret, and the forwarding.secret beside it;
            //     the proxy's own file in the volume names forwardingsecret.txt. The starter's secret row no longer
            //     applies: it goes, and the copy Hohenheim wrote from it goes from the volume (exactly its bytes); the
            //     proxy's own secret file is never touched.
            for (String[] shipped : List.of(new String[] {"/data/velocity.toml", GameTemplateSeeder.VELOCITY_CONFIG},
                    new String[] {"/data/forwarding.secret", "{{FORWARDING_SECRET}}"})) {
                Row file = Models.get(InstanceTemplateFileModel.class).createEmptyRow();
                file.set(InstanceTemplateFileModel.TEMPLATE_ID, template.get(InstanceTemplateModel.ID));
                file.set(InstanceTemplateFileModel.CONTAINER_PATH, shipped[0]);
                file.set(InstanceTemplateFileModel.CONTENT, shipped[1]);
                file.set(InstanceTemplateFileModel.MODE, "0644");
                Models.get(InstanceTemplateFileModel.class).save(file);
            }
            String importedHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, imported);
            String ownSecretFile = "forwarding-secret-file = \"forwardingsecret.txt\"\n" + OPERATORS;
            FakeContainerFiles volume = new FakeContainerFiles(importedHandle,
                OwnerLabels.of(InstanceModel.MODEL_ID, imported)).directory("/").directory("/home")
                .directory("/home/container", "1001:1001").file("/home/container/velocity.toml", ownSecretFile)
                .file("/home/container/forwardingsecret.txt", "his own secret")
                .file("/home/container/forwarding.secret", "left by the template\n");
            DockerClient.overrideLocalTransportForTest(() -> volume);
            try {
                Row importedApp = Models.get(InstanceModel.class).findById(imported);
                GameDomains.StarterSecret starter = GameDomains.starterSecret(importedApp);
                assertThat(starter).as("step 11: the template's secret file, at the app's mount").isNotNull();
                assertThat(starter.path()).isEqualTo("/home/container/forwarding.secret");
                assertThat(starter.named()).as("step 11: which his own file does not name").isFalse();
                assertThat(OwnedFileParts.applicable(importedApp,
                        Models.get(InstanceFileModel.class).findByInstanceId(imported)))
                    .as("step 11: THE ASSERTION, nothing left to stage beside his own file").isEmpty();
                assertThat(Models.get(InstanceFileModel.class).findByInstanceId(imported))
                    .as("step 11: and no record of it left").isEmpty();
                assertThat(volume.exists("/home/container/forwarding.secret"))
                    .as("step 11: the copy Hohenheim wrote is gone from his volume").isFalse();
                assertThat(volume.text("/home/container/forwardingsecret.txt"))
                    .as("step 11: his own secret file untouched").isEqualTo("his own secret");

                // 11b. His file names forwarding.secret again: the starter's row is made again from the template, so
                //      the next staging writes the file his proxy reads.
                volume.file("/home/container/velocity.toml",
                    ownSecretFile.replace("forwardingsecret.txt", "forwarding.secret"));
                assertThat(OwnedFileParts.applicable(importedApp,
                        Models.get(InstanceFileModel.class).findByInstanceId(imported)))
                    .as("step 11b: the starter's secret file applies again, made from the template")
                    .extracting(row -> (String) row.get(InstanceFileModel.CONTAINER_PATH),
                        row -> (String) row.get(InstanceFileModel.CONTENT))
                    .containsExactly(tuple("/home/container/forwarding.secret",
                        "{{FORWARDING_SECRET}}"));
            } finally {
                DockerClient.overrideLocalTransportForTest(null);
            }
        });
    }

    /**
     * The owner's writes of a file Hohenheim owns a part of, through every lane that writes it (the file manager,
     * SFTP's spool, a set of its config-file row): his bytes land in his file, Hohenheim's keys carried in, and a
     * write that changes one of Hohenheim's keys is refused naming it. A forced host no game address of the proxy
     * declares is his, whatever it routes to.
     */
    @Test
    void anOwnersWriteOfHisFileLandsWithHohenheimsKeysKept() {
        Db.run(APP.database(), () -> {
            int id = app("owned-parts-owners-proxy", GameTemplateSeeder.VELOCITY_PACKAGE, null);
            Row proxy = Models.get(InstanceModel.class).findById(id);
            ProxyConfigFile config = GamePackages.of(proxy).proxy();
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            String craftmine = ControllerScope.handle(ControllerScope.KIND_INSTANCE, 9001);
            String beta = ControllerScope.handle(ControllerScope.KIND_INSTANCE, 9002);
            String ours = config.withBackends(OPERATORS, List.of(
                    new ProxyConfigFile.Backend("craftmine", craftmine, 8200, true),
                    new ProxyConfigFile.Backend("beta", beta, 25565, true)),
                List.of(new ProxyConfigFile.ForcedHost("mine.example.com", List.of("craftmine"))), Set.of())
                .document();
            FakeContainerFiles daemon = new FakeContainerFiles(handle, OwnerLabels.of(InstanceModel.MODEL_ID, id))
                .directory("/").directory("/data", "1001:1001").file("/data/velocity.toml", ours)
                .owned("/data/velocity.toml", "1001:1001", 0640);
            templateCopy(id, "/data/velocity.toml", ours);
            String path = "/data/velocity.toml";
            // No game address of this proxy declares mine.example.com: that forced host is the operator's own line.
            String unrouted = ours.replace("\"mine.example.com\" = [\"craftmine\"]\n", "");
            InstanceFiles files = new InstanceFiles();
            DockerClient.overrideLocalTransportForTest(() -> daemon);
            try {
                // 1. His edit of the file as the proxy holds it (motd, online mode) lands byte for byte, his owner
                //    and mode kept: Hohenheim's lines in it are as Hohenheim wrote them.
                String edited = ours.replace("bind = \"0.0.0.0:25577\"\n",
                    "bind = \"0.0.0.0:25577\"\nmotd = \"Feeny\"\nonline-mode = false\n");
                files.write(FileRoot.app(id), path, edited.getBytes(StandardCharsets.UTF_8));
                assertThat(daemon.text(path)).as("step 1: THE ASSERTION, his edit as he wrote it").isEqualTo(edited);
                assertThat(daemon.ownerOf(path)).as("step 1: his owner kept").isEqualTo("1001:1001");
                assertThat(daemon.modeOf(path)).as("step 1: his mode kept").isEqualTo(0640);

                // 2. His old file, from before Hohenheim wrote into it: Hohenheim's backends are carried in at once,
                //    his own lines kept, as a deploy's staging would carry them; a forced host no address declares
                //    is not Hohenheim's to carry.
                String old = OPERATORS.replace("bind = \"0.0.0.0:25577\"\n",
                    "bind = \"0.0.0.0:25577\"\nmotd = \"Old\"\n");
                files.write(FileRoot.app(id), path, old.getBytes(StandardCharsets.UTF_8));
                assertThat(daemon.text(path)).as("step 2: Hohenheim's lines carried into his old file")
                    .isEqualTo(unrouted.replace("bind = \"0.0.0.0:25577\"\n",
                        "bind = \"0.0.0.0:25577\"\nmotd = \"Old\"\n"));

                // 3. A write that changes Hohenheim's part is refused naming it, nothing written: the order of its
                //    tried backends, and one of its names given his own address.
                String held = daemon.text(path);
                assertThat(keyOf(catchThrowable(() -> files.write(FileRoot.app(id), path,
                        held.replace("\"craftmine\", \"beta\"", "\"beta\", \"craftmine\"")
                            .getBytes(StandardCharsets.UTF_8)))))
                    .as("step 3: Hohenheim's try order is its own").isEqualTo("config_file_part_owned_proxy");
                assertThat(keyOf(catchThrowable(() -> files.write(FileRoot.app(id), path,
                        held.replace(craftmine + ":8200", "10.0.0.9:8200").getBytes(StandardCharsets.UTF_8)))))
                    .as("step 3: a name of Hohenheim's at his own address, in the proxy's own words")
                    .isEqualTo("game_proxy_entry_taken");
                assertThat(daemon.text(path)).as("step 3: nothing written").isEqualTo(held);

                // 4. An SFTP upload is spooled and lands the same way.
                Path spool = Files.createTempFile("owned-parts", ".toml");
                try {
                    Files.writeString(spool, OPERATORS);
                    files.writeFrom(FileRoot.app(id), path, spool, true, 1024 * 1024);
                } finally {
                    Files.deleteIfExists(spool);
                }
                assertThat(daemon.text(path)).as("step 4: over SFTP, Hohenheim's lines carried in")
                    .isEqualTo(unrouted);

                // 4b. Over Hohenheim's own SFTP server, signed in with his key, as his client sees it (brief F26): his
                //     file put back as it is writes nothing and his client's stderr says it was already the same; a
                //     changed line of his is written; a changed line of Hohenheim's is refused in words on his
                //     stderr, nothing written.
                String email = "owned-parts-sftp@hohenheim.local";
                UUID owner = ApiSupport.user(email, "Proxy owner");
                for (String right : List.of(HohenheimCapabilities.FILES_READ, HohenheimCapabilities.FILES_WRITE)) {
                    RecordGrants.grant(GrantSubjectType.USER, owner, InstanceModel.MODEL_ID, id, right, true);
                }
                KeyPair laptop = KeyUtils.generateKeyPair("ssh-ed25519", 256);
                SshKeys.add(owner, "laptop", PublicKeyEntry.toString(laptop.getPublic()));
                String code = Objects.requireNonNull(RecordCodes.codeUnjudged(InstanceModel.MODEL_ID,
                    String.valueOf(id)));
                List<Runnable> restore = new ArrayList<>();
                try (SftpTestClient client = SftpTestClient.start()) {
                    int port = SftpTestClient.startServer(restore);
                    try (SftpTestClient.Connection his = client.signIn(port, InstanceSftpRealm.username(email, code),
                            laptop)) {
                        int writes = daemon.calls().size();
                        SftpTestClient.writeBytes(his.sftp(), path, unrouted.getBytes(StandardCharsets.UTF_8));
                        assertThat(daemon.calls()).as("step 4b: THE ASSERTION, the same file is no write")
                            .hasSize(writes);
                        assertThat(his.said()).as("step 4b: and his client is told so")
                            .contains("Already the same: " + path + ".");
                        String motd = unrouted.replace("bind = \"0.0.0.0:25577\"\n",
                            "bind = \"0.0.0.0:25577\"\nmotd = \"Over SFTP\"\n");
                        SftpTestClient.writeBytes(his.sftp(), path, motd.getBytes(StandardCharsets.UTF_8));
                        assertThat(daemon.text(path)).as("step 4b: THE ASSERTION, his own line written")
                            .isEqualTo(motd);
                        SftpTestClient.refusal(catchThrowable(() -> SftpTestClient.writeBytes(his.sftp(), path,
                            motd.replace("\"craftmine\", \"beta\"", "\"beta\", \"craftmine\"")
                                .getBytes(StandardCharsets.UTF_8))));
                        assertThat(his.said()).as("step 4b: THE ASSERTION, Hohenheim's line refused in words naming "
                                + "the way a file-transfer user can take, the tool, never a tab he has no screen for")
                            .anySatisfy(line -> assertThat(line).contains("is Hohenheim's")
                                .contains("Nothing was written").contains("proxy_backend_set")
                                .doesNotContain("Backends tab"));
                        assertThat(daemon.text(path)).as("step 4b: nothing written").isEqualTo(motd);
                    }
                } finally {
                    HohenheimSftp.stop();
                    restore.forEach(Runnable::run);
                }

                // 5. His set of the config-file row (config_file_set, the Provisioning tab) writes the file in the
                //    volume at once: the call does what it says (found on the fresh-install rehearsal: it answered
                //    "changed: content" while the file stayed as it was).
                Row row = Models.get(InstanceFileModel.class).find().where(InstanceFileModel.INSTANCE_ID.eq(id))
                    .and(InstanceFileModel.CONTAINER_PATH.eq(path)).first();
                String set = ours.replace("bind = \"0.0.0.0:25577\"\n", "bind = \"0.0.0.0:25577\"\nmotd = \"Set\"\n");
                row.set(InstanceFileModel.CONTENT, set);
                Models.get(InstanceFileModel.class).save(row);
                assertThat(daemon.text(path)).as("step 5: THE ASSERTION, the file in the volume is what was set")
                    .isEqualTo(set);

                // 5b. A set of the row that changes a key of Hohenheim's is refused by the same judgement as his write
                //     of the file, naming it and the tools that change it; the row and the file stay as they were
                //     (found after brief F13: a proxy's splice wrote Hohenheim's entries back without a word).
                Row again = Models.get(InstanceFileModel.class).findById(row.get(InstanceFileModel.ID));
                again.set(InstanceFileModel.CONTENT, set.replace("\"craftmine\", \"beta\"", "\"beta\", \"craftmine\""));
                assertThat(keyOf(catchThrowable(() -> Models.get(InstanceFileModel.class).save(again))))
                    .as("step 5b: THE ASSERTION, Hohenheim's try order refused as file_write refuses it")
                    .isEqualTo("config_file_part_owned_proxy");
                assertThat((String) Models.get(InstanceFileModel.class).find().noCache()
                        .where(InstanceFileModel.ID.eq(row.get(InstanceFileModel.ID))).first()
                        .get(InstanceFileModel.CONTENT))
                    .as("step 5b: the row unchanged").isEqualTo(set);
                assertThat(daemon.text(path)).as("step 5b: and the file").isEqualTo(set);

                // 5c. Rehearsal R5's L1: his forced host naming nothing but Hohenheim's craftmine, which no address of
                //     the proxy declares, is his on every lane: file_write removes it, SFTP points it at his own lobby
                //     and back, and a set of the row removes it; it is never carried back as Hohenheim's.
                String his = daemon.text(path);
                assertThat(his).as("step 5c: his forced host names Hohenheim's craftmine alone")
                    .contains("\"mine.example.com\" = [\"craftmine\"]\n");
                String without = his.replace("\"mine.example.com\" = [\"craftmine\"]\n", "");
                files.write(FileRoot.app(id), path, without.getBytes(StandardCharsets.UTF_8));
                assertThat(daemon.text(path)).as("step 5c: THE ASSERTION, file_write removes it").isEqualTo(without);
                String toLobby = his.replace("\"mine.example.com\" = [\"craftmine\"]",
                    "\"mine.example.com\" = [\"lobby\"]");
                for (String sent : List.of(toLobby, his)) {
                    Path put = Files.createTempFile("owned-parts-l1", ".toml");
                    try {
                        Files.writeString(put, sent);
                        files.writeFrom(FileRoot.app(id), path, put, true, 1024 * 1024);
                    } finally {
                        Files.deleteIfExists(put);
                    }
                    assertThat(daemon.text(path)).as("step 5c: over SFTP, as he sent it").isEqualTo(sent);
                }
                Row setting = Models.get(InstanceFileModel.class).findById(row.get(InstanceFileModel.ID));
                setting.set(InstanceFileModel.CONTENT, without);
                Models.get(InstanceFileModel.class).save(setting);
                assertThat(daemon.text(path)).as("step 5c: a set of the row removes it from his file")
                    .isEqualTo(without);

                // 5d. A set of the row, as config_file_set makes it (OwnedFileParts.setting), by someone holding the
                //     app's config right and not its file write right (brief F26: the set's write of the file asked
                //     its caller's file write right and refused him): judged by its own right and written; the same
                //     content again writes nothing, and is said to be already the same.
                UUID configurer = ApiSupport.user("owned-parts-config@hohenheim.local", "Config only");
                RecordGrants.grant(GrantSubjectType.USER, configurer, InstanceModel.MODEL_ID, id,
                    HohenheimCapabilities.CONFIG, true);
                AccessContext configOnly = contextFor(new UserPrincipal(configurer, "Config only"));
                assertThat(HohenheimAccess.hasInstanceCapability(configOnly, id, HohenheimCapabilities.FILES_WRITE))
                    .as("step 5d: he may not write files").isFalse();
                String configured = without.replace("motd = \"Set\"", "motd = \"Configured\"");
                assertThat(configured).as("step 5d: a line of his changed").isNotEqualTo(without);
                List<String> heard = new ArrayList<>();
                List<Boolean> unchanged = new ArrayList<>();
                for (int round = 0; round < 2; round++) {
                    int writes = daemon.calls().size();
                    OperationTold.Told<Boolean> configSet = ExecutionIdentity.supply(
                        ExecutionIdentity.caller(configOnly, CallerChannel.of(configOnly)),
                        () -> OperationTold.around(() -> OwnedFileParts.setting(true, () -> {
                            Row configuring = Models.get(InstanceFileModel.class)
                                .findById(row.get(InstanceFileModel.ID));
                            configuring.set(InstanceFileModel.CONTENT, configured);
                            Models.get(InstanceFileModel.class).save(configuring);
                        })));
                    unchanged.add(configSet.value());
                    heard.add(configSet.told().stream().map(Microcopy::key).toList().toString());
                    assertThat(daemon.calls().size() > writes).as("step 5d: written in round %s", round)
                        .isEqualTo(round == 0);
                }
                assertThat(daemon.text(path)).as("step 5d: THE ASSERTION, his config set is written by its own right")
                    .isEqualTo(configured);
                assertThat(unchanged).as("step 5d: the second set left everything as it was")
                    .containsExactly(false, true);
                assertThat(heard.get(1)).as("step 5d: THE ASSERTION, and says it is already the same")
                    .contains("written_held");
            } catch (IOException | GeneralSecurityException failed) {
                throw new IllegalStateException(failed);
            } finally {
                DockerClient.overrideLocalTransportForTest(null);
            }

            // 6. Paper's own file: the quotes Paper writes its file again without are no change of Hohenheim's keys,
            //    which keep Hohenheim's spelling; another secret is refused naming its key.
            int paperId = app("owned-parts-owners-paper", BACKEND, "PAPER");
            String paperHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, paperId);
            String paperPath = "/data/config/paper-global.yml";
            String papers = PAPERS.replace("enabled: false", "enabled: true")
                .replace("    online-mode: false", "    online-mode: true").replace("secret: ''", "secret: s3cr3t");
            FakeContainerFiles paper = new FakeContainerFiles(paperHandle,
                OwnerLabels.of(InstanceModel.MODEL_ID, paperId)).directory("/").directory("/data")
                .directory("/data/config").file(paperPath, papers);
            templateCopy(paperId, paperPath, RENDERED);
            DockerClient.overrideLocalTransportForTest(() -> paper);
            try {
                String faster = papers.replace("75.0", "80.0");
                files.write(FileRoot.app(paperId), paperPath, faster.getBytes(StandardCharsets.UTF_8));
                assertThat(paper.text(paperPath)).as("step 6: his change kept, Hohenheim's secret in its spelling")
                    .isEqualTo(faster.replace("secret: s3cr3t", "secret: \"s3cr3t\""));
                assertThat(keyOf(catchThrowable(() -> files.write(FileRoot.app(paperId), paperPath,
                        faster.replace("secret: s3cr3t", "secret: other").getBytes(StandardCharsets.UTF_8)))))
                    .as("step 6: THE ASSERTION, another secret is refused").isEqualTo("config_file_part_owned");
            } finally {
                DockerClient.overrideLocalTransportForTest(null);
            }
        });
    }

    /** Gives the app a config file as its template's copy, Hohenheim's own write. */
    private static void templateCopy(int app, String path) {
        templateCopy(app, path, "left by the template\n");
    }

    private static void templateCopy(int app, String path, String content) {
        Row file = Models.get(InstanceFileModel.class).createEmptyRow();
        file.set(InstanceFileModel.INSTANCE_ID, app);
        file.set(InstanceFileModel.CONTAINER_PATH, path);
        file.set(InstanceFileModel.CONTENT, content);
        file.set(InstanceFileModel.MODE, "0644");
        OwnedFileParts.byHohenheim(() -> Models.get(InstanceFileModel.class).save(file));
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
        settings.put(GamePackages.SETTING, gamePackage);
        if (type != null) {
            settings.put(InstanceKindFields.ENVIRONMENT_VARIABLES, Map.of("TYPE", type));
        }
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        TestWorkloads.declareVolumes(id, Map.of("data", "/data"));
        return id;
    }

    /** Moves the mount of one of the app's volumes, as its Volumes tab saves it. */
    private static void remount(int appId, String volume, String containerPath) {
        Row row = Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(appId))
            .and(InstanceVolumeModel.NAME.eq(volume)).first();
        row.set(InstanceVolumeModel.CONTAINER_PATH, containerPath);
        Models.get(InstanceVolumeModel.class).save(row);
    }
}
