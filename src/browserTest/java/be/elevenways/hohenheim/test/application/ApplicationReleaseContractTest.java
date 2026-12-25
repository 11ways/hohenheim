package be.elevenways.hohenheim.test.application;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ArtifactDeploys;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.application.SourceMarks;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.RuntimeImageBuilds;
import be.elevenways.hohenheim.server.instance.RuntimeImageSeeder;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.hohenheim.server.stack.StackRuntime;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.FixtureRows;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.orm.seed.Seeds;
import be.elevenways.zenit.test.support.OutboundFixture;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The health-gated release engine's STATE MACHINE with no daemon anywhere: candidate up,
 * probe outcome, swap, drain, retention, reclaim, the digest pin, the rollback pin and
 * boot recovery, all against {@link FakeDockerDaemon} -- one in-memory daemon whose
 * running containers really listen on loopback, so the engine's health probe is a genuine
 * HTTP round trip and an unhealthy candidate is a real 503 rather than a stubbed boolean.
 *
 * WHAT THIS CANNOT PROVE, and therefore what {@code ApplicationReleaseLiveTest} remains the only
 * proof of -- read no hermetic green here as total coverage:
 *
 * zero dropped requests across the swap. There is no proxy and no traffic here; the
 * routing-generation swap that makes the switch atomic is the live test's Hammer.
 *
 * {@code DockerInstanceRuntime}, {@code WorkloadNetworks} and the nftables workload
 * policy. The fake stands in for the kind's runtime, so container hardening, the
 * private network and its kernel chains are not exercised at all.
 *
 * the image fingerprint pin's DRIVER half: the fake reports the identity of the image a container was created
 * from (ImageIdentitySupport), so the record's pin is written, but no real daemon resolves an alias to it.
 *
 * a real image, a real pull and a real build. The digest here is derived from the
 * reference, so it proves the engine PINS and RE-USES a digest, never that a
 * registry produced one.
 *
 * AIDEV-NOTE: every journey mints its OWN application record and tears it down through the
 * production {@code destroyFor}, so the port ledger and the fake daemon start each journey
 * clean and no assertion can be satisfied by another journey's leftovers.
 */
class ApplicationReleaseContractTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String OWNER_MODEL = InstanceModel.MODEL_ID.toString();

    private static SqlDatasource datasource;
    private static FakeDockerDaemon daemon;
    private static Integer savedProbeTimeout;
    private static Integer savedProbeInterval;
    private static Integer savedDrain;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        // ONE registered database per class: the controller identity every daemon
        // resource name resolves through reads the CURRENT datasource.
        daemon = new FakeDockerDaemon();
        daemon.install();
        savedProbeTimeout = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Releases.PROBE_TIMEOUT_SECONDS);
        savedProbeInterval = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Releases.PROBE_INTERVAL_MS);
        savedDrain = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Releases.DRAIN_SECONDS);
        // A refused candidate must fail FAST here: the probe window is the test's runtime.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.PROBE_TIMEOUT_SECONDS, 2);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.PROBE_INTERVAL_MS, 50);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, 0);
        Db.run(datasource, HostFixtures::admitLocal);
    }

    @AfterAll
    static void tearDown() {
        FakeDockerDaemon.restore();
        if (daemon != null) {
            daemon.close();
            daemon = null;
        }
        Zenit.SETTINGS_VALUES.setValue(
            HohenheimSettings.Releases.PROBE_TIMEOUT_SECONDS, savedProbeTimeout);
        Zenit.SETTINGS_VALUES.setValue(
            HohenheimSettings.Releases.PROBE_INTERVAL_MS, savedProbeInterval);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, savedDrain);
    }

    @Test
    void acceptedArtifactSourceSurvivesOrdinaryConvergenceAndStoppedRestart() {
        Db.run(datasource, () -> {
            int applicationId = application("restored-artifact-app");
            Row app = Models.get(InstanceModel.class).findById(applicationId);
            app.set(InstanceModel.SETTINGS, settingsFor("v1"));
            Models.get(InstanceModel.class).save(app);
            Row source = Models.get(ArtifactSourceModel.class).createEmptyRow();
            source.set(ArtifactSourceModel.APPLICATION_ID, applicationId);
            source.set(ArtifactSourceModel.ARTIFACT_SHA256, "a".repeat(64));
            Models.get(ArtifactSourceModel.class).save(source);
            try {
                int first = ApplicationReleases.restore(applicationId,
                    imageAlone(FakeDockerDaemon.digestOf("fake/app:v1")), resolved -> {
                        assertThat(resolved.runtime().status(resolved.spec().handle()).running()).isFalse();
                        assertThat(daemon.exists(resolved.spec().handle())).isTrue();
                    }).instanceId();
                assertThat(settingsOf(servingOf(applicationId)).get("commit_sha"))
                    .isEqualTo("a".repeat(64));
                assertThat(ApplicationReleases.converge(applicationId, Map.of()).instanceId())
                    .isEqualTo(first);
                ApplicationReleases.stopFor(applicationId);
                assertThat(new InstanceService().liveStatus(first).running()).isFalse();
                var restarted = ApplicationReleases.converge(applicationId, Map.of());
                assertThat(restarted.instanceId()).isEqualTo(first);
                assertThat(restarted.status().running()).isTrue();
                assertThat(settingsOf(servingOf(applicationId)).get("commit_sha"))
                    .isEqualTo("a".repeat(64));
            } finally {
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    /**
     * A person's Stop of an application whose serving release is in error: refused with nothing changed while the
     * daemon does not answer, ended in stopped once it answers that nothing runs, and an ordinary stop of a container
     * that runs after all; another release's error is never the application's.
     */
    @Test
    void aStopEndsAServingReleaseInErrorInStoppedOnceItsDaemonAnswers() {
        Db.run(datasource, () -> {
            int applicationId = application("stopped-in-error-app");
            InstanceService instances = new InstanceService();
            try {
                // 1. Its release failed and its container is gone; a retired release of it is in error too.
                int serving = ApplicationReleases.converge(applicationId, Map.of()).instanceId();
                int retired = ownedRelease(applicationId, "stopped-in-error-old", InstanceModel.ROLE_RETIRED, "v0");
                String handle = FakeDockerDaemon.handleOf(serving);
                daemon.removeOutside(handle);
                FixtureRows.stampStatus(serving, InstanceModel.STATUS_ERROR);
                FixtureRows.stampStatus(retired, InstanceModel.STATUS_ERROR);

                // 2. A daemon that does not answer never says that nothing runs: refused in words, the error stays.
                daemon.unreachable(handle);
                try {
                    assertThatThrownBy(() -> instances.stop(applicationId)).as("step 2: THE ASSERTION, refused")
                        .isInstanceOfSatisfying(Violations.class, refused ->
                            assertThat(refused.all().getFirst().message().key()).isEqualTo("instance_stop_failed"));
                } finally {
                    daemon.answers(handle);
                }
                assertThat(InstanceService.poweredStatus(applicationId)).as("step 2: its status as it was")
                    .isEqualTo(InstanceModel.STATUS_ERROR);

                // 3. It answers that nothing runs: the app is stopped. Red before: Stop answered done and the release
                //    stayed in error, asking for attention.
                instances.stop(applicationId);
                assertThat(InstanceService.poweredStatus(applicationId)).as("step 3: THE ASSERTION, stopped")
                    .isEqualTo(InstanceModel.STATUS_STOPPED);
                assertThat((String) Models.get(InstanceModel.class).findById(retired).get(InstanceModel.STATUS))
                    .as("step 3: the retired release is not the app's state").isEqualTo(InstanceModel.STATUS_ERROR);

                // 4. A record in error over a container that runs is stopped for real.
                ApplicationReleases.converge(applicationId, Map.of());
                FixtureRows.stampStatus(serving, InstanceModel.STATUS_ERROR);
                assertThat(daemon.isRunning(handle)).as("step 4: it runs").isTrue();
                instances.stop(applicationId);
                assertThat(List.of(daemon.isRunning(handle), InstanceService.poweredStatus(applicationId)))
                    .as("step 4: its container stopped, and it reads so")
                    .containsExactly(false, InstanceModel.STATUS_STOPPED);

                // 5. The app's own history names both stops, never the refused one or one that found nothing to end.
                instances.stop(applicationId);
                assertThat(RecordedChanges.withFact(Models.get(InstanceModel.class), applicationId,
                        HohenheimActivityAction.STOPPED))
                    .as("step 5: THE ASSERTION, a Stop is written on the app, once each").hasSize(2);
            } finally {
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    @Test
    void runtimeDefaultsAndEncryptedVariableSnapshotsConvergeAndRollback() {
        Db.run(datasource, () -> {
            int applicationId = application("runtime-variable-app");
            Row runtime = Models.get(RuntimeImageModel.class).createEmptyRow();
            runtime.set(RuntimeImageModel.NAME, "release-test-runtime");
            runtime.set(RuntimeImageModel.ENABLED, true);
            runtime.set(RuntimeImageModel.DOCKER_IMAGE, "fake/runtime:1");
            runtime.set(RuntimeImageModel.BUILD_CONTEXT, "images/java-25");
            runtime.set(RuntimeImageModel.DEFAULT_COMMAND, "java -jar {{JAR}}");
            runtime.set(RuntimeImageModel.DEFAULT_PORT, 8080);
            runtime.set(RuntimeImageModel.WORKDIR, "/home/site");
            Models.get(RuntimeImageModel.class).save(runtime);
            Row project = Models.get(ProjectModel.class).createEmptyRow();
            project.set(ProjectModel.NAME, "runtime-variable-project");
            Models.get(ProjectModel.class).save(project);
            Row environment = Models.get(EnvironmentModel.class).createEmptyRow();
            environment.set(EnvironmentModel.NAME, "runtime-variable-environment");
            environment.set(EnvironmentModel.PROJECT_ID, project.get(ProjectModel.ID));
            Models.get(EnvironmentModel.class).save(environment);
            Projects.adoptRecord(project, InstanceModel.MODEL_ID, applicationId);
            Row app = Models.get(InstanceModel.class).findById(applicationId);
            app.set(InstanceModel.RUNTIME_IMAGE_ID, runtime.get(RuntimeImageModel.ID));
            app.set(InstanceModel.ENVIRONMENT_ID, environment.get(EnvironmentModel.ID));
            app.set(InstanceModel.SETTINGS, Map.of("image", "fake/app:v1",
                "environment_variables", Map.of("JAR", "baseline.jar")));
            Models.get(InstanceModel.class).save(app);
            InstanceVariables variables = new InstanceVariables();
            variables.setValue(null, environment.get(EnvironmentModel.ID), "JAR",
                InstanceVariableModel.KIND_PLAIN, "environment.jar");
            variables.setValue(applicationId, null, "JAR",
                InstanceVariableModel.KIND_SECRET, "private-one.jar");
            try {
                int first = ApplicationReleases.converge(applicationId, Map.of()).instanceId();
                var resolved = new InstanceService().resolve(first);
                assertThat(resolved.spec().command())
                    .containsExactly("java", "-jar", "private-one.jar");
                assertThat(resolved.spec().workdir()).isEqualTo("/home/site");
                assertThat(resolved.spec().publication().containerPort()).isEqualTo(8080);
                assertThat(Models.get(InstanceModel.class).findById(first)
                    .get(InstanceModel.SETTINGS).toString()).doesNotContain("private-one.jar");
                assertThat(ApplicationReleases.converge(applicationId, Map.of()).instanceId())
                    .isEqualTo(first);
                variables.setValue(applicationId, null, "JAR",
                    InstanceVariableModel.KIND_SECRET, "private-two.jar");
                int second = ApplicationReleases.converge(applicationId, Map.of()).instanceId();
                assertThat(second).isNotEqualTo(first);
                assertThat(new InstanceService().resolve(second).spec().env())
                    .containsEntry("JAR", "private-two.jar");
                await("second release settled", () -> ReleaseSettling.settled(applicationId));
                ReleaseEngine.rollback(applicationId, DeployTrigger.MANUAL);
                int rolledBack = servingOf(applicationId).get(InstanceModel.ID);
                assertThat(new InstanceService().resolve(rolledBack).spec().env())
                    .containsEntry("JAR", "private-one.jar");
                assertThat(ApplicationReleases.converge(applicationId, Map.of()).instanceId())
                    .isEqualTo(rolledBack);
                variables.removeValue(applicationId, null, "JAR");
                int inherited = ApplicationReleases.converge(applicationId, Map.of()).instanceId();
                assertThat(inherited).isNotEqualTo(rolledBack);
                assertThat(new InstanceService().resolve(inherited).spec().env())
                    .containsEntry("JAR", "environment.jar");
                await("inherited release settled", () -> ReleaseOperationModel.LIFECYCLE.is(
                    latestOp(applicationId).get(ReleaseOperationModel.STATUS), OperationStatus.SUCCEEDED));
                runtime.set(RuntimeImageModel.DEFAULT_PORT, 9090);
                Models.get(RuntimeImageModel.class).save(runtime);
                int changedRuntime = ApplicationReleases.converge(applicationId, Map.of()).instanceId();
                assertThat(changedRuntime).isNotEqualTo(inherited);
                assertThat(new InstanceService().resolve(changedRuntime).spec().publication().containerPort())
                    .isEqualTo(9090);
                await("runtime change settled", () -> ReleaseOperationModel.LIFECYCLE.is(
                    latestOp(applicationId).get(ReleaseOperationModel.STATUS), OperationStatus.SUCCEEDED));
                Row changed = Models.get(InstanceModel.class).findById(applicationId);
                @SuppressWarnings("unchecked")
                Map<String, Object> explicit = new LinkedHashMap<>(
                    (Map<String, Object>) changed.get(InstanceModel.SETTINGS));
                explicit.put("command", "java -jar custom.jar");
                explicit.put("workdir", "/opt/service");
                explicit.put("container_port", 7070);
                changed.set(InstanceModel.SETTINGS, explicit);
                Models.get(InstanceModel.class).save(changed);
                int overridden = ApplicationReleases.converge(applicationId, Map.of()).instanceId();
                var overriddenSpec = new InstanceService().resolve(overridden).spec();
                assertThat(overriddenSpec.command()).containsExactly("java", "-jar", "custom.jar");
                assertThat(overriddenSpec.workdir()).isEqualTo("/opt/service");
                assertThat(overriddenSpec.publication().containerPort()).isEqualTo(7070);
                await("explicit overrides settled", () -> ReleaseOperationModel.LIFECYCLE.is(
                    latestOp(applicationId).get(ReleaseOperationModel.STATUS), OperationStatus.SUCCEEDED));
            } finally {
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    /**
     * An uploaded file is released on the runtime image its server built once: the release lays the file over that
     * image and records which built image it stands on, a variable change and a restart make no image, a restart
     * whose release is refused leaves the live release serving, and the image cleanup keeps an older recipe's image
     * while a release records it and removes it once none does.
     */
    @Test
    void anUploadedFileStandsOnTheRuntimeImageItsServerBuiltOnce() throws Exception {
        Path artifact = Files.createTempFile("ri1-app", ".jar");
        Files.writeString(artifact, "release-one", StandardCharsets.UTF_8);
        Db.run(datasource, () -> {
            int applicationId = application("runtime-file-app");
            Row runtime = Models.get(RuntimeImageModel.class).createEmptyRow();
            runtime.set(RuntimeImageModel.NAME, "ri1-runtime");
            runtime.set(RuntimeImageModel.ENABLED, true);
            runtime.set(RuntimeImageModel.DOCKER_IMAGE, "fake/ri1-runtime:1");
            runtime.set(RuntimeImageModel.BUILD_CONTEXT, "images/java-25");
            runtime.set(RuntimeImageModel.DEFAULT_COMMAND, "java -jar app.jar");
            runtime.set(RuntimeImageModel.DEFAULT_PORT, 8080);
            runtime.set(RuntimeImageModel.WORKDIR, "/home/site");
            Models.get(RuntimeImageModel.class).save(runtime);
            Row app = Models.get(InstanceModel.class).findById(applicationId);
            app.set(InstanceModel.RUNTIME_IMAGE_ID, runtime.get(RuntimeImageModel.ID));
            Models.get(InstanceModel.class).save(app);
            Map<String, Object> source = new LinkedHashMap<>(Map.of("artifact_path", artifact.toString(),
                "commit_sha", "c".repeat(64), "builder", "dockerfile", "dockerfile", "Dockerfile"));
            InstanceVariables variables = new InstanceVariables();
            DockerClient docker = new HostService().clientFor(HostModel.localHostId());
            String oldBase = RuntimeImageBuilds.reference(runtime);
            try {
                // 1. The server holds the runtime image built from its recipe (the build act's work, or an earlier
                //    release's): the release lays the file over it and builds nothing in a sandbox.
                pull(docker, oldBase);
                int loadsBefore = daemon.callCount("api:POST /images/load");
                // The class shares one daemon: what other journeys committed before this one is not counted.
                int commitsBefore = daemon.callCount("api:POST /commit");
                converge(applicationId, source);
                Map<String, Object> first = settingsOf(servingOf(applicationId));
                String releaseImage = String.valueOf(first.get("image"));
                assertThat(first.get(RuntimeImageBuilds.RELEASE_BASE))
                    .as("step 1: THE ASSERTION, the release records the built runtime image it stands on")
                    .isEqualTo(FakeDockerDaemon.digestOf(oldBase));
                assertThat(daemon.callCount("api:POST /images/load"))
                    .as("step 1: no sandbox build loaded an image").isEqualTo(loadsBefore);
                assertThat(daemon.callCount("api:POST /commit") - commitsBefore)
                    .as("step 1: one image made, by a commit").isEqualTo(1);
                Row build = Models.get(BuildOperationModel.class)
                    .findById(latestOp(applicationId).get(ReleaseOperationModel.BUILD_OPERATION_ID));
                assertThat(List.of(String.valueOf((Object) build.get(BuildOperationModel.BUILDER_KIND)),
                        String.valueOf((Object) build.get(BuildOperationModel.IMAGE_ID))))
                    .as("step 1: its build is the file on the runtime image, naming the release's image")
                    .containsExactly(BuildOperationModel.KIND_ARTIFACT, releaseImage);
                assertThat(String.valueOf((Object) build.get(BuildOperationModel.LOG)))
                    .as("step 1: and its log says nothing was installed or downloaded")
                    .contains("nothing is installed and nothing is downloaded");
                assertThat(daemon.committedApp(build.get(BuildOperationModel.TAG)))
                    .as("step 1: the release image holds the uploaded file").isEqualTo("release-one");
                await("step 1: the first release settled", () -> ReleaseSettling.settled(applicationId));

                // 2. A variable changes: a new release of the SAME image, nothing made again.
                int firstId = servingOf(applicationId).get(InstanceModel.ID);
                variables.setValue(applicationId, null, "GREETING", InstanceVariableModel.KIND_PLAIN, "two");
                ApplicationReleases.converge(applicationId, Map.of());
                Row second = servingOf(applicationId);
                assertThat(List.of(second.get(InstanceModel.ID) != firstId, settingsOf(second).get("image")))
                    .as("step 2: THE ASSERTION, a new release on the same image").containsExactly(true, releaseImage);
                assertThat(new InstanceService().resolve(second.get(InstanceModel.ID)).spec().env())
                    .as("step 2: with the new environment").containsEntry("GREETING", "two");
                assertThat(daemon.callCount("api:POST /commit") - commitsBefore)
                    .as("step 2: no image was made").isEqualTo(1);
                await("step 2: the variable release settled", () -> ReleaseSettling.settled(applicationId));

                // 3. A restart after another variable change releases FIRST, the live release serving: its candidate
                //    refused, the restart is refused and the live release still runs, never stopped.
                int secondId = second.get(InstanceModel.ID);
                variables.setValue(applicationId, null, "GREETING", InstanceVariableModel.KIND_PLAIN, "three");
                daemon.answerWithForNextWorkload(404);
                assertThatThrownBy(() -> new InstanceService().restart(applicationId, DeployTrigger.MANUAL))
                    .as("step 3: the restart is refused with its release").isInstanceOf(Violations.class);
                assertThat(List.of(servingOf(applicationId).get(InstanceModel.ID),
                        new InstanceService().liveStatus(secondId).running()))
                    .as("step 3: THE ASSERTION, the live release still serves and runs")
                    .containsExactly(secondId, true);
                assertThat(latestOp(applicationId).get(ReleaseOperationModel.STATUS))
                    .as("step 3: its release is recorded refused")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED));

                // 4. The recipe changes and the server holds the new build: the next release stands on it, and the
                //    image cleanup keeps the older recipe's image, which the retained release still records.
                runtime.set(RuntimeImageModel.BUILD_CONTEXT, "images/java-21");
                Models.get(RuntimeImageModel.class).save(runtime);
                String newBase = RuntimeImageBuilds.reference(runtime);
                pull(docker, newBase);
                ApplicationReleases.converge(applicationId, Map.of());
                assertThat(settingsOf(servingOf(applicationId)).get(RuntimeImageBuilds.RELEASE_BASE))
                    .as("step 4: the release stands on the new recipe's image")
                    .isEqualTo(FakeDockerDaemon.digestOf(newBase));
                await("step 4: the recipe release settled", () -> ReleaseSettling.settled(applicationId));
                StackRuntime.get().reclaimImages(Duration.ZERO, false);
                assertThat(List.of(daemon.hasImage(oldBase), daemon.hasImage(newBase)))
                    .as("step 4: THE ASSERTION, both kept while a release records the old one")
                    .containsExactly(true, true);

                // 5. One more release retires the last release on the old image: the cleanup removes it, never the
                //    current recipe's.
                variables.setValue(applicationId, null, "GREETING", InstanceVariableModel.KIND_PLAIN, "four");
                ApplicationReleases.converge(applicationId, Map.of());
                await("step 5: the release settled", () -> ReleaseSettling.settled(applicationId));
                StackRuntime.get().reclaimImages(Duration.ZERO, false);
                assertThat(List.of(daemon.hasImage(oldBase), daemon.hasImage(newBase)))
                    .as("step 5: THE ASSERTION, the old recipe's image goes once no release records it")
                    .containsExactly(false, true);
            } finally {
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    /**
     * An app on a Node.js that does not read its container's limit is told it by Hohenheim, and nothing the app or its
     * release records says so: a release made before Hohenheim told it is unchanged, gets it at its next restart, and
     * a release brought back is told by the limit it was made with.
     */
    @Test
    void aReleaseOnANodeImageIsToldItsMemoryAndNothingReadsAsChangedForItJourney() throws Exception {
        Path artifact = Files.createTempFile("node-heap-app", ".jar");
        Files.writeString(artifact, "release-one", StandardCharsets.UTF_8);
        Db.run(datasource, () -> {
            int applicationId = application("node-heap-app");
            Row runtime = Models.get(RuntimeImageModel.class).createEmptyRow();
            runtime.set(RuntimeImageModel.NAME, "node-heap-runtime");
            runtime.set(RuntimeImageModel.ENABLED, true);
            runtime.set(RuntimeImageModel.DOCKER_IMAGE, "hohenheim/node-16:2");
            runtime.set(RuntimeImageModel.BUILD_CONTEXT, "images/node-16");
            runtime.set(RuntimeImageModel.DEFAULT_COMMAND, "node app.jar");
            runtime.set(RuntimeImageModel.DEFAULT_PORT, 8080);
            runtime.set(RuntimeImageModel.WORKDIR, "/home/site");
            Models.get(RuntimeImageModel.class).save(runtime);
            Row app = Models.get(InstanceModel.class).findById(applicationId);
            app.set(InstanceModel.RUNTIME_IMAGE_ID, runtime.get(RuntimeImageModel.ID));
            Models.get(InstanceModel.class).save(app);
            Map<String, Object> source = new LinkedHashMap<>(Map.of("artifact_path", artifact.toString(),
                "commit_sha", "d".repeat(64), "builder", "dockerfile", "dockerfile", "Dockerfile",
                "memory_limit_mb", 1024));
            try {
                // 1. Its container is made with the figure of its limit; neither its release nor the app stores it.
                pull(new HostService().clientFor(HostModel.localHostId()), RuntimeImageBuilds.reference(runtime));
                converge(applicationId, source);
                Row first = servingOf(applicationId);
                int firstId = first.get(InstanceModel.ID);
                String handle = FakeDockerDaemon.handleOf(firstId);
                assertThat(daemon.envOf(handle)).as("step 1: THE ASSERTION, told")
                    .containsEntry("NODE_OPTIONS", "--max-old-space-size=704");
                assertThat(String.valueOf(settingsOf(first)) + new InstanceVariables().ownValuesFor(firstId))
                    .as("step 1: and nothing stored says it").doesNotContain("max-old-space-size");
                await("step 1: the first release settled", () -> ReleaseSettling.settled(applicationId));

                // 2. The same release as an earlier Hohenheim made it, told nothing: no change waits and a deploy
                //    finds nothing to do, the container left running as it is.
                daemon.madeWithout(handle, "NODE_OPTIONS");
                assertThat(notLive(applicationId)).as("step 2: THE ASSERTION, nothing waits")
                    .isEqualTo(ApplicationReleases.NotLive.NOTHING);
                assertThat(List.of(ApplicationReleases.converge(applicationId, Map.of()).instanceId(),
                        daemon.envOf(handle).containsKey("NODE_OPTIONS")))
                    .as("step 2: a deploy leaves it").containsExactly(firstId, false);

                // 3. Its restart is the same release, its container made again with it.
                new InstanceService().restart(applicationId, DeployTrigger.MANUAL);
                assertThat(List.of(servingOf(applicationId).get(InstanceModel.ID), daemon.isRunning(handle)))
                    .as("step 3: the same release runs").containsExactly(firstId, true);
                assertThat(daemon.envOf(handle)).as("step 3: THE ASSERTION, told from its restart on")
                    .containsEntry("NODE_OPTIONS", "--max-old-space-size=704");

                // 4. Half the memory is a new release told by it, and the one before, brought back, by its own.
                source.put("memory_limit_mb", 512);
                converge(applicationId, source);
                int secondId = servingOf(applicationId).get(InstanceModel.ID);
                assertThat(secondId).as("step 4: a new release").isNotEqualTo(firstId);
                assertThat(daemon.envOf(FakeDockerDaemon.handleOf(secondId))).as("step 4: told its new limit")
                    .containsEntry("NODE_OPTIONS", "--max-old-space-size=320");
                await("step 4: the second release settled", () -> ReleaseSettling.settled(applicationId));
                ReleaseEngine.rollback(applicationId, DeployTrigger.MANUAL);
                assertThat(daemon.envOf(FakeDockerDaemon.handleOf(servingOf(applicationId).get(InstanceModel.ID))))
                    .as("step 4: THE ASSERTION, brought back with the limit it was made with")
                    .containsEntry("NODE_OPTIONS", "--max-old-space-size=704");
                await("step 4: the roll back settled", () -> ReleaseSettling.settled(applicationId));

                // 5. That release as one from before releases recorded their runtime image, its app on Java since: the
                //    build of the image it stands on still says which Node.js it runs.
                int backId = servingOf(applicationId).get(InstanceModel.ID);
                Row build = Models.get(BuildOperationModel.class).createEmptyRow();
                build.set(BuildOperationModel.FOR_MODEL, RuntimeImageModel.MODEL_ID.toString());
                build.set(BuildOperationModel.FOR_ID, runtime.get(RuntimeImageModel.ID));
                build.set(BuildOperationModel.BUILDER_KIND, BuildOperationModel.KIND_DOCKERFILE);
                build.set(BuildOperationModel.STATUS, BuildOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));
                build.set(BuildOperationModel.IMAGE_ID, FakeDockerDaemon.digestOf(RuntimeImageBuilds.reference(runtime)));
                Models.get(BuildOperationModel.class).save(build);
                inApplicationScope(applicationId, () -> {
                    Row unmarked = Models.get(InstanceModel.class).findById(backId);
                    Map<String, Object> made = new LinkedHashMap<>(InstanceModel.settingsOf(unmarked));
                    assertThat(made.remove(SourceMarks.KEY)).as("step 5 anchor: it recorded it").isNotNull();
                    unmarked.set(InstanceModel.SETTINGS, made);
                    InstanceModel.saveConfiguration(unmarked);
                });
                Row java = Models.get(RuntimeImageModel.class).createEmptyRow();
                java.set(RuntimeImageModel.NAME, "node-heap-java");
                java.set(RuntimeImageModel.ENABLED, true);
                java.set(RuntimeImageModel.DOCKER_IMAGE, "hohenheim/java-25:1");
                java.set(RuntimeImageModel.BUILD_CONTEXT, "images/java-25");
                Models.get(RuntimeImageModel.class).save(java);
                Row moved = Models.get(InstanceModel.class).findById(applicationId);
                moved.set(InstanceModel.RUNTIME_IMAGE_ID, java.get(RuntimeImageModel.ID));
                Models.get(InstanceModel.class).save(moved);
                assertThat(new InstanceService().resolve(backId).spec().env()).as("step 5: THE ASSERTION, told as it runs")
                    .containsEntry("NODE_OPTIONS", "--max-old-space-size=704");
            } finally {
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    /**
     * RI1's rule for an app built from its repository: a changed variable is a new release of the image its commit was
     * built into, nothing built, its log saying so; a changed build argument is part of that image and builds.
     */
    @Test
    void aChangedSettingOfAnAppBuiltFromItsRepositoryBuildsNothing() throws Exception {
        // The checkout holds no Dockerfile: a build is refused at once, its record kept, and no sandbox runs.
        Path checkout = Files.createTempDirectory("cr1-checkout");
        Map<String, Object> checkedOut = Map.of("build_context", checkout.toString(), "commit_sha", "b".repeat(40));
        Db.run(datasource, () -> {
            int applicationId = application("repository-app");
            Row application = Models.get(InstanceModel.class).findById(applicationId);
            Map<String, Object> declared = new LinkedHashMap<>(Map.of("repository_url",
                "https://git.example.test/app.git", "builder", "dockerfile", "dockerfile", "Dockerfile",
                "container_port", 8080, "build_arguments", Map.of("MODE", "one")));
            application.set(InstanceModel.SETTINGS, declared);
            Models.get(InstanceModel.class).save(application);
            String image = FakeDockerDaemon.digestOf("fake/app:v1");
            try {
                // 1. The release this commit was built into serves, recording what its image was built from as a
                //    release built now records it.
                String identity = ApplicationReleases.buildIdentity(applicationId,
                    ApplicationReleases.resolvedSettings(application, checkedOut));
                int[] built = new int[1];
                inApplicationScope(applicationId, () -> {
                    Row row = Models.get(InstanceModel.class).createEmptyRow();
                    row.set(InstanceModel.NAME, "repository-app-built");
                    row.set(InstanceModel.KIND, "hohenheim:release");
                    row.set(InstanceModel.HOST_ID, HostModel.localHostId());
                    row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", image,
                        "built_image_id", image, "commit_sha", "b".repeat(40),
                        ApplicationReleases.BUILD_IDENTITY, identity, "container_port", 8080)));
                    row.set(InstanceModel.RUNTIME_ROLE, InstanceModel.ROLE_SERVING);
                    Models.get(InstanceModel.class).save(row);
                    built[0] = row.get(InstanceModel.ID);
                });
                deployOwned(applicationId, built[0]);

                // 2. A variable changes: a new release of the SAME image, nothing built, and its log says so.
                new InstanceVariables().setValue(applicationId, null, "GREETING", InstanceVariableModel.KIND_PLAIN,
                    "two");
                ApplicationReleases.converge(applicationId, checkedOut);
                Row second = servingOf(applicationId);
                assertThat(List.of(second.get(InstanceModel.ID) != built[0], settingsOf(second).get("image"),
                        builds(applicationId)))
                    .as("step 2: THE ASSERTION, a new release on the same image, no build")
                    .containsExactly(true, image, 0);
                assertThat(new InstanceService().resolve(second.get(InstanceModel.ID)).spec().env())
                    .as("step 2: with the new environment").containsEntry("GREETING", "two");
                assertThat(String.valueOf((Object) latestOp(applicationId).get(ReleaseOperationModel.STEP_LOG)))
                    .as("step 2: its log says nothing was built")
                    .contains("nothing built: the image of release " + built[0]);
                await("step 2: the variable release settled", () -> ReleaseSettling.settled(applicationId));

                // 3. A build argument changes: it is part of the image, so the release builds (refused here, the
                //    checkout holding no Dockerfile) and the live release keeps serving.
                declared.put("build_arguments", Map.of("MODE", "two"));
                application.set(InstanceModel.SETTINGS, new LinkedHashMap<>(declared));
                Models.get(InstanceModel.class).save(application);
                ApplicationReleases.Release third = ApplicationReleases.converge(applicationId, checkedOut);
                assertThat(List.of(third.refused() != null, builds(applicationId),
                        servingOf(applicationId).get(InstanceModel.ID)))
                    .as("step 3: THE ASSERTION, a build ran and was refused, the live release serving")
                    .containsExactly(true, 1, second.get(InstanceModel.ID));
            } finally {
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    @Test
    void anUnhealthyInitialReleaseNeverBecomesServing() throws Exception {
        // A channel subscribed to failed deploys, delivered inline so its hits are settled when the release returns.
        List<String> delivered = new CopyOnWriteArrayList<>();
        HttpServer receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/", exchange -> {
            delivered.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        receiver.start();
        int port = receiver.getAddress().getPort();
        try (OutboundFixture destination = OutboundFixture.route("deploy-watch.example.test", port)) {
            Notifications.install(new NotificationDispatcher(Map.of(
                DeliveryChannel.WEBHOOK, List.of(TransportTypes.create("webhook://default", DsnOrigin.OPERATOR))), 1, true));
            Db.run(datasource, () -> {
                NotificationChannelModel channels = Models.get(NotificationChannelModel.class);
                Row channel = channels.createEmptyRow();
                channel.set(NotificationChannelModel.NAME, "deploy-watch");
                channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_WEBHOOK);
                channel.set(NotificationChannelModel.FORMAT, NotificationChannelModel.FORMAT_GENERIC);
                channel.set(NotificationChannelModel.URL, "http://" + destination.host() + ":" + port + "/hook");
                channel.set(NotificationChannelModel.EVENTS, List.of(NotificationEvents.DEPLOY_FAILED.token()));
                channels.save(channel);
                int applicationId = application("initial-health-app");
                try {
                    // 1. The first release of an application that answers 404 is refused at the health gate.
                    daemon.answerWithForNextWorkload(404);
                    assertThatThrownBy(() -> converge(applicationId, settingsFor("v1")))
                        .as("step 1: the unhealthy release is refused")
                        .isInstanceOf(Violations.class);

                    // 2. Nothing serves, the operation says FAILED, and its candidate is gone.
                    assertThat(servingOf(applicationId)).as("step 2: nothing serves").isNull();
                    Row operation = latestOp(applicationId);
                    assertThat(operation.get(ReleaseOperationModel.STATUS))
                        .as("step 2: the operation is stored as failed")
                        .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED));
                    assertThat(daemon.exists(FakeDockerDaemon.handleOf(
                        operation.get(ReleaseOperationModel.CANDIDATE_INSTANCE_ID))))
                        .as("step 2: the candidate container is removed").isFalse();

                    // 3. The channel that subscribed to failed deploys was told, once, in the failed-deploy copy. This
                    //    standalone JVM loads no microcopy catalogs, so the envelope carries the copy keys;
                    //    DeclaredMicrocopyKeysTest proves those keys resolve to text.
                    assertThat(delivered).as("step 3: one failed-deploy alert reached the channel").hasSize(1);
                    assertThat(delivered.get(0)).as("step 3: the alert is the failed-deploy event in its own copy")
                        .contains("\"event\":\"deploy_failed\"")
                        .contains("\"subject\":\"" + LinkedServers.ownName() + ": deploy_failed_subject\"");
                } finally {
                    ApplicationReleases.destroyFor(applicationId);
                    channels.delete(channel.get(NotificationChannelModel.ID));
                }
            });
        } finally {
            Notifications.install(null);
            receiver.stop(0);
        }
    }

    /**
     * The health gate as STATE: a candidate that answers but is unhealthy is destroyed,
     * the operation says so durably, and the prior release is still the serving one --
     * plus the reuse lane in between, which must not mint a release for an unchanged application.
     */
    @Test
    void aRefusedCandidateNeverTakesTrafficAndTheServingReleaseSurvives() {
        Db.run(datasource, () -> {
            int applicationId = application("gate-app");
            try {
                // The initial candidate is health-gated, then pinned to the image digest.
                converge(applicationId, settingsFor("v1"));
                Row serving = servingOf(applicationId);
                assertThat(serving).as("step 1: a serving release exists").isNotNull();
                int servingId = serving.get(InstanceModel.ID);
                assertThat(settingsOf(serving).get("image"))
                    .as("step 1: the release is pinned to the image digest, not the tag")
                    .isEqualTo(FakeDockerDaemon.digestOf("fake/app:v1"));
                assertThat(latestOp(applicationId).get(ReleaseOperationModel.STATUS))
                    .as("step 1: the initial release is a recorded, succeeded operation")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));
                assertThat(daemon.isRunning(FakeDockerDaemon.handleOf(servingId)))
                    .as("step 1: and the workload is really running at the daemon").isTrue();

                // 2. An unchanged converge is REUSED: no operation, no second workload.
                int opsAfterFirst = opCount(applicationId);
                converge(applicationId, settingsFor("v1"));
                assertThat(opCount(applicationId))
                    .as("step 2: an unchanged application releases nothing at all")
                    .isEqualTo(opsAfterFirst);
                assertThat(servingOf(applicationId).get(InstanceModel.ID))
                    .as("step 2: and keeps the very same release").isEqualTo(servingId);

                // 3. A changed source whose candidate ANSWERS but is unhealthy. The gate
                //    must hold: the candidate never becomes serving, and the prior release
                //    is returned still serving rather than the application going down.
                daemon.answerWithForNextWorkload(503);
                converge(applicationId, settingsFor("v2"));
                Row op = latestOp(applicationId);
                assertThat(op.get(ReleaseOperationModel.STATUS))
                    .as("step 3: the refused release is recorded FAILED, never forgotten")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED));

                // 4. STATE of the refused candidate: soft-deleted record, no container at
                //    the daemon, no port claim -- and the daemon's own call sequence shows
                //    it was created, started, then torn down, never flipped to serving.
                Integer candidateId = op.get(ReleaseOperationModel.CANDIDATE_INSTANCE_ID);
                assertThat(candidateId).as("step 4: the candidate was recorded").isNotNull();
                String candidateHandle = FakeDockerDaemon.handleOf(candidateId);
                assertThat((Object) StoredRows.byId(Models.get(InstanceModel.class), candidateId)
                        .get(InstanceModel.DELETED_AT))
                    .as("step 4: the refused candidate's record is soft-deleted").isNotNull();
                assertThat(daemon.exists(candidateHandle))
                    .as("step 4: and its container is gone at the daemon").isFalse();
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, candidateId))
                    .as("step 4: a refused candidate holds no port claim").isEmpty();
                // A removal stops its container first (a courtesy grace, DockerInstanceRuntime.removeWorkload), so the
                // stop that matters is the one NOT followed by the destroy: a retained release ends stopped, a refused
                // candidate ends destroyed straight after that courtesy stop.
                assertThat(daemon.callsFor(candidateHandle))
                    .as("step 4: the candidate's WHOLE life at the daemon was create, start, then its removal"
                        + " (a courtesy stop and the destroy) -- it was never stopped-and-kept the way a RETAINED"
                        + " release is, which is how a refused candidate differs from a superseded one")
                    .containsExactly("create:" + candidateHandle, "start:" + candidateHandle,
                        "stop:" + candidateHandle, "destroy:" + candidateHandle);

                // 5. The serving release is untouched: same row, same digest, still
                //    running, and still the ONLY release the application has.
                Row still = servingOf(applicationId);
                assertThat(still.get(InstanceModel.ID))
                    .as("step 5: the serving release is the SAME instance")
                    .isEqualTo(servingId);
                assertThat(settingsOf(still).get("image"))
                    .as("step 5: still pinned to the good digest")
                    .isEqualTo(FakeDockerDaemon.digestOf("fake/app:v1"));
                assertThat(daemon.isRunning(FakeDockerDaemon.handleOf(servingId)))
                    .as("step 5: and still running at the daemon").isTrue();
                assertThat(ReleaseEngine.newestRetired(applicationId))
                    .as("step 5: a refused release leaves NO rollback target behind")
                    .isNull();
            } finally {
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    /**
     * The whole forward-and-back lineage: swap, drain, retain exactly one release, roll
     * back onto its digest-pinned spec, reclaim the older one, hold the pin across an
     * unchanged converge and dissolve it on a source change.
     */
    @Test
    void aHealthySwapDrainsRetainsRollsBackAndReclaims() {
        Db.run(datasource, () -> {
            int applicationId = application("swap-app");
            try {
                // 1. Release v1, then v2 through the gate, on a built-in runtime image at the version of the Hohenheim
                //    of that day.
                Seeds.run(datasource, new RuntimeImageSeeder());
                RuntimeImageModel images = Models.get(RuntimeImageModel.class);
                Integer imageId = images.findByName("java-25").get(RuntimeImageModel.ID);
                images.find().where(RuntimeImageModel.ID.eq(imageId))
                    .assign(RuntimeImageModel.DOCKER_IMAGE, "hohenheim/java-25:0").updateAll();
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(applicationId))
                    .assign(InstanceModel.RUNTIME_IMAGE_ID, imageId).updateAll();
                converge(applicationId, settingsFor("v1"));
                int firstId = servingOf(applicationId).get(InstanceModel.ID);
                converge(applicationId, settingsFor("v2"));
                Row swapOp = latestOp(applicationId);
                int secondId = servingOf(applicationId).get(InstanceModel.ID);
                assertThat(secondId)
                    .as("step 1: a healthy candidate becomes a NEW serving release")
                    .isNotEqualTo(firstId);
                assertThat(settingsOf(servingOf(applicationId)).get("image"))
                    .as("step 1: running the v2 digest")
                    .isEqualTo(FakeDockerDaemon.digestOf("fake/app:v2"));

                // 2. Retention is exactly one release deep, and the drain settles the
                //    superseded workload: role retired, container STOPPED but kept.
                assertThat(ReleaseEngine.newestRetired(applicationId).get(InstanceModel.ID))
                    .as("step 2: the superseded release is the retained rollback target")
                    .isEqualTo(firstId);
                await("step 2: the release operation completes after the drain window"
                    + " and its drain lets go of the application",
                    () -> ReleaseSettling.settled(applicationId));
                assertThat(reload(swapOp).get(ReleaseOperationModel.STATUS))
                    .as("step 2: and the settled operation is the swap")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));
                assertThat(daemon.exists(FakeDockerDaemon.handleOf(firstId)))
                    .as("step 2: the retained release's container is KEPT").isTrue();
                assertThat(daemon.isRunning(FakeDockerDaemon.handleOf(firstId)))
                    .as("step 2: but stopped once the drain window passed").isFalse();

                // 3. Roll back onto the RETAINED spec. Nothing is pulled or rebuilt: the
                //    artifact is addressed by content, which is what makes a rollback
                //    survive a moved tag.
                int pullsBefore = daemon.callCount("api:POST /images/create");
                ReleaseEngine.rollback(applicationId, DeployTrigger.MANUAL);
                Row rollbackOp = latestOp(applicationId);
                Row back = servingOf(applicationId);
                assertThat(settingsOf(back).get("image"))
                    .as("step 3: the rolled-back release runs the pinned v1 digest")
                    .isEqualTo(FakeDockerDaemon.digestOf("fake/app:v1"));
                assertThat(rollbackOp.get(ReleaseOperationModel.KIND))
                    .as("step 3: the rollback is its own recorded operation")
                    .isEqualTo(ReleaseOperationModel.KIND_ROLLBACK);
                assertThat(daemon.callCount("api:POST /images/create"))
                    .as("step 3: and it pulled NOTHING -- no tag, no source, no registry")
                    .isEqualTo(pullsBefore);

                // 4. RECLAIM: the v2 release becomes the new rollback target and the
                //    ORIGINAL v1 instance is destroyed, record and container alike.
                await("step 4: the rollback operation completes after the drain window",
                    () -> ReleaseOperationModel.LIFECYCLE.is(
                        reload(rollbackOp).get(ReleaseOperationModel.STATUS), OperationStatus.SUCCEEDED));
                assertThat((Object) StoredRows.byId(Models.get(InstanceModel.class), firstId)
                        .get(InstanceModel.DELETED_AT))
                    .as("step 4: the older retired release was reclaimed (record)")
                    .isNotNull();
                assertThat(daemon.exists(FakeDockerDaemon.handleOf(firstId)))
                    .as("step 4: the older retired release was reclaimed (daemon)")
                    .isFalse();
                assertThat(ReleaseEngine.newestRetired(applicationId).get(InstanceModel.ID))
                    .as("step 4: retention stays exactly one release deep")
                    .isEqualTo(secondId);

                // 5. The rollback PINS: the operator rejected exactly this source, so an
                //    unchanged converge must not release the rejected spec back on.
                assertThat(ReleaseEngine.pinnedByRollback(applicationId,
                        ReleaseEngine.sourceIdentity(applicationId,
                            ApplicationReleases.resolvedSettings(
                                ApplicationReleases.requireApplication(applicationId), Map.of()))))
                    .as("step 5: the rejected source is pinned").isTrue();
                int opsBefore = opCount(applicationId);
                converge(applicationId, settingsFor("v2"));
                assertThat(opCount(applicationId))
                    .as("step 5: the pinned converge released nothing")
                    .isEqualTo(opsBefore);
                assertThat(settingsOf(servingOf(applicationId)).get("image"))
                    .as("step 5: and the rollback still stands")
                    .isEqualTo(FakeDockerDaemon.digestOf("fake/app:v1"));

                // 5a. (2026-12-24) An update of Hohenheim moves that image to its newer version: the source the
                //     operator rejected is the same one, so nothing puts it back on by itself.
                Seeds.run(datasource, new RuntimeImageSeeder());
                converge(applicationId, settingsFor("v2"));
                assertThat(List.of(settingsOf(servingOf(applicationId)).get("image"), opCount(applicationId)))
                    .as("step 5a: THE ASSERTION, still rolled back, nothing released")
                    .isEqualTo(List.of(FakeDockerDaemon.digestOf("fake/app:v1"), opsBefore));

                // 6. A SOURCE CHANGE dissolves the pin: the declared spec wins again
                //    through a fresh gated release.
                converge(applicationId, settingsFor("v3"));
                assertThat(settingsOf(servingOf(applicationId)).get("image"))
                    .as("step 6: a changed source dissolves the pin and releases forward")
                    .isEqualTo(FakeDockerDaemon.digestOf("fake/app:v3"));
                assertThat(opCount(applicationId))
                    .as("step 6: as its own recorded operation").isGreaterThan(opsBefore);
                // The drain runs on a virtual thread; let it settle before the teardown so
                // the reclaim and destroyFor cannot race over the same rows.
                Row forwardOp = latestOp(applicationId);
                await("step 6: the forward release completes after its drain window",
                    () -> ReleaseOperationModel.LIFECYCLE.is(
                        reload(forwardOp).get(ReleaseOperationModel.STATUS), OperationStatus.SUCCEEDED));
            } finally {
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    /**
     * A release a TENANT started drains as the system: the superseded release is stopped even
     * though the tenant holds no capability on a generated release instance and lost the one
     * on the application before the drain window ended.
     */
    @Test
    void aTenantStartedReleaseStillStopsItsSupersededRelease() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, 1);
        Db.run(datasource, () -> {
            int applicationId = application("tenant-drain-app");
            try {
                // 1. v1 serves; a tenant holds POWER on the application and nothing else.
                converge(applicationId, settingsFor("v1"));
                int firstId = servingOf(applicationId).get(InstanceModel.ID);
                UUID tenantId = ApiSupport.user("drain-tenant@hohenheim.local", "Drain Tenant");
                UserPrincipal tenant = new UserPrincipal(tenantId, "Drain Tenant");
                RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, applicationId,
                    HohenheimCapabilities.POWER, true);
                assertThat(HohenheimAccess.hasInstanceCapability(tenant, firstId, HohenheimCapabilities.POWER))
                    .as("step 1: the tenant holds no POWER on the generated release itself").isFalse();

                // 2. The tenant deploys v2 through the power verb: a new release takes traffic. An administrator raised
                //    the application's process limit above the server's default, which no tenant's own create may; the
                //    release the deploy writes is the application's, so it carries the limit.
                Row application = Models.get(InstanceModel.class).findById(applicationId);
                Map<String, Object> raised = new LinkedHashMap<>(settingsFor("v2"));
                raised.put("process_limit", 2048);
                application.set(InstanceModel.SETTINGS, raised);
                Models.get(InstanceModel.class).save(application);
                TenantConduits.as(tenant,
                    () -> new InstanceService().deploy(applicationId, DeployTrigger.MANUAL));
                Row op = latestOp(applicationId);
                assertThat(servingOf(applicationId).get(InstanceModel.ID))
                    .as("step 2: the tenant's release took traffic").isNotEqualTo(firstId);
                assertThat(InstanceModel.settingsOf(servingOf(applicationId)))
                    .as("step 2: with the application's raised process limit").containsEntry("process_limit", 2048);

                // 3. The tenant loses the application inside the drain window.
                RecordGrants.revokeAllForSubject(GrantSubjectType.USER, tenantId);

                // 4. The drain is the system's convergence: the superseded release stops anyway.
                await("step 4: the tenant's release operation completes after its drain window",
                    () -> ReleaseOperationModel.LIFECYCLE.is(
                        reload(op).get(ReleaseOperationModel.STATUS), OperationStatus.SUCCEEDED));
                assertThat(daemon.isRunning(FakeDockerDaemon.handleOf(firstId)))
                    .as("step 4: the superseded release was stopped").isFalse();
                assertThat((String) reload(op).get(ReleaseOperationModel.STEP_LOG))
                    .as("step 4: by the drain, not a failed stop")
                    .contains("superseded release stopped")
                    .doesNotContain("WARNING");
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, 0);
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    /**
     * Boot recovery, which has no live coverage of its half-flipped branch at all: a lost
     * drain is finished, a switch that crashed BETWEEN the two role flips is completed, a
     * pre-switch operation loses its candidate and records the truth, and a candidate no
     * operation answers for is swept.
     */
    @Test
    void bootRecoverySettlesEveryHalfFinishedRelease() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, 600);
        Db.run(datasource, () -> {
            int applicationId = application("recover-app");
            try {
                // 1. A real release whose drain will not run for 600 seconds: the
                //    lost-drain shape a controller crash leaves behind.
                converge(applicationId, settingsFor("v1"));
                int firstId = servingOf(applicationId).get(InstanceModel.ID);
                converge(applicationId, settingsFor("v2"));
                int secondId = servingOf(applicationId).get(InstanceModel.ID);
                Row drainingOp = latestOp(applicationId);
                assertThat(drainingOp.get(ReleaseOperationModel.STATUS))
                    .as("step 1: the superseded release is still draining")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.DRAINING));
                assertThat(daemon.isRunning(FakeDockerDaemon.handleOf(firstId)))
                    .as("step 1: and its workload is still running").isTrue();

                // 2. A HALF-FLIPPED switch: the candidate already carries the serving
                //    role, the superseded row still does too, and the operation died in
                //    between. Nothing but recovery can settle this, and until now nothing
                //    -- hermetic or live -- ever exercised it.
                int halfCandidate = ownedRelease(applicationId, "recover-half",
                    InstanceModel.ROLE_SERVING, "v9");
                int halfRetiring = ownedRelease(applicationId, "recover-half-old",
                    InstanceModel.ROLE_SERVING, "v8");
                Row switchingOp = operationRow(applicationId,
                    ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SWITCHING),
                    halfCandidate, halfRetiring);

                // 3. A PRE-SWITCH operation with a live candidate: the crash-during-probe
                //    shape, whose candidate never took traffic and must be destroyed.
                int probingCandidate = ownedRelease(applicationId, "recover-probe",
                    InstanceModel.ROLE_CANDIDATE, "v7");
                deployOwned(applicationId, probingCandidate);
                Row probingOp = operationRow(applicationId,
                    ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.PROBING),
                    probingCandidate, null);

                // 4. And an ORPHAN candidate no operation answers for at all.
                int orphan = ownedRelease(applicationId, "recover-orphan",
                    InstanceModel.ROLE_CANDIDATE, "v6");
                deployOwned(applicationId, orphan);

                ReleaseEngine.recoverInterrupted();

                // 5. STATE after recovery, every branch:
                assertThat(reload(drainingOp).get(ReleaseOperationModel.STATUS))
                    .as("step 5: the lost drain finishes SUCCEEDED (the switch had landed)")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));
                assertThat(daemon.isRunning(FakeDockerDaemon.handleOf(firstId)))
                    .as("step 5: and recovery stopped its superseded workload").isFalse();

                assertThat((String) Models.get(InstanceModel.class).findById(halfRetiring)
                        .get(InstanceModel.RUNTIME_ROLE))
                    .as("step 5: the half-flipped switch is COMPLETED -- the old row is"
                        + " retired, so two rows can never both claim to be serving")
                    .isEqualTo(InstanceModel.ROLE_RETIRED);
                assertThat((String) Models.get(InstanceModel.class).findById(halfCandidate)
                        .get(InstanceModel.RUNTIME_ROLE))
                    .as("step 5: and the candidate that had passed its probe keeps serving")
                    .isEqualTo(InstanceModel.ROLE_SERVING);
                assertThat(reload(switchingOp).get(ReleaseOperationModel.STATUS))
                    .as("step 5: the half-flipped operation settles SUCCEEDED, not failed")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));
                assertThat((String) reload(switchingOp).get(ReleaseOperationModel.STEP_LOG))
                    .as("step 5: and says so on the durable record")
                    .contains("boot recovery completed the half-flipped switch");

                assertThat(reload(probingOp).get(ReleaseOperationModel.STATUS))
                    .as("step 5: the pre-switch operation is INTERRUPTED, visibly")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.INTERRUPTED));
                assertThat((Object) StoredRows.byId(Models.get(InstanceModel.class), probingCandidate)
                        .get(InstanceModel.DELETED_AT))
                    .as("step 5: its candidate's record died").isNotNull();
                assertThat(daemon.exists(FakeDockerDaemon.handleOf(probingCandidate)))
                    .as("step 5: and its container is gone at the daemon").isFalse();

                assertThat(daemon.exists(FakeDockerDaemon.handleOf(orphan)))
                    .as("step 5: the orphaned candidate nothing answered for was swept")
                    .isFalse();
                assertThat(servingOf(applicationId).get(InstanceModel.ID))
                    .as("step 5: and no recovery branch touched a serving release")
                    .isIn(secondId, halfCandidate);
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, 0);
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    /**
     * A daemon that reports a container RUNNING while the workload inside it is dead --
     * the OOM-killed engine shape -- must be REDEPLOYED, not reported converged.
     *
     * AIDEV-NOTE: this journey found a behaviour defect and is the counterfactual for its
     * fix. {@code reusableStatus} already refused to reuse an OOM-killed container, but
     * the release path it fell through to computed {@code protecting} from
     * {@code running() && publishedPort() != null} alone, decided the spec was unchanged,
     * and returned the SAME dead release with the operation recorded succeeded ("spec
     * unchanged; fingerprint adopted without a deploy"). The refusal one layer up
     * therefore achieved nothing: the application kept pointing at a dead workload and every
     * converge reported success. See ReleaseEngine.release.
     */
    @Test
    void aDeadWorkloadIsRedeployedInsteadOfReportedConverged() {
        Db.run(datasource, () -> {
            int applicationId = application("dead-app");
            try {
                // 1. A healthy serving release.
                converge(applicationId, settingsFor("v1"));
                int servingId = servingOf(applicationId).get(InstanceModel.ID);
                String handle = FakeDockerDaemon.handleOf(servingId);
                assertThat(daemon.isRunning(handle))
                    .as("step 1: the release is running").isTrue();

                // 2. The workload inside dies while the container keeps reporting RUNNING.
                daemon.reportWorkloadDead(handle);
                assertThat(new InstanceService().liveStatus(servingId).workloadDead())
                    .as("step 2: the driver reports the workload dead inside a running"
                        + " container -- the state running() alone calls healthy")
                    .isTrue();

                // 3. An UNCHANGED converge (a routing reload, the common case) must not
                //    report success over a dead workload: the release is redeployed.
                int createsBefore = daemon.callCount("create:" + handle);
                converge(applicationId, settingsFor("v1"));
                assertThat(daemon.callCount("create:" + handle))
                    .as("step 3: the dead workload was REDEPLOYED, not adopted")
                    .isEqualTo(createsBefore + 1);

                // 4. STATE: the same release row still serves (nothing was minted) and its
                //    workload is alive again -- a recreate is also what clears the flag.
                assertThat(servingOf(applicationId).get(InstanceModel.ID))
                    .as("step 4: the redeploy reused the release row").isEqualTo(servingId);
                assertThat(new InstanceService().liveStatus(servingId).workloadDead())
                    .as("step 4: and the workload is alive again").isFalse();
                assertThat((String) Models.get(InstanceModel.class).findById(servingId)
                        .get(InstanceModel.STATUS))
                    .as("step 4: recorded running, from the deploy's own fenced stamp")
                    .isEqualTo(InstanceModel.STATUS_RUNNING);
            } finally {
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    /**
     * The drain's stop-failure branch: a superseded release the daemon REFUSES to stop
     * must not take the release that just took traffic down with it. The branch is a
     * catch rather than a throw for exactly that reason, and until now nothing executed
     * it -- every {@code completeDrain} call site was exercised on the success path only.
     *
     * AIDEV-NOTE: this journey is why {@code FakeDockerDaemon.refuseStopOf} exists. What
     * it pins: the new release keeps serving, the failure is on the DURABLE record an
     * operator reads (never only in the log), the superseded workload is left visibly
     * behind rather than forgotten, and the drain RUNS ON past the catch to finish the
     * operation SUCCEEDED -- a release that switched traffic is not a failed release.
     */
    @Test
    void aSupersededReleaseWhoseStopFailsNeverTakesTheNewReleaseDownWithIt() {
        Db.run(datasource, () -> {
            int applicationId = application("stop-fails-app");
            String supersededHandle = null;
            try {
                // 1. A serving v1 release, and the daemon then wedges ITS handle: every
                //    stop of that container is refused from here on.
                converge(applicationId, settingsFor("v1"));
                int supersededId = servingOf(applicationId).get(InstanceModel.ID);
                supersededHandle = FakeDockerDaemon.handleOf(supersededId);
                daemon.refuseStopOf(supersededHandle);
                assertThat(daemon.isRunning(supersededHandle))
                    .as("step 1: the release to be superseded is running").isTrue();

                // 2. Release v2 over it. The switch happens, then the drain tries -- and
                //    fails -- to stop the superseded workload.
                converge(applicationId, settingsFor("v2"));
                int servingId = servingOf(applicationId).get(InstanceModel.ID);
                assertThat(servingId)
                    .as("step 2: a NEW release took traffic").isNotEqualTo(supersededId);
                await("step 2: the operation settles after the drain window",
                    () -> reload(latestOp(applicationId)).get(ReleaseOperationModel.FINISHED_AT)
                        != null);

                // 3. The POSITIVE anchor: the new release is up and serving. A drain that
                //    tore everything down would satisfy "the old one is still there" for
                //    free.
                assertThat(daemon.isRunning(FakeDockerDaemon.handleOf(servingId)))
                    .as("step 3: the new release is running at the daemon, untouched by"
                        + " the failed stop of the one it replaced").isTrue();
                assertThat((String) Models.get(InstanceModel.class).findById(servingId)
                        .get(InstanceModel.STATUS))
                    .as("step 3: and it is recorded running").isEqualTo(
                        InstanceModel.STATUS_RUNNING);

                // 4. The failure is WHERE AN OPERATOR SEES IT -- the durable step log of
                //    the operation, not a line in a log file nobody reads. And the
                //    operation is SUCCEEDED: traffic switched, so this release worked.
                Row op = reload(latestOp(applicationId));
                assertThat(Map.of(
                        "status", String.valueOf((Object) op.get(ReleaseOperationModel.STATUS)),
                        "reason", String.valueOf(
                            (Object) op.get(ReleaseOperationModel.FAILURE_REASON))))
                    .as("step 4: a release whose traffic switch landed is SUCCEEDED, and"
                        + " carries no failure reason -- the stop is not the release")
                    .isEqualTo(Map.of("status", ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED),
                        "reason", "null"));
                assertThat((String) op.get(ReleaseOperationModel.STEP_LOG))
                    .as("step 4: the stop failure is recorded verbatim on the record")
                    .contains("WARNING: superseded release stop failed");
                assertThat((String) op.get(ReleaseOperationModel.STEP_LOG))
                    .as("step 4: and the drain RAN ON past the catch to finish the"
                        + " operation -- the branch is a catch, never an early return")
                    .contains("release complete");

                // 5. The leftover is REAL and visible: the workload is still running at
                //    the daemon (nothing pretended otherwise) and its record says ERROR,
                //    which is what the reconciler and the operator both key on.
                assertThat(daemon.callsFor(supersededHandle))
                    .as("step 5: the daemon really refused the stop it was asked for")
                    .contains("stop-refused:" + supersededHandle);
                assertThat(daemon.isRunning(supersededHandle))
                    .as("step 5: so the superseded workload is still up -- a leftover the"
                        + " instance tier surfaces, never a silent shrug").isTrue();
                assertThat((String) Models.get(InstanceModel.class).findById(supersededId)
                        .get(InstanceModel.STATUS))
                    .as("step 5: and its record carries the error, not a false 'stopped'")
                    .isEqualTo(InstanceModel.STATUS_ERROR);
                assertThat((Object) Models.get(InstanceModel.class).findById(supersededId)
                        .get(InstanceModel.RUNTIME_ROLE))
                    .as("step 5: it is still the retained rollback target")
                    .isEqualTo(InstanceModel.ROLE_RETIRED);
            } finally {
                if (supersededHandle != null) {
                    daemon.allowStopOf(supersededHandle);
                }
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, 0);
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    /**
     * The operation record's WRITE DISCIPLINE, the {@code stampRole} lesson applied to
     * the record the engine holds open: a step may never carry the rest of a stale
     * operation Row back to the database.
     *
     * The Row is minted before the daemon work and lives for the whole operation, so
     * every {@code Models.save} of it used to rewrite the kind, the owner and both
     * fingerprints back to their creation-time values -- and report success. The rival
     * writer here is injected at the daemon, which is exactly where the real window is.
     */
    @Test
    void anOperationStepNeverCarriesAStaleOperationRowBackToTheDatabase() {
        Db.run(datasource, () -> {
            int applicationId = application("stale-op-app");
            try {
                // 1. A release whose deploy admits a rival writer: by the time the daemon
                //    is asked to start the workload the operation row already exists, is
                //    recorded DEPLOYING, and the engine holds its Row open for the rest of
                //    the operation -- the same window the snapshot tier's operator-editable
                //    note is exposed through today.
                int[] touched = new int[1];
                daemon.duringNextStart(() -> {
                    Row inFlight = latestOp(applicationId);
                    touched[0] = inFlight.get(ReleaseOperationModel.ID);
                    Models.get(ReleaseOperationModel.class).find()
                        .where(ReleaseOperationModel.ID.eq(touched[0]))
                        .assign(ReleaseOperationModel.OWNER_FINGERPRINT, "rival-owner-print")
                        .assign(ReleaseOperationModel.SPEC_FINGERPRINT, "rival-spec-print")
                        .updateAll();
                });
                converge(applicationId, settingsFor("v1"));

                // 2. The POSITIVE anchor: the operation did finish, and its own terminal
                //    columns really landed. A write that persisted nothing at all would
                //    otherwise satisfy step 3 for free.
                Row op = latestOp(applicationId);
                assertThat(op.get(ReleaseOperationModel.ID))
                    .as("step 2: the rival wrote the operation the engine is holding")
                    .isEqualTo(touched[0]);
                assertThat(Map.of(
                        "status", String.valueOf((Object) op.get(ReleaseOperationModel.STATUS)),
                        "image", String.valueOf((Object) op.get(ReleaseOperationModel.IMAGE_ID))))
                    .as("step 2: the operation's own outcome columns landed")
                    .isEqualTo(Map.of("status", ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED),
                        "image", FakeDockerDaemon.digestOf("fake/app:v1")));
                assertThat((String) op.get(ReleaseOperationModel.STEP_LOG))
                    .as("step 2: including the step log the terminal write appends to")
                    .contains("deployed");

                // 3. STATE, read back from the database: neither column the finish is NOT
                //    about was restated. Both in ONE assertion -- a whole-row save loses
                //    both, and a per-value assertion would only report whichever it
                //    reached first.
                assertThat(Map.of(
                        "owner_fingerprint",
                        String.valueOf((Object) op.get(ReleaseOperationModel.OWNER_FINGERPRINT)),
                        "spec_fingerprint",
                        String.valueOf((Object) op.get(ReleaseOperationModel.SPEC_FINGERPRINT))))
                    .as("step 3: every write made to the operation between its creation and"
                        + " its finish SURVIVED it")
                    .isEqualTo(Map.of("owner_fingerprint", "rival-owner-print",
                        "spec_fingerprint", "rival-spec-print"));
            } finally {
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    // -- fixture plumbing -----------------------------------------------------

    /**
     * The command before each deploy: run in a one-shot of the candidate made from its own spec, gating the forward
     * deploy it precedes, and never run by a reuse, a restart, a rollback or a restore.
     */
    @Test
    void aPreDeployCommandGatesEveryForwardDeployJourney() {
        Db.run(datasource, () -> {
            int applicationId = application("predeploy-app");
            Duration offset = Now.offset();
            try {
                // 1. The first deploy runs it in a one-shot beside the created candidate, before the candidate
                //    starts: the release's own image, the command split on spaces, no port and no health check.
                daemon.answerNextOneShot(0, "applied 2 migrations\n");
                converge(applicationId, withPreDeploy(settingsFor("v1"), "migrate --up"));
                Row first = latestOp(applicationId);
                int firstId = servingOf(applicationId).get(InstanceModel.ID);
                String firstShot = FakeDockerDaemon.handleOf(firstId) + "-predeploy";
                assertThat(daemon.callsFor(firstShot))
                    .as("step 1: the one-shot was created, run and removed")
                    .containsExactly("create:" + firstShot, "start:" + firstShot, "destroy:" + firstShot);
                Map<String, Object> body = daemon.createBodyOf(firstShot);
                assertThat(List.of(String.valueOf(body.get("Image")), String.valueOf(body.get("Cmd")),
                        body.containsKey("ExposedPorts"), body.containsKey("Healthcheck")))
                    .as("step 1: the release's image, the command, no port, no health check")
                    .containsExactly(FakeDockerDaemon.digestOf("fake/app:v1"), "[migrate, --up]", false, false);
                assertThat(String.valueOf((Object) first.get(ReleaseOperationModel.STEP_LOG)))
                    .as("step 1: the log names the command and its limit, then how it ended and what it printed")
                    .contains("pre-deploy command: migrate --up (limit 5m0s)")
                    .contains("pre-deploy command exited 0 after ")
                    .contains("  applied 2 migrations");
                assertThat(first.get(ReleaseOperationModel.STATUS))
                    .as("step 1: and the release went on and succeeded")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));

                // 2. An unchanged converge reuses the release and a restart restarts it: no one-shot either time.
                int oneShots = daemon.callCount("api:POST /containers/create");
                converge(applicationId, withPreDeploy(settingsFor("v1"), "migrate --up"));
                new InstanceService().restart(applicationId, DeployTrigger.MANUAL);
                assertThat(daemon.callCount("api:POST /containers/create"))
                    .as("step 2: a reuse and a restart run no command").isEqualTo(oneShots);

                // 3. Editing ONLY the command is a changed spec: the next deploy is a new release that runs it.
                converge(applicationId, withPreDeploy(settingsFor("v1"), "migrate --again"));
                int secondId = servingOf(applicationId).get(InstanceModel.ID);
                assertThat(secondId).as("step 3: a new release serves").isNotEqualTo(firstId);
                assertThat(String.valueOf(daemon.createBodyOf(FakeDockerDaemon.handleOf(secondId) + "-predeploy")
                        .get("Cmd")))
                    .as("step 3: and it ran the edited command").isEqualTo("[migrate, --again]");
                await("step 3: the release settles", () -> ReleaseSettling.settled(applicationId));

                // 4. A command that ends with an error stops the deploy: the operation fails, the candidate and its
                //    one-shot are gone, the candidate never started, and the current release keeps serving.
                daemon.answerNextOneShot(1, "column legacy_token does not exist\n");
                converge(applicationId, withPreDeploy(settingsFor("v2"), "migrate --again"));
                Row failed = latestOp(applicationId);
                int failedCandidate = failed.get(ReleaseOperationModel.CANDIDATE_INSTANCE_ID);
                String failedHandle = FakeDockerDaemon.handleOf(failedCandidate);
                assertThat(failed.get(ReleaseOperationModel.STATUS))
                    .as("step 4: the deploy failed")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED));
                assertThat(String.valueOf((Object) failed.get(ReleaseOperationModel.STEP_LOG)))
                    .as("step 4: the log carries the exit and the output, then the refusal")
                    .contains("pre-deploy command exited 1 after ")
                    .contains("  column legacy_token does not exist")
                    .contains("candidate refused: ");
                assertThat(List.of(daemon.exists(failedHandle), daemon.exists(failedHandle + "-predeploy"),
                        daemon.callsFor(failedHandle).contains("start:" + failedHandle)))
                    .as("step 4: no candidate container, no one-shot, and the candidate never started")
                    .containsExactly(false, false, false);
                assertThat((Object) servingOf(applicationId).get(InstanceModel.ID))
                    .as("step 4: the current release keeps serving").isEqualTo(secondId);
                assertThat(daemon.isRunning(FakeDockerDaemon.handleOf(secondId)))
                    .as("step 4: and runs").isTrue();

                // 5. A command still running when its time is up is ended and stops the deploy, with no real wait:
                //    the daemon's clock passes the limit at the first look.
                daemon.hangNextOneShot("still migrating\n");
                Map<String, Object> limited = withPreDeploy(settingsFor("v3"), "migrate --again");
                limited.put("pre_deploy_timeout", 10);
                converge(applicationId, limited);
                Now.setOffset(offset);
                Row timedOut = latestOp(applicationId);
                String timedOutShot = FakeDockerDaemon.handleOf(
                    (Integer) timedOut.get(ReleaseOperationModel.CANDIDATE_INSTANCE_ID)) + "-predeploy";
                assertThat(timedOut.get(ReleaseOperationModel.STATUS))
                    .as("step 5: the deploy failed")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED));
                assertThat(String.valueOf((Object) timedOut.get(ReleaseOperationModel.STEP_LOG)))
                    .as("step 5: the log names the limit and that the command was ended")
                    .contains("pre-deploy command: migrate --again (limit 10s)")
                    .contains("pre-deploy command still running after 10s; ended")
                    .contains("  still migrating");
                assertThat(daemon.exists(timedOutShot)).as("step 5: the one-shot was removed").isFalse();
                assertThat((Object) servingOf(applicationId).get(InstanceModel.ID))
                    .as("step 5: the current release keeps serving").isEqualTo(secondId);

                // 6. A rollback to the retired release, which stores a command too, runs none.
                oneShots = daemon.callCount("api:POST /containers/create");
                ReleaseEngine.rollback(applicationId, DeployTrigger.MANUAL);
                Row rollback = latestOp(applicationId);
                assertThat(rollback.get(ReleaseOperationModel.KIND))
                    .as("step 6: a rollback ran").isEqualTo(ReleaseOperationModel.KIND_ROLLBACK);
                assertThat(daemon.callCount("api:POST /containers/create"))
                    .as("step 6: and created no one-shot").isEqualTo(oneShots);
                assertThat(String.valueOf((Object) rollback.get(ReleaseOperationModel.STEP_LOG)))
                    .as("step 6: its log says so").contains("rollback: pre-deploy command not run");
                await("step 6: the rollback settles", () -> ReleaseSettling.settled(applicationId));
            } finally {
                Now.setOffset(offset);
                ApplicationReleases.destroyFor(applicationId);
            }

            // 7. A restore of an imported image never runs the command either.
            int restoredId = application("predeploy-restore");
            try {
                Row restoredApp = Models.get(InstanceModel.class).findById(restoredId);
                restoredApp.set(InstanceModel.SETTINGS, withPreDeploy(settingsFor("v1"), "migrate --up"));
                Models.get(InstanceModel.class).save(restoredApp);
                int oneShots = daemon.callCount("api:POST /containers/create");
                ApplicationReleases.restore(restoredId, imageAlone("sha256:" + "b".repeat(64)), ignored -> { });
                assertThat(servingOf(restoredId)).as("step 7: the restored release serves").isNotNull();
                assertThat(daemon.callCount("api:POST /containers/create"))
                    .as("step 7: and no one-shot ran").isEqualTo(oneShots);
            } finally {
                ApplicationReleases.destroyFor(restoredId);
            }
        });
    }

    /**
     * An app's own drain window: the old version keeps running that long after a switch with nothing locked, so a
     * rollback and a Stop inside it are not refused and end it early; unset, the installation's window applies.
     */
    @Test
    void anAppsOwnDrainWindowKeepsTheOldVersionWithNothingLockedJourney() {
        Db.run(datasource, () -> {
            int applicationId = application("drain-window-app");
            Duration offset = Now.offset();
            try {
                converge(applicationId, settingsFor("v1"));
                int firstId = servingOf(applicationId).get(InstanceModel.ID);

                // 1. The app declares 290 s while the installation says 0: the old version keeps running.
                converge(applicationId, withDrain(settingsFor("v2"), 290));
                Row swap = latestOp(applicationId);
                int secondId = servingOf(applicationId).get(InstanceModel.ID);
                Poll.never("step 1: the old version keeps running inside the app's window", Duration.ofMillis(800),
                    () -> !daemon.isRunning(FakeDockerDaemon.handleOf(firstId)));
                assertThat(swap.get(ReleaseOperationModel.STATUS))
                    .as("step 1: the operation is still draining")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.DRAINING));

                // 2. Once 290 s passed (moved time), it is stopped and the operation completes.
                Now.setOffset(offset.plusSeconds(300));
                await("step 2: the drain completes after the app's window", () -> ReleaseOperationModel.LIFECYCLE
                    .is(reload(swap).get(ReleaseOperationModel.STATUS), OperationStatus.SUCCEEDED));
                assertThat(daemon.isRunning(FakeDockerDaemon.handleOf(firstId)))
                    .as("step 2: the old version is stopped").isFalse();

                // 3. Unset, the installation's window applies.
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, 120);
                converge(applicationId, settingsFor("v3"));
                Row unset = latestOp(applicationId);
                Poll.never("step 3: the old version keeps running inside the installation's window",
                    Duration.ofMillis(500), () -> !daemon.isRunning(FakeDockerDaemon.handleOf(secondId)));
                Now.setOffset(offset.plusSeconds(600));
                await("step 3: the drain completes after the installation's window", () -> ReleaseOperationModel
                    .LIFECYCLE.is(reload(unset).get(ReleaseOperationModel.STATUS), OperationStatus.SUCCEEDED));
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, 0);

                // 4. Inside a 290 s window a rollback is NOT refused: it completes the pending drain at once.
                converge(applicationId, withDrain(settingsFor("v4"), 290));
                Row pending = latestOp(applicationId);
                ReleaseEngine.rollback(applicationId, DeployTrigger.MANUAL);
                assertThat(reload(pending).get(ReleaseOperationModel.STATUS))
                    .as("step 4: the rollback completed the pending drain")
                    .isEqualTo(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));
                assertThat(settingsOf(servingOf(applicationId)).get("image"))
                    .as("step 4: and rolled back").isEqualTo(FakeDockerDaemon.digestOf("fake/app:v3"));
                Row rollback = latestOp(applicationId);

                // 5. Inside the rollback's own window a Stop is NOT refused, and stops the old version too.
                int drainingId = ReleaseEngine.newestRetired(applicationId).get(InstanceModel.ID);
                assertThat(daemon.isRunning(FakeDockerDaemon.handleOf(drainingId)))
                    .as("step 5: the version rolled away from still runs in its window").isTrue();
                new InstanceService().stop(applicationId);
                assertThat(List.of(daemon.isRunning(FakeDockerDaemon.handleOf(drainingId)),
                        daemon.isRunning(FakeDockerDaemon.handleOf(servingOf(applicationId).get(InstanceModel.ID)))))
                    .as("step 5: the Stop stopped both").containsExactly(false, false);
                Now.setOffset(offset.plusSeconds(1200));
                await("step 5: the rollback's drain still completes", () -> ReleaseOperationModel.LIFECYCLE
                    .is(reload(rollback).get(ReleaseOperationModel.STATUS), OperationStatus.SUCCEEDED));
            } finally {
                Now.setOffset(offset);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, 0);
                ApplicationReleases.destroyFor(applicationId);
            }
        });
    }

    /**
     * An app made of uploaded programs tells what became of each: an upload that does not come to serve says why in
     * its receipt and among the app's deploys, an unknown failure by its code alone; and a rolled back app is told
     * apart from one somebody changed.
     */
    @Test
    void anAppOfUploadedProgramsTellsWhyOneWasRefusedAndThatItWasRolledBackJourney() {
        Db.run(datasource, () -> {
            HostFixtures.LocalHostState local = HostFixtures.captureLocal();
            int applicationId = application("uploaded-programs");
            Row runtime = Models.get(RuntimeImageModel.class).createEmptyRow();
            runtime.set(RuntimeImageModel.NAME, "uploaded-programs-runtime");
            runtime.set(RuntimeImageModel.ENABLED, true);
            runtime.set(RuntimeImageModel.DOCKER_IMAGE, "fake/uploaded-programs:1");
            runtime.set(RuntimeImageModel.BUILD_CONTEXT, "images/java-25");
            runtime.set(RuntimeImageModel.DEFAULT_COMMAND, "java -jar app.jar");
            runtime.set(RuntimeImageModel.DEFAULT_PORT, 8080);
            runtime.set(RuntimeImageModel.WORKDIR, "/home/site");
            Models.get(RuntimeImageModel.class).save(runtime);
            Row app = Models.get(InstanceModel.class).findById(applicationId);
            app.set(InstanceModel.RUNTIME_IMAGE_ID, runtime.get(RuntimeImageModel.ID));
            app.set(InstanceModel.SETTINGS, Map.of());
            Models.get(InstanceModel.class).save(app);
            Row site = Models.get(SiteModel.class).createEmptyRow();
            site.set(SiteModel.NAME, "uploaded-programs");
            site.set(SiteModel.SLUG, "uploaded-programs");
            site.set(SiteModel.UPSTREAM_KIND, "hohenheim:instance");
            site.set(SiteModel.INSTANCE_ID, applicationId);
            site.set(SiteModel.ENABLED, false);
            Models.get(SiteModel.class).save(site);
            int siteId = site.get(SiteModel.ID);
            try {
                // 1. (2026-12-24) The first upload, on a server whose memory cannot hold the build of its runtime
                //    image: refused before any release was made, which left the code alone and the reason nowhere.
                HostFixtures.makeLocalPlaceable(1024);
                Map<String, Object> noRoom = upload(siteId, applicationId, "one");
                assertThat(noRoom).as("step 1: the receipt keeps its code").containsEntry("status", "failed")
                    .containsEntry("error", "artifact_release_failed");
                assertThat(String.valueOf(noRoom.get("reason"))).as("step 1: THE ASSERTION, and says why")
                    .contains("Runtime image 'uploaded-programs-runtime' could not be built on this host");
                Row recorded = latestOp(applicationId);
                assertThat(Arrays.asList(recorded.get(ReleaseOperationModel.STATUS),
                        recorded.get(ReleaseOperationModel.FAILURE_REASON), recorded.get(ReleaseOperationModel.COMMIT_SHA),
                        recorded.get(ReleaseOperationModel.TRIGGER)))
                    .as("step 1: THE ASSERTION, listed among the app's deploys: which program, why, who asked")
                    .isEqualTo(Arrays.asList(ReleaseOperationModel.LIFECYCLE.stored(OperationStatus.FAILED),
                        noRoom.get("reason"), noRoom.get("artifact_sha256"), DeployTrigger.API.word()));

                // 2. A failure Hohenheim has no words for (a fault of its own, here an upload nothing started): the
                //    code alone, never its text, and never the refusal of the upload before it.
                HostFixtures.makeLocalPlaceable(16L * 1024);
                pull(new HostService().clientFor(HostModel.localHostId()), RuntimeImageBuilds.reference(runtime));
                assertThat(upload(siteId, applicationId, "one", null)).as("step 2: THE ASSERTION, the code alone")
                    .containsEntry("error", "artifact_release_failed").containsEntry("reason", null);
                assertThat(opCount(applicationId)).as("step 2: and no words among its deploys").isEqualTo(1);

                // 3. It serves once nothing refuses it.
                assertThat(upload(siteId, applicationId, "one")).as("step 3: it serves")
                    .containsEntry("status", "succeeded").containsEntry("reason", null);
                String one = ApplicationReleases.storedCommit(servingOf(applicationId));
                await("step 3: its release settled", () -> ReleaseSettling.settled(applicationId));

                // 4. The next one answers its health check with an error: the version before it keeps serving, and the
                //    receipt reads the words of the release operation it made, no second one recorded for it.
                int before = opCount(applicationId);
                daemon.answerWithForNextWorkload(503);
                Map<String, Object> unhealthy = upload(siteId, applicationId, "two");
                assertThat(String.valueOf(unhealthy.get("reason"))).as("step 4: THE ASSERTION, why it never served")
                    .contains("HTTP 503").isEqualTo(latestOp(applicationId).get(ReleaseOperationModel.FAILURE_REASON));
                assertThat(List.of(opCount(applicationId) - before, ApplicationReleases.storedCommit(
                        servingOf(applicationId))))
                    .as("step 4: one operation, the version before it serving").isEqualTo(List.of(1, one));

                // 5. The app gets a config file, and the second program with it comes to serve. Rolled back, the app
                //    runs what a person chose and nobody changed it since: the file is no change of theirs.
                Row file = Models.get(InstanceFileModel.class).createEmptyRow();
                file.set(InstanceFileModel.INSTANCE_ID, applicationId);
                file.set(InstanceFileModel.CONTAINER_PATH, "/home/site/app.conf");
                file.set(InstanceFileModel.CONTENT, "greeting=two");
                file.set(InstanceFileModel.MODE, "0644");
                Models.get(InstanceFileModel.class).save(file);
                assertThat(upload(siteId, applicationId, "two")).as("step 5: the second program serves")
                    .containsEntry("status", "succeeded");
                String two = ApplicationReleases.storedCommit(servingOf(applicationId));
                await("step 5: its release settled", () -> ReleaseSettling.settled(applicationId));
                assertThat(notLive(applicationId)).as("step 5 anchor: nothing waits").isEqualTo(
                    ApplicationReleases.NotLive.NOTHING);
                ReleaseEngine.rollback(applicationId, DeployTrigger.MANUAL);
                await("step 5: the roll back settled", () -> ReleaseSettling.settled(applicationId));
                ReleaseEngine.RolledBack rolledBack = Objects.requireNonNull(
                    ReleaseEngine.RolledBack.of(applicationId));
                assertThat(List.of(notLive(applicationId), ApplicationReleases.storedCommit(servingOf(applicationId)),
                        ApplicationReleases.storedCommit(Objects.requireNonNull(rolledBack.rejected()))))
                    .as("step 5: THE ASSERTION, rolled back from the newer one, no change waiting")
                    .isEqualTo(List.of(ApplicationReleases.NotLive.ROLLED_BACK, one, two));

                // 6. The rejected program uploaded again stays rejected, and the receipt says so.
                assertThat(String.valueOf(upload(siteId, applicationId, "two").get("reason")))
                    .as("step 6: THE ASSERTION, it stays rolled back, in words")
                    .contains("stays on the release it was rolled back to");
                assertThat(notLive(applicationId)).as("step 6: still rolled back").isEqualTo(
                    ApplicationReleases.NotLive.ROLLED_BACK);

                // 7. A real change beside the roll back is one: a variable, then the file, each alone.
                InstanceVariables variables = new InstanceVariables();
                variables.setValue(applicationId, null, "GREETING", InstanceVariableModel.KIND_PLAIN, "hello");
                ApplicationReleases.NotLive variable = notLive(applicationId);
                variables.unset(applicationId, "GREETING");
                file.set(InstanceFileModel.CONTENT, "greeting=three");
                Models.get(InstanceFileModel.class).save(file);
                ApplicationReleases.NotLive changedFile = notLive(applicationId);
                file.set(InstanceFileModel.CONTENT, "greeting=two");
                Models.get(InstanceFileModel.class).save(file);
                assertThat(List.of(variable, changedFile, notLive(applicationId)))
                    .as("step 7: THE ASSERTION, each a change not live yet, and rolled back again once taken back")
                    .containsExactly(ApplicationReleases.NotLive.CHANGES, ApplicationReleases.NotLive.CHANGES,
                        ApplicationReleases.NotLive.ROLLED_BACK);

                // 8. A person's deploy brings the newer one back; so does a roll back of the roll back.
                ApplicationReleases.converge(applicationId, Map.of(), true);
                List<Object> deployed = List.of(ApplicationReleases.storedCommit(servingOf(applicationId)),
                    notLive(applicationId));
                await("step 8: the deploy settled", () -> ReleaseSettling.settled(applicationId));
                ReleaseEngine.rollback(applicationId, DeployTrigger.MANUAL);
                await("step 8: rolled back again", () -> ReleaseSettling.settled(applicationId));
                ReleaseEngine.rollback(applicationId, DeployTrigger.MANUAL);
                await("step 8: and forward again", () -> ReleaseSettling.settled(applicationId));
                assertThat(List.of(deployed, ApplicationReleases.storedCommit(servingOf(applicationId)),
                        notLive(applicationId), ReleaseEngine.RolledBack.of(applicationId) == null))
                    .as("step 8: THE ASSERTION, the newer one serves and nothing is said to be rolled back")
                    .isEqualTo(List.of(List.of(two, ApplicationReleases.NotLive.NOTHING), two,
                        ApplicationReleases.NotLive.NOTHING, true));
            } finally {
                Models.get(SiteModel.class).delete(siteId);
                ApplicationReleases.destroyFor(applicationId);
                ArtifactDeploys.discard(applicationId);
                local.restore();
            }
        });
    }

    /** @return the receipt of a program uploaded to the app through the site by its API, once its deploy ended */
    private static Map<String, Object> upload(int siteId, int applicationId, String program) {
        return upload(siteId, applicationId, program, DeployTrigger.API);
    }

    private static Map<String, Object> upload(int siteId, int applicationId, String program, DeployTrigger trigger) {
        try {
            Path jar = ArtifactDeploys.uploadPathFor(applicationId);
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
                ZipEntry entry = new ZipEntry("app.txt");
                // One program is one file: no moment of its packing in it.
                entry.setLastModifiedTime(FileTime.fromMillis(0));
                zip.putNextEntry(entry);
                zip.write(program.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            int id = ArtifactDeploys.accept(siteId, applicationId, jar).get(ArtifactOperationModel.ID);
            ArtifactDeploys.run(id, jar, trigger);
            return Objects.requireNonNull(ArtifactDeploys.operation(siteId, applicationId, id,
                TenantConduits.operator()));
        } catch (IOException unwritten) {
            throw new UncheckedIOException(unwritten);
        }
    }

    /** @return what of the app its page says is not live */
    private static ApplicationReleases.NotLive notLive(int applicationId) {
        Row application = Models.get(InstanceModel.class).findById(applicationId);
        return ApplicationReleases.notLive(application, ApplicationReleases.PendingReads.among(List.of(application)),
            InstanceDevices.madeWithOf(applicationId));
    }

    /** @return an imported image of an app that stands on no runtime image */
    private static ApplicationReleases.CarriedImage imageAlone(String id) {
        return new ApplicationReleases.CarriedImage(id, null, null);
    }

    private static Map<String, Object> withPreDeploy(Map<String, Object> settings, String command) {
        settings.put("pre_deploy_command", command);
        return settings;
    }

    private static Map<String, Object> withDrain(Map<String, Object> settings, int seconds) {
        settings.put("drain_seconds", seconds);
        return settings;
    }

    /** The application record the engine's fingerprint, activity and ownership resolve to. */
    private static int application(String name) {
        Row application = Models.get(InstanceModel.class).createEmptyRow();
        application.set(InstanceModel.NAME, name);
        application.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        application.set(InstanceModel.HOST_ID, HostModel.localHostId());
        application.set(InstanceModel.SETTINGS, settingsFor("v1"));
        Models.get(InstanceModel.class).save(application);
        return application.get(InstanceModel.ID);
    }

    /** @return how many builds the application's records hold, refused ones included */
    private static int builds(int applicationId) {
        return Models.get(BuildOperationModel.class).find()
            .where(BuildOperationModel.FOR_MODEL.eq(OWNER_MODEL))
            .where(BuildOperationModel.FOR_ID.eq(applicationId))
            .all().size();
    }

    /**
     * Declare the application's spec and converge it -- the release engine reads the
     * application row's OWN settings, so the spec is a WRITE, never a converge argument.
     */
    private static void converge(int applicationId, Map<String, Object> settings) {
        Row application = Models.get(InstanceModel.class).findById(applicationId);
        application.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
        Models.get(InstanceModel.class).save(application);
        ApplicationReleases.converge(applicationId, Map.of());
    }

    private static Map<String, Object> settingsFor(String tag) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "fake/app");
        settings.put("tag", tag);
        settings.put("container_port", 8080);
        return settings;
    }

    /** An application-owned release row in a role, authored in the application scope. */
    private static int ownedRelease(int applicationId, String name, String role, String tag) {
        int[] created = new int[1];
        inApplicationScope(applicationId, () -> {
            Row row = Models.get(InstanceModel.class).createEmptyRow();
            row.set(InstanceModel.NAME, name);
            row.set(InstanceModel.KIND, "hohenheim:release");
            row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of(
                "image", FakeDockerDaemon.digestOf("fake/app:" + tag),
                "container_port", 8080)));
            row.set(InstanceModel.RUNTIME_ROLE, role);
            Models.get(InstanceModel.class).save(row);
            created[0] = row.get(InstanceModel.ID);
        });
        return created[0];
    }

    private static void deployOwned(int applicationId, int instanceId) {
        inApplicationScope(applicationId, () -> new InstanceService().deploy(instanceId));
    }

    /** The application tier's attribution scope; owned rows are unwritable outside it. */
    private static void inApplicationScope(int applicationId, Runnable work) {
        try {
            GeneratedRows.as(new GeneratedRows.Attribution(ApplicationReleases.SOURCE,
                OWNER_MODEL, applicationId), work::run);
        } catch (RuntimeException unchecked) {
            throw unchecked;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Row operationRow(int applicationId, String status, Integer candidateId,
                                    Integer retiredId) {
        Row op = Models.get(ReleaseOperationModel.class).createEmptyRow();
        op.set(ReleaseOperationModel.KIND, ReleaseOperationModel.KIND_RELEASE);
        op.set(ReleaseOperationModel.FOR_MODEL, OWNER_MODEL);
        op.set(ReleaseOperationModel.FOR_ID, applicationId);
        op.set(ReleaseOperationModel.STATUS, status);
        op.set(ReleaseOperationModel.CANDIDATE_INSTANCE_ID, candidateId);
        op.set(ReleaseOperationModel.RETIRED_INSTANCE_ID, retiredId);
        op.set(ReleaseOperationModel.STARTED_AT, Now.instant());
        op.set(ReleaseOperationModel.STEP_LOG, "");
        Models.get(ReleaseOperationModel.class).save(op);
        return op;
    }

    private static Row servingOf(int applicationId) {
        return Models.get(InstanceModel.class).find()
            .where(InstanceModel.GENERATED_FOR_MODEL.eq(OWNER_MODEL))
            .where(InstanceModel.GENERATED_FOR_ID.eq(applicationId))
            .where(InstanceModel.RUNTIME_ROLE.eq(InstanceModel.ROLE_SERVING))
            .where(InstanceModel.DELETED_AT.isNull())
            .orderBy(InstanceModel.ID, SortOrder.DESC)
            .first();
    }

    private static Map<String, Object> settingsOf(Row instance) {
        return ApplicationReleases.storedSettings(instance);
    }

    private static Row latestOp(int applicationId) {
        return Models.get(ReleaseOperationModel.class).find()
            .where(ReleaseOperationModel.FOR_MODEL.eq(OWNER_MODEL))
            .where(ReleaseOperationModel.FOR_ID.eq(applicationId))
            .orderBy(ReleaseOperationModel.ID, SortOrder.DESC)
            .first();
    }

    private static int opCount(int applicationId) {
        return Models.get(ReleaseOperationModel.class).find()
            .where(ReleaseOperationModel.FOR_MODEL.eq(OWNER_MODEL))
            .where(ReleaseOperationModel.FOR_ID.eq(applicationId))
            .all().size();
    }

    private static Row reload(Row op) {
        return Models.get(ReleaseOperationModel.class)
            .findById(op.get(ReleaseOperationModel.ID));
    }

    /** The daemon holds {@code reference}, as the build of the runtime image it names left it. */
    private static void pull(DockerClient docker, String reference) {
        try {
            docker.ensureImage(reference, null);
        } catch (IOException unreachable) {
            throw new UncheckedIOException(unreachable);
        }
    }

    /** Bounded wait: the drain completes on a virtual thread, not inline. */
    private static void await(String what, BooleanSupplier condition) {
        Poll.until(what, Duration.ofSeconds(15), Duration.ofMillis(50), condition);
    }
}
