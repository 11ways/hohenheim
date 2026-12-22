package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.GuestNetworkMode;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.GuestNameServerModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.cms.LocalNetworkParts;
import be.elevenways.hohenheim.server.cms.OwnNetworkNameParts;
import be.elevenways.hohenheim.server.dns.DnsAudience;
import be.elevenways.hohenheim.server.dns.DnsForwarder;
import be.elevenways.hohenheim.server.dns.DnsResponder;
import be.elevenways.hohenheim.server.dns.DnsServer;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.network.GuestNameServers;
import be.elevenways.hohenheim.server.network.LocalNetworkListener;
import be.elevenways.hohenheim.server.network.LocalNetworkNames;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.server.network.OwnNetworkMachine;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.proxy.SiteDispatcher;
import be.elevenways.hohenheim.server.runtime.GuestCardOutcome;
import be.elevenways.hohenheim.server.runtime.GuestNameServerSupport;
import be.elevenways.hohenheim.server.runtime.GuestResolver;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.DnsFixtures;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeIncusSocket;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastLog;
import be.elevenways.protoblast.common.util.Cleanups;
import be.elevenways.protoblast.testsupport.thread.ThreadWaits;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.junit.jupiter.api.Test;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Flags;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.SOARecord;
import org.xbill.DNS.Section;
import org.xbill.DNS.Type;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A server's local network and the names Hohenheim answers on it (board FO162 screens 1 and 3): the record a
 * {@code lan_parent} makes, off and silent until switched on; then one listener at the network's address answering
 * the sites this server's proxy serves, its apps and the names added by hand, to senders of the range alone, every
 * other name forwarded to the name servers given and cached; a public record answering differently inside says so
 * on its zone; switched off, the listener and the apps' private rows go.
 *
 * AIDEV-NOTE: the network is read through the one reader from a fake shell answering the server's kernel on loopback
 * (127.0.0.0/30, the server at 127.0.0.1, the router 127.0.0.2), counting every read; the log lines of the local
 * networks are counted through the log sink. The loop rule refuses every loopback resolver, and a fake upstream can
 * live on no other address (127.0.0.3 here, a name server of the network itself): those steps write the list past the
 * hooks. The clock is moved past a backoff with {@code Now.setOffset}, never waited out.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class LocalNetworkNamesJourneyTest extends HohenheimTestBase {

    private static final String PREFIX = "n1ln-";
    private static final String ZONE = "n1ln-world.test";

    @Test
    void aLocalNetworkAnswersItsOwnNamesToItsOwnMachinesOnceSwitchedOn() throws Exception {
        Cleanups cleanUp = new Cleanups();
        try (FakeIncusSocket incus = FakeIncusSocket.start()) {
            Integer proxyPort = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Proxy.HTTP_PORT);
            ProxyServer previousProxy = ServerMain.getProxyServer();
            cleanUp.add(() -> {
                Now.setOffset(Duration.ZERO);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTP_PORT, proxyPort);
                LocalNetworkListener.setForwarding(DnsForwarder.TIMEOUT_PER_SERVER, 53,
                    LocalNetworkListener.FORWARDS_IN_FLIGHT);
            });
            // The server's kernel as the fake shell answers it (LocalNetworkWorld): n1test0 holds 127.0.0.1 in
            // 127.0.0.0/30, the router at 127.0.0.2; every read counted, and silent on demand; the name service on a
            // free port, given back with the server when the world closes.
            LocalNetworkWorld world = LocalNetworkWorld.open();
            cleanUp.add(world::close);
            // Every log line of the local networks, counted; every line still printed.
            List<String> said = new CopyOnWriteArrayList<>();
            BlastLog.LogSink sinkBefore = BlastLog.getLogSink();
            BlastLog.setLogSink(args -> {
                if (args.length > 0 && String.valueOf(args[0]).startsWith("LOCAL NETWORK")) {
                    said.add(String.valueOf(args[0]));
                }
                if (sinkBefore != null) {
                    sinkBefore.log(args);
                } else {
                    System.out.println(BlastLog.createArgString(args));
                }
            });
            cleanUp.add(() -> BlastLog.setLogSink(sinkBefore));
            int free = world.port();
            int serverId = world.server(PREFIX + "kumulus", incus.url());
            Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
            assertThat(Models.get(LocalNetworkModel.class).findOfServer(serverId))
                .as("step 0: a server without a lan_parent has no local network").isNull();

            // 1. The server is given its lan_parent: its local network is made with it, names off, nothing read.
            server.set(HostModel.LAN_PARENT, LocalNetworkWorld.PARENT);
            Models.get(HostModel.class).save(server);
            Row network = Objects.requireNonNull(Models.get(LocalNetworkModel.class).findOfServer(serverId),
                "step 1: the record appears with its lan_parent");
            int id = network.get(LocalNetworkModel.ID);
            assertThat((Boolean) network.get(LocalNetworkModel.NAMES_ON)).as("step 1: names are off").isFalse();
            assertThat(adminGet("/admin/" + HohenheimSlugs.HOSTS + "/" + serverId + "/page/overview").body())
                .as("step 1: the first row of the server's Networks card").contains("data-hh-server-local-network");

            // 2. Rulings 5 and 1a: off is inert. Five minutes of the task: no host command, no write, no log line;
            //    nothing listens, the private zone holds no row of it, the address is free.
            LocalNetworks.keep();
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(LocalNetworkModel.class)
                .getResolvedDatasource());
            int saidBefore = said.size();
            DatasourceProbe.Statements minutes;
            try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                minutes = probe.statementsOf(() -> {
                    for (int minute = 0; minute < 5; minute++) {
                        LocalNetworks.keep();
                    }
                });
            }
            assertThat(world.hostReads()).as("step 2: no host command").isZero();
            assertThat(writesIn(minutes)).as("step 2: no write").isEmpty();
            assertThat(said.size()).as("step 2: no log line").isEqualTo(saidBefore);
            assertThat(LocalNetworkListener.answering()).as("step 2: no network answers").doesNotContainKey(id);
            assertThat(LocalNetworkListener.boundPort(id)).as("step 2: no listener").isEqualTo(-1);
            assertThat(appRows(id)).as("step 2: no row in the private zone").isEmpty();
            try (DatagramSocket taken = new DatagramSocket(new InetSocketAddress("127.0.0.1", free))) {
                assertThat(taken.isBound()).as("step 2: no socket holds the address").isTrue();
            }

            // 2b. Ruling 1b: the page reads the network on demand, once while the read stands.
            String pageUrl = "/admin/" + HohenheimSlugs.LOCAL_NETWORKS + "/" + id + "/page/"
                + HohenheimSlugs.Tab.SUMMARY;
            adminGet(pageUrl);
            assertThat(world.hostReads()).as("step 2b: the first opening reads the server").isOne();
            assertThat(List.of((String) network(id).get(LocalNetworkModel.RANGE),
                    (String) network(id).get(LocalNetworkModel.ADDRESS),
                    (String) network(id).get(LocalNetworkModel.GATEWAY)))
                .as("step 2b: read from the kernel").containsExactly("127.0.0.0/30", "127.0.0.1", "127.0.0.2");
            adminGet(pageUrl);
            assertThat(world.hostReads()).as("step 2b: a second opening within the hour reads nothing").isOne();

            // 3. A site this server's proxy answers, a public record for it, and an app on the network; a disabled
            //    site and a site whose app runs on another machine beside them.
            Row site = ProxyTestSupport.setupSite("hohenheim:static", PREFIX + "shop", PREFIX + "shop",
                Map.of("root_path", "/tmp"));
            cleanUp.add(() -> HardDeletes.row(Models.get(SiteModel.class), site));
            ProxyTestSupport.addDomain(site, "shop." + ZONE, SiteDomainModel.MATCH_EXACT, null, false);
            ProxyTestSupport.addDomain(site, "^re[0-9]+\\." + ZONE.replace(".", "\\.") + "$",
                SiteDomainModel.MATCH_REGEX, null, false);
            Row off = ProxyTestSupport.setupSite("hohenheim:static", PREFIX + "off", PREFIX + "off",
                Map.of("root_path", "/tmp"));
            cleanUp.add(() -> HardDeletes.row(Models.get(SiteModel.class), off));
            ProxyTestSupport.addDomain(off, "off." + ZONE, SiteDomainModel.MATCH_EXACT, null, false);
            Row disabled = Objects.requireNonNull(Models.get(SiteModel.class).findById(off.get(SiteModel.ID)));
            disabled.set(SiteModel.ENABLED, false);
            Models.get(SiteModel.class).save(disabled);
            int elsewhere = HostFixtures.admittedIncusHost(PREFIX + "feeny");
            cleanUp.add(() -> HostFixtures.remove(elsewhere));
            Models.get(HostModel.class).find().where(HostModel.ID.eq(elsewhere))
                .assign(HostModel.INCUS_URL, "https://127.0.0.9:8443").bypassBehaviours().updateAll();
            int farApp = bareApp(cleanUp, elsewhere, "far");
            Row farSite = ProxyTestSupport.setupInstanceSite(PREFIX + "farsite", PREFIX + "farsite", farApp);
            cleanUp.add(() -> HardDeletes.row(Models.get(SiteModel.class), farSite));
            ProxyTestSupport.addDomain(farSite, "far." + ZONE, SiteDomainModel.MATCH_EXACT, null, false);
            int zone = DnsFixtures.createZone(ZONE);
            cleanUp.add(() -> HardDeletes.byId(Models.get(DnsZoneModel.class), zone));
            int publicRecord = DnsFixtures.record(zone, "shop", "A", "203.0.113.10");
            DnsZoneStore.INSTANCE.reload();
            ProxyServer proxy = ProxyTestSupport.startProxy();
            ServerMain.adoptProxyServer(proxy);
            cleanUp.add(() -> {
                ServerMain.adoptProxyServer(previousProxy);
                proxy.stop();
            });
            int app = app(cleanUp, incus, serverId, "web", "127.0.0.2");
            String ending = PrivateNames.ending();
            String appName = OwnNetworks.labelOf(PREFIX + "web") + ".local." + ending;

            // 3b. Ruling 2: no network may newly take the label local; one that held it stays writable, and names
            //     are not switched on beside it.
            OwnNetworks.overrideForTest(new InertMachine());
            cleanUp.add(() -> OwnNetworks.overrideForTest(null));
            assertThat(violation(() -> network(serverId, "local"))).as("step 3b: a new network named local")
                .isEqualTo("A network cannot be named local: that name is kept for the apps on a server's local"
                    + " network");
            int held = network(serverId, PREFIX + "old");
            cleanUp.add(() -> HardDeletes.byId(Models.get(NetworkModel.class), held));
            Models.get(NetworkModel.class).find().where(NetworkModel.ID.eq(held))
                .assign(NetworkModel.NAME, "local").assign(NetworkModel.LABEL, "local").bypassBehaviours()
                .updateAll();
            Row kept = Objects.requireNonNull(Models.get(NetworkModel.class).findById(held));
            kept.set(NetworkModel.NAME, "Local");
            Models.get(NetworkModel.class).save(kept);
            assertThat((String) Models.get(NetworkModel.class).findById(held).get(NetworkModel.NAME))
                .as("step 3b: the network that held the label saves").isEqualTo("Local");
            assertThat(violation(() -> answer(network(id), "192.0.2.53"))).as("step 3b: names beside it")
                .isEqualTo("The network Local is labelled local, so its names would answer for the apps on this"
                    + " local network: rename it first");
            HardDeletes.byId(Models.get(NetworkModel.class), held);

            // 4. The resolver list refuses a loop: one of this server's own addresses.
            assertThat(violation(() -> answer(network(id), "127.0.0.1"))).as("step 4: a loop is refused in words")
                .isEqualTo("127.0.0.1 is an address of " + PREFIX + "kumulus itself: asking it would ask this name"
                    + " server again");

            // 5. Ruling 1d and the half-bound listener: another program holds the port over TCP, so the switch-on
            //    binds nothing. Said once on the page and once in the log, UDP let go, retried after its backoff.
            int saidAt5 = said.size();
            try (ServerSocket heldTcp = new ServerSocket()) {
                heldTcp.bind(new InetSocketAddress("127.0.0.1", free));
                answer(network(id), "192.0.2.53");
                assertThat(LocalNetworkListener.boundPort(id)).as("step 5: nothing listens").isEqualTo(-1);
                assertThat(LocalNetworkListener.failureOf(id)).as("step 5: why is kept for the page").isNotNull();
                assertThat(adminGet(pageUrl).body()).as("step 5: the page says it")
                    .contains("data-hh-local-network-bind-failure");
                try (DatagramSocket udp = new DatagramSocket(new InetSocketAddress("127.0.0.1", free))) {
                    assertThat(udp.isBound()).as("step 5: the UDP half was let go").isTrue();
                }
                for (int minute = 0; minute < 3; minute++) {
                    LocalNetworks.keep();
                }
                // The page read the guest of web once, which the fake daemon serves no files of: said once.
                assertThat(said.subList(saidAt5, said.size())).as("step 5: one line for the refused bind, one for"
                    + " the guest the page could not read").containsExactly("LOCAL NETWORK: nothing could listen on",
                    "LOCAL NETWORK: where");
            }
            Now.setOffset(Duration.ofMinutes(2));
            LocalNetworks.keep();
            Now.setOffset(Duration.ZERO);
            assertThat(LocalNetworkListener.boundPort(id)).as("step 5: past the backoff it binds").isEqualTo(free);
            assertThat(said.subList(saidAt5, said.size())).as("step 5: and says so once")
                .containsExactly("LOCAL NETWORK: nothing could listen on", "LOCAL NETWORK: where",
                    "LOCAL NETWORK: names are answered again on");
            assertThat(appRows(id)).as("step 5: the app is named in the private zone")
                .extracting(row -> (String) row.get(DnsRecordModel.VALUE)).containsExactly("127.0.0.2");

            // 5b. Ruling 1c: names on, the task reads every minute and writes nothing while no fact changed.
            int readsAt5b = world.hostReads();
            DatasourceProbe.Statements followed;
            try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                followed = probe.statementsOf(() -> {
                    for (int minute = 0; minute < 3; minute++) {
                        LocalNetworks.keep();
                    }
                });
            }
            assertThat(world.hostReads() - readsAt5b).as("step 5b: one read a minute").isEqualTo(3);
            assertThat(writesIn(followed)).as("step 5b: no write of the network itself")
                .noneMatch(sql -> sql.contains("local_networks"));

            // 5c. Ruling 1d: the server falls silent: one line, one read until the backoff ends, the page says so;
            //     it answers again: one line.
            world.silent(true);
            int saidAt5c = said.size();
            int readsAt5c = world.hostReads();
            for (int minute = 0; minute < 3; minute++) {
                LocalNetworks.keep();
            }
            assertThat(world.hostReads() - readsAt5c).as("step 5c: the backoff holds the next reads").isOne();
            assertThat(adminGet(pageUrl).body()).as("step 5c: the page says it")
                .contains(PREFIX + "kumulus did not answer when its network was read");
            world.silent(false);
            Now.setOffset(Duration.ofMinutes(2));
            LocalNetworks.keep();
            Now.setOffset(Duration.ZERO);
            assertThat(said.subList(saidAt5c, said.size())).as("step 5c: one line each way")
                .containsExactly("LOCAL NETWORK: the network of", "LOCAL NETWORK: the network of");
            assertThat(LocalNetworks.readFailureOf(id)).as("step 5c: answered again").isNull();

            // 6. A name added by hand; one already answered is refused in words; the tool adds one the same way and
            //    refuses a tenant (ruling 5c).
            addName(network(id), "nas", "127.0.0.3");
            assertThat(violation(() -> addName(network(id), appName, "127.0.0.9"))).as("step 6: an app's name")
                .isEqualTo(appName + " is already the name of an app on this network");
            assertThat(violation(() -> addName(network(id), "shop." + ZONE, "127.0.0.9"))).as("step 6: a site's")
                .isEqualTo("shop." + ZONE + " is already answered here for a site on this server");
            assertThat(violation(() -> addName(network(id), "nas", "127.0.0.9"))).as("step 6: one added already")
                .isEqualTo("nas.local." + ending + " is already added to this network");
            URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
            McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            String code = McpCalls.code(LocalNetworkModel.MODEL_ID, id, TenantConduits.operator());
            McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser()
                .get(UserModel.ID), "Test Admin");
            McpHttpSession.Answer added = admin.call("local_network_name_set", Map.of("local_network", code,
                "name", "viatool", "address", "127.0.0.2"));
            assertThat(added.error()).as("step 6: the operator's tool adds a name: " + added.text()).isFalse();
            UUID tenantId = ApiSupport.user(PREFIX + "tenant@n1ln.test", PREFIX + "Tenant");
            McpHttpSession tenant = McpCalls.presetSession(mcp, endpoint, tenantId, PREFIX + "Tenant");
            assertThat(tenant.call("local_network_set", Map.of("code", code, "names_on", false)).error())
                .as("step 6: a tenant may not switch it").isTrue();
            assertThat(tenant.call("local_network_name_set", Map.of("local_network", code, "name", "mine",
                "address", "127.0.0.2")).error()).as("step 6: nor add a name").isTrue();
            assertThat(Boolean.TRUE.equals(network(id).get(LocalNetworkModel.NAMES_ON))).as("step 6: still on")
                .isTrue();

            // 6b. One taken-check across the inside zone: a local network's whole name and a name added to a network
            //     of one's own land in it alike, so each is refused where the other was added first, in words naming
            //     where; the network of one's own is a row alone here (InertMachine).
            int office = network(serverId, PREFIX + "office");
            cleanUp.add(() -> HardDeletes.byId(Models.get(NetworkModel.class), office));
            Row officeRow = Objects.requireNonNull(Models.get(NetworkModel.class).findById(office));
            String officeZone = officeRow.get(NetworkModel.LABEL) + "." + ending;
            addOwnName(officeRow, "printer", "10.10.10.5");
            assertThat(violation(() -> addName(network(id), "printer." + officeZone, "127.0.0.3")))
                .as("step 6b: THE ASSERTION, the local network's whole name after the network's added one")
                .isEqualTo("printer." + officeZone + " is already a name added to network " + PREFIX + "office");
            addName(network(id), "scanner." + officeZone, "127.0.0.3");
            assertThat(violation(() -> addOwnName(officeRow, "scanner", "10.10.10.6")))
                .as("step 6b: THE ASSERTION, the network's added name after the local network's whole one")
                .isEqualTo("scanner." + officeZone + " is already a name added to the local network of " + PREFIX
                    + "kumulus");
            // 6b'. Two writers add one whole name at once through both kinds, each a plain save: the local network's
            //      holds the added names' lease (on SQLite its write transaction) from its check to its commit, so the
            //      network's save, begun between that check and its insert, waits for it and is refused in the check's
            //      words; one row stands.
            String raced = "fax." + officeZone;
            AtomicReference<Thread> rivalThread = new AtomicReference<>();
            AtomicReference<CompletableFuture<String>> rival = new AtomicReference<>();
            Runnable rivalSave = ExecutionContext.wrap(() -> Models.get(NetworkNameModel.class)
                .save(nameRow(null, office, "fax", "10.10.10.7")));
            boolean[] rivalWaited = {false};
            try (DatasourceProbe.Armed race = probe.beforeNextPrepare(sql -> sql.startsWith("INSERT")
                    && sql.contains("network_names"), () -> {
                rival.set(ThreadWaits.started("n3-rival-name", rivalThread, () -> {
                    try {
                        rivalSave.run();
                        return null;
                    } catch (Violations refused) {
                        return MicrocopyText.say(refused.all().getFirst().message());
                    }
                }));
                rivalWaited[0] = ThreadWaits.blocked(rivalThread.get(), Duration.ofSeconds(10));
            })) {
                Models.get(NetworkNameModel.class).save(nameRow(id, null, raced, "127.0.0.3"));
                assertThat(race.fired()).as("step 6b': the rival began between the check and the insert").isTrue();
            }
            assertThat(rivalWaited[0]).as("step 6b': the rival waited for the first write").isTrue();
            assertThat(rival.get().get(30, TimeUnit.SECONDS)).as("step 6b': THE ASSERTION, the rival refused in words")
                .isEqualTo(raced + " is already a name added to the local network of " + PREFIX + "kumulus");
            assertThat(Models.get(NetworkNameModel.class).find().noCache().where(NetworkNameModel.NETWORK_ID.eq(office))
                .and(NetworkNameModel.NAME.eq("fax")).all()).as("step 6b': the rival wrote no row").isEmpty();
            Models.get(NetworkNameModel.class).find().where(NetworkNameModel.NAME.eq(raced)).delete();
            // 6c. A local network's added name is that network's to remove: the Remove of a network of one's own
            //     refuses it, and it stays.
            Row scanner = Objects.requireNonNull(Models.get(NetworkNameModel.class).find().noCache()
                .where(NetworkNameModel.NAME.eq("scanner." + officeZone)).first());
            assertThrows(DomainRefusal.class, () -> OperationPipeline.invoke(OperationRequest.of(
                    OwnNetworkNameParts.REMOVE, CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                .subjects(List.of(scanner))), "step 6c: refused");
            assertThat(Models.get(NetworkNameModel.class).findById(scanner.get(NetworkNameModel.ID)))
                .as("step 6c: the local network's name stays").isNotNull();
            Models.get(NetworkNameModel.class).delete(scanner);
            Models.get(NetworkModel.class).delete(Objects.requireNonNull(Models.get(NetworkModel.class)
                .findById(office)));

            // 7. It answers the site with the server's address, the app and the added name, over UDP and TCP.
            assertThat(addressOf(DnsFixtures.udpQuery(free, "shop." + ZONE, Type.A, false, true)))
                .as("step 7: the site, answered with the server's address").isEqualTo("127.0.0.1");
            Message appAnswer = DnsFixtures.udpQuery(free, appName, Type.A, false, true);
            assertThat(addressOf(appAnswer)).as("step 7: the app").isEqualTo("127.0.0.2");
            assertThat(appAnswer.getHeader().getFlag(Flags.AA)).as("step 7: as the authority").isTrue();
            assertThat(appAnswer.getHeader().getFlag(Flags.RA)).as("step 7: recursion offered").isTrue();
            assertThat(addressOf(DnsFixtures.tcpQuery("127.0.0.1", free, "nas.local." + ending, Type.A)))
                .as("step 7: the added name, over TCP").isEqualTo("127.0.0.3");
            assertThat(DnsFixtures.udpQuery(free, "nothing.local." + ending, Type.A, false, true).getHeader()
                .getRcode()).as("step 7: another private name is never forwarded").isEqualTo(Rcode.NXDOMAIN);

            // 8. A sender outside the range gets no answer at all.
            assertThrows(SocketTimeoutException.class, () -> askFrom("127.0.0.5", free, appName, 700),
                "step 8: nothing comes back to 127.0.0.5");

            // 9. Every other name goes to the name servers given (a fake upstream at 127.0.0.3), the second ask out of
            //    the cache; a name that does not exist too, as long as its SOA allows (ruling 4); the name server
            //    itself asking is never passed on (ruling 3).
            AtomicInteger asked = new AtomicInteger();
            InetAddress far = InetAddress.getByName("198.51.100.7");
            DnsServer upstream = DnsServer.answering(List.of(new DnsAudience.Side(
                Objects.requireNonNull(NetworkSubnets.rangeOf("127.0.0.0/8")), query -> {
                    asked.incrementAndGet();
                    Message reply = new Message(query.getHeader().getID());
                    reply.getHeader().setFlag(Flags.QR);
                    reply.addRecord(query.getQuestion(), Section.QUESTION);
                    Name name = query.getQuestion().getName();
                    if (name.toString().startsWith("gone.")) {
                        reply.getHeader().setRcode(Rcode.NXDOMAIN);
                        reply.addRecord(soa(), Section.AUTHORITY);
                    } else {
                        reply.addRecord(new ARecord(name, DClass.IN, 300, far), Section.ANSWER);
                    }
                    return new DnsResponder.Answer(reply, null);
                })));
            assertThat(upstream.startAt("the fake upstream", "127.0.0.3", 0, null, HohenheimSettings.Dns.PORT))
                .as("step 9: the fake upstream listens").isTrue();
            cleanUp.add(upstream::stop);
            LocalNetworkListener.setForwarding(Duration.ofSeconds(2), upstream.getUdpPort(),
                LocalNetworkListener.FORWARDS_IN_FLIGHT);
            resolversPastTheHooks(id, "127.0.0.3");
            assertThat(addressOf(DnsFixtures.udpQuery(free, "far.n1ln.example", Type.A, false, true)))
                .as("step 9: forwarded").isEqualTo("198.51.100.7");
            assertThat(addressOf(DnsFixtures.udpQuery(free, "far.n1ln.example", Type.A, false, true)))
                .as("step 9: again").isEqualTo("198.51.100.7");
            assertThat(asked.get()).as("step 9: the second answer came from the cache").isEqualTo(1);
            assertThat(List.of(DnsFixtures.udpQuery(free, "gone.n1ln.example", Type.A, false, true).getHeader()
                    .getRcode(), DnsFixtures.udpQuery(free, "gone.n1ln.example", Type.A, false, true).getHeader()
                    .getRcode())).as("step 9: no such name, twice").containsExactly(Rcode.NXDOMAIN, Rcode.NXDOMAIN);
            assertThat(asked.get()).as("step 9: the second no came from the cache").isEqualTo(2);
            assertThat(askFrom("127.0.0.3", free, "loop.n1ln.example", 3000).getHeader().getRcode())
                .as("step 9: the name server itself asking is never passed on").isEqualTo(Rcode.SERVFAIL);
            assertThat(addressOf(askFrom("127.0.0.3", free, appName, 3000)))
                .as("step 9: but it is answered the network's own names").isEqualTo("127.0.0.2");
            assertThat(asked.get()).as("step 9: nothing reached the upstream from it").isEqualTo(2);
            assertThat(DnsFixtures.udpQuery(free, ZONE, Type.AXFR, false, true).getHeader().getRcode())
                .as("step 9: a zone transfer is never forwarded").isEqualTo(Rcode.REFUSED);

            // 10. Forwards in flight are bounded (ruling 3): with room for one, a question while it waits answers
            //     SERVFAIL at once; a name server that never answers gives SERVFAIL within the timeout.
            CountDownLatch arrived = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            DnsServer slow = DnsServer.answering(List.of(new DnsAudience.Side(
                Objects.requireNonNull(NetworkSubnets.rangeOf("127.0.0.0/8")), query -> {
                    arrived.countDown();
                    ThreadWaits.hold(release);
                    return null;
                })));
            assertThat(slow.startAt("the slow upstream", "127.0.0.3", 0, null, HohenheimSettings.Dns.PORT))
                .as("step 10: the slow upstream listens").isTrue();
            cleanUp.add(slow::stop);
            cleanUp.add(release::countDown);
            LocalNetworkListener.setForwarding(Duration.ofSeconds(2), slow.getUdpPort(), 1);
            LocalNetworkListener.follow();
            AtomicReference<Thread> waiting = new AtomicReference<>();
            CompletableFuture<Integer> first = ThreadWaits.started("n1ln-first", waiting,
                () -> rcodeOf(free, "first.n1ln.example"));
            ThreadWaits.await(arrived, Duration.ofSeconds(5), "step 10: the first question reached the upstream");
            long started = System.nanoTime();
            assertThat(rcodeOf(free, "second.n1ln.example")).as("step 10: over the limit").isEqualTo(Rcode.SERVFAIL);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).as("step 10: at once")
                .isLessThan(Duration.ofMillis(1000));
            release.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).as("step 10: the first ends as its upstream does")
                .isEqualTo(Rcode.SERVFAIL);
            try (DatagramSocket silent = new DatagramSocket(new InetSocketAddress("127.0.0.3", 0))) {
                LocalNetworkListener.setForwarding(Duration.ofMillis(400), silent.getLocalPort(),
                    LocalNetworkListener.FORWARDS_IN_FLIGHT);
                LocalNetworkListener.follow();
                long asking = System.nanoTime();
                Message dead = DnsFixtures.udpQuery(free, "dead.n1ln.example", Type.A, false, true);
                assertThat(dead.getHeader().getRcode()).as("step 10: SERVFAIL").isEqualTo(Rcode.SERVFAIL);
                assertThat(Duration.ofNanos(System.nanoTime() - asking)).as("step 10: within the timeout")
                    .isLessThan(Duration.ofSeconds(3));
            }

            // 11. The page: facts, the app with its address, the names and why, the regex site left out in words; a
            //     disabled site and one whose app runs elsewhere are no names here (ruling 5a).
            String page = adminGet(pageUrl).body();
            assertThat(page).as("step 11: the facts").contains("127.0.0.1 to 127.0.0.2").contains("127.0.0.1")
                .contains("The router, 127.0.0.2");
            assertThat(page).as("step 11: the app on it with its address")
                .contains("data-hh-local-network-app=\"" + app + "\"").contains("127.0.0.2");
            assertThat(page).as("step 11: the names").contains("data-hh-local-network-name=\"shop." + ZONE + "\"")
                .contains("data-hh-local-network-name=\"" + appName + "\"")
                .contains("data-hh-local-network-name=\"nas.local." + ending + "\"")
                .contains("data-hh-local-network-name=\"viatool.local." + ending + "\"")
                .contains("The world gets 203.0.113.10.");
            assertThat(page).as("step 11: the regex site, in one muted line")
                .contains("Sites matched by a pattern are not names, so they are not answered here.");
            assertThat(proxy.getDispatcher().servedNamesOn("127.0.0.1").names())
                .extracting(SiteDispatcher.ServedName::hostname).as("step 11: the proxy serves the far site")
                .contains("far." + ZONE).doesNotContain("off." + ZONE);
            assertThat(page).as("step 11: neither the disabled site nor the far one is a name here")
                .doesNotContain("off." + ZONE).doesNotContain("far." + ZONE);

            // 12. Screen 3: the public record answering differently inside says so, with a link to the network.
            String records = adminGet("/admin/" + HohenheimSlugs.DNS_ZONES + "/" + zone + "/page/records").body();
            assertThat(records).as("step 12: the quiet line under shop").contains("data-hh-inside-answer")
                .contains(pageUrl).contains("it answers 127.0.0.1.");
            assertThat(publicRecord).isPositive();

            // 13. The page's read stays flat as apps and names grow.
            List<DatasourceProbe.Statements> reads = new ArrayList<>();
            for (int round = 0; round < 2; round++) {
                for (int more = 0; round == 1 && more < 2; more++) {
                    app(cleanUp, incus, serverId, "more" + more, "127.0.0.3");
                    addName(network(id), "more" + more, "10.0.0." + (more + 1));
                }
                Row read = network(id);
                Runnable names = () -> LocalNetworkNames.read(read, true);
                names.run();
                try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                    reads.add(probe.statementsOf(names));
                }
            }
            reads.get(0).requireFlat(reads.get(1), "step 13: the page's read flat as apps and names grow");

            // 13b. Where each app asks for names (screen 1's "Asks for names at", sticky sAsks): read from inside the
            //      guest when the page opens and held in memory, never written. The fake daemon serves no guest files,
            //      so the page says so of each guest and offers nothing to set, each new guest said in the log once;
            //      opening it twice writes no row, and the second opening reads and logs nothing again.
            int saidAt13b = said.size();
            String[] opened = new String[2];
            DatasourceProbe.Statements twice = probe.statementsOf(() -> {
                try {
                    opened[0] = adminGet(pageUrl).body();
                    opened[1] = adminGet(pageUrl).body();
                } catch (Exception failed) {
                    throw new IllegalStateException(failed);
                }
            });
            assertThat(opened[0]).as("step 13b: the column").contains("Asks for names at")
                .contains("Not read: its files cannot be read now.").doesNotContain("Set it to ");
            assertThat(writesIn(twice)).as("step 13b: THE ASSERTION, opening the page twice writes no row").isEmpty();
            assertThat(guestRead(app)).as("step 13b: no read is stored").isNull();
            assertThat(said.subList(saidAt13b, said.size())).as("step 13b: the two new guests said once each")
                .containsExactly("LOCAL NETWORK: where", "LOCAL NETWORK: where");

            // 13c. "Which does not answer" is one bounded question at the read: the fake upstream at 127.0.0.3
            //      answers names, nothing listens at 127.0.0.4 on that port, said within the timeout.
            LocalNetworkListener.setForwarding(Duration.ofMillis(400), upstream.getUdpPort(),
                LocalNetworkListener.FORWARDS_IN_FLIGHT);
            assertThat(GuestNameServers.answers("127.0.0.3")).as("step 13c: a name server answers there").isTrue();
            long askingSilent = System.nanoTime();
            assertThat(GuestNameServers.answers("127.0.0.4")).as("step 13c: nothing answers there").isFalse();
            assertThat(Duration.ofNanos(System.nanoTime() - askingSilent)).as("step 13c: within the timeout")
                .isLessThan(Duration.ofSeconds(2));

            // 13c'. The question goes only to this server or a network it manages (its local network, 127.0.0.0/30
            //       here): 127.0.0.3 is asked and answers; 127.0.0.4 is outside, so it is not checked from here and no
            //       question reaches it.
            Row asker = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
            try (DatagramSocket outside = new DatagramSocket(new InetSocketAddress("127.0.0.4",
                    upstream.getUdpPort()))) {
                outside.setSoTimeout(300);
                int askedBefore = asked.get();
                assertThat(GuestNameServers.noneAnswers(asker, List.of("127.0.0.4"))).as("step 13c': not checked")
                    .isFalse();
                assertThrows(SocketTimeoutException.class, () -> outside.receive(new DatagramPacket(new byte[512],
                    512)), "step 13c': THE ASSERTION, no question reached the address outside");
                assertThat(GuestNameServers.noneAnswers(asker, List.of("127.0.0.3"))).as("step 13c': it answers")
                    .isFalse();
                assertThat(asked.get()).as("step 13c': the address inside was asked").isGreaterThan(askedBefore);
            }

            // 13d. The cell, from the held reads: the server's name where a guest asks it, an address and that it
            //      does not answer with "Set it to" the server as a link in the cell, a guest whose DHCP client sets an
            //      address that answers told in sentences to change it there, offered nothing, and an address outside
            //      what this server manages not checked from here.
            int more0 = appNamed("more0");
            int more1 = appNamed("more1");
            GuestNameServers.hold(more0, new GuestNameServers.Reading(GuestResolver.FILE, List.of("127.0.0.1"), null));
            GuestNameServers.hold(more1, new GuestNameServers.Reading(GuestResolver.FILE, List.of("10.47.0.9"), true));
            GuestNameServers.hold(app, new GuestNameServers.Reading(GuestResolver.DHCP_CLIENT, List.of("10.47.0.1"),
                false));
            String cells = adminGet(pageUrl).body();
            assertThat(cells).as("step 13d: the guest asking the server says its name")
                .contains("<span><pb-microcopy>" + PREFIX + "kumulus</pb-microcopy></span>");
            assertThat(cells).as("step 13d: the address that does not answer, and the offer")
                .contains("10.47.0.9, which does not answer.").contains("Set it to " + PREFIX + "kumulus");
            assertThat(cells.split("Set it to " + PREFIX + "kumulus", -1)).as("step 13d: offered once, for more1")
                .hasSize(2);
            assertThat(cells).as("step 13d: Set it to is a link in its cell, submitted through the apps' carrier form")
                .contains("form=\"hh-local-network-actions-form\"").contains("variant=\"link\"");
            assertThat(cells).as("step 13d: the DHCP client's guest is told where to change it, in sentences")
                .contains("10.47.0.1, which answers. Its DHCP client sets it, so change it in the guest's own"
                    + " network settings.");
            GuestNameServers.hold(more0, new GuestNameServers.Reading(GuestResolver.FILE, List.of("1.1.1.1"), null));
            assertThat(adminGet(pageUrl).body()).as("step 13d: an address of the world, not checked from here")
                .contains("1.1.1.1, not checked from here.");

            // 13e. Set it to, on a guest whose files cannot be read: refused in words, nothing written.
            assertThat(violation(() -> setNameServer(network(id), more1))).as("step 13e: refused in words")
                .isEqualTo("The files of " + PREFIX + "more1 cannot be read now, so its name server was not set");
            assertThat(guestRead(more1)).as("step 13e: nothing written").isNull();

            // 13f. The column's read stays flat as apps grow, while their reads are held, and writes nothing.
            List<Row> two = List.of(appRow(app), appRow(more0));
            List<Row> three = List.of(appRow(app), appRow(more0), appRow(more1));
            List<DatasourceProbe.Statements> asks = new ArrayList<>();
            for (List<Row> apps : List.of(two, three)) {
                Row read = network(id);
                try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                    asks.add(probe.statementsOf(() -> GuestNameServers.readAll(read, apps)));
                }
            }
            asks.get(0).requireFlat(asks.get(1), "step 13f: the column's read flat as apps grow");
            assertThat(writesIn(asks.get(1))).as("step 13f: standing reads write nothing").isEmpty();

            // 13g. Set it to on a guest whose files are read, through a driver that answers as told: a guest asking more
            //      name servers than the row keeps is refused in words before anything is written, in the guest or the
            //      row; a guest write that fails puts the row back as it stood, none or an earlier Set it to's.
            List<Duration> readWithin = new CopyOnWriteArrayList<>();
            List<String> writtenInGuests = new CopyOnWriteArrayList<>();
            AtomicReference<List<String>> guestAsks = new AtomicReference<>(List.of());
            AtomicBoolean guestWriteFails = new AtomicBoolean();
            AtomicBoolean readAfterFails = new AtomicBoolean();
            AtomicReference<Duration> eachReadTakes = new AtomicReference<>(Duration.ZERO);
            GuestNameServers.overrideForTest(new GuestNameServerSupport() {
                @Override
                public GuestNameServerSupport.NameServer nameServer(String handle, Now.Deadline within) {
                    readWithin.add(within.remaining());
                    Now.setOffset(Now.offset().plus(eachReadTakes.get()));
                    return new GuestNameServerSupport.NameServer(GuestResolver.FILE, guestAsks.get());
                }

                @Override
                public GuestNameServerSupport.NameServer setNameServer(String handle, String address)
                        throws IOException {
                    if (guestWriteFails.get()) {
                        throw new IOException("the guest's files are read-only");
                    }
                    writtenInGuests.add(address);
                    if (readAfterFails.get()) {
                        throw new GuestNameServerSupport.WrittenUnread(new IOException("the guest's agent went away"));
                    }
                    return new GuestNameServerSupport.NameServer(GuestResolver.FILE, List.of(address));
                }
            });
            cleanUp.add(() -> GuestNameServers.overrideForTest(null));
            List<String> twenty = new ArrayList<>();
            for (int at = 0; at < 20; at++) {
                twenty.add("10.47.100." + (100 + at));
            }
            guestAsks.set(twenty);
            assertThat(violation(() -> setNameServer(network(id), more1))).as("step 13g: THE ASSERTION, refused in words")
                .isEqualTo(PREFIX + "more1 asks 20 name servers, more than Hohenheim can keep to say where it asked"
                    + " before, so its name server was not set; set it in the guest itself");
            assertThat(writtenInGuests).as("step 13g: the guest untouched").isEmpty();
            assertThat(guestRead(more1)).as("step 13g: no row").isNull();
            guestAsks.set(List.of("10.47.0.9"));
            guestWriteFails.set(true);
            assertThat(violation(() -> setNameServer(network(id), more1))).as("step 13g: a failed guest write")
                .isEqualTo("The name server inside " + PREFIX + "more1 could not be set: the guest's files are"
                    + " read-only");
            assertThat(guestRead(more1)).as("step 13g: THE ASSERTION, the row it wrote first is taken back").isNull();
            setBefore(more1, "127.0.0.9", "10.47.0.8");
            assertThat(violation(() -> setNameServer(network(id), more1))).as("step 13g: failed again")
                .startsWith("The name server inside " + PREFIX + "more1 could not be set");
            Row keptRow = Objects.requireNonNull(guestRead(more1), "step 13g: the earlier row stands");
            assertThat(List.of((String) keptRow.get(GuestNameServerModel.SET_TO),
                    (String) keptRow.get(GuestNameServerModel.ASKED_BEFORE)))
                .as("step 13g: THE ASSERTION, the earlier Set it to's row put back as it stood")
                .containsExactly("127.0.0.9", "10.47.0.8");
            guestWriteFails.set(false);
            setNameServer(network(id), more1);
            assertThat(writtenInGuests).as("step 13g: the guest written once it can be").containsExactly("127.0.0.1");
            assertThat((String) Objects.requireNonNull(guestRead(more1)).get(GuestNameServerModel.SET_TO))
                .as("step 13g: the row says what it set").isEqualTo("127.0.0.1");
            Models.get(GuestNameServerModel.class).find().where(GuestNameServerModel.INSTANCE_ID.eq(more1)).delete();

            // 13g'. The guest written and only its read after it failing: the row stays, as the guest asks the server
            //       now, and the operator is told the guest was set but could not be read back; nothing is refused.
            readAfterFails.set(true);
            List<String> setUnread = setNameServer(network(id), more1);
            readAfterFails.set(false);
            assertThat(setUnread).as("step 13g': told in words").containsExactly(PREFIX + "more1 was set to ask"
                + " 127.0.0.1 for names, but its files could not be read back after it; the page reads it again when it"
                + " is next opened.");
            assertThat(writtenInGuests).as("step 13g': the guest written").containsExactly("127.0.0.1", "127.0.0.1");
            Row setRow = Objects.requireNonNull(guestRead(more1), "step 13g': THE ASSERTION, the row stays");
            assertThat(List.of((String) setRow.get(GuestNameServerModel.SET_TO),
                    (String) setRow.get(GuestNameServerModel.ASKED_BEFORE)))
                .as("step 13g': the row says what it set and where the guest asked before")
                .containsExactly("127.0.0.1", "10.47.0.9");
            Models.get(GuestNameServerModel.class).find().where(GuestNameServerModel.INSTANCE_ID.eq(more1)).delete();

            // 13h. One view's bound holds for every call inside it: a guest's read gets what is left of the view's
            //      eight seconds, not a bound of its own; once they are spent no further guest is read.
            Now.setOffset(GuestNameServers.READ_STANDS.plusMinutes(1));
            readWithin.clear();
            eachReadTakes.set(GuestNameServers.VIEW_READS_WITHIN.minusSeconds(1));
            Map<Integer, GuestNameServers.Reading> bounded = GuestNameServers.readAll(network(id), three);
            eachReadTakes.set(Duration.ZERO);
            Now.setOffset(Duration.ZERO);
            assertThat(readWithin).as("step 13h: two guests read, the third left for the next view").hasSize(2);
            assertThat(readWithin.get(1)).as("step 13h: THE ASSERTION, the second read is given what is left")
                .isLessThanOrEqualTo(Duration.ofSeconds(1)).isPositive();
            assertThat(bounded).as("step 13h: the third guest not read in this view").hasSize(2);

            // 14'. Telling which guests still ask is a warning beside a switch-off, never its refusal: its read
            //      failing is logged and said, and names go off all the same.
            Row offOnce = network(id);
            offOnce.set(LocalNetworkModel.NAMES_ON, false);
            List<String> failedTold;
            try (DatasourceProbe.Armed broken = probe.beforeNextPrepare(sql -> sql.contains("guest_name_servers"),
                    () -> {
                        throw new IllegalStateException("n3: the guests' rows cannot be read");
                    })) {
                failedTold = told(() -> Models.get(LocalNetworkModel.class).save(offOnce));
                assertThat(broken.fired()).as("step 14': the read failed").isTrue();
            }
            assertThat(failedTold).as("step 14': THE ASSERTION, said as a warning").containsExactly("Which guests still"
                + " ask this server for names could not be read; the local network's page says where each guest asks.");
            assertThat((Boolean) network(id).get(LocalNetworkModel.NAMES_ON)).as("step 14': switched off").isFalse();
            Models.get(LocalNetworkModel.class).find().where(LocalNetworkModel.ID.eq(id))
                .assign(LocalNetworkModel.NAMES_ON, true).updateAll();
            LocalNetworkListener.follow();

            // 14. Switched off: the listener stops, the apps' private rows go, the added names stay, and the task
            //     reads the server no more. The guest an operator set to ask this server and that still does (more1,
            //     its row as Set it to writes it) is said to the caller with what it asked before; more0, set too but
            //     asking elsewhere now, is not; nothing is refused.
            setBefore(more1, "127.0.0.1", "10.47.0.9");
            setBefore(more0, "127.0.0.1", "10.47.0.8");
            GuestNameServers.hold(more1, new GuestNameServers.Reading(GuestResolver.FILE, List.of("127.0.0.1"),
                false));
            Row switchedOff = network(id);
            switchedOff.set(LocalNetworkModel.NAMES_ON, false);
            List<String> offTold = told(() -> Models.get(LocalNetworkModel.class).save(switchedOff));
            assertThat(offTold).as("step 14: THE ASSERTION, the guest still asking this server, said with its before")
                .containsExactly(PREFIX + "more1 still asks " + PREFIX + "kumulus for names at 127.0.0.1, which no"
                    + " longer answers them there; before Set it to it asked 10.47.0.9.");
            assertThat((Boolean) network(id).get(LocalNetworkModel.NAMES_ON)).as("step 14: switched off all the same")
                .isFalse();
            assertThat(LocalNetworkListener.boundPort(id)).as("step 14: unbound").isEqualTo(-1);
            assertThat(appRows(id)).as("step 14: the apps' rows are gone").isEmpty();
            assertThat(Models.get(NetworkNameModel.class).findOfLocalNetworks(List.of(id))).as("step 14: kept")
                .hasSize(4);
            try (DatagramSocket taken = new DatagramSocket(new InetSocketAddress("127.0.0.1", free))) {
                assertThat(taken.isBound()).as("step 14: the socket is free again").isTrue();
            }
            int readsAt14 = world.hostReads();
            int saidAt14 = said.size();
            Instant offAt = Now.instant();
            DatasourceProbe.Statements idle;
            try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                idle = probe.statementsOf(() -> {
                    for (int minute = 0; minute < 5; minute++) {
                        LocalNetworks.keep();
                    }
                });
            }
            assertThat(world.hostReads()).as("step 14: off, the task reads nothing").isEqualTo(readsAt14);

            // 14b. THE PRINCIPLE, with apps on the network and their reads held: five minutes of the task read no host
            //      and no guest, write nothing and say nothing; the rows Set it to wrote are as they were.
            assertThat(writesIn(idle)).as("step 14b: no write").isEmpty();
            assertThat(said.size()).as("step 14b: no log line").isEqualTo(saidAt14);
            assertThat((Instant) Objects.requireNonNull(guestRead(more1)).get(GuestNameServerModel.SET_AT))
                .as("step 14b: nothing set again").isBeforeOrEqualTo(offAt);

            // 14c. The network goes with its server's lan_parent: the guest still asking is said again, here one that
            //      named no name server before.
            Models.get(GuestNameServerModel.class).find().where(GuestNameServerModel.INSTANCE_ID.eq(more1))
                .assign(GuestNameServerModel.ASKED_BEFORE, null).updateAll();
            Row unparented = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
            unparented.set(HostModel.LAN_PARENT, null);
            List<String> goneTold = told(() -> Models.get(HostModel.class).save(unparented));
            assertThat(Models.get(LocalNetworkModel.class).findOfServer(serverId)).as("step 14c: the network is gone")
                .isNull();
            assertThat(goneTold).as("step 14c: THE ASSERTION, the guest still asking this server, said")
                .contains(PREFIX + "more1 still asks " + PREFIX + "kumulus for names at 127.0.0.1, which no longer"
                    + " answers them there; before Set it to it named no name server.");
        } catch (Throwable failed) {
            // Every undo runs even when the journey or an earlier undo failed; the journey's own failure stays first.
            try {
                cleanUp.runReversed();
            } catch (RuntimeException alsoFailed) {
                failed.addSuppressed(alsoFailed);
            }
            throw failed;
        }
        cleanUp.runReversed();
    }

    /** @return the statements among these that write */
    private static List<String> writesIn(DatasourceProbe.Statements statements) {
        List<String> writes = new ArrayList<>();
        for (String sql : statements.executed()) {
            String verb = sql.strip().toUpperCase(Locale.ROOT);
            if (verb.startsWith("INSERT") || verb.startsWith("UPDATE") || verb.startsWith("DELETE")) {
                writes.add(sql);
            }
        }
        return writes;
    }

    /** @return the answer to one question asked from {@code from}; throws on silence */
    private static Message askFrom(String from, int port, String name, int timeoutMillis) throws Exception {
        try (DatagramSocket socket = new DatagramSocket(new InetSocketAddress(from, 0))) {
            socket.setSoTimeout(timeoutMillis);
            byte[] wire = Message.newQuery(Record.newRecord(Name.fromString(name + "."), Type.A, DClass.IN)).toWire();
            socket.send(new DatagramPacket(wire, wire.length, InetAddress.getByName("127.0.0.1"), port));
            DatagramPacket received = new DatagramPacket(new byte[4096], 4096);
            socket.receive(received);
            return new Message(Arrays.copyOf(received.getData(), received.getLength()));
        }
    }

    /** @return the rcode of one question asked from 127.0.0.1 */
    private static int rcodeOf(int port, String name) {
        try {
            return DnsFixtures.udpQuery(port, name, Type.A, false, true).getHeader().getRcode();
        } catch (Exception unanswered) {
            throw new IllegalStateException(unanswered);
        }
    }

    /** @return the SOA a fake upstream answers a name that does not exist with: one minute of no */
    private static SOARecord soa() {
        try {
            Name zone = Name.fromString("n1ln.example.");
            return new SOARecord(zone, DClass.IN, 60, Name.fromString("ns.n1ln.example."),
                Name.fromString("hostmaster.n1ln.example."), 1, 3600, 600, 86400, 60);
        } catch (Exception unreadable) {
            throw new IllegalStateException(unreadable);
        }
    }

    /** @return a new network of one's own on the server, through the model's hooks */
    private static int network(int serverId, String name) {
        Row row = Models.get(NetworkModel.class).createEmptyRow();
        row.set(NetworkModel.SERVER_ID, serverId);
        row.set(NetworkModel.NAME, name);
        Models.get(NetworkModel.class).save(row);
        return row.get(NetworkModel.ID);
    }

    /** @return an app row on the server, never deployed */
    private static int bareApp(Cleanups cleanUp, int serverId, String name) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, PREFIX + name);
        row.set(InstanceModel.KIND, "hohenheim:system_container");
        row.set(InstanceModel.HOST_ID, serverId);
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine/3.22")));
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        cleanUp.add(() -> {
            PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, id);
            HardDeletes.byId(Models.get(InstanceModel.class), id);
        });
        return id;
    }

    /** A machine that makes no network: the networks of one's own this journey needs are rows alone. */
    private static final class InertMachine implements OwnNetworks.Applier {

        @Override
        public void apply(OwnNetworkState state, OwnNetworkMachine machine) {
        }

        @Override
        public void remove(int networkId, OwnNetworkMachine machine) {
        }

        @Override
        public List<NetworkSubnets.Used> used(OwnNetworkMachine machine) {
            return List.of();
        }

        @Override
        public GuestCardOutcome changeCard(int instanceId, NetworkCard was, NetworkCard now, List<NetworkCard> after) {
            return GuestCardOutcome.NONE;
        }
    }

    /** @return the network as stored now */
    private static Row network(int id) {
        return Objects.requireNonNull(Models.get(LocalNetworkModel.class).findById(id));
    }

    /** Runs the dialog's Answer names here as the operator. */
    private static void answer(Row network, String resolvers) {
        OperationPipeline.invoke(OperationRequest.of(LocalNetworkParts.ANSWER, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TenantConduits.operator()).subjects(List.of(network)).form(Map.of("resolvers", resolvers)));
    }

    /** Runs the Add a name dialog as the operator. */
    private static void addName(Row network, String name, String address) {
        OperationPipeline.invoke(OperationRequest.of(LocalNetworkParts.ADD_NAME, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TenantConduits.operator()).subjects(List.of(network))
            .form(Map.of("name", name, "address", address)));
    }

    /**
     * Runs an app's Set it to on its network's page as the operator.
     *
     * @return what it told, in the operator's English
     */
    private static List<String> setNameServer(Row network, int appId) {
        return OperationPipeline.invoke(OperationRequest.of(LocalNetworkParts.SET_NAME_SERVER,
                CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjects(List.of(network))
            .form(Map.of("app", String.valueOf(appId)))).told().stream()
            .map(line -> TenantConduits.operator().text(line)).toList();
    }

    /** @return the row an operator's Set it to wrote for an app, null for none */
    private static Row guestRead(int appId) {
        return Models.get(GuestNameServerModel.class).find().noCache()
            .where(GuestNameServerModel.INSTANCE_ID.eq(appId)).first();
    }

    /** Keeps an app's row as Set it to writes it: the address it set and where the guest asked before. */
    private static void setBefore(int appId, String setTo, String before) {
        GuestNameServerModel rows = Models.get(GuestNameServerModel.class);
        Row row = rows.createEmptyRow();
        row.set(GuestNameServerModel.INSTANCE_ID, appId);
        row.set(GuestNameServerModel.SET_TO, setTo);
        row.set(GuestNameServerModel.ASKED_BEFORE, before);
        row.set(GuestNameServerModel.RESOLVER_BEFORE, GuestResolver.FILE.key());
        row.set(GuestNameServerModel.SET_AT, Now.instant());
        rows.save(row);
    }

    /** @return what a write told its caller, in the operator's English */
    private static List<String> told(Runnable write) {
        OperationTold.Told<Boolean> told = OperationTold.around(() -> {
            write.run();
            return true;
        });
        return told.told().stream().map(line -> TenantConduits.operator().text(line)).toList();
    }

    /** Runs a network of one's own's Add a name dialog as the operator. */
    private static void addOwnName(Row network, String name, String address) {
        OperationPipeline.invoke(OperationRequest.of(OwnNetworkNameParts.ADD, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TenantConduits.operator()).subjects(List.of(network))
            .form(Map.of("name", name, "address", address)));
    }

    /** @return a new added name, on a local network or a network of one's own, written by a plain save */
    private static Row nameRow(Integer localNetworkId, Integer networkId, String name, String address) {
        Row row = Models.get(NetworkNameModel.class).createEmptyRow();
        row.set(NetworkNameModel.LOCAL_NETWORK_ID, localNetworkId);
        row.set(NetworkNameModel.NETWORK_ID, networkId);
        row.set(NetworkNameModel.NAME, name);
        row.set(NetworkNameModel.ADDRESS, address);
        return row;
    }

    /** @return the id of the app of that name made by this journey */
    private static int appNamed(String name) {
        return Objects.requireNonNull(Models.get(InstanceModel.class).find()
            .where(InstanceModel.NAME.eq(PREFIX + name)).first(), name).get(InstanceModel.ID);
    }

    /** @return the app as stored now */
    private static Row appRow(int appId) {
        return Objects.requireNonNull(Models.get(InstanceModel.class).findById(appId));
    }

    /** Writes the resolvers past the loop rule, which refuses the loopback address every fake upstream lives on. */
    private static void resolversPastTheHooks(int id, String resolvers) {
        Models.get(LocalNetworkModel.class).find().where(LocalNetworkModel.ID.eq(id))
            .assign(LocalNetworkModel.RESOLVERS, resolvers).updateAll();
        LocalNetworkListener.follow();
    }

    /** @return the refusal's English words */
    private static String violation(Runnable write) {
        Violations refused = assertThrows(Violations.class, write::run);
        List<String> words = new ArrayList<>();
        for (Violation violation : refused) {
            words.add(MicrocopyText.say(violation.message()));
        }
        return String.join(" / ", words);
    }

    /** @return the first A answer's address, "" without one */
    private static String addressOf(Message answer) {
        for (Record record : answer.getSection(Section.ANSWER)) {
            if (record instanceof ARecord address) {
                return address.getAddress().getHostAddress();
            }
        }
        return "";
    }

    /** @return the private zone's rows written for the local network's apps */
    private static List<Row> appRows(int id) {
        return Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.GENERATED_BY.eq(GeneratedDnsRecords.SOURCE_LOCAL_NETWORK))
            .where(DnsRecordModel.GENERATED_FOR_ID.eq(id)).all();
    }

    /** @return a running app on the server's local network, its fake daemon reporting it at {@code address} */
    private static int app(Cleanups cleanUp, FakeIncusSocket incus, int serverId, String name, String address) {
        Map<String, Object> settings = new LinkedHashMap<>(Map.of("image", "alpine/3.22"));
        settings.put(GuestNetworkMode.SETTING, GuestNetworkMode.LOCAL_NETWORK.token());
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, PREFIX + name);
        row.set(InstanceModel.KIND, "hohenheim:system_container");
        row.set(InstanceModel.HOST_ID, serverId);
        row.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        cleanUp.add(() -> {
            PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, id);
            HardDeletes.byId(Models.get(InstanceModel.class), id);
        });
        String handle = new InstanceService().resolve(id).spec().handle();
        incus.daemon.instances.put(handle, new LinkedHashMap<>(Map.of("expanded_devices", Map.of(IncusNetworkPolicy.NIC,
            Map.of("type", "nic", "nictype", "macvlan", "parent", LocalNetworkWorld.PARENT)))));
        incus.daemon.instanceNetworks.put(handle, Map.of(IncusNetworkPolicy.NIC, Map.of("type", "broadcast",
            "addresses", List.of(Map.of("family", "inet", "address", address, "scope", "global")))));
        incus.daemon.instanceStatus = "Running";
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(id))
            .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
        return id;
    }
}
