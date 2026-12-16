package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.McpCalls;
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
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
/**
 * A pool of drives as they are, seen on its own page (board FO184 screens 3, 4, 5 and 10) as whoever manages its
 * server opens it, over DiskPoolJourneyTest's fake machine: open, closed by a drive lost in use, "Open without it"
 * refusing the wrong word and taking the drive's label, the drive back, its drives checked clean and then a damaged
 * file found with "Check this drive again", a drive away at the server's start, someone without
 * rights refused alike by the tool and the page, and a pool of a kind this build does not know. A pool outlives no
 * server: disk_pools.server_id is a foreign key, so no step reads a pool whose server row is gone.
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
            DiskPools pools = new DiskPools(DiskPoolJourneyTest.SMALL);

            // 1. Three drives as they are made into tardis through the operation; two apps are given its folder.
            Row pool = pools.make(server, new DiskPools.Request("tardis", List.of("D1", "D2", "D3"), List.of(),
                "joined"), machine, DiskPools.Progress.NONE).pool();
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
                .contains("3 files are on two drives with different content. The drive higher in the list shows.");
            assertThat(page.locator("[data-hh-pool-in-no-folder]").textContent()).as("step 2: in no folder")
                .contains("1 file lies beside the folders. It stays on its drive; no app sees it.");
            assertThat(page.locator("[data-hh-pool-drive]").allTextContents()).as("step 2: its drives, quiet")
                .hasSize(3).satisfies(rows -> {
                    assertThat(rows.get(0)).contains("D1").contains("botany");
                    assertThat(rows.get(1)).contains("D2").contains("None");
                    assertThat(rows.get(2)).contains("D3").contains("argon").doesNotContain("Not there");
                });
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
}
