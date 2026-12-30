package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;

/**
 * Two sites behind a running proxy and an upstream, their access log in a file of the test's own.
 *
 * AIDEV-NOTE: SiteAccessLogJourneyTest, TrafficScreensJourneyTest and the other traffic journeys boot their sites
 * through this fixture. It is no nested class of a test class: protoblast's ClasspathReload refuses to reload an
 * edited test class that another class file names.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class SiteAccessLogFixture implements AutoCloseable {

    /** How long a request's line may take to land in the log. */
    public static final Duration WAIT = Duration.ofSeconds(15);

    public final Deque<Runnable> cleanUp = new ArrayDeque<>();
    public final String tag = McpCalls.letters();
    private Path log;
    public ProxyServer proxy;
    public int siteA;
    public int siteB;
    /** Where a site of the fixture forwards: its upstream. */
    private Map<String, Object> forward;
    /** The requests sent, so each waits for its own line. */
    private int sent;

    private SiteAccessLogFixture() {
    }

    /** @return a booted fixture, its logs named after {@code name} */
    public static SiteAccessLogFixture start(String name) throws Exception {
        SiteAccessLogFixture fixture = new SiteAccessLogFixture();
        try {
            fixture.boot(name);
        } catch (Exception | Error failed) {
            fixture.close();
            throw failed;
        }
        return fixture;
    }

    private void boot(String name) throws Exception {
        String path = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Logging.ACCESS_PATH);
        Boolean on = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Logging.ACCESS_TO_FILE);
        this.cleanUp.push(() -> {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Logging.ACCESS_PATH, path);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Logging.ACCESS_TO_FILE, on);
        });
        this.log = Files.createTempDirectory("hh-access-" + name).resolve("access.log");
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Logging.ACCESS_PATH, this.log.toString());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Logging.ACCESS_TO_FILE, true);
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            byte[] body = "answered".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(exchange.getRequestURI().getPath().equals("/missing") ? 404 : 200,
                body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
        this.cleanUp.push(() -> upstream.stop(0));
        this.forward = Map.of("forward_host", "127.0.0.1", "forward_port", upstream.getAddress().getPort());
        this.siteA = this.site("a");
        this.siteB = this.site("b");
        this.proxy = ProxyTestSupport.startProxy();
        this.cleanUp.push(this.proxy::stop);
    }

    /** @return a new site forwarding to the fixture's upstream at an address of its own */
    public int site(String letter) {
        String slug = "access-" + letter + "-" + this.tag;
        Row site = ProxyTestSupport.setupSite("hohenheim:address", "Access " + letter + " " + this.tag, slug,
            this.forward);
        ProxyTestSupport.addDomain(site, hostOf(site.get(SiteModel.ID)), "exact", null, false);
        int id = site.get(SiteModel.ID);
        this.cleanUp.push(() -> HardDeletes.byId(Models.get(SiteModel.class), id));
        if (this.proxy != null) {
            // A site made while the proxy runs is routed once the proxy reads its routes again.
            this.proxy.getDispatcher().reloadRoutes();
        }
        return id;
    }

    /** @return the hostname the fixture's site answers */
    public String hostOf(int siteId) {
        return "site" + siteId + "-" + this.tag + ".access.test";
    }

    /**
     * Sends one request and waits for its line: the line lands after the client read the response, so a next
     * request could otherwise be logged first.
     */
    public void request(int siteId, String path, String... headers) throws Exception {
        ProxyTestSupport.rawRequest(ProxyTestSupport.httpPort(this.proxy), this.hostOf(siteId), path, headers);
        this.awaitLines(++this.sent);
    }

    /** Sends one request for a hostname no site serves and waits for its line. */
    public void requestUnserved(String hostname, String path, String... headers) throws Exception {
        ProxyTestSupport.rawRequest(ProxyTestSupport.httpPort(this.proxy), hostname, path, headers);
        this.awaitLines(++this.sent);
    }

    /** Sends one request of an address banned before: the proxy refuses it before any site, so the log has no line. */
    public void requestBanned(String hostname, String path, String... headers) throws Exception {
        ProxyTestSupport.rawRequest(ProxyTestSupport.httpPort(this.proxy), hostname, path, headers);
    }

    /** Sends {@code count} requests back to back, a moment's burst, then waits for all their lines. */
    public void requests(int siteId, String path, int count, String... headers) throws Exception {
        for (int i = 0; i < count; i++) {
            ProxyTestSupport.rawRequest(ProxyTestSupport.httpPort(this.proxy), this.hostOf(siteId), path, headers);
        }
        this.sent += count;
        this.awaitLines(this.sent);
    }

    /** Waits until the log holds this many lines; a line lands once its response is sent. */
    public void awaitLines(int count) {
        Poll.value("the access log holds " + count + " lines", WAIT, () -> {
            try {
                return Files.exists(this.log) && Files.readAllLines(this.log).size() >= count ? count : null;
            } catch (IOException unreadable) {
                return null;
            }
        });
    }

    @Override
    public void close() {
        while (!this.cleanUp.isEmpty()) {
            try {
                this.cleanUp.pop().run();
            } catch (RuntimeException ignored) {
                // Every other clean-up still runs.
            }
        }
    }
}
