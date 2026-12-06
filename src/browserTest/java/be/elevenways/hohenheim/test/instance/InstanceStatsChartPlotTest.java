package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceStats;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.http.SessionCookies;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Stats tab's live link belongs to its mounted element (hh-usage, zenit's {@code ChannelLinks}, released by the
 * element's disconnect): it opens once per mounted element, is released when the element leaves, and ends at once
 * when the viewer's right to it does.
 *
 * Pinned defect (QA 2026-09-01), fixed: the channel subscription lived inside a render expression, and hydration
 * revives values without re-running it, so after a hard load no browser ever opened the socket at all. That the
 * figures a sample brings after the render reach the page is AppMetricsJourneyTest's step 4; this class proves the
 * link's life.
 *
 * AIDEV-NOTE: the class kept its name from when the tab drew the hub's ring as sparklines; the graphs are now kept
 * figures (UsageReads), and the ring reaches only the figures now.
 */
class InstanceStatsChartPlotTest extends HohenheimTestBase {

    /** Bounded wait: the stats stream is pumped by a thread of its own. */
    private static final Duration WAIT = Duration.ofSeconds(15);

    /** How long a revoked tenant's chart may keep its link: a fraction of the socket's 30 s periodic check. */
    private static final Duration REVOKED_VIEW_ENDS_WITHIN = Duration.ofSeconds(5);

    private static int instanceId;

    @BeforeAll
    static void seed() {
        FakeNativeDaemons.register();
        int hostId = HostFixtures.admittedIncusHost("statschart-host");

        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "statschart-web");
        row.set(InstanceModel.KIND, FakeNativeDaemons.FakeNativeKind.ID.toString());
        row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image"));
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        instanceId = row.get(InstanceModel.ID);

        new InstanceService().deploy(instanceId);
    }

    @AfterAll
    static void tearDown() {
        InstanceStats.shutdown();
        FakeNativeDaemons.resetStreams();
    }

    /**
     * The link belongs to the mounted element: leaving the page in place releases it at the server, and coming back
     * opens exactly one again -- no subscription outlives the element that owned it.
     */
    @Test
    void leavingTheStatsTabReleasesItsLinkAndComingBackOpensOne() throws Exception {
        // 1. The tab mounts the chart element, whose link is the hub's one viewer.
        navigateToApp("/admin/instances/" + instanceId + "/page/stats");
        waitForHydration();
        Poll.until("step 1: the mounted element's link reached the hub", WAIT,
            () -> InstanceStats.viewers(instanceId) == 1);
        page.evaluate("() => { window.__statsJourney = 'same document'; }");

        // 2. A soft navigation away disconnects the element, and that alone releases the link.
        page.locator("pl-app-sidebar a[href='/admin/apps']").click();
        page.waitForCondition(() -> page.url().endsWith("/admin/apps"));
        assertThat(page.evaluate("() => window.__statsJourney"))
            .as("step 2: an in-place navigation, so no page unload closed the socket").isEqualTo("same document");
        Poll.until("step 2: the departed element's link was released", WAIT,
            () -> InstanceStats.viewers(instanceId) == 0);

        // 3. Coming back mounts a new element with one new link, never a second one beside a leaked first.
        page.goBack();
        page.waitForCondition(() -> page.locator("[data-hh-app-usage] [data-hh-usage-card]").count() == 3);
        Poll.until("step 3: the returning element opened its link", WAIT,
            () -> InstanceStats.viewers(instanceId) == 1);
        assertThat(page.evaluate("() => window.__statsJourney"))
            .as("step 3: still the same document").isEqualTo("same document");
        assertThat(InstanceStats.viewers(instanceId)).as("step 3: exactly one viewer").isEqualTo(1);
    }

    /**
     * A tenant watching the Metrics tab through a record grant stops being a viewer the moment the grant is revoked:
     * the committed revocation cuts the chart's link at once, though the stream sends it nothing in between.
     */
    @Test
    void aTenantsRevokedGrantEndsTheirLiveStatsAtOnce() throws Exception {
        UUID tenantId = ApiSupport.user("statschart-tenant@hohenheim.local", "Stats chart tenant");
        RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.VIEW, true);
        BrowserContext tenantContext = browser.newContext();
        try {
            // 1. No other tab watches the instance; the tenant opens its Metrics tab from the manage panel, and the
            //    mounted chart's link becomes the hub's one viewer.
            navigateToApp("/admin/apps");
            Poll.until("step 1: no operator tab watches the instance", WAIT,
                () -> InstanceStats.viewers(instanceId) == 0);
            tenantContext.addCookies(List.of(new Cookie(SessionCookies.name(), sessionFor(tenantId).token())
                .setDomain("localhost").setPath("/")));
            Page tenant = tenantContext.newPage();
            tenant.navigate(baseUrl() + "/manage/instances/" + instanceId + "/page/stats");
            Poll.until("step 1: the tenant's chart link reached the hub", WAIT,
                () -> InstanceStats.viewers(instanceId) == 1);

            // 2. The grant is revoked: the committed revocation names the tenant, whose socket re-asks each link, and
            //    the idle stats link is cut and leaves the hub long before the socket's periodic check would run.
            RecordGrants.revoke(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, instanceId,
                HohenheimCapabilities.VIEW);
            Poll.until("step 2: the revoked tenant's link left the hub", REVOKED_VIEW_ENDS_WITHIN,
                () -> InstanceStats.viewers(instanceId) == 0);
        } finally {
            tenantContext.close();
            Models.get(UserModel.class).delete(tenantId);
        }
    }
}
