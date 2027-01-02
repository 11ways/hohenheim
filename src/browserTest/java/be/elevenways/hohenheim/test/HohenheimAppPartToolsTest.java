package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.InstanceScheduleOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.StackFileModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.model.StackServiceModel;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.Accounts;
import be.elevenways.zenit.auth.server.AdministratorRole;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.record.RecordScheduleKind;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRunModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRuns;
import be.elevenways.zenit.common.task.record.RecordScheduleStepModel;
import be.elevenways.zenit.common.task.record.RunStatus;
import be.elevenways.zenit.common.task.record.StepStatus;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.task.record.RecordSchedules;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.ApiSupport.user;
import static be.elevenways.hohenheim.test.FixtureRows.row;
import static be.elevenways.hohenheim.test.McpCalls.codeIn;
import static be.elevenways.hohenheim.test.McpCalls.keyOf;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * An app's volumes, config files and schedules through the real MCP endpoint, as an administrator's key: a volume
 * declared, changed, listed and deleted; a config file set, listed, changed and removed, and a template's and a stack
 * service's set and listed by their owner; a schedule made with steps, an exec step among them, listed by its app,
 * changed, run, its run read and deleted, one the system switched off read with why, and a back up step an app
 * cannot take refused at save; a command run in the background by app_exec's flag; then a customer's key refused
 * what the customer panel refuses him; and manage shared saying it makes an owner, refused on a Trusted only server.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public class HohenheimAppPartToolsTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "mcp-parts-";

    @Test
    void anAdministratorSetsAnAppsVolumesFilesAndSchedulesByToolsAlone() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            HostFixtures.makeLocalPlaceable(16L * 1024);
            // A volume is made on the host's volume storage, a directory here.
            FakeHostVolumes.install();
            cleanUp.addLast(FakeHostVolumes::uninstall);
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            int appId = FixtureRows.record(InstanceModel.class, cleanUp, row -> {
                row.set(InstanceModel.NAME, PREFIX + "app-" + tag);
                row.set(InstanceModel.KIND, "hohenheim:docker_container");
                row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine", "tag", "latest")));
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
            });
            String appCode = McpCalls.code(InstanceModel.MODEL_ID, appId, TenantConduits.operator());
            // An app built from its repository: its kind mounts declared volumes, which a container's does not.
            int gitId = FixtureRows.record(InstanceModel.class, cleanUp, row -> {
                row.set(InstanceModel.NAME, PREFIX + "git-" + tag);
                row.set(InstanceModel.KIND, ApplicationKind.ID.toString());
                row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("repository_url",
                    "https://example.invalid/app.git", "branch", "main")));
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
                row.set(InstanceModel.HOST_ID, HostModel.localHostId());
            });
            String gitCode = McpCalls.code(InstanceModel.MODEL_ID, gitId, TenantConduits.operator());

            // 1. A volume is declared on the built app, its size limit changed; its name is fixed; describe names
            //    its change; it is listed and deleted with its data.
            McpHttpSession.Answer lacking = admin.call("volume_set", Map.of("owner", gitCode, "name", "data"));
            assertThat(lacking.error()).as("step 1: " + lacking.text()).isTrue();
            assertThat(lacking.text()).as("step 1: what a create needs").contains("container_path");
            McpHttpSession.Answer declared = admin.call("volume_set", Map.of("owner", gitCode, "name", "data",
                "container_path", "/data", "size_limit_mb", 64));
            assertThat(declared.error()).as("step 1: " + declared.text()).isFalse();
            String volumeCode = codeIn(declared.text(), "VO");
            int volumeId = keyOf(InstanceVolumeModel.MODEL_ID, volumeCode);
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceVolumeModel.class), volumeId));
            McpHttpSession.Answer grown = admin.call("volume_set", Map.of("code", volumeCode, "size_limit_mb", 128));
            assertThat(grown.error()).as("step 1: " + grown.text()).isFalse();
            assertThat(grown.text()).as("step 1: what changed").contains(volumeCode).contains("size_limit_mb");
            assertThat(row(InstanceVolumeModel.MODEL_ID, volumeId).get(InstanceVolumeModel.QUOTA_BYTES))
                .as("step 1: the new limit").isEqualTo(128L * 1024 * 1024);
            assertThat((String) row(InstanceVolumeModel.MODEL_ID, volumeId).get(InstanceVolumeModel.CONTAINER_PATH))
                .as("step 1: what was not sent stays").isEqualTo("/data");
            // (R9 P5) The in-place mark asked of the volume it is: refused with the volume's own advice (make a new
            // volume and copy), never a schema refusal saying it applies only to a create.
            McpHttpSession.Answer marked = admin.call("volume_set", Map.of("code", volumeCode, "in_place", true));
            assertThat(marked.error()).as("step 1: " + marked.text()).isTrue();
            assertThat(marked.text()).as("step 1: THE ASSERTION (R9 P5), the advice")
                .contains("Make a new volume").doesNotContain("applies only");
            assertThat((Boolean) row(InstanceVolumeModel.MODEL_ID, volumeId).get(InstanceVolumeModel.IN_PLACE))
                .as("step 1: its mark kept").isFalse();
            McpHttpSession.Answer renamed = admin.call("volume_set", Map.of("code", volumeCode, "name", "other"));
            assertThat(renamed.error()).as("step 1: a name is fixed: " + renamed.text()).isTrue();
            assertThat(renamed.text()).as("step 1: the refusal names it").contains("name");
            McpHttpSession.Answer bad = admin.call("volume_set", Map.of("code", volumeCode, "size_limit_mb", 0));
            assertThat(bad.error()).as("step 1: " + bad.text()).isTrue();
            assertThat(bad.text()).as("step 1: the refusal names it").contains("size_limit_mb");
            assertThat(admin.call("describe", Map.of("code", volumeCode)).text())
                .as("step 1: describe names the change").contains("volume_set code=" + volumeCode);
            assertThat(admin.call("list", Map.of("kind", "volume", "search", "data")).text())
                .as("step 1: THE ASSERTION (R9 P4), listed with its app and where it is mounted").contains(volumeCode)
                .contains("app: " + gitCode).contains("mounted at /data");
            // 1a. An app that deletes files of its own is only said of a volume whose files never change: refused
            //     alone, taken with write_once, said by the read, kept by a change of something else and gone with it.
            McpHttpSession.Answer deletes = admin.call("volume_set", Map.of("code", volumeCode, "app_deletes", true));
            assertThat(List.of(deletes.error(), deletes.text().contains("only for a volume whose files never change")))
                .as("step 1a: refused in words: " + deletes.text()).containsExactly(true, true);
            McpHttpSession.Answer both = admin.call("volume_set", Map.of("code", volumeCode, "write_once", true,
                "app_deletes", true));
            assertThat(both.error()).as("step 1a: " + both.text()).isFalse();
            admin.call("volume_set", Map.of("code", volumeCode, "size_limit_mb", 129));
            assertThat(admin.call("read", Map.of("codes", List.of(volumeCode))).text())
                .as("step 1a: THE ASSERTION, kept and said").contains("its app deletes files itself")
                .contains("app_deletes (Its app deletes files itself): true");
            assertThat(admin.call("volume_set", Map.of("code", volumeCode, "write_once", false)).error())
                .as("step 1a: files that may change after all").isFalse();
            assertThat((Boolean) row(InstanceVolumeModel.MODEL_ID, volumeId).get(InstanceVolumeModel.APP_DELETES))
                .as("step 1a: it goes with the promise").isFalse();
            McpHttpSession.Answer destroyed = admin.call("delete", Map.of("code", volumeCode));
            assertThat(destroyed.error()).as("step 1: " + destroyed.text()).isFalse();
            assertThat(Models.get(InstanceVolumeModel.class).findById(volumeId)).as("step 1: gone").isNull();

            // 1b. (I1a) A Docker app's folder is given to the user and group its image runs its program as (a
            //     linuxserver.io image's PUID and PGID), when it is made and again at once when that changes, and its
            //     read says so; a group alone names no owner, and a folder of an app running as its own user is that
            //     user's, never set by hand.
            McpHttpSession.Answer given = admin.call("volume_set", Map.of("owner", appCode, "name", "transcodes",
                "container_path", "/mnt/transcodes", "owner_uid", 911, "owner_gid", 8002));
            assertThat(given.error()).as("step 1b: " + given.text()).isFalse();
            String ownedCode = codeIn(given.text(), "VO");
            int ownedId = keyOf(InstanceVolumeModel.MODEL_ID, ownedCode);
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceVolumeModel.class), ownedId));
            String transcodes = InstanceVolumes.hostPathFor(appId, "transcodes");
            assertThat(FakeHostVolumes.SEEN).as("step 1b: THE ASSERTION, its folder made given to 911:8002")
                .contains("own " + transcodes + " 911:8002");
            assertThat(admin.call("list", Map.of("kind", "volume", "search", "transcodes")).text())
                .as("step 1b: its read says who the folder belongs to").contains(ownedCode)
                .contains("the folder belongs to user 911, group 8002");
            McpHttpSession.Answer regiven = admin.call("volume_set", Map.of("code", ownedCode, "owner_gid", 911));
            assertThat(regiven.error()).as("step 1b: " + regiven.text()).isFalse();
            assertThat(FakeHostVolumes.SEEN).as("step 1b: given again at once, its user kept")
                .contains("own " + transcodes + " 911:911");
            McpHttpSession.Answer lone = admin.call("volume_set", Map.of("owner", appCode, "name", "lone",
                "container_path", "/lone", "owner_gid", 8002));
            assertThat(lone.error()).as("step 1b: " + lone.text()).isTrue();
            assertThat(lone.text()).as("step 1b: a group alone is refused in words")
                .contains("a group alone names no owner");
            // 1c. A folder's create names the storage area it is made on (DiskPoolJourneyTest makes one on a pool):
            //     an area its server lacks is refused in words, nothing made.
            McpHttpSession.Answer nowhere = admin.call("volume_set", Map.of("owner", appCode, "name", "placed",
                "container_path", "/placed", "area", "nowhere"));
            assertThat(nowhere.error()).as("step 1c: " + nowhere.text()).isTrue();
            assertThat(nowhere.text()).as("step 1c: the area named in words")
                .contains("nowhere names no storage area of");
            assertThat(Models.get(InstanceVolumeModel.class).findByInstanceId(appId)).as("step 1c: nothing made")
                .noneMatch(volume -> "placed".equals(volume.get(InstanceVolumeModel.NAME)));
            McpHttpSession.Answer ownUser = admin.call("app_application_set", Map.of("code", gitCode,
                "runs_as_own_user", true));
            assertThat(ownUser.error()).as("step 1b: " + ownUser.text()).isFalse();
            McpHttpSession.Answer byKind = admin.call("volume_set", Map.of("owner", gitCode, "name", "media",
                "container_path", "/media", "owner_uid", 911));
            assertThat(byKind.error()).as("step 1b: " + byKind.text()).isTrue();
            assertThat(byKind.text()).as("step 1b: refused, naming the app's own user")
                .contains("belongs to its app's own user number");
            assertThat(admin.call("app_application_set", Map.of("code", gitCode, "runs_as_own_user", false)).error())
                .as("step 1b: the app runs as its image's user again").isFalse();
            assertThat(InstanceVolumes.declaredFor(appId).stream().map(volume -> volume.get(InstanceVolumeModel.NAME))
                .toList()).as("step 1b: nothing declared by a refusal").containsExactly("transcodes");

            // 2. A config file is set by its owner and path, listed by its app, its mode changed alone, a relative
            //    path refused by name, and removed.
            McpHttpSession.Answer file = admin.call("config_file_set", Map.of("owner", appCode,
                "path", "/etc/app.conf", "content", "token={{API_TOKEN}}", "mode", "0600"));
            assertThat(file.error()).as("step 2: " + file.text()).isFalse();
            assertThat(file.text()).as("step 2: never the content").contains("created")
                .doesNotContain("API_TOKEN");
            Row stored = fileAt(appId, "/etc/app.conf");
            Integer fileId = stored.get(InstanceFileModel.ID);
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceFileModel.class), fileId));
            McpHttpSession.Answer listed = admin.call("list", Map.of("kind", "config_file", "of", appCode));
            assertThat(listed.error()).as("step 2: " + listed.text()).isFalse();
            assertThat(listed.text()).as("step 2: listed by its app").contains("/etc/app.conf");
            McpHttpSession.Answer moded = admin.call("config_file_set", Map.of("owner", appCode,
                "path", "/etc/app.conf", "mode", "0640"));
            assertThat(moded.error()).as("step 2: " + moded.text()).isFalse();
            Row changed = fileAt(appId, "/etc/app.conf");
            assertThat((String) changed.get(InstanceFileModel.MODE)).as("step 2: the new mode").isEqualTo("0640");
            assertThat((String) changed.get(InstanceFileModel.CONTENT)).as("step 2: the content stays")
                .isEqualTo("token={{API_TOKEN}}");
            McpHttpSession.Answer relative = admin.call("config_file_set", Map.of("owner", appCode,
                "path", "etc/other.conf"));
            assertThat(relative.error()).as("step 2: " + relative.text()).isTrue();
            assertThat(relative.text()).as("step 2: the refusal names it").contains("path");
            McpHttpSession.Answer removed = admin.call("config_file_set", Map.of("owner", appCode,
                "path", "/etc/app.conf", "remove", true));
            assertThat(removed.error()).as("step 2: " + removed.text()).isFalse();
            assertThat(Models.get(InstanceFileModel.class).find().where(InstanceFileModel.INSTANCE_ID.eq(appId))
                .count()).as("step 2: removed").isZero();
            assertThat(admin.call("describe", Map.of("code", appCode)).text())
                .as("step 2: describe names the call").contains("config_file_set");

            // 2b. A template's and a stack service's config files are set by their owner's code and listed by it.
            int templateId = FixtureRows.record(InstanceTemplateModel.class, cleanUp, row -> {
                row.set(InstanceTemplateModel.NAME, PREFIX + "template-" + tag);
                row.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
                row.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine", "tag",
                    "latest")));
            });
            String templateCode = McpCalls.code(InstanceTemplateModel.MODEL_ID, templateId,
                TenantConduits.operator());
            int stackId = FixtureRows.record(StackModel.class, cleanUp, row -> {
                row.set(StackModel.NAME, PREFIX + "stack-" + tag);
                row.set(StackModel.HOST_ID, HostModel.localHostId());
            });
            int serviceId = FixtureRows.record(StackServiceModel.class, cleanUp, row -> {
                row.set(StackServiceModel.STACK_ID, stackId);
                row.set(StackServiceModel.NAME, "web");
                row.set(StackServiceModel.IMAGE, "alpine");
            });
            String serviceCode = McpCalls.code(StackServiceModel.MODEL_ID, serviceId,
                TenantConduits.operator());
            for (List<String> owner : List.of(List.of(templateCode, "template_config_file"),
                    List.of(serviceCode, "stack_config_file"))) {
                McpHttpSession.Answer set = admin.call("config_file_set", Map.of("owner", owner.get(0),
                    "path", "/etc/owned.conf", "content", "x=1"));
                assertThat(set.error()).as("step 2b: " + set.text()).isFalse();
                McpHttpSession.Answer owned = admin.call("list", Map.of("kind", owner.get(1), "of", owner.get(0)));
                assertThat(owned.error()).as("step 2b: " + owned.text()).isFalse();
                assertThat(owned.text()).as("step 2b: listed by its owner").contains("/etc/owned.conf");
                McpHttpSession.Answer dropped = admin.call("config_file_set", Map.of("owner", owner.get(0),
                    "path", "/etc/owned.conf", "remove", true));
                assertThat(dropped.error()).as("step 2b: " + dropped.text()).isFalse();
            }
            assertThat(Models.get(InstanceTemplateFileModel.class).find()
                .where(InstanceTemplateFileModel.TEMPLATE_ID.eq(templateId)).count()).as("step 2b: removed").isZero();
            assertThat(Models.get(StackFileModel.class).find()
                .where(StackFileModel.STACK_SERVICE_ID.eq(serviceId)).count()).as("step 2b: removed").isZero();

            // 3. A schedule is made with two steps, a step given an entry its action does not take is refused by
            //    name, its cron and chain changed, run, its run read, and deleted.
            McpHttpSession.Answer stray = admin.call("schedule_set", Map.of("app", appCode, "cron", "0 3 * * *",
                "steps", List.of(Map.of("action", "stop", "command", "say hi"))));
            assertThat(stray.error()).as("step 3: " + stray.text()).isTrue();
            assertThat(stray.text()).as("step 3: the refusal names it").contains("steps");
            McpHttpSession.Answer made = admin.call("schedule_set", Map.of("app", appCode, "name", PREFIX + tag,
                "cron", "0 3 * * *", "timezone", "Europe/Brussels", "steps", List.of(
                    Map.of("action", "stop", "on_failure", "continue"),
                    Map.of("action", "console_command", "command", "say hi", "delay_seconds", 5))));
            assertThat(made.error()).as("step 3: " + made.text()).isFalse();
            String scheduleCode = codeIn(made.text(), "SC");
            int scheduleId = Integer.parseInt(Objects.requireNonNull(
                RecordCodes.keyOfCode(RecordScheduleModel.MODEL_ID, scheduleCode), scheduleCode));
            cleanUp.push(() -> HardDeletes.byId(Models.get(RecordScheduleModel.class), scheduleId));
            List<Row> chain = Models.get(RecordScheduleStepModel.class).findChain(scheduleId);
            assertThat(chain).as("step 3: two steps").hasSize(2);
            assertThat(String.valueOf(chain.get(1).get(RecordScheduleStepModel.INPUT)))
                .as("step 3: the console line reached its step").contains("say hi");
            assertThat((Integer) chain.get(1).get(RecordScheduleStepModel.OFFSET_SECONDS)).as("step 3: its delay")
                .isEqualTo(5);
            // (LE7) Its read says as whom it runs, its steps as schedule_set takes them and when it runs next, never
            //     left to a read of the database.
            McpHttpSession.Answer scheduleRead = admin.call("read", Map.of("codes", List.of(scheduleCode)));
            assertThat(scheduleRead.error()).as("step 3: " + scheduleRead.text()).isFalse();
            assertThat(scheduleRead.text()).as("step 3: THE ASSERTION (LE7), as whom, what and when")
                .containsPattern("runs_as: U\\d+ " + Pattern.quote(UserModel.personName(
                    TenantConduits.operatorUser())))
                .contains("steps: stop").contains("console_command command=say hi delay_seconds=5")
                .contains("next_run: ").doesNotContain("last_run: ");

            // 3a. (MB2) An exec step, the weekly reindex's shape, is saved with its command through the same tool; and
            //     app_exec's background flag runs the command as the background operation, answering its run's code.
            McpHttpSession.Answer reindex = admin.call("schedule_set", Map.of("app", appCode,
                "name", PREFIX + "reindex-" + tag, "cron", "0 1 * * 0", "steps", List.of(
                    Map.of("action", "exec", "command", "sh -c 'reindex artist release'"))));
            assertThat(reindex.error()).as("step 3a: " + reindex.text()).isFalse();
            int reindexId = Integer.parseInt(Objects.requireNonNull(RecordCodes.keyOfCode(RecordScheduleModel.MODEL_ID,
                codeIn(reindex.text(), "SC"))));
            cleanUp.push(() -> HardDeletes.byId(Models.get(RecordScheduleModel.class), reindexId));
            List<Row> reindexChain = Models.get(RecordScheduleStepModel.class).findChain(reindexId);
            assertThat(reindexChain).as("step 3a: one step").hasSize(1);
            assertThat(String.valueOf((Object) reindexChain.getFirst().get(RecordScheduleStepModel.ACTION)))
                .as("step 3a: an exec step").isEqualTo(InstanceOperations.EXEC.id().toString());
            assertThat(String.valueOf((Object) reindexChain.getFirst().get(RecordScheduleStepModel.INPUT)))
                .as("step 3a: carrying its command").contains("sh -c 'reindex artist release'");
            McpHttpSession.Answer background = admin.call("app_exec", Map.of("code", appCode,
                "command", "sh -c 'createdb.sh -fetch'", "background", true));
            assertThat(background.error()).as("step 3a: " + background.text()).isFalse();
            Row backgroundRun = Models.get(OperationRunModel.class).find().noCache().where(OperationRunModel.ID.eq(
                Long.parseLong(Objects.requireNonNull(RecordCodes.keyOfCode(OperationRunModel.MODEL_ID,
                    codeIn(background.text(), "RUN")))))).first();
            assertThat((String) backgroundRun.get(OperationRunModel.OPERATION)).as("step 3a: the background operation")
                .isEqualTo(InstanceOperations.EXEC_IN_BACKGROUND.id().toString());

            // 3b. (LE4) A one-off "download, then load": a run_at instead of a cron makes the schedule run once then,
            //     its two exec steps in order, the first aborting the chain; a schedule needs one of the two, never
            //     both. Run, the first cannot run on the stopped app, so the load never starts.
            assertThat(admin.call("schedule_set", Map.of("app", appCode, "name", PREFIX + "never-" + tag)).text())
                .as("step 3b: no time").contains("Say when the schedule runs");
            assertThat(admin.call("schedule_set", Map.of("app", appCode, "name", PREFIX + "both-" + tag,
                "cron", "0 3 * * *", "run_at", "2030-01-01T03:00:00+01:00")).text()).as("step 3b: both")
                .contains("never both");
            McpHttpSession.Answer oneOff = admin.call("schedule_set", Map.of("app", appCode,
                "name", PREFIX + "load-" + tag, "run_at", "2030-01-01T03:00:00+01:00", "steps", List.of(
                    Map.of("action", "exec", "command", "fetch-backup-archives", "on_failure", "abort"),
                    Map.of("action", "exec", "command", "load-backup-archives", "on_failure", "abort"))));
            assertThat(oneOff.error()).as("step 3b: " + oneOff.text()).isFalse();
            int oneOffId = Integer.parseInt(Objects.requireNonNull(RecordCodes.keyOfCode(RecordScheduleModel.MODEL_ID,
                codeIn(oneOff.text(), "SC"))));
            cleanUp.push(() -> HardDeletes.byId(Models.get(RecordScheduleModel.class), oneOffId));
            Row oneOffRow = row(RecordScheduleModel.MODEL_ID, oneOffId);
            assertThat(List.of(String.valueOf((Object) oneOffRow.get(RecordScheduleModel.KIND)),
                    String.valueOf((Object) oneOffRow.get(RecordScheduleModel.RUN_AT))))
                .as("step 3b: it runs once, at that moment")
                .isEqualTo(List.of(RecordScheduleKind.ONCE.storageKey(), "2030-01-01T02:00:00Z"));
            long loadRunId = Long.parseLong(Objects.requireNonNull(RecordCodes.keyOfCode(OperationRunModel.MODEL_ID,
                codeIn(admin.call("schedule_run", Map.of("code", codeIn(oneOff.text(), "SC"))).text(), "RUN"))));
            RunWaits.ended(loadRunId, TenantConduits.operator(), "step 3b");
            Row loadRun = Models.get(RecordScheduleRunModel.class).find().noCache()
                .where(RecordScheduleRunModel.SCHEDULE_ID.eq(oneOffId)).first();
            assertThat(List.of(String.valueOf((Object) loadRun.get(RecordScheduleRunModel.STATUS)),
                    RecordScheduleRuns.steps(loadRun).getLast().status()))
                .as("step 3b: THE ASSERTION, the chain aborted and the load never started")
                .isEqualTo(List.of(RunStatus.ABORTED.storageKey(), StepStatus.SKIPPED));
            // 3c. (SV1) The system switched the weekly reindex off at a run, its account refused the work: its read
            //     says why in plain words, naming that account and what switches it on again; switched on by its
            //     maker's tool, it says nothing of it any more.
            String reindexCode = codeIn(reindex.text(), "SC");
            Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(reindexId))
                .assign(RecordScheduleModel.ENABLED, false)
                .assign(RecordScheduleModel.DISABLED_REASON, RecordSchedules.RUN_AS_REFUSED).updateAll();
            McpHttpSession.Answer stoppedRead = admin.call("read", Map.of("codes", List.of(reindexCode)));
            assertThat(stoppedRead.error()).as("step 3c: " + stoppedRead.text()).isFalse();
            assertThat(stoppedRead.text()).as("step 3c: THE ASSERTION, why it stopped and what to do")
                .contains("stopped: The system switched this schedule off at a run: "
                    + UserModel.personName(TenantConduits.operatorUser())
                    + ", the account it runs as, may no longer do its work.")
                .doesNotContain("run_as_refused");
            McpHttpSession.Answer switchedOn = admin.call("schedule_set", Map.of("code", reindexCode,
                "enabled", true));
            assertThat(switchedOn.error()).as("step 3c: " + switchedOn.text()).isFalse();
            assertThat((String) row(RecordScheduleModel.MODEL_ID, reindexId).get(RecordScheduleModel.DISABLED_REASON))
                .as("step 3c: switched on, no reason left").isNull();
            assertThat(admin.call("read", Map.of("codes", List.of(reindexCode))).text())
                .as("step 3c: its read says nothing of a stop").doesNotContain("stopped:");
            McpHttpSession.Answer rechained = admin.call("schedule_set", Map.of("code", scheduleCode,
                "cron", "30 4 * * *", "steps", List.of(Map.of("action", "stop"))));
            assertThat(rechained.error()).as("step 3: " + rechained.text()).isFalse();
            assertThat((String) row(RecordScheduleModel.MODEL_ID, scheduleId).get(RecordScheduleModel.CRON))
                .as("step 3: the new cron").isEqualTo("30 4 * * *");
            assertThat(Models.get(RecordScheduleStepModel.class).findChain(scheduleId)).as("step 3: one step")
                .hasSize(1);
            assertThat(admin.call("list", Map.of("kind", "schedule", "of", appCode)).text())
                .as("step 3: listed by its app").contains(scheduleCode);
            assertThat(admin.call("describe", Map.of("code", scheduleCode)).text())
                .as("step 3: describe names the calls").contains("schedule_set code=" + scheduleCode)
                .contains("schedule_run code=" + scheduleCode).contains("delete code=" + scheduleCode);
            // A chain can hold a command of hours, so schedule_run answers its background run's code at once, as
            // app_exec background does, and run_read follows it to words naming the schedule run it made.
            McpHttpSession.Answer ran = admin.call("schedule_run", Map.of("code", scheduleCode));
            assertThat(ran.error()).as("step 3: " + ran.text()).isFalse();
            String followCode = codeIn(ran.text(), "RUN");
            assertThat(ran.text()).as("step 3: answered at once, naming how to follow it").contains("run_read");
            long followId = Long.parseLong(Objects.requireNonNull(RecordCodes.keyOfCode(OperationRunModel.MODEL_ID,
                followCode)));
            assertThat((String) Models.get(OperationRunModel.class).find().noCache()
                .where(OperationRunModel.ID.eq(followId)).first().get(OperationRunModel.OPERATION))
                .as("step 3: the run is run-now's").isEqualTo(InstanceScheduleOperations.RUN_SCHEDULE.id().toString());
            RunWaits.ended(followId, TenantConduits.operator(), "step 3");
            assertThat(admin.call("read", Map.of("codes", List.of(scheduleCode))).text())
                .as("step 3: (LE7) once run, its read says when it last ran and how that ended").contains("last_run: ");
            McpHttpSession.Answer followed = admin.call("run_read", Map.of("code", followCode));
            assertThat(followed.error()).as("step 3: " + followed.text()).isFalse();
            String runCode = codeIn(followed.text(), "SCR");
            int runId = Integer.parseInt(Objects.requireNonNull(RecordCodes.keyOfCode(RecordScheduleRunModel.MODEL_ID,
                runCode)));
            Row runRow = Models.get(RecordScheduleRunModel.class).findById(runId);
            assertThat(followed.text()).as("step 3: its words name the schedule run and how it ended")
                .contains("Run " + runCode + " finished: ");
            assertThat((Object) runRow.get(RecordScheduleRunModel.SCHEDULE_ID)).as("step 3: of this schedule")
                .isEqualTo(scheduleId);
            String diagnostic = "synthetic-schedule-credential";
            runRow.set(RecordScheduleRunModel.ERROR, diagnostic);
            Models.get(RecordScheduleRunModel.class).save(runRow);
            assertThat((String) Models.get(RecordScheduleRunModel.class).find().noCache()
                .where(RecordScheduleRunModel.ID.eq(runId)).first().get(RecordScheduleRunModel.ERROR))
                .as("step 3: the diagnostic exists in the operator's history").isEqualTo(diagnostic);
            UUID customerId = user(PREFIX + tag + "@surface.test", "Mcp Parts Customer");
            for (int managed : List.of(appId, gitId)) {
                RecordGrants.grant(GrantSubjectType.USER, customerId, InstanceModel.MODEL_ID, managed,
                    HohenheimCapabilities.MANAGE, true);
            }
            McpHttpSession customer = McpCalls.presetSession(server, endpoint, customerId, "Mcp Parts Customer");
            // The run's error is daemon-worded text (WithheldFailure, off every panel): the operator's read says it
            // once, as its failure, a tenant's read only that it failed; neither's list row prints it.
            McpHttpSession.Answer operatorRead = admin.call("read", Map.of("codes", List.of(runCode)));
            assertThat(operatorRead.error()).as("step 3: " + operatorRead.text()).isFalse();
            assertThat(operatorRead.text()).as("step 3: THE ASSERTION, the operator reads the cause, said once")
                .contains(runCode, scheduleCode, "failure: " + diagnostic).doesNotContain("Error: " + diagnostic);
            McpHttpSession.Answer tenantRead = customer.call("read", Map.of("codes", List.of(runCode)));
            assertThat(tenantRead.error()).as("step 3: " + tenantRead.text()).isFalse();
            assertThat(tenantRead.text()).as("step 3: THE ASSERTION, a tenant reads that it failed, never why")
                .contains(runCode, scheduleCode, "failure: It failed. An administrator can read the reason.")
                .doesNotContain(diagnostic);
            for (McpHttpSession reader : List.of(admin, customer)) {
                assertThat(reader.call("list", Map.of("kind", "schedule_run", "of", scheduleCode)).text())
                    .as("step 3: the schedule's runs").contains(runCode).doesNotContain(diagnostic);
            }
            // (LE9) A schedule that runs as the customer reads so to the customer, who may read no account records,
            //     and its times in the house form.
            Models.get(RecordScheduleModel.class).find().where(RecordScheduleModel.ID.eq(scheduleId))
                .assign(RecordScheduleModel.RUN_AS, customerId).updateAll();
            assertThat(customer.call("read", Map.of("codes", List.of(scheduleCode))).text())
                .as("step 3: THE ASSERTION (LE9), its own account is named so, in times of the house form")
                .contains("runs_as: your own account").doesNotContain("may not see")
                .containsPattern("last_run: \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}");
            McpHttpSession.Answer gone = admin.call("delete", Map.of("code", scheduleCode));
            assertThat(gone.error()).as("step 3: " + gone.text()).isFalse();
            assertThat(Models.get(RecordScheduleModel.class).findById(scheduleId)).as("step 3: deleted").isNull();

            // 4. A back up step on the app built from its repository is refused at save, naming steps, and nothing
            //    of the schedule stays.
            McpHttpSession.Answer never = admin.call("schedule_set", Map.of("app", gitCode, "cron", "0 3 * * *",
                "steps", List.of(Map.of("action", "back_up"))));
            assertThat(never.error()).as("step 4: " + never.text()).isTrue();
            assertThat(never.text()).as("step 4: the refusal names it").contains("steps");
            assertThat(Models.get(RecordScheduleModel.class).find()
                .where(RecordScheduleModel.RECORD_ID.eq(String.valueOf(gitId))).count())
                .as("step 4: nothing was kept").isZero();

            // 5. A customer managing both apps is refused a volume, as his panel offers him none, and may shape a
            //    schedule, as his panel does.
            McpHttpSession.Answer his = customer.call("volume_set", Map.of("owner", gitCode, "name", "cache",
                "container_path", "/cache"));
            assertThat(his.error()).as("step 5: " + his.text()).isTrue();
            assertThat(Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(gitId))
                .count()).as("step 5: no volume").isZero();
            McpHttpSession.Answer hisSchedule = customer.call("schedule_set", Map.of("app", appCode,
                "cron", "0 5 * * *", "steps", List.of(Map.of("action", "stop"))));
            assertThat(hisSchedule.error()).as("step 5: " + hisSchedule.text()).isFalse();
            String hisCode = codeIn(hisSchedule.text(), "SC");
            int hisId = Integer.parseInt(Objects.requireNonNull(
                RecordCodes.keyOfCode(RecordScheduleModel.MODEL_ID, hisCode), hisCode));
            cleanUp.push(() -> HardDeletes.byId(Models.get(RecordScheduleModel.class), hisId));
            assertThat(customer.call("delete", Map.of("code", hisCode)).error()).as("step 5: he deletes it")
                .isFalse();

            // 6. (LE7) Gobelijn's shape: a service account seated as an administrator, its key from the assistant
            //    preset. describe offers no call the key is then refused for want of the right; running commands is a
            //    right a key carries too (FO295), so sharing it warns of nothing and the key is no longer refused for
            //    want of it; share_read says what each right of an app gives, never a ladder.
            String serviceName = PREFIX + "service-" + tag;
            UUID serviceAccount = Accounts.createService(serviceName);
            cleanUp.push(() -> HardDeletes.byId(Models.get(UserModel.class), serviceAccount));
            AdministratorRole.ROLE.seat(serviceAccount);
            McpHttpSession service = McpCalls.servicePresetSession(server, endpoint, serviceAccount, serviceName);
            String offered = service.call("describe", Map.of("code", appCode)).text();
            McpHttpSession.Answer exec = service.call("app_exec", Map.of("code", appCode, "command", "true"));
            boolean offersExec = offered.lines().anyMatch(line -> line.startsWith("app_exec code=" + appCode)
                && !line.contains(": "));
            assertThat(offersExec && exec.text().contains("instance_not_permitted"))
                .as("step 6: THE ASSERTION (LE7), no offer refused for want of the right: " + offered + "\n---\n"
                    + exec.text()).isFalse();
            String accountCode = Objects.requireNonNull(RecordCodes.codes(UserModel.MODEL_ID,
                List.of(serviceAccount.toString()), TenantConduits.operator()).get(serviceAccount.toString()));
            McpHttpSession.Answer sharedExec = admin.call("share_set", Map.of("record", appCode, "to", accountCode,
                "access", HohenheimCapabilities.EXEC));
            assertThat(sharedExec.error()).as("step 6: " + sharedExec.text()).isFalse();
            assertThat(sharedExec.text()).as("step 6: THE ASSERTION, a key carries it")
                .doesNotContain("no key carries");
            assertThat(service.call("app_exec", Map.of("code", appCode, "command", "true")).text())
                .as("step 6: so what refuses it now is never the right").doesNotContain("instance_not_permitted");
            McpHttpSession.Answer rights = admin.call("share_read", Map.of("code", appCode));
            assertThat(rights.error()).as("step 6: " + rights.text()).isFalse();
            assertThat(rights.text()).as("step 6: THE ASSERTION (LE7), what each right gives, from the rules")
                .contains("Rights of this kind, each given on its own, not a ladder: manage, view")
                .contains("manage also gives view, console, power, config, destroy, and no other.")
                .doesNotContain("Only an administrator gives").doesNotContain("Access levels");

            // 7. (LE8) Manage shared on an app whose server is set to Trusted only, which takes no
            //    apps of others. Its giver is told before the giving (share_read) and after it (share_set's answer)
            //    that manage makes an owner and that the app's next deploy there is refused; the customer, who may
            //    not read the server, reads the ownership alone and nothing of the server.
            Models.get(HostModel.class).find().where(HostModel.ID.eq(HostModel.localHostId()))
                .assign(HostModel.POSTURE, HostModel.POSTURE_TRUSTED_ONLY).updateAll();
            String appName = PREFIX + "app-" + tag;
            String localCode = McpCalls.code(HostModel.MODEL_ID, HostModel.localHostId(), TenantConduits.operator());
            String refused = " is set to Trusted only and takes no apps of others, so once " + appName
                + " has an owner its next deploy there is refused.";
            McpHttpSession.Answer before = admin.call("share_read", Map.of("code", appCode));
            assertThat(before.error()).as("step 7: " + before.text()).isFalse();
            assertThat(before.text()).as("step 7: THE ASSERTION (LE8), told before the giving")
                .contains("Manage makes whoever holds it an owner of " + appName + "; " + localCode + " ")
                .contains(refused);
            McpHttpSession.Answer gave = admin.call("share_set", Map.of("record", appCode, "to", accountCode,
                "access", HohenheimCapabilities.MANAGE));
            assertThat(gave.error()).as("step 7: " + gave.text()).isFalse();
            assertThat(gave.text()).as("step 7: THE ASSERTION (LE8), told after the giving").contains(refused);
            McpHttpSession.Answer theirs = customer.call("share_read", Map.of("code", appCode));
            assertThat(theirs.error()).as("step 7: " + theirs.text()).isFalse();
            assertThat(theirs.text()).as("step 7: THE ASSERTION (LE8), nothing of a server its reader may not see")
                .contains("Manage makes whoever holds it an owner of " + appName + ".")
                .doesNotContain(localCode + " ").doesNotContain("Trusted only");
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            local.restore();
        }
    }

    /** @return the app's config file at the path */
    private static Row fileAt(int appId, String path) {
        return Objects.requireNonNull(Models.get(InstanceFileModel.class).find()
            .where(InstanceFileModel.INSTANCE_ID.eq(appId)).where(InstanceFileModel.CONTAINER_PATH.eq(path)).first(),
            "a file at " + path);
    }
}
