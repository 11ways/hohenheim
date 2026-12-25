package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.NamedVolumeSettings;
import be.elevenways.hohenheim.model.ArtifactOperationModel;
import be.elevenways.hohenheim.model.ArtifactSourceModel;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.OperationStatus;
import be.elevenways.hohenheim.model.PreviewDeploymentModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.model.StackServiceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.cms.SiteWrites;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ArtifactDeploys;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstancePurges;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.StaticSiteKind;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.instance.WorkspaceKind;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.stack.StackInstances;
import be.elevenways.hohenheim.server.task.ReconcileDockerResources;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HeldReferences;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The apps' Trash, the Instances list's own, generated by zenit-cms as the sites' is: a deleted app is listed there and
 * led to from the Apps list, restored stopped, and deleted for good with its backups kept, one by one and in bulk, in
 * the panel and by an assistant's tools, whatever kind it runs as, the Trash read flat as it fills; what a product
 * tier left there (an engine, a stack's service) is listed and deleted for good too, never restored on its own.
 *
 * AIDEV-NOTE: found on Feeny 2026-12-05: apps with deleted_at set were offered nowhere; the Apps list ignored
 * filter.archived=true, a trashed app's page was a 404 and no tool listed them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class AppTrashJourneyTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "app-trash-";

    /** A database id no record holds: the owner of an engine left in the trash after its database went. */
    private static final int GONE_DATABASE = Integer.MAX_VALUE;

    private static final String TRASH = CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES).toUrl()
        + "?filter.archived=true";
    private static final String LIVE = CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES).toUrl();
    private static final String APPS = CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.APPS).toUrl();

    private static int hostId;
    private static int dockerHostId;

    @BeforeAll
    static void setUp() {
        FakeNativeDaemons.register();
        hostId = HostFixtures.admittedIncusHost(PREFIX + "host");
        dockerHostId = HostFixtures.admittedDockerHost(PREFIX + "docker-host", 16384);
        HostFixtures.giveVolumeQuota(hostId);
        HostFixtures.giveVolumeQuota(dockerHostId);
    }

    @AfterEach
    void cleanUp() {
        HardDeletes.where(Models.get(InstanceBackupModel.class), InstanceBackupModel.REMOTE_KEY.startsWith(PREFIX));
        // What a red step leaves of an app would refuse the removal of its row, and so redden every test after it.
        for (Row left : Models.get(InstanceModel.class).find().withTrashed().noCache()
                .where(InstanceModel.NAME.startsWith(PREFIX)).all()) {
            Models.get(InstanceVolumeModel.class).find()
                .where(InstanceVolumeModel.INSTANCE_ID.eq((Integer) left.get(InstanceModel.ID))).delete();
        }
        // A generated row is removed only in the system's removal scope, as its owner removes it.
        GeneratedRows.sweeping(() -> HardDeletes.where(Models.get(InstanceModel.class),
            InstanceModel.NAME.startsWith(PREFIX)));
        HardDeletes.where(Models.get(RuntimeImageModel.class), RuntimeImageModel.NAME.startsWith(PREFIX));
        HardDeletes.where(Models.get(DatabaseModel.class), DatabaseModel.NAME.startsWith(PREFIX));
        HardDeletes.where(Models.get(StackServiceModel.class), StackServiceModel.NAME.startsWith(PREFIX));
        HardDeletes.where(Models.get(StackModel.class), StackModel.NAME.startsWith(PREFIX));
    }

    /**
     * The kinds an app runs as: its server's runtime, its settings and its folders. A game server an older Hohenheim
     * made keeps a named volume of Docker instead of a folder.
     */
    static Stream<Arguments> kinds() {
        Map<String, String> home = Map.of(WorkspaceKind.HOME_VOLUME, WorkspaceKind.HOME_PATH);
        Map<String, String> data = Map.of("data", "/data");
        return Stream.of(
            Arguments.of("workspace on Docker", WorkspaceKind.ID, HostModel.RUNTIME_DOCKER, Map.of(), home),
            Arguments.of("workspace on Incus", WorkspaceKind.ID, HostModel.RUNTIME_INCUS, Map.of(), home),
            Arguments.of("container app", DockerContainerKind.ID, HostModel.RUNTIME_DOCKER,
                Map.of("image", "alpine", "tag", "latest"), data),
            Arguments.of("game server", DockerContainerKind.ID, HostModel.RUNTIME_DOCKER,
                Map.of("image", "itzg/minecraft-server", "tag", "latest", PublishedPort.FIELD,
                    Map.of("game", "25565/tcp"), NamedVolumeSettings.KEY, data), Map.of()),
            Arguments.of("application", ApplicationKind.ID, HostModel.RUNTIME_DOCKER, FakeApps.settingsFor("v1"), data),
            Arguments.of("static site", StaticSiteKind.ID, HostModel.RUNTIME_DOCKER, Map.of(), Map.of()),
            Arguments.of("system container", SystemContainerKind.ID, HostModel.RUNTIME_INCUS,
                Map.of("image", "debian/12"), data),
            Arguments.of("virtual machine", VmKind.ID, HostModel.RUNTIME_INCUS, Map.of("image", "alpine/3.22"), data));
    }

    /**
     * An app of every kind goes for good from the trash with what it kept, whether its data went with its first delete
     * or not, and whether what it was made from is still there or not: the delete for good reads its trashed record.
     *
     * AIDEV-NOTE: found on Feeny 2026-12-24: a workspace deleted with its data was then refused "App #21 does not
     * exist (or was deleted)", as its kind made its spec from the live record alone. Its data was never the matter: the
     * trash is written as the first delete lets go of the record, so that delete still read a live one.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void anAppOfEveryKindIsDeletedForGoodWithWhatItKept(String name, Identifier kind, String runtime,
                                                        Map<String, Object> settings, Map<String, String> folders)
            throws Exception {
        InstanceKindHandler real = Objects.requireNonNull(InstanceKinds.getHandler(kind.toString()));
        boolean incus = HostModel.RUNTIME_INCUS.equals(runtime);
        FakeDockerDaemon docker = new FakeDockerDaemon();
        FakeHostVolumes storage = FakeHostVolumes.install();
        try {
            docker.install();
            docker.installContainerKind();
            docker.installWorkspaceKind();
            if (incus) {
                InstanceKinds.replace(new OnFakeIncus(real));
            }
            Integer image = real.requiresRuntimeImage() ? runtimeImage(name) : null;
            McpHttpSession admin = assistant();

            // 1. Deleted with its data: it is in the trash, and nothing it kept is left.
            Kept first = kept(name + " first", real, incus, settings, folders, image, storage, docker);
            McpHttpSession.Answer emptied = admin.call("delete", Map.of("code", first.code(), "with_data", true));
            assertThat(emptied.error()).as("step 1: deleted with its data: " + emptied.text()).isFalse();
            assertThat(trashed(first.id())).as("step 1: in the trash").isTrue();
            assertThat(first.left(docker)).as("step 1: nothing it kept is left").isEmpty();

            // 2. Then for good. Red before for a workspace on a Docker server: refused as an app that does not exist.
            McpHttpSession.Answer purged = admin.call("delete", Map.of("code", first.code(), "permanent", true));
            assertThat(purged.error()).as("step 2: THE ASSERTION, deleted for good: " + purged.text()).isFalse();
            assertThat(stored(first.id())).as("step 2: its record is gone").isNull();

            // 3. Another one keeps its data at its delete, and the runtime image it ran from is deleted since, which
            //    takes the image off its record. It goes for good all the same, and what it kept with it.
            Kept second = kept(name + " second", real, incus, settings, folders, image, storage, docker);
            McpHttpSession.Answer deleted = admin.call("delete", Map.of("code", second.code()));
            assertThat(deleted.error()).as("step 3: deleted: " + deleted.text()).isFalse();
            assertThat(second.left(docker)).as("step 3: what it kept is still there")
                .hasSize(second.folders().size() + second.volumes().size());
            if (image != null) {
                Models.get(RuntimeImageModel.class).delete(image);
                assertThat((Object) Objects.requireNonNull(stored(second.id())).get(InstanceModel.RUNTIME_IMAGE_ID))
                    .as("step 3: its record names no image any more").isNull();
            }
            McpHttpSession.Answer gone = admin.call("delete", Map.of("code", second.code(), "permanent", true));
            assertThat(gone.error()).as("step 3: THE ASSERTION, deleted for good: " + gone.text()).isFalse();
            assertThat(stored(second.id())).as("step 3: its record is gone").isNull();
            assertThat(second.left(docker)).as("step 3: THE ASSERTION, and what it kept with it").isEmpty();
        } finally {
            FakeDockerDaemon.restore();
            docker.close();
            InstanceKinds.replace(real);
            FakeHostVolumes.uninstall();
        }
    }

    /** An app and what it keeps: its folders on the fake storage and its volumes on the fake Docker daemon. */
    private record Kept(int id, String code, List<Path> folders, List<String> volumes) {

        /** @return what of it is still there */
        List<String> left(FakeDockerDaemon docker) {
            return Stream.concat(this.folders.stream().filter(Files::exists).map(Path::toString),
                this.volumes.stream().filter(docker::hasVolume)).toList();
        }
    }

    /**
     * @return an app of the kind on its runtime's server, its folders made; on Docker one that runs a container of its
     *         own keeps its named volumes and one its image declares too, as its deploys left them
     */
    private static Kept kept(String name, InstanceKindHandler kind, boolean incus, Map<String, Object> settings,
                             Map<String, String> folders, @Nullable Integer image, FakeHostVolumes storage,
                             FakeDockerDaemon docker) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, PREFIX + name.replace(' ', '-'));
        row.set(InstanceModel.KIND, kind.typeId().toString());
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
        row.set(InstanceModel.HOST_ID, incus ? hostId : dockerHostId);
        row.set(InstanceModel.RUNTIME_IMAGE_ID, image);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);

        String server = PREFIX + (incus ? "host" : "docker-host");
        folders.forEach((folder, path) -> InstanceVolumes.declare(id, folder, path, null, false));
        List<Path> made = InstanceVolumes.materializeAll(id, server, null).mounts().keySet().stream()
            .map(path -> storage.directoryOf(server, path)).toList();

        List<String> volumes = new ArrayList<>();
        if (!incus && !kind.releaseManaged()) {
            String handle = FakeDockerDaemon.handleOf(id);
            volumes.add(DockerInstanceRuntime.keptImageVolumeName(handle, "/cache"));
            NamedVolumeSettings.of(settings).keySet().forEach(volume -> volumes.add(handle + "-vol-" + volume));
            volumes.forEach(volume -> docker.seedVolume(volume, OwnerLabels.of(InstanceModel.MODEL_ID, id)));
        }
        return new Kept(id, McpCalls.code(InstanceModel.MODEL_ID, id, TenantConduits.operator()), made, volumes);
    }

    /** @return a runtime image a workspace runs from on either runtime */
    private static int runtimeImage(String name) {
        Row image = Models.get(RuntimeImageModel.class).createEmptyRow();
        image.set(RuntimeImageModel.NAME, PREFIX + name.replace(' ', '-'));
        image.set(RuntimeImageModel.DOCKER_IMAGE, "hohenheim/app-trash:1");
        image.set(RuntimeImageModel.INCUS_IMAGE, "hohenheim/app-trash");
        image.set(RuntimeImageModel.BUILD_CONTEXT, "images/app-trash");
        image.set(RuntimeImageModel.ENABLED, true);
        Models.get(RuntimeImageModel.class).save(image);
        return image.get(RuntimeImageModel.ID);
    }

    /** A kind of the Incus runtime as it is, its guests on an Incus of memory. */
    private static final class OnFakeIncus extends ForwardingKindHandler {

        private final IncusInstanceRuntime guests;

        OnFakeIncus(@NonNull InstanceKindHandler real) {
            super(real);
            this.guests = new IncusInstanceRuntime(new IncusClient(new FakeIncusTransport()), Egress.OPEN,
                VmKind.ID.equals(real.typeId()) ? IncusWorkloadType.VIRTUAL_MACHINE : IncusWorkloadType.CONTAINER);
        }

        @Override
        public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
            return this.guests;
        }
    }

    /** @return an administrator's assistant, as its key opens a session */
    private McpHttpSession assistant() {
        return McpCalls.presetSession(
            Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
            URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
    }

    /** The one reference an app's delete for good leaves to another: a computer's own delete takes its record. */
    private static final Set<String> OF_A_COMPUTER = Set.of("sandboxes.computer_id");

    /**
     * An app that got uploaded programs and the address they were sent through are deleted for good: the address takes
     * its own receipts and nothing the app serves by, the app everything that names it, its programs' files last.
     */
    @Test
    void anAppThatGotUploadedProgramsIsDeletedForGoodWithThemJourney() throws Exception {
        int ash = app("ash");
        int address = address("ash-address");
        int other = address("ash-other");
        int receipt = receipt(ash, address);
        int kept = receipt(ash, other);
        Row source = Models.get(ArtifactSourceModel.class).createEmptyRow();
        source.set(ArtifactSourceModel.APPLICATION_ID, ash);
        source.set(ArtifactSourceModel.ARTIFACT_SHA256, "a".repeat(64));
        Models.get(ArtifactSourceModel.class).save(source);
        Path program = Files.writeString(Files.createDirectories(ArtifactDeploys.directoryFor(ash).toPath()
            .resolve("sha256").resolve("a".repeat(64))).resolve("app.jar"), "the accepted program");

        // 1. The address goes for good with its own receipts. The app keeps the program it serves by, its file, and
        //    the receipt of another address.
        adminPostForm("/admin/sites/" + address + "/delete", confirmed(""));
        adminPostForm(CmsRoutes.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.SITES, SiteWrites.PURGE.id()).toUrl() + "?ids="
            + address, confirmed(""));
        assertThat(List.of(StoredRows.byId(Models.get(SiteModel.class), address) == null, receipts(ash),
                Models.get(ArtifactSourceModel.class).findById(ash) != null, Files.exists(program)))
            .as("step 1: THE ASSERTION, the address is gone, what the app serves by is not")
            .isEqualTo(List.of(true, List.of(kept), true, true));
        assertThat(receipt).as("step 1 anchor: it had a receipt of its own").isNotEqualTo(kept);

        // 2. The app goes for good with everything that names it, a preview left in the trash too: every reference the
        //    schema holds an app by is asked for, and its programs' files go once its rows did.
        new InstanceService().destroy(ash);
        previewOf(ash);
        assertThat(HeldReferences.forgottenBy(Models.get(InstanceModel.class).getTableName(), ash,
                () -> adminPostForm(invoke(InstancePurges.PURGE, ash), confirmed(""))))
            .as("step 2: THE ASSERTION, no reference to an app is forgotten").isSubsetOf(OF_A_COMPUTER);
        assertThat(List.of(stored(ash) == null, receipts(ash), Files.exists(ArtifactDeploys.directoryFor(ash)
                .toPath())))
            .as("step 2: THE ASSERTION, the app, its receipts and its programs are gone")
            .isEqualTo(List.of(true, List.of(), false));
        HardDeletes.where(Models.get(SiteModel.class), SiteModel.ID.eq(other));
    }

    /** @return an address of its own, which serves no app */
    private static int address(String name) {
        Row site = Models.get(SiteModel.class).createEmptyRow();
        site.set(SiteModel.NAME, PREFIX + name);
        site.set(SiteModel.SLUG, PREFIX + name);
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:address");
        site.set(SiteModel.SETTINGS, Map.of("forward_host", "127.0.0.1", "forward_port", 9090));
        site.set(SiteModel.ENABLED, false);
        Models.get(SiteModel.class).save(site);
        return site.get(SiteModel.ID);
    }

    /** @return the receipt of a program uploaded to the app through the address */
    private static int receipt(int appId, int siteId) {
        Row receipt = Models.get(ArtifactOperationModel.class).createEmptyRow();
        receipt.set(ArtifactOperationModel.APPLICATION_ID, appId);
        receipt.set(ArtifactOperationModel.SITE_ID, siteId);
        receipt.set(ArtifactOperationModel.ARTIFACT_SHA256, "a".repeat(64));
        receipt.set(ArtifactOperationModel.STATUS, ArtifactOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));
        Models.get(ArtifactOperationModel.class).save(receipt);
        return receipt.get(ArtifactOperationModel.ID);
    }

    private static List<Integer> receipts(int appId) {
        return Models.get(ArtifactOperationModel.class).find().where(ArtifactOperationModel.APPLICATION_ID.eq(appId))
            .all().stream().map(row -> row.get(ArtifactOperationModel.ID)).toList();
    }

    /**
     * An app deleted for good takes what its deploys made with it: its releases and its preview's, each a row of its
     * own in the trash with a copy of its variables, and what its deploys and builds said. What such a delete left
     * before is taken by the next Docker reconcile, and nothing of an app that is still there.
     *
     * AIDEV-NOTE: found on nightstrom 2026-12-24: six such releases of two deleted apps stood in the trash, while each
     * delete had answered that its record and its variables were gone.
     */
    @Test
    void anAppDeletedForGoodTakesItsReleasesWithIt() throws Exception {
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        try (FakeApps apps = FakeApps.install((SqlDatasource) Datasources.getDefault())) {
            // 1. An app deployed three times with a variable, built once and with a preview is deleted: what its
            //    deploys made is in the trash with it. Another app, deployed as often, stays.
            int gone = FakeApps.application(PREFIX + "deployed", "v1");
            new InstanceVariables().setValue(gone, null, "API_TOKEN", InstanceVariableModel.KIND_SECRET,
                "deployed-secret");
            int stays = FakeApps.application(PREFIX + "stays", "v1");
            for (int app : List.of(gone, stays)) {
                for (String version : List.of("v1", "v2", "v3")) {
                    FakeApps.setSettings(app, version);
                    new InstanceService().deploy(app);
                    assertThat(ReleaseEngine.awaitDrainsIdle(Duration.ofSeconds(20)))
                        .as("step 1: the release before it let go").isTrue();
                }
                buildOf(InstanceModel.MODEL_ID, app);
            }
            int preview = previewOf(gone);
            int previewed = generatedFor("preview", PreviewDeploymentModel.MODEL_ID, preview, "deployed-preview");
            OwnedInstances.inScopeUnchecked("preview", PreviewDeploymentModel.MODEL_ID, preview,
                () -> new InstanceService().destroy(previewed));
            buildOf(PreviewDeploymentModel.MODEL_ID, preview);
            new InstanceService().destroy(gone);
            List<Integer> releases = releasesOf(gone);
            assertThat(releases).as("step 1: its releases are in the trash").hasSizeGreaterThanOrEqualTo(2)
                .allMatch(AppTrashJourneyTest::trashed);
            List<Integer> kept = releasesOf(stays);
            assertThat(kept).as("step 1 anchor: the other app has one in the trash too")
                .anyMatch(AppTrashJourneyTest::trashed);
            List<Long> keptSaid = said(InstanceModel.MODEL_ID, stays);

            // 2. Deleted for good: nothing it was deployed as is left, and the other app keeps all of its own. Red
            //    before: every release stayed in the trash, and every deploy and build with them.
            adminPostForm(invoke(InstancePurges.PURGE, gone), confirmed(""));
            assertThat(stored(gone)).as("step 2 anchor: it is gone").isNull();
            assertThat(List.of(releasesOf(gone), stored(previewed) == null, said(InstanceModel.MODEL_ID, gone),
                    said(PreviewDeploymentModel.MODEL_ID, preview)))
                .as("step 2: THE ASSERTION, its releases, its preview's and what they said are gone")
                .isEqualTo(List.of(List.of(), true, List.of(0L, 0L), List.of(0L, 0L)));
            assertThat(Models.get(InstanceVariableModel.class).find().where(InstanceVariableModel.INSTANCE_ID.in(
                    Stream.concat(Stream.of(gone), releases.stream()).toList())).count())
                .as("step 2: no copy of its variables is left").isZero();
            assertThat(List.of(releasesOf(stays), said(InstanceModel.MODEL_ID, stays)))
                .as("step 2: the other app keeps its own").isEqualTo(List.of(kept, keptSaid));

            // 3. What a delete for good left before it took them: the next Docker reconcile takes it, and nothing of
            //    the app that is there, nor an engine of a database that is gone, which is no app's.
            int left = generatedFor(ApplicationReleases.SOURCE, InstanceModel.MODEL_ID, GONE_APP, "left-release");
            ApplicationReleases.inScopeUnchecked(GONE_APP, () -> new InstanceService().destroy(left));
            buildOf(InstanceModel.MODEL_ID, GONE_APP);
            int engine = generated(GONE_DATABASE, "left-engine");
            OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, GONE_DATABASE,
                () -> new InstanceService().destroy(engine));
            ReconcileDockerResources reconcile = new ReconcileDockerResources();
            reconcile.executor(new DefaultTaskContext(reconcile));
            assertThat(List.of(stored(left) == null, said(InstanceModel.MODEL_ID, GONE_APP)))
                .as("step 3: THE ASSERTION, the release and the build of an app that is gone are gone")
                .isEqualTo(List.of(true, List.of(0L, 0L)));
            assertThat(List.of(releasesOf(stays), said(InstanceModel.MODEL_ID, stays), trashed(engine)))
                .as("step 3: nothing else went").isEqualTo(List.of(kept, keptSaid, true));
            new InstanceService().destroy(stays);
            adminPostForm(invoke(InstancePurges.PURGE, stays), confirmed(""));
        } finally {
            local.restore();
        }
    }

    /** An app id no record holds: the owner of a release a delete for good left. */
    private static final int GONE_APP = Integer.MAX_VALUE;

    /** @return the ids of every release the app's deploys made, in the trash or not */
    private static List<Integer> releasesOf(int appId) {
        return Models.get(InstanceModel.class).find().withTrashed().noCache()
            .where(InstanceModel.GENERATED_FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
            .where(InstanceModel.GENERATED_FOR_ID.eq(appId)).orderBy(InstanceModel.ID, SortOrder.ASC).all().stream()
            .map(row -> (Integer) row.get(InstanceModel.ID)).toList();
    }

    /** @return how many deploys and how many builds of the owner are kept */
    private static List<Long> said(Identifier ownerModel, int ownerId) {
        return List.of(Models.get(ReleaseOperationModel.class).find()
                .where(ReleaseOperationModel.FOR_MODEL.eq(ownerModel.toString()))
                .where(ReleaseOperationModel.FOR_ID.eq(ownerId)).count(),
            Models.get(BuildOperationModel.class).find()
                .where(BuildOperationModel.FOR_MODEL.eq(ownerModel.toString()))
                .where(BuildOperationModel.FOR_ID.eq(ownerId)).count());
    }

    /** A finished build of the owner. */
    private static void buildOf(Identifier ownerModel, int ownerId) {
        Row build = Models.get(BuildOperationModel.class).createEmptyRow();
        build.set(BuildOperationModel.FOR_MODEL, ownerModel.toString());
        build.set(BuildOperationModel.FOR_ID, ownerId);
        build.set(BuildOperationModel.STATUS, BuildOperationModel.LIFECYCLE.stored(OperationStatus.SUCCEEDED));
        Models.get(BuildOperationModel.class).save(build);
    }

    /** @return a preview of the app in the trash, as its reclaim leaves it */
    private static int previewOf(int appId) {
        Row preview = Models.get(PreviewDeploymentModel.class).createEmptyRow();
        preview.set(PreviewDeploymentModel.APPLICATION_ID, appId);
        preview.set(PreviewDeploymentModel.GIT_REF, "old/branch");
        preview.set(PreviewDeploymentModel.HOSTNAME, PREFIX + appId + ".preview.test");
        preview.set(PreviewDeploymentModel.STATUS, PreviewDeploymentModel.STATUS_DESTROYED);
        Models.get(PreviewDeploymentModel.class).save(preview);
        PreviewDeploymentModel.SOFT_DELETE.trash(preview);
        return preview.get(PreviewDeploymentModel.ID);
    }

    @Test
    void aDeletedAppIsListedInTheTrashRestoredAndDeletedForGood() throws Exception {
        int oak = app("oak");
        int pine = app("pine");
        int elm = app("elm");

        // 1. Deleted, the app's record goes to the Trash, which lists it; the live list does not and links its Trash,
        //    and the Apps list leads there. Red before: the instances list read no archived lane at all.
        new InstanceService().destroy(oak);
        assertThat((Object) stored(oak).get(InstanceModel.DELETED_AT)).as("step 1: the delete trashed it").isNotNull();
        assertThat(adminGet(TRASH).body()).as("step 1: THE ASSERTION, the Trash lists it").contains(rowOf(oak));
        assertThat(adminGet(LIVE).body()).as("step 1: the live list does not").doesNotContain(rowOf(oak))
            .as("step 1: and links the Trash").contains("filter.archived=true");
        assertThat(adminGet(APPS).body()).as("step 1: the Apps list leads to that Trash")
            .contains(HohenheimSlugs.INSTANCES + "?filter.archived=true");

        // 1b. The page of an app in the Trash opens every tab it links, its Metrics too: what was kept of it. Nothing
        //     of it moves before it is restored, so it links no Move. Red before: Metrics was linked and answered 404,
        //     its read asking the live apps alone, and Move answered 422.
        Row cedar = Models.get(InstanceModel.class).createEmptyRow();
        cedar.set(InstanceModel.NAME, PREFIX + "cedar");
        cedar.set(InstanceModel.KIND, "hohenheim:docker_container");
        cedar.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "tag", "latest"));
        cedar.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
        cedar.set(InstanceModel.HOST_ID, HostModel.localHostId());
        Models.get(InstanceModel.class).save(cedar);
        InstanceModel.SOFT_DELETE.trash(cedar);
        String record = "/admin/" + HohenheimSlugs.INSTANCES + "/" + cedar.get(InstanceModel.ID) + "/page/";
        HttpResponse<String> trashedPage = adminGet(record + RecordOverview.SLUG);
        assertThat(trashedPage.statusCode()).as("step 1b: the page of an app in the Trash").isEqualTo(200);
        Set<String> tabs = new TreeSet<>();
        Matcher links = Pattern.compile(Pattern.quote(record) + "([a-z0-9_-]+)").matcher(trashedPage.body());
        while (links.find()) {
            tabs.add(links.group(1));
        }
        assertThat(tabs).as("step 1b: Metrics is among its tabs, Move is not").contains(HohenheimSlugs.Tab.STATS)
            .doesNotContain(HohenheimSlugs.Tab.MIGRATE);
        Map<String, Integer> closed = new TreeMap<>();
        for (String tab : tabs) {
            int status = adminGet(record + tab).statusCode();
            if (status != 200) {
                closed.put(tab, status);
            }
        }
        assertThat(closed).as("step 1b: THE ASSERTION, every tab it links opens").isEmpty();

        // 2. Restored, it is live again and stopped: what its delete took (its container) is not made again.
        adminPostForm(invoke(InstancePurges.RESTORE, oak), "");
        Row back = stored(oak);
        assertThat(List.of(String.valueOf((Object) back.get(InstanceModel.DELETED_AT)),
                String.valueOf((Object) back.get(InstanceModel.STATUS))))
            .as("step 2: THE ASSERTION, out of the Trash, stopped")
            .containsExactly("null", InstanceModel.STATUS_STOPPED);
        assertThat(adminGet(LIVE).body()).as("step 2: listed live again").contains(rowOf(oak));

        // 3. Deleted again with a backup of it kept, then deleted for good: its row goes, its backup stays naming no
        //    app
        //    (Jelle 2026-12-03, "backups should stay").
        new InstanceService().destroy(oak);
        int backup = backupOf(oak);
        adminPostForm(invoke(InstancePurges.PURGE, oak), confirmed(""));
        assertThat(StoredRows.byId(Models.get(InstanceModel.class), oak)).as("step 3: its row is gone").isNull();
        Row kept = Models.get(InstanceBackupModel.class).findById(backup);
        assertThat(kept).as("step 3: its backup stays").isNotNull();
        assertThat((Object) kept.get(InstanceBackupModel.INSTANCE_ID)).as("step 3: naming no app any more").isNull();

        // 4. In bulk: two deleted apps come back together, then go for good together.
        new InstanceService().destroy(pine);
        new InstanceService().destroy(elm);
        adminPostForm(invoke(InstancePurges.RESTORE_MANY), selection(pine, elm));
        assertThat(List.of(String.valueOf((Object) stored(pine).get(InstanceModel.DELETED_AT)),
                String.valueOf((Object) stored(elm).get(InstanceModel.DELETED_AT))))
            .as("step 4: both live again").containsExactly("null", "null");
        new InstanceService().destroy(pine);
        new InstanceService().destroy(elm);
        adminPostForm(invoke(InstancePurges.PURGE_MANY), confirmed(selection(pine, elm)));
        assertThat(Arrays.asList(stored(pine), stored(elm))).as("step 4: both gone for good").containsOnlyNulls();

        // 5. The Trash reads flat as it fills: one app in it or four, one set of statements.
        int birch = app("birch");
        // Its code, read while it is live: an assistant learns it from a list or a read before the delete.
        String code = McpCalls.code(InstanceModel.MODEL_ID, birch, TenantConduits.operator());
        new InstanceService().destroy(birch);
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        fetch(TRASH);
        DatasourceProbe.Statements few = probe.statementsOf(() -> fetch(TRASH));
        for (String name : List.of("ash", "yew", "fir")) {
            new InstanceService().destroy(app(name));
        }
        fetch(TRASH);
        few.requireFlat(probe.statementsOf(() -> fetch(TRASH)), "step 5: THE ASSERTION, flat as the Trash fills");

        // 6. By tool, as in the panel: the archived lane of list kind=app holds it and the live one does not,
        //    app_restore brings it back, and delete permanent takes it from the Trash for good.
        McpHttpSession admin = assistant();
        McpHttpSession.Answer trashed = admin.call("list", Map.of("kind", "app", "show", "archived",
            "search", PREFIX + "birch"));
        assertThat(trashed.text()).as("step 6: THE ASSERTION, the archived lane lists it: " + trashed.text())
            .containsPattern("\\b" + code + "\\b");
        assertThat(admin.call("list", Map.of("kind", "app", "search", PREFIX + "birch")).text())
            .as("step 6: the live lane does not").doesNotContainPattern("\\b" + code + "\\b");
        McpHttpSession.Answer restored = admin.call("app_restore", Map.of("code", code));
        assertThat(restored.error()).as("step 6: restored: " + restored.text()).isFalse();
        assertThat(restored.text()).as("step 6: saying what stayed behind").contains("is back from the trash, stopped");
        assertThat((Object) stored(birch).get(InstanceModel.DELETED_AT)).as("step 6: live again").isNull();
        assertThat(admin.call("delete", Map.of("code", code)).error()).as("step 6: deleted again").isFalse();
        McpHttpSession.Answer purged = admin.call("delete", Map.of("code", code, "permanent", true));
        assertThat(purged.error()).as("step 6: deleted for good: " + purged.text()).isFalse();
        assertThat(stored(birch)).as("step 6: gone, the Trash too").isNull();

        // 7. What a product tier left in the trash is listed and deleted for good too: an engine whose database is
        //    gone, as on Feeny (instances 3 and 26 to 28). It comes back with its owner or not at all, so it is never
        //    restored on its own; the engine a database in the trash keeps is that database's to delete for good.
        //    Red before: the tool's archived lane listed neither and the purge took a person's apps only.
        int left = generated(GONE_DATABASE, "gen-left");
        OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, GONE_DATABASE,
            () -> new InstanceService().destroy(left));
        int keptEngine = keptEngine("one");
        assertThat(List.of(trashed(left), trashed(keptEngine))).as("step 7: both in the trash")
            .containsExactly(true, true);
        assertThat(adminGet(TRASH).body()).as("step 7: the panel's Trash lists both").contains(rowOf(left))
            .contains(rowOf(keptEngine));
        String leftCode = McpCalls.code(InstanceModel.MODEL_ID, left, TenantConduits.operator());
        String keptCode = McpCalls.code(InstanceModel.MODEL_ID, keptEngine, TenantConduits.operator());
        McpHttpSession.Answer listed = admin.call("list", Map.of("kind", "app", "show", "archived",
            "search", PREFIX + "gen-"));
        assertThat(listed.text()).as("step 7: THE ASSERTION, the tool's archived lane lists both: " + listed.text())
            .containsPattern("\\b" + leftCode + "\\b").containsPattern("\\b" + keptCode + "\\b");
        McpHttpSession.Answer leftBack = admin.call("app_restore", Map.of("code", leftCode));
        assertThat(leftBack.error()).as("step 7: not restored on its own: " + leftBack.text()).isTrue();
        McpHttpSession.Answer keptPurge = admin.call("delete", Map.of("code", keptCode, "permanent", true));
        assertThat(keptPurge.error()).as("step 7: the kept engine is its database's to delete: " + keptPurge.text())
            .isTrue();
        assertThat(trashed(keptEngine)).as("step 7: and stays in the trash").isTrue();
        McpHttpSession.Answer leftPurge = admin.call("delete", Map.of("code", leftCode, "permanent", true));
        assertThat(leftPurge.error()).as("step 7: the left engine goes for good: " + leftPurge.text()).isFalse();
        assertThat(stored(left)).as("step 7: gone").isNull();

        // 8. An engine in the trash whose dedicated database is live (the engine a move or a copy destroyed) is that
        //    database's still: never deleted for good under it. Red before: only a database in the trash kept its
        //    engine, so this one was purged while its owner named it.
        int database = database("live");
        int ownedEngine = generated(database, "gen-owned");
        OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, database,
            () -> new InstanceService().destroy(ownedEngine));
        assertThat(trashed(ownedEngine)).as("step 8: in the trash").isTrue();
        String ownedCode = McpCalls.code(InstanceModel.MODEL_ID, ownedEngine, TenantConduits.operator());
        McpHttpSession.Answer ownedPurge = admin.call("delete", Map.of("code", ownedCode, "permanent", true));
        assertThat(ownedPurge.error()).as("step 8: THE ASSERTION, refused while its database lives: "
            + ownedPurge.text()).isTrue();
        assertThat(trashed(ownedEngine)).as("step 8: and stays in the trash").isTrue();

        // 9. (Feeny 27 and 28) Once the live owner holds another live row of its own, the trashed one is a leftover:
        //    deleted for good, its owner and the live row untouched. Red before: refused while the owner existed.
        int replacement = generated(database, "gen-owned-new");
        McpHttpSession.Answer leftoverPurge = admin.call("delete", Map.of("code", ownedCode, "permanent", true));
        assertThat(leftoverPurge.error()).as("step 9: THE ASSERTION, the leftover goes for good: "
            + leftoverPurge.text()).isFalse();
        assertThat(stored(ownedEngine)).as("step 9: gone").isNull();
        assertThat(trashed(replacement)).as("step 9: the live row stays live").isFalse();

        // 10. (Feeny 26) A live stack service, disabled, whose only row is in the trash: a stack service's rows hold
        //     none of its data (its volumes are its stack's), so the row goes for good and the service stays.
        int service = stackService("svc");
        int serviceRow = generatedFor(StackInstances.SOURCE, StackServiceModel.MODEL_ID, service, "gen-svc");
        OwnedInstances.inScopeUnchecked(StackInstances.SOURCE, StackServiceModel.MODEL_ID, service,
            () -> new InstanceService().destroy(serviceRow));
        assertThat(trashed(serviceRow)).as("step 10: in the trash").isTrue();
        String serviceCode = McpCalls.code(InstanceModel.MODEL_ID, serviceRow, TenantConduits.operator());
        McpHttpSession.Answer servicePurge = admin.call("delete", Map.of("code", serviceCode, "permanent", true));
        assertThat(servicePurge.error()).as("step 10: THE ASSERTION, deleted for good: " + servicePurge.text())
            .isFalse();
        assertThat(stored(serviceRow)).as("step 10: gone").isNull();
        assertThat(StoredRows.byId(Models.get(StackServiceModel.class), service)).as("step 10: the service stays")
            .isNotNull();
    }

    // -- fixtures ---------------------------------------------------------------

    /** An app on the fake host, made by a person (no generated owner). */
    private static int app(String name) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, PREFIX + name);
        row.set(InstanceModel.KIND, FakeNativeDaemons.nativeKind().toString());
        row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image"));
        row.set(InstanceModel.HOST_ID, hostId);
        row.set(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_NONE);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** @return a row the database tier made for the database named, which need not exist, on the fake host */
    private static int generated(int databaseId, String name) {
        return generatedFor(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, databaseId, name);
    }

    /** @return a row {@code source} made for the owner named, which need not exist, on the fake host */
    private static int generatedFor(String source, Identifier ownerModel, int ownerId, String name) {
        int[] made = new int[1];
        OwnedInstances.inScopeUnchecked(source, ownerModel, ownerId, () -> made[0] = app(name));
        return made[0];
    }

    /** @return a live stack service, switched off, of a stack of its own */
    private static int stackService(String name) {
        Row stack = Models.get(StackModel.class).createEmptyRow();
        stack.set(StackModel.NAME, PREFIX + "stack-" + name);
        Models.get(StackModel.class).save(stack);
        Row service = Models.get(StackServiceModel.class).createEmptyRow();
        service.set(StackServiceModel.STACK_ID, stack.get(StackModel.ID));
        service.set(StackServiceModel.NAME, PREFIX + name);
        service.set(StackServiceModel.IMAGE, "alpine:latest");
        service.set(StackServiceModel.ENABLED, false);
        Models.get(StackServiceModel.class).save(service);
        return service.get(StackServiceModel.ID);
    }

    /**
     * A dedicated database put in the trash, which takes its engine's row with it (DatabaseInstances): the engine it
     * keeps there.
     */
    private static int keptEngine(String name) {
        int databaseId = database(name);
        Row database = Objects.requireNonNull(StoredRows.byId(Models.get(DatabaseModel.class), databaseId));
        int engine = generated(databaseId, "gen-kept-" + name);
        DatabaseModel.SOFT_DELETE.trash(database);
        assertThat(DatabaseInstances.isKept(engine)).as("the trashed database keeps its engine " + name).isTrue();
        return engine;
    }

    /** @return a live dedicated database on the fake host */
    private static int database(String name) {
        Row database = Models.get(DatabaseModel.class).createEmptyRow();
        database.set(DatabaseModel.NAME, PREFIX + "db-" + name);
        database.set(DatabaseModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
        database.set(DatabaseModel.DB_NAME, "trashdb");
        database.set(DatabaseModel.DB_USER, "trashuser");
        database.set(DatabaseModel.DB_PASSWORD, "trash-secret-pw");
        database.set(DatabaseModel.HOST_ID, hostId);
        database.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_DEDICATED);
        database.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        Models.get(DatabaseModel.class).save(database);
        return database.get(DatabaseModel.ID);
    }

    private static boolean trashed(int appId) {
        return InstanceModel.SOFT_DELETE.isTrashed(Objects.requireNonNull(stored(appId)));
    }

    /** @return a complete backup row of the app */
    private static int backupOf(int appId) {
        Row row = Models.get(InstanceBackupModel.class).createEmptyRow();
        row.set(InstanceBackupModel.INSTANCE_ID, appId);
        row.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
        row.set(InstanceBackupModel.REMOTE_KEY, PREFIX + appId + ".tar.age");
        Models.get(InstanceBackupModel.class).save(row);
        return row.get(InstanceBackupModel.ID);
    }

    /** @return the app's row, trashed or not; null once deleted for good */
    private static Row stored(int appId) {
        return StoredRows.byId(Models.get(InstanceModel.class), appId);
    }

    /** A list row's own marker, which nothing but the row of that app renders. */
    private static String rowOf(int appId) {
        return "data-row-key=\"" + appId + "\"";
    }

    /** @return the Trash verb's invoke route, on the one app named, or on the posted selection */
    private static String invoke(Operation<?, ?, ?> verb, int... appIds) {
        String url = CmsRoutes.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, verb.id()).toUrl();
        return appIds.length == 0 ? url : url + "?ids=" + appIds[0];
    }

    /** A bulk verb's selection, as the list's checkboxes post it. */
    private static String selection(int... appIds) {
        return Arrays.stream(appIds).mapToObj(id -> PanelAction.SELECTION_FIELD + "=" + id)
            .collect(Collectors.joining("&"));
    }

    private void fetch(String path) {
        try {
            assertThat(adminGet(path).statusCode()).as(path).isEqualTo(200);
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }
}
