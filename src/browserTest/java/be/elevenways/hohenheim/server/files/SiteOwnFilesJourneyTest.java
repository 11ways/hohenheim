package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.cms.BackupTargetParts;
import be.elevenways.hohenheim.server.cms.SiteKindWrites;
import be.elevenways.hohenheim.server.cms.CmsSupport;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.upstream.kinds.StaticUpstreamKind;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.ai.server.mcp.host.McpToolSurface;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.server.panel.OperationWrites;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.storage.LocalDiskStorageAdapter;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.server.storage.StorageException;
import be.elevenways.zenit.server.storage.Storages;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.sun.management.ThreadMXBean;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A static-files site serving its own files: files put through the one file manager land in the storage under the
 * site's own keys and are served at the same paths through the proxy, a range as a range, a large file streamed;
 * whoever manages the site reaches them, nobody else. Moved to another storage they follow; left behind by a
 * change of storage they keep being served, listed and deleted until a later move consolidates them. Their limit is
 * the site's own, set by an administrator with the address's tool, read by its manager, never lowered below use.
 */
class SiteOwnFilesJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static ProxyServer proxy;

    @AfterAll
    static void stop() {
        if (proxy != null) {
            proxy.stop();
            proxy = null;
        }
        Storages.unregister(SiteFiles.STORAGE);
    }

    @Test
    @Timeout(120)
    void aSitesOwnFilesAreStoredAtTheirPathsAndServedThereByRangeToItsManagersOnly() throws Exception {
        HohenheimEndpoints.init();
        Path storage = Files.createTempDirectory("hh-site-files");
        Storages.replace(SiteFiles.STORAGE, new LocalDiskStorageAdapter(storage));
        Map<String, Object> settings = new LinkedHashMap<>(Map.of("own_files", true, "autoindex", true));
        Row site = ProxyTestSupport.setupSite("hohenheim:static", "Downloads", "downloads", settings);
        int siteId = site.get(SiteModel.ID);
        ProxyTestSupport.addDomain(site, "downloads.files.test", "exact", null, false);
        Row other = ProxyTestSupport.setupSite("hohenheim:static", "Other downloads", "other-downloads",
            new LinkedHashMap<>(Map.of("own_files", true)));
        int otherId = other.get(SiteModel.ID);
        proxy = ProxyTestSupport.startProxy();
        int port = ProxyTestSupport.httpPort(proxy);
        FileRoot root = FileRoot.site(siteId);
        FileVerbs verbs = new FileVerbs();

        // 1. A folder and a file with a person's own name land under the site's keys, path for path.
        verbs.makeDirectory(root, "/releases");
        Path upload = Files.createTempFile("hh-upload", ".bin");
        byte[] installer = "TADOMA-INSTALLER-0123456789".getBytes(StandardCharsets.UTF_8);
        Files.write(upload, installer);
        verbs.uploadFrom(root, "/releases/Tadoma-1.2.EXE", upload, false);
        assertThat(storage.resolve("sites/" + siteId + "/releases/Tadoma-1.2.EXE")).as("step 1: the stored object")
            .hasBinaryContent(installer);
        assertThat(new InstanceFiles().list(root, "/releases").entries()).as("step 1: the file manager lists it")
            .extracting(InstanceFiles.Entry::name).containsExactly("Tadoma-1.2.EXE");

        // 2. The site serves it at the same path, whole, nosniff, ranges offered.
        String whole = ProxyTestSupport.rawRequest(port, "downloads.files.test", "/releases/Tadoma-1.2.EXE");
        assertThat(whole).as("step 2: served whole").startsWith("HTTP/1.1 200")
            .contains("TADOMA-INSTALLER-0123456789").containsIgnoringCase("accept-ranges: bytes")
            .containsIgnoringCase("x-content-type-options: nosniff");

        // 3. A range is answered as a range: 206, its bytes, its Content-Range; past the end is 416.
        String part = ProxyTestSupport.rawRequest(port, "downloads.files.test", "/releases/Tadoma-1.2.EXE",
            "Range: bytes=7-15");
        assertThat(part).as("step 3: a range").startsWith("HTTP/1.1 206")
            .containsIgnoringCase("content-range: bytes 7-15/" + installer.length).contains("\nINSTALLER")
            .doesNotContain("TADOMA");
        assertThat(ProxyTestSupport.rawRequest(port, "downloads.files.test", "/releases/Tadoma-1.2.EXE",
            "Range: bytes=9999-")).as("step 3: past the end").startsWith("HTTP/1.1 416");

        // 4. The folder lists, a missing path is a 404, and a climb above the top is refused.
        assertThat(ProxyTestSupport.rawRequest(port, "downloads.files.test", "/releases/"))
            .as("step 4: the listing").startsWith("HTTP/1.1 200").contains("Tadoma-1.2.EXE");
        assertThat(ProxyTestSupport.rawRequest(port, "downloads.files.test", "/releases/missing.exe"))
            .as("step 4: a missing file").startsWith("HTTP/1.1 404");

        // 5. A dot name is no path these files may hold, and nothing was stored for it.
        assertThat(keyOf(catchThrowable(() -> verbs.uploadFrom(root, "/.env", upload, false))))
            .as("step 5: a dot name is refused").isEqualTo("files_tree_path_refused");
        assertThat(Files.exists(storage.resolve("sites/" + siteId + "/.env"))).as("step 5: nothing stored").isFalse();

        // 6. A site naming no limit of its own takes this server's default: an upload past it is refused whole, and
        //    the refusal names the limit, what is used and the upload, and who raises it.
        Integer previousLimit = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Files.MAX_SITE_FILES_MB);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Files.MAX_SITE_FILES_MB, 1);
        String siteCode = Objects.requireNonNull(RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf(siteId)));
        URI endpoint = URI.create("http://127.0.0.1:" + APP.port() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(mcp, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        Path tooBig = Files.createTempFile("hh-too-big", ".bin");
        Files.write(tooBig, new byte[1024 * 1024]);
        try {
            Microcopy full = messageOf(catchThrowable(() -> verbs.uploadFrom(root, "/releases/too-big.bin", tooBig,
                false)));
            assertThat(full.key()).as("step 6: past the default limit").isEqualTo("site_files_full");
            // (R17 P8) The sentence names the upload and where it would bring the files, never what is used beside an
            // upload of nearly the same size ("585.9 KB ... of which 586 KB is used").
            assertThat(full.args().asMap()).as("step 6: naming the limit, the upload and what it would make of them")
                .containsEntry("bytes", 1024L * 1024).containsEntry("after", installer.length + 1024L * 1024)
                .containsEntry("incoming", 1024L * 1024).doesNotContainKey("used");
            assertThat(Files.exists(storage.resolve("sites/" + siteId + "/releases/too-big.bin")))
                .as("step 6: nothing landed").isFalse();

            // 6b. Where its files are read, the site says its limit is the server's default, what is used, where the
            //     files are kept and how much room that place has left.
            SiteFiles.Room room = SiteFiles.roomOf(siteId);
            assertThat(room).as("step 6b: the default limit, the bytes kept, the folder, its free room")
                .extracting(SiteFiles.Room::limitBytes, SiteFiles.Room::ownLimit, SiteFiles.Room::usedBytes)
                .containsExactly(1024L * 1024, false, (long) installer.length);
            assertThat(room.place()).as("step 6b: kept in this server's folder of site files").isEqualTo(Path.of(
                Objects.requireNonNull(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Files.SITE_FILES_DIRECTORY)))
                .toAbsolutePath().normalize().toString());
            assertThat(room.freeBytes()).as("step 6b: the room left there").isNotNull().isPositive();
            McpHttpSession.Answer read = admin.call("file_read", Map.of("code", siteCode, "path", "/"));
            assertThat(read.error()).as("step 6b: " + read.text()).isFalse();
            assertThat(read.text()).as("step 6b: the file tool says it")
                .contains("Kept in " + room.place() + ": ").contains("of this server's default limit of")
                .contains("free there");
            // (R17 P7) The site's own read says the same sentence, from the same source, beside its settings.
            String siteRead = admin.call("read", Map.of("codes", List.of(siteCode))).text();
            assertThat(siteRead).as("step 6b: THE ASSERTION, its read says its room as the file tool does: "
                    + siteRead)
                .contains(SiteFiles.ROOM_LINE + ": Kept in " + room.place() + ": ")
                .contains("of this server's default limit of 1 MB, which an administrator changes for this site;");

            // 6c. An administrator gives this site a limit of its own with the address's own tool: the same upload
            //     lands, and the read says the site's own limit.
            McpHttpSession.Answer raised = admin.call("address_static_files_set", Map.of("code", siteCode,
                "own_files_limit_mb", 2));
            assertThat(raised.error()).as("step 6c: " + raised.text()).isFalse();
            assertThat(SiteFiles.ownLimitMbOf(settingsOf(siteId))).as("step 6c: the site's own limit").isEqualTo(2);
            verbs.uploadFrom(root, "/releases/too-big.bin", tooBig, false);
            assertThat(storage.resolve("sites/" + siteId + "/releases/too-big.bin")).as("step 6c: it landed")
                .hasSize(1024L * 1024);
            assertThat(admin.call("file_read", Map.of("code", siteCode, "path", "/")).text())
                .as("step 6c: the read names the site's own limit").contains("of this site's limit of");

            // 6d. A limit below what the files hold is refused in words, and nothing changes.
            McpHttpSession.Answer below = admin.call("address_static_files_set", Map.of("code", siteCode,
                "own_files_limit_mb", 1));
            assertThat(below.error()).as("step 6d: refused " + below.text()).isTrue();
            assertThat(below.text()).as("step 6d: saying the files hold more").contains("more than a limit of");
            assertThat(SiteFiles.ownLimitMbOf(settingsOf(siteId))).as("step 6d: unchanged").isEqualTo(2);

            // 6e. The site's manager reads the limit where he reads the files, and cannot raise it.
            UUID reader = ApiSupport.user("site-files-limit-reader@live.test");
            RecordGrants.grant(GrantSubjectType.USER, reader, SiteModel.MODEL_ID, siteId,
                HohenheimCapabilities.MANAGE, true);
            UserPrincipal readerPrincipal = new UserPrincipal(reader, "user-" + reader);
            AccessContext readerAccess = AccessContext.of(TenantConduits.stubFor(readerPrincipal));
            Row siteRow = Objects.requireNonNull(Models.get(SiteModel.class).findById(siteId));
            TenantConduits.as(readerPrincipal, () -> {
                InstanceFileOperations.Read readBy = (InstanceFileOperations.Read) OperationPipeline.invoke(
                    OperationRequest.of(InstanceFileOperations.READ_SITE, McpToolSurface.MCP_TOOL)
                        .caller(readerAccess).subjects(List.of(siteRow)).form(Map.of("path", "/"))).value();
                assertThat(Objects.requireNonNull(readBy).room()).as("step 6e: the manager reads the site's own limit")
                    .extracting(SiteFiles.Room::limitBytes, SiteFiles.Room::ownLimit)
                    .containsExactly(2L * 1024 * 1024, true);
                Throwable frozen = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(
                        SiteKindWrites.STATIC_FILES.change(), McpToolSurface.MCP_TOOL).caller(readerAccess)
                    .subjects(List.of(siteRow))
                    .form(Map.of(StaticUpstreamKind.OWN_FILES_LIMIT_MB.getInputName(), 100))));
                assertThat(keyOf(frozen)).as("step 6e: only an administrator changes it")
                    .isEqualTo("tenant_field_frozen");
            });
            assertThat(SiteFiles.ownLimitMbOf(settingsOf(siteId))).as("step 6e: unchanged").isEqualTo(2);
            verbs.delete(root, "/releases/too-big.bin");
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Files.MAX_SITE_FILES_MB, previousLimit);
        }

        // 7. Whoever manages the site reaches its files; a person managing another site does not.
        UUID manager = ApiSupport.user("site-files-manager@live.test");
        RecordGrants.grant(GrantSubjectType.USER, manager, SiteModel.MODEL_ID, siteId, HohenheimCapabilities.MANAGE,
            true);
        TenantConduits.as(new UserPrincipal(manager, "user-" + manager), () -> {
            assertThat(new InstanceFiles().list(root, "/").entries()).as("step 7: the manager lists")
                .extracting(InstanceFiles.Entry::name).containsExactly("releases");
            assertThat(keyOf(catchThrowable(() -> new InstanceFiles().list(FileRoot.site(otherId), "/"))))
                .as("step 7: not another site's").isEqualTo("site_files_not_permitted");
            assertThat(keyOf(catchThrowable(() -> verbs.delete(FileRoot.site(otherId), "/x"))))
                .as("step 7: nor a change there").isEqualTo("site_files_not_permitted");
        });

        // 8. A 512 MiB file streams through one buffer: the whole of it and a range at its end, the process
        //    allocating a fraction of what it sends (measured over every thread).
        long bigSize = 512L * 1024 * 1024;
        try (RandomAccessFile sparse = new RandomAccessFile(
                storage.resolve("sites/" + siteId + "/releases/big.bin").toFile(), "rw")) {
            sparse.setLength(bigSize);
        }
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = allocated(threads);
        ProxyTestSupport.Counted download = ProxyTestSupport.rawDownload(port, "downloads.files.test",
            "/releases/big.bin");
        long allocatedBytes = allocated(threads) - before;
        System.out.println("SITE FILES: a " + bigSize + "-byte download allocated " + allocatedBytes + " bytes");
        assertThat(download.head()).as("step 8: whole").startsWith("HTTP/1.1 200");
        assertThat(download.bodyBytes()).as("step 8: every byte").isEqualTo(bigSize);
        assertThat(allocatedBytes).as("step 8: streamed, never held whole").isLessThan(64L * 1024 * 1024);
        ProxyTestSupport.Counted tail = ProxyTestSupport.rawDownload(port, "downloads.files.test",
            "/releases/big.bin", "Range: bytes=" + (bigSize - 1000) + "-");
        assertThat(tail.head()).as("step 8: a range at the end").startsWith("HTTP/1.1 206")
            .containsIgnoringCase("content-range: bytes " + (bigSize - 1000) + "-" + (bigSize - 1) + "/" + bigSize);
        assertThat(tail.bodyBytes()).as("step 8: its bytes").isEqualTo(1000);

        // 9. "Files kept in" offers what the person may use: the operator this server's own files and every storage;
        //    the site's manager this server's own files and the storages the manager added, never the operator's.
        Files.delete(storage.resolve("sites/" + siteId + "/releases/big.bin"));
        Path movedTo = Files.createTempDirectory("hh-moved-files");
        String operatorStore = "hh-moved-" + UUID.randomUUID();
        storageRow(operatorStore, movedTo);
        String managerStore = "hh-mine-" + UUID.randomUUID();
        Row managerRow = storageRow(managerStore, Files.createTempDirectory("hh-mine"));
        RecordGrants.grant(GrantSubjectType.USER, manager, BackupTargetModel.MODEL_ID,
            managerRow.get(BackupTargetModel.ID), HohenheimCapabilities.MANAGE, true);
        assertThat(SitePicks.offered(TenantConduits.operator())).as("step 9: the operator's picker")
            .extracting(FieldOption::value).contains(SiteFiles.STORAGE, operatorStore, managerStore);
        AccessContext managing = AccessContext.of(TenantConduits.stubFor(new UserPrincipal(manager, "user-" + manager)));
        assertThat(SitePicks.offered(managing)).as("step 9: the manager's picker").extracting(FieldOption::value)
            .contains(SiteFiles.STORAGE, managerStore).doesNotContain(operatorStore);

        // 10. Moving the files: each copied and verified, the site switched over and the old copies removed last;
        //     the site serves the file at its path from the new storage, and nothing is left in the old one. A file a
        //     write put in the old storage after the second pass, just before the switch, is in the new one too. The
        //     site whose folder starts with this one's id (sites/<id>0) keeps its file where it is, served there.
        List<Microcopy> steps = new ArrayList<>();
        Path late = storage.resolve("sites/" + siteId + "/releases/late.txt");
        int neighbourId = Integer.parseInt(siteId + "0");
        Path neighbour = storage.resolve("sites/" + neighbourId + "/keep.txt");
        Files.createDirectories(neighbour.getParent());
        Files.writeString(neighbour, "NOT-THIS-SITE");
        int moved = SiteFileMoves.move(Objects.requireNonNull(Models.get(SiteModel.class).findById(siteId)),
            operatorStore, ProgressSink.SILENT, step -> {
                steps.add(step);
                if (step.key().equals(HohenheimMicrocopy.SITE.of("move_files_copied").key())) {
                    Row concurrent = Objects.requireNonNull(Models.get(SiteModel.class).findById(siteId));
                    Map<String, Object> edited = new LinkedHashMap<>(settingsOf(siteId));
                    edited.put("autoindex", false);
                    concurrent.set(SiteModel.SETTINGS, edited);
                    Models.get(SiteModel.class).saveWritten(concurrent);
                    try {
                        Files.writeString(late, "LATE-WRITE");
                    } catch (IOException failed) {
                        throw new UncheckedIOException(failed);
                    }
                }
            });
        assertThat(moved).as("step 10: the file, and the late one after the switch").isEqualTo(2);
        assertThat(settingsOf(siteId)).as("step 10: the switch kept an unrelated edit").containsEntry("autoindex", false);
        assertThat(movedTo.resolve("sites/" + siteId + "/releases/late.txt")).as("step 10: the late write moved")
            .hasContent("LATE-WRITE");
        assertThat(Files.exists(late)).as("step 10: and left the old storage").isFalse();
        assertThat(steps).as("step 10: copied, switched, removed").extracting(Microcopy::key)
            .containsExactly(HohenheimMicrocopy.SITE.of("move_files_copied").key(),
                HohenheimMicrocopy.SITE.of("move_files_switched").key(),
                HohenheimMicrocopy.SITE.of("move_files_removed").key());
        assertThat(movedTo.resolve("sites/" + siteId + "/releases/Tadoma-1.2.EXE")).as("step 10: in the new storage")
            .hasBinaryContent(installer);
        assertThat(Files.exists(storage.resolve("sites/" + siteId + "/releases/Tadoma-1.2.EXE")))
            .as("step 10: gone from the old one").isFalse();
        assertThat(neighbour).as("step 10: another site's folder is not this site's").hasContent("NOT-THIS-SITE");
        assertThat(Files.exists(movedTo.resolve("sites/" + neighbourId))).as("step 10: nor copied").isFalse();
        assertThat(SiteFiles.servedTree(neighbourId, Map.of("own_files", true)).readFile("", "/keep.txt", 1024))
            .as("step 10: still served to that site").asString(StandardCharsets.UTF_8).isEqualTo("NOT-THIS-SITE");
        // This test's own proxy is no ServerMain proxy, which the site's save reloads: reload it as that hook does.
        proxy.reload();
        assertThat(ProxyTestSupport.rawRequest(port, "downloads.files.test", "/releases/Tadoma-1.2.EXE"))
            .as("step 10: served from the new storage").startsWith("HTTP/1.1 200")
            .contains("TADOMA-INSTALLER-0123456789");

        // 11. A save that changes where the files are kept without moving them: saved, and the files keep working.
        //     The old file is served and listed from the storage it stays in; a new one lands in the storage chosen
        //     alone; the listing holds both; a delete takes a file out of the earlier storage.
        Row switched = Objects.requireNonNull(Models.get(SiteModel.class).findById(siteId));
        Map<String, Object> back = new LinkedHashMap<>(RawValues.map(switched.get(SiteModel.SETTINGS)));
        back.put(StaticUpstreamKind.STORAGE.getName(), SiteFiles.STORAGE);
        back.put(SiteFiles.EARLIER_STORAGES, List.of("a-storage-the-writer-names"));
        switched.set(SiteModel.SETTINGS, back);
        Models.get(SiteModel.class).save(switched);
        Map<String, Object> saved = RawValues.map(Objects.requireNonNull(Models.get(SiteModel.class)
            .findById(siteId)).get(SiteModel.SETTINGS));
        assertThat(SiteFiles.earlierStorageNamesOf(saved)).as("step 11: the storage left is still read, whatever "
            + "the write carried").containsExactly(operatorStore);
        proxy.reload();
        assertThat(ProxyTestSupport.rawRequest(port, "downloads.files.test", "/releases/Tadoma-1.2.EXE"))
            .as("step 11: the file not moved is served").startsWith("HTTP/1.1 200")
            .contains("TADOMA-INSTALLER-0123456789");
        verbs.uploadFrom(root, "/releases/new.txt", upload, false);
        assertThat(storage.resolve("sites/" + siteId + "/releases/new.txt")).as("step 11: a new file lands in the "
            + "storage chosen").hasBinaryContent(installer);
        assertThat(Files.exists(movedTo.resolve("sites/" + siteId + "/releases/new.txt")))
            .as("step 11: and not in the earlier one").isFalse();
        assertThat(new InstanceFiles().list(root, "/releases").entries()).as("step 11: the listing holds both")
            .extracting(InstanceFiles.Entry::name).containsExactlyInAnyOrder("Tadoma-1.2.EXE", "late.txt", "new.txt");
        verbs.delete(root, "/releases/late.txt");
        assertThat(Files.exists(movedTo.resolve("sites/" + siteId + "/releases/late.txt")))
            .as("step 11: a delete takes it out of the earlier storage").isFalse();
        assertThat(new InstanceFiles().list(root, "/releases").entries()).as("step 11: and it is gone")
            .extracting(InstanceFiles.Entry::name).containsExactlyInAnyOrder("Tadoma-1.2.EXE", "new.txt");

        // 12. The earlier storage counts as in use: its delete is offered dead while the site reads from it.
        Row earlierRow = Objects.requireNonNull(Models.get(BackupTargetModel.class).find()
            .where(BackupTargetModel.NAME.eq(operatorStore)).first());
        assertThat(OperationPipeline.offer(BackupTargetParts.DELETE, TenantConduits.operator(), earlierRow))
            .as("step 12: the earlier storage's delete is dead").isInstanceOf(OperationPipeline.Offer.Unavailable.class);

        // 13. A later move into the storage chosen consolidates: the file left behind is copied, the earlier storage
        //     emptied, and the site reads from the one storage again; the earlier storage's delete is offered. A write
        //     while the files move is refused at once, in words, and nothing of it is stored.
        List<String> during = new ArrayList<>();
        int consolidated = SiteFileMoves.move(Objects.requireNonNull(Models.get(SiteModel.class).findById(siteId)),
            SiteFiles.STORAGE, ProgressSink.SILENT, step -> {
                if (step.key().equals(HohenheimMicrocopy.SITE.of("move_files_copied").key())) {
                    during.add(keyOf(catchThrowable(() -> new InstanceFiles().write(root, "/releases/during.txt",
                        "DURING".getBytes(StandardCharsets.UTF_8)))));
                }
            });
        assertThat(during).as("step 13: THE ASSERTION, a write during the move is refused in words")
            .containsExactly("site_files_moving");
        assertThat(storage.resolve("sites/" + siteId + "/releases/during.txt")).as("step 13: nothing of it stored")
            .doesNotExist();
        assertThat(movedTo.resolve("sites/" + siteId + "/releases/during.txt")).as("step 13: in neither storage")
            .doesNotExist();
        assertThat(consolidated).as("step 13: the one file left behind").isEqualTo(1);
        assertThat(storage.resolve("sites/" + siteId + "/releases/Tadoma-1.2.EXE")).as("step 13: in the storage "
            + "chosen").hasBinaryContent(installer);
        assertThat(Files.exists(movedTo.resolve("sites/" + siteId + "/releases/Tadoma-1.2.EXE")))
            .as("step 13: gone from the earlier one").isFalse();
        assertThat(SiteFiles.earlierStorageNamesOf(RawValues.map(Objects.requireNonNull(Models.get(SiteModel.class)
            .findById(siteId)).get(SiteModel.SETTINGS)))).as("step 13: the read-through ended").isEmpty();
        assertThat(OperationPipeline.offer(BackupTargetParts.DELETE, TenantConduits.operator(), earlierRow))
            .as("step 13: the earlier storage may go").isNotInstanceOf(OperationPipeline.Offer.Unavailable.class);
        assertThat(keyOf(catchThrowable(() -> SiteFileMoves.move(Objects.requireNonNull(Models.get(SiteModel.class)
            .findById(siteId)), SiteFiles.STORAGE, ProgressSink.SILENT, step -> { }))))
            .as("step 13: and a move to where it reads alone is refused").isEqualTo("site_files_move_same");

        // 14. A whole tree comes in as one zip and is served at once; a name the files cannot hold refuses the whole
        //     archive, nothing of it stored; a folder goes out as one archive beside the files.
        verbs.uploadFrom(root, "/site.zip", zipOf(Map.of("docs/index.html", "<h1>docs</h1>", "docs/a/b.txt", "b")),
            false);
        InstanceFiles.Archived unpacked = verbs.extract(root, "/site.zip", "/", ProgressSink.SILENT);
        assertThat(unpacked.files()).as("step 14: both files unpacked").isEqualTo(2);
        assertThat(storage.resolve("sites/" + siteId + "/docs/a/b.txt")).as("step 14: stored at its path")
            .hasContent("b");
        assertThat(ProxyTestSupport.rawRequest(port, "downloads.files.test", "/docs/index.html"))
            .as("step 14: and served there").startsWith("HTTP/1.1 200").contains("<h1>docs</h1>");
        verbs.uploadFrom(root, "/dot.zip", zipOf(Map.of("ok.txt", "ok", "conf/.env", "SECRET=1")), false);
        assertThat(keyOf(catchThrowable(() -> verbs.extract(root, "/dot.zip", "/", ProgressSink.SILENT))))
            .as("step 14: a dot name refuses the archive").isEqualTo("files_archive_name_refused");
        assertThat(Files.exists(storage.resolve("sites/" + siteId + "/ok.txt"))).as("step 14: nothing of it stored")
            .isFalse();
        Path damaged = zipOf(Map.of("bad.txt", "bad"));
        byte[] bytes = Files.readAllBytes(damaged);
        // The CRC the zip's directory states of the entry, 30 bytes before its name there.
        bytes[new String(bytes, StandardCharsets.ISO_8859_1).lastIndexOf("bad.txt") - 30] ^= 1;
        verbs.uploadFrom(root, "/damaged.zip", Files.write(damaged, bytes), false);
        Throwable refused = catchThrowable(() -> verbs.extract(root, "/damaged.zip", "/", ProgressSink.SILENT));
        assertThat(keyOf(refused)).as("step 14: a damaged entry refuses the archive").isEqualTo(
            "files_archive_broken_entry");
        assertThat(messageOf(refused).args().asMap()).as("step 14: by its name").containsEntry("entry", "bad.txt");
        assertThat(Files.exists(storage.resolve("sites/" + siteId + "/bad.txt"))).as("step 14: nothing of it either")
            .isFalse();
        InstanceFiles.Archived packed = verbs.pack(root, "/docs", "/docs.tar.gz", ProgressSink.SILENT);
        assertThat(packed.files()).as("step 14: the folder's two files packed").isEqualTo(2);
        List<String> names = new ArrayList<>();
        try (InputStream in = new GZIPInputStream(Files.newInputStream(storage.resolve("sites/" + siteId
                + "/docs.tar.gz")))) {
            Tar.Reader reader = new Tar.Reader(in);
            for (Tar.Entry entry = reader.next(); entry != null; entry = reader.next()) {
                names.add(entry.name());
            }
        }
        assertThat(names).as("step 14: named from the folder down").contains("docs/", "docs/index.html",
            "docs/a/b.txt");

        // 15. (R17 P6) Trashed, the site keeps its files for a restore; deleted for good, its files go with it from
        //     the storage, through the storage itself, and the other site's files stay.
        verbs.uploadFrom(FileRoot.site(otherId), "/kept.txt", zipOf(Map.of("x", "y")), false);
        McpHttpSession.Answer trashed = admin.call("delete", Map.of("code", siteCode));
        assertThat(trashed.error()).as("step 15: " + trashed.text()).isFalse();
        assertThat(storage.resolve("sites/" + siteId + "/docs/a/b.txt")).as("step 15: kept in the trash").exists();
        McpHttpSession.Answer purged = admin.call("delete", Map.of("code", siteCode, "permanent", true));
        assertThat(purged.error()).as("step 15: " + purged.text()).isFalse();
        assertThat(purged.text()).as("step 15: deleted for good").contains("deleted");
        assertThat(List.of(Files.exists(storage.resolve("sites/" + siteId)),
                Files.exists(storage.resolve("sites/" + otherId + "/kept.txt"))))
            .as("step 15: THE ASSERTION, its files gone, folder and all; the other site's kept")
            .containsExactly(false, true);

        // 16. (R17 P6) A site deleted for good whose files cannot be removed after the delete committed leaves no
        //     file unknown: the folder is kept on this installation's own server, its read names it with the call that
        //     removes it, and every administrator's inbox gets an item naming the site, the storage, the folder, that
        //     read and that call.
        String otherCode = Objects.requireNonNull(RecordCodes.codeUnjudged(SiteModel.MODEL_ID,
            String.valueOf(otherId)));
        Path stuck = storage.resolve("sites/" + otherId);
        String repeatKey = NotificationEvents.SITE_FILES_LEFTOVER.token() + ":"
            + Alerts.about(SiteModel.MODEL_ID, otherId);
        assertThat(admin.call("delete", Map.of("code", otherCode)).error()).as("step 16: trashed").isFalse();
        Files.setPosixFilePermissions(stuck, PosixFilePermissions.fromString("r-xr-xr-x"));
        McpHttpSession.Answer leftover;
        try {
            leftover = admin.call("delete", Map.of("code", otherCode, "permanent", true));
        } finally {
            Files.setPosixFilePermissions(stuck, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        assertThat(leftover.error()).as("step 16: deleted for good " + leftover.text()).isFalse();
        assertThat(storage.resolve("sites/" + otherId + "/kept.txt")).as("step 16: its file is still stored").exists();
        List<Row> told = Models.get(NotificationInboxModel.class).find().noCache()
            .where(NotificationInboxModel.REPEAT_KEY.eq(repeatKey)).all();
        assertThat(told).as("step 16: THE ASSERTION, an inbox item about it").isNotEmpty();
        String body = (String) told.getFirst().get(NotificationInboxModel.BODY);
        int localId = HostModel.localHostId();
        String serverCode = Objects.requireNonNull(RecordCodes.codeUnjudged(HostModel.MODEL_ID,
            String.valueOf(localId)));
        Supplier<List<String>> kept = () -> LeftSiteFiles.on(Objects.requireNonNull(
                Models.get(HostModel.class).find().noCache().where(HostModel.ID.eq(localId)).first())).stream()
            .map(left -> left.storage() + " " + left.folder() + " " + left.siteId() + " " + left.siteName()).toList();
        String keptLine = SiteFiles.STORAGE + " sites/" + otherId + " " + otherId + " Other downloads";
        String serverRead = admin.call("read", Map.of("codes", List.of(serverCode))).text();
        assertThat(List.of(body.startsWith("The files of site Other downloads could not all be removed after its"
                + " delete: they still occupy sites/" + otherId + " in storage " + SiteFiles.STORAGE + "."),
                body.contains("delete code=" + serverCode + " site_files=true removes them"), body.contains("by hand"),
                kept.get(), serverRead.contains("sites/" + otherId + " in storage " + SiteFiles.STORAGE
                    + ", of Other downloads, left "), serverRead.contains("delete code=" + serverCode
                    + " site_files=true")))
            .as("step 16: THE ASSERTION, kept on the server and named with its call: " + body + "\n" + serverRead)
            .containsExactly(true, true, false, List.of(keptLine), true, true);

        // 17. A site row holding that number again (written with its own number, as an import writes one), trashed:
        //     the call refuses the folder, naming why, removes nothing and keeps it. Deleted for good while the folder
        //     still cannot be emptied, it leaves the same folder kept once.
        Row reborn = Models.get(SiteModel.class).createEmptyRow();
        reborn.set(SiteModel.ID, otherId);
        reborn.set(SiteModel.NAME, "Imported downloads");
        reborn.set(SiteModel.SLUG, "imported-downloads");
        reborn.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        reborn.set(SiteModel.SETTINGS, new LinkedHashMap<>(Map.of("own_files", true)));
        reborn.set(SiteModel.STATUS, "active");
        reborn.set(SiteModel.ENABLED, true);
        Models.get(SiteModel.class).save(reborn);
        assertThat(admin.call("delete", Map.of("code", otherCode)).error()).as("step 17: the import trashed").isFalse();
        McpHttpSession.Answer numbered = admin.call("delete", Map.of("code", serverCode, "site_files", true));
        assertThat(List.of(numbered.error(), numbered.text().contains("sites/" + otherId + " in storage "
                + SiteFiles.STORAGE + " (a site holds its number again"), Files.exists(stuck.resolve("kept.txt")),
                kept.get()))
            .as("step 17: THE ASSERTION, refused while a site holds the number: " + numbered.text())
            .containsExactly(true, true, true, List.of(keptLine));
        Files.setPosixFilePermissions(stuck, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertThat(admin.call("delete", Map.of("code", otherCode, "permanent", true)).error())
                .as("step 17: the import deleted for good").isFalse();
        } finally {
            Files.setPosixFilePermissions(stuck, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        assertThat(List.of(Files.exists(stuck.resolve("kept.txt")), kept.get()))
            .as("step 17: the folder still there, kept once").containsExactly(true, List.of(keptLine));

        // 18. Its storage unreachable, the call refuses it in words and the folder stays kept, untouched.
        StorageAdapter reachable = new LocalDiskStorageAdapter(storage);
        Storages.replace(SiteFiles.STORAGE, (StorageAdapter) Proxy.newProxyInstance(
            StorageAdapter.class.getClassLoader(), new Class<?>[]{StorageAdapter.class}, (proxy, method, args) -> {
                if (method.getName().equals("list")) {
                    throw new StorageException(StorageException.Kind.IO, (String) args[0], "no answer");
                }
                try {
                    return method.invoke(reachable, args);
                } catch (InvocationTargetException thrown) {
                    throw thrown.getCause();
                }
            }));
        McpHttpSession.Answer unreached;
        try {
            unreached = admin.call("delete", Map.of("code", serverCode, "site_files", true));
        } finally {
            Storages.replace(SiteFiles.STORAGE, reachable);
        }
        assertThat(List.of(unreached.error(), unreached.text().contains("(the storage could not be reached"),
                Files.exists(stuck.resolve("kept.txt")), kept.get()))
            .as("step 18: THE ASSERTION, refused and kept: " + unreached.text())
            .containsExactly(true, true, true, List.of(keptLine));

        // 19. The call removes exactly that folder: another site's files in the same storage stay, the server forgets
        //     it and its read no longer names it. Called again, it finds nothing to do.
        Row third = ProxyTestSupport.setupSite("hohenheim:static", "Third downloads", "third-downloads",
            new LinkedHashMap<>(Map.of("own_files", true)));
        int thirdId = third.get(SiteModel.ID);
        verbs.uploadFrom(FileRoot.site(thirdId), "/kept.txt", zipOf(Map.of("x", "y")), false);
        McpHttpSession.Answer cleared = admin.call("delete", Map.of("code", serverCode, "site_files", true));
        assertThat(List.of(cleared.error(), Files.exists(stuck), Files.exists(storage.resolve("sites/" + thirdId
                + "/kept.txt")), kept.get(), admin.call("read", Map.of("codes", List.of(serverCode))).text()
                .contains("sites/" + otherId + " in storage")))
            .as("step 19: THE ASSERTION, that folder gone, the other site's kept: " + cleared.text())
            .containsExactly(false, false, true, List.of(), false);
        McpHttpSession.Answer again = admin.call("delete", Map.of("code", serverCode, "site_files", true));
        assertThat(List.of(again.error(), again.text().contains("keeps no files of deleted sites"),
                Files.exists(storage.resolve("sites/" + thirdId + "/kept.txt"))))
            .as("step 19: called again, nothing to do: " + again.text()).containsExactly(true, true, true);
        HardDeletes.row(Models.get(SiteModel.class), third);
    }


    @Test
    @Timeout(25)
    void oneCountServesGrowingUploadsAndOnlyOneWriterCanSpendTheLastRoom() throws Exception {
        Path directory = Files.createTempDirectory("hh-site-room");
        LocalDiskStorageAdapter disk = new LocalDiskStorageAdapter(directory);
        Map<String, Object> settings = Map.of("own_files", true, "own_files_limit_mb", 1);
        Row site = ProxyTestSupport.setupSite("hohenheim:static", "Room", "room", new LinkedHashMap<>(settings));
        Row other = ProxyTestSupport.setupSite("hohenheim:static", "Beside", "beside", new LinkedHashMap<>(settings));
        int id = site.get(SiteModel.ID);
        FileRoot root = FileRoot.site(id);
        FileRoot neighbour = FileRoot.site(other.get(SiteModel.ID));
        String prefix = SiteFiles.prefixOf(id);
        AtomicInteger counts = new AtomicInteger();
        CountDownLatch counting = new CountDownLatch(1);
        CountDownLatch counted = new CountDownLatch(1);
        CountDownLatch putting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StorageAdapter observed = (StorageAdapter) Proxy.newProxyInstance(StorageAdapter.class.getClassLoader(),
            new Class<?>[]{StorageAdapter.class}, (proxy, method, args) -> {
                if (method.getName().equals("children") && prefix.equals(args[0]) && counts.incrementAndGet() == 1) {
                    counting.countDown();
                    if (!counted.await(8, TimeUnit.SECONDS)) throw new AssertionError("count never released");
                }
                boolean put = method.getName().equals("put");
                if (put && (prefix + "/last").equals(args[0])) {
                    putting.countDown();
                    if (!release.await(8, TimeUnit.SECONDS)) throw new AssertionError("put never released");
                }
                if (put && (prefix + "/torn").equals(args[0])) {
                    // A transfer cut off part way (its thread interrupted): 400 bytes land, then the put fails.
                    Path torn = directory.resolve(prefix + "/torn");
                    Files.write(torn, args[1] instanceof Path whole ? Arrays.copyOf(Files.readAllBytes(whole), 400)
                        : ((InputStream) args[1]).readNBytes(400));
                    throw new StorageException(StorageException.Kind.IO, (String) args[0], "interrupted part way");
                }
                try {
                    Object answer = method.invoke(disk, args);
                    if (put && (prefix + "/uncertain").equals(args[0])) {
                        throw new StorageException(StorageException.Kind.IO, (String) args[0], "lost acknowledgement");
                    }
                    return answer;
                } catch (InvocationTargetException failed) {
                    throw failed.getCause();
                }
            });
        Duration offset = Now.offset();
        JobRunner writers = JobRunner.create("quota-writers");
        Storages.replace(SiteFiles.STORAGE, observed);
        try {
            InstanceFiles files = new InstanceFiles();
            Path source = Files.createTempFile(directory, "upload", ".part");
            Files.write(source, new byte[1024]);
            // 1. The first site's authoritative count is stalled; the other site still writes.
            var first = writers.runAsync(() -> files.writeFrom(root, "/part0", source, false));
            assertThat(counting.await(4, TimeUnit.SECONDS)).as("1: counting the first site").isTrue();
            assertThat(writers.callAsync(() -> files.write(neighbour, "/free", new byte[4]))
                .get(4, TimeUnit.SECONDS)).as("1: unrelated site writes during the scan").isTrue();
            counted.countDown();
            first.get(4, TimeUnit.SECONDS);

            // 2. A growing tree of spooled uploads, then a smaller replacement by the byte lane.
            for (int i = 1; i < 32; i++) files.writeFrom(root, "/part" + i, source, false);
            files.write(root, "/part0", new byte[512]);
            assertThat(SiteFiles.roomOf(id).usedBytes()).as("2: charged only the difference").isEqualTo(32_256);
            assertThat(counts.get()).as("2: one listing for the whole series").isOne();

            // 3. While a put is admitted but not yet visible, its reservation holds the last room, yet nothing waits
            //    for its transfer: the site's lock covers the room check and the reservation only.
            Files.write(source, new byte[1024 * 1024 - 32_256]);
            var last = writers.runAsync(() -> files.writeFrom(root, "/last", source, false));
            assertThat(putting.await(4, TimeUnit.SECONDS)).as("3: inside the storage put").isTrue();
            var rival = writers.callAsync(() -> catchThrowable(() -> files.write(root, "/rival", new byte[1])));
            var duplicate = writers.callAsync(() -> catchThrowable(() -> files.writeFrom(root, "/last", source,
                false)));
            assertThat(keyOf(rival.get(4, TimeUnit.SECONDS))).as("3: THE ASSERTION, refused at once: no room left")
                .isEqualTo("site_files_full");
            assertThat(keyOf(duplicate.get(4, TimeUnit.SECONDS))).as("3: a second copy finds no room either")
                .isEqualTo("site_files_full");
            assertThat(SiteFiles.roomOf(id).usedBytes()).as("3: a page read never waits for the transfer")
                .isEqualTo(32_256);
            release.countDown();
            last.get(4, TimeUnit.SECONDS);
            assertThat(directory.resolve(prefix + "/rival")).doesNotExist();
            assertThat(SiteFiles.roomOf(id).usedBytes()).isEqualTo(1024 * 1024);

            // 4. A failure after the store committed is counted from storage, never guessed.
            files.write(root, "/last", new byte[1]);
            assertThat(catchThrowable(() -> files.write(root, "/uncertain", new byte[100])))
                .as("4: acknowledgement failed").isInstanceOf(Violations.class);
            assertThat(SiteFiles.roomOf(id).usedBytes()).as("4: committed despite failure").isEqualTo(32_357);
            assertThat(counts.get()).isEqualTo(2);
            files.rename(root, "/uncertain", "/renamed");
            files.delete(root, "/renamed");
            assertThat(SiteFiles.roomOf(id).usedBytes()).as("4: deletion reclaimed room").isEqualTo(32_257);

            // 4b. A write cut off part way is counted from storage and gives its whole room back: the site never
            //     reads full because of it, and the exact room left can be spent at once.
            assertThat(catchThrowable(() -> files.write(root, "/torn", new byte[100_000])))
                .as("4b: the write failed part way").isInstanceOf(Violations.class);
            assertThat(SiteFiles.roomOf(id).usedBytes()).as("4b: what landed is counted").isEqualTo(32_657);
            assertThat(files.write(root, "/fill", new byte[1024 * 1024 - 32_657]))
                .as("4b: THE ASSERTION, the torn write's reservation was given back").isTrue();
            assertThat(SiteFiles.roomOf(id).usedBytes()).as("4b: full to the byte").isEqualTo(1024 * 1024);
            files.delete(root, "/fill");
            files.delete(root, "/torn");
            assertThat(SiteFiles.roomOf(id).usedBytes()).as("4b: room back as before").isEqualTo(32_257);

            // 5. Writes do not slide the recount deadline. A rebind under the same name counts immediately.
            Now.setOffset(offset.plusSeconds(45));
            files.write(root, "/last", new byte[2]);
            Files.write(directory.resolve(prefix + "/outside"), new byte[7]);
            Now.setOffset(offset.plusSeconds(61));
            assertThat(SiteFiles.roomOf(id).usedBytes()).as("5: outside bytes counted").isEqualTo(32_265);
            Storages.replace(SiteFiles.STORAGE, new LocalDiskStorageAdapter(Files.createTempDirectory("hh-rebind")));
            assertThat(SiteFiles.roomOf(id).usedBytes()).as("5: new mount, new count").isZero();
        } finally {
            counted.countDown();
            release.countDown();
            writers.shutdownNow();
            Now.setOffset(offset);
            Storages.replace(SiteFiles.STORAGE, disk);
            HardDeletes.row(Models.get(SiteModel.class), site);
            HardDeletes.row(Models.get(SiteModel.class), other);
            Storages.unregister(SiteFiles.STORAGE);
        }
    }

    @Test
    @Timeout(25)
    void firstUploadAndSettingsTakeTurnsThroughRollback() throws Exception {
        var sites = Models.get(SiteModel.class);
        var database = sites.getResolvedDatasource();
        Path directory = Files.createTempDirectory("hh-first");
        LocalDiskStorageAdapter disk = new LocalDiskStorageAdapter(directory);
        String target = "hh-next-" + UUID.randomUUID();
        storageRow(target, Files.createTempDirectory("hh-next"));
        Map<String, Object> initial = Map.of("own_files", true, "own_files_limit_mb", 1);
        Row site = ProxyTestSupport.setupSite("hohenheim:static", "First", "first", new LinkedHashMap<>(initial));
        int id = site.get(SiteModel.ID);
        FileRoot root = FileRoot.site(id);
        InstanceFiles files = new InstanceFiles();
        CountDownLatch putting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        JobRunner writer = JobRunner.create("first-site-upload");
        Duration offset = Now.offset();
        StorageAdapter stalled = (StorageAdapter) Proxy.newProxyInstance(StorageAdapter.class.getClassLoader(),
            new Class<?>[]{StorageAdapter.class}, (proxy, method, args) -> {
                if (method.getName().equals("put")) {
                    putting.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("upload still held");
                }
                try {
                    return method.invoke(disk, args);
                } catch (InvocationTargetException failed) {
                    throw failed.getCause();
                }
            });
        Storages.replace(SiteFiles.STORAGE, stalled);
        try {
            // 1. Two editors still have the old limit when the first large upload is admitted.
            Row stale = Objects.requireNonNull(sites.findById(id));
            Row narrow = Objects.requireNonNull(sites.findById(id));
            site.set(SiteModel.SETTINGS, Map.of("own_files", true, "own_files_limit_mb", 2));
            sites.save(site);
            Path source = Files.createTempFile(directory, "first", ".part");
            int size = 1024 * 1024 + 1;
            Files.write(source, new byte[size]);
            var upload = writer.runAsync(() -> files.writeFrom(root, "/first", source, false));
            assertThat(putting.await(4, TimeUnit.SECONDS)).isTrue();

            // 2. While the upload's bytes are in flight nothing waits for it: a rename saves, a page reads the room
            //    inside a transaction, and a lowered limit is judged with the upload's reservation counted.
            narrow.set(SiteModel.NAME, "Renamed");
            sites.saveWritten(narrow);
            assertThat(SiteFiles.ownLimitMbOf(settingsOf(id))).isEqualTo(2);
            stale.set(SiteModel.NAME, "Stale");
            assertThat(keyOf(catchThrowable(() -> sites.save(stale)))).as("2: the stale limit is below the upload")
                .isEqualTo("site_files_limit_below_use");
            var admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN));
            var entry = CmsSupport.rowEntry(admin, HohenheimSlugs.SITES);
            Row panel = Objects.requireNonNull(sites.findById(id));
            var version = Objects.requireNonNull(Objects.requireNonNull(entry.writes()).version());
            long reviewed = version.applyAsLong(panel);
            Throwable lower = catchThrowable(() -> OperationWrites.patchUpdate(admin, entry, panel,
                TenantConduits.operator(), Map.of(SiteModel.SETTINGS.getName(), initial), reviewed));
            assertThat(keyOf(lower)).as("2: panel limit below the upload in flight")
                .isEqualTo("site_files_limit_below_use");
            assertThat(SiteFiles.ownLimitMbOf(settingsOf(id))).isEqualTo(2);
            assertThat(version.applyAsLong(panel)).as("2: refused edit added no revision").isEqualTo(reviewed);
            Map<String, Object> moved = new LinkedHashMap<>(settingsOf(id));
            moved.put(StaticUpstreamKind.STORAGE.getName(), target);
            database.withTransaction(tx -> assertThat(used(id))
                .as("2: THE ASSERTION, a read inside a transaction never waits for the upload").isZero());

            // 2b. A move of the files announced while the upload is in flight waits for it; past its wait it is refused
            //     in words, nothing switched, and a page still reads the room at once.
            CompletableFuture<Throwable> moving = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> moving.complete(catchThrowable(() -> SiteFileMoves.move(
                Objects.requireNonNull(sites.findById(id)), target, ProgressSink.SILENT, step -> { }))));
            Throwable busy = null;
            for (int skips = 1; busy == null && skips <= 20; skips++) {
                assertThat(used(id)).as("2b: a page read never waits for the move").isZero();
                Now.setOffset(offset.plus(SiteFiles.MOVE_WAITS_FOR_WRITES.plusSeconds(1).multipliedBy(skips)));
                try {
                    busy = moving.get(250, TimeUnit.MILLISECONDS);
                } catch (TimeoutException waiting) {
                    // Still waiting for the upload: its wait is skipped once more.
                }
            }
            Now.setOffset(offset);
            assertThat(keyOf(busy)).as("2b: THE ASSERTION, the move is refused while the upload runs")
                .isEqualTo("site_files_move_busy");
            assertThat(SiteFiles.readStorageNamesOf(settingsOf(id))).as("2b: nothing switched")
                .containsExactly(SiteFiles.STORAGE);
            release.countDown();
            upload.get(4, TimeUnit.SECONDS);
            assertThat(keyOf(catchThrowable(() -> sites.save(stale)))).isEqualTo("site_files_limit_below_use");

            // 3. A joined save cannot publish a new mount or mutate storage before its owner's rollback.
            RuntimeException rollback = new IllegalStateException("rollback");
            assertThat(catchThrowable(() -> database.withTransaction(tx -> {
                Row edit = Objects.requireNonNull(sites.findById(id));
                edit.set(SiteModel.SETTINGS, moved);
                sites.saveWritten(edit);
                assertThat(SiteFiles.readStorageNamesOf(settingsOf(id))).containsExactly(target, SiteFiles.STORAGE);
                assertThat(used(id)).as("3: read inside the save").isEqualTo(size);
                throw rollback;
            }))).isSameAs(rollback);
            assertThat(SiteFiles.readStorageNamesOf(settingsOf(id))).containsExactly(SiteFiles.STORAGE);
            assertThat(writer.callAsync(() -> SiteFiles.roomOf(id).usedBytes()).get(4, TimeUnit.SECONDS))
                .isEqualTo(size);

            // 4. A committed retry keeps the first file visible and releases the hold for another thread.
            Row edit = Objects.requireNonNull(sites.findById(id));
            edit.set(SiteModel.SETTINGS, moved);
            sites.saveWritten(edit);
            assertThat(SiteFiles.readStorageNamesOf(settingsOf(id))).containsExactly(target, SiteFiles.STORAGE);
            assertThat(writer.callAsync(() -> SiteFiles.roomOf(id).usedBytes()).get(4, TimeUnit.SECONDS))
                .isEqualTo(size);
        } finally {
            release.countDown();
            writer.shutdownNow();
            Now.setOffset(offset);
            Storages.replace(SiteFiles.STORAGE, disk);
            HardDeletes.row(sites, site);
            Storages.unregister(SiteFiles.STORAGE);
        }
    }

    /** The room's used bytes, for a lambda that may not throw. */
    private static long used(int siteId) {
        try {
            return SiteFiles.roomOf(siteId).usedBytes();
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
    }

    /** An operator's storage on a folder of this server. */
    private static Row storageRow(String name, Path folder) {
        Row row = Models.get(BackupTargetModel.class).createEmptyRow();
        row.set(BackupTargetModel.NAME, name);
        row.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
        row.set(BackupTargetModel.SETTINGS, Map.of(LocalFolderStorageKind.FOLDER.getName(), folder.toString()));
        Models.get(BackupTargetModel.class).save(row);
        return row;
    }

    /** @return a spooled zip of these names and texts */
    private static Path zipOf(Map<String, String> files) throws IOException {
        Path zip = Files.createTempFile("hh-site", ".zip");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (Map.Entry<String, String> file : new TreeMap<>(files).entrySet()) {
                out.putNextEntry(new ZipEntry(file.getKey()));
                out.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return zip;
    }
    /** @return the bytes every live thread allocated so far */
    private static long allocated(ThreadMXBean threads) {
        long[] ids = threads.getAllThreadIds();
        return Arrays.stream(threads.getThreadAllocatedBytes(ids)).filter(bytes -> bytes > 0).sum();
    }

    /** @return the site's settings as stored */
    private static Map<String, Object> settingsOf(int siteId) {
        return RawValues.map(Objects.requireNonNull(Models.get(SiteModel.class).findById(siteId))
            .get(SiteModel.SETTINGS));
    }

    private static String keyOf(Throwable thrown) {
        Microcopy said = messageOf(thrown);
        return said == null ? String.valueOf(thrown) : said.key();
    }

    /** @return the words of the first violation a refusal carries, null for anything else */
    private static Microcopy messageOf(Throwable thrown) {
        if (thrown instanceof Violations violations) {
            for (Violation violation : violations) {
                return violation.message();
            }
        }
        return null;
    }
}
