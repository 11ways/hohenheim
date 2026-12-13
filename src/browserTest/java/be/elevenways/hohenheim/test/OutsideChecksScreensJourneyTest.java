package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.hohenheim.server.outside.CheckFailure;
import be.elevenways.hohenheim.server.outside.CheckFamily;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.outside.OutsideFigures;
import be.elevenways.hohenheim.server.outside.CheckTarget;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.data.FacetUrlState;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.traffic.common.TrafficGranularity;
import be.elevenways.zenit.traffic.common.TrafficHit;
import be.elevenways.zenit.traffic.server.TrafficStore;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.TimeoutError;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the checks from outside show: the Addresses list's marks, answer times and shares, and an address's Uptime
 * tab with its rows per asking server, its figures, its months, its answer-time graph and its closed outages, all
 * from rounds counted into the asks store over three months.
 *
 * AIDEV-NOTE: the asks store is the test's own (TrafficFixtures.countUnder), fed in time order while the clock stands
 * at the first day, then the clock is MOVED to 14-03-2027 15:20:30 office time (the board's moment) to read; the
 * sites are switched off, so no round of a running task asks their names. Every share is exact: a day counts ten
 * rounds, the day before the last hour one an hour (so the Day graph draws a line across the day), the last hour one
 * a minute (board FO147: 11 answered, 23 not, 26 answered, the fiftieth minute slow). The askers are this server
 * (it leads) and "Aalst", a name no longer linked, so the rows stand in the cluster's order, not by name.
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class OutsideChecksScreensJourneyTest extends HohenheimTestBase {

    private static final LocalDateTime FIRST = LocalDateTime.of(2026, 12, 20, 0, 0);
    private static final LocalDateTime DAY = LocalDateTime.of(2027, 3, 13, 16, 30);
    private static final LocalDateTime HOUR = LocalDateTime.of(2027, 3, 14, 14, 21);
    private static final LocalDateTime END = LocalDateTime.of(2027, 3, 14, 15, 20, 30);

    @Test
    void theListAndAnAddressesUptimeSayWhatTheAsksCounted() throws Exception {
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        Duration offset = Now.offset();
        cleanUp.push(() -> Now.setOffset(offset));
        String tag = McpCalls.letters();
        try {
            TrafficFixtures.countUnder(cleanUp, "outside-" + tag);
            moveTo(FIRST);
            TrafficStore store = Objects.requireNonNull(HohenheimTraffic.store(HohenheimTraffic.Counted.ASKS));
            Row site = site("Jellyfin", cleanUp);
            Row films = domain(site, "films.example.be");
            Row down = domain(site, "down.example.be");
            Row six = domain(site, "six.example.be");
            String filmsKey = key(films);

            // The rounds: ten a day from 20-12-2026, one failed on 09-01 and two on 02-03; one an hour from 13-03 16:30
            // through 14-03 13:30, all answered; the last hour per minute, each asker's own row beside them (Aalst
            // failing twice more around 15:07); down's last ten minutes and six's last half hour answered nothing.
            for (LocalDate day = FIRST.toLocalDate(); day.isBefore(END.toLocalDate()); day = day.plusDays(1)) {
                int failed = day.equals(LocalDate.of(2027, 1, 9)) ? 1 : day.equals(LocalDate.of(2027, 3, 2)) ? 2 : 0;
                for (int i = 0; i < 10; i++) {
                    count(store, filmsKey, day.atTime(12, 0).plusSeconds(i), i < failed ? failure() : 200, 84);
                }
            }
            for (LocalDateTime at = DAY; at.isBefore(HOUR); at = at.plusHours(1)) {
                count(store, filmsKey, at, 200, 90 + at.getHour());
            }
            String own = LinkedServers.ownName();
            for (int minute = 0; minute < 60; minute++) {
                LocalDateTime at = HOUR.plusMinutes(minute).plusSeconds(5);
                boolean fails = minute >= 11 && minute <= 33;
                count(store, filmsKey, at, fails ? failure() : 200, minute == 50 ? 900 : 84);
                count(store, filmsKey + CheckRounds.PER_ASKER + own, at, fails ? failure() : 200, 0);
                count(store, filmsKey + CheckRounds.PER_ASKER + "Aalst", at,
                    fails || minute == 46 || minute == 47 ? failure() : 200, 0);
                if (minute >= 50) {
                    count(store, key(down), at, failure(), 0);
                }
                if (minute >= 30) {
                    count(store, key(six), at, CheckFailure.NO_ANSWER.status(CheckFamily.IPV6), 0);
                }
            }
            moveTo(END);
            // The harness session ended months ago on the moved clock: the operator signs in again now.
            String session = sessionFor(TenantConduits.operatorUser().get(UserModel.ID)).token();
            outage(cleanUp, open(key(down), down, at(14, 31)).withReason(CheckFailure.NO_ANSWER, null));
            outage(cleanUp, open(key(six), six, at(9, 12)).withFamily(CheckFamily.IPV6));
            Instant closedFrom = at(14, 31).minus(Duration.ofDays(30));
            outage(cleanUp, closed(site, address(films), closedFrom, closedFrom.plusSeconds(23 * 60 + 8))
                .withReason(CheckFailure.POINTS_ELSEWHERE, "203.0.113.9"));
            Instant insideFrom = LocalDateTime.of(2027, 2, 2, 3, 12).atZone(zone()).toInstant();
            outage(cleanUp, closed(site, null, insideFrom, insideFrom.plusSeconds(8 * 60 + 2)));

            // 1. The list says who asks (this server is linked to no other) and adds its three columns.
            String list = "/admin/domains" + listQuery("hostname contains \".example.be\"");
            String html = httpGet(list, session).body();
            assertThat(html).as("step 1: the single server's sentence above the rows")
                .contains("Nothing asks these addresses from outside: this server is linked to no other.");
            assertThat(html).as("step 1: its three columns").contains(">Recent<").contains(">Answers in<")
                .contains(">30 days<");

            // 2. Each row: the last 30 asks as marks (four failed, one slow at 15:11), the answer time, the share of
            //    30 days; a row that is not fine says what since when, the family that fails named.
            // The board's width, at which the list is a table.
            page.setViewportSize(1500, 1000);
            navigateToAppAs(list, session);
            waitForHydration();
            assertThat(page.locator("[data-cms-cluster-header] [data-cms-cluster-links] pl-button").allTextContents()
                .stream().map(String::trim).toList()).as("step 2: Watch something elsewhere, then Add address, beside"
                    + " the page's heading").containsExactly("Watch something elsewhere", "Add address");
            assertThat(page.locator(".cms-list-page-header pl-page-header-actions").count())
                .as("step 2: so the sentence under it stands alone").isZero();
            assertThat(page.locator(".cms-list-page-header pl-page-header-lead").first().textContent())
                .as("step 2: the sentence").contains("Nothing asks these addresses from outside");
            Locator filmsMarks = cell(films, "outside_recent").locator(".mark");
            assertThat(filmsMarks.count()).as("step 2: thirty marks").isEqualTo(30);
            assertThat(states(filmsMarks)).as("step 2: 14:51 to 15:20, the newest on the right").isEqualTo(
                List.of(Map.entry("failed", 4), Map.entry("good", 16), Map.entry("slow", 1), Map.entry("good", 9)));
            assertThat(cell(films, "outside_recent").locator(".marks").getAttribute("aria-label"))
                .as("step 2: read as one image")
                .isEqualTo("30 asks in the last half hour, 4 without an answer, 1 slow, the last at 15:20");
            assertThat(cell(films, "outside_answer").textContent().trim()).as("step 2: the answer time now")
                .matches("8[34](\\.\\d)? ms");
            assertThat(cell(films, "outside_answer").locator("[data-failing]").count()).as("step 2: plain").isZero();
            assertThat(cell(films, "outside_share").textContent().trim()).as("step 2: 357 of 382 answered")
                .isEqualTo("93.45%");
            assertThat(cell(down, "outside_answer").textContent().trim()).as("step 2: what is wrong since when")
                .isEqualTo("No answer since 14:31");
            assertThat(cell(down, "outside_answer").locator("[data-failing]").count()).as("step 2: marked")
                .isEqualTo(1);
            assertThat(cell(down, "outside_share").textContent().trim()).as("step 2: none of ten").isEqualTo("0%");
            assertThat(cell(six, "outside_answer").textContent().trim()).as("step 2: one family named")
                .isEqualTo("No IPv6 answer since 09:12");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/outside-checks-addresses.png"))
                .setFullPage(true));

            // 3. A page of six addresses costs the statements and the files of a page of one.
            for (int i = 0; i < 3; i++) {
                Row more = domain(site, "extra" + i + ".example.be");
                count(store, key(more), END.minusMinutes(1), 200, 40);
            }
            String one = "/admin/domains" + listQuery("hostname contains \"films.example.be\"");
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
            probe.requireFlat(() -> fetched(one, session), () -> fetched(list, session), "step 3: one address or six");
            long before = store.fileReads();
            fetched(one, session);
            long few = store.fileReads() - before;
            before = store.fileReads();
            fetched(list, session);
            assertThat(store.fileReads() - before).as("step 3: the same files for six (%d for one)", few)
                .isEqualTo(few);

            // 4. The address's Uptime tab: its lead says how long its certificate stays valid; a row of marks per
            //    asking server in the cluster's order, this server (which leads) first (Aalst's two more failures its
            //    own), the figures exact and plain, the months with a whole 100% quiet, the graph with Traffic's period
            //    switch drawing the whole day in the board's words, and the closed outages in words.
            Row certificate = Models.get(CertificateModel.class).createEmptyRow();
            certificate.set(CertificateModel.NICE_NAME, "films-" + tag);
            certificate.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_LETSENCRYPT);
            certificate.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
            certificate.set(CertificateModel.KEY_HOLDER, CertificateModel.KEY_HOLDER_HOHENHEIM);
            certificate.set(CertificateModel.DOMAIN_NAMES_TEXT, address(films));
            certificate.set(CertificateModel.EXPIRES_ON, END.plusDays(65).atZone(zone()).toInstant());
            Models.get(CertificateModel.class).save(certificate);
            cleanUp.push(() -> HardDeletes.row(Models.get(CertificateModel.class), certificate));
            String uptime = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DOMAINS,
                films.get(SiteDomainModel.ID), HohenheimSlugs.Tab.UPTIME).toUrl();
            navigateToAppAs(uptime, session);
            waitForHydration();
            assertThat(page.content()).as("step 4: the lead in the board's sentences, the certificate quietly in it")
                .contains("Serves Jellyfin.")
                .contains("HTTPS works: the certificate is valid for another 65 days, until")
                .doesNotContain("Address of Jellyfin");
            assertThat(page.locator("[data-hh-uptime-asked]").textContent())
                .as("step 4: who asks, since when").startsWith("Asked from outside every minute by");
            assertThat(page.locator("[data-hh-uptime-asker]").evaluateAll(
                    "rows => rows.map(r => r.getAttribute('data-hh-uptime-asker'))"))
                .as("step 4: the leading server first, then one no longer linked").isEqualTo(List.of(own, "Aalst"));
            assertThat(states(page.locator("[data-hh-uptime-asker='" + own + "'] .mark"))).as("step 4: this server")
                .isEqualTo(List.of(Map.entry("good", 11), Map.entry("failed", 23), Map.entry("good", 26)));
            assertThat(states(page.locator("[data-hh-uptime-asker='Aalst'] .mark"))).as("step 4: Aalst disagrees")
                .isEqualTo(List.of(Map.entry("good", 11), Map.entry("failed", 23), Map.entry("good", 12),
                    Map.entry("failed", 2), Map.entry("good", 12)));
            assertThat(page.locator("[data-hh-uptime-figures] pl-stat-card[variant='plain']").count())
                .as("step 4: five plain figures, no tiles").isEqualTo(5);
            assertThat(figure("answer")).as("step 4: answers in").matches(".*8[34](\\.\\d)? ms.*");
            assertThat(figure("day")).as("step 4: 59 of the last 82").contains("71.95%");
            assertThat(figure("month")).as("step 4: 357 of 382").contains("93.45%");
            assertThat(figure("since")).as("step 4: 896 of 922 since 20-12-2026").contains("97.18%");
            assertThat(figure("slower")).as("step 4: one of 357 answers above 500 ms").contains("0.28%")
                .contains("500 ms");
            Locator year = page.locator("[data-hh-uptime-year='2027'] pl-table-cell");
            assertThat(List.of(year.nth(1).textContent().trim(), year.nth(2).textContent().trim(),
                year.nth(3).textContent().trim(), year.nth(4).textContent().trim(), year.nth(13).textContent().trim()))
                .as("step 4: January, February, March, April, the year")
                .isEqualTo(List.of("99.67%", "100%", "88.2%", "", "96.75%"));
            assertThat(page.locator("[data-hh-uptime-year='2026'] [data-hh-uptime-whole] .hh-uptime-muted")
                .textContent()).as("step 4: last year whole, quiet").isEqualTo("100%");
            assertThat(page.locator("[data-hh-traffic-chart='times']").count()).as("step 4: the graph").isEqualTo(1);
            String line = "[data-hh-traffic-chart='times'] g:not(.series-guide) > .series-line";
            String usual = (String) page.locator(line).first().getAttribute("d");
            assertThat(usual.split("[ML]").length - 1).as("step 4: the Day view draws each of its 24 hours: " + usual)
                .isEqualTo(24);
            // The usual answer is drawn first and the slowest 5 percent over it: with one ask an hour both are that
            // ask's time, so the dashed line covers the solid one wherever they meet (board FO147: two lines apart).
            assertThat(page.locator(line).count()).as("step 4: both lines are drawn").isEqualTo(2);
            assertThat(page.locator("[data-hh-traffic-chart='times']").textContent()).as("step 4: the board's words")
                .contains("Usual answer").contains("Slowest 5 percent")
                .contains("Per hour, as " + own + " measured it.");
            assertThat(page.locator("[data-hh-traffic-periods] pl-nav-item").count()).as("step 4: its switch")
                .isEqualTo(4);
            Locator outages = page.locator("[data-hh-uptime-outage]");
            assertThat(outages.count()).as("step 4: two closed outages").isEqualTo(2);
            assertThat(outages.nth(0).textContent()).as("step 4: the newest, from outside")
                .contains("23m8s").contains("No answer from outside: the name points to 203.0.113.9");
            assertThat(outages.nth(1).textContent()).as("step 4: the inside reading's")
                .contains("8m2s").contains("Jellyfin itself did not answer");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/outside-checks-uptime.png"))
                .setFullPage(true));

            // 5. The address's own slow limit, set on its Address tab, is read when its pages are: above 1 s none
            //    of the last 30 days' answers was slow, and the list's mark at 15:11 is a good one.
            films.set(SiteDomainModel.SLOW_MILLIS, 1000);
            Models.get(SiteDomainModel.class).save(films);
            navigateToAppAs(uptime, session);
            waitForHydration();
            assertThat(figure("slower")).as("step 5: the address's own limit").contains("Slower than 1 s")
                .contains(" 0%").doesNotContain("0.28%");
            navigateToAppAs(list, session);
            waitForHydration();
            assertThat(states(cell(films, "outside_recent").locator(".mark"))).as("step 5: the list's marks follow it")
                .isEqualTo(List.of(Map.entry("failed", 4), Map.entry("good", 26)));

            // 6. Watched elsewhere (board FO147 screens 1 and 5): what the operator watches stands among the
            //    addresses, "Elsewhere" where an app would stand, found by its name, its marks and answer time from
            //    its own asks; a report-in thing's address to call is shown under the rows once, to the account that
            //    added it, and never again.
            // An open Addresses list redraws when a thing is added and would be the page shown the address: the
            // browser leaves the list first.
            navigateToAppAs(uptime, session);
            waitForHydration();
            McpHttpSession operator = McpCalls.presetSession(Objects.requireNonNull(
                    McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)), URI.create("http://localhost:" + APP.port()
                    + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME), TenantConduits.operatorUser().get(UserModel.ID),
                "Operator");
            UUID nas = watched(cleanUp, operator.call("watch_set", Map.of("kind", "web",
                "address", "https://nas.example.be/", "word", "Synology")), "step 6: the NAS");
            UUID backup = watched(cleanUp, operator.call("watch_set", Map.of("kind", "reports_in",
                "name", "Nightly backup", "rhythm_minutes", 1440)), "step 6: the backup");
            UUID mail = watched(cleanUp, operator.call("watch_set", Map.of("kind", "port", "name", "Mail",
                "address", "mail.example.be", "port", 25, "asked_from", own)), "step 6: a port one server asks");
            // Switched off, as the sites are, so no running round asks them while the test counts their asks.
            Models.get(WatchedThingModel.class).find().where(WatchedThingModel.ID.in(List.of(nas, mail)))
                .assign(WatchedThingModel.ENABLED, false).updateAll();
            Models.get(WatchedThingModel.class).find().where(WatchedThingModel.NAME.eq("Nightly backup"))
                .assign(WatchedThingModel.ENABLED, false).updateAll();
            // A long address beside them, the one Starfleet showed broken mid-word (seen in the screenshot below).
            // AIDEV-TODO: zenit-cms breaks a one-word title inside the word while its card holds no slack at full
            // share (app.scss one-word title: --cms-title-share 0), so at 1500 it still wraps; the fix is that rule's.
            domain(site, "microcopy.starfleet.life");
            // The asks store only moves forward (a stamp in a closed minute counts in the open one), so the NAS's
            // half hour is counted after everything above and the clock follows it.
            LocalDateTime later = END.plusMinutes(30);
            for (int minute = 0; minute < 30; minute++) {
                count(store, CheckTarget.thingKey(nas), later.minusMinutes(29 - minute), 200, 412);
                // A report is judged as answered at once: counted at 0 ms.
                count(store, CheckTarget.thingKey(backup), later.minusMinutes(29 - minute), 200, 0);
                // The mail port was asked once, a quarter of an hour ago.
                if (minute == 14) {
                    count(store, CheckTarget.thingKey(mail), later.minusMinutes(29 - minute), 200, 31);
                }
            }
            moveTo(later);
            // The backup's job reported in just now (15:50), as its call to the report route stamps it.
            SiteOutages.reported(backup);
            // The whole list, as the board draws it: a thing's name is no host name.
            navigateToAppAs("/admin/domains", session);
            waitForHydration();
            // The scroll area decides table or cards once it measured the rows: two frames after hydration.
            page.evaluate("() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))");
            Locator area = page.locator(".cms-table-scroll").first();
            assertThat(area.getAttribute("data-pl-fit-stack"))
                .as("step 6: at the board's width (1500) the list is a table, never cards: %s", widths()).isNull();
            Locator thing = page.locator("pl-table-row[data-row-key='" + CheckTarget.thingKey(nas) + "']");
            assertThat(thing.locator("pl-table-cell[data-column='hostname']").textContent()).as("step 6: its address")
                .contains("nas.example.be");
            assertThat(thing.locator("pl-table-cell[data-column='app']").textContent().trim())
                .as("step 6: Elsewhere").isEqualTo("Elsewhere");
            Locator mailRow = page.locator("pl-table-row[data-row-key='" + CheckTarget.thingKey(mail) + "']");
            assertThat(mailRow.locator("pl-table-cell[data-column='app']").textContent().trim())
                .as("step 6: Elsewhere, as every thing").isEqualTo("Elsewhere");
            assertThat(mailRow.locator("pl-table-cell[data-column='hostname'] [data-cms-second-line]").textContent()
                .trim()).as("step 6: a thing one server asks says which, under its name")
                .isEqualTo("Asked from " + own);
            assertThat(states(thing.locator("pl-table-cell[data-column='outside_recent'] .mark")))
                .as("step 6: its own asks").isEqualTo(List.of(Map.entry("good", 30)));
            assertThat(thing.locator("pl-table-cell[data-column='outside_answer']").textContent().trim())
                .as("step 6: its answer time").matches("41[12](\\.\\d)? ms");
            assertThat(page.locator("pl-table-row[data-row-key='" + CheckTarget.thingKey(backup) + "'] pl-table-cell"
                + "[data-column='outside_answer']").textContent().trim())
                .as("step 6: a thing that reports in says when it last did, never 0 ms").isEqualTo("Reported 15:50");
            assertThat(thing.locator("pl-table-cell[data-column='hostname'] button[data-cms-row-opener='"
                + CheckTarget.thingKey(nas) + "']").count())
                .as("step 6: its address opens it (board FO147 screen 1: a link)").isEqualTo(1);
            assertThat(page.content()).as("step 6: the backup's address, once")
                .contains("Nightly backup reports in when its job calls /api/report-in");
            // 6a. Marks are asks, the newest on the right: the mail port asked once stands at the row's end.
            assertThat(states(page.locator("pl-table-row[data-row-key='" + CheckTarget.thingKey(mail)
                + "'] pl-table-cell"
                + "[data-column='outside_recent'] .mark"))).as("step 6a: one ask, at the right end")
                .isEqualTo(List.of(Map.entry("none", 29), Map.entry("good", 1)));
            // 6b. A cell holding nothing draws nothing, so a stacked card prints no label over it (Cms.blankCell).
            assertThat(thing.locator("pl-table-cell[data-column='points_here'], pl-table-cell[data-column='"
                + "certificate']").evaluateAll("cells => cells.map(c => c.matches(':empty'))"))
                .as("step 6b: the NAS's Points here and HTTPS are empty").isEqualTo(List.of(true, true));
            // 6c. An address's title and a watched thing's are one kind of title, drawn alike (.cms-row-link).
            String ownTitle = (String) cell(films, "hostname").locator(".cms-row-link").first()
                .evaluate("l => getComputedStyle(l).color");
            assertThat((String) thing.locator("pl-table-cell[data-column='hostname'] .cms-row-link").first()
                .evaluate("l => getComputedStyle(l).color")).as("step 6c: the same colour as an address's title")
                .isEqualTo(ownTitle);
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/outside-checks-elsewhere.png"))
                .setFullPage(true));
            // The search box's own term: a thing's name is no host name, so no rule on the address column words it.
            navigateToAppAs("/admin/domains?" + FacetUrlState.TEXT_PARAM + "=nas.example", session);
            waitForHydration();
            page.waitForCondition(() -> cell(films, "outside_recent").count() == 0);
            assertThat(page.locator("pl-table-row[data-row-key]").evaluateAll(
                    "rows => rows.map(r => r.getAttribute('data-row-key'))"))
                .as("step 6: found by its name alone").isEqualTo(List.of(CheckTarget.thingKey(nas)));
            assertThat(page.content()).as("step 6: and the address is never shown again")
                .doesNotContain("reports in when its job calls");
            // 6e. A typed rule on the address column finds a watched thing by its shown name, as the search box does;
            //     a rule the list cannot apply is said above the rows, never every row in silence.
            navigateToAppAs("/admin/domains" + listQuery("hostname contains \"Nightly backup\""), session);
            waitForHydration();
            assertThat(page.locator("pl-table-row[data-row-key]").evaluateAll(
                    "rows => rows.map(r => r.getAttribute('data-row-key'))"))
                .as("step 6e: the rule finds the backup alone").isEqualTo(List.of(CheckTarget.thingKey(backup)));
            navigateToAppAs("/admin/domains" + listQuery("zqxwv"), session);
            waitForHydration();
            assertThat(page.locator("[data-cms-filter-dropped]").textContent()).as("step 6e: an unusable rule")
                .contains("Nothing was filtered");
            navigateToAppAs("/admin/domains", session);
            waitForHydration();
            // 6f. The offers of the watched things' rows (their change and remove) cost the statements of one thing
            //     for three: a search showing the own addresses and the NAS alone (named by its address), or every row.
            DatasourceProbe.on((SqlDatasource) Datasources.getDefault()).requireFlat(
                () -> fetched("/admin/domains?" + FacetUrlState.TEXT_PARAM + "=example", session),
                () -> fetched("/admin/domains", session), "step 6f: one watched thing or three");

            // 7. The form behind Watch something elsewhere opens on a web address (its address field shown), offers
            //    the kinds in their words and says Watch it; a target its outbound guard refuses is asked once as the
            //    answers change, and says so, nothing added (the validation-only lane). A declared public address
            //    gives this server a family to ask over, as OutsideChecksJourneyTest step 0c does.
            long things = Models.get(WatchedThingModel.class).find().count();
            try (PointedNames declared = new PointedNames("pointed.example.be", "198.51.100.77")) {
                page.locator("[data-cms-cluster-header] [data-cms-cluster-links] pl-button")
                    .filter(new Locator.FilterOptions().setHasText("Watch something elsewhere")).click();
                Locator dialog = page.locator("form[data-cms-action-input]:visible");
                dialog.waitFor();
                // The dialog fetches its form when it opens: the kinds stand once it arrived (or a failure said why).
                page.waitForCondition(() -> !dialog.innerText().contains("Loading the form"));
                assertThat(dialog.innerText()).as("step 7: the kinds")
                    .contains("A web address").contains("A port").contains("A name").contains("Ping")
                    .contains("It reports in by itself");
                assertThat(dialog.innerText()).as("step 7: one quiet sentence, no help under a field its label says"
                        + " (the status field's line: %s)", dialog.evaluate("form => { const s = form.querySelector("
                        + "\"[name='expected_status']\"); const chain = []; for (let e = s; e && e !== form;"
                        + " e = e.parentElement) chain.push(e.tagName.toLowerCase() + (e.className ? '.'"
                        + " + String(e.className).trim().replace(/\\s+/g, '.') : '')); return 'notes '"
                        + " + form.querySelectorAll('[data-zf-row-note]').length + ', lines '"
                        + " + form.querySelectorAll('.zf-row-line').length + ', chain ' + chain.join(' < '); }"))
                    .contains("Name, word and status are optional.")
                    .doesNotContain("What the list and the alerts call it instead of its address.");
                assertThat(dialog.locator("input[name='address']").isVisible()).as("step 7: a web address, chosen")
                    .isTrue();
                assertThat(page.locator("pl-button:visible").filter(new Locator.FilterOptions().setHasText("Watch it"))
                    .count()).as("step 7: the button says what it does").isEqualTo(1);
                // The board's dialog: wide enough for the kinds on one line and "More" folded.
                assertThat(page.locator(".pl-alertdialog-modal--wide:visible").count()).as("step 7: the wide dialog")
                    .isEqualTo(1);
                assertThat(dialog.locator("pl-toggle-group-item").evaluateAll(
                        "items => new Set(items.map(i => Math.round(i.getBoundingClientRect().top))).size"))
                    .as("step 7: the kinds on one line").isEqualTo(1);
                assertThat(dialog.locator(".zf-section-label").first().textContent().trim())
                    .as("step 7: the folded section's title").isEqualTo("More");
                // "Asked from" opens on its empty choice, "Every server" (plumage's pl-select: the empty option is the
                // chosen one while nothing is); the status is typed, never stepped; the one quiet sentence stands
                // under the word and the status as a pair (FormRow.noted), not between a label and its field.
                assertThat(dialog.locator("pl-select[name='asked_from'] .pl-select-value").textContent().trim())
                    .as("step 7: asked from every server").isEqualTo("Every server");
                Locator status = dialog.locator("pl-number-input[name='expected_status']");
                assertThat((Boolean) status.evaluate("n => n.hasAttribute('steppers')")).as("step 7: no steppers")
                    .isFalse();
                assertThat((Boolean) dialog.locator("[data-zf-row-note]").evaluate("(note, field) =>"
                        + " note.getBoundingClientRect().top >= field.getBoundingClientRect().bottom",
                    status.elementHandle())).as("step 7: the sentence under the pair").isTrue();
                dialog.locator("input[name='name']").fill("NAS");
                dialog.locator("input[name='address']").fill("http://127.0.0.1/");
                dialog.locator("input[name='address']").dispatchEvent("change");
                Locator asked = dialog.locator("[data-cms-action-input-summary]");
                try {
                    page.waitForCondition(() -> !asked.textContent().isBlank());
                } catch (TimeoutError nothingSaid) {
                    // Read below: an empty summary says so in the assertion itself.
                }
                assertThat(asked.textContent().trim()).as("step 7: asked just now, refused")
                    .isEqualTo("Cannot be asked from here: not a public address");
                assertThat(Models.get(WatchedThingModel.class).find().count()).as("step 7: nothing added")
                    .isEqualTo(things);
                page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/outside-checks-watch.png"))
                    .setFullPage(true));
                page.keyboard().press("Escape");
            }

            // 7b. A watched thing's row opens the same form for a change (the board draws it no page): its stored
            //     settings in it, its header's secret not sent back; saved, the thing holds the new name.
            page.locator("button[data-cms-row-opener='" + CheckTarget.thingKey(nas) + "']").click();
            Locator change = page.locator("form[data-cms-action-input]:visible");
            change.waitFor();
            page.waitForCondition(() -> !change.innerText().contains("Loading the form"));
            assertThat(change.locator("input[name='address']").inputValue()).as("step 7b: its stored address")
                .isEqualTo("https://nas.example.be/");
            change.locator("input[name='name']").fill("NAS");
            page.locator("[data-cms-confirm-ok]:visible").click();
            page.waitForCondition(() -> "NAS".equals(Models.get(WatchedThingModel.class).find().noCache()
                .where(WatchedThingModel.ID.eq(nas)).first().get(WatchedThingModel.NAME)));
            assertThat(Models.get(WatchedThingModel.class).find().noCache().where(WatchedThingModel.ID.eq(nas))
                .first().get(WatchedThingModel.WORD)).as("step 7b: the rest kept").isEqualTo("Synology");

            // 8. Down from outside while up inside (board FO147 screen 2): the app's page says it once, in the
            //    alert's words, in its health band (a red names the verdict the band met instead).
            site.set(SiteModel.ENABLED, true);
            Models.get(SiteModel.class).save(site);
            assertThat(Models.get(SiteModel.class).find().noCache().where(SiteModel.ID.eq(site.get(SiteModel.ID)))
                .first().get(SiteModel.ENABLED)).as("step 8: the site is switched on").isTrue();
            Row told = open(key(films), films, at(14, 31)).withReason(CheckFailure.POINTS_ELSEWHERE, "203.0.113.9")
                .row();
            told.set(SiteOutageModel.DOWN_ALERTED_AT, at(14, 34));
            told.set(SiteOutageModel.ASKED_BY, "Robbedoes, Kuifje");
            outage(cleanUp, new Outage(told));
            String app = CmsRoutes.open(HohenheimSlugs.ADMIN, HohenheimSlugs.SITES, site.get(SiteModel.ID)).toUrl();
            ProxyServer previous = ServerMain.getProxyServer();
            try {
                // 8a. No proxy runs here, so the server's own check of the site says nothing: the notice stands
                //     without the sentence that it answers inside.
                navigateToAppAs(app, session);
                waitForHydration();
                assertThat(healthSaid()).as("step 8a: the notice, in the alert's words")
                    .contains("Visitors cannot reach films.example.be")
                    .contains("Robbedoes and Kuifje have had no answer from films.example.be since")
                    .contains("the name points to 203.0.113.9, not to " + own + ".")
                    .doesNotContain("itself");
                // 8b. A proxy routes the site and its own check says it answers: the server itself answers it.
                ProxyServer proxy = ProxyTestSupport.startProxy();
                ServerMain.adoptProxyServer(proxy);
                try {
                    navigateToAppAs(app, session);
                    waitForHydration();
                    assertThat(healthSaid()).as("step 8b: the notice, the server itself answering")
                        .contains("Visitors cannot reach films.example.be")
                        .contains("the name points to 203.0.113.9, not to " + own + ".")
                        .contains("On " + own + " itself Jellyfin answers.");
                    page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/outside-checks-down.png"))
                        .setFullPage(true));
                } finally {
                    proxy.stop();
                }
            } finally {
                ServerMain.adoptProxyServer(previous);
                site.set(SiteModel.ENABLED, false);
                Models.get(SiteModel.class).save(site);
            }

            // 9. Missing days invalidate shares, not intact hourly probes with deliberately unknown body sizes.
            Instant end = END.atZone(zone()).toInstant();
            TrafficFixtures.lost(HohenheimTraffic.Counted.ASKS, TrafficGranularity.DAY, end);
            var damaged = OutsideFigures.uptime(filmsKey, Duration.ofSeconds(1), List.of(own), end, zone());
            assertThat(damaged.warning().key()).isEqualTo("partial_periods");
            assertThat(damaged.day()).isNotNull();
            assertThat(damaged.month()).isNull();
            assertThat(damaged.since()).isNull();
            assertThat(damaged.slower()).isNull();
            assertThat(damaged.years()).extracting(OutsideFigures.Year::year).containsExactly(2026);
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }

    // -- fixtures --------------------------------------------------------------

    /** A row of an outage, built as the watch writes it. */
    private record Outage(Row row) {

        Outage withReason(CheckFailure reason, String detail) {
            this.row.set(SiteOutageModel.REASON, reason.token());
            this.row.set(SiteOutageModel.DETAIL, detail);
            return this;
        }

        Outage withFamily(CheckFamily family) {
            this.row.set(SiteOutageModel.FAMILY, family.token());
            return this.withReason(CheckFailure.NO_ANSWER, null);
        }
    }

    private static Outage open(String key, Row domain, Instant since) {
        Row row = Models.get(SiteOutageModel.class).createEmptyRow();
        row.set(SiteOutageModel.OPEN_KEY, key);
        row.set(SiteOutageModel.SITE_ID, domain.get(SiteDomainModel.SITE_ID));
        row.set(SiteOutageModel.ADDRESS, address(domain));
        row.set(SiteOutageModel.UP_SEEN_AT, since.minus(Duration.ofDays(1)));
        row.set(SiteOutageModel.DOWN_SINCE, since);
        return new Outage(row);
    }

    private static Outage closed(Row site, String address, Instant from, Instant until) {
        Row row = Models.get(SiteOutageModel.class).createEmptyRow();
        row.set(SiteOutageModel.SITE_ID, site.get(SiteModel.ID));
        row.set(SiteOutageModel.ADDRESS, address);
        row.set(SiteOutageModel.DOWN_SINCE, from);
        row.set(SiteOutageModel.ENDED_AT, until);
        return new Outage(row);
    }

    private static void outage(Deque<Runnable> cleanUp, Outage outage) {
        Models.get(SiteOutageModel.class).save(outage.row());
        cleanUp.push(() -> HardDeletes.row(Models.get(SiteOutageModel.class), outage.row()));
    }

    /** @return the thing a watch_set answer named by its code, removed after the test */
    private static UUID watched(Deque<Runnable> cleanUp, McpHttpSession.Answer added, String step) {
        assertThat(added.error()).as("%s: %s", step, added.text()).isFalse();
        UUID id = UUID.fromString(Objects.requireNonNull(RecordCodes.keyOfCode(WatchedThingModel.MODEL_ID,
            McpCalls.codeIn(added.text(), "W")), step + ": its code names it"));
        cleanUp.push(() -> {
            SiteOutages.forgetThing(id);
            HardDeletes.where(Models.get(WatchedThingModel.class), WatchedThingModel.ID.eq(id));
        });
        return id;
    }

    /** @return a switched-off site, so no running round asks its names; on, it serves nothing, an empty answer */
    private static Row site(String name, Deque<Runnable> cleanUp) {
        Row site = ProxyTestSupport.setupSite("hohenheim:static", name, "outside-" + McpCalls.letters(),
            new LinkedHashMap<>());
        site.set(SiteModel.ENABLED, false);
        Models.get(SiteModel.class).save(site);
        cleanUp.push(() -> HardDeletes.row(Models.get(SiteModel.class), site));
        return site;
    }

    private static Row domain(Row site, String hostname) {
        ProxyTestSupport.addDomain(site, hostname, "exact", null, false);
        Row domain = Models.get(SiteDomainModel.class).find().where(SiteDomainModel.HOSTNAME.eq(hostname)).first();
        return Objects.requireNonNull(domain, hostname);
    }

    private static String address(Row domain) {
        return domain.get(SiteDomainModel.HOSTNAME);
    }

    private static String key(Row domain) {
        return CheckTarget.addressKey(address(domain));
    }

    private static int failure() {
        return CheckFailure.NO_ANSWER.status(CheckFamily.IPV4);
    }

    /** Counts one round's verdict into the asks store at a moment of office time, as CheckRounds counts it. */
    private static void count(TrafficStore store, String source, LocalDateTime at, int status, long millis) {
        store.record(new TrafficHit(at.atZone(zone()).toInstant(), source, "outside.example.be", "/", "web", status,
            0L, -1L, millis * 1000, "round", null, null));
    }

    private static Instant at(int hour, int minute) {
        return END.toLocalDate().atTime(hour, minute).atZone(zone()).toInstant();
    }

    /** @return the office zone as the server reads it now, its settings loaded */
    private static ZoneId zone() {
        return OfficeZone.office();
    }

    private static void moveTo(LocalDateTime moment) {
        Now.setOffset(Now.offset().plus(Duration.between(Now.instant(), moment.atZone(zone()).toInstant())));
    }

    private Locator cell(Row domain, String column) {
        return page.locator("pl-table-row[data-row-key='" + domain.get(SiteDomainModel.ID) + "'] pl-table-cell"
            + "[data-column='" + column + "']");
    }

    /** @return what decides the list's table or cards: the scroll area's width and marks, each head's drawn width */
    private String widths() {
        return String.valueOf(page.evaluate("() => { const a = document.querySelector('.cms-table-scroll');"
            + " if (!a) return 'no list'; const t = a.querySelector('pl-table');"
            + " const heads = [...t.querySelectorAll('pl-table-head')].map(h => (h.dataset.column || h.className)"
            + " + '=' + Math.round(h.getBoundingClientRect().width));"
            + " return 'area ' + a.clientWidth + ', table ' + t.scrollWidth + ', marks '"
            + " + [...a.attributes].map(x => x.name).filter(n => n.startsWith('data-pl')).join(' ')"
            + " + ', heads ' + heads.join(', '); }"));
    }

    /** Reads a page under the session and requires it answered, a query count's unit of work. */
    private void fetched(String path, String session) {
        try {
            assertThat(httpGet(path, session).statusCode()).as(path).isEqualTo(200);
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }

    private String figure(String key) {
        return page.locator("[data-hh-uptime-figure='" + key + "']").textContent();
    }

    /** @return what the record's health band says, or that the page draws none and what its main part says */
    private String healthSaid() {
        Locator band = page.locator("[data-cms-record-health]");
        return band.count() == 1 ? band.textContent()
            : band.count() + " health bands; the page says: " + page.locator("body").innerText();
    }

    /** @return the marks as runs of one state and their length, oldest first */
    @SuppressWarnings("unchecked")
    private static List<Map.Entry<String, Integer>> states(Locator marks) {
        List<String> states = (List<String>) marks.evaluateAll("marks => marks.map(m => m.dataset.state)");
        List<Map.Entry<String, Integer>> runs = new ArrayList<>();
        for (String state : states) {
            if (!runs.isEmpty() && runs.getLast().getKey().equals(state)) {
                runs.set(runs.size() - 1, Map.entry(state, runs.getLast().getValue() + 1));
            } else {
                runs.add(Map.entry(state, 1));
            }
        }
        return runs;
    }
}
