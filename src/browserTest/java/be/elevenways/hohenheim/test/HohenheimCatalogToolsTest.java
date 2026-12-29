package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.model.InstanceTemplateVolumeModel;
import be.elevenways.hohenheim.model.PreviewDeploymentModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeDeviceDaemon;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The tools of the other app kinds, an app's parts, runtime images and templates through the real MCP endpoint, as
 * an administrator's key: a runtime image made and changed, a workspace from it, a system container and a virtual
 * machine on an Incus host, a disk attached, grown and detached, a game address listed, a template made, approved,
 * exported and imported, the scripts and previews refused where they do not apply, describe naming each call, every
 * delete, and a customer's key refused what the panel refuses him.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class HohenheimCatalogToolsTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "mcp-catalog-";

    /** A record's code as an answer names it. */
    private static final Pattern CODE = Pattern.compile("\\b(AP|RI|TP|DV|GD)\\d+\\b");

    @Test
    void anAdministratorRunsAppKindsPartsAndTemplatesByToolsAlone() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        AccessContext operator = TenantConduits.operator();
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            HostFixtures.makeLocalPlaceable(16L * 1024);
            // A workspace mounts its home volume, and the game template's app its data: the local host's data root
            // holds a quota for them, on a hermetic storage.
            HostFixtures.giveLocalVolumeQuota();
            FakeHostVolumes.install();
            cleanUp.push(FakeHostVolumes::uninstall);
            String localHost = McpCalls.code(HostModel.MODEL_ID, HostModel.localHostId(), operator);
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            UUID customerId = ApiSupport.user(PREFIX + tag + "@surface.test", "Mcp Catalog Customer");
            McpHttpSession customer = McpCalls.presetSession(server, endpoint, customerId,
                "Mcp Catalog Customer");
            int incusId = HostFixtures.admittedIncusHost(PREFIX + "incus-" + tag);
            cleanUp.push(() -> HardDeletes.byId(Models.get(HostModel.class), incusId));
            String incus = McpCalls.code(HostModel.MODEL_ID, incusId, operator);

            // 1. A runtime image of our own is made and changed; a create without its name is refused.
            assertThat(admin.call("runtime_image_set", Map.of("docker_image", "fake/node")).text())
                .as("step 1: a create without its name").contains("To create a runtime image, give name.");
            String image = made(admin, "runtime_image_set", Map.of("name", PREFIX + "node-" + tag,
                "docker_image", "fake/node:22", "incus_image", "images:debian/12", "default_port", 3000,
                "request", UUID.randomUUID().toString()), "RI", "step 1");
            int imageId = idOf(RuntimeImageModel.MODEL_ID, image);
            cleanUp.push(() -> HardDeletes.byId(Models.get(RuntimeImageModel.class), imageId));
            assertThat(admin.call("runtime_image_set", Map.of("code", image, "description", "Node for tests"))
                .error()).as("step 1: described").isFalse();
            assertThat((String) Models.get(RuntimeImageModel.class).findById(imageId)
                .get(RuntimeImageModel.DESCRIPTION)).as("step 1: stored").isEqualTo("Node for tests");
            Row builtin = Models.get(RuntimeImageModel.class).find()
                .where(RuntimeImageModel.BUILTIN.eq(true)).first();
            if (builtin != null) {
                String builtinCode = McpCalls.code(RuntimeImageModel.MODEL_ID,
                    builtin.get(RuntimeImageModel.ID), operator);
                assertThat(admin.call("runtime_image_set", Map.of("code", builtinCode, "description", "mine"))
                    .error()).as("step 1: a built-in image is not changed").isTrue();
            }

            //    Its recipe is built on a server named by the code the tools show for it: read as that server, whose
            //    name the run's words say (it runs Incus, so nothing is built there).
            Models.get(RuntimeImageModel.class).find().where(RuntimeImageModel.ID.eq(imageId))
                .assign(RuntimeImageModel.BUILD_CONTEXT, "node").updateAll();
            McpHttpSession.Answer built = admin.call("runtime_image_set", Map.of("code", image, "build", true,
                "server", incus));
            Matcher run = Pattern.compile("\\bRUN\\d+\\b").matcher(built.text());
            assertThat(run.find()).as("step 1: a run of its own: %s", built.text()).isTrue();
            assertThat(McpCalls.followed(admin, run.group(), "step 1").text())
                .as("step 1: THE ASSERTION, %s is that server", incus)
                .contains("No server named " + PREFIX + "incus-" + tag + " runs Docker here");
            Models.get(RuntimeImageModel.class).find().where(RuntimeImageModel.ID.eq(imageId))
                .assign(RuntimeImageModel.BUILD_CONTEXT, null).updateAll();

            // 2. A workspace runs inside it: a create without the image is refused in the spec's words.
            assertThat(admin.call("app_workspace_set", Map.of("name", PREFIX + "ws-" + tag)).text())
                .as("step 2: a workspace needs its image").contains("runtime_image");
            String workspace = made(admin, "app_workspace_set", Map.of("name", PREFIX + "ws-" + tag,
                "runtime_image", image, "host", localHost, "start_command", "npm start"), "AP", "step 2");
            int workspaceId = idOf(InstanceModel.MODEL_ID, workspace);
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceModel.class), workspaceId));
            Row ws = Models.get(InstanceModel.class).findById(workspaceId);
            assertThat((String) ws.get(InstanceModel.STATUS)).as("step 2: created, not deployed")
                .isEqualTo(InstanceModel.STATUS_CREATED);
            assertThat((Integer) ws.get(InstanceModel.RUNTIME_IMAGE_ID)).as("step 2: its image").isEqualTo(imageId);
            assertThat(admin.call("app_workspace_set", Map.of("code", workspace, "start_command", "npm run dev"))
                .error()).as("step 2: changed").isFalse();
            assertThat(admin.call("read", Map.of("codes", List.of(workspace))).text()).as("step 2: read shows it")
                .contains("npm run dev");
            assertThat(admin.call("describe", Map.of("code", workspace)).text()).as("step 2: its own kind's tool")
                .contains("app_workspace_set code=" + workspace).doesNotContain("app_vm_set code=");

            // 3. A system container and a virtual machine on the Incus host; a secret cloud_init never comes out.
            String container = made(admin, "app_system_container_set", Map.of("name", PREFIX + "lxc-" + tag,
                "host", incus, "image", "images:debian/12"), "AP", "step 3");
            int containerId = idOf(InstanceModel.MODEL_ID, container);
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceModel.class), containerId));
            assertThat((Integer) Models.get(InstanceModel.class).findById(containerId).get(InstanceModel.HOST_ID))
                .as("step 3: on the Incus host").isEqualTo(incusId);
            assertThat(admin.call("app_system_container_set", Map.of("code", container, "memory_limit_mb", 1024))
                .error()).as("step 3: the container's memory").isFalse();
            // The start order, its wait and the swap ride every app kind's tool, the start order and wait the stack's
            // too; sent empty by a tool or posted empty by the admin form, they store nothing, never empty text.
            Map<String, Map<String, Object>> schemas = new LinkedHashMap<>();
            for (Map<String, Object> listed : admin.tools()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> properties = (Map<String, Object>) ((Map<?, ?>) listed.get("inputSchema"))
                    .get("properties");
                schemas.put(String.valueOf(listed.get("name")), properties);
            }
            for (String tool : List.of("app_application_set", "app_docker_container_set", "app_system_container_set",
                    "app_vm_set", "app_static_site_set", "app_workspace_set", "stack_set")) {
                assertThat(schemas.get(tool)).as("step 3: " + tool + " carries the start order and its wait")
                    .containsKeys(StartOrder.ORDER, StartOrder.WAIT);
            }
            for (String tool : List.of("app_docker_container_set", "app_system_container_set")) {
                assertThat(schemas.get(tool)).as("step 3: " + tool + " carries the swap")
                    .containsKey(InstanceKindFields.SWAP_LIMIT_MB);
            }
            admin.call("app_system_container_set", Map.of("code", container, StartOrder.ORDER, "", StartOrder.WAIT,
                "", InstanceKindFields.SWAP_LIMIT_MB, ""));
            Map<String, Object> keptEmpty = InstanceModel.settingsOf(Models.get(InstanceModel.class)
                .findById(containerId));
            for (String setting : List.of(StartOrder.ORDER, StartOrder.WAIT, InstanceKindFields.SWAP_LIMIT_MB)) {
                assertThat(keptEmpty.get(setting)).as("step 3: an empty " + setting + " by the tool stores nothing")
                    .isNull();
            }
            McpHttpSession.Answer ordered = admin.call("app_system_container_set", Map.of("code", container,
                StartOrder.ORDER, 2, StartOrder.WAIT, 30, InstanceKindFields.SWAP_LIMIT_MB, 256));
            assertThat(ordered.error()).as("step 3: " + ordered.text()).isFalse();
            assertThat(InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(containerId)))
                .as("step 3: the three as whole numbers").containsEntry(StartOrder.ORDER, 2)
                .containsEntry(StartOrder.WAIT, 30).containsEntry(InstanceKindFields.SWAP_LIMIT_MB, 256);
            String posted = PREFIX + "lxc-form-" + tag;
            var form = adminPostForm("/admin/instances/new", "name=" + posted
                + "&kind=hohenheim%3Asystem_container&server_id=" + incusId
                + "&settings.image=images%3Adebian%2F12&settings.memory_limit_mb=512"
                + "&settings.start_order=&settings.start_wait_seconds=&settings.swap_limit_mb=");
            assertThat(form.statusCode()).as("step 3: the admin form's create saves: " + form.body()).isIn(302, 303);
            Row formMade = Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(posted)).first();
            assertThat(formMade).as("step 3: made by the form").isNotNull();
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceModel.class), formMade.get(InstanceModel.ID)));
            Map<String, Object> formSettings = InstanceModel.settingsOf(formMade);
            for (String setting : List.of(StartOrder.ORDER, StartOrder.WAIT, InstanceKindFields.SWAP_LIMIT_MB)) {
                assertThat(formSettings.get(setting)).as("step 3: an empty " + setting + " by the form stores nothing")
                    .isNull();
            }
            String cloudInit = "#cloud-config\npassword: vm-secret-" + tag;
            String vm = made(admin, "app_vm_set", Map.of("name", PREFIX + "vm-" + tag, "host", incus,
                "image", "images:debian/12", "memory_limit_mb", 2048), "AP", "step 3");
            int vmId = idOf(InstanceModel.MODEL_ID, vm);
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceModel.class), vmId));
            McpHttpSession.Answer booted = admin.call("app_vm_set", Map.of("code", vm, "secure_boot", true,
                "cloud_init", cloudInit));
            assertThat(booted.error()).as("step 3: " + booted.text()).isFalse();
            assertThat(booted.text()).as("step 3: what changed").contains("secure_boot").contains("cloud_init")
                .doesNotContain("vm-secret-");
            String vmRead = admin.call("read", Map.of("codes", List.of(vm))).text();
            assertThat(vmRead).as("step 3: read shows the setting, never the secret").contains("secure_boot")
                .doesNotContain("vm-secret-");
            assertThat(admin.call("app_vm_set", Map.of("code", container, "secure_boot", true)).text())
                .as("step 3: a container is not changed by the VM tool").contains("app_system_container_set");
            // A Windows installer reads no virtio disk: the machine's guest drivers are one of its settings, set and
            // read as every other.
            McpHttpSession.Answer standard = admin.call("app_vm_set", Map.of("code", vm, "guest_drivers", "standard"));
            assertThat(standard.error()).as("step 3: " + standard.text()).isFalse();
            assertThat(InstanceModel.settingsOf(Models.get(InstanceModel.class).findById(vmId)))
                .as("step 3: stored").containsEntry("guest_drivers", "standard");
            assertThat(admin.call("read", Map.of("codes", List.of(vm))).text()).as("step 3: read shows it")
                .contains("guest_drivers");
            // The machine's install ISO is one tool's argument (once app_attach_media and app_detach_media): a drive
            // holding none has nothing to take out, a container takes no ISO, and an ISO beside remove is refused,
            // each in words that say why, never that the app is not there.
            assertThat(admin.toolNames()).as("step 3: one tool").contains("app_install_media_set")
                .doesNotContain("app_attach_media", "app_detach_media");
            McpHttpSession.Answer empty = admin.call("app_install_media_set", Map.of("code", vm, "remove", true));
            assertThat(empty.error()).as("step 3: no ISO to take out").isTrue();
            assertThat(empty.text()).as("step 3: said so").contains("there is nothing to take out")
                .doesNotContain("Nothing here is named");
            McpHttpSession.Answer noDrive = admin.call("app_install_media_set", Map.of("code", container,
                "install_media", "debian.iso"));
            assertThat(noDrive.error()).as("step 3: a container takes no ISO").isTrue();
            assertThat(noDrive.text()).as("step 3: said so").contains("has no drive for an ISO")
                .doesNotContain("Nothing here is named");
            assertThat(admin.call("app_install_media_set", Map.of("code", vm, "remove", true,
                "install_media", "debian.iso")).text()).as("step 3: refused by its name").contains("install_media");
            // An attach names its ISO: the schema says so and a call leaving it out is refused by its name.
            McpHttpSession.Answer bare = admin.call("app_install_media_set", Map.of("code", vm));
            assertThat(bare.error()).as("step 3: no ISO named: " + bare.text()).isTrue();
            assertThat(bare.text()).as("step 3: refused by its name").contains("install_media");
            Map<?, ?> media = (Map<?, ?>) ((Map<?, ?>) admin.tools().stream()
                .filter(tool -> "app_install_media_set".equals(tool.get("name"))).findFirst().orElseThrow()
                .get("inputSchema")).get("properties");
            assertThat(String.valueOf(((Map<?, ?>) media.get("install_media")).get("description")))
                .as("step 3: required with remove=false").contains("Required with remove=false.");

            // 4. A disk is attached to a device-carrying app, grown and detached at the daemon.
            FakeDeviceDaemon.registerKind();
            int machineId = deviceApp(PREFIX + "machine-" + tag, incusId);
            cleanUp.push(() -> {
                HardDeletes.byId(Models.get(InstanceModel.class), machineId);
                FakeDeviceDaemon.DAEMON.remove(FakeDeviceDaemon.handleOf(machineId));
            });
            String machine = McpCalls.code(InstanceModel.MODEL_ID, machineId, operator);
            assertThat(admin.call("app_device_set", Map.of("app", machine, "name", "data")).text())
                .as("step 4: a device needs its kind").contains("To create a device, give");
            // Install media is no device kind here: the list never names it, and a call naming it is told which tool.
            McpHttpSession.Answer cdrom = admin.call("app_device_set", Map.of("app", machine, "kind", "cdrom",
                "name", "virtio"));
            assertThat(cdrom.error()).as("step 4: install media is not made here").isTrue();
            assertThat(cdrom.text()).as("step 4: said where it is: " + cdrom.text())
                .contains("app_install_media_set").doesNotContain("must be one of");
            String disk = made(admin, "app_device_set", Map.of("app", machine, "kind", "disk", "name", "data",
                "size_gb", 2), "DV", "step 4");
            int diskId = idOf(InstanceDeviceModel.MODEL_ID, disk);
            FakeDeviceDaemon.Workload daemon = FakeDeviceDaemon.DAEMON.get(FakeDeviceDaemon.handleOf(machineId));
            assertThat(daemon.disks).as("step 4: attached at the daemon").containsEntry("data", 2);
            assertThat(admin.call("app_device_set", Map.of("code", disk, "size_gb", 3)).error())
                .as("step 4: grown").isFalse();
            assertThat(daemon.disks).as("step 4: grown at the daemon").containsEntry("data", 3);
            assertThat(admin.call("app_device_set", Map.of("code", disk, "name", "other")).error())
                .as("step 4: a device's name never changes").isTrue();
            assertThat(admin.call("describe", Map.of("code", disk)).text()).as("step 4: describe names its calls")
                .contains("app_device_set code=" + disk).contains("delete code=" + disk);
            assertThat(admin.call("delete", Map.of("code", disk)).error()).as("step 4: detached").isFalse();
            assertThat(daemon.disks).as("step 4: gone at the daemon").doesNotContainKey("data");
            assertThat(Models.get(InstanceDeviceModel.class).findById(diskId)).as("step 4: no row").isNull();

            // 5. An application built from an image, not a repository: the app a preview is refused for below.
            int backendId = FakeApps.application(PREFIX + "shop-" + tag, "v1");
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceModel.class), backendId));
            String backend = McpCalls.code(InstanceModel.MODEL_ID, backendId, operator);
            McpHttpSession.Answer games = admin.call("list", Map.of("kind", "game_address"));
            assertThat(games.error()).as("step 5: game addresses are a list kind: " + games.text()).isFalse();

            // 6. A template is made, changed, approved alone, exported and imported again, not approved.
            assertThat(admin.call("template_set", Map.of("name", PREFIX + "tpl-" + tag)).text())
                .as("step 6: a template needs its kind").contains("To create a template, give");
            String template = made(admin, "template_set", Map.of("name", PREFIX + "tpl-" + tag,
                "kind", "system_container", "install_script", "echo installed"), "TP", "step 6");
            int templateId = idOf(InstanceTemplateModel.MODEL_ID, template);
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceTemplateModel.class), templateId));
            assertThat(admin.call("template_set", Map.of("code", template, "stop_command", "stop")).error())
                .as("step 6: changed").isFalse();
            assertThat(admin.call("template_set", Map.of("code", template, "approved", true, "name", "x")).error())
                .as("step 6: approved is given alone").isTrue();
            assertThat(admin.call("template_set", Map.of("name", "x", "kind", "vm", "approved", true)).error())
                .as("step 6: a create approves nothing").isTrue();
            McpHttpSession.Answer approved = admin.call("template_set", Map.of("code", template, "approved", true));
            assertThat(approved.error()).as("step 6: " + approved.text()).isFalse();
            assertThat((Object) Models.get(InstanceTemplateModel.class).findById(templateId)
                .get(InstanceTemplateModel.APPROVED_AT)).as("step 6: approved").isNotNull();
            McpHttpSession.Answer exported = admin.call("template_export", Map.of("code", template));
            assertThat(exported.error()).as("step 6: " + exported.text()).isFalse();
            String document = documentOf(exported.text());
            assertThat(document).as("step 6: the document").contains("hohenheim-instance-template")
                .contains("echo installed");
            assertThat(document).as("step 6: plain JSON an assistant parses, never the panel's compact wire form")
                .startsWith("{\"format\":\"hohenheim-instance-template\",\"format_version\":2,")
                .doesNotContainPattern("\\$\\d+:|@\\d+\"|\":i\\d");
            assertThat(admin.call("template_import", Map.of("document", document, "catalog_app", "nginx")).error())
                .as("step 6: one source only").isTrue();
            McpHttpSession.Answer namesake = admin.call("template_import", Map.of("document", document));
            assertThat(namesake.error()).as("step 6: an import under a name a template has is refused").isTrue();
            assertThat(namesake.text()).as("step 6: naming that template and the way out")
                .contains("exists already (" + template + ")").contains("(name)");
            String imported = made(admin, "template_import", Map.of("document", document,
                "name", PREFIX + "imported-" + tag, "request", UUID.randomUUID().toString()), "TP", "step 6");
            int importedId = idOf(InstanceTemplateModel.MODEL_ID, imported);
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceTemplateModel.class), importedId));
            assertThat(imported).as("step 6: a new template").isNotEqualTo(template);
            assertThat((String) Models.get(InstanceTemplateModel.class).findById(importedId)
                .get(InstanceTemplateModel.NAME)).as("step 6: under the name given").isEqualTo(PREFIX + "imported-" + tag);
            assertThat((Object) Models.get(InstanceTemplateModel.class).findById(importedId)
                .get(InstanceTemplateModel.APPROVED_AT)).as("step 6: not approved").isNull();
            assertThat(admin.call("template_set", Map.of("code", template, "approved", false)).error())
                .as("step 6: withdrawn").isFalse();
            assertThat((Object) Models.get(InstanceTemplateModel.class).findById(templateId)
                .get(InstanceTemplateModel.APPROVED_AT)).as("step 6: no longer approved").isNull();
            assertThat(admin.call("describe", Map.of("code", template)).text()).as("step 6: describe names them")
                .contains("template_set code=" + template).contains("template_export code=" + template);

            // 6b. A game server's template is made by tools alone: its recipe by template_set, its kind's settings by
            //     the kind's own tool with template=, its volume by template_volume_set, baseline variables by
            //     variable_set, questions by template_variable_set; a read lists the questions, the export says
            //     everything but the secret, and an app made from it carries the image, volumes, ports, memory and
            //     variables.
            String game = made(admin, "template_set", Map.of("name", PREFIX + "fabric-" + tag,
                "kind", "docker_container", "readiness_kind", "console_line", "readiness_line", ")! For help, type",
                "stop_command", "stop"), "TP", "step 6b");
            int gameId = idOf(InstanceTemplateModel.MODEL_ID, game);
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceTemplateModel.class), gameId));
            McpHttpSession.Answer recipe = admin.call("app_docker_container_set", Map.of("template", game,
                "image", "ghcr.io/example/graalvm", "tag", "22-JDK", "command", "java -jar server.jar",
                "published_ports", List.of(Map.of("name", "game", "container_port", 25565, "protocol", "tcp")),
                "memory_limit_mb", 2048, "request", UUID.randomUUID().toString()));
            assertThat(recipe.error()).as("step 6b: " + recipe.text()).isFalse();
            assertThat(recipe.text()).as("step 6b: what changed").contains(game + " changed:").contains("image")
                .contains("published_ports");
            McpHttpSession.Answer volume = admin.call("template_volume_set", Map.of("template", game,
                "name", "data", "container_path", "/home/container"));
            assertThat(volume.error()).as("step 6b: " + volume.text()).isFalse();
            Map<String, Object> held = RawValues.map(Models.get(InstanceTemplateModel.class).findById(gameId)
                .get(InstanceTemplateModel.SETTINGS));
            assertThat(held).as("step 6b: the template holds its kind's settings")
                .containsEntry("image", "ghcr.io/example/graalvm").containsEntry("tag", "22-JDK")
                .containsEntry("command", "java -jar server.jar");
            assertThat(String.valueOf(held.get("memory_limit_mb"))).as("step 6b: its memory").isEqualTo("2048");
            assertThat(InstanceTemplates.declaredPaths(gameId)).as("step 6b: its volume, a row of its own")
                .containsExactly(Map.entry("data", "/home/container"));
            // (R9 P5) The mark alone on a volume the template has: set and taken off without the mount said again;
            //  a new volume without its mount is refused naming it.
            for (boolean mark : List.of(true, false)) {
                McpHttpSession.Answer marked = admin.call("template_volume_set", Map.of("template", game,
                    "name", "data", "in_place", mark));
                assertThat(marked.error()).as("step 6b: THE ASSERTION (R9 P5), in_place alone: " + marked.text())
                    .isFalse();
                assertThat((Boolean) Models.get(InstanceTemplateVolumeModel.class).find()
                    .where(InstanceTemplateVolumeModel.TEMPLATE_ID.eq(gameId)).first()
                    .get(InstanceTemplateVolumeModel.IN_PLACE)).as("step 6b: its mark").isEqualTo(mark);
            }
            assertThat(InstanceTemplates.declaredPaths(gameId)).as("step 6b: its mount kept")
                .containsExactly(Map.entry("data", "/home/container"));
            McpHttpSession.Answer mountless = admin.call("template_volume_set", Map.of("template", game,
                "name", "cache"));
            assertThat(mountless.error()).as("step 6b: " + mountless.text()).isTrue();
            assertThat(mountless.text()).as("step 6b: a new one names its mount").contains("container_path");
            assertThat(RawValues.map(held.get("published_ports"))).as("step 6b: its game port")
                .containsEntry("game", "25565/tcp");
            assertThat(admin.call("app_vm_set", Map.of("template", game, "image", "images:debian/12")).text())
                .as("step 6b: another kind's tool names this kind's")
                .contains("app_docker_container_set template=" + game);
            assertThat(admin.call("app_docker_container_set", Map.of("template", game, "name", "x")).error())
                .as("step 6b: an app's own setting is no template's").isTrue();
            assertThat(customer.call("app_docker_container_set", Map.of("template", game, "image", "theirs/image"))
                .error()).as("step 6b: a customer's key is refused the catalog").isTrue();
            McpHttpSession.Answer baseline = admin.call("variable_set", Map.of("owner", game, "set", List.of(
                Map.of("key", "MC_VERSION", "value", "1.21.4"), Map.of("key", "CUTDOWN", "value", "512"))));
            assertThat(baseline.error()).as("step 6b: " + baseline.text()).isFalse();
            assertThat(admin.call("variable_set", Map.of("owner", game, "unset", List.of("CUTDOWN"))).error())
                .as("step 6b: a baseline variable removed").isFalse();
            assertThat(admin.call("variable_set", Map.of("owner", game, "secret", List.of(Map.of("key", "PIN",
                "value", "never-on-a-template")))).error()).as("step 6b: a template keeps no secret value").isTrue();
            assertThat(RawValues.map(RawValues.map(Models.get(InstanceTemplateModel.class).findById(gameId)
                .get(InstanceTemplateModel.SETTINGS)).get("environment_variables")))
                .as("step 6b: its baseline variables")
                .containsEntry("MC_VERSION", "1.21.4").doesNotContainKey("CUTDOWN");
            String rconSecret = "rcon-default-secret-" + tag;
            assertThat(admin.call("template_variable_set", Map.of("template", game, "key", "MOTD", "type", "string",
                "label", "Message of the day", "default_value", "Welcome")).error())
                .as("step 6b: a question").isFalse();
            McpHttpSession.Answer asked = admin.call("template_variable_set", Map.of("template", game,
                "key", "RCON_PASSWORD", "type", "secret", "label", "Console password", "default_value", rconSecret));
            assertThat(asked.error()).as("step 6b: a secret question: " + asked.text()).isFalse();
            String gameRead = admin.call("read", Map.of("codes", List.of(game))).text();
            assertThat(gameRead).as("step 6b: a read lists the questions, never a secret default")
                .contains("MOTD (string): Message of the day; default: Welcome")
                .contains("RCON_PASSWORD (secret): Console password; default: set").doesNotContain(rconSecret);
            assertThat(gameRead).as("step 6b: nor the environment, a secret setting of its kind, said as set")
                .doesNotContain("1.21.4");
            McpHttpSession.Answer gameExport = admin.call("template_export", Map.of("code", game));
            assertThat(gameExport.error()).as("step 6b: a template with a secret exports: " + gameExport.text())
                .isFalse();
            String gameDocument = documentOf(gameExport.text());
            assertThat(gameDocument).as("step 6b: THE ASSERTION, it withholds exactly what the read withholds")
                .contains("ghcr.io/example/graalvm").contains("/home/container").contains("MOTD")
                .contains("RCON_PASSWORD").contains("variables.RCON_PASSWORD.default_value")
                .contains("settings.environment_variables").doesNotContain(rconSecret).doesNotContain("1.21.4");
            // A document leaving the secrets out imports: that question is asked again at create, the rest as written,
            // and the answer names every value the document left out.
            McpHttpSession.Answer regainedAnswer = admin.call("template_import", Map.of("document", gameDocument,
                "name", PREFIX + "fabric-copy-" + tag));
            assertThat(regainedAnswer.error()).as("step 6b: " + regainedAnswer.text()).isFalse();
            assertThat(regainedAnswer.text()).as("step 6b: the import names what its document left out")
                .contains("The document left these values out").contains("settings.environment_variables")
                .contains("variables.RCON_PASSWORD.default_value");
            String regained = regainedAnswer.text().replaceAll("(?s).*template: (TP\\d+).*", "$1");
            int regainedId = idOf(InstanceTemplateModel.MODEL_ID, regained);
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceTemplateModel.class), regainedId));
            Map<String, Row> questions = new LinkedHashMap<>();
            Models.get(InstanceTemplateVariableModel.class).findByTemplateId(regainedId)
                .forEach(row -> questions.put(row.get(InstanceTemplateVariableModel.KEY), row));
            assertThat((Object) questions.get("RCON_PASSWORD").get(InstanceTemplateVariableModel.DEFAULT_VALUE))
                .as("step 6b: the withheld secret is empty").isNull();
            assertThat((Boolean) questions.get("RCON_PASSWORD").get(InstanceTemplateVariableModel.REQUIRED))
                .as("step 6b: and asked again at create").isTrue();
            assertThat((String) questions.get("MOTD").get(InstanceTemplateVariableModel.DEFAULT_VALUE))
                .as("step 6b: a plain default travels").isEqualTo("Welcome");
            Map<String, Object> regainedSettings = RawValues.map(Models.get(InstanceTemplateModel.class)
                .findById(regainedId).get(InstanceTemplateModel.SETTINGS));
            assertThat(regainedSettings).as("step 6b: what the read shows travels, the withheld environment not")
                .containsEntry("image", "ghcr.io/example/graalvm");
            assertThat(RawValues.map(regainedSettings.get("environment_variables")))
                .as("step 6b: the environment arrives unset").doesNotContainKey("MC_VERSION");
            // Its questions are answered as named pairs, through the template's own form; a secret answer never echoes.
            String rconAnswer = "rcon-answer-" + tag;
            McpHttpSession.Answer createdGame = admin.call("app_create_from_template", Map.of("template", game,
                "name", PREFIX + "mc-" + tag, "variables", List.of(Map.of("key", "MOTD", "value", "Hello"),
                    Map.of("key", "RCON_PASSWORD", "value", rconAnswer))));
            assertThat(createdGame.error()).as("step 6b: " + createdGame.text()).isFalse();
            assertThat(createdGame.text()).as("step 6b: the answer names no secret answer").doesNotContain(rconAnswer);
            McpHttpSession.Answer misshapen = admin.call("app_create_from_template", Map.of("template", game,
                "name", PREFIX + "mc2-" + tag, "variables", List.of(Map.of("name", "RCON_PASSWORD",
                    "value", rconAnswer))));
            assertThat(misshapen.error()).as("step 6b: a pair without its key is refused").isTrue();
            assertThat(misshapen.text()).as("step 6b: never echoing the answer").doesNotContain(rconAnswer);
            Row fromTemplate = Models.get(InstanceModel.class).find().where(InstanceModel.TEMPLATE_ID.eq(gameId))
                .first();
            assertThat(fromTemplate).as("step 6b: an app was made from it").isNotNull();
            int madeId = fromTemplate.get(InstanceModel.ID);
            Map<String, Object> carried = RawValues.map(fromTemplate.get(InstanceModel.SETTINGS));
            assertThat(carried).as("step 6b: the app runs the template's image")
                .containsEntry("image", "ghcr.io/example/graalvm").containsEntry("tag", "22-JDK");
            assertThat(InstanceVolumes.declaredPaths(madeId)).as("step 6b: with its volume")
                .containsExactly(Map.entry("data", "/home/container"));
            assertThat(RawValues.map(carried.get("published_ports"))).as("step 6b: and its game port")
                .containsKey("game");
            assertThat(RawValues.map(carried.get("environment_variables"))).as("step 6b: and its variables")
                .containsEntry("MC_VERSION", "1.21.4");
            assertThat(new InstanceVariables().valuesFor(madeId)).as("step 6b: and the answers given by tool")
                .containsEntry("MOTD", "Hello").containsEntry("RCON_PASSWORD", rconAnswer);

            // 6c. One rule for both ways a value reaches an app: a choice outside a question's options is refused by
            //     a create and by variable_set on the app alike. The create takes the new app's memory, so a host's
            //     room is answered by tool, and a read says what stops the app and whose setting that is.
            assertThat(admin.call("template_variable_set", Map.of("template", game, "key", "LOADER", "type", "select",
                "label", "Loader", "options", List.of("paper", "fabric"))).error()).as("step 6c: a choice").isFalse();
            McpHttpSession.Answer outside = admin.call("app_create_from_template", Map.of("template", game,
                "name", PREFIX + "mc3-" + tag, "variables", List.of(Map.of("key", "LOADER", "value", "forge"))));
            assertThat(outside.error()).as("step 6c: the create refuses a value outside the options").isTrue();
            assertThat(outside.text()).as("step 6c: naming the options it offers, as other refused picks do")
                .contains("variables.LOADER").contains("paper, fabric").contains("forge");
            String madeCode = McpCalls.code(InstanceModel.MODEL_ID, madeId, operator);
            McpHttpSession.Answer setOutside = admin.call("variable_set", Map.of("owner", madeCode, "set",
                List.of(Map.of("key", "LOADER", "value", "forge"))));
            assertThat(setOutside.error()).as("step 6c: so does variable_set on the app: " + setOutside.text())
                .isTrue();
            assertThat(admin.call("variable_set", Map.of("owner", madeCode, "set",
                List.of(Map.of("key", "LOADER", "value", "fabric")))).error()).as("step 6c: an offered one is taken")
                .isFalse();
            // A required question with a default left out takes its default; a port published on it gets its host
            // port at the create, and a delete with data judges no port and leaves no variable behind.
            assertThat(admin.call("template_variable_set", Map.of("template", game, "key", "PORT_ASKED",
                "type", "integer", "label", "Server port", "required", true, "default_value", "25565")).error())
                .as("step 6c: a required question with a default").isFalse();
            assertThat(admin.call("app_docker_container_set", Map.of("template", game, "published_ports", List.of(
                Map.of("name", "game", "container_port", 25565, "protocol", "tcp"),
                Map.of("name", "status", "container_variable", "PORT_ASKED", "loopback", true)))).error())
                .as("step 6c: a port on the question's answer").isFalse();
            McpHttpSession.Answer sized = admin.call("app_create_from_template", Map.of("template", game,
                "name", PREFIX + "mc4-" + tag, "memory_reserved_mb", 256, "memory_limit_mb", 1024,
                "variables", List.of(Map.of("key", "MOTD", "value", "Sized"))));
            assertThat(sized.error()).as("step 6c: the left-out question takes its default: " + sized.text())
                .isFalse();
            Row sizedApp = Objects.requireNonNull(Models.get(InstanceModel.class).find()
                .where(InstanceModel.NAME.eq(PREFIX + "mc4-" + tag)).first(), "step 6c: the sized app");
            Map<String, Object> sizedSettings = RawValues.map(sizedApp.get(InstanceModel.SETTINGS));
            assertThat(String.valueOf(sizedSettings.get("memory_reserved_mb")) + "/"
                + sizedSettings.get("memory_limit_mb")).as("step 6c: its memory as the create named it")
                .isEqualTo("256/1024");
            int sizedId = sizedApp.get(InstanceModel.ID);
            assertThat(new InstanceVariables().valuesFor(sizedId)).as("step 6c: answered by its default")
                .containsEntry("PORT_ASKED", "25565");
            assertThat(String.valueOf(RawValues.map(sizedSettings.get("published_ports")).get("status")))
                .as("step 6c: its status port has its host port from the create")
                .matches("127\\.0\\.0\\.1:\\d+:\\{\\{PORT_ASKED}}/tcp");
            assertThat(admin.call("read", Map.of("codes", List.of(madeCode))).text())
                .as("step 6c: a read says what stops it and that it is its template's")
                .contains("stop on its console (its template's, " + game + ")");
            // 6d. (R9 P9) from_app naming an app of a kind no template is captured from: the app is found and refused
            //     in words naming it, never as a record that does not exist.
            String sizedCode = McpCalls.code(InstanceModel.MODEL_ID, sizedId, operator);
            McpHttpSession.Answer captured = admin.call("template_set", Map.of("from_app", sizedCode));
            assertThat(captured.error()).as("step 6d: " + captured.text()).isTrue();
            assertThat(captured.text()).as("step 6d: THE ASSERTION (R9 P9), the app named and why")
                .contains(sizedCode).contains("system container").doesNotContain("Nothing here is named");
            McpHttpSession.Answer gone = admin.call("delete", Map.of("code", McpCalls.code(
                InstanceModel.MODEL_ID, sizedId, operator), "with_data", true));
            assertThat(gone.error()).as("step 6c: the sized app is deleted, its port never judged: " + gone.text())
                .isFalse();
            assertThat(gone.text()).as("step 6c: the delete's plain answer, no refusal beside it")
                .contains("moved to the trash").doesNotContain("published_ports").doesNotContainIgnoringCase("error");
            assertThat(gone.text()).as("step 6c: THE ASSERTION (R10 Q9), and that its data is gone, not in the trash;"
                    + " red on eb5e8894")
                .contains("Its folders and the data in them are deleted for good; only the app's record went to the"
                    + " trash.");
            assertThat(new InstanceVariables().ownValuesFor(sizedId)).as("step 6c: its variables went with it")
                .isEmpty();
            // 6e. (R17 P11, Jelle 2026-12-03 "backups should stay") The trashed app is deleted for good by delete
            //     permanent: the answer says so and that its backups stay; its row goes, its backup keeps its row.
            Row kept = Models.get(InstanceBackupModel.class).createEmptyRow();
            kept.set(InstanceBackupModel.INSTANCE_ID, sizedId);
            kept.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
            kept.set(InstanceBackupModel.REMOTE_KEY, "purge/" + sizedId + ".tar.age");
            Models.get(InstanceBackupModel.class).save(kept);
            int keptId = kept.get(InstanceBackupModel.ID);
            cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceBackupModel.class), keptId));
            McpHttpSession.Answer purged = admin.call("delete", Map.of("code", sizedCode, "permanent", true));
            assertThat(purged.error()).as("step 6e: a trashed app is deleted for good: " + purged.text()).isFalse();
            assertThat(purged.text()).as("step 6e: saying it cannot be undone and that its backup stays")
                .contains("deleted for good").contains("cannot be undone")
                .contains(McpCalls.code(InstanceBackupModel.MODEL_ID, keptId, operator));
            assertThat(StoredRows.byId(Models.get(InstanceModel.class), sizedId)).as("step 6e: its row is gone")
                .isNull();
            Row stays = Models.get(InstanceBackupModel.class).findById(keptId);
            assertThat(stays).as("step 6e: its backup stays").isNotNull();
            assertThat(stays.get(InstanceBackupModel.INSTANCE_ID)).as("step 6e: naming no app any more").isNull();

            // The app goes as an assistant removes one, its claimed game port with it.
            assertThat(admin.call("delete", Map.of("code", McpCalls.code(InstanceModel.MODEL_ID, madeId,
                operator), "with_data", true)).error()).as("step 6b: the app made from it is deleted").isFalse();
            // 7. A script of an app made from no template, and a preview of a container, are refused.
            assertThat(admin.call("app_script_run", Map.of("code", container, "script", "install")).error())
                .as("step 7: no template, no install").isTrue();
            long previews = Models.get(PreviewDeploymentModel.class).find().count();
            McpHttpSession.Answer preview = admin.call("preview_run", Map.of("app", backend, "ref", "main"));
            assertThat(preview.error()).as("step 7: " + preview.text()).isTrue();
            assertThat(preview.text()).as("step 7: refused in the preview's own words")
                .containsIgnoringCase("preview");
            assertThat(Models.get(PreviewDeploymentModel.class).find().count()).as("step 7: none queued")
                .isEqualTo(previews);

            // 8. A customer's key is refused what the panel refuses him.
            assertThat(customer.call("runtime_image_set", Map.of("name", PREFIX + "theirs-" + tag)).error())
                .as("step 8: no runtime image").isTrue();
            assertThat(customer.call("template_set", Map.of("name", PREFIX + "theirs-" + tag,
                "kind", "vm")).error()).as("step 8: no template").isTrue();
            assertThat(customer.call("app_vm_set", Map.of("name", PREFIX + "theirs-" + tag)).error())
                .as("step 8: no machine without a template").isTrue();
            assertThat(Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(PREFIX + "theirs-" + tag))
                .count()).as("step 8: nothing made").isZero();

            // 9. Every delete, by code: both templates, then the runtime image once unused.
            for (String code : List.of(imported, template)) {
                McpHttpSession.Answer deleted = admin.call("delete", Map.of("code", code));
                assertThat(deleted.error()).as("step 9: " + code + ": " + deleted.text()).isFalse();
            }
            assertThat(Models.get(InstanceTemplateModel.class).findById(templateId)).as("step 9: gone").isNull();
            HardDeletes.byId(Models.get(InstanceModel.class), workspaceId);
            McpHttpSession.Answer imageDeleted = admin.call("delete", Map.of("code", image));
            assertThat(imageDeleted.error()).as("step 9: " + imageDeleted.text()).isFalse();
            assertThat(Models.get(RuntimeImageModel.class).findById(imageId)).as("step 9: the image is gone")
                .isNull();
        } catch (Throwable failed) {
            // A cleanup refused because a step failed half-way never hides that step's failure.
            while (!cleanUp.isEmpty()) {
                try {
                    cleanUp.pop().run();
                } catch (RuntimeException leftBehind) {
                    failed.addSuppressed(leftBehind);
                }
            }
            throw failed;
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            local.restore();
        }
    }

    /** @return a stopped app of the device-carrying fake kind on the host, its workload on the fake daemon */
    private static int deviceApp(String name, int hostId) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, FakeDeviceDaemon.KIND.toString());
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/image")));
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        FakeDeviceDaemon.DAEMON.put(FakeDeviceDaemon.handleOf(id), new FakeDeviceDaemon.Workload());
        return id;
    }

    /** @return the export document an answer carries inside its untrusted block */
    private static String documentOf(String answer) {
        int start = answer.indexOf('{');
        int end = answer.lastIndexOf('}');
        assertThat(start).as("the answer carries a document: " + answer).isGreaterThanOrEqualTo(0);
        return answer.substring(start, end + 1);
    }

    /** @return the code a create answered, of the kind expected */
    private static String made(McpHttpSession session, String tool, Map<String, Object> arguments, String prefix,
                               String step) {
        McpHttpSession.Answer made = session.call(tool, arguments);
        assertThat(made.error()).as(step + ": " + tool + ": " + made.text()).isFalse();
        Matcher code = CODE.matcher(made.text());
        while (code.find()) {
            if (code.group(1).equals(prefix)) return code.group();
        }
        throw new AssertionError(step + ": " + tool + " answered no " + prefix + " code: " + made.text());
    }

    /** @return the key of the record a code names */
    private static int idOf(Identifier model, String code) {
        return Integer.parseInt(Objects.requireNonNull(RecordCodes.keyOfCode(model, code), code));
    }
}
