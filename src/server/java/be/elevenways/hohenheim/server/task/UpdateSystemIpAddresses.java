package be.elevenways.hohenheim.server.task;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * Discovers local IP addresses on the system (for listen_on validation and the settings UI),
 * refreshed once at boot and hourly via the zenit task scheduler.
 */
public class UpdateSystemIpAddresses extends ScheduledTask {

    /** How long discovered addresses count as today's: this task's own hour. */
    private static final Duration DISCOVERED_FOR = Duration.ofHours(1);

    private static volatile List<String> localAddresses = List.of();

    /** What {@link #held} answers, of the same discovery as {@link #localAddresses}. */
    private static volatile List<String> held = List.of();

    private static volatile @Nullable Instant discoveredAt;

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("update_system_ip_addresses");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull UpdateSystemIpAddresses newTask() {
        return new UpdateSystemIpAddresses();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(
            List.of(ScheduleDeclaration.bootAndCron("8 * * * *")),
            HohenheimRoles.Role.PROXY, HohenheimRoles.Role.FIREWALL);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        discover();
    }

    /**
     * Scan network interfaces and refresh the cached local-address list.
     *
     * @throws java.io.UncheckedIOException when interface enumeration fails --
     *         the task system records the FAILED run; the previous cached list
     *         stays in effect, which beats silently degrading to loopback-only
     */
    public static void discover() {
        List<String> addresses = new ArrayList<>();
        List<String> networks = new ArrayList<>();

        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;

                for (InterfaceAddress on : iface.getInterfaceAddresses()) {
                    InetAddress addr = on.getAddress();
                    if (!addr.isLoopbackAddress()) {
                        addresses.add(addr.getHostAddress());
                        networks.add(heldOn(addr, on.getNetworkPrefixLength()));
                    }
                }
            }
        } catch (java.net.SocketException e) {
            throw new java.io.UncheckedIOException("Network interface enumeration failed", e);
        }

        // Always include loopback
        for (String loopback : List.of("127.0.0.1", "::1")) {
            addresses.add(loopback);
            networks.add(loopback);
        }

        localAddresses = List.copyOf(addresses);
        held = List.copyOf(networks);
        discoveredAt = Now.instant();
        Blast.log("TASK: UpdateSystemIpAddresses found", addresses.size(), "addresses");
    }

    /** @return an address as {@link #held} names it: Java writes an IPv6 one with its card ("%eth0"), no literal at all */
    private static @NonNull String heldOn(@NonNull InetAddress address, int prefix) {
        String text = address.getHostAddress();
        int zone = text.indexOf('%');
        return address.getAddress().length == 4 ? text
            : (zone < 0 ? text : text.substring(0, zone)) + "/" + prefix;
    }

    public static List<String> getLocalAddresses() {
        return localAddresses;
    }

    /**
     * What this machine holds: each IPv4 address, and each IPv6 address with the prefix its card has it under. A /64
     * says the network is this machine's, a /128 that it holds the one address among strangers.
     */
    public static @NonNull List<String> held() {
        return held;
    }

    /** Test seam: what {@link #held} answers until the next discovery. */
    public static void holdForTests(@NonNull List<String> networks) {
        held = List.copyOf(networks);
    }

    /**
     * The local addresses, discovered now when no run has within {@link #DISCOVERED_FOR}: none runs without the proxy
     * and firewall roles, and a server's sshd is told them there too.
     *
     * AIDEV-NOTE: the scheduled boot run is asynchronous, so a reader that must not see an empty list (the own-IP ban
     * guard before enforcement starts, "Points here" on the first Addresses render) asks through this. A failed
     * enumeration is logged and leaves the list as it was.
     */
    public static @NonNull List<String> ensureDiscovered() {
        Instant at = discoveredAt;
        if (at == null || !Now.instant().isBefore(at.plus(DISCOVERED_FOR))) {
            try {
                discover();
            } catch (RuntimeException e) {
                Blast.log("TASK: local-address discovery failed -", e.getMessage());
            }
        }
        return localAddresses;
    }
}
