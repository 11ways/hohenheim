package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.net.Hostnames;
import be.elevenways.hohenheim.server.sitetype.SiteRequestHandler;
import be.elevenways.hohenheim.server.sitetype.UpstreamForwarder;
import be.elevenways.hohenheim.server.sitetype.UpstreamProtocol;
import be.elevenways.hohenheim.server.sitetype.UpstreamTarget;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.tls.UpstreamTrust;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.net.PinnedUpstreamDial;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import javax.net.ssl.SSLContext;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Answers an address of an app that moved to another server of the cluster by passing the request on to that server,
 * as a visitor whose DNS answer is current reaches it: https to its public address, the name as SNI and Host, its
 * certificate checked for the name.
 *
 * AIDEV-NOTE: the dial goes to the address the move stored (PinnedUpstreamDial), never to whatever the name resolves
 * to here, which may still be this server; nothing goes through the master. An acme-challenge path this server holds
 * no token for reaches the forward like any other path, so the other server's own HTTP-01 order passes through it;
 * asked over plain http it goes on over plain http to that server's port 80, never redirected to https first
 * ({@link #passesPlain}). A name no certificate row here names asked over plain http goes on over plain http too: its
 * move carried no certificate for it (a move carries the certificate rows its names have, and this server keeps
 * those while it forwards), so the other server serves it over plain http alone, and an https dial there could only
 * fail. Any row naming it, loaded or not, keeps the https dial (CertificateCoverage.heldNames): an unloaded one fails
 * closed. A server that does not take the dial is the site's "temporarily unavailable" answer.
 *
 * AIDEV-NOTE: the other server answers a moved name with the very certificate this server keeps for it while it
 * forwards (MovedSites.retire), which may be uploaded and signed by a private authority or by itself. So the dial
 * trusts, besides the public authorities, exactly the chain this server holds for that name (CertificateCoverage
 * .heldChains, read at the route build), its name still checked; nothing else, and no other upstream dials so.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MovedAppForward implements SiteRequestHandler {

    private final InetAddress address;
    private final Set<String> heldNames;
    private final List<CertificateCoverage.HeldChain> heldChains;

    /** What a name's https dial trusts, by lowercased name: built once per name for this handler's life. */
    private final Map<String, Optional<SSLContext>> trust = new ConcurrentHashMap<>();

    /**
     * @param address    the public address of the server the app runs on now
     * @param heldNames  the names a certificate row here names, loaded or not (CertificateCoverage.heldNames)
     * @param heldChains the chains of those rows (CertificateCoverage.heldChains)
     */
    MovedAppForward(@NonNull InetAddress address, @NonNull Set<String> heldNames,
                    @NonNull List<CertificateCoverage.HeldChain> heldChains) {
        this.address = address;
        this.heldNames = heldNames;
        this.heldChains = heldChains;
    }

    @Override
    public void handleRequest(HttpServerExchange exchange, UpstreamForwarder forwarder) {
        String host = Hostnames.fromHostHeader(exchange.getRequestHeaders().getFirst(Headers.HOST));
        URI upstream;
        try {
            upstream = host == null ? null : new URI(dialsPlain(exchange, host) ? "http" : "https", host, "/", null);
        } catch (URISyntaxException unnamed) {
            upstream = null;
        }
        if (upstream == null) {
            ErrorPages.send502(exchange);
            return;
        }
        exchange.putAttachment(UpstreamProxyClient.UNREACHED, ErrorPages::sendAppUnavailable);
        UpstreamTarget target = UpstreamTarget.pinned(upstream, PinnedUpstreamDial.allOf(upstream,
            new OutboundUrlGuard.Allowed(host, List.of(this.address))), UpstreamProtocol.HTTP1, false);
        forwarder.forwardTo("https".equals(upstream.getScheme()) ? target.trusting(trustFor(host)) : target);
    }

    /** @return what the https dial for {@code host} trusts: the chains held here for it too; null for none held */
    private @Nullable SSLContext trustFor(@NonNull String host) {
        return this.trust.computeIfAbsent(host.toLowerCase(Locale.ROOT), name -> {
            List<X509Certificate> anchors = new ArrayList<>();
            for (CertificateCoverage.HeldChain held : this.heldChains) {
                if (CertificateCoverage.covers(held.names(), name)) {
                    anchors.addAll(held.chain());
                }
            }
            return anchors.isEmpty() ? Optional.empty() : Optional.of(UpstreamTrust.contextTrustingAlso(anchors));
        }).orElse(null);
    }

    /**
     * @return whether the request goes on over plain http: an HTTP-01 challenge, or asked over plain http for a name
     *         no certificate row here names; an empty name (a Host header not read) names nothing and is dialled
     *         https, as before this rule
     */
    private boolean dialsPlain(@NonNull HttpServerExchange exchange, @NonNull String host) {
        return passesPlain(exchange) || !host.isEmpty() && !ProxyScheme.isEffectivelyHttps(exchange)
            && !CertificateCoverage.covers(this.heldNames, host);
    }

    /**
     * @return whether the request is an HTTP-01 challenge asked over plain http, which the forward passes on as the
     *         certificate authority asked it
     */
    static boolean passesPlain(@NonNull HttpServerExchange exchange) {
        RequestPath path = RequestPath.of(exchange);
        return path != null && !ProxyScheme.isEffectivelyHttps(exchange)
            && path.canonical().startsWith(SiteDispatcher.ACME_CHALLENGE_PREFIX);
    }
}
