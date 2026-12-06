package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.model.SharedGroupReleaseModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.test.instance.FakeIncusTransport;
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
import be.elevenways.zenit.common.validation.Violations;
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
 * an operator makes one on a server (its group handed out by the server's ledger), gives it to one app that writes and
 * one that only reads, sees that only those two may mount it (the writer in the folder's group, on Docker and Incus
 * alike, the reader read only), reads it on the server's overview, on its own page and on each app's Folders tab,
 * changes and takes it away from the running writer, which keeps it until its restart, and takes it down again, every
 * refusal said in words before anything changes.
 * Each screen of board FO153 it walks is saved under build/shared-folders/ to compare with the board.
 *
 * AIDEV-NOTE: that the group and its default ACL let a second writer change the first one's files, that a read-only
 * mount refuses writes and that a container without the group is refused is the measurement on Daystrom
 * (2026-12-06, SharedFolders' AIDEV-NOTE), and so is what root in a privileged container undoes (InstanceKindHandler
 * .keepsMountsReadOnly); the helper arms' confinement is VolumeShareConfinementTest's.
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

            // 2. An operator makes the folder: it lives on the server's first area under shared/, with the lowest group
            //    of the shared window its server's ledger hands out, which another installation's folder on the same
            //    server already holds the first of, and is given it by the helper's volume-share arm.
            String elsewhere = "/srv/another-hohenheim/shared/films";
            FakeHostVolumes.SHARED_GROUPS.put(serverName,
                new LinkedHashMap<>(Map.of(elsewhere, PrivilegedHelper.SHARED_GROUP_FIRST)));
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
            assertThat(group).as("step 2: the server's next free group, never another installation's")
                .isEqualTo(PrivilegedHelper.SHARED_GROUP_FIRST + 1);
            String hostPath = StorageAreas.first(serverRow).root() + "/shared/" + name;
            assertThat(SharedFolders.hostPathOf(folder)).as("step 2: its place").isEqualTo(hostPath);
            assertThat(FakeHostVolumes.SEEN).as("step 2: the server handed out its group, made it and gave it it")
                .contains("group " + hostPath + " " + group, "quota " + hostPath + " none",
                    "share " + hostPath + " " + group);
            assertThat(volumes.directoryOf(serverName, hostPath)).as("step 2: its directory").isDirectory();
            assertThat(InstanceVolumes.instanceOfHostPath(hostPath)).as("step 2: never read as an app's folder")
                .isNull();
            assertRefused(admin.call("shared_folder_set", Map.of("server", serverCode, "name", name.toUpperCase())),
                "step 2: the same name again", "already has a shared folder called");

            // 2b. A folder whose making fails on its server after its number was claimed leaves nothing: no row, no
            //     directory, and its number back in the server's ledger (review of 2026-12-06: it leaked).
            String broken = "broken-" + tag;
            String brokenPath = StorageAreas.first(serverRow).root() + "/shared/" + broken;
            FakeHostVolumes.SHARE_FAILS.add(brokenPath);
            McpHttpSession.Answer refusedMake = admin.call("shared_folder_set", Map.of("server", serverCode, "name",
                broken));
            assertThat(refusedMake.error()).as("step 2b: refused (" + refusedMake.text() + ")").isTrue();
            assertThat(List.of(Models.get(SharedFolderModel.class).findNamed(serverId, broken) == null,
                    volumes.directoryOf(serverName, brokenPath).toFile().exists(),
                    FakeHostVolumes.SHARED_GROUPS.get(serverName).containsKey(brokenPath),
                    FakeHostVolumes.SEEN.contains("release " + brokenPath)))
                .as("step 2b: THE ASSERTION, no row, no directory, its number given back")
                .containsExactly(true, false, false, true);

            // 2c. (SF2e) The settling enters the folder with its OWN number: where its server's ledger names another
            //     number for it, it is refused, and that refusal is the folder's, said on its page in words; once the
            //     ledger holds its number again, the next settling clears it.
            FakeHostVolumes.SHARED_GROUPS.get(serverName).put(hostPath, group + 40);
            SharedFolders.settleLedgers();
            assertThat(String.valueOf((Object) Models.get(SharedFolderModel.class).findById(folderId)
                    .get(SharedFolderModel.LEDGER_REFUSAL)))
                .as("step 2c: THE ASSERTION, the refusal is the folder's").contains("holds group " + (group + 40));
            assertThat(adminGet("/admin/shared-folders/" + folderId + "/page/summary").body())
                .as("step 2c: THE ASSERTION, its page says it in words")
                .contains("its server refused to enter this folder in its ledger");
            FakeHostVolumes.SHARED_GROUPS.get(serverName).put(hostPath, group);
            SharedFolders.settleLedgers();
            assertThat((Object) Models.get(SharedFolderModel.class).findById(folderId)
                    .get(SharedFolderModel.LEDGER_REFUSAL)).as("step 2c: cleared once it holds its number").isNull();

            // 2d. (SF2f) A ledger line on this installation's storage that no row of it ever held (a folder made by
            //     hand, another installation's) is never given back by the settling.
            String areaRoot = StorageAreas.first(serverRow).root();
            String byHand = areaRoot + "/shared/stranger-" + tag;
            FakeHostVolumes.SHARED_GROUPS.get(serverName).put(byHand, group + 41);
            SharedFolders.settleLedgers();
            assertThat(List.of(FakeHostVolumes.SHARED_GROUPS.get(serverName).containsKey(byHand),
                    FakeHostVolumes.SHARED_GROUPS.get(serverName).containsKey(elsewhere),
                    FakeHostVolumes.SHARED_GROUPS.get(serverName).get(hostPath)))
                .as("step 2d: THE ASSERTION, a line no row held stays, as do the others")
                .containsExactly(true, true, group);
            FakeHostVolumes.SHARED_GROUPS.get(serverName).remove(byHand);

            // 2e. (SF2f) A folder removed while its storage area is not mounted: its number is recorded with the
            //     removal, and no settling gives it back while the area is not mounted; mounted again, the next one
            //     does, and forgets the record.
            String fleeting = "fleeting-" + tag;
            McpHttpSession.Answer madeFleeting = admin.call("shared_folder_set", Map.of("server", serverCode,
                "name", fleeting));
            assertThat(madeFleeting.error()).as("step 2e: " + madeFleeting.text()).isFalse();
            Row fleetingRow = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, fleeting),
                "step 2e: the folder");
            String fleetingPath = SharedFolders.hostPathOf(fleetingRow);
            Integer fleetingGroup = fleetingRow.get(SharedFolderModel.GROUP_ID);
            FakeHostVolumes.UNMOUNTED.add(areaRoot);
            McpHttpSession.Answer removedFleeting = admin.call("delete", Map.of("code",
                McpCalls.code(SharedFolderModel.MODEL_ID, fleetingRow.get(SharedFolderModel.ID), operator)));
            assertThat(removedFleeting.error()).as("step 2e: " + removedFleeting.text()).isFalse();
            SharedFolders.settleLedgers();
            assertThat(List.of(FakeHostVolumes.SHARED_GROUPS.get(serverName).get(fleetingPath),
                    releaseRecorded(fleetingPath)))
                .as("step 2e: THE ASSERTION, not given back while its area is not mounted, the record kept")
                .containsExactly(fleetingGroup, true);
            FakeHostVolumes.UNMOUNTED.clear();
            SharedFolders.settleLedgers();
            assertThat(List.of(FakeHostVolumes.SHARED_GROUPS.get(serverName).containsKey(fleetingPath),
                    releaseRecorded(fleetingPath)))
                .as("step 2e: THE ASSERTION, mounted again, given back and forgotten").containsExactly(false, false);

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

            // 3b. A privileged system container is refused a use that only reads, as its root could make the folder
            //     writable again; given it to read and write it is taken. A read-only use written before that rule
            //     mounts nothing on it (never writable instead), and its health names the folder with what to do;
            //     taken away, as it does not run, it goes at once. Its server is an Incus one of its own, whose ledger
            //     hands its own folder its own first number.
            int incusId = HostFixtures.admittedIncusHost(PREFIX + "incus-" + tag);
            cleanUp.push(() -> HostFixtures.remove(incusId));
            HostFixtures.giveVolumeQuota(incusId);
            McpHttpSession.Answer lab = admin.call("shared_folder_set", Map.of("server",
                McpCalls.code(HostModel.MODEL_ID, incusId, operator), "name", "lab-" + tag));
            assertThat(lab.error()).as("step 3b: " + lab.text()).isFalse();
            Row labFolder = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(incusId, "lab-" + tag),
                "step 3b: the lab folder");
            int labId = labFolder.get(SharedFolderModel.ID);
            cleanUp.push(() -> {
                HardDeletes.where(Models.get(SharedFolderUseModel.class), SharedFolderUseModel.FOLDER_ID.eq(labId));
                HardDeletes.byId(Models.get(SharedFolderModel.class), labId);
            });
            assertThat((Object) labFolder.get(SharedFolderModel.GROUP_ID)).as("step 3b: its server's own first number")
                .isEqualTo(PrivilegedHelper.SHARED_GROUP_FIRST);
            String labCode = McpCalls.code(SharedFolderModel.MODEL_ID, labId, operator);
            Row privileged = Models.get(InstanceModel.class).createEmptyRow();
            Map.of(InstanceModel.NAME.getName(), PREFIX + "privileged-" + tag,
                InstanceModel.KIND.getName(), SystemContainerKind.ID.toString(),
                InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(Map.of("image", "debian/12",
                    SystemContainerKind.PRIVILEGED_FLAG.getName(), true)),
                InstanceModel.STATUS.getName(), InstanceModel.STATUS_STOPPED,
                InstanceModel.HOST_ID.getName(), incusId).forEach(privileged::set);
            Models.get(InstanceModel.class).save(privileged);
            int privilegedId = privileged.get(InstanceModel.ID);
            cleanUp.push(() -> {
                HardDeletes.where(Models.get(SharedFolderUseModel.class),
                    SharedFolderUseModel.INSTANCE_ID.eq(privilegedId));
                HardDeletes.byId(Models.get(InstanceModel.class), privilegedId);
            });
            String privilegedCode = McpCalls.code(InstanceModel.MODEL_ID, privilegedId, operator);
            assertRefused(admin.call("shared_folder_app_set", Map.of("app", privilegedCode, "folder", labCode,
                "container_path", "/lab")), "step 3b: read only on a privileged container", "to read and write");
            McpHttpSession.Answer privilegedWrites = admin.call("shared_folder_app_set", Map.of("app", privilegedCode,
                "folder", labCode, "container_path", "/lab", "writes", true));
            assertThat(privilegedWrites.error()).as("step 3b: " + privilegedWrites.text()).isFalse();
            Row privilegedUse = Objects.requireNonNull(Models.get(SharedFolderUseModel.class)
                .findPair(labId, privilegedId), "step 3b: its use");
            int privilegedUseId = privilegedUse.get(SharedFolderUseModel.ID);
            String labPath = SharedFolders.hostPathOf(labFolder);
            assertThat(InstanceVolumes.workloadMounts(privilegedId)).as("step 3b: a writer's use is mounted")
                .containsKey(labPath);
            // As a row written before the rule: its read-only flag set beside the write hooks.
            Models.get(SharedFolderUseModel.class).find().where(SharedFolderUseModel.ID.eq(privilegedUseId))
                .assign(SharedFolderUseModel.WRITES, false).updateAll();
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(privilegedId))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
            assertThat(InstanceVolumes.workloadMounts(privilegedId))
                .as("step 3b: THE ASSERTION, the old read-only use mounts nothing").doesNotContainKey(labPath);
            assertThat(adminGet("/admin/instances/" + privilegedId + "/page/overview").body())
                .as("step 3b: THE ASSERTION, its health names it with what to do")
                .contains("A shared folder is not mounted").contains("lab-" + tag).contains("read and write");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(privilegedId))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED).updateAll();
            assertThat(admin.call("delete", Map.of("code", McpCalls.code(SharedFolderUseModel.MODEL_ID,
                privilegedUseId, operator))).error()).as("step 3b: taken away").isFalse();
            assertThat(Models.get(SharedFolderUseModel.class).findPair(labId, privilegedId))
                .as("step 3b: at once, as it does not run").isNull();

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

            // 5b. The Incus definitions hold the same rows: an unprivileged system container of the writer passes the
            //     folder's group straight through its id map; a converge rewrites the lines it wrote itself from the
            //     uses and keeps every line of an operator's, one inside the shared window too; the reader's disk is
            //     read only and maps nothing; a privileged container and a virtual machine use the server's numbers
            //     and get no line, and a privileged container is refused a disk its use only reads, in words.
            FakeIncusTransport incus = new FakeIncusTransport();
            IncusInstanceRuntime containers = new IncusInstanceRuntime(new IncusClient(incus), Egress.OPEN,
                IncusWorkloadType.CONTAINER, null, null);
            InstanceSpec writerGuest = guest("writer-" + tag, media, SystemContainerKind.UNPRIVILEGED);
            containers.create(writerGuest);
            assertThat(configOf(incus, writerGuest).get("raw.idmap")).as("step 5b: the writer maps its group")
                .isEqualTo("gid " + group + " " + group);
            configOf(incus, writerGuest).put("raw.idmap", "uid 1000 1000\ngid 8999 8999");
            containers.create(writerGuest);
            assertThat(List.of(configOf(incus, writerGuest).get("raw.idmap"),
                    configOf(incus, writerGuest).get("user.hohenheim.shared_groups")))
                .as("step 5b: THE ASSERTION, a converge keeps every line of the operator's and writes its own once")
                .containsExactly("uid 1000 1000\ngid 8999 8999\ngid " + group + " " + group, String.valueOf(group));
            assertThat(diskOf(incus, writerGuest, hostPath)).as("step 5b: the writer's disk")
                .containsEntry("path", "/media/films").doesNotContainKey("readonly");
            InstanceSpec readerGuest = guest("reader-" + tag, reader, SystemContainerKind.UNPRIVILEGED);
            containers.create(readerGuest);
            assertThat(configOf(incus, readerGuest)).as("step 5b: the reader maps nothing")
                .doesNotContainKey("raw.idmap");
            assertThat(diskOf(incus, readerGuest, hostPath)).as("step 5b: the reader's disk is read only")
                .containsEntry("readonly", "true");
            InstanceSpec privilegedWriter = guest("root-writer-" + tag, media, SystemContainerKind.PRIVILEGED);
            containers.create(privilegedWriter);
            assertThat(configOf(incus, privilegedWriter)).as("step 5b: a privileged writer maps nothing")
                .doesNotContainKey("raw.idmap");
            assertThatThrownBy(() -> containers.create(guest("root-reader-" + tag, reader,
                    SystemContainerKind.PRIVILEGED)))
                .as("step 5b: a privileged reader is refused, in words").isInstanceOfSatisfying(Violations.class,
                    refused -> assertThat(refused.all().get(0).message().key())
                        .isEqualTo("incus_read_only_mount_privileged"));
            InstanceSpec machine = guest("machine-" + tag, media, SystemContainerKind.UNPRIVILEGED);
            new IncusInstanceRuntime(new IncusClient(incus), Egress.OPEN, IncusWorkloadType.VIRTUAL_MACHINE, null,
                null).create(machine);
            assertThat(configOf(incus, machine)).as("step 5b: a virtual machine maps nothing")
                .doesNotContainKey("raw.idmap");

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

            // 11. The writer runs, its container made with the folder bound in. A change made now waits for its
            //     restart: its health says so with Restart, and the folder's page says when it arrives.
            ApplicationReleases.converge(media, Map.of());
            int serving = Objects.requireNonNull(ApplicationReleases.ownedServing(media), "step 11: a release")
                .get(InstanceModel.ID);
            cleanUp.push(() -> ApplicationReleases.destroyFor(media));
            String container = FakeDockerDaemon.handleOf(serving);
            assertThat(apps.daemon().bindsOf(container)).as("step 11: the container binds the folder")
                .containsEntry(hostPath, "/media/films");
            assertThat(adminGet("/admin/instances/" + media + "/page/overview").body())
                .as("step 11: nothing waits yet").doesNotContain("waits for a restart");
            Row mediaUse = Objects.requireNonNull(Models.get(SharedFolderUseModel.class).findPair(folderId, media));
            String mediaUseCode = McpCalls.code(SharedFolderUseModel.MODEL_ID, mediaUse.get(SharedFolderUseModel.ID),
                operator);
            McpHttpSession.Answer reading = admin.call("shared_folder_app_set", Map.of("code", mediaUseCode,
                "container_path", "/media/films", "writes", false));
            assertThat(reading.error()).as("step 11: " + reading.text()).isFalse();
            assertThat(adminGet("/admin/instances/" + media + "/page/overview").body())
                .as("step 11: the writer's health asks for the restart").contains("A shared folder waits for a restart")
                .contains(name);
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, folderId,
                HohenheimSlugs.Tab.SUMMARY).toUrl());
            waitForHydration();
            assertThat(page.locator("[data-hh-shared-folder-uses]").textContent()).as("step 11: the folder's page")
                .contains("At its next restart").contains("Restart");

            // 12. Taken away while it runs: the row stays, marked, mounting nothing, the page says it keeps it until
            //     its restart, and it cannot be changed meanwhile; the folder is still used by both.
            McpHttpSession.Answer leaving = admin.call("delete", Map.of("code", mediaUseCode));
            assertThat(leaving.error()).as("step 12: " + leaving.text()).isFalse();
            Row marked = Models.get(SharedFolderUseModel.class).findPair(folderId, media);
            assertThat(marked).as("step 12: the running writer keeps its row").isNotNull();
            assertThat((Object) marked.get(SharedFolderUseModel.TAKEN_AWAY_AT)).as("step 12: marked").isNotNull();
            assertThat(InstanceVolumes.workloadMounts(media)).as("step 12: its next workload mounts it no more")
                .doesNotContainKey(hostPath);
            assertThat(SharedFolders.writerGroupsOf(media)).as("step 12: nor runs in its group").isEmpty();
            assertRefused(admin.call("shared_folder_app_set", Map.of("code", mediaUseCode, "container_path",
                "/media/films", "writes", true)), "step 12: changed while leaving", "until it restarts");
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, folderId,
                HohenheimSlugs.Tab.SUMMARY).toUrl());
            waitForHydration();
            assertThat(page.locator("[data-hh-shared-folder-uses]").textContent()).as("step 12: the folder's page")
                .contains("Taken away: it keeps it until it restarts").contains("Restart");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("3b-taken-away.png"))
                .setFullPage(true));
            assertRefused(admin.call("delete", Map.of("code", folderCode)), "step 12: used",
                "is still used by 2 apps");

            // 13. Its restart makes the container anew without the folder, and the marked row goes with it.
            new InstanceService().restart(media);
            assertThat(apps.daemon().bindsOf(container)).as("step 13: the new container binds it no more")
                .doesNotContainKey(hostPath);
            assertThat(Models.get(SharedFolderUseModel.class).findPair(folderId, media)).as("step 13: the row went")
                .isNull();
            assertThat(adminGet("/admin/instances/" + media + "/page/overview").body())
                .as("step 13: nothing waits any more").doesNotContain("waits for a restart");

            // 14. Taken down: once the reader, which does not run, has it taken away at once, the folder goes, and
            //     its directory with it.
            for (Row use : Models.get(SharedFolderUseModel.class).findOf(folderId)) {
                String useCode = McpCalls.code(SharedFolderUseModel.MODEL_ID, use.get(SharedFolderUseModel.ID),
                    operator);
                McpHttpSession.Answer away = admin.call("delete", Map.of("code", useCode));
                assertThat(away.error()).as("step 14: " + away.text()).isFalse();
            }
            assertThat(Models.get(SharedFolderUseModel.class).findOf(folderId)).as("step 14: no use is left")
                .isEmpty();
            McpHttpSession.Answer deleted = admin.call("delete", Map.of("code", folderCode));
            assertThat(deleted.error()).as("step 14: " + deleted.text()).isFalse();
            assertThat(FakeHostVolumes.SEEN).as("step 14: its group given back once it went")
                .contains("release " + hostPath);
            assertThat(FakeHostVolumes.SHARED_GROUPS.get(serverName)).as("step 14: the other installation's stays")
                .containsExactly(Map.entry(elsewhere, PrivilegedHelper.SHARED_GROUP_FIRST));
            assertThat(Models.get(SharedFolderModel.class).findById(folderId)).as("step 14: the folder went")
                .isNull();
            assertThat(volumes.directoryOf(serverName, hostPath)).as("step 14: and its directory with it")
                .doesNotExist();
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            FakeHostVolumes.uninstall();
            local.restore();
        }
    }

    /** @return a system container's spec of an app, with the folders its workload mounts */
    private static InstanceSpec guest(String name, int appId, ContainerHardening.Profile profile) {
        return InstanceSpec.builder(PREFIX + name, "debian/12", ResourceLimits.none(), profile,
            OwnerLabels.of(InstanceModel.MODEL_ID, appId)).binds(InstanceVolumes.workloadMounts(appId)).build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> configOf(FakeIncusTransport incus, InstanceSpec spec) {
        return (Map<String, Object>) incus.instances.get(spec.handle()).get("config");
    }

    /** @return the disk device that mounts that host path */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> diskOf(FakeIncusTransport incus, InstanceSpec spec, String hostPath) {
        Map<String, Object> devices = (Map<String, Object>) incus.instances.get(spec.handle()).get("devices");
        return devices.values().stream().map(device -> (Map<String, Object>) device)
            .filter(device -> hostPath.equals(device.get("source"))).findFirst()
            .orElseThrow(() -> new AssertionError("no disk of " + hostPath + " on " + spec.handle()));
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

    /** @return whether this installation records a number to give back for the removed folder's path */
    private static boolean releaseRecorded(String hostPath) {
        return Models.get(SharedGroupReleaseModel.class).find().noCache()
            .where(SharedGroupReleaseModel.HOST_PATH.eq(hostPath)).count() > 0;
    }

    private static void assertRefused(McpHttpSession.Answer answer, String step, String words) {
        assertThat(answer.error()).as(step + ": " + answer.text()).isTrue();
        assertThat(answer.text()).as(step + ": refused in words").contains(words);
    }
}
