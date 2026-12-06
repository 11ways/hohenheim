package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NetworkMemberModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.network.NetworkWayOut;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.EngineHost;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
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

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A managed MongoDB on a network of one's own on the REAL Incus and Docker daemons of one machine: its engine joins
 * beside its own connection, an Incus system container on the network connects to it by name on its native port and
 * runs a query with the database's own user, the engine sends to the network's members alone, a guest at the way-in
 * address reaches it only once it is reached over the VPN, a container off the network reaches it neither by name nor
 * by address, the local network reaches no port of it, its engine still opens nothing itself, taken off the network
 * it is reached by nothing there at once, and trashed its kept container loses its card.
 *
 * AIDEV-NOTE: mongo 4.4, the last line without AVX: mongod 5.0 and later dies of SIGILL on daystrom's CPU
 * (AppMoveWithDatabasesLiveTest). The names are answered by this controller's inside listener, as in
 * OwnNetworkLiveTest; every record made carries the dbn1b- prefix and teardown removes it all.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus and Docker host; runs only when asked for by class
class DatabaseOnNetworkLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String INCUS = "live-dbn1b-incus";
    private static final String DOCKER = "live-dbn1b-docker";
    private static final String NETWORK = "dbn1b-lab";
    private static final String DATABASE = "dbn1b-shop";
    private static final String MONGO_IMAGE = "mongo:4.4";
    private static final int INSIDE_PORT = 15356;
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
            enrolledFingerprint = remote.enrollThroughProduct(INCUS, "hohenheim-live-dbn1");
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
    void aGuestOnTheNetworkReachesTheDatabaseByNameAndNothingElseDoes() {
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
        String password = "dbn1b-pw-" + System.nanoTime();
        int network = network(incus);

        // 1. The database is made on the machine's Docker and joins by the engine serving it, beside its own
        //    connection; restarted, its engine carries its card at its row's address, and it still opens nothing
        //    itself: nothing leaves from inside it.
        new DatabaseService().create(DATABASE, ManagedDatabase.Engine.MONGO, MONGO_IMAGE, "appuser", password,
            "appdb", true, DOCKER, ResourceLimits.none(), DatabaseModel.PLACEMENT_DEDICATED);
        Row database = Objects.requireNonNull(Models.get(DatabaseModel.class).findByName(DATABASE));
        int engine = Objects.requireNonNull(DatabaseInstances.owned(database.get(DatabaseModel.ID)),
            "step 1: its engine").get(InstanceModel.ID);
        join(network, engine, false);
        DatabaseInstances.restart(EngineHost.dedicated(database), DeployTrigger.MANUAL);
        OwnNetworkState state = OwnNetworks.stateOf(Models.get(NetworkModel.class).findById(network));
        OwnNetworkState.Member member = Objects.requireNonNull(state.memberOf(engine));
        String engineHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, engine);
        String shopName = state.nameOf(member);
        assertThat(host("docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}={{$v.IPAddress}} "
            + "{{end}}' " + HostShell.quote(engineHandle))).as("step 1: its card at its row's address")
            .contains(state.dockerNetwork() + "=" + member.address());
        assertThat(engineNet(engineHandle, "ping -c1 -W2 1.1.1.1 >/dev/null 2>&1 && echo REACH || echo NOPE"))
            .as("step 1: nothing leaves from inside it").endsWith("NOPE");

        // 2. A system container on the network finds it by name and runs a query with the database's own user.
        int ct = app("dbn1b-ct", incus);
        int out = app("dbn1b-out", incus);
        join(network, ct, true);
        service.deploy(ct);
        service.deploy(out);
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

        // 2b. (DBN1b) The engine sends to the network's members alone: it reaches the container on it, never the
        //     server's name server on its own bridge, which every app there asks; the kernel holds both rules.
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

        // 2c. (DBN1b) The way in is no member: a guest at the way-in address, as the VPN's routing app sits, reaches
        //     the container on the network but not the database; once the database is reached over the VPN, it does.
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

        // 5b. (DBN1b) On it again, then its database to the trash: the engine's stopped container loses its card at
        //     once, so the address is free and nothing of it is on the network; restored, it is on none.
        join(network, engine, false);
        DatabaseInstances.restart(EngineHost.dedicated(database), DeployTrigger.MANUAL);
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
        for (int each : List.of(ct, out)) service.destroy(each);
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

    private static void join(int network, int app, boolean takesWayOut) {
        Row row = Models.get(NetworkMemberModel.class).createEmptyRow();
        row.set(NetworkMemberModel.NETWORK_ID, network);
        row.set(NetworkMemberModel.INSTANCE_ID, app);
        row.set(NetworkMemberModel.TAKES_WAY_OUT, takesWayOut);
        Models.get(NetworkMemberModel.class).save(row);
    }

    private static int app(String name, int server) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, SystemContainerKind.ID.toString());
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine/3.22")));
        row.set(InstanceModel.HOST_ID, server);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        made.add(id);
        return id;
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

    private static String quietly(String handle, String command) {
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
