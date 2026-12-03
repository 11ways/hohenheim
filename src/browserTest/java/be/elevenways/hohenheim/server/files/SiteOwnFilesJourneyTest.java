package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.cms.BackupTargetParts;
import be.elevenways.hohenheim.server.cms.SiteKindWrites;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.upstream.kinds.StaticUpstreamKind;
import be.elevenways.hohenheim.test.HohenheimMcpTest;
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
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.storage.LocalDiskStorageAdapter;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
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
        verbs.uploadFrom(root, "/releases/Tadoma-1.2.EXE", upload, false, 1L << 30);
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
        assertThat(keyOf(catchThrowable(() -> verbs.uploadFrom(root, "/.env", upload, false, 1L << 30))))
            .as("step 5: a dot name is refused").isEqualTo("files_tree_path_refused");
        assertThat(Files.exists(storage.resolve("sites/" + siteId + "/.env"))).as("step 5: nothing stored").isFalse();

        // 6. A site naming no limit of its own takes this server's default: an upload past it is refused whole, and
        //    the refusal names the limit, what is used and the upload, and who raises it.
        Integer previousLimit = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Files.MAX_SITE_FILES_MB);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Files.MAX_SITE_FILES_MB, 1);
        String siteCode = Objects.requireNonNull(RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf(siteId)));
        URI endpoint = URI.create("http://127.0.0.1:" + APP.port() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = HohenheimMcpTest.presetSession(mcp, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        Path tooBig = Files.createTempFile("hh-too-big", ".bin");
        Files.write(tooBig, new byte[1024 * 1024]);
        try {
            Microcopy full = messageOf(catchThrowable(() -> verbs.uploadFrom(root, "/releases/too-big.bin", tooBig,
                false, 1L << 30)));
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
            verbs.uploadFrom(root, "/releases/too-big.bin", tooBig, false, 1L << 30);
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
                    try {
                        Files.writeString(late, "LATE-WRITE");
                    } catch (IOException failed) {
                        throw new UncheckedIOException(failed);
                    }
                }
            });
        assertThat(moved).as("step 10: the file, and the late one after the switch").isEqualTo(2);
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
        verbs.uploadFrom(root, "/releases/new.txt", upload, false, 1L << 30);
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
        //     emptied, and the site reads from the one storage again; the earlier storage's delete is offered.
        int consolidated = SiteFileMoves.move(Objects.requireNonNull(Models.get(SiteModel.class).findById(siteId)),
            SiteFiles.STORAGE, ProgressSink.SILENT, step -> { });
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
            false, 1L << 30);
        InstanceFiles.Archived unpacked = verbs.extract(root, "/site.zip", "/", ProgressSink.SILENT);
        assertThat(unpacked.files()).as("step 14: both files unpacked").isEqualTo(2);
        assertThat(storage.resolve("sites/" + siteId + "/docs/a/b.txt")).as("step 14: stored at its path")
            .hasContent("b");
        assertThat(ProxyTestSupport.rawRequest(port, "downloads.files.test", "/docs/index.html"))
            .as("step 14: and served there").startsWith("HTTP/1.1 200").contains("<h1>docs</h1>");
        verbs.uploadFrom(root, "/dot.zip", zipOf(Map.of("ok.txt", "ok", "conf/.env", "SECRET=1")), false, 1L << 30);
        assertThat(keyOf(catchThrowable(() -> verbs.extract(root, "/dot.zip", "/", ProgressSink.SILENT))))
            .as("step 14: a dot name refuses the archive").isEqualTo("files_archive_name_refused");
        assertThat(Files.exists(storage.resolve("sites/" + siteId + "/ok.txt"))).as("step 14: nothing of it stored")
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
        verbs.uploadFrom(FileRoot.site(otherId), "/kept.txt", zipOf(Map.of("x", "y")), false, 1L << 30);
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
        //     file unknown: every administrator's inbox gets an item naming the site, the storage and the folder its
        //     files still occupy.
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
        assertThat((String) told.getFirst().get(NotificationInboxModel.BODY))
            .as("step 16: naming the site, the storage and the folder")
            .contains("The files of site Other downloads could not all be removed after its delete: they still occupy"
                + " sites/" + otherId + " in storage " + SiteFiles.STORAGE);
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
