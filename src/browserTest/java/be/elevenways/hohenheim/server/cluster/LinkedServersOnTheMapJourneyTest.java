package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hawkeye.testSupport.PristineBrowserContext;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TrafficFixtures;
import be.elevenways.hohenheim.traffic.map.PlateState;
import be.elevenways.hohenheim.traffic.map.WorldMapView;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.OutboundTlsStub;
import be.elevenways.zenit.traffic.common.HitFacts;
import be.elevenways.zenit.traffic.common.LiveHits;
import be.elevenways.zenit.traffic.common.LiveSource;
import be.elevenways.zenit.traffic.common.LiveTally;
import be.elevenways.zenit.traffic.common.StatusClass;
import com.microsoft.playwright.Page;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The World map page of a server that manages others, in a browser: a plate for each, one that tells its traffic with
 * its sheets, and one whose version answers 404 with its name and why it says nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class LinkedServersOnTheMapJourneyTest extends HohenheimTestBase {

    private static final String TELLS = "https://kuifje.map.test";

    /** A server at the other end of a link, which answers the traffic call as an older or a newer version does. */
    private static final class Answering implements AutoCloseable {

        private final HttpsServer server;
        private final OutboundTlsStub route;
        private volatile boolean closed;

        /** @param opening what its plate starts from; null for a version that does not know the call */
        Answering(String host, WorldMapView.Opening opening) throws IOException {
            this.server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            this.route = OutboundFixture.routeTls(host, this.server.getAddress().getPort());
            this.server.setHttpsConfigurator(new HttpsConfigurator(this.route.serverContext()));
            this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            this.server.createContext("/", exchange -> {
                String asked = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                try (exchange) {
                    if (opening == null || !exchange.getRequestURI().getPath().endsWith("/traffic")) {
                        exchange.sendResponseHeaders(404, -1);
                    } else if (asked.contains(TrafficWire.OP_WATCH)) {
                        this.watch(exchange);
                    } else {
                        byte[] said = Json.stringify(TrafficWire.opening(opening, Now.instant()))
                            .getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, said.length);
                        exchange.getResponseBody().write(said);
                    }
                }
            });
            this.server.start();
        }

        /** Twelve requests of Belgium a second, for as long as somebody listens. */
        private void watch(HttpExchange exchange) throws IOException {
            exchange.sendResponseHeaders(200, 0);
            Map<String, Object> second = TrafficWire.second(new LiveHits(1, List.of(new LiveSource("1", 12, 0,
                Collections.nCopies(StatusClass.values().length, 0L), List.of(), List.of(), 0,
                List.of(new LiveTally(new HitFacts("BE", null), 12))))));
            byte[] event = ("event: " + ToldTraffic.SECOND + "\ndata: " + Json.stringify(second) + "\n\n")
                .getBytes(StandardCharsets.UTF_8);
            OutputStream out = exchange.getResponseBody();
            while (!this.closed) {
                out.write(event);
                out.flush();
                try {
                    Thread.sleep(500);
                } catch (InterruptedException stopped) {
                    return;
                }
            }
        }

        @Override
        public void close() {
            this.closed = true;
            this.route.close();
            this.server.stop(0);
        }
    }

    @Test
    @PristineBrowserContext
    void everyManagedServerHasAPlateAndTheSheetsSayWhatHoldsAtWhich() throws Exception {
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        String name = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Cluster.NAME);
        cleanUp.push(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, name));
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, "Robbedoes");
        Instant now = Now.instant();
        WorldMapView.Opening opening = new WorldMapView.Opening(new WorldMapView.Server("1", "its own name", "FR",
            PlateState.LIVE.storageKey(), 60L, null, new WorldMapView.Today(900L, 7L, 0L, 0L, null), null), List.of("PK"),
            List.of(new WorldMapView.Before(now.getEpochSecond() - 60, "PK", 7, 0, 0)), List.of(),
            List.of(new WorldMapView.SignedIn("PK", 2L)));
        try (Answering tells = new Answering("kuifje.map.test", opening);
                Answering older = new Answering("lambik.map.test", null)) {
            TrafficFixtures.countUnder(cleanUp, "linked-map");
            String kuifje = TrafficAsks.keyOf(ClusterJourneys.plant("Kuifje", TELLS));
            String lambik = TrafficAsks.keyOf(ClusterJourneys.plant("Lambik", "https://lambik.map.test"));

            // 1. Three plates under the names this server knows, two of which tell; the third says why it does not, on a
            //    phone in the list under the picture.
            page.setViewportSize(390, 844);
            navigateToApp(CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.TRAFFIC_MAP).toUrl());
            waitForHydration();
            page.waitForCondition(() -> page.locator(".hh-map-silent").count() == 1
                && page.locator("[data-hh-map-attacks] [data-country=PK]").count() == 1);
            assertThat(page.locator(".hh-map-server").allInnerTexts()).as("step 1: west to east, no known place last")
                .satisfiesExactly(first -> assertThat(first).contains("Kuifje").contains("FR"),
                    second -> assertThat(second).contains("Lambik").contains("Older version"),
                    third -> assertThat(third).contains("Robbedoes"));

            // 2. The older one's sheet says what must happen, and no figure.
            page.locator("[data-hh-map-plate='" + lambik + "'] button").press("Enter");
            assertText("[data-hh-sheet-silent]", "Lambik must be updated before it can tell its traffic here.",
                "step 2: why");
            assertThat(page.locator("[data-hh-map-sheet] .hh-map-facts").count()).as("step 2: nothing guessed").isZero();
            click("[data-hh-sheet-close]");

            // 3. A country the other one refuses: its sheet says where, who signed in there, and offers to refuse it
            //    here, naming this server.
            page.locator("[data-hh-map-attacks] [data-country=PK] button").press("Enter");
            assertText("[data-hh-sheet-gone]", "Pakistan is refused in the kernel at: Kuifje", "step 3: refused there");
            assertText("[data-hh-sheet-signed-in]", "2 at Kuifje", "step 3: whom that lets in all the same");
            assertThat(page.locator("[data-hh-sheet-refuse]").textContent()).as("step 3: still open here")
                .contains("then reaches Robbedoes");
            click("[data-hh-sheet-close]");

            // 4. On a desk, how many tell; the one that does: who asks it, and its own report at its own address.
            page.setViewportSize(1360, 1000);
            assertThat(page.locator("[data-hh-map-count]").innerText()).as("step 4: how many tell").contains("2 of 3 servers");
            page.locator("[data-hh-map-plate='" + kuifje + "'] button").press("Enter");
            page.waitForSelector("[data-hh-sheet-from]");
            assertThat(page.locator("[data-hh-sheet-from]").textContent()).as("step 4: its seconds").contains("Belgium");
            assertThat(page.locator("[data-hh-sheet-report]").getAttribute("href")).as("step 4: its report")
                .isEqualTo(TELLS + CmsRoutes.list(HohenheimSlugs.ADMIN, HohenheimSlugs.TRAFFIC).toUrl());
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("build/world-map-linked.png")));
        } finally {
            while (!cleanUp.isEmpty()) {
                cleanUp.pop().run();
            }
        }
    }
}
