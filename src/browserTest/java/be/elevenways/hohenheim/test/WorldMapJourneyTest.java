package be.elevenways.hohenheim.test;

import be.elevenways.hawkeye.common.form.FormChanges;
import be.elevenways.hawkeye.testSupport.PristineBrowserContext;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.cms.TrafficTvLinkLevel;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.security.ProtectedVisitors;
import be.elevenways.hohenheim.server.task.UpdateSystemIpAddresses;
import be.elevenways.hohenheim.server.traffic.StoppedVisitors;
import be.elevenways.hohenheim.traffic.ActivityAsk;
import be.elevenways.zenit.auth.server.ShareLinks;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.model.Models;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.ReducedMotion;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The server Traffic page's World map tab: a visitor's request drawn from his country, an attack told once it landed,
 * nothing said of what nothing counts, the picture held by Pause and stilled by reduced motion, and the TV page of the
 * same traffic without an address.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class WorldMapJourneyTest extends HohenheimTestBase {

    private static final Duration WAIT = Duration.ofSeconds(15);
    private static final String SURFACE = "[data-hh-map-surface]";
    private static final String VISITOR = "203.0.113.88";
    private static final String STRANGER = "203.0.113.89";

    /** Somebody who only asks for secret files, until the server bans it. */
    private static final String SCANNER = "198.51.100.77";

    @Test
    @PristineBrowserContext
    void anAdministratorSeesWhereRequestsComeFrom() throws Exception {
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        try (SiteAccessLogFixture fixture = SiteAccessLogFixture.start("world-map")) {
            TrafficFixtures.countUnder(cleanUp, "map-" + fixture.tag);
            String[] known = TrafficFixtures.from(cleanUp, VISITOR);
            String[] stranger = TrafficFixtures.from(cleanUp, STRANGER);
            KnownVisitors.living(VISITOR, "US");
            cleanUp.push(KnownVisitors::forget);

            // 1. The tab between Activity and Settings; the legend explains what can appear and nothing else.
            page.setViewportSize(1360, 1000);
            navigateToApp(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.TRAFFIC_MAP).toUrl());
            waitForHydration();
            List<String> tabs = page.locator("[data-hh-traffic-tabs] pl-nav-item").allTextContents();
            assertThat(tabs).as("step 1: four tabs").hasSize(4);
            assertThat(tabs.get(2)).as("step 1: the map after Activity").contains("World map");
            page.waitForSelector("[data-hh-map-rate]", new Page.WaitForSelectorOptions().setTimeout(WAIT.toMillis()));
            assertThat(page.locator("[data-hh-map-legend]").textContent()).as("step 1: the marks in words")
                .contains("requests of a country").contains("an attack").contains("stopped at the door")
                .contains("between our servers").doesNotContain("kernel");
            assertThat(page.locator("[data-hh-map-today] [data-figure]").count())
                .as("step 1: every figure but the kernel's, which nothing read").isEqualTo(4);

            // 2. A visitor from a known country, one from nobody knows where, and the first one's look for a secret
            //    file: the picture names the country and the station, and the attack is told once it landed.
            fixture.request(fixture.siteA, "/ok", known);
            fixture.request(fixture.siteB, "/ok", stranger);
            fixture.requestUnserved("nobody.map.test", "/.env", known);
            page.waitForSelector("[data-hh-map-latest] .hh-map-line", new Page.WaitForSelectorOptions()
                .setTimeout(WAIT.toMillis()));
            String told = page.locator("[data-hh-map-latest] .hh-map-line").first().textContent();
            assertThat(told).as("step 2: who, where and what").contains("US").contains(VISITOR).contains("GET /.env")
                .contains("refused");
            assertThat(page.locator("[data-hh-map-attacks] [data-country=US]").textContent())
                .as("step 2: listed by country, by name").contains("United States").contains("1");
            String picture = page.locator(SURFACE).getAttribute("aria-label");
            assertThat(picture).as("step 2: the picture in words").contains("United States: 1, attacks: 1.")
                .contains("Unknown country: 1.");
            assertThat(page.locator("[data-hh-map-today] [data-figure=requests]").textContent())
                .as("step 2: every request of today").contains("3");

            // 2b. What no site answered: a login that failed, the ban it earned, a stop at the door and what the
            //     kernel dropped. Each is told in its own words and none is a request.
            // The ban and the door are a real scanner's: it asks for secret files until it is banned, then once more.
            Boolean bans = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.BANS_ENABLED);
            cleanUp.push(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.BANS_ENABLED, bans));
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.BANS_ENABLED, true);
            cleanUp.push(() -> Models.get(BanModel.class).find().where(BanModel.IP.eq(SCANNER)).all()
                .forEach(ban -> BanService.INSTANCE.lift(ban, null)));
            KnownVisitors.living(SCANNER, "PK");
            String[] scanner = TrafficFixtures.from(cleanUp, SCANNER);
            for (int probe = 0; probe < 12 && !BanService.INSTANCE.isBanned(SCANNER); probe++) {
                fixture.requestUnserved("nobody.map.test", "/.env", scanner);
                BanService.INSTANCE.awaitPendingWrites();
            }
            assertThat(BanService.INSTANCE.isBanned(SCANNER)).as("step 2b: the scanner is banned").isTrue();
            fixture.requestBanned("nobody.map.test", "/wp-login.php", scanner);
            StoppedVisitors.atSsh(SCANNER, true);
            StoppedVisitors.inKernel(StoppedVisitors.LISTED, 1_234);
            StoppedVisitors.tellKernel();
            page.waitForFunction("() => document.querySelector('[data-hh-map-latest]').textContent.includes('/wp-login.php')",
                null, new Page.WaitForFunctionOptions().setTimeout(WAIT.toMillis()));
            assertThat(page.locator("[data-hh-map-latest]").textContent()).as("step 2b: each in its own words")
                .contains("banned for")
                .contains("GET /wp-login.php").contains("already banned, stopped at the door");
            page.waitForFunction("() => document.querySelector('[data-figure=kernel]')?.textContent.includes('1,234')",
                null, new Page.WaitForFunctionOptions().setTimeout(WAIT.toMillis()));
            assertThat(page.locator("[data-hh-map-attacks] [data-country=PK]").textContent())
                .as("step 2b: the ban under its country").contains("1 banned");

            // 2c. Its row opens the sheet of the country, the keyboard on Close: what it did there and whether anybody
            //     signed in from it, with a way to refuse it that changes nothing by itself.
            page.setViewportSize(1440, 1105);
            page.locator("[data-hh-map-attacks] [data-country=PK] button").first().press("Enter");
            page.waitForSelector("[data-hh-map-sheet=country]");
            page.waitForCondition(() -> Boolean.TRUE.equals(page.evaluate(
                "() => document.activeElement?.closest('[data-hh-sheet-close]') != null")));
            page.waitForTimeout(1_500);
            assertThat(page.evaluate("() => document.activeElement?.closest('[data-hh-sheet-close]') != null"))
                .as("step 2c: the keyboard stays there while the sheet counts on").isEqualTo(true);
            String sheet = page.locator("[data-hh-map-sheet]").textContent();
            assertThat(sheet).as("step 2c: what was stopped of it").contains("Pakistan").contains("1 address banned")
                .contains("1 stopped at the door").contains(SCANNER).contains("SSH sign-in, unknown name");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/world-map-country.png")));
            page.locator("[data-hh-sheet-every]").click();
            page.waitForCondition(() -> page.locator(".hh-map-told-line").count() > 4);
            String refuse = page.locator("[data-hh-sheet-refuse-everywhere]").getAttribute("href");
            List<String> refusedBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.REFUSED_COUNTRIES);

            // 2d. Close gives the keyboard back to the row; the server's own button opens its sheet.
            click("[data-hh-sheet-close]");
            page.waitForCondition(() -> Boolean.TRUE.equals(page.evaluate(
                "() => document.activeElement?.closest('[data-country=PK]') != null")));
            page.locator("[data-hh-map-plate] button").first().press("Enter");
            page.waitForSelector("[data-hh-map-sheet=server]");
            assertThat(page.locator("[data-hh-sheet-kernel]").textContent()).as("step 2d: each rule by itself")
                .contains("1,234 packets a minute").contains("listed networks 1,234");
            assertThat(page.locator("[data-hh-sheet-from]").textContent()).as("step 2d: who asks it")
                .contains("United States");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/world-map-server.png")));
            click("[data-hh-sheet-close]");
            page.waitForSelector("[data-hh-map-attacks]");
            String map = page.url();

            // 2e. The way to refuse it opens the setting with the country added, unsaved.
            navigateToApp(refuse);
            waitForHydration();
            page.waitForSelector("form.cms-settings-main[" + FormChanges.UNSAVED_ATTRIBUTE + "]");
            assertThat(page.locator("[data-cms-setting]",
                new Page.LocatorOptions().setHasText("Countries refused entirely")).textContent())
                .as("step 2e: filled in").contains("Pakistan");
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.REFUSED_COUNTRIES))
                .as("step 2e: nothing written").isEqualTo(refusedBefore);
            page.locator("[data-cms-setting]", new Page.LocatorOptions().setHasText("Countries refused entirely"))
                .scrollIntoViewIfNeeded();
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/world-map-refuse.png")));
            page.onceDialog(com.microsoft.playwright.Dialog::accept);
            page.navigate(map);
            waitForHydration();
            page.waitForSelector("[data-hh-map-rate]", new Page.WaitForSelectorOptions().setTimeout(WAIT.toMillis()));

            // The visitor of the next steps asks for secret files too, and is to stay.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.BANS_ENABLED, false);

            // 3. On the page opened anew, Pause holds the picture; the request sent meanwhile is counted once it moves again.
            click("[data-hh-map-pause]");
            assertText("[data-hh-map-pause]", "Resume", "step 3: paused");
            fixture.request(fixture.siteA, "/ok", known);
            click("[data-hh-map-pause]");
            page.waitForFunction("() => document.querySelector('" + SURFACE + "').getAttribute('aria-label')"
                + ".includes('United States: 1.')", null, new Page.WaitForFunctionOptions()
                .setTimeout(WAIT.toMillis()));

            // 4. Less motion: the surface follows the preference, and an attack lands with nothing flying.
            page.emulateMedia(new Page.EmulateMediaOptions().setReducedMotion(ReducedMotion.REDUCE));
            page.waitForFunction("() => document.querySelector('" + SURFACE + "').hasAttribute("
                + "'data-3d-reduced-motion')");
            fixture.requestUnserved("nobody.map.test", "/.git/config", known);
            page.waitForFunction("() => document.querySelector('[data-hh-map-latest] .hh-map-line')?.textContent.includes('/.git/config')",
                null, new Page.WaitForFunctionOptions().setTimeout(WAIT.toMillis()));
            assertThat(((Number) page.evaluate("() => document.querySelector('" + SURFACE + "').flyingMarks3d"))
                .intValue()).as("step 4: nothing flies").isZero();
            page.emulateMedia(new Page.EmulateMediaOptions().setReducedMotion(ReducedMotion.NO_PREFERENCE));

            // 5. A TV link's page of the same traffic as a map, signed out: the country's code, never an address.
            ShareLinks.Minted minted = ShareLinks.create(TenantConduits.operator(), TrafficTvLinkLevel.LEVEL,
                ControllerIdentity.recordId(), null, ActivityAsk.every().spelled());
            cleanUp.push(() -> ShareLinks.revokeAt(TenantConduits.operator(), TrafficTvLinkLevel.LEVEL,
                ControllerIdentity.recordId(), each -> each.id().equals(minted.link().id())));
            page.navigate("about:blank");
            page.context().clearCookies();
            page.setViewportSize(1920, 1080);
            page.navigate(baseUrl() + "/tv/" + minted.token() + "?picture=map");
            page.waitForSelector("hh-world-map[tv] pl-kiosk[data-night] " + SURFACE + "[data-3d-ready]",
                new Page.WaitForSelectorOptions().setTimeout(WAIT.toMillis()));
            page.waitForSelector("[data-hh-map-clock]:not(:empty)", new Page.WaitForSelectorOptions()
                .setTimeout(WAIT.toMillis()));
            fixture.requestUnserved("nobody.map.test", "/.env", known);
            page.waitForSelector("[data-hh-map-latest] .hh-map-line", new Page.WaitForSelectorOptions()
                .setTimeout(WAIT.toMillis()));
            assertThat(page.locator("[data-hh-map-latest] .hh-map-line").first().textContent())
                .as("step 5: the country's code").contains("US").contains("/.env");
            assertThat(page.locator("[data-hh-map-attacks] [data-country=PK]").textContent())
                .as("step 5: a page opened later knows the ten minutes before it").contains("1 banned");
            assertThat(page.content()).as("step 5: never an address").doesNotContain(VISITOR).doesNotContain(SCANNER);
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/world-map-tv.png")));

            // 6. Our own servers are told from visitors though the operator's never-ban list names both: this server's
            //    address stays ours, a home he only spares from bans is a visitor's.
            List<String> spared = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NEVER_BAN);
            cleanUp.push(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, spared));
            String own = UpdateSystemIpAddresses.getLocalAddresses().stream()
                .filter(address -> address.indexOf(':') < 0 && !address.startsWith("127.")).findFirst().orElseThrow();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of(own, VISITOR));
            assertThat(ProtectedVisitors.protects(VISITOR)).as("step 6: spared").isTrue();
            assertThat(ProtectedVisitors.isOurServer(VISITOR)).as("step 6: yet a visitor").isFalse();
            assertThat(ProtectedVisitors.isOurServer(own)).as("step 6: this server: " + own).isTrue();
            assertThat(ProtectedVisitors.isOurServer("192.168.200.9")).as("step 6: somebody in an office is a visitor")
                .isFalse();
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }
}
