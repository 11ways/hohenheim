package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.backup.borg.BorgAddress;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgChecks;
import be.elevenways.hohenheim.server.backup.borg.BorgRepository;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.history.HistoryText;
import be.elevenways.zenit.common.security.SystemPrincipal;
import be.elevenways.zenit.server.task.record.RecordScheduleTestSupport;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.ColorScheme;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.test.backup.BorgLiveMachine.millisSince;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The Borg screens of board FO144 in a browser (BG4), over the real repository server of BorgRepositoryJourneyTest:
 * a storage's page, its key shown, the Storages list, an app's Backups tab and the same tab while the repository does
 * not answer, each written to build/borg-screenshots beside the board.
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
     * tab (4a) and the same tab while the repository does not answer (4c). Each screen is written to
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
                .as("step 1: what it is and who added it, beside the title").startsWith("Borg repository, added by ");
            assertThat(page.locator(".cms-record-head-actions").first().textContent())
                .as("step 1: the heading's verbs").contains("Test", "Edit");
            assertThat(borg.locator("[data-hh-borg-repository]").textContent()).as("step 1: the repository")
                .contains(world.path(), "Server's key", "Hohenheim's key",
                    "May add and remove backups", "Yes, before anything leaves the server", "1.4.5 on", "Checked",
                    ", nothing wrong", "Every backup is read back in full on the 1st of each month; last on ");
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
            assertThat(page.locator("[data-hh-borg-shown-to]").textContent()).as("step 2: to whom, and when, by its day"
                    + " and time, which stays true past midnight").doesNotContain("today")
                .matches("Shown to .+ on .*\\d{1,2} .*\\d{2}:\\d{2}, and recorded in Activity\\..*");
            shoot("3b-key-shown");
            navigateToApp(storagePage);
            waitForHydration();
            assertThat(page.locator("[data-hh-borg-never-shown]").count()).as("step 2: shown now").isZero();
            assertThat(page.locator("[data-hh-borg-last-shown]").textContent()).as("step 2: last shown")
                .contains("Every showing is recorded in Activity.", "Last shown");
            assertThat(page.content().replace(world.path(), "")).as("step 2: hidden again")
                .doesNotContain(world.passphrase());
            shootAll("3a-storage");

            // 3. The Storages list (1): the kind under the name, the address with what it keeps under it, its last
            //    backup and what it holds.
            navigateToApp("/admin/" + HohenheimSlugs.STORAGES);
            waitForHydration();
            String row = page.locator("pl-table-row").filter(new Locator.FilterOptions().setHasText(world.name()))
                .textContent();
            assertThat(row).as("step 3: the row").contains("Borg repository", world.path(), "Keeps 7 daily",
                "Holds ");
            assertThat(page.locator("pl-table-head").allTextContents().toString()).as("step 3: the heads")
                .contains("Where", "Used by", "Last backup", "Room").doesNotContain("Room left");
            assertThat(page.content()).as("step 3: the lead").contains("Where addresses keep their files");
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
            page.waitForSelector("[data-cms-form-foot-checks]");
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
            Locator restores = page.locator("[data-cms-row-menu-button] pl-button");
            assertThat(restores.allTextContents()).as("step 4: each backup's Restore, a button of its own")
                .hasSize(2).allMatch(words -> words.strip().equals("Restore"));
            List<Integer> keys = page.locator("pl-table-row:has([data-cms-row-menu-button])").all().stream()
                .map(listed -> Integer.valueOf(Objects.requireNonNull(listed.getAttribute("data-row-key")))).toList();
            assertThat(keys).as("step 4: the newest on top").isSortedAccordingTo((a, b) -> b - a);
            assertThat(page.locator("pl-table-row:has([data-cms-row-menu-button])").first().textContent())
                .as("step 4: the newest, a schedule's, made by Schedule").contains("Schedule");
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

            // 4b. Restore over the app opens its confirmation worded for the app the backup names, its button too.
            restores.first().click();
            page.locator("pl-dropdown-menu-item:has-text('Restore over')").first().click();
            Locator dialog = page.locator("[role=alertdialog], [role=dialog]").last();
            dialog.getByText("A fresh backup of the app is taken first").waitFor();
            assertThat(dialog.textContent()).as("step 4b: the confirmation, worded for the app")
                .contains("Restore over bg2-app-" + world.tag()).doesNotContain("Restore over the app");
            shoot("4b-restore-over");
            page.keyboard().press("Escape");

            // 5. The repository stops answering (4c): a read of it at a port nothing answers on fails, and the tab
            //    says since when, with the rows the repository held when it last answered. The storage keeps its
            //    address: only the read is given the other port.
            Row silent = Objects.requireNonNull(Models.get(BackupTargetModel.class).findById(storageId));
            Map<String, Object> silentSettings = new java.util.LinkedHashMap<>(RawValues.map(
                silent.get(BackupTargetModel.SETTINGS)));
            BorgAddress address = BorgAddress.parse(String.valueOf(BorgStorageKind.textOf(
                silentSettings.get("address"))));
            silentSettings.put("address", new BorgAddress(address.user(), address.host(), 9, address.path())
                .spelled());
            silent.set(BackupTargetModel.SETTINGS, silentSettings);
            assertThat(catchThrowable(() -> BorgBackups.read(silent))).as("step 5: no answer").isNotNull();
            navigateToApp(tab);
            waitForHydration();
            assertThat(page.locator("[data-hh-borg-silent]").textContent()).as("step 5: the alert")
                .contains(world.name() + " does not answer", address.host() + " has not answered since",
                    "is not stopped or held for it", "tries now.");
            assertThat(page.locator("pl-button:has-text('Back up now')").first().getAttribute("disabled"))
                .as("step 5: Back up now is off while the repository does not answer").isNotNull();
            assertThat(page.locator("[data-cms-row-menu-button]").count())
                .as("step 5: no row offers Restore: a button whose every choice is off is not drawn").isZero();
            assertThat(page.locator("[data-hh-borg-list-footer]").textContent()).as("step 5: the list's line")
                .startsWith("What the repository held when it last answered, ")
                .endsWith("Restoring needs the repository.");
            shootAll("4c-no-answer");

            // 6. In Dutch: the storage's page, the Storages list, the form's Test and the app's Backups tab in the
            //    reader's words.
            page.setExtraHTTPHeaders(Map.of("Accept-Language", "nl"));
            try {
                navigateToApp(storagePage);
                waitForHydration();
                shoot("3a-storage-nl");
                navigateToApp("/admin/" + HohenheimSlugs.STORAGES);
                waitForHydration();
                shoot("1-storages-nl");
                page.navigate(editPage);
                waitForHydration();
                page.locator("[data-cms-form-foot-action]").first().click();
                page.waitForSelector("[data-cms-form-foot-checks]");
                assertThat(page.locator("[data-cms-form-foot-checks-title]").textContent())
                    .as("step 6: the Test's title in Dutch").startsWith("Getest om ");
                shoot("2a-test-nl");
                navigateToApp(tab);
                waitForHydration();
                assertThat(page.locator("[data-hh-borg-silent]").textContent()).as("step 6: the alert in Dutch")
                    .contains(world.name());
                shoot("4c-no-answer-nl");
            } finally {
                page.setExtraHTTPHeaders(Map.of());
            }
            System.out.println("BG4 COST theBorgScreensReadAsTheBoardDrawsThem: " + millisSince(began) + " ms");
        } finally {
            BorgRepositoryJourneyTest.detach(world);
        }
    }

    /** Relative to the gradle test worker's working directory, the project root. */
    private static final Path SHOTS = Path.of("build", "borg-screenshots");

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
}
