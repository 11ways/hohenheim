package be.elevenways.hohenheim.server.devtunnel;

import be.elevenways.hohenheim.server.sitetype.UpstreamTarget;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;

/**
 * One live dev-site registration inside a dev namespace: the claimed name, the
 * tunnel connection serving it, and the loopback bridge the proxy forwards to.
 */
public final class DevLease {

    private final int siteId;
    private final String name;
    private final String origin;
    private final @Nullable UUID accountId;
    private final DevTunnelServerHandler handler;
    private final DevTunnelBridge bridge;
    private final UpstreamTarget target;
    private final Instant registeredAt = Now.instant();
    private final String remoteDescription;

    /**
     * @param accountId the person whose key registered it, null for a namespace token's registration
     */
    DevLease(int siteId, String name, String origin, @Nullable UUID accountId, DevTunnelServerHandler handler,
             DevTunnelBridge bridge, String remoteDescription) {
        this.siteId = siteId;
        this.name = name;
        this.origin = origin;
        this.accountId = accountId;
        this.handler = handler;
        this.bridge = bridge;
        this.remoteDescription = remoteDescription;
        this.target = new UpstreamTarget(URI.create("http://127.0.0.1:" + bridge.getPort() + "/"), false);
    }

    public int getSiteId() { return siteId; }
    public String getName() { return name; }
    public String getOrigin() { return origin; }
    /** @return the person whose key registered it, null for a namespace token's registration */
    public @Nullable UUID getAccountId() { return accountId; }
    public Instant getRegisteredAt() { return registeredAt; }
    /** @return the address the tunnel client connected from, as the trusted-proxy resolution reads it */
    public String getRemoteDescription() { return remoteDescription; }
    public int getActiveStreams() { return handler.getActiveStreamCount(); }

    public UpstreamTarget getTarget() { return target; }

    DevTunnelServerHandler getHandler() { return handler; }
    DevTunnelBridge getBridge() { return bridge; }
}
