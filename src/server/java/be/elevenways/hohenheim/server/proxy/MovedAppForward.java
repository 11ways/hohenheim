package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.net.Hostnames;
import be.elevenways.hohenheim.server.sitetype.SiteRequestHandler;
import be.elevenways.hohenheim.server.sitetype.UpstreamForwarder;
import be.elevenways.hohenheim.server.sitetype.UpstreamProtocol;
import be.elevenways.hohenheim.server.sitetype.UpstreamTarget;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.net.PinnedUpstreamDial;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;

/**
 * Answers an address of an app that moved to another server of the cluster by passing the request on to that server,
 * as a visitor whose DNS answer is current reaches it: https to its public address, the name as SNI and Host, its
 * certificate checked for the name.
 *
 * AIDEV-NOTE: the dial goes to the address the move stored (PinnedUpstreamDial), never to whatever the name resolves
 * to here, which may still be this server; nothing goes through the master. An acme-challenge path this server holds
 * no token for reaches the forward like any other path, so the other server's own HTTP-01 order passes through it;
 * asked over plain http it goes on over plain http to that server's port 80, never redirected to https first
 * ({@link #passesPlain}). A server that does not take the dial is the site's "temporarily unavailable" answer.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MovedAppForward implements SiteRequestHandler {

    private final InetAddress address;

    /** @param address the public address of the server the app runs on now */
    MovedAppForward(@NonNull InetAddress address) {
        this.address = address;
    }

    @Override
    public void handleRequest(HttpServerExchange exchange, UpstreamForwarder forwarder) {
        String host = Hostnames.fromHostHeader(exchange.getRequestHeaders().getFirst(Headers.HOST));
        URI upstream;
        try {
            upstream = host == null ? null : new URI(passesPlain(exchange) ? "http" : "https", host, "/", null);
        } catch (URISyntaxException unnamed) {
            upstream = null;
        }
        if (upstream == null) {
            ErrorPages.send502(exchange);
            return;
        }
        exchange.putAttachment(UpstreamProxyClient.UNREACHED, ErrorPages::sendAppUnavailable);
        forwarder.forwardTo(UpstreamTarget.pinned(upstream, PinnedUpstreamDial.allOf(upstream,
            new OutboundUrlGuard.Allowed(host, List.of(this.address))), UpstreamProtocol.HTTP1, false));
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
