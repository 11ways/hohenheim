package be.elevenways.hohenheim.server.devtunnel;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.upstream.kinds.DevNamespaceUpstreamKind;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.thread.ScheduledJob;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ActingPrincipal;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.websocket.WebSocketHandshake;
import be.elevenways.zenit.common.websocket.WebSocketHandler;
import be.elevenways.zenit.common.websocket.WebSocketSession;
import be.elevenways.zenit.server.devtunnel.TunnelFrames;
import be.elevenways.zenit.server.devtunnel.TunnelMessage;
import be.elevenways.zenit.server.devtunnel.TunnelStream;
import be.elevenways.zenit.server.devtunnel.TunnelTransport;
import be.elevenways.zenit.server.http.HostPattern;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.channels.SocketChannel;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Server half of one dev-tunnel connection: authenticates the register message (a dev-namespace site's registration
 * token, or the person a personal API key signed in at the upgrade), claims the name lease (newest registration
 * wins; a person's namespace under its cap), bridges Undertow proxy connections onto tunnel streams, and answers
 * heartbeats.
 *
 * The handshake signs in a presented bearer key and admits a client presenting none as nobody; a connection that has
 * not registered within the auth window is dropped, and a registered one has its credential re-resolved on every
 * {@link #revalidate()} tick. All frame handling arrives on the connection's serial receive lane (zenit's WS
 * dispatch), so control handling needs no extra ordering locks.
 */
public final class DevTunnelServerHandler implements WebSocketHandler, TunnelTransport {

    private static final long AUTH_TIMEOUT_MS = 10_000;
    private static final long IDLE_TIMEOUT_MS = 90_000;
    private static final int MAX_PRE_AUTH_CONNECTIONS = 32;
    // AIDEV-NOTE: a claimed name is one DNS label, the same rule a person's handle obeys (DevNamespaces.isLabel).

    /**
     * One shared scheduler for all connections' auth/idle timers: the endpoint is
     * unauthenticated until the register frame, so per-connection scheduler
     * threads would let anonymous peers burn platform threads. A runtime member: its stop
     * cancels the pending timers (the runtime closed the sockets they guard first).
     */
    private static final JobRunnerGroup.Member TIMERS =
        RuntimeJobs.GROUP.member("dev-tunnel-timers", JobRunnerGroup.StopMode.DRAIN);
    private static final AtomicInteger PRE_AUTH_CONNECTIONS = new AtomicInteger();

    private final WebSocketSession session;
    private final JobRunner jobs = JobRunner.create("dev-tunnel-server");
    private final Object sendLock = new Object();
    private final Map<Integer, TunnelStream> streams = new ConcurrentHashMap<>();
    private final AtomicInteger nextStreamId = new AtomicInteger(1);
    private final java.util.List<ScheduledJob> timers = new java.util.concurrent.CopyOnWriteArrayList<>();

    private volatile @Nullable DevLease lease;
    /** sha256 of the token this connection registered with; never the token itself. */
    private volatile @Nullable String tokenDigest;
    /** The person whose key registered this connection, null on the token path. */
    private volatile @Nullable UUID accountId;
    private volatile @Nullable DevTunnelBridge bridge;
    private volatile long lastSeenAt = Now.millis();
    private volatile boolean closed;
    private volatile boolean preAuthCounted;

    public DevTunnelServerHandler(WebSocketSession session) {
        this.session = session;
    }

    // ------------------------------------------------------------------
    // WebSocketHandler
    // ------------------------------------------------------------------

    @Override
    public void onOpen() {
        if (PRE_AUTH_CONNECTIONS.incrementAndGet() > MAX_PRE_AUTH_CONNECTIONS) {
            PRE_AUTH_CONNECTIONS.decrementAndGet();
            Blast.log("Dev tunnel: refusing connection, too many pending registrations");
            teardown("too many pending registrations", true);
            return;
        }
        preAuthCounted = true;
        timers.add(TIMERS.get().schedule(() -> {
            if (lease == null && !closed) {
                // Transient: a slow registration round-trip must not permanently
                // silence the client; it reconnects and retries.
                sendControlQuietly(TunnelMessage.transientError("registration timeout"));
                teardown("no registration within " + (AUTH_TIMEOUT_MS / 1000) + "s", true);
            }
        }, AUTH_TIMEOUT_MS));
        timers.add(TIMERS.get().scheduleRepeating(() -> {
            if (!closed && Now.millis() - lastSeenAt > IDLE_TIMEOUT_MS) {
                teardown("idle timeout", true);
            }
        }, 30_000));
    }

    @Override
    public void onTextMessage(String message) {
        lastSeenAt = Now.millis();
        TunnelMessage msg;
        try {
            Object parsed = Zenit.DRY.parse(message);
            if (!(parsed instanceof TunnelMessage control)) {
                return;
            }
            msg = control;
        } catch (RuntimeException e) {
            Blast.log("Dev tunnel: unparseable control message:", e.getMessage());
            return;
        }

        switch (msg.getType()) {
            case TunnelMessage.REGISTER -> handleRegister(msg);
            case TunnelMessage.PING -> sendControlQuietly(TunnelMessage.pong());
            case TunnelMessage.PONG -> { /* lastSeenAt already touched */ }
            case TunnelMessage.EOF -> withStream(msg.getStream(), TunnelStream::receiveEof);
            case TunnelMessage.RESET -> withStream(msg.getStream(), TunnelStream::receiveReset);
            case TunnelMessage.ACK -> {
                Long bytes = msg.getBytes();
                if (bytes != null) {
                    withStream(msg.getStream(), stream -> stream.receiveAck(bytes));
                }
            }
            default -> Blast.log("Dev tunnel: unexpected control message:", msg.getType());
        }
    }

    @Override
    public void onBinaryMessage(byte[] frame) {
        lastSeenAt = Now.millis();
        try {
            int streamId = TunnelFrames.streamId(frame);
            TunnelStream stream = streams.get(streamId);
            if (stream != null) {
                stream.receiveData(TunnelFrames.payload(frame));
            }
        } catch (RuntimeException e) {
            Blast.log("Dev tunnel: bad data frame:", e.getMessage());
        }
    }

    @Override
    public void onClose(int code, String reason) {
        teardown("connection closed", false);
    }

    @Override
    public void onError(Throwable error) {
        teardown("connection error: " + error.getMessage(), false);
    }

    /**
     * Re-resolve the in-band credential of a registered tunnel; false closes it with
     * 1008.
     *
     * AIDEV-NOTE: this hook is the ONLY periodic authorization this connection has.
     * The handshake is anonymous, so nothing the framework resolves at upgrade time
     * describes the peer -- the register frame's token does, and it was checked
     * exactly once. Re-running the SAME resolution registration used (enabled +
     * not-deleted dev-namespace site, matching token, same wildcard base) is what
     * makes a rotated token, a disabled or deleted site, a site retyped away from
     * dev-namespace and a withdrawn wildcard domain all close the live tunnel.
     * Runs off the callback lane (WebSocketRevalidator's runner), so it only reads
     * volatile state and the database.
     */
    @Override
    public boolean revalidate() {
        DevLease current = this.lease;
        if (current == null) {
            // Not registered yet: the auth timeout owns that window, and a
            // pre-registration connection holds no authorization to lose.
            return !this.closed;
        }

        UUID account = this.accountId;
        if (account != null) {
            // The key itself (revoked, expired, its account disabled) the framework asks again before this hook;
            // here: the person may still have a namespace, and it is still the one the lease is served under.
            AccessContext person = personOf(this.session.getPrincipal());
            String base = DevNamespaces.baseDomain();
            DevNamespaces.Namespace namespace = person == null || base == null
                || !person.hasPermission(HohenheimAccess.DEV_TUNNEL) ? null
                : DevNamespaces.standing(DevNamespaces.handleRowOf(account), base);
            return namespace != null && namespace.siteId() == current.getSiteId()
                && current.getOrigin().equals(namespace.originOf(current.getName()));
        }

        String digest = this.tokenDigest;
        Row site = digest == null ? null : findNamespaceSite(digest);
        if (site == null) {
            return false;
        }

        Integer siteId = site.get(SiteModel.ID);
        if (siteId == null || siteId != current.getSiteId()) {
            return false;
        }

        String wildcardBase = firstWildcardBase(current.getSiteId());
        return wildcardBase != null
            && current.getOrigin().equals("https://" + current.getName() + wildcardBase);
    }

    // ------------------------------------------------------------------
    // Registration
    // ------------------------------------------------------------------

    private void handleRegister(TunnelMessage msg) {
        if (closed) {
            return; // teardown already ran; the close frame just hasn't landed yet
        }
        if (lease != null) {
            sendControlQuietly(TunnelMessage.error("already registered"));
            return;
        }

        Integer version = msg.getVersion();
        if (version == null || version != TunnelMessage.PROTOCOL_VERSION) {
            refuse("unsupported protocol version");
            return;
        }

        String name = msg.getName();
        if (!DevNamespaces.isLabel(name)) {
            refuse("invalid name: use lowercase letters, digits and inner dashes");
            return;
        }

        // One endpoint, two declared ways to say which namespace is meant: a namespace token in this frame, or the
        // person a personal key signed in at the upgrade. Never both, never a third.
        String token = msg.getToken();
        AccessContext person = personOf(session.getPrincipal());
        boolean tokened = token != null && !token.isEmpty();
        if (person != null && tokened) {
            refuse("send either a namespace token or a personal key, not both");
            return;
        }
        if (person == null && !tokened) {
            refuse("missing token");
            return;
        }

        Integer siteId;
        String digest = null;
        UUID account = null;
        if (person != null) {
            account = person.accountId();
            siteId = personalNamespace(person);
            if (siteId == null) {
                return;
            }
        } else {
            digest = SecureTokens.sha256Hex(token);
            Row site = findNamespaceSite(digest);
            if (site == null) {
                Blast.log("Dev tunnel: registration for '" + name + "' refused (unknown token)");
                refuse("invalid token");
                return;
            }
            siteId = site.get(SiteModel.ID);
        }

        String wildcardBase = firstWildcardBase(siteId);
        if (wildcardBase == null) {
            refuse("dev namespace has no wildcard domain configured");
            return;
        }

        String origin = "https://" + name + wildcardBase;
        DevTunnelBridge createdBridge;
        try {
            createdBridge = new DevTunnelBridge(this);
        } catch (Exception e) {
            // Transient: a bind/fd hiccup on the proxy should not brick the client.
            sendControlQuietly(TunnelMessage.transientError("could not allocate a bridge: " + e.getMessage()));
            teardown("bridge allocation failed: " + e.getMessage(), true);
            return;
        }

        DevLease newLease = new DevLease(siteId, name, origin, account, this, createdBridge, remoteDescription());
        DevLease replaced;
        // Publish bridge + lease + registry claim under the same lock teardown
        // uses to set `closed`: the auth timer firing mid-registration (the DB
        // scans above can straddle the window) must never leave a zombie lease
        // owned by a torn-down handler, nor leak the freshly bound bridge.
        synchronized (this) {
            if (closed) {
                createdBridge.close();
                Blast.log("Dev tunnel: registration for '" + name + "' lost the race with teardown");
                return;
            }
            this.bridge = createdBridge;
            // Before the lease: revalidate() reads the credential only when a lease
            // exists, so publishing it first keeps the pair consistent.
            this.tokenDigest = digest;
            this.accountId = account;
            // Lease is visible BEFORE the claim races anyone: a racing claim for
            // the same name replaces us immediately, and replacedBy() must see
            // the lease to log it (the bridge is closed via the bridge field).
            this.lease = newLease;
            if (person == null) {
                replaced = DevLeases.claim(newLease);
            } else {
                DevLeases.Capped capped = DevLeases.claimWithin(newLease, DevNamespaces.cap());
                if (!capped.taken()) {
                    this.lease = null;
                    this.accountId = null;
                    String full = person.text(HohenheimMicrocopy.DEV_SESSIONS.of("dev_cap_reached")
                        .withArg("cap", DevNamespaces.cap()));
                    // The bridge goes with the teardown the refusal runs; the lease was never claimed.
                    sendControlQuietly(TunnelMessage.error(full));
                    teardownConnection("registration refused: " + full, true, false);
                    return;
                }
                replaced = capped.replaced();
            }
        }
        releasePreAuthSlot();
        // The site's own writes (a rotated token, a disable, a moved handle's domain) ask this tunnel again at once
        // (SiteAccessChanges); a key's revocation and its account's changes ask it through the framework's own
        // announcements of the principal the upgrade signed in.
        session.revalidateOnChangeOf(SiteModel.MODEL_ID, siteId);

        if (replaced != null) {
            // Off the receive lane: the old handler's send lock may be held by one
            // of its stream pumps, and this lane must not block behind it.
            DevTunnelServerHandler old = replaced.getHandler();
            TIMERS.get().fireAndForget(old::replacedBy);
        }

        sendControlQuietly(TunnelMessage.registered(origin));
        Blast.log("Dev tunnel: '" + name + "' registered on site", siteId, "->", origin);
        Blast.slog("devtunnel.lease_claimed", Map.of(
            "site_id", siteId, "name", name, "origin", origin));
    }

    private void refuse(String reason) {
        sendControlQuietly(TunnelMessage.error(reason));
        teardown("registration refused: " + reason, true);
    }

    /** @return the account the upgrade's key signed in, as its own access; null for nobody or no account */
    private static @Nullable AccessContext personOf(@Nullable Principal principal) {
        if (ActingPrincipal.accountBehind(principal) == null) {
            return null;
        }
        AccessContext person = AccessContext.detached(principal);
        return person.accountId() == null ? null : person;
    }

    /**
     * The person's namespace, made the first time he registers: through the ensure operation, so its gate and its
     * refusals are the ones its REST route and its assistant tool answer.
     *
     * @return the namespace's site, null when refused (the connection is then torn down)
     */
    private @Nullable Integer personalNamespace(@NonNull AccessContext person) {
        if (!person.hasPermission(HohenheimAccess.DEV_TUNNEL)) {
            refuse("this key may not open the dev tunnel: its owner and its scopes both need "
                + HohenheimAccess.DEV_TUNNEL.value());
            return null;
        }
        try {
            OperationPipeline.invoke(OperationRequest.of(DevNamespaceOperations.ENSURE,
                ZenitPlacementSurface.HTTP_API).caller(person));
        } catch (DomainRefusal refused) {
            refuse(person.text(refused.shown()));
            return null;
        } catch (Violations refused) {
            refuse(refused.getMessage());
            return null;
        } catch (RuntimeException failed) {
            // Transient: a race with the person's other first registration, a database hiccup; the client retries.
            Blast.log("Dev tunnel: ensuring the namespace failed:", failed.getMessage());
            sendControlQuietly(TunnelMessage.transientError("the dev namespace could not be made now"));
            teardown("namespace not ensured: " + failed.getMessage(), true);
            return null;
        }
        String base = DevNamespaces.baseDomain();
        DevNamespaces.Namespace namespace = base == null ? null
            : DevNamespaces.standing(DevNamespaces.handleRowOf(Objects.requireNonNull(person.accountId())), base);
        if (namespace == null) {
            refuse(person.text(HohenheimMicrocopy.DEV_SESSIONS.of("dev_namespace_disabled")));
            return null;
        }
        return namespace.siteId();
    }

    /**
     * Constant-time match of a token DIGEST over the enabled dev-namespace sites; a person's namespace answers no
     * token.
     *
     * AIDEV-NOTE: digests, not the token, because revalidation re-runs this
     * resolution for the lifetime of the connection and a live tunnel must not
     * retain its registration secret in memory to do so. findEnabled() already
     * excludes disabled and soft-deleted sites, so this ONE resolution answers
     * registration and revalidation identically. A person's namespace is registered under by its owner's key alone
     * (his permission, his key's scope, the cap): a token stored in its settings would bypass all three, so it
     * matches nothing here.
     */
    private static @Nullable Row findNamespaceSite(String tokenDigest) {
        String typeId = DevNamespaceUpstreamKind.ID.toString();
        Row match = null;
        for (Row site : Models.get(SiteModel.class).findEnabled()) {
            if (!typeId.equals(site.get(SiteModel.UPSTREAM_KIND))) {
                continue;
            }
            Map<String, Object> settings = RawValues.mapOrNull(site.get(SiteModel.SETTINGS));
            String siteToken = settings != null
                ? (String) settings.get(DevNamespaceUpstreamKind.REGISTRATION_TOKEN_KEY) : null;
            String siteDigest = siteToken != null ? SecureTokens.sha256Hex(siteToken) : null;
            // No early break: every candidate is compared so timing does not leak which
            // site (if any) matched.
            if (siteDigest != null && SecureTokens.constantTimeEquals(siteDigest, tokenDigest)
                    && match == null) {
                match = site;
            }
        }
        return match != null && DevNamespaces.isPersonal(match.get(SiteModel.ID)) ? null : match;
    }

    /** The ".dev.example.com" tail of the site's first wildcard domain, or null. */
    private static @Nullable String firstWildcardBase(int siteId) {
        for (Row domain : Models.get(SiteDomainModel.class).findBySiteId(siteId)) {
            HostPattern pattern = HostPattern.tryParse(domain.get(SiteDomainModel.HOSTNAME));
            String base = pattern != null && pattern.port() == null ? pattern.base() : null;
            if (base != null) {
                return "." + base;
            }
        }
        return null;
    }

    private String remoteDescription() {
        WebSocketHandshake handshake = session.getHandshake();
        String address = handshake == null ? null : handshake.remoteIp();
        return address == null || address.isEmpty() ? "unknown" : address;
    }

    // ------------------------------------------------------------------
    // Streams (called by the bridge's accept loop)
    // ------------------------------------------------------------------

    void openStream(SocketChannel socket) {
        if (closed) {
            throw new IllegalStateException("tunnel connection is closed");
        }
        int id = nextStreamId.getAndIncrement();
        TunnelStream[] holder = new TunnelStream[1];
        TunnelStream stream = new TunnelStream(id, socket, this, jobs,
            sid -> streams.remove(sid, holder[0]));
        holder[0] = stream;
        streams.put(id, stream);
        if (closed) {
            // Teardown raced the accept loop and already cleared the map.
            streams.remove(id);
            stream.abort("tunnel connection closed", false);
            throw new IllegalStateException("tunnel connection is closed");
        }
        // The open control frame must precede the stream's first data frame; both go
        // through the send lock, and the pump only starts after open was sent.
        try {
            sendControl(TunnelMessage.open(id));
        } catch (RuntimeException e) {
            // A failed send means the connection is dying: do not leave a
            // never-started stream in the map until teardown finds it.
            streams.remove(id, stream);
            stream.abort("open send failed: " + e.getMessage(), false);
            throw e;
        }
        stream.startPump();
    }

    public int getActiveStreamCount() {
        return streams.size();
    }

    private void withStream(@Nullable Integer streamId, java.util.function.Consumer<TunnelStream> action) {
        TunnelStream.with(streams, streamId, action);
    }

    // ------------------------------------------------------------------
    // TunnelTransport
    // ------------------------------------------------------------------

    @Override
    public void sendControl(TunnelMessage message) {
        String text = Zenit.DRY.stringify(message);
        synchronized (sendLock) {
            session.sendTextBlocking(text);
        }
    }

    @Override
    public void sendData(int streamId, byte[] chunk, int offset, int length) {
        byte[] frame = TunnelFrames.encode(streamId, chunk, offset, length);
        synchronized (sendLock) {
            session.sendBinaryBlocking(frame);
        }
    }

    private void sendControlQuietly(TunnelMessage message) {
        try {
            sendControl(message);
        } catch (RuntimeException ignored) {
            // Connection already unusable; teardown handles the rest.
        }
    }

    // ------------------------------------------------------------------
    // Teardown
    // ------------------------------------------------------------------

    /** A newer registration claimed this lease's name: tell the client and close. */
    void replacedBy() {
        sendControlQuietly(TunnelMessage.replaced());
        // The lease was already removed from the registry by the new claim.
        teardownConnection("replaced by a newer registration", true, false);
    }

    /** The namespace's owner released this name: tell the client (final, so it stops) and close. */
    void releasedByOwner() {
        sendControlQuietly(TunnelMessage.error("released by the namespace's owner"));
        teardown("released by the namespace's owner", true);
    }

    private void teardown(String reason, boolean closeSession) {
        teardownConnection(reason, closeSession, true);
    }

    private void teardownConnection(String reason, boolean closeSession, boolean releaseLease) {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
        }

        releasePreAuthSlot();
        for (ScheduledJob timer : timers) {
            timer.cancel();
        }
        timers.clear();

        // The bridge is closed via its own field: during a replace race the lease
        // may already belong to the winner while OUR bridge still needs closing.
        DevTunnelBridge currentBridge = bridge;
        if (currentBridge != null) {
            currentBridge.close();
        }

        DevLease current = lease;
        if (current != null) {
            if (releaseLease) {
                DevLeases.release(current);
            }
            Blast.log("Dev tunnel: '" + current.getName() + "' disconnected (" + reason + ")");
            Blast.slog("devtunnel.lease_released", Map.of(
                "site_id", current.getSiteId(), "name", current.getName(), "reason", reason));
        }

        for (TunnelStream stream : streams.values()) {
            stream.abort(reason, false);
        }
        streams.clear();
        jobs.shutdownNow();

        if (closeSession) {
            try {
                session.close(1000, reason);
            } catch (RuntimeException ignored) {
                // Session already gone.
            }
            // Backstop: a peer that never completes the close handshake (or keeps
            // sending while refusing to read) would otherwise hold the channel —
            // and any blocked send — open indefinitely.
            try {
                TIMERS.get().schedule(session::abort, 2_000);
            } catch (IllegalStateException stopped) {
                // The runtime stopped: nothing is left to wait for the peer's close.
                session.abort();
            }
        }
        else {
            // Transport already failed; make sure any blocked send is released.
            session.abort();
        }
    }

    private synchronized void releasePreAuthSlot() {
        if (preAuthCounted) {
            preAuthCounted = false;
            PRE_AUTH_CONNECTIONS.decrementAndGet();
        }
    }
}
