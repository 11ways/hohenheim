package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.host.CoolingView;
import be.elevenways.hohenheim.host.DriveView;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.CardSpeed;
import be.elevenways.hohenheim.server.host.DrivesOutOfUse;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ProcessorBoost;
import be.elevenways.hohenheim.server.host.ServerCooling;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.ColorScheme;
import com.microsoft.playwright.options.ScreenshotAnimations;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import static be.elevenways.hohenheim.server.cms.CoolingWorld.drives;
import static be.elevenways.hohenheim.server.cms.CoolingWorld.gobelijnHeat;
import static be.elevenways.hohenheim.server.cms.CoolingWorld.machine;
import static be.elevenways.hohenheim.server.cms.CoolingWorld.server;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The temperatures and fans part of a server's page (board FO187), its eight screens walked in the browser on
 * Gobelijn's hwmon tree (CoolingWorld): this morning's warning and its link landing on a fan's open row, the one choice
 * whose sentence changes before anything is saved, Save posting server_set and the helper setting the fans at the next
 * minute, the quiet part, a refusal in the row, a fan that stands still, fans that cannot be set; the processor's boost
 * switched each way from its row and its line standing while Hohenheim holds it; argon taken out of use through its
 * dialog, receding with its line in the drives and the temperatures, found spinning, put back; the RX 6700 XT near its
 * limit for minutes, warned of and followed by the fans, then kept at its lowest speed from its row, which says its
 * three inputs against their limits, given back, and asleep in both languages, wide and on a phone; a drive of a pool
 * refused in words; a reader who does not manage the server given the lines and no control; and Lambik, whose fans run
 * themselves and whose processor offers no boost. Each screen is kept under build/cooling/ to set beside the board's
 * render, screens 3, 6, 7 and 8 and the card's in the light and the dark scheme.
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
        + " at full as soon as one is within 5 degrees of it, as botany is now; never slower than the processor or a"
        + " graphics card asks.";
    private static final String PROCESSOR = "[data-hh-heat='Processor']";
    private static final String ARGON = "[data-hh-drive='Z8414GCY']";
    private static final String WHEN = "\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}";
    private static final String ON_SAYS = "Hohenheim turns the boost on and keeps it on, also after a restart: the"
        + " processor runs faster than its normal speed whenever it has work, and hotter.";
    private static final String RX = "[data-hh-card='0000:03:00.0']";
    private static final String LOWEST_SAYS = "Hohenheim keeps the card at its lowest speed, also after a restart:"
        + " everything that uses this card is slower, converting video included; the card stays cool.";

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
            minutes.boost = "global 1";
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
                    CoolingWorld.RX_6700_XT + " | 52 degrees | 110 degrees", "Processor graphics | 56 degrees",
                    "Memory | 45 degrees", "Drives",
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
            shot("3-choice", page.locator(PART));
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
                .isEqualTo("A fan that cools the drives or the processor never turns slower than the processor or a"
                    + " graphics card asks, by the highest temperature each read since the last minute, and turns at"
                    + " full whenever Hohenheim does not know a temperature, is not running, or " + name + " is"
                    + " starting. A fan's row opens to what it cools.");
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

            // 8. Screen 6: the boost left to the machine, which says it is on: the Processor's row has its chevron
            //    and no line. Opened, its line says what the machine says; the picker offers the three answers in
            //    the board's order; the sentence changes with the pick and nothing is written before Save.
            minutes.read(gobelijn, 5, 62, "nct6799 2 994 125 5\nnct6799 5 1180 235 1\nnct6799 7 1164 235 1\n");
            helper.take();
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(page.locator(PROCESSOR + " pl-table-fold-trigger").count()).as("step 8: its chevron")
                .isEqualTo(1);
            assertThat(page.locator(PROCESSOR + " [data-hh-heat-line]").isVisible()).as("step 8: no line").isFalse();
            page.locator(PROCESSOR + " pl-table-fold-trigger").click();
            page.waitForSelector(PROCESSOR + "[data-open] [data-hh-fan-choice]");
            assertThat(text(PROCESSOR + " [data-hh-heat-line]")).as("step 8: what the machine says")
                .isEqualTo("Boost is on.");
            assertThat(text(PROCESSOR + " [data-hh-fan-choice] pl-label")).as("step 8: the one choice")
                .isEqualTo("The processor's boost");
            assertThat(text(PROCESSOR + " [data-hh-fan-sentence]")).as("step 8: left to the machine")
                .isEqualTo("Hohenheim leaves the boost alone: with it on, the processor runs faster than its normal"
                    + " speed whenever it has work, and hotter.");
            chooseOptionOf(PROCESSOR + " pl-select", "on");
            assertThat(text(PROCESSOR + " [data-hh-fan-sentence]")).as("step 8: kept on").isEqualTo(ON_SAYS);
            chooseOptionOf(PROCESSOR + " pl-select", "off");
            assertThat(text(PROCESSOR + " [data-hh-fan-sentence]")).as("step 8: kept off")
                .isEqualTo("Hohenheim turns the boost off and keeps it off, also after a restart: the processor runs"
                    + " cooler and a little slower.");
            assertThat(helper.take()).as("step 8: nothing written before Save").isEmpty();
            shot("6-boost-open", page.locator(PART));

            // 9. Save writes at once: the helper is told off, the page lands on the row opened again, and its line
            //    says what the machine says now, kept off since when and by whom.
            page.locator(PROCESSOR + " [data-hh-fan-save]").click();
            page.waitForURL("**heat=processor**");
            waitForHydration();
            assertThat(helper.take()).as("step 9: told off").containsExactly("processor-boost set global off");
            assertThat(page.locator(PROCESSOR + "[data-open]").count()).as("step 9: opened again").isEqualTo(1);
            assertThat(text(PROCESSOR + " [data-hh-heat-line]")).as("step 9: its line")
                .matches("Boost is off\\. Kept off since " + WHEN + ", set by Test Admin\\.");
            shot("6-boost-saved", page.locator(PART));

            // 10. Shut, the line stands under the row and the choice is gone. A reader who does not manage the server
            //     reads the same line and is offered no choice, no fan's either.
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(page.locator(PROCESSOR + " [data-hh-heat-line]").isVisible()).as("step 10: the line stands")
                .isTrue();
            assertThat(page.locator(PROCESSOR + " [data-hh-fan-choice]").isVisible()).as("step 10: no choice shut")
                .isFalse();
            AccessContext reader = AccessContext.of(TenantConduits.stubFor(new UserPrincipal(Uuids.v7(),
                "Cooling reader")));
            CoolingView seen = Objects.requireNonNull(CoolingParts.view(server(gobelijn), HohenheimSlugs.ADMIN,
                reader));
            assertThat(seen.temperatures().getFirst().line()).as("step 10: the reader's line")
                .matches("Boost is off\\. Kept off since " + WHEN + ", set by Test Admin\\.");
            assertThat(seen.temperatures().getFirst().choice()).as("step 10: no choice for the reader").isNull();
            assertThat(seen.fans()).as("step 10: no fan's choice either").allMatch(fan -> fan.choice() == null);

            // 11. The machine said on again at the next minute: turned off again through the helper, and counted in
            //     the line.
            minutes.read(gobelijn, 6, 62, "nct6799 2 994 125 5\nnct6799 5 1180 235 1\nnct6799 7 1164 235 1\n");
            assertThat(helper.take()).as("step 11: set again, beside the fans' own setting")
                .containsExactly("set nct6799 5:235 7:235", "processor-boost set global off");
            minutes.boost = "global 0";
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(text(PROCESSOR + " [data-hh-heat-line]")).as("step 11: counted")
                .matches("Boost is off\\. Kept off since " + WHEN + ", set by Test Admin\\. Found on and turned off"
                    + " again once, at " + WHEN + "\\.");
            shot("6-boost-kept-off", page.locator(PART));

            // 12. Kept on, then given back to the machine: each written at once, the second setting the boost to
            //     what the machine said when Hohenheim took it; left to the machine, no line stands.
            navigateToApp(gobelijnPage + "?heat=processor&boost=on");
            waitForHydration();
            assertThat(text(PROCESSOR + " [data-hh-fan-sentence]")).as("step 12: picked by the address")
                .isEqualTo(ON_SAYS);
            page.locator(PROCESSOR + " [data-hh-fan-save]").click();
            page.waitForCondition(() -> ProcessorBoost.of(server(gobelijn)).chosen().choice()
                == ProcessorBoost.HELD_ON);
            navigateToApp(gobelijnPage + "?heat=processor");
            waitForHydration();
            assertThat(helper.take()).as("step 12: told on").containsExactly("processor-boost set global on");
            assertThat(text(PROCESSOR + " [data-hh-heat-line]")).as("step 12: kept on")
                .matches("Boost is on\\. Kept on since " + WHEN + ", set by Test Admin\\.");
            navigateToApp(gobelijnPage + "?heat=processor&boost=machine");
            waitForHydration();
            page.locator(PROCESSOR + " [data-hh-fan-save]").click();
            page.waitForCondition(() -> ProcessorBoost.of(server(gobelijn)).chosen().choice()
                == ProcessorBoost.MACHINE);
            navigateToApp(gobelijnPage + "?heat=processor");
            waitForHydration();
            assertThat(helper.take()).as("step 12: given back as found")
                .containsExactly("processor-boost set global on");
            assertThat(text(PROCESSOR + " [data-hh-heat-line]")).as("step 12: what it says").isEqualTo("Boost is on.");
            minutes.boost = "global 1";
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(page.locator(PROCESSOR + " [data-hh-heat-line]").isVisible()).as("step 12: no line stands")
                .isFalse();

            // 13. Screen 7: argon's row opened offers its self-tests and Take out of use; its dialog says what that
            //     changes before anything is stopped.
            CoolingWorld.drive(gobelijn, "ZA19D4TR", "[{\"kind\":\"pool\",\"name\":\"tardis\"}]", "8");
            navigateToApp(gobelijnPage);
            waitForHydration();
            page.locator(ARGON + " pl-table-fold-trigger").click();
            page.waitForSelector(ARGON + "[data-open] [data-hh-drive-use]");
            assertThat(text(ARGON + " [data-hh-drive-tests]")).as("step 13: its self-tests")
                .isEqualTo("Last self-tests started by Hohenheim: short not yet, long not yet");
            assertThat(text(ARGON + " [data-hh-drive-use]")).as("step 13: the button").isEqualTo("Take out of use");
            shot("7-opened", page.locator("#hh-drives"));
            page.locator(ARGON + " [data-hh-drive-use]").click();
            page.waitForSelector("[data-hh-drive-dialog-title]:visible");
            assertThat(text("[data-hh-drive-dialog-title]:visible")).as("step 13: the dialog's title")
                .isEqualTo("Take argon out of use");
            assertThat(text("[data-hh-drive-dialog-about]:visible")).as("step 13: which drive")
                .isEqualTo("Not known, serial Z8414GCY");
            assertThat(page.locator("[data-hh-drive-says]:visible p").allTextContents())
                .as("step 13: what it changes")
                .containsExactly("Hohenheim stops its motor and keeps it stopped. From then on it never reads the"
                    + " drive, because reading would start it again: no health, no temperature, no self-test.",
                    "Its last readings stay, marked with when they were read. The fans stop following it, and pulling"
                        + " it from its bay raises no alert.",
                    "Nothing on the drive is erased, and its bay keeps its power: only the motor stops. It can be put"
                        + " back in use from its row.");
            assertThat(helper.take()).as("step 13: nothing stopped yet").isEmpty();
            shot("7-dialog", false);

            // 14. Screen 8: confirmed, argon is stopped through the helper at once; its row recedes with its line
            //     standing, the heading counts it apart, and in the temperatures it keeps its row with no reading of
            //     now, its line naming its last. The fans are no longer said to follow it before the next minute sets
            //     them: the sentence is the rule's answer now. A reader who does not manage the server reads the
            //     line, no button.
            page.locator("[data-hh-drive-confirm]:visible").click();
            page.waitForCondition(() -> drive(gobelijn, "Z8414GCY").get(HostDriveModel.STOPPED_AT) != null);
            assertThat(helper.take()).as("step 14: stopped").containsExactly("drive-stop Z8414GCY");
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(text("#hh-drives pl-section-header-lead")).as("step 14: counted apart")
                .isEqualTo("All healthy; the health of 1 drive is not known; 1 drive is out of use");
            assertThat(page.locator(ARGON + " pl-table-row[inactive]").count()).as("step 14: it recedes")
                .isEqualTo(1);
            assertThat(text(ARGON + " [data-hh-drive-line]")).as("step 14: its line")
                .matches("Out of use since " + WHEN + ", stopped\\. Last read " + WHEN
                    + ": Healthy\\. 48 degrees, its own limit 55\\.");
            assertThat(page.locator(ARGON + " [data-hh-drive-tests]").isVisible()).as("step 14: shut").isFalse();
            assertThat(rowsOf(TEMPERATURES)).as("step 14: argon keeps its row, no reading of now")
                .contains("argon | 55 degrees");
            assertThat(text("[data-hh-heat='argon'] [data-hh-heat-line]")).as("step 14: its last reading")
                .matches("Out of use: no fan follows it\\. Last read " + WHEN + ": 48 degrees\\.");
            assertThat(text("[data-hh-cooling-follows]")).as("step 14: the fans follow Bay 2, argon gone")
                .isEqualTo("The fans that cool the drives follow Bay 2 now: at 49 degrees it is the closest to its"
                    + " own limit, 60.");
            shot("8-out-of-use", true);
            List<Row> rows = Models.get(HostDriveModel.class).findByServerId(gobelijn);
            DriveView unmanaged = HostOverviewState.drivesView(server(gobelijn), rows, LocaleChain.ofTags("en"),
                Zenit.getMessageResolver(), null).drives().stream()
                .filter(drive -> drive.serial().equals("Z8414GCY")).findFirst().orElseThrow();
            assertThat(unmanaged.reason()).as("step 14: the reader's line").startsWith("Out of use since ");
            assertThat(unmanaged.use()).as("step 14: no button for the reader").isNull();

            // 15. Found spinning at the next minute: stopped again and counted in its line.
            minutes.read(gobelijn, 7, 62, "nct6799 2 994 125 5\nnct6799 5 1180 235 1\nnct6799 7 1164 235 1\n");
            assertThat(helper.take()).as("step 15: stopped again").contains("drive-stop Z8414GCY");
            helper.stop = DrivesOutOfUse.ASLEEP;
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(text(ARGON + " [data-hh-drive-line]")).as("step 15: counted")
                .matches("Out of use since " + WHEN + ", stopped; found spinning and stopped again once, at " + WHEN
                    + "\\. Last read .+");
            shot("8-found-spinning", page.locator("#hh-drives"));

            // 16. Its row opened offers Put back in use, which acts at once without a dialog: argon is in use again.
            //     A drive of a pool is refused in the operation's own words where the button would stand.
            page.locator(ARGON + " pl-table-fold-trigger").click();
            page.waitForSelector(ARGON + "[data-open] [data-hh-drive-use]");
            assertThat(text(ARGON + " [data-hh-drive-use]")).as("step 16: the button").isEqualTo("Put back in use");
            shot("8-put-back", page.locator("#hh-drives"));
            page.locator(ARGON + " [data-hh-drive-use]").click();
            page.waitForCondition(() -> drive(gobelijn, "Z8414GCY").get(HostDriveModel.OUT_OF_USE_SINCE) == null);
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(page.locator(ARGON + " pl-table-row[inactive]").count()).as("step 16: in use").isZero();
            assertThat(text("#hh-drives pl-section-header-lead")).as("step 16: in use again, the pool's drive unread")
                .isEqualTo("All healthy; the health of 1 drive is not known");
            String pooled = "[data-hh-drive='ZA19D4TR']";
            page.locator(pooled + " pl-table-fold-trigger").click();
            page.waitForSelector(pooled + "[data-open] [data-hh-drive-refused]");
            assertThat(text(pooled + " [data-hh-drive-refused]")).as("step 16: refused in words")
                .startsWith("The drive ZA19D4TR is part of tardis, a pool or set");
            assertThat(page.locator(pooled + " [data-hh-drive-use]").count()).as("step 16: no button").isZero();

            // 16a. Screens 2 and 1 with a card near its limit: the RX 6700 XT's junction at 108 of 110 for two minutes
            //      running. The fans that cool the drives turn at full from the first; the second holds it across the
            //      minute, so the warning at the top names the card as the temperatures do, its row alone is marked,
            //      and the fans' sentence says they follow the card.
            minutes.junction = 108;
            minutes.read(gobelijn, 8, 62, "nct6799 2 994 125 5\nnct6799 5 1180 235 1\nnct6799 7 1164 235 1\n");
            assertThat(helper.take()).as("step 16a: full for the card").contains("set nct6799 5:255 7:255");
            minutes.read(gobelijn, 9, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            helper.take();
            navigateToApp(gobelijnPage);
            waitForHydration();
            Locator card = page.locator("pl-alert:has-text('close to its temperature limit')");
            assertThat(card.textContent()).as("step 16a: the warning names the card")
                .contains("A graphics card of " + name + " is close to its temperature limit")
                .contains(CoolingWorld.RX_6700_XT + " at 108 degrees, close to its own limit of 110.")
                .contains("Give the card air");
            assertThat(text(PART + " [data-hh-cooling-summary]")).as("step 16a: the quiet line")
                .isEqualTo("1 thing is close to its limit, all 3 fans turn");
            assertThat(rowsOf(TEMPERATURES)).as("step 16a: the card's row alone marked")
                .contains(CoolingWorld.RX_6700_XT + " | 108 degrees | 110 degrees | Close to its limit",
                    "Processor graphics | 56 degrees", "botany | 58 degrees | 70 degrees");
            assertThat(text("[data-hh-cooling-follows]")).as("step 16a: the fans follow the card")
                .isEqualTo("The fans that cool the drives follow " + CoolingWorld.RX_6700_XT + " now: at 108 degrees"
                    + " it is closer to its own limit, 110, than any drive.");
            shot("2-card-near", true);
            shot("1-card-near", page.locator(PART));

            // 16b. Screen 6 for the RX 6700 XT: left to the card, its row has a chevron and no line. Opened, it says
            //      what the card says and each of its inputs against its own limit; the one choice of its speed, whose
            //      sentence changes with the pick; nothing is written before Save.
            minutes.cards = helper;
            minutes.read(gobelijn, 10, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            helper.take();
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(page.locator(RX + " pl-table-fold-trigger").count()).as("step 16b: its chevron").isEqualTo(1);
            assertThat(page.locator(RX + " [data-hh-heat-line]").isVisible()).as("step 16b: no line").isFalse();
            page.locator(RX + " pl-table-fold-trigger").click();
            page.waitForSelector(RX + "[data-open] [data-hh-fan-choice]");
            assertThat(text(RX + " [data-hh-heat-line]")).as("step 16b: what the card says")
                .isEqualTo("Its driver chooses its speed.");
            assertThat(text(RX + " [data-hh-heat-readings]")).as("step 16b: its three inputs, each against its limit")
                .isEqualTo("Edge 45 degrees, its own limit 110; Hottest spot (junction) 108 degrees, its own limit 110;"
                    + " Memory 42 degrees, its own limit 105.");
            assertThat(text(RX + " [data-hh-fan-choice] pl-label")).as("step 16b: the one choice")
                .isEqualTo("The card's speed");
            assertThat(text(RX + " [data-hh-fan-sentence]")).as("step 16b: left to the card")
                .isEqualTo("Hohenheim leaves the card's speed alone: its driver runs it as fast as its work asks, and"
                    + " as hot.");
            chooseOptionOf(RX + " pl-select", "lowest");
            assertThat(text(RX + " [data-hh-fan-sentence]")).as("step 16b: kept at its lowest").isEqualTo(LOWEST_SAYS);
            assertThat(helper.take()).as("step 16b: nothing written before Save").isEmpty();
            shot("6-card-open", page.locator(PART));

            // 16c. Save writes at once, that card alone by its address and ids; the page lands on its row opened
            //      again, its line saying it runs at its lowest, kept so since when and by whom. Shut, the line
            //      stands; a reader who does not manage the server reads it and is offered no choice nor readings.
            page.locator(RX + " [data-hh-fan-save]").click();
            page.waitForURL("**heat=graphics**");
            waitForHydration();
            assertThat(helper.take()).as("step 16c: that card, at its lowest")
                .containsExactly("card-speed set 0000:03:00.0 1002:73df low");
            assertThat(page.locator(RX + "[data-open]").count()).as("step 16c: opened again").isEqualTo(1);
            assertThat(text(RX + " [data-hh-heat-line]")).as("step 16c: its line")
                .matches("It runs at its lowest speed\\. Kept at its lowest since " + WHEN + ", set by Test Admin\\.");
            shot("6-card-saved", page.locator(PART));
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(page.locator(RX + " [data-hh-heat-line]").isVisible()).as("step 16c: the line stands")
                .isTrue();
            shot("6-card-kept", page.locator(PART));
            CoolingView.Heat readerCard = Objects.requireNonNull(CoolingParts.view(server(gobelijn),
                HohenheimSlugs.ADMIN, reader)).temperatures().stream()
                .filter(heat -> "0000:03:00.0".equals(heat.card())).findFirst().orElseThrow();
            assertThat(List.of(String.valueOf(readerCard.line()).startsWith("It runs at its lowest speed. Kept at its"
                    + " lowest since "), readerCard.choice() == null, readerCard.readings() == null))
                .as("step 16c: the reader's line, no choice, no readings").containsExactly(true, true, true);

            // 16d. Given back from its row: set at once to what it was found at, auto; left to the card, no line.
            navigateToApp(gobelijnPage + "?heat=graphics&card=0000:03:00.0&speed=card");
            waitForHydration();
            page.locator(RX + " [data-hh-fan-save]").click();
            page.waitForCondition(() -> CardSpeed.chosenOf(server(gobelijn)).values().stream()
                .allMatch(chosen -> chosen.choice() == CardSpeed.CARD));
            assertThat(helper.take()).as("step 16d: given back as found")
                .containsExactly("card-speed set 0000:03:00.0 1002:73df auto");
            navigateToApp(gobelijnPage);
            waitForHydration();
            assertThat(page.locator(RX + " [data-hh-heat-line]").isVisible()).as("step 16d: no line stands")
                .isFalse();

            // 16e. The RX 6700 XT falls asleep: its row says so and no degrees; opened, why it is not asked, and its
            //      speed's choice still offered. In both languages, wide and on a phone, nothing past the page.
            minutes.rxAsleep = true;
            helper.sleeping.add("0000:03:00.0");
            minutes.read(gobelijn, 11, 62, "nct6799 2 994 125 5\nnct6799 5 1240 255 1\nnct6799 7 1221 255 1\n");
            for (String language : List.of("en", "nl")) {
                boolean dutch = "nl".equals(language);
                page.setExtraHTTPHeaders(Map.of("Accept-Language", language));
                for (int width : List.of(1440, 390)) {
                    page.setViewportSize(width, 900);
                    String shot = "9-card-asleep-" + language + "-" + width;
                    navigateToApp(gobelijnPage + "?heat=graphics&card=0000:03:00.0");
                    waitForHydration();
                    assertThat(rowsOf(TEMPERATURES)).as("step 16e: THE ASSERTION, asleep and no number: " + shot)
                        .contains(CoolingWorld.RX_6700_XT + (dutch ? " | Slaapt" : " | Asleep"));
                    assertThat(List.of(text(RX + " [data-hh-heat-line]"), text(RX + " [data-hh-heat-readings]")))
                        .as("step 16e: " + shot).containsExactly(dutch
                            ? "Hij slaapt, dus zijn snelheid wordt niet gevraagd."
                            : "It sleeps, so its speed is not asked.",
                            dutch ? "De kaart slaapt: er wordt niet gevraagd hoe warm hij is, want vragen maakt hem"
                                + " wakker. Hij geeft geen warmte, dus geen ventilator volgt hem."
                            : "The card sleeps: it is not asked how hot it is, as asking would wake it. It makes no"
                                + " heat, so no fan follows it.");
                    assertThat((Integer) page.evaluate("document.documentElement.scrollWidth")).as("step 16e: " + shot)
                        .isLessThanOrEqualTo(width);
                    // Each list inside its own column; on a phone the fans under the temperatures, both as cards.
                    page.waitForFunction("""
                        phone => [...document.querySelectorAll('.hh-cooling-list pl-table')].every(table =>
                            table.getBoundingClientRect().right <= table.parentElement.getBoundingClientRect().right + 1
                            && (!phone || table.hasAttribute('data-pl-fit-stack')))""", width == 390);
                    assertThat(page.evaluate("""
                        (() => {
                            const [heat, fans] = [...document.querySelectorAll('.hh-cooling-list')]
                                .map(list => list.getBoundingClientRect());
                            return fans.left >= heat.right ? 'beside' : fans.top >= heat.bottom ? 'under' : 'over';
                        })()""")).as("step 16e: where the fans stand: " + shot)
                        .isEqualTo(width == 390 ? "under" : "beside");
                    shot(shot, page.locator(PART));
                }
            }
            page.setExtraHTTPHeaders(Map.of());
            page.setViewportSize(1440, 900);
            minutes.cards = null;

            // 17. Screen 5 and 6: Lambik runs its fans itself and its processor offers no boost: its temperatures
            //     and the two lines, no fans, no choice.
            minutes.readLambik(lambik, 0);
            navigateToApp(pageOf(lambik));
            waitForHydration();
            assertThat(rowsOf(TEMPERATURES)).as("step 17: its temperatures")
                .containsExactly("Processor | 47 degrees | 100 degrees");
            assertThat(text("[data-hh-cooling-own-fans]")).as("step 17: the one line")
                .isEqualTo("coolpage-lambik-" + tag + " runs its fans itself: they cannot be set from here.");
            assertThat(text("[data-hh-cooling-no-boost]")).as("step 17: no boost to set")
                .isEqualTo("coolpage-lambik-" + tag + "'s processor does not offer its boost as a setting: it cannot"
                    + " be set from here.");
            assertThat(page.locator(FANS).count()).as("step 17: no fans").isZero();
            assertThat(page.locator(PROCESSOR + " pl-table-fold-trigger").count()).as("step 17: no chevron").isZero();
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

    private static Row drive(int serverId, String serial) {
        return Models.get(HostDriveModel.class).find().noCache().where(HostDriveModel.SERVER_ID.eq(serverId))
            .where(HostDriveModel.IDENTITY.eq(serial)).first();
    }

    /** Keeps the page, whole or as far as the window shows it, as {@link #shot(String, Consumer)} does. */
    private void shot(String name, boolean fullPage) {
        shot(name, path -> page.screenshot(new Page.ScreenshotOptions().setPath(path).setFullPage(fullPage)
            .setAnimations(ScreenshotAnimations.DISABLED)));
    }

    /** Keeps one part of the page, as {@link #shot(String, Consumer)} does. */
    private void shot(String name, Locator part) {
        shot(name, path -> part.screenshot(new Locator.ScreenshotOptions().setPath(path)
            .setAnimations(ScreenshotAnimations.DISABLED)));
    }

    /** Keeps a screen under build/cooling/ in the dark scheme ({@code <name>-dark}), then in the light one. */
    private void shot(String name, Consumer<Path> take) {
        page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.DARK));
        take.accept(SHOTS.resolve(name + "-dark.png"));
        page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.LIGHT));
        take.accept(SHOTS.resolve(name + ".png"));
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
