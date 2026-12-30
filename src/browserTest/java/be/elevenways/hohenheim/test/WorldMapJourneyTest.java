package be.elevenways.hohenheim.test;

import be.elevenways.hawkeye.testSupport.PristineBrowserContext;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.cms.TrafficTvLinkLevel;
import be.elevenways.hohenheim.server.security.ProtectedVisitors;
import be.elevenways.hohenheim.server.task.UpdateSystemIpAddresses;
import be.elevenways.hohenheim.traffic.ActivityAsk;
import be.elevenways.zenit.auth.server.ShareLinks;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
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
                .contains("requests of a country").contains("an attack").doesNotContain("kernel")
                .doesNotContain("at the door").doesNotContain("between our servers");
            assertThat(page.locator("[data-hh-map-today] [data-figure]").count())
                .as("step 1: only the figure something counts").isEqualTo(1);

            // 2. A visitor from a known country, one from nobody knows where, and the first one's look for a secret
            //    file: the picture names the country and the station, and the attack is told once it landed.
            fixture.request(fixture.siteA, "/ok", known);
            fixture.request(fixture.siteB, "/ok", stranger);
            fixture.requestUnserved("nobody.map.test", "/.env", known);
            page.waitForSelector("[data-hh-map-latest] .hh-map-line", new Page.WaitForSelectorOptions()
                .setTimeout(WAIT.toMillis()));
            String told = page.locator("[data-hh-map-latest] .hh-map-line").first().textContent();
            assertThat(told).as("step 2: who, where and what").contains("US").contains(VISITOR).contains("/.env")
                .contains("refused");
            assertThat(page.locator("[data-hh-map-attacks] [data-country=US]").textContent())
                .as("step 2: listed by country, by name").contains("United States").contains("1");
            String picture = page.locator(SURFACE).getAttribute("aria-label");
            assertThat(picture).as("step 2: the picture in words").contains("United States: 1, attacks: 1.")
                .contains("Unknown country: 1.");
            assertThat(page.locator("[data-hh-map-today] [data-figure=requests]").textContent())
                .as("step 2: every request of today").contains("3");

            // 3. Pause holds the picture; the request sent meanwhile is counted once it moves again.
            click("[data-hh-map-pause]");
            assertText("[data-hh-map-pause]", "Resume", "step 3: paused");
            fixture.request(fixture.siteA, "/ok", known);
            click("[data-hh-map-pause]");
            page.waitForFunction("() => document.querySelector('" + SURFACE + "').getAttribute('aria-label')"
                + ".includes('United States: 2, attacks: 1.')", null, new Page.WaitForFunctionOptions()
                .setTimeout(WAIT.toMillis()));

            // 4. Less motion: the surface follows the preference, and an attack lands with nothing flying.
            page.emulateMedia(new Page.EmulateMediaOptions().setReducedMotion(ReducedMotion.REDUCE));
            page.waitForFunction("() => document.querySelector('" + SURFACE + "').hasAttribute("
                + "'data-3d-reduced-motion')");
            fixture.requestUnserved("nobody.map.test", "/.git/config", known);
            page.waitForFunction("() => document.querySelectorAll('[data-hh-map-latest] .hh-map-line').length === 2",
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
            assertThat(page.content()).as("step 5: never an address").doesNotContain(VISITOR);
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
