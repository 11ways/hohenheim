package be.elevenways.hohenheim.server.cms;

import be.elevenways.hawkeye.testSupport.TestStrings;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.cms.AppDirectory.App;
import be.elevenways.hohenheim.server.cms.AppDirectory.HeldApp;
import be.elevenways.hohenheim.server.cms.AppDirectory.Listed;
import be.elevenways.hohenheim.server.cms.AppDirectory.Source;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.tls.CertificateExpiry;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.CertCoverage;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.site.SiteHostnamesCell;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.resource.HealthTone;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import static be.elevenways.hohenheim.test.MicrocopyText.say;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Apps list holds apps only (board FO137): every instance Hohenheim keeps running, each service of a stack one of
 * them, one row each with its address, what it is made from and the server it runs on, opening its record page; a
 * site of its own (static files, a proxy, a redirect, a passthrough) is an address, listed with its actions on the
 * Sites list the toolbar links, its verdict and HTTPS read as its page leads with them; what another record owns (a
 * database's container, an engine's) is no app. A broken row offers its verdict's fix, its glyph and HTTPS badge
 * agree, a certificate's expiry reads in whole days everywhere, and a running app's memory is its last kept minute.
 *
 * @author Jelle De Loecker
 * @since  0.2.0
 */
class AppsListJourneyTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "apps-journey-";

    @Test
    void everyAppIsOneRowThatOpensItsOwnPage() throws Exception {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            int local = HostModel.localHostId();
            String host = HostModel.nameOf(local);
            // System containers and virtual machines run on an Incus host only; the implicit local host is Docker.
            int incus = HostFixtures.admittedIncusHost(PREFIX + "incus");
            cleanup.add(() -> HardDeletes.row(Models.get(HostModel.class),
                Models.get(HostModel.class).findById(incus)));
            String incusHost = HostModel.nameOf(incus);

            // 1. Four kinds of address, a Docker workload with its site, a system container and a virtual machine no
            //    site serves (the machine publishing a port), a workload a template made, a stack with two services
            //    of which one runs, and the records that are NOT apps: a database's container, an engine's.
            Row proxy = site(cleanup, "proxy", "hohenheim:address",
                Map.of("forward_scheme", "http", "forward_host", "10.0.0.5", "forward_port", 8080), null);
            domain(proxy, "proxy.apps-journey.test", false);
            Row redirect = site(cleanup, "redirect", "hohenheim:redirect",
                Map.of("target_url", "https://example.com/", "http_status", "301"), null);
            domain(redirect, "redirect.apps-journey.test", false);
            Row files = site(cleanup, "static", "hohenheim:static", Map.of("root_path", "/tmp"), null);
            domain(files, "static.apps-journey.test", true);
            Row passthrough = site(cleanup, "passthrough", SiteModel.UPSTREAM_TLS_PASSTHROUGH,
                Map.of("forward_host", "10.0.0.6", "forward_port", 443), null);
            domain(passthrough, "passthrough.apps-journey.test", false);

            Row docker = instance(cleanup, "docker", "hohenheim:docker_container",
                Map.of("image", "alpine", "tag", "3.20", "command", "sleep 60"), InstanceModel.STATUS_STOPPED, local);
            Row served = site(cleanup, "docker-site", "hohenheim:instance", Map.of(), docker.get(InstanceModel.ID));
            domain(served, "docker.apps-journey.test", false);
            domain(served, "www.docker.apps-journey.test", false);

            Row lxc = instance(cleanup, "lxc", "hohenheim:system_container",
                Map.of("image", "images:debian/12"), InstanceModel.STATUS_STOPPED, incus);
            Row vm = instance(cleanup, "vm", "hohenheim:vm", Map.of("image", "debian-12"),
                InstanceModel.STATUS_STOPPED, incus);
            // Published on the whole host (PortPublication.ledgerBindAddress ""): a loopback port only its host
            // reaches is no address anyone connects to.
            PortLedger.recordObserved(incus, "", 25588, "tcp", InstanceModel.MODEL_ID,
                vm.get(InstanceModel.ID), "apps journey");
            cleanup.add(() -> Models.get(PortAllocationModel.class).find()
                .where(PortAllocationModel.OWNER_ID.eq(vm.get(InstanceModel.ID))).all()
                .forEach(claim -> HardDeletes.row(Models.get(PortAllocationModel.class), claim)));
            Row template = row(cleanup, Models.get(InstanceTemplateModel.class), Map.of(
                InstanceTemplateModel.NAME.getName(), PREFIX + "Minecraft server",
                InstanceTemplateModel.KIND.getName(), "hohenheim:docker_container",
                InstanceTemplateModel.SETTINGS.getName(), Map.of("image", "itzg/minecraft-server")));
            Row fromTemplate = row(cleanup, Models.get(InstanceModel.class), Map.of(
                InstanceModel.NAME.getName(), PREFIX + "lobby", InstanceModel.KIND.getName(),
                "hohenheim:docker_container", InstanceModel.SETTINGS.getName(),
                new LinkedHashMap<>(Map.of("image", "itzg/minecraft-server")),
                InstanceModel.STATUS.getName(), InstanceModel.STATUS_STOPPED,
                InstanceModel.HOST_ID.getName(), local,
                InstanceModel.TEMPLATE_ID.getName(), template.get(InstanceTemplateModel.ID)));

            Row stack = row(cleanup, Models.get(StackModel.class), Map.of(StackModel.NAME.getName(), PREFIX + "stack",
                StackModel.HOST_ID.getName(), local, StackModel.STATUS.getName(), StackModel.STATUS_ACTIVE,
                StackModel.ENABLED.getName(), false));
            Row web = row(cleanup, Models.get(StackServiceModel.class), Map.of(
                StackServiceModel.STACK_ID.getName(), stack.get(StackModel.ID),
                StackServiceModel.NAME.getName(), "web", StackServiceModel.IMAGE.getName(), "nginx",
                StackServiceModel.ENABLED.getName(), false));
            Row cache = row(cleanup, Models.get(StackServiceModel.class), Map.of(
                StackServiceModel.STACK_ID.getName(), stack.get(StackModel.ID),
                StackServiceModel.NAME.getName(), "cache", StackServiceModel.IMAGE.getName(), "redis",
                StackServiceModel.ENABLED.getName(), false));
            Row stackWeb = generated(cleanup, "stack", StackServiceModel.MODEL_ID, web.get(StackServiceModel.ID),
                "stack-web", "hohenheim:stack_service", Map.of("image", "nginx"), local);
            generated(cleanup, "stack", StackServiceModel.MODEL_ID, cache.get(StackServiceModel.ID),
                "stack-cache", "hohenheim:stack_service", Map.of("image", "redis"), local);
            generated(cleanup, "database", DatabaseModel.MODEL_ID, 919191, "database",
                "hohenheim:database_container", Map.of("engine", "mariadb"), local);
            generated(cleanup, "database", DatabaseEngineModel.MODEL_ID, 929292, "engine",
                "hohenheim:database_container", Map.of("engine", "postgres"), local);

            Map<String, App> apps = journeyApps();

            // 2. Exactly what Hohenheim keeps running: one row per instance, each service of a stack its own; no row
            //    for an address, a stack, or what a database owns. The installation's own count is the same rule.
            assertThat(apps.keySet()).as("step 2: one row per app, a site serving a workload folded into it")
                .containsExactlyInAnyOrder(PREFIX + "docker", PREFIX + "lxc", PREFIX + "vm", PREFIX + "lobby",
                    PREFIX + "stack-web", PREFIX + "stack-cache");
            assertThat(apps.keySet()).as("step 2: an address, a stack and a database's or engine's container are none")
                .doesNotContain(PREFIX + "proxy", PREFIX + "redirect", PREFIX + "static", PREFIX + "passthrough",
                    PREFIX + "stack", PREFIX + "database", PREFIX + "engine", PREFIX + "docker-site");
            assertThat(InstallationCounts.read().apps()).as("step 2: the installation counts what the list holds")
                .isEqualTo(AppDirectory.read(Objects.requireNonNull(PanelRegistry.getBySlug("admin")),
                    TenantConduits.operator()).size());

            // 3. Each app: its address (the names of the sites serving it, the port it publishes, or nothing), what
            //    it is made from with the kind's quiet word, the server it runs on, and its own overview.
            App dockerApp = apps.get(PREFIX + "docker");
            assertRow(dockerApp, "Image alpine:3.20", "Docker", "docker.apps-journey.test", host, CertCoverage.NONE,
                "/admin/instances/" + docker.get(InstanceModel.ID) + "/page/overview", "step 3");
            assertThat(dockerApp.cells().address().moreCount())
                .as("step 3: the second name of its site counts as one more")
                .isEqualTo(1);
            assertRow(apps.get(PREFIX + "lxc"), "Linux system, images:debian/12", "LXC", null, incusHost, null,
                "/admin/instances/" + lxc.get(InstanceModel.ID) + "/page/overview", "step 3");
            assertThat(apps.get(PREFIX + "lxc").cells().address())
                .as("step 3: a machine with no address and no port says No address yet, as every app does")
                .isEqualTo(new SiteHostnamesCell(null, 0));
            App vmApp = apps.get(PREFIX + "vm");
            assertThat(vmApp.cells().addressText())
                .as("step 3: a machine no site serves is reached at the port it publishes")
                .endsWith(":25588");
            assertRow(vmApp, "Virtual machine", null, vmApp.cells().addressText(), incusHost, null,
                "/admin/instances/" + vm.get(InstanceModel.ID) + "/page/overview", "step 3");
            assertRow(apps.get(PREFIX + "lobby"), PREFIX + "Minecraft server", null, null, host, null,
                "/admin/instances/" + fromTemplate.get(InstanceModel.ID) + "/page/overview", "step 3");
            assertRow(apps.get(PREFIX + "stack-web"), "Stack " + PREFIX + "stack", null, null, host, null,
                "/admin/instances/" + stackWeb.get(InstanceModel.ID) + "/page/overview", "step 3");
            assertThat(apps.get(PREFIX + "stack-web").cells().madeFrom()
                    .equals(apps.get(PREFIX + "stack-cache").cells().madeFrom()))
                .as("step 3: both services are made from their one stack").isTrue();
            assertThat(HohenheimMicrocopy.APP_LIST.of("made_from_system").withArg("image", "images:debian/12")
                    .resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 3: in Dutch too").isEqualTo("Linux-systeem, images:debian/12");

            // 4. The list page draws them under the board's columns, each row linking to its record page with its
            //    verdict's glyph; HTTPS waits in the column picker. An install that manages no other server has no
            //    Hohenheim column.
            String list = adminGet("/admin/apps?text=apps-journey").body();
            assertThat(list).as("step 4: Made from and Server head the columns, never Kind or Host")
                .contains(">Made from<").contains(">Server<").doesNotContain(">Kind<").doesNotContain(">Host<")
                .contains("Image alpine:3.20").contains("Docker")
                .as("step 4: no Hohenheim column without a linked server")
                .doesNotContain("data-column=\"server\"");
            for (App app : apps.values()) {
                int link = list.indexOf("href=\"" + app.target().toUrl());
                assertThat(link).as("step 4: the list links " + app.cells().name() + " to its record page")
                    .isNotNegative();
                // The leading health glyph is no title: the record link is the app's NAME.
                assertThat(list.substring(list.lastIndexOf("<a", link), list.indexOf("</a>", link)))
                    .as("step 4: the link of " + app.cells().name() + " is its name, not the health glyph")
                    .contains("cms-row-link")
                    .contains(app.cells().name())
                    .doesNotContain("data-cms-health");
            }
            assertThat(list).as("step 4: no address, stack or database container is listed")
                .doesNotContain(PREFIX + "static<").doesNotContain(PREFIX + "redirect<")
                .doesNotContain(PREFIX + "database<").doesNotContain(PREFIX + "engine<");

            // 5. Every address that left the Apps list is a row of the Sites list, which the Apps toolbar links,
            //    opening its own page; each keeps the verdict and HTTPS words its page leads with.
            assertThat(list).as("step 5: the Apps toolbar links the Sites list").contains("/admin/sites");
            String addresses = adminGet("/admin/sites?text=apps-journey").body();
            Map<String, App> websites = journeyWebsites();
            for (Row site : List.of(proxy, redirect, files, passthrough)) {
                assertThat(addresses).as("step 5: the Sites list opens " + site.get(SiteModel.NAME))
                    .contains("/admin/sites/" + site.get(SiteModel.ID));
                assertThat(websites).as("step 5: " + site.get(SiteModel.NAME) + " is read as an address")
                    .containsKey(String.valueOf((Object) site.get(SiteModel.NAME)));
            }
            //    A stack is what its services are made from, no app: the Stacks list holds it, and a stack never
            //    deployed, whose services own no app yet, stands there too; Put something online leads to that list.
            row(cleanup, Models.get(StackModel.class), Map.of(StackModel.NAME.getName(), PREFIX + "idle-stack",
                StackModel.HOST_ID.getName(), local, StackModel.STATUS.getName(), StackModel.STATUS_INACTIVE,
                StackModel.ENABLED.getName(), false));
            assertThat(adminGet("/admin/" + HohenheimSlugs.STACKS + "?text=apps-journey").body())
                .as("step 5: the Stacks list holds both stacks").contains("title=\"" + PREFIX + "stack\"")
                .contains("title=\"" + PREFIX + "idle-stack\"");
            assertThat(adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE).body())
                .as("step 5: Put something online offers a stack").contains("A stack")
                .contains("Apps put online together from one compose file; each of them is an app.");
            assertThat(adminGet("/admin/" + HohenheimSlugs.PUT_ONLINE + "?choice=stacks").headers()
                .firstValue("location").orElse("")).as("step 5: its card leads to the Stacks list")
                .endsWith("/admin/" + HohenheimSlugs.STACKS);
            assertThat(websites).as("step 5: a site serving an app is that app's, no address of its own")
                .doesNotContainKey(PREFIX + "docker-site");
            assertThat(websites.get(PREFIX + "static").cells().health().tone())
                .as("step 5: a name forced to HTTPS without a certificate is the broken verdict the site page shows")
                .isEqualTo(HealthTone.BROKEN);
            StateLineCell staticHttps = websites.get(PREFIX + "static").cells().https();
            assertThat(say(staticHttps.label())).as("step 5: the forced name reads as the Addresses list says it")
                .isEqualTo("Not working").isNotEqualTo("Error page");
            assertThat(say(staticHttps.detail())).as("step 5: with the Addresses list's reason beside it")
                .isEqualTo(say(DomainParts.httpsDetail(domainOf(files), CertCoverage.ERROR, null)));
            assertThat(say(websites.get(PREFIX + "proxy").cells().https().label()))
                .as("step 5: an unforced name without a certificate says so in the same words")
                .isEqualTo(say(CertCoverage.NONE.label()));
            assertThat(websites.get(PREFIX + "passthrough").cells().https().state())
                .as("step 5: a passthrough's HTTPS is not this proxy's").isEqualTo(CertCoverage.NOT_USED.token());

            // 6. The state filter narrows the same rows, and so does Made from: every app one template made.
            String stopped = adminGet("/admin/apps?text=apps-journey&filter.state=unknown").body();
            assertThat(stopped).as("step 6: the state filter keeps the stopped machines no site serves")
                .contains(PREFIX + "lxc").contains(PREFIX + "vm").doesNotContain(PREFIX + "docker");
            String madeFromTemplate = adminGet("/admin/apps?text=apps-journey&filter.made_from=Minecraft").body();
            assertThat(madeFromTemplate).as("step 6: Made from keeps the apps the template made")
                .containsPattern(">\\s*" + PREFIX + "lobby\\s*<")
                .doesNotContainPattern(">\\s*" + PREFIX + "docker\\s*<")
                .doesNotContainPattern(">\\s*" + PREFIX + "vm\\s*<");

            // 7. A site-only address's page reads as a website: no workload tabs or cards, and the form tab is
            //    called Configuration.
            for (Row site : List.of(proxy, redirect)) {
                String page = adminGet("/admin/sites/" + site.get(SiteModel.ID) + "/page/overview").body();
                assertThat(page).as("step 7: a website offers no workload tab")
                    .doesNotContain("/page/console")
                    .doesNotContain("/page/files")
                    .doesNotContain("/page/metrics")
                    .doesNotContain("/page/backups");
                // Read where a heading is drawn: the page also carries the titles of widgets it does not draw.
                String heading = "data-filter-scope=\"app_overview\"[^>]*>%s</pb-microcopy>";
                assertThat(page).as("step 7: its cards are the website's own")
                    .containsPattern(heading.formatted("Addresses"))
                    .doesNotContainPattern(heading.formatted("Resources"));
                assertThat(page).as("step 7: the form tab says Configuration").contains("Configuration");
            }

            // 8. A site serving a stack's service is that service's app: the service's row names the site's address,
            //    and the site is no address of its own.
            Row stackSite = site(cleanup, "stack-site", "hohenheim:instance", Map.of(), stackWeb.get(InstanceModel.ID));
            domain(stackSite, "stack-site.apps-journey.test", false);
            assertThat(journeyApps().get(PREFIX + "stack-web").cells().addressText())
                .as("step 8: the stack's service is reached at its site's address")
                .isEqualTo("stack-site.apps-journey.test");
            assertThat(journeyWebsites()).as("step 8: the serving site is no address of its own")
                .doesNotContainKey(PREFIX + "stack-site");

            // 9. A catch-all address (only a pattern) serves its visitors, and its verdict says what it catches: a
            //    pattern is never presented as an address to visit ("Live at *.catch...").
            Row catchAll = site(cleanup, "catch-all", "hohenheim:static", Map.of("root_path", "/tmp"), null);
            SiteDomainModel names = Models.get(SiteDomainModel.class);
            Row pattern = names.createEmptyRow();
            pattern.set(SiteDomainModel.SITE_ID, catchAll.get(SiteModel.ID));
            pattern.set(SiteDomainModel.HOSTNAME, "*.catch.apps-journey.test");
            pattern.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_WILDCARD);
            names.save(pattern);
            App catchApp = journeyWebsites().get(PREFIX + "catch-all");
            assertThat(catchApp.cells().health().tone()).as("step 9: the catch-all serves its visitors")
                .isEqualTo(HealthTone.OK);
            assertThat(say(catchApp.cells().health().headline())).as("step 9: saying what it catches")
                .isEqualTo("Answers every address matching *.catch.apps-journey.test");
            assertThat(catchApp.cells().health().headline()
                    .resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 9: in Dutch too").isEqualTo("Beantwoordt elk adres dat past op *.catch.apps-journey.test");
            assertThat(adminGet("/admin/sites/" + catchAll.get(SiteModel.ID) + "/page/overview").body())
                .as("step 9: its page never says it is live at the pattern").doesNotContain("Live at *.")
                .contains("Answers every address matching *.catch.apps-journey.test");
            assertThat(catchApp.cells().https()).as("step 9: the catch-all's HTTPS cell exists").isNotNull();
            assertThat(catchApp.cells().https().state()).as("step 9: as the pattern state")
                .isEqualTo(CertCoverage.PATTERN.token());
            assertThat(say(catchApp.cells().https().label())).as("step 9: in words").isEqualTo("Per name");
            assertThat(say(catchApp.cells().https().detail())).as("step 9: saying what that means")
                .isEqualTo("A pattern answers many names; HTTPS works for each one a certificate covers.");

            // 10. One app, one name: a site serving a workload is that workload's app, so every surface that names the
            //     app from the site says the workload's name, as the Apps list does (once "alchemy-skeleton" in the
            //     lists, "Alchemy skeleton" in "Fix on ..." and the Addresses list). A stack's service is an app too.
            assertThat(AppDirectory.nameOf(served)).as("step 10: the served site names its workload's app")
                .isEqualTo(PREFIX + "docker").isNotEqualTo(PREFIX + "docker-site");
            assertThat(AppDirectory.nameOf(served, false)).as("step 10: a reader without the workload reads the site")
                .isEqualTo(PREFIX + "docker-site");
            assertThat(AppDirectory.nameOf(files)).as("step 10: an address is named by itself")
                .isEqualTo(PREFIX + "static");
            assertThat(AppDirectory.nameOf(stackSite)).as("step 10: a stack's service names its site")
                .isEqualTo(PREFIX + "stack-web");
            domain(served, "forced.docker.apps-journey.test", true);
            List<AttentionItem> forced = new ArrayList<>();
            ProxyAttention.forcedWithoutCertificate(forced);
            assertThat(forced).as("step 10: the forced address's item offers its fix on the app by the app's name")
                .anySatisfy(item -> assertThat(say(item.action())).isEqualTo("Fix on " + PREFIX + "docker"))
                .noneSatisfy(item -> assertThat(say(item.action())).isEqualTo("Fix on " + PREFIX + "docker-site"));

            // 11. Glyph and badge read one verdict: a stopped workload whose only name is forced to HTTPS without a
            //     certificate is broken (its visitors get an error page whether or not it runs), as its HTTPS badge
            //     says, on the list and on the dashboard's Apps band alike; its row offers its site's fix, not only
            //     the words of it; the state filter keeps it alone.
            Row held = instance(cleanup, "forced-workload", "hohenheim:docker_container",
                Map.of("image", "alpine", "command", "sleep 60"), InstanceModel.STATUS_STOPPED, local);
            Row heldSite = site(cleanup, "forced-workload-site", "hohenheim:instance", Map.of(),
                held.get(InstanceModel.ID));
            domain(heldSite, "forced-workload.apps-journey.test", true);
            App heldApp = journeyApps().get(PREFIX + "forced-workload");
            assertThat(heldApp.cells().https().state()).as("step 11: its HTTPS badge says not working")
                .isEqualTo(CertCoverage.ERROR.token());
            assertThat(heldApp.cells().health().tone())
                .as("step 11: and its glyph says broken, never only 'not running'")
                .isEqualTo(HealthTone.BROKEN);
            assertThat(say(heldApp.cells().health().headline())).as("step 11: in visitors' words")
                .isEqualTo("Visitors get an error page");
            assertThat(heldApp.count()).as("step 11: a stopped app whose visitors get an error page is a problem")
                .isEqualTo(AppDirectory.Count.PROBLEM);
            assertThat(apps.get(PREFIX + "vm").count()).as("step 11: a stopped one that turns nobody away is off")
                .isEqualTo(AppDirectory.Count.SWITCHED_OFF);
            assertThat(fixCellOf(PREFIX + "forced-workload", held.get(InstanceModel.ID)))
                .as("step 11: offering its site's fix")
                .contains("Get a certificate")
                .contains("/admin/sites/" + heldSite.get(SiteModel.ID) + "/page/" + SiteParts.DOMAINS_TAB);
            assertThat(adminGet("/admin/apps?text=apps-journey&filter.state=broken").body())
                .as("step 11: the state filter keeps the broken app alone")
                .contains(PREFIX + "forced-workload").doesNotContain(PREFIX + "lxc<");
            String dashboardNow = adminGet("/admin/dashboard").body();
            int heldRow = dashboardNow.indexOf("data-hh-dashboard-app=\"" + PREFIX + "forced-workload\"");
            assertThat(heldRow).as("step 11: the dashboard lists it").isNotNegative();
            assertThat(dashboardNow.substring(heldRow, dashboardNow.indexOf("</pl-list-item>", heldRow)))
                .as("step 11: with the broken glyph beside its Not working badge")
                .contains("data-cms-health=\"broken\"").contains("Not working");

            // 12. A certificate's expiry reads the same everywhere, in whole days (the dashboard's and the lists'
            //     "in 35 days", never "a month and 5 days from now"): an address's HTTPS cell, the Certificates list,
            //     and the Addresses list once it ends within the expiry alert's days (a working one ending later says
            //     the word alone there, board FO147 screen 1).
            Row certified = site(cleanup, "certified", "hohenheim:static", Map.of("root_path", "/tmp"), null);
            domain(certified, "certified.apps-journey.test", false);
            CertificateModel certificates = Models.get(CertificateModel.class);
            Row certificate = row(cleanup, certificates, Map.of(CertificateModel.NICE_NAME.getName(), PREFIX + "cert",
                CertificateModel.PROVIDER.getName(), CertificateModel.PROVIDER_CUSTOM,
                CertificateModel.STATUS.getName(), CertificateModel.STATUS_ACTIVE,
                CertificateModel.DOMAIN_NAMES_TEXT.getName(), "certified.apps-journey.test",
                CertificateModel.EXPIRES_ON.getName(),
                Now.instant().plus(Duration.ofDays(35)).plus(Duration.ofHours(1))));
            StateLineCell certifiedHttps = journeyWebsites().get(PREFIX + "certified").cells().https();
            assertThat(say(certifiedHttps.note())).as("step 12: the HTTPS cell counts whole days")
                .isEqualTo("Expires in 35 days");
            assertThat(certifiedHttps.note().resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 12: in Dutch too").isEqualTo("Verloopt over 35 dagen");
            assertThat(say(CertificateParts.stateCell(certificates.findById(certificate.get(CertificateModel.ID)))
                .detail())).as("step 12: the Certificates list says the same").isEqualTo("Expires in 35 days");
            assertThat(adminGet("/admin/domains?text=certified.apps-journey").body())
                .as("step 12: the Addresses list says a working one ending later as working, no ending")
                .contains("data-state=\"" + CertCoverage.ACTIVE.token() + "\"").doesNotContain("Expires in 35 days");
            certificate.set(CertificateModel.EXPIRES_ON, Now.instant().plus(Duration.ofDays(9)).plus(Duration.ofHours(1)));
            certificates.save(certificate);
            assertThat(adminGet("/admin/domains?text=certified.apps-journey").body())
                .as("step 12: and one ending within the alert's days by when it ends, never the browser's relative time")
                .contains("Expires in 9 days").doesNotContain("pl-relative-time");
            assertThat(say(CertificateExpiry.of(Now.instant().plus(Duration.ofHours(25)))))
                .as("step 12: one day").isEqualTo("Expires in 1 day");
            assertThat(say(CertificateExpiry.of(Now.instant().plus(Duration.ofHours(2)))))
                .as("step 12: the last day").isEqualTo("Expires today");
            assertThat(say(CertificateExpiry.of(Now.instant().minus(Duration.ofDays(3)).minus(Duration.ofHours(1)))))
                .as("step 12: and past it").isEqualTo("Expired 3 days ago");
            assertThat(say(CertificateExpiry.inSentence(
                    Now.instant().plus(Duration.ofDays(12)).plus(Duration.ofHours(1)))))
                .as("step 12: inside a sentence").isEqualTo("expires in 12 days");

            // 13. The Memory column of a running app nobody watches reads its last kept minute; one nothing was kept
            //     of reads no memory, never a zero; a linked server's row is never looked up here, its id being that
            //     server's.
            Deque<Runnable> store = new ArrayDeque<>();
            TrafficFixtures.countUnder(store, "apps-journey");
            cleanup.add(() -> store.forEach(Runnable::run));
            for (Row started : List.of(fromTemplate, docker)) {
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(started.get(InstanceModel.ID)))
                    .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING)
                    .assign(InstanceModel.STARTED_AT, Now.instant())
                    .bypassBehaviours()
                    .updateAll();
            }
            UsageCounting.AppSweep sweep = new UsageCounting.AppSweep();
            sweep.workload(fromTemplate.get(InstanceModel.ID), null, 300L * 1024 * 1024);
            sweep.count(Now.instant());
            @SuppressWarnings("unchecked")
            Function<Listed, Map<String, Object>> values = Objects.requireNonNull(((PanelResource<Listed>)
                Objects.requireNonNull(Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN))
                    .entryBySlug(HohenheimSlugs.APPS))).reads().values());
            Map<String, App> running = journeyApps();
            App lobby = running.get(PREFIX + "lobby");
            assertThat(say((Microcopy) values.apply(lobby).get("memory")))
                .as("step 13: the last kept minute").isEqualTo("300 MB");
            assertThat(values.apply(running.get(PREFIX + "docker"))).as("step 13: nothing kept, no memory")
                .doesNotContainKey("memory");
            assertThat(values.apply(new HeldApp(lobby.cells(), new HeldRecords.Holder("linked", "Linked", false,
                    null)))).as("step 13: a linked server's row with the same id is never looked up")
                .doesNotContainKey("memory");
        } finally {
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                cleanup.get(i).run();
            }
        }
    }

    /** @return this journey's apps, by name, as the operator's Apps list reads them now */
    private static Map<String, App> journeyApps() {
        Map<String, App> apps = new LinkedHashMap<>();
        for (App app : AppDirectory.read(Objects.requireNonNull(PanelRegistry.getBySlug("admin")),
                TenantConduits.operator())) {
            if (app.cells().name().startsWith(PREFIX)) {
                apps.put(app.cells().name(), app);
            }
        }
        return apps;
    }

    /** @return this journey's addresses of their own, by name, as the Sites list's readers read them now */
    private static Map<String, App> journeyWebsites() {
        Map<String, App> websites = new LinkedHashMap<>();
        for (App site : AppDirectory.websites(Objects.requireNonNull(PanelRegistry.getBySlug("admin")),
                TenantConduits.operator())) {
            if (site.cells().name().startsWith(PREFIX)) {
                websites.put(site.cells().name(), site);
            }
        }
        return websites;
    }

    /**
     * @return the framework fix cell of one app's row in the operator's Apps list, searched down to that app, from the
     *         cell to the row's end; null when its row offers no fix
     */
    private String fixCellOf(String name, int id) throws Exception {
        String list = adminGet("/admin/apps?text=" + name).body();
        int row = list.indexOf("data-row-key=\"" + Source.WORKLOAD.token() + "-" + id + "\"");
        assertThat(row).as(name + " is listed").isNotNegative();
        String markup = list.substring(row, list.indexOf("</pl-table-row>", row));
        int at = markup.indexOf("data-cms-health-fix");
        return at < 0 ? null : markup.substring(at);
    }

    private static void assertRow(App app, String madeFrom, String note, String address, String host,
                                  CertCoverage https, String target, String step) {
        assertThat(app).as(step + ": the app is listed").isNotNull();
        AppDirectory.Cells cells = app.cells();
        assertThat(cells.source()).as(step + ": " + cells.name() + " is read from its instance")
            .isEqualTo(Source.WORKLOAD);
        assertThat(cells.madeFrom()).as(step + ": what " + cells.name() + " is made from").isEqualTo(madeFrom);
        assertThat(cells.madeFromNote()).as(step + ": the quiet word beside it").isEqualTo(note);
        assertThat(cells.addressText()).as(step + ": " + cells.name() + "'s address").isEqualTo(address);
        assertThat(cells.host()).as(step + ": " + cells.name() + "'s server").isEqualTo(host);
        assertThat(cells.https() == null ? null : cells.https().state()).as(step + ": " + cells.name()
            + "'s HTTPS state").isEqualTo(https == null ? null : https.token());
        assertThat(app.target().toUrl()).as(step + ": " + cells.name() + " opens its record page").isEqualTo(target);
    }

    /** @return the one name stored for this site */
    private static Row domainOf(Row site) {
        return Models.get(SiteDomainModel.class).find()
            .where(SiteDomainModel.SITE_ID.eq(site.get(SiteModel.ID))).first();
    }

    private static Row site(List<Runnable> cleanup, String name, String kind, Map<String, Object> settings,
                            Integer instanceId) {
        Map<String, Object> values = new LinkedHashMap<>(Map.of(SiteModel.NAME.getName(), PREFIX + name,
            SiteModel.SLUG.getName(), PREFIX + name, SiteModel.UPSTREAM_KIND.getName(), kind,
            SiteModel.SETTINGS.getName(), settings, SiteModel.ENABLED.getName(), true));
        if (instanceId != null) {
            values.put(SiteModel.INSTANCE_ID.getName(), instanceId);
        }
        return row(cleanup, Models.get(SiteModel.class), values);
    }

    private static Row instance(List<Runnable> cleanup, String name, String kind, Map<String, Object> settings,
                                String status, int serverId) {
        return row(cleanup, Models.get(InstanceModel.class), Map.of(InstanceModel.NAME.getName(), PREFIX + name,
            InstanceModel.KIND.getName(), kind, InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(settings),
            InstanceModel.STATUS.getName(), status, InstanceModel.HOST_ID.getName(), serverId));
    }

    /**
     * An instance another record generates (a stack service, a database container), created and removed again inside
     * its owner's scope: outside it the row is read-only.
     */
    private static Row generated(List<Runnable> cleanup, String source, Identifier owner, int ownerId, String name,
                                 String kind, Map<String, Object> settings, int serverId) {
        InstanceModel instances = Models.get(InstanceModel.class);
        Row[] row = new Row[1];
        OwnedInstances.inScopeUnchecked(source, owner, ownerId, () -> {
            row[0] = instances.createEmptyRow();
            Map.of(InstanceModel.NAME.getName(), PREFIX + name, InstanceModel.KIND.getName(), kind,
                InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(settings),
                InstanceModel.STATUS.getName(), InstanceModel.STATUS_STOPPED,
                InstanceModel.HOST_ID.getName(), serverId).forEach(row[0]::set);
            instances.save(row[0]);
        });
        cleanup.add(() -> OwnedInstances.inScopeUnchecked(source, owner, ownerId,
            () -> HardDeletes.row(instances, row[0])));
        return row[0];
    }

    private static void domain(Row site, String hostname, boolean forceSsl) {
        SiteDomainModel domains = Models.get(SiteDomainModel.class);
        Row domain = domains.createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, site.get(SiteModel.ID));
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        domain.set(SiteDomainModel.FORCE_SSL, forceSsl);
        domains.save(domain);
    }

    /** Saves one row of these values, removed again when the journey ends. */
    private static Row row(List<Runnable> cleanup, Model model, Map<String, Object> values) {
        Row row = model.createEmptyRow();
        values.forEach(row::set);
        model.save(row);
        cleanup.add(() -> HardDeletes.row(model, row));
        return row;
    }
}
