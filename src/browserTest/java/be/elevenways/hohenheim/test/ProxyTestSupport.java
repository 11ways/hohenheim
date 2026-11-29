package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.upstream.kinds.InstanceUpstreamKind;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.RawHttp;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared plumbing for proxy dispatch tests: site+domain fixtures and raw-socket HTTP exchanges against a port-0
 * {@link ProxyServer}; the class database and the runtime are the test class's served app's.
 */
public final class ProxyTestSupport {

    private ProxyTestSupport() {
    }

    /** Persist an enabled site of the given type with one domain. */
    public static void setupSiteWithDomain(String siteType, String hostname, String matchType,
                                    Map<String, Object> settings) {
        Row site = setupSite(siteType, "Test Site " + hostname,
            hostname.replaceAll("[^a-z0-9]+", "-"), settings);
        addDomain(site, hostname, matchType, null, false);
    }

    /** Persist an enabled site without domains; add them via {@link #addDomain}. */
    public static Row setupSite(String siteType, String siteName, String slug,
                         Map<String, Object> settings) {
        return setupSite(siteType, siteName, slug, settings, null);
    }

    /**
     * Persist an enabled site whose one upstream IS this instance.
     *
     * The id rides the FIRST write on purpose: SiteModel refuses an instance upstream
     * with no instance to serve, so a fixture that saved the kind and then stamped the
     * id was writing a row the product has never accepted.
     */
    public static Row setupInstanceSite(String siteName, String slug, int instanceId) {
        return setupSite(InstanceUpstreamKind.ID.toString(), siteName, slug,
            new LinkedHashMap<>(), instanceId);
    }

    private static Row setupSite(String siteType, String siteName, String slug,
                                 Map<String, Object> settings, Integer instanceId) {
        var siteModel = Models.get(SiteModel.class);
        Row site = siteModel.createEmptyRow();
        site.set(SiteModel.NAME, siteName);
        site.set(SiteModel.SLUG, slug);
        site.set(SiteModel.UPSTREAM_KIND, siteType);
        site.set(SiteModel.SETTINGS, settings);
        site.set(SiteModel.STATUS, "active");
        site.set(SiteModel.ENABLED, true);
        if (instanceId != null) {
            site.set(SiteModel.INSTANCE_ID, instanceId);
        }
        siteModel.save(site);
        return site;
    }

    /** Attach a domain to a site, optionally with a path prefix. */
    public static void addDomain(Row site, String hostname, String matchType,
                          String path, boolean stripPath) {
        var domainModel = Models.get(SiteDomainModel.class);
        Row domain = domainModel.createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, site.get(SiteModel.ID));
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, matchType);
        domain.set(SiteDomainModel.FORCE_SSL, false);
        if (path != null) {
            domain.set(SiteDomainModel.PATH, path);
            domain.set(SiteDomainModel.STRIP_PATH, stripPath);
        }
        domainModel.save(domain);
    }

    /** Start a ProxyServer on an ephemeral HTTP port and return it. */
    public static ProxyServer startProxy() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTP_PORT, 0);
        ProxyServer proxy = new ProxyServer();
        proxy.start();
        return proxy;
    }

    public static int httpPort(ProxyServer proxy) {
        return ((InetSocketAddress) proxy.getHttpListenerInfo().getAddress()).getPort();
    }

    /**
     * Raw HTTP/1.1 exchange; returns the full response (headers + body).
     * @param extraHeaderLines additional request header lines, without CRLF
     */
    public static String rawRequest(int port, String host, String path, String... extraHeaderLines)
            throws Exception {
        return rawRequestAs(port, "GET", host, path, extraHeaderLines);
    }

    /**
     * Raw HTTP/1.1 exchange with any method and no body; returns the full response (headers + body).
     * @param extraHeaderLines additional request header lines, without CRLF
     */
    public static String rawRequestAs(int port, String method, String host, String path,
                                      String... extraHeaderLines) throws Exception {
        return rawRequestAt("127.0.0.1", port, method, host, path, extraHeaderLines);
    }

    /**
     * Raw HTTP/1.1 exchange against one listener address (zenit's {@link RawHttp}); returns the full response.
     * @param address the literal address to connect to, IPv4 or IPv6
     * @param extraHeaderLines additional request header lines, without CRLF
     */
    public static String rawRequestAt(String address, int port, String method, String host, String path,
                                      String... extraHeaderLines) throws Exception {
        return RawHttp.text(address, port, RawHttp.request(method, host, path, List.of(extraHeaderLines), null));
    }

    /** @return the first value of a raw response's header, its name in any case, null when the answer has none */
    public static String headerValue(String response, String name) {
        for (String line : response.split("\r?\n")) {
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    /** A response's status line and header lines, and how many body bytes followed them. */
    public record Counted(String head, long bodyBytes) {}

    /**
     * Raw HTTP/1.1 GET whose body is counted through one small buffer and never kept, for a download too large to hold.
     *
     * @param extraHeaderLines additional request header lines, without CRLF
     */
    public static Counted rawDownload(int port, String host, String path, String... extraHeaderLines)
            throws Exception {
        try (Socket socket = new Socket(InetAddress.getByName("127.0.0.1"), port)) {
            socket.setSoTimeout(30_000);
            String request = RawHttp.request("GET", host, path, List.of(extraHeaderLines), null);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();

            InputStream in = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
            StringBuilder head = new StringBuilder();
            int previous = -1;
            int current;
            int newlines = 0;
            while ((current = in.read()) >= 0) {
                head.append((char) current);
                if (current == '\n') {
                    newlines = previous == '\r' || previous == '\n' ? newlines + 1 : 1;
                    if (newlines == 2) {
                        break;
                    }
                } else if (current != '\r') {
                    newlines = 0;
                }
                previous = current;
            }
            byte[] buffer = new byte[64 * 1024];
            long body = 0;
            int read;
            while ((read = in.read(buffer)) >= 0) {
                body += read;
            }
            return new Counted(head.toString(), body);
        }
    }
}
