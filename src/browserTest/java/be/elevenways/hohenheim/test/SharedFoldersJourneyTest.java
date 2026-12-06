package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A shared folder through the real MCP endpoint and the panel, its server's storage played by the fake host volumes:
 * an operator makes one on a server, gives it to one app that writes and one that only reads, sees that only those two
 * may mount it (the writer in the folder's group, the reader read only), reads it on the server's overview, on its own
 * page and on each app's Folders tab, and takes it down again, every refusal said in words before anything changes.
 * Each screen of board FO153 it walks is saved under build/shared-folders/ to compare with the board.
 *
 * AIDEV-NOTE: that the group and its default ACL let a second writer change the first one's files, that a read-only
 * mount refuses writes and that a container without the group is refused is the measurement on Daystrom
 * (2026-12-06, SharedFolders' AIDEV-NOTE); the helper arm's confinement is VolumeShareConfinementTest's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SharedFoldersJourneyTest extends HohenheimTestBase {

    private static final Path SHOTS = Path.of("build", "shared-folders");

    private static final String PREFIX = "shared-folders-";

    @Test
    void anOperatorMakesASharedFolderGivesItToTwoAppsAndTakesItDown() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        FakeHostVolumes volumes = FakeHostVolumes.install();
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            AccessContext operator = TenantConduits.operator();
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            int serverId = HostModel.localHostId();
            Row serverRow = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
            String serverName = String.valueOf((Object) serverRow.get(HostModel.NAME));
            String serverCode = McpCalls.code(HostModel.MODEL_ID, serverId, operator);
            int media = app(cleanUp, "media-" + tag);
            int reader = app(cleanUp, "reader-" + tag);
            int stranger = app(cleanUp, "stranger-" + tag);
            String mediaCode = McpCalls.code(InstanceModel.MODEL_ID, media, operator);
            String readerCode = McpCalls.code(InstanceModel.MODEL_ID, reader, operator);
            String name = "films-" + tag;

            // 1. Refused in words before anything is written: a name that is all digits (it would read as an app's
            //    folder) and one that is no plain segment.
            assertRefused(admin.call("shared_folder_set", Map.of("server", serverCode, "name", "1234")),
                "step 1: all digits", "is not only digits");
            assertRefused(admin.call("shared_folder_set", Map.of("server", serverCode, "name", "a/b")),
                "step 1: a path", "is not only digits");
            assertThat(FakeHostVolumes.SEEN).as("step 1: nothing reached the server").isEmpty();

            // 2. An operator makes the folder: it lives on the server's first area under shared/, with the first
            //    group of the shared window no other folder holds, given to it by the helper's volume-share arm.
            McpHttpSession.Answer made = admin.call("shared_folder_set", Map.of("server", serverCode, "name", name));
            assertThat(made.error()).as("step 2: " + made.text()).isFalse();
            Row folder = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, name),
                "step 2: the folder");
            int folderId = folder.get(SharedFolderModel.ID);
            cleanUp.push(() -> {
                HardDeletes.where(Models.get(SharedFolderUseModel.class), SharedFolderUseModel.FOLDER_ID.eq(folderId));
                HardDeletes.byId(Models.get(SharedFolderModel.class), folderId);
            });
            String folderCode = McpCalls.code(SharedFolderModel.MODEL_ID, folderId, operator);
            assertThat(folderCode).as("step 2: its code").startsWith("SF");
            assertThat(made.text()).as("step 2: answers its code").contains(folderCode);
            int group = folder.get(SharedFolderModel.GROUP_ID);
            assertThat(group).as("step 2: a group of the shared window")
                .isBetween(PrivilegedHelper.SHARED_GROUP_FIRST, PrivilegedHelper.SHARED_GROUP_LAST);
            String hostPath = StorageAreas.first(serverRow).root() + "/shared/" + name;
            assertThat(SharedFolders.hostPathOf(folder)).as("step 2: its place").isEqualTo(hostPath);
            assertThat(FakeHostVolumes.SEEN).as("step 2: the server made it and gave it its group")
                .contains("quota " + hostPath + " none", "share " + hostPath + " " + group);
            assertThat(volumes.directoryOf(serverName, hostPath)).as("step 2: its directory").isDirectory();
            assertThat(InstanceVolumes.instanceOfHostPath(hostPath)).as("step 2: never read as an app's folder")
                .isNull();
            assertRefused(admin.call("shared_folder_set", Map.of("server", serverCode, "name", name.toUpperCase())),
                "step 2: the same name again", "already has a shared folder called");

            // 3. One app writes in it at /media/films, another only reads it at /films; a place that is no full path
            //    and a second use by the same app are refused.
            McpHttpSession.Answer given = admin.call("shared_folder_app_set", Map.of("app", mediaCode, "folder",
                folderCode, "container_path", "/media/films", "writes", true));
            assertThat(given.error()).as("step 3: " + given.text()).isFalse();
            assertThat(given.text()).as("step 3: answers the use's code").contains("FU");
            assertThat(admin.call("shared_folder_app_set", Map.of("app", readerCode, "folder", folderCode,
                "container_path", "/films")).error()).as("step 3: the reader").isFalse();
            assertRefused(admin.call("shared_folder_app_set", Map.of("app", McpCalls.code(InstanceModel.MODEL_ID,
                stranger, operator), "folder", folderCode, "container_path", "films")),
                "step 3: no full path", "is a full path");
            assertRefused(admin.call("shared_folder_app_set", Map.of("app", mediaCode, "folder", folderCode,
                "container_path", "/again")), "step 3: the same app twice", "already uses shared folder " + name);

            // 4. The mount map: each app's workload carries the folder at its own place; only the two may mount it,
            //    the reader read only, and only the writer runs in its group.
            assertThat(InstanceVolumes.workloadMounts(media)).as("step 4: the writer's mounts")
                .containsEntry(hostPath, "/media/films");
            assertThat(InstanceVolumes.workloadMounts(reader)).as("step 4: the reader's mounts")
                .containsEntry(hostPath, "/films");
            assertThat(InstanceVolumes.requireMountableBy(hostPath, media)).as("step 4: the writer writes").isFalse();
            assertThat(InstanceVolumes.requireMountableBy(hostPath, reader)).as("step 4: the reader reads only")
                .isTrue();
            assertThatThrownBy(() -> InstanceVolumes.requireMountableBy(hostPath, stranger))
                .as("step 4: an app holding no use is refused").isInstanceOf(ContainerHardening.Refused.class)
                .hasMessageContaining("nor a shared folder");
            assertThat(SharedFolders.writerGroupsOf(media)).as("step 4: the writer's group").containsExactly(group);
            assertThat(SharedFolders.writerGroupsOf(reader)).as("step 4: the reader runs in none").isEmpty();

            // 5. The Docker funnel holds the same rows: the writer's create body with its group passes; the reader's
            //    passes read only, and is refused writable or with the group; a stranger's bind is refused.
            ContainerHardening.applyTo(body(media, hostPath, "/media/films", false, List.of(String.valueOf(group))),
                DockerContainerKind.HARDENING);
            ContainerHardening.applyTo(body(reader, hostPath, "/films", true, null), DockerContainerKind.HARDENING);
            assertThatThrownBy(() -> ContainerHardening.applyTo(body(reader, hostPath, "/films", false, null),
                    DockerContainerKind.HARDENING)).as("step 5: the reader mounted writable")
                .hasMessageContaining("only reads");
            assertThatThrownBy(() -> ContainerHardening.applyTo(body(reader, hostPath, "/films", true,
                    List.of(String.valueOf(group))), DockerContainerKind.HARDENING))
                .as("step 5: the reader in the writers' group").hasMessageContaining("HostConfig.GroupAdd");
            assertThatThrownBy(() -> ContainerHardening.applyTo(body(media, hostPath, "/media/films", false,
                    List.of("docker")), DockerContainerKind.HARDENING))
                .as("step 5: the docker group").hasMessageContaining("HostConfig.GroupAdd");
            assertThatThrownBy(() -> ContainerHardening.applyTo(body(stranger, hostPath, "/films", true, null),
                    DockerContainerKind.HARDENING)).as("step 5: a stranger's bind")
                .hasMessageContaining("nor a shared folder");

            // 6. The folder is bound to its server: moving either app is refused in words naming it.
            Microcopy bound = InstanceMigrations.machineBoundRefusal(Objects.requireNonNull(
                Models.get(InstanceModel.class).findById(media)));
            assertThat(bound).as("step 6: a move of the writer is refused").isNotNull();
            assertThat(bound.key()).as("step 6: by the shared folders' own words")
                .isEqualTo("migrate_shared_folder_use");

            // 7. Board screen 1: the server's overview lists the folder with where it lives and its two apps, and
            //    Make a shared folder beside them.
            page.setViewportSize(1500, 900);
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, serverId, RecordOverview.SLUG)
                .toUrl());
            waitForHydration();
            String row = "[data-hh-server-shared-folder='" + folderId + "']";
            assertThat(page.locator("[data-hh-server-shared-folders] pl-card-title").textContent())
                .as("step 7: the overview's Shared folders").contains("Shared folders");
            assertThat(page.locator(row).textContent()).as("step 7: the folder's row").contains(name)
                .contains("2 apps");
            assertContainsText("[data-hh-shared-folder-make]", "Make a shared folder", "step 7: Make beside it");
            page.locator("[data-hh-server-shared-folders]").screenshot(new com.microsoft.playwright.Locator
                .ScreenshotOptions().setPath(SHOTS.resolve("1-server.png")));

            // 8. Board screen 2: the make form under the server.
            navigateToApp(CmsRoutes.createUnder(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, serverId)
                .toUrl());
            waitForHydration();
            assertThat(page.locator("main").textContent()).as("step 8: the make form")
                .contains("Make a shared folder").contains("Where it lives").contains("Size limit");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("2-make-form.png")).setFullPage(true));

            // 9. Board screen 3: the folder's page, "Shared folder on <server>", its apps with where it is inside each,
            //    whether each may write and each one's Take away, and the group its writers share.
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, folderId,
                HohenheimSlugs.Tab.SUMMARY).toUrl());
            waitForHydration();
            assertContainsText("[data-cms-record-lead]", "Shared folder on " + serverName, "step 9: the page's lead");
            assertThat(page.locator("[data-hh-shared-folder-uses]").textContent()).as("step 9: Used by")
                .contains("/media/films").contains("Read and write").contains("/films").contains("Take away");
            assertThat(page.locator("[data-hh-shared-folder-group]").textContent()).as("step 9: its group")
                .contains("group " + group);
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("3-folder-page.png"))
                .setFullPage(true));

            // 10. Board screen 4: the writer's Folders tab lists its own folders, then its shared folders.
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, media,
                HohenheimSlugs.Tab.VOLUMES).toUrl());
            waitForHydration();
            assertThat(page.locator("main").textContent()).as("step 10: the Folders tab")
                .contains("Shared folders").contains(name).contains("/media/films");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("4-app-folders.png"))
                .setFullPage(true));

            // 11. Taken down: a folder an app uses is refused in words naming the apps; once both uses are taken
            //     away the folder goes, and its directory with it.
            assertRefused(admin.call("delete", Map.of("code", folderCode)), "step 11: used",
                "is still used by 2 apps");
            for (Row use : Models.get(SharedFolderUseModel.class).findOf(folderId)) {
                String useCode = McpCalls.code(SharedFolderUseModel.MODEL_ID, use.get(SharedFolderUseModel.ID),
                    operator);
                McpHttpSession.Answer away = admin.call("delete", Map.of("code", useCode));
                assertThat(away.error()).as("step 11: " + away.text()).isFalse();
            }
            assertThat(InstanceVolumes.workloadMounts(media)).as("step 11: the writer mounts it no more")
                .doesNotContainKey(hostPath);
            McpHttpSession.Answer deleted = admin.call("delete", Map.of("code", folderCode));
            assertThat(deleted.error()).as("step 11: " + deleted.text()).isFalse();
            assertThat(Models.get(SharedFolderModel.class).findById(folderId)).as("step 11: the folder went")
                .isNull();
            assertThat(volumes.directoryOf(serverName, hostPath)).as("step 11: and its directory with it")
                .doesNotExist();
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            FakeHostVolumes.uninstall();
            local.restore();
        }
    }

    /** @return a create body binding the folder for an app, as its runtime builds one */
    private static Map<String, Object> body(int appId, String hostPath, String inside, boolean readOnly,
                                            List<String> groups) {
        Map<String, Object> mount = new LinkedHashMap<>(Map.of("Type", "bind", "Source", hostPath, "Target", inside));
        if (readOnly) {
            mount.put("ReadOnly", true);
        }
        Map<String, Object> hostConfig = new LinkedHashMap<>();
        hostConfig.put("Mounts", List.of(mount));
        if (groups != null) {
            hostConfig.put("GroupAdd", groups);
        }
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Image", "alpine:latest");
        spec.put("Labels", OwnerLabels.of(InstanceModel.MODEL_ID, appId));
        spec.put("HostConfig", hostConfig);
        return spec;
    }

    /** @return an app of the fake image, removed at the end */
    private static int app(Deque<Runnable> cleanUp, String name) {
        int id = FakeApps.application(PREFIX + name, "v1");
        cleanUp.push(() -> {
            HardDeletes.where(Models.get(SharedFolderUseModel.class), SharedFolderUseModel.INSTANCE_ID.eq(id));
            HardDeletes.byId(Models.get(InstanceModel.class), id);
        });
        return id;
    }

    private static void assertRefused(McpHttpSession.Answer answer, String step, String words) {
        assertThat(answer.error()).as(step + ": " + answer.text()).isTrue();
        assertThat(answer.text()).as(step + ": refused in words").contains(words);
    }
}
