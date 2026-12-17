package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.ControllerIdentityModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.backup.borg.BorgAddress;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgKeys;
import be.elevenways.hohenheim.server.backup.borg.BorgRepository;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageProblem;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.cms.HohenheimSecrets;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.hohenheim.test.network.PrivateNetns;
import be.elevenways.hohenheim.test.stack.StackServiceSecretsTest;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.secret.RevealableSecret;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.security.SshKeyPair;
import be.elevenways.zenit.server.storage.CommonStorageProblem;
import be.elevenways.zenit.server.storage.StorageCheck;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.server.storage.StorageProblem;
import be.elevenways.zenit.test.support.PrivateNetworkBootFixture;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A Borg repository as a storage (design BG0 module 1), against a real {@code borg serve} behind a real sshd in a
 * container of the test machine's own Docker, every helper a real container of Hohenheim's Borg image built by
 * Hohenheim's own builder: added by tool, its server's key confirmed, its sign-in refused with the key to add, created,
 * its passphrase and key shown once (the attention item before and after), opened by a fresh client with the sheet's
 * address and passphrase alone, an existing repository attached unchanged, a repository created by a Save that failed
 * after it attached by the next Save with the passphrase kept; each Test answer of the design's table as its own row;
 * and two helpers on one repository at once, the second refused and the repository clean.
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
        }
    }

    /** The repository's server, started at the first test: its image built by Hohenheim's builder when absent. */
    private static synchronized @NonNull BorgServer server() throws IOException {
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
    private static BorgHelper.@NonNull Outcome borg(@NonNull String path, @Nullable String passphrase,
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

    private static @Nullable Row named(@NonNull String name) {
        return Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(name)).first();
    }

    private static @NonNull String reveal(@NonNull AccessContext operator, @NonNull RevealableSecret secret,
                                          @NonNull Object id, @NonNull String setting) {
        return Objects.requireNonNull(RevealableSecret.reveal(operator, secret.id().toString(), String.valueOf(id),
            "settings." + setting), "revealed to the operator");
    }

    /** @return whether the dashboard says the storage's passphrase was never shown */
    private static boolean attention(@NonNull AccessContext operator, @NonNull String name) {
        for (AttentionItem item : AttentionCollector.collect()) {
            if (item.title() != null && operator.text(item.title()).contains(name)) {
                return true;
            }
        }
        return false;
    }
}
