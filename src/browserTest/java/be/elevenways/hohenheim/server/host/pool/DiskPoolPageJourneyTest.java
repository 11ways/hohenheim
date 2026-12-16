package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.cms.MakePoolPage;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.RunWaits;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.protoblast.testsupport.time.Poll;
import com.microsoft.playwright.Page;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
/**
 * A pool of drives as they are, made and seen in the panel (board FO184 screens 1 to 5 and 10) as whoever manages its
 * server does it, over DiskPoolJourneyTest's fake machine: the choice of kind; Read the drives as a run, then the
 * preview of the drives as read, ticked or refused in words, with the folders found and what each holds; a change of
 * the ticks; the making confirmed against that reading, refused while a drive changed since; the pool's own page open,
 * closed by a drive lost in use, "Open without it" refusing the wrong word and taking the drive's label, the drive
 * back, its drives checked clean and then a damaged file found with "Check this drive again", a drive away at the
 * server's start, someone without rights refused alike by the tool and the page, and a pool of a kind this build does
 * not know. A pool outlives no server: disk_pools.server_id is a foreign key, so no step reads a pool whose server row
 * is gone.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DiskPoolPageJourneyTest extends HohenheimTestBase {

    private static final Path SHOTS = Path.of("build", "disk-pool-page");

    @Test
    void anOperatorSeesThePoolOpenClosedOpenedWithoutItsDriveAndTheDriveBack() throws Exception {
        FakeHostVolumes.install();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        Row server = DiskPoolJourneyTest.server();
        int serverId = server.get(HostModel.ID);
        DiskPoolJourneyTest.JoinMachine machine = new DiskPoolJourneyTest.JoinMachine();
        HostShell.SHELLS.install(row -> row != null && Objects.equals(row.get(HostModel.ID), serverId) ? machine
            : real.of(row));
        FakeHostVolumes.SHARED_GROUPS.put(DiskPoolJourneyTest.SERVER, new LinkedHashMap<>(Map.of(
            "/srv/pool/tardis/shared/tardis", 8002)));
        try (FakeApps apps = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class)
                .getResolvedDatasource())) {
            // 1. Board 1: "Make a pool" over the server's drives opens the choice of kind, each kind with what it
            //    protects against and what it does with its drives, its type's own facts, Protected first (the
            //    registry's order by what survives); Protected has no screens yet, so it is listed and not chosen. A
            //    step of making a pool draws no tab strip.
            machine.conflicts = 1;
            DiskPools pools = new DiskPools(DiskPoolJourneyTest.SMALL);
            String serverPage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, serverId,
                RecordOverview.SLUG).toUrl();
            String makePage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, serverId,
                MakePoolPage.SLUG + "-joined").toUrl();
            page.setViewportSize(1500, 1000);
            navigateToApp(serverPage);
            waitForHydration();
            page.locator("[data-hh-make-pool]").click();
            page.waitForURL("**/" + MakePoolPage.SLUG);
            waitForHydration();
            assertContainsText("[data-hh-make-pool-page]", "Choose what kind of pool it is.", "step 1: the lead");
            assertThat(page.locator("[data-hh-pool-kind='joined']").textContent()).as("step 1: drives as they are")
                .contains("Drives as they are").contains("Protects against nothing: a lost drive loses the files on it.")
                .contains("Takes drives with the files they hold. Nothing is erased, nothing is copied.");
            assertThat(page.locator("[data-hh-pool-kind='raid6']").textContent()).as("step 1: protected")
                .contains("Protected").contains("Any two drives may fail without losing a file.")
                .contains("Made from four drives or more, which are erased.")
                .contains("Its own screens are not built yet: the assistant makes it.");
            assertThat(page.locator("[data-hh-pool-kind='raid6']").getAttribute("disabled"))
                .as("step 1: protected is not chosen here").isNotNull();
            assertThat(page.locator("[data-hh-pool-kind]").first().getAttribute("data-hh-pool-kind"))
                .as("step 1: Protected first, as the board").isEqualTo("raid6");
            assertCount("[data-cms-record-tabs], .cms-record-toolbar", 0,
                "step 1: a step page draws no tab strip and none of the server's actions");
            assertThat(page.locator("[data-cms-trail]").textContent()).as("step 1: the trail names the step")
                .contains("Make a pool");
            assertThat(page.locator("[data-cms-record-lead]").textContent().trim())
                .as("step 1: the lead under the title, as the board's").isEqualTo("Choose what kind of pool it is.");
            assertThat(page.locator("[data-cms-record-head] h1").evaluate("h => getComputedStyle(h).fontSize"))
                .as("step 1: the board's title size").isEqualTo("24px");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("1-type.png")).setFullPage(true));

            // 1b. Board 2 before a reading: what reading takes, nothing else, no tab strip; Read the drives asks first,
            //     then runs, and its finished run's onward link opens this page with the drives as read.
            page.locator("[data-hh-pool-kind-continue]").click();
            page.waitForURL("**" + makePage);
            waitForHydration();
            assertThat(page.locator("[data-hh-pool-reading-line]").textContent()).as("step 1b: not read yet")
                .isEqualTo("The drives are not read yet. Reading every file on them takes many minutes on large"
                    + " drives; nothing is touched.");
            assertCount("[data-hh-pool-candidates], [data-hh-pool-plan], [data-hh-pool-make], [data-cms-record-tabs]",
                0, "step 1b: nothing before a reading, no tab strip");
            page.locator("[data-hh-pool-reading] pl-button").click();
            assertContainsText(".pl-alertdialog-modal[data-open]", "Every file on the drives is read once",
                "step 1b: says so");
            page.locator(".pl-alertdialog-modal[data-open] pl-button[data-cms-confirm-ok]").click();
            long read = ended(serverId, 0, "step 1b");
            assertThat(machine.calls).as("step 1b: every drive a pool may take read once, nothing else touched")
                .containsOnlyOnce("pool-join probe read D1 D2 D3 D4 D5 D6").noneMatch(call -> call.contains(" adopt "));
            page.waitForSelector("[data-cms-operation-run-page] [data-cms-operation-run='succeeded']");
            assertThat(page.locator("[data-cms-operation-run-onward]").getAttribute("href"))
                .as("step 1b: THE ASSERTION, the read placed on the make page opens it again").isEqualTo(makePage);
            page.evaluate("() => { window.hhSameDocument = true; }");
            page.locator("[data-cms-operation-run-onward]").click();
            page.waitForURL("**" + makePage);
            waitForHydration();
            assertThat(page.evaluate("() => window.hhSameDocument === true")).as("step 1b: reached by a soft navigation,"
                + " as an operator does").isEqualTo(true);

            // 1c. The drives as read, when (ISO date, 24 h) and that only a restart forgets it: three taken, the others
            //     refused in their row's words; the pool of the three, the folders found largest first with what each
            //     holds and who writes it, the path on two drives, the loose file.
            assertThat(page.locator("[data-hh-pool-reading-line]").textContent()).as("step 1c: read, and kept")
                .matches("Read at \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}\\. Only a restart of Hohenheim forgets this"
                    + " reading; the page then asks for a new one\\.");
            assertThat(page.locator("[data-hh-pool-candidate]").allTextContents()).as("step 1c: every drive")
                .hasSize(6);
            assertCount("[data-hh-pool-candidate] pl-table-select-row[checked]", 3,
                "step 1c: THE ASSERTION, the three that may be taken drawn ticked after the soft navigation");
            assertThat(page.locator("[data-hh-pool-refused]").allTextContents()).as("step 1c: the refused, in words")
                .containsExactly("Refused: it holds 1 snapshot, snap-2024. In a pool it would show as a folder and count"
                        + " its files twice. Remove it, then tick it.",
                    "Refused: it holds ext4, not Btrfs.", "Refused: it holds no filesystem.");
            assertThat(page.locator("[data-hh-pool-plan-count]").textContent()).as("step 1c: the pool")
                .isEqualTo("3 drives. Nothing is touched yet.");
            assertThat(page.locator("[data-hh-pool-plan-room]").textContent()).as("step 1c: its room")
                .isEqualTo("6.4 GBas one pool: 3.3 GB of files, 3.1 GB free");
            assertThat(page.locator("[data-hh-pool-plan-protects]").textContent()).as("step 1c: the honest sentence")
                .isEqualTo("Protects against nothing: a lost drive loses the files on it.");
            assertThat(page.locator("[data-hh-pool-folder]").allTextContents()).as("step 1c: largest first")
                .containsExactly("videos2.1 GBGroup 8002", "roel450 MBAnyone", "downloads400 MBAnyone",
                    "audio300 MBGroup 8003");
            assertThat(page.locator("[data-hh-pool-becomes]").textContent()).as("step 1c: what they become")
                .contains("Its group of writers is 8002; apps that write also run in 8003.");
            assertThat(page.locator("[data-hh-pool-plan-on-two-drives]").textContent()).as("step 1c: on two drives")
                .isEqualTo("1 file is on two drives with different content. The drive higher in the list shows.");
            assertThat(page.locator("[data-hh-pool-plan-in-no-folder]").textContent()).as("step 1c: in no folder")
                .isEqualTo("1 file lies beside the folders. It stays on its drive; no app sees it.");
            assertThat((Boolean) page.locator("[data-hh-pool-plan] pl-card-header").evaluate("head => {"
                    + " const t = head.querySelector('pl-card-title').getBoundingClientRect();"
                    + " const d = head.querySelector('pl-card-description').getBoundingClientRect();"
                    + " return d.left > t.right && d.top < t.bottom; }"))
                .as("step 1c: the count beside the heading, as the board").isTrue();
            assertThat(List.of(page.locator("[data-hh-pool-candidate='D6'] [data-hh-pool-candidate-bay]").textContent()
                        .strip(), page.locator("[data-hh-pool-candidate='D1'] [data-hh-pool-candidate-bay]")
                        .textContent().strip()))
                .as("step 1c: THE ASSERTION, the bay in the server's drives table's words: the drive behind the"
                    + " controller by its port, never its path; one seen nowhere says so").containsExactly("SATA 1",
                    "Not known");
            page.waitForSelector("[data-hh-pool-refused][data-spanning] >> nth=2");
            assertThat(page.locator("[data-hh-pool-refused]").evaluateAll("cells => cells.map(cell =>"
                    + " getComputedStyle(cell).borderBottomStyle + ' ' + getComputedStyle("
                    + "cell.querySelector('.pl-table-detail-cell__content')).borderBottomStyle)"))
                .as("step 1c: a refused line's rule spans its row, never a short rule under the tick column")
                .isEqualTo(List.of("none solid", "none solid", "none none"));
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("2-preview.png")).setFullPage(true));

            // 1d. A change of the ticks asks the page again with them, walking nothing: without argon the path on two
            //     drives and roel are gone. Its reads stay flat as the folders and ticks grow.
            page.locator("[data-hh-pool-candidate='D3'] pl-table-select-row").click();
            page.waitForURL("**ticked=1**");
            waitForHydration();
            assertThat(page.locator("[data-hh-pool-plan-count]").textContent()).as("step 1d: two ticked")
                .isEqualTo("2 drives. Nothing is touched yet.");
            assertCount("[data-hh-pool-candidate] pl-table-select-row[checked]", 2,
                "step 1d: the ticks drawn agree with the count");
            assertThat(page.locator("[data-hh-pool-folder]").allTextContents()).as("step 1d: argon's folders gone")
                .containsExactly("videos1.3 GBGroup 8002", "downloads400 MBAnyone", "audio300 MBGroup 8003");
            assertCount("[data-hh-pool-plan-on-two-drives]", 0, "step 1d: no path on two of them");
            assertThat(machine.calls).as("step 1d: nothing read again").containsOnlyOnce(
                "pool-join probe read D1 D2 D3 D4 D5 D6");
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(HostModel.class)
                .getResolvedDatasource());
            probe.requireFlat(() -> adminFetched(makePage + "?ticked=1&drive=D1"),
                () -> adminFetched(makePage + "?ticked=1&drive=D1&drive=D2&drive=D3"),
                "step 1d: THE ASSERTION, the page reads no statement per drive or folder");
            page.locator("[data-hh-pool-candidate='D3'] pl-table-select-row").click();
            page.waitForURL("**drive=D3**");
            waitForHydration();

            // 1e. The board's confirmation: the name typed under its description, Make naming it as it is typed, then
            //     a quiet Cancel. A drive whose filesystem changed since the reading refuses the making in words and
            //     touches nothing; as read, the pool is made, its drives looked at again, never walked again.
            assertThat(page.locator("[data-hh-pool-make]").textContent()).as("step 1e: the name asked")
                .contains("Name of the pool").contains("What every screen and alert calls it.");
            assertThat(page.locator("[data-hh-pool-make] input[name='name']").getAttribute("placeholder"))
                .as("step 1e: the board's example name").isEqualTo("tardis");
            assertThat(page.locator("[data-hh-pool-make] [data-cms-page-action-submit]").textContent().trim())
                .as("step 1e: blank, the plain words").isEqualTo("Make the pool");
            assertThat(page.locator("[data-hh-pool-make] [data-cms-action-end-lead] > *").evaluateAll(
                    "nodes => nodes.map(node => node.hasAttribute('data-cms-page-action-submit') ? 'make'"
                        + " : node.getAttribute('variant'))"))
                .as("step 1e: Make leads the footer, a quiet Cancel after it").isEqualTo(List.of("make", "ghost"));
            machine.relabelled = true;
            page.locator("[data-hh-pool-make] input[name='name']").fill("tardis");
            waitForText("[data-hh-pool-make] [data-cms-page-action-submit]", "Make tardis");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("2-preview-name.png"))
                .setFullPage(true));
            page.locator("[data-hh-pool-make] [data-cms-page-action-submit]").click();
            long changed = ended(serverId, read, "step 1e");
            assertThat(OperationRuns.of(changed, TenantConduits.operator()).status()).as("step 1e: refused")
                .isNotEqualTo(OperationRunStatus.SUCCEEDED);
            navigateToApp(CmsRoutes.operationRun(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, changed).toUrl());
            waitForHydration();
            assertContainsText("[data-cms-operation-run-outcome]", "The drive D3 changed since the drives were read:"
                + " read them again", "step 1e: in words");
            assertThat(Models.get(DiskPoolModel.class).findNamed(serverId, "tardis")).as("step 1e: nothing made")
                .isNull();
            machine.relabelled = false;
            machine.calls.clear();
            navigateToApp(makePage);
            waitForHydration();
            page.locator("[data-hh-pool-make] input[name='name']").fill("tardis");
            page.locator("[data-hh-pool-make] [data-cms-page-action-submit]").click();
            ended(serverId, changed, "step 1e");
            assertThat(machine.calls).as("step 1e: looked at, adopted, never walked again")
                .contains("pool-join tardis look D1 D2 D3").noneMatch(call -> call.startsWith("pool-join tardis read"));
            Row pool = Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(serverId, "tardis"));
            assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.CONFLICTS))
                .as("step 1e: made, the reading's count kept").isEqualTo("ready 1");
            Row folder = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId, "tardis"));
            List<Integer> made = new ArrayList<>();
            DiskPoolJourneyTest.poolApp(made, folder, "pool-films", null);
            DiskPoolJourneyTest.poolApp(made, folder, "pool-music", null);
            String poolPage = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DISK_POOLS,
                pool.get(DiskPoolModel.ID), HohenheimSlugs.Tab.SUMMARY).toUrl();

            // 2. Board 3: from the server's drives its one line opens the pool's page, calm and nearly empty.
            page.setViewportSize(1500, 1000);
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, serverId,
                RecordOverview.SLUG).toUrl());
            waitForHydration();
            assertThat(page.locator("[data-hh-drives-pools]").textContent()).as("step 2: the one line under the"
                + " drives").contains("Pools on these drives:").contains("tardis");
            page.locator("[data-hh-drives-pool='tardis']").click();
            page.waitForURL("**" + poolPage + "**");
            waitForHydration();
            assertContainsText("[data-cms-record-lead]", "Pool of drives as they are, on pool-journey",
                "step 2: the page's lead");
            assertThat(page.locator("[data-hh-pool-state]").textContent()).as("step 2: its health")
                .isEqualTo("Healthy: all 3 drives are there");
            assertThat(page.locator("[data-hh-pool-protects]").textContent()).as("step 2: the honest sentence")
                .isEqualTo("This pool protects against nothing: a lost drive loses the files on it.");
            assertThat(page.locator("[data-hh-pool-facts]").textContent()).as("step 2: room, folder, users")
                .contains("Used").contains("3.3 of 6.4 GB").contains("Shared folder").contains("tardis")
                .contains("Used by 2 apps");
            assertThat(page.locator("[data-hh-pool-on-two-drives]").textContent()).as("step 2: on two drives")
                .contains("1 file is on two drives with different content. The drive higher in the list shows.");
            assertThat(page.locator("[data-hh-pool-in-no-folder]").textContent()).as("step 2: in no folder")
                .contains("1 file lies beside the folders. It stays on its drive; no app sees it.");
            assertThat(page.locator("[data-hh-pool-drive]").allTextContents()).as("step 2: its drives, quiet")
                .hasSize(3).satisfies(rows -> {
                    assertThat(rows.get(0)).contains("D1").contains("botany");
                    assertThat(rows.get(1)).contains("D2").contains("None");
                    assertThat(rows.get(2)).contains("D3").contains("argon").doesNotContain("Not there");
                });
            assertThat(page.locator("[data-hh-pool-drive-bay]").allTextContents().stream().map(String::strip)
                .toList()).as("step 2: each drive's bay in the drives table's words").containsExactly("Not known",
                    "Not known", "Not known");
            assertThat(page.locator("[data-hh-pool-facts]").evaluate("facts => { const tops = [...facts"
                    + ".querySelectorAll(':scope > pl-property > .label')].map(label =>"
                    + " Math.round(label.getBoundingClientRect().top));"
                    + " return tops.length + ' ' + new Set(tops).size; }"))
                .as("step 2: THE ASSERTION, the facts side by side, their labels on one line").isEqualTo("2 1");
            assertThat(page.locator("[data-hh-pool-drive-bay]").evaluateAll("cells => cells.every(cell => {"
                    + " const tall = node => { const range = document.createRange(); range.selectNodeContents(node);"
                    + " return range.getBoundingClientRect().height; };"
                    + " return tall(cell) <= tall(cell.nextElementSibling) + 1; })"))
                .as("step 2: each bay on one line, as tall as its size beside it").isEqualTo(true);
            assertThat(page.locator("[data-hh-pool-alert], [data-hh-pool-open-without], [data-hh-pool-damage]")
                .count()).as("step 2: nothing loud, nothing offered").isZero();
            assertThat(page.locator("[data-hh-pool-last-checks]").count()).as("step 2: no check ran, none said")
                .isZero();
            assertThat(page.locator("[data-hh-pool-checks-note]").textContent()).as("step 2: how they are checked")
                .isEqualTo("The files of each drive are checked once a month, one drive at a time.");
            assertThat(page.getByText("Details", new Page.GetByTextOptions().setExact(true)).count())
                .as("step 2: no tab the board does not draw").isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("3-pool.png")).setFullPage(true));

            // 3. Board 4: argon goes away while tardis is in use: closed, the drive named, the apps said to wait.
            machine.away.add(DiskPoolJourneyTest.JoinMachine.U3);
            pools.observe(server, machine);
            navigateToApp(poolPage);
            waitForHydration();
            assertThat(page.locator("[data-hh-pool-alert-title]").textContent().strip()).as("step 3: the alert's title")
                .startsWith("Closed: argon is not there since ");
            assertThat(page.locator("[data-hh-pool-alert-line]").allTextContents()).as("step 3: what it means")
                .containsExactly("The 2 apps that use tardis wait: with a drive missing they would take its files"
                        + " for deleted.",
                    "It went away while tardis was in use: what was written to it in its last 30 seconds may be lost.",
                    "Put the drive back: serial D3, label argon. The pool then opens by itself and its apps start."
                        + " Or open it without the drive.");
            assertThat(page.locator("[data-hh-pool-waiting]").textContent()).as("step 3: the waiting apps")
                .contains("2 apps: ").contains("pool-films").contains("pool-music");
            assertThat(page.locator("[data-hh-pool-drive='D3'] [data-hh-pool-drive-away]").textContent().strip())
                .as("step 3: the drive marked").isEqualTo("Not there");
            assertThat(page.locator("[data-hh-pool-alert] pl-emphasis").allTextContents())
                .as("step 3: where to put it back, stressed").containsExactly("argon");
            assertThat(page.locator("[data-hh-pool-alert] pl-code-words code[data-stressed]").allTextContents())
                .as("step 3: its serial, stressed in the fixed face").containsExactly("D3");
            assertThat(page.locator("[data-hh-pool-state], [data-hh-pool-protects], [data-hh-pool-facts]").count())
                .as("step 3: no quiet facts while closed").isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("4-closed.png")).setFullPage(true));

            // 4. "Open without it": the dialog names the drive and asks its label in the board's words; a wrong word
            //    (its serial) is refused in the operation's words with the dialog open again, the label opens it:
            //    board 5's standing line.
            page.locator("[data-hh-pool-open-without]").click();
            assertThat(page.locator("[data-hh-pool-open-without-title]").textContent().strip()).as("step 4: the dialog")
                .isEqualTo("Open tardis without argon");
            assertThat(page.locator("[data-hh-pool-open-without-drive] pl-code-words code:not([data-stressed])")
                .textContent()).as("step 4: the drive's serial in the fixed face").isEqualTo("D3");
            assertThat(page.locator("[data-hh-pool-open-without-body]").textContent()).as("step 4: what it means")
                .contains("The apps start and find its files gone: 1.1 GB when it was last read.")
                .contains("When the drive is back it joins again by itself. Nothing on it is changed.")
                .contains("Type argon to open without it")
                .doesNotContain("The drive's label typed again");
            assertThat(page.locator("[data-hh-pool-open-without-body] [data-cms-page-action-submit]")
                .getAttribute("variant")).as("step 4: the board's confirm button").isEqualTo("destructive-outline");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("4-open-without-dialog.png")));
            page.locator("[data-hh-pool-open-without-body] input[name='label']").fill("D3");
            page.locator("[data-hh-pool-open-without-body] [data-cms-page-action-submit]").click();
            // The post answers a new document: wait for its words, never read the page the click left.
            assertContainsText("[data-hh-pool-open-without-body] [data-cms-form-errors]",
                "Type argon to open tardis without it", "step 4: refused in its words");
            assertIsVisible("[data-hh-pool-open-without-body] [data-cms-form-errors]", "step 4: the dialog open again");
            waitForHydration();
            assertThat(Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID))
                .get(DiskPoolModel.STATE)).as("step 4: still closed").isEqualTo("not_mounted");
            page.locator("[data-hh-pool-open-without-body] input[name='label']").fill("argon");
            page.locator("[data-hh-pool-open-without-body] [data-cms-page-action-submit]").click();
            // The operation's own answer, never "the outcome is unknown" (it ran, then claimed a run it has not).
            String toast = "pl-toast[data-flash-toast][open]";
            page.waitForSelector(toast, new Page.WaitForSelectorOptions().setTimeout(15_000));
            assertThat(page.locator(toast).textContent()).as("step 4: the opening said")
                .contains("tardis is open without").contains("then it joins again by itself")
                .doesNotContain("outcome is unknown");
            assertCount("[data-hh-pool-open-without]", 0, "step 4: the post answered, the pool opened");
            navigateToApp(poolPage);
            waitForHydration();
            assertThat(page.locator("[data-hh-pool-alert-title]").textContent().strip()).as("step 4: the standing line")
                .startsWith("Open without argon since ");
            assertThat(page.locator("[data-hh-pool-alert-line]").allTextContents()).as("step 4: what it means")
                .containsExactly("Its files are missing from tardis, and the apps take them for deleted.",
                    "Put the drive back: serial D3, label argon. It joins again by itself.");
            assertThat(page.locator("[data-hh-pool-facts]").textContent()).as("step 4: the room of the drives there")
                .contains("2.2 of 4.3 GB");
            assertThat(page.locator("[data-hh-pool-open-without]").count()).as("step 4: offered no more").isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("5-open-without.png"))
                .setFullPage(true));

            // 5. Board 5, the drive back: it joined again by itself, said once; the paths on two drives counted.
            machine.away.clear();
            machine.conflicts = 4;
            pools.observe(server, machine);
            navigateToApp(poolPage);
            waitForHydration();
            assertThat(page.locator("[data-hh-pool-alert-line]").allTextContents()).as("step 5: said once")
                .singleElement().satisfies(line -> assertThat(line).startsWith("The drive argon is back in tardis"
                    + " since ").endsWith(": it joined again by itself. Nothing on it was changed."));
            assertThat(page.locator("[data-hh-pool-state]").textContent()).as("step 5: healthy again")
                .isEqualTo("Healthy: all 3 drives are there");
            assertThat(page.locator("[data-hh-pool-on-two-drives]").textContent()).as("step 5: counted")
                .contains("4 files are on two drives");
            assertThat(page.locator("[data-hh-pool-drive]").allTextContents().getLast()).as("step 5: argon last")
                .contains("argon");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("5-back.png")).setFullPage(true));

            // 5b. Board 3's checks: each drive checked in turn, clean: "Last checks" says No errors once, each row its
            //     date, the line under the drives.
            DiskPools.runDue(server, machine, Now.instant());
            for (int drive = 0; drive < 3; drive++) {
                machine.finish(0);
                DiskPools.runDue(server, machine, Now.instant());
            }
            navigateToApp(poolPage);
            waitForHydration();
            assertThat(page.locator("[data-hh-pool-last-checks]").textContent()).as("step 5b: said once")
                .contains("Last checks").contains("No errors");
            assertThat(page.locator("[data-hh-pool-drive]").allTextContents()).as("step 5b: each row its date")
                .hasSize(3).allSatisfy(row -> assertThat(row).containsPattern("\\d{4}-\\d{2}-\\d{2}"));
            assertThat(page.locator("[data-hh-pool-checks-note]").count()).as("step 5b: the line").isEqualTo(1);
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("3-checked.png")).setFullPage(true));

            // 5c. Board 10: a month later botany's check finds a damaged file under two names: the red alert names
            //     the drive, its file with its second name, no copy to repair from; Check this drive again starts it.
            Instant aMonthOn = Now.instant().plus(31, ChronoUnit.DAYS);
            machine.clock = aMonthOn;
            DiskPools.runDue(server, machine, aMonthOn);
            machine.kernel.put(DiskPoolJourneyTest.JoinMachine.U1, "BTRFS warning (device sda): checksum error at"
                + " logical 14680064 on dev /dev/sda, physical 14680064, root 5, inode 261, offset 1048576, length"
                + " 4096, links 2 (path: shared/tardis/videos/films/Stalker (1979)/Stalker (1979).mkv)\n"
                + "BTRFS warning (device sda): checksum error at logical 14680064 on dev /dev/sda, physical 14680064,"
                + " root 5, inode 261, offset 1048576, length 4096, links 2 (path:"
                + " shared/tardis/downloads/complete/Stalker.1979.1080p.BluRay.mkv)\n");
            machine.finish(1);
            DiskPools.runDue(server, machine, aMonthOn);
            navigateToApp(poolPage);
            waitForHydration();
            assertThat(page.locator("[data-hh-pool-damage-title]").textContent().strip()).as("step 5c: the title")
                .matches("The check of \\d{4}-\\d{2}-\\d{2} found a damaged file on botany");
            assertThat(page.locator("[data-hh-pool-damage-line]").allTextContents()).as("step 5c: what it means")
                .containsExactly("There is no copy to repair it from: this pool protects against nothing.",
                    "Put the file back from another copy, or delete it. Then check the drive again.");
            assertThat(page.locator("[data-hh-pool-damage-name]").allTextContents()).as("step 5c: the file")
                .containsExactly("videos/films/Stalker (1979)/Stalker (1979).mkv");
            assertThat(page.locator("[data-hh-pool-damage-also]").textContent()).as("step 5c: its second name")
                .isEqualTo("The same file as downloads/complete/Stalker.1979.1080p.BluRay.mkv");
            assertThat(page.locator("[data-hh-pool-damage-file]").textContent()).as("step 5c: found, marked")
                .containsPattern("\\d{4}-\\d{2}-\\d{2}").contains("Damaged");
            assertThat(page.locator("[data-hh-pool-last-checks]").textContent()).as("step 5c: the last checks")
                .contains("1 file damaged");
            assertThat(page.locator("[data-hh-pool-state], [data-hh-pool-protects], [data-hh-pool-checks-note]")
                .count()).as("step 5c: no calm line beside it").isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("10-check.png")).setFullPage(true));
            // The run that ended botany's check started the next drive's: stopped first, one drive at a time.
            pools.stopCheck(server, "tardis", "D2", machine);
            machine.calls.clear();
            page.locator("[data-hh-pool-check-again] [data-cms-page-action-submit]").click();
            // A form whose input is all fixed asks the shell's confirmation before it posts, in the button's words.
            String confirm = "pl-button[data-cms-confirm-ok]";
            page.waitForSelector(toast + ", " + confirm, new Page.WaitForSelectorOptions().setTimeout(15_000));
            if (page.locator(confirm).count() > 0 && page.locator(confirm).first().isVisible()) {
                page.locator(confirm).first().click();
            }
            page.waitForSelector(toast, new Page.WaitForSelectorOptions().setTimeout(15_000));
            assertThat(page.locator(toast).textContent()).as("step 5c: started, said")
                .contains("The check of botany started");
            assertThat(machine.calls).as("step 5c: botany's check started on the machine")
                .contains("pool-check tardis scrub " + DiskPoolJourneyTest.JoinMachine.U1 + " start");
            machine.finish(0);
            machine.kernel.clear();
            DiskPools.runDue(server, machine, aMonthOn);

            // 6. Board 4, at the server's start: the join was not mounted and argon is not there: the same page
            //    without the sentence about the last 30 seconds.
            machine.joined.clear();
            machine.away.add(DiskPoolJourneyTest.JoinMachine.U3);
            pools.observe(server, machine);
            navigateToApp(poolPage);
            waitForHydration();
            assertThat(page.locator("[data-hh-pool-alert-title]").textContent().strip()).as("step 6: closed")
                .startsWith("Closed: argon is not there since ");
            assertThat(page.locator("[data-hh-pool-alert-line]").allTextContents()).as("step 6: nothing said of the"
                + " last seconds").hasSize(2).noneSatisfy(line -> assertThat(line).contains("30 seconds"));
            String invoke = Objects.requireNonNull(page.locator("[data-hh-pool-open-without-body]"
                + " [data-cms-page-action-form]").getAttribute("action"), "step 6: the page's own form");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("4-closed-at-start.png"))
                .setFullPage(true));

            // 7. Someone without rights over the server is refused by the tool exactly as for a code naming nothing,
            //    decided before the subject loads, and by the page's own form; the pool stays closed. A server is the
            //    operator's: admin access rules every server alike, so the one without rights is one without it.
            UUID stranger = ApiSupport.user("pool-page-" + McpCalls.letters() + "@hohenheim.local", "Pool stranger");
            try {
                McpHttpSession tool = McpCalls.presetSession(Objects.requireNonNull(McpHostServers.routed(
                    HohenheimMcpModule.SERVER_NAME)), URI.create(baseUrl() + "/zn/mcp/"
                    + HohenheimMcpModule.SERVER_NAME), stranger, "Pool stranger");
                String code = McpCalls.code(HostModel.MODEL_ID, serverId, TenantConduits.operator());
                McpHttpSession.Answer refused = tool.call("server_pool_set", Map.of("code", code, "action",
                    "open_without", "name", "tardis", "drive", "D3", "label", "argon"));
                McpHttpSession.Answer nowhere = tool.call("server_pool_set", Map.of("code", code + "9999", "action",
                    "open_without", "name", "tardis", "drive", "D3", "label", "argon"));
                TestSession session = sessionFor(stranger);
                HttpResponse<String> posted = httpPostForm(invoke, "label=argon", session.token(), session.csrf());
                assertThat(refused.error()).as("step 7: the tool refuses him: " + refused.text()).isTrue();
                assertThat(refused.text()).as("step 7: in the gate's words").isEqualTo(
                    "Permission denied: hohenheim.admin.access");
                assertThat(nowhere.text()).as("step 7: as a code naming nothing").isEqualTo(refused.text());
                assertThat(posted.statusCode()).as("step 7: the page's form refuses him: " + posted.body())
                    .isEqualTo(403);
                assertThat(Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID))
                    .get(DiskPoolModel.STATE)).as("step 7: still closed").isEqualTo("not_mounted");
            } finally {
                Models.get(UserModel.class).delete(stranger);
            }

            // 8. A pool of a kind this build does not know: its one calm line, nothing offered.
            Row later = DiskPools.newPool(server, "later", Objects.requireNonNull(DiskPoolTypes.ofToken("joined")));
            later.set(DiskPoolModel.PART_MIB, 0L);
            later.set(DiskPoolModel.JOURNAL_MIB, 0L);
            later.set(DiskPoolModel.TYPE, "mystery");
            later.set(DiskPoolModel.MOUNT_POINT, "/srv/pool/later");
            later.set(DiskPoolModel.STATE, DiskPools.State.READY.token());
            Models.get(DiskPoolModel.class).save(later);
            navigateToApp(CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DISK_POOLS,
                later.get(DiskPoolModel.ID), HohenheimSlugs.Tab.SUMMARY).toUrl());
            waitForHydration();
            assertContainsText("[data-cms-record-lead]", "Pool on pool-journey", "step 8: the page's lead");
            assertThat(page.locator("[data-hh-pool-unknown]").textContent()).as("step 8: its one line")
                .isEqualTo("This version of Hohenheim does not know this kind of pool and leaves it as it is.");
            assertThat(page.locator("[data-hh-pool-alert], [data-hh-pool-drives], [data-hh-pool-open-without]")
                .count()).as("step 8: nothing else").isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("3-unknown-kind.png"))
                .setFullPage(true));
        } finally {
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            // Its apps first: a server holding apps is not deleted.
            for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.eq(serverId)).all()) {
                HardDeletes.row(Models.get(InstanceModel.class), app);
            }
            HardDeletes.row(Models.get(HostModel.class), server);
            FakeHostVolumes.uninstall();
        }
    }

    /** @return the newest run on the server after {@code after}, awaited to its end */
    private static long ended(int serverId, long after, @NonNull String step) {
        long run = Poll.value(step + ": a run on the server", Duration.ofSeconds(15), Duration.ofMillis(50), () -> {
            List<OperationRun> runs = OperationRuns.recentFor(SubjectType.record(HostModel.REF),
                String.valueOf(serverId), 1, TenantConduits.operator());
            return runs.isEmpty() || runs.getFirst().id() <= after ? null : runs.getFirst().id();
        });
        RunWaits.ended(run, TenantConduits.operator(), step);
        return run;
    }
}
