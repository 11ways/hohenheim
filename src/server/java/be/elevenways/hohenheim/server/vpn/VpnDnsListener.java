package be.elevenways.hohenheim.server.vpn;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.Inet4Address;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Objects;

/**
 * The listener on the server's own VPN address, answering the VPN devices' names (design section 6, point 2) and,
 * while that switch is on, the sites the VPN is told to send here ({@link VpnSiteNames}): bound where the interface of
 * the host's VPN client holds an address, moved when that address changes, gone when it goes.
 *
 * AIDEV-NOTE: it binds the INSIDE port ({@link HohenheimSettings.Networks#INSIDE_DNS_PORT}), never 53. Measured on
 * Daystrom 2026-12-06 with the very binds DnsServer makes: while the public listener holds 0.0.0.0:53 (its default),
 * a bind of the VPN address on 53 is refused ("Address already in use", UDP and TCP, in either order), and the same
 * address on another port binds beside it. So the nameserver group the VPN is told names that port, and the public
 * listener's setting is left as it is. Hohenheim reads the address, never starts or changes the host's VPN client.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class VpnDnsListener {

    private static @Nullable DnsServer running;
    private static @Nullable String boundTo;
    private static @Nullable Microcopy failure;

    private VpnDnsListener() {
    }

    /** @return the server's own IPv4 address on the VPN, read from its client's interface; null when it is no device */
    public static @Nullable String ownAddress() {
        String name = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.VPN_INTERFACE);
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            NetworkInterface card = NetworkInterface.getByName(name.trim());
            if (card == null || !card.isUp()) {
                return null;
            }
            for (InterfaceAddress address : card.getInterfaceAddresses()) {
                if (address.getAddress() instanceof Inet4Address four) {
                    return four.getHostAddress();
                }
            }
        } catch (SocketException unreadable) {
            Blast.log("DNS: the VPN interface", name, "could not be read:", unreadable.getMessage());
        }
        return null;
    }

    /**
     * Binds the listener to the VPN address the interface holds now, moving it when the address changed; only while a
     * VPN connection is stored, since without one no device's name is known and the VPN asks nobody here. A bind that
     * fails is said in words ({@link #startupFailure}) and tried again at the next follow.
     *
     * @return the address it answers on, null when it answers nowhere (no connection, no device, no inside port, or
     *         the bind failed)
     */
    public static synchronized @Nullable String follow() {
        Integer port = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_PORT);
        String address = port == null || port <= 0 || VpnConnections.stored() == null ? null : ownAddress();
        if (Objects.equals(address, boundTo) && (running != null) == (address != null)) {
            return boundTo;
        }
        stop();
        if (address == null) {
            return null;
        }
        DnsServer listener = DnsServer.devices(VpnSiteNames::before);
        if (listener.startAt("the listener on the VPN address", address, port, null,
                HohenheimSettings.Networks.INSIDE_DNS_PORT)) {
            running = listener;
            boundTo = address;
        } else {
            failure = listener.getStartupFailure();
        }
        return boundTo;
    }

    /** @return why the last follow bound no listener on the VPN address, in the operator's words; null when none */
    public static synchronized @Nullable Microcopy startupFailure() {
        return failure;
    }

    /** @return the VPN address the listener answers on now, null when it answers nowhere */
    public static synchronized @Nullable String boundTo() {
        return boundTo;
    }

    /** @return where the listener answers now, as {@code address:port}; null when it answers nowhere */
    public static synchronized @Nullable String answersOn() {
        return boundTo == null ? null : boundTo + ":" + port();
    }

    /** @return the port the listener answers on, the inside port */
    public static int port() {
        Integer port = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_PORT);
        return port == null ? 0 : port;
    }

    /** Stops the listener and forgets why it failed; idempotent. */
    public static synchronized void stop() {
        DnsServer listener = running;
        running = null;
        boundTo = null;
        failure = null;
        if (listener != null) {
            listener.stop();
        }
    }
}
