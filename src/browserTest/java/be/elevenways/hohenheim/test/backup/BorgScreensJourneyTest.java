package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceBackupOperations;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.borg.BorgAddress;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgChecks;
import be.elevenways.hohenheim.server.backup.borg.BorgKeys;
import be.elevenways.hohenheim.server.backup.borg.BorgRepository;
import be.elevenways.hohenheim.server.backup.borg.BorgRuns;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import be.elevenways.hohenheim.server.cms.BackupTargetParts;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.RunWaits;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.BackupLaneFixture;
import be.elevenways.hohenheim.test.instance.FakeNativeDaemons;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.history.HistoryText;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.security.SystemPrincipal;
import be.elevenways.zenit.common.task.record.StepFailurePolicy;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.server.task.record.RecordScheduleTestSupport;
import be.elevenways.zenit.storage.s3.server.S3StorageKind;
import be.elevenways.zenit.storage.sftp.server.SftpStorageKind;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.ColorScheme;
import com.microsoft.playwright.options.WaitForSelectorState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The Borg screens of board FO144 in a browser (BG4), over the real repository server of BorgRepositoryJourneyTest:
 * a storage's page, its key shown, the Storages list, an app's Backups tab and the same tab while the repository does
 * not answer, and the picks that list it off where it cannot take what they choose (6), each written to
 * build/borg-screenshots beside the board.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: needs the Docker socket and internet for the image build; runs via `zenit-dev test --all`
class BorgScreensJourneyTest extends HohenheimTestBase {

    @AfterAll
    static void stopTheServer() throws IOException {
        BorgRepositoryJourneyTest.stopTheServer();
    }

    /**
     * The screens of board FO144 in a browser over a real repository (BG4): the storage's page with what its read
     * found and its key panel before and after the press (3a to 3c), the Storages list's row (1), the app's Backups
     * tab (4a), the same tab while the repository does not answer (4c), the picks listing it off (6) and a
     * backup's run while it sends and once done (5a, 5b) with its Stop. Each screen is written to
     * build/borg-screenshots, light and dark, desktop and phone, to compare with the board.
     */
    @Test
    void theBorgScreensReadAsTheBoardDrawsThem() throws Exception {
        long began = System.nanoTime();
        BorgRepositoryJourneyTest.server();
        BorgRepositoryJourneyTest.Attached world = BorgRepositoryJourneyTest.attach(baseUrl(), "screens");
        int storageId = world.storageId();
        int app = world.app();
        try {
            InstanceBackups backups = new InstanceBackups();
            backups.backupNow(app);
            Files.writeString(Path.of(InstanceVolumes.hostPathFor(app, "data")).resolve("notes.txt"), "two");
            // The second backup a schedule's step asks for, as a schedule's run does: Made by says Schedule.
            RecordScheduleTestSupport.asScheduleStep(() -> backups.backupNow(app));
            Row storage = Objects.requireNonNull(Models.get(BackupTargetModel.class).findById(storageId));
            BorgBackups.read(storage);
            BorgChecks.checkDue(Objects.requireNonNull(Models.get(BackupTargetModel.class).findById(storageId)),
                Now.instant());
            BorgChecks.sweepCaches(BorgChecks.saved());
            Map<String, Object> repository = RawValues.map(Objects.requireNonNull(Models.get(BackupTargetModel.class)
                .findById(storageId)).get(BackupTargetModel.REPOSITORY));
            assertThat(repository).as("setup: the read kept what it found")
                .containsKeys(BorgRepository.STORED_BYTES, BorgRepository.DATA_BYTES, BorgRepository.READ_AT)
                .containsEntry(BorgRepository.ARCHIVES, 2).doesNotContainKey(BorgRepository.SILENT_SINCE);
            System.out.println("BG4 COST setup: " + millisSince(began) + " ms");

            // 1. The storage's page (3a, 3c): what it is and who added it beside the title, Test and Edit in the
            //    heading, the repository's facts, what it holds, what keeps backups in it and the key panel saying
            //    nobody was shown the passphrase; neither secret is in the page.
            page.setViewportSize(1440, 900);
            String storagePage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.BACKUP_TARGETS, storageId,
                RecordOverview.SLUG).toUrl();
            navigateToApp(storagePage);
            waitForHydration();
            Locator borg = page.locator("[data-hh-borg-storage]");
            assertThat(page.locator("[data-cms-record-lead]").first().textContent().strip())
                .as("step 1: what it is and who added it, by their name even to them, beside the title")
                .startsWith("Borg repository, added by ").doesNotContain("added by you")
                .containsPattern(" on \\d{4}-\\d{2}-\\d{2}$");
            assertThat(page.locator(".cms-record-head-actions").first().textContent())
                .as("step 1: the heading's verbs").contains("Test", "Edit");
            //    Delete stands in the heading after Edit (FO144 3a), dead while its app backs up here: focusable, it
            //    says why to keyboard and reader, and it is no longer under More.
            Locator delete = page.locator(".cms-record-head-actions pl-button[data-action-id='"
                + BackupTargetParts.DELETE.id() + "']");
            assertThat(delete.count()).as("step 1: Delete in the heading, once").isEqualTo(1);
            Locator deleteFace = delete.locator("button").first();
            assertThat(deleteFace.getAttribute("aria-disabled")).as("step 1: dead").isEqualTo("true");
            assertThat(deleteFace.getAttribute("disabled")).as("step 1: yet focusable, so its reason is reached")
                .isNull();
            deleteFace.focus();
            assertThat(delete.locator(".reason").textContent()).as("step 1: why, what uses it")
                .startsWith("In use by").contains("Choose another storage");
            assertThat(delete.getAttribute("variant")).as("step 1: a neutral button, no danger tone (FO144 3a)")
                .isEqualTo("secondary");
            assertThat(page.locator(".cms-record-head-actions").first().textContent().indexOf("Edit"))
                .as("step 1: after Edit").isLessThan(page.locator(".cms-record-head-actions").first().textContent()
                    .lastIndexOf("Delete"));
            assertThat(page.locator("[data-action-id='" + BackupTargetParts.DELETE.id() + "']").count())
                .as("step 1: drawn once on the page, no longer also under More").isEqualTo(1);
            assertThat(borg.locator("[data-hh-borg-repository]").textContent()).as("step 1: the repository")
                .contains(world.path(), "Server's key", "Hohenheim's key",
                    "May add and remove backups", "Yes, before anything leaves the server", "1.4.5 on", "Checked",
                    ", nothing wrong", "Every backup is read back in full on the 1st of each month; last on ");
            assertThat(borg.locator("[data-hh-borg-repository]").textContent())
                .as("step 1: checked today or yesterday by name, at its time (FO144 3a)")
                .containsPattern(RECENT + ", nothing wrong");
            assertThat(borg.locator("[data-hh-borg-holds]").textContent()).as("step 1: the last backup, at its time")
                .containsPattern(RECENT + ", bg2-app-");
            assertThat(borg.locator("[data-hh-borg-holds-line]").textContent()).as("step 1: what it holds")
                .contains("for 2 backups of").contains("the same data is stored once");
            assertThat(borg.locator("[data-hh-borg-holds]").textContent()).as("step 1: its rule, its working files")
                .contains("7 daily, for each app and database", "of working files",
                    "Borg's memory of what it already sent. Removed with this storage.");
            assertThat(borg.locator("[data-hh-borg-user]").textContent()).as("step 1: used by its app")
                .contains("bg2-app-" + world.tag(), "App", "2 backups");
            assertThat(borg.locator("pl-table-head").allTextContents().toString()).as("step 1: every head says itself")
                .contains("Name", "Kind", "Keeps here", "Newest");
            assertThat(page.locator("a[href='/admin/" + HohenheimSlugs.STORAGES + "']").count())
                .as("step 1: the Storages crumb opens the Storages list").isPositive();
            assertThat(borg.locator("[data-hh-borg-never-shown]").textContent()).as("step 1: 3c")
                .contains("Nobody has been shown the passphrase yet");
            assertThat(page.content().replace(world.path(), "")).as("step 1: no secret before the press, the folder"
                + " named like it aside").doesNotContain(world.passphrase());
            shoot("3c-storage-never-shown");

            // 2. The press shows both (3b), recorded; the next page names who was last shown it and the warning is
            //    gone, as the attention item is.
            borg.locator("[data-hh-borg-show]").click();
            page.locator("[data-hh-borg-passphrase]").waitFor();
            assertThat(page.locator("[data-hh-borg-passphrase] pl-code").getAttribute("value"))
                .as("step 2: the passphrase").isEqualTo(world.passphrase());
            assertThat(page.locator("[data-hh-borg-repository-key] pl-code").getAttribute("value"))
                .as("step 2: the key").startsWith("BORG_KEY ");
            assertThat(page.locator("[data-hh-borg-shown-to]").textContent()).as("step 2: to whom, by their name even"
                    + " to them, and when, by its day and time, which stays true past midnight").doesNotContain("today")
                .matches("Shown to (?!you )\\S.* on .*\\d{1,2} .*\\d{2}:\\d{2}, and recorded in Activity\\..*");
            shoot("3b-key-shown");
            navigateToApp(storagePage);
            waitForHydration();
            assertThat(page.locator("[data-hh-borg-never-shown]").count()).as("step 2: shown now").isZero();
            assertThat(page.locator("[data-hh-borg-last-shown]").textContent())
                .as("step 2: last shown, to whom by name").contains("Every showing is recorded in Activity.",
                    "Last shown").doesNotContain("to you");
            assertThat(page.content().replace(world.path(), "")).as("step 2: hidden again")
                .doesNotContain(world.passphrase());
            shootAll("3a-storage");

            // 3. The Storages list (1): the name opening the storage's page, the kind under it, the address whole with
            //    what it keeps under it, its last backup and what it holds, Test and Edit in view.
            navigateToApp("/admin/" + HohenheimSlugs.STORAGES);
            waitForHydration();
            Locator storageRow = page.locator("pl-table-row")
                .filter(new Locator.FilterOptions().setHasText(world.name()));
            String row = storageRow.textContent();
            assertThat(row).as("step 3: the last backup, today or yesterday by name at its time")
                .containsPattern(RECENT)
                .doesNotContain(" ago");
            assertThat(row).as("step 3: the row").contains("Borg repository", world.path(), "Keeps 7 daily",
                "Holds ");
            assertThat(storageRow.locator("a[href='" + storagePage + "']").count())
                .as("step 3: the name opens its page")
                .isPositive();
            Locator where = storageRow.locator(
                "pl-table-cell[data-column='where'] .cms-cell-composite > :first-child");
            assertThat(where.evaluate("e => e.scrollWidth <= e.clientWidth && e.scrollHeight <= e.clientHeight"))
                .as("step 3: the address whole, never cut").isEqualTo(true);
            assertThat(storageRow.locator("pl-table-cell[data-column='where'][data-code]").count())
                .as("step 3: the address as typed").isEqualTo(1);
            assertThat(page.locator("pl-table-head").allTextContents().toString()).as("step 3: the heads")
                .contains("Where", "Used by", "Last backup", "Room").doesNotContain("Room left");
            assertThat(page.content()).as("step 3: the lead").contains("Where addresses keep their files");
            for (String verb : List.of("Test", "Edit")) {
                Locator drawn = storageRow.locator("a, button").filter(new Locator.FilterOptions().setHasText(verb))
                    .first();
                assertThat(drawn.evaluate("e => { const r = e.getBoundingClientRect();"
                    + " return r.width > 0 && r.right <= window.innerWidth; }"))
                    .as("step 3: " + verb + " in view, beside the whole address").isEqualTo(true);
            }
            shootAll("1-storages");

            // 3b. The form's Test (2a): under when it ran and that nothing was written, each thing it looked at,
            //     marked as it held; the same Test at a port nothing answers on (2b) stops at the first, said why.
            BorgAddress stored = BorgAddress.parse(String.valueOf(BorgStorageKind.textOf(RawValues.map(
                Objects.requireNonNull(Models.get(BackupTargetModel.class).findById(storageId))
                    .get(BackupTargetModel.SETTINGS)).get("address"))));
            page.locator("pl-table-row").filter(new Locator.FilterOptions().setHasText(world.name()))
                .locator("a, button").filter(new Locator.FilterOptions().setHasText("Edit")).first().click();
            // The row's Edit opens the storage's edit page, kept to come back to in Dutch.
            page.waitForURL(url -> !url.endsWith("/" + HohenheimSlugs.STORAGES));
            waitForHydration();
            String editPage = page.url();
            page.locator("[data-cms-form-foot-action]").first().click();
            page.waitForSelector("[data-cms-form-foot-checks]", BORG_ANSWER);
            assertThat(page.locator("[data-cms-form-foot-checks-title]").textContent()).as("step 3b: when, nothing")
                .startsWith("Tested at ").endsWith(". Nothing was written.");
            List<String> checks = page.locator("[data-cms-form-foot-check] pl-list-item-title").allTextContents()
                .stream().map(String::strip).toList();
            assertThat(checks.subList(0, 4)).as("step 3b: each check in its words").containsExactly(
                "Reached " + stored.host() + " on port " + stored.port(), "The server showed the key you confirmed",
                "Signed in with Hohenheim's key", "Borg 1 answered");
            assertThat(checks.get(4)).as("step 3b: the storage's own repository, by the id it holds").startsWith(
                "Its repository answers, encrypted");
            assertThat(page.locator("[data-cms-form-foot-check][data-held]").count()).as("step 3b: every one held")
                .isEqualTo(5);
            shootAll("2a-test");
            Locator addressInput = page.locator("[name='settings.address'] input:not([type='hidden']),"
                + " input[name='settings.address']").first();
            addressInput.fill(new BorgAddress(stored.user(), stored.host(), 9, stored.path()).spelled());
            page.locator("[data-cms-form-foot-action]").first().click();
            page.waitForSelector("[data-cms-form-foot-result][data-refused] [data-cms-form-foot-checks]");
            assertThat(page.locator("[data-cms-form-foot-check] pl-list-item-title").allTextContents().stream()
                .map(String::strip).toList()).as("step 3b: the refusal, on the check that failed, nothing after it")
                .containsExactly(stored.host() + " did not answer on port 9");
            assertThat(page.locator("[data-cms-form-foot-check]:not([data-held]) pl-list-item-meta").textContent()
                .strip()).as("step 3b: and why").isEqualTo("Hohenheim waits up to 10s. Nothing else was tried.");
            shoot("2b-no-answer");

            // 4. The app's Backups tab (4a): where they go and what it keeps, then the backups in their columns,
            //    each said made by whom (a schedule's step, the system), and the list's own line.
            String tab = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, app,
                HohenheimSlugs.Tab.BACKUPS).toUrl();
            navigateToApp(tab);
            waitForHydration();
            assertThat(page.locator("[data-hh-borg-goes-to]").textContent()).as("step 4: where they go")
                .isEqualTo("Backups go to " + world.name() + ", which keeps 7 daily.");
            for (String head : List.of("Backup", "App's data", "Added", "The app meanwhile", "Made by")) {
                assertThat(page.locator("pl-table-head").allTextContents().toString()).as("step 4: " + head)
                    .contains(head);
            }
            assertThat(page.locator("[data-cms-child-list-foot] [data-hh-borg-list-footer]").textContent())
                .as("step 4: the list's line, inside its card")
                .startsWith("2 backups of bg2-app-" + world.tag() + ". Read from " + world.name() + " at ");
            assertThat(page.locator("pl-table-head").allTextContents().toString()).as("step 4: no column of No error")
                .doesNotContain("Failure");
            assertThat(page.locator("pl-button:has-text('Backups go to')").count())
                .as("step 4: where they go is said once, in the lead").isZero();
            // (2026-12-18) Back up now stands at the end of that sentence, primary, and the list draws no heading of its
            // own above its rows ("App backups"): the sentence is its heading (FO144 4a).
            assertThat(page.locator("[data-hh-borg-backups-actions] pl-button:has-text('Back up now')")
                .getAttribute("variant")).as("step 4: THE ASSERTION, Back up now primary, on the sentence's line")
                .isEqualTo("primary");
            assertThat(page.locator("pl-button:has-text('Back up now')").count()).as("step 4: offered once")
                .isEqualTo(1);
            assertThat(page.locator("[data-cms-child-list-card] pl-card-title").allTextContents())
                .as("step 4: no heading over the backups' card").doesNotContain("App backups");
            Locator restores = page.locator("[data-cms-row-menu-button] pl-button");
            assertThat(restores.allTextContents()).as("step 4: each backup's Restore, a button of its own")
                .hasSize(2).allMatch(words -> words.strip().equals("Restore"));
            List<Integer> keys = page.locator("pl-table-row:has([data-cms-row-menu-button])").all().stream()
                .map(listed -> Integer.valueOf(Objects.requireNonNull(listed.getAttribute("data-row-key")))).toList();
            assertThat(keys).as("step 4: the newest on top").isSortedAccordingTo((a, b) -> b - a);
            assertThat(page.locator("pl-table-row:has([data-cms-row-menu-button])").first().textContent())
                .as("step 4: the newest, a schedule's, made by Schedule").contains("Schedule");
            assertThat(page.locator("pl-table-row:has([data-cms-row-menu-button])").first().textContent())
                .as("step 4: the newest, today or yesterday by name at its time (FO144 4a)").containsPattern(RECENT)
                .doesNotContain(" ago");
            // (2026-12-18) The older one the test made as the installation's own work, which no person asked for:
            // Made by says the system's own name, as the activity log names it, never an empty cell.
            assertThat(page.locator("pl-table-row:has([data-cms-row-menu-button])").nth(1).textContent())
                .as("step 4: THE ASSERTION, the older one made by the system, said by its name")
                .contains(HistoryText.principals(List.of(SystemPrincipal.INSTANCE.reference()),
                    TenantConduits.operator()).get(SystemPrincipal.INSTANCE.reference()))
                .doesNotContain("Not known");
            restores.first().click();
            assertThat(page.locator("pl-dropdown-menu-item").allTextContents().toString())
                .as("step 4: its menu, in the board's words")
                .contains("Restore over bg2-app-" + world.tag(), "Restore into a new app");
            page.keyboard().press("Escape");
            shootAll("4a-app-backups");

            // 4b. Restore over the app asks what comes back (FO144 4b, one dialog): Everything, or exactly the folders
            //     the older backup keeps (data and logs; the cache is not kept), no size said, none being recorded per
            //     folder.
            int older = keys.get(keys.size() - 1);
            Path dataFolder = Path.of(InstanceVolumes.hostPathFor(app, "data"));
            Path logsFolder = Path.of(InstanceVolumes.hostPathFor(app, "logs"));
            Files.writeString(dataFolder.resolve("notes.txt"), "three");
            Files.writeString(logsFolder.resolve("app.log"), "since");
            restores.last().click();
            page.locator("pl-dropdown-menu-item:visible:has-text('Restore over')").first().click();
            page.getByText("Every folder this backup keeps").first().waitFor();
            Locator dialog = page.locator("[role=alertdialog], [role=dialog]").last();
            assertThat(dialog.textContent()).as("step 4b: the choice, in the board's words")
                .contains("Restore over bg2-app-" + world.tag(), "Everything", "Every folder this backup keeps",
                    "Only this folder; the others are not touched")
                .doesNotContain("in this backup", "Path", "in_place");
            assertThat(dialog.locator("pl-choice-card").all().stream().map(card -> card.getAttribute("data-value"))
                .toList()).as("step 4b: THE ASSERTION -- Everything, then exactly the folders the backup keeps")
                .containsExactly("", "data", "logs");
            shoot("4b-restore-folder");
            page.keyboard().press("Escape");

            //     A folder the backup does not carry (the cache, never kept), given as the tool's path: its run is
            //     refused at its check, naming the folders the backup keeps, before anything stops: no fresh backup
            //     is taken and the app keeps running.
            String olderCode = Objects.requireNonNull(RecordCodes.codeUnjudged(InstanceBackupModel.MODEL_ID,
                String.valueOf(older)));
            long backupsBefore = Models.get(InstanceBackupModel.class).find()
                .where(InstanceBackupModel.INSTANCE_ID.eq(app)).count();
            List<OperationRun> beforeCache = OperationRuns.recentFor(InstanceBackupOperations.BACKUP,
                String.valueOf(older), 1, TenantConduits.operator());
            long cacheAfter = beforeCache.isEmpty() ? 0 : beforeCache.getFirst().id();
            McpHttpSession.Answer cache = world.admin().call("backup_restore", Map.of("code", olderCode,
                "in_place", true, "path", "cache"));
            assertThat(cache.error()).as("step 4b: the tool starts the restore, " + cache.text()).isFalse();
            long cacheRun = Poll.value("step 4b: the cache's run", Duration.ofSeconds(15), Duration.ofMillis(50),
                () -> {
                    List<OperationRun> runs = OperationRuns.recentFor(InstanceBackupOperations.BACKUP,
                        String.valueOf(older), 1, TenantConduits.operator());
                    return runs.isEmpty() || runs.getFirst().id() <= cacheAfter ? null : runs.getFirst().id();
                });
            OperationRun refused = RunWaits.ended(cacheRun, TenantConduits.operator(), "step 4b",
                Duration.ofMinutes(1));
            Microcopy refusal = Objects.requireNonNull(refused.outcome(), "step 4b: the run says why");
            assertThat(List.of(refused.status(), refusal.key(), TenantConduits.operator().text(refusal)))
                .as("step 4b: THE ASSERTION -- refused in its own words, naming the folders it keeps")
                .isEqualTo(List.of(OperationRunStatus.REFUSED, "backup_restore_folder_unknown",
                    "This backup keeps no folder named cache; it keeps data, logs."));
            assertThat(List.of(Models.get(InstanceBackupModel.class).find()
                    .where(InstanceBackupModel.INSTANCE_ID.eq(app)).count(), (String) Objects.requireNonNull(
                    Models.get(InstanceModel.class).findById(app)).get(InstanceModel.STATUS)))
                .as("step 4b: nothing stopped, no fresh backup").isEqualTo(List.of(backupsBefore,
                    InstanceModel.STATUS_RUNNING));

            //     The data folder alone, chosen in the dialog: it comes back as the older backup held it, the logs as
            //     they stand.
            restores.last().click();
            page.locator("pl-dropdown-menu-item:visible:has-text('Restore over')").first().click();
            List<OperationRun> earlier = OperationRuns.recentFor(InstanceBackupOperations.BACKUP,
                String.valueOf(older), 1, TenantConduits.operator());
            long after = earlier.isEmpty() ? 0 : earlier.getFirst().id();
            page.locator("pl-choice-card[data-value='data']").click();
            page.locator("[data-cms-confirm-ok]:visible").click();
            long run = Poll.value("step 4b: the restore's run", Duration.ofSeconds(15), Duration.ofMillis(50), () -> {
                List<OperationRun> runs = OperationRuns.recentFor(InstanceBackupOperations.BACKUP,
                    String.valueOf(older), 1, TenantConduits.operator());
                return runs.isEmpty() || runs.getFirst().id() <= after ? null : runs.getFirst().id();
            });
            OperationRun restored = RunWaits.ended(run, TenantConduits.operator(), "step 4b", Duration.ofMinutes(3));
            assertThat(restored.status()).as("step 4b: restored").isEqualTo(OperationRunStatus.SUCCEEDED);
            assertThat(List.of(Files.readString(Path.of(InstanceVolumes.hostPathFor(app, "data"))
                    .resolve("notes.txt")), Files.readString(Path.of(InstanceVolumes.hostPathFor(app, "logs"))
                    .resolve("app.log")))).as("step 4b: THE ASSERTION -- data as backed up, the logs untouched")
                .isEqualTo(List.of("one", "since"));
            navigateToApp(tab);
            waitForHydration();

            // 5. The repository stops answering (4c): a read of it at a port nothing answers on fails, and the tab
            //    says since when, with the rows the repository held when it last answered. The storage keeps its
            //    address: only the read is given the other port.
            //    A page opening on the tab reads a storage not read in the last minute again, in the background, at
            //    its stored address, which answers and so ends the silence (BorgBackups.readForPage): every read of
            //    it ends first (a writer's turn waits for each), one read now leaves the next minute's pages nothing
            //    to read, and only then the read at the other port fails.
            Row silent = Objects.requireNonNull(Models.get(BackupTargetModel.class).findById(storageId));
            Map<String, Object> silentSettings = new java.util.LinkedHashMap<>(RawValues.map(
                silent.get(BackupTargetModel.SETTINGS)));
            BorgAddress address = BorgAddress.parse(String.valueOf(BorgStorageKind.textOf(
                silentSettings.get("address"))));
            BorgRuns.writing(address, () -> null);
            BorgBackups.read(silent);
            silentSettings.put("address", new BorgAddress(address.user(), address.host(), 9, address.path())
                .spelled());
            silent.set(BackupTargetModel.SETTINGS, silentSettings);
            assertThat(catchThrowable(() -> BorgBackups.read(silent))).as("step 5: no answer").isNotNull();
            // A nightly schedule backs the app up: the alert says when it tries again, from that schedule's next run.
            BackupLaneFixture.schedule(app, "screens nightly", StepFailurePolicy.ABORT, false);
            navigateToApp(tab);
            waitForHydration();
            assertThat(page.locator("[data-hh-borg-silent]").textContent()).as("step 5: the alert")
                .contains(world.name() + " does not answer", address.host() + " has not answered since",
                    "is not stopped or held for it", "tries now.");
            assertThat(page.locator("[data-hh-borg-silent]").textContent())
                .as("step 5: THE ASSERTION, since when in the tab's own words, then when the schedule tries again")
                .containsPattern("has not answered since (today|yesterday) \\d{2}:\\d{2}\\.")
                .containsPattern("Hohenheim tries again [^.]*\\d{2}:\\d{2}\\. Test on");
            assertThat(page.locator("pl-button:has-text('Back up now')").first().getAttribute("disabled"))
                .as("step 5: Back up now is off while the repository does not answer").isNotNull();
            assertThat(page.locator("[data-cms-row-menu-button]").count())
                .as("step 5: no row offers Restore: a button whose every choice is off is not drawn").isZero();
            assertThat(page.locator("[data-hh-borg-list-footer]").textContent()).as("step 5: the list's line")
                .startsWith("What the repository held when it last answered, ")
                .endsWith("Restoring needs the repository.");
            shootAll("4c-no-answer");

            // 6. In Dutch: the app's Backups tab while the repository is silent (within the minute step 5's read left
            //    no page anything to read), the storage's page, the Storages list and the form's Test in the
            //    reader's words.
            page.setExtraHTTPHeaders(Map.of("Accept-Language", "nl"));
            try {
                navigateToApp(tab);
                waitForHydration();
                assertThat(page.locator("[data-hh-borg-silent]").textContent()).as("step 6: the alert in Dutch")
                    .contains(world.name());
                shoot("4c-no-answer-nl");
                navigateToApp(storagePage);
                waitForHydration();
                shoot("3a-storage-nl");
                navigateToApp("/admin/" + HohenheimSlugs.STORAGES);
                waitForHydration();
                shoot("1-storages-nl");
                page.navigate(editPage);
                waitForHydration();
                page.locator("[data-cms-form-foot-action]").first().click();
                page.waitForSelector("[data-cms-form-foot-checks]", BORG_ANSWER);
                assertThat(page.locator("[data-cms-form-foot-checks-title]").textContent())
                    .as("step 6: the Test's title in Dutch").startsWith("Getest om ");
                shoot("2a-test-nl");
            } finally {
                page.setExtraHTTPHeaders(Map.of());
            }

            // 7. More backups than the tab shows (4a: eight, then "Show the 9 older ones"): the link under the rows
            //    says how many older ones the app's own list holds beside them, in the board's words.
            for (int n = 0; n < 30; n++) {
                Row kept = Models.get(InstanceBackupModel.class).createEmptyRow();
                kept.set(InstanceBackupModel.INSTANCE_ID, app);
                kept.set(InstanceBackupModel.TARGET_ID, storageId);
                kept.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
                kept.set(InstanceBackupModel.STARTED_AT, Now.instant().minus(Duration.ofDays(n + 2)));
                Models.get(InstanceBackupModel.class).save(kept);
            }
            long total = Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(app))
                .count();
            navigateToApp(tab);
            waitForHydration();
            int shown = page.locator("[data-cms-child-list='" + HohenheimSlugs.INSTANCE_BACKUPS + "']").first()
                .locator("pl-table-row[data-row-key]").count();
            assertThat(page.locator("[data-cms-child-all='" + HohenheimSlugs.INSTANCE_BACKUPS + "']").textContent()
                .strip()).as("step 7: THE ASSERTION -- the rest counted, in the tab's own words")
                .isEqualTo("Show the " + (total - shown) + " older ones");
            assertThat(shown).as("step 7: the eight the board draws, not the list's own page").isEqualTo(8);
            assertThat(page.locator("[data-cms-child-list='" + HohenheimSlugs.INSTANCE_BACKUPS + "']").first()
                .locator("pl-table-row[data-row-key]").last().textContent())
                .as("step 7: an older day as digits, year first, keeping its time (FO144 4a)")
                .containsPattern("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}");
            shootAll("4c-no-answer-older");

            // 8. What a Borg storage cannot take (6). Its passphrase shown to nobody again, the recovery archive's pick
            //    lists it off with the archive's own refusal; a virtual machine's "Backups go to" lists it off with
            //    the backup's own refusal. Chosen by a hand-posted form or by the tool, it is refused in the same
            //    words; stored before the rule refused it, it stays shown with its reason and an unchanged save stands.
            eighth(world, storageId);

            // 9. Adding a storage (2a): a card per kind, the Borg repository's with its description, the four in one
            //    row in the kinds' own order (Folder, S3, SFTP, Borg), the Borg repository's chosen; what it
            //    keeps stands in one row under one heading, with one sentence under it naming the numbers entered,
            //    following them as they are typed, one in the singular, a cleared one left out of it and all three
            //    cleared saying everything stays. No storage area and no field for the server's
            //    key: the area is a folder's alone, and the key the Test confirmed rides unseen in the form (its
            //    edit page's Test at step 3b connected with the stored one it carried). Hohenheim's key stands as code
            //    with its Copy; a key of one's own and the passphrase wait folded behind their links, and a refused
            //    Save draws the passphrase typed behind its opened link open again. The keep sentence's Dutch closes
            //    in a whole sentence.
            navigateToApp("/admin/" + HohenheimSlugs.BACKUP_TARGETS + "/new");
            waitForHydration();
            page.locator("pl-choice-group[name='kind'] pl-choice-card[data-value='" + BorgStorageKind.ID + "'] button")
                .first().click();
            page.waitForSelector("[name='settings.address']");
            String kindCards = "pl-choice-group[name='kind'] pl-choice-card";
            assertThat(page.locator(kindCards).evaluateAll("cards => cards.map(card => card.dataset.value)"))
                .as("step 9: a card per kind, by each kind's position").isEqualTo(List.of(
                    LocalFolderStorageKind.ID.toString(), S3StorageKind.ID.toString(), SftpStorageKind.ID.toString(),
                    BorgStorageKind.ID.toString()));
            assertThat(new HashSet<>((List<?>) page.locator(kindCards)
                .evaluateAll("cards => cards.map(card => Math.round(card.getBoundingClientRect().top))")))
                .as("step 9: the four in one row").hasSize(1);
            assertThat(page.locator("pl-choice-group[name='kind'] pl-choice-card[data-value='" + BorgStorageKind.ID
                + "']").textContent()).as("step 9: the kind with its description").contains("Borg repository",
                "For backups of apps and databases. Sends only what changed, encrypted before it leaves.");
            assertThat(page.locator("pl-field-row:has([name='settings.keep_daily'])").first().textContent())
                .as("step 9: daily, weekly and monthly in one row").contains("Daily", "Weekly", "Monthly");
            assertThat(page.locator("[data-zf-row-group]:has([name='settings.keep_daily']) pl-fieldset-legend")
                .first().innerText().strip()).as("step 9: one heading over the row")
                .isEqualTo("Keep, for each app and database");
            Locator keepNote = page.locator("[data-zf-row-group]:has([name='settings.keep_daily']) [data-zf-row-note]");
            assertThat(keepNote.textContent().strip()).as("step 9: the numbers entered, said once under the row")
                .isEqualTo("The newest backup of each of the last 7 days, 4 weeks and 3 months stays. All three"
                    + " empty keeps everything.");
            Locator daily = page.locator("pl-number-input[name='settings.keep_daily'] input");
            daily.fill("1");
            daily.blur();
            page.waitForFunction("() => document.querySelector(\"[data-zf-row-group] [data-zf-row-note]\")"
                + ".textContent.includes('last 1 day,')");
            assertThat(keepNote.textContent().strip()).as("step 9: as typed, one day in the singular")
                .isEqualTo("The newest backup of each of the last 1 day, 4 weeks and 3 months stays. All three"
                    + " empty keeps everything.");
            daily.fill("7");
            daily.blur();
            page.waitForFunction("() => document.querySelector(\"[data-zf-row-group] [data-zf-row-note]\")"
                + ".textContent.includes('last 7 days,')");
            Locator weekly = page.locator("pl-number-input[name='settings.keep_weekly'] input");
            Locator monthly = page.locator("pl-number-input[name='settings.keep_monthly'] input");
            weekly.fill("");
            weekly.blur();
            page.waitForFunction("() => document.querySelector(\"[data-zf-row-group] [data-zf-row-note]\")"
                + ".textContent.includes('7 days and 3 months')");
            assertThat(keepNote.textContent().strip()).as("step 9: a cleared week left out, the other two joined")
                .isEqualTo("The newest backup of each of the last 7 days and 3 months stays. All three empty keeps"
                    + " everything.");
            daily.fill("0");
            daily.blur();
            page.waitForFunction("() => document.querySelector(\"[data-zf-row-group] [data-zf-row-note]\")"
                + ".textContent.includes('last 3 months stays')");
            assertThat(keepNote.textContent().strip()).as("step 9: a typed 0 keeps nothing, as a cleared field")
                .isEqualTo("The newest backup of each of the last 3 months stays. All three empty keeps everything.");
            daily.fill("");
            daily.blur();
            monthly.fill("");
            monthly.blur();
            page.waitForFunction("() => document.querySelector(\"[data-zf-row-group] [data-zf-row-note]\")"
                + ".textContent.includes('All three are empty')");
            assertThat(keepNote.textContent().strip()).as("step 9: all three cleared keep everything")
                .isEqualTo("All three are empty, so every backup stays.");
            daily.fill("7");
            daily.blur();
            weekly.fill("4");
            weekly.blur();
            monthly.fill("3");
            monthly.blur();
            page.waitForFunction("() => document.querySelector(\"[data-zf-row-group] [data-zf-row-note]\")"
                + ".textContent.includes('7 days, 4 weeks and 3 months')");
            assertThat(page.locator("pl-choice-group[name='area']:visible").count())
                .as("step 9: no storage area for a Borg repository").isZero();
            assertThat(page.locator("pl-field[data-path='settings.host_key']").count())
                .as("step 9: no field for the server's key").isZero();
            assertThat(page.locator("input[type='hidden'][data-zf-carried][name='settings.host_key']").count())
                .as("step 9: the form carries it unseen").isEqualTo(1);
            Locator keyPanel = page.locator("pl-field[data-path='settings.own_public_key']");
            assertThat(keyPanel.locator("pl-code").getAttribute("value")).as("step 9: the pending public key as code")
                .isEqualTo(BorgKeys.pendingPublicKey().fileLine());
            assertThat(keyPanel.textContent()).as("step 9: the key's words").contains("Hohenheim's key",
                "Hohenheim made this key for this repository. Add it on the repository's server and give it access"
                    + " to the repository.");
            assertThat(keyPanel.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Copy")).count())
                .as("step 9: the key's Copy").isEqualTo(1);
            Locator ownKey = page.locator(".zf-form-link[data-section='own_key']");
            Locator ownKeyLink = ownKey.locator("pl-collapsible-trigger button");
            assertThat(List.of(ownKey.locator(".zf-link-description").textContent().strip(),
                ownKeyLink.textContent().strip(), ownKeyLink.getAttribute("aria-expanded")))
                .as("step 9: the public half's sentence, then the folded link").containsExactly(
                    "This is the public half. The private half never leaves Hohenheim.", "Use a key of your own",
                    "false");
            Locator ownKeyField = page.locator("pl-field[data-path='settings.private_key']");
            assertThat(ownKeyField.isVisible()).as("step 9: no field for a key of one's own until asked").isFalse();
            assertThat(ownKey.evaluate("e => { const s = e.querySelector('.zf-link-description').getBoundingClientRect();"
                + " const l = e.querySelector('pl-collapsible-trigger button').getBoundingClientRect();"
                + " return l.left > s.left && Math.abs(l.bottom - s.bottom) < 4; }"))
                .as("step 9: the link follows the sentence on its line").isEqualTo(true);
            Locator passphrase = page.locator(".zf-form-link[data-section='passphrase']");
            Locator passphraseLink = passphrase.locator("pl-collapsible-trigger button");
            assertThat(List.of(passphrase.locator("[data-zf-link-heading]").textContent().strip(),
                passphraseLink.textContent().strip(), passphraseLink.getAttribute("aria-expanded")))
                .as("step 9: the passphrase's heading, then its folded link").containsExactly("Passphrase",
                    "The repository already holds backups: enter its passphrase", "false");
            Locator passphraseField = page.locator("pl-field[data-path='settings.passphrase']");
            assertThat(passphraseField.isVisible()).as("step 9: no passphrase field until asked").isFalse();
            assertThat(passphrase.locator("pl-field[data-path='settings.repository_key']").count())
                .as("step 9: the repository key waits behind the passphrase's link").isEqualTo(1);
            assertThat(page.locator("pl-card.zf-form-section:has([name='settings.repository_key'])").count())
                .as("step 9: no Advanced card").isZero();
            assertThat(HohenheimMicrocopy.BACKUP_TARGET.copy().of("borg_keep_help").withArg("keep_daily", 7)
                .withArg("keep_weekly", 4)
                .withArg("keep_monthly", 3).resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 9: the keep sentence in Dutch closes in a whole sentence")
                .endsWith(" Als alle drie leeg zijn, blijft alles.");
            shootAll("2a-add");
            ownKeyLink.click();
            ownKeyField.waitFor();
            assertThat(ownKeyLink.getAttribute("aria-expanded")).as("step 9: its link opens it").isEqualTo("true");
            passphraseLink.click();
            passphraseField.waitFor();
            passphraseField.locator("input:not([type='hidden']):not([type='checkbox'])").first()
                .fill("a passphrase of their own");
            // No address yet: the Save is refused and the page draws the form again from what it posted. The refusal's
            // error, which the page did not hold before the Save, is what says the redraw happened.
            assertThat(page.locator("pl-field-error:visible").count()).as("step 9: no error before the Save").isZero();
            page.locator(".cms-form-actions pl-button[type='submit']").first().click();
            page.waitForSelector("pl-field-error", new Page.WaitForSelectorOptions()
                .setState(WaitForSelectorState.VISIBLE));
            waitForHydration();
            page.waitForSelector(".zf-form-link[data-section='passphrase']");
            assertThat(page.locator(".zf-form-link[data-section='passphrase'] pl-collapsible-trigger button")
                .getAttribute("aria-expanded")).as("step 9: the refused Save draws the passphrase open again")
                .isEqualTo("true");
            assertThat(page.locator("pl-field[data-path='settings.passphrase']").isVisible())
                .as("step 9: its field shown").isTrue();
            page.locator("pl-choice-group[name='kind'] pl-choice-card[data-value='" + LocalFolderStorageKind.ID
                + "'] button").first().click();
            page.waitForSelector("pl-choice-group[name='area']", new Page.WaitForSelectorOptions()
                .setState(WaitForSelectorState.VISIBLE));
            assertThat(page.locator("[name='settings.address']:visible").count())
                .as("step 9: a folder asks its area, the Borg settings gone").isZero();

            // 10. A backup as its run draws it (board FO144 5a, 5b), started by the Backups tab's own Back up now: the
            //    button opens the run's page. Its heading and its snapshot and send steps name the app's 2 kept folders
            //    and the storage; under the heading the line that the app keeps running only where its snapshot never
            //    stopped it; the keep step says before it runs what it will remove, by the keep rule the tab's own
            //    sentence reads; what Borg read so far under the send step and its Stop while Borg sends. Once done:
            //    the heading says what happened, each step's line, how long it took and whether the app stopped, and
            //    the way on to the app's backups. A second run is stopped while Borg sends: it ends STOPPED, never
            //    failed, halted on its send step, and keeps no row. The repository is read again first, at its own
            //    address, which ends step 5's silence.
            Row borgStorage = Objects.requireNonNull(Models.get(BackupTargetModel.class).findById(storageId));
            BorgBackups.read(borgStorage);
            Path bulk = Path.of(InstanceVolumes.hostPathFor(app, "data")).resolve("bulk.bin");
            String appName = "bg2-app-" + world.tag();
            try {
                writeNoise(bulk, 1);
                // THE calculation the tab's "the next backup removes" reads, asked as the run starts.
                List<Row> removing = BorgBackups.removedByNext(borgStorage, app, Now.instant());
                page.setViewportSize(1440, 900);
                long sending = pressBackUpNow(tab);
                page.locator("[data-cms-operation-run-stop]").waitFor();
                assertThat(page.locator("[data-cms-operation-run-heading]").textContent().strip())
                    .as("step 10: 5a's heading").isEqualTo("Backing up " + appName + " to " + world.name());
                assertThat(page.locator("[data-cms-run-step] pl-list-item-title").allTextContents().stream()
                    .map(String::strip).toList()).as("step 10: THE ASSERTION, the steps of THIS backup")
                    .containsExactly("Take a snapshot of its 2 folders", "Send the snapshot to " + world.name(),
                        "Find the backup in the storage", "Remove what the storage no longer keeps");
                assertThat(page.locator("[data-cms-run-step='done'] [data-cms-run-step-detail]").textContent())
                    .as("step 10: when the snapshot was taken").startsWith("Taken at ");
                Locator keepPlan = page.locator("[data-cms-run-step]:nth-child(4) [data-cms-run-step-detail]");
                if (removing.isEmpty()) {
                    assertThat(keepPlan.count()).as("step 10: the keep step removes nothing, so says nothing").isZero();
                } else {
                    assertThat(keepPlan.textContent().strip()).as("step 10: what the keep step will remove")
                        .startsWith("Will remove " + removing.size() + " backup").contains(" of " + appName + ": ");
                }
                // The first line Borg reports may follow the Stop: waited for, never read before it lands.
                page.locator("[data-cms-run-step='working'] [data-cms-run-step-detail]").filter(
                    new Locator.FilterOptions().setHasText(Pattern.compile("^\\s*Read .+ so far\\s*$"))).waitFor();
                assertThat(page.locator("[data-cms-operation-run-stop]").textContent().strip())
                    .as("step 10: the Stop, in the board's words").isEqualTo("Stop the backup");
                Microcopy lead = Objects.requireNonNull(OperationRuns.of(sending, TenantConduits.operator())).lead();
                if (lead != null) {
                    assertThat(page.locator("[data-cms-operation-run-lead]").textContent().strip())
                        .as("step 10: the app keeps running, as its snapshot established").isEqualTo(appName
                            + " keeps running. You can leave this page: the backup goes on.");
                } else {
                    assertThat(page.locator("[data-cms-operation-run-lead]").count())
                        .as("step 10: an app stopped for its snapshot is never said to keep running").isZero();
                }
                shootAll("5a-backup-running");
                OperationRun sent = RunWaits.ended(sending, TenantConduits.operator(), "step 10",
                    Duration.ofMinutes(3));
                assertThat(sent.status()).as("step 10: backed up (%s)", sent.outcome())
                    .isEqualTo(OperationRunStatus.SUCCEEDED);
                page.locator("[data-cms-operation-run-page] [data-cms-operation-run='succeeded']").waitFor();
                assertThat(page.locator("[data-cms-operation-run-heading]").textContent().strip())
                    .as("step 10: 5b's heading says what happened").isEqualTo(appName + " is backed up to "
                        + world.name());
                List<String> lines = page.locator("[data-cms-run-step] [data-cms-run-step-detail]").allTextContents()
                    .stream().map(String::strip).toList();
                assertThat(lines.get(1)).as("step 10: 5b, what Borg read and added")
                    .startsWith("Read ").endsWith("that the repository did not hold yet");
                assertThat(lines.get(2)).as("step 10: 5b, found").isEqualTo("It is there, complete");
                String told = page.locator("[data-cms-operation-run-outcome]").textContent().strip();
                Map<String, Object> made = RawValues.map(Objects.requireNonNull(Models.get(InstanceBackupModel.class)
                    .find().where(InstanceBackupModel.INSTANCE_ID.eq(app)).orderBy(InstanceBackupModel.ID,
                        SortOrder.DESC).first()).get(InstanceBackupModel.SUMMARY));
                assertThat(told).as("step 10: 5b, how long it took").startsWith("It took ");
                Object held = made.get(InstanceBackupModel.SUMMARY_SNAPSHOT);
                assertThat(told).as("step 10: 5b, whether the app stopped, as its backup's record says (%s)", held)
                    .contains("stopped".equals(held) ? appName + " stood stopped for "
                        : "not_running".equals(held) ? appName + " was not running."
                        : appName + " never stopped.");
                assertThat(page.locator("[data-cms-operation-run-onward]").textContent().strip())
                    .as("step 10: 5b, on to the app's backups").isEqualTo("Open " + appName + "'s backups");
                assertThat(page.locator("[data-cms-operation-run-onward]").getAttribute("href"))
                    .as("step 10: 5b, its Backups tab").isEqualTo(tab);
                assertThat(page.locator("[data-cms-operation-run-stop]").count()).as("step 10: no Stop once done")
                    .isZero();
                shootAll("5b-backup-done");

                writeNoise(bulk, 2);
                long rowsBefore = Models.get(InstanceBackupModel.class).find()
                    .where(InstanceBackupModel.INSTANCE_ID.eq(app)).count();
                long stopping = pressBackUpNow(tab);
                page.locator("[data-cms-operation-run-stop]").click();
                OperationRun stopped = RunWaits.ended(stopping, TenantConduits.operator(), "step 10",
                    Duration.ofMinutes(1));
                assertThat(List.of(stopped.status(), Objects.requireNonNull(stopped.outcome()).key(),
                        stopped.stepState(1), stopped.stepState(2), stopped.stepState(3)))
                    .as("step 10: THE ASSERTION, stopped while Borg sent, in its words, never failed")
                    .isEqualTo(List.of(OperationRunStatus.STOPPED, "borg_backup_stopped",
                        OperationRun.StepState.HALTED, OperationRun.StepState.UNREACHED,
                        OperationRun.StepState.UNREACHED));
                assertThat(Models.get(InstanceBackupModel.class).find().where(InstanceBackupModel.INSTANCE_ID.eq(app))
                    .count()).as("step 10: no row of it, so none failed").isEqualTo(rowsBefore);
                page.locator("[data-cms-operation-run-page] [data-cms-operation-run='stopped']").waitFor();
                assertThat(page.locator("[data-cms-run-step]").all().stream()
                    .map(step -> step.getAttribute("data-cms-run-step")).toList())
                    .as("step 10: drawn halted on the send step, never a red cross on a step it never reached")
                    .containsExactly("done", "halted", "unreached", "unreached");
                shootAll("5a-backup-stopped");
            } finally {
                Files.deleteIfExists(bulk);
            }

            // 11. A Save its repository answers otherwise than the Test did (2b, third): the Test finds no repository
            //     yet in a folder that holds other files, and the Save, confirming the server's key, is refused by
            //     Borg; the form's foot then lists the Save's own checks under when it tested again, the one that
            //     stopped it last, and nothing was saved or written.
            BorgServer repositories = BorgRepositoryJourneyTest.server();
            String occupied = BorgServer.ALLOWED + "/screens-occupied-" + System.nanoTime();
            repositories.exec("sh", "-c", "mkdir -p " + occupied + " && echo kept > " + occupied + "/notes.txt");
            String before = repositories.snapshot("/repos");
            repositories.authorize(BorgKeys.pendingPublicKey().fileLine());
            String occupiedName = "Occupied " + System.nanoTime();
            navigateToApp("/admin/" + HohenheimSlugs.BACKUP_TARGETS + "/new");
            waitForHydration();
            page.locator("pl-choice-group[name='kind'] pl-choice-card[data-value='" + BorgStorageKind.ID + "'] button")
                .first().click();
            page.waitForSelector("[name='settings.address']");
            page.locator("[name='name'] input:not([type='hidden']), input[name='name']:not([type='hidden'])").first()
                .fill(occupiedName);
            page.locator("[name='settings.address'] input:not([type='hidden']),"
                + " input[name='settings.address']:not([type='hidden'])").first()
                .fill(repositories.address("root", occupied));
            page.locator("pl-field[data-path='private_addresses_allowed'] pl-switch").first().click();
            page.locator("[data-cms-form-foot-action]").first().click();
            page.waitForSelector("[data-zf-proposal-accept]", BORG_ANSWER);
            page.locator("[data-zf-proposal-accept]").first().click();
            page.waitForSelector("[data-cms-form-foot-result][data-refused] [data-cms-form-foot-checks]", BORG_ANSWER);
            assertThat(page.locator("[data-cms-form-foot-checks-title]").textContent()).as("step 11: tested again")
                .startsWith("Tested again by Save at ").endsWith(". Nothing was written.");
            List<String> savedChecks = page.locator("[data-cms-form-foot-check] pl-list-item-title").allTextContents()
                .stream().map(String::strip).toList();
            BorgAddress occupiedAt = BorgAddress.parse(repositories.address("root", occupied));
            assertThat(savedChecks).as("step 11: the Save's checks, the one that stopped it last").containsExactly(
                "Reached " + occupiedAt.host() + " on port " + occupiedAt.port(),
                "The server showed the key you confirmed", "Signed in with Hohenheim's key", "Borg 1 answered",
                occupied + " is not a Borg repository");
            assertThat(page.locator("[data-cms-form-foot-check][data-held]").count()).as("step 11: four held")
                .isEqualTo(4);
            assertThat(page.locator("[data-cms-form-errors]").count())
                .as("step 11: said once, at the foot").isZero();
            assertThat(Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(occupiedName))
                .count()).as("step 11: nothing saved").isZero();
            assertThat(repositories.snapshot("/repos")).as("step 11: nothing written there").isEqualTo(before);
            shootAll("2b-saved-again");
            System.out.println("BG4 COST theBorgScreensReadAsTheBoardDrawsThem: " + millisSince(began) + " ms");
        } finally {
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    /**
     * Step 8 (board FO144 screen 6): the recovery archive's pick, and an app's backup pick judged by the same facts the
     * backup is (a virtual machine on btrfs a choice like any other, a guest on another pool off with its reason).
     */
    private void eighth(BorgRepositoryJourneyTest.@NonNull Attached world, int storageId) throws Exception {
        Row borgRow = Objects.requireNonNull(Models.get(BackupTargetModel.class).findById(storageId));
        Map<String, Object> kept = new LinkedHashMap<>(RawValues.map(borgRow.get(BackupTargetModel.REPOSITORY)));
        kept.remove(BorgRepository.SHOWN_AT);
        borgRow.set(BackupTargetModel.REPOSITORY, kept);
        Models.get(BackupTargetModel.class).save(borgRow);
        String recoveryBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET);
        String recoveryWords = "Not for the recovery archive yet";
        // AIDEV-NOTE: the board's "a virtual machine is backed up as one disk image" refusal is gone: machines go to
        // a repository since BG8 wave 3; a guest on a pool whose snapshots are no folder is what stays off.
        String poolWords = "keeps its guests where Hohenheim cannot hold a copy of one instant";
        FakeNativeDaemons.register();
        // What an earlier run left (killed, or failed before this cleanup was whole) goes first: its virtual machine,
        // live or trashed, and its server.
        clearMachines("%");
        Row vm = Models.get(InstanceModel.class).createEmptyRow();
        try {
            int vmHost = HostFixtures.admittedIncusHost("bg6-host-" + world.tag());
            vm.set(InstanceModel.NAME, "win-build-" + world.tag());
            vm.set(InstanceModel.KIND, FakeNativeDaemons.nativeKind().toString());
            vm.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/image")));
            vm.set(InstanceModel.HOST_ID, vmHost);
            Models.get(InstanceModel.class).save(vm);
            int vmId = vm.get(InstanceModel.ID);
            // Its daemon knows it as a virtual machine on btrfs, the pool the repository takes guests from.
            FakeNativeDaemons.FakeWorkload machine = new FakeNativeDaemons.FakeWorkload();
            machine.machine = true;
            FakeNativeDaemons.daemonOf(vmHost).put(FakeNativeDaemons.handleOf(vmId), machine);
            // 8a. The recovery archive's pick: the Borg storage listed, off, its kind its line and the archive's
            //     refusal under it (the settings pick names the storage by name: its line is the source's all the same).
            String settings = "/admin/settings?section=setting-backups-database";
            navigateToApp(settings);
            waitForHydration();
            Locator recovery = page.locator("pl-select[name$='control_plane_backup_target']").first();
            String recoveryName = Objects.requireNonNull(recovery.getAttribute("name"));
            recovery.locator(".pl-select-field").click();
            Locator recoveryBorg = page.locator("[role='listbox'] div[role='option']:visible")
                .filter(new Locator.FilterOptions().setHasText(world.name())).first();
            recoveryBorg.waitFor();
            assertThat(recoveryBorg.getAttribute("aria-disabled")).as("step 8a: off").isEqualTo("true");
            assertThat(recoveryBorg.textContent()).as("step 8a: its reason").contains(recoveryWords);
            assertThat(recoveryBorg.locator(".pl-select-subtitle:not(.pl-select-item-reason)").textContent())
                .as("step 8a: its kind, the line under its name").isEqualTo("Borg repository");
            assertThat(recoveryBorg.locator(".pl-select-item-reason").textContent())
                .as("step 8a: the refusal its own line under the kind").contains(recoveryWords);
            shootOpen("6-recovery-pick", recovery.locator(".pl-select-field"));
            // 8a'. The dumps' pick offers the same storage, a choice like any other, its kind its line.
            Locator dumps = page.locator("pl-select[name='"
                + recoveryName.replace("control_plane_backup_target", "backup_target") + "']").first();
            dumps.locator(".pl-select-field").click();
            Locator dumpsBorg = page.locator("[role='listbox'] div[role='option']:visible")
                .filter(new Locator.FilterOptions().setHasText(world.name())).first();
            dumpsBorg.waitFor();
            assertThat(dumpsBorg.getAttribute("aria-disabled")).as("step 8a': a choice").isNotEqualTo("true");
            assertThat(dumpsBorg.textContent()).as("step 8a': its kind under its name").contains("Borg repository");
            shootOpen("6-dumps-pick", dumps.locator(".pl-select-field"));

            // 8b. Posted by hand or by the tool, it is refused and nothing is written. The page answers its refused
            //     rerender (422) with the archive's refusal drawn as the field's error, though the post carried no
            //     baseline (the card it names loads on demand); the tool says it in the rule's words.
            HttpResponse<String> posted = adminPostForm("/admin/settings", recoveryName + "="
                + URLEncoder.encode(world.name(), StandardCharsets.UTF_8));
            assertThat(posted.statusCode()).as("step 8b: the hand-posted form is refused").isEqualTo(422);
            assertThat(Pattern.compile(FIELD_ERROR + Pattern.quote(recoveryWords), Pattern.DOTALL).matcher(
                rendered(posted.body())).find()).as("step 8b: the refusal is drawn as the field's error").isTrue();
            McpHttpSession.Answer byTool = world.admin().call("settings_backups_set", Map.of(
                "control_plane_backup_target", McpCalls.code(BackupTargetModel.MODEL_ID, storageId,
                    TenantConduits.operator())));
            assertThat(byTool.error()).as("step 8b: the tool refused: " + byTool.text()).isTrue();
            assertThat(byTool.text()).as("step 8b: in the same words").contains(recoveryWords);
            assertThat((Object) Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET)).as("step 8b: nothing written")
                .isEqualTo(recoveryBefore);

            // 8c. Stored before the rule refused it, it stays shown with its reason; a save leaving it stands.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, world.name());
            navigateToApp(settings);
            waitForHydration();
            assertThat(page.locator("pl-select[name='" + recoveryName + "']").textContent())
                .as("step 8c: the stored storage, with its reason").contains(world.name(), recoveryWords);
            shootAt("6-recovery-stored-light", page.locator("pl-select[name='" + recoveryName + "']"));
            HttpResponse<String> unchanged = adminPostForm("/admin/settings", recoveryName + "="
                + URLEncoder.encode(world.name(), StandardCharsets.UTF_8));
            assertThat(unchanged.statusCode()).as("step 8c: an unchanged save is not refused").isIn(302, 303);
            assertThat((Object) Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET)).as("step 8c: and it stays")
                .isEqualTo(world.name());

            // 8d. A virtual machine on btrfs: its "Backups go to" offers the Borg storage as a choice, its kind its line,
            //     no refusal under it (the facts the backup itself judges: InstanceBackups.borgJudge).
            String form = CmsRoutes.detail(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, vmId).toUrl();
            navigateToApp(form);
            waitForHydration();
            page.locator("pl-select[name='backup_target_id'] .pl-select-field").click();
            Locator vmChoice = page.locator("[role='listbox'] div[role='option']:visible")
                .filter(new Locator.FilterOptions().setHasText(world.name())).first();
            vmChoice.waitFor();
            assertThat(vmChoice.getAttribute("aria-disabled")).as("step 8d: a choice").isNotEqualTo("true");
            assertThat(vmChoice.textContent()).as("step 8d: its kind, no refusal").contains("Borg repository")
                .doesNotContain(poolWords);
            assertThat(page.locator("text='Backups go to'").count()).as("step 8d: the pick's label, the board's")
                .isPositive();
            shootOpen("6-app-pick-machine", page.locator("pl-select[name='backup_target_id'] .pl-select-field"));
            page.keyboard().press("Escape");

            // 8d'. The same machine on a zfs pool: the Borg storage off, the pool's refusal under it, whole.
            machine.poolDriver = "zfs";
            navigateToApp(form);
            waitForHydration();
            page.locator("pl-select[name='backup_target_id'] .pl-select-field").click();
            Locator vmBorg = page.locator("[role='listbox'] div[role='option']:visible")
                .filter(new Locator.FilterOptions().setHasText(world.name())).first();
            vmBorg.waitFor();
            assertThat(vmBorg.getAttribute("aria-disabled")).as("step 8d': off").isEqualTo("true");
            assertThat(vmBorg.textContent()).as("step 8d': its reason").contains("win-build-" + world.tag()
                + " lies in the storage pool default, whose driver zfs " + poolWords
                + ": a Borg repository takes guests on btrfs pools only.");
            assertThat(vmBorg.textContent()).as("step 8d': its kind").contains("Borg repository");
            assertThat(vmBorg.locator(".pl-select-item-reason").evaluate("e => getComputedStyle(e).webkitLineClamp"))
                .as("step 8d': the reason whole, never cut, on a phone too").isEqualTo("none");
            shootOpen("6-app-pick", page.locator("pl-select[name='backup_target_id'] .pl-select-field"));

            // 8e. Posted by hand it is refused in those words; the app keeps no storage.
            String submit = CmsRoutes.updateSubmit(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES, vmId).toUrl();
            HttpResponse<String> chosen = adminPostEdit(form, submit, "backup_target_id=" + storageId);
            assertThat(Pattern.compile(FIELD_ERROR + Pattern.quote(poolWords), Pattern.DOTALL).matcher(
                rendered(chosen.body())).find()).as("step 8e: the hand-posted form, refused in the rule's words as the "
                + "field's error").isTrue();
            assertThat((Object) Objects.requireNonNull(Models.get(InstanceModel.class).findById(vmId))
                .get(InstanceModel.BACKUP_TARGET_ID)).as("step 8e: nothing written").isNull();

            // 8f. Stored before, it stays shown with its reason under the picker; a save leaving it stands.
            Row stored = Objects.requireNonNull(Models.get(InstanceModel.class).findById(vmId));
            stored.set(InstanceModel.BACKUP_TARGET_ID, storageId);
            Models.get(InstanceModel.class).save(stored);
            navigateToApp(form);
            waitForHydration();
            assertThat(page.locator(".zf-chosen-refused").textContent()).as("step 8f: its reason under the picker")
                .contains(poolWords);
            shootAt("6-app-stored-light", page.locator(".zf-chosen-refused"));
            HttpResponse<String> leaving = adminPostEdit(form, submit, "backup_target_id=" + storageId);
            assertThat(leaving.statusCode()).as("step 8f: an unchanged save is not refused").isIn(302, 303);
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET, recoveryBefore);
            clearMachines(world.tag());
        }
    }

    /** Removes step 8's virtual machine apps, trashed ones too (they keep their server), and then their servers. */
    private static void clearMachines(@NonNull String tag) {
        try {
            HardDeletes.where(Models.get(InstanceModel.class), InstanceModel.NAME.like("win-build-" + tag));
        } catch (RuntimeException left) {
            System.out.println("BG6 CLEANUP: " + left.getMessage());
        }
        try {
            Models.get(HostModel.class).find().where(HostModel.NAME.like("bg6-host-" + tag)).delete();
        } catch (RuntimeException left) {
            System.out.println("BG6 CLEANUP: " + left.getMessage());
        }
    }

    /** A moment of today or yesterday by name with its time, as FO144 draws a recent one ("today 04:12"). */
    private static final String RECENT = "(Today|Yesterday) \\d{2}:\\d{2}";

    /** Relative to the gradle test worker's working directory, the project root. */
    private static final Path SHOTS = Path.of("build", "borg-screenshots");

    /**
     * The wait for a foot answer that runs Borg against the repository's server.
     * AIDEV-NOTE: each Borg run starts its own helper; a Save's probe and its init took 15 s on a loaded host
     * (run 227), past Playwright's 15 s default, and the answer drew a second after the wait gave up.
     */
    private static final Page.WaitForSelectorOptions BORG_ANSWER = new Page.WaitForSelectorOptions()
        .setTimeout(45_000);

    /** A field error's opening and whatever it draws before the words that follow, within that one error. */
    private static final String FIELD_ERROR = "<pl-field-error[^>]*>(?:(?!</pl-field-error>).)*?";

    private void shoot(@NonNull String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve(name + ".png")).setFullPage(true));
    }

    /** The screen as it stands, light and dark at desktop width, then light at a phone's. */
    private void shootAll(@NonNull String name) {
        shoot(name + "-light");
        page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.DARK));
        shoot(name + "-dark");
        page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.LIGHT));
        page.setViewportSize(390, 844);
        shoot(name + "-phone");
        page.setViewportSize(1440, 900);
    }

    /** The viewport with {@code at} scrolled into it: a screen whose subject a full page would shrink away. */
    private void shootAt(@NonNull String name, @NonNull Locator at) {
        at.first().scrollIntoViewIfNeeded();
        page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve(name + ".png")));
    }

    /**
     * A pick drawn open, light and dark at desktop width, then light at a phone's, each the viewport at the pick: a
     * resize closes its list, so it is opened again after each; closed at the end.
     */
    private void shootOpen(@NonNull String name, @NonNull Locator field) {
        shootOpenAs(name + "-light", field);
        page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.DARK));
        shootOpenAs(name + "-dark", field);
        page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.LIGHT));
        page.setViewportSize(390, 844);
        shootOpenAs(name + "-phone", field);
        page.keyboard().press("Escape");
        page.setViewportSize(1440, 900);
    }

    private void shootOpenAs(@NonNull String name, @NonNull Locator field) {
        Locator options = page.locator("[role='listbox'] div[role='option']:visible");
        if (options.count() == 0) {
            field.scrollIntoViewIfNeeded();
            field.click();
        }
        options.first().waitFor();
        // The list's open transition ends first: a shot taken during it catches the list half faded. A looping
        // animation (a spinner) never ends and is no transition.
        page.waitForFunction("() => document.getAnimations().every(a => a.playState !== 'running'"
            + " || (a.effect && a.effect.getTiming().iterations === Infinity))");
        page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve(name + ".png")));
    }

    /**
     * Presses the Backups tab's Back up now as a person does (board FO144 4a): the button opens the run's own page.
     *
     * @return the run it started, read from the page it opened
     */
    private long pressBackUpNow(@NonNull String tab) {
        navigateToApp(tab);
        waitForHydration();
        page.locator("pl-button:has-text('Back up now')").first().click();
        page.waitForURL(Pattern.compile(".*/run/\\d+$"));
        waitForHydration();
        String url = page.url();
        return Long.parseLong(url.substring(url.lastIndexOf('/') + 1));
    }

    /** Writes 1 GiB that no compression shrinks, so Borg sends for seconds: long enough to draw and stop. */
    private static void writeNoise(@NonNull Path file, long seed) throws IOException {
        Random random = new Random(seed);
        byte[] chunk = new byte[1 << 20];
        try (OutputStream out = Files.newOutputStream(file)) {
            for (int mib = 0; mib < 1024; mib++) {
                random.nextBytes(chunk);
                out.write(chunk);
            }
        }
    }
}
