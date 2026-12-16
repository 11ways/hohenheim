package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ServerCooling;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static be.elevenways.hohenheim.server.cms.CoolingWorld.drives;
import static be.elevenways.hohenheim.server.cms.CoolingWorld.gobelijnHeat;
import static be.elevenways.hohenheim.server.cms.CoolingWorld.machine;
import static be.elevenways.hohenheim.server.cms.CoolingWorld.server;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The temperatures and fans part of a server's page (board FO187), its five screens walked in the browser on
 * Gobelijn's hwmon tree (CoolingWorld): this morning's warning and its link landing on a fan's open row, the one choice
 * whose sentence changes before anything is saved, Save posting server_set and the helper setting the fans at the next
 * minute, the quiet part, a refusal in the row, a fan that stands still, fans that cannot be set, and Lambik, whose
 * fans run themselves. Each screen is kept under build/cooling/ to set beside the board's render.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ServerCoolingPageJourneyTest extends HohenheimTestBase {

    private static final Path SHOTS = Path.of("build", "cooling");
    private static final String PART = "[data-hh-cooling]";
    private static final String TEMPERATURES = "[data-hh-cooling-temperatures]";
    private static final String FANS = "[data-hh-cooling-fans]";
    private static final String MAINBOARD_SAYS = "Hohenheim leaves this fan alone: the mainboard sets its speed, and"
        + " it does not know how hot the drives are.";
    private static final String DRIVES_SAY = "It will turn slowly while every drive is well under its own limit, and"
        + " at full as soon as one is within 5 degrees of it, as botany is now; never slower than the processor asks.";

    @Test
    void theFivePartsOfGobelijnsAndLambiksPages() throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        try {
            TrafficFixtures.countUnder(cleanUp, "coolpage-" + tag);
            String name = "coolpage-gobelijn-" + tag;
            int gobelijn = machine(name, cleanUp);
            int lambik = machine("coolpage-lambik-" + tag, cleanUp);
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            CoolingWorld.Helper helper = new CoolingWorld.Helper();
            HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), gobelijn)
                ? helper : real.of(server));
            cleanUp.push(() -> HostShell.SHELLS.restoreInstalled(shellsBefore));
            CoolingWorld.gobelijnDrives(gobelijn, cleanUp);
            CoolingWorld.Minutes minutes = new CoolingWorld.Minutes(Now.instant().truncatedTo(ChronoUnit.HOURS)
                .plus(Duration.ofDays(2)));
            String gobelijnPage = pageOf(gobelijn);
            page.setViewportSize(1440, 900);

            // 1. Screen 2, this morning: botany at 66 of 70 and the mainboard deciding all three fans. The warning at
            //    the top ends on what the mainboard does and the link; the part marks botany's row alone and says the
            //    mainboard decides each fan.
            drives(gobelijn, Now.instant(), gobelijnHeat(66, 48, 49));
            minutes.read(gobelijn, 0, 62, "nct6799 2 994 125 5\nnct6799 5 648 90 5\nnct6799 7 631 88 5\n");
            navigateToApp(gobelijnPage);
            waitForHydration();
            Locator warning = page.locator("pl-alert:has-text('close to its temperature limit')");
            assertThat(warning.textContent()).as("step 1: the warning ends on the mainboard, then its link")
                .contains("A drive of " + name + " is close to its temperature limit")
                .contains("No fan follows the drives: the mainboard decides all 3, and it does not know how hot the"
                    + " drives are.").doesNotContain("open a fan's row");
            assertThat(warning.locator("a").textContent().trim()).as("step 1: the link")
                .isEqualTo("Let a fan cool the drives");
            assertThat(text(PART + " [data-hh-cooling-summary]")).as("step 1: the quiet line")
                .isEqualTo("1 drive is close to its limit, all 3 fans turn");
            assertThat(rowsOf(TEMPERATURES)).as("step 1: the things, then the drives; botany alone marked")
                .containsExactly("Processor | 62 degrees | 95 degrees", "Mainboard | 42 degrees",
                    "Graphics card | 56 degrees", "Memory | 45 degrees", "Drives",
                    "botany | 66 degrees | 70 degrees | Close to its limit", "argon | 48 degrees | 55 degrees",
                    "Bay 2 | 49 degrees | 60 degrees", "System drive | 58 degrees | 85 degrees");
            assertThat(rowsOf(FANS)).as("step 1: three fans, the mainboard deciding each")
                .containsExactly("2 | 994 rpm | The mainboard decides", "5 | 648 rpm | The mainboard decides",
                    "7 | 631 rpm | The mainboard decides");
            assertThat(text("[data-hh-cooling-empty]")).as("step 1: the empty connectors in one closing line")
                .matches("3 connectors have no fan: nothing ever turned on 1, 3,? and 4\\.");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("2-this-morning.png"))
                .setFullPage(true));

            // 2. The link lands on the part with the first fan the mainboard decides open on The drives, its sentence
            //    naming the drive close to its limit now.
            warning.locator("a").click();
            page.waitForURL("**fan=2**");
            waitForHydration();
            assertThat(page.locator("[data-hh-fan='2'][data-open]").count()).as("step 2: its row stands open")
                .isEqualTo(1);
            assertThat(text("[data-hh-fan='2'] [data-hh-fan-sentence]")).as("step 2: The drives picked")
                .isEqualTo(DRIVES_SAY);

            // 3. Screen 3: fan 5's row opened, its ONE choice standing on what it cools; the sentence changes with the
            //    pick before anything is saved; Save posts server_set and the helper sets 5 at the next minute.
            navigateToApp(gobelijnPage);
            waitForHydration();
            String five = "[data-hh-fan='5']";
            page.locator(five + " pl-table-fold-trigger").click();
            page.waitForSelector(five + "[data-open] [data-hh-fan-choice]");
            assertThat(text(five + " [data-hh-fan-choice] pl-label")).as("step 3: the one choice")
                .isEqualTo("What the fan on connector 5 cools");
            assertThat(text(five + " [data-hh-fan-sentence]")).as("step 3: as it stands").isEqualTo(MAINBOARD_SAYS);
            chooseOptionOf(five + " pl-select", "processor");
            assertThat(text(five + " [data-hh-fan-sentence]")).as("step 3: the processor's, before saving")
                .isEqualTo("It will turn slowly while the processor is well under its own limit of 95 degrees, faster"
                    + " as it comes closer, and at full from 5 degrees under it, by the highest temperature it read"
                    + " since the last minute.");
            chooseOptionOf(five + " pl-select", "drives");
            assertThat(text(five + " [data-hh-fan-sentence]")).as("step 3: the drives', before saving")
                .isEqualTo(DRIVES_SAY);
            assertThat(ServerCooling.chosenOf(server(gobelijn))).as("step 3: nothing saved yet").isEmpty();
            page.locator(PART).screenshot(new Locator.ScreenshotOptions().setPath(SHOTS.resolve("3-choice.png")));
            page.locator(five + " [data-hh-fan-save]").click();
            page.waitForCondition(() -> ServerCooling.chosenOf(server(gobelijn)).containsKey(5));
            navigateToApp(gobelijnPage + "?fan=7&cools=drives");
            waitForHydration();
            page.locator("[data-hh-fan='7'] [data-hh-fan-save]").click();
            page.waitForCondition(() -> ServerCooling.chosenOf(server(gobelijn)).containsKey(7));
            minutes.read(gobelijn, 1, 62, "nct6799 2 994 125 5\nnct6799 5 648 90 5\nnct6799 7 631 88 5\n");
            assertThat(helper.take()).as("step 3: set, botany 4 under its limit: full")
                .containsExactly("set nct6799 5:255 7:255");

            // 4. Screen 1, quiet: botany cooled, the fans follow argon, the closest to its own limit; no warning,
            //    no mark; the line of whom they follow and the one quiet sentence under the fans.
            drives(gobelijn, Now.instant(), gobelijnHeat(58, 48, 49));
            minutes.read(gobelijn, 2, 62, "nct6799 2 994 125 5\nnct6799 5 1180 235 1\nnct6799 7 1164 235 1\n");
            assertThat(helper.take()).as("step 4: argon 7 under: 92%").containsExactly("set nct6799 5:235 7:235");
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(page.locator("pl-alert:has-text('temperature limit')").count()).as("step 4: no warning")
                .isZero();
            assertThat(text(PART + " h2")).as("step 4: the heading").isEqualTo("Temperatures and fans");
            assertThat(text(PART + " [data-hh-cooling-summary]")).as("step 4: the quiet line")
                .isEqualTo("Nothing is close to its limit, all 3 fans turn");
            assertThat(page.locator(TEMPERATURES + " [data-hh-heat-near]").count()).as("step 4: no mark").isZero();
            assertThat(rowsOf(FANS)).as("step 4: 5 and 7 cool the drives")
                .containsExactly("2 | 994 rpm | The mainboard decides", "5 | 1,180 rpm | The drives",
                    "7 | 1,164 rpm | The drives");
            assertThat(text("[data-hh-cooling-follows]")).as("step 4: whom they follow")
                .isEqualTo("The fans that cool the drives follow argon now: at 48 degrees it is the closest to its"
                    + " own limit, 55.");
            assertThat(text("[data-hh-cooling-note]")).as("step 4: safe when in doubt, said once")
                .isEqualTo("A fan that cools the drives or the processor never turns slower than the processor asks,"
                    + " by the highest temperature it read since the last minute, and turns at full whenever Hohenheim"
                    + " does not know a temperature, is not running, or " + name + " is starting. A fan's row opens to"
                    + " what it cools.");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("1-quiet.png")).setFullPage(true));

            // 5. A helper too old for fan-control: the opened row says why in the operation's own words.
            CoolingWorld.helperVersion(gobelijn, 1);
            navigateToApp(gobelijnPage + "?fan=5");
            waitForHydration();
            assertThat(text("[data-hh-fan='5'] [data-hh-fan-refused]")).as("step 5: the refusal in the row")
                .isEqualTo(CoolingWorld.say(Objects.requireNonNull(ServerCooling.of(server(gobelijn))
                    .drivingRefused()))).contains("version 1");
            CoolingWorld.helperVersion(gobelijn, PrivilegedHelper.VERSION);

            // 6. Screen 4: the fan on 7 stands still: the red alert, its row at 0 rpm marked Stands still.
            minutes.read(gobelijn, 3, 62, "nct6799 2 994 125 5\nnct6799 5 1180 235 1\nnct6799 7 0 235 1\n");
            helper.take();
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(text("pl-alert:has-text('stands still') pl-alert-title"))
                .as("step 6: the alert").isEqualTo("A fan of " + name + " stands still");
            assertThat(rowsOf(FANS)).as("step 6: its row").contains("7 | 0 rpm | The drives | Stands still");
            assertThat(text(PART + " [data-hh-cooling-summary]")).as("step 6: the quiet line says it")
                .isEqualTo("Nothing is close to its limit, 1 fan stands still");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("4-still.png")).setFullPage(true));

            // 7. Screen 4: the helper refuses; the fans turn at full, the alert says so once; the rows carry no mark.
            helper.refusal = "connector 5 of nct6799 did not take the speed 235";
            minutes.read(gobelijn, 4, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(text("pl-alert:has-text('cannot set the speed') pl-alert-title")).as("step 7: the alert")
                .isEqualTo("Hohenheim cannot set the speed of the fans of " + name);
            assertThat(rowsOf(FANS)).as("step 7: no mark on the rows")
                .containsExactly("2 | 994 rpm | The mainboard decides", "5 | 1,240 rpm | The drives",
                    "7 | 1,221 rpm | The drives");
            page.screenshot(new Page.ScreenshotOptions().setPath(SHOTS.resolve("4-cannot.png")).setFullPage(true));
            helper.refusal = null;

            // 8. Screen 5: Lambik runs its fans itself: its temperatures and the one line, no fans, no choice.
            minutes.readLambik(lambik, 0);
            navigateToApp(pageOf(lambik));
            waitForHydration();
            assertThat(rowsOf(TEMPERATURES)).as("step 8: its temperatures")
                .containsExactly("Processor | 47 degrees | 100 degrees");
            assertThat(text("[data-hh-cooling-own-fans]")).as("step 8: the one line")
                .isEqualTo("coolpage-lambik-" + tag + " runs its fans itself: they cannot be set from here.");
            assertThat(page.locator(FANS).count()).as("step 8: no fans").isZero();
            page.locator(PART).screenshot(new Locator.ScreenshotOptions().setPath(SHOTS.resolve("5-own-fans.png")));
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    private static String pageOf(int serverId) {
        return CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.HOSTS, serverId, RecordOverview.SLUG).toUrl();
    }

    private String text(String selector) {
        return page.locator(selector).first().textContent().trim();
    }

    /** @return each row of a part's table that is no detail, its cells' words joined, empty cells left out */
    private List<String> rowsOf(String table) {
        Locator rows = page.locator(table + " pl-table-body > pl-table-row:not([data-detail])");
        List<String> said = new ArrayList<>();
        for (int index = 0; index < rows.count(); index++) {
            said.add(String.join(" | ", rows.nth(index).locator("pl-table-cell").allTextContents().stream()
                .map(String::trim).filter(cell -> !cell.isEmpty()).toList()));
        }
        return said;
    }
}
