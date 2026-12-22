package be.elevenways.hohenheim.server.docker;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.DeviceHolder;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.vpn.VpnWayIns;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * THE one home of what a Docker app is given because it IS the way out of a network of one's own (Through an app), or
 * the network's way in while it carries what its members send into the VPN (VpnReaches): the capability, the device and
 * the network settings a VPN client needs to pass the network's packets on. The
 * hardening policy stamps them from that fact, the runtime judges a made container against them, and the network's
 * read says them; none of them is declarable by an app's author.
 *
 * AIDEV-NOTE: the role follows the NETWORK's fact ({@code networks.gateway_instance_id}, an operator's act through
 * network_set), never the app's own settings, and only while it holds: a container made while it held keeps it until
 * it is made again, which the next start does (InstanceService.madeOtherwise) and a change of the gateway asks for at
 * once (OwnNetworks.followGateway). NET_ADMIN is the trade ContainerHardening refuses an author for (an address of its
 * own choosing escapes a subnet-keyed policy); the gateway's card already forwards others' packets with their
 * addresses, so its own address is the one it is not held to (NetworkCard.forwards), and its read says it holds this.
 * Every container the policy makes for the app carries it, its files sibling and one-shots too: they run the app's own
 * image and author's commands, so they hold nothing the app itself does not.
 *
 * AIDEV-NOTE: measured 2026-12-15 on an Alpine 6.12 kernel with the wireguard module installed and not loaded: a
 * Docker container holding exactly these grants (drop ALL, the SERVICE set, NET_ADMIN, no-new-privileges) loads it by
 * {@code ip link add wg0 type wireguard}, and without NET_ADMIN is refused "Operation not permitted" and loads nothing.
 * So the server loads no module for a gateway. The tunnel device is the wireguard-go fallback; on every server
 * install-host.sh admits (systemd) {@code /dev/net/tun} is a static node (kmod-static-nodes) whose open loads tun, and
 * a daemon that cannot find it refuses the create in words (DeployFailure.DEVICE_MISSING).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GatewayRole {

    /** The capability: its own network namespace's interfaces, routes and packet filter, the tunnel's among them. */
    public static final String CAPABILITY = "NET_ADMIN";

    /** The tunnel device a user-space WireGuard (wireguard-go) opens when the kernel's own module is not there. */
    public static final String TUNNEL = "/dev/net/tun";

    /**
     * The network settings of its own namespace: forwarding the members' packets, and the mark a WireGuard client's
     * routing rule reads under strict reverse-path filtering (wg-quick writes it itself, which a container's
     * read-only {@code /proc/sys} refuses).
     */
    public static final Map<String, String> SYSCTLS = Collections.unmodifiableMap(BlastCollection.orderedStrings(
        "net.ipv4.ip_forward", "1",
        "net.ipv4.conf.all.src_valid_mark", "1"));

    private GatewayRole() {
    }

    /**
     * @return whether the app is given the role now: a Docker container app (made by Docker in one container) that is
     *         the way out of a network it is on, or the way in of a network whose apps reach a range over the VPN
     *         ({@link VpnWayIns#carriesMembers}); with no datasource to ask there is no fact, so no role
     */
    public static boolean holds(@Nullable Integer instanceId) {
        if (instanceId == null || !Models.get(InstanceModel.class).resolvesDatasource()) {
            return false;
        }
        Row app = Models.get(InstanceModel.class).findById(instanceId);
        return app != null && (givenTo(app) && OwnNetworks.isWayOut(instanceId) || VpnWayIns.carriesMembers(app));
    }

    /** @return whether the role reaches this app's kind: one Docker makes in one container, as its devices are given */
    public static boolean givenTo(@NonNull Row app) {
        InstanceKindHandler kind = InstanceKinds.handlerOf(app);
        return kind != null && kind.deviceHolder() == DeviceHolder.PROGRAM_CONTAINER;
    }

    /**
     * Whether an app of this kind can pass a network's packets on as its way out: an Incus guest is root of its own
     * namespace, a Docker container app is given the role, and every other kind holds no network capability.
     */
    public static boolean canForward(@NonNull Row app) {
        InstanceKindHandler kind = InstanceKinds.handlerOf(app);
        DeviceHolder holder = kind == null ? null : kind.deviceHolder();
        if (holder == null) {
            return false;
        }
        return switch (holder) {
            case VIRTUAL_MACHINE, SYSTEM_CONTAINER, PROGRAM_CONTAINER -> true;
            // An application's release container holds no network capability (ContainerHardening.SERVICE).
            case RELEASES -> false;
        };
    }

    /** @return the container settings, as a daemon spells them, the role grants: {@code key=value} each */
    public static @NonNull List<String> settings() {
        List<String> settings = new ArrayList<>();
        SYSCTLS.forEach((key, value) -> settings.add(key + "=" + value));
        return List.copyOf(settings);
    }

    /** @return whether a created container's {@code HostConfig} carries every grant of the role */
    public static boolean heldBy(@NonNull Map<?, ?> hostConfig) {
        boolean capability = hostConfig.get("CapAdd") instanceof List<?> added && added.stream()
            .anyMatch(each -> CAPABILITY.equals(ContainerHardening.normalizeCapability(String.valueOf(each))));
        boolean device = hostConfig.get("Devices") instanceof List<?> devices && devices.stream()
            .anyMatch(each -> each instanceof Map<?, ?> entry && TUNNEL.equals(entry.get("PathOnHost")));
        boolean sysctls = hostConfig.get("Sysctls") instanceof Map<?, ?> set && SYSCTLS.entrySet().stream()
            .allMatch(each -> each.getValue().equals(String.valueOf(set.get(each.getKey()))));
        return capability && device && sysctls;
    }

    /** @return the words saying what the app is given as the network's way out, for the network's read */
    public static @NonNull Microcopy words(@NonNull String app) {
        return HohenheimMicrocopy.OWN_NETWORK.of("net_gateway_holds").withArg("app", app)
            .withArg("capability", CAPABILITY).withArg("device", TUNNEL)
            .withArg("settings", String.join(", ", settings()));
    }
}
