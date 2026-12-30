package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.net.Hostnames;
import be.elevenways.hohenheim.server.proxy.AskProofs;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.protoblast.common.http.DefaultPorts;
import be.elevenways.protoblast.common.net.AddressScope;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.UrlPolicy;
import be.elevenways.zenit.server.net.OutboundNetwork;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.net.PinnedFetcher;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The server that asks in a round: its name, the IP families it can ask over and the listener it asks its own
 * addresses at, and THE guard it judges every target with.
 *
 * AIDEV-NOTE: an ask out goes through core's guard over a resolver of ONE family (the installed resolver's answer
 * filtered), so a fetch of a name with both families never hides a dead one behind a live one; a family the name has
 * no address of is not asked over ({@link #unasked}), never a failure. The policy is the public internet, plus the
 * private networks only where this host's boot declares checks_private_networks (core's PrivateNetworkOptIn, the
 * host's declaration, never a setting a caller changes), so a master can never make a server look into its own
 * network. Asking its own address, a server resolves the name for real (the name must resolve) and then dials its own
 * listener on the loopback, the visitor's name kept for TLS and routing: that proves name, certificate, route and
 * answer, never the way in, and never where the name points.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CheckAsker {

    /** How long one ask may take, connecting included; inside the link call's ten seconds. */
    public static final Duration ASK_DEADLINE = Duration.ofSeconds(8);

    /** How long one connection attempt may take. */
    static final Duration CONNECT = Duration.ofSeconds(4);

    /**
     * The ports the proxy of this server listens on, its own addresses asked there.
     *
     * @param httpPort  null when it serves no HTTP
     * @param httpsPort null when it serves no HTTPS
     */
    public record Listener(@Nullable Integer httpPort, @Nullable Integer httpsPort) {

        /** @return the listener of a running proxy, null for none */
        public static @Nullable Listener of(@Nullable ProxyServer proxy) {
            if (proxy == null) {
                return null;
            }
            InetSocketAddress http = proxy.getHttpAddress();
            InetSocketAddress https = proxy.getHttpsAddress();
            if (http == null && https == null) {
                return null;
            }
            return new Listener(http == null ? null : http.getPort(), https == null ? null : https.getPort());
        }
    }

    private final @NonNull String name;
    private final @NonNull Set<CheckFamily> families;
    private final @Nullable Listener listener;
    private final AskProofs.@Nullable Minter proofs;

    /**
     * @param families the families it may ask over
     * @param listener where it asks its own addresses; null asks none of them
     */
    public CheckAsker(@NonNull String name, @NonNull Set<CheckFamily> families, @Nullable Listener listener) {
        this(name, families, listener, null);
    }

    private CheckAsker(@NonNull String name, @NonNull Set<CheckFamily> families, @Nullable Listener listener,
                       AskProofs.@Nullable Minter proofs) {
        this.name = name;
        this.families = families.isEmpty() ? Set.of() : Collections.unmodifiableSet(EnumSet.copyOf(families));
        this.listener = listener;
        this.proofs = proofs;
    }

    /** @return this asker proving its asks of the cluster's own addresses with {@code proofs}; null proves none */
    public @NonNull CheckAsker proving(AskProofs.@Nullable Minter proofs) {
        return new CheckAsker(this.name, this.families, this.listener, proofs);
    }

    /**
     * @return the proof its ask of the target carries, null for none: a target that is no own address of the
     *         cluster (someone else's site never gets one) or an asker that proves nothing
     */
    @Nullable String proofFor(@NonNull CheckTarget target) {
        String host = WebCheck.hostOf(target.address());
        return this.proofs == null || host == null || !target.clusterAddress() ? null
            : this.proofs.proofFor(Hostnames.fromHostHeader(host));
    }

    /** @return its name, as the servers' list says it */
    public @NonNull String name() {
        return this.name;
    }

    /** @return whether it can ask over the family */
    public boolean has(@NonNull CheckFamily family) {
        return this.families.contains(family);
    }

    /** @return the families it can ask over */
    public @NonNull Set<CheckFamily> families() {
        return this.families;
    }

    /** @return whether it asks the target as itself: its own address, at its own listener */
    public boolean asksItself(@NonNull CheckTarget target) {
        return target.siteId() != null && this.name.equals(target.owner()) && this.listener != null;
    }

    /**
     * @param family  the family asked over; null for none (a name, a report)
     * @param schemes the schemes the target's text is checked under ("https", "tcp", "ping")
     * @return the guard an ask out is judged by
     */
    @NonNull OutboundUrlGuard guard(@Nullable CheckFamily family, @NonNull String... schemes) {
        UrlPolicy policy = HohenheimSettings.Cluster.CHECKS_PRIVATE_NETWORKS.policy();
        OutboundUrlGuard.HostResolver resolver = family == null ? CheckAsker::resolve
            : host -> ofFamily(resolve(host), family);
        return OutboundUrlGuard.resolvingWith(resolver, policy).forSchemes(schemes);
    }

    /** @return the guard of an ask of its own address: every address the name has is answered by the loopback */
    @NonNull OutboundUrlGuard selfGuard() {
        return OutboundUrlGuard.anyAddressResolvingWith(host -> new InetAddress[] {InetAddress.getLoopbackAddress()})
            .forSchemes("http", "https");
    }

    /** @return a fetcher for one ask: redirects handed back, never followed; its own addresses at its listener */
    @NonNull PinnedFetcher fetcher(@NonNull OutboundUrlGuard guard, boolean self) {
        PinnedFetcher.Builder builder = PinnedFetcher.builder(guard)
            .connectTimeout(CONNECT)
            .deadline(ASK_DEADLINE)
            .redirects(PinnedFetcher.Redirects.handBack());
        Listener own = this.listener;
        if (self && own != null) {
            builder.connectingWith((address, port, timeout) -> {
                Integer at = port == DefaultPorts.of("https") ? own.httpsPort() : own.httpPort();
                if (at == null) {
                    throw new IOException("this server serves no such listener");
                }
                return PinnedFetcher.DIRECT.connect(InetAddress.getLoopbackAddress(), at, timeout);
            });
        }
        return builder.build();
    }

    /** @return what the installed resolver answers for the host, every family; an address literal is itself */
    public static InetAddress @NonNull [] resolve(@NonNull String host) throws IOException {
        byte[] literal = IpRanges.parseLiteral(IpRanges.stripBrackets(host));
        if (literal != null) {
            return new InetAddress[] {InetAddress.getByAddress(literal)};
        }
        return OutboundNetwork.SEAM.require().resolver().resolve(host);
    }

    /** @return the addresses of one family among {@code all}; empty when it has none */
    public static InetAddress @NonNull [] ofFamily(InetAddress @NonNull [] all, @NonNull CheckFamily family) {
        List<InetAddress> kept = new ArrayList<>();
        for (InetAddress address : all) {
            if (family.admits(address)) {
                kept.add(address);
            }
        }
        return kept.toArray(new InetAddress[0]);
    }

    /**
     * What a name says before anything is dialled over a family.
     *
     * @param answer    a failure when the name does not resolve, NOT_ASKED when it has no address of the family,
     *                  null to go on
     * @param addresses the name's addresses of the family (of every family for none), empty unless it goes on
     */
    record Named(@Nullable CheckAnswer answer, InetAddress @NonNull [] addresses) {
    }

    /** @param family null for every family the name has */
    static @NonNull Named named(@NonNull String host, @Nullable CheckFamily family) {
        InetAddress[] resolved;
        try {
            resolved = resolve(host);
        } catch (IOException | RuntimeException unresolvable) {
            return new Named(new CheckAnswer.Failed(CheckFailure.NO_NAME, null), new InetAddress[0]);
        }
        if (resolved.length == 0) {
            return new Named(new CheckAnswer.Failed(CheckFailure.NO_NAME, null), resolved);
        }
        InetAddress[] kept = family == null ? resolved : ofFamily(resolved, family);
        return kept.length == 0 ? new Named(CheckAnswer.NOT_ASKED, kept) : new Named(null, kept);
    }

    /**
     * The families this server asks over: those of a public address one of its hosts declares, and those of a
     * public address one of its interfaces holds. Two reads of nothing but the hosts' two columns.
     *
     * @return the families, empty when it has neither
     */
    public static @NonNull Set<CheckFamily> ownFamilies() {
        Set<CheckFamily> families = EnumSet.noneOf(CheckFamily.class);
        for (Row host : Models.get(HostModel.class).find()
                .all()) {
            if (host.get(HostModel.PUBLIC_IPV4) != null) {
                families.add(CheckFamily.IPV4);
            }
            if (host.get(HostModel.PUBLIC_IPV6) != null) {
                families.add(CheckFamily.IPV6);
            }
        }
        try {
            for (NetworkInterface face : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress address : Collections.list(face.getInetAddresses())) {
                    if (UrlPolicy.PUBLIC_INTERNET.addressProblemOf(AddressScope.of(address.getAddress())) == null) {
                        families.add(address instanceof Inet6Address ? CheckFamily.IPV6 : CheckFamily.IPV4);
                    }
                }
            }
        } catch (SocketException unreadable) {
            // The declared families stand alone.
        }
        return families;
    }
}
