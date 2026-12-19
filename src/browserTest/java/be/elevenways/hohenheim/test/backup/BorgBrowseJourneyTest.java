package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.backup.BackupRun;
import be.elevenways.hohenheim.server.backup.borg.BorgAddress;
import be.elevenways.hohenheim.server.backup.borg.BorgBackupTree;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgLists;
import be.elevenways.hohenheim.server.backup.borg.BorgRuns;
import be.elevenways.hohenheim.server.cms.InstanceFilesPage;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.instance.BackupPathRestores;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.util.ArchiveTree;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.instance.FakeNativeDaemons;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.http.SessionCookies;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.test.support.DatasourceProbe;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.ColorScheme;
import com.microsoft.playwright.options.Cookie;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A Borg backup browsed (BG7, board FO144 4d to 4f) over the real repository server of BorgRepositoryJourneyTest: its
 * read list read once and joined, kept and indexed again as after a restart, its files downloaded byte for byte and a
 * directory as a tar of exactly its entries, one path put back as a copy and here, a backup waiting for a download
 * that a person stops, a reader without the right refused, the list dropped with its backup; each screen written to
 * build/borg-screenshots beside the board.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: needs the Docker socket and internet for the image build; runs via `zenit-dev test --all`
class BorgBrowseJourneyTest extends HohenheimTestBase {

    /** Relative to the gradle test worker's working directory, the project root. */
    private static final Path SHOTS = Path.of("build", "borg-screenshots");

    /** A folder with owners, modes and times of its own, as a restore must put them back. */
    private static final String SUB = "mkdir -p /data/sub/inner && printf deep > /data/sub/deep.txt"
        + " && chown 1234:5678 /data/sub/deep.txt && chmod 0604 /data/sub/deep.txt"
        + " && touch -d '2020-01-02 03:04:05' /data/sub/deep.txt && printf in > /data/sub/inner/in.txt"
        + " && chmod 0705 /data/sub/inner && head -c 50331648 /dev/urandom > /data/big.bin"
        + " && mkdir -p /data/many && for i in $(seq 1 40); do printf $i > /data/many/f$i.txt; done";

    @AfterAll
    static void stopTheServer() throws IOException {
        BorgRepositoryJourneyTest.stopTheServer();
    }

    /**
     * The whole of browsing a backup, in the order a person meets it, each step's outcome exact; the screens of 4d,
     * 4e and 4f are written as they stand.
     */
    @Test
    void aBackupIsBrowsedDownloadedAndPutBackPathByPath() throws Exception {
        long began = System.nanoTime();
        // 0. (2026-12-18) A run killed at its ceiling left its world, as it does: a folder whose lock nobody holds any
        //    more, holding entries a helper container wrote as root. The attach clears it before it builds its own,
        //    so a killed run costs the lane nothing. Red before: the entries stayed in the warm host's temporary
        //    folder and every later run of the lane ran no test (EACCES at the host's start).
        Path killed = BorgRepositoryJourneyTest.WORLDS.resolve("bg2-world-killed-" + UUID.randomUUID());
        Path killedLock = killed.resolveSibling(killed.getFileName() + ".lock");
        Files.createDirectories(killed);
        Files.writeString(killedLock, "");
        HostShell.Result planted = HostShell.local().run("docker run --rm --network none -v "
            + HostShell.quote(killed + ":/w") + " alpine:latest sh -c 'mkdir -p /w/volumes/data/many"
            + " && echo 1 > /w/volumes/data/many/f1.txt'", 120);
        assertThat(planted.ok()).as("step 0 anchor: planted, " + planted.text()).isTrue();
        assertThat(Files.isWritable(killed.resolve("volumes/data/many"))).as("step 0 anchor: root's, not ours")
            .isFalse();
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "browse");
        assertThat(List.of(Files.exists(killed), Files.exists(killedLock)))
            .as("step 0: THE ASSERTION, the killed run's world is gone before this one was built")
            .containsExactly(false, false);
        InstanceBackups backups = new InstanceBackups();
        int app = world.app();
        try {
            BorgRestoreJourneyTest.inApp(app, SUB);
            byte[] big = Files.readAllBytes(Path.of(InstanceVolumes.hostPathFor(app, "data")).resolve("big.bin"));
            int backupId = backups.backupNow(app);
            Row backup = row(backupId);
            // As Borg lists it: the world's folders are backed up from FakeHostVolumes' Java copies, so owners, modes
            // and times are compared with the archive's own list, as BorgRestoreJourneyTest compares them.
            String subAsBackedUp = BorgRestoreJourneyTest.archiveListing(world,
                BorgRestoreJourneyTest.remoteKey(backupId), "data/data/sub");
            FileRoot.Backup root = FileRoot.backup(backupId);
            System.out.println("BG7 COST setup: " + millisSince(began) + " ms");

            // 1. Two readers at once: ONE helper reads the list, the second joins it and gets the same list.
            long helpers = BorgHelper.started();
            CompletableFuture<Integer> first = BorgRepositoryJourneyTest.inBackground(() -> identity(backup));
            CompletableFuture<Integer> second = BorgRepositoryJourneyTest.inBackground(() -> identity(backup));
            assertThat(first.join()).as("step 1: the same list for both readers").isEqualTo(second.join());
            assertThat(BorgHelper.started() - helpers).as("step 1: THE ASSERTION, one helper call").isEqualTo(1);
            BorgLists.Listed listed = BorgLists.open(backup);
            assertThat(listed.roots()).as("step 1: the app's folders").contains("/data/data");
            assertThat(names(listed.list("/data/data/sub", 100))).as("step 1: a directory as it was")
                .containsExactlyInAnyOrder("deep.txt", "inner");

            // 2. Directories of every size and depth are read from the kept list: no helper, and as many statements
            //    for 40 entries as for 2, at the top as two levels down.
            helpers = BorgHelper.started();
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource());
            List<Integer> statements = new ArrayList<>();
            for (String directory : List.of("/data/data/sub/inner", "/data/data/sub", "/data/data/many",
                    "/data/data")) {
                probe.reset();
                InstanceFiles.Listing listing = new InstanceFiles().list(root, directory);
                assertThat(listing.entries()).as("step 2: " + directory + " listed").isNotEmpty();
                statements.add(probe.statements.get());
            }
            assertThat(statements).as("step 2: THE ASSERTION, flat as directories grow").containsOnly(
                statements.getFirst());
            assertThat(BorgHelper.started() - helpers).as("step 2: no helper per directory").isZero();

            // 3. A restart lets the index go: the list is indexed again from the kept file, never from Borg.
            Now.setOffset(BorgLists.INDEXED_UNOPENED.plusMinutes(1));
            try {
                BorgLists.Listed again = BorgLists.open(backup);
                assertThat(again).as("step 3: indexed anew").isNotSameAs(listed);
                assertThat(names(again.list("/data/data/sub", 100))).as("step 3: the same directory")
                    .containsExactlyInAnyOrder("deep.txt", "inner");
            } finally {
                Now.setOffset(Duration.ZERO);
            }
            assertThat(BorgHelper.started() - helpers).as("step 3: THE ASSERTION, no helper after the restart")
                .isZero();

            // 4. The screen of 4d: the folders, the directory's entries with size and modified, the list's line.
            page.setViewportSize(1440, 1000);
            navigateToApp(files(backupId, "/data/data"));
            waitForHydration();
            assertThat(page.locator("[data-hh-backup-folders]").textContent()).as("step 4: the folders")
                .contains("data");
            assertThat(page.locator("[data-hh-backup-file='sub'] [data-hh-backup-file-modified]").textContent()
                .strip()).as("step 4: when it was modified, its day as digits year first and its time (FO144 4d)")
                .matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}");
            assertThat(page.locator("[data-hh-backup-files-footer]").textContent()).as("step 4: the list's line")
                .startsWith("data held ").contains(" in this backup. Read from " + world.name() + " at ");
            assertThat(page.url()).as("step 4: under the app's Backups tab").contains("/instances/" + app + "/")
                .contains("/" + HohenheimSlugs.Tab.BACKUP_FILES + "?backup=" + backupId);
            assertThat(page.locator("[data-hh-backup-files-trail]").textContent()).as("step 4: the trail and lead")
                .contains("Backups / ").contains("as they were then. Nothing here can be changed.");
            page.mouse().move(0, 0);
            assertThat(((Number) page.locator("[data-hh-backup-file='sub'] pl-dropdown-menu-trigger pl-button")
                    .evaluate("button => { let o = 1; for (let e = button; e && e.tagName !== 'PL-TABLE-ROW';"
                        + " e = e.parentElement) { o *= Number(getComputedStyle(e).opacity); } return o; }"))
                    .doubleValue())
                .as("step 4: THE ASSERTION, the row's menu is drawn with nothing hovering it (focusable means drawn)")
                .isEqualTo(1.0);
            shootAll("4d-browse");

            // 5. A file downloaded byte for byte, its length said first; a directory as a tar of exactly its entries.
            //    Read straight off the socket: 48 MB through the browser driver's protocol cost seconds and proved
            //    nothing more.
            HttpResponse<InputStream> file = requested(backupId, "/data/data/big.bin");
            assertThat(file.statusCode()).as("step 5: answered").isEqualTo(200);
            assertThat(file.headers().firstValue("content-length")).as("step 5: its length")
                .contains(String.valueOf(big.length));
            try (InputStream body = file.body()) {
                assertThat(body.readAllBytes()).as("step 5: THE ASSERTION, byte-equal").isEqualTo(big);
            }
            HttpResponse<InputStream> tar = requested(backupId, "/data/data/sub");
            assertThat(tar.headers().firstValue("content-disposition").orElse(""))
                .as("step 5: a tar named by the backup's time").contains("sub-").contains(".tar");
            try (InputStream body = tar.body()) {
                assertThat(tarNames(body.readAllBytes())).as("step 5: THE ASSERTION, exactly its entries")
                    .containsExactlyInAnyOrder("sub", "sub/deep.txt", "sub/inner", "sub/inner/in.txt");
            }

            // 6. The row's menu and its two dialogs (4e); Restore as a copy run from the dialog puts sub beside the
            //    present one with its owners, modes and times, the app running and the present sub untouched.
            BorgRestoreJourneyTest.inApp(app, "printf changed > /data/sub/deep.txt");
            navigateToApp(files(backupId, "/data/data"));
            waitForHydration();
            page.locator("[data-hh-backup-file='sub'] pl-dropdown-menu-trigger pl-button").click();
            String menu = page.locator("pl-dropdown-menu-item").allTextContents().toString();
            assertThat(menu).as("step 6: the menu")
                .contains("Open", "Download as an archive", "Restore this here", "Restore as a copy");
            assertThat(menu).as("step 6: THE ASSERTION, no whole backup's restore words under a path's entries")
                .doesNotContain("Restores the backup", "Takes a fresh backup of the backup's app");
            shootColours("4e-menu");
            page.locator("button.cms-menu-action:visible:has-text('Restore as a copy')").click();
            page.locator("[data-cms-confirm-ok]").waitFor();
            assertThat(page.content()).as("step 6: the copy's dialog names sub and where it goes")
                .contains("Restore sub as a copy", "From the backup of ", "/data/data/sub-",
                    "keeps running, and the present sub is not touched.");
            assertThat(page.locator("[data-cms-confirm-points] li").count()).as("step 6: three points, as drawn")
                .isEqualTo(3);
            shootColours("4e-copy-dialog");
            page.locator("[data-cms-confirm-ok]").click();
            String copied = Retry.of(Backoff.fixed(Duration.ofMillis(250)), 480).run(() -> {
                String found = BorgRestoreJourneyTest.inApp(app, "cd /data && ls -d sub-* 2>/dev/null || true");
                if (found.isEmpty()) {
                    throw new IOException("no copy yet");
                }
                return found;
            });
            assertThat(copied).as("step 6: named by the backup's time")
                .isEqualTo(BackupPathRestores.copyName("sub", backup));
            assertThat(BorgRestoreJourneyTest.folderListing(app, "data/" + copied))
                .as("step 6: THE ASSERTION, the copy as it was backed up").isEqualTo(subAsBackedUp);
            assertThat(BorgRestoreJourneyTest.inApp(app, "cat /data/sub/deep.txt")).as("step 6: present untouched")
                .isEqualTo("changed");
            assertThat(BorgRestoreJourneyTest.inApp(app, "ls -A /data | grep -c '^.hohenheim-restore-' || true"))
                .as("step 6: nothing left of the fetch").isEqualTo("0");

            // 7. Restore this here: a fresh backup first, sub as it was backed up, the present one kept aside.
            navigateToApp(files(backupId, "/data/data"));
            waitForHydration();
            page.locator("[data-hh-backup-file='sub'] pl-dropdown-menu-trigger pl-button").click();
            page.locator("button.cms-menu-action:visible:has-text('Restore this here')").click();
            page.locator("[data-cms-confirm-ok]").waitFor();
            assertThat(page.content()).as("step 7: the dialog says the fresh backup first and the kept name")
                .contains("Restore sub here", "First a fresh backup of ", "sub-before-",
                    "If anything fails before the swap, nothing has changed.");
            assertThat(page.locator("[data-cms-confirm-points] li").count()).as("step 7: five points, as drawn")
                .isEqualTo(5);
            shootAll("4e-here-dialog");
            page.keyboard().press("Escape");
            int before = count(app);
            BackupPathRestores.Restored here = BackupPathRestores.here(new InstanceService(), backups, backupId,
                "/data/data/sub", () -> { });
            assertThat(count(app)).as("step 7: a fresh backup first").isEqualTo(before + 1);
            assertThat(BorgRestoreJourneyTest.folderListing(app, "data/sub"))
                .as("step 7: THE ASSERTION, sub as it was backed up").isEqualTo(subAsBackedUp);
            assertThat(here.keptAs()).as("step 7: kept aside").startsWith("/data/sub-before-");
            assertThat(BorgRestoreJourneyTest.inApp(app, "cat " + here.keptAs() + "/deep.txt"))
                .as("step 7: the present one, kept").isEqualTo("changed");
            // The fresh backup step 7 made has no list yet: step 8 reads it, before step 9's backup makes the keep
            // rule remove it (a day's backups between its oldest and its newest go).
            int fresh = newest(app);

            // 8. While a list is read the tab says since when and how far (4f, top): its read waits behind a writer.
            //    The backup step 7 made first has no list yet; a writer holding the repository keeps its read waiting.
            Row newerRow = row(fresh);
            BorgAddress address = BorgAddress.parse(BorgRepositoryJourneyTest.server().address("root",
                world.path()));
            CompletableFuture<Boolean> holds = new CompletableFuture<>();
            CompletableFuture<Integer> release = new CompletableFuture<>();
            CompletableFuture<Integer> writer = BorgRepositoryJourneyTest.inBackground(() ->
                BorgRuns.writing(address, () -> {
                    holds.complete(true);
                    return release.join();
                }));
            holds.join();
            navigateToApp(files(newerRow.get(InstanceBackupModel.ID), ""));
            waitForHydration();
            assertThat(page.locator("[data-hh-backup-files-reading]").textContent()).as("step 8: the line")
                .startsWith("Reading this backup's list from " + world.name() + " since ").endsWith("so far.");
            assertThat(page.locator("pl-table-row[data-hh-backup-file]").count()).as("step 8: no part of a list")
                .isZero();
            shootAll("4f-reading");
            release.complete(0);
            writer.join();
            assertThat(names(BorgLists.await(newerRow).list("/data/data/sub", 100))).as("step 8: then read whole")
                .containsExactlyInAnyOrder("deep.txt", "inner");

            // 9. A download holds the repository's turn: the due backup waits and its run names it; the page lists
            //    it with its Stop; stopped, the backup goes on and the download ends cut off, never whole.
            InputStream holding = requested(backupId, "/data/data/big.bin").body();
            BorgRuns.Reader reader = Retry.of(Backoff.fixed(Duration.ofMillis(100)), 600).run(() -> {
                for (BorgRuns.Reader each : BorgLists.readersBeside(backup)) {
                    if (each.what() != null) {
                        return each;
                    }
                }
                throw new IOException("the download holds no turn yet");
            });
            List<Microcopy> said = new CopyOnWriteArrayList<>();
            CompletableFuture<Integer> waiting = BorgRepositoryJourneyTest.inBackground(() ->
                backups.backupNow(app, recording(said)));
            String waitsFor = Retry.of(Backoff.fixed(Duration.ofMillis(100)), 600).run(() -> {
                for (Microcopy line : said) {
                    String words = TenantConduits.operator().text(line);
                    if (words.startsWith("Waits for")) {
                        return words;
                    }
                }
                throw new IOException("the backup says no wait yet");
            });
            assertThat(waitsFor).as("step 9: THE ASSERTION, the run names the download")
                .contains("the download of /data/data/big.bin from the backup of");
            assertThat(waiting).as("step 9: waits").isNotDone();
            navigateToApp(files(backupId, "/data/data"));
            waitForHydration();
            assertThat(page.locator("[data-hh-backup-reader='" + reader.id() + "']").textContent())
                .as("step 9: the page lists the download").contains("A backup to this repository waits for it");
            shootAll("4f-download-holds");
            page.locator("[data-hh-backup-reader-stop]").click();
            int lost = waiting.join();
            assertThat(lost).as("step 9: the backup went on and was made").isPositive();
            assertThat(catchThrowable(() -> holding.transferTo(OutputStream.nullOutputStream())))
                .as("step 9: the download ended cut off").isInstanceOf(IOException.class);

            // 10. A read that fails shows no part of a list: the alert and Read the list again (4f, bottom). The backup
            //     step 9 made, never listed, loses its archive.
            Row lostRow = row(lost);
            BorgRepositoryJourneyTest.borg(world.path(), world.passphrase(), "delete",
                BorgHelper.ARCHIVE_PREFIX + BorgRestoreJourneyTest.remoteKey(lost));
            assertThat(catchThrowable(() -> BorgLists.await(lostRow))).as("step 10: not read")
                .isInstanceOf(BorgLists.NotRead.class);
            navigateToApp(files(lost, ""));
            waitForHydration();
            assertThat(page.locator("[data-hh-backup-files-failed]").textContent()).as("step 10: the alert")
                .contains("The list could not be read from " + world.name(),
                    "A list read in part is not shown");
            assertThat(page.locator("pl-table-row[data-hh-backup-file]").count()).as("step 10: no part of a list")
                .isZero();
            assertThat(page.locator("[data-hh-backup-files-again]").textContent()).as("step 10: read again")
                .contains("Read the list again");
            shootAll("4f-not-read");

            // 11. Rights (ruling B5): files.read alone is no browse; with backups it is, and Browse stands on 4a.
            UUID person = ApiSupport.user("bg7-reader-" + world.tag() + "@live.test");
            RecordGrants.grant(GrantSubjectType.USER, person, InstanceModel.MODEL_ID, app,
                HohenheimCapabilities.FILES_READ, true);
            AccessContext reading = AccessContext.detached(new UserPrincipal(person, "user-" + person));
            assertThat(root.permits(reading, InstanceFiles.READ)).as("step 11: THE ASSERTION, refused").isFalse();
            assertThat(InstanceFilesPage.onBackups().visibleFor(backup, reading)).as("step 11: no tab").isFalse();
            RecordGrants.grant(GrantSubjectType.USER, person, InstanceModel.MODEL_ID, app,
                HohenheimCapabilities.BACKUPS, true);
            assertThat(root.permits(reading, InstanceFiles.READ)).as("step 11: with backups").isTrue();
            assertThat(root.permits(reading, InstanceFiles.WRITE)).as("step 11: never written").isFalse();
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, app,
                HohenheimSlugs.Tab.BACKUPS).toUrl());
            waitForHydration();
            assertThat(page.locator("text=Browse").count()).as("step 11: Browse on 4a's rows")
                .isPositive();

            // 11b. A claim no archive bears out (a found archive's manifest is untrusted): the app's archive, its row
            //      claiming a guest of a kind no one names, is judged by the strictest rules, a machine's, so nothing
            //      of it is read, and restore this here is refused in the guest's words.
            Row claimed = row(backupId);
            Map<String, Object> lying = new LinkedHashMap<>(RawValues.map(claimed.get(InstanceBackupModel.SUMMARY)));
            lying.put(InstanceBackupModel.SUMMARY_GUEST, "plain");
            claimed.set(InstanceBackupModel.SUMMARY, lying);
            Models.get(InstanceBackupModel.class).save(claimed);
            AccessContext operator = TenantConduits.operator();
            BorgBackupTree lied = BorgBackupTree.of(row(backupId));
            assertThat(lied.guest()).as("step 11b: an unknown kind is a machine's rules")
                .isEqualTo(BackupManifest.GuestEntry.TYPE_MACHINE);
            Throwable liedRead = catchThrowable(() -> lied.readFile(lied.handle(), "/data/data/big.bin", 1 << 30));
            assertThat(operator.text(HohenheimViolations.wordsOf(liedRead))).as("step 11b: nothing of it read")
                .startsWith("/data/data/big.bin lies with the virtual machine's firmware variables and TPM state");
            Throwable liedHere = catchThrowable(() -> BackupPathRestores.here(new InstanceService(), backups, backupId,
                "/data/data/sub", () -> { }));
            assertThat(operator.text(HohenheimViolations.wordsOf(liedHere)))
                .as("step 11b: THE ASSERTION, the hostile claim refused at the restore's own check")
                .contains("holds a whole guest: restore this here is for folders of apps");

            // 12. The list goes with its backup.
            Path kept = InstanceBackups.stagingRoot().resolve("borg-lists").resolve("bk" + backupId);
            assertThat(kept).as("step 12: kept").isDirectory();
            backups.delete(backupId);
            assertThat(kept).as("step 12: THE ASSERTION, dropped with its backup").doesNotExist();
            guests(world, backups, operator);
            System.out.println("BG7 COST journey: " + millisSince(began) + " ms");
        } finally {
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    /**
     * Steps 13 to 17 (BG8 wave 5): guests held whole, browsed in the Files mechanism as an app's folders are; a system
     * container's files read, a virtual machine's listed and nothing of it read; restore this here refused for both.
     */
    private void guests(BorgRepositoryJourneyTest.@NonNull Attached world, @NonNull InstanceBackups backups,
                        @NonNull AccessContext reader) throws Exception {
        String guestName = "bg8-browse-" + world.tag();
        int guest = BorgRepositoryJourneyTest.guestApp(guestName, world.storageId());
        try {
            // 13. A system container: its tree under its root, a file of it downloaded byte for byte, the tab's line
            //     saying it holds the whole container, its row and read the whole container too (made here, so its
            //     row establishes its kind; no list read for them); restore this here refused in words.
            Row container = row(backups.backupNow(guest));
            int containerId = container.get(InstanceBackupModel.ID);
            BorgLists.await(container);
            BorgBackupTree tree = BorgBackupTree.of(container);
            assertThat(tree.guest()).as("step 13: a container").isEqualTo(BackupManifest.GuestEntry.TYPE_CONTAINER);
            assertThat(tree.roots()).as("step 13: browsing starts at the guest's root").containsExactly("/guest/rootfs");
            assertThat(names(tree.listed().list("/guest/rootfs", 10))).as("step 13: its files").contains("hostname");
            assertThat(new String(tree.readFile(tree.handle(), "/guest/rootfs/hostname", 1024),
                StandardCharsets.UTF_8)).as("step 13: THE ASSERTION, a file of the guest, downloaded")
                .isEqualTo(guestName);
            String containerHeld = "The whole system container, its files read as files";
            assertThat(world.admin().call("read", Map.of("codes", List.of(McpCalls.code(InstanceBackupModel.MODEL_ID,
                containerId, reader)))).text()).as("step 13: its read").contains(containerHeld);
            navigateToApp(files(containerId, "/guest/rootfs"));
            waitForHydration();
            assertThat(page.locator("[data-hh-backup-files-guest]").textContent()).as("step 13: the tab's line")
                .contains("holds the whole system container", "Restore this here is for folders of apps");
            assertThat(page.locator("[data-hh-backup-file='hostname']").count()).as("step 13: its file").isEqualTo(1);
            assertThat(page.locator("[data-hh-backup-file-refused]").count()).as("step 13: nothing refused")
                .isZero();
            shootAll("13-guest-container");
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, guest,
                HohenheimSlugs.Tab.BACKUPS).toUrl());
            waitForHydration();
            assertThat(page.content()).as("step 13: its row on the Backups tab").contains(containerHeld);
            shootAll("13-guest-row");
            Throwable containerHere = catchThrowable(() -> BackupPathRestores.here(new InstanceService(), backups,
                containerId, "/guest/rootfs/hostname", () -> { }));
            assertThat(reader.text(HohenheimViolations.wordsOf(containerHere))).as("step 13: restore this here")
                .isEqualTo("The backup from " + reader.text(InstanceBackupModel.title(container)) + " holds a whole"
                    + " guest: restore this here is for folders of apps, and Hohenheim writes nothing into a running"
                    + " system from outside it. The guest comes back whole with Restore.");

            // 14. A virtual machine that ran: its tree shows its disk image, firmware variables and TPM state; nothing
            //     inside the disk is read, its keys are not downloaded, each row says why; its read names its state.
            FakeNativeDaemons.FakeWorkload vm = FakeNativeDaemons.daemonOf(new InstanceService().resolve(guest)
                .serverId()).get(FakeNativeDaemons.handleOf(guest));
            vm.machine = true;
            vm.ran = true;
            Row machine = row(backups.backupNow(guest));
            int machineId = machine.get(InstanceBackupModel.ID);
            BorgLists.await(machine);
            BorgBackupTree machineTree = BorgBackupTree.of(machine);
            assertThat(machineTree.roots()).as("step 14: its folder").containsExactly("/guest");
            assertThat(names(machineTree.listed().list("/guest", 20))).as("step 14: what it holds")
                .contains("root.img", "qemu.nvram", "tpm.hohtpm");
            Throwable disk = catchThrowable(() -> machineTree.readFile(machineTree.handle(), "/guest/root.img",
                1L << 40));
            assertThat(reader.text(HohenheimViolations.wordsOf(disk))).as("step 14: THE ASSERTION, no disk read")
                .isEqualTo("/guest/root.img belongs to a virtual machine's disks: Hohenheim reads nothing inside a"
                    + " disk and hands none out. The machine comes back whole with Restore.");
            Throwable keys = catchThrowable(() -> machineTree.readFile(machineTree.handle(),
                "/guest/tpm.hohtpm/tpm2-00.permall", 1L << 20));
            assertThat(reader.text(HohenheimViolations.wordsOf(keys))).as("step 14: THE ASSERTION, no keys out")
                .isEqualTo("/guest/tpm.hohtpm/tpm2-00.permall lies with the virtual machine's firmware variables and"
                    + " TPM state, which hold its keys: it is never downloaded. It comes back only inside the whole"
                    + " machine.");
            Throwable folder = catchThrowable(() -> machineTree.writeTar(machineTree.handle(), "/guest",
                OutputStream.nullOutputStream()));
            assertThat(reader.text(HohenheimViolations.wordsOf(folder))).as("step 14: nor its folder as a tar")
                .startsWith("/guest lies with the virtual machine's firmware variables");
            assertThat(world.admin().call("read", Map.of("codes", List.of(McpCalls.code(InstanceBackupModel.MODEL_ID,
                machineId, reader)))).text()).as("step 14: its read names its kind and state")
                .contains("The whole virtual machine, its disks read as disk images; its firmware variables and TPM"
                    + " state are inside");
            navigateToApp(files(machineId, "/guest"));
            waitForHydration();
            assertThat(page.locator("[data-hh-backup-files-guest]").textContent()).as("step 14: the tab's line")
                .contains("files inside a disk are not read");
            assertThat(page.locator("[data-hh-backup-file='root.img'] [data-hh-backup-file-refused]").textContent())
                .as("step 14: the disk's row").isEqualTo("Not read: a disk of the machine");
            assertThat(page.locator("[data-hh-backup-file='tpm.hohtpm'] [data-hh-backup-file-refused]").textContent())
                .as("step 14: the TPM's row").isEqualTo("Not downloaded: it lies with the machine's keys");
            assertThat(page.locator("[data-hh-backup-file-download]").count()).as("step 14: no download offered")
                .isZero();
            assertThat(page.locator("[data-hh-backup-file='root.img'] pl-dropdown-menu-trigger, "
                + "[data-hh-backup-file='qemu.nvram'] pl-dropdown-menu-trigger").count())
                .as("step 14: THE ASSERTION, a file row offering nothing draws no menu").isZero();
            assertThat(page.locator("[data-hh-backup-file='tpm.hohtpm'] pl-dropdown-menu-trigger").count())
                .as("step 14: the directory keeps its Open").isEqualTo(1);
            shootAll("14-guest-machine");
            Throwable machineHere = catchThrowable(() -> BackupPathRestores.here(new InstanceService(), backups,
                machineId, "/guest/root.img", () -> { }));
            assertThat(reader.text(HohenheimViolations.wordsOf(machineHere))).as("step 14: restore this here")
                .contains("holds a whole guest: restore this here is for folders of apps");

            // 15. A guest's archive whose row claims nothing (a found manifest that lies by leaving it out): its own
            //     list names the guest, and restore this here is refused all the same.
            Map<String, Object> silent = new LinkedHashMap<>(RawValues.map(container.get(InstanceBackupModel.SUMMARY)));
            silent.remove(InstanceBackupModel.SUMMARY_GUEST);
            silent.remove(BackupManifest.PAYLOAD_KEY);
            Row unclaimed = row(containerId);
            unclaimed.set(InstanceBackupModel.SUMMARY, silent);
            Models.get(InstanceBackupModel.class).save(unclaimed);
            Throwable unclaimedHere = catchThrowable(() -> BackupPathRestores.here(new InstanceService(), backups,
                containerId, "/guest/rootfs/hostname", () -> { }));
            assertThat(reader.text(HohenheimViolations.wordsOf(unclaimedHere)))
                .as("step 15: THE ASSERTION, judged by its own list").contains("holds a whole guest");

            // 16. A found machine's archive whose manifest claims a container: the Files tab's judgement (its list)
            //     and the words drawn without the list (read, page, row) cannot disagree; a claimed guest is refused
            //     put back here and as a copy before any list is read, its kept list gone and none read again.
            Map<String, Object> lyingMachine = new LinkedHashMap<>(RawValues.map(
                machine.get(InstanceBackupModel.SUMMARY)));
            lyingMachine.put(InstanceBackupModel.SUMMARY_GUEST, BackupManifest.GuestEntry.TYPE_CONTAINER);
            lyingMachine.put(InstanceBackupModel.SUMMARY_FOUND, true);
            Row found = row(machineId);
            found.set(InstanceBackupModel.SUMMARY, lyingMachine);
            Models.get(InstanceBackupModel.class).save(found);
            assertThat(BorgBackupTree.of(row(machineId)).guest()).as("step 16: the Files tab judges a machine")
                .isEqualTo(BackupManifest.GuestEntry.TYPE_MACHINE);
            assertThat(reader.text(Objects.requireNonNull(InstanceBackups.heldWords(row(machineId)))))
                .as("step 16: THE ASSERTION, the words without the list name no container").isEqualTo("A whole guest");
            BorgLists.drop(machineId);
            Path machineList = InstanceBackups.stagingRoot().resolve("borg-lists").resolve("bk" + machineId);
            Throwable foundHere = catchThrowable(() -> BackupPathRestores.here(new InstanceService(), backups,
                machineId, "/guest/root.img", () -> { }));
            Throwable foundCopy = catchThrowable(() -> BackupPathRestores.copy(machineId, "/guest/root.img"));
            assertThat(List.of(reader.text(HohenheimViolations.wordsOf(foundHere)),
                reader.text(HohenheimViolations.wordsOf(foundCopy)))).as("step 16: refused in the guest's words")
                .allMatch(said -> said.contains("holds a whole guest: restore this here is for folders of apps"));
            assertThat(BorgLists.stopReading(machineId)).as("step 16: no list read started").isFalse();
            assertThat(machineList).as("step 16: none kept again").doesNotExist();

            // 17. A system container's archive whose folder holds more than a container's (six entries beside its
            //     root): judged by the machine's rules, nothing of it read, its tab drawn, never an error page, and
            //     restore this here refused in the guest's words.
            vm.machine = false;
            vm.heldBeside.addAll(List.of("one.txt", "two.txt", "three.txt", "four.txt"));
            Row crowded = row(backups.backupNow(guest));
            int crowdedId = crowded.get(InstanceBackupModel.ID);
            BorgLists.await(crowded);
            BorgBackupTree crowdedTree = BorgBackupTree.of(crowded);
            assertThat(crowdedTree.listed().childrenOf("/guest")).as("step 17: six entries").isEqualTo(6);
            assertThat(crowdedTree.guest()).as("step 17: a machine's rules")
                .isEqualTo(BackupManifest.GuestEntry.TYPE_MACHINE);
            assertThat(crowdedTree.roots()).as("step 17: browsing starts at its folder").containsExactly("/guest");
            Throwable crowdedRead = catchThrowable(() -> crowdedTree.readFile(crowdedTree.handle(),
                "/guest/rootfs/hostname", 1024));
            assertThat(reader.text(HohenheimViolations.wordsOf(crowdedRead))).as("step 17: THE ASSERTION, nothing read")
                .startsWith("/guest/rootfs/hostname lies with the virtual machine's firmware variables");
            navigateToApp(files(crowdedId, "/guest"));
            waitForHydration();
            assertThat(page.locator("[data-hh-backup-files-guest]").textContent()).as("step 17: the tab's line")
                .contains("files inside a disk are not read");
            assertThat(page.locator("[data-hh-backup-file='one.txt'] [data-hh-backup-file-refused]").textContent())
                .as("step 17: a planted file's row").isEqualTo("Not downloaded: it lies with the machine's keys");
            Throwable crowdedHere = catchThrowable(() -> BackupPathRestores.here(new InstanceService(), backups,
                crowdedId, "/guest/rootfs/hostname", () -> { }));
            assertThat(reader.text(HohenheimViolations.wordsOf(crowdedHere))).as("step 17: restore this here")
                .contains("holds a whole guest: restore this here is for folders of apps");
            vm.heldBeside.clear();
        } finally {
            BorgRepositoryJourneyTest.removeGuest(guest);
        }
    }

    private static @NonNull Row row(int backupId) {
        return Objects.requireNonNull(Models.get(InstanceBackupModel.class).findById(backupId));
    }

    /** @return the list a reader got, by its identity, waiting for the read either started or joined */
    private static int identity(@NonNull Row backup) {
        try {
            return System.identityHashCode(BorgLists.await(backup));
        } catch (IOException unread) {
            throw new UncheckedIOException(unread);
        }
    }

    private static @NonNull List<String> names(@NonNull List<BorgLists.Item> items) {
        return items.stream().map(BorgLists.Item::name).toList();
    }

    private static @NonNull String files(int backupId, @NonNull String path) {
        RouteTarget tab = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCE_BACKUPS, backupId,
            HohenheimSlugs.Tab.FILES);
        return (path.isEmpty() ? tab : tab.with(HohenheimParams.FILES_PATH, path)).toUrl();
    }

    private static @NonNull String download(int backupId, @NonNull String path) {
        return HohenheimEndpoints.BACKUP_FILE_DOWNLOAD.with(HohenheimEndpoints.BACKUP_ID, backupId)
            .with(HohenheimParams.FILES_PATH, path).toUrl();
    }

    /** @return the names a tar holds, directories without their slash */
    private static @NonNull List<String> tarNames(byte @NonNull [] tar) throws IOException {
        List<String> names = new ArrayList<>();
        try (ArchiveTree.Reader reader = ArchiveTree.ofTar(new ByteArrayInputStream(tar))) {
            for (ArchiveTree.Entry entry = reader.next(); entry != null; entry = reader.next()) {
                names.add(entry.path().replaceAll("/+$", ""));
                reader.body().transferTo(OutputStream.nullOutputStream());
            }
        }
        return names;
    }

    private static int count(int app) {
        return Models.get(InstanceBackupModel.class).find().noCache().where(InstanceBackupModel.INSTANCE_ID.eq(app))
            .all().size();
    }

    private static int newest(int app) {
        int newest = 0;
        for (Row each : Models.get(InstanceBackupModel.class).find().noCache()
                .where(InstanceBackupModel.INSTANCE_ID.eq(app)).all()) {
            newest = Math.max(newest, each.get(InstanceBackupModel.ID));
        }
        return newest;
    }

    /** @return a download as it is answered, its body read as the caller reads it, from the page's session */
    private @NonNull HttpResponse<InputStream> requested(int backupId, @NonNull String path) throws Exception {
        String session = null;
        for (Cookie cookie : page.context().cookies()) {
            if (SessionCookies.name().equals(cookie.name)) {
                session = cookie.value;
            }
        }
        HttpResponse<InputStream> answer = HttpClient.newHttpClient().send(requestTo(download(backupId, path))
            .header("Cookie", sessionCookieHeader(Objects.requireNonNull(session))).GET().build(),
            HttpResponse.BodyHandlers.ofInputStream());
        assertThat(answer.statusCode()).as("the download of " + path + " answered").isEqualTo(200);
        return answer;
    }

    /** @return a backup's run that keeps every progress line it is told */
    private static @NonNull BackupRun recording(@NonNull List<Microcopy> said) {
        return new BackupRun() {
            @Override public void stepDone(@NonNull Microcopy detail) { }
            @Override public void stepSkipped() { }
            @Override public void stepUndone(@NonNull Microcopy why) { }
            @Override public void progress(@NonNull Microcopy line) { said.add(line); }
            @Override public void lead(@NonNull Microcopy lead) { }
            @Override public void outcome(@NonNull Microcopy outcome) { }
            @Override public java.time.Duration took() { return null; }
            @Override public OperationCall.@NonNull StopListening onStop(@NonNull Runnable listener) {
                return OperationCall.StopListening.NONE;
            }
            @Override public boolean stopAsked() { return false; }
            @Override public void following(int backupId) { }
        };
    }

    private void shoot(@NonNull String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve(name + ".png")).setFullPage(true));
    }

    /** The screen as it stands, light and dark at desktop width: what a resize could close stays open. */
    private void shootColours(@NonNull String name) {
        shoot(name + "-light");
        page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.DARK));
        shoot(name + "-dark");
        page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.LIGHT));
    }

    /** The screen as it stands, light and dark at desktop width, then light at a phone's. */
    private void shootAll(@NonNull String name) {
        shoot(name + "-light");
        page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.DARK));
        shoot(name + "-dark");
        page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.LIGHT));
        page.setViewportSize(390, 844);
        shoot(name + "-phone");
        page.setViewportSize(1440, 1000);
    }
}
