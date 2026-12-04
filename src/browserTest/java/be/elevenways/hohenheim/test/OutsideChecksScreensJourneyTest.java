package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.hohenheim.server.outside.CheckFailure;
import be.elevenways.hohenheim.server.outside.CheckFamily;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.outside.CheckTarget;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.traffic.common.TrafficHit;
import be.elevenways.zenit.traffic.server.TrafficStore;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the checks from outside show: the Addresses list's marks, answer times and shares, and an address's Uptime
 * tab with its rows per asking server, its figures, its months, its answer-time graph and its closed outages, all
 * from rounds counted into the asks store over three months.
 *
 * AIDEV-NOTE: the asks store is the test's own (TrafficFixtures.countUnder), fed in time order while the clock stands
 * at the first day, then the clock is MOVED to 14-03-2027 15:20:30 office time (the board's moment) to read; the
 * sites are switched off, so no round of a running task asks their names. Every share is exact: a day counts ten
 * rounds, the last hour one a minute (board FO147: 11 answered, 23 not, 26 answered, the fiftieth minute slow).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class OutsideChecksScreensJourneyTest extends HohenheimTestBase {

    private static final LocalDateTime FIRST = LocalDateTime.of(2026, 12, 20, 0, 0);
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
            Row site = site("Films " + tag, cleanUp);
            Row films = domain(site, "films-" + tag + ".example.be");
            Row down = domain(site, "down-" + tag + ".example.be");
            Row six = domain(site, "six-" + tag + ".example.be");
            String filmsKey = key(films);

            // The rounds: ten a day from 20-12-2026, one failed on 09-01 and two on 02-03; the last hour per minute,
            // each asker's own row beside them (Kuifje failing twice more around 15:07); down's last ten minutes
            // and six's last half hour answered nothing.
            for (LocalDate day = FIRST.toLocalDate(); day.isBefore(END.toLocalDate()); day = day.plusDays(1)) {
                int failed = day.equals(LocalDate.of(2027, 1, 9)) ? 1 : day.equals(LocalDate.of(2027, 3, 2)) ? 2 : 0;
                for (int i = 0; i < 10; i++) {
                    count(store, filmsKey, day.atTime(12, 0).plusSeconds(i), i < failed ? failure() : 200, 84);
                }
            }
            for (int minute = 0; minute < 60; minute++) {
                LocalDateTime at = HOUR.plusMinutes(minute).plusSeconds(5);
                boolean fails = minute >= 11 && minute <= 33;
                count(store, filmsKey, at, fails ? failure() : 200, minute == 50 ? 900 : 84);
                count(store, filmsKey + CheckRounds.PER_ASKER + "Robbedoes", at, fails ? failure() : 200, 0);
                count(store, filmsKey + CheckRounds.PER_ASKER + "Kuifje", at,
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
            String list = "/admin/domains" + listQuery("hostname contains \"" + tag + "\"");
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
            assertThat(cell(films, "outside_share").textContent().trim()).as("step 2: 335 of 360 answered")
                .isEqualTo("93.05%");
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
                Row more = domain(site, "more" + i + "-" + tag + ".example.be");
                count(store, key(more), END.minusMinutes(1), 200, 40);
            }
            String one = "/admin/domains" + listQuery("hostname contains \"films-" + tag + "\"");
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
            probe.requireFlat(() -> fetched(one, session), () -> fetched(list, session), "step 3: one address or six");
            long before = store.fileReads();
            fetched(one, session);
            long few = store.fileReads() - before;
            before = store.fileReads();
            fetched(list, session);
            assertThat(store.fileReads() - before).as("step 3: the same files for six (%d for one)", few)
                .isEqualTo(few);

            // 4. The address's Uptime tab: a row of marks per asking server (Kuifje's two more failures its own),
            //    the figures exact, the months with a whole 100% quiet, the graph with Traffic's period switch, and
            //    the closed outages in words.
            String uptime = CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.DOMAINS,
                films.get(SiteDomainModel.ID), HohenheimSlugs.Tab.UPTIME).toUrl();
            navigateToAppAs(uptime, session);
            waitForHydration();
            assertThat(page.locator("[data-hh-uptime-asked]").textContent())
                .as("step 4: who asks, since when").startsWith("Asked from outside every minute by");
            assertThat(states(page.locator("[data-hh-uptime-asker='Robbedoes'] .mark"))).as("step 4: Robbedoes")
                .isEqualTo(List.of(Map.entry("good", 11), Map.entry("failed", 23), Map.entry("good", 26)));
            assertThat(states(page.locator("[data-hh-uptime-asker='Kuifje'] .mark"))).as("step 4: Kuifje disagrees")
                .isEqualTo(List.of(Map.entry("good", 11), Map.entry("failed", 23), Map.entry("good", 12),
                    Map.entry("failed", 2), Map.entry("good", 12)));
            assertThat(figure("answer")).as("step 4: answers in").matches(".*8[34](\\.\\d)? ms.*");
            assertThat(figure("day")).as("step 4: 37 of the last 60").contains("61.66%");
            assertThat(figure("month")).as("step 4: 335 of 360").contains("93.05%");
            assertThat(figure("since")).as("step 4: 874 of 900 since 20-12-2026").contains("97.11%");
            assertThat(figure("slower")).as("step 4: one of 335 answers above 500 ms").contains("0.29%")
                .contains("500 ms");
            Locator year = page.locator("[data-hh-uptime-year='2027'] pl-table-cell");
            assertThat(List.of(year.nth(1).textContent().trim(), year.nth(2).textContent().trim(),
                year.nth(3).textContent().trim(), year.nth(4).textContent().trim(), year.nth(13).textContent().trim()))
                .as("step 4: January, February, March, April, the year")
                .isEqualTo(List.of("99.67%", "100%", "86.84%", "", "96.66%"));
            assertThat(page.locator("[data-hh-uptime-year='2026'] [data-hh-uptime-whole] .hh-uptime-muted")
                .textContent()).as("step 4: last year whole, quiet").isEqualTo("100%");
            assertThat(page.locator("[data-hh-traffic-chart='times']").count()).as("step 4: the graph").isEqualTo(1);
            assertThat(page.locator("[data-hh-traffic-periods] pl-nav-item").count()).as("step 4: its switch")
                .isEqualTo(4);
            Locator outages = page.locator("[data-hh-uptime-outage]");
            assertThat(outages.count()).as("step 4: two closed outages").isEqualTo(2);
            assertThat(outages.nth(0).textContent()).as("step 4: the newest, from outside")
                .contains("23m8s").contains("No answer from outside: the name points to 203.0.113.9");
            assertThat(outages.nth(1).textContent()).as("step 4: the inside reading's")
                .contains("8m2s").contains("Films " + tag + " itself did not answer");
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/outside-checks-uptime.png"))
                .setFullPage(true));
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

    /** @return a switched-off site, so no running round asks its names */
    private static Row site(String name, Deque<Runnable> cleanUp) {
        Row site = ProxyTestSupport.setupSite("hohenheim:static", name, "outside-" + McpCalls.letters(),
            Map.<String, Object>of("root_path", "/tmp"));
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
