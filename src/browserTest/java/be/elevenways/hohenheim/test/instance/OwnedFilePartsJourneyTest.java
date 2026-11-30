package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.game.GameTemplateSeeder;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    /** A backend's package owning three keys of Paper's own file in its data volume. */
    private static final String BACKEND = """
        {"v": 1, "name": "Owned parts backend",
         "files": [{"volume": "data", "file": "config/paper-global.yml", "format": "hohenheim:yaml",
                    "owns": ["proxies.velocity.enabled", "proxies.velocity.online-mode", "proxies.velocity.secret"]}]}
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
            int id = app("owned-parts-backend", BACKEND);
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
            assertThat(keyOf(unreadable)).as("step 3: refused by its words").isEqualTo("config_file_part_unreadable");

            // 4. A link where the file should be is no file of the owner's to write into.
            FakeContainerFiles linked = new FakeContainerFiles(handle, OwnerLabels.of(InstanceModel.MODEL_ID, id))
                .directory("/data").directory("/data/config").file("/etc/shadow", "secret")
                .symlink("/data/config/paper-global.yml", "/etc/shadow");
            assertThat(keyOf(catchThrowable(() -> carried(backend, new DockerInstanceRuntime(
                new DockerClient(linked), WorkloadNetworkPolicy.forHost("local")), handle, List.of(paper)))))
                .as("step 4: refused").isEqualTo("config_file_part_not_a_file");
        });
    }

    @Test
    void aProxysTablesAreCarriedIntoItsOwnersFile() {
        Db.run(APP.database(), () -> {
            int id = app("owned-parts-proxy", GameTemplateSeeder.VELOCITY_PACKAGE);
            Row proxy = Models.get(InstanceModel.class).findById(id);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            String owners = GameTemplateSeeder.VELOCITY_CONFIG.replace("A hohenheim-managed Velocity proxy",
                "The owner's own network") + "compression-level = 9\n";
            FakeContainerFiles daemon = new FakeContainerFiles(handle, OwnerLabels.of(InstanceModel.MODEL_ID, id))
                .directory("/data").file("/data/velocity.toml", owners);
            String row = GameTemplateSeeder.VELOCITY_CONFIG.replace("[servers]\n",
                "[servers]\nlobby = \"lobby:25565\"\ntry = [\"lobby\"]\n");

            // 1. The proxy's package owns its servers and forced-hosts tables: the row's go into the owner's file,
            //    whose motd and advanced settings stay as the owner wrote them.
            List<StagedFile> staged = carried(proxy, new DockerInstanceRuntime(new DockerClient(daemon),
                WorkloadNetworkPolicy.forHost("local")), handle, List.of(new StagedFile("/data/velocity.toml", row,
                "0644")));
            assertThat(staged.get(0).content()).as("step 1: THE ASSERTION, the tables carried, the rest the owner's")
                .isEqualTo(owners.replace("[servers]\n", "[servers]\nlobby = \"lobby:25565\"\ntry = [\"lobby\"]\n"));
        });
    }

    private static List<StagedFile> carried(Row app, DockerInstanceRuntime runtime, String handle,
                                            List<StagedFile> rendered) {
        try {
            return OwnedFileParts.carried(app, runtime, handle, rendered);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private static String keyOf(Throwable refused) {
        assertThat(refused).as("a refusal is a Violations").isInstanceOf(Violations.class);
        return ((Violations) refused).all().get(0).message().key();
    }

    /** @return the id of a template-less app with its own package and a data volume at /data */
    private static int app(String name, String gamePackage) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "alpine");
        settings.put("tag", "latest");
        settings.put("volumes", Map.of("data", "/data"));
        settings.put(GamePackages.SETTING, gamePackage);
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }
}
