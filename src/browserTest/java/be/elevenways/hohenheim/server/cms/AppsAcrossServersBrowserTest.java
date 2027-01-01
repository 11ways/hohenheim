package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.CertCoverage;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.cluster.LinkFailure;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceVariableOperations;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.instance.InstanceBackupOperations;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteRedirectModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.site.SiteHostnamesCell;
import be.elevenways.hohenheim.site.SiteTls;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.AuthEndpoints;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.cms.common.resource.HealthTone;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.common.orm.datasource.StoredDocumentValues;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.hohenheim.server.cluster.ClusterRecords;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.instance.WorkspaceKind;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.testsupport.browser.BoundedAssertions;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.server.panel.PlacedCreateWrites;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.PeerRecordModel;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.security.SecureTokens;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The master's Apps list in the browser with linked servers, one answering and two silent: every server's apps in one
 * list under a Hohenheim column and a count line, the silent servers' receding under the notice over the rows, and the
 * Hohenheim filter offering every server, this one first, uncounted, a silent one in the board's words. Their sites and
 * stacks, no apps since board FO137, stand on the Sites and Stacks lists, opening their pages there.
 *
 * AIDEV-NOTE: it writes the list, the list with its Server filter open, a linked server's app page and a silent
 * server's, to build/apps-across-servers-screenshots:
 * the evidence a landing compares with board FO119's Apps screens. The linked servers' told states are the master's own
 * app's facts under other names, kept as the master's sync keeps them, so every cell is drawn from real copy.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class AppsAcrossServersBrowserTest extends HohenheimTestBase {

    /** Relative to the gradle test worker's working directory, the project root. */
    private static final Path OUT = Paths.get("build", "apps-across-servers-screenshots");

    @Test
    void everyServersAppsStandInOneListJourney() {
        page.setViewportSize(1440, 900);
        String nameBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Cluster.NAME);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, "Robbedoes");
        List<UUID> servers = new ArrayList<>();
        Row site = ownSite("robbedoes-blog");
        Row ownApp = ownWorkload("robbedoes-api");
        try {
            // 1. Kuifje answers and told two apps, a site of its own and a stack; Gaston stopped answering a moment ago
            //    and told an app and a site; Haddock last answered three days ago and told the same.
            UUID kuifje = server("Kuifje", Now.instant(), null);
            UUID gaston = server("Gaston", Now.instant().minusSeconds(60), LinkFailure.UNREACHABLE);
            UUID haddock = server("Haddock", Now.instant().minus(Duration.ofDays(3)), LinkFailure.UNREACHABLE);
            servers.add(kuifje);
            servers.add(gaston);
            servers.add(haddock);
            AppFacts ownSiteFacts = AppDirectory.operatorFacts().stream()
                .filter(facts -> "robbedoes-blog".equals(facts.name())).findFirst().orElseThrow();
            AppFacts own = AppDirectory.operatorFacts().stream().filter(facts -> "robbedoes-api".equals(facts.name()))
                .findFirst().orElseThrow();
            // kuifje-shop's main address is the one Kuifje's own page marks (the told primary), not the first kept: a
            // site of its own, whose page reads what Kuifje told of it, never an app of the Apps list (board FO137).
            keep(kuifje, new AppFacts(ownSiteFacts.source(), 101, "kuifje-shop", ownSiteFacts.kind(), null, null,
                new SiteHostnamesCell("shop.kuifje.test", 1), ownSiteFacts.host(), ownSiteFacts.https(),
                ownSiteFacts.health(), ownSiteFacts.started(), "https://shop.kuifje.test"));
            told(kuifje, own, 102, "kuifje-wiki");
            told(gaston, own, 202, "gaston-worker");
            told(gaston, ownSiteFacts, 201, "gaston-forum");
            told(haddock, own, 302, "haddock-wiki");
            told(haddock, ownSiteFacts, 301, "haddock-docs");
            AppFacts workload = new AppFacts(AppDirectory.Source.WORKLOAD, 103, "kuifje-api",
                InstanceModel.KIND.getValues().get("hohenheim:docker_container").getLabel(), own.madeFrom(),
                own.madeFromNote(), own.address(), "kuifje", own.https(), own.health(),
                Now.instant().minus(Duration.ofHours(2)));
            keep(kuifje, workload);
            // The records the apps, sites and stacks are made of, as the master keeps them: each page opens on them.
            heldWorkload(kuifje, 103, "kuifje-api");
            heldEstate(kuifje, 101, "kuifje-shop", "shop.kuifje.test", "kuifje-shop.example");
            heldEstate(gaston, 201, "gaston-forum", "forum.gaston.test");
            heldEstate(haddock, 301, "haddock-docs", "docs.haddock.test");
            heldStack(kuifje, 104, "kuifje-stack", own);

            // 2. One list of apps: the master's app and the servers' apps, each under its Hohenheim's name, what each
            //    is made from in its own column; a site of its own and a stack are no apps and have no row.
            navigateToApp("/admin/" + HohenheimSlugs.APPS);
            waitForHydration();
            Locator rows = page.locator("pl-table-body pl-table-row");
            for (String[] app : new String[][] {{"robbedoes-api", "Robbedoes"}, {"kuifje-api", "Kuifje"},
                    {"kuifje-wiki", "Kuifje"}, {"gaston-worker", "Gaston"}}) {
                Locator row = rows.filter(new Locator.FilterOptions().setHasText(app[0]));
                BoundedAssertions.assertThat(row).isVisible();
                assertThat(row.locator("pl-table-cell[data-column='server']").textContent().trim())
                    .as("step 2: %s under its Hohenheim", app[0]).isEqualTo(app[1]);
            }
            assertThat(page.locator("pl-table-head[data-column='server']").textContent())
                .as("step 2: the column names the Hohenheim").contains("Hohenheim");
            assertThat(rows.filter(new Locator.FilterOptions().setHasText("robbedoes-api"))
                .locator("pl-table-cell[data-column='made_from']").textContent())
                .as("step 2: made from its image, Docker beside it").contains("Image alpine").contains("Docker");
            for (String notAnApp : List.of("robbedoes-blog", "kuifje-shop", "gaston-forum", "kuifje-stack")) {
                assertThat(rows.filter(new Locator.FilterOptions().setHasText(notAnApp)).count())
                    .as("step 2: %s is no app", notAnApp).isZero();
            }

            // 3. The silent servers' apps recede, drawing no state glyph; an answering server's do not. When each
            //    server was last seen is said by the notice (step 4) and by the Sites list's rows (step 8).
            Locator silent = rows.filter(new Locator.FilterOptions().setHasText("gaston-worker"));
            assertThat(silent.getAttribute("inactive")).as("step 3: the silent server's row recedes").isNotNull();
            assertThat(silent.locator("pl-state-glyph").count()).as("step 3: no state glyph").isZero();
            assertThat(rows.filter(new Locator.FilterOptions().setHasText("kuifje-api")).getAttribute("inactive"))
                .as("step 3: an answering server's row does not").isNull();

            // 4. The notice stands over the rows, not above the heading, and the count line says what the list holds.
            assertThat(page.locator("[data-cms-list-card-notice]").textContent())
                .as("step 4: the notice over the rows").containsPattern("Gaston does not answer since \\d{1,2}:\\d{2}")
                .contains("Haddock does not answer since");
            assertThat(page.locator("[data-cms-list-notice]").textContent().trim()).as("step 4: none above the heading")
                .isEmpty();
            assertThat(page.locator("[data-cms-list-tool-note]").textContent().trim()).as("step 4: the count line")
                .matches("\\d+ apps on 4 Hohenheims");
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("apps-across-servers.png"))
                .setFullPage(true));
            shots("v3-apps-list");
            // 4a. An app with two addresses whose row ends in its fix: the count stands beside the address, and the
            //     button ends where a data cell's words would, not at the table's edge.
            Row shop = ownWorkload("robbedoes-shop");
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(shop.get(InstanceModel.ID)))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED).bypassBehaviours().updateAll();
            Row shopSite = ProxyTestSupport.setupInstanceSite("robbedoes-shop", "robbedoes-shop",
                shop.get(InstanceModel.ID));
            try {
                for (String hostname : List.of("shop.robbedoes.test", "www.shop.robbedoes.test")) {
                    Row domain = Models.get(SiteDomainModel.class).createEmptyRow();
                    domain.set(SiteDomainModel.SITE_ID, shopSite.get(SiteModel.ID));
                    domain.set(SiteDomainModel.HOSTNAME, hostname);
                    domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
                    Models.get(SiteDomainModel.class).save(domain);
                }
                navigateToApp("/admin/" + HohenheimSlugs.APPS);
                waitForHydration();
                Locator shopRow = rows.filter(new Locator.FilterOptions().setHasText("robbedoes-shop"));
                assertThat(shopRow.locator(".hh-site-hostnames").textContent().replaceAll("\\s+", " ").strip())
                    .as("step 4a: one address and how many more").matches("shop\\.robbedoes\\.test ?\\+1");
                shots("v3-apps-list-buttons");
                assertThat(((Number) shopRow.evaluate("row => row.querySelector('.hh-site-hostnames pl-badge')"
                    + ".getBoundingClientRect().left - row.querySelector('.hh-site-hostnames > span')"
                    + ".getBoundingClientRect().right")).doubleValue()).as("step 4a: the count beside the address")
                    .isBetween(3.0, 12.0);
                assertThat(((Number) shopRow.evaluate("row => row.getBoundingClientRect().right"
                    + " - row.querySelector('[data-cms-health-fix] pl-button').getBoundingClientRect().right"
                    + " - parseFloat(getComputedStyle(row.querySelector('pl-table-cell[data-column=made_from]'))"
                    + ".paddingRight)")).doubleValue()).as("step 4a: THE ASSERTION -- the button's room to the edge")
                    .isBetween(-1.5, 1.5);
                // 4aa. On the list of instances every row has a menu beside its buttons, and each opens whole where the
                //      window has room for it, though the other rows end in submit buttons of their own.
                page.setViewportSize(1440, 1600);
                navigateToApp("/admin/" + HohenheimSlugs.INSTANCES);
                waitForHydration();
                Locator menus = rows.locator(".cms-row-action-more pl-dropdown-menu-trigger");
                assertThat(menus.count()).as("step 4aa: rows with a menu").isGreaterThan(1);
                for (int at = 0; at < menus.count(); at++) {
                    menus.nth(at).click();
                    Locator menu = page.locator(".pl-dropdown-menu-content__popup:visible");
                    BoundedAssertions.assertThat(menu.locator(".cms-menu-action").first()).isVisible();
                    waitForReactiveIdle();
                    page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("apps-row-menu-" + at + ".png")));
                    assertThat(((Number) menu.evaluate("menu => Math.max(...[menu, ...menu.querySelectorAll('*')]"
                        + ".filter(part => ['auto', 'scroll'].includes(getComputedStyle(part).overflowY))"
                        + ".map(part => part.scrollHeight - part.clientHeight), 0)")).intValue())
                        .as("step 4aa: THE ASSERTION -- nothing of menu %d is scrolled out of sight", at)
                        .isLessThanOrEqualTo(1);
                    page.keyboard().press("Escape");
                    BoundedAssertions.assertThat(menu).hasCount(0);
                }
                page.setViewportSize(1440, 900);
            } finally {
                HardDeletes.row(Models.get(SiteModel.class), shopSite);
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(shop.get(InstanceModel.ID))).delete();
            }
            // 4b. The dashboard's Apps tile counts this server's apps, the list's own share of that count line, and
            //     says so in words while the list holds the linked servers' too: one fact, from the list's one home.
            int ownApps = AppDirectory.read(Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN)),
                TenantConduits.operator()).size();
            navigateToApp("/" + HohenheimSlugs.ADMIN);
            waitForHydration();
            Locator tile = page.locator("[data-hh-stat='apps']");
            BoundedAssertions.assertThat(tile).isVisible();
            assertThat(tile.innerText()).as("step 4b: THE ASSERTION -- this server's apps, said to be this server's")
                .contains("Apps on Robbedoes").contains(String.valueOf(ownApps));
            shots("v3-dashboard");
            navigateToApp("/admin/" + HohenheimSlugs.APPS);
            waitForHydration();

            // 5. The filters as board FO137 draws them, Made from first; the Hohenheim filter, after the others,
            //    offers every server uncounted, this one first, a silent one as the board words it.
            click("[data-cms-filter-toggle]");
            assertThat(page.locator("[data-cms-filter-bar] .cms-filter-field[data-filter-name]").evaluateAll(
                "fields => fields.map(field => field.dataset.filterName)")).as("step 5: Made from, Server, State,"
                + " Hohenheim").isEqualTo(List.of("made_from", "host", "state", "server"));
            Locator filter = page.locator("[data-cms-filter-bar] [data-filter-name='server'] pl-select");
            BoundedAssertions.assertThat(filter).isVisible();
            waitForReactiveIdle();
            filter.click();
            Locator options = page.getByRole(AriaRole.OPTION);
            BoundedAssertions.assertThat(options.filter(new Locator.FilterOptions()
                .setHasText("Gaston, does not answer"))).isVisible();
            assertThat(options.allTextContents().stream().map(String::trim).toList()).as("step 5: every server")
                .containsExactly("All servers", "Robbedoes", "Gaston, does not answer", "Haddock, does not answer",
                    "Kuifje");
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("apps-server-filter.png"))
                .setFullPage(true));

            // 6. A linked server's workload opens the SAME page a workload of this server opens, under the key the
            //    master keeps it by, drawn from what its server told and what the master keeps of it: its name, kind,
            //    host and server, the tabs that still wait named from its own tabs, its power verbs (they run where it
            //    lives).
            String heldWorkloadPage = "/admin/" + HohenheimSlugs.INSTANCES + "/" + peerOf(kuifje) + "-103";
            navigateToApp(heldWorkloadPage + "/page/" + RecordOverview.SLUG);
            waitForHydration();
            String held = page.locator("body").textContent();
            assertThat(held).as("step 6: Kuifje's workload by its told facts").contains("kuifje-api")
                .contains("Kuifje").contains("kuifje").contains("Restart")
                .contains("and History wait").doesNotContain("Access wait").doesNotContain("Console, logs, files");
            //    Who reaches it, as board FO119 draws it: the path its site protects by the list Kuifje keeps (its one
            //    network rule, as Kuifje keeps it), and everything else open to anyone; no door to this server's pages.
            String main = page.locator("main").innerText();
            assertThat(main).as("step 6: who reaches it, from Kuifje's kept paths and lists").contains("/admin")
                .contains("1 rule").contains("Everything else").contains("Anyone who has the address can open")
                .doesNotContain("Protect a path");
            //    Resources: its live gauges, the disk Kuifje measured and its volume against its limit; Details: its
            //    database by the name Kuifje shows and its last backup, as Kuifje keeps them.
            assertThat(main).as("step 6: the kept disk, volume, database and backup").contains("Volume uploads")
                .contains("kuifje-api-db (").contains("Last one");
            //    Its tabs: the overview, the live Stats Kuifje streams, and the Variables, Volumes, Databases,
            //    Backups and Provisioning Kuifje keeps of it, Access, since who may do what with it is said here, and
            //    the Move tab, which says a move between Kuifje's hosts is made on
            //    Kuifje's own panel and offers the move to another server (InstanceMigratePage.servesHeld); no tab that
            //    shows what only runs on Kuifje (deploys, console, files, history).
            Object linked = page.locator("a[href*='" + heldWorkloadPage + "/page/']").evaluateAll(
                "links => [...new Set(links.map(link => link.getAttribute('href').split('/page/')[1]"
                    + ".split(/[?#]/)[0]))]");
            assertThat(linked).as("step 6: the page's tab links read").isInstanceOf(List.class);
            assertThat(((List<?>) linked).stream().map(String::valueOf).toList())
                .as("step 6: the served tabs and no other").containsExactlyInAnyOrder(RecordOverview.SLUG,
                    HohenheimSlugs.Tab.STATS, HohenheimSlugs.Tab.VARIABLES, HohenheimSlugs.Tab.VOLUMES, HohenheimSlugs.Tab.DATABASES,
                    HohenheimSlugs.Tab.BACKUPS, HohenheimSlugs.Tab.PROVISIONING, HohenheimSlugs.Tab.MIGRATE,
                    AuthEndpoints.RECORD_ACCESS_SLUG);
            shots("held-app-page");
            assertThat(page.navigate(baseUrl() + heldWorkloadPage + "/page/" + HohenheimSlugs.Tab.CONSOLE).status())
                .as("step 6: a tab of what runs on Kuifje is not served").isEqualTo(404);
            //    Stats opens Kuifje's live readings by the app's key among every server's (relayed from Kuifje).
            navigateToApp(heldWorkloadPage + "/page/" + HohenheimSlugs.Tab.STATS);
            waitForHydration();
            assertThat(page.locator("hh-usage[data-hh-app-usage]").count()).as("step 6: Kuifje's running app's part")
                .isEqualTo(1);
            assertThat(page.content()).as("step 6: they follow Kuifje's app by its key")
                .contains(peerOf(kuifje) + "-103");
            shots("held-app-stats");
            //    Volumes and Databases list what Kuifje keeps of the app, under no Server column, offering no add.
            for (String[] tab : new String[][] {{HohenheimSlugs.Tab.VOLUMES, "uploads", "held-app-volumes"},
                    {HohenheimSlugs.Tab.DATABASES, "kuifje-api-db", "held-app-databases"}}) {
                navigateToApp(heldWorkloadPage + "/page/" + tab[0]);
                waitForHydration();
                BoundedAssertions.assertThat(page.locator("pl-table-body pl-table-row")
                    .filter(new Locator.FilterOptions().setHasText(tab[1]))).isVisible();
                assertThat(page.locator("pl-table-cell[data-column='server']").count())
                    .as("step 6: %s under no Server column", tab[0]).isZero();
                assertThat(page.locator("main a[href*='/create']").count()).as("step 6: no add on Kuifje's app")
                    .isZero();
                shots(tab[2]);
            }
            //    Backups lists the backup Kuifje keeps of the app, under no Server column, and only that section: its
            //    snapshots and schedules are no kinds this server keeps. Its row's Restore, opened, offers Restore in
            //    place, which runs on Kuifje as Kuifje tells it offers it, and never Restore as a new app, which would
            //    run here on a backup this server does not hold; posted anyway, that one is refused as no backup here.
            String restores = openedRowMenuButton(heldWorkloadPage + "/page/" + HohenheimSlugs.Tab.BACKUPS, null);
            assertThat(page.locator("pl-table-body pl-table-row").count()).as("step 6: Kuifje's one backup")
                .isEqualTo(1);
            assertThat(page.locator("pl-table-cell[data-column='server']").count())
                .as("step 6: backups under no Server column").isZero();
            assertThat(restores).as("step 6: the opened Restore: restore in place, carried to Kuifje, alone")
                .contains("data-action-id=\"" + InstanceBackupOperations.RESTORE_BACKUP_IN_PLACE.id() + "\"")
                .doesNotContain("data-action-id=\"" + InstanceBackupOperations.RESTORE_BACKUP.id() + "\"");
            assertThat(page.content()).as("step 6: no snapshots section")
                .doesNotContain("/" + HohenheimSlugs.INSTANCE_SNAPSHOTS);
            PanelResourceCalls.Answer restoredHere = PanelResourceCalls.invoke(HohenheimSlugs.ADMIN,
                HohenheimSlugs.INSTANCE_BACKUPS, InstanceBackupOperations.RESTORE_BACKUP.id(), peerOf(kuifje) + "-515",
                Map.of(), CmsConfirmation.PLAIN_PROOF, TenantConduits.operator());
            assertThat(restoredHere.result()).as("step 6: Restore as a new app, posted on Kuifje's backup, runs not")
                .isNull();
            assertThat(restoredHere.status()).as("step 6: it is refused as no backup here").isEqualTo(404);
            shots("held-app-backups");
            //    Variables lists what Kuifje keeps of the app: a plain value as kept, a secret one's never (it never left
            //    Kuifje). Kuifje, of a build that told no offer to set one, gets the list alone: no button, no error.
            String heldVariables = heldWorkloadPage + "/page/" + HohenheimSlugs.Tab.VARIABLES;
            assertThat(page.navigate(baseUrl() + heldVariables).status()).as("step 6: an older server's app")
                .isEqualTo(200);
            waitForHydration();
            assertThat(page.locator("[data-hh-app-variables]").innerText()).as("step 6: Kuifje's kept variables")
                .contains("APP_MODE").contains("production").contains("API_TOKEN").contains("Not shown");
            assertThat(page.locator("[data-hh-app-variables] pl-card button").count())
                .as("step 6: an older server: no button on its variables").isZero();
            //    Told of a build that knows it, each line offers its own presses; Replace asks the value alone.
            tellsVariableOffers(kuifje, 103);
            page.setViewportSize(1280, 900);
            navigateToApp(heldVariables);
            waitForHydration();
            assertThat(page.locator("[data-hh-app-variable='variable:APP_MODE'] button").allTextContents().stream()
                .map(String::trim).toList()).as("step 6: a plain one").containsExactly("Change", "Remove");
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("held-app-variables-1280.png")));
            //    On a phone each variable is a card of its own: no button of one runs off the screen.
            page.setViewportSize(390, 844);
            page.waitForFunction("() => { const all = [...document.querySelectorAll('[data-hh-app-variable] button')];"
                + " return all.length > 0 && all.every(b => b.getBoundingClientRect().right <= innerWidth); }");
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("held-app-variables-390.png")));
            page.setViewportSize(1280, 900);
            page.locator("[data-hh-app-variable='variable:API_TOKEN'] button").first().click();
            BoundedAssertions.assertThat(page.locator("textarea[name='secret_value']")).isVisible();
            Locator replace = page.locator(".pl-alertdialog-modal[data-open]");
            assertThat(replace.innerText()).as("step 6: the dialog names it").contains("Replace the secret API_TOKEN");
            assertThat(replace.locator("[name='key']:visible, [name='kind']:visible, [name='plain_value']:visible")
                .count()).as("step 6: the secret alone is asked").isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("held-app-variables-replace-1280.png")));
            //    This server's own app draws the same tab over its own rows and the names its settings hold.
            navigateToApp("/admin/" + HohenheimSlugs.INSTANCES + "/" + ownApp.get(InstanceModel.ID) + "/page/"
                + HohenheimSlugs.Tab.VARIABLES);
            waitForHydration();
            assertThat(page.locator("[data-hh-app-variable='setting:LOG_LEVEL']").innerText())
                .as("step 6: a setting its variable overrides").contains("Set in the app's settings")
                .contains("the variable LOG_LEVEL above counts");
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("local-app-variables-1280.png")));
            page.locator("[data-hh-app-variable-set] button").first().click();
            BoundedAssertions.assertThat(page.locator("input[name='key']")).isVisible();
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("local-app-variables-set-1280.png")));
            //    Provisioning shows the template and config file Kuifje keeps of the app; nothing to add or edit here.
            navigateToApp(heldWorkloadPage + "/page/" + HohenheimSlugs.Tab.PROVISIONING);
            waitForHydration();
            String provisioning = page.locator("main").innerText();
            assertThat(provisioning).as("step 6: Kuifje's kept provisioning").contains("kuifje-template")
                .contains("/srv/app.conf").doesNotContain("API_TOKEN");
            assertThat(page.locator("main a[href*='/create']").count()).as("step 6: no add on Kuifje's app")
                .isZero();
            assertThat(page.locator("main a[href*='/" + HohenheimSlugs.INSTANCE_FILES + "/']").count())
                .as("step 6: Kuifje's file opens no editor here").isZero();
            shots("held-app-provisioning");
            page.setViewportSize(1440, 900);
            //    This server's own workload opens the same page, for the board's comparison of the two.
            navigateToApp("/admin/" + HohenheimSlugs.INSTANCES + "/" + ownApp.get(InstanceModel.ID) + "/page/"
                + RecordOverview.SLUG);
            waitForHydration();
            assertThat(page.locator("body").textContent()).as("step 6: this server's workload")
                .contains("robbedoes-api");
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("local-app-page.png")).setFullPage(true));
            //    A linked server's website opens the page this server's website opens, and this server's own beside it:
            //    its Addresses card lists the address Kuifje keeps of it, with what HTTPS gives it as Kuifje told, and
            //    Open site goes where Kuifje says visitors reach it.
            navigateToApp("/admin/" + HohenheimSlugs.SITES + "/" + peerOf(kuifje) + "-101/page/" + RecordOverview.SLUG);
            waitForHydration();
            assertThat(page.locator("body").textContent()).as("step 6: Kuifje's website").contains("kuifje-shop")
                .contains("Kuifje");
            Locator addressesCard = page.locator("main").getByText("shop.kuifje.test");
            BoundedAssertions.assertThat(addressesCard.first()).isVisible();
            assertThat(page.locator("main [href='https://shop.kuifje.test']").count())
                .as("step 6: Open site goes where Kuifje says").isPositive();
            assertThat(page.locator("[data-app-address='shop.kuifje.test'] pl-list-item-meta").textContent())
                .as("step 6: the main address is the one Kuifje marks").contains("Main address");
            assertThat(page.locator("[data-app-address='kuifje-shop.example']").textContent())
                .as("step 6: not the first one kept").doesNotContain("Main address");
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("held-website-page.png"))
                .setFullPage(true));
            //    Its Addresses tab lists the address Kuifje keeps of it, under no Server column, offering no add.
            navigateToApp("/admin/" + HohenheimSlugs.SITES + "/" + peerOf(kuifje) + "-101/page/"
                + SiteParts.DOMAINS_TAB);
            waitForHydration();
            Locator heldAddress = page.locator("pl-table-body pl-table-row")
                .filter(new Locator.FilterOptions().setHasText("shop.kuifje.test"));
            BoundedAssertions.assertThat(heldAddress).isVisible();
            assertThat(heldAddress.locator("pl-table-cell[data-column='hostname']").count())
                .as("step 6: the row draws its address cell").isEqualTo(1);
            assertThat(page.locator("pl-table-cell[data-column='server']").count()).as("step 6: no Server column")
                .isZero();
            assertThat(page.locator("a[href*='/" + HohenheimSlugs.DOMAINS + "/create']").count())
                .as("step 6: no add on Kuifje's site").isZero();
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("held-website-addresses.png"))
                .setFullPage(true));
            //    Its Redirects tab lists the redirect Kuifje keeps of it, under no Server column, offering no add; the
            //    band names only the site's tabs that still wait.
            navigateToApp("/admin/" + HohenheimSlugs.SITES + "/" + peerOf(kuifje) + "-101/page/"
                + HohenheimSlugs.REDIRECTS);
            waitForHydration();
            BoundedAssertions.assertThat(page.locator("pl-table-body pl-table-row")
                .filter(new Locator.FilterOptions().setHasText("/old-shop"))).isVisible();
            assertThat(page.locator("pl-table-cell[data-column='server']").count()).as("step 6: no Server column")
                .isZero();
            assertThat(page.locator("a[href*='/" + HohenheimSlugs.REDIRECTS + "/create']").count())
                .as("step 6: no add on Kuifje's site").isZero();
            shots("held-website-redirects");
            navigateToApp("/admin/" + HohenheimSlugs.SITES + "/" + peerOf(kuifje) + "-101/page/"
                + RecordOverview.SLUG);
            waitForHydration();
            assertThat(page.locator("main").innerText()).as("step 6: the site's waiting tabs, named from its tabs")
                .contains("Protection, Traffic, Access log, "
                    + TenantConduits.operator().text(CmsMicrocopy.of("revisions")) + " and History wait")
                .doesNotContain("Console");
            //    A linked server's stack opens the page this server's stacks open, on its Overview: what Kuifje told,
            //    and the Deploy Kuifje tells it offers.
            navigateToApp("/admin/" + HohenheimSlugs.STACKS + "/" + peerOf(kuifje) + "-104/page/"
                + RecordOverview.SLUG);
            waitForHydration();
            assertThat(page.locator("main").innerText()).as("step 6: Kuifje's stack").contains("kuifje-stack")
                .contains("Kuifje").contains("Deploy");
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("held-stack-page.png"))
                .setFullPage(true));
            navigateToApp("/admin/" + HohenheimSlugs.SITES + "/" + site.get(SiteModel.ID) + "/page/"
                + RecordOverview.SLUG);
            waitForHydration();
            assertThat(page.locator("body").textContent()).as("step 6: this server's website").contains("robbedoes-blog");
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("local-website-page.png"))
                .setFullPage(true));

            // 7. A silent server's app page says once since when it does not answer, offers Try again (its link's
            //    re-check), shows what this server remembers of the app, and opens no tab but its Overview.
            String silentBase = "/admin/" + HohenheimSlugs.SITES + "/" + peerOf(gaston) + "-201";
            navigateToApp(silentBase + "/page/" + RecordOverview.SLUG);
            waitForHydration();
            String silentPage = page.locator("main").innerText();
            assertThat(silentPage).as("step 7: the silent server's app page")
                .containsPattern("Gaston does not answer since \\d{1,2}:\\d{2}")
                .contains("Nothing can be changed until Gaston answers.").contains("What Robbedoes remembers")
                .contains("Try again").doesNotContain("Check now").contains("forum.gaston.test");
            assertThat(silentPage.split("does not answer", -1).length - 1).as("step 7: said once").isEqualTo(1);
            Object silentTabs = page.locator("a[href*='" + silentBase + "/page/']").evaluateAll(
                "links => [...new Set(links.map(link => link.getAttribute('href').split('/page/')[1]"
                    + ".split(/[?#]/)[0]))]");
            assertThat(((List<?>) silentTabs).stream().map(String::valueOf).toList())
                .as("step 7: its Addresses tab is not offered while Gaston is silent").isSubsetOf(RecordOverview.SLUG);
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("held-app-silent.png"))
                .setFullPage(true));
            //    Its own address, a link opened before the silence or a bookmark, says who does not answer and leads to
            //    the app's overview, which still opens. Red before: 404, "Page not found".
            assertThat(page.navigate(baseUrl() + silentBase + "/page/" + SiteParts.DOMAINS_TAB).status())
                .as("step 7: THE ASSERTION, not available now, never not found").isEqualTo(503);
            String unanswered = page.locator("main").innerText();
            assertThat(unanswered).as("step 7: in words, by the server's name").contains("Gaston does not answer now")
                .contains("It opens again as soon as Gaston answers").doesNotContain("Page not found")
                .doesNotContain("Something went wrong").doesNotContain("forum.gaston.test");
            assertThat(page.locator("main [href*='" + silentBase + "/page/" + RecordOverview.SLUG + "']").count())
                .as("step 7: leading to what opens").isPositive();
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve("held-tab-silent.png"))
                .setFullPage(true));
            //    A tab that never shows a linked server's things, one that does not exist and one of a site nobody
            //    keeps stay "Page not found", naming no server.
            for (String absent : List.of(silentBase + "/page/" + HohenheimSlugs.Tab.TRAFFIC, silentBase
                    + "/page/nowhere", "/admin/" + HohenheimSlugs.SITES + "/" + peerOf(gaston) + "-999/page/"
                    + SiteParts.DOMAINS_TAB)) {
                assertThat(page.navigate(baseUrl() + absent).status()).as("step 7: %s", absent).isEqualTo(404);
                assertThat(page.locator("main").innerText()).as("step 7: %s tells nothing", absent)
                    .doesNotContain("Gaston");
            }

            // 8. The Sites, Addresses and Certificates lists hold Kuifje's and Gaston's beside this server's, drawn by
            //    this server's cells from their records and told state, under their server's name; Gaston's recede
            //    with when it was last seen, under the list's notice in its own words; none draws a selection box.
            //    (Kuifje's kuifje-shop and Gaston's gaston-forum, kept in step 1.)
            String[][] lists = {{HohenheimSlugs.SITES, "name", "kuifje-shop", "gaston-forum", "Its sites are shown"},
                {HohenheimSlugs.DOMAINS, "hostname", "shop.kuifje.test", "forum.gaston.test",
                    "Its addresses are shown"},
                {HohenheimSlugs.CERTIFICATES, "nice_name", "kuifje-shop-cert", "gaston-forum-cert",
                    "Its certificates are shown"}};
            for (String[] list : lists) {
                navigateToApp("/admin/" + list[0]);
                waitForHydration();
                Locator listed = page.locator("pl-table-body pl-table-row");
                if (HohenheimSlugs.SITES.equals(list[0])) {
                    BoundedAssertions.assertThat(listed.filter(new Locator.FilterOptions()
                        .setHasText("robbedoes-blog"))).isVisible();
                    //    A site is no app since board FO137: this list is where a linked server's are reached, each
                    //    opening its page here; a silent server's say when it was last seen as a plain line, the
                    //    time alone today, the day with it before.
                    assertThat(listed.filter(new Locator.FilterOptions().setHasText("kuifje-shop"))
                        .locator("a[href*='/" + HohenheimSlugs.SITES + "/" + peerOf(kuifje) + "-101/']").count())
                        .as("step 8: Kuifje's site opens its page here").isPositive();
                    Locator seen = listed.filter(new Locator.FilterOptions().setHasText("gaston-forum"))
                        .locator("pl-table-cell[data-column='tls']");
                    assertThat(seen.textContent().trim()).as("step 8: seen today, the time alone")
                        .matches("Last seen \\d{1,2}:\\d{2}( [AP]M)?");
                    assertThat(seen.locator("pl-badge").count()).as("step 8: a plain line, no badge").isZero();
                    assertThat(listed.filter(new Locator.FilterOptions().setHasText("haddock-docs"))
                        .locator("pl-table-cell[data-column='tls']").textContent().trim())
                        .as("step 8: seen before today, the day with the time").startsWith("Last seen ")
                        .doesNotMatch("Last seen \\d{1,2}:\\d{2}( [AP]M)?");
                }
                Locator answering = listed.filter(new Locator.FilterOptions().setHasText(list[2]));
                BoundedAssertions.assertThat(answering).isVisible();
                assertThat(answering.locator("pl-table-cell[data-column='server']").textContent().trim())
                    .as("step 8: %s under Kuifje", list[2]).isEqualTo("Kuifje");
                assertThat(answering.getAttribute("inactive")).as("step 8: %s does not recede", list[2]).isNull();
                assertThat(answering.locator("pl-table-select-row").count()).as("step 8: %s draws no box", list[2])
                    .isZero();
                Locator receding = listed.filter(new Locator.FilterOptions().setHasText(list[3]));
                assertThat(receding.getAttribute("inactive")).as("step 8: %s recedes", list[3]).isNotNull();
                assertThat(receding.textContent()).as("step 8: %s says when Gaston was last seen", list[3])
                    .contains("Last seen");
                assertThat(page.locator("[data-cms-list-card-notice]").textContent())
                    .as("step 8: the %s notice", list[0]).contains("Gaston does not answer since").contains(list[4]);
                page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve(list[0] + "-across-servers.png"))
                    .setFullPage(true));
            }
            //    The Stacks list holds Kuifje's stack beside this server's, under Kuifje's name, its row opening the
            //    page step 6 drew: a stack is what its services are made from, no app of the Apps list.
            navigateToApp("/admin/" + HohenheimSlugs.STACKS);
            waitForHydration();
            Locator heldStackRow = page.locator("pl-table-body pl-table-row")
                .filter(new Locator.FilterOptions().setHasText("kuifje-stack"));
            BoundedAssertions.assertThat(heldStackRow).isVisible();
            assertThat(heldStackRow.locator("pl-table-cell[data-column='server']").textContent().trim())
                .as("step 8: Kuifje's stack under Kuifje").isEqualTo("Kuifje");
            assertThat(heldStackRow.locator("a[href*='/" + HohenheimSlugs.STACKS + "/" + peerOf(kuifje) + "-104/']")
                .count()).as("step 8: its row opens its page here").isPositive();
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve(HohenheimSlugs.STACKS
                + "-across-servers.png")).setFullPage(true));

            // 9. Each list stays open while Kuifje tells of a new site, its address and its certificate: the new
            //    thing joins the open list by itself, no reload.
            String[][] told = {{HohenheimSlugs.SITES, "kuifje-news"}, {HohenheimSlugs.DOMAINS, "mail.kuifje.test"},
                {HohenheimSlugs.CERTIFICATES, "kuifje-docs-cert"}};
            String[][] estates = {{"kuifje-news", "news.kuifje.test"}, {"kuifje-mail", "mail.kuifje.test"},
                {"kuifje-docs", "docs.kuifje.test"}};
            for (int at = 0; at < told.length; at++) {
                navigateToApp("/admin/" + told[at][0]);
                waitForHydration();
                waitForReactiveIdle();
                Locator joined = page.locator("pl-table-body pl-table-row")
                    .filter(new Locator.FilterOptions().setHasText(told[at][1]));
                assertThat(joined.count()).as("step 9: %s is not listed before Kuifje tells it", told[at][1]).isZero();
                heldEstate(kuifje, 106 + at, estates[at][0], estates[at][1]);
                BoundedAssertions.assertThat(joined).isVisible();
                assertThat(joined.locator("pl-table-cell[data-column='server']").textContent().trim())
                    .as("step 9: %s joined the open %s list under Kuifje", told[at][1], told[at][0])
                    .isEqualTo("Kuifje");
            }

            // 10. The creates ask where first (board FO136): Put something online and New database, each drawn for
            //     this server and for Kuifje (Kuifje's templates; Kuifje's hosts), and the Database servers and
            //     Databases lists holding Kuifje's; each at 1280 and 390 wide, the evidence beside the board's
            //     Put-Online, Put-Online-Phone, New-Database, New-Database-Other and Database-Engines.
            heldCreates(kuifje);
            String peer = peerOf(kuifje);
            String[][] creates = {{"/admin/" + HohenheimSlugs.PUT_ONLINE, "put-online"},
                {"/admin/" + HohenheimSlugs.PUT_ONLINE + "?server=" + peer, "put-online-kuifje"},
                {"/admin/" + HohenheimSlugs.DATABASES + "/new", "new-database"},
                {"/admin/" + HohenheimSlugs.DATABASES + "/new?server=" + peer, "new-database-kuifje"},
                {"/admin/" + HohenheimSlugs.DATABASE_ENGINES, "database-servers"},
                {"/admin/" + HohenheimSlugs.DATABASES + "?filter.server=kuifje", "databases-kuifje"}};
            for (int width : new int[] {1280, 390}) {
                page.setViewportSize(width, 900);
                for (String[] create : creates) {
                    navigateToApp(create[0]);
                    waitForHydration();
                    if (create[1].startsWith("put-online") || create[1].startsWith("new-database")) {
                        BoundedAssertions.assertThat(page.locator("[data-cms-place='" + peer + "']")).isVisible();
                    } else if (width == 1280) {
                        BoundedAssertions.assertThat(page.locator("pl-table-body pl-table-row").filter(
                            new Locator.FilterOptions().setHasText(create[1].startsWith("databases") ? "kuifje-shop-db"
                                : "kuifje-pg"))).isVisible();
                    }
                    if (create[1].startsWith("new-database") || create[1].startsWith("put-online")) {
                        assertThat(page.locator("[data-cms-place='" + peerOf(gaston) + "']").count())
                            .as("step 10: Gaston never told it makes databases or offers a template, so it is not"
                                + " offered").isZero();
                    }
                    if (create[1].equals("database-servers") && width == 1280) {
                        assertThat(page.locator("pl-table-body pl-table-row").filter(new Locator.FilterOptions()
                                .setHasText("kuifje-pg")).locator("pl-table-cell[data-column='"
                                + DatabaseEngineModel.HOST_ID.getName() + "']").textContent().trim())
                            .as("step 10: its host by the name Kuifje keeps for it").isEqualTo("kuifje-host");
                    }
                    page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve(create[1] + "-" + width
                        + ".png")).setFullPage(true));
                }
            }
        } finally {
            Models.get(PeerRecordModel.class).find().where(PeerRecordModel.PEER.in(servers.stream()
                .map(String::valueOf).toList())).delete();
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.in(servers)).delete();
            Models.get(SiteModel.class).find().where(SiteModel.ID.eq(site.get(SiteModel.ID))).delete();
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(ownApp.get(InstanceModel.ID))).delete();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, nameBefore);
        }
    }

    /**
     * Keeps what Kuifje's creates are drawn from, as its sync keeps it: a template, a host, a database server with its
     * told state, and a database on it.
     */
    private static void heldCreates(UUID server) {
        InstanceTemplateModel templates = Models.get(InstanceTemplateModel.class);
        Row template = templates.createEmptyRow();
        template.set(InstanceTemplateModel.ID, 501);
        template.set(InstanceTemplateModel.NAME, "Ghost");
        template.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
        template.set(InstanceTemplateModel.DESCRIPTION, "A Ghost blog with its own database.");
        keep(server, InstanceTemplateModel.MODEL_ID, "501", "Ghost", portable(templates, template));
        // Kuifje offers putting its template online, as its told offers say.
        keep(server, CarriedOperations.OFFERS, CarriedOperations.offerKey(InstanceTemplateModel.MODEL_ID, "501"), "501",
            Zenit.DRY.toJson(Map.of(PutOnline.PUT_ONLINE.id().toString(), Map.of(),
                PutOnline.PUT_SERVICE_ONLINE.id().toString(), Map.of())));
        HostModel hosts = Models.get(HostModel.class);
        Row host = hosts.createEmptyRow();
        host.set(HostModel.ID, 502);
        host.set(HostModel.NAME, "kuifje-host");
        keep(server, HostModel.MODEL_ID, "502", "kuifje-host", portable(hosts, host));
        Map<String, Object> engine = new LinkedHashMap<>(Map.of("id", 503, "name", "kuifje-pg", "engine", "postgres",
            DatabaseEngineModel.HOST_ID.getName(), 502, "memory_limit_mb", 512, "status", DatabaseModel.STATUS_ACTIVE));
        DatabaseVerdict running = new DatabaseVerdict(DatabaseVerdict.State.RUNNING, null);
        engine.put("state", ToldFacts.line(running.cell()));
        engine.put("health", ToldFacts.health(running.health()));
        keep(server, DatabaseEngineStates.KIND, "503", "kuifje-pg", Zenit.DRY.toJson(engine));
        DatabaseModel databases = Models.get(DatabaseModel.class);
        Row database = databases.createEmptyRow();
        database.set(DatabaseModel.ID, 504);
        database.set(DatabaseModel.NAME, "kuifje-shop-db");
        database.set(DatabaseModel.ENGINE, "postgres");
        database.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_DEDICATED);
        database.set(DatabaseModel.HOST_ID, 502);
        database.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        keep(server, DatabaseModel.MODEL_ID, "504", "kuifje-shop-db", portable(databases, database));
        // Its state as Kuifje tells it, which the master's Databases list draws (DatabaseStates).
        Map<String, Object> told = new LinkedHashMap<>(StoredDocumentValues.portableDocument(databases, database,
            databases.getResolvedDatasource()));
        told.put("shown_name", "kuifje-shop-db");
        told.put("used_by", List.of());
        told.put("state", ToldFacts.line(running.cell()));
        told.put("health", ToldFacts.health(running.health()));
        keep(server, DatabaseStates.KIND, "504", "kuifje-shop-db", Zenit.DRY.toJson(told));
        // Kuifje makes databases and database servers for its master, as its told creates say.
        for (String resource : List.of("database", "database_engine")) {
            String id = HohenheimIds.id(resource).toString();
            keep(server, PlacedCreateWrites.SERVED, id, id, "{}");
        }
    }

    /** @return a site of this server's own, made for the journey */
    private static Row ownSite(String name) {
        SiteModel sites = Models.get(SiteModel.class);
        Row site = sites.createEmptyRow();
        site.set(SiteModel.NAME, name);
        site.set(SiteModel.SLUG, name);
        site.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp/" + name));
        site.set(SiteModel.ENABLED, false);
        sites.save(site);
        return site;
    }

    /** @return a workload of this server's own, made for the journey */
    private static Row ownWorkload(String name) {
        InstanceModel instances = Models.get(InstanceModel.class);
        Row instance = instances.createEmptyRow();
        instance.set(InstanceModel.NAME, name);
        instance.set(InstanceModel.KIND, "hohenheim:docker_container");
        instance.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine",
            InstanceKindFields.ENVIRONMENT_VARIABLES, Map.of("LOG_LEVEL", "info", "TZ", "Europe/Brussels"))));
        instance.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
        instances.save(instance);
        InstanceVariables variables = new InstanceVariables();
        int id = instance.get(InstanceModel.ID);
        variables.setValue(id, null, "API_TOKEN", InstanceVariableModel.KIND_SECRET, "robbedoes-api-token");
        variables.setValue(id, null, "LOG_LEVEL", InstanceVariableModel.KIND_PLAIN, "debug");
        return instance;
    }

    /**
     * Plants a confirmed server this one manages, last seen at {@code seen}, failing as {@code failing} since then.
     *
     * @return its id
     */
    private static UUID server(String name, Instant seen, LinkFailure failing) {
        UUID id = Uuids.v7();
        Row row = Models.get(LinkedServerModel.class).createEmptyRow();
        row.set(LinkedServerModel.ID, id);
        row.set(LinkedServerModel.NAME, name);
        row.set(LinkedServerModel.ROLE, LinkRole.MANAGES.token());
        row.set(LinkedServerModel.BASE_URL, "https://" + name.toLowerCase() + ".example.test");
        row.set(LinkedServerModel.LINK_KEY, SecureTokens.randomToken(32));
        row.set(LinkedServerModel.REMOTE_TOKEN, name.toLowerCase() + "-token");
        row.set(LinkedServerModel.BUILD, LinkedServers.ownVersion());
        row.set(LinkedServerModel.CONFIRMED_AT, seen);
        row.set(LinkedServerModel.LAST_SEEN_AT, seen);
        if (failing != null) {
            row.set(LinkedServerModel.LAST_FAILURE, failing.token());
            row.set(LinkedServerModel.FAILING_SINCE, seen.plus(Duration.ofMinutes(1)));
        }
        Models.get(LinkedServerModel.class).insert(row, Change.PLAIN);
        return id;
    }

    /** Keeps an app's state as that server told it, as the master's sync keeps it: this server's facts renamed. */
    private static void told(UUID server, AppFacts own, int id, String name) {
        told(server, own, id, name, null);
    }

    /** {@link #told(UUID, AppFacts, int, String)}, telling where its Open site goes. */
    private static void told(UUID server, AppFacts own, int id, String name, String open) {
        keep(server, new AppFacts(own.source(), id, name, own.kind(), own.madeFrom(), own.madeFromNote(),
            own.address(), own.host(), own.https(), own.health(), own.started(), open));
    }

    /** @return the key the master keeps a linked server's records under */
    private static String peerOf(UUID server) {
        return ClusterRecords.peerKey(Models.get(LinkedServerModel.class).findById(server));
    }

    /** Keeps that the server tells its workload offers setting and removing a variable, beside Restart and Stop. */
    private static void tellsVariableOffers(UUID server, int id) {
        Models.get(PeerRecordModel.class).find().where(PeerRecordModel.PEER.eq(peerOf(server)))
            .where(PeerRecordModel.MODEL.eq(CarriedOperations.OFFERS.toString()))
            .where(PeerRecordModel.RECORD_KEY.eq(CarriedOperations.offerKey(InstanceModel.MODEL_ID,
                String.valueOf(id))))
            .assign(PeerRecordModel.DOCUMENT, Zenit.DRY.toJson(Map.of(
                InstanceOperations.RESTART_NOW.id().toString(), Map.of(),
                InstanceOperations.STOP_NOW.id().toString(), Map.of(),
                InstanceVariableOperations.SET_VARIABLE.id().toString(), Map.of(),
                InstanceVariableOperations.UNSET_VARIABLE.id().toString(), Map.of()))).updateAll();
    }

    /** Keeps the facts as the state that server told of one app, as the master's sync keeps it. */
    private static void keep(UUID server, AppFacts facts) {
        keep(server, AppStates.KIND, facts.key(), facts.name(), facts.document());
    }

    /** Keeps a record or state of one thing as that server told it, as the master's sync keeps it. */
    private static void keep(UUID server, Identifier kind, String key, String title, String document) {
        Row row = Models.get(PeerRecordModel.class).createEmptyRow();
        row.set(PeerRecordModel.ID, Uuids.v7());
        row.set(PeerRecordModel.PEER, peerOf(server));
        row.set(PeerRecordModel.MODEL, kind.toString());
        row.set(PeerRecordModel.RECORD_KEY, key);
        row.set(PeerRecordModel.TITLE, title);
        row.set(PeerRecordModel.DOCUMENT, document);
        row.set(PeerRecordModel.DIGEST, "planted");
        row.set(PeerRecordModel.FIRST_SEEN, Now.instant());
        row.set(PeerRecordModel.LAST_CHANGED, Now.instant());
        Models.get(PeerRecordModel.class).insert(row, Change.PLAIN);
    }

    /**
     * Keeps one stack of a linked server as its sync keeps it: its record, its app state (this server's own verdict
     * renamed) and what that server tells it offers (a stack never deployed: Deploy).
     */
    private static void heldStack(UUID server, int id, String name, AppFacts own) {
        StackModel stacks = Models.get(StackModel.class);
        Row stack = stacks.createEmptyRow();
        stack.set(StackModel.ID, id);
        stack.set(StackModel.NAME, name);
        stack.set(StackModel.STATUS, StackModel.STATUS_INACTIVE);
        keep(server, StackModel.MODEL_ID, String.valueOf(id), name, portable(stacks, stack));
        keep(server, new AppFacts(AppDirectory.Source.STACK, id, name,
            HohenheimMicrocopy.APP_LIST.of("stack_kind").withArg("count", 2), null, null, null, "kuifje", null,
            own.health(), null));
        keep(server, CarriedOperations.OFFERS, CarriedOperations.offerKey(StackModel.MODEL_ID, String.valueOf(id)),
            String.valueOf(id), Zenit.DRY.toJson(Map.of(StackOperations.DEPLOY.id().toString(), Map.of())));
    }

    /**
     * Keeps one workload of a linked server as its sync keeps it: the portable document of a row never stored here,
     * on a host of that server's, what that server tells it offers (a running workload: Restart and Stop), and the
     * records its page draws beside it: a volume with a limit, a database it uses with the state that server told,
     * its newest backup, and a site serving it whose /admin path a network list protects.
     */
    private static void heldWorkload(UUID server, int id, String name) {
        HostModel hosts = Models.get(HostModel.class);
        Row host = hosts.createEmptyRow();
        host.set(HostModel.ID, 510);
        host.set(HostModel.NAME, "kuifje");
        host.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        keep(server, HostModel.MODEL_ID, "510", "kuifje", portable(hosts, host));
        InstanceModel instances = Models.get(InstanceModel.class);
        Row instance = instances.createEmptyRow();
        instance.set(InstanceModel.ID, id);
        instance.set(InstanceModel.NAME, name);
        // A workspace: a kind that mounts declared volumes and takes injected databases on Docker.
        instance.set(InstanceModel.KIND, WorkspaceKind.ID.toString());
        instance.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
        instance.set(InstanceModel.HOST_ID, 510);
        instance.set(InstanceModel.BACKUP_TARGET_ID, 511);
        instance.set(InstanceModel.TEMPLATE_ID, 521);
        instance.set(InstanceModel.DISK_USED_BYTES, 3L << 30);
        instance.set(InstanceModel.DISK_LIMIT_BYTES, 10L << 30);
        instance.set(InstanceModel.DISK_OBSERVED_AT, Now.instant());
        keep(server, InstanceModel.MODEL_ID, String.valueOf(id), name, portable(instances, instance));
        keep(server, CarriedOperations.OFFERS, CarriedOperations.offerKey(InstanceModel.MODEL_ID, String.valueOf(id)),
            String.valueOf(id), Zenit.DRY.toJson(Map.of(InstanceOperations.RESTART_NOW.id().toString(), Map.of(),
                InstanceOperations.STOP_NOW.id().toString(), Map.of())));
        InstanceVolumeModel volumes = Models.get(InstanceVolumeModel.class);
        Row volume = volumes.createEmptyRow();
        volume.set(InstanceVolumeModel.ID, 512);
        volume.set(InstanceVolumeModel.INSTANCE_ID, id);
        volume.set(InstanceVolumeModel.NAME, "uploads");
        volume.set(InstanceVolumeModel.CONTAINER_PATH, "/srv/uploads");
        volume.set(InstanceVolumeModel.QUOTA_BYTES, 2L << 30);
        volume.set(InstanceVolumeModel.USED_BYTES, 1L << 30);
        volume.set(InstanceVolumeModel.OBSERVED_AT, Now.instant());
        keep(server, InstanceVolumeModel.MODEL_ID, "512", "uploads", portable(volumes, volume));
        DatabaseModel databases = Models.get(DatabaseModel.class);
        Row database = databases.createEmptyRow();
        database.set(DatabaseModel.ID, 513);
        database.set(DatabaseModel.NAME, "kuifje-api-db");
        database.set(DatabaseModel.ENGINE, "postgres");
        database.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_DEDICATED);
        database.set(DatabaseModel.HOST_ID, 510);
        database.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        keep(server, DatabaseModel.MODEL_ID, "513", "kuifje-api-db", portable(databases, database));
        DatabaseVerdict running = new DatabaseVerdict(DatabaseVerdict.State.RUNNING, null);
        Map<String, Object> told = new LinkedHashMap<>(StoredDocumentValues.portableDocument(databases, database,
            databases.getResolvedDatasource()));
        told.put("shown_name", "kuifje-api-db");
        told.put("used_by", List.of(name));
        told.put("state", ToldFacts.line(running.cell()));
        told.put("health", ToldFacts.health(running.health()));
        keep(server, DatabaseStates.KIND, "513", "kuifje-api-db", Zenit.DRY.toJson(told));
        InstanceDatabaseModel links = Models.get(InstanceDatabaseModel.class);
        Row link = links.createEmptyRow();
        link.set(InstanceDatabaseModel.ID, 514);
        link.set(InstanceDatabaseModel.INSTANCE_ID, id);
        link.set(InstanceDatabaseModel.DATABASE_ID, 513);
        link.set(InstanceDatabaseModel.ENV_PREFIX, "DB");
        keep(server, InstanceDatabaseModel.MODEL_ID, "514", "DB", portable(links, link));
        InstanceBackupModel backups = Models.get(InstanceBackupModel.class);
        Row backup = backups.createEmptyRow();
        backup.set(InstanceBackupModel.ID, 515);
        backup.set(InstanceBackupModel.INSTANCE_ID, id);
        backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
        backup.set(InstanceBackupModel.SIZE_BYTES, 212L << 20);
        backup.set(InstanceBackupModel.CREATED_AT, Now.instant().minus(Duration.ofHours(6)));
        keep(server, InstanceBackupModel.MODEL_ID, "515", "backup", portable(backups, backup));
        keep(server, CarriedOperations.OFFERS, CarriedOperations.offerKey(InstanceBackupModel.MODEL_ID, "515"),
            "515", Zenit.DRY.toJson(Map.of(InstanceBackupOperations.RESTORE_BACKUP_IN_PLACE.id().toString(),
                Map.of())));
        InstanceTemplateModel templates = Models.get(InstanceTemplateModel.class);
        Row template = templates.createEmptyRow();
        template.set(InstanceTemplateModel.ID, 521);
        template.set(InstanceTemplateModel.NAME, "kuifje-template");
        keep(server, InstanceTemplateModel.MODEL_ID, "521", "kuifje-template", portable(templates, template));
        InstanceVariableModel variables = Models.get(InstanceVariableModel.class);
        for (Object[] variable : new Object[][] {{522, "APP_MODE", InstanceVariableModel.KIND_PLAIN, "production"},
                {523, "API_TOKEN", InstanceVariableModel.KIND_SECRET, null}}) {
            Row row = variables.createEmptyRow();
            row.set(InstanceVariableModel.ID, (Integer) variable[0]);
            row.set(InstanceVariableModel.INSTANCE_ID, id);
            row.set(InstanceVariableModel.KEY, (String) variable[1]);
            row.set(InstanceVariableModel.KIND, (String) variable[2]);
            row.set(InstanceVariableModel.PLAIN_VALUE, (String) variable[3]);
            keep(server, InstanceVariableModel.MODEL_ID, String.valueOf(variable[0]), (String) variable[1],
                portable(variables, row));
        }
        InstanceFileModel files = Models.get(InstanceFileModel.class);
        Row file = files.createEmptyRow();
        file.set(InstanceFileModel.ID, 524);
        file.set(InstanceFileModel.INSTANCE_ID, id);
        file.set(InstanceFileModel.CONTAINER_PATH, "/srv/app.conf");
        file.set(InstanceFileModel.MODE, "0644");
        keep(server, InstanceFileModel.MODEL_ID, "524", "/srv/app.conf", portable(files, file));
        SiteModel sites = Models.get(SiteModel.class);
        Row site = sites.createEmptyRow();
        site.set(SiteModel.ID, 516);
        site.set(SiteModel.NAME, name + "-site");
        site.set(SiteModel.SLUG, name + "-site");
        site.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:instance");
        site.set(SiteModel.INSTANCE_ID, id);
        site.set(SiteModel.ENABLED, true);
        keep(server, SiteModel.MODEL_ID, "516", name + "-site", portable(sites, site));
        SiteDomainModel domains = Models.get(SiteDomainModel.class);
        Row domain = domains.createEmptyRow();
        domain.set(SiteDomainModel.ID, 517);
        domain.set(SiteDomainModel.SITE_ID, 516);
        domain.set(SiteDomainModel.HOSTNAME, "api.kuifje.test");
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        keep(server, SiteDomainModel.MODEL_ID, "517", "api.kuifje.test", portable(domains, domain));
        AccessListModel lists = Models.get(AccessListModel.class);
        Row list = lists.createEmptyRow();
        list.set(AccessListModel.ID, 518);
        list.set(AccessListModel.NAME, "production");
        keep(server, AccessListModel.MODEL_ID, "518", "production", portable(lists, list));
        AccessRuleModel rules = Models.get(AccessRuleModel.class);
        Row rule = rules.createEmptyRow();
        rule.set(AccessRuleModel.ID, 519);
        rule.set(AccessRuleModel.ACCESS_LIST_ID, 518);
        rule.set(AccessRuleModel.TYPE, AccessRuleModel.TYPE_IP_ALLOW);
        rule.set(AccessRuleModel.ENABLED, true);
        rule.set(AccessRuleModel.SORT, 0);
        keep(server, AccessRuleModel.MODEL_ID, "519", "office", portable(rules, rule));
        ProtectedPathModel paths = Models.get(ProtectedPathModel.class);
        Row path = paths.createEmptyRow();
        path.set(ProtectedPathModel.ID, 520);
        path.set(ProtectedPathModel.SITE_ID, 516);
        path.set(ProtectedPathModel.PATH, "/admin");
        path.set(ProtectedPathModel.ACCESS_LIST_ID, 518);
        keep(server, ProtectedPathModel.MODEL_ID, "520", "/admin", portable(paths, path));
    }

    /** Saves the page as it stands at 1440 and at 390 wide, for the board's comparison; then 1440 wide again. */
    private void shots(String name) {
        for (int width : new int[] {1440, 390}) {
            page.setViewportSize(width, 900);
            page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve(name + "-" + width + ".png"))
                .setFullPage(true));
        }
        page.setViewportSize(1440, 900);
    }

    /**
     * Keeps one website of a linked server, its address and the certificate covering it, as that server's sync
     * keeps them: the records as portable documents of rows never stored here, the state as that server tells it.
     *
     * @param earlier further addresses of the site, kept before its main one (lower keys), told nothing of
     */
    private static void heldEstate(UUID server, int id, String name, String hostname, String... earlier) {
        SiteModel sites = Models.get(SiteModel.class);
        Row site = sites.createEmptyRow();
        site.set(SiteModel.ID, id);
        site.set(SiteModel.NAME, name);
        site.set(SiteModel.SLUG, name);
        site.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        site.set(SiteModel.SETTINGS, Map.of("root_path", "/srv/" + name));
        site.set(SiteModel.ENABLED, true);
        site.set(SiteModel.CREATED_AT, Now.instant());
        keep(server, SiteModel.MODEL_ID, String.valueOf(id), name, portable(sites, site));
        SiteDomainModel domains = Models.get(SiteDomainModel.class);
        Row domain = domains.createEmptyRow();
        domain.set(SiteDomainModel.ID, id + 400);
        domain.set(SiteDomainModel.SITE_ID, id);
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        domain.set(SiteDomainModel.FORCE_SSL, true);
        keep(server, SiteDomainModel.MODEL_ID, String.valueOf(id + 400), hostname, portable(domains, domain));
        SiteRedirectModel redirects = Models.get(SiteRedirectModel.class);
        Row redirect = redirects.createEmptyRow();
        redirect.set(SiteRedirectModel.ID, id + 700);
        redirect.set(SiteRedirectModel.SITE_ID, id);
        redirect.set(SiteRedirectModel.FROM_PATH, "/old-" + name.replaceAll("^[a-z]+-", ""));
        redirect.set(SiteRedirectModel.TARGET, "/");
        keep(server, SiteRedirectModel.MODEL_ID, String.valueOf(id + 700), "/old", portable(redirects, redirect));
        for (int at = 0; at < earlier.length; at++) {
            Row other = domains.createEmptyRow();
            other.set(SiteDomainModel.ID, id + 300 + at);
            other.set(SiteDomainModel.SITE_ID, id);
            other.set(SiteDomainModel.HOSTNAME, earlier[at]);
            other.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
            keep(server, SiteDomainModel.MODEL_ID, String.valueOf(id + 300 + at), earlier[at],
                portable(domains, other));
        }
        RecordHealth working = new RecordHealth(HealthTone.OK, AppParts.stateLabel(HealthTone.OK.token()), null,
            List.of(), null);
        keep(server, SiteStates.SITE_KIND, String.valueOf(id), name, Zenit.DRY.toJson(Map.of(
            "tls", ToldFacts.line(StateLineCell.of(SiteTls.WORKS, null)), "health", ToldFacts.health(working))));
        keep(server, SiteStates.ADDRESS_KIND, String.valueOf(id + 400), hostname, Zenit.DRY.toJson(Map.of(
            "reach", ToldFacts.line(StateLineCell.of(AddressReach.POINTS_HERE, null)),
            "https", ToldFacts.line(StateLineCell.of(CertCoverage.ACTIVE, null)))));
        CertificateModel certificates = Models.get(CertificateModel.class);
        Row cert = certificates.createEmptyRow();
        cert.set(CertificateModel.ID, id + 600);
        cert.set(CertificateModel.NICE_NAME, name + "-cert");
        cert.set(CertificateModel.DOMAIN_NAMES_TEXT, hostname);
        cert.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_LETSENCRYPT);
        cert.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
        cert.set(CertificateModel.AUTO_RENEW, true);
        cert.set(CertificateModel.KEY_HOLDER, CertificateModel.KEY_HOLDER_HOHENHEIM);
        cert.set(CertificateModel.EXPIRES_ON, Now.instant().plus(Duration.ofDays(60)));
        Map<String, Object> told = new LinkedHashMap<>();
        Map<String, Object> values = StoredDocumentValues.portableDocument(certificates, cert,
            certificates.getResolvedDatasource());
        for (String column : CertificateParts.toldColumns()) {
            told.put(column, values.get(column));
        }
        told.put("state", ToldFacts.line(CertificateParts.stateCell(cert, true)));
        told.put("health", ToldFacts.health(working));
        keep(server, CertificateStates.KIND, String.valueOf(id + 600), name + "-cert", Zenit.DRY.toJson(told));
    }

    /** @return a row's portable document, as a linked server's sync sends its shared record */
    private static String portable(Model model, Row row) {
        return Zenit.DRY.toJson(StoredDocumentValues.portableDocument(model, row, model.getResolvedDatasource()));
    }
}
