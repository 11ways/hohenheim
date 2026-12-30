package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.sftp.server.SftpSessionInfo;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.files.InstanceSftpRealm;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.runtime.WorkloadNetworks;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.hohenheim.server.security.NftService;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.docker.ContainerFolderRemoval;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.RunWaits;
import be.elevenways.hohenheim.test.SftpTestClient;
import be.elevenways.hohenheim.test.SftpTestClient.Connection;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.AccountabilityOrigin;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.server.http.RateLimitMiddleware;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import be.elevenways.zenit.server.security.SecurityEvent;
import be.elevenways.zenit.server.security.SecurityEventSink;
import be.elevenways.zenit.server.security.SecurityEvents;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.client.SftpVersionSelector;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFileOperations;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.zenit.auth.server.SshKeys;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.Objects;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static be.elevenways.hohenheim.test.SftpTestClient.names;
import static be.elevenways.hohenheim.test.SftpTestClient.readBytes;
import static be.elevenways.hohenheim.test.SftpTestClient.readText;
import static be.elevenways.hohenheim.test.SftpTestClient.refusal;
import static be.elevenways.hohenheim.test.SftpTestClient.writeBytes;

/**
 * Hohenheim's SFTP lane end to end: MINA's own SFTP client against the server the boot stage starts, over a real
 * Docker instance with a volume, signed in with SFTP passwords minted exactly as the Files tab's card mints them.
 *
 * Every step asserts against the CONTAINER (an in-container read is the oracle), never against what the client was
 * told, and every refusal is followed by proof that nothing landed.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
@Tag("slow") // live lane: needs a real daemon and image; runs via `zenit-dev test --all` or a class filter
class SftpJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final Path SOCKET = Path.of(DockerClient.DEFAULT_SOCKET);
    private static final String LOOPBACK = "127.0.0.1";
    /** An address of nobody here: this host's own is never scored. */
    private static final String STRANGER = "203.0.113.77";

    /** The browser lane's cap during this class: the upload below is larger, to prove SFTP spools past it. */
    private static final int BROWSER_MAX_FILE_KB = 64;

    private static SqlDatasource datasource;
    private static PrivateNetns netns;
    private static Path work;
    private static MessageResolver resolverBefore;
    private static final List<Runnable> restorers = new ArrayList<>();
    private static String dataPathBefore;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        netns = PrivateNetns.installEnforcing();
        work = Files.createTempDirectory("hohenheim-sftp");
        // A booted host words refusals through its shipped catalogs; this class reads those words back.
        resolverBefore = Zenit.getMessageResolver();
        Zenit.setMessageResolver(ShippedCatalogs.shared());
        remember(HohenheimSettings.Files.MAX_FILE_KB);
        remember(HohenheimSettings.Sftp.ENABLED);
        remember(HohenheimSettings.Sftp.PORT);
        remember(HohenheimSettings.Sftp.BIND_ADDRESS);
        dataPathBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Files.MAX_FILE_KB, BROWSER_MAX_FILE_KB);
        RateLimitMiddleware.limiter().clear();
    }

    @AfterAll
    static void tearDown() throws IOException {
        HohenheimSftp.stop();
        restorers.forEach(Runnable::run);
        Zenit.setMessageResolver(resolverBefore);
        RateLimitMiddleware.limiter().clear();
        PrivateNetns.uninstall(netns);
        netns = null;
        try (var walk = Files.walk(work)) {
            for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    /**
     * One journey: the boot stage starts the server; a wrong password is refused and scored; a read grant lists and
     * reads but cannot write; a write grant uploads past the browser's cap, downloads, renames, deletes and changes a
     * mode, each recorded with origin sftp; no path leaves the volume; a revoked grant refuses the very next request;
     * the SFTP port joins the SSH ban rule; and a server that cannot bind finds the operator.
     */
    @Test
    void anSftpClientReachesExactlyWhatTheFilesTabReaches() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET), "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, TestImages.ALPINE);
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: the instance tier refuses to deploy unprotected");

        AtomicReference<String> handleRef = new AtomicReference<>();
        AtomicReference<Integer> idRef = new AtomicReference<>();
        List<SecurityEvent> events = new CopyOnWriteArrayList<>();
        SecurityEventSink sink = events::add;
        SecurityEvents.addSink(sink);
        SftpTestClient client = SftpTestClient.start();
        try {
            Db.run(datasource, () -> {
                try {
                    journey(docker, client, events, handleRef, idRef);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        } finally {
            client.close();
            SecurityEvents.removeSink(sink);
            HohenheimSftp.stop();
            cleanup(docker, handleRef.get(), idRef.get());
        }
    }

    /** The uid the game-like image runs as, as Pterodactyl's images run as their own {@code container} user. */
    private static final int GAME_UID = 1001;

    /**
     * Bringing an existing server in: an app made from a template is never started; its manager signs in with his SSH
     * key as {@code <email>.AP<code>}, finds its empty volume, and puts a tree of many small files and one large one
     * into it; another person's key is refused; then the app starts, runs on what was put there, and every file and
     * directory is the container user's, never the controller's or root's.
     */
    @Test
    void anAppsManagerImportsATreeIntoAnAppNeverStartedAndItRunsOnIt() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET), "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, TestImages.ALPINE);
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: the instance tier refuses to deploy unprotected");

        String image = "hohenheim-test-game-" + System.nanoTime();
        // It runs only on a readable server.jar, so a start on files it cannot read stops at once.
        TestImages.loadNonRootShell(docker, image + ":latest", GAME_UID, "/data",
            "test -r /data/server.jar && exec sleep 600");
        AtomicReference<String> handleRef = new AtomicReference<>();
        AtomicReference<Integer> idRef = new AtomicReference<>();
        SftpTestClient client = SftpTestClient.start();
        try {
            Db.run(datasource, () -> {
                try {
                    LiveLane.requireLocalVolumeRoot();
                    importJourney(docker, client, image, handleRef, idRef);
                } catch (IOException | GeneralSecurityException e) {
                    throw new RuntimeException(e);
                }
            });
        } finally {
            client.close();
            HohenheimSftp.stop();
            String handle = handleRef.get();
            if (handle != null) {
                try {
                    docker.removeContainer(handle + "-files", true);
                } catch (IOException ignored) {
                    // the destroy removed it
                }
            }
            cleanup(docker, handle, idRef.get());
            docker.removeImage(image + ":latest", true);
        }
    }

    /**
     * The rehearsal's first deploy (REAL-SERVER-FINDINGS C, 2026-11-28 on Daystrom: instance 28 crashed with exit 1 on
     * its fresh volume, ran once its files were copied and given to uid 1001): a game image that writes its volume as
     * it starts, deployed at once on a fresh empty volume, finds that volume's root its own, so it runs.
     */
    @Test
    void aGameAppDeployedFirstOnAFreshVolumeWritesItAsItsOwnUser() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET), "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, TestImages.ALPINE);
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: the instance tier refuses to deploy unprotected");

        String image = "hohenheim-test-writer-" + System.nanoTime();
        // It stops at once unless it may write its volume's root, as a game server writing its world does.
        TestImages.loadNonRootShell(docker, image + ":latest", GAME_UID, "/data",
            "touch /data/started && exec sleep 600");
        AtomicReference<String> handleRef = new AtomicReference<>();
        AtomicReference<Integer> idRef = new AtomicReference<>();
        try {
            Db.run(datasource, () -> {
                LiveLane.requireLocalVolumeRoot();
                int id = TestWorkloads.fromApprovedTemplate(image, "fresh-writer");
                String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
                handleRef.set(handle);
                idRef.set(id);

                try {
                    // 1. The first deploy, nothing put in the volume before it: the app runs.
                    new InstanceService().deploy(id);
                    assertThat(docker.inspectContainer(handle).get("State")).as("step 1: it runs on its fresh volume")
                        .satisfies(state -> assertThat(((Map<?, ?>) state).get("Running")).isEqualTo(true));

                    // 2. What it wrote there is its own user's, as is the volume's root.
                    assertThat(inContainer(docker, handle, "stat -c '%u' /data /data/started").trim())
                        .as("step 2: the root and the file it wrote are the app user's").isEqualTo(GAME_UID + "\n"
                            + GAME_UID);
                    assertThat((String) Models.get(InstanceModel.class).findById(id).get(InstanceModel.STATUS))
                        .as("step 2: and the record says it runs, no crash loop")
                        .isEqualTo(InstanceModel.STATUS_RUNNING);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
                new InstanceService().destroy(id);
            });
        } finally {
            String handle = handleRef.get();
            if (handle != null) {
                try {
                    docker.removeContainer(handle + "-files", true);
                } catch (IOException ignored) {
                    // no sibling was left
                }
            }
            cleanup(docker, handle, idRef.get());
            docker.removeImage(image + ":latest", true);
        }
    }

    private static void importJourney(DockerClient docker, SftpTestClient client, String image,
                                      AtomicReference<String> handleRef, AtomicReference<Integer> idRef)
            throws IOException, GeneralSecurityException {
        int id = TestWorkloads.fromApprovedTemplate(image, "sftp-import");
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
        handleRef.set(handle);
        idRef.set(id);
        String code = Objects.requireNonNull(RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(id)));

        String email = "sftp-import-" + id + "@live.test";
        UUID manager = ApiSupport.user(email);
        UUID stranger = ApiSupport.user("sftp-import-stranger-" + id + "@live.test");
        grant(manager, id, HohenheimCapabilities.FILES_READ);
        grant(manager, id, HohenheimCapabilities.FILES_WRITE);
        KeyPair laptop = KeyUtils.generateKeyPair("ssh-ed25519", 256);
        SshKeys.add(manager, "laptop", PublicKeyEntry.toString(laptop.getPublic()));
        KeyPair strangersKey = KeyUtils.generateKeyPair("ssh-ed25519", 256);
        SshKeys.add(stranger, "desk", PublicKeyEntry.toString(strangersKey.getPublic()));
        int port = startSftp();

        // 1. The app was made and never started: no container of it exists.
        assertThat(catchThrowable(() -> docker.inspectContainer(handle)))
            .as("step 1: nothing of the app runs or ever ran").isInstanceOf(DockerClient.ApiException.class);

        byte[] large = new byte[48 * 1024 * 1024];
        for (int i = 0; i < large.length; i++) {
            large[i] = (byte) (i * 13 + 5);
        }
        int regions = 120;
        int perPlayer = 80;
        try (Connection keyed = client.signIn(port, InstanceSftpRealm.username(email, code), laptop)) {
            // 2. His key signs him in by the app's code; the volume is there, and empty.
            assertThat(names(keyed.sftp(), "/")).as("step 2: the root leads to the volume").containsExactly("data");
            assertThat(names(keyed.sftp(), "/data")).as("step 2: an empty volume lists empty").isEmpty();

            // 3. A tree of many small files in nested folders, and one large file, while nothing runs.
            long started = System.nanoTime();
            keyed.sftp().mkdir("/data/world");
            keyed.sftp().mkdir("/data/world/region");
            keyed.sftp().mkdir("/data/world/playerdata");
            for (int i = 0; i < regions; i++) {
                writeBytes(keyed.sftp(), "/data/world/region/r." + i + ".0.mca", ("region " + i).getBytes(
                    StandardCharsets.UTF_8));
            }
            for (int i = 0; i < perPlayer; i++) {
                writeBytes(keyed.sftp(), "/data/world/playerdata/" + i + ".dat", ("player " + i).getBytes(
                    StandardCharsets.UTF_8));
            }
            long small = System.nanoTime() - started;
            started = System.nanoTime();
            writeBytes(keyed.sftp(), "/data/server.jar", large);
            long big = System.nanoTime() - started;
            System.out.println("SFTP import: " + (regions + perPlayer) + " small files and 3 folders in "
                + small / 1_000_000 + " ms (" + small / 1_000_000 / (regions + perPlayer) + " ms a file); "
                + large.length / (1024 * 1024) + " MiB in " + big / 1_000_000 + " ms");
            assertThat(names(keyed.sftp(), "/data/world/region")).as("step 3: every small file landed")
                .hasSize(regions);
            assertThat(readBytes(keyed.sftp(), "/data/server.jar")).as("step 3: the large one byte for byte")
                .isEqualTo(large);
        }

        // 4. Another person's key is refused, his own login to it as well.
        assertThat(catchThrowable(() -> client.signIn(port, InstanceSftpRealm.username(
            "sftp-import-stranger-" + id + "@live.test", code), strangersKey)))
            .as("step 4: who may not change the app's files cannot sign in to them").isNotNull();
        assertThat(catchThrowable(() -> client.signIn(port, InstanceSftpRealm.username(email, code), strangersKey)))
            .as("step 4: nor with another person's key under his name").isNotNull();

        // 4b. A whole tree as ONE archive: thousands of small files in nested folders, one large file, a setuid
        //     script, put over SFTP and unpacked where it lies while nothing runs, as the app's user.
        int folders = 30;
        int perFolder = 100;
        byte[] world = gzipTar(tar -> {
            tar.addDirectory("world2", 0755, 0);
            for (int f = 0; f < folders; f++) {
                for (int i = 0; i < perFolder; i++) {
                    byte[] small = ("chunk " + f + "." + i).getBytes(StandardCharsets.UTF_8);
                    tar.addFile("world2/region" + f + "/c." + i + ".mca", small.length, 0644, 0,
                        new ByteArrayInputStream(small));
                }
            }
            tar.addFile("world2/big.bin", large.length, 0644, 0, new ByteArrayInputStream(large));
            tar.addFile("world2/start.sh", 3, 04755, 0, new ByteArrayInputStream("ok\n".getBytes(
                StandardCharsets.US_ASCII)));
            tar.addSymlink("world2/latest", "region0", 0);
        });
        Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(id));
        try (Connection keyed = client.signIn(port, InstanceSftpRealm.username(email, code), laptop)) {
            writeBytes(keyed.sftp(), "/data/world2.tar.gz", world);
        }
        long started = System.nanoTime();
        OperationRun unpacked = RunWaits.ended(extract(app, manager, "/data/world2.tar.gz", "/data"),
            holder(manager), "step 4b");
        long took = System.nanoTime() - started;
        System.out.println("Archive import: " + (folders * perFolder + 2) + " files and " + (folders + 1)
            + " folders, one of " + large.length / (1024 * 1024) + " MiB, from a " + world.length / 1024
            + " KiB archive in " + took / 1_000_000 + " ms");
        assertThat(unpacked.status()).as("step 4b: the archive is unpacked: " + unpacked.outcome())
            .isEqualTo(OperationRunStatus.SUCCEEDED);

        // 4c. A hostile archive is refused whole, nothing of it written: a climbing name, an absolute one, a link
        //     pointing out and a file written through it, and a file landing on a link the folder already holds
        //     (world2/latest, step 4b's), which would be written wherever that link points.
        List<DockerClient.ArchiveContent> hostile = List.of(
            tar -> tar.addFile("../escaped", 1, 0644, 0, new ByteArrayInputStream(new byte[] {1})),
            tar -> tar.addFile("/etc/escaped", 1, 0644, 0, new ByteArrayInputStream(new byte[] {1})),
            tar -> {
                tar.addSymlink("out", "../../etc", 0);
                tar.addFile("out/escaped", 1, 0644, 0, new ByteArrayInputStream(new byte[] {1}));
            },
            tar -> tar.addFile("latest", 1, 0644, 0, new ByteArrayInputStream(new byte[] {1})));
        for (int i = 0; i < hostile.size(); i++) {
            try (Connection keyed = client.signIn(port, InstanceSftpRealm.username(email, code), laptop)) {
                writeBytes(keyed.sftp(), "/data/hostile" + i + ".tar.gz", gzipTar(hostile.get(i)));
            }
            OperationRun refused = RunWaits.ended(extract(app, manager, "/data/hostile" + i
                + ".tar.gz", "/data/world2"), holder(manager), "step 4c");
            // A refusal inside a background run ends it in the refusal's own words (core's FAILED for a Violations).
            assertThat(refused.status()).as("step 4c: hostile archive " + i + " is not unpacked")
                .isEqualTo(OperationRunStatus.FAILED);
            assertThat(Objects.requireNonNull(refused.outcome()).key()).as("step 4c: in the words of the refusal")
                .isEqualTo("files_archive_escapes");
        }

        // 4c2. A link alone reaches nothing, so one that leaves the folder (absolute, climbing out, or through another
        //      link) is left out and the rest of its archive unpacks, while one that climbs but stays inside is written
        //      by the daemon as the archive names it: what every node_modules/.bin holds.
        try (Connection keyed = client.signIn(port, InstanceSftpRealm.username(email, code), laptop)) {
            writeBytes(keyed.sftp(), "/data/linked.tar.gz", gzipTar(tar -> {
                tar.addDirectory("linked", 0755, 0);
                tar.addSymlink("linked/away", "/etc", 0);
                tar.addSymlink("linked/up", "../../../etc", 0);
                tar.addDirectory("linked/d", 0755, 0);
                tar.addSymlink("linked/d/q", ".", 0);
                tar.addSymlink("linked/e", "d/q/../..", 0);
                tar.addDirectory("linked/bin", 0777, 0);
                tar.addSymlink("linked/bin/tool", "../lib/tool", 0);
                tar.addFile("linked/lib/tool", 3, 0777, 0, new ByteArrayInputStream("ok\n".getBytes(
                    StandardCharsets.US_ASCII)));
            }));
        }
        OperationRun linked = RunWaits.ended(extract(app, manager, "/data/linked.tar.gz", "/data/world2"),
            holder(manager), "step 4c2");
        assertThat(linked.status()).as("step 4c2: the archive is unpacked: " + linked.outcome())
            .isEqualTo(OperationRunStatus.SUCCEEDED);
        try (Connection keyed = client.signIn(port, InstanceSftpRealm.username(email, code), laptop)) {
            assertThat(names(keyed.sftp(), "/data/world2/linked"))
                .as("step 4c2: THE ASSERTION, the links that leave the folder are not there")
                .containsExactlyInAnyOrder("bin", "d", "lib");
            assertThat(List.of(names(keyed.sftp(), "/data/world2/linked/bin"),
                    names(keyed.sftp(), "/data/world2/linked/lib")))
                .as("step 4c2: and the link that stays inside is written beside the file it names")
                .containsExactly(List.of("tool"), List.of("tool"));
            assertThat(List.of(keyed.sftp().stat("/data/world2/linked/bin").getPermissions() & 0777,
                    keyed.sftp().stat("/data/world2/linked/lib/tool").getPermissions() & 0777))
                .as("step 4c2: what an archive packed open to all is its owner's and its group's")
                .containsExactly(0775, 0775);
        }

        // 4d. The files sibling the stopped app's unpack ran through sleeps with no healthcheck of the app's image and
        //     in a small memory of its own, never the app's (2026-11-29: an itzg sibling held the game's 1.5 GB and
        //     read "unhealthy" for the hour it slept).
        Map<?, ?> sibling = docker.inspectContainer(handle + "-files");
        assertThat(((Map<?, ?>) ((Map<?, ?>) sibling.get("Config")).get("Healthcheck")).get("Test"))
            .as("step 4d: the sibling has no healthcheck").isEqualTo(List.of("NONE"));
        Map<?, ?> siblingHost = (Map<?, ?>) sibling.get("HostConfig");
        assertThat(((Number) siblingHost.get("Memory")).longValue()).as("step 4d: its own small memory")
            .isBetween(1L, 256L * 1024 * 1024);
        assertThat(((Number) siblingHost.get("MemoryReservation")).longValue())
            .as("step 4d: and none of the app's reservation").isZero();

        // 4e. The app's read says how files get in: here SFTP runs, so where, as whom and with what password.
        assertThat(holder(manager).text(Objects.requireNonNull(HohenheimSftp.waysIn(List.of(String.valueOf(id)),
            holder(manager), true).get(String.valueOf(id)))))
            .as("step 4e: the way in by SFTP").contains("port " + port)
            .contains(InstanceSftpRealm.username(email, code));

        // 5. The app starts and runs on what was put there, as the container user, who owns every entry.
        new InstanceService().deploy(id);
        assertThat(catchThrowable(() -> docker.inspectContainer(handle + "-files")))
            .as("step 5: the app's start ended its files sibling").isInstanceOf(DockerClient.ApiException.class);
        assertThat(docker.inspectContainer(handle).get("State")).as("step 5: it runs on the imported server.jar")
            .satisfies(state -> assertThat(((Map<?, ?>) state).get("Running")).isEqualTo(true));
        String identity = inContainer(docker, handle, "echo \"$(id -u):$(id -g)\"").trim();
        assertThat(identity).as("step 5: the app runs as its own user").startsWith(GAME_UID + ":");
        assertThat(inContainer(docker, handle, "find /data -exec stat -c '%u:%g' {} + | sort -u").trim())
            .as("step 5: every entry of the volume is owned as the app runs, by nobody else")
            .isEqualTo(identity);
        // Step 4c2's archive and the one file it holds are the last two.
        assertThat(inContainer(docker, handle, "find /data -type f | wc -l").trim())
            .as("step 5: every file is there, the archives beside them")
            .isEqualTo(String.valueOf(regions + perPlayer + 1 + folders * perFolder + 2 + 1 + hostile.size() + 2));
        assertThat(inContainer(docker, handle, "cmp /data/server.jar /data/world2/big.bin && stat -c '%a' "
            + "/data/world2/start.sh && readlink /data/world2/latest").trim())
            .as("step 5: the large file byte for byte, its setuid bit dropped, its link kept")
            .isEqualTo("755\nregion0");
        assertThat(inContainer(docker, handle, "ls -d /escaped /etc/escaped /data/escaped /data/world2/out "
            + "/data/world2/d /data/world2/e /data/world2/away 2>/dev/null | wc -l").trim())
            .as("step 5: nothing of a hostile archive landed")
            .isEqualTo("0");

        // 5b. An SFTP client is told each file's owner and time as the container has them (R3: owner 0 and 1 Jan
        //     1970 for a file that was 1000:1000 with a real date): a version 3 client (OpenSSH's) reads the owner's
        //     ids off a listing, and the time off a stat, which reads a stopped app's files too.
        String[] stamped = inContainer(docker, handle, "stat -c '%u %Y' /data/server.jar").trim().split(" ");
        try (Connection keyed = client.signIn(port, InstanceSftpRealm.username(email, code), laptop);
             SftpClient v3 = SftpClientFactory.instance().createSftpClient(keyed.session(),
                 SftpVersionSelector.fixedVersionSelector(3))) {
            SftpClient.Attributes listed = null;
            for (SftpClient.DirEntry entry : v3.readDir("/data")) {
                if ("server.jar".equals(entry.getFilename())) listed = entry.getAttributes();
            }
            assertThat(Objects.requireNonNull(listed, "step 5b: server.jar is listed").getUserId())
                .as("step 5b: the listing names its owner as the container does").isEqualTo(Integer.parseInt(stamped[0]))
                .isEqualTo(GAME_UID);
            assertThat(v3.stat("/data/server.jar").getModifyTime().to(TimeUnit.SECONDS))
                .as("step 5b: a stat states its modification time, never 1970").isEqualTo(Long.parseLong(stamped[1]));
            assertThat(v3.stat("/data/server.jar").getUserId())
                .as("step 5b: a stat of the one file names its owner as the listing does (R4: 0 0)").isEqualTo(GAME_UID);
        }
        try (Connection keyed = client.signIn(port, InstanceSftpRealm.username(email, code), laptop);
             SftpClient v6 = SftpClientFactory.instance().createSftpClient(keyed.session(),
                 SftpVersionSelector.fixedVersionSelector(6))) {
            String listedOwner = null;
            for (SftpClient.DirEntry entry : v6.readDir("/data")) {
                if ("server.jar".equals(entry.getFilename())) listedOwner = entry.getAttributes().getOwner();
            }
            assertThat(v6.stat("/data/server.jar").getOwner()).as("step 5b: a version 4+ client's stat of the one"
                + " file names the owner its listing names").isNotBlank().isEqualTo(listedOwner);
        }
        new InstanceService().destroy(id);
    }

    /** Starts the app's archive unpack as {@code who}, as the Files tab's Extract here does. */
    private static long extract(Row app, UUID who, String archive, String folder) {
        return Objects.requireNonNull(OperationPipeline.invoke(OperationRequest.of(InstanceFileOperations.EXTRACT,
                CmsPlacementSurface.ADMIN_ACTION)
            .caller(holder(who))
            .subjects(List.of(app))
            .form(Map.of(InstanceFileOperations.PATH.getName(), archive, InstanceFileOperations.TO.getName(),
                folder))).run(), "the unpack runs in the background");
    }

    /** @return a gzipped tar of what {@code content} writes */
    private static byte[] gzipTar(DockerClient.ArchiveContent content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            Tar.Writer tar = new Tar.Writer(gzip);
            content.writeTo(tar);
            tar.finish();
        }
        return bytes.toByteArray();
    }

    /** Starts the boot stage's server on a free loopback port, spooling under the class's data path. */
    private static int startSftp() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.ENABLED, true);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, 0);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, LOOPBACK);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, work.toString());
        HohenheimSftp.startIfEnabled();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, dataPathBefore);
        return Objects.requireNonNull(HohenheimSftp.server(), "the enabled server started").port();
    }

    private static void journey(DockerClient docker, SftpTestClient client, List<SecurityEvent> events,
                                AtomicReference<String> handleRef, AtomicReference<Integer> idRef)
        throws IOException {
        HostFixtures.admitLocal();
        LiveLane.requireLocalVolumeRoot();
        int id = instanceRecord();
        TestWorkloads.declareVolumes(id, Map.of("data", "/data"));
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
        handleRef.set(handle);
        idRef.set(id);
        new InstanceService().deploy(id);
        inContainer(docker, handle, "printf 'hello\\n' > /data/hello.txt && ln -sfn /etc /data/etcdir");

        UUID reader = ApiSupport.user("sftp-reader@live.test");
        UUID writer = ApiSupport.user("sftp-writer@live.test");
        UUID stranger = ApiSupport.user("sftp-stranger@live.test");
        // An operator holds every permission through the wildcard and no grant on this instance at all.
        UUID operator = ApiSupport.user("sftp-operator@live.test");
        GrantService.createDirectGrant(GrantSubjectType.USER, operator, "*", true);
        grant(reader, id, HohenheimCapabilities.FILES_READ);
        grant(writer, id, HohenheimCapabilities.FILES_READ);
        grant(writer, id, HohenheimCapabilities.FILES_WRITE);
        String readerPassword = password(reader, false);
        String writerPassword = password(writer, true);
        String operatorPassword = password(operator, true);
        String strangerPassword = ApiKeyService.create(stranger, "SFTP", InstanceSftpRealm.FILE_SCOPES, null)
            .plaintext();

        // 1. The boot stage starts the server from hohenheim.sftp.*, spooling under the data path.
        int port = startSftp();
        assertThat(HohenheimSftp.failure()).as("step 1: the enabled server started").isNull();
        assertThat(work.resolve("sftp").resolve("spool")).as("step 1: its spool lives under the data path")
            .isDirectory();

        // 2. A wrong password is refused and reported as a failed SSH password on lane sftp, which scores: the same
        //    event told of a stranger, as the client here comes from this host's own address.
        assertThat(catchThrowable(() -> client.signIn(port, "sftp-writer@live.test." + id, "znit_wrong_password")))
            .as("step 2: a wrong password is refused").isNotNull();
        assertThat(events).as("step 2: it is reported as a failed password on the sftp lane")
            .anySatisfy(event -> {
                assertThat(event.type()).isEqualTo(SecurityEventTypes.SSH_PASSWORD_FAILED);
                assertThat(event.detail()).containsEntry("lane", "sftp");
            });
        int strangerBefore = HohenheimSecurity.scorer().scoreOf(STRANGER);
        SecurityEvents.report(SecurityEventTypes.SSH_PASSWORD_FAILED, STRANGER, Map.of("lane", "sftp"));
        assertThat(HohenheimSecurity.scorer().scoreOf(STRANGER))
            .as("step 2: and the threat scorer counts it against a stranger's address").isGreaterThan(strangerBefore);

        // 3. A valid password without a grant on the instance reads like the wrong one, as does an unknown id.
        assertThat(catchThrowable(() -> client.signIn(port, "sftp-stranger@live.test." + id, strangerPassword)))
            .as("step 3: an account without files.read on the instance cannot sign in").isNotNull();
        assertThat(catchThrowable(() -> client.signIn(port, "sftp-reader@live.test." + (id + 987_654),
            readerPassword))).as("step 3: an unknown instance id reads the same").isNotNull();
        RateLimitMiddleware.limiter().clear();

        // 4. files.read: the tree leads to the volume, lists and reads; a write is refused and lands nothing.
        try (Connection read = client.signIn(port,
                InstanceSftpRealm.username("sftp-reader@live.test", String.valueOf(id)),
            readerPassword)) {
            assertThat(names(read.sftp(), "/")).as("step 4: the root leads to the volume").containsExactly("data");
            assertThat(names(read.sftp(), "/data")).as("step 4: the volume lists its entries")
                .contains("hello.txt", "etcdir");
            assertThat(readText(read.sftp(), "/data/hello.txt")).as("step 4: a file reads whole")
                .isEqualTo("hello\n");
            SftpException refused = refusal(catchThrowable(
                () -> writeBytes(read.sftp(), "/data/sneaky.txt", "nope".getBytes(StandardCharsets.UTF_8))));
            assertThat(refused.getStatus()).as("step 4: a read grant cannot upload")
                .isEqualTo(SftpConstants.SSH_FX_PERMISSION_DENIED);
            assertThat(refused.getMessage()).as("step 4: in the file manager's own words")
                .contains("You are not allowed to perform this action on this app");
            assertThat(refusal(catchThrowable(() -> read.sftp().mkdir("/data/by-reader"))).getStatus())
                .as("step 4: nor create a directory").isEqualTo(SftpConstants.SSH_FX_PERMISSION_DENIED);
            assertThat(inContainer(docker, handle, "ls /data"))
                .as("step 4: nothing the reader attempted landed").doesNotContain("sneaky", "by-reader");
        }

        // 4b. An operator's password carries the files of every app (and the gate), so it reaches this app's files
        //     without a grant on it, and nothing past them: the key holds no admin permission.
        assertThat(InstanceSftpRealm.passwordScopes(holder(operator), true))
            .as("step 4b: an operator's SFTP password carries the files of every app")
            .contains(HohenheimAccess.FILES_ALL.value());
        assertThat(InstanceSftpRealm.passwordScopes(holder(reader), false))
            .as("step 4b: a tenant's never does").doesNotContain(HohenheimAccess.FILES_ALL.value());
        assertThat(InstanceSftpRealm.passwordWorks(holder(operator), InstanceModel.MODEL_ID, true))
            .as("step 4b: an account's own session is no key to sign in with, so its read claims none").isFalse();
        assertThat(InstanceSftpRealm.passwordWorks(AccessContext.detached(Objects.requireNonNull(
                ApiKeyService.authenticate(operatorPassword))), InstanceModel.MODEL_ID, true))
            .as("step 4b: the operator's SFTP password, calling a tool, is told it works as the password").isTrue();
        try (Connection operating = client.signIn(port,
                InstanceSftpRealm.username("sftp-operator@live.test", String.valueOf(id)),
            operatorPassword)) {
            assertThat(names(operating.sftp(), "/data")).as("step 4b: the operator lists the app's volume")
                .contains("hello.txt");
            assertThat(readText(operating.sftp(), "/data/hello.txt")).as("step 4b: and reads its files")
                .isEqualTo("hello\n");
        }

        // 5. files.write: an upload past the browser's cap spools and lands whole; it reads back byte for byte.
        byte[] big = new byte[(BROWSER_MAX_FILE_KB + 136) * 1024];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) (i * 31 + 7);
        }
        try (Connection write = client.signIn(port,
                InstanceSftpRealm.username("sftp-writer@live.test", String.valueOf(id)),
            writerPassword)) {
            writeBytes(write.sftp(), "/data/big.bin", big);
            assertThat(inContainer(docker, handle, "wc -c < /data/big.bin").trim())
                .as("step 5: the container holds the whole upload, larger than the browser lane's cap")
                .isEqualTo(String.valueOf(big.length));
            assertThat(readBytes(write.sftp(), "/data/big.bin")).as("step 5: and it downloads byte for byte")
                .isEqualTo(big);

            // 6. mkdir, rename, a mode change, delete and rmdir, each observed in the container.
            write.sftp().mkdir("/data/made");
            write.sftp().rename("/data/big.bin", "/data/made/big.bin");
            assertThat(inContainer(docker, handle, "ls /data/made")).as("step 6: the rename moved the file")
                .isEqualTo("big.bin\n");
            write.sftp().setStat("/data/hello.txt", new SftpClient.Attributes().perms(0600));
            assertThat(inContainer(docker, handle, "stat -c %a /data/hello.txt").trim())
                .as("step 6: a mode change lands").isEqualTo("600");
            write.sftp().remove("/data/made/big.bin");
            write.sftp().rmdir("/data/made");
            assertThat(inContainer(docker, handle, "test -e /data/made && echo yes || echo no"))
                .as("step 6: delete and rmdir removed both").isEqualTo("no\n");
            // 6b. A folder is its parent's owner's, whoever the image runs as: made by the image's root it was root's,
            //     and the app of the folder around it could not write in it.
            inContainer(docker, handle, "mkdir /data/theirs && chown 1234:1234 /data/theirs");
            write.sftp().mkdir("/data/theirs/made");
            assertThat(inContainer(docker, handle, "stat -c '%u:%g %a' /data/theirs/made").trim())
                .as("step 6b: THE ASSERTION, owned as the folder it is made in, never open to all")
                .isEqualTo("1234:1234 755");

            // 7. Every change wrote the browser's own history verb, by the writer, with origin sftp.
            List<RecordedChanges.Recorded> rows = RecordedChanges.of(Models.get(InstanceModel.class), id).stream()
                .filter(recorded -> AccountabilityOrigin.SFTP.token().equals(recorded.origin())).toList();
            assertThat(rows.stream().flatMap(recorded -> recorded.facts().keySet().stream()).toList())
                .as("step 7: one fact per change, under the file manager's verbs")
                .containsExactlyInAnyOrder(
                    HohenheimActivityAction.FILES_UPLOAD.id().toString(),
                    HohenheimActivityAction.FILES_MKDIR.id().toString(),
                    HohenheimActivityAction.FILES_MKDIR.id().toString(),
                    HohenheimActivityAction.FILES_RENAME.id().toString(),
                    HohenheimActivityAction.FILES_DELETE.id().toString(),
                    HohenheimActivityAction.FILES_DELETE.id().toString());
            assertThat(rows).as("step 7: each names the writer as the actor")
                .allSatisfy(recorded -> assertThat(recorded.actor()).isEqualTo(writer.toString()));

            // 8. No path leaves the volume: a symlinked component, an outside path and a climb are all refused.
            SftpException throughLink = refusal(catchThrowable(() -> readText(write.sftp(), "/data/etcdir/passwd")));
            assertThat(throughLink.getMessage()).as("step 8: a symlinked component is refused")
                .contains("That path is not inside the app's volumes, which are mounted at");
            assertThat(catchThrowable(() -> readText(write.sftp(), "/etc/passwd")))
                .as("step 8: a path outside every volume is refused").isNotNull();
            assertThat(catchThrowable(() -> readText(write.sftp(), "/data/../etc/passwd")))
                .as("step 8: a climb out of the volume is refused").isNotNull();
            assertThat(catchThrowable(() -> writeBytes(write.sftp(), "/escaped.txt",
                "x".getBytes(StandardCharsets.UTF_8)))).as("step 8: so is a write above the volume").isNotNull();
            assertThat(inContainer(docker, handle, "test -e /escaped.txt && echo yes || echo no"))
                .as("step 8: and nothing landed outside it").isEqualTo("no\n");

            // 9. The grant is revoked mid-session: the very next request is refused.
            RecordGrants.revoke(GrantSubjectType.USER, writer, InstanceModel.MODEL_ID, id,
                HohenheimCapabilities.FILES_READ);
            RecordGrants.revoke(GrantSubjectType.USER, writer, InstanceModel.MODEL_ID, id,
                HohenheimCapabilities.FILES_WRITE);
            SftpException revoked = refusal(catchThrowable(() -> names(write.sftp(), "/data")));
            assertThat(revoked.getStatus()).as("step 9: the next request after the revocation is refused")
                .isEqualTo(SftpConstants.SSH_FX_PERMISSION_DENIED);
        }

        // 9b. The Files tab lists a viewer's own open session and no one else's; End closes it at once.
        AccessContext readerAccess = AccessContext.detached(new UserPrincipal(reader, "user-" + reader));
        AccessContext writerAccess = AccessContext.detached(new UserPrincipal(writer, "user-" + writer));
        try (Connection read = client.signIn(port,
                InstanceSftpRealm.username("sftp-reader@live.test", String.valueOf(id)),
            readerPassword)) {
            List<SftpSessionInfo> own = HohenheimSftp.openOn(readerAccess, FileRoot.app(id));
            assertThat(own).as("step 9b: the reader's session is listed for the reader").hasSize(1);
            assertThat(own.get(0).attribution()).as("step 9b: named by who signed in")
                .contains("sftp-reader@live.test");
            assertThat(HohenheimSftp.openOn(writerAccess, FileRoot.app(id)))
                .as("step 9b: never for another person").isEmpty();
            assertThat(catchThrowable(() -> HohenheimSftp.end(writerAccess, FileRoot.app(id), own.get(0).id())))
                .as("step 9b: nor can another person end it").isInstanceOf(Violations.class);
            HohenheimSftp.end(readerAccess, FileRoot.app(id), own.get(0).id());
            assertThat(catchThrowable(() -> names(read.sftp(), "/data")))
                .as("step 9b: once ended, the connection answers nothing more").isNotNull();
        }

        // 10. While SFTP is on, its port joins the SSH ban rule; off, it leaves it.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, 2022);
        assertThat(NftService.configuredSshPorts()).as("step 10: the SFTP port is banned with SSH")
            .contains(22, 2022);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.ENABLED, false);
        assertThat(NftService.configuredSshPorts()).as("step 10: and only while SFTP is on")
            .doesNotContain(2022);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.ENABLED, true);

        // 11. A server that cannot bind is no refused boot, but the dashboard names it.
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName(LOOPBACK))) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, taken.getLocalPort());
            HohenheimSftp.startIfEnabled();
            assertThat(HohenheimSftp.server()).as("step 11: the server could not bind").isNull();
            assertThat(HohenheimSftp.failure()).as("step 11: and kept why").isNotNull();
            List<AttentionItem> items = new ArrayList<>();
            AttentionCollector.sftpServer(items);
            assertThat(items).as("step 11: the attention band says SFTP is on but not running").singleElement()
                .satisfies(item -> assertThat(item.title().key()).isEqualTo("sftp_server"));
        }
        HohenheimSftp.stop();
        new InstanceService().destroy(id);
    }

    // -- plumbing -------------------------------------------------------------

    /** Puts the setting's value back after the class, whatever the journey set it to. */
    private static <T> void remember(SettingDefinition<T> setting) {
        T before = Zenit.SETTINGS_VALUES.getValue(setting);
        restorers.add(() -> Zenit.SETTINGS_VALUES.setValue(setting, before));
    }

    private static int instanceRecord() {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", TestImages.ALPINE);
        settings.put("command", "sleep 600");
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "sftp-journey");
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    private static void grant(UUID userId, int instanceId, String capability) {
        RecordGrants.grant(GrantSubjectType.USER, userId, InstanceModel.MODEL_ID, instanceId, capability, true);
    }

    /** An SFTP password minted the way the Files tab's card mints one: by its holder, narrowed to what it holds. */
    private static String password(UUID userId, boolean write) {
        return ApiKeyService.create(holder(userId), userId, "SFTP", InstanceSftpRealm.passwordScopes(holder(userId),
            write), null).plaintext();
    }

    /** The account's own session, as the Files tab reads it. */
    private static AccessContext holder(UUID userId) {
        return AccessContext.detached(new UserPrincipal(userId, "user-" + userId));
    }

    /** Run a command INSIDE the container and return its stdout; the assertion oracle. */
    private static String inContainer(DockerClient docker, String handle, String script) {
        try {
            return docker.exec(handle, List.of("/bin/sh", "-c", script)).stdout();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Removes what a test left, its volumes too: a failed one's would be the volume of the next run's same app. They go
     * through a container, as root: a volume given to an app's user is that user's, and this process, which has no
     * privileged helper, may not delete a subvolume of another's.
     */
    private static void cleanup(DockerClient docker, String container, Integer id) {
        if (container == null) {
            return;
        }
        try {
            docker.removeContainer(container, true);
        } catch (IOException ignored) {
            // already gone
        }
        try {
            docker.removeNetwork(WorkloadNetworks.networkName(container));
        } catch (IOException ignored) {
            // a deploy that never reached the network has none to remove
        }
        if (id != null) {
            try {
                ContainerFolderRemoval.remove(Path.of(VolumeBackends.volumeRoot(), String.valueOf(id)));
            } catch (IOException left) {
                throw new UncheckedIOException(left);
            }
        }
    }
}
