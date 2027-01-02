package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostAlertLatchModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NfsOpeningModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.model.SharedGroupReleaseModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.model.VpnConnectionModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.MachineName;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.DeleteImpact;
import be.elevenways.hohenheim.server.cms.HostAttention;
import be.elevenways.hohenheim.server.cms.SharedFolderParts;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.files.FilePasswords;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.files.InstanceSftpRealm;
import be.elevenways.hohenheim.server.files.ServedAccounts;
import be.elevenways.hohenheim.server.files.ServedFolders;
import be.elevenways.hohenheim.server.files.ServedNfs;
import be.elevenways.hohenheim.server.files.ServedState;
import be.elevenways.hohenheim.server.host.FolderServing;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerProgramInstall;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.host.pool.DiskPoolUnmountHook;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.host.AccessReach;
import be.elevenways.hohenheim.server.instance.AccessRepairs;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.hohenheim.server.instance.SharedFolders;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.WorkspaceUids;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.security.NftService;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.task.ObserveInstanceDisk;
import be.elevenways.hohenheim.server.vpn.VpnConnections;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.test.instance.FakeIncusTransport;
import be.elevenways.hohenheim.test.instance.FakeRemoteMounts;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpCoverage;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.ApiKeyModel;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.ApiKeyForms;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.GrantMatrixOperations;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.auth.server.SharingOperations;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.CellMapper;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.TestAccessContexts;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A shared folder through the real MCP endpoint and the panel, its server's storage played by the fake host volumes:
 * an operator makes one on a server (its group handed out by the server's ledger), gives it to one app that writes and
 * one that only reads, sees that only those two may mount it (the writer in the folder's group, on Docker and Incus
 * alike, the reader read only), reads it on the server's overview, on its own page and on each app's Folders tab,
 * changes and takes it away from the running writer, which keeps it until its restart, shares it with a person who
 * opens it over SFTP (read, then read and write, then taken away), and takes it down again, every refusal said in words
 * before anything changes.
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

    /** A file password as the keys page shows it once: {@code znit_<prefix>_<secret>}, the prefix its group 1. */
    private static final Pattern TOKEN = Pattern.compile("znit_([a-z0-9_-]{8})_[A-Za-z0-9_-]+");

    @Test
    void anOperatorMakesASharedFolderGivesItToTwoAppsAndTakesItDown() throws Exception {
        StepTimes times = StepTimes.of("SharedFoldersJourneyTest");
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

            times.step("1");
            // 1. Refused in words before anything is written: a name that is all digits (it would read as an app's
            //    folder) and one that is no plain segment.
            assertRefused(admin.call("shared_folder_set", Map.of("server", serverCode, "name", "1234")),
                "step 1: all digits", "is not only digits");
            assertRefused(admin.call("shared_folder_set", Map.of("server", serverCode, "name", "a/b")),
                "step 1: a path", "is not only digits");
            assertThat(FakeHostVolumes.SEEN).as("step 1: nothing reached the server").isEmpty();

            times.step("2");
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
            // Made with no size limit, the folder's filesystem is given none: only a limit really given reaches it.
            assertThat(FakeHostVolumes.SEEN).as("step 2: the server handed out its group, made it and gave it it")
                .contains("group " + hostPath + " " + group, "share " + hostPath + " " + group)
                .doesNotContain("quota " + hostPath + " none");
            assertThat(volumes.directoryOf(serverName, hostPath)).as("step 2: its directory").isDirectory();
            assertThat(InstanceVolumes.instanceOfHostPath(hostPath)).as("step 2: never read as an app's folder")
                .isNull();
            assertRefused(admin.call("shared_folder_set", Map.of("server", serverCode, "name", name.toUpperCase())),
                "step 2: the same name again", "already has a shared folder called");

            times.step("2b");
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

            times.step("2c");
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

            times.step("2d");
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

            times.step("2e");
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
            //     (review of 2026-12-08) Mounted again under a helper older than the release (27, which claims): the
            //     settling asks it once, gives nothing back and keeps the record, said by the helper check alone.
            HostShell.Shells shellsOlder = HostShell.SHELLS.installed();
            HostShell.Shells realOlder = HostShell.SHELLS.require();
            HostShell older = new HostShell() {
                @Override
                public HostShell.Result run(String script, long timeoutSeconds) {
                    return script.contains(PrivilegedHelper.Verb.HELPER_VERSION.token())
                        ? new HostShell.Result(0, (PrivilegedHelper.GROUP_RELEASE_SINCE - 1) + " 1")
                        : realOlder.of(serverRow).run(script, timeoutSeconds);
                }

                @Override
                public boolean elevated() {
                    return false;
                }
            };
            FakeHostVolumes.UNMOUNTED.clear();
            // As its last ask stored it: a server whose check names no helper is a root one, which nothing refuses.
            HostPreflight.storeCheck(Objects.requireNonNull(Models.get(HostModel.class).findById(serverId)),
                PrivilegedHelperCheck.NAME, PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(
                    PrivilegedHelper.GROUP_RELEASE_SINCE - 1), "the installer"));
            try {
                HostShell.SHELLS.install(each -> each != null && Objects.equals(each.get(HostModel.ID), serverId)
                    ? older : realOlder.of(each));
                SharedFolders.settleLedgers();
            } finally {
                HostShell.SHELLS.restoreInstalled(shellsOlder);
                HostPreflight.storeCheck(Objects.requireNonNull(Models.get(HostModel.class).findById(serverId)),
                    PrivilegedHelperCheck.NAME, null);
            }
            assertThat(List.of(FakeHostVolumes.SHARED_GROUPS.get(serverName).get(fleetingPath),
                    releaseRecorded(fleetingPath)))
                .as("step 2e: THE ASSERTION, a helper older than the release gives nothing back, the record kept")
                .containsExactly(fleetingGroup, true);
            FakeHostVolumes.UNMOUNTED.clear();
            SharedFolders.settleLedgers();
            assertThat(List.of(FakeHostVolumes.SHARED_GROUPS.get(serverName).containsKey(fleetingPath),
                    releaseRecorded(fleetingPath)))
                .as("step 2e: THE ASSERTION, mounted again, given back and forgotten").containsExactly(false, false);

            times.step("2f");
            // 2f. (SF2g, SF2h) A folder whose directory its server refuses to remove after its row went: the removal
            //     stays named on the server, in its read, in words naming the kind of failure (never the server's own
            //     text), until a settling removes it, which then gives its number back.
            String stuck = "stuck-" + tag;
            assertThat(admin.call("shared_folder_set", Map.of("server", serverCode, "name", stuck)).error())
                .as("step 2f: made").isFalse();
            Row stuckRow = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, stuck),
                "step 2f: the folder");
            String stuckPath = SharedFolders.hostPathOf(stuckRow);
            Integer stuckGroup = stuckRow.get(SharedFolderModel.GROUP_ID);
            FakeHostVolumes.DESTROY_FAILS.add(stuckPath);
            McpHttpSession.Answer removedStuck = admin.call("delete", Map.of("code",
                McpCalls.code(SharedFolderModel.MODEL_ID, stuckRow.get(SharedFolderModel.ID), operator)));
            assertThat(removedStuck.error()).as("step 2f: " + removedStuck.text()).isFalse();
            Row stuckServer = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
            Row stuckRelease = Models.get(SharedGroupReleaseModel.class).find().noCache()
                .where(SharedGroupReleaseModel.HOST_PATH.eq(stuckPath)).first();
            assertThat(List.of(SharedFolders.leftOn(stuckServer), String.valueOf((Object) Objects.requireNonNull(
                    stuckRelease).get(SharedGroupReleaseModel.LEFT_REASON))))
                .as("step 2f: THE ASSERTION, the server names the folder left by the kind of failure, never the"
                    + " server's own text (its page and read say that kind's words, step 2g)")
                .containsExactly(List.of(new SharedFolders.Left(stuckPath, SharedFolders.LeftReason.NOT_REMOVED)),
                    "NOT_REMOVED");
            SharedFolders.settleLedgers();
            assertThat(List.of(SharedFolders.leftOn(stuckServer).size(), volumes.directoryOf(serverName, stuckPath)
                    .toFile().isDirectory(), FakeHostVolumes.SHARED_GROUPS.get(serverName).get(stuckPath)))
                .as("step 2f: still refused, still named, its directory and number still held")
                .containsExactly(1, true, stuckGroup);
            FakeHostVolumes.DESTROY_FAILS.clear();
            //     (SM1) A read of the server just before, whose helper answers that it has none: the read says so and
            //     stores nothing, so the settling still processes the server. Red before: the read stored "no helper"
            //     and the settling skipped the server, leaving the folder named and its number held.
            HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
            HostShell.Shells realShells = HostShell.SHELLS.require();
            HostShell noHelper = new HostShell() {
                @Override
                public HostShell.Result run(String script, long timeoutSeconds) {
                    return script.contains(PrivilegedHelper.Verb.HELPER_VERSION.token())
                        ? new HostShell.Result(0, "0 1") : realShells.of(stuckServer).run(script, timeoutSeconds);
                }

                @Override
                public boolean elevated() {
                    return false;
                }
            };
            // The shared world's own server keeps no answer of its helper, as no Check again asked it here.
            HostPreflight.storeCheck(Objects.requireNonNull(Models.get(HostModel.class).findById(serverId)),
                PrivilegedHelperCheck.NAME, null);
            String helperRead;
            try {
                HostShell.SHELLS.install(each -> each != null && Objects.equals(each.get(HostModel.ID), serverId)
                    ? noHelper : realShells.of(each));
                helperRead = McpCalls.readLines(HostModel.MODEL_ID, serverId, operator)
                    .get(PrivilegedHelperCheck.READ_LINE);
            } finally {
                HostShell.SHELLS.restoreInstalled(shellsBefore);
            }
            assertThat(List.of(String.valueOf(helperRead).startsWith("It has no privileged helper"),
                    HostPreflight.storedCheckStatus(Objects.requireNonNull(Models.get(HostModel.class)
                        .findById(serverId)), PrivilegedHelperCheck.NAME) == null))
                .as("step 2f: THE ASSERTION, the read says what the helper answered and stores nothing: " + helperRead)
                .containsExactly(true, true);
            SharedFolders.settleLedgers();
            assertThat(List.of(SharedFolders.leftOn(stuckServer).isEmpty(), releaseRecorded(stuckPath),
                    FakeHostVolumes.SHARED_GROUPS.get(serverName).containsKey(stuckPath)))
                .as("step 2f: THE ASSERTION, removed by the settling, its number given back, nothing named")
                .containsExactly(true, false, false);

            times.step("2g");
            // 2g. (SF2h) A folder left that way whose path a folder of the same name made since uses again: no settling
            //     destroys that directory, which now holds the new folder and what the removed one left there; the
            //     note is kept and says the path is in use again. Once the new folder is removed too, its directory
            //     goes and nothing is named.
            String reused = "reused-" + tag;
            assertThat(admin.call("shared_folder_set", Map.of("server", serverCode, "name", reused)).error())
                .as("step 2g: made").isFalse();
            Row reusedRow = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, reused),
                "step 2g: the folder");
            String reusedPath = SharedFolders.hostPathOf(reusedRow);
            Files.writeString(volumes.directoryOf(serverName, reusedPath).resolve("left-behind.txt"), "kept\n");
            FakeHostVolumes.DESTROY_FAILS.add(reusedPath);
            assertThat(admin.call("delete", Map.of("code", McpCalls.code(SharedFolderModel.MODEL_ID,
                reusedRow.get(SharedFolderModel.ID), operator))).error()).as("step 2g: removed").isFalse();
            FakeHostVolumes.DESTROY_FAILS.clear();
            McpHttpSession.Answer remade = admin.call("shared_folder_set", Map.of("server", serverCode, "name",
                reused));
            assertThat(remade.error()).as("step 2g: made again " + remade.text()).isFalse();
            Row remadeRow = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, reused),
                "step 2g: the new folder");
            SharedFolders.settleLedgers();
            String reusedRead = admin.call("read", Map.of("codes", List.of(serverCode))).text();
            assertThat(List.of(SharedFolders.leftOn(stuckServer), Files.readString(volumes.directoryOf(serverName,
                    reusedPath).resolve("left-behind.txt")), reusedRead.contains(reusedPath
                    + " (a shared folder made since uses this folder again, with what the removed one held)")))
                .as("step 2g: THE ASSERTION, the directory kept with what was left in it, the note kept saying the"
                    + " path is in use again: " + reusedRead)
                .containsExactly(List.of(new SharedFolders.Left(reusedPath, SharedFolders.LeftReason.IN_USE_AGAIN)),
                    "kept\n", true);
            assertThat(admin.call("delete", Map.of("code", McpCalls.code(SharedFolderModel.MODEL_ID,
                remadeRow.get(SharedFolderModel.ID), operator))).error()).as("step 2g: the new one removed").isFalse();
            assertThat(List.of(SharedFolders.leftOn(stuckServer).isEmpty(), releaseRecorded(reusedPath),
                    volumes.directoryOf(serverName, reusedPath).toFile().exists()))
                .as("step 2g: THE ASSERTION, its directory gone with it, nothing named or recorded")
                .containsExactly(true, false, false);

            times.step("2h");
            // 2h. (R2 defect 1) A folder's place is its MACHINE's: the machine's other record (an Incus host's Incus
            //     record beside its own, both on the same areas) is refused a folder of the same name, in words naming
            //     the folder that holds the place, and that folder's files stay whole. A folder whose directory is no
            //     longer there is removed saying so, never claiming it removed anything there; its number goes back.
            Row twin = Models.get(HostModel.class).createEmptyRow();
            twin.set(HostModel.NAME, "twin-" + tag);
            twin.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
            twin.set(HostModel.MODE, HostModel.MODE_LOCAL);
            twin.set(HostModel.INCUS_URL, "unix://");
            twin.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
            Models.get(HostModel.class).save(twin);
            int twinId = twin.get(HostModel.ID);
            cleanUp.push(() -> HardDeletes.byId(Models.get(HostModel.class), twinId));
            assertThat(ServerMachines.sameMachine(twin, serverRow)).as("step 2h: one machine, two records").isTrue();
            Files.writeString(volumes.directoryOf(serverName, hostPath).resolve("film.mkv"), "frames\n");
            McpHttpSession.Answer namesake = admin.call("shared_folder_set", Map.of("server",
                McpCalls.code(HostModel.MODEL_ID, twinId, operator), "name", name));
            assertThat(namesake.error()).as("step 2h: refused " + namesake.text()).isTrue();
            assertThat(namesake.text()).as("step 2h: THE ASSERTION, naming the folder that holds the place")
                .contains(hostPath + " on this machine is already the place of shared folder " + folderCode + " "
                    + name + " of server " + serverName);
            assertThat(List.of(Models.get(SharedFolderModel.class).findNamed(twinId, name) == null,
                    Files.readString(volumes.directoryOf(serverName, hostPath).resolve("film.mkv")),
                    FakeHostVolumes.SHARED_GROUPS.get(serverName).get(hostPath)))
                .as("step 2h: THE ASSERTION, no folder on the other record, the first one's files and number whole")
                .containsExactly(true, "frames\n", group);
            Files.delete(volumes.directoryOf(serverName, hostPath).resolve("film.mkv"));
            String vanished = "vanished-" + tag;
            assertThat(admin.call("shared_folder_set", Map.of("server", serverCode, "name", vanished)).error())
                .as("step 2h: made").isFalse();
            Row vanishedRow = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId,
                vanished), "step 2h: the folder");
            String vanishedPath = SharedFolders.hostPathOf(vanishedRow);
            Files.delete(volumes.directoryOf(serverName, vanishedPath));
            McpHttpSession.Answer removedVanished = admin.call("delete", Map.of("code",
                McpCalls.code(SharedFolderModel.MODEL_ID, vanishedRow.get(SharedFolderModel.ID), operator)));
            assertThat(removedVanished.error()).as("step 2h: " + removedVanished.text()).isFalse();
            assertThat(List.of(removedVanished.text().contains(vanished + ": its folder " + vanishedPath
                    + " was no longer there, so nothing was removed on the server."),
                    FakeHostVolumes.SHARED_GROUPS.get(serverName).containsKey(vanishedPath),
                    releaseRecorded(vanishedPath)))
                .as("step 2h: THE ASSERTION, said gone before, its number given back: " + removedVanished.text())
                .containsExactly(true, false, false);

            times.step("2i");
            // 2i. (Gobelijn 2026-12-16: area_id 7 to 12 refused with no way to learn the options) The area is named
            //     as volume_set names one: an unknown one is refused listing the server's areas; an XFS area by its
            //     name takes the folder, and the folder's read names the area, never its row's number. A preview
            //     carrying request is refused naming the choice it does not apply with, never the code it was given.
            String rusty = "rusty-" + tag;
            int rustyId = HostFixtures.plantArea(serverId, rusty, "/srv/" + rusty, HostFixtures.xfs());
            cleanUp.push(() -> HardDeletes.byId(Models.get(StorageAreaModel.class), rustyId));
            McpHttpSession.Answer nowhere = admin.call("shared_folder_set", Map.of("server", serverCode, "name",
                "music-" + tag, "area", "nowhere"));
            assertThat(List.of(nowhere.error(), nowhere.text().contains("nowhere names no storage area of "
                    + serverName + "; its areas are "), nowhere.text().contains("/srv/" + rusty)))
                .as("step 2i: THE ASSERTION, an unknown area refused with the server's areas: " + nowhere.text())
                .containsExactly(true, true, true);
            McpHttpSession.Answer music = admin.call("shared_folder_set", Map.of("server", serverCode, "name",
                "music-" + tag, "area", rusty.toUpperCase(Locale.ROOT)));
            assertThat(music.error()).as("step 2i: made on the area named: " + music.text()).isFalse();
            Row musicRow = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId,
                "music-" + tag), "step 2i: the folder");
            int musicId = musicRow.get(SharedFolderModel.ID);
            cleanUp.push(() -> HardDeletes.byId(Models.get(SharedFolderModel.class), musicId));
            String musicRead = admin.call("read", Map.of("codes", List.of(McpCalls.code(SharedFolderModel.MODEL_ID,
                musicId, operator)))).text();
            assertThat(List.of(String.valueOf((Object) musicRow.get(SharedFolderModel.AREA_ID)),
                    SharedFolders.hostPathOf(musicRow), musicRead.contains(operator.text(Objects.requireNonNull(
                        StorageAreas.byId(serverRow, rustyId)).words())),
                    Pattern.compile("(?m)^\\s*area\\b").matcher(musicRead).find()))
                .as("step 2i: THE ASSERTION, on the XFS area by name, its read naming it, no number: " + musicRead)
                .containsExactly(String.valueOf(rustyId), "/srv/" + rusty + "/shared/music-" + tag, true, false);
            assertThat(admin.call("delete", Map.of("code", McpCalls.code(SharedFolderModel.MODEL_ID, musicId,
                operator))).error()).as("step 2i: removed").isFalse();
            Map<?, ?> folderArguments = (Map<?, ?>) McpCoverage.offered(server, operator).stream()
                .filter(tool -> tool.name().equals("shared_folder_set")).findFirst().orElseThrow()
                .inputSchema(operator).get("properties");
            assertThat(List.of(admin.call("shared_folder_set", Map.of("code", folderCode, "repair_access", "preview",
                    "request", UUID.randomUUID().toString())).text(),
                    String.valueOf(((Map<?, ?>) folderArguments.get("request")).get("description"))))
                .as("step 2i: THE ASSERTION, request said by the choice it does not apply with")
                .satisfiesExactly(
                    refused -> assertThat(refused).contains("request does not apply with repair_access=preview."),
                    described -> assertThat(described).endsWith("Not with repair_access=preview."));

            times.step("3");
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

            times.step("3a");
            // 3a. A read of the folder says what its page says: its server by code and name (never a raw id), where it
            //     lies, and each app using it by its code, where it is inside it and whether it writes; (G1) of the
            //     writer, which does not run yet, that who its program runs as is read while it runs.
            String folderRead = admin.call("read", Map.of("codes", List.of(folderCode))).text();
            assertThat(folderRead).as("step 3a: the folder's read\n" + folderRead)
                .contains("server: " + serverCode + " " + serverName).contains(hostPath)
                .contains(mediaCode + " at /media/films").contains(readerCode + " at /films")
                .contains(mediaCode + " does not run now: who its program runs as is read while it runs.")
                .doesNotContain(readerCode + " does not run now")
                .doesNotContain("server_id").doesNotContain("area_id");

            times.step("3b");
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
            // The whole read of folders (its fields' records named by code, then its own lines) costs the same
            // statements for one folder as for two on two servers with their apps, as the read tool runs it; both read
            // once first, so no first read's own lookups count in the measure.
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(SharedFolderModel.class)
                .getResolvedDatasource());
            admin.call("read", Map.of("codes", List.of(folderCode, labCode)));
            probe.requireFlat(() -> admin.call("read", Map.of("codes", List.of(folderCode))),
                () -> admin.call("read", Map.of("codes", List.of(folderCode, labCode))),
                "step 3b: THE ASSERTION, a read of folders costs no statement per folder");
            assertThat(SharedFolderParts.readLines(List.of(String.valueOf(labId)), operator).get(String.valueOf(labId)))
                .as("step 3b: the lab folder's read names its writer").anySatisfy(line -> assertThat(line.value())
                    .startsWith(privilegedCode + " at /lab"));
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

            times.step("3b2");
            // 3b2. A folder an app owns, as an operator meets it: its read names its owner; it is given to no other
            //      app, the operator's own write included; one rule of where a folder is mounted refuses a directory
            //      of the guest's own system and a folder at or inside another's path; the operator removes it.
            McpHttpSession.Answer ownedMade = admin.call("shared_folder_set", Map.of("server",
                McpCalls.code(HostModel.MODEL_ID, incusId, operator), "name", "owned-" + tag));
            assertThat(ownedMade.error()).as("step 3b2: " + ownedMade.text()).isFalse();
            int ownedId = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(incusId, "owned-" + tag))
                .get(SharedFolderModel.ID);
            cleanUp.push(() -> forgetRow(ownedId));
            // As the sandbox side leaves it (SandboxFolders, its own purpose): owned by the media app.
            Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ID.eq(ownedId))
                .assign(SharedFolderModel.OWNER_APP_ID, media).updateAll();
            String ownedCode = McpCalls.code(SharedFolderModel.MODEL_ID, ownedId, operator);
            assertThat(admin.call("read", Map.of("codes", List.of(ownedCode))).text())
                .as("step 3b2: its read names its owner").contains(mediaCode);
            assertRefused(admin.call("shared_folder_app_set", Map.of("app", privilegedCode, "folder", ownedCode,
                "container_path", "/owned", "writes", true)), "step 3b2: given to another app",
                "only that app's computers use it");
            assertRefused(admin.call("shared_folder_app_set", Map.of("app", privilegedCode, "folder", labCode,
                "container_path", "/etc", "writes", true)), "step 3b2: a directory of its system",
                "is part of the system");
            assertThat(admin.call("shared_folder_app_set", Map.of("app", privilegedCode, "folder", labCode,
                "container_path", "/srv/lab", "writes", true)).error()).as("step 3b2: given at /srv/lab").isFalse();
            McpHttpSession.Answer lab2 = admin.call("shared_folder_set", Map.of("server",
                McpCalls.code(HostModel.MODEL_ID, incusId, operator), "name", "lab2-" + tag));
            assertThat(lab2.error()).as("step 3b2: " + lab2.text()).isFalse();
            int lab2Id = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(incusId, "lab2-" + tag))
                .get(SharedFolderModel.ID);
            cleanUp.push(() -> forgetRow(lab2Id));
            assertRefused(admin.call("shared_folder_app_set", Map.of("app", privilegedCode, "folder",
                McpCalls.code(SharedFolderModel.MODEL_ID, lab2Id, operator), "container_path", "/srv/lab/inner",
                "writes", true)), "step 3b2: inside another folder's path", "another folder of the app is mounted");
            HardDeletes.where(Models.get(SharedFolderUseModel.class), SharedFolderUseModel.INSTANCE_ID.eq(privilegedId));
            assertThat(admin.call("delete", Map.of("code", ownedCode)).error()).as("step 3b2: the operator removes it")
                .isFalse();
            assertThat(Models.get(SharedFolderModel.class).findById(ownedId)).as("step 3b2: gone").isNull();

            times.step("3b3");
            // 3b3. A path is judged when it is written: a use stored at a directory of the guest's system and a pair
            //      stored one inside the other (rows written before that rule) save again with their paths unchanged,
            //      converge into the guest's disks, start and list as before; only a change of such a path is judged.
            String lab2Code = McpCalls.code(SharedFolderModel.MODEL_ID, lab2Id, operator);
            String lab2Path = SharedFolders.hostPathOf(Objects.requireNonNull(Models.get(SharedFolderModel.class)
                .findById(lab2Id)));
            Map<String, String> oldPaths = new LinkedHashMap<>(Map.of(labCode, "/home", lab2Code, "/home/inner"));
            Map<String, String> useCodes = new LinkedHashMap<>();
            for (Map.Entry<String, String> old : oldPaths.entrySet()) {
                McpHttpSession.Answer given3 = admin.call("shared_folder_app_set", Map.of("app", privilegedCode,
                    "folder", old.getKey(), "container_path", "/srv/given-" + useCodes.size(), "writes", true));
                assertThat(given3.error()).as("step 3b3: " + given3.text()).isFalse();
                int folder3 = old.getKey().equals(labCode) ? labId : lab2Id;
                int useId = Objects.requireNonNull(Models.get(SharedFolderUseModel.class).findPair(folder3,
                    privilegedId)).get(SharedFolderUseModel.ID);
                // As a row written before the rule: its path set beside the write hooks.
                Models.get(SharedFolderUseModel.class).find().where(SharedFolderUseModel.ID.eq(useId))
                    .assign(SharedFolderUseModel.CONTAINER_PATH, old.getValue()).updateAll();
                useCodes.put(old.getKey(), McpCalls.code(SharedFolderUseModel.MODEL_ID, useId, operator));
            }
            for (Map.Entry<String, String> old : oldPaths.entrySet()) {
                McpHttpSession.Answer saved = admin.call("shared_folder_app_set", Map.of("code",
                    useCodes.get(old.getKey()), "container_path", old.getValue(), "writes", true));
                assertThat(saved.error()).as("step 3b3: THE ASSERTION, %s saves at its old path: %s", old.getValue(),
                    saved.text()).isFalse();
            }
            FakeIncusTransport oldIncus = new FakeIncusTransport();
            IncusInstanceRuntime oldRuntime = new IncusInstanceRuntime(new IncusClient(oldIncus), Egress.OPEN,
                IncusWorkloadType.CONTAINER, null, null);
            InstanceSpec oldGuest = guest("old-paths-" + tag, privilegedId, SystemContainerKind.PRIVILEGED);
            oldRuntime.create(oldGuest);
            oldRuntime.start(oldGuest.handle());
            assertThat(List.of(diskOf(oldIncus, oldGuest, labPath).get("path"),
                    diskOf(oldIncus, oldGuest, lab2Path).get("path"), oldIncus.stateChanges.getLast().split(" ")[0]))
                .as("step 3b3: THE ASSERTION, both converge at their old paths and the guest starts")
                .isEqualTo(List.of("/home", "/home/inner", "start"));
            Map<String, List<RecordReadLines.Line>> oldListed = SharedFolderParts.readLines(List.of(
                String.valueOf(labId), String.valueOf(lab2Id)), operator);
            assertThat(List.of(oldListed.get(String.valueOf(labId)).stream().anyMatch(line -> line.value()
                    .startsWith(privilegedCode + " at /home")), oldListed.get(String.valueOf(lab2Id)).stream()
                    .anyMatch(line -> line.value().startsWith(privilegedCode + " at /home/inner"))))
                .as("step 3b3: both list at their old paths").isEqualTo(List.of(true, true));
            assertRefused(admin.call("shared_folder_app_set", Map.of("code", useCodes.get(labCode), "container_path",
                "/etc", "writes", true)), "step 3b3: a changed path is judged", "is part of the system");
            assertRefused(admin.call("shared_folder_app_set", Map.of("code", useCodes.get(lab2Code),
                "container_path", "/home/other", "writes", true)), "step 3b3: and so is its nesting",
                "another folder of the app is mounted");
            HardDeletes.where(Models.get(SharedFolderUseModel.class), SharedFolderUseModel.INSTANCE_ID.eq(privilegedId));

            times.step("3c");
            // 3c. The folders' list reads where each lives and how many apps use it in the same statements for one
            //     folder as for two on two servers: its page's cells read the folders' servers' areas and uses once.
            PanelResource<Row> foldersList = SharedFolderParts.admin();
            TableSpec<Row> listed = Objects.requireNonNull(foldersList.list(), "step 3c: the folders' list").table();
            Row filmsRow = Objects.requireNonNull(Models.get(SharedFolderModel.class).findById(folderId));
            Row labRow = Objects.requireNonNull(Models.get(SharedFolderModel.class).findById(labId));
            Function<List<Row>, List<Object>> listCells = rows -> {
                CellMapper<Row> cells = Objects.requireNonNull(foldersList.reads().readPage(rows, operator));
                List<Object> read = new ArrayList<>();
                for (Row each : rows) {
                    for (ColumnSpec column : listed.columns()) read.add(cells.cell(each, column));
                }
                return read;
            };
            listCells.apply(List.of(filmsRow, labRow));
            probe.requireFlat(() -> listCells.apply(List.of(filmsRow)),
                () -> listCells.apply(List.of(filmsRow, labRow)),
                "step 3c: THE ASSERTION, the list's cells cost no statement per folder or server");
            List<Object> labCells = listCells.apply(List.of(labRow));
            assertThat(labCells.stream().filter(Microcopy.class::isInstance)
                    .map(cell -> operator.text((Microcopy) cell)).toList())
                .as("step 3c: the lab folder's row says the area of its own server it lives on")
                .contains(operator.text(SharedFolders.areaOf(labRow, Objects.requireNonNull(
                    Models.get(HostModel.class).findById(incusId))).words()));
            assertThat(labCells).as("step 3c: and that no app uses it now").contains(0L);

            times.step("3d");
            // 3d. A folder whose server has no storage area (a server kept without one, as Merlina's install of
            //     2026-12-03 did): its list cell, its read and its page say so in one line of the same words, its page
            //     answers, and its room is said unmeasured rather than "it may fill" nothing. The first area is planted
            //     again after, as a created server gets it (HostModel.plantFirstArea).
            HardDeletes.where(Models.get(StorageAreaModel.class), StorageAreaModel.HOST_ID.eq(incusId));
            String noArea = operator.text(HohenheimMicrocopy.SHARED_FOLDER.of("sf_lives_on_no_area"));
            assertThat(listCells.apply(List.of(labRow)).stream().filter(Microcopy.class::isInstance)
                    .map(cell -> operator.text((Microcopy) cell)).toList())
                .as("step 3d: THE ASSERTION, the list cell says it has no area").contains(noArea);
            assertThat(SharedFolderParts.readLines(List.of(String.valueOf(labId)), operator).get(String.valueOf(labId)))
                .as("step 3d: its read says the same in one line")
                .filteredOn(line -> line.value().equals(noArea)).hasSize(1);
            HttpResponse<String> noAreaPage = adminGet("/admin/shared-folders/" + labId + "/page/summary");
            assertThat(List.of(noAreaPage.statusCode(), noAreaPage.body().contains(noArea),
                    noAreaPage.body().contains("No limit: it may fill")))
                .as("step 3d: THE ASSERTION, its page answers in the same words, no area's room offered")
                .containsExactly(200, true, false);
            Row replanted = Models.get(StorageAreaModel.class).createEmptyRow();
            replanted.set(StorageAreaModel.HOST_ID, incusId);
            replanted.set(StorageAreaModel.PLANTING_KEY, StorageAreaModel.FIRST);
            replanted.set(StorageAreaModel.KIND, VolumeBackend.UNCHECKED.token());
            replanted.set(StorageAreaModel.VOLUME_ROOT, true);
            Models.get(StorageAreaModel.class).save(replanted);

            times.step("4");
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

            times.step("5");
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

            times.step("5b");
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

            times.step("6");
            // 6. The folder is bound to its server: moving either app is refused in words naming it.
            Microcopy bound = InstanceMigrations.machineBoundRefusal(Objects.requireNonNull(
                Models.get(InstanceModel.class).findById(media)));
            assertThat(bound).as("step 6: a move of the writer is refused").isNotNull();
            assertThat(bound.key()).as("step 6: by the shared folders' own words")
                .isEqualTo("migrate_shared_folder_use");

            times.step("7");
            // 7. Board screen 1: the server's overview lists the folder with where it lives and its two apps, and
            //    Make a shared folder beside them.
            page.setViewportSize(1500, 900);
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, serverId, RecordOverview.SLUG)
                .toUrl());
            waitForHydration();
            String row = "[data-hh-server-shared-folder='" + folderId + "']";
            assertThat(page.locator("[data-hh-server-shared-folders] > pl-section-header h2").textContent())
                .as("step 7: the overview's Shared folders, a heading row as the board draws it")
                .contains("Shared folders");
            assertThat(page.locator("[data-hh-server-shared-folders] pl-card-title").count())
                .as("step 7: on no card of its own").isZero();
            assertThat(page.locator(row).textContent()).as("step 7: the folder's row").contains(name)
                .contains("2 apps");
            assertContainsText("[data-hh-shared-folder-make]", "Make a shared folder", "step 7: Make beside it");
            page.locator("[data-hh-server-shared-folders]").screenshot(new com.microsoft.playwright.Locator
                .ScreenshotOptions().setPath(SHOTS.resolve("1-server.png")));

            times.step("8");
            // 8. Board screen 2: the make form under the server.
            navigateToApp(CmsRoutes.createUnder(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, serverId)
                .toUrl());
            waitForHydration();
            assertThat(page.locator("main").textContent()).as("step 8: the make form")
                .contains("Make a shared folder").contains("Where it lives").contains("Size limit");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("2-make-form.png")).setFullPage(true));

            times.step("9");
            // 9. Board screen 3 (FO183 v5 screen 2): the folder's page, "Shared folder on <server>", its facts side by
            //    side, "Used by" with its lead on the heading's line, its apps with where it is inside each, whether
            //    each may write and each one's Take away (worded, no glyph), how it is opened label beside value, and
            //    the quiet facts of its files under no heading: the group of its writers.
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, folderId,
                HohenheimSlugs.Tab.SUMMARY).toUrl());
            waitForHydration();
            assertContainsText("[data-cms-record-lead]", "Shared folder on " + serverName, "step 9: the page's lead");
            assertThat(page.locator("[data-hh-shared-folder-uses]").textContent()).as("step 9: Used by")
                .contains("An app gets this folder on its own Folders tab.").contains("/media/films")
                .contains("Read and write").contains("/films").contains("Take away");
            assertThat(page.locator("[data-hh-shared-folder-facts]").evaluate("facts => { const tops = [...facts"
                    + ".querySelectorAll(':scope > pl-property > .label')].map(label =>"
                    + " Math.round(label.getBoundingClientRect().top));"
                    + " return tops.length + ' ' + new Set(tops).size; }"))
                .as("step 9: THE ASSERTION, its three facts side by side, their labels on one line").isEqualTo("3 1");
            assertThat((Boolean) page.locator("[data-hh-shared-folder-uses] pl-section-header").evaluate("head => {"
                    + " const h = head.querySelector('h2').getBoundingClientRect();"
                    + " const lead = head.querySelector('pl-section-header-lead').getBoundingClientRect();"
                    + " return lead.left > h.right && lead.top < h.bottom; }"))
                .as("step 9: THE ASSERTION, Used by's lead on its heading's line").isTrue();
            assertThat(page.locator("[data-hh-shared-folder-uses] pl-table-head")
                .evaluateAll("heads => heads.map(head => head.getAttribute('column-width'))"))
                .as("step 9: the board's columns").isEqualTo(List.of("lg", "fill", "lg", "fit"));
            assertThat(page.locator("[data-hh-shared-folder-uses] pl-table-body pl-icon").count())
                .as("step 9: Take away worded, no glyph").isZero();
            assertThat((Boolean) page.locator("[data-hh-shared-folder-ways]").evaluate("ways => { const rows = [...ways"
                    + ".querySelectorAll(':scope > pl-property:not([hidden])')]; return rows.length > 0"
                    + " && rows.every(way => {"
                    + " const label = way.querySelector(':scope > .label').getBoundingClientRect();"
                    + " const value = way.querySelector(':scope > .value').getBoundingClientRect();"
                    + " return label.right < value.left && label.top < value.bottom; }); }"))
                .as("step 9: THE ASSERTION, each way its label beside its value, as the board's rows").isTrue();
            assertThat(page.locator("[data-hh-shared-folder-group]").textContent().strip()).as("step 9: its group")
                .isEqualTo("Group of its writers" + group + ". A program that writes here runs in this group."
                    + " Hohenheim sets that for apps; inside a virtual machine or a whole Linux system you set it"
                    + " yourself.");
            assertThat(page.locator("main h2").allTextContents().stream().map(String::strip).toList())
                .as("step 9: no heading over its files").doesNotContain("Its files");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("3-folder-page.png"))
                .setFullPage(true));
            // 9b. A row written past the folder's make (a hand-seeded dev row) holds no group: never repaired either,
            //     its page says nothing of its files, never "group null".
            Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ID.eq(folderId))
                .assign(SharedFolderModel.GROUP_ID, null).updateAll();
            try {
                page.reload();
                waitForHydration();
                assertThat(List.of(page.locator("[data-hh-shared-folder-files]").count(),
                        page.locator("[data-hh-shared-folder-group]").count(),
                        page.locator("main").textContent().contains("group null")))
                    .as("step 9b: nothing of its files said, without a group line").containsExactly(0, 0, false);
            } finally {
                Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ID.eq(folderId))
                    .assign(SharedFolderModel.GROUP_ID, group).updateAll();
            }

            times.step("10");
            // 10. Board screen 4: the writer's Folders tab lists its own folders, then its shared folders.
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, media,
                HohenheimSlugs.Tab.VOLUMES).toUrl());
            waitForHydration();
            assertThat(page.locator("main").textContent()).as("step 10: the Folders tab")
                .contains("Shared folders").contains(name).contains("/media/films");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("4-app-folders.png"))
                .setFullPage(true));

            times.step("11");
            // 11. The writer, set to run as its own user before its first deploy, runs: its container made with the
            //     folder bound in, as its own user number in the folder's group, and from then on it keeps that user.
            //     A change made now waits for its restart: its health says so with Restart, and the folder's page says
            //     when it arrives.
            McpHttpSession.Answer ownUser = admin.call("app_application_set", Map.of("code", mediaCode,
                "runs_as_own_user", true));
            assertThat(ownUser.error()).as("step 11: " + ownUser.text()).isFalse();
            ApplicationReleases.converge(media, Map.of());
            int serving = Objects.requireNonNull(ApplicationReleases.ownedServing(media), "step 11: a release")
                .get(InstanceModel.ID);
            cleanUp.push(() -> ApplicationReleases.destroyFor(media));
            String container = FakeDockerDaemon.handleOf(serving);
            assertThat(apps.daemon().bindsOf(container)).as("step 11: the container binds the folder")
                .containsEntry(hostPath, "/media/films");
            assertThat(List.of(String.valueOf(apps.daemon().runUserOf(container)), apps.daemon().groupsOf(container)))
                .as("step 11: as its own user, in the folder's group")
                .containsExactly(String.valueOf(WorkspaceUids.forInstance(media)), Set.of(String.valueOf(group)));
            assertRefused(admin.call("app_application_set", Map.of("code", mediaCode, "runs_as_own_user", false)),
                "step 11: who it runs as, once it ran", "whether it runs as its own user is chosen before its first");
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

            times.step("12");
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

            times.step("13");
            // 13. Its restart releases the app anew without the folder (a folder taken away is a change a deploy
            //     releases, ReleaseInputs), beside the release serving. A release refused first leaves the one serving
            //     running with the folder bound, so its marked row stays and the restart is still asked for (red
            //     before 2026-12-17: the refused candidate's create let the row go). The next restart's release serves
            //     without the folder, and once its drain stopped the release that held it, the row goes.
            apps.daemon().answerWithForNextWorkload(500);
            assertThatThrownBy(() -> new InstanceService().restart(media)).as("step 13: its release is refused")
                .isInstanceOf(RuntimeException.class);
            assertThat(List.of(Objects.requireNonNull(ApplicationReleases.ownedServing(media)).get(InstanceModel.ID),
                    apps.daemon().isRunning(container), apps.daemon().bindsOf(container).containsKey(hostPath)))
                .as("step 13: THE ASSERTION, the release serving runs on with the folder bound")
                .containsExactly(serving, true, true);
            assertThat((Object) Objects.requireNonNull(Models.get(SharedFolderUseModel.class)
                    .findPair(folderId, media)).get(SharedFolderUseModel.TAKEN_AWAY_AT))
                .as("step 13: so its row stays, marked").isNotNull();
            assertThat(adminGet("/admin/instances/" + media + "/page/overview").body())
                .as("step 13: its restart is still asked for").contains("A shared folder waits for a restart");
            new InstanceService().restart(media);
            assertThat(ReleaseEngine.awaitDrainsIdle(Duration.ofSeconds(30))).as("step 13: the drain ended").isTrue();
            int released = Objects.requireNonNull(ApplicationReleases.ownedServing(media)).get(InstanceModel.ID);
            assertThat(List.of(released != serving,
                    apps.daemon().bindsOf(FakeDockerDaemon.handleOf(released)).containsKey(hostPath),
                    apps.daemon().isRunning(container)))
                .as("step 13: a new release serves without the folder, and the one that held it stopped")
                .containsExactly(true, false, false);
            assertThat(Models.get(SharedFolderUseModel.class).findPair(folderId, media)).as("step 13: the row went")
                .isNull();
            assertThat(adminGet("/admin/instances/" + media + "/page/overview").body())
                .as("step 13: nothing waits any more").doesNotContain("waits for a restart");

            times.step("13b");
            // 13b. Shared with Roel to read (FO183 screen 4, through share_set as every record is shared): the folder's
            //      read, as Roel reads it, says how he opens it from anywhere in one line, his own sign-in in it, and
            //      who may open it; its delete names him. SFTP runs on this server.
            List<Runnable> restore = new ArrayList<>();
            cleanUp.push(() -> {
                HohenheimSftp.stop();
                restore.forEach(Runnable::run);
            });
            // The server spools under a fresh data path, which the volume root follows unless it is set: it is set to
            // where the folder lives, so the folder stays at its place.
            SftpTestClient.remember(restore, HohenheimSettings.Storage.VOLUME_ROOT);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, VolumeBackends.volumeRoot());
            int port = SftpTestClient.startServer(restore);
            Files.writeString(volumes.directoryOf(serverName, hostPath).resolve("song.flac"), "la la la");
            SharedFolders.Files reached = SharedFolders.filesOf(folderId);
            assertThat(List.of(reached.place(), reached.tree().listDirectory(reached.place(), "/", 10).stream()
                    .map(InstanceFileSupport.Entry::name).toList().toString()))
                .as("step 13b: its files are reached at its place, as SFTP reaches them")
                .containsExactly(hostPath, "[song.flac]");
            String roelEmail = PREFIX + "roel-" + tag + "@example.org";
            UUID roel = ApiSupport.user(roelEmail, "Roel " + tag);
            UUID nobody = ApiSupport.user(PREFIX + "nobody-" + tag + "@example.org");
            UUID keeper = ApiSupport.user(PREFIX + "keeper-" + tag + "@example.org");
            GrantService.createDirectGrant(GrantSubjectType.USER, keeper, "*", true);
            String roelCode = Objects.requireNonNull(RecordCodes.codes(UserModel.MODEL_ID,
                List.of(roel.toString()), operator).get(roel.toString()), "step 13b: Roel's code");
            McpHttpSession.Answer sharedRead = admin.call("share_set", Map.of("record", folderCode, "to", roelCode,
                "access", HohenheimCapabilities.FILES_READ));
            assertThat(sharedRead.error()).as("step 13b: " + sharedRead.text()).isFalse();
            AccessContext roelReads = holder(roel);
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, folderId, roelReads, "May open it"))
                .as("step 13b: who may open it, as Roel reads it")
                .containsExactly("Whoever manages " + serverName + ": Read and write", "Roel " + tag + ": Read");
            String signIn = InstanceSftpRealm.username(roelEmail, folderCode);
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, folderId, roelReads, "From anywhere"))
                .as("step 13b: the address with his own sign-in, and what he signs in with, never a scope token")
                .singleElement().asString().contains(":" + port + " as " + signIn)
                .contains("with a file password or an SSH key of your account").doesNotContain("cap:")
                .doesNotContain("files.");
            // A reader with no address of its own (a service's key) has no sign-in there: the line says whose sign-in
            // it takes, never "as ," (SF2's read on Gobelijn, 2026-12-16).
            assertThat(operator.text(Objects.requireNonNull(HohenheimSftp.folderWaysIn(List.of(String.valueOf(folderId)),
                    AccessContext.detached(TestAccessContexts.service(9_702, "Host assistant")), false)
                    .get(String.valueOf(folderId)))))
                .as("step 13b: whose sign-in a reader with no address takes, never an empty name")
                .contains(":" + port + " as <the address of a person who may open it>." + folderCode)
                .contains("has no sign-in there").doesNotContain(" as ,");
            assertThat(DeleteImpact.folderSharedWith(folderId)).as("step 13b: its delete names him")
                .containsExactly("Roel " + tag);

            times.step("13c");
            // 13c. Roel makes a file password of what he holds, lists and downloads over SFTP; his upload is refused in
            //      the folder's words and lands nothing.
            String roelReading = ApiKeyService.create(roelReads, roel, "laptop",
                InstanceSftpRealm.passwordScopes(roelReads, false), null).plaintext();
            Path folderOnDisk = volumes.directoryOf(serverName, hostPath);
            try (SftpTestClient client = SftpTestClient.start()) {
                try (SftpTestClient.Connection read = client.signIn(port, signIn, roelReading)) {
                    assertThat(SftpTestClient.names(read.sftp(), "/")).as("step 13c: he lists the folder")
                        .contains("song.flac");
                    assertThat(SftpTestClient.readText(read.sftp(), "/song.flac")).as("step 13c: and downloads")
                        .isEqualTo("la la la");
                    SftpException refused = SftpTestClient.refusal(catchThrowable(() -> SftpTestClient.writeBytes(
                        read.sftp(), "/mine.txt", "mine".getBytes(StandardCharsets.UTF_8))));
                    assertThat(refused.getStatus()).as("step 13c: his upload is refused")
                        .isEqualTo(SftpConstants.SSH_FX_PERMISSION_DENIED);
                    assertThat(refused.getMessage()).as("step 13c: in the folder's words")
                        .contains("You are not allowed to reach this shared folder's files");
                    assertThat(folderOnDisk.resolve("mine.txt")).as("step 13c: nothing landed").doesNotExist();
                }

                times.step("13d");
                // 13d. Given read and write, a password of what he now holds uploads: the file lands in the folder's
                //      group with a group-writable mode, as an app's write lands.
                McpHttpSession.Answer sharedWrite = admin.call("share_set", Map.of("record", folderCode, "to",
                    roelCode, "access", HohenheimCapabilities.FILES_WRITE));
                assertThat(sharedWrite.error()).as("step 13d: " + sharedWrite.text()).isFalse();
                String roelWriting = ApiKeyService.create(roelReads, roel, "desktop",
                    InstanceSftpRealm.passwordScopes(roelReads, true), null).plaintext();
                SftpTestClient.Connection open = client.signIn(port, signIn, roelWriting);
                SftpTestClient.writeBytes(open.sftp(), "/mine.txt", "mine".getBytes(StandardCharsets.UTF_8));
                Path landed = folderOnDisk.resolve("mine.txt");
                String landedMode = PosixFilePermissions.toString(Files.getPosixFilePermissions(landed));
                assertThat(List.of(Files.readString(landed), landedMode,
                        String.valueOf(FakeHostVolumes.FOLDER_FILE_GROUPS.get(landed.toString()))))
                    .as("step 13d: his file, rw-rw-r--, in the folder's group").containsExactly("mine", "rw-rw-r--",
                        String.valueOf(group));
                assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, folderId, operator, "May open it"))
                    .as("step 13d: the operator reads Roel's new level").contains("Roel " + tag + ": Read and write");

                times.step("13e");
                // 13e. Taken away: the session he still has open is refused at its next request (every request asks
                //      the realm again), and his next sign-in is refused like a wrong password.
                McpHttpSession.Answer takenAway = admin.call("share_set", Map.of("record", folderCode, "to", roelCode,
                    "remove", true));
                assertThat(takenAway.error()).as("step 13e: " + takenAway.text()).isFalse();
                assertThat(SftpTestClient.refusal(catchThrowable(() -> SftpTestClient.names(open.sftp(), "/")))
                    .getStatus()).as("step 13e: the open session's next request is refused")
                    .isEqualTo(SftpConstants.SSH_FX_PERMISSION_DENIED);
                open.close();
                SftpTestClient.refusedAtSignIn(catchThrowable(() -> client.signIn(port, signIn, roelWriting)),
                    "step 13e: his next sign-in");
                assertThat(DeleteImpact.folderSharedWith(folderId)).as("step 13e: shared with nobody").isEmpty();

                times.step("13f");
                // 13f. An account with no grant cannot sign in to that folder even with a key of every file scope;
                //      whoever manages the server can, with his own file password.
                String nobodysKey = ApiKeyService.create(nobody, "SFTP", InstanceSftpRealm.FILE_SCOPES, null)
                    .plaintext();
                SftpTestClient.refusedAtSignIn(catchThrowable(() -> client.signIn(port, InstanceSftpRealm.username(
                    PREFIX + "nobody-" + tag + "@example.org", folderCode), nobodysKey)), "step 13f: no grant");
                String keepersKey = ApiKeyService.create(holder(keeper), keeper, "SFTP",
                    InstanceSftpRealm.passwordScopes(holder(keeper), true), null).plaintext();
                try (SftpTestClient.Connection managing = client.signIn(port, InstanceSftpRealm.username(
                        PREFIX + "keeper-" + tag + "@example.org", folderCode), keepersKey)) {
                    assertThat(SftpTestClient.names(managing.sftp(), "/")).as("step 13f: whoever manages the server")
                        .contains("song.flac", "mine.txt");
                }

                times.step("13g");
                // 13g. Ruling 3: his file password made to read reads every folder and writes none: it lists and
                //      downloads, its upload is refused, and it carries the read of every file, never FILES_ALL.
                List<String> readScopes = InstanceSftpRealm.passwordScopes(holder(keeper), false);
                assertThat(readScopes).as("step 13g: read alone").contains(HohenheimAccess.FILES_READ_ALL.value())
                    .doesNotContain(HohenheimAccess.FILES_ALL.value());
                String keepersReading = ApiKeyService.create(holder(keeper), keeper, "SFTP read", readScopes, null)
                    .plaintext();
                try (SftpTestClient.Connection keeperReads = client.signIn(port, InstanceSftpRealm.username(
                        PREFIX + "keeper-" + tag + "@example.org", folderCode), keepersReading)) {
                    assertThat(SftpTestClient.readText(keeperReads.sftp(), "/song.flac")).as("step 13g: he reads")
                        .isEqualTo("la la la");
                    assertThat(SftpTestClient.refusal(catchThrowable(() -> SftpTestClient.writeBytes(
                        keeperReads.sftp(), "/his.txt", "his".getBytes(StandardCharsets.UTF_8)))).getStatus())
                        .as("step 13g: his upload is refused").isEqualTo(SftpConstants.SSH_FX_PERMISSION_DENIED);
                }
            }
            Files.delete(folderOnDisk.resolve("song.flac"));
            Files.delete(folderOnDisk.resolve("mine.txt"));

            times.step("13h");
            // 13h. (RA1) Repair access, its walks answered in the helper's own text (what a walk sets is the kernel's
            //      truth: JoinedPoolLiveTest walks real drives). Never run, the folder's read says nothing of it.
            assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                .as("step 13h: never repaired, not said").doesNotContain("Access repaired");
            //      The preview walks in two calls, the second going on where the first stopped, and changes nothing:
            //      its words are the two calls' sums, a top folder of another group named as left alone, an example,
            //      and (R1) by default what anyone may change that it would close to everyone outside the group, its
            //      example said in words, never as rights in digits.
            FakeHostVolumes.SEEN.clear();
            FakeHostVolumes.WALKS.add(walked(0, 100, 5, 2, 4, 1, "@@closed 1", "@@next " + hex("-/audio")));
            FakeHostVolumes.WALKS.add(walked(0, 20, 2, 1, 1, 1, "@@closed 2", "@@foreign " + hex("backups") + " 1000",
                "@@sample 0 " + group + " 644 664 - " + hex("audio/a.flac"),
                "@@sample 0 " + group + " 666 664 - " + hex("audio/open.flac"), "@@done"));
            String previewed = admin.call("shared_folder_set", Map.of("code", folderCode, "repair_access", "preview"))
                .text();
            assertThat(previewed).as("step 13h: THE ASSERTION, the preview's sums and what it leaves")
                .contains("Repair access of " + name + ", looked at: 120 files and folders; it would change 7 (their"
                    + " group: 3, the group's rights: 5, the group's rights on what is made in a folder: 2).")
                .contains("backups keeps its own group 1000: no app of this folder reaches it.")
                .contains("Files and folders anyone may change that it would close to everyone outside their group,"
                    + " who still read them: 3.")
                .contains("Owners stay as they are. Left as they are: files and folders anyone may change (2), links"
                    + " (2), other entries (0) and folders on another filesystem (0).")
                .contains("For example audio/a.flac: group 0 to " + group + ", rights 644 to 664.")
                .contains("For example audio/open.flac: group 0 to " + group + ", and changed only by its owner and"
                    + " its group, no longer by anyone.")
                .doesNotContain("666")
                .contains("Nothing was changed.");
            assertThat(List.of(walks(), String.valueOf((Object) Models.get(SharedFolderModel.class)
                    .findById(folderId).get(SharedFolderModel.ACCESS_REPAIR))))
                .as("step 13h: THE ASSERTION, two preview walks closing by default, the second from the first's end;"
                    + " nothing kept")
                .containsExactly(List.of("walk " + hostPath + " preview-close null null",
                    "walk " + hostPath + " preview-close null " + hex("-/audio")), "null");
            //      A repair of the top folder audio as a run: its second call fails (a drive away) after a part of its
            //      walk, so the run fails in words naming how far it got, and the read says it stopped there.
            FakeHostVolumes.WALKS.add(walked(0, 50, 4, 2, 3, 1, "@@next " + hex("-/audio/m")));
            FakeHostVolumes.WALKS.add(new HostShell.Result(77, walked(0, 10, 1, 1, 0, 0, "@@next " + hex("-/audio/n"))
                .text() + "hohenheim-helper: refused: 'audio/n' could not be read: Input/output error; the walk"
                + " stopped there\n"));
            OperationRun failed = repairRun(admin, folderCode, folderId, "audio", true, "step 13h");
            assertThat(List.of(failed.status(), english(Objects.requireNonNull(failed.outcome()))))
                .as("step 13h: THE ASSERTION, failed in words, how far it got").containsExactly(
                    OperationRunStatus.FAILED, "Repair access of audio in " + name + " stopped, walked: 60 files and"
                        + " folders; changed: 5. Repairing it again goes on from there. What stopped it: hohenheim-helper:"
                        + " refused: 'audio/n' could not be read: Input/output error; the walk stopped there");
            //      Stopped by its caller after one call, it goes on from where the failure left it.
            FakeHostVolumes.WALKS.add(walked(0, 30, 2, 1, 1, 0, "@@next " + hex("-/audio/z")));
            Row repairing = Objects.requireNonNull(Models.get(SharedFolderModel.class).findById(folderId));
            List<Integer> calls = new ArrayList<>();
            assertThatThrownBy(() -> AccessRepairs.repair(repairing, "audio", true, List.of(),
                new AccessRepairs.Progress() {
                    @Override
                    public void walked(AccessRepairs.Tally tally) {
                        calls.add(calls.size());
                    }

                    @Override
                    public boolean stopRequested() {
                        return !calls.isEmpty();
                    }
                }))
                .as("step 13h: THE ASSERTION, stopped as asked after one call, counted from the failed one's")
                .isInstanceOfSatisfying(Violations.class, stopped -> assertThat(english(stopped.all().get(0)
                    .message())).isEqualTo("Repair access of audio in " + name + " stopped as asked, walked: 90 files"
                        + " and folders; changed: 7. Repair it again to go on from there."));
            //      Repaired again, it goes on from there to its end; the read and the page say what it changed and
            //      how many it closed to everyone outside the group.
            FakeHostVolumes.WALKS.add(walked(0, 40, 2, 1, 2, 0, "@@closed 1", "@@done"));
            OperationRun repaired = repairRun(admin, folderCode, folderId, "audio", true, "step 13h");
            assertThat(List.of(repaired.status(), english(Objects.requireNonNull(repaired.outcome()))))
                .as("step 13h: THE ASSERTION, the repair went on to its end").satisfiesExactly(
                    status -> assertThat(status).isEqualTo(OperationRunStatus.SUCCEEDED),
                    outcome -> assertThat(String.valueOf(outcome)).startsWith("It went on where the repair started at ")
                        .contains(" stopped. Access of audio in " + name + " repaired, walked: 130 files and folders;"
                            + " changed: 9 (their group: 5, the group's rights: 6, the group's rights on what is made"
                            + " in a folder: 1). Files and folders anyone could change, now closed to everyone outside"
                            + " their group, who still read them: 1."));
            assertThat(walks().subList(2, walks().size()))
                .as("step 13h: THE ASSERTION, each call goes on where the one before stopped").containsExactly(
                    "walk " + hostPath + " repair-close audio null",
                    "walk " + hostPath + " repair-close audio " + hex("-/audio/m"),
                    "walk " + hostPath + " repair-close audio " + hex("-/audio/n"),
                    "walk " + hostPath + " repair-close audio " + hex("-/audio/z"));
            assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text()).as("step 13h: the read says it")
                .contains("audio in " + name + ": 9 of 130 files and folders changed");
            //      A second repair, asked to leave what anyone may change, finds nothing left to change and starts
            //      from the beginning again: it walks without closing and says nothing closed.
            FakeHostVolumes.WALKS.add(walked(0, 130, 0, 0, 0, 0, "@@done"));
            OperationRun again = repairRun(admin, folderCode, folderId, "audio", false, "step 13h");
            assertThat(List.of(again.status(), walks().getLast()))
                .as("step 13h: THE ASSERTION, a second repair from the beginning, leaving others' write")
                .containsExactly(
                    OperationRunStatus.SUCCEEDED, "walk " + hostPath + " repair audio null");
            assertThat(english(Objects.requireNonNull(again.outcome()))).as("step 13h: it changed nothing")
                .startsWith("Access of audio in " + name + " repaired, walked: 130 files and folders; changed: 0 ")
                .doesNotContain("closed to everyone");
            //      A top folder that is not there walks nothing, is refused in words and keeps the last repair as the
            //      folder's last.
            FakeHostVolumes.WALKS.add(walked(0, 0, 0, 0, 0, 0, "@@absent", "@@done"));
            OperationRun absent = repairRun(admin, folderCode, folderId, "nope", true, "step 13h");
            assertThat(List.of(absent.status(), english(Objects.requireNonNull(absent.outcome())),
                    english(Objects.requireNonNull(AccessRepairs.lastWords(Objects.requireNonNull(
                        Models.get(SharedFolderModel.class).findById(folderId)))))))
                .as("step 13h: THE ASSERTION, an absent top folder refused, the last repair kept").satisfiesExactly(
                    status -> assertThat(status).isEqualTo(OperationRunStatus.FAILED),
                    said -> assertThat(said).isEqualTo(name + " holds no top folder nope; nothing was walked."),
                    last -> assertThat(String.valueOf(last)).endsWith("audio in " + name + ": 0 of 130 files and"
                        + " folders changed"));
            //      Its page offers Repair access and says when it last ran, under what it is about, its moment in the
            //      house form of the pool page (the day in digits, the 24-hour time).
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, folderId,
                HohenheimSlugs.Tab.SUMMARY).toUrl());
            waitForHydration();
            assertThat(page.locator("[data-cms-record-head]").textContent()).as("step 13h: Repair access offered")
                .contains("Repair access");
            assertThat(page.locator("[data-hh-shared-folder-repaired]").textContent().strip())
                .as("step 13h: THE ASSERTION, the last repair said with what it is about, in the house date form")
                .matches("Access repaired\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}, " + Pattern.quote("audio in " + name
                    + ": 0 of 130 files and folders changed"));
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("3c-repaired.png"))
                .setFullPage(true));

            times.step("13i");
            // 13i. (NA1) The folder keeps its own access: what is made in it takes its access (the kernel's truth:
            //      JoinedPoolLiveTest), and each hour it walks as a repair judging only what changed since its last
            //      walk ended. Never walked, the read says it has not needed to yet.
            String inherits = "What is made in it takes its group and the group's rights, whatever its writer's own"
                + " settings.";
            assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                .as("step 13i: THE ASSERTION, a folder made here inherits; nothing put right yet")
                .contains(inherits + " Each hour it puts right what a writer set otherwise or moved in; it has not"
                    + " needed to yet.");
            //      Its first walk judges what changed since the folder was made, in two calls, the second going on
            //      where the first stopped; what both changed is what it last put right.
            Row keeping = Objects.requireNonNull(Models.get(SharedFolderModel.class).findById(folderId));
            long madeAt = ((Instant) Objects.requireNonNull(keeping.get(SharedFolderModel.CREATED_AT)))
                .getEpochSecond();
            FakeHostVolumes.WALKS.add(walked(0, 100, 3, 1, 2, 1, "@@next " + hex("-/audio")));
            FakeHostVolumes.WALKS.add(walked(0, 30, 1, 0, 1, 0, "@@done"));
            AccessRepairs.Kept first = AccessRepairs.keep(keeping);
            assertThat(List.of(walks().subList(walks().size() - 2, walks().size()), first.cursor() + " "
                    + first.right() + " " + (first.rightAt() != null) + " " + first.said()))
                .as("step 13i: THE ASSERTION, two calls from the folder's making on, 4 put right").containsExactly(
                    List.of("walk " + hostPath + " repair null null since " + madeAt,
                        "walk " + hostPath + " repair null " + hex("-/audio") + " since " + madeAt),
                    "null 4 true null");
            assertThat(first.since().getEpochSecond()).as("step 13i: the next walk judges from this one's start on")
                .isGreaterThanOrEqualTo(madeAt);
            assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                .as("step 13i: THE ASSERTION, the read says when it last put something right")
                .contains(inherits + " Each hour it puts right what a writer set otherwise or moved in; it last did"
                    + " at ").contains(", 4 files and folders.");
            //      Its next walk judges from the first one's start; finding nothing, it keeps the last that did.
            FakeHostVolumes.WALKS.add(walked(0, 130, 0, 0, 0, 0, "@@done"));
            AccessRepairs.Kept second = AccessRepairs.keep(Objects.requireNonNull(Models.get(SharedFolderModel.class)
                .findById(folderId)));
            assertThat(List.of(walks().getLast(), second.right() + " " + second.rightAt()))
                .as("step 13i: THE ASSERTION, from the last walk's start, nothing new to put right").containsExactly(
                    "walk " + hostPath + " repair null null since " + first.since().getEpochSecond(),
                    "4 " + first.rightAt());
            //      A helper that refuses (another installation's repair holds the folder) is said on the read; the
            //      next walk judges from the same moment, so nothing changed meanwhile is passed by.
            FakeHostVolumes.WALKS.add(new HostShell.Result(77, "hohenheim-helper: refused: another repair of '"
                + hostPath + "' runs now; nothing was changed\n"));
            AccessRepairs.Kept refused = AccessRepairs.keep(Objects.requireNonNull(Models.get(SharedFolderModel.class)
                .findById(folderId)));
            assertThat(List.of(refused.since(), String.valueOf(refused.said())))
                .as("step 13i: refused, kept where it was").containsExactly(second.since(),
                    "hohenheim-helper: refused: another repair of '" + hostPath + "' runs now; nothing was changed");
            assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                .as("step 13i: THE ASSERTION, the read says it could not")
                .contains("Each hour it puts right what a writer set otherwise or moved in; its last look could not:"
                    + " hohenheim-helper: refused: another repair of '" + hostPath + "' runs now; nothing was"
                    + " changed");
            //      (R1) Until now its last repair left what anyone may change, so its keeping did too. Repaired whole
            //      closing to others (the default), its next keeping closes what turned up open since, and the read
            //      says it does.
            FakeHostVolumes.WALKS.add(walked(0, 130, 1, 0, 0, 0, "@@closed 1", "@@done"));
            OperationRun closing = repairRun(admin, folderCode, folderId, "", true, "step 13i");
            assertThat(List.of(closing.status(), walks().getLast())).as("step 13i: repaired whole, closing")
                .containsExactly(OperationRunStatus.SUCCEEDED, "walk " + hostPath + " repair-close null null");
            FakeHostVolumes.WALKS.add(walked(0, 130, 1, 0, 0, 0, "@@closed 1", "@@done"));
            AccessRepairs.Kept closed = AccessRepairs.keep(Objects.requireNonNull(Models.get(SharedFolderModel.class)
                .findById(folderId)));
            assertThat(List.of(walks().getLast(), closed.right() + " " + closed.said()))
                .as("step 13i: THE ASSERTION, the keeping closes as the last repair did, from the same moment")
                .containsExactly("walk " + hostPath + " repair-close null null since "
                    + refused.since().getEpochSecond(), "1 null");
            assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                .as("step 13i: THE ASSERTION, the read says the keeping closes too")
                .contains(inherits + " Each hour it puts right what a writer set otherwise or moved in; it last did"
                    + " at ").contains(", 1 files and folders. As its last Repair access did, it also closes to"
                    + " everyone outside its group what turns up open to anyone.");
            //      A person switches it off through the folder's own tool; the read and the page say so.
            McpHttpSession.Answer off = admin.call("shared_folder_set", Map.of("code", folderCode, "keeps_access",
                false));
            assertThat(off.error()).as("step 13i: " + off.text()).isFalse();
            assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                .as("step 13i: THE ASSERTION, switched off, said").contains(inherits + " Putting right by itself"
                    + " what a writer sets otherwise is switched off.");
            assertThat(adminGet("/admin/shared-folders/" + folderId + "/page/summary").body())
                .as("step 13i: THE ASSERTION, its page says it where Repair access sits")
                .contains("data-hh-shared-folder-kept").contains("Putting right by itself what a writer sets"
                    + " otherwise is switched off.");
            assertThat(admin.call("shared_folder_set", Map.of("code", folderCode, "keeps_access", true)).error())
                .as("step 13i: switched on again").isFalse();

            times.step("13j");
            // 13j. (G1) Whether each app given it with writes changes all of it through the folder's groups is read
            //      from its RUNNING program on its server (the kernel's /proc, here the server's shell answering as
            //      /proc does; the kernel and a real linuxserver.io image: SharedFolderReachLiveTest). The writer is
            //      given it again and restarted with its group as an extra group of its first process.
            McpHttpSession.Answer givenAgain = admin.call("shared_folder_app_set", Map.of("app", mediaCode, "folder",
                folderCode, "container_path", "/media/films", "writes", true));
            assertThat(givenAgain.error()).as("step 13j: " + givenAgain.text()).isFalse();
            new InstanceService().restart(media);
            String writing = FakeDockerDaemon.handleOf(Objects.requireNonNull(ApplicationReleases.ownedServing(media),
                "step 13j: a release").get(InstanceModel.ID));
            assertThat(apps.daemon().groupsOf(writing)).as("step 13j: its first process runs in the folder's group")
                .isEqualTo(Set.of(String.valueOf(group)));
            long pid = FakeDockerDaemon.pidOf(writing);
            //      As every linuxserver.io image: its first process (s6, root) holds the group, its program runs as its
            //      own user in a group of its own, the extra group dropped.
            String[] proc = {pid + "|s6-svscan|S (sleeping)|0 0 0 0|0 0 0 0|" + group + "\n" + (pid + 1)
                + "|Sonarr|S (sleeping)|8004 8004 8004 8004|8003 8003 8003 8003|1000 8003\n"};
            HostShell.Shells shellsReach = HostShell.SHELLS.installed();
            HostShell.Shells realReach = HostShell.SHELLS.require();
            HostShell procShell = (script, timeoutSeconds) -> script.startsWith("top=" + pid + ";")
                ? new HostShell.Result(0, proc[0].isEmpty() ? "" : pid + " 1 100\n" + (pid + 1) + " 2 101\n")
                : script.startsWith("awk -v p=" + pid + " ") ? new HostShell.Result(0, proc[0])
                : realReach.of(serverRow).run(script, timeoutSeconds);
            HostShell.SHELLS.install(each -> each != null && Objects.equals(each.get(HostModel.ID), serverId)
                ? procShell : realReach.of(each));
            try {
                assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                    .as("step 13j: THE ASSERTION, its program in none of the folder's groups, said by its own numbers")
                    .contains(mediaCode + ": its program runs as Sonarr as user 8004, group 8003, other groups 1000,"
                        + " 8003, in none of the folder's groups (" + group + "); it changes only what it owns and what"
                        + " anyone may.");
                //  Its first walk will name its user, so it holds no closing; an app whose program cannot be read
                //  does. The preview names it; the repair is refused before it walks anything; named in Close despite,
                //  it closes.
                String none = proc[0];
                proc[0] = "";
                FakeHostVolumes.SEEN.clear();
                FakeHostVolumes.WALKS.add(walked(0, 130, 0, 0, 0, 0, "@@done"));
                assertThat(admin.call("shared_folder_set", Map.of("code", folderCode, "repair_access", "preview"))
                        .text())
                    .as("step 13j: THE ASSERTION, the closing preview names the app that would lose write")
                    .contains("A repair closing to everyone else would be refused: these apps would lose write by it,"
                        + " or it is not known whether they would (" + mediaCode + "). Name each in Close despite to"
                        + " close all the same, or repair without closing.")
                    .contains(mediaCode + " does not run now")
                    .contains("Nothing was changed.");
                OperationRun held = repairRun(admin, folderCode, folderId, "", true, null, "step 13j");
                assertThat(List.of(held.status(), english(Objects.requireNonNull(held.outcome())), walks().size()))
                    .as("step 13j: THE ASSERTION, the closing repair refused before any walk").satisfiesExactly(
                        status -> assertThat(status).isEqualTo(OperationRunStatus.FAILED),
                        said -> assertThat(String.valueOf(said)).startsWith("Not closed to everyone else, and nothing"
                            + " was changed: these apps would lose write by it, or it is not known whether they would ("
                            + mediaCode + ").").contains(mediaCode + " does not run now"),
                        walked -> assertThat(walked).isEqualTo(1));
                FakeHostVolumes.WALKS.add(walked(0, 130, 0, 0, 0, 0, "@@done"));
                OperationRun despite = repairRun(admin, folderCode, folderId, "", true,
                    mediaCode.toLowerCase(Locale.ROOT), "step 13j");
                assertThat(List.of(despite.status(), walks().getLast()))
                    .as("step 13j: THE ASSERTION, named in Close despite, it closes")
                    .containsExactly(OperationRunStatus.SUCCEEDED, "walk " + hostPath + " repair-close null null");
                //  Its program read again, in none of the groups: the folder owes it a walk of everything, which its
                //  own keeping does, never closing. It could not (a drive away): the kernel refuses the program, so
                //  Needs attention says who it is, where and what to do, and its one alert goes out.
                proc[0] = none;
                Supplier<AccessRepairs.Kept> keeps = () -> AccessRepairs.keep(Objects.requireNonNull(
                    Models.get(SharedFolderModel.class).findById(folderId)));
                String app = InstanceModel.nameOf(Objects.requireNonNull(Models.get(InstanceModel.class)
                    .findById(media)));
                String every = "@@every " + group;
                AccessReach allowed = new AccessReach(List.of(), null);
                FakeHostVolumes.WALKS.add(new HostShell.Result(77, "hohenheim-helper: refused: a drive is away\n"));
                FakeHostVolumes.REACHES.add(new AccessReach(List.of(new AccessReach.Refused(0, "-", false, "videos")),
                    null));
                assertThat(List.of(String.valueOf(keeps.get().said()), walks().getLast(), refusals(folderId, media)))
                    .as("step 13j: THE ASSERTION, tried whole, refused, said and alerted").containsExactly(
                        "hohenheim-helper: refused: a drive is away",
                        "walk " + hostPath + " repair null null names [8004] leaves []",
                        List.of(app + " cannot write in " + name, "The program of " + app + " runs as user 8004 in"
                            + " group 8003, and may not write everywhere in videos of " + name + ". Hohenheim could not"
                            + " put it right and tries again each hour: hohenheim-helper: refused: a drive is away",
                            "refused"));
                assertThat(FakeHostVolumes.SEEN).as("step 13j: asked as the program's own numbers, never Docker's")
                    .contains("reach " + hostPath + " [Who[uid=8004, gid=8003, groups=[1000, 8003]]]");
                //  Still owed, the next keeping does it, in two calls, and the kernel lets the program write.
                FakeHostVolumes.WALKS.add(walked(0, 100, 90, 0, 0, 0, every, "@@next " + hex("-/audio")));
                FakeHostVolumes.WALKS.add(walked(0, 30, 30, 0, 0, 0, every, "@@done"));
                FakeHostVolumes.REACHES.add(allowed);
                AccessRepairs.Kept whole = keeps.get();
                assertThat(List.of(whole.right(), walks().subList(walks().size() - 2, walks().size()),
                        refusals(folderId, media))).as("step 13j: THE ASSERTION, remembered and done by itself")
                    .containsExactly(120L, List.of("walk " + hostPath + " repair null null names [8004] leaves []",
                        "walk " + hostPath + " repair null " + hex("-/audio") + " names [8004] leaves []"),
                        List.of("writes"));
                assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                    .as("step 13j: the read says it writes by its user").contains("in none of the folder's groups ("
                        + group + "); every file and folder names its user, so it changes all of it.");
                //  A repair of one top folder does not take that away: only what changed is walked after it. Refused
                //  through the pool's join alone, the step is the pool's.
                FakeHostVolumes.WALKS.add(walked(0, 10, 0, 0, 0, 0, every, "@@done"));
                repairRun(admin, folderCode, folderId, "audio", true, null, "step 13j");
                FakeHostVolumes.WALKS.add(walked(0, 130, 0, 0, 0, 0, every, "@@done"));
                FakeHostVolumes.REACHES.add(new AccessReach(List.of(new AccessReach.Refused(0, AccessReach.JOIN, false,
                    "")), null));
                keeps.get();
                assertThat(List.of(walks().getLast(), refusals(folderId, media))).as("step 13j: THE ASSERTION, whole"
                    + " stays whole; the join's step").containsExactly("walk " + hostPath + " repair-close null null"
                        + " since " + whole.since().getEpochSecond() + " names [8004] leaves []",
                    List.of(app + " cannot write in " + name, "The program of " + app + " runs as user 8004 in group"
                        + " 8003, and may not write in " + name + ". The drives let it write, but the pool was joined"
                        + " before it could hand that on: close the pool and open it, or restart the server.",
                        "refused"));
                //  Not read, it starts nothing and is named on; run in the folder's group, its user's name is taken
                //  off everything.
                proc[0] = "";
                FakeHostVolumes.WALKS.add(walked(0, 130, 0, 0, 0, 0, every, "@@done"));
                keeps.get();
                assertThat(walks().getLast()).as("step 13j: THE ASSERTION, not read, nothing owed")
                    .contains(" since ").endsWith(" names [8004] leaves []");
                proc[0] = pid + "|s6-svscan|S (sleeping)|0 0 0 0|0 0 0 0|" + group + "\n" + (pid + 1)
                    + "|Sonarr|S (sleeping)|8004 8004 8004 8004|" + group + " " + group + " " + group + " " + group
                    + "|1000 " + group + "\n";
                FakeHostVolumes.WALKS.add(walked(0, 130, 130, 0, 0, 0, every, "@@done"));
                FakeHostVolumes.REACHES.add(allowed);
                keeps.get();
                assertThat(walks().getLast()).as("step 13j: THE ASSERTION, its user's name taken off")
                    .isEqualTo("walk " + hostPath + " repair null null names [] leaves [8004]");
                assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                    .as("step 13j: THE ASSERTION, in the folder's group, it changes all of it")
                    .contains(mediaCode + ": its program runs as Sonarr as user 8004, group " + group + ", other groups"
                        + " 1000, " + group + ", in every group of the folder (" + group + "); it changes all of it.");
                FakeHostVolumes.WALKS.add(walked(0, 130, 0, 0, 0, 0, "@@done"));
                assertThat(admin.call("shared_folder_set", Map.of("code", folderCode, "repair_access", "preview"))
                        .text()).as("step 13j: nothing holds the closing").doesNotContain("would be refused");
                //  (LE5) An app whose own program starts a helper (Ampcove's java and its ffmpeg): the read names the
                //  app's own program, and the helper only where it stands otherwise, as a process it started.
                String inGroup = "|8004 8004 8004 8004|" + group + " " + group + " " + group + " " + group + "|1000\n";
                proc[0] = pid + "|java|S (sleeping)" + inGroup + (pid + 1) + "|ffmpeg|R (running)" + inGroup;
                assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                    .as("step 13j: THE ASSERTION, its own program, never the helper it started")
                    .contains(mediaCode + ": its program runs as java as user 8004, group " + group + ", other groups"
                        + " 1000, in every group of the folder (" + group + "); it changes all of it.")
                    .doesNotContain("ffmpeg");
                proc[0] = pid + "|java|S (sleeping)" + inGroup + (pid + 1)
                    + "|ffmpeg|R (running)|8005 8005 8005 8005|8005 8005 8005 8005|\n";
                assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                    .as("step 13j: THE ASSERTION, a helper in none of the groups is said, as a process it started")
                    .contains(mediaCode + ": its program runs as java as user 8004, group " + group + ", other groups"
                        + " 1000, and a process it started runs as ffmpeg as user 8005, group 8005, other groups -, in"
                        + " none of the folder's groups (" + group + "); it changes only what it owns and what anyone"
                        + " may.");
                //  (LE6) Ampcove's image starts tini as its own user, which only starts java, which starts ffmpeg: the
                //  init is no program of the app (its command line ends with all of java's), java is.
                String folderGroups = "|" + group + " " + group + " " + group + " " + group + "|1000|";
                proc[0] = pid + "|tini|S (sleeping)|8004 8004 8004 8004" + folderGroups + "1|tini -- java -jar"
                    + " ampcove.jar\n" + (pid + 1) + "|java|S (sleeping)|8004 8004 8004 8004" + folderGroups + pid
                    + "|java -jar ampcove.jar\n" + (pid + 2) + "|ffmpeg|R (running)|8004 8004 8004 8004"
                    + folderGroups + (pid + 1) + "|ffmpeg -i song.flac\n";
                assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                    .as("step 13j: THE ASSERTION, the program its init started, never the init")
                    .contains(mediaCode + ": its program runs as java as user 8004, group " + group + ", other groups"
                        + " 1000, in every group of the folder (" + group + "); it changes all of it.")
                    .doesNotContain("tini");
                //  No process under its first any more (it ended meanwhile): not known, never "reaches".
                proc[0] = "";
                assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                    .as("step 13j: THE ASSERTION, no program read, said as not running")
                    .contains(mediaCode + " does not run now: who its program runs as is read while it runs.");
            } finally {
                HostShell.SHELLS.restoreInstalled(shellsReach);
            }
            //      Taken away again, as before step 14: its restart releases it anew without it, and once the drain
            //      stopped the release that held it, its row goes.
            assertThat(admin.call("delete", Map.of("code", McpCalls.code(SharedFolderUseModel.MODEL_ID,
                Objects.requireNonNull(Models.get(SharedFolderUseModel.class).findPair(folderId, media))
                    .get(SharedFolderUseModel.ID), operator))).error()).as("step 13j: taken away").isFalse();
            new InstanceService().restart(media);
            assertThat(ReleaseEngine.awaitDrainsIdle(Duration.ofSeconds(30))).as("step 13j: the drain ended").isTrue();
            assertThat(Models.get(SharedFolderUseModel.class).findPair(folderId, media)).as("step 13j: gone").isNull();

            times.step("14");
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
            times.print();
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            FakeHostVolumes.uninstall();
            local.restore();
        }
    }

    /**
     * A shared folder on another machine (board FO153 screen 5; Kumulus's NAS, 2026-12-06): made over SMB 3 with an
     * account, its password reaching the server's mount on stdin alone and never an answer, the mount run in the
     * background after the save; one whose machine does not answer is made and its refusal said; a Docker app writes in
     * it through the same mount map and funnel; NFS stores the writer's numbers, so an unprivileged system container may
     * not write there and a privileged one may; Kerberos is never taken over silently, a login user's number gets no
     * ticket without host_user_tickets, and a KDC away keeps a still-valid ticket; the watch looks at every folder at
     * once, a look that did not end in time is unknown and never away, and a folder counts as back only after two
     * looks in a row; while the machine is away the app is not started and its page says so from what the watch
     * stored; forgotten, it is only unmounted.
     */
    @Test
    void aFolderOnAnotherMachineIsWaitedForWhileAwayAndForgottenWithoutTouchingIt() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        FakeHostVolumes.install();
        FakeRemoteMounts.install();
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            AccessContext operator = TenantConduits.operator();
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            int serverId = HostModel.localHostId();
            Row serverRow = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
            String serverName = String.valueOf((Object) serverRow.get(HostModel.NAME));
            String serverCode = McpCalls.code(HostModel.MODEL_ID, serverId, operator);
            int media = app(cleanUp, "nas-media-" + tag);
            int stranger = app(cleanUp, "nas-stranger-" + tag);
            String mediaCode = McpCalls.code(InstanceModel.MODEL_ID, media, operator);
            String name = "alia-" + tag;
            String nas = "paljas-" + tag + ".example";

            // 1. Refused in words before anything reaches the server: SMB without its account and password, a kind
            //    Hohenheim does not know, and a password the helper would refuse (a line break), never cut.
            assertRefused(admin.call("shared_folder_set", Map.of("server", serverCode, "name", name, "remote_kind",
                "smb", "remote_address", nas, "remote_path", "alia")), "step 1: no account", "Give the account");
            assertRefused(admin.call("shared_folder_set", Map.of("server", serverCode, "name", name, "remote_kind",
                "sshfs", "remote_address", nas, "remote_path", "alia")), "step 1: an unknown kind",
                "applies only when remote_kind is one of");
            assertRefused(admin.call("shared_folder_set", Map.of("server", serverCode, "name", name, "remote_kind",
                "smb", "remote_address", nas, "remote_path", "alia", "remote_account", "skerit", "remote_password",
                "two\nlines")), "step 1: a password with a line break", "hold no line break");
            assertThat(FakeRemoteMounts.SEEN).as("step 1: nothing reached the server").isEmpty();

            // 2. Made over SMB 3: mounted on its server in the background once its save committed, by the helper's
            //    arm, in the arm's order, its password on stdin and in no answer; it has no area, size limit or group
            //    of this server; what the mount found is stored on it.
            McpHttpSession.Answer made = admin.call("shared_folder_set", Map.of("server", serverCode, "name", name,
                "remote_kind", "smb", "remote_address", nas, "remote_path", "alia", "remote_account", "skerit",
                "remote_password", "nas-secret-" + tag, "remote_options", "uid=1000,gid=1000"));
            assertThat(made.error()).as("step 2: " + made.text()).isFalse();
            assertThat(made.text()).as("step 2: no password in the answer").doesNotContain("nas-secret-" + tag);
            settle("step 2");
            Row folder = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, name),
                "step 2: the folder");
            int folderId = folder.get(SharedFolderModel.ID);
            cleanUp.push(() -> forgetRow(folderId));
            String folderCode = McpCalls.code(SharedFolderModel.MODEL_ID, folderId, operator);
            String point = PrivilegedHelper.REMOTE_ROOT + "/sf" + folderId;
            assertThat(FakeRemoteMounts.SEEN).as("step 2: THE ASSERTION, mounted by the arm, the account an argument")
                .contains("mount " + serverName + " sf" + folderId + " smb " + nas + " alia 3 uid=1000,gid=1000 skerit");
            assertThat(FakeRemoteMounts.PASSWORDS).as("step 2: its password on stdin alone")
                .containsEntry(serverName + " sf" + folderId, "nas-secret-" + tag);
            assertThat(List.of(SharedFolders.hostPathOf(folder), String.valueOf((Object) folder.get(
                    SharedFolderModel.GROUP_ID)), String.valueOf((Object) folder.get(SharedFolderModel.AREA_ID))))
                .as("step 2: its place is its mount point; no group, no area").containsExactly(point, "null", "null");
            assertThat(RemoteFolders.seen(folder).there()).as("step 2: what the mount found is stored").isTrue();
            assertThat(InstanceVolumes.instanceOfHostPath(point)).as("step 2: never read as an app's folder").isNull();
            assertThat(FakeHostVolumes.SEEN).as("step 2: nothing of the storage areas was asked").isEmpty();
            String remoteRead = admin.call("read", Map.of("codes", List.of(folderCode))).text();
            assertThat(remoteRead).as("step 2: its read says its server, its machine and that it is mounted\n"
                    + remoteRead)
                .contains("server: " + serverCode + " " + serverName).contains(nas + ":alia").contains("Mounted")
                .doesNotContain("server_id").doesNotContain("nas-secret-" + tag);
            // A stored kind this version does not know (written by a later one) is said as unknown, never read as a
            // folder on a storage area.
            Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ID.eq(folderId))
                .assign(SharedFolderModel.REMOTE_KIND, "later-kind").updateAll();
            assertThat(admin.call("read", Map.of("codes", List.of(folderCode))).text())
                .as("step 2: THE ASSERTION, an unknown kind said as such").contains("of a kind this Hohenheim does not"
                    + " know (later-kind)");
            Models.get(SharedFolderModel.class).find().where(SharedFolderModel.ID.eq(folderId))
                .assign(SharedFolderModel.REMOTE_KIND, (String) folder.get(SharedFolderModel.REMOTE_KIND)).updateAll();

            // 3. A folder whose machine does not answer is made, and the refusal of its background mount is stored
            //    and said on its page; then it is forgotten again.
            FakeRemoteMounts.AWAY.add("gone-" + tag + ".example");
            McpHttpSession.Answer gone = admin.call("shared_folder_set", Map.of("server", serverCode, "name",
                "gone-" + tag, "remote_kind", "nfs", "remote_address", "gone-" + tag + ".example", "remote_path",
                "/volume1/x"));
            assertThat(gone.error()).as("step 3: made, " + gone.text()).isFalse();
            settle("step 3");
            Row goneRow = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, "gone-" + tag));
            int goneId = goneRow.get(SharedFolderModel.ID);
            cleanUp.push(() -> forgetRow(goneId));
            assertThat(String.valueOf((Object) goneRow.get(SharedFolderModel.REMOTE_REFUSAL)))
                .as("step 3: THE ASSERTION, its mount's refusal stored").contains("does not answer");
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, goneId,
                HohenheimSlugs.Tab.SUMMARY).toUrl());
            waitForHydration();
            assertThat(page.locator("[data-hh-shared-folder-refused]").textContent())
                .as("step 3: and said on its page").contains("does not answer");
            assertThat(admin.call("delete", Map.of("code", McpCalls.code(SharedFolderModel.MODEL_ID, goneId,
                operator))).error()).as("step 3: forgotten").isFalse();
            settle("step 3");

            // 4. A Docker app writes in it through the same mount map and funnel; it runs in no extra group, and a
            //    stranger's bind of the mount point is refused.
            assertThat(admin.call("shared_folder_app_set", Map.of("app", mediaCode, "folder", folderCode,
                "container_path", "/mnt/alia", "writes", true)).error()).as("step 4: given").isFalse();
            assertThat(InstanceVolumes.workloadMounts(media)).as("step 4: its mounts").containsEntry(point,
                "/mnt/alia");
            assertThat(SharedFolders.writerGroupsOf(media)).as("step 4: no group of this server").isEmpty();
            ContainerHardening.applyTo(body(media, point, "/mnt/alia", false, null), DockerContainerKind.HARDENING);
            assertThatThrownBy(() -> ContainerHardening.applyTo(body(stranger, point, "/mnt/alia", true, null),
                    DockerContainerKind.HARDENING)).as("step 4: a stranger's bind")
                .hasMessageContaining("nor a shared folder");

            // 5. NFS stores what is written under the writer's numbers: on an Incus server, an unprivileged system
            //    container is refused a writing use in words, and a privileged one is given it.
            int incusId = HostFixtures.admittedIncusHost(PREFIX + "nas-incus-" + tag);
            cleanUp.push(() -> HostFixtures.remove(incusId));
            McpHttpSession.Answer nfs = admin.call("shared_folder_set", Map.of("server",
                McpCalls.code(HostModel.MODEL_ID, incusId, operator), "name", "archive-" + tag, "remote_kind", "nfs",
                "remote_address", nas, "remote_path", "/volume1/archive", "remote_version", "4.1"));
            assertThat(nfs.error()).as("step 5: " + nfs.text()).isFalse();
            settle("step 5");
            Row archive = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(incusId,
                "archive-" + tag));
            int archiveId = archive.get(SharedFolderModel.ID);
            cleanUp.push(() -> forgetRow(archiveId));
            assertThat(FakeRemoteMounts.SEEN).as("step 5: by address, no account")
                .contains("mount " + PREFIX + "nas-incus-" + tag + " sf" + archiveId + " nfs " + nas
                    + " /volume1/archive 4.1 -");
            String archiveCode = McpCalls.code(SharedFolderModel.MODEL_ID, archiveId, operator);
            int unprivileged = systemContainer(cleanUp, "nas-unprivileged-" + tag, incusId, false);
            int privileged = systemContainer(cleanUp, "nas-privileged-" + tag, incusId, true);
            assertRefused(admin.call("shared_folder_app_set", Map.of("app", McpCalls.code(InstanceModel.MODEL_ID,
                unprivileged, operator), "folder", archiveCode, "container_path", "/archive", "writes", true)),
                "step 5: an unprivileged writer", "numbers are shifted");
            assertThat(admin.call("shared_folder_app_set", Map.of("app", McpCalls.code(InstanceModel.MODEL_ID,
                unprivileged, operator), "folder", archiveCode, "container_path", "/archive")).error())
                .as("step 5: it may read").isFalse();
            assertThat(admin.call("shared_folder_app_set", Map.of("app", McpCalls.code(InstanceModel.MODEL_ID,
                privileged, operator), "folder", archiveCode, "container_path", "/mnt/alia", "writes", true)).error())
                .as("step 5: THE ASSERTION, the privileged container writes (archdev)").isFalse();
            assertThat(SharedFolders.usesFolderThatMayBeAway(privileged)).as("step 5: its start is left to Hohenheim")
                .isTrue();

            // 5b. NFS with Kerberos (archdev's /mnt/alia, sec=krb5p): refused while the server has no Kerberos; the
            //     server's Kerberos is never taken over silently: settings Hohenheim did not write there are refused
            //     in the helper's words, and taken over only with take_over, which is recorded on the server and
            //     shown on none of its views; then the folder is made as Kumulus's fstab line gives it (its NAS by name
            //     at an address, vers=4.1 and hard among its options; SFCc), with its principal, number and keytab,
            //     whose ticket is fetched before the mount and never answered; an address beside an SMB machine and an
            //     option saying another version than the one given are refused; a second principal for that number is
            //     refused.
            String incusCode = McpCalls.code(HostModel.MODEL_ID, incusId, operator);
            String incusName = PREFIX + "nas-incus-" + tag;
            Map<String, Object> krb = new LinkedHashMap<>(Map.of("server", incusCode, "name", "krb-" + tag,
                "remote_kind", "nfs", "remote_address", nas, "remote_path", "/volume1/alia", "remote_options",
                "sec=krb5p", "remote_principal", "archive@KUMULUS.TEST", "remote_uid", 1000));
            krb.put("remote_keytab", "a2V5dGFiLW9mLWFyY2hpdmU=");
            krb.put("remote_ip", "10.47.0.3");
            krb.put("remote_options", "sec=krb5p,rsize=1048576,wsize=1048576,noatime,hard,vers=4.1");
            assertRefused(admin.call("shared_folder_set", krb), "step 5b: no Kerberos on the server",
                "has no Kerberos settings yet");
            FakeRemoteMounts.FOREIGN_KERBEROS.add(incusName);
            Map<String, Object> kerberosSettings = new LinkedHashMap<>(Map.of("code", incusCode, "realm",
                "KUMULUS.TEST", "domain", "kumulus.test", "kdcs", "kdc1.kumulus.test,kdc2.kumulus.test:88", "keytab",
                "aG9zdC1rZXl0YWI="));
            assertRefused(admin.call("server_kerberos_set", kerberosSettings),
                "step 5b: THE ASSERTION, another's Kerberos is not taken over silently", "is not Hohenheim's");
            assertThat((Object) Objects.requireNonNull(Models.get(HostModel.class).findById(incusId))
                .get(HostModel.KERBEROS_REALM)).as("step 5b: nothing stored").isNull();
            // 5b'. A server lacking the programs its Kerberos runs gets them first, asked once per set through the one
            //      install path a folder's mount takes too: one that cannot be installed refuses the set in the
            //      install's words before the helper is asked to set anything; the next set installs the rest and
            //      says so.
            kerberosSettings.put("take_over", true);
            for (String program : List.of("kinit", "klist", "rpc.gssd")) {
                FakeRemoteMounts.MISSING.add(incusName + " " + program);
            }
            FakeRemoteMounts.FAILING.add("klist");
            String programsLine = "programs " + incusName + " mount.nfs kinit klist nfsidmap rpc.gssd rpcinfo";
            int beforeFailed = FakeRemoteMounts.SEEN.size();
            assertRefused(admin.call("server_kerberos_set", kerberosSettings),
                "step 5b: THE ASSERTION, an install that fails refuses the set in its words",
                "klist could not be installed on " + incusName + " (package krb5-user): E: Unable to locate package");
            assertThat(List.copyOf(FakeRemoteMounts.SEEN.subList(beforeFailed, FakeRemoteMounts.SEEN.size())))
                .as("step 5b: the programs asked once, the helper's Kerberos never").containsExactly(programsLine);
            assertThat((Object) Objects.requireNonNull(Models.get(HostModel.class).findById(incusId))
                .get(HostModel.KERBEROS_REALM)).as("step 5b: nothing stored after a failed install").isNull();
            FakeRemoteMounts.FAILING.clear();
            // (W3b review 5) The helper says what the set did with rpcbind, port 111: here /etc/fstab lists an NFS 3
            // mount, so it stays open; the answer says so and the server's row keeps it beside its Kerberos.
            FakeRemoteMounts.RPCBIND.put(incusName, "kept nfs3-listed /etc/fstab");
            int beforeSet = FakeRemoteMounts.SEEN.size();
            McpHttpSession.Answer kerberos = admin.call("server_kerberos_set", kerberosSettings);
            assertThat(kerberos.error()).as("step 5b: " + kerberos.text()).isFalse();
            assertThat(kerberos.text()).as("step 5b: taken over, in words, no keytab in the answer")
                .contains("took over").doesNotContain("aG9zdC1rZXl0YWI=");
            assertThat(kerberos.text()).as("step 5b: what was installed first is said")
                .contains("klist is installed on " + incusName + " now (package krb5-user)");
            assertThat(List.copyOf(FakeRemoteMounts.SEEN.subList(beforeSet, FakeRemoteMounts.SEEN.size())))
                .as("step 5b: the programs once, then given to the server, taking over")
                .containsExactly(programsLine, "kerberos " + incusName + " KUMULUS.TEST kumulus.test"
                    + " kdc1.kumulus.test,kdc2.kumulus.test:88 take-over");
            assertThat((Object) Objects.requireNonNull(Models.get(HostModel.class).findById(incusId))
                .get(HostModel.KERBEROS_TAKEN_OVER)).as("step 5b: recorded on the server").isEqualTo(true);
            String kerberosRead = admin.call("read", Map.of("codes", List.of(incusCode))).text();
            assertThat(kerberosRead).as("step 5b: its read says its Kerberos, never its keytab\n" + kerberosRead)
                .doesNotContain("aG9zdC1rZXl0YWI=").contains("KDCs: kdc1.kumulus.test,kdc2.kumulus.test:88")
                .contains("Kerberos realm: KUMULUS.TEST").contains("A host keytab is held");
            Row kerberosServer = Objects.requireNonNull(Models.get(HostModel.class).findById(incusId));
            assertThat(List.of(String.valueOf((Object) kerberosServer.get(HostModel.KERBEROS_RPCBIND)),
                    kerberos.text().contains("Hohenheim leaves port 111 (rpcbind) on " + incusName + " as it is: "
                        + "/etc/fstab lists an NFS mount that may use NFS 3, which needs it.")))
                .as("step 5b: THE ASSERTION, the rpcbind outcome stored beside the Kerberos and said in the answer; "
                    + kerberos.text())
                .containsExactly("kept nfs3-listed /etc/fstab", true);
            assertThat(kerberosRead).as("step 5b: and the rpcbind outcome beside its Kerberos lines")
                .contains("rpcbind (port 111): Hohenheim leaves port 111 (rpcbind) on " + incusName + " as it is");
            Map<String, Object> twice = new LinkedHashMap<>(krb);
            twice.put("remote_version", "4.2");
            assertRefused(admin.call("shared_folder_set", twice), "step 5b: vers=4.1 beside version 4.2",
                "says otherwise than 4.2");
            for (List<String> refusedOptions : List.of(List.of("sec=krb5p,noatime,sec=krb5", "sec= is given twice"),
                    List.of("sec=krb5p,vers=", "vers= names nothing"), List.of("sec=krb5p,addr=", "addr= names nothing"))) {
                Map<String, Object> shaped = new LinkedHashMap<>(krb);
                shaped.put("remote_options", refusedOptions.get(0));
                assertRefused(admin.call("shared_folder_set", shaped), "step 5b: " + refusedOptions.get(0),
                    refusedOptions.get(1));
            }
            assertRefused(admin.call("shared_folder_set", Map.of("server", incusCode, "name", "smb-at-" + tag,
                "remote_kind", "smb", "remote_address", nas, "remote_ip", "10.47.0.3", "remote_path", "alia",
                "remote_account", "skerit", "remote_password", "secret-1")),
                "step 5b: an address beside an SMB machine", "applies only when remote_kind is nfs");
            McpHttpSession.Answer madeKrb = admin.call("shared_folder_set", krb);
            assertThat(madeKrb.error()).as("step 5b: " + madeKrb.text()).isFalse();
            assertThat(madeKrb.text()).as("step 5b: no keytab in the answer").doesNotContain("a2V5dGFi");
            settle("step 5b");
            Row krbFolder = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(incusId, "krb-" + tag));
            int krbId = krbFolder.get(SharedFolderModel.ID);
            cleanUp.push(() -> forgetRow(krbId));
            assertThat(List.of(String.valueOf((Object) krbFolder.get(SharedFolderModel.REMOTE_VERSION)),
                String.valueOf((Object) krbFolder.get(SharedFolderModel.REMOTE_OPTIONS)),
                String.valueOf((Object) krbFolder.get(SharedFolderModel.REMOTE_IP))))
                .as("step 5b: THE ASSERTION, the fstab line settled: its version, its options without hard, its address")
                .containsExactly("4.1", "sec=krb5p,rsize=1048576,wsize=1048576,noatime", "10.47.0.3");
            List<String> seen = List.copyOf(FakeRemoteMounts.SEEN);
            String ticketLine = "ticket " + incusName + " sf" + krbId + " 1000 archive@KUMULUS.TEST";
            String mountLine = "mount " + incusName + " sf" + krbId + " nfs " + nas
                + " /volume1/alia 4.1 sec=krb5p,rsize=1048576,wsize=1048576,noatime,addr=10.47.0.3";
            assertThat(seen).as("step 5b: its ticket fetched, then mounted by name at its address")
                .contains(ticketLine, mountLine);
            assertThat(seen.indexOf(ticketLine)).as("step 5b: the ticket first").isLessThan(seen.indexOf(mountLine));
            assertThat(seen.lastIndexOf(programsLine)).as("step 5b: its mount's programs asked first, the same path")
                .isGreaterThan(seen.indexOf(programsLine)).isLessThan(seen.indexOf(ticketLine));
            assertThat(FakeRemoteMounts.KEYTABS).as("step 5b: its keytab on stdin alone")
                .containsEntry(incusName + " 1000 archive@KUMULUS.TEST", "a2V5dGFiLW9mLWFyY2hpdmU=");
            Map<String, Object> second = new LinkedHashMap<>(krb);
            second.put("name", "krb2-" + tag);
            second.put("remote_principal", "other@KUMULUS.TEST");
            assertRefused(admin.call("shared_folder_set", second), "step 5b: a second principal for number 1000",
                "one number has one ticket");

            // 5c. A number the server gives a user who logs in gets no ticket: the folder's background mount is refused
            //     in words naming host_user_tickets; a folder that says host_user_tickets gets its ticket there.
            FakeRemoteMounts.LOGIN_UIDS.add(1001);
            Map<String, Object> login = new LinkedHashMap<>(krb);
            login.putAll(Map.of("name", "krb-login-" + tag, "remote_principal", "login@KUMULUS.TEST", "remote_uid",
                1001));
            assertThat(admin.call("shared_folder_set", login).error()).as("step 5c: made").isFalse();
            settle("step 5c");
            Row loginRow = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(incusId,
                "krb-login-" + tag));
            int loginId = loginRow.get(SharedFolderModel.ID);
            cleanUp.push(() -> forgetRow(loginId));
            assertThat(String.valueOf((Object) loginRow.get(SharedFolderModel.REMOTE_REFUSAL)))
                .as("step 5c: THE ASSERTION, a login user's number is refused").contains("who logs in on this machine")
                .contains("host_user_tickets");
            assertThat(FakeRemoteMounts.mounted(incusName, "sf" + loginId)).as("step 5c: not mounted").isFalse();
            Map<String, Object> owned = new LinkedHashMap<>(login);
            owned.putAll(Map.of("name", "krb-owned-" + tag, "host_user_tickets", true));
            assertThat(admin.call("shared_folder_set", owned).error()).as("step 5c: made, owning it").isFalse();
            settle("step 5c");
            int ownedId = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(incusId,
                "krb-owned-" + tag)).get(SharedFolderModel.ID);
            cleanUp.push(() -> forgetRow(ownedId));
            assertThat(FakeRemoteMounts.SEEN).as("step 5c: its ticket fetched for that user, owned")
                .contains("ticket " + incusName + " sf" + ownedId + " 1001 login@KUMULUS.TEST host-user");
            assertThat(FakeRemoteMounts.mounted(incusName, "sf" + ownedId)).as("step 5c: mounted").isTrue();
            assertThat(admin.call("delete", Map.of("code", McpCalls.code(SharedFolderModel.MODEL_ID, ownedId,
                operator))).error()).as("step 5c: forgotten").isFalse();
            settle("step 5c");

            // 5d. A KDC away while the mount is up and its ticket still valid keeps the folder there; once that ticket
            //     really ended it is away; with a ticket to be had again it counts as back only at the second look.
            //     The watch first unmounts a folder whose last mount was refused, so nothing it left (its mount point,
            //     its name's line in the server's /etc/hosts) outlives that refusal (SFCc review 1).
            FakeRemoteMounts.NO_TICKET.add("archive@KUMULUS.TEST");
            int beforeWatch = FakeRemoteMounts.SEEN.size();
            RemoteFolders.watch();
            assertThat(awaySince(krbId)).as("step 5d: THE ASSERTION, its ticket still valid, it is there").isNull();
            assertThat(List.copyOf(FakeRemoteMounts.SEEN.subList(beforeWatch, FakeRemoteMounts.SEEN.size())))
                .as("step 5d: the refused login folder unmounted before its next mount")
                .contains("unmount " + incusName + " sf" + loginId)
                .doesNotContain("unmount " + incusName + " sf" + krbId);
            assertThat(admin.call("delete", Map.of("code", McpCalls.code(SharedFolderModel.MODEL_ID, loginId,
                operator))).error()).as("step 5d: the login folder forgotten").isFalse();
            settle("step 5d");
            FakeRemoteMounts.VALID_TICKET.remove("archive@KUMULUS.TEST");
            RemoteFolders.watch();
            assertThat(awaySince(krbId)).as("step 5d: its ticket ended with the KDC away: away").isNotNull();
            FakeRemoteMounts.NO_TICKET.clear();
            RemoteFolders.watch();
            assertThat(awaySince(krbId)).as("step 5d: one look there is not back yet").isNotNull();
            RemoteFolders.watch();
            assertThat(awaySince(krbId)).as("step 5d: the second look in a row is").isNull();
            assertRefused(admin.call("server_kerberos_set", Map.of("code", incusCode, "realm", "")),
                "step 5d: the server's Kerberos stays while the folder does", "signs in with Kerberos");
            assertThat(admin.call("delete", Map.of("code", McpCalls.code(SharedFolderModel.MODEL_ID, krbId,
                operator))).error()).as("step 5d: the folder forgotten").isFalse();
            settle("step 5d");
            assertThat(admin.call("server_kerberos_set", Map.of("code", incusCode, "realm", "")).error())
                .as("step 5d: then the server's Kerberos is taken away").isFalse();
            assertThat(FakeRemoteMounts.SEEN).as("step 5d: cleared on the server").contains("kerberos " + incusName
                + " clear");
            assertThat((Object) Objects.requireNonNull(Models.get(HostModel.class).findById(incusId))
                .get(HostModel.KERBEROS_RPCBIND)).as("step 5d: and its rpcbind outcome with it").isNull();

            // 6. The app runs, its container binding the mount point.
            ApplicationReleases.converge(media, Map.of());
            int serving = Objects.requireNonNull(ApplicationReleases.ownedServing(media), "step 6: a release")
                .get(InstanceModel.ID);
            cleanUp.push(() -> ApplicationReleases.destroyFor(media));
            String container = FakeDockerDaemon.handleOf(serving);
            assertThat(apps.daemon().bindsOf(container)).as("step 6: the container binds it")
                .containsEntry(point, "/mnt/alia");

            // 7. The machine goes away and its mount with it (a restart of this server): the app's start reads it
            //    once and is refused in words before anything stops, the folder is marked away and its latch moved,
            //    which alerts once; a second start is refused from what is stored, without asking the server.
            FakeRemoteMounts.AWAY.add(nas);
            FakeRemoteMounts.lose(serverName, "sf" + folderId);
            assertThatThrownBy(() -> new InstanceService().restart(media))
                .as("step 7: THE ASSERTION, no start on an empty mount point")
                .isInstanceOfSatisfying(Violations.class, refused -> assertThat(refused.all().get(0).message().key())
                    .isEqualTo("shared_folder_remote_away"));
            assertThat(apps.daemon().bindsOf(container)).as("step 7: the running container was left as it was")
                .containsEntry(point, "/mnt/alia");
            assertThat(awaySince(folderId)).as("step 7: marked away").isNotNull();
            assertThat(HostAlerts.of(serverRow).judged("shared_folder:" + folderId)).as("step 7: its latch")
                .isEqualTo("away");
            int asked = FakeRemoteMounts.SEEN.size();
            assertThatThrownBy(() -> new InstanceService().restart(media)).as("step 7: from what is stored")
                .hasMessageContaining("no look since found it back");
            String awayRead = admin.call("read", Map.of("codes", List.of(folderCode))).text();
            assertThat(FakeRemoteMounts.SEEN.size()).as("step 7: its read asks the server nothing").isEqualTo(asked);
            assertThat(awayRead).as("step 7: its read says it is away\n" + awayRead)
                .contains(nas + " has not answered since");
            page.setViewportSize(1500, 900);
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, folderId,
                HohenheimSlugs.Tab.SUMMARY).toUrl());
            waitForHydration();
            assertThat(FakeRemoteMounts.SEEN.size()).as("step 7: neither the start nor its page asked the server")
                .isEqualTo(asked);
            assertThat(page.locator("[data-hh-shared-folder-away]").textContent()).as("step 7: its page says so")
                .contains(nas + " has not answered since").contains("reads and writes held until " + nas)
                .doesNotContain("Nothing is lost");
            assertThat(page.locator("[data-hh-shared-folder-lives-on]").textContent()).as("step 7: where it lives")
                .contains("Another machine").contains(nas + ":alia");
            //     Its app's release failed to start meanwhile: the page says the app waits for that machine, read from
            //     the release. Red before: the application's own record was read, which never runs and never fails.
            String folderPage = "/admin/shared-folders/" + folderId + "/page/summary";
            String waitsForMachine = "Waiting to start: " + nas + " does not answer";
            assertThat(adminGet(folderPage).body()).as("step 7: a running app waits for nothing")
                .doesNotContain(waitsForMachine);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(serving))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_ERROR).bypassBehaviours().updateAll();
            assertThat(adminGet(folderPage).body()).as("step 7: THE ASSERTION, its failed app waits for the machine")
                .contains(waitsForMachine);
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(serving))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).bypassBehaviours().updateAll();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("5-remote-away.png"))
                .setFullPage(true));

            // 8. It answers again: the watch mounts it, but it counts as back only once a second look in a row found
            //    it there; then the app starts with it bound, and its page shows what the watch stored and when.
            FakeRemoteMounts.AWAY.remove(nas);
            RemoteFolders.watch();
            assertThat(FakeRemoteMounts.mounted(serverName, "sf" + folderId)).as("step 8: mounted again").isTrue();
            assertThat(awaySince(folderId)).as("step 8: THE ASSERTION, one look is not back yet").isNotNull();
            assertThat(HostAlerts.of(serverRow).judged("shared_folder:" + folderId)).as("step 8: still away")
                .isEqualTo("away");
            RemoteFolders.watch();
            assertThat(awaySince(folderId)).as("step 8: back at the second look").isNull();
            assertThat(HostAlerts.of(serverRow).judged("shared_folder:" + folderId)).as("step 8: its latch")
                .isEqualTo("there");
            new InstanceService().restart(media);
            assertThat(apps.daemon().bindsOf(FakeDockerDaemon.handleOf(serving))).as("step 8: started with it")
                .containsEntry(point, "/mnt/alia");
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, folderId,
                HohenheimSlugs.Tab.SUMMARY).toUrl());
            waitForHydration();
            assertThat(page.locator("main").textContent()).as("step 8: its page: the machine's files and room")
                .contains("Its files are " + nas).contains("number 1026").contains("on " + nas)
                .contains("Last looked at").doesNotContain("has not answered");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("5b-remote-there.png"))
                .setFullPage(true));

            // 8b. A look that does not end in time is not known, never away: nothing is mounted or judged, its page
            //     says it, and an app's start is refused for it without marking the folder away.
            FakeRemoteMounts.UNKNOWN.add(nas);
            int before = FakeRemoteMounts.SEEN.size();
            RemoteFolders.watch();
            assertThat(FakeRemoteMounts.SEEN.subList(before, FakeRemoteMounts.SEEN.size()))
                .as("step 8b: no mount on a look not known").noneMatch(line -> line.startsWith("mount " + serverName
                    + " sf" + folderId + " "));
            assertThat(awaySince(folderId)).as("step 8b: THE ASSERTION, not known is not away").isNull();
            assertThat(HostAlerts.of(serverRow).judged("shared_folder:" + folderId)).as("step 8b: its latch stays")
                .isEqualTo("there");
            assertThatThrownBy(() -> new InstanceService().restart(media)).as("step 8b: a start is refused")
                .hasMessageContaining("whether it is there is not known");
            assertThat(awaySince(folderId)).as("step 8b: without marking it away").isNull();
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, folderId,
                HohenheimSlugs.Tab.SUMMARY).toUrl());
            waitForHydration();
            assertThat(page.locator("[data-hh-shared-folder-seen]").textContent()).as("step 8b: its page says it")
                .contains("did not answer that look in time");
            FakeRemoteMounts.UNKNOWN.clear();

            // 8c. The watch looks at every folder at once: a machine whose look hangs holds no other folder's look.
            //     The slow machine's folder is made before the quick one's, so a watch looking one after another
            //     would hold its look until it is unknown; at once, the quick look lets it go and it is there.
            String slow = "slow-" + tag + ".example";
            String quick = "quick-" + tag + ".example";
            int slowId = remoteFolder(admin, serverCode, serverId, "slow-" + tag, slow, cleanUp);
            int quickId = remoteFolder(admin, serverCode, serverId, "quick-" + tag, quick, cleanUp);
            assertThat(slowId).as("step 8c: the slow folder first").isLessThan(quickId);
            FakeRemoteMounts.STUCK.add(slow);
            FakeRemoteMounts.releaser = quick;
            FakeRemoteMounts.holdStuck();
            RemoteFolders.watch();
            Row slowRow = Objects.requireNonNull(Models.get(SharedFolderModel.class).findById(slowId));
            assertThat(RemoteFolders.seen(slowRow).there()).as("step 8c: THE ASSERTION, looked at alongside").isTrue();
            FakeRemoteMounts.releaser = null;
            FakeRemoteMounts.holdStuck();
            RemoteFolders.watch();
            slowRow = Objects.requireNonNull(Models.get(SharedFolderModel.class).findById(slowId));
            assertThat(RemoteFolders.seen(slowRow).known()).as("step 8c: held past its bound: not known").isFalse();
            assertThat(awaySince(slowId)).as("step 8c: and not away").isNull();
            assertThat(RemoteFolders.seen(Objects.requireNonNull(Models.get(SharedFolderModel.class)
                .findById(quickId))).there()).as("step 8c: the quick one judged meanwhile").isTrue();
            FakeRemoteMounts.STUCK.clear();
            for (int forgotten : List.of(slowId, quickId)) {
                assertThat(admin.call("delete", Map.of("code", McpCalls.code(SharedFolderModel.MODEL_ID, forgotten,
                    operator))).error()).as("step 8c: forgotten").isFalse();
            }
            settle("step 8c");

            // 9. Board screen 5's make form: another machine's kinds as cards, the account asked for SMB alone.
            navigateToApp(CmsRoutes.createUnder(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, serverId)
                .toUrl());
            waitForHydration();
            assertThat(page.locator("main").textContent()).as("step 9: the make form offers another machine")
                .contains("On another machine").contains("It asks a name and a password")
                .contains("It allows this server by its address");
            page.getByText("It asks a name and a password").first().click();
            assertThat(page.getByText("Account there").first().isVisible()).as("step 9: SMB asks its account")
                .isTrue();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("5-remote-make.png"))
                .setFullPage(true));

            // 10. Forgotten: refused while used; once its use is taken away it is only unmounted, in the background,
            //     its latch gone.
            assertRefused(admin.call("delete", Map.of("code", folderCode)), "step 10: used", "is still used by");
            for (Row use : Models.get(SharedFolderUseModel.class).findOf(folderId)) {
                Models.get(SharedFolderUseModel.class).delete(use);
            }
            McpHttpSession.Answer forgotten = admin.call("delete", Map.of("code", folderCode));
            assertThat(forgotten.error()).as("step 10: " + forgotten.text()).isFalse();
            settle("step 10");
            assertThat(FakeRemoteMounts.SEEN).as("step 10: THE ASSERTION, unmounted, nothing deleted there")
                .contains("unmount " + serverName + " sf" + folderId);
            assertThat(FakeRemoteMounts.mounted(serverName, "sf" + folderId)).as("step 10: not mounted").isFalse();
            assertThat(HostAlerts.of(serverRow).judged("shared_folder:" + folderId)).as("step 10: no latch")
                .isNull();
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(10));
            FakeRemoteMounts.uninstall();
            FakeHostVolumes.uninstall();
            local.restore();
        }
    }

    /**
     * A server serving its shared folders to computers (design D2 module 3, board FO183 screens 1 and 8), its helper's
     * files-serve arm played by a fake that keeps what is in force and closes as the arm does, its kernel's server door
     * by a fake nft: switched off it touches nothing; switched on it is refused while the firewall rules are off, said
     * not as set while its local network is not known, and once it is, its helper receives exactly the two folders with
     * the journey's two accounts (one writes Music, one only reads it) behind a door open to that network alone; an
     * account taken away leaves the state and its share is closed; a closed pool withdraws its folders' shares before
     * its place is unmounted and its opening brings them back; the firewall switched off withdraws everything; the
     * switch off takes the door down and leaves the server alone. Then its accounts come from file passwords (FO183
     * screens 2 and 3): a person given a folder makes one and at once the helper holds its account, reading or writing
     * as his grant and the password's own scopes allow; a revoked password or a grant taken away ends it; whoever
     * manages the server reaches every folder; a password made before the form existed is no account and says so; the
     * accounts are computed in the same statements however many keys and folders there are.
     */
    @Test
    void aServerServesItsSharedFoldersToComputersAsSet() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        FakeHostVolumes.install();
        FakeServing serving = new FakeServing();
        FolderServing.HOSTS.install(row -> serving);
        cleanUp.push(FolderServing.HOSTS::uninstall);
        DestinationKernel kernel = new DestinationKernel().listingChains();
        boolean[] firewall = {false};
        WorkloadNetworkPolicy.overrideForTest(new WorkloadNetworkPolicy(kernel, () -> firewall[0]));
        cleanUp.push(() -> WorkloadNetworkPolicy.overrideForTest(null));
        Map<String, ServedAccounts.Account> given = new LinkedHashMap<>();
        Identifier source = HohenheimIds.id("journey_served_accounts");
        ServedAccounts.REGISTRY.add(source, SharedFoldersJourneyTest.class, new ServedAccounts() {
            @Override
            public Identifier id() {
                return source;
            }

            @Override
            public List<ServedAccounts.Account> of(Row of) {
                return List.copyOf(given.values());
            }
        });
        cleanUp.push(() -> ServedAccounts.REGISTRY.remove(source));
        // No file password exists while this journey runs (an earlier journey's are revoked, and so are its own at
        // the end): until step 10 every account comes from the stand-in source.
        for (ApiKeyForms.Holder earlier : ApiKeyForms.holders(FilePasswords.NT)) {
            ApiKeyService.revoke(earlier.principal().reference().id(), earlier.keyId());
        }
        cleanUp.push(() -> ApiKeyForms.holders(FilePasswords.NT).forEach(made ->
            ApiKeyService.revoke(made.principal().reference().id(), made.keyId())));
        try {
            AccessContext operator = TenantConduits.operator();
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            int serverId = HostModel.localHostId();
            String serverName = HostModel.nameOf(serverId);
            String serverCode = McpCalls.code(HostModel.MODEL_ID, serverId, operator);
            cleanUp.push(() -> {
                Models.get(HostModel.class).find().where(HostModel.ID.eq(serverId))
                    .assign(HostModel.SERVES_FOLDERS, false).updateAll();
                Row host = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
                host.set(HostModel.LAN_PARENT, null);
                Models.get(HostModel.class).save(host);
                for (Row latch : Models.get(HostAlertLatchModel.class).find()
                        .where(HostAlertLatchModel.SERVER_ID.eq(serverId))
                        .and(HostAlertLatchModel.SUBJECT.eq(ServedFolders.LATCH)).all()) {
                    HardDeletes.row(Models.get(HostAlertLatchModel.class), latch);
                }
            });
            String films = "films-" + tag;
            String music = "music-" + tag;
            Map<String, Row> folders = new LinkedHashMap<>();
            for (String name : List.of(films, music)) {
                McpHttpSession.Answer made = admin.call("shared_folder_set", Map.of("server", serverCode, "name",
                    name));
                assertThat(made.error()).as(name + ": " + made.text()).isFalse();
                Row folder = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, name));
                folders.put(name, folder);
                cleanUp.push(() -> forgetRow(folder.get(SharedFolderModel.ID)));
            }
            int musicId = folders.get(music).get(SharedFolderModel.ID);
            String alice = "0123456789abcdef0123456789abcdef";
            String bob = "fedcba9876543210fedcba9876543210";
            given.put("kalice", new ServedAccounts.Account("kalice", alice, Set.of(), Set.of(musicId)));
            given.put("kbob", new ServedAccounts.Account("kbob", bob, Set.of(musicId), Set.of()));
            String filmsShare = "share " + films + " " + SharedFolders.hostPathOf(folders.get(films)) + " "
                + folders.get(films).get(SharedFolderModel.GROUP_ID) + " - -\n";
            int musicGroup = folders.get(music).get(SharedFolderModel.GROUP_ID);
            String musicPlace = SharedFolders.hostPathOf(folders.get(music));
            List<String> door = List.of("ip saddr 192.0.2.0/24 tcp dport 445 accept", "tcp dport 445 drop");

            // 1. Switched off, as every server ships: the minute's look touches nothing, no read, no write, no door.
            ServedFolders.settleAll();
            assertThat(serving.calls).as("step 1: nothing touched").isEmpty();
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 1: no door").isNull();

            // 2. Switched on while the server's firewall rules are off: refused in the board's words, still off.
            assertRefused(admin.call("server_set", Map.of("code", serverCode, "serves_folders", true)),
                "step 2: firewall off", "Not while " + serverName + "'s firewall rules are switched off. They are what"
                    + " keeps these folders to your own networks");
            assertThat(serves(serverId)).as("step 2: still off").isFalse();
            assertThat(serving.calls).as("step 2: nothing touched").isEmpty();

            // 3. With the firewall on it switches on and asks the helper for Samba (present, nothing installed), but
            //    no record of its machine has a local network, nor runs Incus (as Gobelijn's Docker row "local" would
            //    stand alone): nothing is computed, nothing written, and one attention item says since when and why,
            //    in the words naming what can be done. The switch's answer claims nothing served and says why at once;
            //    the folder's read says what the item says, never an address.
            assertThat(ServerMachines.recordsOf(Objects.requireNonNull(Models.get(HostModel.class).findById(serverId)))
                .stream().filter(HostModel::isIncus).toList()).as("step 3: the world, no Incus record on this machine")
                .isEmpty();
            firewall[0] = true;
            McpHttpSession.Answer on = admin.call("server_set", Map.of("code", serverCode, "serves_folders", true));
            assertThat(on.error()).as("step 3: " + on.text()).isFalse();
            assertThat(serves(serverId)).as("step 3: on").isTrue();
            settle("step 3");
            assertThat(serving.calls).as("step 3: Samba asked for, nothing written").containsExactly("install");
            assertThat(unsettledWords(serverName)).as("step 3: one item, why")
                .containsExactly(serverName + " does not serve its shared folders as set | What");
            // The reason ends its own sentence, said last in both texts: never a doubled or a missing period.
            String reason = serverName + "'s machine has no Incus server in Hohenheim, and only an Incus server is given"
                + " the machine's local network interface (lan_parent), so it is not known which computers may open its"
                + " folders: add the machine's Incus as a server and give it that interface.";
            assertThat(on.text()).as("step 3: the switch's answer").contains(" changed: serves_folders. Nothing is"
                + " served: " + reason);
            assertThat(saidIn("nl", ServedFolders.unsettled().get(serverId).why())).as("step 3: the reason in Dutch")
                .isEqualTo("De machine van " + serverName + " heeft geen Incus-server in Hohenheim, en alleen een"
                    + " Incus-server krijgt de interface naar het lokale netwerk van de machine (lan_parent), dus het is"
                    + " niet bekend welke computers zijn mappen mogen openen: voeg de Incus van de machine toe als"
                    + " server en geef hem die interface.");
            List<AttentionItem> items = new ArrayList<>();
            HostAttention.servedFoldersUnsettled(items);
            assertThat(items.stream().map(item -> said(Objects.requireNonNull(item.detail())))
                .filter(detail -> detail.endsWith(reason)).toList()).as("step 3: the attention item's words")
                .singleElement().asString().startsWith("What changed since ").contains(" may not be in force: ")
                .endsWith("Hohenheim tries again every minute. Why: " + reason);
            assertThat(said(HohenheimMicrocopy.ALERT.of("served_folders_unsettled_body")
                .withArg("why", ServedFolders.unsettled().get(serverId).why()))).as("step 3: the alert's words")
                .isEqualTo("What changed since may not be in force: someone a folder was taken away from may still"
                    + " open it, and a folder shared or opened since may not answer yet. No file is touched. Hohenheim"
                    + " tries again every minute. Why: " + reason);
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, musicId, operator, "On the local network"))
                .as("step 3: the folder's read, no address claimed").containsExactly("Not now: " + serverName
                    + " does not serve its shared folders as set. Why: " + reason);

            // 3b. (S3f, Gobelijn) The machine's Incus record beside it, no local network interface given yet: the
            //     look names that record as the one to give it, in both languages; then given one that is not read
            //     yet, it says so, naming where.
            Row twin = Models.get(HostModel.class).createEmptyRow();
            twin.set(HostModel.NAME, "incus-" + tag);
            twin.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
            twin.set(HostModel.MODE, HostModel.MODE_LOCAL);
            twin.set(HostModel.INCUS_URL, "unix://");
            twin.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
            Models.get(HostModel.class).save(twin);
            int twinId = twin.get(HostModel.ID);
            cleanUp.push(() -> {
                Row gone = Models.get(HostModel.class).findById(twinId);
                if (gone != null) {
                    gone.set(HostModel.LAN_PARENT, null);
                    Models.get(HostModel.class).save(gone);
                    HardDeletes.byId(Models.get(HostModel.class), twinId);
                }
            });
            Row host = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
            assertThat(ServerMachines.sameMachine(twin, host)).as("step 3b: one machine, two records").isTrue();
            ServedFolders.settleAll();
            assertThat(said(ServedFolders.unsettled().get(serverId).why())).as("step 3b: the record to give it")
                .isEqualTo("No server of " + serverName + "'s machine has the machine's local network interface, so it"
                    + " is not known which computers may open its folders: give incus-" + tag + ", the machine's Incus"
                    + " server, its local network interface (lan_parent) on its page.");
            assertThat(saidIn("nl", ServedFolders.unsettled().get(serverId).why())).as("step 3b: in Dutch")
                .isEqualTo("Geen server van de machine van " + serverName + " heeft de interface naar het lokale netwerk"
                    + " van de machine, dus het is niet bekend welke computers zijn mappen mogen openen: geef incus-"
                    + tag + ", de Incus-server van de machine, zijn interface naar het lokale netwerk (lan_parent) op"
                    + " zijn pagina.");
            String parent = "br-" + tag.substring(0, 4);
            twin.set(HostModel.LAN_PARENT, parent);
            Models.get(HostModel.class).save(twin);
            // The save's own look tried to read this test machine's br-xxxx and found no such interface; read just
            // now and answering nothing, no read is due, so the words are the stored read's.
            Models.get(LocalNetworkModel.class).find().where(LocalNetworkModel.SERVER_ID.eq(twinId))
                .assign(LocalNetworkModel.READ_AT, Now.instant()).updateAll();
            ServedFolders.settleAll();
            assertThat(said(ServedFolders.unsettled().get(serverId).why())).as("step 3b: not read yet")
                .isEqualTo(serverName + "'s local network, on " + parent + " of incus-" + tag + ", is not read yet, so"
                    + " it is not known which computers may open its folders. Hohenheim keeps trying to read it.");
            assertThat(serving.calls).as("step 3b: still nothing written").containsExactly("install");

            // 4. Its MACHINE's local network known, on the Incus record (192.0.2.0/24, the machine's address
            //    192.0.2.10): the minute's look of the Docker record writes exactly the two shares, Music with the
            //    writer and the reader, Films nobody's yet, bound to that address, the door applied first to that
            //    range and read back, the item gone.
            Models.get(LocalNetworkModel.class).find().where(LocalNetworkModel.SERVER_ID.eq(twinId))
                .assign(LocalNetworkModel.RANGE, "192.0.2.0/24").assign(LocalNetworkModel.ADDRESS, "192.0.2.10")
                .assign(LocalNetworkModel.READ_AT, Now.instant()).updateAll();
            ServedFolders.settleAll();
            assertThat(serving.written).as("step 4: the state the helper received").containsExactly(
                "port 445\naddress 192.0.2.10\naccount kalice " + alice + " " + musicGroup + "\naccount kbob " + bob
                    + " -\n" + filmsShare + "share " + music + " " + musicPlace + " " + musicGroup + " kbob kalice\n");
            assertThat(serving.calls).as("step 4: read, written, read back")
                .containsExactly("install", "read", "write", "read");
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 4: the door, the local network alone")
                .isEqualTo(door);
            assertThat(unsettledWords(serverName)).as("step 4: no item").isEmpty();
            assertThat(HostAlerts.of(host).judged(ServedFolders.LATCH)).as("step 4: settled").isEqualTo("settled");

            // 5. Nothing changed: the next look reads and writes nothing.
            ServedFolders.settleAll();
            assertThat(serving.written).as("step 5: nothing written again").hasSize(1);

            // 5b. (S4) Over the VPN: the machine's network routed into it. Chosen but its device not enrolled, the
            //     look lets nothing of the VPN in and the read claims nothing of it (fail closed); enrolled, the door
            //     lets the VPN's block in on the interface its client says, before the local network, Samba untouched,
            //     and the read says the same addresses; the client saying nothing (an older helper, the client down)
            //     withdraws it and the read says why; the route off withdraws it and the line goes.
            Row connection = VpnConnections.stored();
            boolean madeConnection = connection == null;
            if (madeConnection) {
                connection = Models.get(VpnConnectionModel.class).createEmptyRow();
                connection.set(VpnConnectionModel.ADDRESS, "https://vpn.invalid");
                Models.get(VpnConnectionModel.class).save(connection);
            }
            Row before = Objects.requireNonNull(VpnConnections.stored());
            cleanUp.push(() -> {
                if (madeConnection) {
                    HardDeletes.byId(Models.get(VpnConnectionModel.class), VpnConnectionModel.SINGLETON_ID);
                } else {
                    route(before.get(VpnConnectionModel.LAN_SERVER), before.get(VpnConnectionModel.LAN_HOST),
                        before.get(VpnConnectionModel.LAN_PEER), before.get(VpnConnectionModel.LAN_SCOPED));
                }
            });
            serving.through = new WorkloadNetworkPolicy.Through("wt0", "100.81.0.0/16");
            List<String> vpnDoor = List.of("iifname \"wt0\" ip saddr 100.81.0.0/16 tcp dport 445 accept",
                "ip saddr 192.0.2.0/24 tcp dport 445 accept", "tcp dport 445 drop");
            route(serverId, serverId, null, "192.0.2.0/24");
            ServedFolders.settleAll();
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 5b: not enrolled, the local network"
                + " alone").isEqualTo(door);
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, musicId, operator, "Over the VPN"))
                .as("step 5b: not enrolled, no VPN line").isEmpty();
            route(serverId, serverId, "s4peerjourney0001", "192.0.2.0/24");
            ServedFolders.settleAll();
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 5b: enrolled, the VPN's block on its"
                + " interface").isEqualTo(vpnDoor);
            assertThat(serving.written).as("step 5b: Samba untouched").hasSize(1);
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, musicId, operator, "Over the VPN"))
                .as("step 5b: the line").containsExactly("The same addresses");
            assertThat(adminGet("/admin/shared-folders/" + musicId + "/page/summary").body())
                .as("step 5b: the folder's page, board FO183 v4").contains("Over the VPN")
                .contains("The same addresses");
            assertThat(adminGet(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, serverId,
                RecordOverview.SLUG).toUrl()).body()).as("step 5b: under the server's switch")
                .contains("local network and over the VPN. Never from the internet.");
            serving.through = null;
            ServedFolders.settleAll();
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 5b: the client says nothing")
                .isEqualTo(door);
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, musicId, operator, "Over the VPN"))
                .as("step 5b: why not").containsExactly("Not now: " + serverName + "'s VPN client has not said where"
                    + " the VPN's devices arrive, so they are not let in. Hohenheim looks every minute.");
            serving.through = new WorkloadNetworkPolicy.Through("wt0", "100.81.0.0/16");
            ServedFolders.settleAll();
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 5b: let in again").isEqualTo(vpnDoor);
            // 5c. The machine's own VPN client leads the door with its accept for the interface it said (NetBird, as
            //     on Gobelijn 2026-12-17): the door stands, not written again, and the read says the VPN's own rules
            //     decide who passes it; the same line for another interface is no such accept, written away and not
            //     said.
            kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)
                .addFirst("iifname \"wt0\" counter packets 12 bytes 720 accept");
            int doorWrites = kernel.applied().size();
            ServedFolders.settleAll();
            assertThat(kernel.applied()).as("step 5c: the door not written again").hasSize(doorWrites);
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, musicId, operator, "Over the VPN"))
                .as("step 5c: the VPN's own rules decide").containsExactly("The same addresses, from every device the"
                    + " VPN's own rules let reach this server: its VPN client lets them past Hohenheim's door");
            kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR).set(0, "iifname \"wt1\" counter packets 0 bytes 0 accept");
            ServedFolders.settleAll();
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 5c: another interface written away")
                .isEqualTo(vpnDoor);
            ServedFolders.settleAll();
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, musicId, operator, "Over the VPN"))
                .as("step 5c: and not said").containsExactly("The same addresses");
            route(null, null, null, null);
            ServedFolders.settleAll();
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 5b: the route off withdraws it")
                .isEqualTo(door);
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, musicId, operator, "Over the VPN"))
                .as("step 5b: the line gone").isEmpty();
            assertThat(serving.written).as("step 5b: Samba never rewritten for it").hasSize(1);

            // 6. The reader's account taken from the source: written at once without it, and Music, whose accounts
            //    shrank, closed so its open session ends.
            given.remove("kbob");
            ServedFolders.accountsChanged(host);
            assertThat(serving.written).as("step 6: without the reader").hasSize(2).last().isEqualTo(
                "port 445\naddress 192.0.2.10\naccount kalice " + alice + " " + musicGroup + "\n" + filmsShare
                    + "share " + music + " " + musicPlace + " " + musicGroup + " - kalice\n");
            assertThat(serving.closed).as("step 6: Music closed").last().isEqualTo(List.of(music));

            // 7. The pool holding the folders closes: before its place is unmounted every share of it is withdrawn and
            //    the door comes down; closed, the look serves nothing; open again, both shares are back.
            String root = StorageAreas.first(host).root();
            Row pool = Models.get(DiskPoolModel.class).createEmptyRow();
            pool.set(DiskPoolModel.SERVER_ID, serverId);
            pool.set(DiskPoolModel.NAME, "journey" + tag.substring(0, 4));
            pool.set(DiskPoolModel.MOUNT_POINT, root);
            pool.set(DiskPoolModel.STATE, DiskPools.State.READY.token());
            pool.set(DiskPoolModel.PART_MIB, 256L);
            pool.set(DiskPoolModel.JOURNAL_MIB, 64L);
            Models.get(DiskPoolModel.class).save(pool);
            cleanUp.push(() -> HardDeletes.row(Models.get(DiskPoolModel.class), pool));
            DiskPoolUnmountHook.runBefore(host, pool, root);
            assertThat(serving.written).as("step 7: withdrawn before the unmount").hasSize(3).last().isEqualTo("");
            assertThat(serving.closed).as("step 7: both closed").last().isEqualTo(List.of(films, music));
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 7: no door").isNull();
            pool.set(DiskPoolModel.STATE, DiskPools.State.NOT_MOUNTED.token());
            Models.get(DiskPoolModel.class).save(pool);
            ServedFolders.settleAll();
            assertThat(serving.written).as("step 7: closed, nothing served").hasSize(3);
            pool.set(DiskPoolModel.STATE, DiskPools.State.READY.token());
            Models.get(DiskPoolModel.class).save(pool);
            DiskPoolUnmountHook.runAfterMount(host, pool, root);
            assertThat(serving.written).as("step 7: back once open").hasSize(4).last().isEqualTo(serving.written
                .get(1));
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 7: the door again").isEqualTo(door);

            // 8. The firewall rules switched off while it serves: everything is withdrawn, said in the same words.
            firewall[0] = false;
            ServedFolders.settleAll();
            assertThat(serving.written).as("step 8: withdrawn").hasSize(5).last().isEqualTo("");
            assertThat(said(ServedFolders.unsettled().get(serverId).why())).as("step 8: why")
                .startsWith("Not while " + serverName + "'s firewall rules are switched off");

            // 9. Switched off with the firewall on again: the door comes down, it is settled, and from then on the
            //    server is left alone.
            firewall[0] = true;
            McpHttpSession.Answer off = admin.call("server_set", Map.of("code", serverCode, "serves_folders", false));
            assertThat(off.error()).as("step 9: " + off.text()).isFalse();
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 9: no door").isNull();
            assertThat(unsettledWords(serverName)).as("step 9: no item").isEmpty();
            int touched = serving.calls.size();
            ServedFolders.settleAll();
            assertThat(serving.calls).as("step 9: left alone").hasSize(touched);
            assertThat(serving.written).as("step 9: nothing more written").hasSize(5);

            // 10. File passwords become its accounts (wave S3b); the stand-in source gives none from here. Switched
            //     off, a folder's read says it is no network folder yet; switched on, the switch answers before Samba is
            //     installed and the shares written (both in the background): meanwhile the read says it installs and
            //     claims no address; once that settled, the local network line names it, and nobody may sign in yet.
            given.clear();
            assertThat(FilePasswords.ntHash(Secret.of("alice-secret-1"))).as("step 10: the NT hash, as openssl's"
                + " legacy md4 says it").isEqualTo("dde255a5448f99ea534e703c7256ee06");
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, musicId, operator, "As a network folder"))
                .as("step 10: not served yet").containsExactly("Not yet: " + serverName + " does not serve its shared"
                    + " folders to computers. That is one switch on " + serverName + "'s page.");
            serving.hold = new CountDownLatch(1);
            McpHttpSession.Answer again = admin.call("server_set", Map.of("code", serverCode, "serves_folders", true));
            assertThat(again.error()).as("step 10: " + again.text()).isFalse();
            assertThat(again.text()).as("step 10: the answer claims nothing served yet").contains(" changed:"
                + " serves_folders. Nothing is served yet: Samba is installed on " + serverName + " where it lacks it,"
                + " then its folders are written and read back. The server's page says when they are served, or why"
                + " not.");
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, musicId, operator, "On the local network"))
                .as("step 10: installing, no address yet").containsExactly("Installing Samba on " + serverName
                    + ". Its folders answer when that is done.");
            assertThat(serving.written).as("step 10: nothing written while it installs").hasSize(5);
            serving.hold.countDown();
            settle("step 10");
            String noOne = "port 445\naddress 192.0.2.10\n" + filmsShare + "share " + music + " " + musicPlace + " "
                + musicGroup + " - -\n";
            assertWritten(serving, "step 10: served, nobody signs in", noOne);
            // The machine names itself (never the server row's label, "local" on a controller); its address follows.
            String machine = Objects.requireNonNull(MachineName.reportedFirstLabel(), "step 10: the machine's name")
                .toLowerCase(Locale.ROOT);
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, musicId, operator, "On the local network"))
                .as("step 10: its address").containsExactly("smb://" + machine + "/" + music
                    + ", or by its address smb://192.0.2.10/" + music);

            // 11. Roel is given Music to read and makes a file password on his own keys page: the one answer shows
            //     its SMB name beside it, and at once, with no look, the helper receives ONE account: that name, the
            //     NT hash of that very token, reading Music, writing nothing.
            String roelEmail = PREFIX + "smb-roel-" + tag + "@example.org";
            UUID roel = ApiSupport.user(roelEmail, "Roel " + tag);
            String roelCode = Objects.requireNonNull(RecordCodes.codes(UserModel.MODEL_ID, List.of(roel.toString()),
                operator).get(roel.toString()), "step 11: Roel's code");
            String musicCode = McpCalls.code(SharedFolderModel.MODEL_ID, musicId, operator);
            McpHttpSession.Answer reads = admin.call("share_set", Map.of("record", musicCode, "to", roelCode,
                "access", HohenheimCapabilities.FILES_READ));
            assertThat(reads.error()).as("step 11: " + reads.text()).isFalse();
            assertWritten(serving, "step 11: a grant alone makes no account", noOne);
            TestSession roelSession = sessionFor(roel);
            HttpResponse<String> minted = httpPostForm("/account/api-keys", "label=laptop&scopes=" + URLEncoder.encode(
                String.join(" ", InstanceSftpRealm.passwordScopes(holder(roel), false)), StandardCharsets.UTF_8),
                roelSession.token(), roelSession.csrf());
            Matcher token = TOKEN.matcher(minted.body());
            assertThat(token.find()).as("step 11: the password shown once: " + minted.statusCode()).isTrue();
            String laptop = token.group();
            String laptopName = "k" + token.group(1);
            // The page holds the token: judged as facts, never printed by a failure.
            assertThat(List.of(minted.body().contains("Name to sign in with over SMB"),
                minted.body().contains(">" + laptopName + "<") || minted.body().contains("\"" + laptopName + "\"")))
                .as("step 11: its SMB name shown with it").containsExactly(true, true);
            String laptopHash = FilePasswords.ntHash(Secret.of(laptop));
            assertWritten(serving, "step 11: one account, reading Music", "port 445\naddress"
                + " 192.0.2.10\naccount " + laptopName + " " + laptopHash + " -\n" + filmsShare + "share " + music + " "
                + musicPlace + " " + musicGroup + " " + laptopName + " -\n");
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, musicId, holder(roel), "Sign in"))
                .as("step 11: as Roel reads Music").contains("laptop: over SMB as " + laptopName);

            // 12. Given read and write, the laptop's password still only reads (a key never exceeds what it was made
            //     with); a second file password, made of what he now holds, is a second account, and it writes Music:
            //     its account joins Music's group.
            McpHttpSession.Answer writes = admin.call("share_set", Map.of("record", musicCode, "to", roelCode,
                "access", HohenheimCapabilities.FILES_WRITE));
            assertThat(writes.error()).as("step 12: " + writes.text()).isFalse();
            ApiKeyService.CreatedKey desktop = ApiKeyService.create(holder(roel), roel, "desktop",
                InstanceSftpRealm.passwordScopes(holder(roel), true), null);
            String desktopName = FilePasswords.accountName(desktop.row().get(ApiKeyModel.PREFIX));
            String desktopHash = FilePasswords.ntHash(Secret.of(desktop.plaintext()));
            String accounts = laptopName.compareTo(desktopName) < 0
                ? "account " + laptopName + " " + laptopHash + " -\naccount " + desktopName + " " + desktopHash + " "
                    + musicGroup + "\n"
                : "account " + desktopName + " " + desktopHash + " " + musicGroup + "\naccount " + laptopName + " "
                    + laptopHash + " -\n";
            assertWritten(serving, "step 12: two accounts, the second writing", "port 445\n"
                + "address 192.0.2.10\n" + accounts + filmsShare + "share " + music + " " + musicPlace + " "
                + musicGroup + " " + laptopName + " " + desktopName + "\n");

            // 13. The desktop's password revoked: its account is gone at once and Music, whose writers shrank, is
            //     closed, so its open session ends.
            assertThat(ApiKeyService.revoke(roel, desktop.row().get(ApiKeyModel.ID))).as("step 13: revoked").isTrue();
            assertWritten(serving, "step 13: the desktop's account gone", "port 445\naddress"
                + " 192.0.2.10\naccount " + laptopName + " " + laptopHash + " -\n" + filmsShare + "share " + music + " "
                + musicPlace + " " + musicGroup + " " + laptopName + " -\n");
            assertThat(serving.closed).as("step 13: Music closed").last().isEqualTo(List.of(music));

            // 14. His grant taken away: his accounts are gone and Music is closed.
            McpHttpSession.Answer taken = admin.call("share_set", Map.of("record", musicCode, "to", roelCode,
                "remove", true));
            assertThat(taken.error()).as("step 14: " + taken.text()).isFalse();
            assertWritten(serving, "step 14: nobody signs in", noOne);
            assertThat(serving.closed).as("step 14: Music closed").last().isEqualTo(List.of(music));

            // 15. Whoever manages the server makes a file password: it reads and writes every served folder. A key
            //     with no file scope makes no account and carries no form.
            UUID keeper = ApiSupport.user(PREFIX + "smb-keeper-" + tag + "@example.org", "Keeper " + tag);
            GrantService.createDirectGrant(GrantSubjectType.USER, keeper, "*", true);
            ApiKeyService.CreatedKey managing = ApiKeyService.create(holder(keeper), keeper, "nas",
                InstanceSftpRealm.passwordScopes(holder(keeper), true), null);
            String managingName = FilePasswords.accountName(managing.row().get(ApiKeyModel.PREFIX));
            int filmsGroup = folders.get(films).get(SharedFolderModel.GROUP_ID);
            String managed = "port 445\naddress 192.0.2.10\naccount " + managingName + " "
                + FilePasswords.ntHash(Secret.of(managing.plaintext())) + " " + Math.min(filmsGroup, musicGroup) + ","
                + Math.max(filmsGroup, musicGroup) + "\nshare " + films + " " + SharedFolders.hostPathOf(folders
                .get(films)) + " " + filmsGroup + " - " + managingName + "\nshare " + music + " " + musicPlace + " "
                + musicGroup + " - " + managingName + "\n";
            assertWritten(serving, "step 15: every folder, read and written", managed);
            ApiKeyService.CreatedKey panelKey = ApiKeyService.create(holder(keeper), keeper, "panel",
                List.of(HohenheimAccess.FILES_ALL.value()), null);
            assertThat(ApiKeyForms.of(panelKey.row().get(ApiKeyModel.ID), FilePasswords.NT)).as("step 15: no form")
                .isNull();
            assertWritten(serving, "step 15: and no account", managed);

            // 16. A file password made before the form existed (the form taken out of the registry while it is
            //     made): no account, and its line says it cannot be used for SMB.
            List<Registry.Entry<ApiKeyForms.Form>> forms = ApiKeyForms.FORMS.snapshot();
            ApiKeyForms.FORMS.remove(FilePasswords.NT);
            try {
                ApiKeyService.create(holder(keeper), keeper, "old laptop",
                    InstanceSftpRealm.passwordScopes(holder(keeper), true), null);
            } finally {
                ApiKeyForms.FORMS.restoreSnapshot(forms);
            }
            ServedFolders.accountsChanged();
            assertWritten(serving, "step 16: still the one account", managed);
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, musicId, holder(keeper), "Sign in"))
                .as("step 16: each of his file passwords says how it signs in").containsExactly(
                    "With a file password, one for each computer. Over SMB a computer signs in with the password's own"
                        + " name, shown with the password when it is made.",
                    "old laptop: made before this server served folders over SMB, so it cannot be used for SMB. Make a"
                        + " new file password for that computer.",
                    "nas: over SMB as " + managingName);

            // 16b. (LE2) Samba's settings in force hold what Hohenheim did not write, as a server that served on a
            //      helper before 46 holds Debian's smb.conf and its sections: the minute's look sees it, writes the
            //      same state again (the helper replaces the file whole) and it is gone, settled. What a write does
            //      not take away is said by name in both languages, and the folder claims no address until it is gone.
            int written = serving.written.size();
            serving.foreign = List.of("/etc/samba/smb.conf", "[homes]", "[printers]", "[print$]");
            ServedFolders.settleAll();
            assertThat(serving.written).as("step 16b: written again").hasSize(written + 1);
            assertWritten(serving, "step 16b: the same state", managed);
            assertThat(List.of(serving.foreign, HostAlerts.of(host).judged(ServedFolders.LATCH)))
                .as("step 16b: nothing foreign left, settled").isEqualTo(List.of(List.of(), "settled"));
            serving.stubborn = List.of("[homes]");
            serving.foreign = List.of("[homes]");
            ServedFolders.settleAll();
            assertThat(said(ServedFolders.unsettled().get(serverId).why())).as("step 16b: said by name")
                .isEqualTo("Writing it or reading it back failed: Samba's settings in force hold what Hohenheim did"
                    + " not write ([homes]), and writing them whole again did not take it away.");
            assertThat(saidIn("nl", ServedFolders.unsettled().get(serverId).why())).as("step 16b: in Dutch")
                .isEqualTo("Het schrijven of teruglezen mislukte: De instellingen van Samba die gelden bevatten wat"
                    + " Hohenheim niet schreef ([homes]), en ze opnieuw helemaal schrijven nam dat niet weg.");
            assertThat(ServedFolders.folderServed(host, music).address()).as("step 16b: no address claimed").isNull();
            serving.stubborn = List.of();
            ServedFolders.settleAll();
            assertThat(List.of(serving.foreign, HostAlerts.of(host).judged(ServedFolders.LATCH)))
                .as("step 16b: gone at the next write, settled").isEqualTo(List.of(List.of(), "settled"));

            // 17. Computing the accounts costs the same statements as file passwords and folders grow: a person given
            //     a folder again (his laptop's password and a phone's) and whoever manages the server (one), then four
            //     more keys and two more folders shared with him.
            McpHttpSession.Answer readsAgain = admin.call("share_set", Map.of("record", musicCode, "to", roelCode,
                "access", HohenheimCapabilities.FILES_READ));
            assertThat(readsAgain.error()).as("step 17: " + readsAgain.text()).isFalse();
            ApiKeyService.create(holder(roel), roel, "phone", InstanceSftpRealm.passwordScopes(holder(roel), false),
                null);
            ServedAccounts fromPasswords = Objects.requireNonNull(ServedAccounts.REGISTRY.get(FilePasswords.SOURCE));
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(HostModel.class)
                .getResolvedDatasource());
            assertThat(fromPasswords.of(host)).as("step 17: three keys, three accounts").hasSize(3);
            DatasourceProbe.Statements few = probe.statementsOf(() -> fromPasswords.of(host));
            for (int i = 0; i < 2; i++) {
                ApiKeyService.create(holder(roel), roel, "tablet " + i,
                    InstanceSftpRealm.passwordScopes(holder(roel), false), null);
                ApiKeyService.create(holder(keeper), keeper, "server " + i,
                    InstanceSftpRealm.passwordScopes(holder(keeper), true), null);
                String more = "more-" + i + "-" + tag;
                McpHttpSession.Answer made = admin.call("shared_folder_set", Map.of("server", serverCode, "name",
                    more));
                assertThat(made.error()).as("step 17: " + made.text()).isFalse();
                int moreId = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, more))
                    .get(SharedFolderModel.ID);
                cleanUp.push(() -> forgetRow(moreId));
                McpHttpSession.Answer shared = admin.call("share_set", Map.of("record",
                    McpCalls.code(SharedFolderModel.MODEL_ID, moreId, operator), "to", roelCode, "access",
                    HohenheimCapabilities.FILES_READ));
                assertThat(shared.error()).as("step 17: " + shared.text()).isFalse();
            }
            assertThat(fromPasswords.of(host)).as("step 17: seven keys, seven accounts").hasSize(7);
            few.requireFlat(probe.statementsOf(() -> fromPasswords.of(host)),
                "step 17: the accounts are computed in the same statements as keys and folders grow");
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            FakeHostVolumes.uninstall();
            local.restore();
        }
    }

    /**
     * A shared folder opened by NFS to the computers named (design D2 module 5, board FO183 screens 2 and 6), over the
     * helper's fake and a fake nft: refused while the server does not serve its folders, to the internet, to nobody and
     * to the same computer twice; whoever manages the server opens Films from its page to one address, reading what that
     * trusts in the words of what he chooses, and its server gets the program, exactly that export and a door for that
     * address alone; an assistant opens it to the local network to read beside it; the computers that used it are
     * listed without an End; an NFS server that refuses is said and leaves the SMB address offered; a pool that closes
     * withdraws the folder while the NFS server goes on answering; closed on the page and by the delete tool, nothing
     * of NFS is left, and where its server could not be told, the page goes on saying it is still open. A person the
     * folder is shared with reads nothing of NFS and opens nothing. Each screen is saved under build/shared-folders/,
     * in English and Dutch, wide and on a phone.
     */
    @Test
    void whoeverManagesTheServerOpensAFolderByNfsToTheComputersNamedAlone() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        FakeHostVolumes.install();
        FakeServing serving = new FakeServing();
        FolderServing.HOSTS.install(row -> serving);
        cleanUp.push(FolderServing.HOSTS::uninstall);
        DestinationKernel kernel = new DestinationKernel().listingChains();
        WorkloadNetworkPolicy.overrideForTest(new WorkloadNetworkPolicy(kernel, () -> true));
        cleanUp.push(() -> WorkloadNetworkPolicy.overrideForTest(null));
        try {
            AccessContext operator = TenantConduits.operator();
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            int serverId = HostModel.localHostId();
            String serverName = HostModel.nameOf(serverId);
            String serverCode = McpCalls.code(HostModel.MODEL_ID, serverId, operator);
            cleanUp.push(() -> {
                Models.get(HostModel.class).find().where(HostModel.ID.eq(serverId))
                    .assign(HostModel.SERVES_FOLDERS, false).updateAll();
                Row host = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
                host.set(HostModel.LAN_PARENT, null);
                Models.get(HostModel.class).save(host);
                for (Row latch : Models.get(HostAlertLatchModel.class).find()
                        .where(HostAlertLatchModel.SERVER_ID.eq(serverId))
                        .and(HostAlertLatchModel.SUBJECT.eq(ServedFolders.LATCH)).all()) {
                    HardDeletes.row(Models.get(HostAlertLatchModel.class), latch);
                }
            });
            String films = "films-" + tag;
            McpHttpSession.Answer made = admin.call("shared_folder_set", Map.of("server", serverCode, "name", films));
            assertThat(made.error()).as(films + ": " + made.text()).isFalse();
            Row folder = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, films));
            int filmsId = folder.get(SharedFolderModel.ID);
            cleanUp.push(() -> forgetRow(filmsId));
            String filmsCode = McpCalls.code(SharedFolderModel.MODEL_ID, filmsId, operator);
            String place = SharedFolders.hostPathOf(folder);
            String share = "port 445\naddress 192.168.179.10\nshare " + films + " " + place + " "
                + folder.get(SharedFolderModel.GROUP_ID) + " - -\n";
            String export = "nfs 2049\nexport " + films + " " + ServedNfs.fsidOf(place) + " ";
            String machine = Objects.requireNonNull(MachineName.reportedFirstLabel(), "the machine's name")
                .toLowerCase(Locale.ROOT);
            String page2 = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, filmsId,
                HohenheimSlugs.Tab.SUMMARY).toUrl();
            String part = "[data-hh-shared-folder-computers-part]";
            String dialog = ".pl-alertdialog-modal[data-open]";

            // 1. Its server does not serve its folders: no Open it by NFS on the page, and the tool says what to do.
            navigateToApp(page2);
            waitForHydration();
            assertThat(page.locator(part).textContent()).as("step 1: nothing of NFS").doesNotContain("NFS");
            assertRefused(admin.call("nfs_opening_make", Map.of("folder", filmsCode, "addresses", "192.168.179.13")),
                "step 1: not served", serverName + " does not serve its shared folders to computers yet: switch that on"
                    + " on its page first.");

            // 2. It serves, Films over SMB alone: no NFS in what the helper received, the door for SMB alone.
            Row host = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
            host.set(HostModel.LAN_PARENT, "br-" + tag.substring(0, 4));
            Models.get(HostModel.class).save(host);
            Models.get(LocalNetworkModel.class).find().where(LocalNetworkModel.SERVER_ID.eq(serverId))
                .assign(LocalNetworkModel.RANGE, "192.168.179.0/24").assign(LocalNetworkModel.ADDRESS,
                    "192.168.179.10").assign(LocalNetworkModel.READ_AT, Now.instant()).updateAll();
            McpHttpSession.Answer on = admin.call("server_set", Map.of("code", serverCode, "serves_folders", true));
            assertThat(on.error()).as("step 2: " + on.text()).isFalse();
            settle("step 2");
            assertThat(serving.written).as("step 2: SMB alone").containsExactly(share);
            List<String> smbDoor = List.of("ip saddr 192.168.179.0/24 tcp dport 445 accept", "tcp dport 445 drop");
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 2: the door").isEqualTo(smbDoor);

            // 3. What it refuses, each in its own words and with nothing stored: an address of the internet, a block
            //    that reaches past a local network, an IPv6 address, something that is no address, and nobody.
            for (Map.Entry<String, String> refused : Map.of(
                    "203.0.113.7", "203.0.113.7 is not on a local network. Nobody signs in over NFS, so a folder is"
                        + " never opened so to the internet.",
                    "192.168.0.0/15", "192.168.0.0/15 is not on a local network.",
                    "192.168.179.13, 8.8.8.8", "8.8.8.8 is not on a local network.",
                    "fd00::13", "fd00::13 is an IPv6 address; name the computer by its IPv4 address.",
                    "television", "television", "", "Say for which computers: the local network, or an address.")
                    .entrySet()) {
                assertRefused(admin.call("nfs_opening_make", Map.of("folder", filmsCode, "addresses",
                    refused.getKey())), "step 3: '" + refused.getKey() + "'", refused.getValue());
            }
            assertThat(Models.get(NfsOpeningModel.class).findOf(List.of(filmsId))).as("step 3: nothing stored")
                .isEmpty();
            assertThat(serving.written).as("step 3: nothing written").hasSize(1);

            // 4. Screen 6: the board's dialog. Its warning follows what is chosen, an unticked box sends no address,
            //    and the address the computer names the folder by is its whole place on the server.
            navigateToApp(page2);
            waitForHydration();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("nfs-2-before.png")).setFullPage(true));
            page.locator(part + " pl-section-header pl-button").click();
            page.waitForSelector("hh-nfs-open");
            assertThat(page.locator(dialog).first().textContent()).as("step 4: its title and for what it is")
                .contains("Open " + films + " by NFS")
                .contains("For a machine that cannot open a network folder with a name and a password");
            String asked = page.locator("hh-nfs-open").textContent();
            assertThat(asked).as("step 4: the board's words").contains("For which computers")
                .contains("Every computer on " + serverName + "'s local network").contains("These addresses")
                .contains("One address or a range; several with commas.").contains("They may")
                .contains("They can never change or delete a file.").contains("They add, change and delete files.")
                .contains("That machine opens " + films + " as " + machine + ":" + place + ". Only NFS version 4.2 is"
                    + " answered. On a media player it may have to be chosen by hand")
                .contains("The first folder opened this way installs the NFS program on " + serverName + ".");
            String trusts = "[data-hh-nfs-open-trusts]";
            assertThat(page.locator(trusts).textContent().trim()).as("step 4: Read and write chosen").isEqualTo(
                "Any computer at these addresses can read and change every file here. It does not sign in.");
            page.locator("hh-nfs-open pl-choice-card[data-value='read']").click();
            page.waitForCondition(() -> page.locator(trusts).textContent().trim().equals(
                "Any computer at these addresses can read every file here. It does not sign in."));
            page.locator("hh-nfs-open pl-choice-card[data-value='write']").click();
            page.locator("[data-hh-nfs-open-these]").click();
            page.waitForCondition(() -> page.locator("[data-hh-nfs-open-addresses] input").isDisabled());
            page.locator("[data-hh-nfs-open-these]").click();
            page.waitForCondition(() -> !page.locator("[data-hh-nfs-open-addresses] input").isDisabled());

            // 5. Opened to one computer: while its server gets the program the page says so and claims no address;
            //    then the helper received exactly that export beside the share, and the door lets that address in on
            //    the NFS port and nobody else.
            serving.hold = new CountDownLatch(1);
            page.locator("[data-hh-nfs-open-addresses] input").fill("192.168.179.13");
            page.locator("[data-cms-confirm-ok]").click();
            page.waitForCondition(() -> Models.get(NfsOpeningModel.class).findOf(List.of(filmsId)).size() == 1);
            navigateToApp(page2);
            waitForHydration();
            Row opening = Models.get(NfsOpeningModel.class).findOf(List.of(filmsId)).getFirst();
            String line = "[data-hh-shared-folder-nfs='" + opening.get(NfsOpeningModel.ID) + "']";
            assertThat(page.locator(line).textContent()).as("step 5: being set").contains("By NFS, from 192.168.179.13")
                .contains("Not yet: " + serverName + " is being set, and gets the NFS program first where it lacks it.");
            assertThat(page.locator(line + " [data-hh-shared-folder-nfs-address]").count()).as("step 5: no address")
                .isZero();
            assertThat(serving.written).as("step 5: nothing written meanwhile").hasSize(1);
            serving.hold.countDown();
            settle("step 5");
            assertThat(serving.written).as("step 5: that export alone").hasSize(2).last()
                .isEqualTo(share + export + "- 192.168.179.13\n");
            List<String> bothDoors = new ArrayList<>(smbDoor);
            bothDoors.addAll(List.of("ip saddr 192.168.179.13 tcp dport 2049 accept", "tcp dport 2049 drop"));
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 5: the door").isEqualTo(bothDoors);
            navigateToApp(page2);
            waitForHydration();
            assertThat(page.locator(line + " [data-hh-shared-folder-nfs-address]").textContent()).as("step 5: where")
                .isEqualTo(machine + ":" + place);
            assertThat(page.locator(line + " [data-hh-shared-folder-nfs-after]").textContent()).as("step 5: what")
                .isEqualTo("read and write");
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, filmsId, operator, "By NFS"))
                .as("step 5: its read").containsExactly("192.168.179.13, Read and write, as " + machine + ":" + place
                    + " (NFS version 4.2, without signing in)");
            ServedFolders.settleAll();
            assertThat(serving.written).as("step 5: nothing written again").hasSize(2);

            // 6. An assistant opens it to the whole local network to read beside it: both are in force, each address
            //    with what it may; the same computer twice is refused; an opening is never changed.
            assertRefused(admin.call("nfs_opening_make", Map.of("folder", filmsCode, "addresses", "192.168.179.13",
                "may", "read")), "step 6: twice", films + " is open by NFS to 192.168.179.13 already: close that opening"
                    + " first.");
            serving.hold = new CountDownLatch(1);
            McpHttpSession.Answer wide = admin.call("nfs_opening_make", Map.of("folder", filmsCode, "local_network",
                true));
            assertThat(wide.error()).as("step 6: " + wide.text()).isFalse();
            assertThat(wide.text()).as("step 6: what follows, nothing claimed").contains(serverName + " is being set"
                + " to open " + films + " by NFS to the local network: Read.").contains("Those computers then open it as "
                + machine + ":" + place + ", over NFS version 4.2, without signing in.");
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, filmsId, operator, "By NFS"))
                .as("step 6: the first open, the second not claimed yet").containsExactly("192.168.179.13, Read and"
                    + " write, as " + machine + ":" + place + " (NFS version 4.2, without signing in)",
                    "the local network, Read. Not yet: " + serverName + " is being set, and gets the NFS program first"
                        + " where it lacks it.");
            ServedFolders.settleAll();
            assertThat(serving.written).as("step 6: the minute's look leaves a server alone while it installs").hasSize(2);
            assertThat(unsettledWords(serverName)).as("step 6: nothing wrong").isEmpty();
            serving.hold.countDown();
            settle("step 6");
            assertThat(serving.written).as("step 6: both").hasSize(3).last()
                .isEqualTo(share + export + "192.168.179.0/24 192.168.179.13\n");
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 6: the door lets both in").containsAll(
                List.of("ip saddr 192.168.179.0/24 tcp dport 2049 accept",
                    "ip saddr 192.168.179.13 tcp dport 2049 accept")).endsWith("tcp dport 2049 drop");
            assertThatThrownBy(() -> {
                Row changed = Objects.requireNonNull(Models.get(NfsOpeningModel.class).findById(opening.get(
                    NfsOpeningModel.ID)));
                changed.set(NfsOpeningModel.WRITES, false);
                Models.get(NfsOpeningModel.class).save(changed);
            }).as("step 6: never changed").isInstanceOf(Violations.class);

            // 7. The computers that used it, as its server said at the last look, without an End; and a join that
            //    forgets what they hold says from when it no longer does. In English and Dutch, wide and on a phone.
            serving.clients = List.of(new ServedNfs.Client("192.168.179.13", Instant.parse("2027-01-02T08:12:00Z"),
                "television", Set.of(films)), new ServedNfs.Client("192.168.179.44",
                Instant.parse("2027-01-02T09:00:00Z"), null, Set.of("other")));
            serving.forgets = Set.of(films);
            ServedFolders.settleAll();
            for (String language : List.of("en", "nl")) {
                page.setExtraHTTPHeaders(Map.of("Accept-Language", language));
                navigateToApp(page2);
                waitForHydration();
                photographed(SHOTS, "nfs-2-" + language);
                // Wide, the list of computers stands whole: nothing of it waits past an edge.
                page.waitForCondition(() -> (Boolean) page.evaluate("() => !document.querySelector("
                    + "'pl-scroll-area:has([data-hh-shared-folder-nfs-computers])')"
                    + ".hasAttribute('data-overflow-inline-end')"));
                page.locator(part + " pl-section-header pl-button").first().click();
                page.waitForSelector("hh-nfs-open");
                photographed(SHOTS, "nfs-6-" + language);
            }
            page.setViewportSize(1360, 900);
            page.setExtraHTTPHeaders(Map.of());
            navigateToApp(page2);
            waitForHydration();
            assertThat(page.locator("[data-hh-shared-folder-nfs-computers] pl-table-body pl-table-row")
                .allTextContents()).as("step 7: the computer that used Films, not the other's").singleElement()
                .asString().contains("television").contains("192.168.179.13");
            assertThat(page.locator("[data-hh-shared-folder-nfs-computers] pl-button").count()).as("step 7: no End")
                .isZero();
            assertThat(page.locator("[data-hh-shared-folder-nfs-forgets]").textContent()).as("step 7: forgets")
                .contains("A computer may have to open a folder again when " + serverName + " runs short of memory.");
            serving.forgets = Set.of();

            // 8. Its NFS server refuses what is set (one somebody else runs there): said on the folder and as the one
            //    item of the server, while the SMB address, read back in force, goes on being offered.
            serving.refuseNfs = "this machine's NFS server is not Hohenheim's (/etc/exports); nothing was changed";
            Row second = Models.get(NfsOpeningModel.class).findOf(List.of(filmsId)).getLast();
            String secondCode = openingCode(second, operator);
            assertThat(admin.call("delete", Map.of("code", secondCode)).error()).as("step 8: closed").isFalse();
            assertThat(unsettledWords(serverName)).as("step 8: one item").hasSize(1);
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, filmsId, operator, "By NFS"))
                .as("step 8: why").containsExactly("192.168.179.13, Read and write. Not as set. Why: NFS could not be"
                    + " set as the folders are opened: this machine's NFS server is not Hohenheim's (/etc/exports);"
                    + " nothing was changed");
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, filmsId, operator, "On the local network"))
                .as("step 8: SMB as before").containsExactly("smb://" + machine + "/" + films
                    + ", or by its address smb://192.168.179.10/" + films);
            serving.refuseNfs = null;
            ServedFolders.settleAll();
            assertThat(serving.written).as("step 8: the one opening left").last()
                .isEqualTo(share + export + "- 192.168.179.13\n");
            assertThat(unsettledWords(serverName)).as("step 8: settled").isEmpty();
            serving.refuse = new IllegalStateException("the helper did not answer");
            ServedFolders.settleAll();
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, filmsId, operator, "By NFS"))
                .as("step 8: not claimed open while its server cannot be asked").singleElement().asString()
                .startsWith("192.168.179.13, Read and write. Not as set. Why: ");
            serving.refuse = null;
            ServedFolders.settleAll();
            assertThat(McpCalls.readLinesNamed(SharedFolderModel.MODEL_ID, filmsId, operator, "By NFS"))
                .as("step 8: read back in force, open again").containsExactly("192.168.179.13, Read and write, as "
                    + machine + ":" + place + " (NFS version 4.2, without signing in)");

            // 9. The storage it lies on closes: the folder is withdrawn first, its NFS server goes on answering for
            //    nothing, so a computer hears it is away; open again, it is as it was, under the same number.
            DiskPoolUnmountHook.runBefore(host, host, place.substring(0, place.lastIndexOf("/shared/")));
            assertThat(serving.written).as("step 9: withdrawn").last().isEqualTo("address 192.168.179.10\nnfs 2049\n");
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 9: the computer is let in as before, to"
                + " hear it, and nobody over SMB").isEqualTo(List.of("ip saddr 192.168.179.13 tcp dport 2049 accept",
                    "tcp dport 2049 drop"));
            DiskPoolUnmountHook.runAfterMount(host, host, place.substring(0, place.lastIndexOf("/shared/")));
            assertThat(serving.written).as("step 9: as it was").last()
                .isEqualTo(share + export + "- 192.168.179.13\n");
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 9: the door").isEqualTo(bothDoors);

            // 10. Its delete names who it is open to. A person it is shared with reads nothing of NFS, and the tools
            //     know no such folder or opening for him.
            assertThat(said(SharedFolderParts.admin().deleteConfirmation().forRow(folder, new PanelRequest(
                Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN)), TenantConduits.stubFor(null),
                operator, null)).body())).as("step 10: what goes with the folder").isEqualTo(films + " goes; on its"
                    + " server's own storage its files go with it. It is open by NFS to 192.168.179.13, which lose it at"
                    + " once.");
            String roelEmail = PREFIX + "nfs-roel-" + tag + "@example.org";
            UUID roel = ApiSupport.user(roelEmail, "Roel " + tag);
            String roelCode = Objects.requireNonNull(RecordCodes.codes(UserModel.MODEL_ID, List.of(roel.toString()),
                operator).get(roel.toString()), "step 10: Roel's code");
            assertThat(admin.call("share_set", Map.of("record", filmsCode, "to", roelCode, "access",
                HohenheimCapabilities.FILES_WRITE)).error()).as("step 10: shared with Roel").isFalse();
            assertThat(httpGet(CmsRoutes.subpage(HohenheimSlugs.MANAGE, HohenheimSlugs.SHARED_FOLDERS, filmsId,
                HohenheimSlugs.Tab.SUMMARY).toUrl(), sessionFor(roel).token()).body()).as("step 10: his page")
                .contains("From your computers").doesNotContain("NFS").doesNotContain("192.168.179.13");
            McpHttpSession his = McpCalls.presetSession(server, endpoint, roel, "Roel");
            String openingCode = openingCode(opening, operator);
            assertThat(his.call("nfs_opening_make", Map.of("folder", filmsCode, "addresses", "192.168.179.14"))
                .error()).as("step 10: he opens nothing").isTrue();
            assertThat(his.call("delete", Map.of("code", openingCode)).error()).as("step 10: nor closes").isTrue();
            assertThat(Models.get(NfsOpeningModel.class).findOf(List.of(filmsId))).as("step 10: as it was").hasSize(1);

            // 11. Closed on the page while its server cannot be told: no opening is left here, and the page says it is
            //     still open there; told, it is gone, nothing of NFS is written and its door is down.
            serving.refuseNfs = "nfsd did not stop";
            navigateToApp(page2);
            waitForHydration();
            page.locator(line + " pl-button").click();
            page.waitForSelector("[data-cms-confirm-ok]");
            assertThat(page.locator(dialog).textContent()).as("step 11: what closing does, in its own word")
                .contains("Close this NFS opening?").contains("Computers at 192.168.179.13 reach the folder by NFS no"
                    + " longer, unless another opening names them.").doesNotContain("Delete");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("nfs-close.png")));
            page.locator("[data-cms-confirm-ok]").click();
            page.waitForCondition(() -> Models.get(NfsOpeningModel.class).findOf(List.of(filmsId)).isEmpty());
            navigateToApp(page2);
            waitForHydration();
            assertThat(page.locator("[data-hh-shared-folder-nfs-left]").textContent()).as("step 11: still open there")
                .contains("Still open to 192.168.179.13, as " + serverName + " last said, though it is closed here.")
                .contains("nfsd did not stop");
            serving.refuseNfs = null;
            ServedFolders.settleAll();
            assertThat(serving.written).as("step 11: SMB alone").last().isEqualTo(share);
            assertThat(kernel.chain(WorkloadNetworkPolicy.SERVER_DOOR)).as("step 11: the SMB door").isEqualTo(smbDoor);
            navigateToApp(page2);
            waitForHydration();
            assertThat(page.locator("[data-hh-shared-folder-nfs-left]").count()).as("step 11: gone").isZero();
        } finally {
            page.setViewportSize(1360, 900);
            page.setExtraHTTPHeaders(Map.of());
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            FakeHostVolumes.uninstall();
            local.restore();
        }
    }

    /**
     * Asserts the last state the helper received, its NT hashes withheld from what a failure prints and then compared
     * as a fact of their own.
     */
    private static void assertWritten(FakeServing serving, String step, String expected) {
        String actual = serving.written.getLast();
        assertThat(withheld(actual)).as(step).isEqualTo(withheld(expected));
        assertThat(actual.equals(expected)).as(step + ": with the NT hashes of the very tokens").isTrue();
    }

    /** @return the text with every NT hash in it replaced by a mark */
    private static String withheld(String state) {
        return state.replaceAll("\\b[0-9a-f]{32}\\b", "<nt hash>");
    }

    /**
     * The screens of serving shared folders (board FO183 v4 screens 1, 2, 3, 4 and 8), walked in the browser over the
     * helper's fake: whoever manages the server reads the switch refused while the firewall rules are off, switches it
     * on and reads that Samba installs, then serves; he shares Music with Roel to read in Share, whose dialog stays
     * open on who may open it; Roel reads on his own page of it how he opens it from his computers and nothing of its
     * server's, makes a file password for "laptop" and reads its SMB name and password once, after a reload its name
     * alone, and the server serves that password as his account; the operator reads Roel under "May open it" and takes
     * him away in Share, and Roel's folder is gone from his panel. Each screen is saved under build/shared-folders/.
     */
    @Test
    void whoeverManagesTheServerSwitchesServingOnAndRoelMakesHisFilePassword() throws Exception {
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostFixtures.LocalHostState local = HostFixtures.captureLocal();
        FakeHostVolumes volumes = FakeHostVolumes.install();
        FakeServing serving = new FakeServing();
        serving.hold = new CountDownLatch(1);
        FolderServing.HOSTS.install(row -> serving);
        cleanUp.push(FolderServing.HOSTS::uninstall);
        DestinationKernel kernel = new DestinationKernel().listingChains();
        boolean[] firewall = {false};
        WorkloadNetworkPolicy.overrideForTest(new WorkloadNetworkPolicy(kernel, () -> firewall[0]));
        cleanUp.push(() -> WorkloadNetworkPolicy.overrideForTest(null));
        try {
            AccessContext operator = TenantConduits.operator();
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            int serverId = HostModel.localHostId();
            String serverName = HostModel.nameOf(serverId);
            String serverCode = McpCalls.code(HostModel.MODEL_ID, serverId, operator);
            cleanUp.push(() -> {
                Models.get(HostModel.class).find().where(HostModel.ID.eq(serverId))
                    .assign(HostModel.SERVES_FOLDERS, false).updateAll();
                Row host = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
                host.set(HostModel.LAN_PARENT, null);
                Models.get(HostModel.class).save(host);
                for (Row latch : Models.get(HostAlertLatchModel.class).find()
                        .where(HostAlertLatchModel.SERVER_ID.eq(serverId))
                        .and(HostAlertLatchModel.SUBJECT.eq(ServedFolders.LATCH)).all()) {
                    HardDeletes.row(Models.get(HostAlertLatchModel.class), latch);
                }
            });
            String music = "music-" + tag;
            McpHttpSession.Answer made = admin.call("shared_folder_set", Map.of("server", serverCode, "name", music));
            assertThat(made.error()).as(music + ": " + made.text()).isFalse();
            int musicId = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, music))
                .get(SharedFolderModel.ID);
            cleanUp.push(() -> forgetRow(musicId));
            Row host = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
            host.set(HostModel.LAN_PARENT, "br-" + tag.substring(0, 4));
            Models.get(HostModel.class).save(host);
            Models.get(LocalNetworkModel.class).find().where(LocalNetworkModel.SERVER_ID.eq(serverId))
                .assign(LocalNetworkModel.RANGE, "192.0.2.0/24").assign(LocalNetworkModel.ADDRESS, "192.0.2.10")
                .assign(LocalNetworkModel.READ_AT, Now.instant()).updateAll();
            String serverPage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, serverId,
                RecordOverview.SLUG).toUrl();
            String serve = "[data-hh-serve-folders]";

            // 1. Screen 8: with the server's firewall rules off the switch is refused, saying why and where they are
            //    switched on; nothing is asked of the helper.
            navigateToApp(serverPage);
            waitForHydration();
            assertThat(page.locator(serve + " pl-switch").getAttribute("disabled")).as("step 1: dead switch")
                .isNotNull();
            assertThat(page.locator(serve).textContent()).as("step 1: the refusal in the board's words")
                .contains("Serve shared folders to computers").contains("Not while " + serverName
                    + "'s firewall rules are switched off. They are what keeps these folders to your own networks, so"
                    + " without them Hohenheim serves none.").contains("Switch them on in Settings first.");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("s1-refused.png")).setFullPage(true));

            // 2. Screen 1: with them on it is off, saying where the folders answer and what switching it on installs;
            //    Music's row holds what the disk sweep last measured of it, the page measuring nothing itself.
            firewall[0] = true;
            Path musicFiles = volumes.directoryOf(serverName, SharedFolders.hostPathOf(Objects.requireNonNull(
                Models.get(SharedFolderModel.class).findById(musicId))));
            Files.createDirectories(musicFiles);
            Files.write(musicFiles.resolve("song.flac"), new byte[3 * 1024 * 1024]);
            ObserveInstanceDisk.sweep();
            navigateToApp(serverPage);
            waitForHydration();
            assertThat(page.locator(serve).textContent()).as("step 2: off")
                .contains("Your computers open them as network folders on " + serverName + "'s local network. Never"
                    + " from the internet.")
                .contains("Switching it on installs Samba on " + serverName + ", the program that serves them.");
            String holds = "[data-hh-server-shared-folder='" + musicId + "'] [data-hh-server-shared-folder-holds]";
            assertThat(page.locator("[data-hh-server-shared-folders] pl-table-head").allTextContents().stream()
                .map(String::trim).toList()).as("step 2: the board's columns")
                .containsExactly("Folder", "Lives on", "Used by", "Holds");
            assertThat(page.locator("[data-hh-server-shared-folders] pl-table-head")
                .evaluateAll("heads => heads.map(head => head.getAttribute('column-width'))"))
                .as("step 2: Lives on takes the free width, as the board's columns").isEqualTo(
                    List.of("lg", "fill", "md", "md"));
            assertThat(page.locator(holds).textContent().trim()).as("step 2: what Music holds, as measured")
                .isEqualTo("3 MB");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("s1-off.png")).setFullPage(true));

            // 2b. A measure that cannot say leaves the cell empty, never the number measured before.
            FakeHostVolumes.accounting = FakeHostVolumes.Accounting.OFF;
            try {
                ObserveInstanceDisk.sweep();
            } finally {
                FakeHostVolumes.accounting = FakeHostVolumes.Accounting.ON;
            }
            navigateToApp(serverPage);
            waitForHydration();
            assertThat(page.locator(holds).textContent().trim()).as("step 2b: nothing measured, nothing said")
                .isEmpty();

            // 3. Switched on: while Samba installs the page says so, and nothing is written yet.
            page.locator(serve + " pl-switch").click();
            page.waitForCondition(() -> serves(serverId));
            navigateToApp(serverPage);
            waitForHydration();
            assertThat(page.locator("[data-hh-serve-folders-installing]").textContent().trim())
                .as("step 3: installing").isEqualTo("Installing Samba on " + serverName
                    + ". Its folders answer when that is done.");
            assertThat(serving.written).as("step 3: nothing written while it installs").isEmpty();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("s1-installing.png"))
                .setFullPage(true));

            // 4. Installed: Music is served, and the switch says where alone.
            serving.hold.countDown();
            settle("step 4");
            assertThat(serving.written).as("step 4: Music served, nobody's yet").singleElement().asString()
                .contains("share " + music + " ");
            navigateToApp(serverPage);
            waitForHydration();
            assertThat(page.locator(serve).textContent()).as("step 4: on")
                .contains("Never from the internet.").doesNotContain("installs Samba").doesNotContain("Installing");
            assertThat(page.locator("[data-hh-serve-folders-not-as-set]").count()).as("step 4: as set").isZero();

            // 4b. Screen 8: a write that fails leaves it not as set: the board's warning above the card, and under it
            //     why, as the attention item says it; served again, the warning is gone.
            serving.refuse = new IllegalStateException("smbd did not start with its new settings");
            ServedFolders.settleAll();
            navigateToApp(serverPage);
            waitForHydration();
            assertThat(page.locator("[data-hh-serve-folders-not-as-set]").textContent()).as("step 4b: the warning,"
                    + " its moment as the board writes one: the day in digits and the 24-hour time")
                .containsPattern(Pattern.quote(serverName + " does not serve its shared folders as set, since ")
                    + "\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}(?!:)")
                .contains("What changed since may not be in force: someone a folder was taken away from may still open"
                    + " it, and a folder shared or opened since may not answer yet. No file is touched. Hohenheim tries"
                    + " again every minute.");
            assertThat(page.locator("[data-hh-serve-folders-why]").textContent().trim()).as("step 4b: and why")
                .startsWith("Why: Writing it or reading it back failed").contains("smbd did not start");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("s8-not-as-set.png"))
                .setFullPage(true));
            serving.refuse = null;
            ServedFolders.settleAll();
            navigateToApp(serverPage);
            waitForHydration();
            assertThat(page.locator("[data-hh-serve-folders-not-as-set]").count()).as("step 4b: as set again")
                .isZero();

            // 4c. The SFTP switch beside it, on the page of the server Hohenheim runs on (no board draws it yet): off,
            //     it says what switching it on does, and Music's page says where it is switched on, with the link;
            //     pressed, SFTP answers at once without a restart, its port joining the SSH ban rule; switched off by
            //     the tool, it stops at once. Another server is refused it in words.
            assertThat(HohenheimSftp.switchedOn()).as("step 4c: off, as this suite installs it").isFalse();
            Integer portBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sftp.PORT);
            String bindBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sftp.BIND_ADDRESS);
            int sftpPort;
            try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                sftpPort = probe.getLocalPort();
            }
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, sftpPort);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, "127.0.0.1");
            cleanUp.push(() -> {
                Models.get(HostModel.class).find().where(HostModel.ID.eq(serverId))
                    .assign(HostModel.SERVES_SFTP, null).updateAll();
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, portBefore);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.BIND_ADDRESS, bindBefore);
                HohenheimSftp.startIfEnabled();
            });
            String musicPage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, musicId,
                HohenheimSlugs.Tab.SUMMARY).toUrl();
            navigateToApp(musicPage);
            waitForHydration();
            String notBySftp = "[data-hh-shared-folder-not-by-sftp]";
            assertThat(page.locator(notBySftp).textContent().trim()).as("step 4c: where it is switched on, under"
                    + " From anywhere").isEqualTo("From anywhereNot by SFTP: it is off. That is one switch on "
                    + serverName + "'s page.");
            assertThat(page.locator(notBySftp + " a").getAttribute("href")).as("step 4c: with the link")
                .isEqualTo(serverPage);
            assertThat(page.content()).as("step 4c: never a settings key").doesNotContain("hohenheim.sftp.enabled");
            String sftp = "[data-hh-serve-sftp]";
            navigateToApp(serverPage);
            waitForHydration();
            assertThat(page.locator(sftp).textContent()).as("step 4c: off, what switching it on does")
                .contains("Open shared folders and app files over SFTP")
                .contains("Switching it on makes " + serverName + " answer SFTP on port " + sftpPort
                    + ", from the internet too.");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("s1-sftp-off.png")).setFullPage(true));
            page.locator(sftp + " pl-switch").click();
            page.waitForCondition(() -> HohenheimSftp.server() != null);
            try (Socket answered = new Socket()) {
                answered.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), sftpPort), 2000);
                assertThat(answered.isConnected()).as("step 4c: on, SFTP answers at once").isTrue();
            }
            assertThat(NftService.configuredSshPorts()).as("step 4c: its port joins the SSH ban rule")
                .contains(sftpPort);
            navigateToApp(serverPage);
            waitForHydration();
            assertThat(page.locator(sftp).getAttribute("data-on")).as("step 4c: on").isNotNull();
            assertThat(page.locator("[data-hh-serve-sftp-where]").textContent()).as("step 4c: where it answers")
                .contains("on port " + sftpPort);
            // Board screen 1 (FO183 v5): the Serve switch one large step under the table, the SFTP switch one large
            //    step under it, never two (a carrier form standing in the column between them added a second).
            assertThat(String.valueOf(page.locator("[data-hh-server-shared-folders]").evaluate("part => {"
                    + " const probe = document.createElement('div'); probe.style.height = 'var(--pl-space-lg)';"
                    + " document.body.appendChild(probe); const large = probe.getBoundingClientRect().height;"
                    + " probe.remove(); const table = part.querySelector('pl-table').getBoundingClientRect();"
                    + " const serve = part.querySelector('[data-hh-serve-folders]').getBoundingClientRect();"
                    + " const sftp = part.querySelector('[data-hh-serve-sftp]').getBoundingClientRect();"
                    + " return Math.round(serve.top - table.bottom - large) + ' '"
                    + " + Math.round(sftp.top - serve.bottom - large); }")))
                .as("step 4c: THE ASSERTION, the switches a large step under the table and apart").isEqualTo("0 0");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("s1-sftp-on.png")).setFullPage(true));
            navigateToApp(musicPage);
            waitForHydration();
            assertThat(page.locator(notBySftp).count()).as("step 4c: Music opens from anywhere now").isZero();
            assertThat(page.locator("[data-hh-shared-folder-way='anywhere']").count()).as("step 4c: its way")
                .isEqualTo(1);
            McpHttpSession.Answer sftpOff = admin.call("server_set", Map.of("code", serverCode, "serves_sftp", false));
            assertThat(sftpOff.error()).as("step 4c: " + sftpOff.text()).isFalse();
            page.waitForCondition(() -> HohenheimSftp.server() == null);
            assertThat(catchThrowable(() -> {
                try (Socket refused = new Socket()) {
                    refused.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), sftpPort), 2000);
                }
            })).as("step 4c: off, nothing answers").isInstanceOf(IOException.class);
            assertThat(NftService.configuredSshPorts()).as("step 4c: and its port leaves the ban rule")
                .doesNotContain(sftpPort);
            int other = HostFixtures.admittedDockerHost("sftp-other-" + tag, 1024);
            cleanUp.push(() -> HostFixtures.remove(other));
            // Its page offers no switch, so its tool is refused the argument; a save of any other lane, in words.
            McpHttpSession.Answer otherOn = admin.call("server_set", Map.of("code", McpCalls.code(HostModel.MODEL_ID,
                other, operator), "serves_sftp", true));
            assertThat(otherOn.error()).as("step 4c: another server's tool is refused: " + otherOn.text()).isTrue();
            assertThat(otherOn.text()).as("step 4c: naming the argument").contains("serves_sftp");
            Row otherRow = Objects.requireNonNull(Models.get(HostModel.class).findById(other));
            String otherName = String.valueOf((Object) otherRow.get(HostModel.NAME));
            otherRow.set(HostModel.SERVES_SFTP, true);
            assertThat(catchThrowable(() -> Models.get(HostModel.class).save(otherRow)))
                .as("step 4c: another server's save is refused").isInstanceOfSatisfying(Violations.class,
                    refused -> assertThat(said(refused.all().getFirst().message())).isEqualTo("SFTP runs on the"
                        + " server Hohenheim itself runs on, so it is switched on " + serverName + "'s page, never on "
                        + otherName + "'s."));
            assertThat((Object) Objects.requireNonNull(Models.get(HostModel.class).findById(other))
                .get(HostModel.SERVES_SFTP)).as("step 4c: nothing stored there").isNull();

            // 5. Screen 4: whoever manages the server opens Share on Music's page and shares it with Roel to read; the
            //    dialog stays open on who may open Music now: whoever manages the server, never taken away, then Roel.
            String roelEmail = PREFIX + "roel-screens-" + tag + "@example.org";
            UUID roel = ApiSupport.user(roelEmail, "Roel " + tag);
            String operatorsPage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SHARED_FOLDERS, musicId,
                HohenheimSlugs.Tab.SUMMARY).toUrl();
            String dialog = ".pl-alertdialog-modal[data-open]";
            String openers = dialog + " [data-hh-share-folder-opener]";
            navigateToApp(operatorsPage);
            waitForHydration();
            assertThat(page.locator("[data-hh-shared-folder-may-open-words]").textContent().trim())
                .as("step 5: alone").isEqualTo("Only whoever manages " + serverName + ".");
            page.locator("[data-hh-shared-folder-may-open] pl-button").click();
            page.waitForSelector(dialog + " [data-hh-share-folder-person]");
            // The view's own words (t()) arrive with the translation bundle's batched miss, after its first paint: the
            // confirm dialog names its input view at runtime under no template set (zenit-cms confirm-dialog).
            page.waitForCondition(() -> page.locator(dialog).textContent().contains("Each person signs in"));
            assertThat(page.locator(dialog).textContent()).as("step 5: the dialog in the board's words")
                .contains("Share " + music).contains("Shared folder on " + serverName).contains("Person")
                .contains("Opens and copies files, never changes one.").contains("Adds, changes and deletes files.")
                .contains("Who may open " + music).contains("Whoever manages " + serverName)
                .contains("Each person signs in with a file password of their own. Take away ends at once whatever"
                    + " that person has open in " + music + ".").contains("Close");
            assertThat(page.locator(dialog + " [data-hh-share-folder-opener] pl-list-item-title").getAttribute(
                "variant")).as("step 5: names at the body's weight").isEqualTo("sentence");
            Locator close = page.locator(dialog + " pl-button[data-cms-confirm-done]");
            assertThat(close.getAttribute("variant")).as("step 5: Close is quiet").isEqualTo("ghost");
            assertThat(close.getAttribute("class")).as("step 5: at the footer's start").contains("cms-action-input-done");
            assertThat(page.locator(dialog + " [data-hh-share-folder-take-away]").count())
                .as("step 5: whoever manages it is never taken away").isZero();
            page.locator(dialog + " [data-hh-share-folder-person] input").fill(roelEmail);
            page.locator(dialog + " [data-hh-share-folder-share]").click();
            page.waitForCondition(() -> page.locator(openers).count() == 2);
            // Take away is the view's own word (t()): the first row offering one waits for the translation bundle.
            page.waitForCondition(() -> page.locator(openers).last().textContent().contains("Take away"));
            page.waitForCondition(() -> page.locator(dialog + " [data-hh-share-folder-person] input").inputValue()
                .isEmpty());
            assertThat(page.locator(openers).count()).as("step 5: Person drawn empty again, Roel's row there")
                .isEqualTo(2);
            assertThat(page.locator(openers).allTextContents()).as("step 5: Roel may read, and may be taken away")
                .satisfiesExactly(
                    manager -> assertThat(manager).contains("Whoever manages " + serverName).contains("Read and write")
                        .doesNotContain("Take away"),
                    person -> assertThat(person).contains("Roel " + tag).contains("Read").contains("Take away")
                        .doesNotContain("write"));
            // The dialog ends above a standing toast and scrolls meanwhile (plumage m.modal-foot-room): measured once
            // the toast is closed.
            String sharedToast = "pl-toast[data-flash-toast][open]";
            waitForSelector(sharedToast);
            page.locator(sharedToast + " > button.close").click();
            waitForHidden(sharedToast);
            Object noteStep = page.locator(dialog + " [data-cms-action-input-note]").evaluate("note => {"
                + " const probe = document.createElement('div'); probe.style.height = 'var(--pl-space-lg)';"
                + " note.parentElement.appendChild(probe); const large = probe.getBoundingClientRect().height;"
                + " probe.remove(); return Math.round(note.getBoundingClientRect().top"
                + " - note.previousElementSibling.getBoundingClientRect().bottom - large); }");
            assertThat(((Number) noteStep).intValue()).as("step 5: the closing note a large step under the list")
                .isZero();
            // Close stands under the note by the dialog footer's own step alone: no gap of the form's, and none of
            // the empty summary's (the board draws its own panel a large step; plumage's every dialog an extra-large).
            Object closeStep = page.locator(dialog + " [data-cms-action-input-note]").evaluate("note => {"
                + " const footer = note.closest('form').querySelector('pl-alert-dialog-footer');"
                + " return Math.round(footer.querySelector('[data-cms-confirm-done]').getBoundingClientRect().top"
                + " - note.getBoundingClientRect().bottom - parseFloat(getComputedStyle(footer).marginTop)); }");
            assertThat(((Number) closeStep).intValue()).as("step 5: Close the dialog footer's own step under the note")
                .isZero();
            assertThat(page.locator(dialog + " [data-cms-confirm-close]").count()).as("step 5: no X: Close closes it")
                .isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("s4-shared.png")).setFullPage(true));
            page.locator(dialog + " [data-cms-confirm-done]").click();
            page.waitForCondition(() -> page.locator(dialog).count() == 0);

            // 6. Screen 2 as Roel reads it: the address on the local network, how he signs in and who may open it,
            //    nothing of its server's (where it lives, its apps, its group).
            String roelSession = sessionFor(roel).token();
            String roelsPage = CmsRoutes.subpage(HohenheimSlugs.MANAGE, HohenheimSlugs.SHARED_FOLDERS, musicId,
                HohenheimSlugs.Tab.SUMMARY).toUrl();
            navigateToAppAs(roelsPage, roelSession);
            waitForHydration();
            String part = page.locator("[data-hh-shared-folder-computers-part]").textContent();
            String machine = Objects.requireNonNull(MachineName.reportedFirstLabel(), "step 6: the machine's name")
                .toLowerCase(Locale.ROOT);
            assertThat(part).as("step 6: from his computers, by the machine's name and its address")
                .contains("From your computers").contains("On the local network")
                .contains("smb://" + machine + "/" + music).contains("\\\\" + machine + "\\" + music)
                .contains("in Windows, or by its address smb://192.0.2.10/" + music)
                .contains("With a file password, one for each computer.").contains("Make a file password")
                .contains("Whoever manages " + serverName + ", and Roel " + tag + " (Read).");
            if (!machine.equals(serverName.toLowerCase(Locale.ROOT))) {
                assertThat(part).as("step 6: never by the server row's label").doesNotContain("smb://"
                    + serverName.toLowerCase(Locale.ROOT) + "/");
            }
            assertThat(page.locator("[data-hh-shared-folder-facts], [data-hh-shared-folder-uses],"
                + " [data-hh-shared-folder-files]").count()).as("step 6: nothing of its server's").isZero();
            assertThat(page.locator("[data-hh-shared-folder-may-open] pl-button").count())
                .as("step 6: Share is offered to whoever manages the server alone").isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("s2-roel.png")).setFullPage(true));

            // 6b. Through his assistant he shares Music on with Mira: refused in words saying who alone shares it,
            //     never "not found" for a folder he sees, and no grant is written; signed in himself and asking over
            //     Music itself, the same refusal in the same words, in Dutch too. Read on a folder never shares it on.
            McpHttpSession roels = McpCalls.presetSession(server, endpoint, roel, "Roel " + tag);
            String miraEmail = PREFIX + "mira-screens-" + tag + "@example.org";
            ApiSupport.user(miraEmail, "Mira " + tag);
            String musicCode = McpCalls.code(SharedFolderModel.MODEL_ID, musicId, operator);
            McpHttpSession.Answer sharedOn = roels.call("share_set", Map.of("record", musicCode, "to", miraEmail,
                "access", HohenheimCapabilities.FILES_READ));
            assertThat(sharedOn.error()).as("step 6b: refused: " + sharedOn.text()).isTrue();
            assertThat(sharedOn.text()).as("step 6b: THE ASSERTION, in words that are true")
                .isEqualTo("Refused (forbidden): Only whoever manages " + serverName + " shares this folder.");
            Throwable roelShares = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(
                    SharingOperations.SHARE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(AccessContext.of(TenantConduits.stubFor(new UserPrincipal(roel, "Roel " + tag))))
                .subjects(List.of(GrantMatrixOperations.SharedRecord.of(SharedFolderModel.MODEL_ID,
                    String.valueOf(musicId))))
                .form(Map.of("to", miraEmail, "access", HohenheimCapabilities.FILES_READ))));
            assertThat(roelShares).as("step 6b: signed in, refused").isInstanceOfSatisfying(DomainRefusal.class,
                refused -> assertThat(List.of(refused.reason().code(), said(refused.shown()),
                        refused.shown().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver())))
                    .as("step 6b: forbidden, in its words, en and nl (" + refused.getMessage() + ")")
                    .containsExactly("FORBIDDEN", "Only whoever manages " + serverName + " shares this folder.",
                        "Alleen wie " + serverName + " beheert, deelt deze map."));
            assertThat(DeleteImpact.folderSharedWith(musicId)).as("step 6b: no grant written")
                .containsExactly("Roel " + tag);

            // 7. Screen 3: he makes a file password for "laptop", Read (what he holds), and reads its SMB name and
            //    password once; the server serves it as his account, reading Music.
            page.locator("[data-hh-shared-folder-sign-in] pl-button").click();
            page.waitForSelector(dialog + " pl-input[name='computer']");
            // The view's own words (t()) arrive with the translation bundle's batched miss, after its first paint.
            page.waitForCondition(() -> page.locator(dialog).textContent().contains("It opens every shared folder"));
            assertThat(page.locator(dialog).textContent()).as("step 7: the form")
                .contains("Make a file password").contains("For Roel " + tag + ", on one computer")
                .contains("Name of the computer").contains("It may")
                .contains("It can never change or delete a file.")
                .contains("It adds, changes and deletes files, where you may.")
                .contains("It opens every shared folder you may open.")
                // The fields' help is the assistant's description of each argument, never drawn under its name.
                .doesNotContain("your file passwords are listed by it").doesNotContain("What it may do with the files");
            assertThat(page.locator(dialog + " pl-button[data-cms-confirm-cancel]").getAttribute("variant"))
                .as("step 7: Cancel is quiet").isEqualTo("ghost");
            assertThat(page.locator(dialog + " [data-cms-action-input-lead-words]").textContent().trim())
                .as("step 7: for whom, under the title").isEqualTo("For Roel " + tag + ", on one computer");
            assertThat(page.locator(dialog + " [data-cms-action-input-lead] pl-button").allTextContents().stream()
                .map(String::trim).toList()).as("step 7: the primary first, then Cancel, at the footer's start")
                .containsExactly("Make the password", "Cancel");
            assertThat(page.locator(dialog + " pl-field[data-path='may']").getAttribute("required"))
                .as("step 7: It may carries no required mark, as the board draws it").isNull();
            assertThat(page.locator("[data-hh-shared-folder-sign-in] pl-tooltip").count())
                .as("step 7: Make a file password carries no tooltip").isZero();
            assertThat(page.locator(dialog + " [data-cms-confirm-close]").count())
                .as("step 7: no X beside the title: Cancel closes it, as the board draws it").isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("s3-form.png")).setFullPage(true));
            page.locator(dialog + " pl-input[name='computer'] input").fill("laptop");
            page.locator(dialog + " pl-button[data-cms-confirm-ok]").click();
            // The password dialog draws its content in the page's modal layer: its own element stays without a box.
            String passwordShown = ".pl-dialog-modal[data-open]";
            page.waitForSelector(passwordShown + " [data-hh-file-password-name]");
            Row key = Models.get(ApiKeyModel.class).find().where(ApiKeyModel.USER_ID.eq(roel))
                .and(ApiKeyModel.LABEL.eq("laptop")).first();
            assertThat(key).as("step 7: his key").isNotNull();
            String name = FilePasswords.accountName(String.valueOf((Object) Objects.requireNonNull(key)
                .get(ApiKeyModel.PREFIX)));
            String shown = page.locator(passwordShown).textContent();
            assertThat(shown).as("step 7: shown once").contains("File password for laptop").contains("Read")
                .contains("The first time laptop opens a folder it asks for a name and a password. Type these two.");
            assertThat(page.locator("[data-hh-file-password-name]").getAttribute("value")).as("step 7: the name")
                .isEqualTo(name);
            assertThat(page.locator("[data-hh-file-password-value]").getAttribute("value"))
                .as("step 7: the password").startsWith("znit_");
            assertThat(page.locator(passwordShown + " .pl-close-btn").count())
                .as("step 7: shown once with Done alone, no X").isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("s3-shown.png")).setFullPage(true));
            ServedFolders.settleAll();
            assertThat(serving.written.getLast()).as("step 7: served as his account, reading Music")
                .contains("account " + name + " ");
            assertThat(Arrays.stream(serving.written.getLast().split("\n"))
                    .filter(line -> line.startsWith("share " + music + " ")).toList())
                .as("step 7: Music opened by his account").singleElement().asString().contains(" " + name);

            // 7b. Through the assistant's tool, with a key, whoever manages the server is told where he makes one
            //     himself (a key never makes a key carrying access to records): Music's page by its code and address,
            //     and no key is written.
            McpHttpSession.Answer desk = admin.call("file_password_make", Map.of("folder", musicCode,
                "computer", "desk", "may", "read"));
            assertRefused(desk, "step 7b", "A key never makes a file password: only someone signed in themselves"
                + " gives one access to folders. Make it on " + music + "'s page (" + musicCode
                + ") with Make a file password: ");
            assertThat(desk.text()).as("step 7b: its page's address").contains(operatorsPage);
            assertThat(Models.get(ApiKeyModel.class).find()
                .where(ApiKeyModel.USER_ID.eq(TenantConduits.operatorUser().get(UserModel.ID)))
                .and(ApiKeyModel.LABEL.eq("desk")).count()).as("step 7b: no key written").isZero();

            // 8. After a reload the password is never shown again; its name is, under Sign in.
            navigateToAppAs(roelsPage, roelSession);
            waitForHydration();
            assertThat(page.locator("[data-hh-file-password-made]").count()).as("step 8: gone").isZero();
            assertThat(page.locator("[data-hh-shared-folder-password]").allTextContents()).as("step 8: its name")
                .containsExactly("laptop: over SMB as " + name);
            assertThat(page.content()).as("step 8: the password never").doesNotContain("znit_");

            // 9. Whoever manages the server reads Roel under "May open it" on the folder's page, and takes it away in
            //    Share: the dialog stays open on whoever manages the server alone, and so does the page once it closes.
            navigateToApp(operatorsPage);
            waitForHydration();
            assertThat(page.locator("[data-hh-shared-folder-may-open-words]").textContent()).as("step 9: Roel may")
                .contains("Whoever manages " + serverName + ", and Roel " + tag + " (Read).");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("s2-operator.png")).setFullPage(true));
            page.locator("[data-hh-shared-folder-may-open] pl-button").click();
            page.waitForSelector(dialog + " [data-hh-share-folder-take-away]");
            page.locator(dialog + " [data-hh-share-folder-take-away]").click();
            page.waitForCondition(() -> page.locator(openers).count() == 1);
            assertThat(page.locator(openers).textContent()).as("step 9: whoever manages it alone")
                .contains("Whoever manages " + serverName);
            page.locator(dialog + " [data-cms-confirm-done]").click();
            page.waitForCondition(() -> page.locator(dialog).count() == 0);
            navigateToApp(operatorsPage);
            waitForHydration();
            assertThat(page.locator("[data-hh-shared-folder-may-open-words]").textContent().trim()).as("step 9: alone")
                .isEqualTo("Only whoever manages " + serverName + ".");

            // 10. Roel no longer reads the folder: not in his list, not at its address.
            assertThat(httpGet(roelsPage, roelSession).body()).as("step 10: its page")
                .doesNotContain("data-hh-shared-folder-computers-part");
            assertThat(httpGet("/" + HohenheimSlugs.MANAGE + "/" + HohenheimSlugs.SHARED_FOLDERS, roelSession).body())
                .as("step 10: his list").doesNotContain(music);
        } finally {
            serving.hold.countDown();
            serving.refuse = null;
            settle("cleanup");
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            FakeHostVolumes.uninstall();
            local.restore();
        }
    }

    /** @return an NFS opening's short code, "NF3" */
    private static String openingCode(Row opening, AccessContext reader) {
        String id = String.valueOf((Object) opening.get(NfsOpeningModel.ID));
        return Objects.requireNonNull(RecordCodes.codes(NfsOpeningModel.MODEL_ID, List.of(id), reader).get(id), id);
    }

    /** @return whether the server is switched to serve its shared folders, as stored */
    private static boolean serves(int serverId) {
        return Boolean.TRUE.equals(Objects.requireNonNull(Models.get(HostModel.class).findById(serverId))
            .get(HostModel.SERVES_FOLDERS));
    }

    /** @return the server's served-folders attention items as "title | the detail's first word", in English */
    private static List<String> unsettledWords(String serverName) {
        List<AttentionItem> items = new ArrayList<>();
        HostAttention.servedFoldersUnsettled(items);
        return items.stream().map(item -> said(item.title()) + " | " + said(Objects.requireNonNull(item.detail()))
            .split(" ")[0]).filter(line -> line.startsWith(serverName + " ")).toList();
    }

    private static String said(Microcopy words) {
        return saidIn("en", words);
    }

    private static String saidIn(String language, Microcopy words) {
        return words.resolve(LocaleChain.ofTags(language), Zenit.getMessageResolver());
    }

    /**
     * The helper's files-serve arm of a server, kept in memory: a write takes the whole state and closes every share
     * whose accounts shrank or that went, by the rule the arm closes by, and takes away whatever was foreign but what
     * is stubborn; a read answers what is in force, the accounts numbered from the helper's window and without their
     * hashes, with what is foreign; what is opened by NFS is kept and answered beside it, its computers as the journey
     * names them.
     */
    private static final class FakeServing implements FolderServing {

        final List<String> calls = new ArrayList<>();
        final List<String> written = new ArrayList<>();
        final List<List<String>> closed = new ArrayList<>();
        /** While set and not released, an install waits for it: what the page shows while Samba installs. */
        volatile CountDownLatch hold;
        /**
         * While set, every write and every read fails with it: a server that does not serve its folders as set, even
         * where nothing changed since the last write.
         */
        volatile RuntimeException refuse;
        /** What a read names in force that the helper did not write (Debian's smb.conf and its sections). */
        volatile List<String> foreign = List.of();
        /** What of it a write does not take away. */
        volatile List<String> stubborn = List.of();
        /** While set, what a write opens by NFS is refused with it, Samba set all the same. */
        volatile String refuseNfs;
        /** The computers its NFS server says are connected. */
        volatile List<ServedNfs.Client> clients = List.of();
        /** The folders on a join that forgets what computers hold of it. */
        volatile Set<String> forgets = Set.of();
        private final Map<String, Integer> numbers = new LinkedHashMap<>();
        private ServedState inForce = ServedState.NOTHING;
        /** Where the VPN's devices arrive, as the machine's client says it; null while it says nothing. */
        volatile WorkloadNetworkPolicy.Through through;

        @Override
        public WorkloadNetworkPolicy.Through vpnThrough() {
            return this.through;
        }

        @Override
        public synchronized FolderServing.Written write(ServedState state) {
            this.calls.add("write");
            if (this.refuse != null) {
                throw this.refuse;
            }
            this.written.add(state.text());
            List<String> shrunk = this.inForce.shrunkIn(state);
            this.closed.add(shrunk);
            List<ServedState.Account> accounts = new ArrayList<>();
            for (ServedState.Account account : state.accounts()) {
                int number = this.numbers.computeIfAbsent(account.name(), ignored -> 9001 + this.numbers.size());
                accounts.add(new ServedState.Account(account.name(), number, null, account.groups()));
            }
            ServedNfs opened = this.refuseNfs == null ? state.nfs() : this.inForce.nfs();
            this.inForce = (state.serves() ? new ServedState(state.port(), state.addresses(), List.of(),
                state.shares(), accounts) : new ServedState(null, List.of(), List.of(), List.of(), accounts))
                .with(opened);
            this.foreign = this.stubborn;
            return new FolderServing.Written(shrunk, this.refuseNfs);
        }

        @Override
        public synchronized ServedState read() {
            this.calls.add("read");
            if (this.refuse != null) {
                throw this.refuse;
            }
            ServedNfs opened = this.inForce.nfs();
            return new ServedState(this.inForce.port(), this.inForce.addresses(), this.inForce.ranges(),
                this.inForce.shares(), this.inForce.accounts(), this.foreign).with(opened.port() == null
                ? ServedNfs.NONE : new ServedNfs(opened.port(), opened.addresses(), opened.exports(), List.of(),
                    this.clients, this.forgets));
        }

        @Override
        public ServerProgramInstall.Done install(List<String> commands) {
            synchronized (this) {
                this.calls.add("install");
            }
            try {
                if (this.hold != null && !this.hold.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the install was never released");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            List<ServerProgramInstall.Outcome> outcomes = new ArrayList<>();
            for (String command : commands) {
                outcomes.add(new ServerProgramInstall.Outcome(Objects.requireNonNull(ServerPrograms.byCommand(
                    command)), ServerProgramInstall.Said.PRESENT, ""));
            }
            return new ServerProgramInstall.Done(outcomes, null, false);
        }
    }

    /** Sets the stored connection's route as a round would have left it, without a round. */
    private static void route(Object server, Object host, Object peer, Object scoped) {
        Models.get(VpnConnectionModel.class).find().where(VpnConnectionModel.ID.eq(VpnConnectionModel.SINGLETON_ID))
            .assign(VpnConnectionModel.LAN_SERVER, (Integer) server).assign(VpnConnectionModel.LAN_HOST, (Integer) host)
            .assign(VpnConnectionModel.LAN_PEER, (String) peer).assign(VpnConnectionModel.LAN_SCOPED, (String) scoped)
            .updateAll();
    }

    /** Waits for the mounts and unmounts a save or removal handed to the background. */
    private static void settle(String step) {
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(10))).as(step + ": the background settled")
            .isTrue();
    }

    /** @return since when the folder is away, null while it is there */
    private static Object awaySince(int folderId) {
        return Objects.requireNonNull(Models.get(SharedFolderModel.class).findById(folderId))
            .get(SharedFolderModel.AWAY_SINCE);
    }

    /** @return an NFS folder of that machine made on the server and mounted, removed at the end */
    private static int remoteFolder(McpHttpSession admin, String serverCode, int serverId, String name,
                                    String machine, Deque<Runnable> cleanUp) {
        McpHttpSession.Answer made = admin.call("shared_folder_set", Map.of("server", serverCode, "name", name,
            "remote_kind", "nfs", "remote_address", machine, "remote_path", "/volume1/" + name));
        assertThat(made.error()).as(name + ": " + made.text()).isFalse();
        settle(name);
        int id = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, name))
            .get(SharedFolderModel.ID);
        cleanUp.push(() -> forgetRow(id));
        return id;
    }

    /** Removes a folder's row and its uses, if a step left it. */
    private static void forgetRow(int folderId) {
        HardDeletes.where(Models.get(SharedFolderUseModel.class), SharedFolderUseModel.FOLDER_ID.eq(folderId));
        HardDeletes.byId(Models.get(SharedFolderModel.class), folderId);
    }

    /** @return a stopped system container on that server, privileged or not, removed at the end */
    private static int systemContainer(Deque<Runnable> cleanUp, String name, int serverId, boolean privileged) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        Map.of(InstanceModel.NAME.getName(), PREFIX + name, InstanceModel.KIND.getName(), SystemContainerKind.ID
                .toString(), InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(Map.of("image", "debian/12",
                SystemContainerKind.PRIVILEGED_FLAG.getName(), privileged)),
            InstanceModel.STATUS.getName(), InstanceModel.STATUS_STOPPED, InstanceModel.HOST_ID.getName(), serverId)
            .forEach(row::set);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        cleanUp.push(() -> {
            HardDeletes.where(Models.get(SharedFolderUseModel.class), SharedFolderUseModel.INSTANCE_ID.eq(id));
            HardDeletes.byId(Models.get(InstanceModel.class), id);
        });
        return id;
    }

    /** @return a system container's spec of an app, with the folders its workload mounts */
    private static InstanceSpec guest(String name, int appId, ContainerHardening.Profile profile) {
        return InstanceSpec.builder(PREFIX + name, "debian/12", ResourceLimits.none(), profile,
            OwnerLabels.of(InstanceModel.MODEL_ID, appId)).binds(InstanceVolumes.workloadMounts(appId)).build();
    }

    /** The account's own session, as a page or a tool call of it reads. */
    private static AccessContext holder(UUID account) {
        return AccessContext.detached(new UserPrincipal(account, "user-" + account));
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

    /**
     * @return one call of the helper's volume-repair arm as it prints it: these counts, a link and an entry anyone may
     *         change each call, and the lines after them (where it goes on, a top folder left alone, an example)
     */
    private static HostShell.Result walked(long elsewhere, long walked, long entries, long groups, long modes,
                                           long acls, String... more) {
        StringBuilder text = new StringBuilder("@@acls " + acls + "\n@@elsewhere " + elsewhere + "\n@@entries "
            + entries + "\n@@groups " + groups + "\n@@links 1\n@@modes " + modes + "\n@@other 0\n@@walked " + walked
            + "\n@@world 1\n@@drives 1\n");
        for (String line : more) {
            text.append(line).append('\n');
        }
        return new HostShell.Result(0, text.toString());
    }

    /** @return a path or name as the helper prints it: its bytes in hex */
    private static String hex(String text) {
        return HexFormat.of().formatHex(text.getBytes(StandardCharsets.UTF_8));
    }

    /** @return what Needs attention says of the folder's refused apps, title and words, then the app's alert's state */
    private static List<String> refusals(int folderId, int app) {
        List<String> said = new ArrayList<>();
        for (AttentionItem item : AttentionCollector.collect()) {
            if ("shared_folder_refused".equals(item.title().key())) {
                said.add(english(item.title()));
                said.add(english(Objects.requireNonNull(item.detail())));
            }
        }
        Row folder = Objects.requireNonNull(Models.get(SharedFolderModel.class).findById(folderId));
        said.add(String.valueOf(HostAlerts.of(Objects.requireNonNull(SharedFolders.serverOf(folder)))
            .judged("folder-access:" + folderId + ":" + app)));
        return said;
    }

    /** @return the walks the fake host was asked for, in order */
    private static List<String> walks() {
        return FakeHostVolumes.SEEN.stream().filter(seen -> seen.startsWith("walk ")).toList();
    }

    private static String english(Microcopy words) {
        return words.resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver());
    }

    /** @return the run a repair through shared_folder_set started, once it ended */
    private static OperationRun repairRun(McpHttpSession admin, String folderCode, int folderId, String top,
                                          boolean close, String step) {
        return repairRun(admin, folderCode, folderId, top, close, null, step);
    }

    /** @return the run a repair through shared_folder_set started, closing despite these apps, once it ended */
    private static OperationRun repairRun(McpHttpSession admin, String folderCode, int folderId, String top,
                                          boolean close, String despite, String step) {
        long before = runsOf(folderId).stream().mapToLong(OperationRun::id).max().orElse(0L);
        Map<String, Object> arguments = new LinkedHashMap<>(Map.of("code", folderCode, "repair_access", "run", "top",
            top, "close_to_others", close));
        if (despite != null) {
            arguments.put("close_despite", despite);
        }
        McpHttpSession.Answer started = admin.call("shared_folder_set", arguments);
        assertThat(started.error()).as(step + ": " + started.text()).isFalse();
        return Poll.value(step + ": the repair's run ends", Duration.ofSeconds(30), Duration.ofMillis(100),
            () -> runsOf(folderId).stream().filter(run -> run.id() > before && run.status().isTerminal()).findFirst()
                .orElse(null));
    }

    private static List<OperationRun> runsOf(int folderId) {
        return OperationRuns.recentFor(SharedFolderParts.FOLDER, String.valueOf(folderId), 5,
            TenantConduits.operator());
    }
}
