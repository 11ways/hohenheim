package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ApplicationUpstreams;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.VpnRoutes;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.application.ReleaseSettling;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.task.TaskBatch;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.Section;
import org.xbill.DNS.SimpleResolver;
import org.xbill.DNS.Type;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A network of one's own on the REAL Incus and Docker daemons of one machine: a container, a virtual machine and a
 * Docker app on it reach each other by name and by address, none of them sends as another address, way out None lets
 * nothing leave, way out through an app leaves through it and fails closed when it stops, an app outside the network
 * reaches none of them, an app taken off it reaches none of them at once, and taking it down leaves nothing on the
 * machine. A Docker app from a maintained WireGuard client image is a way out too: given what the way out is given by
 * being it, it tunnels the network out to a WireGuard server of the test's own and fails closed while it stops; the
 * network's internet names leave through it too, answered by resolvers only the far side holds and by no other card,
 * and its card on the network keeps one name over restarts. A
 * member that leaves only through such a way out is reached by the server at its address and app port, the way out
 * running or stopped, and an app joining beside its own way out reaches it by name.
 * AIDEV-NOTE: the names are answered by this controller's inside listener, started on the address the machine reaches
 * it on (DESIGN-own-networks section 3); everything made carries the f4- prefix (the way out app's test g1-, the
 * reached member's g2-, the application handed over's anw-), and
 * teardown removes it all. The
 * gateway is a plain container that keeps its own way out and forwards: Hohenheim routes to it, the app routes on.
 * AIDEV-NOTE: the tunnel's provider is one throwaway virtual machine named g1-wg-*, its endpoint a TEST-NET-3 address
 * the machine routes to it (a workload's network refuses private destinations, never a documentation range) and its
 * far side a TEST-NET-2 address nothing but the tunnel reaches; the machine's route and a counting nft table
 * (g1_probe, and g3_probe counting the network's DNS) go with it at the end, also when the test fails.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus and Docker host and a virtual machine; runs only when asked for by class
class OwnNetworkLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String INCUS = "live-f4-incus";
    private static final String DOCKER = "live-f4-docker";
    private static final String NETWORK = "f4-lab";
    private static final int INSIDE_PORT = 15354;
    private static final Duration STEP = Duration.ofSeconds(2);

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static String enrolledFingerprint;
    private static DnsServer inside;
    private static final List<Integer> made = new ArrayList<>();
    private static String machine;
    private static String savedBind;
    private static Integer savedPort;
    private static Boolean savedNftables;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();
        datasource = APP.database();
        Db.run(datasource, () -> {
            enrolledFingerprint = remote.enrollThroughProduct(INCUS, "hohenheim-live-f4");
            remote.enrol(DOCKER);
            remote.enrollSshLaneThroughProduct(DOCKER);
            Row docker = Models.get(HostModel.class).findByName(DOCKER);
            docker.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
            docker.set(HostModel.MODE, HostModel.MODE_SSH);
            docker.set(HostModel.INCUS_URL, null);
            Models.get(HostModel.class).save(docker);
            remote.admitThroughProduct(DOCKER);
            machine = machineHost();
        });
        // The machine asks this controller for the network's names, on the address it reaches it on.
        String bind;
        try (DatagramSocket probe = new DatagramSocket()) {
            probe.connect(new InetSocketAddress(machine, 53));
            bind = probe.getLocalAddress().getHostAddress();
        }
        savedBind = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_BIND);
        savedPort = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.INSIDE_DNS_PORT);
        savedNftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_BIND, bind);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, INSIDE_PORT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        inside = DnsServer.startInsideIfConfigured();
    }

    @AfterAll
    static void tearDown() {
        if (datasource != null) {
            Db.run(datasource, () -> {
                for (Integer app : made) {
                    try {
                        new InstanceService().destroy(app);
                    } catch (RuntimeException gone) {
                        System.out.println("=== cleanup: app " + app + " -> " + gone.getMessage());
                    }
                }
                for (Row network : Models.get(NetworkModel.class).find().all()) {
                    for (Row member : Models.get(NetworkMemberModel.class).findOf(network.get(NetworkModel.ID))) {
                        OwnNetworks.deleteForInstance(member.get(NetworkMemberModel.INSTANCE_ID));
                    }
                    Models.get(NetworkModel.class).delete(network);
                }
            });
        }
        if (inside != null) {
            inside.stop();
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_BIND, savedBind);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT, savedPort);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, savedNftables);
        if (remote != null) {
            System.out.println("=== cleanup: shared objects -> " + remote.releaseControllerSharedObjects());
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
            if (enrolledFingerprint != null) {
                try {
                    remote.removeTrustEntry(enrolledFingerprint);
                } catch (IOException ignored) {
                    // nothing enrolled, nothing to remove
                }
            }
        }
    }

    @Test
    void appsOnANetworkReachEachOtherAndLeaveOnlyItsWayOut() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            int incus = Models.get(HostModel.class).findByName(INCUS).get(HostModel.ID);
            int docker = Models.get(HostModel.class).findByName(DOCKER).get(HostModel.ID);
            int network = network(incus);
            int ct = app("f4-ct", SystemContainerKind.ID.toString(), incus, Map.of("image", "alpine/3.22"));
            int vm = app("f4-vm", VmKind.ID.toString(), incus, Map.of("image", "alpine/3.22/cloud",
                "memory_limit_mb", 512));
            int dk = app("f4-dk", DockerContainerKind.ID.toString(), docker, Map.of("image", "alpine", "tag", "3.22",
                "command", "sleep infinity"));
            int out = app("f4-out", SystemContainerKind.ID.toString(), incus, Map.of("image", "alpine/3.22"));
            for (int member : List.of(ct, vm, dk)) join(network, member, true);
            for (int each : List.of(ct, vm, dk, out)) service.deploy(each);
            OwnNetworkState state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
            String ctAddress = addressOf(state, ct);
            String vmAddress = addressOf(state, vm);
            String dkAddress = addressOf(state, dk);
            String ctHandle = handle(ct);
            String vmHandle = handle(vm);
            String dkHandle = handle(dk);
            Poll.until("the VM agent", Duration.ofMinutes(5), STEP, () -> quietly(vmHandle, "echo up").contains("up"));

            // 1. The three reach each other by address, and by name through the network's own address.
            Poll.until("the container reaches the VM", Duration.ofMinutes(2), STEP,
                () -> reaches(incusExec(ctHandle), vmAddress));
            assertThat(reaches(incusExec(ctHandle), dkAddress)).as("step 1: container to Docker app").isTrue();
            assertThat(reaches(incusExec(vmHandle), ctAddress)).as("step 1: VM to container").isTrue();
            assertThat(reaches(dockerNet(dkHandle), vmAddress)).as("step 1: Docker app to VM").isTrue();
            Poll.until("the container resolves the VM's name", Duration.ofMinutes(1), STEP,
                () -> resolved(incusExec(ctHandle), name(state, vm, "f4-vm")).contains(vmAddress));
            assertThat(resolved(dockerExec(dkHandle), name(state, ct, "f4-ct"))).as("step 1: the Docker app's name")
                .contains(ctAddress);
            assertThat(resolved(incusExec(vmHandle), name(state, dk, "f4-dk"))).as("step 1: the VM's name")
                .contains(dkAddress);

            // 1b. A member sends as its own address alone: an Incus guest's card filters what it sends by its row's
            //     address and MAC, so an address it gives itself reaches nothing; a Docker member holds neither
            //     NET_ADMIN nor NET_RAW (only the hardening profile's file and identity ones), so it cannot even give
            //     itself another address.
            assertThat(host("incus config show " + HostShell.quote(ctHandle) + " --expanded"))
                .as("step 1b: the container's card filters its addresses")
                .contains("security.ipv4_filtering: \"true\"").contains("security.mac_filtering: \"true\"");
            String spoof = NetworkSubnets.addressAt(state.block(), 100);
            String spoofed = quietly(ctHandle, "dev=$(ip -o -4 addr show | awk -v a=" + ctAddress + "/"
                + " 'index($4,a)==1 {print $2}') && ip addr add " + spoof + "/" + state.block().prefixLength()
                + " dev \"$dev\" && (ping -c1 -W2 -I " + spoof + " " + vmAddress
                + " >/dev/null 2>&1 && echo REACH || echo NOPE); ip addr del " + spoof + "/"
                + state.block().prefixLength() + " dev \"$dev\" 2>/dev/null; true");
            assertThat(spoofed.trim()).as("step 1b: sent as another address, nothing arrives").endsWith("NOPE");
            assertThat(reaches(incusExec(ctHandle), vmAddress)).as("step 1b: as its own, it still does").isTrue();
            String capEff = host("docker exec " + HostShell.quote(dkHandle) + " grep CapEff /proc/1/status");
            long held = Long.parseUnsignedLong(capEff.substring(capEff.indexOf(':') + 1).trim(), 16);
            assertThat(held & ((1L << 12) | (1L << 13))).as("step 1b: the Docker member holds no NET_ADMIN nor"
                + " NET_RAW (" + capEff.trim() + ")").isZero();
            assertThat(host("docker exec " + HostShell.quote(dkHandle) + " ip addr add " + spoof + "/"
                + state.block().prefixLength() + " dev eth0 2>&1; true"))
                .as("step 1b: so it cannot give itself another address").contains("not permitted");

            // 2. Way out None fails closed for every engine, while an app outside the network leaves (so "nothing
            //    leaves" is the network's doing); that outsider reaches none of them.
            Exec outside = incusExec(handle(out));
            Poll.until("the outsider leaves", Duration.ofMinutes(1), STEP, () -> reaches(outside, "1.1.1.1"));
            for (Exec from : List.of(incusExec(ctHandle), incusExec(vmHandle), dockerNet(dkHandle))) {
                assertThat(reaches(from, "1.1.1.1")).as("step 2: nothing leaves").isFalse();
            }
            for (String address : List.of(ctAddress, vmAddress, dkAddress)) {
                assertThat(reaches(outside, address)).as("step 2: the outsider reaches no member").isFalse();
            }

            // 3. Way out through an app: a gateway that keeps its own way out forwards; stopped, nothing leaves. It is
            //    an Alpine container (OpenRC, ifupdown-ng): its deploy sets its card up inside, through a folder line
            //    ifupdown-ng reads, so it comes up at its address with no hand set-up.
            int gw = app("f4-gw", SystemContainerKind.ID.toString(), incus, Map.of("image", "alpine/3.22"));
            join(network, gw, false);
            service.deploy(gw);
            String gwHandle = handle(gw);
            OwnNetworkState joined = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
            NetworkCard gwCard = joined.cardOf(Objects.requireNonNull(joined.memberOf(gw)));
            String gwHeld = gwCard.address() + "/" + gwCard.prefixLength();
            Poll.until("the gateway's card is up at its address", Duration.ofMinutes(1), STEP,
                () -> quietly(gwHandle, "ip -o -4 addr show " + gwCard.guestName()).contains(gwHeld));
            // The network's own address answers names alone (its input takes no ping), so a card is proven working by
            // the member it reaches and the name that address answers over it.
            String vmName = name(state, vm, "f4-vm");
            assertThat(cardWorks(incusExec(gwHandle), gwCard, vmName, vmAddress))
                .as("step 3: THE ASSERTION, over its card it reaches the VM and the network's address").isTrue();
            assertThat(quietly(gwHandle, "grep -cx 'source-directory /etc/network/interfaces.d'"
                + " /etc/network/interfaces; grep -c 'hohenheim-\\*' /etc/network/interfaces; true").trim())
                .as("step 3: ifupdown-ng reads the card files through one folder line, never a glob")
                .isEqualTo("1\n0");
            // Its own way out comes up after its start (its lease), before anything is fetched through it.
            Poll.until("the gateway leaves on its own", Duration.ofMinutes(1), STEP,
                () -> reaches(incusExec(gwHandle), "1.1.1.1"));
            shell(gwHandle, "apk add -q --no-cache iptables && sysctl -w net.ipv4.ip_forward=1 >/dev/null"
                + " && iptables -t nat -A POSTROUTING -o eth0 -j MASQUERADE");
            Row row = Models.get(NetworkModel.class).findById(network);
            row.set(NetworkModel.WAY_OUT, NetworkWayOut.APP.token());
            row.set(NetworkModel.GATEWAY_INSTANCE_ID, gw);
            Models.get(NetworkModel.class).save(row);
            Poll.until("the container leaves through the gateway", Duration.ofMinutes(1), STEP,
                () -> reaches(incusExec(ctHandle), "1.1.1.1"));
            assertThat(reaches(dockerNet(dkHandle), "1.1.1.1")).as("step 3: the Docker app too").isTrue();

            // 3a. Restarted, the gateway brings its card up again from its own files, and its eth0 still leaves.
            service.restart(gw, DeployTrigger.MANUAL);
            Poll.until("the restarted gateway's card is up at its address", Duration.ofMinutes(1), STEP,
                () -> quietly(gwHandle, "ip -o -4 addr show " + gwCard.guestName()).contains(gwHeld));
            Poll.until("the restarted gateway leaves on its own", Duration.ofMinutes(1), STEP,
                () -> reaches(incusExec(gwHandle), "1.1.1.1"));
            assertThat(cardWorks(incusExec(gwHandle), gwCard, vmName, vmAddress))
                .as("step 3a: restarted, its card reaches the VM and the network's address").isTrue();
            service.stop(gw);
            assertThat(reaches(incusExec(ctHandle), "1.1.1.1")).as("step 3: the gateway stopped").isFalse();
            assertThat(reaches(dockerNet(dkHandle), "1.1.1.1")).as("step 3: for every engine").isFalse();

            // 3b. Taken off the network, an app reaches none of it at once, without a restart: the container's card
            //     and the Docker app's endpoint are removed live.
            for (int leaving : List.of(ct, dk)) {
                Models.get(NetworkMemberModel.class).delete(Objects.requireNonNull(
                    Models.get(NetworkMemberModel.class).findPair(network, leaving)));
            }
            assertThat(reaches(incusExec(ctHandle), vmAddress)).as("step 3b: the container reaches no member")
                .isFalse();
            assertThat(reaches(dockerNet(dkHandle), vmAddress)).as("step 3b: nor the Docker app").isFalse();
            assertThat(host("incus config show " + HostShell.quote(ctHandle) + " --expanded"))
                .as("step 3b: the card is gone from the container").doesNotContain(state.bridge());

            // 3c. A RUNNING Alpine guest joining has its card set up at once: its files are proven to parse with the
            //     card in them (ifquery) before it is brought up, and its own eth0 still leaves.
            join(network, out, false);
            OwnNetworkState later = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
            NetworkCard outCard = later.cardOf(Objects.requireNonNull(later.memberOf(out)));
            assertThat(quietly(handle(out), "ip -o -4 addr show " + outCard.guestName()))
                .as("step 3c: THE ASSERTION, its card is up at its address")
                .contains(outCard.address() + "/" + outCard.prefixLength());
            assertThat(cardWorks(outside, outCard, vmName, vmAddress))
                .as("step 3c: over its card it reaches the VM and the network's address").isTrue();
            assertThat(reaches(outside, "1.1.1.1")).as("step 3c: its own eth0 still leaves").isTrue();
            assertThat(quietly(handle(out), "grep -cx 'source-directory /etc/network/interfaces.d'"
                + " /etc/network/interfaces").trim()).as("step 3c: one folder line").isEqualTo("1");

            // 4. Taken down: the apps go, the network after them, and nothing of it stays on the machine.
            for (int each : List.of(ct, vm, dk, out, gw)) service.destroy(each);
            made.clear();
            Models.get(NetworkModel.class).delete(Models.get(NetworkModel.class).findById(network));
            String left = host("incus network list -f csv -c n | grep -c '^" + state.bridge() + "$';"
                + " nft list tables | grep -c 'hohenheim_.*" + state.bridge() + "';"
                + " docker network ls --format '{{.Name}}' | grep -c '^" + state.dockerNetwork() + "$';"
                + " ip rule | grep -c 'lookup " + state.routeTable() + "'; true");
            assertThat(left.replaceAll("\\s+", " ").trim()).as("step 4: nothing of it stays").isEqualTo("0 0 0 0");
        });
    }

    /** The provider's endpoint: TEST-NET-3, which the machine routes to the provider alone. */
    private static final String ENDPOINT = "203.0.113.71";

    /** The far side, TEST-NET-2: the provider's alone, reached through the tunnel and nothing else. */
    private static final String FAR_SIDE = "198.51.100.1";

    /** The client's address in the tunnel, which the far side sees a member's connection come from. */
    private static final String TUNNEL_CLIENT = "10.66.0.2";

    /** A maintained WireGuard client image, pinned; its client reads {@code /config/wg_confs/wg0.conf}. */
    private static final String WIREGUARD_CLIENT = "lscr.io/linuxserver/wireguard";
    private static final String WIREGUARD_CLIENT_TAG =
        "latest@sha256:cec2e8d6ea0502079f8f175e5bfe07f4d89511cd036a3536fe2a5e3d117df4cb";

    @Test
    void aDockerAppIsTheWayOutThroughItsTunnelAndClosedWhileItStops() {
        String provider = "g1-wg-" + Long.toString(Math.floorMod(System.nanoTime(), 1_679_616L), 36);
        try {
            String client = provider(provider);
            Db.run(datasource, () -> {
                InstanceService service = new InstanceService();
                int incus = Models.get(HostModel.class).findByName(INCUS).get(HostModel.ID);
                int docker = Models.get(HostModel.class).findByName(DOCKER).get(HostModel.ID);
                int network = network(incus, "g1-vpn");
                int gw = app("g1-gw", DockerContainerKind.ID.toString(), docker, Map.of("image", WIREGUARD_CLIENT,
                    "tag", WIREGUARD_CLIENT_TAG));
                int member = app("g1-member", DockerContainerKind.ID.toString(), docker, Map.of("image", "alpine",
                    "tag", "3.22", "command", "sleep infinity"));
                // Its tunnel configuration is a config file of the app, staged into every container made of it
                // before it starts: the image removes its default route when it starts without one.
                Row configuration = Models.get(InstanceFileModel.class).createEmptyRow();
                configuration.set(InstanceFileModel.INSTANCE_ID, gw);
                configuration.set(InstanceFileModel.CONTAINER_PATH, "/config/wg_confs/wg0.conf");
                configuration.set(InstanceFileModel.CONTENT, client);
                configuration.set(InstanceFileModel.MODE, "0600");
                Models.get(InstanceFileModel.class).save(configuration);
                join(network, gw, false);
                join(network, member, true);
                Row row = Models.get(NetworkModel.class).findById(network);
                row.set(NetworkModel.WAY_OUT, NetworkWayOut.APP.token());
                row.set(NetworkModel.GATEWAY_INSTANCE_ID, gw);
                Models.get(NetworkModel.class).save(row);
                for (int each : List.of(gw, member)) service.deploy(each);
                String gwHandle = handle(gw);
                String memberHandle = handle(member);
                OwnNetworkState state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));

                // 1. The way out holds exactly what the role gives, from the network's fact alone: NET_ADMIN beside
                //    the baseline and no NET_RAW, the tunnel device and the two settings; the member holds none.
                String granted = host("docker inspect -f '{{json .HostConfig.CapAdd}} {{json .HostConfig.Devices}}"
                    + " {{json .HostConfig.Sysctls}}' " + HostShell.quote(gwHandle));
                System.out.println("=== g1 gateway HostConfig: " + granted.trim());
                assertThat(granted).as("step 1: the gateway's create").contains("NET_ADMIN")
                    .contains("\"PathOnHost\":\"/dev/net/tun\"").contains("\"net.ipv4.conf.all.src_valid_mark\":\"1\"")
                    .contains("\"net.ipv4.ip_forward\":\"1\"");
                long gwCaps = effective(gwHandle);
                long memberCaps = effective(memberHandle);
                System.out.println("=== g1 CapEff gateway " + Long.toHexString(gwCaps) + ", member "
                    + Long.toHexString(memberCaps));
                assertThat(List.of(gwCaps & (1L << 12), gwCaps & (1L << 13), memberCaps & (1L << 12)))
                    .as("step 1: THE ASSERTION, NET_ADMIN in the gateway alone, NET_RAW in neither")
                    .isEqualTo(List.of(1L << 12, 0L, 0L));
                assertThat(dockerExec(gwHandle).run("ls /dev/net/tun; cat /proc/sys/net/ipv4/ip_forward"
                    + " /proc/sys/net/ipv4/conf/all/src_valid_mark").trim())
                    .as("step 1: its tunnel device and its settings").isEqualTo("/dev/net/tun\n1\n1");
                assertThat(dockerExec(memberHandle).run("ls /dev/net/tun 2>&1; true"))
                    .as("step 1: THE ASSERTION, no tunnel device in the member").contains("No such file");
                // A bridge is an interface busybox can make with no module to load first (an ipip tunnel answers "No
                // such device" before any permission is asked, measured on Daystrom).
                assertThat(dockerExec(memberHandle).run("brctl addbr g1b 2>&1; true"))
                    .as("step 1: THE ASSERTION, the member cannot make an interface").contains("not permitted");

                // 2. The tunnel comes up from its configuration; a member reaches the far side through it, which
                //    sees the tunnel's client address, never the member's nor the machine's; the machine itself
                //    reaches no far side.
                try {
                    Poll.until("the member reaches the far side through the tunnel", Duration.ofMinutes(2), STEP,
                        () -> farSide(memberHandle).contains("seen"));
                } catch (AssertionError unreached) {
                    System.out.println("=== g1 not reached; what the machine, the gateway and the provider hold:\n"
                        + quietlyOn("docker inspect -f '{{.Created}} {{.State.StartedAt}} {{.RestartCount}}' "
                            + HostShell.quote(gwHandle) + "; docker logs --tail 25 " + HostShell.quote(gwHandle)
                            + " 2>&1; docker exec " + HostShell.quote(gwHandle) + " sh -c 'ls -l /config/wg_confs;"
                            + " wg show; ip -4 addr; ip -4 route; ip rule; iptables -t nat -S'; docker exec "
                            + HostShell.quote(memberHandle) + " ip -4 route; ip route get " + ENDPOINT + "; ip rule"
                            + " | grep " + state.routeTable() + "; ip route show table " + state.routeTable()
                            + " 2>&1; true")
                        + "\n=== provider: " + quietly(provider, "wg show; ip -4 addr"));
                    throw unreached;
                }
                String seen = farSide(memberHandle).trim();
                System.out.println("=== g1 far side, gateway running: " + seen + " (member "
                    + addressOf(state, member) + ")");
                assertThat(seen).as("step 2: THE ASSERTION, through the tunnel").isEqualTo("seen " + TUNNEL_CLIENT);
                assertThat(host("timeout 4 bash -c 'echo > /dev/tcp/" + FAR_SIDE + "/80' 2>/dev/null && echo REACH"
                    + " || echo NOPE").trim()).as("step 2: the machine itself reaches no far side").endsWith("NOPE");

                // 3. The gateway stopped: the member reaches nothing, and the machine's own counters show its
                //    packets arrived on the network's bridge and none left by any other card.
                host("nft add table inet g1_probe && nft add chain inet g1_probe passing '{ type filter hook forward"
                    + " priority -300; policy accept; }' && nft add rule inet g1_probe passing iifname "
                    + HostShell.quote(state.bridge()) + " ip daddr " + FAR_SIDE + " counter && nft add rule inet"
                    + " g1_probe passing iifname " + HostShell.quote(state.bridge()) + " oifname != "
                    + HostShell.quote(state.bridge()) + " ip daddr " + FAR_SIDE + " counter");
                service.stop(gw);
                String closed = farSide(memberHandle);
                String counters = host("nft list chain inet g1_probe passing");
                System.out.println("=== g1 far side, gateway stopped: [" + closed.trim() + "]\n=== g1 counters:\n"
                    + counters);
                List<Long> counted = new ArrayList<>();
                Matcher packets = Pattern.compile("counter packets (\\d+)").matcher(counters);
                while (packets.find()) counted.add(Long.parseLong(packets.group(1)));
                assertThat(closed).as("step 3: THE ASSERTION, closed: nothing reaches the far side")
                    .doesNotContain("seen");
                assertThat(counted).as("step 3: sent on the bridge, and nothing left by another card").hasSize(2)
                    .satisfies(each -> assertThat(each.get(0)).isPositive())
                    .satisfies(each -> assertThat(each.get(1)).isZero());

                // 4. Started again, the tunnel comes back without touching the member.
                service.start(gw, DeployTrigger.MANUAL);
                Poll.until("the member reaches the far side again", Duration.ofMinutes(2), STEP,
                    () -> farSide(memberHandle).contains("seen " + TUNNEL_CLIENT));

                // 5. (G3) An internet name: the gateway answers no names, yet the member's lookup is answered by the
                //    network's default resolvers (1.1.1.1 and 9.9.9.9, which only the provider holds beyond the
                //    tunnel), so it went through the way out; the machine's counters show the forwarder's questions
                //    leaving on the bridge and none of the network's DNS leaving by any other card (Daystrom has no
                //    tcpdump: the counters are the capture).
                String own = state.gateway();
                host("nft add table inet g3_probe && nft add chain inet g3_probe sent '{ type filter hook postrouting"
                    + " priority 300; policy accept; }' && nft add rule inet g3_probe sent oifname "
                    + HostShell.quote(state.bridge()) + " ip saddr " + own + " ip daddr { 1.1.1.1, 9.9.9.9 } udp dport"
                    + " 53 counter && nft add rule inet g3_probe sent oifname != " + HostShell.quote(state.bridge())
                    + " ip saddr " + state.subnet() + " meta l4proto { tcp, udp } th dport 53 counter");
                try {
                    Poll.until("the member resolves an internet name", Duration.ofMinutes(1), STEP,
                        () -> resolved(dockerExec(memberHandle), "g3-a." + PROBED_ZONE).contains(PROBED_ANSWER));
                } catch (AssertionError unresolved) {
                    System.out.println("=== g3 not resolved; what the machine holds:\n" + quietlyOn("incus network"
                        + " get " + HostShell.quote(state.bridge()) + " raw.dnsmasq; ip rule | grep "
                        + state.routeTable() + "; ip route show table " + state.routeTable() + "; nft list table inet"
                        + " g3_probe; true") + "\n=== provider: " + quietly(provider, "ip -4 addr; pgrep -a dnsmasq"));
                    throw unresolved;
                }
                List<Long> asked = counted(host("nft list chain inet g3_probe sent"));
                System.out.println("=== g3 an internet name through the gateway: "
                    + resolved(dockerExec(memberHandle), "g3-a." + PROBED_ZONE).trim() + "\n=== g3 counters " + asked);
                assertThat(asked).as("step 5: THE ASSERTION, asked on the bridge from its own address, and no DNS of"
                    + " the network left by another card").hasSize(2)
                    .satisfies(each -> assertThat(each.get(0)).isPositive())
                    .satisfies(each -> assertThat(each.get(1)).isZero());

                // 6. Three restarts of the gateway: the network's card has the same name inside it each time, at its
                //    address, and its own connection stays eth0.
                OwnNetworkState.Member gwMember = Objects.requireNonNull(state.memberOf(gw));
                String cardName = Objects.requireNonNull(state.cardOf(gwMember).nameInside());
                for (int restart = 1; restart <= 3; restart++) {
                    service.restart(gw, DeployTrigger.MANUAL);
                    String cards = dockerExec(gwHandle).run("ip -o -4 addr show | awk '{print $2, $4}'");
                    System.out.println("=== g3 gateway cards after restart " + restart + ": "
                        + cards.replace('\n', ' '));
                    assertThat(cards).as("step 6: THE ASSERTION, restart " + restart + ": the network's card by its"
                        + " name").contains(cardName + " " + gwMember.address() + "/").contains("eth0 ")
                        .doesNotContain("eth0 " + gwMember.address() + "/");
                }
                Poll.until("the member resolves again after the restarts", Duration.ofMinutes(2), STEP,
                    () -> resolved(dockerExec(memberHandle), "g3-b." + PROBED_ZONE).contains(PROBED_ANSWER));

                // 7. The gateway stopped: no internet name is answered (closed), the network's own names still are by
                //    its own address (asked there directly: Docker's resolver answers its members' aliases itself),
                //    and still nothing of the network's DNS left by another card.
                service.stop(gw);
                String closedName = resolved(dockerExec(memberHandle), "g3-c." + PROBED_ZONE);
                String gwName = name(state, gw, "g1-gw");
                String ownName = dockerExec(memberHandle).run("nslookup " + gwName + " " + own + " 2>/dev/null; true");
                List<Long> after = counted(host("nft list chain inet g3_probe sent"));
                System.out.println("=== g3 gateway stopped, an internet name: [" + closedName.trim() + "]\n=== g3 "
                    + gwName + " at " + own + ": [" + ownName.trim() + "]\n=== g3 counters " + after);
                assertThat(closedName).as("step 7: THE ASSERTION, closed: no internet name answered")
                    .doesNotContain(PROBED_ANSWER);
                assertThat(ownName).as("step 7: THE ASSERTION, the network's own names still answered")
                    .contains(gwMember.address());
                assertThat(after.get(1)).as("step 7: nothing left by another card").isZero();

                for (int each : List.of(gw, member)) service.destroy(each);
                made.clear();
                Models.get(NetworkModel.class).delete(Models.get(NetworkModel.class).findById(network));
            });
        } finally {
            host("nft delete table inet g1_probe 2>/dev/null; nft delete table inet g3_probe 2>/dev/null; ip route del "
                + ENDPOINT + "/32 2>/dev/null; incus delete -f " + HostShell.quote(provider) + " 2>/dev/null; true");
        }
    }

    /** @return the packet counts of an nft chain's listing, in its order */
    private static List<Long> counted(String chain) {
        List<Long> counts = new ArrayList<>();
        Matcher packets = Pattern.compile("counter packets (\\d+)").matcher(chain);
        while (packets.find()) counts.add(Long.parseLong(packets.group(1)));
        return counts;
    }

    /** The zone the provider's resolvers answer for every name under, standing for the internet's names. */
    private static final String PROBED_ZONE = "example.com";

    /** What the provider's resolvers answer for every name under {@link #PROBED_ZONE}: a TEST-NET-1 address. */
    private static final String PROBED_ANSWER = "192.0.2.53";

    /** A small maintained web answerer, pinned: it says the address a request came from. */
    private static final String WHOAMI = "traefik/whoami";
    private static final String WHOAMI_TAG =
        "v1.11.0@sha256:200689790a0a0ea48ca45992e0450bc26ccab5307375b41c84dfc4f2475937ab";

    /**
     * Deluge's shape: a member that leaves only through a gateway app is reached at its address on the network and its
     * app port, from the machine's own network namespace where the server's proxy dials, with the gateway running and
     * stopped, and its answers never leave by another card; an app of the machine's ordinary network that joins
     * beside its own way out reaches it by its name there and the outside by its own route.
     *
     * AIDEV-NOTE: the controller of this test is not the machine, so its own proxy cannot dial the network: the dial
     * the proxy makes (to the address ApplicationUpstreams resolves) is made by the machine's shell, in the namespace
     * a server's proxy runs in. Walked by hand on Daystrom 2026-12-16 first (a g2walk bridge with the same chains).
     */
    @Test
    void aMemberLeavingThroughAGatewayIsReachedByTheServerAndAJoinerReachesItByName() {
        try {
            Db.run(datasource, () -> {
                InstanceService service = new InstanceService();
                int incus = Models.get(HostModel.class).findByName(INCUS).get(HostModel.ID);
                int docker = Models.get(HostModel.class).findByName(DOCKER).get(HostModel.ID);
                int network = network(incus, "g2-vpn");
                int gw = app("g2-gw", DockerContainerKind.ID.toString(), docker, Map.of("image", "alpine", "tag",
                    "3.22", "command", "sleep infinity"));
                int member = app("g2-member", DockerContainerKind.ID.toString(), docker, Map.of("image", WHOAMI,
                    "tag", WHOAMI_TAG, "container_port", 80));
                int joiner = app("g2-joiner", DockerContainerKind.ID.toString(), docker, Map.of("image", "alpine",
                    "tag", "3.22", "command", "sleep infinity", "container_port", 8080));
                join(network, gw, false);
                join(network, member, true);
                join(network, joiner, false);
                Row row = Models.get(NetworkModel.class).findById(network);
                row.set(NetworkModel.WAY_OUT, NetworkWayOut.APP.token());
                row.set(NetworkModel.GATEWAY_INSTANCE_ID, gw);
                Models.get(NetworkModel.class).save(row);
                for (int each : List.of(gw, member, joiner)) service.deploy(each);
                OwnNetworkState state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
                String gwHandle = handle(gw);
                String memberHandle = handle(member);
                String joinerHandle = handle(joiner);
                String memberAddress = addressOf(state, member);
                String memberName = name(state, member, "g2-member");
                // The gateway passes the members' packets on with its own address, as a VPN client's tunnel would:
                // how it is set up inside is the test's business, the role's grants are the product's.
                host("docker exec " + HostShell.quote(gwHandle) + " sh -c 'apk add -q --no-cache iptables"
                    + " >/dev/null 2>&1 && iptables -t nat -A POSTROUTING -o eth0 -j MASQUERADE'");

                // 1. The proxy's upstream is the member's address on the network and its app port; nothing of it is
                //    published; from the machine's own namespace a request there is answered by the member, which
                //    sees it come from the network's own address.
                URI upstream = ApplicationUpstreams.resolve(member).upstream();
                assertThat(upstream).as("step 1: the proxy's upstream")
                    .isEqualTo(URI.create("http://" + memberAddress + ":80/"));
                assertThat(host("docker port " + HostShell.quote(memberHandle) + "; true").trim())
                    .as("step 1: nothing of the member is published").isEmpty();
                String answered = host("curl -s -m 5 " + upstream + "; true");
                System.out.println("=== g2 the member, asked from the machine:\n" + answered);
                assertThat(answered).as("step 1: THE ASSERTION, the member answers the machine's request")
                    .contains("IP: " + memberAddress).contains("RemoteAddr: " + state.gateway() + ":");
                // Its first request after the gateway's set-up was once not answered within five seconds (run 10 on
                // 2026-12-16, the next run answered at once), so leaving is awaited as the f4 gateway's is.
                try {
                    Poll.until("the member leaves through the gateway", Duration.ofMinutes(1), STEP,
                        () -> "301".equals(outside(memberHandle)));
                } catch (AssertionError unreached) {
                    System.out.println("=== g2 the member does not leave; what the gateway and the machine hold:\n"
                        + quietlyOn("docker exec " + HostShell.quote(gwHandle) + " sh -c 'ip -4 addr; ip -4 route;"
                            + " cat /proc/sys/net/ipv4/ip_forward; iptables -t nat -S -v'; ip rule; ip route show table "
                            + state.routeTable() + "; ip route get 1.1.1.1 from " + memberAddress + " iif "
                            + state.bridge() + "; true"));
                    throw unreached;
                }

                // 2. The gateway stopped: the member still answers the machine, reaches nothing outside, and the
                //    machine's counters show its packets arrived on the bridge and none left by any other card.
                host("nft add table inet g2_probe && nft add chain inet g2_probe passing '{ type filter hook forward"
                    + " priority -300; policy accept; }' && nft add rule inet g2_probe passing iifname "
                    + HostShell.quote(state.bridge()) + " ip saddr " + memberAddress + " counter && nft add rule inet"
                    + " g2_probe passing iifname " + HostShell.quote(state.bridge()) + " oifname != "
                    + HostShell.quote(state.bridge()) + " ip saddr " + memberAddress + " counter");
                service.stop(gw);
                String stillAnswered = host("curl -s -m 5 " + upstream + "; true");
                String closed = outside(memberHandle);
                String counters = host("nft list chain inet g2_probe passing");
                System.out.println("=== g2 gateway stopped, the member asked from the machine:\n" + stillAnswered
                    + "\n=== g2 the member to the outside: [" + closed + "]\n=== g2 counters:\n" + counters);
                assertThat(stillAnswered).as("step 2: THE ASSERTION, it is reached with the gateway stopped")
                    .contains("IP: " + memberAddress).contains("RemoteAddr: " + state.gateway() + ":");
                assertThat(closed).as("step 2: THE ASSERTION, and it does not leave").isNotEqualTo("301");
                List<Long> counted = new ArrayList<>();
                Matcher packets = Pattern.compile("counter packets (\\d+)").matcher(counters);
                while (packets.find()) counted.add(Long.parseLong(packets.group(1)));
                assertThat(counted).as("step 2: sent on the bridge, and nothing left by another card").hasSize(2)
                    .satisfies(each -> assertThat(each.get(0)).isPositive())
                    .satisfies(each -> assertThat(each.get(1)).isZero());

                // 3. The joiner keeps its own way out and its published port: it reaches the member by its name on
                //    the network, and the outside by the machine's own route while the gateway is stopped.
                assertThat(host("docker port " + HostShell.quote(joinerHandle) + "; true"))
                    .as("step 3: it keeps its published port").contains("8080/tcp -> 127.0.0.1:");
                String byName = host("docker exec " + HostShell.quote(joinerHandle) + " wget -qO- -T 5 http://"
                    + memberName + "/ 2>&1; true");
                System.out.println("=== g2 the joiner asks " + memberName + ":\n" + byName);
                assertThat(byName).as("step 3: THE ASSERTION, it reaches the member by its name")
                    .contains("IP: " + memberAddress);
                assertThat(outside(joinerHandle)).as("step 3: THE ASSERTION, and the outside by its own way out")
                    .isEqualTo("301");

                for (int each : List.of(gw, member, joiner)) service.destroy(each);
                made.clear();
                Models.get(NetworkModel.class).delete(Models.get(NetworkModel.class).findById(network));
            });
        } finally {
            host("nft delete table inet g2_probe 2>/dev/null; true");
        }
    }

    /** @return the HTTP status a plain request from an app's network namespace to 1.1.1.1 gets, 000 for none */
    private static String outside(String handle) {
        return dockerNet(handle).run("curl -s -m 5 -o /dev/null -w '%{http_code}' http://1.1.1.1/; true").trim();
    }

    /**
     * Makes the tunnel's provider: a throwaway virtual machine serving WireGuard at {@link #ENDPOINT}, which the
     * machine routes to it, with a listener at {@link #FAR_SIDE} answering the address a connection came from.
     *
     * @return the client's configuration, as the gateway's image reads it
     */
    private static String provider(String vm) {
        host("incus launch images:alpine/3.22/cloud " + HostShell.quote(vm) + " --vm -c limits.memory=512MiB"
            + " -c limits.cpu=1 -c security.secureboot=false");
        Poll.until("the provider's address", Duration.ofMinutes(3), STEP,
            () -> quietly(vm, "ip -4 -o addr show eth0").contains("inet "));
        Poll.until("the provider's packages", Duration.ofMinutes(2), STEP,
            () -> quietly(vm, "apk add -q --no-cache wireguard-tools socat util-linux-misc dnsmasq >/dev/null 2>&1"
                + " && echo DONE").contains("DONE"));
        // The network's default resolvers live on the provider alone, beyond the tunnel, answering every name under
        // the probed zone and nothing else: a lookup answered proves it went through the way out.
        shell(vm, "cd /root && umask 077 && wg genkey > s.key && wg pubkey < s.key > s.pub && wg genkey > c.key"
            + " && wg pubkey < c.key > c.pub && ip link add wg0 type wireguard && ip addr add 10.66.0.1/24 dev wg0"
            + " && wg set wg0 listen-port 51820 private-key s.key peer \"$(cat c.pub)\" allowed-ips " + TUNNEL_CLIENT
            + "/32 && ip link set wg0 up && ip link add ep type dummy && ip addr add " + ENDPOINT + "/32 dev ep"
            + " && ip link set ep up && ip link add far type dummy && ip addr add " + FAR_SIDE + "/32 dev far"
            + " && ip link set far up && setsid -f socat TCP-LISTEN:80,bind=" + FAR_SIDE + ",fork,reuseaddr"
            + " SYSTEM:'echo seen $SOCAT_PEERADDR' </dev/null >/dev/null 2>&1 && ip link add names type dummy"
            + " && ip addr add 1.1.1.1/32 dev names && ip addr add 9.9.9.9/32 dev names && ip link set names up"
            + " && dnsmasq --no-resolv --no-hosts --bind-interfaces --listen-address=1.1.1.1,9.9.9.9"
            + " --address=/" + PROBED_ZONE + "/" + PROBED_ANSWER);
        String address = quietly(vm, "ip -4 -o addr show eth0 | awk '{print $4}' | cut -d/ -f1").trim();
        host("ip route replace " + ENDPOINT + "/32 via " + address);
        return "[Interface]\nPrivateKey = " + quietly(vm, "cat /root/c.key").trim() + "\nAddress = " + TUNNEL_CLIENT
            + "/32\nPostUp = iptables -t nat -A POSTROUTING -o wg0 -j MASQUERADE\n"
            + "PostDown = iptables -t nat -D POSTROUTING -o wg0 -j MASQUERADE\n[Peer]\nPublicKey = "
            + quietly(vm, "cat /root/s.pub").trim() + "\nEndpoint = " + ENDPOINT + ":51820\nAllowedIPs = 0.0.0.0/0\n"
            + "PersistentKeepalive = 25\n";
    }

    /** @return what the far side answers a member's connection: the address it came from, or nothing */
    private static String farSide(String member) {
        return dockerExec(member).run("echo | nc -w 3 " + FAR_SIDE + " 80 2>/dev/null; true");
    }

    /** @return the effective capabilities of a Docker app's first process */
    private static long effective(String handle) {
        String capEff = host("docker exec " + HostShell.quote(handle) + " grep CapEff /proc/1/status");
        return Long.parseUnsignedLong(capEff.substring(capEff.indexOf(':') + 1).trim(), 16);
    }

    /**
     * An application's releases hand its one address over at each deploy while another app keeps asking it over the
     * network, and it reaches what the network reaches through the way in; how long the address was away is measured.
     */
    @Test
    void anApplicationsReleasesHandItsPlaceOver() {
        String way = "anw-way-" + Long.toString(System.nanoTime(), 36);
        String log = "/tmp/" + way + ".log";
        String stop = "/tmp/" + way + ".stop";
        Integer savedDrain = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Releases.DRAIN_SECONDS);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, 2);
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            System.out.println("=== ANW the test server: " + host("cat /etc/hostname").trim() + " " + machine);
            int incus = Models.get(HostModel.class).findByName(INCUS).get(HostModel.ID);
            int docker = Models.get(HostModel.class).findByName(DOCKER).get(HostModel.ID);
            int network = network(incus, "anw-lab");
            int peer = app("anw-peer", DockerContainerKind.ID.toString(), docker, Map.of("image", "alpine", "tag",
                "3.22", "command", "sleep infinity"));
            int shop = app("anw-shop", ApplicationKind.ID.toString(), docker, release("1.36"));
            try {
                join(network, peer, false);
                service.deploy(peer);

                // 1. Serving already, it joins live: its serving release's own container answers at its address, never
                //    restarted for it.
                ApplicationReleases.converge(shop, Map.of());
                String first = servingHandle(shop);
                String startedAt = startedAt(first);
                long joining = System.nanoTime();
                join(network, shop, false);
                System.out.println("=== ANW joined live in " + millisSince(joining) + " ms");
                OwnNetworkState state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
                String address = addressOf(state, shop);
                String ask = "wget -qO- -T 1 http://" + address + ":8080/hostname 2>/dev/null; true";
                Poll.until("the peer is answered by the first release", Duration.ofSeconds(20), STEP,
                    () -> dockerExec(handle(peer)).run(ask).trim().equals(hostnameOf(first)));
                assertThat(startedAt(first)).as("step 1: never restarted").isEqualTo(startedAt);

                // 2. What the network reaches: a machine at its way in, holding an address beyond the network. The
                //    round gives the serving release its route.
                host("docker run -d --name " + way + " --network " + HostShell.quote(state.dockerNetwork()) + " --ip "
                    + state.wayInAddress() + " --cap-add NET_ADMIN busybox:1.36 sh -c 'ip addr add 198.51.100.7/32"
                    + " dev lo; exec httpd -f -p 80 -h /etc'");
                Models.get(NetworkModel.class).find().where(NetworkModel.ID.eq(network))
                    .assign(NetworkModel.VPN_REACH_RANGES, "anw/anw=198.51.100.0/24").updateAll();
                VpnRoutes.keep(new TaskBatch());
                System.out.println("=== ANW troubles " + VpnRoutes.troublesOf(network));
                assertThat(reachesBeyond(first)).as("step 2: through the way in").isTrue();

                // 3. Two deploys while the peer asks every few milliseconds: each answer names its release.
                host("rm -f " + stop + "; nohup nsenter -n -t \"$(docker inspect -f '{{.State.Pid}}' "
                    + HostShell.quote(handle(peer)) + ")\" bash -c 'while [ ! -e " + stop + " ]; do"
                    + " a=$(curl -s -m 0.25 http://" + address + ":8080/hostname); echo \"$(date +%s%3N) ${a:--}\";"
                    + " sleep 0.01; done' > " + log + " 2>&1 < /dev/null &");
                List<String> releases = new ArrayList<>(List.of(first));
                for (String tag : List.of("1.36.1", "1.37")) {
                    Row app = Models.get(InstanceModel.class).findById(shop);
                    app.set(InstanceModel.SETTINGS, release(tag));
                    Models.get(InstanceModel.class).save(app);
                    long deploying = System.nanoTime();
                    ApplicationReleases.converge(shop, Map.of());
                    String now = servingHandle(shop);
                    System.out.println("=== ANW deployed " + tag + " in " + millisSince(deploying) + " ms; log: "
                        + lastSteps(shop));
                    releases.add(now);
                    assertThat(networksOf(releases.get(releases.size() - 2))).as("step 3: the old one is off it")
                        .doesNotContain(state.dockerNetwork());
                    assertThat(reachesBeyond(now)).as("step 3: THE ASSERTION, the new release reaches what the network"
                        + " reaches").isTrue();
                    Poll.until("the peer is answered by the new release", Duration.ofSeconds(30), STEP,
                        () -> dockerExec(handle(peer)).run(ask).trim().equals(hostnameOf(now)));
                }
                host("touch " + stop);
                String asked = host("sleep 1; cat " + log);
                List<Long> away = handOvers(asked, releases.stream().map(OwnNetworkLiveTest::hostnameOf).toList());
                System.out.println("=== ANW the address was away at the hand-overs (ms): " + away + " of "
                    + asked.lines().count() + " asks, " + asked.lines().filter(line -> line.endsWith(" -")).count()
                    + " unanswered");
                assertThat(away).as("step 3: THE ASSERTION, each hand-over short").hasSize(2)
                    .allSatisfy(gap -> assertThat(gap).isLessThan(10_000L));

                // 4. Rolled back and restarted, it keeps its place and what it reaches.
                drained(shop);
                ReleaseEngine.rollback(shop, DeployTrigger.MANUAL);
                String back = servingHandle(shop);
                assertThat(networksOf(back)).as("step 4: a rollback takes it along").contains(state.dockerNetwork());
                drained(shop);
                service.restart(shop, DeployTrigger.MANUAL);
                String serving = servingHandle(shop);
                Poll.until("the peer is answered after a restart", Duration.ofSeconds(30), STEP,
                    () -> dockerExec(handle(peer)).run(ask).trim().equals(hostnameOf(serving)));
                assertThat(reachesBeyond(serving)).as("step 4: restarted, it reaches it still").isTrue();

                // 5. Taken off the network, it is reached and reaches nothing there at once, still serving.
                String running = startedAt(serving);
                Models.get(NetworkMemberModel.class).delete(Objects.requireNonNull(
                    Models.get(NetworkMemberModel.class).findPair(network, shop)));
                assertThat(networksOf(serving)).as("step 5: THE ASSERTION, off at once")
                    .doesNotContain(state.dockerNetwork());
                assertThat(dockerExec(handle(peer)).run(ask).trim()).as("step 5: nothing answers there").isEmpty();
                assertThat(reachesBeyond(serving)).as("step 5: nor does it reach beyond").isFalse();
                assertThat(startedAt(serving)).as("step 5: never restarted").isEqualTo(running);
            } finally {
                quietlyOn("touch " + stop + "; docker rm -f " + way + "; sleep 1; rm -f " + log + " " + stop);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Releases.DRAIN_SECONDS, savedDrain);
                drained(shop);
                ApplicationReleases.destroyFor(shop);
                OwnNetworks.deleteForInstance(shop);
                service.destroy(peer);
                made.clear();
                Models.get(NetworkModel.class).delete(Models.get(NetworkModel.class).findById(network));
            }
            System.out.println("=== ANW left: " + host("docker ps -a --format '{{.Names}} {{.Image}}' | grep -c"
                + " -e anw- -e busybox:1.3; docker network ls --format '{{.Name}}' | grep -c ownnet; ls /tmp | grep -c"
                + " anw-; true").replace('\n', ' '));
        });
    }

    /** Waits until the application's last release operation let go of it: its drain holds it until then. */
    private static void drained(int application) {
        Poll.until("the last release's drain", Duration.ofMinutes(1), STEP,
            () -> ReleaseSettling.settled(application));
    }

    /** @return an application's settings: a web server answering its container's own name, at this version */
    private static Map<String, Object> release(String tag) {
        return new LinkedHashMap<>(Map.of("image", "busybox", "tag", tag, "container_port", 8080, "command",
            "httpd -f -p 8080 -h /etc", "health_path", "/hostname"));
    }

    private static String servingHandle(int application) {
        return handle(Objects.requireNonNull(ApplicationReleases.ownedServing(application)).get(InstanceModel.ID));
    }

    private static String hostnameOf(String handle) {
        return host("docker inspect -f '{{.Config.Hostname}}' " + HostShell.quote(handle)).trim();
    }

    private static String startedAt(String handle) {
        return host("docker inspect -f '{{.State.StartedAt}}' " + HostShell.quote(handle)).trim();
    }

    private static String networksOf(String handle) {
        return host("docker inspect -f '{{json .NetworkSettings.Networks}}' " + HostShell.quote(handle));
    }

    /** @return whether a container is answered by the address the network reaches through its way in */
    private static boolean reachesBeyond(String handle) {
        return !dockerExec(handle).run("wget -qO- -T 2 http://198.51.100.7/hostname 2>/dev/null; true").isBlank();
    }

    private static long millisSince(long nanos) {
        return (System.nanoTime() - nanos) / 1_000_000L;
    }

    /** @return what the application's last release operation says of its networks */
    private static String lastSteps(int application) {
        return String.valueOf((Object) Objects.requireNonNull(Models.get(ReleaseOperationModel.class).find()
            .where(ReleaseOperationModel.FOR_ID.eq(application)).orderBy(ReleaseOperationModel.ID, SortOrder.DESC)
            .first()).get(ReleaseOperationModel.STEP_LOG)).lines().filter(line -> line.contains("network"))
            .toList().toString();
    }

    /** @return per hand-over, the milliseconds between the last answer of one release and the first of the next */
    private static List<Long> handOvers(String log, List<String> releases) {
        List<Long> gaps = new ArrayList<>();
        String answering = releases.getFirst();
        long last = 0;
        for (String line : log.lines().toList()) {
            String[] parts = line.trim().split(" ");
            if (parts.length != 2 || !releases.contains(parts[1])) {
                continue;
            }
            long at = Long.parseLong(parts[0]);
            if (!parts[1].equals(answering)) {
                gaps.add(at - last);
                answering = parts[1];
            }
            last = at;
        }
        return gaps;
    }

    @Test
    void aNameAddedToTheNetworkIsAnsweredOnItAlone() {
        Db.run(datasource, () -> {
            InstanceService service = new InstanceService();
            int incus = Models.get(HostModel.class).findByName(INCUS).get(HostModel.ID);
            int lab = network(incus, "n2-lab");
            int dev = network(incus, "n2-dev");
            int ct = app("n2-ct", SystemContainerKind.ID.toString(), incus, Map.of("image", "alpine/3.22"));
            int other = app("n2-other", SystemContainerKind.ID.toString(), incus, Map.of("image", "alpine/3.22"));
            int out = app("n2-out", SystemContainerKind.ID.toString(), incus, Map.of("image", "alpine/3.22"));
            join(lab, ct, true);
            join(dev, other, true);
            for (int each : List.of(ct, other, out)) service.deploy(each);
            OwnNetworkState labState = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(lab));
            String ctAddress = addressOf(labState, ct);
            String whole = "licence." + labState.domain();
            Poll.until("the container resolves its own name", Duration.ofMinutes(1), STEP,
                () -> resolved(incusExec(handle(ct)), name(labState, ct, "n2-ct")).contains(ctAddress));
            String bridgeBefore = host("incus network get " + HostShell.quote(labState.bridge()) + " raw.dnsmasq");

            // 1. A bare label added to the network is answered inside a guest on it, through the bridge's own name
            //    service at its first address, at once: the bridge's name service is not changed for it.
            Row added = Models.get(NetworkNameModel.class).createEmptyRow();
            added.set(NetworkNameModel.NETWORK_ID, lab);
            added.set(NetworkNameModel.NAME, "licence");
            added.set(NetworkNameModel.ADDRESS, ctAddress);
            Models.get(NetworkNameModel.class).save(added);
            Poll.until("the added name is answered on its network", Duration.ofSeconds(30), STEP,
                () -> resolved(incusExec(handle(ct)), whole).contains(ctAddress));
            System.out.println("=== added name, on " + labState.name() + ": " + resolved(incusExec(handle(ct)), whole));
            assertThat(host("incus network get " + HostShell.quote(labState.bridge()) + " raw.dnsmasq"))
                .as("step 1: the bridge's name service is left as it was").isEqualTo(bridgeBefore);

            // 2. Not answered from the host's other networks: a guest on another network of one's own, and a guest
            //    on the server's default bridge.
            String fromOther = resolved(incusExec(handle(other)), whole);
            String fromOut = resolved(incusExec(handle(out)), whole);
            System.out.println("=== added name, from " + "n2-dev: " + fromOther + "\n=== from incusbr0: " + fromOut);
            assertThat(fromOther).as("step 2: another network of one's own").doesNotContain(ctAddress);
            assertThat(fromOut).as("step 2: the server's default bridge").doesNotContain(ctAddress);

            // 3. Removed, the network's answerer has it no more at once: the inside listener the bridge forwards to
            //    says no such name. A guest may still get it from the bridge's own cache for the record's TTL.
            assertThat(insideAnswers(whole)).as("step 3: answered by the inside listener before").isTrue();
            Models.get(NetworkNameModel.class).delete(added);
            assertThat(insideAnswers(whole)).as("step 3: THE ASSERTION, not answered by it once removed").isFalse();

            for (int each : List.of(ct, other, out)) service.destroy(each);
            made.clear();
            for (int network : List.of(lab, dev)) {
                Models.get(NetworkModel.class).delete(Models.get(NetworkModel.class).findById(network));
            }
        });
    }

    /** @return whether this controller's inside listener answers the name with an address */
    private static boolean insideAnswers(String name) {
        try {
            SimpleResolver resolver = new SimpleResolver(Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Networks.INSIDE_DNS_BIND));
            resolver.setPort(INSIDE_PORT);
            resolver.setTimeout(Duration.ofSeconds(3));
            Message answer = resolver.send(Message.newQuery(Record.newRecord(Name.fromString(name + "."), Type.A,
                DClass.IN)));
            return answer.getRcode() == Rcode.NOERROR && !answer.getSection(Section.ANSWER).isEmpty();
        } catch (IOException failed) {
            throw new AssertionError("the inside listener for " + name, failed);
        }
    }

    private static int network(int server) {
        return network(server, NETWORK);
    }

    private static int network(int server, String name) {
        Row row = Models.get(NetworkModel.class).createEmptyRow();
        row.set(NetworkModel.SERVER_ID, server);
        row.set(NetworkModel.NAME, name);
        Models.get(NetworkModel.class).save(row);
        return row.get(NetworkModel.ID);
    }

    private static void join(int network, int app, boolean takesWayOut) {
        Row row = Models.get(NetworkMemberModel.class).createEmptyRow();
        row.set(NetworkMemberModel.NETWORK_ID, network);
        row.set(NetworkMemberModel.INSTANCE_ID, app);
        row.set(NetworkMemberModel.TAKES_WAY_OUT, takesWayOut);
        Models.get(NetworkMemberModel.class).save(row);
    }

    private static int app(String name, String kind, int server, Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
        row.set(InstanceModel.HOST_ID, server);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        made.add(id);
        return id;
    }

    private static String handle(int app) {
        return ControllerScope.handle(ControllerScope.KIND_INSTANCE, app);
    }

    private static String addressOf(OwnNetworkState state, int app) {
        return state.members().stream().filter(member -> member.instanceId() == app).findFirst()
            .orElseThrow().address();
    }

    private static String name(OwnNetworkState state, int app, String label) {
        return state.members().stream().filter(member -> member.instanceId() == app).findFirst()
            .map(state::nameOf).orElse(label);
    }

    /** One way to run a shell line inside an app. */
    @FunctionalInterface
    private interface Exec {
        String run(String command);
    }

    private static Exec incusExec(String handle) {
        return command -> quietly(handle, command);
    }

    private static Exec dockerExec(String handle) {
        return command -> host("docker exec " + HostShell.quote(handle) + " sh -c " + HostShell.quote(command));
    }

    /**
     * A shell line in a Docker app's network namespace, run by the machine: the app drops every capability, ping's raw
     * socket among them, so a ping inside it would fail on any network and prove nothing.
     */
    private static Exec dockerNet(String handle) {
        return command -> host("nsenter -n -t \"$(docker inspect -f '{{.State.Pid}}' " + HostShell.quote(handle)
            + ")\" sh -c " + HostShell.quote(command));
    }

    private static boolean reaches(Exec from, String address) {
        return from.run("ping -c1 -W2 " + address + " >/dev/null 2>&1 && echo REACH || echo NOPE").trim()
            .endsWith("REACH");
    }

    /** @return whether a guest reaches {@code address} and the network's own address answers it {@code name} */
    private static boolean cardWorks(Exec from, NetworkCard card, String name, String address) {
        return reaches(from, address) && from.run("nslookup " + name + " " + card.gateway() + " 2>/dev/null; true")
            .contains(address);
    }

    private static String resolved(Exec from, String name) {
        return from.run("nslookup " + name + " 2>/dev/null; true");
    }

    private static String quietly(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException notReady) {
            return "";
        }
    }

    private static void shell(String handle, String command) {
        try {
            remote.exec(handle, command);
        } catch (IOException failed) {
            throw new AssertionError("in " + handle + ": " + command, failed);
        }
    }

    private static String host(String command) {
        try {
            return remote.hostCommand(command);
        } catch (IOException failed) {
            throw new AssertionError(command, failed);
        }
    }

    /** @return a command's output on the machine, or why it could not be read: a diagnostic never fails a test */
    private static String quietlyOn(String command) {
        try {
            return remote.hostCommand(command);
        } catch (IOException failed) {
            return "unread: " + failed.getMessage();
        }
    }

    /** @return the host the machine's ssh lane names */
    private static @NonNull String machineHost() {
        String target = Models.get(HostModel.class).findByName(DOCKER).get(HostModel.SSH_TARGET);
        String host = target.substring(target.indexOf('@') + 1);
        int port = host.lastIndexOf(':');
        return port > 0 ? host.substring(0, port) : host;
    }
}
