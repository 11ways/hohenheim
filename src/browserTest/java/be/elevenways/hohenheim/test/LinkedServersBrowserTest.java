package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.MachineName;
import be.elevenways.hohenheim.server.cluster.ClusterJourneys;
import be.elevenways.hohenheim.server.cluster.ClusterRecords;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.ServerPeople;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.testsupport.browser.BoundedAssertions;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.peer.PeerWire;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.peer.SharedRowsPage;
import be.elevenways.zenit.server.security.SecureTokens;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.BoundingBox;
import com.microsoft.playwright.options.ColorScheme;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Servers page in the browser: the Servers cluster with its Hosts tab, this server as the first row, the Add a
 * Hohenheim server form, the join code shown once in the card under the list, and this server named after its machine
 * while its name setting is empty.
 *
 * AIDEV-NOTE: it writes a screenshot of the page, the add form and the join code to build/linked-servers-screenshots,
 * the evidence a landing compares with the board screens (FO119: Servers, Server-Add, Server-Join-Code), and of the
 * list with each server's counts, a managed server's page and its remembered names (Servers, Server-Detail), and of
 * the dashboard's item for a restored server (Attention) and that server's page.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class LinkedServersBrowserTest extends HohenheimTestBase {

    /** Relative to the gradle test worker's working directory, the project root. */
    private static final Path OUT = Paths.get("build", "linked-servers-screenshots");
    /** The least room, in pixels, between two blocks of a card. */
    private static final double BLOCK_GAP = 12;
    private static String nameBefore;

    @BeforeAll
    static void nameThisServer() {
        nameBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Cluster.NAME);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, "Robbedoes");
    }

    @AfterAll
    static void restoreName() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, nameBefore);
        Models.get(LinkedServerCodeModel.class).find().delete();
    }

    @Test
    void theServersPageAddsAServerAndShowsAJoinCodeOnceJourney() {
        page.setViewportSize(1440, 900);
        // 1. The sidebar's Servers lands on the linked servers, under the cluster's heading, with the Hosts tab.
        navigateToApp("/admin/" + HohenheimSlugs.Cluster.CLUSTER);
        waitForHydration();
        page.waitForCondition(() -> page.url().endsWith("/admin/" + HohenheimSlugs.SERVERS));
        assertThat(page.locator("h1").first().textContent()).as("step 1: the cluster heads the page")
            .contains("Servers");
        String tabs = page.locator("[data-cms-cluster-tabs]").first().textContent();
        assertThat(tabs).as("step 1: the Servers and Hosts tabs").contains("Servers").contains("Hosts");
        // The page's own verbs stand beside the cluster's name, above its tabs (board FO119 screen 10), never under
        // the tabs nor on the card's tool line.
        Locator heading = page.locator("[data-cms-cluster-header] pl-page-header-actions[data-cms-cluster-links]");
        Locator add = heading.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions()
            .setName("Add a Hohenheim server"));
        assertThat(add.count()).as("step 1: Add stands in the cluster's heading").isEqualTo(1);
        assertThat(add.boundingBox().y).as("step 1: above the tabs")
            .isLessThan(page.locator("[data-cms-cluster-tabs] [data-cms-record-tabs]").first().boundingBox().y);
        assertThat(page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Add a Hohenheim server"))
            .count()).as("step 1: and nowhere else, neither under the tabs nor on the card's tools").isEqualTo(1);

        // 2. This server is the first row: its name, "This server" in muted text under it (never a badge), reachable,
        //    under the column head "Server"; the list repeats no sentence of the page's own; an unmanaged server
        //    says so.
        String content = page.content();
        assertThat(content).as("step 2: this server's row").contains("Robbedoes").contains("This server")
            .contains("Reachable");
        assertThat(page.locator("[data-cms-second-line]").first().textContent()).as("step 2: the muted line")
            .contains("This server");
        assertThat(page.locator("pl-badge").filter(new Locator.FilterOptions().setHasText("This server")).count())
            .as("step 2: no badge says it").isZero();
        assertThat(page.locator("pl-table-head[data-column='name']").textContent())
            .as("step 2: the first column's head").contains("Server").doesNotContain("Name");
        assertThat(content).as("step 2: the page's sub line once, no list lead repeating it")
            .doesNotContain("The Hohenheim servers that work together.");
        assertThat(content).as("step 2: the card says nobody manages this server")
            .contains("No other Hohenheim manages this server.");
        shoot("servers");

        // 3. Add a Hohenheim server opens its form: its title, no sentence under it, then name, address and the join
        //    code with where to get it.
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Add a Hohenheim server")).first().click();
        // An operation asking input opens plumage's alert dialog (as zenit-cms ActionInputBrowserTest finds it).
        Locator form = page.locator(".pl-alertdialog-modal[data-open]");
        BoundedAssertions.assertThat(form).isVisible();
        // The dialog opens before its form arrives ("Loading the form..."): read the fields once they stand.
        BoundedAssertions.assertThat(form).containsText("It is valid for 10 minutes.");
        String fields = form.textContent();
        assertThat(fields).as("step 3: the three fields").contains("Name").contains("Address").contains("Join code");
        assertThat(fields).as("step 3: where the code comes from").contains("It is valid for 10 minutes.");
        assertThat(form.locator("pl-alert-dialog-description").count()).as("step 3: no sentence under the title")
            .isZero();
        // The picture waits for the dialog's and its backdrop's opening transitions to end: mid-fade, the page behind
        // shines through the dialog.
        waitForPageFunction("() => [...document.querySelectorAll('.pl-alertdialog-modal[data-open],"
            + " .pl-alertdialog-overlay')].every(e => e.getAnimations().length === 0)");
        shoot("server-add");
        form.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Cancel")).click();
        BoundedAssertions.assertThat(form).isHidden();

        // 4. Let another Hohenheim manage this server, a button beside Add, shows the code in the card under the
        //    list as a plain card (no alert around it, board FO119 screen 12), grouped in fours with Copy and until
        //    when it is valid; a reload shows it no more, the card then says one waits.
        assertThat(page.locator("[data-cms-header-overflow]").count())
            .as("step 4: no More menu holds a header action").isZero();
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions()
            .setName("Let another Hohenheim manage this server")).click();
        Locator shown = page.locator("[data-hh-join-code]");
        // The card's words come from the server's copy after the card itself.
        BoundedAssertions.assertThat(shown).containsText("Shown once, valid until");
        assertThat(shown.textContent()).as("step 4: the code, once, with until when it is valid")
            .containsPattern("[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}").contains("Shown once, valid until");
        assertThat(shown.locator("pl-code").getAttribute("size")).as("step 4: drawn at the read-off size")
            .isEqualTo("xl");
        assertThat(shown.locator("pl-alert").count()).as("step 4: no alert around the code").isZero();
        assertThat(shown.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Copy")).count())
            .as("step 4: the code can be copied").isPositive();
        shown.scrollIntoViewIfNeeded();
        shoot("server-join-code");
        navigateToApp("/admin/" + HohenheimSlugs.SERVERS);
        waitForHydration();
        assertThat(page.locator("[data-hh-join-code]").count()).as("step 4: shown once only").isZero();
        assertThat(page.content()).as("step 4: the card says a code waits").contains("A join code is waiting");

        // 5. With its name setting empty this server is named after its machine.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, null);
        navigateToApp("/admin/" + HohenheimSlugs.SERVERS);
        waitForHydration();
        assertThat(page.content()).as("step 5: the machine's name, the setting's no more")
            .contains(MachineName.firstLabel()).doesNotContain("Robbedoes");
    }

    /**
     * A server this one manages: the Servers list shows each server's own Apps and Sites counts, its row opens its
     * page with what this server remembers of it, kind by kind in the reader's words, a kind opens the remembered codes
     * and names a page at a time, and once it was restored the dashboard says so and
     * its page goes on with what it has now, or says in words why not.
     */
    @Test
    void aManagedServerShowsItsCountsAndWhatThisServerRemembersJourney() {
        page.setViewportSize(1440, 900);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, "Robbedoes");
        Row kuifje = Models.get(LinkedServerModel.class).createEmptyRow();
        kuifje.set(LinkedServerModel.ID, Uuids.v7());
        kuifje.set(LinkedServerModel.NAME, "Kuifje");
        kuifje.set(LinkedServerModel.ROLE, LinkRole.MANAGES.token());
        kuifje.set(LinkedServerModel.BASE_URL, "https://kuifje.example.test");
        kuifje.set(LinkedServerModel.LINK_KEY, SecureTokens.randomToken(32));
        kuifje.set(LinkedServerModel.REMOTE_TOKEN, "kuifje-token");
        kuifje.set(LinkedServerModel.BUILD, LinkedServers.ownVersion());
        kuifje.set(LinkedServerModel.LAST_SEEN_AT, Now.instant());
        kuifje.set(LinkedServerModel.CONFIRMED_AT, Now.instant());
        kuifje.set(LinkedServerModel.APPS, 12);
        kuifje.set(LinkedServerModel.SITES, 6);
        kuifje.set(LinkedServerModel.IN_STEP_SINCE, Now.instant());
        Models.get(LinkedServerModel.class).insert(kuifje, Change.PLAIN);
        String peer = ClusterRecords.peerKey(kuifje);
        // One app more than a names page lists (LinkedServerPage.NAMES_PER_PAGE, 50), keyed so their order is theirs.
        List<SharedRow> apps = new ArrayList<>();
        for (int at = 1; at <= 51; at++) {
            String number = String.format("%02d", at);
            apps.add(new SharedRow("app-" + number, null, "kuifje-app-" + number, "{}"));
        }
        // What the master keeps, taken through core's own keeping side from a wire that stands for Kuifje.
        PeerRecords.sync(peer, new RememberedWire(Map.of(SiteModel.MODEL_ID, List.of(
                new SharedRow("1", null, "kuifje-blog", "{}"), new SharedRow("2", null, "kuifje-shop", "{}")),
            DnsZoneModel.MODEL_ID, List.of(new SharedRow("1", null, "kuifje.example.test", "{}")),
            InstanceModel.MODEL_ID, apps,
            HostModel.MODEL_ID, List.of(new SharedRow("1", null, "kuifje-host", "{}")),
            InstanceTemplateModel.MODEL_ID, List.of(new SharedRow("1", null, "WordPress", "{}")))));
        try {
            // 1. The list shows every server's own counts: this server's read now, Kuifje's as it last said.
            navigateToApp("/admin/" + HohenheimSlugs.SERVERS);
            waitForHydration();
            assertThat(page.locator("pl-table-head[data-column='apps']").textContent()).as("step 1: Apps")
                .contains("Apps");
            assertThat(page.locator("pl-table-head[data-column='sites']").textContent()).as("step 1: Sites")
                .contains("Sites");
            Locator row = page.locator("pl-table-row").filter(new Locator.FilterOptions().setHasText("Kuifje"));
            assertThat(row.locator("pl-table-cell[data-column='apps']").textContent().trim())
                .as("step 1: Kuifje's own apps").isEqualTo("12");
            assertThat(row.locator("pl-table-cell[data-column='sites']").textContent().trim())
                .as("step 1: Kuifje's own sites").isEqualTo("6");
            for (String verb : List.of("Check now", "Remove")) {
                Locator button = row.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions()
                    .setName(verb).setExact(true));
                BoundedAssertions.assertThat(button).isVisible();
                // Both small outlined buttons (board FO119 screen 10), never Remove as plain words.
                assertThat(row.locator(".cms-row-action-lane pl-button[data-action-id]")
                    .filter(new Locator.FilterOptions().setHasText(verb)).getAttribute("variant"))
                    .as("step 1: %s is outlined", verb).isEqualTo("outline");
            }
            shoot("servers-counts");

            // 2. Its name opens its page under a trail naming the Servers cluster once: its facts, then what this
            //    server remembers of it, kind by kind in the reader's words (apps, hosts and templates, never the
            //    models' own names), the cards one under the other and how changes arrive in a line under them.
            row.getByRole(AriaRole.LINK, new Locator.GetByRoleOptions().setName("Kuifje")).first().click();
            page.waitForCondition(() -> page.url().contains("/" + HohenheimSlugs.SERVERS + "/"));
            waitForHydration();
            String serverPage = URI.create(page.url()).getPath();
            assertThat(page.locator("[data-cms-trail] pl-breadcrumb-item").allTextContents().stream()
                .map(String::trim).toList()).as("step 2: Servers once, then the server")
                .containsExactly("Servers", "Kuifje");
            Locator head = page.locator("[data-cms-record-head]");
            assertThat(head.locator("h1 [data-cms-record-state] [data-cms-health-state='ok']").textContent().trim())
                .as("step 2: its state beside its name").isEqualTo("Reachable");
            for (String verb : List.of("Check now", "Remove")) {
                BoundedAssertions.assertThat(head.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions()
                    .setName(verb).setExact(true))).isVisible();
            }
            assertThat(head.locator("[data-cms-record-overflow]").count())
                .as("step 2: Remove stands beside Check now, no More menu holds it").isZero();
            String content = page.content();
            assertThat(content).as("step 2: its facts").contains("https://kuifje.example.test")
                .contains("Managed from this server since");
            assertThat(content).as("step 2: what this server remembers").contains("What Robbedoes remembers of Kuifje")
                .contains("In step since");
            Locator kinds = page.locator("[data-hh-remembered]");
            assertThat(kindCount(kinds, "Sites")).as("step 2: the sites kept").isEqualTo("2");
            assertThat(kindCount(kinds, "DNS zones")).as("step 2: the DNS zones kept").isEqualTo("1");
            assertThat(kindCount(kinds, "Apps")).as("step 2: the apps kept").isEqualTo("51");
            assertThat(kindCount(kinds, "Hosts")).as("step 2: the hosts kept").isEqualTo("1");
            assertThat(kindCount(kinds, "Templates")).as("step 2: the templates kept").isEqualTo("1");
            assertThat(kinds.textContent()).as("step 2: no kind is named by its model").doesNotContain("Instance")
                .doesNotContain("Server");
            assertThat(kinds.locator("pl-table-row:has(pl-table-cell)").all().stream()
                .map(kind -> kind.locator("pl-table-cell").first().textContent().trim()).toList())
                .as("step 2: the kinds in the sidebar's order (Sites and apps under Apps, then Servers, Domain names,"
                    + " Configure)")
                .containsExactly("Sites", "Apps", "Hosts", "DNS zones", "Templates");
            Locator bands = page.locator(".hh-dashboard-band");
            assertThat(bands.count()).as("step 2: the facts, who sees it, the remembered card and the line under"
                + " them").isEqualTo(4);
            assertThat(bands.nth(2).boundingBox().y).as("step 2: the remembered card stands under who sees it")
                .isGreaterThanOrEqualTo(bands.nth(1).boundingBox().y + bands.nth(1).boundingBox().height);
            Locator note = page.locator(".hh-band-note");
            BoundedAssertions.assertThat(note).isVisible();
            assertThat(note.textContent()).as("step 2: how changes arrive, under the cards")
                .contains("Changes on Kuifje arrive here at once. Robbedoes also checks every minute.");
            assertThat(note.boundingBox().y).isGreaterThanOrEqualTo(bands.nth(2).boundingBox().y
                + bands.nth(2).boundingBox().height);
            assertThat(kinds.textContent()).as("step 2: never inside the card").doesNotContain("Changes on Kuifje");
            shoot("server-detail");

            // 3. A kind opens the names this server remembers of it, by code and name.
            kinds.getByRole(AriaRole.LINK, new Locator.GetByRoleOptions().setName("Sites")).click();
            Locator names = page.locator("[data-hh-remembered-names]");
            BoundedAssertions.assertThat(names).isVisible();
            assertThat(names.textContent()).as("step 3: the remembered names")
                .contains("Sites Robbedoes remembers of Kuifje").contains("kuifje-blog").contains("kuifje-shop");
            shoot("server-remembered");

            // 4. More names than a page lists: the first page holds fifty, Next page the rest.
            navigateToApp(serverPage);
            waitForHydration();
            page.locator("[data-hh-remembered]").getByRole(AriaRole.LINK,
                new Locator.GetByRoleOptions().setName("Apps").setExact(true)).click();
            BoundedAssertions.assertThat(names).containsText("Apps Robbedoes remembers of Kuifje");
            assertThat(names.textContent()).as("step 4: the first page").contains("kuifje-app-01")
                .contains("kuifje-app-50").doesNotContain("kuifje-app-51");
            // A routed pl-button is drawn as a link.
            page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Next page")).click();
            BoundedAssertions.assertThat(names).containsText("kuifje-app-51");
            assertThat(names.textContent()).as("step 4: the second page").doesNotContain("kuifje-app-01");
            assertThat(page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("Next page")).count())
                .as("step 4: the last page offers no next one").isZero();

            // 5. Kuifje was restored to an earlier state: the dashboard names it among what needs attention.
            wentBack(kuifje, SiteModel.MODEL_ID.toString());
            navigateToApp("/admin/dashboard");
            waitForHydration();
            Locator restored = page.locator(".hh-attention-item")
                .filter(new Locator.FilterOptions().setHasText("Kuifje was restored to an earlier state"));
            BoundedAssertions.assertThat(restored).isVisible();
            assertThat(restored.textContent()).as("step 5: no differences counted in this wave")
                .doesNotContain("differences");
            Locator attention = page.locator(".hh-attention").first();
            attention.scrollIntoViewIfNeeded();
            attention.screenshot(new Locator.ScreenshotOptions().setPath(OUT.resolve("attention-restored.png")));

            // 6. Its page says what differs and offers to go on, the button clear of the sentence above it and of the
            //    kinds under it. Somebody else went on meanwhile: the press says so in words, on the page.
            navigateToApp(serverPage);
            waitForHydration();
            Locator differs = page.locator("[data-hh-restored-server]");
            Locator goOn = differs.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions()
                .setName("Go on with what Kuifje has now"));
            BoundedAssertions.assertThat(goOn).isVisible();
            BoundingBox sentence = differs.locator("p").last().boundingBox();
            BoundingBox button = goOn.boundingBox();
            assertThat(button.y - sentence.y - sentence.height).as("step 6: clear of the sentence")
                .isGreaterThanOrEqualTo(BLOCK_GAP);
            assertThat(page.locator("[data-hh-remembered]").boundingBox().y - button.y - button.height)
                .as("step 6: clear of the kinds").isGreaterThanOrEqualTo(BLOCK_GAP);
            shoot("server-restored");
            wentBack(kuifje, null);
            this.goOn(goOn);
            BoundedAssertions.assertThat(page.getByText("There is nothing to decide about Kuifje now.").first())
                .isVisible();

            // 7. Pressed while it is still to decide, the page says that it is done and offers nothing more.
            wentBack(kuifje, SiteModel.MODEL_ID.toString());
            navigateToApp(serverPage);
            waitForHydration();
            this.goOn(goOn);
            BoundedAssertions.assertThat(page.getByText("This server now remembers what Kuifje has.").first())
                .isVisible();
            BoundedAssertions.assertThat(differs).hasCount(0);
        } finally {
            PeerRecords.forget(peer);
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(kuifje.get(LinkedServerModel.ID)))
                .delete();
        }
    }

    @Test
    void whoSeesAServerIsChangedOnItsPageJourney() throws Exception {
        page.setViewportSize(1440, 900);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, "Robbedoes");
        UUID keeper = TenantConduits.operatorUser().get(UserModel.ID);
        UUID roel = administrator("Roel Van Gils");
        UUID matthias = administrator("Matthias Andriessen");
        UUID server = ClusterJourneys.plant("Hohenheim 7", "https://seven.cluster.test");
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(server))
            .assign(LinkedServerModel.LAST_SEEN_AT, Now.instant()).assign(LinkedServerModel.IN_STEP_SINCE, Now.instant())
            .assign(LinkedServerModel.BUILD, LinkedServers.ownVersion()).updateAll();
        ServerPeople.change(server, TenantConduits.operator(), true, List.of(), List.of());
        String path = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SERVERS, server, RecordOverview.SLUG)
            .toUrl();
        try {
            // 1. Kept to one person: the page says so and since when, that person has no Remove, and the second
            //    administrator's list does not have the server.
            navigateToApp(path);
            waitForHydration();
            Locator card = page.locator("hh-server-people");
            BoundedAssertions.assertThat(card.locator("[data-hh-server-people]")).hasAttribute("data-hh-server-people",
                "chosen");
            assertThat(card.locator("[data-hh-server-person]").allTextContents()).as("step 1: the reader alone")
                .singleElement().asString().contains("You").contains("Administrator").doesNotContain("Remove");
            assertThat(card.textContent()).as("step 1: since when, and who hears of a change")
                .contains("Kept to you since").contains("Anyone else finds nothing of it on Robbedoes");
            assertThat(seenBy(roel)).as("step 1: the second administrator finds nothing").isFalse();
            looks("people-kept");

            // 2. Two people picked and added in one press: one change, and the second administrator finds the server.
            pick(card, roel, matthias);
            card.locator("[data-hh-server-people-add] button").click();
            BoundedAssertions.assertThat(card.locator("[data-hh-server-person]")).hasCount(3);
            assertThat(peopleOf(server)).as("step 2: the three").containsExactlyInAnyOrder(keeper, roel, matthias);
            assertThat(seenBy(roel)).as("step 2: the server appears for the second").isTrue();
            looks("people-three");
            navigateToApp("/admin/" + HohenheimSlugs.SERVERS);
            waitForHydration();
            assertThat(page.locator("[data-hh-seen-by]").textContent()).as("step 2: the list says who sees it")
                .contains("You and 2 others");
            looks("seen-by");

            // 3. Taken off with the Remove of their own row, at once: the server goes for them alone.
            navigateToApp(path);
            waitForHydration();
            card.locator("[data-hh-server-person='" + roel + "'] [data-hh-server-person-remove] button").click();
            BoundedAssertions.assertThat(card.locator("[data-hh-server-person]")).hasCount(2);
            assertThat(peopleOf(server)).as("step 3: the two left").containsExactlyInAnyOrder(keeper, matthias);
            assertThat(seenBy(roel)).as("step 3: gone for the second").isFalse();

            // 4. Opened to everyone: asked first, naming who sees it from then on, and not done on Cancel.
            card.getByRole(AriaRole.RADIO, new Locator.GetByRoleOptions().setName("Everyone whose rights reach it"))
                .click();
            Locator dialog = page.locator(".pl-alertdialog-modal[data-open]");
            card.locator("[data-hh-server-people-save] button").click();
            BoundedAssertions.assertThat(dialog).containsText("Open Hohenheim 7 to everyone whose rights reach it?");
            BoundedAssertions.assertThat(dialog).containsText("Roel Van Gils sees it from now on.");
            looks("people-open-ask");
            dialog.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Cancel")).click();
            BoundedAssertions.assertThat(dialog).hasCount(0);
            assertThat(peopleOf(server)).as("step 4: Cancel leaves it").containsExactlyInAnyOrder(keeper, matthias);
            card.locator("[data-hh-server-people-save] button").click();
            dialog.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Open to everyone")).click();
            BoundedAssertions.assertThat(card.locator("[data-hh-server-people]")).hasAttribute("data-hh-server-people",
                "everyone");
            assertThat(peopleOf(server)).as("step 4: open").isNull();
            assertThat(seenBy(roel)).as("step 4: back for the second").isTrue();
            looks("people-open");

            // 5. Kept again, to two: the people are picked on the page first, nothing is written before the question
            //    is answered, and it counts who keeps seeing the server and names who stops.
            card.getByRole(AriaRole.RADIO, new Locator.GetByRoleOptions().setName("Only the people chosen here")).click();
            pick(card, roel);
            card.locator("[data-hh-server-people-add] button").click();
            BoundedAssertions.assertThat(card.locator("[data-hh-server-person-waiting]")).containsText("Roel Van Gils");
            looks("people-keep");
            assertThat(peopleOf(server)).as("step 5: nothing written yet").isNull();
            card.locator("[data-hh-server-people-save] button").click();
            BoundedAssertions.assertThat(dialog).containsText("Keep Hohenheim 7 to 2 people?");
            BoundedAssertions.assertThat(dialog).containsText("Roel Van Gils and you keep seeing Hohenheim 7.");
            BoundedAssertions.assertThat(dialog).containsText("Matthias Andriessen");
            looks("people-keep-ask");
            dialog.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Keep to these 2 people")).click();
            BoundedAssertions.assertThat(card.locator("[data-hh-server-people]")).hasAttribute("data-hh-server-people",
                "chosen");
            assertThat(peopleOf(server)).as("step 5: kept to the two").containsExactlyInAnyOrder(keeper, roel);
            assertThat(seenBy(matthias)).as("step 5: gone for who was not chosen").isFalse();
        } finally {
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(server)).delete();
        }
    }

    private static UUID administrator(String name) {
        Row made = Models.get(UserModel.class).createEmptyRow();
        made.set(UserModel.EMAIL, "sees-" + Uuids.v7() + "@hohenheim.local");
        made.set(UserModel.DISPLAY_NAME, name);
        made.set(UserModel.ENABLED, true);
        Models.get(UserModel.class).save(made);
        TenantConduits.grantOperator(made.get(UserModel.ID));
        return made.get(UserModel.ID);
    }

    /** @return whom alone the server is kept to, null for an open one */
    private static Set<UUID> peopleOf(UUID server) {
        return ServerSight.keptTo(Objects.requireNonNull(LinkedServers.byId(server)));
    }

    /** @return whether an administrator's Servers list has the server */
    private boolean seenBy(UUID account) throws Exception {
        return sendRequest(requestTo("/admin/" + HohenheimSlugs.SERVERS)
            .header("Cookie", sessionCookieHeader(sessionFor(account).token()))).body().contains("Hohenheim 7");
    }

    /** Picks people in the card's picker and closes it. */
    private void pick(Locator card, UUID... people) {
        card.locator("[data-hh-server-people-pick] .pl-select-field").click();
        for (UUID person : people) {
            page.locator("he-bottom .pl-select-popup[data-open] div[role='option'][data-value='" + person + "']").click();
        }
        page.keyboard().press("Escape");
        BoundedAssertions.assertThat(page.locator("he-bottom .pl-select-popup[data-open]")).hasCount(0);
    }

    /** The page as it stands, on a phone, on a laptop and wide, light and dark. */
    private void looks(String name) {
        for (ColorScheme scheme : List.of(ColorScheme.LIGHT, ColorScheme.DARK)) {
            page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(scheme));
            for (int width : new int[]{390, 1360, 1440}) {
                page.setViewportSize(width, 900);
                waitForPageFunction("() => document.getAnimations().every(a => a.playState !== 'running')");
                shoot(name + "-" + width + "-" + scheme.name().toLowerCase(Locale.ROOT));
            }
        }
        page.emulateMedia(new Page.EmulateMediaOptions().setColorScheme(ColorScheme.LIGHT));
    }

    /** Presses the button that goes on with what Kuifje has now, and its dialog's. */
    private void goOn(Locator button) {
        button.click();
        Locator dialog = page.locator(".pl-alertdialog-modal[data-open]");
        BoundedAssertions.assertThat(dialog)
            .containsText("What Robbedoes remembers of Kuifje becomes what Kuifje has now.");
        dialog.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Go on with what it has now")).click();
    }

    /** Stores which kinds of a linked server went back, null for none. */
    private static void wentBack(Row server, String kinds) {
        Models.get(LinkedServerModel.class).find()
            .where(LinkedServerModel.ID.eq(server.get(LinkedServerModel.ID)))
            .assign(LinkedServerModel.WENT_BACK, kinds).updateAll();
    }

    /** @return the count the remembered kinds' table shows beside one kind */
    private static String kindCount(Locator kinds, String kind) {
        return kinds.locator("pl-table-row").filter(new Locator.FilterOptions().setHasText(kind))
            .locator("pl-table-cell").nth(1).textContent().trim();
    }

    private void shoot(String name) {
        page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve(name + ".png")).setFullPage(true));
    }

    /** A wire that stands for a linked server holding these rows, each kind at generation 1. */
    private record RememberedWire(Map<Identifier, List<SharedRow>> held) implements PeerWire {

        @Override
        public Map<Identifier, Long> generations() {
            Map<Identifier, Long> generations = new LinkedHashMap<>();
            this.held.keySet().forEach(model -> generations.put(model, 1L));
            return generations;
        }

        @Override
        public SharedRowsPage rows(Identifier model, String after, int limit) {
            return new SharedRowsPage(1L, 1L, this.held.getOrDefault(model, List.of()), null);
        }
    }
}
