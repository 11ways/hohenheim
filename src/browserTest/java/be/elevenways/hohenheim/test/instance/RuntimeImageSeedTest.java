package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.instance.RuntimeImageSeeder;
import be.elevenways.hohenheim.server.instance.RuntimeImages;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.orm.seed.Seeds;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The built-in runtime images exist, are code-owned, and every one of them names a build
 * context that is actually in this repository.
 *
 * AIDEV-NOTE: the Dockerfile check is the point. Jelle's decision
 * is that there is NO registry -- each host builds these locally from {@code build_context}
 * at first use -- so a row naming a directory nobody committed is an image that cannot be
 * built anywhere, and nothing else in the system would notice until a create failed on a
 * fresh host.
 */
class RuntimeImageSeedTest {


    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    @Test
    void artifactCompositionPreservesPackagedRuntimeAndPinsStagingMetadata() throws Exception {
        Seeds.run(Datasources.getDefault(), new RuntimeImageSeeder());
        Row image = Models.get(RuntimeImageModel.class).findByName("java-25");
        Path artifact = Files.createTempFile("artifact-context-test-", ".jar");
        Path first = null;
        Path second = null;
        try {
            Files.write(artifact, new byte[] {1, 2, 3, 4});
            first = RuntimeImages.materializeArtifactContext(image, artifact);
            Files.setLastModifiedTime(artifact, java.nio.file.attribute.FileTime.fromMillis(123456));
            second = RuntimeImages.materializeArtifactContext(image, artifact);
            assertThat(Files.mismatch(first.resolve("app.jar"), artifact)).isEqualTo(-1);
            assertThat(Files.readString(first.resolve("Dockerfile")))
                .contains("COPY hohenheim-init /sbin/hohenheim-init")
                .contains("COPY hohenheim-dhcp /sbin/hohenheim-dhcp")
                .endsWith("COPY app.jar /home/site/app.jar\n");
            try (var entries = Files.walk(first)) {
                for (Path entry : entries.toList()) {
                    Path counterpart = second.resolve(first.relativize(entry));
                    assertThat(Files.getLastModifiedTime(counterpart))
                        .isEqualTo(Files.getLastModifiedTime(entry));
                    if (Files.isRegularFile(entry)) {
                        assertThat(Files.mismatch(entry, counterpart)).isEqualTo(-1);
                    }
                }
            }
        } finally {
            if (first != null) RuntimeImages.deleteArtifactContext(first);
            if (second != null) RuntimeImages.deleteArtifactContext(second);
            Files.deleteIfExists(artifact);
        }
        assertThat(Files.exists(first)).isFalse();
        assertThat(Files.exists(second)).isFalse();
    }

    @Test
    @DisplayName("every built-in runtime image is seeded, complete and buildable from this repo")
    void theBuiltInsAreSeededAndBuildable() {

        Seeds.run(Datasources.getDefault(), new RuntimeImageSeeder());

        RuntimeImageModel images = Models.get(RuntimeImageModel.class);
        List<Row> builtins = images.find().where(RuntimeImageModel.BUILTIN.eq(true)).all();


        for (Row image : builtins) {
            String name = image.get(RuntimeImageModel.NAME);

            // 2. Every one carries what a create needs to run it at all.
            assertThat(image.get(RuntimeImageModel.DOCKER_IMAGE))
                .as("step 2: '%s' names a docker image", name).isNotBlank();
            assertThat(image.get(RuntimeImageModel.WORKDIR))
                .as("step 2: '%s' works in the data directory", name).isEqualTo("/home/site");
            assertThat(image.get(RuntimeImageModel.UID_MODE))
                .as("step 2: '%s' runs as a mapped uid", name)
                .isEqualTo(RuntimeImageModel.UID_MAPPED);
            assertThat(image.get(RuntimeImageModel.ENABLED))
                .as("step 2: '%s' is offered", name).isTrue();

            // 3. And the build context it names is a real directory holding a Dockerfile.
            String context = image.get(RuntimeImageModel.BUILD_CONTEXT);
            assertThat(context).as("step 3: '%s' names a build context", name).isNotBlank();
            assertThat(Files.isRegularFile(Path.of(context, "Dockerfile")))
                .as("step 3: '%s' has a committed Dockerfile at %s", name, context)
                .isTrue();

            // 4. The Incus variant is the LOCAL alias the conversion imports under
            //    (RuntimeImages), never a public-catalog name -- the same "no registry"
            //    decision the docker reference follows.
            assertThat((String) image.get(RuntimeImageModel.INCUS_IMAGE))
                .as("step 4: '%s' names its local Incus alias", name)
                .isEqualTo("hohenheim/" + name);
        }
    }

    @Test
    @DisplayName("a built-in is code-owned: an operator edit reverts on the next seed")
    void builtInsAreSynced() {

        Seeds.run(Datasources.getDefault(), new RuntimeImageSeeder());

        RuntimeImageModel images = Models.get(RuntimeImageModel.class);
        Row node = images.findByName("node-22");
        assertThat(node).as("the fixture image exists").isNotNull();
        String original = node.get(RuntimeImageModel.DOCKER_IMAGE);

        // 1. An operator edits a built-in.
        node.set(RuntimeImageModel.DOCKER_IMAGE, "someone-elses/node:latest");
        images.save(node);
        assertThat(images.findByName("node-22").get(RuntimeImageModel.DOCKER_IMAGE))
            .as("step 1: the edit lands").isEqualTo("someone-elses/node:latest");

        // 2. The next boot re-asserts it, because ctx.sync means the CODE owns this row --
        //    a row that disagreed with the Dockerfile beside it describes an image nobody
        //    can build.
        Seeds.run(Datasources.getDefault(), new RuntimeImageSeeder());
        assertThat(images.findByName("node-22").get(RuntimeImageModel.DOCKER_IMAGE))
            .as("step 2: the built-in reverts").isEqualTo(original);

        // 3. A boot over built-ins already as declared, every server restart, reads them in one statement and writes
        //    none of them: no update, no change record, nothing a linked server pulls again.
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) images.getResolvedDatasource());
        DatasourceProbe.Statements restart;
        try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
            restart = probe.statementsOf(() -> Seeds.run(Datasources.getDefault(), new RuntimeImageSeeder()));
        }
        assertThat(restart.executed().stream().filter(sql -> sql.matches("(?s).*\\b" + images.getTableName()
                + "\\b.*")).map(sql -> sql.trim().substring(0, 6).toLowerCase(Locale.ROOT)).toList())
            .as("step 3: THE ASSERTION, one read of the built-ins and no write")
            .containsExactly("select");
    }

    /**
     * A built-in added by a later version lands beside a server's own images, never on one (Feeny, 2026-12-04: its own
     * images held the ids a fixed-id seed of node-18 would have written).
     */
    @Test
    void aBuiltInAddedLaterNeverTakesAnImageOfTheServersOwn() {

        RuntimeImageModel images = Models.get(RuntimeImageModel.class);
        Seeds.run(Datasources.getDefault(), new RuntimeImageSeeder());
        List<Integer> own = new ArrayList<>();
        String declared = images.findByName("node-18").get(RuntimeImageModel.DOCKER_IMAGE);
        try {
            // 1. A server from before node-18 and node-20: neither built-in exists, and the operator made two images of
            //    their own since, one of them under the name a later built-in takes.
            images.delete(images.findByName("node-18"));
            images.delete(images.findByName("node-20"));
            own.add(ownImage(images, "node-18-jammy", "local/node-18-jammy:1"));
            own.add(ownImage(images, "node-20", "local/node-20:1"));

            // 2. The version that brings both built-ins boots.
            Seeds.run(Datasources.getDefault(), new RuntimeImageSeeder());
            Row first = images.findById(own.get(0));
            Row second = images.findById(own.get(1));
            Row builtin = images.findByName("node-18");
            assertThat(List.of(first.get(RuntimeImageModel.NAME), first.get(RuntimeImageModel.DOCKER_IMAGE),
                    first.get(RuntimeImageModel.BUILTIN)))
                .as("step 2: THE ASSERTION, the server's own image is as the operator made it")
                .containsExactly("node-18-jammy", "local/node-18-jammy:1", false);
            assertThat(List.of(builtin.get(RuntimeImageModel.BUILTIN), builtin.get(RuntimeImageModel.DOCKER_IMAGE),
                    own.contains(builtin.get(RuntimeImageModel.ID))))
                .as("step 2: and the built-in is a row of its own beside it")
                .containsExactly(true, declared, false);

            // 3. The image that holds a built-in's name keeps it: that built-in is not offered on this server.
            assertThat(List.of(second.get(RuntimeImageModel.DOCKER_IMAGE), second.get(RuntimeImageModel.BUILTIN),
                    images.find().where(RuntimeImageModel.NAME.eq("node-20")).all().size()))
                .as("step 3: THE ASSERTION, the operator's node-20 is the only one and is theirs")
                .containsExactly("local/node-20:1", false, 1);

            // 4. A second boot changes neither: the built-in is re-asserted under the row it got.
            Seeds.run(Datasources.getDefault(), new RuntimeImageSeeder());
            assertThat(List.of(images.findByName("node-18").get(RuntimeImageModel.ID),
                    images.findById(own.get(0)).get(RuntimeImageModel.DOCKER_IMAGE)))
                .as("step 4: the same rows after another boot")
                .containsExactly(builtin.get(RuntimeImageModel.ID), "local/node-18-jammy:1");
        } finally {
            for (Integer id : own) {
                Row row = images.findById(id);
                if (row != null) {
                    images.delete(row);
                }
            }
            Seeds.run(Datasources.getDefault(), new RuntimeImageSeeder());
        }
    }

    /**
     * A built-in's build gets at least the memory the built-in declares (node-24-chrome was killed for memory under the
     * default 2048 MiB, live 2026-12-04), and a host whose memory capacity cannot give that refuses before anything
     * builds, its words naming the figure.
     */
    @Test
    void aBuiltInBuildsWithTheMemoryItDeclaresOrIsRefusedBeforeItBuilds() {

        RuntimeImageModel images = Models.get(RuntimeImageModel.class);
        Seeds.run(Datasources.getDefault(), new RuntimeImageSeeder());
        Row chrome = images.findByName("node-24-chrome");
        Row node = images.findByName("node-22");
        Integer saved = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Builds.MEMORY_LIMIT_MB);
        List<Integer> hosts = new ArrayList<>();
        try {
            hosts.add(HostFixtures.admittedDockerHost("build-memory-roomy", 65536));
            hosts.add(HostFixtures.admittedDockerHost("build-memory-small", 1024));
            hosts.add(HostFixtures.admittedDockerHost("build-memory-middle", 5888));

            // 1. Under the default setting, node-24-chrome builds with the 4096 MiB it declares; node-22, which
            //    declares none, with the setting's.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Builds.MEMORY_LIMIT_MB, 2048);
            assertThat(List.of(RuntimeImages.buildQuota(chrome, "build-memory-roomy").memoryMb(),
                    RuntimeImages.buildQuota(node, "build-memory-roomy").memoryMb()))
                .as("step 1: node-24-chrome and node-22 under 2048").containsExactly(4096, 2048);

            // 2. A setting above the declared need is never lowered by it.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Builds.MEMORY_LIMIT_MB, 6144);
            assertThat(RuntimeImages.buildQuota(chrome, "build-memory-roomy").memoryMb())
                .as("step 2: node-24-chrome under 6144").isEqualTo(6144);

            // 3. A host whose capacity cannot give the figure refuses before the build, naming the figure it needs and
            //    the figure the host can give. The build memory setting and the tool that sets it are named as the way
            //    out only when lowering it can make the build fit: the image's declared need is the floor.
            record Refused(int setting, Row image, String host, List<String> said, String never) {
            }
            String lower = "Lower it with settings_apps_set memory_limit_mb";
            for (Refused row : List.of(
                    // The declared need set the figure, over what the host gives.
                    new Refused(2048, chrome, "build-memory-small", List.of("node-24-chrome", "builds with 4 GB",
                        "at least 4 GB", "256 MB", "build-memory-small", "does not help"), lower),
                    // The setting set the figure, but its floor, the declared need, is over what the host gives too.
                    new Refused(6144, chrome, "build-memory-small", List.of("builds with 6 GB", "at least 4 GB",
                        "256 MB", "settings_apps_set memory_limit_mb", "does not help"), lower),
                    // The setting set the figure and the declared need fits what the host gives: lowering helps.
                    new Refused(6144, chrome, "build-memory-middle", List.of("builds with 6 GB", "build-memory-middle",
                        lower), "does not help"),
                    // Nothing declared: the setting alone set the figure.
                    new Refused(6144, node, "build-memory-small", List.of("node-22", "builds with 6 GB", "256 MB",
                        lower), "does not help"))) {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Builds.MEMORY_LIMIT_MB, row.setting());
                Throwable refused = catchThrowable(() -> RuntimeImages.buildQuota(row.image(), row.host()));
                String step = "step 3: " + row.image().get(RuntimeImageModel.NAME) + " under " + row.setting()
                    + " on " + row.host();
                assertThat(refused).as(step + ": refused").isInstanceOf(Violations.class);
                String said = TenantConduits.operator().text(((Violations) refused).all().get(0).message());
                assertThat(said).as(step + ": THE ASSERTION, in words\n" + said)
                    .contains(row.said()).doesNotContain(row.never());
            }
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Builds.MEMORY_LIMIT_MB, saved);
            for (Integer id : hosts) {
                Models.get(HostModel.class).delete(id);
            }
        }
    }

    private static Integer ownImage(RuntimeImageModel images, String name, String dockerImage) {
        Row row = images.createEmptyRow();
        row.set(RuntimeImageModel.NAME, name);
        row.set(RuntimeImageModel.DOCKER_IMAGE, dockerImage);
        row.set(RuntimeImageModel.WORKDIR, "/home/site");
        images.save(row);
        return row.get(RuntimeImageModel.ID);
    }
}
