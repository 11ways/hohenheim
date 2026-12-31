package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.ControllerIdentityModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.BackupRun;
import be.elevenways.hohenheim.server.backup.borg.BorgAddress;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgBackupTree;
import be.elevenways.hohenheim.server.backup.borg.BorgChecks;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.backup.borg.BorgKeys;
import be.elevenways.hohenheim.server.backup.borg.BorgRepository;
import be.elevenways.hohenheim.server.backup.borg.BorgRestores;
import be.elevenways.hohenheim.server.backup.borg.BorgRuns;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageProblem;
import be.elevenways.hohenheim.server.backup.borg.BorgUpstream;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.cms.HohenheimSecrets;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceOperationLock;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.UnfinishedDestroys;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.task.CheckBackupsDue;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.ContainerFolderRemoval;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.BackupLaneFixture;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.test.instance.FakeNativeDaemons;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.hohenheim.test.stack.StackServiceSecretsTest;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.secret.RevealableSecret;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.KnownValueRedactor;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.security.SshKeyPair;
import be.elevenways.zenit.server.storage.CommonStorageProblem;
import be.elevenways.zenit.server.storage.StorageCheck;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.server.storage.StorageProblem;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.PrivateNetworkBootFixture;
import com.sun.net.httpserver.HttpServer;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A Borg repository as a storage (design BG0 module 1), against a real {@code borg serve} behind a real sshd in a
 * container of the test machine's own Docker, every helper a real container of Hohenheim's Borg image built by
 * Hohenheim's own builder: added by tool, its server's key confirmed, its sign-in refused with the key to add, created,
 * its passphrase and key shown once (the attention item before and after), opened by a fresh client with the sheet's
 * address and passphrase alone, an existing repository attached unchanged, a repository created by a Save that failed
 * after it attached by the next Save with the passphrase kept; each Test answer of the design's table as its own row;
 * two helpers on one repository at once, the second refused and the repository clean; and a server without the image,
 * whose Saves start one run that prepares it, the next Save holding no writer while it reaches the repository.
 *
 * AIDEV-NOTE: the repository's sshd keeps OpenSSH's default PerSourcePenalties (asserted as it starts): every Test
 * and Save here makes its connections as a live one does, and none is penalised into a refusal.
 * AIDEV-NOTE: the helpers' network rules land in a private namespace here (PrivateNetns), so this proves what Borg
 * and Hohenheim do, never the firewall; BorgRepositoryLiveTest proves the rules on a real kernel (Daystrom).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: needs the Docker socket and internet for the image build; runs via `zenit-dev test --all`
class BorgRepositoryJourneyTest extends HohenheimHttpTestBase {

    private static final String SERVER = HostModel.LOCAL_HOST_NAME;

    private static final Duration WAIT = Duration.ofMinutes(5);

    private static final Pattern EIGHT_WORDS = Pattern.compile("[a-z-]+(-[a-z-]+){7}");

    private static @Nullable PrivateNetns netns;
    private static @Nullable BorgServer server;
    private static @Nullable SshKeyPair testKey;
    private static @Nullable String hostKey;

    /**
     * Where every world's folders lie: the lane's own build folder, beside the screenshots, never the warm host's
     * temporary folder.
     *
     * AIDEV-NOTE: a world's helper containers write entries as root (an extract's data/many, a restore's
     * data/sub-before-...). A run killed at its ceiling never detaches, and in the warm host's temporary folder those
     * entries ended every later host start of the lane (EACCES, no test ran, 2026-12-18). Here they lie where the next
     * attach finds them: each world is a folder beside its lock file, held by its process while attached, and an attach
     * first removes every world whose lock nobody holds (ContainerFolderRemoval), so a killed run costs nothing.
     */
    static final Path WORLDS = Path.of("build", "bg2-worlds").toAbsolutePath();

    /** The lock files of the worlds this process holds, by world folder. */
    private static final Map<Path, FileChannel> HELD = new ConcurrentHashMap<>();

    /** Every folder an attach made (a world, the fake host's): none may be left once a class ends. */
    private static final List<Path> MADE = new CopyOnWriteArrayList<>();

    @AfterAll
    static void stopTheServer() throws IOException {
        try {
            if (server != null) {
                server.close();
            }
        } finally {
            server = null;
            PrivateNetns.uninstall(netns);
            netns = null;
            List<Path> left = MADE.stream().filter(Files::exists).toList();
            MADE.clear();
            assertThat(left).as("at the end: no folder an attach made (bg2-world-*, fake-host-volumes*) is left")
                .isEmpty();
        }
    }

    /** The repository's server, started at the first test: its image built by Hohenheim's builder when absent. */
    static synchronized @NonNull BorgServer server() throws IOException {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(Path.of(DockerClient.DEFAULT_SOCKET)),
            "Docker socket not present");
        if (netns == null) {
            netns = PrivateNetns.installEnforcing();
        }
        LiveLane.require(LiveLane.Need.NETNS, netns != null, "no private netns: a helper refuses to run unprotected");
        if (server == null) {
            HostFixtures.admitLocal();
            server = BorgServer.start(new HostService().clientFor(SERVER), SERVER,
                "bg1-sshd-" + UUID.randomUUID().toString().substring(0, 8), null);
            testKey = SshKeyPair.generate("bg1-test");
            server.authorize(testKey.publicKey().fileLine());
            server.authorizeWithoutBorg(testKey.publicKey().fileLine());
            hostKey = server.hostKey();
            String penalties = server.penalties();
            System.out.println("BG1 SSHD: " + penalties);
            assertThat(penalties).as("the repository's server penalises as OpenSSH does by default")
                .startsWith("persourcepenalties ").doesNotContain("persourcepenalties no");
        }
        return server;
    }

    /** A helper's command against a repository of the test server, signed in with the test's own key. */
    static BorgHelper.@NonNull Outcome borg(@NonNull String path, @Nullable String passphrase,
                                                     @NonNull String... arguments) throws IOException {
        BorgServer repositories = server();
        return BorgHelper.run(SERVER, BorgAddress.parse(
                repositories.address("root", path)), InetAddress.getByName(repositories.host()),
            new BorgHelper.Secrets(Objects.requireNonNull(testKey).privateKey(), Objects.requireNonNull(hostKey),
                passphrase, null), List.of(arguments), WAIT);
    }

    /** The Test of a repository of the test server, as a storage holding these settings runs it. */
    private static BorgRepository.@NonNull Checked check(@NonNull String user, @NonNull String path,
                                                         @Nullable String passphrase, @Nullable String knownId)
            throws IOException {
        BorgServer repositories = server();
        return BorgRepository.check(new BorgRepository.Settings("bg1-row", SERVER,
            BorgAddress.parse(repositories.address(user, path)), hostKey,
            Objects.requireNonNull(testKey).privateKey(), passphrase, null, knownId), OutboundUrlGuard.ANY_ADDRESS);
    }

    /**
     * Each answer of the design's Test table (section 5), as the repository makes it: the step that failed, in its
     * words, and the problem the storage is refused for. A step before it never fails.
     */
    enum Answer {
        NO_ANSWER("borg_step_no_answer", CommonStorageProblem.UNREACHABLE),
        NO_BORG("borg_step_no_borg", BorgStorageProblem.NO_BORG),
        PATH_REFUSED("borg_step_path_refused", BorgStorageProblem.PATH_REFUSED),
        BORG_2("borg_step_borg_2", BorgStorageProblem.BORG_2),
        NOT_ENCRYPTED("borg_step_not_encrypted", BorgStorageProblem.NOT_ENCRYPTED),
        AUTHENTICATED_ONLY("borg_step_not_encrypted", BorgStorageProblem.NOT_ENCRYPTED),
        PASSPHRASE_NEEDED("borg_step_passphrase_needed", BorgStorageProblem.PASSPHRASE_NEEDED),
        WRONG_PASSPHRASE("borg_step_wrong_passphrase", BorgStorageProblem.WRONG_PASSPHRASE),
        KEY_CHANGED("borg_step_key_changed", BorgStorageProblem.HOST_KEY_CHANGED),
        KEY_NEEDED("borg_step_key_needed", BorgStorageProblem.KEY_NEEDED),
        ANOTHER_REPOSITORY("borg_step_another_repository", BorgStorageProblem.ANOTHER_REPOSITORY),
        NOTHING_THERE("borg_step_no_repository_yet", null),
        OTHER_FILES("borg_step_no_repository_yet", null);

        final String step;
        final @Nullable StorageProblem problem;

        Answer(String step, @Nullable StorageProblem problem) {
            this.step = step;
            this.problem = problem;
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Answer.class)
    void eachAnswerOfTheTestIsSaidInItsOwnWords(Answer answer) throws Exception {
        BorgServer repositories = server();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        String path = BorgServer.ALLOWED + "/" + answer.name().toLowerCase(Locale.ROOT) + "-" + tag;
        String passphrase = "right-" + tag;
        // Arranged first, as the repository's server holds it: the Test after it must change nothing anywhere.
        switch (answer) {
            case BORG_2 -> repositories.exec("mkdir", "-p", path + "/config");
            case NOT_ENCRYPTED -> assertThat(borg(path, "", "init", "--encryption", "none", BorgHelper.REPOSITORY)
                .exitCode()).as("setup: an unencrypted repository").isZero();
            case AUTHENTICATED_ONLY -> assertThat(borg(path, passphrase, "init", "--encryption", "authenticated",
                BorgHelper.REPOSITORY).exitCode()).as("setup: an authenticated repository").isZero();
            case PASSPHRASE_NEEDED, WRONG_PASSPHRASE, ANOTHER_REPOSITORY -> assertThat(borg(path, passphrase, "init",
                "--encryption", "repokey", BorgHelper.REPOSITORY).exitCode()).as("setup: a repository").isZero();
            // A keyfile repository keeps its key with the client that made it: this helper's, gone with it.
            case KEY_NEEDED -> assertThat(borg(path, passphrase, "init", "--encryption", "keyfile",
                BorgHelper.REPOSITORY).exitCode()).as("setup: a keyfile repository").isZero();
            case OTHER_FILES -> repositories.exec("sh", "-c", "mkdir -p " + path + " && echo kept > " + path
                + "/notes.txt");
            default -> {
            }
        }
        String before = repositories.snapshot("/repos");
        BorgRepository.Checked checked = switch (answer) {
            case NO_ANSWER -> BorgRepository.check(new BorgRepository.Settings("bg1-row", SERVER,
                new BorgAddress("root", repositories.host(), 1, path), hostKey,
                Objects.requireNonNull(testKey).privateKey(), null, null, null), OutboundUrlGuard.ANY_ADDRESS);
            case NO_BORG -> check("noborg", path, null, null);
            case PATH_REFUSED -> check("root", BorgServer.OTHER + "/x-" + tag, null, null);
            case AUTHENTICATED_ONLY, KEY_NEEDED -> check("root", path, passphrase, null);
            case WRONG_PASSPHRASE -> check("root", path, "wrong-" + tag, null);
            case ANOTHER_REPOSITORY -> check("root", path, passphrase, "0".repeat(64));
            // Another key confirmed than the server's: the sign-in itself refuses it, nothing is scanned.
            case KEY_CHANGED -> BorgRepository.check(new BorgRepository.Settings("bg1-row", SERVER,
                BorgAddress.parse(repositories.address("root", path)),
                SshKeyPair.generate("bg1-other").publicKey().fileLine(), Objects.requireNonNull(testKey).privateKey(),
                null, null, null), OutboundUrlGuard.ANY_ADDRESS);
            default -> check("root", path, null, null);
        };
        StorageCheck check = checked.check();
        AccessContext operator = TenantConduits.operator();
        List<String> said = new ArrayList<>();
        for (StorageCheck.Step step : check.steps()) {
            said.add((step.passed() ? "ok " : "FAILED ") + operator.text(step.words())
                + (step.detail() == null ? "" : " / " + operator.text(step.detail())));
        }
        System.out.println("BG1 TEST " + answer + ": " + check.diagnostic() + "\n  " + String.join("\n  ", said));
        assertThat(check.steps().getLast().words().key()).as("the last step, in its words: " + said)
            .isEqualTo(answer.step);
        assertThat(check.problem()).as("the problem: " + check.diagnostic()).isEqualTo(answer.problem);
        assertThat(check.steps().subList(0, check.steps().size() - 1)).as("every step before it passed: " + said)
            .allMatch(StorageCheck.Step::passed);
        assertThat(repositories.snapshot("/repos")).as("THE ASSERTION: the Test wrote nothing").isEqualTo(before);
        if (answer == Answer.KEY_CHANGED) {
            assertThat(operator.text(Objects.requireNonNull(check.steps().getLast().detail())))
                .as("the key the server showed instead, as ssh named it")
                .contains(BorgRepository.fingerprintOf(Objects.requireNonNull(hostKey)));
        }
        if (answer == Answer.OTHER_FILES) {
            // The Save is what refuses a folder holding files, and it changes nothing in it.
            Throwable thrown = catchThrowable(() -> BorgRepository.save(new BorgRepository.Settings("bg1-row", SERVER,
                BorgAddress.parse(repositories.address("root", path)), hostKey,
                Objects.requireNonNull(testKey).privateKey(), null, null, null), OutboundUrlGuard.ANY_ADDRESS));
            assertThat(thrown).as("the Save refuses a folder holding files")
                .isInstanceOf(BorgRepository.BorgRefusal.class);
            BorgRepository.BorgRefusal refused = (BorgRepository.BorgRefusal) thrown;
            assertThat(refused.check().problem()).isEqualTo(BorgStorageProblem.NOT_A_REPOSITORY);
            assertThat(Objects.requireNonNull(refused.check().failedStep()).words().key())
                .isEqualTo("borg_step_not_a_repository");
            List<StorageCheck.Step> saidAgain = refused.check().steps();
            assertThat(saidAgain.subList(0, saidAgain.size() - 1)).as("said as the Test's checks before it")
                .isEqualTo(check.steps().subList(0, check.steps().size() - 1));
            assertThat(saidAgain.getLast().words().key()).as("the one that stopped the Save, in place of its last")
                .isEqualTo("borg_step_not_a_repository");
            assertThat(refused.wroteNothing()).as("an occupied folder refuses before anything is made").isTrue();
            assertThat(repositories.snapshot("/repos")).as("and leaves it as it was").isEqualTo(before);
        }
    }

    @Test
    void aRepositoryIsAddedCreatedShownAndAttachedByToolAlone() throws Exception {
        BorgServer repositories = server();
        String tag = McpCalls.letters();
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        AccessContext operator = TenantConduits.operator();
        String name = "bg1 offsite " + tag;
        String path = BorgServer.ALLOWED + "/made-" + tag;
        String address = repositories.address("root", path);
        try (PrivateNetworkBootFixture ignored = new PrivateNetworkBootFixture()) {
            PrivateNetworkBootFixture.declare(StorageKinds.PRIVATE_NETWORKS, true);

            // 1. The address alone, no pending key yet: the server's key is asked to be confirmed, nothing is saved.
            BorgKeys.taken(BorgKeys.pendingPrivateKey());
            McpHttpSession.Answer asked = admin.call("backup_target_set", Map.of("name", name, "kind", "borg",
                "private_addresses_allowed", true, "settings", Map.of("address", address)));
            System.out.println("BG1 STEP 1: " + asked.text());
            assertThat(asked.error()).as("step 1: " + asked.text()).isTrue();
            assertThat(asked.text()).as("step 1: the key to confirm").contains(HostKeys.keyLineOf(
                Objects.requireNonNull(hostKey)).split(" ")[1]);
            assertThat(named(name)).as("step 1: nothing saved").isNull();
            // 1b. A server named by an IPv6 address, in brackets or not, is refused saying what to give instead.
            for (String ipv6 : List.of("ssh://root@2001:db8::5/./x", "ssh://root@[2001:db8::5]:2222/x")) {
                assertThat(admin.call("backup_target_set", Map.of("name", name, "kind", "borg", "settings",
                    Map.of("address", ipv6))).text()).as("step 1b: " + ipv6)
                    .contains("over IPv4 only. Give the server's host name or its IPv4 address");
            }


            // 2. Confirmed, but Hohenheim's key is not let in yet: refused, saying which key to add.
            McpHttpSession.Answer refused = admin.call("backup_target_set", Map.of("name", name, "kind", "borg",
                "private_addresses_allowed", true, "settings", Map.of("address", address, "host_key", hostKey)));
            // The key both refused saves made and named outlives their rollbacks: it is the pending one now.
            String pending = BorgKeys.pendingPublicKey().fileLine();
            System.out.println("BG1 STEP 2: " + refused.text());
            assertThat(refused.error()).as("step 2: " + refused.text()).isTrue();
            assertThat(refused.text()).as("step 2: in the board's words, with the key to add")
                .contains("The repository's server refused Hohenheim's key").contains(pending.split(" ")[1]);
            assertThat(named(name)).as("step 2: nothing saved").isNull();

            // 3. The key let in: Save creates the repository with a passphrase of eight words, keeps the key and the
            //    passphrase encrypted, and takes the pending key out.
            repositories.authorize(pending);
            McpHttpSession.Answer saved = admin.call("backup_target_set", Map.of("name", name, "kind", "borg",
                "private_addresses_allowed", true, "settings", Map.of("address", address, "host_key", hostKey)));
            System.out.println("BG1 STEP 3: " + saved.text());
            assertThat(saved.error()).as("step 3: " + saved.text()).isFalse();
            Row storage = Objects.requireNonNull(named(name), "step 3: saved");
            int id = storage.get(BackupTargetModel.ID);
            Map<String, Object> repository = RawValues.map(storage.get(BackupTargetModel.REPOSITORY));
            assertThat(repository).as("step 3: what it read back").containsKeys(BorgRepository.ID,
                BorgRepository.CREATED_AT).containsEntry(BorgRepository.MODE, "repokey");
            String stored = String.join("", StackServiceSecretsTest.rawColumn(
                "SELECT settings FROM backup_targets WHERE id = ?", id));
            assertThat(stored).as("step 3: no repository key stored in the clear").doesNotContain("BORG_KEY")
                .doesNotContain("PRIVATE KEY");
            Row identity = Models.get(ControllerIdentityModel.class).findById(ControllerIdentity.recordId());
            assertThat(identity == null ? null : identity.get(ControllerIdentityModel.NEXT_REPOSITORY_KEY))
                .as("step 3: the pending key was taken").isNull();
            String code = McpCalls.code(BackupTargetModel.MODEL_ID, id, operator);
            String read = admin.call("read", Map.of("codes", List.of(code))).text();
            assertThat(read).as("step 3: a read shows no key").doesNotContain("BORG_KEY")
                .doesNotContain("PRIVATE KEY").contains(address);

            // 4. Never shown: the dashboard says so. The sheet, downloaded once, holds what opens the repository
            //    without Hohenheim, and the item goes.
            assertThat(attention(operator, name)).as("step 4: never shown, before the sheet").isTrue();
            HttpResponse<String> sheet = adminGet("/" + HohenheimSlugs.ADMIN + "/" + HohenheimSlugs.BACKUP_TARGETS
                + "/" + id + "/borg-sheet");
            assertThat(sheet.statusCode()).as("step 4: downloaded").isEqualTo(200);
            Matcher sheetPassphrase = Pattern.compile("Passphrase: (\\S+)").matcher(sheet.body());
            assertThat(sheetPassphrase.find()).as("step 4: the sheet names the passphrase").isTrue();
            String passphrase = sheetPassphrase.group(1);
            System.out.println("BG1 STEP 4 SHEET:\n" + sheet.body().replace(passphrase, "<passphrase>")
                .replaceAll("(?s)BORG_KEY.*", "<key>"));
            assertThat(passphrase).as("step 4: eight words").matches(EIGHT_WORDS);
            assertThat(sheet.body()).as("step 4: the sheet").contains("Address: " + address,
                "borg list " + address, "borg extract " + address + "::", HostKeys.keyLineOf(hostKey),
                "BORG_KEY " + repository.get(BorgRepository.ID));
            assertThat(stored).as("step 4: the passphrase is not stored in the clear").doesNotContain(passphrase);
            assertThat(read).as("step 4: a read never shows it").doesNotContain(passphrase);
            assertThat(saved.text()).as("step 4: nor the Save's answer").doesNotContain(passphrase);
            assertThat(attention(operator, name)).as("step 4: shown, the item went").isFalse();
            assertThat(reveal(operator, HohenheimSecrets.BORG_PASSPHRASE, id, "passphrase"))
                .as("step 4: the reveal shows the same passphrase").isEqualTo(passphrase);
            assertThat(reveal(operator, HohenheimSecrets.BORG_REPOSITORY_KEY, id, "repository_key"))
                .as("step 4: and the key").startsWith("BORG_KEY " + repository.get(BorgRepository.ID));

            // 5. A fresh client with the sheet's address and passphrase alone (no key, no cache) opens it.
            String identityKey = String.valueOf(BorgStorageKind.textOf(RawValues.map(Objects.requireNonNull(
                named(name)).get(BackupTargetModel.SETTINGS)).get("private_key")));
            BorgHelper.Outcome opened = BorgHelper.run(SERVER, BorgAddress.parse(address),
                InetAddress.getByName(repositories.host()), new BorgHelper.Secrets(identityKey, hostKey,
                    passphrase, null), List.of("list", "--json", BorgHelper.REPOSITORY), WAIT);
            assertThat(opened.exitCode()).as("step 5: opened, " + opened.errors()).isZero();
            assertThat(opened.output()).as("step 5: the same repository").contains(String.valueOf(
                repository.get(BorgRepository.ID)));

            // 6. The storage's Test passes.
            McpHttpSession.Answer tested = admin.call("test", Map.of("code", code));
            assertThat(tested.text()).as("step 6: " + tested.text()).contains("test: passed");

            // 7. An existing repository with its passphrase is attached, and nothing in it changes.
            String existing = BorgServer.ALLOWED + "/existing-" + tag;
            assertThat(borg(existing, "kept-" + tag, "init", "--encryption", "repokey", BorgHelper.REPOSITORY)
                .exitCode()).as("step 7: setup").isZero();
            assertThat(borg(existing, "kept-" + tag, "create", BorgHelper.ARCHIVE_PREFIX + "before", "/etc/hostname")
                .exitCode()).as("step 7: setup, one archive").isZero();
            String unchanged = repositories.snapshot(existing);
            repositories.authorize(BorgKeys.pendingPublicKey().fileLine());
            String attachedName = "bg1 attached " + tag;
            McpHttpSession.Answer attached = admin.call("backup_target_set", Map.of("name", attachedName, "kind",
                "borg", "private_addresses_allowed", true, "settings", Map.of("address",
                    repositories.address("root", existing), "host_key", hostKey, "passphrase", "kept-" + tag)));
            System.out.println("BG1 STEP 7: " + attached.text());
            assertThat(attached.error()).as("step 7: " + attached.text()).isFalse();
            Row attachedRow = Objects.requireNonNull(named(attachedName), "step 7: saved");
            assertThat(RawValues.map(attachedRow.get(BackupTargetModel.REPOSITORY))).as("step 7: attached")
                .containsKey(BorgRepository.ATTACHED_AT).doesNotContainKey(BorgRepository.CREATED_AT);
            assertThat(repositories.snapshot(existing)).as("step 7: THE ASSERTION, nothing in it changed")
                .isEqualTo(unchanged);
            assertThat(reveal(operator, HohenheimSecrets.BORG_PASSPHRASE, attachedRow.get(BackupTargetModel.ID),
                "passphrase")).as("step 7: its passphrase kept").isEqualTo("kept-" + tag);

            // 8. A Save whose key export fails right after it created the repository: refused, nothing saved, and
            //    the passphrase it made was stored before the repository existed ...
            String halfMade = BorgServer.ALLOWED + "/half-" + tag;
            String halfAddress = repositories.address("root", halfMade);
            String halfName = "bg1 half " + tag;
            repositories.authorizeUntilMade(BorgKeys.pendingPublicKey().fileLine(), halfMade, tag);
            McpHttpSession.Answer unread = admin.call("backup_target_set", Map.of("name", halfName, "kind", "borg",
                "private_addresses_allowed", true, "settings", Map.of("address", halfAddress, "host_key", hostKey)));
            System.out.println("BG1 STEP 8: " + unread.text());
            assertThat(unread.error()).as("step 8: refused, " + unread.text()).isTrue();
            assertThat(unread.text()).as("step 8: in words, saying the passphrase is kept")
                .contains("The repository was created, but its key or id could not be read back")
                .contains("Hohenheim kept the passphrase it made for it");
            assertThat(named(halfName)).as("step 8: nothing saved").isNull();
            repositories.exec("test", "-e", halfMade + "/config");
            String keptPassphrase = BorgKeys.heldPassphrase(BorgAddress.parse(halfAddress));
            assertThat(keptPassphrase).as("step 8: THE ASSERTION, the passphrase is kept").matches(EIGHT_WORDS);

            // 9. ... so the next Save of the same address, given no passphrase, attaches it with that passphrase,
            //    and the kept passphrase is taken.
            repositories.release(tag);
            McpHttpSession.Answer again = admin.call("backup_target_set", Map.of("name", halfName, "kind", "borg",
                "private_addresses_allowed", true, "settings", Map.of("address", halfAddress, "host_key", hostKey)));
            System.out.println("BG1 STEP 9: " + again.text());
            assertThat(again.error()).as("step 9: " + again.text()).isFalse();
            Row halfRow = Objects.requireNonNull(named(halfName), "step 9: saved");
            assertThat(RawValues.map(halfRow.get(BackupTargetModel.REPOSITORY))).as("step 9: attached")
                .containsKey(BorgRepository.ATTACHED_AT).containsEntry(BorgRepository.MODE, "repokey");
            assertThat(reveal(operator, HohenheimSecrets.BORG_PASSPHRASE, halfRow.get(BackupTargetModel.ID),
                "passphrase")).as("step 9: with the passphrase made before the repository").isEqualTo(keptPassphrase);
            assertThat(again.text() + unread.text()).as("step 9: no answer names it")
                .doesNotContain(Objects.requireNonNull(keptPassphrase));
            assertThat(BorgKeys.heldPassphrase(BorgAddress.parse(halfAddress))).as("step 9: taken").isNull();
        } finally {
            for (String made : List.of(name, "bg1 attached " + tag, "bg1 half " + tag)) {
                Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(made)).delete();
            }
        }
    }

    @Test
    void aServerWithoutBorgIsPreparedByOneRunAndASaveHoldsNoWriterMeanwhile() throws Exception {
        BorgServer repositories = server();
        String tag = McpCalls.letters();
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        AccessContext operator = TenantConduits.operator();
        String name = "bi1 first " + tag;
        String path = BorgServer.ALLOWED + "/first-" + tag;
        String address = repositories.address("root", path);
        Map<String, Object> asked = Map.of("name", name, "kind", "borg", "private_addresses_allowed", true,
            "settings", Map.of("address", address, "host_key", Objects.requireNonNull(hostKey)));
        // The image of this process only, under a repository of its own: the real one stays for every other process.
        String image = "hohenheim-borg-bi1:" + tag.toLowerCase(Locale.ROOT);
        try (PrivateNetworkBootFixture ignored = new PrivateNetworkBootFixture();
             BorgImage.Replacement absent = BorgImage.replaceReferenceForTesting(image)) {
            PrivateNetworkBootFixture.declare(StorageKinds.PRIVATE_NETWORKS, true);
            BorgKeys.taken(BorgKeys.pendingPrivateKey());
            repositories.authorizeHeldOnceMade(BorgKeys.pendingPublicKey().fileLine(), path, tag);
            assertThat(BorgImage.present(SERVER)).as("setup: this server lacks the image").isFalse();

            // 1. Two Saves at once on a server without Borg's image: each is answered at once, in words naming the
            //    ONE run that prepares Borg there and about how long it takes; nothing is saved.
            CompletableFuture<McpHttpSession.Answer> other = CompletableFuture.supplyAsync(() -> admin.call(
                "backup_target_set", asked));
            long asking = System.nanoTime();
            McpHttpSession.Answer first = admin.call("backup_target_set", asked);
            long answeredIn = millisSince(asking);
            McpHttpSession.Answer second = other.get(1, TimeUnit.MINUTES);
            System.out.println("BI1 STEP 1 (" + answeredIn + " ms): " + first.text() + "\n  " + second.text());
            assertThat(first.error()).as("step 1: refused, " + first.text()).isTrue();
            assertThat(first.text()).as("step 1: in words").contains("Hohenheim first prepares Borg on")
                .contains("about " + BorgImage.minutes() + " minutes").contains("do the same again");
            Matcher coded = Pattern.compile("\\b(RUN[0-9]+)\\b").matcher(first.text());
            assertThat(coded.find()).as("step 1: the run's code").isTrue();
            String run = coded.group(1);
            assertThat(second.error()).as("step 1: the other refused too, " + second.text()).isTrue();
            assertThat(second.text()).as("step 1: naming the same run").contains(run);
            assertThat(answeredIn).as("step 1: answered at once, the image not built in the call").isLessThan(10_000);
            assertThat(named(name)).as("step 1: nothing saved").isNull();

            // 2. The run builds the image on the server and ends saying so.
            String server = String.valueOf(HostModel.localHostId());
            OperationRun prepared = Retry.of(Backoff.fixed(Duration.ofSeconds(1)), 600).run(() -> {
                for (OperationRun each : OperationRuns.recentFor(SubjectType.record(HostModel.REF), server, 10,
                        operator)) {
                    if (run.equals(RecordCodes.code(OperationRunModel.MODEL_ID, String.valueOf(each.id()), operator))) {
                        if (each.endedAt() == null) {
                            throw new IOException(run + " still prepares Borg");
                        }
                        return each;
                    }
                }
                throw new IOException("no run " + run + " on the server");
            });
            System.out.println("BI1 STEP 2: " + prepared.status() + ", " + (prepared.outcome() == null ? null
                : operator.text(prepared.outcome())));
            assertThat(prepared.status()).as("step 2: it succeeded").isEqualTo(OperationRunStatus.SUCCEEDED);
            assertThat(operator.text(Objects.requireNonNull(prepared.outcome()))).as("step 2: in words")
                .startsWith("Borg is prepared on");
            assertThat(BorgImage.present(SERVER)).as("step 2: the image is there").isTrue();

            // 3. The same call again saves. Held by the repository's server between its borg init and its key's
            //    export, the Save holds no writer: the passphrase it made is committed before the repository
            //    existed, so a Hohenheim dying here leaves it, and another writer saves within a second.
            CompletableFuture<McpHttpSession.Answer> saving = CompletableFuture.supplyAsync(() -> admin.call(
                "backup_target_set", asked));
            Retry.of(Backoff.fixed(Duration.ofMillis(500)), 600).run(() -> repositories.exec("test", "-e",
                "/run/bg1-held-" + tag));
            repositories.exec("test", "-e", path + "/config");
            String made = BorgKeys.heldPassphrase(BorgAddress.parse(address));
            assertThat(made).as("step 3: THE ASSERTION, the passphrase is committed while the Save runs")
                .matches(EIGHT_WORDS);
            long writing = System.nanoTime();
            int written = Models.get(HostModel.class).find().where(HostModel.NAME.eq(SERVER))
                .assign(HostModel.NAME, SERVER).updateAll();
            long wroteIn = millisSince(writing);
            System.out.println("BI1 STEP 3: another writer saved in " + wroteIn + " ms");
            assertThat(written).as("step 3: it wrote its row").isEqualTo(1);
            assertThat(wroteIn).as("step 3: THE ASSERTION, within a second while the Save runs").isLessThan(1000);
            repositories.release(tag);
            McpHttpSession.Answer saved = saving.get(5, TimeUnit.MINUTES);
            System.out.println("BI1 STEP 3: " + saved.text());
            assertThat(saved.error()).as("step 3: " + saved.text()).isFalse();
            Row storage = Objects.requireNonNull(named(name), "step 3: saved");
            assertThat(RawValues.map(storage.get(BackupTargetModel.REPOSITORY))).as("step 3: created")
                .containsKey(BorgRepository.CREATED_AT).containsEntry(BorgRepository.MODE, "repokey");
            assertThat(reveal(operator, HohenheimSecrets.BORG_PASSPHRASE, storage.get(BackupTargetModel.ID),
                "passphrase")).as("step 3: with the passphrase committed before it").isEqualTo(made);
            assertThat(BorgKeys.heldPassphrase(BorgAddress.parse(address))).as("step 3: taken").isNull();
        } finally {
            Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(name)).delete();
            try {
                new HostService().clientFor(SERVER).removeImage(image, true);
            } catch (IOException absent) {
                // never built
            }
        }
    }

    @Test
    void twoHelpersAtOnceNeverShareTheRepositoryLock() throws Exception {
        BorgServer repositories = server();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        String path = BorgServer.ALLOWED + "/two-" + tag;
        String passphrase = "two-" + tag;
        assertThat(borg(path, passphrase, "init", "--encryption", "repokey", BorgHelper.REPOSITORY).exitCode())
            .as("setup").isZero();

        // 1. One helper holds the repository's lock (as a writer does) ...
        AtomicReference<BorgHelper.Outcome> held = new AtomicReference<>();
        SqlDatasource datasource = APP.database();
        CompletableFuture<Void> holder = CompletableFuture.runAsync(ExecutionContext.wrap(() -> Db.run(datasource,
            () -> {
                try {
                    held.set(borg(path, passphrase, "with-lock", BorgHelper.REPOSITORY, "sleep", "12"));
                } catch (IOException failed) {
                    throw new UncheckedIOException(failed);
                }
            })));
        Retry.of(Backoff.fixed(Duration.ofMillis(200)), 150)
            .run(() -> repositories.exec("test", "-e", path + "/lock.exclusive"));

        // 2. ... and a second, with a host id of its own, is refused instead of writing beside it.
        BorgHelper.Outcome second = borg(path, passphrase, "create", "--lock-wait", "1",
            BorgHelper.ARCHIVE_PREFIX + "second", "/etc/hostname");
        System.out.println("BG1 TWO HELPERS: second exited " + second.exitCode() + ": " + second.errors());
        assertThat(second.exitCode()).as("step 2: THE ASSERTION, refused for the lock (73): " + second.errors())
            .isEqualTo(73);
        holder.get();
        assertThat(Objects.requireNonNull(held.get()).exitCode()).as("step 2: the first ended well").isZero();

        // 3. The repository is clean, holds no archive of the refused one, and takes the next writer.
        BorgHelper.Outcome checked = borg(path, passphrase, "check", BorgHelper.REPOSITORY);
        assertThat(checked.exitCode()).as("step 3: borg check is clean: " + checked.errors()).isZero();
        assertThat(borg(path, passphrase, "list", "--short", BorgHelper.REPOSITORY).output())
            .as("step 3: nothing of the refused one").doesNotContain("second");
        assertThat(borg(path, passphrase, "create", BorgHelper.ARCHIVE_PREFIX + "after", "/etc/hostname")
            .exitCode()).as("step 3: the next writer").isZero();
        assertThat(borg(path, passphrase, "extract", "--dry-run", BorgHelper.ARCHIVE_PREFIX + "after").exitCode())
            .as("step 3: and its archive extracts").isZero();
    }

    /**
     * An app's folders to the repository (design BG0 module 2): two kept folders and one not kept, held at one
     * instant and read by a helper on the app's own server; a change of one file sends only that; the keep rule
     * removes exactly what it names; a backup removed outside Hohenheim is GONE and one of Hohenheim's name without a
     * row is found; one backup deleted by a person.
     */
    @Test
    void anAppsFoldersGoToTheRepositoryAndAreFoundKeptAndRemoved() throws Exception {
        long began = System.nanoTime();
        server();
        Attached world = attach("apps");
        String path = world.path();
        String passphrase = world.passphrase();
        String name = world.name();
        int storageId = world.storageId();
        int app = world.app();
        Path root = world.root();
        McpHttpSession admin = world.admin();
        AccessContext operator = TenantConduits.operator();
        System.out.println("BG2C COST apps attached: " + millisSince(began) + " ms");
        try {
            Path data = Path.of(InstanceVolumes.hostPathFor(app, "data"));
            InstanceBackups backups = new InstanceBackups();

            // 1. A backup: COMPLETE once the repository's list names its archive by the id Borg gave it; the two
            //    kept folders are in it, the one not kept is not, and no copy of a folder is left beside it.
            Recorded run = new Recorded(false);
            Row first = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(
                backups.backupNow(app, run)));
            String firstName = first.get(InstanceBackupModel.REMOTE_KEY);
            Map<String, Object> firstSummary = RawValues.map(first.get(InstanceBackupModel.SUMMARY));
            System.out.println("BG2 STEP 1 (" + millisSince(began) + " ms): " + firstName + " " + firstSummary + " "
                + run.lines);
            assertThat((String) first.get(InstanceBackupModel.STATUS)).as("step 1").isEqualTo("complete");
            assertThat(firstName).as("step 1: our name").matches("hohenheim-" + ControllerIdentity.token()
                + "-AP[0-9]+-[0-9]{8}T[0-9]{6}Z-" + first.get(InstanceBackupModel.ID));
            assertThat(firstSummary).as("step 1: what Borg gave").containsKeys(InstanceBackupModel.SUMMARY_ARCHIVE_ID,
                InstanceBackupModel.SUMMARY_ADDED_BYTES, InstanceBackupModel.SUMMARY_FILES)
                .doesNotContainKey(InstanceBackupModel.SUMMARY_RUN);
            String listed = borg(path, passphrase, "list", "--short", BorgHelper.ARCHIVE_PREFIX + firstName).output();
            assertThat(listed).as("step 1: the archive's files").contains("hohenheim/manifest.json",
                "data/data/notes.txt", "data/logs/app.log").doesNotContain("data/cache");
            assertThat(borg(path, passphrase, "extract", "--stdout", BorgHelper.ARCHIVE_PREFIX + firstName,
                "data/data/notes.txt").output()).as("step 1: its content").isEqualTo("one");
            assertThat(run.lines.stream().filter(line -> line.startsWith("done: ") || line.startsWith("undone: ")
                || line.equals("skipped")).toList()).as("step 1: the run's four steps, each done").hasSize(4)
                .allMatch(line -> line.startsWith("done: "));
            assertThat(run.lines).as("step 1: and its outcome, naming the backup").anyMatch(line -> line.startsWith(
                "outcome: ") && line.endsWith(" The backup is " + RecordCodes.codeUnjudged(InstanceBackupModel.MODEL_ID,
                    String.valueOf((Object) first.get(InstanceBackupModel.ID))) + "."));
            assertThat(heldCopies(root)).as("step 1: no copy left").isEmpty();
            assertThat(firstSummary.toString() + first.get(InstanceBackupModel.ERROR)).as("step 1: no secret")
                .doesNotContain(passphrase);

            // 2. One file changed: only that is added.
            Files.writeString(data.resolve("notes.txt"), "two");
            Row second = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(
                backups.backupNow(app)));
            long firstAdded = ((Number) firstSummary.get(InstanceBackupModel.SUMMARY_ADDED_BYTES)).longValue();
            long secondAdded = ((Number) RawValues.map(second.get(InstanceBackupModel.SUMMARY))
                .get(InstanceBackupModel.SUMMARY_ADDED_BYTES)).longValue();
            System.out.println("BG2 STEP 2: added " + firstAdded + " then " + secondAdded);
            assertThat(secondAdded).as("step 2: only the change is added").isLessThan(firstAdded);
            assertThat(borg(path, passphrase, "extract", "--stdout", BorgHelper.ARCHIVE_PREFIX
                + second.get(InstanceBackupModel.REMOTE_KEY), "data/data/notes.txt").output()).isEqualTo("two");

            // 3. One daily: the next backup removes exactly what the rule named before it, the two of today.
            assertThat(admin.call("backup_target_set", Map.of("code", McpCalls.code(BackupTargetModel.MODEL_ID,
                storageId, operator), "settings", Map.of("keep_daily", 1))).error()).as("step 3: set").isFalse();
            List<Object> named = new ArrayList<>();
            for (Row row : BorgBackups.removedByNext(Objects.requireNonNull(named(name)), app, Now.instant())) {
                named.add(row.get(InstanceBackupModel.ID));
            }
            assertThat(named).as("step 3: what the next backup removes")
                .containsExactly(first.get(InstanceBackupModel.ID), second.get(InstanceBackupModel.ID));
            int third = backups.backupNow(app);
            assertThat(archives(path, passphrase)).as("step 3: THE ASSERTION, only the named are gone")
                .containsExactly(String.valueOf((Object) Objects.requireNonNull(Models.get(InstanceBackupModel.class)
                    .findById(third)).get(InstanceBackupModel.REMOTE_KEY)));
            assertThat(Models.get(InstanceBackupModel.class).findById(first.get(InstanceBackupModel.ID))).isNull();

            // 4. An archive removed outside Hohenheim is GONE at the next whole read, and one of Hohenheim's name
            //    without a row is found; the keep rule removes neither.
            String thirdName = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(third))
                .get(InstanceBackupModel.REMOTE_KEY);
            String code = Objects.requireNonNull(RecordCodes.codeUnjudged(InstanceModel.MODEL_ID,
                String.valueOf(app)));
            String foundName = "hohenheim-" + ControllerIdentity.token() + "-" + code + "-20261201T000000Z-999999";
            assertThat(borg(path, passphrase, "delete", BorgHelper.ARCHIVE_PREFIX + thirdName).exitCode()).isZero();
            assertThat(borg(path, passphrase, "create", BorgHelper.ARCHIVE_PREFIX + foundName, "/etc/hostname")
                .exitCode()).isZero();
            int fourth = backups.backupNow(app);
            Row gone = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(third));
            assertThat((String) gone.get(InstanceBackupModel.STATUS)).as("step 4: gone").isEqualTo("gone");
            assertThat(operator.text(Objects.requireNonNull(StoredRefusalWords.read(gone.get(
                InstanceBackupModel.ERROR))))).as("step 4: in the board's words")
                .isEqualTo("Not in the repository any more. Hohenheim did not remove it.");
            Row found = Objects.requireNonNull(Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.REMOTE_KEY.eq(foundName)).first(), "step 4: found");
            assertThat(RawValues.map(found.get(InstanceBackupModel.SUMMARY))).as("step 4: found")
                .containsEntry(InstanceBackupModel.SUMMARY_FOUND, true);
            assertThat((Integer) found.get(InstanceBackupModel.INSTANCE_ID)).as("step 4: its app").isEqualTo(app);
            assertThat(archives(path, passphrase)).as("step 4: the keep rule left the found one")
                .contains(foundName);

            // 5. A person deletes one backup: its archive goes, then its row; append-only refuses it.
            assertThat(admin.call("backup_target_set", Map.of("code", McpCalls.code(BackupTargetModel.MODEL_ID,
                storageId, operator), "settings", Map.of("append_only", true))).error()).isFalse();
            assertThat(catchThrowable(() -> backups.delete(found.get(InstanceBackupModel.ID))))
                .as("step 5: append-only removes nothing").isInstanceOf(Violations.class);
            assertThat(archives(path, passphrase)).contains(foundName);
            assertThat(admin.call("backup_target_set", Map.of("code", McpCalls.code(BackupTargetModel.MODEL_ID,
                storageId, operator), "settings", Map.of("append_only", false))).error()).isFalse();
            backups.delete(found.get(InstanceBackupModel.ID));
            assertThat(archives(path, passphrase)).as("step 5: deleted").doesNotContain(foundName)
                .contains(String.valueOf((Object) Objects.requireNonNull(Models.get(InstanceBackupModel.class)
                    .findById(fourth)).get(InstanceBackupModel.REMOTE_KEY)));

            // 6. Its nightly schedule on this Borg storage, every complete backup two days old: told overdue once;
            //    a backup to the repository is told once as having come, the mark cleared (CheckBackupsDue).
            int nightly = BackupLaneFixture.schedule(app, "bg6 nightly", StepFailurePolicy.ABORT, false);
            Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(nightly))
                .assign(RecordScheduleModel.CREATED_AT, Now.instant().minus(Duration.ofDays(3))).updateAll();
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(app))
                .assign(InstanceBackupModel.CREATED_AT, Now.instant().minus(Duration.ofDays(2)))
                .assign(InstanceBackupModel.FINISHED_AT, Now.instant().minus(Duration.ofDays(2))).updateAll();
            assertThat(CheckBackupsDue.sweep(Now.instant()).toldApps()).as("step 6: THE ASSERTION, told overdue")
                .contains(app);
            assertThat(CheckBackupsDue.sweep(Now.instant()).toldApps()).as("step 6: once").doesNotContain(app);
            backups.backupNow(app);
            assertThat(CheckBackupsDue.sweep(Now.instant()).onTimeApps()).as("step 6: told it came").contains(app);
            assertThat((Object) Objects.requireNonNull(Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.ID.eq(app)).first()).get(InstanceModel.BACKUP_OVERDUE_AT))
                .as("step 6: the mark cleared").isNull();
            Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(nightly))
                .assign(RecordScheduleModel.ENABLED, false).updateAll();
            System.out.println("BG2C COST anAppsFoldersGoToTheRepositoryAndAreFoundKeptAndRemoved: "
                + millisSince(began) + " ms");
        } finally {
            detach(world);
        }
    }

    /**
     * The care of a repository (design BG0 module 6): read back whole while none ran this month, then its structure
     * checked; a check that comes to stand before a waiting backup gives way at once and says so without a verdict,
     * the backup holding its turn seconds after; a byte changed in the repository is damage, said on the dashboard;
     * Borg's cache of it is measured per server, and a cache of a repository no storage names is removed.
     */
    @Test
    void aRepositoryIsReadBackCheckedGivesWayToABackupAndIsFoundDamaged() throws Exception {
        long began = System.nanoTime();
        server();
        Attached world = attach("checks");
        try {
            String name = world.name();
            new InstanceBackups().backupNow(world.app());
            BorgAddress address = BorgAddress.parse(server().address("root", world.path()));

            // 1. None ran: the read-back is due first, and reads every backup back sound; it checked the structure too.
            Row storage = Objects.requireNonNull(named(name));
            assertThat(BorgChecks.dueAt(BorgChecks.factsOf(storage), Now.instant())).as("step 1: due")
                .isEqualTo(BorgChecks.Kind.READ_BACK);
            BorgChecks.Facts read = BorgChecks.checkDue(storage, Now.instant());
            System.out.println("BG6 STEP 1 (" + millisSince(began) + " ms): " + read);
            assertThat(List.of(verdictOf(read.readBack()), verdictOf(read.checked()),
                String.valueOf(read.unfinished())))
                .as("step 1: THE ASSERTION, read back sound").containsExactly("SOUND", "SOUND", "null");

            // 2. This month's read-back ran: the structure is what is due now, and it is sound.
            assertThat(BorgChecks.dueAt(read, Now.instant())).as("step 2: due").isEqualTo(BorgChecks.Kind.STRUCTURE);
            BorgChecks.Facts checked = BorgChecks.check(Objects.requireNonNull(named(name)),
                BorgChecks.Kind.STRUCTURE, Now.instant());
            assertThat(verdictOf(checked.checked())).as("step 2: sound").isEqualTo("SOUND");

            // 3. A check queued behind a reader, a backup's turn queued behind the check: the check gets its turn,
            //    gives way at its first look, and the backup has the repository seconds after the reader let go.
            CountDownLatch holding = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CompletableFuture<Void> reader = CompletableFuture.runAsync(() -> BorgRuns.reading(address, () -> {
                holding.countDown();
                try {
                    release.await();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            assertThat(holding.await(1, TimeUnit.MINUTES)).as("step 3: the reader holds").isTrue();
            AtomicReference<BorgChecks.Facts> cut = new AtomicReference<>();
            SqlDatasource datasource = APP.database();
            CompletableFuture<Void> check = CompletableFuture.runAsync(ExecutionContext.wrap(() -> Db.run(datasource,
                () -> cut.set(BorgChecks.check(Objects.requireNonNull(named(name)), BorgChecks.Kind.STRUCTURE,
                    Now.instant())))));
            Retry.of(Backoff.fixed(Duration.ofMillis(50)), 600).run(() -> {
                if (BorgRuns.waiting(address) < 1) {
                    throw new IOException("the check does not wait yet");
                }
                return null;
            });
            AtomicReference<Long> turn = new AtomicReference<>();
            CompletableFuture<Void> backup = CompletableFuture.runAsync(() -> BorgRuns.writing(address, () -> {
                turn.set(System.nanoTime());
                return null;
            }));
            Retry.of(Backoff.fixed(Duration.ofMillis(50)), 600).run(() -> {
                if (BorgRuns.waiting(address) < 2) {
                    throw new IOException("the backup does not wait yet");
                }
                return null;
            });
            long released = System.nanoTime();
            release.countDown();
            reader.get(1, TimeUnit.MINUTES);
            check.get(2, TimeUnit.MINUTES);
            backup.get(2, TimeUnit.MINUTES);
            long held = (Objects.requireNonNull(turn.get()) - released) / 1_000_000;
            BorgChecks.Facts gaveWay = Objects.requireNonNull(cut.get());
            System.out.println("BG6 STEP 3: the backup's turn came " + held + " ms after the reader let go; "
                + gaveWay.unfinished());
            assertThat(List.of(String.valueOf(Objects.requireNonNull(gaveWay.unfinished()).outcome()),
                String.valueOf(gaveWay.unfinished().kind()), verdictOf(gaveWay.checked())))
                .as("step 3: THE ASSERTION, cut off, no verdict, the last one standing")
                .containsExactly("CUT_OFF", "STRUCTURE", "SOUND");
            assertThat(held).as("step 3: the backup held seconds, not the check's length").isLessThan(30_000L);

            // 4. A byte of the repository changed on its server: the structure check finds damage, the dashboard says
            //    it, and nothing is repaired.
            server().exec("sh", "-c", "f=$(ls -S " + world.path() + "/data/*/* | head -1); printf 'BG6BG6BG6' | dd"
                + " of=\"$f\" bs=1 seek=64 count=9 conv=notrunc 2>/dev/null");
            BorgChecks.Facts damaged = BorgChecks.check(Objects.requireNonNull(named(name)),
                BorgChecks.Kind.STRUCTURE, Now.instant());
            System.out.println("BG6 STEP 4: " + damaged);
            assertThat(damaged.damaged()).as("step 4: THE ASSERTION, damaged").isTrue();
            assertThat(Objects.requireNonNull(damaged.damage()).found()).as("step 4: Borg's words").isNotBlank();
            AccessContext operator = TenantConduits.operator();
            assertThat(AttentionCollector.collect()).as("step 4: on the dashboard")
                .anyMatch(item -> "borg_repository_damaged".equals(item.title().key())
                    && operator.text(item.title()).contains(name));

            // 5. Borg's cache of the repository is measured on this server; a cache of a repository no storage names
            //    is removed.
            DockerClient docker = new HostService().clientFor(SERVER);
            String orphan = ControllerScope.scoped("borg-cache-" + HostModel.localHostId() + "-bg6000000000000");
            docker.createVolume(orphan, Map.of());
            BorgChecks.sweepCaches(BorgChecks.saved());
            assertThat(BorgChecks.factsOf(Objects.requireNonNull(named(name))).cache()).as("step 5: measured")
                .containsKey(SERVER);
            assertThat(docker.listVolumes().stream().map(volume -> String.valueOf(((Map<?, ?>) volume).get("Name"))))
                .as("step 5: THE ASSERTION, the orphan cache removed").doesNotContain(orphan);
            System.out.println("BG6 COST checks: " + millisSince(began) + " ms");
        } finally {
            detach(world);
        }
    }

    /** @return a check's verdict by name, "null" for none */
    private static @NonNull String verdictOf(BorgChecks.@Nullable Ran ran) {
        return ran == null ? "null" : ran.verdict().name();
    }

    /**
     * The pinned Borg as its source tells it (BorgUpstream): nothing while it is as pinned and young, old past a year,
     * a newer 1.x said on the dashboard (a 2.0 beta never is), and a source that does not answer changing nothing.
     */
    @Test
    void thePinnedBorgIsToldWhenOldOrFollowedAndNothingWhileItsSourceIsSilent() throws Exception {
        assertThat(BorgUpstream.pinned()).as("step 1: the pin the image's Dockerfile declares")
            .isEqualTo(new BorgUpstream.Pinned("1.4.5", "borgbackup/borg"));
        String pinned = "[{\"tag_name\":\"2.0.0b25\",\"prerelease\":true,\"published_at\":\"2026-09-27T00:00:00Z\"},"
            + "{\"tag_name\":\"1.4.5\",\"prerelease\":false,\"published_at\":\"2026-07-19T10:00:00Z\"},"
            + "{\"tag_name\":\"1.4.4\",\"prerelease\":false,\"published_at\":\"2026-03-01T00:00:00Z\"}]";
        AtomicReference<String> answer = new AtomicReference<>(pinned);
        HttpServer source = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        source.createContext("/", exchange -> {
            byte[] body = answer.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(body.length == 0 ? 503 : 200, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        source.start();
        OutboundFixture route = OutboundFixture.route("releases.example.test", source.getAddress().getPort());
        try {
            String url = "http://releases.example.test/repos/borgbackup/borg/releases";
            Instant today = Instant.parse("2026-12-17T12:00:00Z");
            Instant released = Instant.parse("2026-07-19T10:00:00Z");

            // 2. As pinned, five months old: nothing is said.
            assertThat(BorgUpstream.read(url)).as("step 2: heard").isNotNull();
            assertThat(BorgUpstream.advice(today)).as("step 2: nothing").isNull();

            // 3. Past a year after it came out: old.
            assertThat(BorgUpstream.advice(Instant.parse("2027-08-01T00:00:00Z"))).as("step 3: THE ASSERTION, old")
                .isEqualTo(new BorgUpstream.Advice("1.4.5", released, true, null));

            // 4. A newer 1.x stands at the source: said, on the dashboard.
            answer.set(pinned.replace("[{", "[{\"tag_name\":\"1.4.6\",\"prerelease\":false,"
                + "\"published_at\":\"2026-12-01T00:00:00Z\"},{"));
            BorgUpstream.read(url);
            assertThat(BorgUpstream.advice(today)).as("step 4: THE ASSERTION, newer")
                .isEqualTo(new BorgUpstream.Advice("1.4.5", released, false, "1.4.6"));
            assertThat(AttentionCollector.collect()).as("step 4: on the dashboard")
                .anyMatch(item -> "borg_newer".equals(item.title().key()));

            // 5. The source does not answer: nothing changes.
            answer.set("");
            assertThat(BorgUpstream.read(url)).as("step 5: not heard").isNull();
            assertThat(BorgUpstream.advice(today)).as("step 5: as before")
                .isEqualTo(new BorgUpstream.Advice("1.4.5", released, false, "1.4.6"));

            // 6. As pinned again: nothing is said.
            answer.set(pinned);
            BorgUpstream.read(url);
            assertThat(BorgUpstream.advice(today)).as("step 6: nothing").isNull();
        } finally {
            route.close();
            source.stop(0);
        }
    }

    /**
     * A run that does not end as it should (design BG0 section 8, a step that must exist): a person's stop, a helper
     * killed from outside and a row a dead process left sending, each leaving no copy of a folder behind and the
     * next backup passing.
     */
    @Test
    void aStoppedKilledOrAbandonedRunLeavesNoCopyAndTheNextPasses() throws Exception {
        long began = System.nanoTime();
        Attached world = attach("ended");
        String passphrase = world.passphrase();
        String path = world.path();
        int storageId = world.storageId();
        int app = world.app();
        Path root = world.root();
        String tag = world.tag();
        System.out.println("BG2C COST ended attached: " + millisSince(began) + " ms");
        try {
            Path data = Path.of(InstanceVolumes.hostPathFor(app, "data"));
            InstanceBackups backups = new InstanceBackups();
            String code = Objects.requireNonNull(RecordCodes.codeUnjudged(InstanceModel.MODEL_ID,
                String.valueOf(app)));

            // 1. A person's stop: Borg ends, the backup ends stopped (never failed): no row of it, no copy left, no
            //    secret on the helper.
            Path big = data.resolve("big.bin");
            byte[] random = new byte[1024 * 1024];
            java.util.Random seeded = new java.util.Random(7);
            try (var out = Files.newOutputStream(big)) {
                for (int i = 0; i < 64; i++) {
                    seeded.nextBytes(random);
                    out.write(random);
                }
            }
            Recorded stopping = new Recorded(true);
            long rowsBefore = Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.INSTANCE_ID.eq(app)).count();
            Throwable stopped = catchThrowable(() -> backups.backupNow(app, stopping));
            System.out.println("BG2 ENDED 1 (" + millisSince(began) + " ms): " + stopping.lines + " helper "
                + stopping.inspected);
            assertThat(stopped).as("step 1: stopped, never failed").isNotNull()
                .satisfies(end -> assertThat(OperationRuns.stoppedBy(end)).as("step 1: " + end).isTrue());
            // The repository's path holds the passphrase (attach plants it for the masking step); no secret itself.
            assertThat(stopping.inspected.replace(path, "<the repository's path>"))
                .as("step 1: no secret in the helper's environment, arguments or labels")
                .doesNotContain(passphrase).doesNotContain("PRIVATE KEY").isNotEmpty();
            assertThat(Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.INSTANCE_ID.eq(app)).count()).as("step 1: no row of it, so none failed")
                .isEqualTo(rowsBefore);
            assertThat(heldCopies(root)).as("step 1: no copy left").isEmpty();

            // 2. A helper killed from outside: failed, no copy left, and the next backup passes.
            CompletableFuture<Integer> killed = inBackground(() -> backups.backupNow(app));
            String helper = Retry.of(Backoff.fixed(Duration.ofMillis(100)), 1800).run(() -> runningHelper(app));
            new HostService().clientFor(SERVER).stopContainer(helper, 0);
            assertThat(catchThrowable(killed::join)).as("step 2: killed").isNotNull();
            assertThat(latestStatus(app)).as("step 2: failed").isEqualTo("failed");
            assertThat(heldCopies(root)).as("step 2: THE ASSERTION, no copy left").isEmpty();
            Files.delete(big);
            assertThat((String) Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(
                backups.backupNow(app))).get(InstanceBackupModel.STATUS)).as("step 2: the next passes")
                .isEqualTo("complete");
            System.out.println("BG2 ENDED 2 (" + millisSince(began) + " ms)");

            // 3. A row a dead process left sending, its copy still there and its helper gone: the next backup's
            //    settle fails it (not in the repository), removes the copy, then passes itself.
            String leftCopy = InstanceVolumes.hostPathFor(app, "data") + "@borg-dead";
            Files.createDirectories(Path.of(leftCopy));
            Row dead = Models.get(InstanceBackupModel.class).createEmptyRow();
            dead.set(InstanceBackupModel.INSTANCE_ID, app);
            dead.set(InstanceBackupModel.TARGET_ID, storageId);
            dead.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_UPLOADING);
            dead.set(InstanceBackupModel.REMOTE_KEY, "hohenheim-" + ControllerIdentity.token() + "-" + code
                + "-20261217T000000Z-888888");
            dead.set(InstanceBackupModel.SUMMARY, Map.of(InstanceBackupModel.SUMMARY_RUN, Map.of("server", SERVER,
                "helper", "bg2-gone-" + tag, "held", List.of(leftCopy))));
            Models.get(InstanceBackupModel.class).save(dead);
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(dead.get(
                InstanceBackupModel.ID))).assign(InstanceBackupModel.UPDATED_AT, Instant.parse("2026-01-01T00:00:00Z"))
                .updateAll();
            int afterDead = backups.backupNow(app);
            assertThat((String) Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(dead.get(
                InstanceBackupModel.ID))).get(InstanceBackupModel.STATUS)).as("step 3: settled").isEqualTo("failed");
            assertThat(Files.exists(Path.of(leftCopy))).as("step 3: THE ASSERTION, no copy left").isFalse();
            assertThat((String) Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(afterDead))
                .get(InstanceBackupModel.STATUS)).as("step 3: the next passes").isEqualTo("complete");
            assertThat(heldCopies(root)).as("step 3: and leaves none either").isEmpty();
            System.out.println("BG2C COST aStoppedKilledOrAbandonedRunLeavesNoCopyAndTheNextPasses: "
                + millisSince(began) + " ms");
        } finally {
            detach(world);
        }
    }

    /**
     * An app whose image keeps a Docker volume (redis keeps /data; BG8 wave 4): what a person reads first says it
     * stands stopped while the volume is sent; the volume is read by its daemon name while the app stands stopped, the
     * app runs again on every way out (sent, Stop, a killed helper) and one that did not run stays stopped; the
     * archive browses as its volume's folder (its restores are BorgRestoreJourneyTest's), and a helper asking for a
     * volume its app's definition does not name is refused.
     */
    @Test
    void anAppsDockerVolumesGoWhileItStandsStoppedAndItRunsAgainOnEveryWayOut() throws Exception {
        long began = System.nanoTime();
        Attached world = attach("volumes");
        DockerClient docker = new HostService().clientFor(SERVER);
        LiveLane.requireImage(docker, "redis:7-alpine");
        String appName = "bg8-volumes-" + world.tag();
        int app = volumeApp(appName, world.storageId());
        world.apps().add(app);
        String volume = null;
        try {
            new InstanceService().deploy(app);
            String handle = new InstanceService().resolve(app).spec().handle();
            volume = DockerInstanceRuntime.keptImageVolumeName(handle, "/data");
            String kept = volume;
            InstanceBackups backups = new InstanceBackups();
            var operator = TenantConduits.operator();
            Row appRow = Objects.requireNonNull(Models.get(InstanceModel.class).findById(app));
            inVolume(docker, handle, "head -c 8388608 /dev/urandom > /data/big.bin && echo one > /data/notes.txt");

            // 0. Read before it is backed up: the Backups tab's lead and the run's send step say it stands stopped.
            String lead = operator.text(Objects.requireNonNull(InstanceBackups.stopWordsOf(appRow)));
            String step = operator.text(Objects.requireNonNull(InstanceBackups.sendStepOf(appRow)));
            System.out.println("BG8V READ BEFORE: " + lead + " | " + step);
            assertThat(lead).as("step 0: the lead").isEqualTo(appName + " stands stopped while its Docker volume /data"
                + " is sent. Moved to a Hohenheim folder, it is backed up without a stop.");
            assertThat(step).as("step 0: the run's step").isEqualTo("Stop " + appName
                + ", send its Docker volumes to " + world.name() + " and start it again");

            // 1. Running: stopped, sent, found, and it RUNS again; its row says how long it stood stopped.
            Recorded sent = new Recorded(false);
            Row first = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(backups.backupNow(app,
                sent)));
            Map<String, Object> firstSummary = RawValues.map(first.get(InstanceBackupModel.SUMMARY));
            String outcome = operator.text(InstanceBackups.doneOutcome(first, appName, null));
            String held = operator.text(Objects.requireNonNull(InstanceBackups.heldWords(first)));
            System.out.println("BG8V 1 (" + millisSince(began) + " ms): " + outcome + " | " + held + " | "
                + firstSummary);
            assertThat((String) first.get(InstanceBackupModel.STATUS)).as("step 1: found").isEqualTo("complete");
            assertThat(firstSummary.get(BackupManifest.PAYLOAD_KEY)).as("step 1: its volumes")
                .isEqualTo(BackupManifest.PAYLOAD_BORG_VOLUMES);
            assertThat(running(docker, handle)).as("step 1: THE ASSERTION, it runs again").isTrue();
            assertThat(firstSummary.get(InstanceBackupModel.SUMMARY_STOPPED_MS)).as("step 1: how long it stood")
                .isInstanceOf(Number.class);
            assertThat(outcome).as("step 1: its read says it").contains(appName + " stood stopped for ");
            assertThat(sent.lines.get(sent.lines.size() - 1)).as("step 1: the run's last word says it")
                .startsWith("outcome: ").contains(appName + " stood stopped for ");
            assertThat(held).as("step 1: what it holds").isEqualTo("Its Docker volume: /data");

            // 2. One file changed inside the volume: the second backup adds far less than the first.
            inVolume(docker, handle, "echo two > /data/notes.txt");
            Row second = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(backups.backupNow(app)));
            long addedFirst = ((Number) firstSummary.get(InstanceBackupModel.SUMMARY_ADDED_BYTES)).longValue();
            long addedSecond = ((Number) RawValues.map(second.get(InstanceBackupModel.SUMMARY))
                .get(InstanceBackupModel.SUMMARY_ADDED_BYTES)).longValue();
            System.out.println("BG8V 2 (" + millisSince(began) + " ms): added " + addedFirst + " then " + addedSecond);
            assertThat(addedFirst).as("step 2: the first holds the 8 MB").isGreaterThan(7_000_000L);
            assertThat(addedSecond).as("step 2: THE ASSERTION, the second far less").isLessThan(1_000_000L);
            assertThat(running(docker, handle)).as("step 2: it runs again").isTrue();
            // Browsed read only as its volume's folder, the file in it.
            BorgBackupTree tree = Retry.of(Backoff.fixed(Duration.ofMillis(200)), 600).run(() -> {
                BorgBackupTree read = BorgBackupTree.of(second);
                read.roots();
                return read;
            });
            assertThat(tree.roots()).as("step 2: browsed as its volume's folder").containsExactly("/volumes/1");
            assertThat(tree.listed().stat("/volumes/1/notes.txt")).as("step 2: its file").isNotNull();

            // 3. Stop pressed during the sending: the helper ends, the app runs again, no complete backup row.
            inVolume(docker, handle, "head -c 67108864 /dev/urandom > /data/big.bin");
            long complete = completeOf(app);
            Recorded stopping = new Recorded(true);
            Throwable stopped = catchThrowable(() -> backups.backupNow(app, stopping));
            System.out.println("BG8V 3 (" + millisSince(began) + " ms): " + stopping.lines);
            assertThat(stopped).as("step 3: stopped").isNotNull()
                .satisfies(end -> assertThat(OperationRuns.stoppedBy(end)).as("step 3: " + end).isTrue());
            assertThat(BorgHelper.exists(SERVER, Objects.requireNonNull(stopping.helper))).as("step 3: its helper ended")
                .isEqualTo(Boolean.FALSE);
            assertThat(running(docker, handle)).as("step 3: THE ASSERTION, it runs again").isTrue();
            assertThat(completeOf(app)).as("step 3: no complete row of it").isEqualTo(complete);

            // 4. The helper killed mid-run: failed, the app runs again, nothing owes it a start, no helper.
            CompletableFuture<Integer> killed = inBackground(() -> backups.backupNow(app));
            String helper = Retry.of(Backoff.fixed(Duration.ofMillis(100)), 1800).run(() -> runningHelper(app));
            docker.stopContainer(helper, 0);
            assertThat(catchThrowable(killed::join)).as("step 4: killed").isNotNull();
            assertThat(latestStatus(app)).as("step 4: failed").isEqualTo("failed");
            assertThat(running(docker, handle)).as("step 4: THE ASSERTION, it runs again").isTrue();
            assertThat((Boolean) Objects.requireNonNull(Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.ID.eq(app)).first()).get(InstanceModel.CAPTURE_RESTART))
                .as("step 4: no start owed").isNotEqualTo(Boolean.TRUE);
            assertThat(BorgHelper.exists(SERVER, helper)).as("step 4: no helper").isEqualTo(Boolean.FALSE);
            System.out.println("BG8V 4 (" + millisSince(began) + " ms)");

            // 5. An app that was NOT running: backed up, and it stays stopped.
            new InstanceService().stop(app);
            Row cold = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(backups.backupNow(app)));
            assertThat((String) cold.get(InstanceBackupModel.STATUS)).as("step 5: found").isEqualTo("complete");
            assertThat(running(docker, handle)).as("step 5: THE ASSERTION, it stays stopped").isFalse();
            assertThat(RawValues.map(cold.get(InstanceBackupModel.SUMMARY)))
                .as("step 5: it never stood stopped for it").doesNotContainKey(InstanceBackupModel.SUMMARY_STOPPED_MS);

            // 6. The guard: a helper asking for a volume its app's definition does not name is refused, as is its
            //    own volume for a backup that is not sending.
            Row sending = Models.get(InstanceBackupModel.class).createEmptyRow();
            sending.set(InstanceBackupModel.INSTANCE_ID, app);
            sending.set(InstanceBackupModel.TARGET_ID, world.storageId());
            sending.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_UPLOADING);
            sending.set(InstanceBackupModel.SUMMARY, Map.of(BackupManifest.PAYLOAD_KEY,
                BackupManifest.PAYLOAD_BORG_VOLUMES));
            Models.get(InstanceBackupModel.class).save(sending);
            int sendingId = sending.get(InstanceBackupModel.ID);
            Map<String, String> asked = new LinkedHashMap<>();
            asked.put("bg8-not-its-volume-" + world.tag(), "/volumes/1");
            Throwable foreign = catchThrowable(() -> helperReading(world, app, sendingId, asked));
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(sendingId)).delete();
            int firstId = first.get(InstanceBackupModel.ID);
            Throwable notSending = catchThrowable(() -> helperReading(world, app, firstId,
                Map.of(kept, "/volumes/1")));
            assertThat(foreign).as("step 6: THE ASSERTION, another volume refused")
                .hasStackTraceContaining("which is no volume of its own app's definition");
            assertThat(notSending).as("step 6: its own for a backup not sending refused")
                .hasStackTraceContaining("which is no volume of its own app's definition");
            System.out.println("BG8C COST anAppsDockerVolumesGoWhileItStandsStopped: " + millisSince(began) + " ms");
        } finally {
            detach(world);
            if (volume != null) {
                try {
                    docker.removeVolume(volume, true);
                } catch (IOException gone) {
                    System.out.println("BG8V CLEANUP: " + volume + " " + gone.getMessage());
                }
            }
        }
    }

    /** @return the words a refusal says to the operator, from its violations or the violations it was raised for */
    static @NonNull String refusalWords(@NonNull AccessContext operator, @Nullable Throwable refused) {
        Violations violations = refused instanceof Violations own ? own
            : refused != null && refused.getCause() instanceof Violations cause ? cause : null;
        return violations == null ? String.valueOf(refused) : operator.text(Objects.requireNonNull(
            StoredRefusalWords.read(StoredRefusalWords.store(violations))));
    }

    /** Starts a helper of the app reading the Docker volumes asked, labelled with the backup it would send. */
    private static void helperReading(@NonNull Attached world, int app, int backupId,
                                      @NonNull Map<String, String> volumes) throws IOException {
        BorgServer repositories = server();
        BorgHelper.start(SERVER, BorgAddress.parse(repositories.address("root", world.path())),
            InetAddress.getByName(repositories.host()), new BorgHelper.Secrets(Objects.requireNonNull(testKey)
                .privateKey(), Objects.requireNonNull(hostKey), world.passphrase(), null),
            List.of("list", BorgHelper.REPOSITORY), new BorgHelper.Launch(app, "borg-" + backupId, Map.of(), Map.of(),
                backupId, null, volumes), null);
    }

    /** Runs a shell line in the app's running container, where its Docker volume is mounted at /data. */
    static void inVolume(@NonNull DockerClient docker, @NonNull String handle, @NonNull String line)
            throws IOException {
        DockerClient.ExecResult ran = docker.exec(handle, List.of("sh", "-c", line));
        if (ran.exitCode() != 0) {
            throw new IOException(line + ": " + ran.output());
        }
    }

    /** @return whether the daemon says the container runs */
    static boolean running(@NonNull DockerClient docker, @NonNull String handle) throws IOException {
        return docker.inspectContainer(handle).get("State") instanceof Map<?, ?> state
            && Boolean.TRUE.equals(state.get("Running"));
    }

    /** @return how many complete backups the app has */
    private static long completeOf(int app) {
        return Models.get(InstanceBackupModel.class).find().noCache().where(InstanceBackupModel.INSTANCE_ID.eq(app))
            .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_COMPLETE)).count();
    }

    /**
     * A guest held whole (design BG8 wave 1): a system container on a btrfs pool, held as a snapshot of its own whose
     * folder the helper binds read only, goes as one archive, is COMPLETE once found in the whole list and its hold is
     * let go; its restore names the way back by hand; a run a dead process left is settled and its hold goes, as does
     * a hold whose row is settled; a guest on a pool whose snapshots are no folder is refused before anything is held.
     * A virtual machine (wave 3a) goes the same way, its disk image cut in fixed blocks and its firmware variables and
     * TPM state found in its hold first: a hold lacking one sends nothing. Its manifest says what a sparse restore of
     * its image writes, which its restore's room counts; a hostile figure refuses the manifest.
     */
    @Test
    void aGuestIsHeldWholeSentFoundAndLetGo() throws Exception {
        long began = System.nanoTime();
        Attached world = attach("guests");
        String path = world.path();
        String passphrase = world.passphrase();
        String guestName = "bg8-guest-" + world.tag();
        int guest = guestApp(guestName, world.storageId());
        AccessContext operator = TenantConduits.operator();
        InstanceService.Resolved resolved = new InstanceService().resolve(guest);
        NativeSnapshotSupport daemon = (NativeSnapshotSupport) resolved.runtime();
        Path holds = FakeNativeDaemons.GUEST_HOLDS.resolve(resolved.spec().handle());
        try {
            InstanceBackups backups = new InstanceBackups();

            // 1. Sent whole: COMPLETE once found by the id Borg gave; the guest's own files under guest/, its manifest
            //    says what was held; no hold is left, at the daemon or as a folder.
            Row first = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(
                backups.backupNow(guest)));
            String firstName = first.get(InstanceBackupModel.REMOTE_KEY);
            Map<String, Object> summary = RawValues.map(first.get(InstanceBackupModel.SUMMARY));
            System.out.println("BG8 STEP 1 (" + millisSince(began) + " ms): " + firstName + " " + summary);
            assertThat((String) first.get(InstanceBackupModel.STATUS)).as("step 1").isEqualTo("complete");
            assertThat(summary).as("step 1: a guest, held whole")
                .containsEntry(InstanceBackupModel.SUMMARY_GUEST, BackupManifest.GuestEntry.TYPE_CONTAINER)
                .containsEntry(BackupManifest.PAYLOAD_KEY, BackupManifest.PAYLOAD_BORG_GUEST)
                .containsKey(InstanceBackupModel.SUMMARY_ARCHIVE_ID).doesNotContainKey(InstanceBackupModel.SUMMARY_RUN);
            assertThat(borg(path, passphrase, "list", "--short", BorgHelper.ARCHIVE_PREFIX + firstName).output())
                .as("step 1: the archive's files").contains("hohenheim/manifest.json", "guest/backup.yaml",
                    "guest/rootfs/hostname");
            assertThat(borg(path, passphrase, "extract", "--stdout", BorgHelper.ARCHIVE_PREFIX + firstName,
                "guest/rootfs/hostname").output()).as("step 1: its content").isEqualTo(guestName);
            BackupManifest manifest = BackupManifest.fromMap(new Dry().parse(borg(path, passphrase,
                "extract", "--stdout", BorgHelper.ARCHIVE_PREFIX + firstName, BackupManifest.BORG_MANIFEST_PATH)
                .output()));
            assertThat(manifest.guest()).as("step 1: the manifest's guest").isNotNull()
                .extracting(BackupManifest.GuestEntry::type, BackupManifest.GuestEntry::poolDriver,
                    BackupManifest.GuestEntry::disks).containsExactly(BackupManifest.GuestEntry.TYPE_CONTAINER, "btrfs",
                    List.of());
            assertThat(daemon.backupHolds(resolved.spec())).as("step 1: THE ASSERTION, no hold left").isEmpty();
            assertThat(Files.exists(holds) ? Files.list(holds).toList() : List.of()).as("step 1: no folder").isEmpty();

            // 2. A system container's archive is read for its restore (BG8 wave 2a): its guest measured by Borg's own
            //    list of guest/, every entry of it; BorgRestoreJourneyTest restores it as a new guest.
            long listedUnderGuest = borg(path, passphrase, "list", "--short", BorgHelper.ARCHIVE_PREFIX + firstName,
                "guest").output().lines().filter(line -> !line.isBlank()).count();
            assertThat(BorgRestores.open(first).guestEntries()).as("step 2: measured as Borg lists it")
                .isEqualTo(listedUnderGuest).isGreaterThan(2L);

            // 3. A row a dead process left sending, its helper gone and its guest still held, and a hold whose row is
            //    settled (COMPLETE): the next backup settles the row FAILED (not in the repository) and removes both
            //    holds, then passes and holds nothing.
            Row dead = Models.get(InstanceBackupModel.class).createEmptyRow();
            dead.set(InstanceBackupModel.INSTANCE_ID, guest);
            dead.set(InstanceBackupModel.TARGET_ID, world.storageId());
            dead.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_UPLOADING);
            dead.set(InstanceBackupModel.REMOTE_KEY, "hohenheim-" + ControllerIdentity.token() + "-"
                + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(guest)) + "-20261218T000000Z-888887");
            Models.get(InstanceBackupModel.class).save(dead);
            int deadId = dead.get(InstanceBackupModel.ID);
            String deadHold = NativeSnapshotSupport.backupHoldName(deadId);
            daemon.holdForBackup(resolved.spec(), deadHold);
            daemon.holdForBackup(resolved.spec(), NativeSnapshotSupport.backupHoldName(first.get(
                InstanceBackupModel.ID)));
            Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.ID.eq(deadId))
                .assign(InstanceBackupModel.SUMMARY, Map.of(InstanceBackupModel.SUMMARY_RUN, Map.of("server", SERVER,
                    "helper", "bg8-gone-" + world.tag(), "held", List.of(), "guest", deadHold)))
                .assign(InstanceBackupModel.UPDATED_AT, Instant.parse("2026-01-01T00:00:00Z")).updateAll();
            assertThat(daemon.backupHolds(resolved.spec())).as("step 3: two holds before").hasSize(2);
            // 3a. While that row sends, the guest does not move to another server, in words, nor is any server
            //     offered for it (BG8 2d: Incus removes a guest's snapshots with it).
            Throwable moved = catchThrowable(() -> new InstanceMigrations().migrateTo(guest, HostModel.localHostId()));
            String notMoved = "A backup of " + guestName + " is still being made or sent. Move it once that"
                + " backup has ended.";
            assertThat(operator.text(HohenheimViolations.wordsOf(moved))).as("step 3a: THE ASSERTION, not moved")
                .isEqualTo(notMoved);
            assertThat(new InstanceMigrations().destinationsFor(guest)).as("step 3a: no server offered").isNotEmpty()
                .allSatisfy(destination -> assertThat(operator.text(Objects.requireNonNull(destination.refusal())))
                    .isEqualTo(notMoved));
            assertThat(new InstanceService().resolve(guest).serverId()).as("step 3a: where it was").isEqualTo(
                resolved.serverId());
            // 3b. Nor is it deleted, with or without its data, in the purge's words: it stays live, its holds kept.
            String notDeleted = "A backup of " + guestName + " is still being made or sent. Delete it once"
                + " that backup has ended.";
            assertThat(operator.text(HohenheimViolations.wordsOf(catchThrowable(() -> new InstanceService().destroy(
                guest))))).as("step 3b: THE ASSERTION, not deleted").isEqualTo(notDeleted);
            assertThat(operator.text(HohenheimViolations.wordsOf(catchThrowable(() -> new InstanceService()
                .destroyWithData(guest))))).as("step 3b: nor with its data").isEqualTo(notDeleted);
            assertThat(Models.get(InstanceModel.class).findById(guest)).as("step 3b: still live").isNotNull();
            assertThat(FakeNativeDaemons.daemonOf(resolved.serverId()).get(resolved.spec().handle()))
                .as("step 3b: the guest is there").isNotNull();
            assertThat(daemon.backupHolds(resolved.spec())).as("step 3b: both holds kept").hasSize(2);
            int afterDead = backups.backupNow(guest);
            assertThat((String) Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(deadId))
                .get(InstanceBackupModel.STATUS)).as("step 3: settled").isEqualTo("failed");
            assertThat((String) Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(afterDead))
                .get(InstanceBackupModel.STATUS)).as("step 3: the next passes").isEqualTo("complete");
            assertThat(daemon.backupHolds(resolved.spec())).as("step 3: THE ASSERTION, no hold left").isEmpty();
            assertThat(Files.exists(holds) ? Files.list(holds).toList() : List.of()).as("step 3: no folder").isEmpty();

            // 4. Its pool turns out zfs: refused in words before anything is held, and no row is left.
            FakeNativeDaemons.daemonOf(resolved.serverId()).get(resolved.spec().handle()).poolDriver = "zfs";
            long rowsBefore = Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.INSTANCE_ID.eq(guest)).count();
            Throwable refused = catchThrowable(() -> backups.backupNow(guest));
            assertThat(operator.text(HohenheimViolations.wordsOf(refused))).as("step 4: in words")
                .isEqualTo(guestName + " lies in the storage pool default, whose driver zfs keeps its guests where"
                    + " Hohenheim cannot hold a copy of one instant: a Borg repository takes guests on btrfs pools"
                    + " only.");
            assertThat(Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.INSTANCE_ID.eq(guest)).count()).as("step 4: no row").isEqualTo(rowsBefore);
            assertThat(daemon.backupHolds(resolved.spec())).as("step 4: nothing held").isEmpty();

            // 5. It turns out a virtual machine that ran (BG8 wave 3a), on btrfs, with a data disk attached as an
            //    operator attaches one: COMPLETE once found, its image read in fixed blocks with its holes as holes,
            //    its data disk's at disks/1 beside guest/, its firmware variables and TPM state in the archive and
            //    named by its manifest; no hold left, of the guest or of its disk.
            FakeNativeDaemons.FakeWorkload vm = FakeNativeDaemons.daemonOf(resolved.serverId())
                .get(resolved.spec().handle());
            vm.poolDriver = "btrfs";
            vm.machine = true;
            new InstanceDevices().attachDisk(guest, "data", 1);
            FakeNativeDaemons.FakeVolume dataDisk = Objects.requireNonNull(FakeNativeDaemons.volumesOf(
                resolved.serverId()).get(resolved.spec().handle() + "-data"));
            dataDisk.data.put("marker", guestName);
            Path diskHolds = FakeNativeDaemons.GUEST_HOLDS.resolve(resolved.spec().handle() + "-data");
            Row machineRow = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(
                backups.backupNow(guest)));
            String machineName = machineRow.get(InstanceBackupModel.REMOTE_KEY);
            assertThat((String) machineRow.get(InstanceBackupModel.STATUS)).as("step 5").isEqualTo("complete");
            assertThat(RawValues.map(machineRow.get(InstanceBackupModel.SUMMARY))).as("step 5: a machine")
                .containsEntry(InstanceBackupModel.SUMMARY_GUEST, BackupManifest.GuestEntry.TYPE_MACHINE);
            assertThat(borg(path, passphrase, "list", "--short", BorgHelper.ARCHIVE_PREFIX + machineName).output()
                .lines().toList()).as("step 5: THE ASSERTION, its image, firmware variables and TPM state, its data"
                    + " disk's image").contains("guest/root.img", "guest/qemu.nvram", "guest/OVMF_VARS.4m.fd",
                    "guest/tpm.hohtpm/tpm2-00.permall", "disks/1/root.img");
            assertThat(BorgDumpJourneyTest.chunkerOf(BorgDumpJourneyTest.archiveInfo(path, passphrase, machineName)))
                .as("step 5: fixed blocks, no header (Borg's 0)").isEqualTo(BorgBackups.MACHINE_CHUNKER + ",0");
            assertThat(borg(path, passphrase, "extract", "--stdout", BorgHelper.ARCHIVE_PREFIX + machineName,
                "guest/root.img").output()).as("step 5: its image whole").hasSize((int) (long) vm.rootBytes)
                .startsWith("hostname=" + guestName);
            BackupManifest machineManifest = BackupManifest.fromMap(new Dry().parse(borg(path, passphrase,
                "extract", "--stdout", BorgHelper.ARCHIVE_PREFIX + machineName, BackupManifest.BORG_MANIFEST_PATH)
                .output()));
            // 5a. Its manifest says what a sparse restore of each image writes: each fixed block holding any data (the
            //     fake writes one data entry per block), read in the hold by a helper, never more than its length;
            //     and that length, the root's and the data disk's (its declared size, a block volume's length).
            long writtenRoot = (long) vm.data.size() * BorgBackups.MACHINE_BLOCK;
            long writtenDisk = (long) dataDisk.data.size() * BorgBackups.MACHINE_BLOCK;
            assertThat(machineManifest.guest()).as("step 5: the manifest's machine").isNotNull()
                .extracting(BackupManifest.GuestEntry::type, BackupManifest.GuestEntry::rootBytes,
                    BackupManifest.GuestEntry::chunker, BackupManifest.GuestEntry::stateFiles,
                    BackupManifest.GuestEntry::disks, BackupManifest.GuestEntry::written,
                    BackupManifest.GuestEntry::lengths)
                .containsExactly(BackupManifest.GuestEntry.TYPE_MACHINE, vm.rootBytes, BorgBackups.MACHINE_CHUNKER,
                    List.of("qemu.nvram", "tpm.hohtpm/tpm2-00.permall"),
                    List.of(new BackupManifest.GuestDisk("data", 1)),
                    Map.of("root", writtenRoot, "data", writtenDisk), Map.of("root", vm.rootBytes, "data", 1L << 30));
            // 5b. A found archive's figure is untrusted: one above the image's recorded length, a negative one, one
            //     naming a disk the machine lacks, or one leaving out its data disk makes the manifest refused.
            Map<String, Object> machineMap = RawValues.map(new Dry().parse(borg(path, passphrase, "extract",
                "--stdout", BorgHelper.ARCHIVE_PREFIX + machineName, BackupManifest.BORG_MANIFEST_PATH).output()));
            List<String> hostileWritten = new ArrayList<>();
            for (Map<String, Object> told : List.of(Map.<String, Object>of("root", vm.rootBytes + 1, "data", 0),
                    Map.<String, Object>of("root", -1, "data", 0),
                    Map.<String, Object>of("root", 0, "data", 0, "spare", 0), Map.<String, Object>of("root", 0))) {
                Map<String, Object> section = new LinkedHashMap<>(RawValues.map(machineMap.get("guest")));
                section.put("written_bytes", told);
                Map<String, Object> hostile = new LinkedHashMap<>(machineMap);
                hostile.put("guest", section);
                hostileWritten.add(String.valueOf(catchThrowable(() -> BackupManifest.fromMap(hostile))));
            }
            assertThat(hostileWritten).as("step 5b: THE ASSERTION, each refused").containsExactly(
                "java.io.IOException: Backup manifest 'guest.written_bytes' of root is more than its image's length",
                "java.io.IOException: Backup manifest 'guest.written_bytes' of root is not a size",
                "java.io.IOException: Backup manifest 'guest.written_bytes' does not name exactly its images",
                "java.io.IOException: Backup manifest 'guest.written_bytes' does not name exactly its images");
            assertThat(daemon.backupHolds(resolved.spec())).as("step 5: no hold left").isEmpty();
            assertThat(Files.exists(diskHolds) ? Files.list(diskHolds).toList() : List.of())
                .as("step 5: no folder of its data disk's hold").isEmpty();

            // 6. Its hold lacks its TPM state: nothing is sent, in words naming it; no archive, no hold left.
            vm.stateLeftOut.add("tpm.hohtpm/tpm2-00.permall");
            long archivesBefore = borg(path, passphrase, "list", "--short").output().lines().count();
            Throwable lacking = catchThrowable(() -> backups.backupNow(guest));
            assertThat(operator.text(HohenheimViolations.wordsOf(lacking))).as("step 6: THE ASSERTION, in words")
                .contains("The snapshot of the virtual machine lacked tpm.hohtpm/tpm2-00.permall (its firmware"
                    + " variables or TPM state), so no backup was made: Hohenheim never sends a machine without them.");
            assertThat(borg(path, passphrase, "list", "--short").output().lines().count()).as("step 6: no archive")
                .isEqualTo(archivesBefore);
            assertThat(daemon.backupHolds(resolved.spec())).as("step 6: no hold left").isEmpty();
            assertThat(Files.exists(holds) ? Files.list(holds).toList() : List.of()).as("step 6: no folder").isEmpty();
            vm.stateLeftOut.clear();

            // 7. The machine's archive is read for its restore: its room counts what its images write, not their
            //    sizes: Borg's list of guest/ less the root image's length, plus what the root and the data disk
            //    write (the data disk lies under disks/, outside that list).
            BorgRestores.Opened opened = BorgRestores.open(machineRow);
            assertThat(opened.restoreBytes()).as("step 7: THE ASSERTION, room for what it writes").isEqualTo(
                opened.guestBytes() - vm.rootBytes + writtenRoot + writtenDisk)
                .isLessThan(opened.guestBytes());
            System.out.println("BG8 COST aGuestIsHeldWholeSentFoundAndLetGo: " + millisSince(began) + " ms");
        } finally {
            try {
                removeGuest(guest);
            } finally {
                detach(world);
            }
        }
    }

    /**
     * What a repository refuses a guest by, one row per fact (BG8 waves 1 and 3a): every pool driver whose snapshots
     * are no folder (btrfs alone is one: the journey above), an unknown one too, whether the root or a data disk lies
     * in that pool: the refusal names the pool; disks on btrfs too are taken. A machine is taken unless one of its
     * disks has no declared size or is larger than the helper's memory lets Borg read as one file (BG8 2f), its
     * root or its data disk ({@code data}, 200 GiB, whenever it has one).
     */
    @ParameterizedTest(name = "{0} machine={1} disk={2} root={3} GiB")
    @CsvSource({"btrfs,true,,1", "btrfs,true,,200", "btrfs,true,,", "btrfs,true,zfs,1", "btrfs,true,btrfs,1",
        "zfs,false,,", "lvm,false,,", "dir,false,,", "ceph,false,,", "lvmcluster,false,,",
        "a-driver-not-born-yet,false,,", "btrfs,false,zfs,", "btrfs,false,a-driver-not-born-yet,",
        "btrfs,false,btrfs,"})
    void aGuestIsRefusedByWhatItsPoolAndKindAre(String driver, boolean machine, String diskDriver, Integer rootGb) {
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, "bg8 guest");
        List<NativeSnapshotSupport.SizedDisk> disks = new ArrayList<>();
        if (machine) {
            disks.add(new NativeSnapshotSupport.SizedDisk("root", rootGb == null ? null : (long) rootGb << 30));
            if (diskDriver != null) {
                disks.add(new NativeSnapshotSupport.SizedDisk("data", 200L << 30));
            }
        }
        Microcopy refusal = BorgBackups.captureRefusal(app, new NativeSnapshotSupport.GuestFacts(machine, "default",
            driver, null, diskDriver == null ? Map.of() : Map.of("fast", diskDriver), disks, List.of()));
        String said = refusal == null ? null : TenantConduits.operator().text(refusal);
        if (!machine && "btrfs".equals(driver) && "btrfs".equals(diskDriver) || machine && diskDriver == null
                && Integer.valueOf(1).equals(rootGb)) {
            assertThat(said).as("a data disk on btrfs, and a machine of 1 GiB, are held whole").isNull();
            return;
        }
        if (machine && diskDriver == null && rootGb == null) {
            assertThat(said).as("no size declared").isEqualTo("The daemon declares no size for the disk root of"
                + " bg8 guest, so the memory Borg needs to read it cannot be judged: nothing was held or sent.");
            return;
        }
        if (machine && (diskDriver == null || "btrfs".equals(diskDriver))) {
            assertThat(said).as("larger than the memory lets Borg read").startsWith("bg8 guest has the disk "
                + (diskDriver == null ? "root" : "data") + " of ").endsWith(", more than backup_borg_memory_mb"
                + " (1024 MB) allows. Raise the setting, then back up again; nothing was held or sent.");
            return;
        }
        String pool = diskDriver == null ? "default" : "fast";
        String poolDriver = diskDriver == null ? driver : diskDriver;
        assertThat(said).as(driver).isEqualTo("bg8 guest lies in the storage pool " + pool + ", whose driver "
            + poolDriver + " keeps its guests where Hohenheim cannot hold a copy of one instant: a Borg repository"
            + " takes guests on btrfs pools only.");
    }

    /**
     * Which Docker runs a guest's helper (BG8 wave 1), one row per count of Docker records its machine has: the one
     * there is, never a guess between several, and none refused in words.
     */
    @ParameterizedTest(name = "{0} Docker records")
    @CsvSource({"0", "1", "2"})
    void aGuestsHelperRunsOnTheOneDockerOfItsMachine(int dockers) {
        String tag = McpCalls.letters();
        String machine = "bg8-machine-" + tag + ".test";
        List<Integer> made = new ArrayList<>();
        try {
            Row incus = Models.get(HostModel.class).createEmptyRow();
            incus.set(HostModel.NAME, "bg8-incus-" + tag);
            incus.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
            incus.set(HostModel.INCUS_URL, "https://" + machine + ":8443");
            Models.get(HostModel.class).save(incus);
            made.add(incus.get(HostModel.ID));
            List<String> names = new ArrayList<>();
            for (int n = 1; n <= dockers; n++) {
                Row docker = Models.get(HostModel.class).createEmptyRow();
                docker.set(HostModel.NAME, "bg8-docker" + n + "-" + tag);
                docker.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
                docker.set(HostModel.MODE, HostModel.MODE_SSH);
                docker.set(HostModel.SSH_TARGET, "root@" + machine);
                Models.get(HostModel.class).save(docker);
                made.add(docker.get(HostModel.ID));
                names.add("bg8-docker" + n + "-" + tag);
            }
            Row app = Models.get(InstanceModel.class).createEmptyRow();
            app.set(InstanceModel.NAME, "bg8 guest");
            app.set(InstanceModel.HOST_ID, incus.get(HostModel.ID));
            Throwable told = catchThrowable(() -> assertThat(BorgBackups.serverOf(app)).as("the one there is")
                .isEqualTo(names.getFirst()));
            if (dockers == 1) {
                assertThat(told).as("one Docker record").isNull();
                return;
            }
            assertThat(TenantConduits.operator().text(HohenheimViolations.wordsOf(told))).as(dockers + " records")
                .isEqualTo(dockers == 0
                    ? "bg8 guest runs on bg8-incus-" + tag + ", and Hohenheim knows no Docker server on that machine"
                        + " to run Borg in. Add the machine's Docker as a server first."
                    : "bg8 guest runs on bg8-incus-" + tag + ", whose machine Hohenheim knows as several Docker"
                        + " servers (" + String.join(", ", names) + "): it does not choose one to run Borg in. Keep"
                        + " one of them.");
        } finally {
            Models.get(HostModel.class).find().where(HostModel.ID.in(made)).delete();
        }
    }

    /**
     * Two apps and one repository (design BG0 section 8, a step that must exist): an app whose deploy runs waits for
     * it holding no turn of the repository, so another app's backup goes first; two apps at once take the turn one
     * after the other, the repository checks clean and both archives extract with what each app wrote.
     */
    @Test
    void twoAppsTakeTheRepositoryInTurnAndOneWaitingForADeployHoldsNoTurn() throws Exception {
        long began = System.nanoTime();
        Attached world = attach("turns");
        String path = world.path();
        String passphrase = world.passphrase();
        int app = world.app();
        Path root = world.root();
        List<Integer> apps = world.apps();
        System.out.println("BG2C COST turns attached: " + millisSince(began) + " ms");
        CountDownLatch deployed = new CountDownLatch(1);
        try {
            InstanceBackups backups = new InstanceBackups();
            int other = dockerApp("bg2-other-" + world.tag(), world.storageId());
            apps.add(other);
            InstanceVolumes.declare(other, "data", "/data", null, false);
            new InstanceService().deploy(other);
            Files.writeString(Path.of(InstanceVolumes.hostPathFor(other, "data")).resolve("other.txt"), "other");

            // 1. A deploy holds the app (its claim, as a running deploy holds it): the app's backup waits for it with
            //    the repository's turn given back, nothing of the app held and no row; the other app's backup takes
            //    the turn meanwhile and is made while the deploy still runs; once it ends, the waiting one is made.
            CountDownLatch deploying = new CountDownLatch(1);
            CompletableFuture<Integer> deploy = inBackground(() -> InstanceOperationLock.production().exclusive(app,
                InstanceOperationLock.Contention.QUEUE, () -> {
                    deploying.countDown();
                    try {
                        assertThat(deployed.await(3, TimeUnit.MINUTES)).as("step 1: the deploy was let end").isTrue();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return 0;
                }));
            assertThat(deploying.await(30, TimeUnit.SECONDS)).as("step 1 anchor: the deploy holds the app").isTrue();
            CompletableFuture<Integer> waiting = inBackground(() -> backups.backupNow(app));
            Retry.of(Backoff.fixed(Duration.ofMillis(100)), 1200).run(() -> {
                if (!InstanceOperationLock.production().isQueued(app) || waiting.isDone()) {
                    throw new IOException("the app's backup does not wait for the deploy yet; done " + waiting.isDone());
                }
                return true;
            });
            assertThat(latestStatus(app)).as("step 1: no row while it waits").isNull();
            assertThat(heldCopies(root)).as("step 1: nothing of the app held while it waits").isEmpty();
            Row first = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(backups.backupNow(other)));
            System.out.println("BG2 TURNS 1 (" + millisSince(began) + " ms): the other app's backup " + first.get(
                InstanceBackupModel.STATUS) + " while the deploy runs " + !deploy.isDone() + " and the app waits "
                + InstanceOperationLock.production().isQueued(app));
            assertThat((String) first.get(InstanceBackupModel.STATUS)).as("step 1: THE ASSERTION, the other app's"
                + " backup is made while the deploy runs").isEqualTo("complete");
            assertThat(deploy.isDone()).as("step 1: the deploy still runs").isFalse();
            assertThat(waiting.isDone()).as("step 1: the app's backup still waits").isFalse();
            deployed.countDown();
            assertThat(deploy.join()).isZero();
            assertThat((String) Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(waiting.join()))
                .get(InstanceBackupModel.STATUS)).as("step 1: the waiting one is made after the deploy")
                .isEqualTo("complete");

            // 2. Two apps at once: one after the other in the repository's turn; it checks clean, and both archives
            //    extract with what each app wrote.
            CompletableFuture<Integer> one = inBackground(() -> backups.backupNow(app));
            CompletableFuture<Integer> two = inBackground(() -> backups.backupNow(other));
            Map<Integer, String> wrote = Map.of(one.join(), "data/data/notes.txt", two.join(), "data/data/other.txt");
            Map<String, String> holds = Map.of("data/data/notes.txt", "one", "data/data/other.txt", "other");
            System.out.println("BG2 TURNS 2 (" + millisSince(began) + " ms): " + wrote);
            for (Map.Entry<Integer, String> each : wrote.entrySet()) {
                Row made = Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(each.getKey()));
                String archive = made.get(InstanceBackupModel.REMOTE_KEY);
                assertThat((String) made.get(InstanceBackupModel.STATUS)).as("step 2: " + archive)
                    .isEqualTo("complete");
                assertThat(borg(path, passphrase, "extract", "--dry-run", BorgHelper.ARCHIVE_PREFIX + archive)
                    .exitCode()).as("step 2: " + archive + " extracts whole").isZero();
                assertThat(borg(path, passphrase, "extract", "--stdout", BorgHelper.ARCHIVE_PREFIX + archive,
                    each.getValue()).output()).as("step 2: " + archive + " holds what its app wrote")
                    .isEqualTo(holds.get(each.getValue()));
            }
            BorgHelper.Outcome checked = borg(path, passphrase, "check", BorgHelper.REPOSITORY);
            assertThat(checked.exitCode()).as("step 2: THE ASSERTION, borg check is clean: " + checked.errors())
                .isZero();
            assertThat(heldCopies(root)).as("step 2: no copy left").isEmpty();
            System.out.println("BG2C COST twoAppsTakeTheRepositoryInTurnAndOneWaitingForADeployHoldsNoTurn: "
                + millisSince(began) + " ms");
        } finally {
            // A step that failed while the stand-in deploy held the app lets it end first.
            deployed.countDown();
            detach(world);
        }
    }

    /**
     * What a run leaves in the repository and what Borg says on a row: Borg's checkpoint of an archive of this app's
     * own name that was never finished goes with the next backup's keep, while another app's checkpoint and a complete
     * archive of this app's name without a row stay; Borg's own words are kept on a failed row with the storage's
     * passphrase masked.
     */
    @Test
    void aRunsLeftoversGoWithTheNextKeepAndBorgsWordsAreKeptMasked() throws Exception {
        BorgServer repositories = server();
        Attached world = attach("left");
        String path = world.path();
        String passphrase = world.passphrase();
        int app = world.app();
        AccessContext operator = TenantConduits.operator();
        try {
            InstanceBackups backups = new InstanceBackups();
            String code = Objects.requireNonNull(RecordCodes.codeUnjudged(InstanceModel.MODEL_ID,
                String.valueOf(app)));

            // 1. Borg's checkpoint of an archive of this app's own name that was never finished goes with the next
            //    backup's keep; the checkpoint of another app whose code is this one's with a digit more, and a
            //    complete archive of this app's name without a row (found), both stay.
            String unfinished = "hohenheim-" + ControllerIdentity.token() + "-" + code + "-20261216T000000Z-777777";
            String othersUnfinished = "hohenheim-" + ControllerIdentity.token() + "-" + code
                + "9-20261216T000000Z-777778";
            String rowless = "hohenheim-" + ControllerIdentity.token() + "-" + code + "-20261202T000000Z-999998";
            interrupted(path, passphrase, unfinished);
            interrupted(path, passphrase, othersUnfinished);
            assertThat(borg(path, passphrase, "create", BorgHelper.ARCHIVE_PREFIX + rowless, "/etc/hostname")
                .exitCode()).as("setup: an archive without a row").isZero();
            List<String> before = archives(path, passphrase);
            System.out.println("BG2 LEFT 1 BEFORE: " + before);
            assertThat(before).as("setup: Borg left both checkpoints").anyMatch(each -> each.startsWith(unfinished
                + ".checkpoint")).anyMatch(each -> each.startsWith(othersUnfinished + ".checkpoint"));
            Recorded keeping = new Recorded(false);
            int kept = backups.backupNow(app, keeping);
            List<String> after = archives(path, passphrase);
            System.out.println("BG2 LEFT 1 AFTER: " + after + " | " + keeping.lines);
            assertThat(after).as("step 1: THE ASSERTION, this app's own unfinished checkpoint went")
                .noneMatch(each -> each.startsWith(unfinished))
                .anyMatch(each -> each.startsWith(othersUnfinished + ".checkpoint")).contains(rowless);
            assertThat(after).as("step 1: the new backup stands").contains(String.valueOf((Object) Objects
                .requireNonNull(Models.get(InstanceBackupModel.class).findById(kept))
                .get(InstanceBackupModel.REMOTE_KEY)));

            // 2. Borg's own words reach the row with the storage's secrets masked: the passphrase, planted in the
            //    repository's path (both are left-<tag>), is never kept. The repository is moved away once the
            //    app's folders are held, so Borg names its path when it fails.
            Recorded moving = new Recorded(false);
            moving.beforeSending = () -> repositories.exec("mv", path, path + "-away");
            Throwable failed = catchThrowable(() -> backups.backupNow(app, moving));
            repositories.exec("mv", path + "-away", path);
            Row planted = Objects.requireNonNull(Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.INSTANCE_ID.eq(app)).orderBy(InstanceBackupModel.ID, SortOrder.DESC)
                .first());
            String error = String.valueOf((Object) planted.get(InstanceBackupModel.ERROR));
            String told = operator.text(Objects.requireNonNull(StoredRefusalWords.read(error)));
            System.out.println("BG2 LEFT 2: " + told + " | " + moving.lines);
            assertThat(failed).as("step 2: failed").isInstanceOf(Violations.class);
            assertThat((String) planted.get(InstanceBackupModel.STATUS)).as("step 2").isEqualTo("failed");
            assertThat(told).as("step 2: THE ASSERTION, Borg's words with the passphrase masked")
                .contains(KnownValueRedactor.PLACEHOLDER).doesNotContain(passphrase);
            assertThat(error + moving.lines).as("step 2: nowhere kept").doesNotContain(passphrase);
        } finally {
            detach(world);
        }
    }

    /**
     * A storage attached to a fresh repository of the test server and a Docker app of this server backing up to it,
     * with two kept folders and one not kept, each holding a file, on this machine's real paths.
     *
     * @param path       the repository's path, whose last name is also its passphrase (planted for a masking step)
     * @param apps       the apps a journey made, destroyed by {@link #detach}
     * @param savedRoot  the volume root setting before
     * @param fakeRoot   the fake host's own folder, removed by {@link #detach} as {@code root} is
     */
    record Attached(@NonNull String tag, @NonNull String path, @NonNull String passphrase,
                            @NonNull String name, int storageId, int app, @NonNull Path root,
                            @NonNull McpHttpSession admin, @NonNull List<Integer> apps, @Nullable String savedRoot,
                            @NonNull PrivateNetworkBootFixture networks, @NonNull Path fakeRoot) {
    }

    /** @return a storage on a fresh repository and an app backing up to it, deployed */
    private @NonNull Attached attach(@NonNull String kind) throws Exception {
        return attach(baseUrl(), kind);
    }

    /** {@link #attach(String)} for another journey of the same repository server (BorgRestoreJourneyTest). */
    static @NonNull Attached attach(@NonNull String baseUrl, @NonNull String kind) throws Exception {
        BorgServer repositories = server();
        LiveLane.requireImage(new HostService().clientFor(SERVER), "alpine:latest");
        String tag = McpCalls.letters();
        URI endpoint = URI.create(baseUrl + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        String path = BorgServer.ALLOWED + "/" + kind + "-" + tag;
        String passphrase = kind + "-" + tag;
        String name = "bg2 " + kind + " " + tag;
        Path root = Files.createDirectory(newWorld().resolve("volumes"));
        MADE.add(root.getParent());
        Path fakeRoot = null;
        String savedRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        PrivateNetworkBootFixture networks = null;
        List<Integer> apps = new ArrayList<>();
        try {
            fakeRoot = FakeHostVolumes.install().root();
            MADE.add(fakeRoot);
            FakeHostVolumes.realPaths = true;
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, root.toString());
            networks = new PrivateNetworkBootFixture();
            PrivateNetworkBootFixture.declare(StorageKinds.PRIVATE_NETWORKS, true);
            assertThat(borg(path, passphrase, "init", "--encryption", "repokey", BorgHelper.REPOSITORY).exitCode())
                .as("setup: the repository").isZero();
            repositories.authorize(BorgKeys.pendingPublicKey().fileLine());
            McpHttpSession.Answer attached = admin.call("backup_target_set", Map.of("name", name, "kind", "borg",
                "private_addresses_allowed", true, "settings", Map.of("address", repositories.address("root", path),
                    "host_key", Objects.requireNonNull(hostKey), "passphrase", passphrase, "keep_daily", 7,
                    "keep_weekly", 0, "keep_monthly", 0)));
            assertThat(attached.error()).as("setup: attached, " + attached.text()).isFalse();
            int storageId = Objects.requireNonNull(named(name)).get(BackupTargetModel.ID);
            HostFixtures.setVolumeRootKind(HostModel.localHostId(), HostFixtures.btrfs());
            // Its folders are made on this root from here on, whatever the area was known by for the world before.
            HostFixtures.newStorage(HostModel.localHostId());
            // A restore as a new app places it: the local server measured, as a live one is, with room for the app, a
            // database and a restored copy of each.
            HostFixtures.makeLocalPlaceable(4096);
            int app = dockerApp("bg2-app-" + tag, storageId);
            apps.add(app);
            InstanceVolumes.declare(app, "data", "/data", null, false);
            InstanceVolumes.declare(app, "logs", "/logs", null, false);
            InstanceVolumes.markKept(InstanceVolumes.declare(app, "cache", "/cache", null, false), false);
            new InstanceService().deploy(app);
            Files.writeString(Path.of(InstanceVolumes.hostPathFor(app, "data")).resolve("notes.txt"), "one");
            Files.writeString(Path.of(InstanceVolumes.hostPathFor(app, "logs")).resolve("app.log"), "started");
            Files.writeString(Path.of(InstanceVolumes.hostPathFor(app, "cache")).resolve("scratch"), "not kept");
            return new Attached(tag, path, passphrase, name, storageId, app, root, admin, apps, savedRoot, networks,
                fakeRoot);
        } catch (Exception | Error failed) {
            release(name, apps, networks, savedRoot, root, fakeRoot);
            throw failed;
        }
    }

    /** Removes what {@link #attach} and its journey made; never throws over the journey's own failure. */
    static void detach(@NonNull Attached world) {
        release(world.name(), world.apps(), world.networks(), world.savedRoot(), world.root(), world.fakeRoot());
    }

    /**
     * Removes what an attach made as far as it got: its apps, its storage, its networks and settings, and its two
     * folders whole, whoever owns what is in them (ContainerFolderRemoval); a folder left is the class's red at its
     * end ({@link #stopTheServer}).
     */
    private static void release(@NonNull String name, @NonNull List<Integer> apps,
                                @Nullable PrivateNetworkBootFixture networks, @Nullable String savedRoot,
                                @NonNull Path root, @Nullable Path fakeRoot) {
        // Its backup rows first: one a failed step left sending refuses its app's delete.
        try {
            Row made = named(name);
            if (made != null) {
                Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.TARGET_ID.eq(
                    made.get(BackupTargetModel.ID))).delete();
            }
        } catch (RuntimeException left) {
            System.out.println("BG2 CLEANUP: " + left.getMessage());
        }
        for (int app : apps) {
            try {
                new InstanceService().destroy(app, UnfinishedDestroys.Policy.REQUESTED);
            } catch (RuntimeException left) {
                System.out.println("BG2 CLEANUP: " + left.getMessage());
            }
        }
        try {
            Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(name)).delete();
        } catch (RuntimeException left) {
            // An app a failed step left holding the storage keeps it named.
            System.out.println("BG2 CLEANUP: " + left.getMessage());
        }
        if (networks != null) {
            try {
                networks.close();
            } catch (RuntimeException left) {
                System.out.println("BG2 CLEANUP: " + left.getMessage());
            }
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedRoot);
        HostFixtures.newStorage(HostModel.localHostId());
        FakeHostVolumes.uninstall();
        FakeHostVolumes.realPaths = false;
        try {
            ContainerFolderRemoval.remove(root.getParent());
        } catch (IOException | RuntimeException left) {
            System.out.println("BG2 CLEANUP: " + root.getParent() + " " + left.getMessage());
        }
        letGo(root.getParent());
        if (fakeRoot != null) {
            try {
                ContainerFolderRemoval.remove(fakeRoot);
            } catch (IOException | RuntimeException left) {
                System.out.println("BG2 CLEANUP: " + fakeRoot + " " + left.getMessage());
            }
        }
    }

    /**
     * A new world's folder, its lock taken before the folder exists, so no other run's attach ever takes it for one a
     * killed run left; every world nobody holds is removed first.
     */
    static @NonNull Path newWorld() throws IOException {
        clearAbandonedWorlds();
        Files.createDirectories(WORLDS);
        Path world = WORLDS.resolve("bg2-world-" + ProcessHandle.current().pid() + "-" + UUID.randomUUID());
        FileChannel lock = FileChannel.open(lockOf(world), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        lock.lock();
        HELD.put(world, lock);
        return Files.createDirectory(world);
    }

    /**
     * Removes every world whose lock no process holds (its run ended without detaching), whoever owns what is in it.
     *
     * @return the worlds removed
     */
    static @NonNull List<Path> clearAbandonedWorlds() throws IOException {
        List<Path> removed = new ArrayList<>();
        if (!Files.isDirectory(WORLDS)) {
            return removed;
        }
        List<Path> worlds;
        try (var listed = Files.list(WORLDS)) {
            worlds = listed.filter(Files::isDirectory).toList();
        }
        for (Path world : worlds) {
            if (HELD.containsKey(world)) {
                continue;
            }
            Path lockFile = lockOf(world);
            if (Files.exists(lockFile)) {
                try (FileChannel lock = FileChannel.open(lockFile, StandardOpenOption.WRITE)) {
                    if (lock.tryLock() == null) {
                        continue;
                    }
                    ContainerFolderRemoval.remove(world);
                } catch (OverlappingFileLockException ownedHere) {
                    continue;
                }
            } else {
                ContainerFolderRemoval.remove(world);
            }
            Files.deleteIfExists(lockFile);
            removed.add(world);
        }
        return removed;
    }

    /** Gives back this process's hold of a world and removes its lock file. */
    private static void letGo(@NonNull Path world) {
        FileChannel lock = HELD.remove(world);
        try {
            if (lock != null) {
                lock.close();
            }
            Files.deleteIfExists(lockOf(world));
        } catch (IOException left) {
            System.out.println("BG2 CLEANUP: " + world + " " + left.getMessage());
        }
    }

    private static @NonNull Path lockOf(@NonNull Path world) {
        return world.resolveSibling(world.getFileName() + ".lock");
    }

    /** A backup's run as a test reads it: each step's line, and a stop asked once Borg said how far it read. */
    private static final class Recorded implements BackupRun {

        final List<String> lines = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final boolean stops;
        private volatile boolean asked;
        private volatile int backup;
        volatile String inspected = "";
        /** The helper the stop was asked of, once asked. */
        volatile @Nullable String helper;
        /** Run once at the first step's end, the app's folders held and nothing sent yet; null for none. */
        volatile @Nullable Work beforeSending;

        Recorded(boolean stops) {
            this.stops = stops;
        }

        @Override
        public void stepDone(@NonNull Microcopy detail) {
            Work hook = this.beforeSending;
            this.beforeSending = null;
            if (hook != null) {
                try {
                    hook.run();
                } catch (IOException failed) {
                    throw new UncheckedIOException(failed);
                }
            }
            this.lines.add("done: " + TenantConduits.operator().text(detail));
        }

        @Override
        public void stepSkipped() {
            this.lines.add("skipped");
        }

        @Override
        public void stepUndone(@NonNull Microcopy why) {
            this.lines.add("undone: " + TenantConduits.operator().text(why));
        }

        @Override
        public void progress(@NonNull Microcopy line) {
            this.lines.add("progress: " + TenantConduits.operator().text(line));
        }

        @Override
        public void outcome(@NonNull Microcopy outcome) {
            this.lines.add("outcome: " + TenantConduits.operator().text(outcome));
        }

        @Override
        public void lead(@NonNull Microcopy lead) {
        }

        @Override
        public java.time.@Nullable Duration took() {
            return null;
        }

        @Override
        public OperationCall.@NonNull StopListening onStop(@NonNull Runnable listener) {
            return OperationCall.StopListening.NONE;
        }

        @Override
        public boolean stopAsked() {
            // Asked as soon as the helper runs: what it was given is read first, then it is stopped.
            if (this.stops && !this.asked && this.backup != 0) {
                try {
                    this.helper = runningHelper(this.backupApp());
                    Map<String, Object> helper = new HostService().clientFor(SERVER).inspectContainer(this.helper);
                    this.inspected = String.valueOf(helper.get("Config"));
                } catch (IOException unread) {
                    this.inspected = "unread: " + unread.getMessage();
                }
                this.asked = true;
            }
            return this.asked;
        }

        @Override
        public void following(int backupId) {
            this.backup = backupId;
        }

        private int backupApp() {
            return Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(this.backup))
                .get(InstanceBackupModel.INSTANCE_ID);
        }
    }

    /** @return a docker app on this server sleeping in alpine, backing up to the storage */
    static int dockerApp(@NonNull String name, int storageId) {
        return containerApp(name, storageId, Map.of("image", "alpine", "tag", "latest",
            "command", "/bin/sh -c \"trap 'exit 0' TERM; while true; do sleep 1; done\""));
    }

    /** @return a docker app on this server running redis, whose image keeps /data as a Docker volume, backing up to it */
    static int volumeApp(@NonNull String name, int storageId) {
        return containerApp(name, storageId, Map.of("image", "redis", "tag", "7-alpine"));
    }

    private static int containerApp(@NonNull String name, int storageId, @NonNull Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        row.set(InstanceModel.HOST_ID, HostModel.localHostId());
        row.set(InstanceModel.BACKUP_TARGET_ID, storageId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /**
     * @return a system container of the fake Incus runtime on an Incus record of this machine (whose Docker runs its
     *         helpers), its daemon holding it with its hostname as its one file, backing up to the storage
     */
    static int guestApp(@NonNull String name, int storageId) {
        FakeNativeDaemons.register();
        int incus = HostFixtures.admittedIncusHost("bg8-incus-" + name);
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, FakeNativeDaemons.nativeKind().toString());
        row.set(InstanceModel.SETTINGS, new java.util.LinkedHashMap<>(Map.of("image", "fake/image")));
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
        row.set(InstanceModel.HOST_ID, incus);
        row.set(InstanceModel.BACKUP_TARGET_ID, storageId);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        // Owned by its record, as a guest Hohenheim made is: a deploy converges onto it, never refuses it as foreign.
        String handle = FakeNativeDaemons.handleOf(id);
        FakeNativeDaemons.restore(incus, handle + "=stopped");
        FakeNativeDaemons.daemonOf(incus).get(handle).data.put("hostname", name);
        return id;
    }

    /** Takes a {@link #guestApp} away with its Incus record. */
    static void removeGuest(int guest) {
        Row row = Models.get(InstanceModel.class).findById(guest);
        Integer incus = row == null ? null : row.get(InstanceModel.HOST_ID);
        Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(guest)).delete();
        Models.get(InstanceDeviceModel.class).find().where(InstanceDeviceModel.INSTANCE_ID.eq(guest)).delete();
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(guest)).delete();
        if (incus != null) {
            // Its row went to the trash: deleted for good through the Trash's own verb, then its server.
            Map<String, FakeNativeDaemons.FakeWorkload> daemon = FakeNativeDaemons.daemonOf(incus);
            HostFixtures.remove(incus);
            daemon.clear();
        }
    }

    /** @return the helper sending the app's backup now, once it runs */
    private static @NonNull String runningHelper(int app) throws IOException {
        Row sending = Models.get(InstanceBackupModel.class).find().noCache()
            .where(InstanceBackupModel.INSTANCE_ID.eq(app))
            .where(InstanceBackupModel.STATUS.eq(InstanceBackupModel.STATUS_UPLOADING)).first();
        Object helper = sending == null ? null : RawValues.map(RawValues.map(sending.get(
            InstanceBackupModel.SUMMARY)).get(InstanceBackupModel.SUMMARY_RUN)).get("helper");
        if (!(helper instanceof String handle) || !Boolean.TRUE.equals(BorgHelper.exists(SERVER, handle))
                || !(new HostService().clientFor(SERVER).inspectContainer(handle).get("State") instanceof Map<?, ?> state)
                || !Boolean.TRUE.equals(state.get("Running"))) {
            throw new IOException("no helper sends a backup of app " + app + " yet: its newest row is "
                + latestStatus(app) + ", helper " + helper);
        }
        return handle;
    }

    /** @return the names of the archives the repository holds, Borg's checkpoints included */
    static @NonNull List<String> archives(@NonNull String path, @NonNull String passphrase)
            throws IOException {
        String listed = borg(path, passphrase, "list", "--short", "--consider-checkpoints", BorgHelper.REPOSITORY)
            .output();
        return listed.isBlank() ? List.of() : List.of(listed.strip().split("\n"));
    }

    /** Work on the repository's server a run's hook does. */
    private interface Work {
        void run() throws IOException;
    }

    /**
     * Leaves Borg's own checkpoint of an archive that was never finished: a create that reads random bytes without
     * end, checkpointing every second, stopped by the daemon (TERM, as a person's stop ends a helper) once it read
     * 20 MB for three seconds.
     *
     * AIDEV-NOTE: /dev/zero is no stand-in: Borg reads its all-zero chunks on a path where it neither checkpoints
     * nor heeds SIGINT (measured 2026-12-17: 220 GB read, no checkpoint, still running after five minutes). With random
     * bytes the SIGINT went unheeded too (run 152), and each wait for it cost a minute: the checkpoint is the periodic
     * one, the end the daemon's stop.
     */
    private static void interrupted(@NonNull String path, @NonNull String passphrase, @NonNull String name)
            throws Exception {
        BorgServer repositories = server();
        DockerClient docker = new HostService().clientFor(SERVER);
        String handle = BorgHelper.start(SERVER, BorgAddress.parse(repositories.address("root", path)),
            InetAddress.getByName(repositories.host()), new BorgHelper.Secrets(Objects.requireNonNull(testKey)
                .privateKey(), Objects.requireNonNull(hostKey), passphrase, null),
            List.of("create", "--read-special", "--checkpoint-interval", "1", "--progress", "--log-json",
                BorgHelper.ARCHIVE_PREFIX + name, "/dev/urandom"), BorgHelper.Launch.PLAIN, null);
        Pattern read = Pattern.compile("\"original_size\": ([0-9]+)");
        AtomicReference<Long> readingSince = new AtomicReference<>();
        // Read for three seconds and 20 MB: past Borg's one-second checkpoint interval, so a checkpoint was committed
        // (a stop at once after 20 MB left none, run 153).
        Retry.of(Backoff.fixed(Duration.ofMillis(200)), 600).run(() -> {
            String said = docker.containerLogs(handle, false, true, 5);
            Matcher sized = read.matcher(said == null ? "" : said);
            long most = 0;
            while (sized.find()) {
                most = Math.max(most, Long.parseLong(sized.group(1)));
            }
            if (most > 0) {
                readingSince.compareAndSet(null, System.nanoTime());
            }
            Long since = readingSince.get();
            if (most < 20_000_000L || since == null || millisSince(since) < 3000) {
                throw new IOException("Borg has read " + most + " bytes of " + name);
            }
            return most;
        });
        BorgHelper.stop(SERVER, handle);
        BorgHelper.Outcome ended = BorgHelper.follow(SERVER, handle, Duration.ofMinutes(1), BorgHelper.Watch.NONE);
        System.out.println("BG2 INTERRUPTED " + name + ": exited " + ended.exitCode() + ", stopped "
            + ended.stopped());
    }

    /** @return the status of the app's newest backup row */
    private static @Nullable String latestStatus(int app) {
        Row row = Models.get(InstanceBackupModel.class).find().noCache().where(InstanceBackupModel.INSTANCE_ID.eq(app))
            .orderBy(InstanceBackupModel.ID, SortOrder.DESC).first();
        return row == null ? null : row.get(InstanceBackupModel.STATUS);
    }

    /** @return a backup run on a thread of its own, as the test's operator, against the test's database */
    static @NonNull CompletableFuture<Integer> inBackground(@NonNull Supplier<Integer> backup) {
        AtomicReference<Integer> made = new AtomicReference<>();
        SqlDatasource datasource = APP.database();
        return CompletableFuture.runAsync(ExecutionContext.wrap(() -> Db.run(datasource,
            () -> made.set(backup.get())))).thenApply(ignored -> made.get());
    }

    /** @return every held copy of a folder under the volume root: {@code <folder>@<label>} */
    static @NonNull List<Path> heldCopies(@NonNull Path root) throws IOException {
        try (var walk = Files.walk(root, 2)) {
            return walk.filter(entry -> entry.getFileName().toString().contains("@")).toList();
        }
    }

    static @Nullable Row named(@NonNull String name) {
        return Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(name)).first();
    }

    static @NonNull String reveal(@NonNull AccessContext operator, @NonNull RevealableSecret secret,
                                          @NonNull Object id, @NonNull String setting) {
        return Objects.requireNonNull(RevealableSecret.reveal(operator, secret.id().toString(), String.valueOf(id),
            "settings." + setting), "revealed to the operator");
    }

    /** @return whether the dashboard says the storage's passphrase was never shown */
    static boolean attention(@NonNull AccessContext operator, @NonNull String name) {
        for (AttentionItem item : AttentionCollector.collect()) {
            if (item.title() != null && operator.text(item.title()).contains(name)) {
                return true;
            }
        }
        return false;
    }
}
