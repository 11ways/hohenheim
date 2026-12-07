package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A managed MongoDB on a network of one's own on the REAL Incus and Docker daemons of one machine, joined with nothing
 * done by hand: its engine joins at once beside its own connection, named after the database; a running system
 * container that joins taking the network as its connection is restarted onto it and runs a query with the
 * database's own user; a running catalog Debian 13 (systemd-networkd, systemd-resolved) and a container imported from
 * a Proxmox-shaped backup of a Debian with ifupdown and a static resolv.conf join beside their own connection, their
 * cards set up inside them at once (the names per card through systemd-resolved, or as a marked block of the hosts
 * file, the resolv.conf never touched), find the database by its name and ping it, and keep both over a restart;
 * taken off, nothing of the network stays inside them. An older membership's card (no name on its device, a hand
 * eth1 configuration inside) is left byte for byte as it is by a deploy and by a name changing on its network; a
 * guest whose files say NetworkManager is refused in words with nothing attached. The engine sends to the network's
 * members alone, a guest at the way-in address reaches it only once it is reached over the VPN, a container off the
 * network reaches it neither by name nor by address, the local network reaches no port of it, taken off the network
 * it is reached by nothing there at once, and trashed its kept container loses its card.
 *
 * AIDEV-NOTE: mongo 4.4, the last line without AVX: mongod 5.0 and later dies of SIGILL on daystrom's CPU
 * (AppMoveWithDatabasesLiveTest). The names are answered by this controller's inside listener, as in
 * OwnNetworkLiveTest; every record and file made carries the dbn2b- prefix and teardown removes it all. The Proxmox
 * backup is made on the host as IncusImportLiveTest makes one, with eth0 static in the managed bridge's block (as
 * guest 102 on kumulus has it), so its resolv.conf is a file of its own.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus and Docker host; runs only when asked for by class
class DatabaseOnNetworkLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String INCUS = "live-dbn2b-incus";
    private static final String DOCKER = "live-dbn2b-docker";
    private static final String NETWORK = "dbn2b-office";
    private static final String DATABASE = "dbn2b-mimir";
    private static final String MONGO_IMAGE = "mongo:4.4";
    private static final int INSIDE_PORT = 15356;
    private static final Duration STEP = Duration.ofSeconds(2);

    /** What a mongod's answer to a ping holds: the field {@code ok} as the double 1.0, in hex. */
    private static final String PING_OK = "016f6b00000000000000f03f";

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static String enrolledFingerprint;
    private static DnsServer inside;
    private static final List<Integer> made = new ArrayList<>();
    private static String machine;
    private static String folder;
    private static String savedBind;
    private static Integer savedPort;
    private static Boolean savedNftables;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();
        datasource = APP.database();
        Db.run(datasource, () -> {
            enrolledFingerprint = remote.enrollThroughProduct(INCUS, "hohenheim-live-dbn2b");
            remote.enrol(DOCKER);
            remote.enrollSshLaneThroughProduct(DOCKER);
            Row docker = Models.get(HostModel.class).findByName(DOCKER);
            docker.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
            docker.set(HostModel.MODE, HostModel.MODE_SSH);
            docker.set(HostModel.INCUS_URL, null);
            Models.get(HostModel.class).save(docker);
            remote.admitThroughProduct(DOCKER);
            String target = docker.get(HostModel.SSH_TARGET);
            String host = target.substring(target.indexOf('@') + 1);
            int port = host.lastIndexOf(':');
            machine = port > 0 ? host.substring(0, port) : host;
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
        // The Proxmox-shaped backup: a catalog Debian 13 given ifupdown, eth0 static in the managed bridge's block, a
        // resolv.conf of its own and no source line for interfaces.d, packed from its stopped rootfs with pct.conf
        // first.
        String tag = Long.toString(System.nanoTime(), 36);
        folder = "/root/dbn2b-import-" + tag;
        String source = "dbn2b-src-" + tag;
        String script = "set -e\n"
            + "mkdir -p " + folder + "\n"
            + "bridge=$(incus profile device get default eth0 network)\n"
            + "gw=$(incus network get \"$bridge\" ipv4.address); gwaddr=${gw%/*}; prefix=${gw#*/}; base=${gwaddr%.*}\n"
            + "incus launch images:debian/13 " + source + " -c limits.memory=256MiB >/dev/null\n"
            + "for i in $(seq 90); do incus exec " + source + " -- getent hosts deb.debian.org >/dev/null 2>&1"
            + " && break; sleep 1; done\n"
            + "incus exec " + source + " -- sh -c 'DEBIAN_FRONTEND=noninteractive apt-get -qq update >/dev/null"
            + " && DEBIAN_FRONTEND=noninteractive apt-get -qq install -y ifupdown >/dev/null 2>&1'\n"
            + "incus exec " + source + " -- sh -c \"systemctl disable -q systemd-networkd systemd-networkd.socket"
            + " systemd-resolved; rm -f /etc/systemd/network/eth0.network /etc/resolv.conf;"
            + " printf 'nameserver $gwaddr\\n' > /etc/resolv.conf;"
            + " printf 'auto lo\\niface lo inet loopback\\n\\nauto eth0\\niface eth0 inet static\\n    address"
            + " $base.250/$prefix\\n    gateway $gwaddr\\n' > /etc/network/interfaces;"
            + " mkdir -p /etc/vzdump; printf 'arch: amd64\\nhostname: dbn2b-proxmox\\nunprivileged: 1\\n'"
            + " > /etc/vzdump/pct.conf\"\n"
            + "incus stop " + source + "\n"
            + "root=$(ls -d /var/lib/incus/storage-pools/*/containers/" + source + "/rootfs)\n"
            + "tar -C \"$root\" --numeric-owner -cf - ./etc/vzdump/pct.conf ./ | zstd -q -o " + folder
            + "/guest.tar.zst\n"
            + "incus delete -f " + source + "\n"
            + "ls -l " + folder + "\n";
        System.out.println("=== the Proxmox backup:\n" + remote.hostCommand(600, "bash", "-c", HostShell.quote(script)));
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
                try {
                    new DatabaseService().destroy(DATABASE, true);
                } catch (IOException | RuntimeException gone) {
                    System.out.println("=== cleanup: database -> " + gone.getMessage());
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
            if (folder != null) {
                try {
                    remote.hostCommand("rm", "-rf", "--", folder);
                } catch (IOException failed) {
                    System.out.println("=== cleanup: " + folder + " NOT removed: " + failed.getMessage());
                }
            }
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
    void guestsOnTheNetworkReachTheDatabaseByNameWithNothingDoneByHand() {
        Db.run(datasource, () -> {
            try {
                journey();
            } catch (Exception failed) {
                throw new AssertionError(failed);
            }
        });
    }

    private static void journey() throws Exception {
        InstanceService service = new InstanceService();
        int incus = Models.get(HostModel.class).findByName(INCUS).get(HostModel.ID);
        String password = "dbn2b-pw-" + System.nanoTime();
        int network = network(incus);

        // 1. The database is made on the machine's Docker and joins by the engine serving it, no name given: named
        //    after the database, its running engine carries its card at its row's address at once, no restart, and
        //    it still opens nothing itself: nothing leaves from inside it.
        new DatabaseService().create(DATABASE, ManagedDatabase.Engine.MONGO, MONGO_IMAGE, "appuser", password,
            "appdb", true, DOCKER, ResourceLimits.none(), DatabaseModel.PLACEMENT_DEDICATED);
        Row database = Objects.requireNonNull(Models.get(DatabaseModel.class).findByName(DATABASE));
        int engine = Objects.requireNonNull(DatabaseInstances.owned(database.get(DatabaseModel.ID)),
            "step 1: its engine").get(InstanceModel.ID);
        join(network, engine, false);
        OwnNetworkState state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
        OwnNetworkState.Member member = Objects.requireNonNull(state.memberOf(engine));
        assertThat(member.label()).as("step 1: named after the database").isEqualTo(OwnNetworks.labelOf(DATABASE));
        String engineHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, engine);
        String shopName = state.nameOf(member);
        assertThat(host("docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}={{$v.IPAddress}} "
            + "{{end}}' " + HostShell.quote(engineHandle))).as("step 1: THE ASSERTION, its card at once, no restart")
            .contains(state.dockerNetwork() + "=" + member.address());
        assertThat(engineNet(engineHandle, "ping -c1 -W2 1.1.1.1 >/dev/null 2>&1 && echo REACH || echo NOPE"))
            .as("step 1: nothing leaves from inside it").endsWith("NOPE");

        // 2. A running system container joins taking the network as its connection: restarted onto it once the join
        //    commits, it finds the database by name and runs a query with the database's own user.
        int ct = app("dbn2b-ct", incus, "alpine/3.22");
        int out = app("dbn2b-out", incus, "alpine/3.22");
        service.deploy(ct);
        service.deploy(out);
        join(network, ct, true);
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofMinutes(3))).as("step 2: its restart ended").isTrue();
        String ctHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, ct);
        String outHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, out);
        Poll.until("the container resolves the database's name", Duration.ofMinutes(1), STEP,
            () -> quietly(ctHandle, "nslookup " + shopName + " 2>/dev/null; true").contains(member.address()));
        assertThat(quietly(ctHandle, "nc -z -w 3 " + shopName + " 27017 && echo OPEN || echo SHUT").trim())
            .as("step 2: its port answers by name").endsWith("OPEN");
        Poll.until("the container fetches a client", Duration.ofMinutes(3), STEP,
            () -> quietly(ctHandle, "apk add -q --no-cache python3 py3-mongo >/dev/null 2>&1 && echo DONE")
                .contains("DONE"));
        String query = quietly(ctHandle, "python3 -c \"import pymongo; c = pymongo.MongoClient('mongodb://appuser:"
            + password + "@" + shopName + ":27017/appdb?authSource=admin', serverSelectionTimeoutMS=5000);"
            + " d = c.appdb; d.things.insert_many([{'n': 1}, {'n': 2}]); print('COUNT', d.things.count_documents({}))\""
            + " 2>&1 | tail -1");
        System.out.println("=== step 2: the query from " + ctHandle + " -> " + query.trim());
        assertThat(query.trim()).as("step 2: the query runs").isEqualTo("COUNT 2");

        // 2b. The engine sends to the network's members alone: it reaches the container on it, never the server's
        //     name server on its own bridge, which every app there asks; the kernel holds both rules.
        state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
        String ctAddress = Objects.requireNonNull(state.memberOf(ct)).address();
        assertThat(engineNet(engineHandle, "ping -c1 -W2 " + ctAddress + " >/dev/null 2>&1 && echo REACH || echo NOPE"))
            .as("step 2b: it reaches a member").endsWith("REACH");
        assertThat(engineNet(engineHandle, "timeout 3 bash -c '</dev/tcp/" + state.gateway() + "/53' 2>/dev/null"
            + " && echo OPEN || echo SHUT")).as("step 2b: THE ASSERTION, not the server's name server")
            .endsWith("SHUT");
        assertThat(quietly(ctHandle, "nc -z -w 3 " + state.gateway() + " 53 && echo OPEN || echo SHUT").trim())
            .as("step 2b: which an app on it reaches").endsWith("OPEN");
        String chain = host("nft list chain inet " + WorkloadNetworkPolicy.table() + " "
            + WorkloadNetworkPolicy.forwardChain(WorkloadNetworkPolicy.chainKey(state.bridge())));
        System.out.println("=== step 2b: the network's forward chain ->\n" + chain);
        assertThat(chain).as("step 2b: the kernel closes it both ways")
            .contains("ip saddr " + member.address() + " drop").contains("ip daddr " + member.address() + " drop");

        // 2c. The way in is no member: a guest at the way-in address, as the VPN's routing app sits, reaches the
        //     container on the network but not the database; once the database is reached over the VPN, it does.
        host("incus config device add " + HostShell.quote(outHandle) + " wayin nic network=" + state.bridge()
            + " name=eth9 >/dev/null; true");
        quietly(outHandle, "ip link set eth9 up && ip addr add " + state.wayInAddress() + "/"
            + state.block().prefixLength() + " dev eth9");
        assertThat(quietly(outHandle, "ping -c1 -W2 " + ctAddress + " >/dev/null 2>&1 && echo REACH || echo NOPE")
            .trim()).as("step 2c: from the way in, an app on it answers").endsWith("REACH");
        assertThat(quietly(outHandle, "nc -z -w 3 " + member.address() + " 27017 && echo OPEN || echo SHUT").trim())
            .as("step 2c: THE ASSERTION, the database does not, by default").endsWith("SHUT");
        Row reached = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(network, engine));
        reached.set(NetworkMemberModel.REACHED_OVER_VPN, true);
        Models.get(NetworkMemberModel.class).save(reached);
        assertThat(quietly(outHandle, "nc -z -w 3 " + member.address() + " 27017 && echo OPEN || echo SHUT").trim())
            .as("step 2c: reached over the VPN, it does at once").endsWith("OPEN");
        reached = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(network, engine));
        reached.set(NetworkMemberModel.REACHED_OVER_VPN, false);
        Models.get(NetworkMemberModel.class).save(reached);
        host("incus config device remove " + HostShell.quote(outHandle) + " wayin >/dev/null; true");

        // 2d. A running catalog Debian 13 (systemd-networkd, resolv.conf linked to systemd-resolved) joins beside its
        //     own connection: its card is set up inside it at once, its way out stays eth0's, and the database's name
        //     resolves through the card's own name server (its resolv.conf and hosts file untouched) and answers a
        //     ping; restarted, it still does.
        int cat = app("dbn2b-cat", incus, "debian/13");
        service.deploy(cat);
        String catHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, cat);
        String catFiles = files(catHandle);
        join(network, cat, false);
        state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
        NetworkCard catCard = state.cardOf(Objects.requireNonNull(state.memberOf(cat)));
        String card = catCard.guestName();
        String catAddress = catCard.address() + "/" + catCard.prefixLength();
        assertThat(quietly(catHandle, "ip -o -4 addr show " + card)).as("step 2d: THE ASSERTION, its card is up")
            .contains(catAddress);
        assertThat(quietly(catHandle, "ip route show default")).as("step 2d: its way out stays its own")
            .contains("dev eth0").doesNotContain(card);
        System.out.println("=== step 2d: " + catHandle + " -> " + quietly(catHandle, "resolvectl status " + card));
        assertThat(quietly(catHandle, "getent hosts " + shopName)).as("step 2d: the database's name")
            .contains(member.address());
        assertThat(mongoPing(catHandle, shopName)).as("step 2d: THE ASSERTION, it answers a ping by name")
            .contains(PING_OK);
        assertThat(files(catHandle)).as("step 2d: THE ASSERTION, its resolver's files byte for byte as they were")
            .isEqualTo(catFiles);
        service.restart(cat, DeployTrigger.MANUAL);
        Poll.until("the restarted catalog guest answers the name again", Duration.ofMinutes(1), STEP,
            () -> quietly(catHandle, "getent hosts " + shopName).contains(member.address()));
        assertThat(quietly(catHandle, "ip -o -4 addr show " + card)).as("step 2d: restarted, its card is up")
            .contains(catAddress);
        assertThat(mongoPing(catHandle, shopName)).as("step 2d: restarted, the ping by name").contains(PING_OK);

        // 2e. A container imported from the Proxmox backup (ifupdown, eth0 static, a resolv.conf of its own) joins
        //     the same way: its card's stanza is sourced by one line added to its interfaces file (every line of its
        //     own kept, the change kept on its row for the join's answer), the network's names are a marked block of
        //     its hosts file while its resolv.conf stays byte for byte, the database's name resolves and answers a
        //     ping, and another name still resolves.
        Row incusRow = Objects.requireNonNull(Models.get(HostModel.class).findById(incus));
        HostFixtures.plantArea(incusRow.get(HostModel.ID), "dbn2b-imports", folder, HostFixtures.btrfs());
        Map<String, Object> imported = new LinkedHashMap<>();
        imported.put("image", folder + "/guest.tar.zst");
        imported.put(ImageOrigin.SETTING, ImageOrigin.IMPORTED.key());
        imported.put(SystemContainerKind.MEMORY_LIMIT_MB.getName(), 256);
        int proxmox = app("dbn2b-proxmox", incus, imported);
        service.deploy(proxmox);
        String proxmoxHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, proxmox);
        String resolvConf = quietly(proxmoxHandle, "sha256sum /etc/resolv.conf");
        String interfaces = quietly(proxmoxHandle, "cat /etc/network/interfaces");
        join(network, proxmox, false);
        state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
        NetworkCard proxmoxCard = state.cardOf(Objects.requireNonNull(state.memberOf(proxmox)));
        assertThat(quietly(proxmoxHandle, "ip -o -4 addr show " + proxmoxCard.guestName()))
            .as("step 2e: THE ASSERTION, its card is up")
            .contains(proxmoxCard.address() + "/" + proxmoxCard.prefixLength());
        assertThat(quietly(proxmoxHandle, "cat /etc/network/interfaces"))
            .as("step 2e: its card's stanza is sourced, its own lines kept").startsWith(interfaces)
            .contains("\nsource /etc/network/interfaces.d/hohenheim-*");
        assertThat((Object) Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(network, proxmox))
            .get(NetworkMemberModel.GUEST_FILE_CHANGED)).as("step 2e: the file it changed, said")
            .isEqualTo("/etc/network/interfaces");
        assertThat(quietly(proxmoxHandle, "sha256sum /etc/resolv.conf")).as("step 2e: THE ASSERTION, resolv.conf"
            + " byte for byte").isEqualTo(resolvConf);
        assertThat(quietly(proxmoxHandle, "cat /etc/hosts")).as("step 2e: the names in a marked block")
            .contains("# --- BEGIN HOHENHEIM ---\n").contains(member.address() + "\t" + shopName + "\n")
            .contains("# --- END HOHENHEIM ---");
        assertThat(quietly(proxmoxHandle, "getent hosts " + shopName)).as("step 2e: the database's name")
            .contains(member.address());
        assertThat(mongoPing(proxmoxHandle, shopName)).as("step 2e: THE ASSERTION, it answers a ping by name")
            .contains(PING_OK);
        assertThat(quietly(proxmoxHandle, "getent hosts linuxcontainers.org")).as("step 2e: other names still resolve")
            .isNotBlank();
        service.restart(proxmox, DeployTrigger.MANUAL);
        Poll.until("the restarted imported guest answers the name again", Duration.ofMinutes(1), STEP,
            () -> mongoPing(proxmoxHandle, shopName).contains(PING_OK));

        // 2f. Taken off the network, both guests are left with nothing of it: no card, no file of it, no name; the
        //     line sourcing the card files stays, as said when it was added.
        for (int guest : List.of(cat, proxmox)) {
            Models.get(NetworkMemberModel.class).delete(Objects.requireNonNull(
                Models.get(NetworkMemberModel.class).findPair(network, guest)));
        }
        assertThat(quietly(catHandle, "ls /etc/systemd/network; ip -o link show " + card + " 2>&1 || true"))
            .as("step 2f: the catalog guest keeps nothing of it").doesNotContain("hohenheim-")
            .contains("does not exist");
        assertThat(files(catHandle)).as("step 2f: its resolver's files as they were").isEqualTo(catFiles);
        assertThat(quietly(proxmoxHandle, "ls /etc/network/interfaces.d; cat /etc/hosts"))
            .as("step 2f: the imported guest keeps nothing of it").doesNotContain("hohenheim-")
            .doesNotContain("HOHENHEIM").doesNotContain(shopName);
        assertThat(quietly(proxmoxHandle, "sha256sum /etc/resolv.conf")).as("step 2f: resolv.conf as it was")
            .isEqualTo(resolvConf);

        // 2f2. A running catalog Debian 13 virtual machine (its agent answering, systemd-networkd) joins beside its own
        //      connection through the same set-up: its card is named inside by its hardware address (a VM does not
        //      apply the device's name key), up at its address, and the database's name answers a ping; restarted,
        //      it keeps both. Taken off, it keeps nothing of it. Stopped, its agent cannot answer: a join gives it the
        //      card alone and its row says its operator sets it up by hand.
        Map<String, Object> vmSettings = new LinkedHashMap<>();
        vmSettings.put("image", "debian/13");
        vmSettings.put("memory_limit_mb", 1024);
        vmSettings.put("secure_boot", false);
        int vm = app("dbn2b-vm", incus, vmSettings, VmKind.ID.toString());
        service.deploy(vm);
        String vmHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, vm);
        Poll.until("the VM's agent answers", Duration.ofMinutes(3), STEP,
            () -> quietly(vmHandle, "echo UP").contains("UP"));
        String vmFiles = files(vmHandle);
        join(network, vm, false);
        state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
        NetworkCard vmCard = state.cardOf(Objects.requireNonNull(state.memberOf(vm)));
        String vmName = vmCard.guestName();
        String vmAddress = vmCard.address() + "/" + vmCard.prefixLength();
        assertThat(quietly(vmHandle, "ip -o -4 addr show " + vmName)).as("step 2f2: THE ASSERTION, its card is up")
            .contains(vmAddress);
        assertThat(quietly(vmHandle, "cat /etc/systemd/network/00-hohenheim-" + vmName + ".link"))
            .as("step 2f2: named by its hardware address at every start").contains("Name=" + vmName)
            .contains("MACAddress=" + host("incus config get " + HostShell.quote(vmHandle) + " volatile."
                + vmCard.bridge() + ".hwaddr").trim());
        assertThat(quietly(vmHandle, "ip route show default")).as("step 2f2: its way out stays its own")
            .doesNotContain(vmName);
        assertThat(mongoPing(vmHandle, shopName)).as("step 2f2: THE ASSERTION, it answers a ping by name")
            .contains(PING_OK);
        assertThat(files(vmHandle)).as("step 2f2: its resolver's files byte for byte").isEqualTo(vmFiles);
        assertThat((Object) Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(network, vm))
            .get(NetworkMemberModel.CARD_BY_HAND)).as("step 2f2: set up by Hohenheim").isEqualTo(false);
        service.restart(vm, DeployTrigger.MANUAL);
        Poll.until("the restarted VM answers the name again", Duration.ofMinutes(3), STEP,
            () -> mongoPing(vmHandle, shopName).contains(PING_OK));
        assertThat(quietly(vmHandle, "ip -o -4 addr show " + vmName)).as("step 2f2: restarted, its card is up")
            .contains(vmAddress);
        Models.get(NetworkMemberModel.class).delete(Objects.requireNonNull(
            Models.get(NetworkMemberModel.class).findPair(network, vm)));
        assertThat(quietly(vmHandle, "ls /etc/systemd/network; ip -o link show " + vmName + " 2>&1 || true"))
            .as("step 2f2: taken off, it keeps nothing of it").doesNotContain("hohenheim-")
            .contains("does not exist");
        service.stop(vm);
        join(network, vm, false);
        assertThat((Object) Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(network, vm))
            .get(NetworkMemberModel.CARD_BY_HAND)).as("step 2f2: stopped, its card is set up by hand").isEqualTo(true);
        assertThat(device(vmHandle, vmCard.bridge())).as("step 2f2: the card given all the same")
            .contains(vmCard.address());
        Models.get(NetworkMemberModel.class).delete(Objects.requireNonNull(
            Models.get(NetworkMemberModel.class).findPair(network, vm)));

        // 2f3. What its operator sets up inside a VM stays his. Joined while running, its card is managed; a bridge
        //      its operator makes in the guest (taking the card's hardware address, the card its port) stays up
        //      through a settle of its names and a restart, the card never renamed out from under it nor the bridge
        //      renamed by the card's link file. Joined while stopped, its card is set up by hand: a later rename leaves
        //      it untouched inside. Its operator's manage is refused in words while the card's address is the main
        //      card's, nothing written, and taken once it is not.
        service.start(vm, DeployTrigger.MANUAL);
        Poll.until("the VM's agent answers again", Duration.ofMinutes(3), STEP,
            () -> quietly(vmHandle, "echo UP").contains("UP"));
        join(network, vm, false);
        state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
        NetworkCard bridgedCard = state.cardOf(Objects.requireNonNull(state.memberOf(vm)));
        String bridgedAddress = bridgedCard.address() + "/" + bridgedCard.prefixLength();
        String cardMac = host("incus config get " + HostShell.quote(vmHandle) + " volatile." + vmCard.bridge()
            + ".hwaddr").trim();
        System.out.println("=== step 2f3: card " + vmName + " " + cardMac + " -> " + quietly(vmHandle,
            "ip -o link show " + vmName));
        quietly(vmHandle, "printf '[NetDev]\\nName=brw2b\\nKind=bridge\\nMACAddress=" + cardMac + "\\n'"
            + " > /etc/systemd/network/10-w2b-br.netdev && printf '[Match]\\nName=" + vmName + "\\n\\n[Network]\\n"
            + "Bridge=brw2b\\n' > /etc/systemd/network/10-w2b-port.network && printf '[Match]\\nName=brw2b\\n\\n"
            + "[Network]\\nAddress=" + bridgedAddress + "\\nLinkLocalAddressing=no\\n' > /etc/systemd/network/"
            + "10-w2b-br.network && networkctl reload && sleep 3; echo DONE");
        Poll.until("the operator's bridge holds the card", Duration.ofSeconds(30), STEP,
            () -> quietly(vmHandle, "ip -o link show " + vmName).contains("master brw2b"));
        Row vmMember = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(network, vm));
        vmMember.set(NetworkMemberModel.LABEL, "dbn2b-vm-renamed");
        Models.get(NetworkMemberModel.class).save(vmMember);
        String bridged = quietly(vmHandle, "sleep 3; ip -o link show " + vmName + "; ip -o -4 addr show brw2b");
        System.out.println("=== step 2f3: after a settle -> " + bridged);
        assertThat(bridged).as("step 2f3: THE ASSERTION, the bridge keeps the card and its address through a settle")
            .contains("master brw2b").contains(bridgedAddress);
        assertThat(mongoPing(vmHandle, member.address())).as("step 2f3: and the database answers over it, at its"
            + " address: the bridge is its operator's, so the card's name server is his to set").contains(PING_OK);
        service.restart(vm, DeployTrigger.MANUAL);
        Poll.until("the restarted VM's bridge holds the card", Duration.ofMinutes(3), STEP,
            () -> quietly(vmHandle, "ip -o link show " + vmName).contains("master brw2b"));
        String booted = quietly(vmHandle, "ip -o link show brw2b; ip -o -4 addr show brw2b;"
            + " journalctl -b -o cat | grep -i 'failed to rename' || true");
        System.out.println("=== step 2f3: restarted -> " + booted);
        assertThat(booted).as("step 2f3: THE ASSERTION, restarted, the bridge kept its name and the card its own")
            .contains("brw2b").contains(bridgedAddress).doesNotContain("ailed to rename");
        quietly(vmHandle, "rm -f /etc/systemd/network/10-w2b-*; networkctl reload; ip link del brw2b; echo DONE");
        Models.get(NetworkMemberModel.class).delete(Objects.requireNonNull(
            Models.get(NetworkMemberModel.class).findPair(network, vm)));
        service.stop(vm);
        join(network, vm, false);
        service.start(vm, DeployTrigger.MANUAL);
        Poll.until("the VM's agent answers once more", Duration.ofMinutes(3), STEP,
            () -> quietly(vmHandle, "echo UP").contains("UP"));
        String handLinks = quietly(vmHandle, "ip -o link show | cut -d' ' -f2; ls /etc/systemd/network");
        Row handMember = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(network, vm));
        assertThat(List.of((Object) handMember.get(NetworkMemberModel.CARD_BY_HAND),
            handMember.get(NetworkMemberModel.MANAGES_CARD))).as("step 2f3: by hand, no managed card")
            .containsExactly(true, false);
        handMember.set(NetworkMemberModel.LABEL, "dbn2b-vm-hand");
        Models.get(NetworkMemberModel.class).save(handMember);
        assertThat(quietly(vmHandle, "sleep 3; ip -o link show | cut -d' ' -f2; ls /etc/systemd/network"))
            .as("step 2f3: THE ASSERTION, a rename leaves the by-hand card untouched inside").isEqualTo(handLinks)
            .doesNotContain("hohenheim-");
        // The card's own hardware address set to the main card's, as a configuration carried over may hold it
        // (measured on Daystrom 2026-12-07: the daemon takes it live on a VM, and a device rewritten without one
        // gets a fresh volatile address, so only the device's own key keeps a collision).
        // Hohenheim pins the main card's address on its device (IncusDefinitions.applyMacAddress), none volatile.
        String mainMac = host("incus config device get " + HostShell.quote(vmHandle) + " eth0 hwaddr").trim();
        assertThat(mainMac).as("step 2f3: the main card's pinned address").matches("[0-9a-f:]{17}");
        host("incus config device set " + HostShell.quote(vmHandle) + " " + vmCard.bridge() + " hwaddr=" + mainMac);
        String sameMacLinks = quietly(vmHandle, "sleep 3; ip -o link show | cut -d' ' -f2; ls /etc/systemd/network");
        try {
            Row managing = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(network, vm));
            managing.set(NetworkMemberModel.MANAGES_CARD, true);
            Throwable sameMac = catchThrowable(() -> Models.get(NetworkMemberModel.class).save(managing));
            assertThat(sameMac).as("step 2f3: refused").isInstanceOf(Violations.class);
            String saidMac = MicrocopyText.say(((Violations) sameMac).all().getFirst().message());
            System.out.println("=== step 2f3: " + saidMac);
            assertThat(saidMac).as("step 2f3: THE ASSERTION, a card at the main card's address is refused in words")
                .contains("carries the hardware address of its main card").contains("nothing was changed");
            assertThat(quietly(vmHandle, "ip -o link show | cut -d' ' -f2; ls /etc/systemd/network"))
                .as("step 2f3: nothing written").isEqualTo(sameMacLinks).doesNotContain("hohenheim-");
        } finally {
            host("incus config device unset " + HostShell.quote(vmHandle) + " " + vmCard.bridge() + " hwaddr");
        }
        Poll.until("the card is back at an address of its own", Duration.ofSeconds(30), STEP, () -> {
            String fresh = host("incus config get " + HostShell.quote(vmHandle) + " volatile." + vmCard.bridge()
                + ".hwaddr").trim();
            return !fresh.isEmpty() && !fresh.equalsIgnoreCase(mainMac)
                && quietly(vmHandle, "ip -o link show").contains(fresh.toLowerCase(Locale.ROOT));
        });
        Row managed = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(network, vm));
        managed.set(NetworkMemberModel.MANAGES_CARD, true);
        Models.get(NetworkMemberModel.class).save(managed);
        Row takenOver = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(network, vm));
        assertThat(List.of((Object) takenOver.get(NetworkMemberModel.CARD_BY_HAND),
            takenOver.get(NetworkMemberModel.MANAGES_CARD))).as("step 2f3: THE ASSERTION, managed on its opt-in")
            .containsExactly(false, true);
        state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
        NetworkCard handCard = state.cardOf(Objects.requireNonNull(state.memberOf(vm)));
        assertThat(quietly(vmHandle, "ip -o -4 addr show " + vmName)).as("step 2f3: its card named and up")
            .contains(handCard.address() + "/" + handCard.prefixLength());
        Models.get(NetworkMemberModel.class).delete(takenOver);

        // 2g. An older membership, as the live servers hold one: its device carries no name (eth1 inside) and a hand
        //     configuration inside names eth1. A deploy and a name changing on its network leave its device and every
        //     file of its guest byte for byte as they were, and its hand eth1 keeps its address.
        int old = app("dbn2b-old", incus, "debian/13");
        service.deploy(old);
        String oldHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, old);
        join(network, old, false);
        state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
        NetworkCard oldCard = state.cardOf(Objects.requireNonNull(state.memberOf(old)));
        String oldAddress = oldCard.address() + "/" + oldCard.prefixLength();
        Models.get(NetworkMemberModel.class).find().where(NetworkMemberModel.NETWORK_ID.eq(network))
            .where(NetworkMemberModel.INSTANCE_ID.eq(old)).assign(NetworkMemberModel.MANAGES_CARD, false).updateAll();
        host("incus config device unset " + HostShell.quote(oldHandle) + " " + state.bridge() + " name");
        quietly(oldHandle, "rm -f /etc/systemd/network/hohenheim-*; printf '[Match]\\nName=eth1\\n\\n[Network]\\n"
            + "Address=" + oldAddress + "\\n' > /etc/systemd/network/10-eth1.network; networkctl reload");
        Poll.until("the older card's hand configuration takes eth1", Duration.ofMinutes(1), STEP,
            () -> quietly(oldHandle, "ip -o -4 addr show eth1").contains(oldAddress));
        String oldDevice = device(oldHandle, state.bridge());
        String oldFiles = files(oldHandle);
        System.out.println("=== step 2g: the older card -> " + oldDevice + "\n" + oldFiles);
        assertThat(oldDevice).as("step 2g: no name on its device").doesNotContain("\"name\"");
        service.deploy(old);
        Row renamed = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(network, engine));
        String engineLabel = renamed.get(NetworkMemberModel.LABEL);
        renamed.set(NetworkMemberModel.LABEL, engineLabel + "-x");
        Models.get(NetworkMemberModel.class).save(renamed);
        renamed = Objects.requireNonNull(Models.get(NetworkMemberModel.class).findPair(network, engine));
        renamed.set(NetworkMemberModel.LABEL, engineLabel);
        Models.get(NetworkMemberModel.class).save(renamed);
        assertThat(device(oldHandle, state.bridge())).as("step 2g: THE ASSERTION, its device byte for byte")
            .isEqualTo(oldDevice);
        assertThat(files(oldHandle)).as("step 2g: THE ASSERTION, its guest's files byte for byte").isEqualTo(oldFiles);
        assertThat(quietly(oldHandle, "ip -o -4 addr show eth1")).as("step 2g: its hand eth1 keeps its address")
            .contains(oldAddress);

        // 2h. A guest whose files say NetworkManager runs is refused in words before anything is attached: no row,
        //     no device, no file of Hohenheim's inside it.
        quietly(outHandle, "mkdir -p /etc/systemd/system/multi-user.target.wants && ln -sf /dev/null"
            + " /etc/systemd/system/multi-user.target.wants/NetworkManager.service");
        String outFiles = files(outHandle);
        Throwable refused = catchThrowable(() -> join(network, out, false));
        assertThat(refused).as("step 2h: refused").isInstanceOf(Violations.class);
        String said = MicrocopyText.say(((Violations) refused).all().getFirst().message());
        System.out.println("=== step 2h: " + said);
        assertThat(said).as("step 2h: THE ASSERTION, in words").contains("it runs NetworkManager")
            .contains("nothing was attached");
        assertThat(Models.get(NetworkMemberModel.class).findPair(network, out)).as("step 2h: no row").isNull();
        assertThat(host("incus config device show " + HostShell.quote(outHandle))).as("step 2h: no device")
            .doesNotContain(state.bridge());
        assertThat(files(outHandle)).as("step 2h: no file of it").isEqualTo(outFiles);
        assertThat(quietly(outHandle, "ls /etc/systemd/network /etc/network/interfaces.d 2>/dev/null; echo; grep -c"
            + " HOHENHEIM /etc/hosts || true").trim()).as("step 2h: nothing of Hohenheim's inside")
            .doesNotContain("hohenheim-").endsWith("0");

        // 3. A container off the network: the name answers nothing and the address no port.
        assertThat(quietly(outHandle, "nslookup " + shopName + " 2>/dev/null; true"))
            .as("step 3: no name off the network").doesNotContain(member.address());
        assertThat(quietly(outHandle, "nc -z -w 3 " + member.address() + " 27017 && echo OPEN || echo SHUT").trim())
            .as("step 3: no port off the network").endsWith("SHUT");

        // 4. The local network: the engine is published on the machine's loopback alone, and this controller, on the
        //    local network, reaches neither that port nor the native one on the machine's address.
        String published = host("docker port " + HostShell.quote(engineHandle) + " 27017");
        System.out.println("=== step 4: published -> " + published.trim());
        assertThat(published.trim()).as("step 4: on the loopback alone").startsWith("127.0.0.1:")
            .doesNotContain("0.0.0.0");
        String first = published.trim().lines().findFirst().orElse("");
        int hostPort = Integer.parseInt(first.substring(first.lastIndexOf(':') + 1).trim());
        assertThat(answers(machine, hostPort)).as("step 4: the published port from the local network").isFalse();
        assertThat(answers(machine, 27017)).as("step 4: the native port from the local network").isFalse();

        // 5. Taken off the network, it is reached by nothing there at once, without a restart.
        Models.get(NetworkMemberModel.class).delete(Objects.requireNonNull(
            Models.get(NetworkMemberModel.class).findPair(network, engine)));
        assertThat(quietly(ctHandle, "nc -z -w 3 " + member.address() + " 27017 && echo OPEN || echo SHUT").trim())
            .as("step 5: off the network").endsWith("SHUT");

        // 5b. On it again, at once and without a restart, then its database to the trash: the engine's stopped
        //     container loses its card at once, so the address is free and nothing of it is on the network;
        //     restored, it is on none.
        join(network, engine, false);
        String rejoined = Objects.requireNonNull(OwnNetworks.stateOf(Models.get(NetworkModel.class)
            .findById(network)).memberOf(engine)).address();
        Poll.until("the container reaches the database again", Duration.ofMinutes(1), STEP,
            () -> quietly(ctHandle, "nc -z -w 3 " + rejoined + " 27017 && echo OPEN || echo SHUT").trim()
                .endsWith("OPEN"));
        Models.get(DatabaseModel.class).delete(Objects.requireNonNull(Models.get(DatabaseModel.class)
            .findByName(DATABASE)));
        String cards = host("docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}} {{end}}' "
            + HostShell.quote(engineHandle));
        System.out.println("=== step 5b: the trashed engine's networks -> " + cards.trim());
        assertThat(cards).as("step 5b: THE ASSERTION, its card taken off its kept container")
            .doesNotContain(state.dockerNetwork());
        Row trashed = Objects.requireNonNull(StoredRows.byId(Models.get(DatabaseModel.class),
            database.get(DatabaseModel.ID)));
        assertThat((Object) trashed.get(DatabaseModel.LEFT_NETWORKS)).as("step 5b: it says the network it left")
            .isEqualTo(NETWORK);
        DatabaseModel.SOFT_DELETE.restore(trashed);
        // 6. Taken down: the apps, the database and the network go, and nothing of them stays on the machine.
        for (int each : List.copyOf(made)) service.destroy(each);
        made.clear();
        new DatabaseService().destroy(DATABASE, true);
        Models.get(NetworkModel.class).delete(Models.get(NetworkModel.class).findById(network));
        String left = host("incus network list -f csv -c n | grep -c '^" + state.bridge() + "$';"
            + " docker network ls --format '{{.Name}}' | grep -c '^" + state.dockerNetwork() + "$';"
            + " docker ps -a --format '{{.Names}}' | grep -c '^" + engineHandle + "$'; true");
        assertThat(left.replaceAll("\\s+", " ").trim()).as("step 6: nothing of it stays").isEqualTo("0 0 0");
    }

    private static int network(int server) {
        Row row = Models.get(NetworkModel.class).createEmptyRow();
        row.set(NetworkModel.SERVER_ID, server);
        row.set(NetworkModel.NAME, NETWORK);
        row.set(NetworkModel.WAY_OUT, NetworkWayOut.SERVER.token());
        Models.get(NetworkModel.class).save(row);
        return row.get(NetworkModel.ID);
    }

    /** Puts an app on the network as network_app_set without a name does: named after it. */
    private static void join(int network, int app, boolean takesWayOut) {
        Row row = Models.get(NetworkMemberModel.class).createEmptyRow();
        row.set(NetworkMemberModel.NETWORK_ID, network);
        row.set(NetworkMemberModel.INSTANCE_ID, app);
        row.set(NetworkMemberModel.TAKES_WAY_OUT, takesWayOut);
        Models.get(NetworkMemberModel.class).save(row);
    }

    private static int app(String name, int server, String image) {
        return app(name, server, new LinkedHashMap<>(Map.of("image", image)));
    }

    private static int app(String name, int server, Map<String, Object> settings) {
        return app(name, server, settings, SystemContainerKind.ID.toString());
    }

    private static int app(String name, int server, Map<String, Object> settings, String kind) {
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

    /**
     * Sends a mongod a ping over its wire protocol from inside a guest, with nothing but bash, and answers what came
     * back in hex: a mongosh's ping, without a client installed.
     *
     * AIDEV-NOTE: cat, never head -c: the connection stays open, and a head the timeout ends printed nothing
     * (measured on daystrom).
     */
    private static @NonNull String mongoPing(@NonNull String handle, @NonNull String name) {
        byte[] admin = "admin".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer document = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
        document.putInt(30).put((byte) 0x10).put("ping".getBytes(StandardCharsets.US_ASCII)).put((byte) 0).putInt(1)
            .put((byte) 0x02).put("$db".getBytes(StandardCharsets.US_ASCII)).put((byte) 0).putInt(admin.length + 1)
            .put(admin).put((byte) 0).put((byte) 0);
        ByteBuffer message = ByteBuffer.allocate(51).order(ByteOrder.LITTLE_ENDIAN);
        message.putInt(51).putInt(1).putInt(0).putInt(2013).putInt(0).put((byte) 0).put(document.array());
        StringBuilder bytes = new StringBuilder();
        for (byte each : message.array()) {
            bytes.append(String.format("\\x%02x", each & 0xff));
        }
        return quietly(handle, "bash -c " + HostShell.quote("exec 3<>/dev/tcp/" + name + "/27017 && printf '"
            + bytes + "' >&3 && timeout 3 cat <&3 | od -An -tx1 | tr -d ' \\n'"));
    }

    /** @return whether a TCP connection to that address and port is taken within three seconds */
    private static boolean answers(@NonNull String address, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 3000);
            return true;
        } catch (IOException refused) {
            return false;
        }
    }

    /** A shell line in the engine's network namespace, run by the machine: the engine holds no ping of its own. */
    private static String engineNet(String handle, String command) {
        return host("nsenter -n -t \"$(docker inspect -f '{{.State.Pid}}' " + HostShell.quote(handle)
            + ")\" sh -c " + HostShell.quote(command)).trim();
    }

    /** @return the guest's own network and resolver files, none of Hohenheim's, each with its link or sha256 */
    private static @NonNull String files(@NonNull String handle) {
        return quietly(handle, "for f in /etc/resolv.conf /etc/hosts /etc/nsswitch.conf /etc/systemd/network/*"
            + " /etc/network/interfaces /etc/network/interfaces.d/*; do [ -e \"$f\" ] || [ -L \"$f\" ] || continue;"
            + " case \"$f\" in */hohenheim-*|*/00-hohenheim-*) continue;; esac;"
            + " printf '%s ' \"$f\"; if [ -L \"$f\" ]; then readlink \"$f\"; else sha256sum < \"$f\"; fi; done");
    }

    /** @return one device of an instance as the daemon holds it, its keys sorted */
    private static @NonNull String device(@NonNull String handle, @NonNull String name) {
        return host("incus query /1.0/instances/" + HostShell.quote(handle) + " | python3 -c " + HostShell.quote(
            "import json, sys; print(json.dumps(json.load(sys.stdin)['devices'].get(sys.argv[1]), sort_keys=True))")
            + " " + HostShell.quote(name)).trim();
    }

    private static @NonNull String quietly(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException notReady) {
            return "";
        }
    }

    private static String host(String command) {
        try {
            return remote.hostCommand(command);
        } catch (IOException failed) {
            throw new AssertionError(command, failed);
        }
    }
}
