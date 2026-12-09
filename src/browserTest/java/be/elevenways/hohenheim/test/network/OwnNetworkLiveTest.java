package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A network of one's own on the REAL Incus and Docker daemons of one machine: a container, a virtual machine and a
 * Docker app on it reach each other by name and by address, none of them sends as another address, way out None lets
 * nothing leave, way out through an app leaves through it and fails closed when it stops, an app outside the network
 * reaches none of them, an app taken off it reaches none of them at once, and taking it down leaves nothing on the
 * machine.
 * AIDEV-NOTE: the names are answered by this controller's inside listener, started on the address the machine reaches
 * it on (DESIGN-own-networks section 3); everything made carries the f4- prefix, and teardown removes it all. The
 * gateway is a plain container that keeps its own way out and forwards: Hohenheim routes to it, the app routes on.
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

    /** @return the host the machine's ssh lane names */
    private static @NonNull String machineHost() {
        String target = Models.get(HostModel.class).findByName(DOCKER).get(HostModel.SSH_TARGET);
        String host = target.substring(target.indexOf('@') + 1);
        int port = host.lastIndexOf(':');
        return port > 0 ? host.substring(0, port) : host;
    }
}
