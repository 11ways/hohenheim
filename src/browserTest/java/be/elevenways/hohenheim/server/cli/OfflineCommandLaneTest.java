package be.elevenways.hohenheim.server.cli;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.HohenheimHost;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.hohenheim.server.task.BackupControlPlane;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.DockerTransport;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusTransport;
import be.elevenways.hohenheim.server.incus.IncusWebSocket;
import be.elevenways.hohenheim.server.trap.TrapDoor;
import be.elevenways.hohenheim.server.util.Http11;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.migration.InstallsAt;
import be.elevenways.hohenheim.test.instance.FakeIncusTransport;
import be.elevenways.zenit.auth.server.PasswordService;
import be.elevenways.zenit.auth.server.SetPasswordOfflineCommand;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.zenit.auth.model.ApiKeyModel;
import be.elevenways.zenit.auth.model.GrantModel;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.CarryKeysOfflineCommand;
import be.elevenways.zenit.auth.server.CreateAccountOfflineCommand;
import be.elevenways.zenit.auth.server.DisableAccountOfflineCommand;
import be.elevenways.zenit.auth.server.GrantPermissionOfflineCommand;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.auth.server.RevokeKeyOfflineCommand;
import be.elevenways.zenit.auth.server.ServiceKeyOfflineCommand;
import be.elevenways.zenit.auth.server.UnseatAdministratorOfflineCommand;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.common.orm.history.ActionModel;
import be.elevenways.zenit.common.orm.history.ChangeModel;
import be.elevenways.zenit.common.orm.history.ChangeOp;
import be.elevenways.zenit.common.orm.history.HistorySettings;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.security.AccountabilityOrigin;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.server.cli.OfflineCommand;
import be.elevenways.zenit.test.support.HistoryTestSupport;
import be.elevenways.zenit.test.support.HostProcess;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.migration.ColumnDefinition;
import be.elevenways.zenit.common.orm.migration.Migration;
import be.elevenways.zenit.common.orm.migration.MigrationException;
import be.elevenways.zenit.common.orm.migration.operation.CreateTableOperation;
import be.elevenways.zenit.common.orm.migration.operation.DataOperation;
import be.elevenways.zenit.common.orm.migration.operation.MigrationOperation;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.cli.BuildInfoCommand;
import be.elevenways.zenit.server.cli.EncryptionKeySurveyCommand;
import be.elevenways.zenit.server.cli.HistorySecretSurveyCommand;
import be.elevenways.zenit.server.cli.HostConsole;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import be.elevenways.zenit.server.cli.OfflineCommands;
import be.elevenways.zenit.server.cli.PurgeHistorySecretsCommand;
import be.elevenways.zenit.server.cli.ReencryptSecretsCommand;
import be.elevenways.zenit.server.cli.RetireEncryptionKeyCommand;
import be.elevenways.zenit.server.cli.RotateEncryptionKeyCommand;
import be.elevenways.zenit.server.orm.SqliteDatasource;
import be.elevenways.zenit.server.orm.backup.RecoveryArchive;
import be.elevenways.zenit.server.orm.backup.SnapshotFormat;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.SchemaSnapshot;
import be.elevenways.zenit.test.support.TestSqliteFiles;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ConnectException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The break-glass lane as an OPERATOR reaches it: through hohenheim's own production
 * dispatch, not through the framework registry directly.
 *
 * AIDEV-NOTE: this class exists because the framework's coverage of {@code OfflineCommands}
 * was ITSELF the only consumer. zenit's OfflineCommandsTest and zenit-auth's
 * PasswordAdministrationTest both call {@code OfflineCommands.runIfRequested} directly, so
 * both stayed green for months while NO application dispatched it -- {@code --set-password}
 * was unreachable in every deployed jar and {@code --offline-help} printed nothing anywhere.
 * A test that calls the registry proves the registry; only a test that goes through
 * {@link OfflineBoot} proves that this host has the lane at all. Never "simplify" this into
 * a direct OfflineCommands call.
 */
class OfflineCommandLaneTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final HohenheimHost HOST = new HohenheimHost();

    private static final String EMAIL = "locked-out-admin@hohenheim.local";
    private static final String FORGOTTEN = "the forgotten password";
    private static final String CHOSEN = "chosen offline password";

    /** M023_KeptDatabases, which Starfleet and Daystrom applied an earlier body of while it was open. */
    private static final String EARLIER_BODY_VERSION = "2026_12_04_000004";

    /** The checksum those installs recorded: M023's at hohenheim 4bea55d3, as that commit's migration pin names it. */
    private static final String EARLIER_BODY_CHECKSUM =
        "5f6b3f288bc66a4d867b7a955a0e32cfbeffd05e5e07de771d82d775c799f636";

    private static Datasource fixtureDatasource;

    @BeforeAll
    static void setUp() throws Exception {
        // The pool zenit-auth's models captured; the lane opens and closes its OWN, so this
        // one survives the whole class and must be released by hand at the end.
        fixtureDatasource = HohenheimDatabase.datasource();
    }

    @AfterAll
    static void tearDown() throws Exception {
        // The lane CLOSES the datasource it opened, which is correct for a process about to
        // exit and fatal for the next class in a shared JVM. Hand the fork a live one back.
        if (fixtureDatasource != null) {
            fixtureDatasource.close();
        }
    }

    @Test
    void theHostDispatchesEveryOfflineCommandAndRecoversALockedOutAdministrator()
            throws IOException {

        // 1. A normal boot pays for none of it: no discovery scan, no settings reload, no
        //    pool. The lane only engages when the invocation names an option.
        Datasource beforeAnything = Datasources.getDefault();
        assertThat(offline(new String[0], line -> { }))
            .as("step 1: an argument-less boot must not claim the run")
            .isFalse();
        assertThatThrownBy(() -> offline(new String[] {"serve"}, line -> { }))
            .as("step 1: a non-option argument is refused, the gate's answer before anything opens")
            .isInstanceOf(OfflineCommandException.class);
        assertThat(Datasources.getDefault())
            .as("step 1: a normal boot must not have opened a second datasource")
            .isSameAs(beforeAnything);

        // 2. --offline-help is how an operator FINDS the lane, and it must list hohenheim's
        //    own migrated commands next to the framework's recovery command. This is the
        //    assertion that was impossible before ServerMain dispatched anything at all.
        List<String> help = new ArrayList<>();
        assertThat(offline(new String[] {OfflineCommands.HELP_FLAG}, help::add))
            .as("step 2: --offline-help must claim the run")
            .isTrue();
        assertThat(String.join("\n", help))
            .as("step 2: every offline command must be listed")
            .contains(SetPasswordOfflineCommand.FLAG)
            .contains(BackupControlPlaneCommand.FLAG)
            .contains(RestoreControlPlaneCommand.FLAG)
            .contains(ListControlPlaneBackupsCommand.FLAG)
            .contains(RotateEncryptionKeyCommand.FLAG)
            .contains(ReencryptSecretsCommand.FLAG)
            .contains(EncryptionKeySurveyCommand.FLAG)
            .contains(RetireEncryptionKeyCommand.FLAG)
            .contains(HistorySecretSurveyCommand.FLAG)
            .contains(PurgeHistorySecretsCommand.FLAG)
            .contains(CheckLocalHostCommand.FLAG)
            .contains(HelperLevelCommand.FLAG)
            .contains(SshTrapDoorCommand.FLAG);

        // 3. THE recovery path this whole lane exists for: an installation whose only
        //    administrator password is lost, with no HTTP server and no mail lane.
        UUID userId = createUser();
        PasswordService.setPassword(userId, FORGOTTEN);
        assertThat(PasswordService.verifyPassword(userId, FORGOTTEN))
            .as("step 3: the fixture password must be installed before recovery")
            .isTrue();

        assertThat(offline(new String[] {
            SetPasswordOfflineCommand.FLAG,
            SetPasswordOfflineCommand.EMAIL_OPTION, EMAIL,
            SetPasswordOfflineCommand.PASSWORD_OPTION, CHOSEN
        }, line -> { })).as("step 3: --set-password must claim the run").isTrue();

        // The DATABASE decides whether this worked, never the return value: a lane that
        // reported success while changing nothing is exactly the shape being fixed here.
        assertThat(PasswordService.verifyPassword(userId, CHOSEN))
            .as("step 3: the new password must be stored through the product's own hasher")
            .isTrue();
        assertThat(PasswordService.verifyPassword(userId, FORGOTTEN))
            .as("step 3: the lost password must no longer work")
            .isFalse();
        assertThat(PasswordService.mustRotate(userId))
            .as("step 3: an operator-set password must be provisional")
            .isTrue();

        // 4. The ORDERING requirement: the datasource is registered BEFORE dispatch, so a
        //    command sees the same ORM a booted server would. Proven by a command whose
        //    refusal can only be COMPOSED by querying backup_targets -- "(none configured)"
        //    is the result of a live ORM read, not a constant.
        Zenit.SETTINGS_VALUES.setValue(
            HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, "");
        Datasource beforeLane = Datasources.getDefault();
        assertThatThrownBy(() -> offline(
                new String[] {ListControlPlaneBackupsCommand.FLAG}, line -> { }))
            .as("step 4: the command must reach the database-backed destination check")
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Configured targets: (none configured)");
        assertThat(Datasources.getDefault())
            .as("step 4: the lane must have registered its own datasource before dispatching")
            .isNotSameAs(beforeLane)
            .isSameAs(HohenheimDatabase.datasource());

        // 5. An ambiguous invocation is REFUSED, never silently narrowed -- and the refusal
        //    is now the FRAMEWORK's, taken before any command's run() is entered. Dispatch
        //    performs exactly one command chosen in discovery order, so without it a
        //    rotate+re-encrypt pair would perform an arbitrary half and report success, and
        //    the operator would then retire a key that is still decrypting live rows.
        //    hohenheim's own per-command guards are DELETED: whichever command wins discovery
        //    decides, so one unguarded command (zenit-auth's --set-password) reopened the hole
        //    for every other, and a consumer could not close that from its own side.
        assertThatThrownBy(() -> offline(new String[] {
                RotateEncryptionKeyCommand.FLAG, ReencryptSecretsCommand.FLAG}, line -> { }))
            .as("step 5: two key-rotation steps in one invocation must refuse")
            .isInstanceOf(OfflineCommandException.class)
            .hasMessageContaining("Exactly ONE runs per invocation")
            .hasMessageContaining(RotateEncryptionKeyCommand.FLAG)
            .hasMessageContaining(ReencryptSecretsCommand.FLAG);

        // 5b. The SAME trap across lanes, which is why a per-lane guard was never enough:
        //     a pair spanning two lanes is picked apart by the very same discovery-order
        //     dispatch. Whichever of these wins discovery, the invocation is refused.
        assertThatThrownBy(() -> offline(new String[] {
                PurgeHistorySecretsCommand.FLAG, RotateEncryptionKeyCommand.FLAG}, line -> { }))
            .as("step 5b: two commands from DIFFERENT lanes must refuse just as loudly")
            .isInstanceOf(OfflineCommandException.class)
            .hasMessageContaining("Exactly ONE runs per invocation");
        assertThatThrownBy(() -> offline(new String[] {
                HistorySecretSurveyCommand.FLAG, PurgeHistorySecretsCommand.FLAG}, line -> { }))
            .as("step 5b: survey plus purge is ambiguous and must never silently pick one")
            .isInstanceOf(OfflineCommandException.class)
            .hasMessageContaining("Exactly ONE runs per invocation");

        // 5c. The gap a consumer could NOT close: --set-password never guarded anything, so
        //     if it won discovery the companion silently vanished. The framework refusal is
        //     the only thing that can cover it, and it does.
        assertThatThrownBy(() -> offline(new String[] {
                SetPasswordOfflineCommand.FLAG,
                SetPasswordOfflineCommand.EMAIL_OPTION, EMAIL,
                SetPasswordOfflineCommand.PASSWORD_OPTION, CHOSEN,
                BackupControlPlaneCommand.FLAG}, line -> { }))
            .as("step 5c: an unguarded framework command must be covered too")
            .isInstanceOf(OfflineCommandException.class)
            .hasMessageContaining("Exactly ONE runs per invocation")
            .hasMessageContaining(SetPasswordOfflineCommand.FLAG);

        // 6. An option value is REQUIRED where the flag needs one, and the refusal names
        //    the flag instead of running against nothing.
        assertThatThrownBy(() -> offline(
                new String[] {RestoreControlPlaneCommand.FLAG}, line -> { }))
            .as("step 6: restore without an archive pointer must refuse by name")
            .isInstanceOf(OfflineCommandException.class)
            .hasMessageContaining(RestoreControlPlaneCommand.FLAG);

        // 6b. A MISTYPED break-glass flag is refused by the argv gate before the lane opens
        //     anything: an operator typing --restore-control-plan meant to replace this very
        //     database, so it must neither boot a server on it nor touch it. Through the host
        //     console the refusal is a message and exit status 1, never a stack trace.
        Datasource beforeTypo = Datasources.getDefault();
        assertThatThrownBy(() -> offline(new String[] {
                "--restore-control-plan", "archive.zrec"}, line -> { }))
            .as("step 6b: an undeclared option is refused by name")
            .isInstanceOf(OfflineCommandException.class)
            .hasMessageContaining("--restore-control-plan");
        assertThat(Datasources.getDefault())
            .as("step 6b: and the refusal came before any datasource was opened")
            .isSameAs(beforeTypo);
        List<String> errors = new ArrayList<>();
        int[] exitStatus = {-1};
        HostConsole typoConsole = new HostConsole(line -> { }, errors::add, status -> exitStatus[0] = status);
        assertThat(ServerZenitRuntime.answerLanes(new String[] {"--restore-control-plan", "x"}, typoConsole, HOST))
            .as("step 6b: the host face claims the run so main never boots")
            .isTrue();
        assertThat(exitStatus[0]).as("step 6b: with exit status 1").isEqualTo(1);
        assertThat(String.join("\n", errors))
            .as("step 6b: and the refusal on stderr").contains("--restore-control-plan");

        // 6c. Beside a server that is starting a command waits a minute for the lock of its file, whatever else the
        //     address says; a time of the operator's own and another database's address stay as they are.
        assertThat(List.of(HohenheimDatabase.offlineUrl("jdbc:sqlite:/a.db"),
                HohenheimDatabase.offlineUrl("jdbc:sqlite:/a.db?foreign_keys=on"),
                HohenheimDatabase.offlineUrl("jdbc:sqlite:/a.db?busy_timeout=9"),
                HohenheimDatabase.offlineUrl("jdbc:postgresql://db/hohenheim")))
            .as("step 6c: the wait for a lock").containsExactly("jdbc:sqlite:/a.db?busy_timeout=60000",
                "jdbc:sqlite:/a.db?foreign_keys=on&busy_timeout=60000", "jdbc:sqlite:/a.db?busy_timeout=9",
                "jdbc:postgresql://db/hohenheim");

        // 6d. An archive made by hand is written down without a task system, whose boot registers its model, so the
        //     dashboard knows of it.
        Model booted = Models.get(SystemTaskHistoryModel.MODEL_ID);
        HohenheimDatabase.openOfflineDatasource();
        SystemTaskHistoryModel runs = new SystemTaskHistoryModel(Datasources.getDefault());
        long before = runs.find().count();
        if (booted != null) {
            Models.unregisterInstance(booted);
        }
        try {
            BackupControlPlane.madeByHand(Now.instant());
        } finally {
            if (booted != null) {
                Models.registerInstance(booted);
            }
        }
        assertThat(runs.find().count()).as("step 6d: THE ASSERTION, the run stands").isEqualTo(before + 1);
        HohenheimDatabase.closeDatasource();

        // 7. The lane reads the chain a boot reads, settings/local.dry under the settings root
        //    included: this is what makes a database.encryption.key_file override there apply
        //    to a break-glass command exactly as it does to a boot.
        assertThat(ServerSettings.VALUES.getLoadedSources())
            .as("step 7: the lane's chain carries the operator's settings/local.dry")
            .anySatisfy(source -> assertThat(source.describe())
                .isEqualTo(ServerZenitRuntime.localSettingsFile().toString()));

        // 8. THE wiring itself. Everything above proves OfflineBoot works; this proves the
        //    application ENTRY POINT reaches it, which is the half that was missing. The
        //    same method main() calls, so no dispatch can exist in a test and not in the
        //    deployed jar -- and a normal boot still falls through it untouched.
        assertThat(ServerZenitRuntime.answerLanes(new String[] {OfflineCommands.HELP_FLAG}, HostConsole.SYSTEM, HOST))
            .as("step 8: the entry point must claim an offline invocation")
            .isTrue();
        assertThat(ServerZenitRuntime.answerLanes(new String[0], HostConsole.SYSTEM, HOST))
            .as("step 8: the entry point must fall through to a normal boot without flags")
            .isFalse();

        // 8b. The entry point's argv gate runs BEFORE the migration lane: a typo beside
        //     --run-migrations is refused in words, exit 1, and no datasource is opened for it.
        List<String> entryErrors = new ArrayList<>();
        int[] entryExit = {-1};
        Datasource beforeEntryTypo = Datasources.getDefault();
        assertThat(ServerZenitRuntime.answerLanes(new String[] {"--run-migrations", "--no-such-flag"},
                new HostConsole(line -> { }, entryErrors::add, status -> entryExit[0] = status), HOST))
            .as("step 8b: the entry point claims the refused invocation so main never boots")
            .isTrue();
        assertThat(entryExit[0]).as("step 8b: with exit status 1").isEqualTo(1);
        assertThat(String.join("\n", entryErrors))
            .as("step 8b: and a readable refusal naming the typo").contains("--no-such-flag");
        assertThat(Datasources.getDefault())
            .as("step 8b: refused before the migration lane opened anything").isSameAs(beforeEntryTypo);
    }

    /**
     * Every account command zenit-auth gives a host, as the jar runs them: in a process that never boots, so nothing a
     * module's init registers is there. Each does its work and is in the history as the operator's at the machine.
     */
    @Test
    void everyAccountCommandIsInTheHistoryOfAServerThatDidNotStart(@TempDir Path folder) throws Exception {
        liveDatasource();
        Model users = Models.get(UserModel.class);
        Model keys = Models.get(ApiKeyModel.class);
        UUID locked = ApiSupport.user("no-way-in@hohenheim.local", "No Way In");
        PasswordService.setPassword(locked, FORGOTTEN);
        UUID lostKey = ApiKeyService.create(locked, "lost key", List.of("*"), null).row().get(ApiKeyModel.ID);
        String keyCode = RecordCodes.codeUnjudged(ApiKeyModel.MODEL_ID, lostKey.toString());
        String tool = "Deploy tool";
        Map<String, List<String>> options = new LinkedHashMap<>();
        options.put(SetPasswordOfflineCommand.FLAG, List.of("--email", "no-way-in@hohenheim.local",
            "--password", CHOSEN));
        options.put(CreateAccountOfflineCommand.FLAG, List.of("--email", "second-way-in@hohenheim.local",
            "--administrator"));
        options.put(RevokeKeyOfflineCommand.FLAG, List.of("--key", keyCode));
        options.put(ServiceKeyOfflineCommand.FLAG, List.of("--name", tool, "--administrator",
            "--token-file", folder.resolve("token").toString()));
        options.put(GrantPermissionOfflineCommand.FLAG, List.of("--name", tool, "--permission", "auth.activity.view"));
        options.put(UnseatAdministratorOfflineCommand.FLAG, List.of("--name", tool));
        options.put(DisableAccountOfflineCommand.FLAG, List.of("--name", tool));

        // 1. They are all the module has; its one other command reads a second database, which KeyCarryJourneyTest has.
        List<String> offered = OfflineCommands.commandsByFlag().values().stream()
            .filter(command -> command.getClass().getPackage() == SetPasswordOfflineCommand.class.getPackage())
            .map(OfflineCommand::flag).filter(flag -> !flag.equals(CarryKeysOfflineCommand.FLAG)).toList();
        assertThat(options.keySet()).as("step 1: an account command added later is walked here too")
            .containsExactlyInAnyOrderElementsOf(offered);

        // 2. Each runs through the host's own entry point, and no history stops or misses one.
        String[] lines = options.entrySet().stream()
            .map(command -> command.getKey() + "\n" + String.join("\n", command.getValue())).toArray(String[]::new);
        Map<SettingDefinition<?>, String> settings = HostProcess.beside(APP.databaseLocation());
        settings.put(HistorySettings.ENABLED, "true");
        Path log = folder.resolve("run").resolve("offline.log");
        ProcessOutcome outcome = HostProcess.run(Subprocess.ofJavaMain(NeverBooted.class, lines), settings,
            Duration.ofMinutes(1), log);
        String said = Files.readString(log);
        assertThat(outcome.exitCode()).as("step 2: every command ran:\n" + said).isZero();
        assertThat(said).as("step 2: nothing is missing in the history").doesNotContain("Not in the history");

        // 3. The password is set, and the account's history says so, by the operator at the machine.
        assertThat(PasswordService.verifyPassword(locked, CHOSEN)).as("step 3: the password works").isTrue();
        assertThat(offlineFacts(users, locked)).as("step 3: the set password")
            .containsExactly("zenit:password_set");

        // 4. The new account: made with its password in one act.
        Row second = users.find().noCache().where(UserModel.EMAIL.eq("second-way-in@hohenheim.local")).first();
        assertThat(second).as("step 4: the account is there").isNotNull();
        assertThat(offlineFacts(users, second.get(UserModel.ID))).as("step 4: made, with its password")
            .containsExactly("zenit:password_set");

        // 5. The key: revoked, and said so on the key.
        assertThat(offlineFacts(keys, lostKey)).as("step 5: the revoked key").containsExactly("zenit:api_key_revoked");

        // 6. The tool's account: made, and disabled last; its new key is recorded as made.
        Row service = users.find().noCache().where(UserModel.DISPLAY_NAME.eq(tool)).first();
        assertThat(service).as("step 6: the service account is there").isNotNull();
        assertThat(service.get(UserModel.ENABLED)).as("step 6: and disabled").isFalse();
        List<Row> ofTool = HistoryTestSupport.changesOf(users, service.get(UserModel.ID));
        assertThat(ofTool.getFirst().get(ChangeModel.OP)).as("step 6: made").isEqualTo(ChangeOp.CREATE.token());
        assertThat(HistoryTestSupport.changedFields(ofTool.getLast())).as("step 6: disabled")
            .contains(UserModel.ENABLED.getName());
        Row toolKey = keys.find().noCache().where(ApiKeyModel.USER_ID.eq(service.get(UserModel.ID))).first();
        assertThat(HistoryTestSupport.changesOf(keys, toolKey.get(ApiKeyModel.ID))).as("step 6: its key").hasSize(1);

        // 7. Its grants: the permission it was given stays and is recorded; the administrator's seat came and went.
        assertThat(GrantService.holdsDirect(GrantSubjectType.USER, service.get(UserModel.ID), "auth.activity.view"))
            .as("step 7: the permission only zenit-auth's own install used to declare").isTrue();
        assertThat(HistoryTestSupport.changesFiledOn(users, service.get(UserModel.ID)).stream()
                .filter(change -> GrantModel.MODEL_ID.toString().equals(change.get(ChangeModel.MODEL)))
                .map(change -> change.get(ChangeModel.OP)).toList())
            .as("step 7: seated, given the permission, unseated")
            .containsExactly(ChangeOp.CREATE.token(), ChangeOp.CREATE.token(), ChangeOp.DELETE.token());
    }

    /** @return the facts the operator's commands recorded on the record, oldest first */
    private static List<String> offlineFacts(Model model, Object id) {
        Datasource datasource = model.getResolvedDatasource();
        List<String> facts = new ArrayList<>();
        for (Row change : HistoryTestSupport.changesOf(model, id)) {
            Row action = HistoryTestSupport.actionOf(datasource, change.get(ChangeModel.ACTION_ID));
            if (AccountabilityOrigin.OFFLINE.token().equals(action.get(ActionModel.ORIGIN))) {
                facts.addAll(HistoryTestSupport.factsOf(datasource, change).keySet());
            }
        }
        return facts;
    }

    /** A process answering one command line after the other through the host's entry point, and never booting. */
    public static final class NeverBooted {

        private NeverBooted() {
        }

        /** @param lines each a command line, its words apart by a line break */
        public static void main(String[] lines) {
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.BOOT, () -> {
                for (String line : lines) {
                    if (!ServerZenitRuntime.answerLanes(line.split("\n"), HostConsole.SYSTEM, new HohenheimHost())) {
                        throw new IllegalStateException("No lane took " + line);
                    }
                }
            });
            System.exit(0);
        }
    }

    /**
     * The rehearsal lane exists because the hand-rolled scratch-cwd rehearsal migrated the
     * LIVE database (absolute {@code database.path} in the copied settings, 2026-09-01):
     * the copy must be migrated, the live file must be refused by identity.
     */
    @Test
    void aMigrationRehearsalMigratesTheCopyAndRefusesTheLiveFile() throws Exception {
        // 1. Pointing the rehearsal at the LIVE file is an error, never a run -- this is
        //    the exact invocation the broken lane effectively performed.
        Path live = ControlPlaneBackups.databaseFile();
        Datasource registered = Datasources.getDefault();
        assertThatThrownBy(() -> offline(new String[] {
                RehearseMigrationsCommand.FLAG, live.toString()}, line -> { }))
            .as("step 1: the live database is refused by file identity")
            .isInstanceOf(OfflineCommandException.class)
            .hasMessageContaining("LIVE");

        // 2. A copy ONE migration behind: the install every upgrade meets, built as that
        //    install really is (the discovered set with this app's stream cut below its newest
        //    version; with the stream squashed to one baseline, that is none of it). Never by
        //    deleting a middle ledger row off the live file: that is a history no install can
        //    have, and the strict integrity check refuses it as out of order.
        List<Migration> own = InstallsAt.hohenheimMigrations(
            HohenheimDatabase.datasource().getDatasourceIdentifier());
        assertThat(own).as("step 2: the stream has a migration to be one behind on").isNotEmpty();
        Migration newest = own.get(own.size() - 1);
        Path copy = Files.createTempFile("hohenheim-rehearsal", ".db");
        Files.delete(copy);
        InstallsAt.migrateBelow(copy, newest.getVersion());
        String newestApplied = "SELECT COUNT(*) FROM zenit_migrations WHERE name = '"
            + newest.getName().replace("'", "''") + "'";
        assertThat(scalar(copy, newestApplied))
            .as("step 2: the copy has not applied %s yet", newest.getVersion())
            .isZero();
        int liveLedger = scalar(live, "SELECT COUNT(*) FROM zenit_migrations");

        // 3. The rehearsal migrates THE COPY, under the strict posture a deploy boots with,
        //    and reports exactly that.
        List<String> out = new ArrayList<>();
        InstallsAt.withIntegrityMode("fail", () -> assertThat(offline(new String[] {
                RehearseMigrationsCommand.FLAG, copy.toString()}, out::add))
            .as("step 3: the rehearsal claims the run")
            .isTrue());
        assertThat(String.join("\n", out))
            .as("step 3: naming the applied count and the copy it ran against")
            .contains("1 applied")
            .contains(copy.toString());
        assertThat(scalar(copy, newestApplied))
            .as("step 3: the copy gained %s", newest.getVersion())
            .isEqualTo(1);

        // 4. The live file was never touched: its ledger holds exactly the rows it held.
        assertThat(scalar(live, "SELECT COUNT(*) FROM zenit_migrations"))
            .as("step 4: the live ledger is untouched")
            .isEqualTo(liveLedger);

        // 5. Nor was it ever OPENED: the rehearsal asks the host for its settings only, so no step registered the
        //    configured datasource (the lane opened the live database on every deploy's rehearsal before).
        assertThat(Datasources.getDefault())
            .as("step 5: neither the refusal nor the rehearsal opened the host's datasource")
            .isSameAs(registered);
        Files.deleteIfExists(copy);

        // 6. A copy that ran an EARLIER body of M023 is refused since M023 is published, and nothing is written: M023
        //    as origin 4bea55d3 shipped it (three blocks, the one Starfleet and Daystrom applied while it was open),
        //    built from today's operations with server_drives' wwn at the 64 characters it shipped with (f9e4d8336
        //    widened it to 255), and proven to BE that body by its recorded checksum. Only the open migration reconciles
        //    an earlier body of itself; a published one's record must hold the body every live server ran.
        Migration published = own.stream().filter(migration -> migration.getVersion().equals(EARLIER_BODY_VERSION))
            .findFirst().orElseThrow();
        Path earlier = Files.createTempFile("hohenheim-earlier-body", ".db");
        Files.delete(earlier);
        InstallsAt.migrateWithEarlierBody(earlier, published, operation -> operation instanceof DataOperation data
            && data.getDescription().equals("birth hohenheim:watched_thing generation"),
            OfflineCommandLaneTest::asShippedAt4bea55d3, EARLIER_BODY_CHECKSUM);
        List<String> outages = outageFacts(earlier);
        int earlierLedger = scalar(earlier, "SELECT COUNT(*) FROM zenit_migrations");
        InstallsAt.withIntegrityMode("fail", () -> assertThatThrownBy(() -> offline(new String[] {
                RehearseMigrationsCommand.FLAG, earlier.toString()}, line -> { }))
            .as("step 6: the rehearsal refuses the earlier body of a published migration")
            .isInstanceOf(MigrationException.class)
            .hasMessageContaining(EARLIER_BODY_VERSION + " (kept_databases) was modified after being applied (checksum "
                + EARLIER_BODY_CHECKSUM + " -> "));
        assertThat(scalar(earlier, "SELECT COUNT(*) FROM sqlite_master WHERE name = 'disk_pools'"))
            .as("step 6: no pool table arrived").isZero();
        assertThat(outageFacts(earlier)).as("step 6: site_outages unchanged").isEqualTo(outages);
        assertThat(scalar(earlier, "SELECT COUNT(*) FROM zenit_migrations")).as("step 6: the ledger keeps its rows")
            .isEqualTo(earlierLedger);
        assertThat(scalar(earlier, "SELECT COUNT(*) FROM zenit_migrations WHERE version = '" + EARLIER_BODY_VERSION
            + "' AND checksum = '" + EARLIER_BODY_CHECKSUM + "'"))
            .as("step 6: and the earlier body's record").isEqualTo(1);
        Files.deleteIfExists(earlier);
    }

    /** @return the operation as M023 shipped it at 4bea55d3: server_drives' wwn was 64 characters then */
    private static MigrationOperation asShippedAt4bea55d3(MigrationOperation operation) {
        if (!(operation instanceof CreateTableOperation created) || !created.getTableName().equals("server_drives")) {
            return operation;
        }
        List<ColumnDefinition> columns = new ArrayList<>();
        for (ColumnDefinition column : created.getColumns()) {
            columns.add(column.getName().equals("wwn") ? column.toBuilder().maxLength(64).build() : column);
        }
        return new CreateTableOperation(created.getTableName(), columns);
    }

    /**
     * zd_deploy runs {@code --build-info} in the dev checkout, whose settings and database a build-info query must
     * never read: the lane loaded that checkout's settings (settings/host-network.dry included) and opened its
     * database before any command ran.
     */
    @Test
    void buildInfoReadsTheJarAloneNeverTheHostsSettingsOrDatabase() {
        Datasource before = Datasources.getDefault();
        List<String> out = new ArrayList<>();
        // The settings chain loads once per JVM, so the host's settings boot is observed by its role snapshot,
        // which every load captures again.
        HohenheimRoles.resetForTesting();
        try {
            // 1. It answers with the stamps.
            assertThat(offline(new String[] {BuildInfoCommand.FLAG}, out::add))
                .as("step 1: --build-info claims the run").isTrue();
            assertThat(out).as("step 1: the stamps were printed").isNotEmpty();

            // 2. Neither the host's settings boot nor its database was asked for.
            SoftAssertions.assertSoftly(softly -> {
                softly.assertThat(HohenheimRoles.isCaptured())
                    .as("step 2: the host's settings boot never ran").isFalse();
                softly.assertThat(Datasources.getDefault())
                    .as("step 2: no datasource was opened").isSameAs(before);
            });
        } finally {
            HohenheimRoles.capture();
        }
    }

    /**
     * The installer runs the host page's Check and admit on the local host from the command line: a host whose required
     * check fails is refused in words naming that check and stays waiting; an admitted host is only checked again.
     */
    @Test
    void theLocalHostIsCheckedFromTheCommandLineAndAdmittedOnlyWhenItsChecksPass() {
        liveDatasource();
        HostFixtures.LocalHostState before = HostFixtures.captureLocal();
        // A daemon that never answers: the required daemon check fails, as on a host without a container engine.
        DockerClient.overrideLocalTransportForTest(() -> new DockerTransport() {
            @Override
            public byte[] roundTrip(byte[] request, long timeoutMs) throws IOException {
                throw new ConnectException("fixture: no daemon");
            }

            @Override
            public byte[] roundTrip(byte[] request, long timeoutMs, long maxResponseBytes) throws IOException {
                throw new ConnectException("fixture: no daemon");
            }
        });
        try {
            HostFixtures.blockLocal();

            // 1. A waiting local host whose daemon check fails is refused, the check named in words, exit status 1.
            assertThatThrownBy(() -> checkLocalHost(line -> { }))
                .as("step 1: the refusal names the failed required check in words")
                .isInstanceOfSatisfying(OfflineCommandException.class, refused -> {
                    assertThat(refused.exitStatus()).isEqualTo(OfflineCommandException.REFUSED);
                    assertThat(refused.getMessage()).contains("Host local is not admitted yet")
                        .contains("Container daemon reachable").doesNotContain("check_daemon");
                });
            Row local = Models.get(HostModel.class).findById(HostModel.localHostId());
            assertThat((String) local.get(HostModel.ADMISSION)).as("step 1: the host still waits")
                .isEqualTo(HostModel.ADMISSION_BLOCKED);
            assertThat((Object) local.get(HostModel.PROBED_AT)).as("step 1: and its report was stored").isNotNull();

            // 2. An admitted local host is only checked again: the answer names the failing check, and the command
            //    never takes the admission away (that is cordoning, an operator's own decision).
            local.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
            Models.get(HostModel.class).save(local);
            List<String> out = new ArrayList<>();
            assertThat(checkLocalHost(out::add))
                .as("step 2: the command claims the run").isTrue();
            assertThat(String.join("\n", out)).as("step 2: checked, the failing check named")
                .contains("Host local checked; these required checks fail: Container daemon reachable");
            assertThat((String) Models.get(HostModel.class).findById(HostModel.localHostId())
                    .get(HostModel.ADMISSION))
                .as("step 2: and it stays admitted").isEqualTo(HostModel.ADMISSION_ADMITTED);
        } finally {
            DockerClient.overrideLocalTransportForTest(null);
            before.restore();
        }
    }

    /**
     * The installer's {@code --check-local-incus} against a daemon that never answers: every check is printed, an
     * unanswerable one as "not answered" rather than as failed or passed, and the run is refused naming them.
     */
    @Test
    void theLocalIncusCheckNeverSaysPassedWhileACheckWasNotAnswered() {
        liveDatasource();
        IncusClient silent = new IncusClient(new IncusTransport() {
            @Override
            public Http11.Raw exchange(String method, String pathAndQuery, String jsonBody, long timeoutMs)
                throws IOException {
                throw new ConnectException("fixture: no Incus daemon");
            }

            @Override
            public Http11.Raw exchangeUpload(String method, String pathAndQuery, Path bodyFile, String contentType,
                                             Map<String, String> extraHeaders, long timeoutMs) throws IOException {
                throw new ConnectException("fixture: no Incus daemon");
            }

            @Override
            public Http11.Raw exchangeDownload(String method, String pathAndQuery, Path destination, long maxBytes,
                                               long timeoutMs) throws IOException {
                throw new ConnectException("fixture: no Incus daemon");
            }

            @Override
            public IncusWebSocket openWebSocket(String pathAndQuery, long connectTimeoutMs) throws IOException {
                throw new ConnectException("fixture: no Incus daemon");
            }

            @Override
            public String describe() {
                return "fixture";
            }
        });
        List<String> out = new ArrayList<>();

        // 1. Refused with exit status 1; the refusal names the checks and says where the kernel checks run.
        assertThatThrownBy(() -> CheckLocalIncusCommand.check(OfflineCommandContext.parse(new String[0], out::add),
                silent))
            .as("step 1: a daemon that never answers is refused")
            .isInstanceOfSatisfying(OfflineCommandException.class, refused -> {
                assertThat(refused.exitStatus()).isEqualTo(OfflineCommandException.REFUSED);
                assertThat(refused.getMessage()).contains("did not pass every check it ran")
                    .contains("Its kernel checks run when you Check and admit it as a server");
            });

        // 2. Each check was printed: the daemon's own as "not answered", and none of them as passed.
        assertThat(out).as("step 2: every check is printed").isNotEmpty();
        assertThat(out.get(0)).as("step 2: the daemon check was not answered").contains(": not answered; ");
        assertThat(String.join("\n", out)).as("step 2: nothing says passed").doesNotContain("passed every check");
    }

    /**
     * The installer's {@code --check-local-incus --lan-parent <bridge>}: the bridge its {@code --lan-bridge} made is
     * admitted as {@code bridged} by the rule a server row declaring it gets, beside an unchanged battery, and a network
     * Incus manages is refused as no local network.
     */
    @Test
    void theLocalIncusCheckAdmitsTheBridgeTheInstallerMadeAsTheLanParent() {
        liveDatasource();
        FakeIncusTransport daemon = new FakeIncusTransport();
        daemon.networkStore.put("hhlan0", Map.of("name", "hhlan0", "type", "bridge", "managed", false));
        daemon.networkStates.put("hhlan0", "up");
        daemon.networkStore.put("incusbr0", Map.of("name", "incusbr0", "type", "bridge", "managed", true));
        daemon.networkStates.put("incusbr0", "up");
        IncusClient incus = new IncusClient(daemon);
        String lanLine = "Local network interface:";

        // 1. Without the option the battery runs as it always did, and prints no local network line.
        List<String> plain = new ArrayList<>();
        String plainVerdict = localIncusVerdict(new String[0], incus, plain);
        assertThat(plain).as("step 1: no lan parent, no local network line")
            .noneMatch(line -> line.startsWith(lanLine));

        // 2. With the bridge: the bridge admitted as bridged, every other line and the verdict as in step 1.
        List<String> bridged = new ArrayList<>();
        String bridgedVerdict = localIncusVerdict(new String[] {CheckLocalIncusCommand.LAN_PARENT, "hhlan0"}, incus,
            bridged);
        assertThat(bridged).as("step 2: the bridge is admitted as bridged").contains(lanLine
            + " Passed; hhlan0 can be joined; machines on the local network get a bridged interface");
        assertThat(bridged.stream().filter(line -> !line.startsWith(lanLine)).toList())
            .as("step 2: every other line is the battery's as before").isEqualTo(plain);
        assertThat(bridgedVerdict).as("step 2: with the same verdict").isEqualTo(plainVerdict);

        // 3. A network Incus manages is no local network: said as advice, and the run is refused naming the check.
        List<String> managed = new ArrayList<>();
        String managedVerdict = localIncusVerdict(new String[] {CheckLocalIncusCommand.LAN_PARENT, "incusbr0"}, incus,
            managed);
        assertThat(managed).as("step 3: incusbr0 is no local network").contains(lanLine
            + " Advice; incusbr0 is a network Incus manages, not the local network");
        assertThat(managedVerdict).as("step 3: the run is refused naming the check")
            .contains("did not pass every check it ran").contains("Local network interface");
    }

    /**
     * The SSH trap's door asks this lane before every start: refused in words on a server nobody said is a trap, and
     * with the port and every address of ours on one that is.
     */
    @Test
    void theSshTrapIsOpenedOnlyWhereThisServerIsSaidToBeOne() {
        List<String> neverBan = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NEVER_BAN);
        try {
            // 1. Off by default, and said why.
            List<String> out = new ArrayList<>();
            assertThatThrownBy(() -> offline(new String[] {SshTrapDoorCommand.FLAG}, out::add))
                .as("step 1: this server is no trap").isInstanceOf(OfflineCommandException.class)
                .hasMessageContaining("hohenheim.ssh_trap.enabled");
            assertThat(out).as("step 1: and nothing is told").isEmpty();

            // 2. Said to be one: the whole door, with the local networks and the addresses never banned.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.SshTrap.ENABLED, true);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("203.0.113.40"));
            assertThat(offline(new String[] {SshTrapDoorCommand.FLAG}, out::add)).as("step 2: it answers").isTrue();
            assertThat(out).as("step 2: the port first").startsWith(TrapDoor.FIRST, "port 22").endsWith(TrapDoor.LAST)
                .contains("own 127.0.0.0/8", "own 203.0.113.40/32");
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.SshTrap.ENABLED, false);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, neverBan);
            liveDatasource();
        }
    }

    /** @return the refusal of {@code --check-local-incus} with {@code args} against {@code incus}, or "passed" */
    private static String localIncusVerdict(String[] args, IncusClient incus, List<String> out) {
        try {
            CheckLocalIncusCommand.check(OfflineCommandContext.parse(args, out::add), incus);
            return "passed";
        } catch (OfflineCommandException refused) {
            return refused.getMessage();
        }
    }

    /**
     * {@code --check-local-host} through the lane, then a live control-plane datasource again: the lane closes the one
     * it opened for good, and this journey reads the host it wrote afterwards, as the next boot would.
     */
    private static boolean checkLocalHost(Consumer<String> out) {
        try {
            return offline(new String[] {CheckLocalHostCommand.FLAG}, out);
        } finally {
            HohenheimDatabase.openDatasource();
        }
    }

    /** Another journey of this class may have run the lane before, which closed the datasource it opened for good. */
    private static void liveDatasource() {
        if (HohenheimDatabase.datasource().isClosed()) {
            HohenheimDatabase.openDatasource();
        }
    }

    /**
     * A control-plane restore that leaves the keyring readable by others tells the operator so, in zenit's words for
     * that fact (the WARNING line zenit's own --restore-backup prints), and a private keyring adds no line.
     */
    @Test
    void aRestoreThatLeavesTheKeyringReadableByOthersWarnsTheOperator() {
        RecoveryArchive.Manifest manifest = new RecoveryArchive.Manifest(RecoveryArchive.FORMAT_VERSION,
            "2026-11-12T00:00:00Z", "00", 1, "00", 1, "k1", List.of("k1"), SnapshotFormat.SQLITE_FILE);
        Path keyring = Path.of("/srv/hohenheim/field-encryption.keys");

        // 1. A private keyring: the report names the archive, the next step and what a new disk asks, nothing else.
        List<String> quiet = new ArrayList<>();
        RestoreControlPlaneCommand.report(OfflineCommandContext.parse(new String[0], quiet::add),
            new RecoveryArchive.Restored(manifest, true), keyring);
        assertThat(quiet).as("step 1: no warning for a private keyring").hasSize(3)
            .noneMatch(line -> line.startsWith("WARNING"));

        // 2. A keyring others can read: one WARNING line, naming the keyring and the remedy.
        List<String> warned = new ArrayList<>();
        RestoreControlPlaneCommand.report(OfflineCommandContext.parse(new String[0], warned::add),
            new RecoveryArchive.Restored(manifest, false), keyring);
        assertThat(warned).as("step 2: the report gains one line").hasSize(4);
        assertThat(warned).filteredOn(line -> line.startsWith("WARNING: "))
            .as("step 2: a WARNING naming the keyring and the remedy").singleElement().asString()
            .contains(keyring.toString(), "chmod 600");
    }

    /** The offline lane as the entry point dispatches it, keeping its refusal typed. */
    private static boolean offline(String[] args, Consumer<String> out) {
        return OfflineCommands.runIfRequested(args, out, HOST);
    }

    /** One integer scalar straight off a sqlite file, outside any pool. */
    private static int scalar(Path file, String sql) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file);
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getInt(1);
        }
    }

    /** @return the schema facts of site_outages in a sqlite file */
    private static List<String> outageFacts(Path file) throws Exception {
        SqliteDatasource datasource = new SqliteDatasource(TestSqliteFiles.url(file));
        try {
            return SchemaSnapshot.of(datasource, table -> table.equals("site_outages")).facts("site_outages");
        } finally {
            datasource.close();
        }
    }

    private static UUID createUser() {
        return ApiSupport.user(EMAIL, "Locked Out Admin");
    }
}
