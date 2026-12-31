package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.task.VerifyWorkloadIsolation;
import be.elevenways.hohenheim.server.tls.AcmeService;
import be.elevenways.hohenheim.server.tls.CertificateStore;
import be.elevenways.hohenheim.server.tls.ForceSslLatch;
import be.elevenways.hohenheim.server.tls.SniKeyManager;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.common.session.InMemorySessionStore;
import be.elevenways.zenit.common.session.SessionStore;
import io.undertow.Undertow;
import io.undertow.UndertowOptions;
import io.undertow.server.HttpHandler;
import io.undertow.server.handlers.encoding.ContentEncodingRepository;
import io.undertow.server.handlers.encoding.EncodingHandler;
import io.undertow.server.handlers.encoding.GzipEncodingProvider;
import io.undertow.server.handlers.encoding.DeflateEncodingProvider;
import io.undertow.util.Headers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The reverse proxy server that listens on the proxy ports (80/443)
 * and forwards traffic to upstream backends based on hostname.
 *
 * Manages two Undertow instances: HTTP and HTTPS.
 * HTTP always starts. HTTPS starts only when certificates are available.
 * Each listener has its own state that is independently queryable.
 */
public class ProxyServer {

    public enum State {
        STOPPED,
        RUNNING,
        FAILED
    }

    private final SiteDispatcher dispatcher;
    private final HttpHandler handler;
    private final CertificateStore certificateStore;
    private final AcmeService acmeService;
    private final ConnectionIdentities connectionIdentities;
    private final BackupsOverHttps backupsOverHttps;

    // Proxy-auth sessions: a dedicated store, fully separate from the admin Zenit.SESSION_STORE.
    // In-memory by default; a DbSessionStore (backed by site_sessions) is a drop-in here.
    private final SessionStore proxySessionStore;

    /* The TCP/UDP streams' own public ports, kept in step with the sites at every route load; a change of the ports
       served re-applies every app's firewall rules on this host at once instead of at the next isolation sweep. */
    private final StreamRelays streams;

    private Undertow httpServer;
    private Undertow httpsServer;
    private final List<PublicTcpListener> httpFrontListeners = new ArrayList<>();
    private final List<PublicTcpListener> httpsFrontListeners = new ArrayList<>();
    private volatile InetSocketAddress publicHttpAddress;
    private volatile InetSocketAddress publicHttpsAddress;
    private volatile InetSocketAddress httpTerminationAddress;
    private volatile InetSocketAddress httpsTerminationAddress;
    private UnixSocketListenerBridge httpSocketBridge;

    private volatile State httpState = State.STOPPED;
    private volatile State httpsState = State.STOPPED;
    private volatile String httpFailureReason;
    private volatile String httpsFailureReason;
    /* What an operator does about the failure, when its reason has an answer (ListenerBindFailures). */
    private volatile Microcopy httpFailureWords;
    private volatile Microcopy httpsFailureWords;

    // AIDEV-NOTE: bounded restart state, shared by BOTH listeners. Restarts bound the
    // INTERVAL (exponential backoff, 30s doubling to a 1h ceiling), never the attempt
    // count -- a permanently-given-up listener is an outage that never heals, while a
    // permanently-unbindable one must not hot-loop bind() once a minute forever. The
    // supervisor gates on volatile reads and only takes the monitor when an attempt is
    // genuinely due, so a healthy tick can never tear down a listener mid-ACME-install.
    private static final long RESTART_BACKOFF_INITIAL_MILLIS = 30_000;
    private static final long RESTART_BACKOFF_MAX_MILLIS = 60L * 60 * 1000;
    private static final Backoff RESTART = Backoff.exponential(
            Duration.ofMillis(RESTART_BACKOFF_INITIAL_MILLIS), 2, Duration.ofMillis(RESTART_BACKOFF_MAX_MILLIS));

    private volatile int httpRestartAttempts;
    private volatile long httpNextRestartAttemptAt;
    private volatile int httpsRestartAttempts;
    private volatile long streamNextRetryAt;
    // The stream ports whose listener-down alert went out for the current outage; the supervisor thread's only.
    private final Set<Integer> streamDownAlerted = new HashSet<>();
    private volatile long httpsNextRestartAttemptAt;
    private volatile boolean httpDownAlertSent;
    private volatile boolean httpsDownAlertSent;
    private volatile LongSupplier clock = Now::millis;
    /**
     * Set by {@link #stop()} until the next {@link #start()}: a reload or a supervision pass after the stop changes
     * nothing. AIDEV-NOTE: a write landing during the shutdown (its after-commit reload) used to read the routes from a
     * datasource the runtime was closing, and with certificates present the reload restarted the HTTPS listener the
     * stop had just closed.
     */
    private volatile boolean stopped;

    private static final int IO_THREADS = Math.max(2, Runtime.getRuntime().availableProcessors());

    public ProxyServer() {
        this.certificateStore = new CertificateStore();
        this.acmeService = new AcmeService(certificateStore);
        this.connectionIdentities = new ConnectionIdentities();
        this.backupsOverHttps = new BackupsOverHttps(certificateStore);
        long sessionTtl = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.ProxyAuth.SESSION_TTL_SECONDS);
        this.proxySessionStore = new InMemorySessionStore(sessionTtl);
        this.dispatcher = new SiteDispatcher(acmeService, proxySessionStore, certificateStore);
        this.streams = new StreamRelays(proxySessionStore, VerifyWorkloadIsolation::sweepNow);

        // Wrap dispatcher with gzip/deflate compression. gRPC exchanges bypass the
        // encoding layer entirely: gRPC does its own message compression and a
        // Content-Encoding-wrapped h2 body corrupts the length-prefixed frames.
        EncodingHandler encodingHandler = new EncodingHandler(dispatcher,
            new ContentEncodingRepository()
                .addEncodingHandler("gzip", new GzipEncodingProvider(), 100)
                .addEncodingHandler("deflate", new DeflateEncodingProvider(), 50));
        this.handler = exchange -> {
            // First, so its response wrapper is the innermost and reads the stream itself.
            BrokenStreams.watch(exchange);
            connectionIdentities.restore(exchange);
            String contentType = exchange.getRequestHeaders().getFirst(Headers.CONTENT_TYPE);
            if (contentType != null && contentType.startsWith("application/grpc")) {
                dispatcher.handleRequest(exchange);
            } else {
                encodingHandler.handleRequest(exchange);
            }
        };
    }

    public SiteDispatcher getDispatcher() {
        return dispatcher;
    }

    public CertificateStore getCertificateStore() {
        return certificateStore;
    }

    public AcmeService getAcmeService() {
        return acmeService;
    }

    public State getHttpState() {
        return httpState;
    }

    public State getHttpsState() {
        return httpsState;
    }

    public String getHttpFailureReason() {
        return httpFailureReason;
    }

    public String getHttpsFailureReason() {
        return httpsFailureReason;
    }

    /** @return why HTTP is down in the operator's words (what to change, when the reason says), null while it is not */
    public @Nullable Microcopy getHttpFailure() {
        return described(httpFailureReason, httpFailureWords);
    }

    /** @return why HTTPS is down or degraded in the operator's words, null while it is neither */
    public @Nullable Microcopy getHttpsFailure() {
        return described(httpsFailureReason, httpsFailureWords);
    }

    private static @Nullable Microcopy described(@Nullable String reason, @Nullable Microcopy words) {
        return words != null ? words : reason == null || reason.isBlank() ? null : Microcopy.literal(reason);
    }

    /** The raw reason and the operator's words always change together; null clears both. */
    private void recordHttpFailure(@Nullable String reason, @Nullable Microcopy words) {
        httpFailureReason = reason;
        httpFailureWords = words;
    }

    private void recordHttpsFailure(@Nullable String reason, @Nullable Microcopy words) {
        httpsFailureReason = reason;
        httpsFailureWords = words;
    }

    /**
     * Load certificates and routes, then start both listeners.
     * HTTP always starts. HTTPS starts only if certificates are loaded.
     * Never throws -- the admin UI must remain operational.
     */
    public synchronized void start() {
        stopped = false;
        try {
            loadCertificatesAndRoutes();
            dispatcher.setHttpsAvailable(false);
        } catch (Exception e) {
            Blast.log("PROXY: failed to load routes/certificates:", e.getMessage());
        }

        startHttpListener();
        startHttpsListener();
        warnIfForceSslRefusing();

        boolean acmeEnabled = HohenheimSettings.isOn(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED);
        if (acmeEnabled) {
            acmeService.start();
        }
    }

    /**
     * Loads the certificate store, then the routes that read it; a certificate the store loaded for the first time
     * forces the armed addresses it covers ({@link ForceSslLatch}), whose new force needs the routes built again.
     */
    private void loadCertificatesAndRoutes() {
        certificateStore.loadFromDatabase();
        dispatcher.reloadRoutes();
        if (ForceSslLatch.fire(certificateStore) > 0) {
            dispatcher.reloadRoutes();
        }
        streams.reconcile();
    }

    /** @return the public TCP address a stream site's public port listens on, null when it listens on none for it */
    public @Nullable InetSocketAddress getStreamTcpAddress(int siteId, int port) {
        return streams.tcpAddress(siteId, port);
    }

    /** @return the public UDP address a stream site's public port listens on, null when it listens on none for it */
    public @Nullable InetSocketAddress getStreamUdpAddress(int siteId, int port) {
        return streams.udpAddress(siteId, port);
    }

    /** @return the stream ports this proxy could not open, each in the operator's words */
    public @NonNull List<StreamBindFailure> getStreamFailures() {
        return streams.failures();
    }

    /** @return why some of a stream site's ports are not open, empty when all are or the site is no stream */
    public @NonNull List<StreamBindFailure> getStreamFailures(int siteId) {
        return streams.failuresOf(siteId);
    }

    /** Whether force-SSL routes can currently be answered with a redirect instead of a 503. */
    public boolean isHttpsTerminationAvailable() {
        return httpsTerminationAddress != null;
    }

    /**
     * Names every site that now REFUSES plain HTTP because HTTPS termination is down.
     * The per-request 503 is the enforcement; this is the operator-facing statement of it
     * (the dashboard twin lives in AttentionCollector), because a security control changing
     * behaviour without a log line naming the affected sites is itself the defect.
     */
    private void warnIfForceSslRefusing() {
        if (httpsTerminationAddress != null || httpState != State.RUNNING) return;
        List<String> siteNames = dispatcher.forceSslSiteNames();
        if (siteNames.isEmpty()) return;
        Blast.log("PROXY: HTTPS is UNAVAILABLE; force-SSL sites refuse plain HTTP (503):",
            String.join(", ", siteNames));
    }

    private void startHttpListener() {
        int httpPort = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.HTTP_PORT);
        String socketPath = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.HTTP_SOCKET_PATH);
        boolean socketMode = socketPath != null && !socketPath.isBlank();
        // A configured PROXY v2 peer set means the public HTTP port must resolve connection
        // identity before Undertow decodes a request. In socket mode the bridge already is
        // that front, and with no configured peer nothing may send a header, so the plain
        // public listener stays hop-free. A dedicated IPv6 address needs the front too:
        // Undertow cannot bind its "0.0.0.0" as IPv4 only (see startPublicListeners).
        boolean proxyProtocolIngress = !socketMode && !trustedProxyProtocolSources().isEmpty();
        boolean frontedIngress = !socketMode && (proxyProtocolIngress || dedicatedIpv6Address() != null);
        boolean internalOnly = socketMode || frontedIngress;

        // AIDEV-NOTE: socket mode REFUSES to start without trusted proxy keys. An AF_UNIX
        // peer has no IP address and the bridge does no identity registration, so every
        // request reaches the dispatcher as 127.0.0.1: bans are inert, denied_ips never
        // matches (fail-open), allowed_ips refuses everyone, listen_on is unreachable and
        // threat scoring blames loopback. The ONLY source of client identity in this
        // topology is the fronting proxy's X-Hohenheim-Key + X-Real-IP headers, so that
        // contract must be configured before this front may serve.
        //
        // AIDEV-NOTE: this start-time refusal is the LOUD half only; it is not the
        // enforcement. proxy.trusted_proxy_keys is live-editable, so clearing it while the
        // socket front serves used to leave exactly the degraded topology this refusal
        // exists to prevent. The enforcing half is per-request and lives in the dispatcher
        // (ProxyScheme.setSocketFrontMode below, lacksRequiredProxyKey at the top of
        // SiteDispatcher.handleRequest): in socket mode a request with no valid key is
        // REFUSED rather than trusted as loopback, which also closes the local-account
        // bypass through the bridge's loopback TCP port.
        if (socketMode && !hasTrustedProxyKeys()) {
            httpState = State.FAILED;
            recordHttpRestartFailure();
            recordHttpFailure("proxy.http_socket_path requires proxy.trusted_proxy_keys: "
                + "a Unix-socket client has no IP address, so without an authenticated "
                + "fronting proxy every request would count as 127.0.0.1 and IP-based "
                + "controls (bans, access lists, listen_on) would silently stop working", null);
            Blast.log("PROXY HTTP NOT STARTED:", httpFailureReason);
            return;
        }

        try {
            Undertow.Builder builder = answering(handler)
                .addHttpListener(internalOnly ? 0 : httpPort, internalOnly ? "127.0.0.1" : "0.0.0.0");
            // A restart's predecessor may still hold the public port for a moment: the bind holds on for it.
            httpServer = ListenerBindFailures.holding("HTTP", httpPort, () -> {
                Undertow server = builder.build();
                try {
                    server.start();
                } catch (RuntimeException failure) {
                    server.stop();
                    throw failure;
                }
                return server;
            });
            InetSocketAddress undertowAddress = (InetSocketAddress) getHttpListenerInfo().getAddress();
            if (socketMode) {
                String permissions = Zenit.SETTINGS_VALUES.getValue(
                    HohenheimSettings.Proxy.HTTP_SOCKET_PERMISSIONS);
                httpSocketBridge = new UnixSocketListenerBridge(
                    Path.of(socketPath.trim()), undertowAddress.getPort(), permissions);
            } else if (frontedIngress) {
                httpTerminationAddress = undertowAddress;
                startPublicListeners("HTTP", httpFrontListeners, httpPort,
                    new InternalListenerRouter(() -> httpTerminationAddress),
                    this::handleHttpListenerFailure);
                publicHttpAddress = httpFrontListeners.get(0).getLocalAddress();
            } else {
                publicHttpAddress = undertowAddress;
            }
            // Set from the topology actually bound, in EVERY branch: a listener that fell
            // back from a socket front to a plain TCP one must not keep the refusal armed,
            // and one that became a socket front must not miss it.
            ProxyScheme.setSocketFrontMode(socketMode);
            httpState = State.RUNNING;
            recordHttpFailure(null, null);
            noteHttpListenerHealthy();
            Blast.log(socketMode ? "Proxy HTTP listening on Unix socket" : "Proxy HTTP listening on port",
                      socketMode ? httpSocketBridge.getSocketPath() : publicHttpAddress.getPort(),
                      proxyProtocolIngress ? "(PROXY v2 ingress," : frontedIngress ? "(fronted," : "(",
                      dispatcher.getExactRouteCount() + " exact,",
                      dispatcher.getWildcardRouteCount() + " wildcard routes)");
        } catch (Exception e) {
            httpState = State.FAILED;
            recordHttpFailure(e.getMessage(),
                ListenerBindFailures.explain(e, httpPort, HohenheimSettings.Proxy.HTTP_PORT));
            recordHttpRestartFailure();
            stopHttpResources();
            Blast.log("PROXY HTTP STARTUP FAILED:", e.getMessage());
        }
    }

    private synchronized void handleHttpListenerFailure(IOException failure) {
        if (httpState == State.STOPPED) return;
        stopHttpResources();
        httpState = State.FAILED;
        recordHttpFailure(failure.getMessage(), null);
        Blast.log("PROXY HTTP LISTENER FAILED:", failure.getMessage());
    }

    /**
     * Binds the public IPv4 listener and, when configured, the dedicated IPv6 one on the same port.
     *
     * AIDEV-NOTE: the JDK binds "0.0.0.0" as a DUAL-STACK socket on an IPv6 host, which holds every IPv6 address of
     * the port too, so a second bind on the IPv6 address failed with "Address already in use" and took the listener
     * down. Without an IPv6 address the wildcard keeps serving both families; with one, the wildcard is IPv4 only and
     * IPv6 is served on that address alone, as the setting says.
     *
     * @throws Exception when a listener cannot bind (one still in use after {@link ListenerBindFailures#HOLD_BUDGET}
     *                   included); each attempt closes what it bound, so nothing of a failed start stays open
     */
    private void startPublicListeners(String name, List<PublicTcpListener> target, int port,
                                      ConnectionRouter router,
                                      Consumer<IOException> failureHandler) throws Exception {
        int prologueTimeout = boundedSetting(HohenheimSettings.Proxy.CONNECTION_PROLOGUE_TIMEOUT_SECONDS,
            "proxy.connection_prologue_timeout_seconds", 1, 300) * 1000;
        int maxPending = boundedSetting(HohenheimSettings.Proxy.MAX_PENDING_CONNECTIONS,
            "proxy.max_pending_connections", 1, 100_000);
        int maxConnections = boundedSetting(HohenheimSettings.Proxy.MAX_PUBLIC_CONNECTIONS,
            "proxy.max_public_connections", 1, 1_000_000);
        String ipv6Address = dedicatedIpv6Address();

        // A restart's predecessor may still hold the port for a moment: the binds hold on for it.
        target.addAll(ListenerBindFailures.holding(name, port, () -> {
            List<PublicTcpListener> bound = new ArrayList<>();
            try {
                PublicTcpListener ipv4 = new PublicTcpListener("0.0.0.0", port, prologueTimeout, router,
                    ProxyServer::trustedProxyProtocolSources, connectionIdentities, dispatcher::isBanned,
                    maxConnections, maxPending, failureHandler,
                    ipv6Address == null ? PublicTcpListener.EVERY_FAMILY : PublicTcpListener.IPV4_ONLY);
                ipv4.start();
                bound.add(ipv4);
                if (ipv6Address != null) {
                    int ipv6Port = port == 0 ? ipv4.getLocalAddress().getPort() : port;
                    PublicTcpListener ipv6 = new PublicTcpListener(ipv6Address, ipv6Port, prologueTimeout,
                        router, ProxyServer::trustedProxyProtocolSources, connectionIdentities,
                        dispatcher::isBanned, maxConnections, maxPending, failureHandler,
                        PublicTcpListener.EVERY_FAMILY);
                    ipv6.start();
                    bound.add(ipv6);
                }
            } catch (IOException | RuntimeException failure) {
                for (PublicTcpListener listener : bound) {
                    listener.close();
                }
                throw failure;
            }
            return bound;
        }));
    }

    /** @return the trimmed proxy.ipv6_address, or null when unset */
    private static @Nullable String dedicatedIpv6Address() {
        String configured = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.IPV6_ADDRESS);
        return configured == null || configured.isBlank() ? null : configured.trim();
    }

    /** Whether at least one non-blank X-Hohenheim-Key is configured. */
    private static boolean hasTrustedProxyKeys() {
        List<String> keys = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Proxy.TRUSTED_PROXY_KEYS);
        if (keys == null) return false;
        for (String key : keys) {
            if (key != null && !key.isBlank()) return true;
        }
        return false;
    }

    private static List<String> trustedProxyProtocolSources() {
        List<String> configured = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Proxy.PROXY_PROTOCOL_TRUSTED_SOURCES);
        return configured != null ? configured : List.of();
    }

    private static int boundedSetting(SettingDefinition<Integer> definition, String path,
                                      int minimum, int maximum) {
        int value = Zenit.SETTINGS_VALUES.getValue(definition);
        if (value < minimum || value > maximum) {
            throw new IllegalArgumentException(path + " must be between " + minimum + " and " + maximum);
        }
        return value;
    }

    private void startHttpsListener() {
        if (certificateStore.isEmpty() && !dispatcher.hasTlsPassthroughRoutes()) {
            dispatcher.setHttpsAvailable(false);
            httpsState = State.STOPPED;
            recordHttpsFailure("No certificates loaded", null);
            Blast.log("Proxy HTTPS not started: no certificates available");
            return;
        }

        int httpsPort = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.HTTPS_PORT);

        try {
            Exception terminationFailure = null;
            if (!certificateStore.isEmpty()) {
                try {
                    httpsTerminationAddress = startHttpsTermination();
                } catch (Exception e) {
                    terminationFailure = e;
                    if (!dispatcher.hasTlsPassthroughRoutes()) throw e;
                    Blast.log("PROXY HTTPS TERMINATION START FAILED; passthrough remains available:",
                        e.getMessage());
                }
            }

            startPublicListeners("HTTPS", httpsFrontListeners, httpsPort,
                new TlsSniRouter(dispatcher::resolveTlsRoute, () -> httpsTerminationAddress, backupsOverHttps),
                this::handleHttpsListenerFailure);
            publicHttpsAddress = httpsFrontListeners.get(0).getLocalAddress();

            dispatcher.setHttpsAvailable(httpsTerminationAddress != null);
            httpsState = State.RUNNING;
            recordHttpsFailure(terminationFailure != null ? terminationFailure.getMessage() : null, null);
            if (terminationFailure == null) {
                noteHttpsListenerHealthy();
            } else {
                // Partial mode: passthrough listens but termination is down, so force_ssl
                // sites 503. Keep the supervised backoff armed so termination gets retried.
                recordHttpsRestartFailure();
            }
            Blast.log("Proxy HTTPS listening on port", publicHttpsAddress.getPort(),
                "(" + certificateStore.getCertificateCount() + " certificates,",
                dispatcher.hasTlsPassthroughRoutes() ? "passthrough enabled)" : "no passthrough routes)");
        } catch (Exception e) {
            dispatcher.setHttpsAvailable(false);
            httpsState = State.FAILED;
            recordHttpsFailure(e.getMessage(),
                ListenerBindFailures.explain(e, httpsPort, HohenheimSettings.Proxy.HTTPS_PORT));
            recordHttpsRestartFailure();
            stopHttpsResources();
            Blast.log("PROXY HTTPS STARTUP FAILED on port", httpsPort + ":", e.getMessage());
        }
    }

    /**
     * AIDEV-NOTE: a body of any size passes: what is too large is the site's own limit to say, or its upstream's.
     * Undertow's own default ends a request whose body is over 2 MB.
     *
     * @return a builder whose listeners hand their requests to {@code handler}, over HTTP/2 where the client speaks it
     */
    private static Undertow.@NonNull Builder answering(@NonNull HttpHandler handler) {
        return Undertow.builder()
            .setServerOption(UndertowOptions.ENABLE_HTTP2, true)
            .setServerOption(UndertowOptions.MAX_ENTITY_SIZE, -1L)
            .setIoThreads(IO_THREADS)
            .setHandler(handler);
    }

    private InetSocketAddress startHttpsTermination() throws Exception {
        SSLContext sslContext = SSLContext.getInstance("TLS");
        SniKeyManager sniKeyManager = new SniKeyManager(certificateStore, dispatcher::isBanned);
        sslContext.init(new KeyManager[]{sniKeyManager}, null, null);

        Undertow server = answering(handler)
            .addHttpsListener(0, "127.0.0.1", sslContext)
            .build();
        try {
            server.start();
        } catch (Exception e) {
            server.stop();
            throw e;
        }
        httpsServer = server;
        return (InetSocketAddress) getHttpsListenerInfo().getAddress();
    }

    private synchronized void handleHttpsListenerFailure(IOException failure) {
        if (httpsState == State.STOPPED) return;
        stopHttpsResources();
        dispatcher.setHttpsAvailable(false);
        httpsState = State.FAILED;
        recordHttpsFailure(failure.getMessage(), null);
        Blast.log("PROXY HTTPS LISTENER FAILED:", failure.getMessage());
    }

    public synchronized void stop() {
        stopped = true;
        acmeService.stop();
        // Answered while a listener still can; whoever comes to wait after this waits no longer than anybody.
        VisitorLimit.refuseWaiting();
        stopHttpResources();
        stopHttpsResources();
        dispatcher.shutdown();
        streams.closeAll();
        proxySessionStore.deleteExpired();
        dispatcher.setHttpsAvailable(false);
        httpState = State.STOPPED;
        httpsState = State.STOPPED;
        recordHttpFailure(null, null);
        recordHttpsFailure(null, null);
        // Administrative stop is not a failure: disarm the supervised restart machinery.
        httpRestartAttempts = 0;
        httpNextRestartAttemptAt = 0;
        httpsRestartAttempts = 0;
        httpsNextRestartAttemptAt = 0;
        httpDownAlertSent = false;
        httpsDownAlertSent = false;
        Blast.log("Proxy server stopped");
    }

    /**
     * Reload routes and certificates. Restarts failed listeners immediately: a config-driven
     * reload means something actually changed, so the restart backoff does not apply.
     */
    public synchronized void reload() {
        if (stopped) {
            return;
        }
        try {
            reloadListeners(false);
        } finally {
            warnIfForceSslRefusing();
        }
    }

    /**
     * Periodic listener supervision: restarts a dead or degraded listener under the bounded
     * backoff, and raises a one-shot alert once an outage has survived a supervised retry.
     *
     * Gated on volatile reads first -- the monitor (which serializes with the blocking
     * bind + SSLContext work in the start paths) is only taken when a restart is due.
     */
    public void superviseListeners() {
        if (stopped) {
            return;
        }
        long now = clock.getAsLong();
        boolean httpDue = httpState == State.FAILED && now >= httpNextRestartAttemptAt;
        boolean httpsDue = (httpsState == State.FAILED
                || (httpsState == State.RUNNING && httpsFailureReason != null))
            && now >= httpsNextRestartAttemptAt;
        if (httpDue || httpsDue) {
            synchronized (this) {
                try {
                    reloadListeners(true);
                } finally {
                    warnIfForceSslRefusing();
                }
            }
        }
        maybeAlertListenerDown();
        superviseStreams();
    }

    /**
     * Tries the stream ports that could not be opened again, on the listeners' backoff, and alerts once per outage for
     * each one still failing after a retry.
     */
    private void superviseStreams() {
        List<StreamBindFailure> failed = streams.failures();
        long now = clock.getAsLong();
        if (!failed.isEmpty() && now >= streamNextRetryAt) {
            streams.reconcile();
            failed = streams.failures();
            int attempts = failed.stream().mapToInt(StreamBindFailure::attempts).max().orElse(0);
            streamNextRetryAt = attempts == 0 ? 0 : now + RESTART.delayAfter(attempts).toMillis();
        }
        Set<Integer> failing = new HashSet<>();
        for (StreamBindFailure failure : failed) {
            failing.add(failure.port());
            if (failure.attempts() >= 2 && streamDownAlerted.add(failure.port())) {
                Alerts.trySend(NotificationEvents.PROXY_LISTENER_DOWN, "stream#" + failure.port(),
                    HohenheimMicrocopy.ALERT.of("stream_down_subject").withArg("name", failure.name())
                        .withArg("port", String.valueOf(failure.port())),
                    HohenheimMicrocopy.ALERT.of("listener_down_body").withArg("reason", failure.words()));
            }
        }
        streamDownAlerted.retainAll(failing);
    }

    /** Fires the listener-down alert ONCE per outage, only after a supervised retry also failed. */
    private void maybeAlertListenerDown() {
        if (!httpDownAlertSent && httpState == State.FAILED && httpRestartAttempts >= 2) {
            httpDownAlertSent = true;
            Alerts.trySend(NotificationEvents.PROXY_LISTENER_DOWN, "listener#http",
                HohenheimMicrocopy.ALERT.of("listener_down_subject").withArg("protocol", "HTTP"),
                HohenheimMicrocopy.ALERT.of("listener_down_body").withArg("reason", reasonOrDash(getHttpFailure())));
        }
        boolean httpsDown = httpsState == State.FAILED
            || (httpsState == State.RUNNING && httpsFailureReason != null);
        if (!httpsDownAlertSent && httpsDown && httpsRestartAttempts >= 2) {
            httpsDownAlertSent = true;
            Alerts.trySend(NotificationEvents.PROXY_LISTENER_DOWN, "listener#https",
                HohenheimMicrocopy.ALERT.of("listener_down_subject").withArg("protocol", "HTTPS"),
                HohenheimMicrocopy.ALERT.of("listener_down_body").withArg("reason", reasonOrDash(getHttpsFailure())));
        }
    }

    private static @NonNull Microcopy reasonOrDash(@Nullable Microcopy reason) {
        return reason == null ? Microcopy.literal("-") : reason;
    }

    private void noteHttpListenerHealthy() {
        if (httpDownAlertSent) {
            Blast.log("Proxy HTTP listener recovered after", httpRestartAttempts, "restart attempts");
        }
        httpRestartAttempts = 0;
        httpNextRestartAttemptAt = 0;
        httpDownAlertSent = false;
    }

    private void noteHttpsListenerHealthy() {
        if (httpsDownAlertSent) {
            Blast.log("Proxy HTTPS listener recovered after", httpsRestartAttempts, "restart attempts");
        }
        httpsRestartAttempts = 0;
        httpsNextRestartAttemptAt = 0;
        httpsDownAlertSent = false;
    }

    private void recordHttpRestartFailure() {
        httpRestartAttempts++;
        httpNextRestartAttemptAt = clock.getAsLong() + RESTART.delayAfter(httpRestartAttempts).toMillis();
    }

    private void recordHttpsRestartFailure() {
        httpsRestartAttempts++;
        httpsNextRestartAttemptAt = clock.getAsLong() + RESTART.delayAfter(httpsRestartAttempts).toMillis();
    }

    /** Test seam: replaces the clock the restart backoff is computed against. */
    public void setClockForTesting(LongSupplier replacement) {
        this.clock = replacement;
    }

    /** Test seam: what every stream's TCP port bound from now on accepts with. */
    public void setStreamSocketsForTesting(PublicTcpListener.@NonNull ServerSocketFactory sockets) {
        streams.setSocketsForTesting(sockets);
    }

    /** Test seam. */
    public int getHttpRestartAttemptsForTesting() {
        return httpRestartAttempts;
    }

    /** Test seam. */
    public long getHttpNextRestartAttemptAtForTesting() {
        return httpNextRestartAttemptAt;
    }

    /** Test seam. */
    public int getHttpsRestartAttemptsForTesting() {
        return httpsRestartAttempts;
    }

    /** Test seam. */
    public long getHttpsNextRestartAttemptAtForTesting() {
        return httpsNextRestartAttemptAt;
    }

    private void reloadListeners(boolean respectBackoff) {
        long now = clock.getAsLong();
        try {
            loadCertificatesAndRoutes();
        } catch (Exception e) {
            Blast.log("PROXY: reload failed:", e.getMessage());
        }

        // Restart HTTP if it was failed
        if (httpState == State.FAILED && (!respectBackoff || now >= httpNextRestartAttemptAt)) {
            Blast.log("Proxy HTTP was FAILED -- attempting restart");
            startHttpListener();
        }

        boolean wantsTermination = !certificateStore.isEmpty();
        boolean wantsPassthrough = dispatcher.hasTlsPassthroughRoutes();
        if (!wantsTermination && !wantsPassthrough) {
            if (httpsState != State.STOPPED || publicHttpsAddress != null) {
                stopHttpsResources();
                dispatcher.setHttpsAvailable(false);
                httpsState = State.STOPPED;
                recordHttpsFailure("No certificates or TLS passthrough routes loaded", null);
                Blast.log("Proxy HTTPS stopped: no terminating or passthrough routes remain");
            }
            return;
        }

        if (httpsState != State.RUNNING) {
            if (respectBackoff && now < httpsNextRestartAttemptAt) return;
            // NOT cert-gated: this branch fires on ANY reload while certificates or
            // passthrough routes exist and the listener is down. The old log text said
            // "after certificate reload", which cost real diagnosis time in the Aug 04
            // incident by making the recovery read as certificate-event-only.
            Blast.log("Proxy HTTPS was DOWN -- attempting restart",
                "(certificates or passthrough routes are present)");
            stopHttpsResources();
            startHttpsListener();
            return;
        }

        if (wantsTermination && httpsServer == null) {
            if (respectBackoff && now < httpsNextRestartAttemptAt) return;
            try {
                httpsTerminationAddress = startHttpsTermination();
                dispatcher.setHttpsAvailable(true);
                recordHttpsFailure(null, null);
                noteHttpsListenerHealthy();
                Blast.log("Proxy HTTPS termination enabled after reload");
            } catch (Exception e) {
                dispatcher.setHttpsAvailable(false);
                recordHttpsFailure(e.getMessage(), null);
                recordHttpsRestartFailure();
                Blast.log("PROXY HTTPS TERMINATION START FAILED:", e.getMessage());
                if (!wantsPassthrough) {
                    stopHttpsResources();
                    httpsState = State.FAILED;
                }
            }
        } else if (!wantsTermination && httpsServer != null) {
            httpsTerminationAddress = null;
            stop(httpsServer);
            httpsServer = null;
            dispatcher.setHttpsAvailable(false);
            recordHttpsFailure(null, null);
            noteHttpsListenerHealthy();
            Blast.log("Proxy HTTPS termination stopped; passthrough remains available");
        } else if (!wantsTermination && httpsFailureReason != null) {
            // Passthrough-only is now the WANTED shape: a lingering termination-failure
            // reason from a deleted certificate would otherwise read as degraded forever
            // and keep the supervisor probing a mode nothing asks for.
            recordHttpsFailure(null, null);
            noteHttpsListenerHealthy();
        }
    }

    /**
     * Get listener info for discovering bound ports (useful in tests with port 0).
     */
    public Undertow.ListenerInfo getHttpListenerInfo() {
        if (httpServer == null) return null;
        var listeners = httpServer.getListenerInfo();
        return listeners.isEmpty() ? null : listeners.get(0);
    }

    public Undertow.ListenerInfo getHttpsListenerInfo() {
        if (httpsServer == null) return null;
        var listeners = httpsServer.getListenerInfo();
        return listeners.isEmpty() ? null : listeners.get(0);
    }

    /** Public HTTPS address; unlike getHttpsListenerInfo this is the one clients reach. */
    public InetSocketAddress getHttpsAddress() {
        return publicHttpsAddress;
    }

    /** Public HTTP address; with PROXY v2 ingress this differs from the internal Undertow listener. */
    public InetSocketAddress getHttpAddress() {
        return publicHttpAddress;
    }

    /** Stops a listener that served, and ends the exchanges it left open. */
    private static void stop(Undertow server) {
        server.stop();
        BrokenStreams.endLeftBehind();
    }

    private void stopHttpResources() {
        // Withdrawn before anything else: a stopped socket front must not leave the
        // per-request refusal armed for a plain TCP listener that replaces it.
        ProxyScheme.setSocketFrontMode(false);
        for (PublicTcpListener listener : httpFrontListeners) {
            listener.close();
        }
        httpFrontListeners.clear();
        publicHttpAddress = null;
        httpTerminationAddress = null;
        if (httpSocketBridge != null) {
            httpSocketBridge.close();
            httpSocketBridge = null;
        }
        if (httpServer != null) {
            stop(httpServer);
            httpServer = null;
        }
    }

    private void stopHttpsResources() {
        for (PublicTcpListener listener : httpsFrontListeners) {
            listener.close();
        }
        httpsFrontListeners.clear();
        publicHttpsAddress = null;
        httpsTerminationAddress = null;
        if (httpsServer != null) {
            stop(httpsServer);
            httpsServer = null;
        }
    }

    /**
     * Combined worst-of-both listener state. A dead HTTPS listener used to be invisible
     * here (HTTP-only), which is how a six-day port-443 outage went unnoticed.
     */
    public State getState() {
        if (httpState == State.FAILED || httpsState == State.FAILED) return State.FAILED;
        return httpState;
    }

    /** The reason for {@link #getState()}, including a degraded-termination reason while RUNNING. */
    public String getFailureReason() {
        if (httpState == State.FAILED) return httpFailureReason;
        if (httpsState == State.FAILED) return httpsFailureReason;
        if (httpsState == State.RUNNING && httpsFailureReason != null) return httpsFailureReason;
        return null;
    }
}
