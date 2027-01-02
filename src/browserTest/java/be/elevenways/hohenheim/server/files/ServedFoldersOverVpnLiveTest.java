package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.vpn.VpnLanRoute;
import be.elevenways.hohenheim.shared.RemoteFolderKinds;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server's served folders reached over the VPN it routes its local network into, on real kernel code: three
 * throwaway containers on the test server, the server with the REAL helper installed by install-host.sh, on a local
 * network and an outside one, its WireGuard interface named as the NetBird client names its own ({@code wt0}), a device
 * behind that tunnel with a VPN address, and a computer on the outside network that routes to the local network
 * through the server; Samba stood in for by a listener bound to the server's local network address alone, as Samba is
 * bound, so the door alone decides.
 *
 * AIDEV-NOTE: the machines and their two networks are named {@code s4-<random>} and removed at the end. NetBird itself
 * is not here (no enrollment into a VPN from a test): the route being up is the scope file vpn-route up writes, and
 * whether NetBird's own firewall on a routing device passes the packets to the host's own address is NOT proven here.
 * Measured by hand first (2026-12-16): the device's packets arrive on wt0 with its VPN address as source and the local
 * network address as destination; a listener bound there answers them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and three containers; runs only when asked for by class
class ServedFoldersOverVpnLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static LiveIncusHost daystrom;
    private static String prefix;

    @Test
    void theDoorLetsTheVpnsDevicesInOnItsInterfaceAloneOnRealKernelCode() throws Exception {
        daystrom = LiveIncusHost.requirePrimary();
        prefix = "s4-" + UUID.randomUUID().toString().substring(0, 6);
        String srv = prefix + "-srv";
        String dev = prefix + "-dev";
        String out = prefix + "-out";
        daystrom.hostCommand(120, "incus", "network", "create", prefix + "l", "ipv4.address=10.234.0.1/24",
            "ipv4.nat=true", "ipv6.address=none");
        daystrom.hostCommand(120, "incus", "network", "create", prefix + "w", "ipv4.address=10.235.0.1/24",
            "ipv4.nat=true", "ipv6.address=none");
        for (String network : List.of(prefix + "l", prefix + "w")) {
            // The test server's Docker drops forwarded packets of a bridge it does not know: the packages come in.
            daystrom.hostCommand(30, "iptables", "-I", "DOCKER-USER", "-i", network, "-j", "ACCEPT");
            daystrom.hostCommand(30, "iptables", "-I", "DOCKER-USER", "-o", network, "-j", "ACCEPT");
        }
        daystrom.hostCommand(300, "incus", "init", "images:debian/13", srv, "-n", prefix + "l");
        daystrom.hostCommand(30, "incus", "config", "device", "add", srv, "eth1", "nic", "network=" + prefix + "w",
            "name=eth1");
        daystrom.hostCommand(30, "incus", "config", "device", "set", srv, "eth0", "ipv4.address=10.234.0.2");
        for (String machine : List.of(dev, out)) {
            daystrom.hostCommand(300, "incus", "init", "images:debian/13", machine, "-n", prefix + "w");
        }
        daystrom.hostCommand(30, "incus", "config", "device", "set", dev, "eth0", "ipv4.address=10.235.0.10");
        daystrom.hostCommand(30, "incus", "config", "device", "set", out, "eth0", "ipv4.address=10.235.0.20");
        daystrom.hostCommand(120, "incus", "start", srv, dev, out);
        String apt = "for i in $(seq 30); do ip -4 route | grep -q default && break; sleep 1; done; apt-get update -qq"
            + " && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends ";
        daystrom.hostCommand(600, "sh", "-c", HostShell.quote("incus exec " + srv + " -- sh -c " + HostShell.quote(
            "ip addr add 10.235.0.2/24 dev eth1 && ip link set eth1 up && " + apt
                + "sudo nftables wireguard-tools netcat-openbsd iproute2 >/dev/null") + " & a=$!; incus exec " + dev
            + " -- sh -c " + HostShell.quote(apt + "wireguard-tools netcat-openbsd iproute2 >/dev/null")
            + " & b=$!; incus exec " + out + " -- sh -c "
            + HostShell.quote(apt + "netcat-openbsd iproute2 >/dev/null")
            + " & c=$!; wait $a && wait $b && wait $c"));
        daystrom.guestRun(srv, "mkdir -p /srv/hoh-volumes", 30);
        daystrom.installHelper(srv, "--volume-root /srv/hoh-volumes");
        String devKey = daystrom.guestRun(dev, "umask 077; wg genkey | tee /root/k | wg pubkey", 30);
        String srvKey = daystrom.guestRun(srv, "umask 077; wg genkey | tee /root/k | wg pubkey", 30);
        daystrom.guestRun(srv, "ip link add wt0 type wireguard && wg set wt0 private-key /root/k listen-port 51820 peer "
            + devKey + " allowed-ips 100.81.5.5/32 && ip addr add 100.81.0.1/16 dev wt0 && ip link set wt0 up"
            + " && sysctl -qw net.ipv4.ip_forward=1", 30);
        daystrom.guestRun(dev, "ip link add wt0 type wireguard && wg set wt0 private-key /root/k peer " + srvKey
            + " allowed-ips 100.81.0.0/16,10.234.0.0/24 endpoint 10.235.0.2:51820 persistent-keepalive 5 && ip addr"
            + " add 100.81.5.5/16 dev wt0 && ip link set wt0 up && ip route add 10.234.0.0/24 dev wt0", 30);
        // The outside computer routes to the local network through the server, and holds a VPN address of its own
        // on its plain interface: only the interface tells it from the device.
        daystrom.guestRun(out, "ip route add 10.234.0.0/24 via 10.235.0.2 && ip addr add 100.81.9.9/32 dev eth0", 30);
        int port = RemoteFolderKinds.SMB.servedPort();
        daystrom.guestRun(srv, "systemd-run -q --unit s4-sink sh -c 'nc -lk 10.234.0.2 " + port + " > /root/got'"
            + " && for i in $(seq 20); do ss -ltnH | grep -q '10.234.0.2:" + port + "' && break; sleep 0.5; done", 30);
        HostShell shell = daystrom.guestShell(srv);

        // 1. The client's interface and range as the helper reads them: nothing while the route is not up (fail
        //    closed), then wt0 and the block of its own address, as its network.
        assertThat(VpnLanRoute.through(shell)).as("step 1: the route not up, nothing").isNull();
        daystrom.guestRun(srv, "mkdir -p /etc/hohenheim/vpn-route && touch /etc/hohenheim/vpn-route/forward.nft", 30);
        WorkloadNetworkPolicy.Through through = VpnLanRoute.through(shell);
        assertThat(through).as("step 1: read from the client's interface")
            .isEqualTo(new WorkloadNetworkPolicy.Through("wt0", "100.81.0.0/16"));

        // 2. The door of a state over the VPN, applied and read back exactly as the kernel lists it: the device over
        //    the tunnel reaches the address Samba is bound to; the outside computer does not, nor from its own VPN
        //    address on its plain interface.
        ServedState routed = new ServedState(port, List.of("10.234.0.2"), List.of("10.234.0.0/24"), List.of(),
            List.of(), List.of(), through, ServedNfs.NONE);
        WorkloadNetworkPolicy door = new WorkloadNetworkPolicy(daystrom.guestNft(srv), () -> true);
        door.applyServerDoor(routed.doorRules());
        assertThat(door.isEnforcedServerDoor(routed.doorRules())).as("step 2: the door read back").isTrue();
        assertThat(routed.doorRules().getFirst()).as("step 2: by the interface and the range")
            .isEqualTo("iifname \"wt0\" ip saddr 100.81.0.0/16 tcp dport 445 accept");
        assertThat(reaches(dev, "")).as("step 2: the device over the VPN").isTrue();
        assertThat(reaches(out, "")).as("step 2: the outside computer").isFalse();
        assertThat(reaches(out, "-s 100.81.9.9")).as("step 2: a VPN address on another interface").isFalse();

        // 3. The route gone: the door without the VPN; the device's open session carries nothing more, and a new one
        //    is refused.
        daystrom.hostCommand(30, "sh", "-c", HostShell.quote("(incus exec " + dev + " -- sh -c '(echo before; sleep 6;"
            + " echo after) | timeout 20 nc -q 10 10.234.0.2 " + port + "' >/dev/null 2>&1 &)"));
        daystrom.guestRun(srv, "for i in $(seq 20); do grep -q before /root/got && break; sleep 0.5; done", 30);
        ServedState local = routed.forSamba();
        door.applyServerDoor(local.doorRules());
        assertThat(door.isEnforcedServerDoor(local.doorRules())).as("step 3: the door read back").isTrue();
        daystrom.guestRun(srv, "sleep 9", 30);
        assertThat(daystrom.guestRun(srv, "cat /root/got", 30)).as("step 3: the open session carries nothing more")
            .isEqualTo("before");
        assertThat(reaches(dev, "")).as("step 3: a new one refused").isFalse();
        door.removeServerDoor();
    }

    /** @return whether a machine opens a connection to the served address and port within a few seconds */
    private static boolean reaches(@NonNull String machine, @NonNull String from) {
        return daystrom.guestShell(machine).run("nc -z -w 3 " + from + " 10.234.0.2 "
            + RemoteFolderKinds.SMB.servedPort(), 30).exitCode() == 0;
    }

    @AfterAll
    static void tearDown() {
        if (prefix == null) {
            return;
        }
        for (String machine : List.of("srv", "dev", "out")) {
            quietly("incus", "delete", "--force", prefix + "-" + machine);
        }
        for (String network : List.of(prefix + "l", prefix + "w")) {
            quietly("iptables", "-D", "DOCKER-USER", "-i", network, "-j", "ACCEPT");
            quietly("iptables", "-D", "DOCKER-USER", "-o", network, "-j", "ACCEPT");
            quietly("incus", "network", "delete", network);
        }
    }

    private static void quietly(@NonNull String... command) {
        try {
            daystrom.hostCommand(120, command);
        } catch (IOException ignored) {
            System.out.println("S4 cleanup: " + String.join(" ", command) + " - " + ignored.getMessage());
        }
    }
}
