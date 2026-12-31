package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.cluster.ClusterEndpoints;
import be.elevenways.hohenheim.cluster.LinkCallError;
import be.elevenways.hohenheim.cluster.LinkFailure;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.MoveServerView;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.EnvironmentModel;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.PreviewDeploymentModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteAuthProviderModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteRedirectModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.cms.GitConnectionHolds;
import be.elevenways.hohenheim.server.cms.LinkedServerParts;
import be.elevenways.hohenheim.server.cms.SiteOperationHandlers;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DnsResponder;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.dns.DynamicDnsService;
import be.elevenways.hohenheim.server.files.SiteFiles;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.source.GitProviders;
import be.elevenways.hohenheim.server.upstream.kinds.SiteVisitorLimits;
import be.elevenways.hohenheim.server.upstream.kinds.StaticUpstreamKind;
import be.elevenways.hohenheim.source.GitConnectionPicks;
import be.elevenways.hohenheim.source.GitProviderRefField;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.DnsFixtures;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.instance.FakeNativeDaemons;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastLog;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.testsupport.thread.ThreadWaits;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.ai.server.mcp.host.McpScopes;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.edit.submit.SubmittedValueCoercion;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.CredentialPresets;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.CodeHomes;
import be.elevenways.zenit.server.peer.PeerCalls;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.test.support.CommittedWrites;
import be.elevenways.zenit.test.support.LogLines;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.OutboundTlsStub;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.xbill.DNS.DClass;
import org.xbill.DNS.Message;
import org.xbill.DNS.Name;
import org.xbill.DNS.Record;
import org.xbill.DNS.Section;
import org.xbill.DNS.Type;

import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.after;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.awaitSyncs;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.closedPort;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.link;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.plant;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.settle;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An app moves between real Hohenheims: this JVM's served app is the master Robbedoes, forked JVMs are the linked
 * Kuifje and Haddock. The master's tool moves an app from a linked server to the master, from the master to a linked
 * server, and from one linked server to the other, with its folder, variable, config file, site, addresses and
 * certificate, keeping its code; a move that fails before the app runs there leaves the app as it was and nothing on
 * the server it was going to; a runtime image the
 * server it goes to never built is built there in the ask, while the app still runs where it is, and one it cannot
 * build or pull refuses the move before anything stops;
 * a landing whose answer was lost, or a source that stopped before it, ends with the app on exactly one server; the
 * master orders only the move it was asked, to the server it was asked; it repoints a moved name by the shape of its
 * records on every settle that ends landed; while an app moves, every change of it, its site and its addresses is
 * refused on both sides; the ticket Robbedoes mints for a move opens one transfer, of that app, from that server,
 * within its life.
 *
 * AIDEV-NOTE: Kuifje reaches Robbedoes the way production does, an https call through its one pinned fetcher to the
 * master's host name (an OutboundFixture TLS stub in front of a TlsRelay to this JVM's plain port), and so does the
 * move's transfer: never through the master's link. A move from Kuifje to Haddock goes to the address the master knows
 * Haddock by, which Kuifje reaches the same way. Each fork works in its own directory, so its keyring is its own.
 * The forks are booted once for the class; every journey makes its own app, so no row depends on another.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class AppMoveJourneyTest {

    private static final String MASTER_HOST = "robbedoes.cluster.test";
    private static final String CHILD_HOST = "kuifje.cluster.test";
    private static final String HADDOCK_HOST = "haddock.cluster.test";

    /** The master's own host of the fake runtime, the moved apps land on, and its public address. */
    private static final String MASTER_FAKE_HOST = "robbedoes-fake-host";
    private static final String MASTER_IP = "198.51.100.20";
    private static final String MASTER_V6 = "2001:db8::20";

    /** The public address of Kuifje's host of the fake runtime, and the uid its folders are given. */
    private static final String KUIFJE_IP = "192.0.2.10";
    private static final String KUIFJE_V6 = "2001:db8::10";

    /** An address of neither server a moved name's record may point at. */
    private static final String ELSEWHERE_IP = "203.0.113.9";
    private static final int KUIFJE_UID = 4343;

    /** Haddock's host of the fake runtime, its public address and the uid its folders are given. */
    private static final String HADDOCK_FAKE_HOST = "haddock-fake-host";
    private static final String HADDOCK_IP = "192.0.2.30";
    private static final int HADDOCK_UID = 4444;

    /** The zone on the master's name servers the moved addresses are records of; another name is hosted elsewhere. */
    private static final String ZONE = "move.cluster.test";
    private static final String ELSEWHERE = "elsewhere.example.test";

    /** The uid the master runs the fake runtime's apps as, which a folder that lands there is given. */
    private static final int MASTER_UID = 4242;

    /**
     * A server of the journeys' cluster: its name, the fake runtime's host its apps run on, that host's public
     * address, and the uid a folder that lands there is given.
     */
    private record Server(String name, String host, String ip, int uid) {
    }

    private static final Server ROBBEDOES = new Server("Robbedoes", MASTER_FAKE_HOST, MASTER_IP, MASTER_UID);
    private static final Server KUIFJE = new Server("Kuifje", ForkedHohenheim.FAKE_HOST, KUIFJE_IP, KUIFJE_UID);
    private static final Server HADDOCK = new Server("Haddock", HADDOCK_FAKE_HOST, HADDOCK_IP, HADDOCK_UID);

    /** A server's answers to the forks' commands ({@link ForkedHohenheim}): the master answers them in this JVM. */
    private interface Place {
        String ask(String command) throws Exception;
    }

    private static final Pattern RUN_CODE = Pattern.compile("\\bRUN\\d+\\b");

    /** The names of the apps the journeys make, whose records and sites the class removes after them. */
    private static final List<String> MADE = new ArrayList<>(List.of("shop-web", "move-target-refuses"));

    /** The names of the addresses of their own the journeys make, removed after them with their parts. */
    private static final List<String> ADDRESSES = new ArrayList<>();

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app()
        .withSetting(HohenheimSettings.Cluster.NAME, "Robbedoes")
        .withSetting(ServerSettings.Network.MAIN_URL, "https://" + MASTER_HOST);

    @TempDir
    static Path directory;

    private static TlsRelay relay;
    private static OutboundTlsStub child;
    private static TlsRelay haddockRelay;
    private static OutboundTlsStub haddockStub;
    private static ForkedHohenheim kuifje;
    private static ForkedHohenheim haddock;
    private static String peer;
    private static int zone;

    @BeforeAll
    static void setUp() throws Exception {
        relay = TlsRelay.open();
        child = OutboundFixture.routeTls(CHILD_HOST, relay.port());
        relay.start(child.serverContext(), closedPort());
        haddockRelay = TlsRelay.open();
        haddockStub = OutboundFixture.routeTls(HADDOCK_HOST, haddockRelay.port());
        haddockRelay.start(haddockStub.serverContext(), closedPort());
        // The two forks boot at once, each a JVM of its own: neither needs the other before they are routed below.
        Path haddockHome = Files.createDirectories(directory.resolve("haddock"));
        try (ExecutorService boots = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ForkedHohenheim> haddockBoot = boots.submit(() -> ForkedHohenheim.start(haddockHome,
                haddockHome.resolve("haddock.db"), "Haddock", MASTER_HOST, APP.port(), true));
            try {
                kuifje = ForkedHohenheim.start(directory, directory.resolve("kuifje.db"), "Kuifje", MASTER_HOST,
                    APP.port(), true);
            } finally {
                // Taken whether Kuifje booted or not, so the class's teardown ends a Haddock that did.
                haddock = haddockBoot.get();
            }
        }
        relay.retarget(kuifje.port());
        haddockRelay.retarget(haddock.port());
        for (Server server : List.of(ROBBEDOES, KUIFJE, HADDOCK)) {
            assertThat(place(server).ask("hosting " + server.host() + " " + server.ip() + " " + server.uid()))
                .startsWith("hosting ");
            // Every server holds the access list a moved protected path lands guarded by, by its name, and another
            // record there names it too, so a move never carries it along.
            assertThat(place(server).ask("guarded-list " + MovingApps.STAFF_LIST)).startsWith("guarded-list ");
            assertThat(place(server).ask("list-holder " + MovingApps.STAFF_LIST)).isEqualTo("ok");
        }
        // Kuifje and Haddock reach each other at the address the master knows each by, as public addresses are.
        assertThat(kuifje.ask("route " + HADDOCK_HOST + " " + haddock.port())).isEqualTo("ok");
        assertThat(haddock.ask("route " + CHILD_HOST + " " + kuifje.port())).isEqualTo("ok");
        link("Kuifje", CHILD_HOST, kuifje);
        link("Haddock", HADDOCK_HOST, haddock);
        awaitSyncs();
        peer = ClusterRecords.peerKey(kuifjeLink());
        zone = DnsFixtures.createZone(ZONE);
    }

    @AfterAll
    static void tearDown() throws Exception {
        Now.setOffset(Duration.ZERO);
        AppMoveReceiver.forgetAll();
        AppMoveOrders.forgetAll();
        FakeNativeDaemons.VOLUME_OWNER.set(null);
        if (kuifje != null) {
            kuifje.close();
        }
        if (haddock != null) {
            haddock.close();
        }
        if (haddockStub != null) {
            haddockStub.close();
        }
        if (haddockRelay != null) {
            haddockRelay.close();
        }
        if (child != null) {
            child.close();
        }
        if (relay != null) {
            relay.close();
        }
        for (Row linked : Models.get(LinkedServerModel.class).find().all()) {
            ClusterRecords.forget(linked.get(LinkedServerModel.ID));
        }
        Models.get(LinkedServerModel.class).find().delete();
        HardDeletes.where(Models.get(DnsRecordModel.class), DnsRecordModel.ZONE_ID.eq(zone));
        HardDeletes.where(Models.get(DnsZoneModel.class), DnsZoneModel.ID.eq(zone));
        List<String> siteNames = new ArrayList<>(List.of("planted-check-site", MovingApps.STAFF_LIST + "-gate"));
        siteNames.addAll(ADDRESSES);
        List<String> certificates = new ArrayList<>();
        for (String name : MADE) {
            siteNames.add(name + "-site");
            certificates.add(name + "-cert");
            certificates.add(name + "-shared-cert");
        }
        for (String name : ADDRESSES) {
            certificates.add(name + "-cert");
        }
        List<Integer> sites = Models.get(SiteModel.class).find().withTrashed()
            .where(SiteModel.NAME.in(siteNames)).all().stream()
            .map(site -> (Integer) site.get(SiteModel.ID)).toList();
        if (!sites.isEmpty()) {
            HardDeletes.where(Models.get(SiteRedirectModel.class), SiteRedirectModel.SITE_ID.in(sites));
            HardDeletes.where(Models.get(ProtectedPathModel.class), ProtectedPathModel.SITE_ID.in(sites));
            HardDeletes.where(Models.get(SiteDomainModel.class), SiteDomainModel.SITE_ID.in(sites));
            HardDeletes.where(Models.get(SiteModel.class), SiteModel.ID.in(sites));
        }
        List<Integer> lists = Models.get(AccessListModel.class).find().noCache().all().stream()
            .filter(list -> {
                String listName = String.valueOf((Object) list.get(AccessListModel.NAME));
                return listName.equals(MovingApps.STAFF_LIST) || ADDRESSES.stream().anyMatch(listName::startsWith);
            })
            .map(list -> (Integer) list.get(AccessListModel.ID)).toList();
        if (!lists.isEmpty()) {
            HardDeletes.where(Models.get(AccessRuleModel.class), AccessRuleModel.ACCESS_LIST_ID.in(lists));
            HardDeletes.where(Models.get(AccessListModel.class), AccessListModel.ID.in(lists));
        }
        List<String> providers = ADDRESSES.stream().map(address -> address + "-provider").toList();
        if (!providers.isEmpty()) {
            HardDeletes.where(Models.get(SiteAuthProviderModel.class), SiteAuthProviderModel.NAME.in(providers));
        }
        HardDeletes.where(Models.get(CertificateModel.class), CertificateModel.NICE_NAME.in(certificates));
        // A container that takes its image from an app goes before that app, whose delete it refuses.
        List<Row> landed = new ArrayList<>(Models.get(InstanceModel.class).find().noCache()
            .where(InstanceModel.NAME.in(MADE)).all());
        landed.sort(Comparator.comparing(row -> row.get(InstanceModel.IMAGE_APP_ID) == null));
        for (Row each : landed) {
            new InstanceService().destroyWithData(each.get(InstanceModel.ID));
        }
        MovingApps.release();
    }

    /** Where a moved app comes from and goes to, each a row of the directions table. */
    enum Direction {
        /** From a linked server to the master. */
        LINKED_TO_MASTER(KUIFJE, ROBBEDOES),
        /** From the master to a linked server: the master orders its own move. */
        MASTER_TO_LINKED(ROBBEDOES, KUIFJE),
        /** Between two linked servers: the master orders it, the archive goes from Kuifje straight to Haddock. */
        LINKED_TO_LINKED(KUIFJE, HADDOCK);

        final Server from;
        final Server to;

        Direction(Server from, Server to) {
            this.from = from;
            this.to = to;
        }
    }

    /**
     * A site moves from one server to another, the master ordering it: the Move tab offers the servers, the master's
     * tool answers the move's run, the run names each step, and the server it went to then holds the app under its
     * code, with its folder's file given to its own workload, its secret under its own keyring, its config file, and
     * its addresses served with the same certificate; the server it left serves them no site and keeps the app in its
     * trash, refusing to take it out again; the target's copy of the certificate renews only the moved names, the
     * source's original keeps them while it forwards them; the
     * address in the master's zone points at the new server, the one hosted elsewhere is named with where it must
     * point; the master's record says which server holds the code; the run stays readable with its app in the trash.
     */
    @ParameterizedTest
    @EnumSource(Direction.class)
    void aSiteMovesBetweenServersWithItsDataAddressesCertificateAndCode(Direction direction) throws Exception {
        Server from = direction.from;
        Server to = direction.to;
        Place source = place(from);
        Place target = place(to);
        String name = "shop-" + direction.name().toLowerCase().replace('_', '-');
        MADE.add(name);
        String hosted = name + "." + ZONE;
        String other = name + "." + ELSEWHERE;
        String kept = "keep-" + name + "." + ZONE;
        // 1. The source runs the app: its folder holds a file, it keeps a secret and a config file, and its site
        //    answers both its addresses with its own certificate, which names a third address the source keeps
        //    serving. The master's zone points the hosted address at the source.
        String[] made = after("app ", source.ask("moving-app " + name + " " + from.ip() + " " + hosted + "," + other
            + " " + kept)).split(" ");
        String appKey = made[0];
        String code = made[1];
        String certificate = made[2];
        assertThat(source.ask("started " + appKey)).as("step 1: it runs on %s", from.name())
            .startsWith("started " + InstanceModel.STATUS_RUNNING + " ");
        assertThat(source.ask("serves " + hosted)).as("step 1: %s serves it with its certificate", from.name())
            .isEqualTo("serves " + name + "-site " + certificate);
        int record = DnsFixtures.record(zone, name, "A", from.ip());
        // Its site has a redirect and a protected path, which a move takes along (once refused: "not yet").
        assertThat(source.ask("guard " + name + "-site")).isEqualTo("ok");
        String siteCodes = source.ask("site-codes " + name + "-site");
        assertThat(siteCodes).as("step 1: its site's codes").doesNotContain("none");
        settleLinked();
        String subject = from == ROBBEDOES ? appKey : peerOf(from) + "-" + appKey;
        // Somebody who is no administrator holds the console of the app and manages its site, by the master's grants.
        UUID holder = ApiSupport.user(name + "@move.test", "Holder of " + name);
        String siteCode = siteCodes.split(" ")[1];
        String siteBefore = subjectOf(from, SiteModel.MODEL_ID, siteCode);
        String appBefore = subjectOf(from, InstanceModel.MODEL_ID, code);
        RecordGrants.grant(GrantSubjectType.USER, holder, InstanceModel.MODEL_ID, appBefore,
            HohenheimCapabilities.CONSOLE, true);
        RecordGrants.grant(GrantSubjectType.USER, holder, SiteModel.MODEL_ID, siteBefore,
            HohenheimCapabilities.MANAGE, true);

        // 2. The Move tab on the master's page of the app offers "To another server": the target can take it; the
        //    source is where it runs; a server that does not answer is listed but cannot be chosen, and says why.
        UUID silent = plant("lagaffe", "https://lagaffe.cluster.test");
        String page;
        try {
            HttpResponse<String> answered = ClusterJourneys.asAdministrator(APP.port(), "/admin/"
                + HohenheimSlugs.INSTANCES + "/" + subject + "/page/" + HohenheimSlugs.Tab.MIGRATE);
            assertThat(answered.statusCode()).as("step 2: the Move tab answers").isEqualTo(200);
            page = answered.body();
        } finally {
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(silent)).delete();
        }
        assertThat(page).as("step 2: the tab and its card").contains(">Move<").contains("To another server")
            .contains("The site, its addresses, its certificate and its databases move with it.")
            .contains("The app is stopped while its data is copied.");
        assertThat(moveRow(page, to.name())).as("step 2: %s can take it", to.name())
            .contains(InstanceOperations.MOVE_TO_SERVER.id().getPath()).doesNotContain("data-move-refusal");
        assertThat(moveRow(page, from.name())).as("step 2: %s is where it runs", from.name())
            .contains(name + " runs here").doesNotContain(InstanceOperations.MOVE_TO_SERVER.id().getPath());
        assertThat(moveRow(page, "lagaffe")).as("step 2: a silent server says why")
            .contains("lagaffe does not answer now.").doesNotContain(InstanceOperations.MOVE_TO_SERVER.id().getPath());
        // The host card alone, from its title: the record's head above it carries the app's own actions.
        String hostCard = page.substring(page.indexOf("To another host of " + from.name()),
            page.indexOf("data-move-servers"));
        if (from == ROBBEDOES) {
            assertThat(hostCard).as("step 2: its own app's host card").doesNotContain("data-move-host-elsewhere");
        } else {
            assertThat(hostCard).as("step 2: a linked server's app: the line names where its host move is placed")
                .contains("To move it to another host of " + from.name() + ", use Move in the More menu at the top"
                    + " of this page.").doesNotContain(InstanceOperations.MIGRATE.id().getPath());
            assertThat(page.substring(0, page.indexOf("To another host of " + from.name())))
                .as("step 2: the record's head offers that placed action")
                .contains(InstanceOperations.MIGRATE.id().getPath());
        }

        // 3. The master's tool moves it: app_move to another Hohenheim answers a run's code, which its assistant
        //    follows to its end.
        McpHttpSession assistant = assistant();
        McpHttpSession.Answer moved = assistant.call("app_move", Map.of("code", code, "to", "hohenheim",
            InstanceOperations.TARGET_SERVER.getName(), to.name()));
        assertThat(moved.error()).as("step 3: " + moved.text()).isFalse();
        Matcher runCode = RUN_CODE.matcher(moved.text());
        assertThat(runCode.find()).as("step 3: the answer names a run: " + moved.text()).isTrue();
        String run = McpCalls.followed(assistant, runCode.group(), "step 3").text();

        // 4. The run names each step: checked, the other server asked, stopped, packed, sent, started there, taken
        //    out of service here, the addresses repointed; the outcome says what remains and where the other name
        //    must point. The app runs on the target's own host, under its code, its arrival ended.
        assertThat(run).as("step 4: the run's lines").contains("status: succeeded")
            .contains("step 1: Check the app (done): The app can move")
            .contains("step 2: Ask the other server (done): " + to.name() + " takes it on " + to.host())
            .contains("step 3: Stop the app (done): " + name + " is stopped")
            .containsPattern("step 4: Pack its data \\(done\\): Packed [0-9.]+ KB, encrypted for this move")
            .containsPattern("step 5: Send it \\(done\\): [0-9.]+ KB sent to " + to.name())
            .contains("step 6: Start it there (done): " + code + " runs on " + to.name())
            .contains("step 7: Take it out of service here (done): Taken out of service on " + from.name())
            .contains("step 8: Point its addresses there (done): 1 of 2 addresses repointed")
            .contains("outcome: " + code + " runs on " + to.name() + " now, on " + to.host() + ", with the same code. "
                + "The certificate " + name + "-cert stays here for its other addresses; the moved ones stay on it"
                + " while they are passed on, and are taken off it when that stops. " + to.name() + " serves " + hosted
                + ", " + other + " at once with a copy of the certificate "
                + name + "-cert, valid until ")
            .contains(", and orders its own certificate for them, which replaces the copy; if that order fails, an"
                + " alert names the addresses still on the copy. " + code + " is in the trash of " + from.name()
                + " with its folders; Delete for good there removes them. " + from.name() + " passes visitors of the"
                + " moved addresses on to " + to.name() + " until ")
            .contains(", as long as an old DNS answer can still send them here; then it stops by itself. " + other
                + " is not on a name server of this cluster: point it to " + to.ip() + ".");
        String[] holds = after("holds ", target.ask("holds " + name)).split(" ");
        String landedId = holds[0];
        assertThat(String.join(" ", List.of(holds).subList(1, holds.length))).as("step 4: on %s", to.name())
            .isEqualTo(code + " " + InstanceModel.STATUS_RUNNING + " " + to.host() + " none");

        // 5. Its folder's file is given to the target's workload; its secret reads under the target's own keyring;
        //    its config file came with it.
        assertThat(target.ask("volume-file " + landedId + " " + MovingApps.FILE)).as("step 5: the file's bytes")
            .isEqualTo("volume-file shop " + name);
        assertThat(target.ask("owner " + landedId)).as("step 5: the file's owner is the target's workload")
            .isEqualTo("owner " + to.uid());
        assertThat(target.ask("variables " + landedId)).as("step 5: the secret")
            .isEqualTo("variables " + MovingApps.VARIABLE + "=token-of-" + name);
        assertThat(target.ask("config " + landedId)).as("step 5: the config file")
            .isEqualTo("config " + MovingApps.CONFIG + "=name=" + name);

        // 6. The target serves both addresses with the same certificate, a copy whose renewal there orders only them
        //    and is due now: the target's own order, which replaces the copy; the source serves them no site, and the
        //    certificate it keeps for the address it kept still names the moved ones while its forward passes them
        //    on (they come off at the forward's end); it keeps the app in its trash, which refuses to restore it in
        //    words saying where it runs.
        for (String hostname : List.of(hosted, other)) {
            assertThat(target.ask("serves " + hostname)).as("step 6: %s serves %s", to.name(), hostname)
                .isEqualTo("serves " + name + "-site " + certificate);
            assertThat(source.ask("serves " + hostname)).as("step 6: %s serves %s no site", from.name(), hostname)
                .isEqualTo("serves none " + certificate);
        }
        assertThat(target.ask("cert-names " + name + "-cert")).as("step 6: %s renews the moved names", to.name())
            .isEqualTo("cert-names " + hosted + "," + other);
        assertThat(target.ask("cert-due " + name + "-cert")).as("step 6: %s orders its own now", to.name())
            .isEqualTo("cert-due true");
        assertThat(source.ask("cert-due " + name + "-cert")).as("step 6: %s's original is not ordered", from.name())
            .isEqualTo("cert-due false");
        assertThat(source.ask("cert-names " + name + "-cert")).as("step 6: %s's original names all three while it"
            + " forwards", from.name()).isEqualTo("cert-names " + hosted + "," + other + "," + kept);
        assertThat(source.ask("serves " + kept)).as("step 6: %s serves the name it kept with its original unchanged",
            from.name()).isEqualTo("serves none " + certificate);
        assertThat(source.ask("trashed " + appKey)).as("step 6: in the source's trash").isEqualTo("trashed true");
        // A linked server is told by nobody who may know of the others, so it names none but its master.
        assertThat(source.ask("untrash " + appKey)).as("step 6: its trash refuses to restore it")
            .isEqualTo("untrash " + MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_moved_away")
                .withArg("name", name).withArg("server", direction == Direction.LINKED_TO_LINKED ? "another server"
                    : to.name())));
        assertThat(target.ask("site-codes " + name + "-site")).as("step 6: its redirect and protected path landed"
            + " with their codes, the path guarded by the access list of the same name there").isEqualTo(siteCodes);

        // 7. The record in the master's zone points at the target now; the name the cluster holds no zone of reaches
        //    the administrators' inbox, with where to point it.
        assertThat((String) Models.get(DnsRecordModel.class).find().noCache().where(DnsRecordModel.ID.eq(record))
            .first().get(DnsRecordModel.VALUE)).as("step 7: repointed").isEqualTo(to.ip());
        Row told = CommittedWrites.awaitValue(NotificationInboxModel.MODEL_ID, Duration.ofSeconds(30),
            () -> Models.get(NotificationInboxModel.class).find().noCache()
                .where(NotificationInboxModel.REPEAT_KEY.contains(NotificationEvents.APP_MOVE_ADDRESSES.token() + ":"
                    + Alerts.about(InstanceModel.MODEL_ID, code))).first());
        assertThat(told).as("step 7: an inbox item about the move's addresses").isNotNull();
        assertThat((String) told.get(NotificationInboxModel.BODY)).as("step 7: naming the name")
            .contains(other + " is not on a name server of this cluster: point it to " + to.ip() + ".")
            .doesNotContain(hosted);

        // 8. The master's record: the target holds the code, and the master keeps no record of it on the source.
        settleLinked();
        assertThat(CodeHomes.peerOf(code)).as("step 8: the code lives on %s", to.name()).isEqualTo(peerOf(to));
        if (from != ROBBEDOES) {
            assertThat(PeerRecords.read(peerOf(from), InstanceModel.MODEL_ID, appKey))
                .as("step 8: nothing kept of the source's").isNull();
        }

        // 8b. Who held a right on the app or its site holds it where they stand now, and none on what was left.
        assertThat(rightsOn(InstanceModel.MODEL_ID, subjectOf(to, InstanceModel.MODEL_ID, code)))
            .as("step 8b: the console of the app, on %s", to.name())
            .containsExactly(holder + " " + HohenheimCapabilities.CONSOLE);
        assertThat(rightsOn(SiteModel.MODEL_ID, subjectOf(to, SiteModel.MODEL_ID, siteCode)))
            .as("step 8b: its site").containsExactly(holder + " " + HohenheimCapabilities.MANAGE);
        assertThat(rightsOn(InstanceModel.MODEL_ID, appBefore)).as("step 8b: none on the app left").isEmpty();
        assertThat(rightsOn(SiteModel.MODEL_ID, siteBefore)).as("step 8b: nor on its site").isEmpty();

        // 9. The source's run of the move stays readable by its operator, its app in the trash.
        assertThat(source.ask("run " + runCode.group()))
            .as("step 9: the source's run, read through the trash").startsWith("run "
                + OperationRunStatus.SUCCEEDED.name() + " | The app can move");

        // 10. The target tells that the app landed to the server it came from alone: another server asking how a move
        //     of that code to it stands hears there is none.
        assertThat(target.ask("settled " + code + " " + tokenOf(from))).as("step 10: to %s", from.name())
            .isEqualTo("settled landed");
        Server another = List.of(ROBBEDOES, KUIFJE, HADDOCK).stream().filter(server -> server != from && server != to)
            .findFirst().orElseThrow();
        assertThat(target.ask("settled " + code + " " + tokenOf(another))).as("step 10: to %s", another.name())
            .isEqualTo("settled none");
    }

    /**
     * An app moves there, back, and there again: each server it comes back to holds what its earlier move away left
     * in the trash, whose address is the app's own, and replaces it once the app landed. After every leg the app runs
     * with its file and variables on the server it went to alone, which alone serves its address and holds no
     * leftover, the server it left keeps exactly one in its trash, and the master's record points at it. Before the
     * second leg Kuifje's leftover holds its codes again, as a move away whose give-up never ran leaves them, and
     * another living site's address holds the app's address code: that landing fails after its sites landed and
     * gives every code back, the app runs on Haddock again; freed, the next try takes the leftover's codes over. The
     * last goes to a Haddock whose public IPv4 is not set: the run says before anything stops that its addresses need
     * pointing by hand, and the record stays. The server an app left passes a visitor of its address on to the
     * server it went to, by https to that server's public address (over plain http for a name no certificate covers
     * there, asked over plain http), until the record's TTL ran out, when it ends by itself with the certificate it
     * kept for it, takes the moved name off a certificate that names one it keeps too (which named both until then,
     * and dialled the moved one https), and answers it as a name it does not know; a move back ends that
     * forward before the app lands, a failed landing leaves no other site holding the address, and the server an app
     * lands on never refuses or fails a TLS handshake for the address once it answered one.
     */
    @Test
    void anAppMovesThereAndBackAndThereAgain() throws Exception {
        String name = "shop-round-trip";
        MADE.add(name);
        String hostname = name + "." + ZONE;
        String[] made = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + hostname))
            .split(" ");
        String code = made[1];
        int record = DnsFixtures.record(zone, name, "A", KUIFJE_IP);
        // The record's old answer is kept five minutes, so each forward lasts that long.
        Models.get(DnsRecordModel.class).find().where(DnsRecordModel.ID.eq(record))
            .assign(DnsRecordModel.TTL, 300).updateAll();
        // Both servers run their proxy and reach each other's public address. Their forwards trust the self-signed
        // certificate the app is served with as the certificate they hold for its names, and nothing else: no other
        // trust is set on either proxy's dials (a2c and a2d dial through it).
        int kuifjeHttps = closedPort();
        int haddockHttps = closedPort();
        int kuifjeHttp = Integer.parseInt(after("proxy ", kuifje.ask("proxy " + kuifjeHttps)));
        int haddockHttp = Integer.parseInt(after("proxy ", haddock.ask("proxy " + haddockHttps)));
        assertThat(kuifje.ask("route-address " + HADDOCK_IP + " " + haddockHttps)).isEqualTo("ok");
        assertThat(haddock.ask("route-address " + KUIFJE_IP + " " + kuifjeHttps)).isEqualTo("ok");
        // Another name of its site, with a certificate of its own that also names an address Kuifje keeps; its
        // record keeps its old answer five minutes too.
        assertThat(kuifje.ask("shared-name " + name + "-site " + name + "-shared-cert shared-" + hostname + " stays-"
            + hostname)).isEqualTo("ok");
        int sharedRecord = DnsFixtures.record(zone, "shared-" + name, "A", KUIFJE_IP);
        Models.get(DnsRecordModel.class).find().where(DnsRecordModel.ID.eq(sharedRecord))
            .assign(DnsRecordModel.TTL, 300).updateAll();
        assertThat(kuifje.ask("trust none")).isEqualTo("ok");
        assertThat(haddock.ask("trust none")).isEqualTo("ok");
        // Another name of its site that no certificate covers, with a redirect the server serving it answers; its
        // record in the master's zone keeps its old answer five minutes too, so the forward lasts as long.
        assertThat(kuifje.ask("plain-name " + name + "-site plain-" + hostname)).isEqualTo("ok");
        int plainRecord = DnsFixtures.record(zone, "plain-" + name, "A", KUIFJE_IP);
        Models.get(DnsRecordModel.class).find().where(DnsRecordModel.ID.eq(plainRecord))
            .assign(DnsRecordModel.TTL, 300).updateAll();
        // An address a person made on Haddock holds the slug of its site: it lands there under the next free one, and
        // takes its own again on Kuifje.
        assertThat(haddock.ask("site " + (name + "-site").toUpperCase(Locale.ROOT))).startsWith("site ");
        settleLinked();
        McpHttpSession assistant = assistant();
        List<Server> legs = List.of(KUIFJE, HADDOCK, KUIFJE, HADDOCK);
        // The codes it has where it was made: every leg lands it under these.
        String carried = kuifje.ask("moved-codes " + name);
        assertThat(carried).as("its codes where it was made").doesNotContain("none")
            .startsWith("moved-codes " + code + " ");
        try {
            for (int leg = 1; leg < legs.size(); leg++) {
                Server from = legs.get(leg - 1);
                Server to = legs.get(leg);
                String step = "leg " + leg + " (" + from.name() + " to " + to.name() + ")";
                boolean unaddressed = leg == 3;
                // N. The last leg goes to a Haddock without a public IPv4.
                if (unaddressed) {
                    assertThat(haddock.ask("hosting " + HADDOCK_FAKE_HOST + " none " + HADDOCK_UID))
                        .startsWith("hosting ");
                }
                // What the server it leaves holds of its certificates before each try, for a step about codes to say.
                String codesBefore = place(from).ask("cert-codes");
                if (leg == 2) {
                    cutLandingAfterItsSites(assistant, name, hostname, code, carried);
                }
                String codesBeforeMove = place(from).ask("cert-codes");
                // N. The master's tool moves it; from the second leg on, the server it goes to replaced its leftover.
                //    Throughout, a TLS handshake loop for the address runs against the server it goes to: once that
                //    server answers it at all, no handshake is refused or fails while the app lands there.
                Handshakes handshakes = new Handshakes(to == KUIFJE ? kuifjeHttps : haddockHttps, hostname);
                McpHttpSession.Answer moved;
                String run;
                Matcher runCode;
                try {
                    moved = assistant.call("app_move", Map.of("code", code, "to", "hohenheim",
                        InstanceOperations.TARGET_SERVER.getName(), to.name()));
                    assertThat(moved.error()).as(step + ": " + moved.text()).isFalse();
                    runCode = RUN_CODE.matcher(moved.text());
                    assertThat(runCode.find()).as(step + ": a run").isTrue();
                    run = McpCalls.followed(assistant, runCode.group(), step).text();
                } finally {
                    handshakes.close();
                }
                assertThat(handshakes.failuresOnceAnswered()).as(step + ": once %s answered TLS for the address, it"
                    + " never refused or failed it during the landing", to.name()).isEmpty();
                assertThat(run).as(step + ": the run, what the two servers said:\n%s", moveLines())
                    .contains("status: succeeded");
                if (leg > 1) {
                    assertThat(run).as(step + ": its leftover replaced").contains("The copy " + to.name()
                        + " kept in its trash from an earlier move away was deleted for good");
                }
                String warned = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                    .of("move_server_target_unaddressed_warning").withArg("server", to.name()));
                if (unaddressed) {
                    assertThat(run).as(step + ": said before anything stopped")
                        .contains("step 2: Ask the other server (done): " + to.name() + " takes it on " + to.host())
                        .contains(warned);
                    assertThat(run.indexOf(warned)).as(step + ": in step 2, before the stop")
                        .isLessThan(run.indexOf("step 3: "));
                } else {
                    assertThat(run).as(step + ": no warning").doesNotContain(warned);
                }
                Place source = place(from);
                Place target = place(to);
                String landed = after("holds ", target.ask("holds " + name)).split(" ")[0];
                assertThat(target.ask("volume-file " + landed + " " + MovingApps.FILE)).as(step + ": its file")
                    .isEqualTo("volume-file shop " + name);
                assertThat(target.ask("variables " + landed)).as(step + ": its variables")
                    .isEqualTo("variables " + MovingApps.VARIABLE + "=token-of-" + name);
                assertThat(target.ask("serves " + hostname)).as(step + ": served there")
                    .startsWith("serves " + name + "-site ");
                assertThat(source.ask("serves " + hostname)).as(step + ": served no more where it was")
                    .startsWith("serves none");
                for (Server elsewhere : List.of(ROBBEDOES, KUIFJE, HADDOCK)) {
                    if (elsewhere != to) {
                        assertThat(place(elsewhere).ask("holds " + name)).as(step + ": no live record on %s",
                            elsewhere.name()).isEqualTo("holds none");
                    }
                }
                assertThat(source.ask("leftovers " + name)).as(step + ": one leftover where it was")
                    .isEqualTo("leftovers 1");
                assertThat(target.ask("leftovers " + name)).as(step + ": none where it runs")
                    .isEqualTo("leftovers 0");
                // N. The codes travel with it and stay: also once the minute check's renumbering of the codes a join
                //    left below this server's blocks ran there, as it does within a minute of every landing.
                assertThat(target.ask("codes-follow-up")).as(step + ": the renumbering ran")
                    .isEqualTo("codes-follow-up true");
                String codes = target.ask("moved-codes " + name);
                assertThat(codes).as(step + ": the same codes as where it was; where it was, before the cut: %s;"
                    + " before the move: %s; after: %s; where it went, after: %s; what the servers said:%n%s",
                    codesBefore, codesBeforeMove, source.ask("cert-codes"), target.ask("cert-codes"),
                    codeLines()).isEqualTo(carried);
                String site = name + "-site";
                String numbered = to == HADDOCK ? site + "-2" : site;
                assertThat(target.ask("site-slugs " + site)).as(step + ": its site's slug")
                    .isEqualTo("site-slugs " + numbered + " none");
                assertThat(run).as(step + ": its outcome names the slug its site has there")
                    .contains(slugWords(site, to == HADDOCK ? site : site + "-2", from, numbered, to));
                assertThat((String) Models.get(DnsRecordModel.class).find().noCache()
                    .where(DnsRecordModel.ID.eq(record)).first().get(DnsRecordModel.VALUE))
                    .as(step + ": the master's record").isEqualTo(unaddressed ? from.ip() : to.ip());
                forwardSteps(leg, step, name, hostname, run, kuifjeHttp, kuifjeHttps, haddockHttp, haddockHttps);
                settleLinked();
            }
        } finally {
            haddock.ask("hosting " + HADDOCK_FAKE_HOST + " " + HADDOCK_IP + " " + HADDOCK_UID);
        }
    }

    /**
     * An address of its own moves between servers as an app does, by the same tool and by the same Move tab: Kuifje's
     * address with files of its own (nested, one of a few MB, under its own limit), a hostname with a certificate, a
     * redirect and a protected path lands on the master with every file byte for byte, every code kept and the path
     * guarded by the master's access list of the same name, which the outcome says; an upload during the move is
     * refused in the move's words on Kuifje (a file tool's write at once) and the same upload succeeds on the master
     * after, Kuifje staging nothing of its files as it sends them; Kuifje forwards the name,
     * holds no file of it and refuses to restore its record; the master's zone points at the master and the code lives
     * there. A save of its settings by the tool or a stale write neither drops nor sets its move facts, and no read
     * shows them. Then it moves back by the master's Move tab and Kuifje replaces what its move away left, its name
     * still served.
     */
    @Test
    void anAddressOfItsOwnMovesThereAndBackWithItsFiles() throws Exception {
        String name = "files-round-trip";
        ADDRESSES.add(name);
        String hostname = name + "." + ZONE;
        assertThat(kuifje.ask("local-ip " + KUIFJE_IP)).isEqualTo("ok");
        assertThat(place(ROBBEDOES).ask("local-ip " + MASTER_IP)).isEqualTo("ok");
        try {
            // 1. Kuifje holds the address: three files, a redirect, a protected path and a certificate; the master's
            //    zone points its name at Kuifje.
            String[] made = after("site ", kuifje.ask("own-files-site " + name + " " + hostname + " 50")).split(" ");
            String code = made[1];
            String certificate = made[2];
            String files = kuifje.ask("site-files " + name);
            assertThat(files).as("step 1: its files").startsWith("site-files 3 ");
            String codes = kuifje.ask("site-codes " + name);
            assertThat(codes).as("step 1: its codes").startsWith("site-codes " + code + " ").doesNotContain("none");
            int record = DnsFixtures.record(zone, name, "A", KUIFJE_IP);
            settleLinked();
            // The Move tab on the master's page of Kuifje's address offers the master and says Kuifje serves it, as a
            // held app's tab does.
            List<MoveServerView> offered = addressMoveRows(peer + "-" + made[0]);
            assertThat(serverRow(offered, ROBBEDOES).form()).as("step 1: the master can take it").isNotNull();
            assertThat(serverRow(offered, KUIFJE).form()).as("step 1: none where it is served").isNull();
            assertThat(serverRow(offered, KUIFJE).state()).as("step 1: Kuifje serves it").isEqualTo(MovingApps
                .english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_served_here").withArg("name", name)));

            // 2. The master's tool moves it to the master; while the master is told to land it, an upload to it on
            //    Kuifje, a rename of one of its files, a delete of another and a write by the file tool are refused
            //    in the move's words, the tool's at once, before it waits for the record the move holds. While
            //    Kuifje sends it, its staging folder holds nothing of the files. Once its records landed on the
            //    master and before its files did, the route table the master's proxy builds serves no site of it (a
            //    build that knows no move facts reads it disabled), a write, a rename and a delete there are refused
            //    in the move's words, and a move of it onward is refused as still arriving.
            String stagedBefore = kuifje.ask("staged " + code);
            String[] during = new String[10];
            AppMoveReceiver.checkpointPart = transfer -> {
                try {
                    if (during[9] == null) {
                        during[9] = kuifje.ask("staged " + code);
                    }
                } catch (Exception unasked) {
                    during[9] = "unasked " + unasked;
                }
            };
            AppMoveReceiver.checkpointLandOrder = transfer -> {
                try {
                    during[0] = kuifje.ask("site-upload " + name + " /late.txt late");
                    during[3] = kuifje.ask("site-change " + name + " /index.html /renamed.html");
                    during[4] = kuifje.ask("site-change " + name + " /docs/a/b.txt -");
                    during[8] = kuifje.ask("site-tool " + name + " /tool.txt tool");
                } catch (Exception unasked) {
                    during[0] = "unasked " + unasked;
                }
            };
            AppMoveReceiver.checkpointArriving = siteId -> {
                during[1] = MovingApps.routed(siteId);
                try {
                    during[2] = MovingApps.uploadedInto(siteId, "/early.txt", "early");
                    during[7] = refusedIn(() -> addressMoveAsked(String.valueOf(siteId), "Kuifje"));
                } catch (Exception unasked) {
                    during[2] = "unasked " + unasked;
                }
                during[5] = MovingApps.siteChange(siteId, "/index.html", "/renamed.html");
                during[6] = MovingApps.siteChange(siteId, "/docs/a/b.txt", "-");
            };
            McpHttpSession assistant = assistant();
            String run;
            try {
                run = moved(assistant, code, ROBBEDOES, "step 2");
            } finally {
                AppMoveReceiver.checkpointLandOrder = transfer -> {
                };
                AppMoveReceiver.checkpointArriving = siteId -> {
                };
                AppMoveReceiver.checkpointPart = transfer -> {
                };
            }
            assertThat(run).as("step 2: the run, what the servers said:\n%s", moveLines())
                .contains("status: succeeded")
                .contains("step 1: Check the address (done): The address can move: 3 files")
                .contains("step 3: Hold new uploads (done): New uploads to " + name + " wait for the move; it is"
                    + " served as before")
                .contains("step 6: Land it there (done): " + code + " is served on Robbedoes")
                .contains("outcome: " + code + " is served on Robbedoes now, with the same code.")
                .contains(code + " is in the trash of Kuifje without its files, which were removed there; it cannot"
                    + " be restored there.")
                .contains(guardedWords(name, ROBBEDOES, KUIFJE));
            String held = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_uploads_held")
                .withArg("name", name).withArg("server", ROBBEDOES.name()));
            assertThat(during[0]).as("step 2: an upload during the move").isEqualTo("site-upload refused " + held);
            assertThat(during[3]).as("step 2: a rename during the move").isEqualTo("site-change refused " + held);
            assertThat(during[4]).as("step 2: a delete during the move").isEqualTo("site-change refused " + held);
            assertThat(during[8]).as("step 2: a write by the file tool during the move, before it waits")
                .isEqualTo("site-tool unavailable " + held);
            assertThat(during[9]).as("step 2: Kuifje's staging folder while it sends").isEqualTo(stagedBefore);
            assertThat(during[1]).as("step 2: the arriving record on the master").isEqualTo("not routed");
            String arriving = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_arriving")
                .withArg("name", name));
            assertThat(during[2]).as("step 2: a write to it while it arrives").isEqualTo("site-upload refused "
                + arriving);
            assertThat(during[5]).as("step 2: a rename in it while it arrives").isEqualTo("site-change refused "
                + arriving);
            assertThat(during[6]).as("step 2: a delete in it while it arrives").isEqualTo("site-change refused "
                + arriving);
            assertThat(during[7]).as("step 2: a move of it onward while it arrives").isEqualTo(arriving);

            // 3. The master holds it, landed, under its code: every file byte for byte, its redirect and protected
            //    path with their codes, its name served with its certificate.
            assertThat(place(ROBBEDOES).ask("site-holds " + name)).as("step 3: on the master")
                .endsWith(" " + code + " none");
            assertThat(place(ROBBEDOES).ask("site-files " + name)).as("step 3: its files").isEqualTo(files);
            assertThat(place(ROBBEDOES).ask("site-codes " + name)).as("step 3: its codes").isEqualTo(codes);
            assertThat(place(ROBBEDOES).ask("serves " + hostname)).as("step 3: served there")
                .isEqualTo("serves " + name + " " + certificate);
            int landed = Integer.parseInt(after("site-holds ", place(ROBBEDOES).ask("site-holds " + name))
                .split(" ")[0]);
            assertThat(MovingApps.routed(landed)).as("step 3: in the route table the master's proxy builds")
                .isEqualTo("routed");
            assertThat(RawValues.map(Models.get(SiteModel.class).findById(landed).get(SiteModel.SETTINGS)))
                .as("step 3: how much one visitor may ask of it came along")
                .containsEntry(SiteVisitorLimits.AT_ONCE.key(), 12)
                .containsEntry(SiteVisitorLimits.PER_MINUTE.key(), 90);

            // 4. Kuifje serves it no more, forwards its name, holds none of its files and refuses to restore it.
            assertThat(kuifje.ask("site-holds " + name)).as("step 4: no live address on Kuifje")
                .isEqualTo("site-holds none");
            assertThat(kuifje.ask("serves " + hostname)).as("step 4: Kuifje serves it no site")
                .startsWith("serves none ");
            assertThat(kuifje.ask("site-stored " + name)).as("step 4: none of its files").isEqualTo("site-stored 0");
            assertThat(kuifje.ask("site-facts " + name)).as("step 4: its record forwards to the master, moved away")
                .isEqualTo("site-facts forward_to,forward_until,move_to_name,moved_to");
            assertThat(kuifje.ask("untrash-site " + name)).as("step 4: its trash refuses to restore it")
                .isEqualTo("untrash-site " + MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                    .of("move_address_moved_away").withArg("name", name).withArg("server", ROBBEDOES.name())));

            // 5. The master's zone points the name at the master, and the code lives there.
            assertThat((String) Models.get(DnsRecordModel.class).find().noCache().where(DnsRecordModel.ID.eq(record))
                .first().get(DnsRecordModel.VALUE)).as("step 5: repointed").isEqualTo(MASTER_IP);
            settleLinked();
            assertThat(CodeHomes.peerOf(code)).as("step 5: the code lives on the master").isNull();

            // 6. The upload refused during the move succeeds on the master now.
            assertThat(place(ROBBEDOES).ask("site-upload " + name + " /late.txt late")).as("step 6: uploaded")
                .isEqualTo("site-upload uploaded");

            // 7. Its move facts are the move's alone: a tool's save of its settings and a stale write keep them as
            //    stored, and no read shows them.
            assertThat(place(ROBBEDOES).ask("site-facts " + name)).as("step 7: landed from Kuifje")
                .isEqualTo("site-facts moved_from");
            McpHttpSession.Answer saved = assistant.call("address_static_files_set", Map.of("code", code,
                "own_files_limit_mb", 60));
            assertThat(saved.error()).as("step 7: " + saved.text()).isFalse();
            assertThat(place(ROBBEDOES).ask("site-facts " + name)).as("step 7: kept through the tool's save")
                .isEqualTo("site-facts moved_from");
            assertThat(place(ROBBEDOES).ask("plant-facts " + name)).isEqualTo("ok");
            assertThat(place(ROBBEDOES).ask("site-facts " + name)).as("step 7: a stale write neither drops nor sets"
                + " them").isEqualTo("site-facts moved_from");
            String read = assistant.call("read", Map.of("codes", List.of(code))).text();
            assertThat(read).as("step 7: its read: " + read).contains(name).doesNotContain("moved_from")
                .doesNotContain("move_to");

            // 8. It moves back by the master's Move tab: Kuifje is offered, the master serves it, and the form
            //    Kuifje's row draws, posted as the browser posts it, runs the move. Kuifje lands it with every file,
            //    the late one too, and its codes, and replaces what its move away left there; the master keeps exactly
            //    that leftover now, and the outcome says which list guards its path on Kuifje.
            // Kuifje still passes the name on from the move away, its forward lasting the record's TTL, and holds
            // the certificate row it kept for that forward.
            assertThat(kuifje.ask("passes-on " + hostname)).as("step 8: Kuifje's forward still runs")
                .isEqualTo("passes-on true");
            String keptRow = kuifje.ask("cert-rows " + hostname);
            assertThat(keptRow).as("step 8: the row Kuifje kept for its forward").matches("cert-rows \\d+");
            String filesThen = place(ROBBEDOES).ask("site-files " + name);
            assertThat(filesThen).as("step 8: four files now").startsWith("site-files 4 ");
            List<MoveServerView> back = addressMoveRows(after("site-holds ", place(ROBBEDOES).ask("site-holds "
                + name)).split(" ")[0]);
            assertThat(serverRow(back, ROBBEDOES).state()).as("step 8: the master serves it").isEqualTo(MovingApps
                .english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_served_here").withArg("name", name)));
            PageFormState form = serverRow(back, KUIFJE).form();
            assertThat(form).as("step 8: Kuifje can take it").isNotNull();
            PanelResourceCalls.submitTabForm(HohenheimSlugs.ADMIN, HohenheimSlugs.SITES, form, Map.of(),
                TenantConduits.operator());
            OperationRun started = OperationRuns.ofInvocation(UUID.fromString(form.hidden().stream()
                .filter(hidden -> hidden.name().equals(CmsEndpoints.INVOCATION_PARAM.getName())).findFirst()
                .orElseThrow().value()), TenantConduits.operator());
            assertThat(started).as("step 8: the tab started a run").isNotNull();
            OperationRun ended = ended(started.id());
            assertThat(ended.status()).as("step 8: the run back, what the servers said:\n%s", moveLines())
                .isEqualTo(OperationRunStatus.SUCCEEDED);
            assertThat(MovingApps.english(ended.outcome())).as("step 8: its outcome")
                .contains(code + " is served on Kuifje now, with the same code.")
                .contains(guardedWords(name, KUIFJE, ROBBEDOES))
                .contains(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_leftover_replaced")
                    .withArg("server", "Kuifje")))
                .doesNotContain("internal name").doesNotContain("backups");
            assertThat(kuifje.ask("site-holds " + name)).as("step 8: on Kuifje").endsWith(" " + code + " none");
            assertThat(kuifje.ask("site-files " + name)).as("step 8: its files").isEqualTo(filesThen);
            assertThat(kuifje.ask("site-codes " + name)).as("step 8: its codes").isEqualTo(codes);
            assertThat(kuifje.ask("site-leftovers " + name)).as("step 8: Kuifje's leftover replaced")
                .isEqualTo("site-leftovers 0");
            assertThat(place(ROBBEDOES).ask("site-leftovers " + name)).as("step 8: the master's")
                .isEqualTo("site-leftovers 1");
            assertThat(place(ROBBEDOES).ask("site-stored " + name)).as("step 8: none of its files on the master")
                .isEqualTo("site-stored 0");
            // The master trashed its copy as the move's own retire: its name is handed on to Kuifje, still served.
            answersAt(record, hostname, KUIFJE, "step 8");
            // 8b. Its landing ended the forward Kuifje still ran: the one certificate row naming it on Kuifje is the
            //     one its landing made, which Kuifje's TLS answers it with, and the row the move away kept went.
            assertThat(kuifje.ask("passes-on " + hostname)).as("step 8b: the forward ended")
                .isEqualTo("passes-on false");
            assertThat(kuifje.ask("cert-rows " + hostname)).as("step 8b: one row names it, not the kept one")
                .matches("cert-rows \\d+").isNotEqualTo(keptRow);
            assertThat(kuifje.ask("serves " + hostname)).as("step 8b: answered over https with that certificate")
                .isEqualTo("serves " + name + " " + certificate);

            // 9. It moves to the master a second time, by the tool: the master replaces what its move away left there,
            //    every file and code lands again, and each server keeps the address's own slug, no suffix grown.
            String filesAgain = kuifje.ask("site-files " + name);
            assertThat(moved(assistant, code, ROBBEDOES, "step 9")).as("step 9: the run, what the servers said:\n%s",
                moveLines()).contains("status: succeeded")
                .contains("outcome: " + code + " is served on Robbedoes now, with the same code.");
            assertThat(place(ROBBEDOES).ask("site-files " + name)).as("step 9: its files").isEqualTo(filesAgain);
            assertThat(place(ROBBEDOES).ask("site-codes " + name)).as("step 9: its codes").isEqualTo(codes);
            assertThat(place(ROBBEDOES).ask("site-slugs " + name)).as("step 9: the master's leftover replaced")
                .isEqualTo("site-slugs " + name + " none");
            assertThat(kuifje.ask("site-slugs " + name)).as("step 9: Kuifje keeps one leftover, its slug its own")
                .isEqualTo("site-slugs none " + name);

            // 10. And back to Kuifje a second time, by the tool once the servers synced: Kuifje replaces its
            //     leftover, the master keeps one.
            settleLinked();
            assertThat(moved(assistant, code, KUIFJE, "step 10")).as("step 10: the run, what the servers said:\n%s",
                moveLines()).contains("status: succeeded")
                .contains("outcome: " + code + " is served on Kuifje now, with the same code.");
            assertThat(kuifje.ask("site-files " + name)).as("step 10: its files").isEqualTo(filesAgain);
            assertThat(kuifje.ask("site-codes " + name)).as("step 10: its codes").isEqualTo(codes);
            assertThat(kuifje.ask("site-slugs " + name)).as("step 10: Kuifje's leftover replaced")
                .isEqualTo("site-slugs " + name + " none");
            assertThat(place(ROBBEDOES).ask("site-slugs " + name)).as("step 10: the master keeps one leftover")
                .isEqualTo("site-slugs none " + name);
        } finally {
            kuifje.ask("local-ip none");
            place(ROBBEDOES).ask("local-ip none");
        }
    }

    /**
     * A name two addresses of their own serve moves whole: Kuifje's site at the root of a name and the one answering
     * under its /.well-known, with one certificate and one access list between them, go to Haddock when the first is
     * asked, and back when the second is. Visitors ask both paths over https without a pause throughout, of the
     * server the name's DNS answers and of the one it leaves, whose old answers live on: every one gets the page of
     * the site at that path, first where the sites were, then where they are, through the forward each keeps. Both
     * keep their files, codes and list, and each server keeps one leftover of each. A move back that stops once the
     * records landed takes both back: Haddock serves both, and each leftover on Kuifje has its slug again.
     */
    @Test
    void aNameTwoAddressesServeMovesWholeThereAndBack() throws Exception {
        String name = "shared-name";
        String known = name + "-known";
        ADDRESSES.addAll(List.of(name, known));
        String hostname = name + "." + ZONE;
        int kuifjeHttps = closedPort();
        int haddockHttps = closedPort();
        kuifje.ask("proxy " + kuifjeHttps);
        haddock.ask("proxy " + haddockHttps);
        assertThat(kuifje.ask("route-address " + HADDOCK_IP + " " + haddockHttps)).isEqualTo("ok");
        assertThat(haddock.ask("route-address " + KUIFJE_IP + " " + kuifjeHttps)).isEqualTo("ok");
        assertThat(kuifje.ask("trust none")).isEqualTo("ok");
        assertThat(haddock.ask("trust none")).isEqualTo("ok");
        assertThat(kuifje.ask("local-ip " + KUIFJE_IP)).isEqualTo("ok");
        assertThat(haddock.ask("local-ip " + HADDOCK_IP)).isEqualTo("ok");
        Map<String, Integer> ports = Map.of(KUIFJE_IP, kuifjeHttps, HADDOCK_IP, haddockHttps);
        try {
            // 1. Kuifje serves both, the name's record points at it, its old answer kept five minutes.
            String[] made = after("sites ", kuifje.ask("shared-name-sites " + name + " " + hostname)).split(" ");
            int record = DnsFixtures.record(zone, name, "A", KUIFJE_IP);
            DnsZoneStore.INSTANCE.reload();
            Models.get(DnsRecordModel.class).find().where(DnsRecordModel.ID.eq(record))
                .assign(DnsRecordModel.TTL, 300).updateAll();
            Map<String, String> held = new LinkedHashMap<>();
            for (String site : List.of(name, known)) {
                for (String asked : List.of("site-files ", "site-codes ")) {
                    held.put(asked + site, kuifje.ask(asked + site));
                }
            }
            settleLinked();
            McpHttpSession assistant = assistant();

            // 2. Asked for the one at the root, the move says the other goes along and takes both to Haddock.
            String run;
            try (Visits visits = new Visits(ports, hostname, KUIFJE_IP, name, known)) {
                run = moved(assistant, made[1], HADDOCK, "step 2");
                assertThat(visits.unanswered()).as("step 2: visitors of either path while both moved, what the servers"
                    + " said:\n%s", moveLines()).isEmpty();
            }
            assertThat(run).as("step 2: the run, what the servers said:\n%s", moveLines())
                .contains("status: succeeded")
                .contains(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_sharers_along")
                    .withArg("addresses", made[3] + " " + known)));
            sharedNameServedBy(HADDOCK, KUIFJE, held, name, "step 2");
            answersAt(record, hostname, HADDOCK, "step 2");
            assertThat(kuifje.ask("site-facts " + known)).as("step 2: the other one forwards as well, moved away")
                .isEqualTo("site-facts forward_to,forward_until,move_to_name,moved_to");

            // 3. Moving back, Kuifje restarts once the records landed: both are taken back, each leftover's slug its
            //    own again, and Haddock serves both as before.
            settleLinked();
            assertThat(kuifje.ask("restart-while-landing on")).isEqualTo("ok");
            try {
                assertThat(moved(assistant, made[1], KUIFJE, "step 3")).as("step 3: the run, what the servers"
                    + " said:\n%s", moveLines()).doesNotContain("status: succeeded");
            } finally {
                kuifje.ask("restart-while-landing off");
            }
            assertThat(kuifje.ask("landing-restarted")).as("step 3: what its boot left").isEqualTo(
                "landing-restarted taken-back");
            sharedNameServedBy(HADDOCK, KUIFJE, held, name, "step 3");
            for (String site : List.of(name, known)) {
                assertThat(kuifje.ask("site-slugs " + site)).as("step 3: the leftover's slug").isEqualTo(
                    "site-slugs none " + site);
                assertThat(haddock.ask("site-facts " + site)).as("step 3: no move stored").isEqualTo(
                    "site-facts moved_from");
            }

            // 4. Asked for the one under /.well-known, both move back: Kuifje replaces both leftovers and its
            //    forwards end.
            try (Visits visits = new Visits(ports, hostname, HADDOCK_IP, name, known)) {
                run = moved(assistant, made[3], KUIFJE, "step 4");
                assertThat(visits.unanswered()).as("step 4: visitors of either path while both moved, what the servers"
                    + " said:\n%s", moveLines()).isEmpty();
            }
            assertThat(run).as("step 4: the run, what the servers said:\n%s", moveLines())
                .contains("status: succeeded")
                .contains(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_leftover_replaced")
                    .withArg("server", "Kuifje")));
            sharedNameServedBy(KUIFJE, HADDOCK, held, name, "step 4");
            answersAt(record, hostname, KUIFJE, "step 4");
            assertThat(kuifje.ask("passes-on " + hostname)).as("step 4: Kuifje's forwards ended")
                .isEqualTo("passes-on false");
            assertThat(kuifje.ask("cert-rows " + hostname)).as("step 4: one certificate row names it there")
                .matches("cert-rows \\d+");
        } finally {
            kuifje.ask("local-ip none");
            haddock.ask("local-ip none");
        }
    }

    /** Both addresses of the shared name are live on {@code on} as they were made, and in the trash of {@code left}. */
    private static void sharedNameServedBy(Server on, Server left, Map<String, String> held, String name, String step)
            throws Exception {
        for (Map.Entry<String, String> asked : held.entrySet()) {
            assertThat(place(on).ask(asked.getKey())).as("%s: %s on %s", step, asked.getKey(), on.name())
                .isEqualTo(asked.getValue());
        }
        for (String site : List.of(name, name + "-known")) {
            assertThat(place(on).ask("site-leftovers " + site)).as("%s: %s on %s", step, site, on.name())
                .isEqualTo("site-leftovers 0");
            assertThat(place(left).ask("site-holds " + site)).as("%s: %s on %s", step, site, left.name())
                .isEqualTo("site-holds none");
            assertThat(place(left).ask("site-leftovers " + site)).as("%s: %s on %s", step, site, left.name())
                .isEqualTo("site-leftovers 1");
            assertThat(place(left).ask("site-stored " + site)).as("%s: files of %s on %s", step, site, left.name())
                .isEqualTo("site-stored 0");
        }
        // The one list both name moved with them.
        assertThat(place(on).ask("lists-named " + name)).as("%s: its list", step).isEqualTo("lists-named 1");
        assertThat(place(left).ask("lists-named " + name)).as("%s: no copy of it", step).isEqualTo("lists-named 0");
    }

    /**
     * Visitors of the root page and of /.well-known of one name over https, one after another until closed: at the
     * server the master's name server answers for the name now, and at the one the name leaves.
     */
    private static final class Visits implements AutoCloseable {

        private final List<String> unanswered = new CopyOnWriteArrayList<>();
        private final AtomicInteger rounds = new AtomicInteger();
        private final Thread loop;
        private volatile boolean running = true;

        Visits(Map<String, Integer> ports, String hostname, String left, String root, String known) {
            this.loop = Thread.ofVirtual().name("visits").start(() -> {
                while (this.running) {
                    Set<String> servers = new LinkedHashSet<>(List.of(left));
                    try {
                        answered(hostname, Type.A).forEach(answer -> servers.add(answer.substring("A ".length())));
                    } catch (Exception unasked) {
                        this.unanswered.add("no DNS answer: " + unasked);
                    }
                    for (String server : servers) {
                        visit(ports.get(server), hostname, server, "/index.html", "index.html of " + root);
                        visit(ports.get(server), hostname, server, "/.well-known/matrix/server.txt",
                            "matrix/server.txt of " + known);
                    }
                    this.rounds.incrementAndGet();
                }
            });
        }

        private void visit(int port, String hostname, String server, String path, String page) {
            String answer;
            try {
                answer = https(port, hostname, path);
            } catch (Exception failed) {
                answer = String.valueOf(failed);
            }
            if (!answer.startsWith("HTTP/1.1 200") || !answer.contains(page)) {
                this.unanswered.add(server + path + ": " + answer.lines().findFirst().orElse("nothing"));
            }
        }

        /** @return each visit that did not get its page, after one more whole round now */
        List<String> unanswered() {
            int now = this.rounds.get();
            Poll.until("a round of visits", Duration.ofSeconds(10), Duration.ofMillis(20),
                () -> this.rounds.get() > now + 1);
            return this.unanswered.stream().distinct().toList();
        }

        @Override
        public void close() throws InterruptedException {
            this.running = false;
            this.loop.join(Duration.ofSeconds(10));
        }
    }

    /**
     * What guards an address of its own moves with it: the master's download site, behind a password on a list only
     * it uses and with a protected path /files on a list made with it whose group holds a signed-link rule (the secret
     * in force and the one it replaced, still in its grace time), moves to Kuifje by the tool. Kuifje guards it from
     * the first request it serves there: the password is asked, and a link signed on the master before the move opens
     * /files with either secret and nothing opens it without a signature. Both lists, their rules in their nesting
     * and the path keep their codes, and the master keeps no copy of either list. It moves back, and the master holds
     * the same lists under the same codes and secrets: it signs the link signed before the first move again.
     */
    @Test
    void whatGuardsAnAddressMovesWithItThereAndBack() throws Exception {
        String name = "guarded-trip";
        ADDRESSES.add(name);
        String hostname = name + "." + ZONE;
        // 1. The master holds the address and its guards; two links to /files/build.txt are signed there, one with
        //    the secret in force, one with the secret it replaced.
        String code = after("guarded ", MovingApps.guardedAddress(name, hostname)).split(" ")[1];
        String guards = MovingApps.guardCodes(name);
        assertThat(guards).as("step 1: its guards").startsWith("guard-codes site AL").contains(" | PP")
            .contains(" basic_auth ").contains(" group ").contains(" signed_link ");
        long expires = Now.instant().plus(Duration.ofHours(1)).getEpochSecond();
        String signed = MovingApps.signedPath(name, "/files/build.txt", false, expires);
        String signedOld = MovingApps.signedPath(name, "/files/build.txt", true, expires);
        settleLinked();

        // 2. The master's tool moves it to Kuifje; the outcome names each list that moved along, and no namesake.
        //    While its files are packed, its record is held already and its lists with it: the master's operator
        //    renaming the list that guards it is refused in the move's words, so what was sent is what is held.
        McpHttpSession assistant = assistant();
        AtomicReference<String> renamed = new AtomicReference<>();
        MovedAddress.packing = stream -> {
            if (renamed.get() == null) {
                renamed.set(CompletableFuture.supplyAsync(() -> MovingApps.listRename(name + " door",
                    name + " renamed")).join());
            }
            return stream;
        };
        String run;
        try {
            run = moved(assistant, code, KUIFJE, "step 2");
        } finally {
            MovedAddress.packing = UnaryOperator.identity();
        }
        assertThat(renamed.get()).as("step 2: a rename of its list while it is packed").isEqualTo("list-rename refused "
            + MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_list_held")
                .withArg("list", name + " door").withArg("move", HohenheimMicrocopy.INSTANCE_MIGRATE
                    .of("move_address_moving").withArg("name", name).withArg("server", "Kuifje"))));
        assertThat(run).as("step 2: the run, what the servers said:\n%s", moveLines()).contains("status: succeeded")
            .contains(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_list_moved")
                .withArg("list", name + " door").withArg("server", "Kuifje")))
            .contains(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_list_moved")
                .withArg("list", name + " /files").withArg("server", "Kuifje")))
            .doesNotContain("is guarded on Kuifje by the access list");

        // 3. Kuifje guards it from the first request it serves there: the password, then the signed links.
        int kuifjeHttp = kuifjeProxy();
        assertThat(statusAt(kuifjeHttp, hostname, "/index.html", false)).as("step 3: without the password")
            .isEqualTo(401);
        assertThat(statusAt(kuifjeHttp, hostname, "/index.html", true)).as("step 3: with it").isEqualTo(200);
        assertThat(statusAt(kuifjeHttp, hostname, "/files/build.txt", true)).as("step 3: /files without a signature")
            .isBetween(400, 499);
        assertThat(statusAt(kuifjeHttp, hostname, signed, true))
            .as("step 3: a link signed on the master before the move").isEqualTo(200);
        assertThat(statusAt(kuifjeHttp, hostname, signedOld, true))
            .as("step 3: a link signed with the secret it replaced, in its grace time").isEqualTo(200);

        // 4. Its lists, their rules and its path kept their codes there; the master keeps no copy of either list.
        //    Kuifje files what its landing saved as the master's operator it spoke for, never as a visitor no one
        //    signed in as: the landing is a link call with no signed-in person, its mover named by its ticket.
        assertThat(kuifje.ask("guard-codes " + name)).as("step 4: the same codes on Kuifje").isEqualTo(guards);
        assertThat(MovingApps.listsNamed(name)).as("step 4: no list of it left on the master")
            .isEqualTo("lists-named 0");
        assertThat(kuifje.ask("site-history " + name)).as("step 4: who Kuifje files its landing's saves as")
            .startsWith("site-history CREATE:zenit:spoken_for:").doesNotContain(":null:");

        // 5. It moves back by the tool: the master holds the same lists, codes and secrets, and Kuifje no copy.
        settleLinked();
        assertThat(moved(assistant, code, ROBBEDOES, "step 5")).as("step 5: the run back, what the servers said:\n%s",
            moveLines()).contains("status: succeeded");
        assertThat(MovingApps.guardCodes(name)).as("step 5: the same codes on the master").isEqualTo(guards);
        assertThat(kuifje.ask("lists-named " + name)).as("step 5: no list of it left on Kuifje")
            .isEqualTo("lists-named 0");
        assertThat(MovingApps.signedPath(name, "/files/build.txt", false, expires))
            .as("step 5: the secret in force signs the same link").isEqualTo(signed);
        assertThat(MovingApps.signedPath(name, "/files/build.txt", true, expires))
            .as("step 5: and the one it replaced").isEqualTo(signedOld);
    }

    /** @return the plain http port of Kuifje's proxy, started once for the class's journeys */
    private static int kuifjeProxy() throws Exception {
        String running = after("proxy ", kuifje.ask("proxy-port"));
        return Integer.parseInt("none".equals(running) ? after("proxy ", kuifje.ask("proxy " + closedPort()))
            : running);
    }

    /**
     * @return the status a plain http GET of {@code target} on {@code host} answers at the loopback port, asked as
     *         {@link MovingApps#DOOR_USER} by password when {@code signedIn}
     */
    private static int statusAt(int port, String host, String target, boolean signedIn) throws Exception {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            String password = signedIn ? "Authorization: Basic " + Base64.getEncoder().encodeToString(
                (MovingApps.DOOR_USER + ":" + MovingApps.DOOR_PASSWORD).getBytes(StandardCharsets.UTF_8)) + "\r\n" : "";
            socket.getOutputStream().write(("GET " + target + " HTTP/1.1\r\nHost: " + host + "\r\n" + password
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return Integer.parseInt(answer.substring("HTTP/1.1 ".length(), "HTTP/1.1 ".length() + 3));
        }
    }

    /** An address move that cannot go, or whose landing answer is lost, each a row of the address rows table. */
    enum AddressRow {
        /** Kuifje's site that serves an app, asked alone: it moves with its app. */
        SERVES_APP,
        /** The master's static site serving a folder of its host. */
        HOST_FOLDER,
        /** Kuifje, the target, has no room for the master's address: the numbers in the words, nothing changed. */
        NO_ROOM,
        /**
         * Kuifje, the target, runs a build that does not know the call an address's ticket is: refused in words naming
         * Kuifje, nothing changed.
         */
        OLDER_TARGET,
        /** Asked on Kuifje's own panel: it is moved from the master. */
        ON_ITS_OWN_PANEL,
        /** The master landed Kuifje's address and its answer was lost: settled landed. */
        LANDED_ANSWER_LOST,
        /** Kuifje never asked the master to land it: settled not landed, served on Kuifje again. */
        UNLANDED_ANSWER_LOST,
        /** Kuifje stops right after it ordered the landing; its boot settles the move: landed, it leaves Kuifje. */
        SOURCE_RESTARTS_AFTER_LAND_ORDER,
        /**
         * As SOURCE_RESTARTS_AFTER_LAND_ORDER, and a person trashed the landed copy on the master meanwhile: a landing is
         * evidence in the trash too, so Kuifje still takes it out of service, never serving it beside a restorable copy.
         */
        LANDED_COPY_TRASHED,
        /**
         * Kuifje's retire breaks right after it took the address out of service: none of it is served there and its
         * files are still there; its boot, finding it leaving in the trash, finishes it.
         */
        RETIRE_BREAKS_OUT_OF_SERVICE,
        /** Kuifje's retire breaks right after it removed the files: its boot finishes it as well. */
        RETIRE_BREAKS_FILES_REMOVED,
        /**
         * Kuifje's storage refuses a file the retire removes: the outcome says the files stay and Kuifje removes them
         * again; the address stays leaving, out of service, until its boot removes them and ends it.
         */
        FILES_KEPT,
        /**
         * Kuifje reads no access list the master's plan names, as from a master that did not pass them on: the
         * master's address with a guarded path is refused before anything starts, never landed with a path dropped.
         */
        ACCESS_LISTS_UNREAD,
        /**
         * A file lands on the master changed after its records landed: the landing takes back exactly what it made and
         * nothing that was there before, no file left in its place; Kuifje serves it again and takes uploads again.
         */
        LANDING_FAILS_AFTER_RECORDS,
        /**
         * As LANDING_FAILS_AFTER_RECORDS, and the take-back breaks once after the record went to the trash: the settle
         * Kuifje asks finds it arriving in the trash and finishes the take-back, so the move ends not landed.
         */
        TAKE_BACK_BREAKS_AFTER_TRASH,
        /**
         * Moving back to Kuifje, Kuifje restarts once the records landed: its boot takes them back and gives what the
         * move away left there its slug back; the master serves it again.
         */
        TARGET_RESTARTS_WHILE_LANDING,
        /**
         * Kuifje counts no byte free on any disk: its address moves to the master all the same, every file served
         * there and none kept on Kuifje.
         */
        SOURCE_WITHOUT_ROOM,
        /**
         * An address a person made on Kuifje holds the slug of the master's: a landing taken back leaves both sides
         * as they were, then it lands under the next free slug, finds its own back on the master, and lands under the
         * next free one again while the other is in Kuifje's trash; each outcome names the slug it has there, also of
         * a landing whose answer was lost.
         */
        SLUG_TAKEN_THERE,
        /**
         * The same, with the permission of the visitors of the master's address named by its slug: refused as the
         * other server is asked, before anything stops, naming the address in the way, in Kuifje's trash too; once
         * Kuifje's provider names the permission itself, it lands. Kuifje's move to Haddock is refused there the same
         * way for the slug it gave up, and back on the master it has that slug, so the permission is what it was.
         */
        SLUG_NAMES_PERMISSION,
        /**
         * A file of Kuifje's address reads otherwise as it is sent than as it was measured, in content and then in
         * size: each time the move ends in the same words, its landing never ordered, and Kuifje serves the address
         * as it was.
         */
        FILES_CHANGE_WHILE_SENT,
        /**
         * The master's address is guarded by a list another site of the master names too, which Kuifje holds none of
         * by that name: refused before anything starts in words naming the site, the list and Kuifje.
         */
        SHARED_SITE_LIST_LACKING,
        /** The master's address signs its visitors in with a provider Kuifje holds none of by that name: refused. */
        PROVIDER_LACKING,
        /**
         * Kuifje runs a build before access lists moved with a site: the master's address guarded by a list only it
         * uses is refused before anything starts, never landed open there.
         */
        OLDER_TARGET_SITE_GUARD,
        /**
         * Kuifje runs a build before access lists moved with a site: the master's address whose path is guarded by a
         * list only it uses moves as that build moves it, the path landing on Kuifje's list of the same name, the
         * master keeping its own list as that build did.
         */
        OLDER_TARGET_OWN_PATH_LIST,
        /**
         * The master's address is guarded by a list another site of the master names too, which Kuifje holds twice by
         * that name: Kuifje refuses its ticket before anything starts, in words naming the name and the count.
         */
        NAMESAKE_AMBIGUOUS,
        /**
         * The master sends as a build before what guards a site moved did: its address guarded by a list only it uses
         * arrives on Kuifje marked as left behind, and Kuifje refuses the landing in words naming the site; the master
         * serves it again as after any failed landing, never landed open there. The run says Kuifje's words alone.
         */
        OLDER_SOURCE_SITE_GUARD,
        /**
         * Kuifje's address is guarded by a list a disabled site of Kuifje names too: it stays on Kuifje and the address
         * lands on the master's namesake. The landing's answer is lost, the staying holder is gone before Kuifje's boot
         * settles the move: the list still stays, never judged sent along by a carry made again.
         */
        SETTLED_LANDING_KEEPS_SHARED_LIST,
        /**
         * Kuifje's address is guarded by a list only it uses, which moves along; Kuifje's retire breaks right after it
         * took the address out of service: while it is still leaving, Kuifje's operator can neither rename that list
         * nor point another site at it, refused in the move's words; the boot finishes the retire, and the list is
         * gone from Kuifje and on the master under the same codes.
         */
        RETIRE_BREAKS_LIST_HELD,
        /**
         * As RETIRE_BREAKS_LIST_HELD, and a build without that hold (Kuifje rolled back while the address leaves)
         * points another site of Kuifje at the list behind every gate: the boot finishes the retire and keeps the
         * list, which that site names, so no move ever leaves a site naming a list that is gone.
         */
        RETIRE_KEEPS_A_LIST_NAMED_MEANWHILE,
        /**
         * Another address of the master serves a host folder at a path of the address's name: it cannot go along, so the
         * move is refused before anything of either is held, naming it, the name, why and what to do; paused, it is in
         * no one's way and stays.
         */
        SHARES_ITS_NAME_WITH_A_HOST_FOLDER,
        /**
         * An address of Kuifje serves a path of its app's name: the app is refused before anything stops, naming the
         * address that does not go with it, and the address naming the app's.
         */
        SHARES_ITS_NAME_WITH_AN_APP,
        /**
         * Two addresses of Kuifje serve one name, and the first file of the second lands on the master changed, the
         * first one's files in place already: the landing takes both back, and Kuifje serves both as before.
         */
        LANDING_FAILS_AT_THE_SECOND_OF_ITS_NAME,
        /**
         * The master serves the name of Kuifje's two addresses itself: refused while it does so on a path one of them
         * serves, and once it serves another path, both land beside it.
         */
        NAME_SERVED_THERE_ON_ANOTHER_PATH,
        /**
         * The master's zone holds an address record of Kuifje's address and Kuifje's public IPv4 address is not set:
         * refused before anything is held, naming the record, Kuifje and the field; set, the move repoints the record.
         */
        SOURCE_ADDRESS_NOT_SET
    }

    /**
     * An address that cannot move is refused in words naming it and what to do before anything of the move starts,
     * and it is served where it was; a landing whose answer was lost ends with the address on exactly one server.
     */
    @ParameterizedTest
    @EnumSource(AddressRow.class)
    void anAddressMoveIsRefusedInWordsOrSettledOnOneServer(AddressRow row) throws Exception {
        String name = "address-" + row.name().toLowerCase().replace('_', '-');
        ADDRESSES.add(name);
        MADE.add(name);
        String hostname = name + "." + ZONE;
        switch (row) {
            case SERVES_APP -> {
                // 1. Kuifje's app's site, asked alone, is refused in words naming the app; the app runs on.
                String appKey = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + hostname))
                    .split(" ")[0];
                String started = kuifje.ask("started " + appKey);
                String siteKey = after("site-holds ", kuifje.ask("site-holds " + name + "-site")).split(" ")[0];
                settleLinked();
                assertThat(refusedIn(() -> addressMoveAsked(peer + "-" + siteKey, "Robbedoes")))
                    .as("step 1: refused in words").isEqualTo(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                        .of("move_address_serves_app").withArg("name", name + "-site").withArg("app", name)));
                assertThat(kuifje.ask("started " + appKey)).as("step 1: its app runs on").isEqualTo(started);
            }
            case HOST_FOLDER -> {
                // 1. The master's site serving a folder of its host is refused in words naming the folder.
                Row site = Models.get(SiteModel.class).createEmptyRow();
                site.set(SiteModel.NAME, name);
                site.set(SiteModel.SLUG, name);
                site.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
                site.set(SiteModel.UPSTREAM_KIND, StaticUpstreamKind.ID.toString());
                site.set(SiteModel.SETTINGS, new LinkedHashMap<>(Map.of(StaticUpstreamKind.ROOT_PATH.getName(),
                    "/srv/" + name)));
                site.set(SiteModel.ENABLED, true);
                Models.get(SiteModel.class).save(site);
                assertThat(refusedIn(() -> addressMoveAsked(String.valueOf((Object) site.get(SiteModel.ID)),
                    "Kuifje"))).as("step 1: refused in words").isEqualTo(MovingApps.english(HohenheimMicrocopy
                        .INSTANCE_MIGRATE.of("move_address_host_folder").withArg("name", name)
                        .withArg("folder", "/srv/" + name)));
            }
            case NO_ROOM, OLDER_TARGET -> {
                // 1. Kuifje counts no byte free, or knows no address landing: the master's address is refused at its
                //    ticket in Kuifje's numbers or in words naming Kuifje, and nothing changed on either server.
                boolean older = row == AddressRow.OLDER_TARGET;
                String code = after("site ", place(ROBBEDOES).ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ")[1];
                String files = place(ROBBEDOES).ask("site-files " + name);
                assertThat(kuifje.ask(older ? "older-receive on" : "address-room 0")).isEqualTo("ok");
                String refused;
                try {
                    refused = refusedIn(() -> addressMoveAsked(after("site-holds ", place(ROBBEDOES).ask(
                        "site-holds " + name)).split(" ")[0], "Kuifje"));
                } finally {
                    kuifje.ask(older ? "older-receive off" : "address-room off");
                }
                if (older) {
                    assertThat(refused).as("step 1: in words naming Kuifje").isEqualTo(MovingApps.english(
                        HohenheimMicrocopy.LINKED_SERVER.of("linked_server_tool_not_known").withArg("name", "Kuifje")));
                } else {
                    String said = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_room")
                        .withArg("server", "Kuifje").withArg("free", 0L).withArg("needed", 0L));
                    assertThat(refused).as("step 1: in Kuifje's numbers")
                        .startsWith(said.substring(0, said.indexOf("needs") + "needs".length()))
                        .doesNotEndWith("needs 0 B.");
                }
                assertThat(place(ROBBEDOES).ask("site-holds " + name)).as("step 1: served on the master as it was")
                    .endsWith(" " + code + " none");
                assertThat(place(ROBBEDOES).ask("site-facts " + name)).as("step 1: no move stored")
                    .isEqualTo("site-facts none");
                assertThat(place(ROBBEDOES).ask("site-files " + name)).as("step 1: its files").isEqualTo(files);
                assertThat(kuifje.ask("site-holds " + name)).as("step 1: nothing on Kuifje")
                    .isEqualTo("site-holds none");
            }
            case ON_ITS_OWN_PANEL -> {
                // 1. Asked on Kuifje's own panel, the move is refused in words naming the master.
                String siteKey = after("site ", kuifje.ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ")[0];
                assertThat(kuifje.ask("move-address-here " + siteKey + " Robbedoes")).as("step 1: refused")
                    .endsWith(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_from_master")
                        .withArg("master", "Robbedoes")));
                assertThat(kuifje.ask("site-facts " + name)).as("step 1: no move stored").isEqualTo("site-facts none");
            }
            case LANDED_ANSWER_LOST, UNLANDED_ANSWER_LOST -> {
                // 1. The landing's answer goes missing; the move ends as the master settles it.
                boolean landed = row == AddressRow.LANDED_ANSWER_LOST;
                String[] made = after("site ", kuifje.ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                String files = kuifje.ask("site-files " + name);
                settleLinked();
                assertThat(kuifje.ask("lose-land " + (landed ? "dropped" : "unsent"))).isEqualTo("ok");
                String ended = refusedIn(() -> addressMoveAsked(peer + "-" + made[0], "Robbedoes"));
                if (landed) {
                    assertThat(ended).as("step 1: settled landed").isEqualTo(OperationRunStatus.SUCCEEDED.name());
                } else {
                    assertThat(ended).as("step 1: settled not landed").isEqualTo(MovingApps.english(
                        HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_land_not_landed").withArg("name", name)
                            .withArg("server", "Robbedoes")));
                }

                // 2. It is served on exactly one server, with all its files.
                Place on = place(landed ? ROBBEDOES : KUIFJE);
                Place off = place(landed ? KUIFJE : ROBBEDOES);
                assertThat(on.ask("site-holds " + name)).as("step 2: served there").endsWith(" " + made[1] + " none");
                assertThat(on.ask("site-files " + name)).as("step 2: with its files").isEqualTo(files);
                assertThat(off.ask("site-holds " + name)).as("step 2: and nowhere else").isEqualTo("site-holds none");
            }
            case SOURCE_RESTARTS_AFTER_LAND_ORDER, LANDED_COPY_TRASHED -> {
                // 1. Kuifje stops right after it ordered the landing: its run ends unknown, and the master lands it.
                boolean trashed = row == AddressRow.LANDED_COPY_TRASHED;
                String[] made = after("site ", kuifje.ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                String files = kuifje.ask("site-files " + name);
                settleLinked();
                assertThat(kuifje.ask("lose-land stopped")).isEqualTo("ok");
                assertThat(refusedIn(() -> addressMoveAsked(peer + "-" + made[0], "Robbedoes")))
                    .as("step 1: its landing unknown").isEqualTo(OperationRunStatus.ABANDONED.name());
                assertThat(Poll.value("the landing on the master", Duration.ofSeconds(30), Duration.ofMillis(50),
                    () -> MovingApps.siteHolds(name).endsWith(" " + made[1] + " none") ? "landed" : null))
                    .as("step 1: landed on the master").isEqualTo("landed");
                assertThat(MovingApps.siteFiles(name)).as("step 1: with its files").isEqualTo(files);

                // 2. In the trashed row, a person trashes the landed copy on the master.
                if (trashed) {
                    SiteOperationHandlers.deleteSite(Objects.requireNonNull(Models.get(SiteModel.class).find()
                        .noCache().where(SiteModel.NAME.eq(name)).first()));
                    assertThat(MovingApps.siteHolds(name)).as("step 2: in the master's trash")
                        .isEqualTo("site-holds none");
                }

                // 3. Kuifje's boot settles the move as landed and takes it out of service there, its files too.
                assertThat(kuifje.ask("address-recover " + name)).as(() -> "step 3: Kuifje said:\n" + kuifje.tail())
                    .isEqualTo("address-recovered trashed");
                assertThat(kuifje.ask("site-stored " + name)).as("step 3: none of its files on Kuifje")
                    .isEqualTo("site-stored 0");
                assertThat(kuifje.ask("site-holds " + name)).as("step 3: served on Kuifje no more")
                    .isEqualTo("site-holds none");
            }
            case RETIRE_BREAKS_OUT_OF_SERVICE, RETIRE_BREAKS_FILES_REMOVED, FILES_KEPT -> {
                // 1. Kuifje's address lands on the master; Kuifje's retire breaks once right after a step of it, or
                //    its storage refuses the first file the retire removes.
                boolean kept = row == AddressRow.FILES_KEPT;
                boolean filesGone = row == AddressRow.RETIRE_BREAKS_FILES_REMOVED;
                String[] made = after("site ", kuifje.ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                String files = kuifje.ask("site-files " + name);
                settleLinked();
                assertThat(kuifje.ask(kept ? "remove-break on" : "retire-break " + (filesGone ? "FILES_REMOVED"
                    : "OUT_OF_SERVICE"))).isEqualTo("ok");
                OperationRun ended;
                try {
                    ended = ended(addressMoveAsked(peer + "-" + made[0], "Robbedoes"));
                } finally {
                    kuifje.ask(kept ? "remove-break off" : "retire-break off");
                }
                assertThat(ended.status()).as("step 1: it landed").isEqualTo(OperationRunStatus.SUCCEEDED);
                assertThat(MovingApps.siteFiles(name)).as("step 1: served on the master").isEqualTo(files);
                if (kept) {
                    assertThat(MovingApps.english(ended.outcome())).as("step 1: its outcome")
                        .contains(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_files_kept")
                            .withArg("storage", SiteFiles.STORAGE).withArg("folder", "sites/" + made[0])
                            .withArg("server", "Kuifje").withArg("reason", "the storage refused the delete")));
                }

                // 2. Kuifje took it out of service first: no live record of it is there, its files or not, and it is
                //    still stored as leaving, in the trash, which refuses to restore it while it leaves.
                assertThat(kuifje.ask("site-holds " + name)).as("step 2: out of service on Kuifje")
                    .isEqualTo("site-holds none");
                assertThat(kuifje.ask("site-stored " + name)).as("step 2: its files on Kuifje")
                    .isEqualTo(filesGone ? "site-stored 0" : "site-stored 3");
                assertThat(kuifje.ask("site-facts " + name)).as("step 2: still leaving")
                    .contains("move_to,move_to_name").doesNotContain("moved_to");
                assertThat(kuifje.ask("untrash-site " + name)).as("step 2: its trash refuses to restore it")
                    .isEqualTo("untrash-site " + MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                        .of("move_address_moving").withArg("name", name).withArg("server", ROBBEDOES.name())));

                // 3. Kuifje's boot finds it leaving in the trash and finishes the retire: its files gone, it moved away.
                assertThat(kuifje.ask("address-recover " + name)).as(() -> "step 3: Kuifje said:\n" + kuifje.tail())
                    .isEqualTo("address-recovered trashed");
                assertThat(kuifje.ask("site-stored " + name)).as("step 3: no file").isEqualTo("site-stored 0");
                assertThat(kuifje.ask("site-facts " + name)).as("step 3: moved away")
                    .endsWith("move_to_name,moved_to").doesNotContain("move_to,");
                assertThat(kuifje.ask("untrash-site " + name)).as("step 3: its trash refuses to restore it")
                    .isEqualTo("untrash-site " + MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                        .of("move_address_moved_away").withArg("name", name).withArg("server", ROBBEDOES.name())));
            }
            case SHARED_SITE_LIST_LACKING, PROVIDER_LACKING, OLDER_TARGET_SITE_GUARD, NAMESAKE_AMBIGUOUS,
                 OLDER_SOURCE_SITE_GUARD -> {
                // 1. The master's address is guarded by what Kuifje cannot guard it with: a shared list Kuifje has no
                //    namesake of, or two; a provider Kuifje has none of; or (Kuifje older) a list of its own; or the
                //    master sends as an older build, its address on a list of its own left behind. Refused in words
                //    naming it, and nothing changed on either server.
                String code = after("site ", place(ROBBEDOES).ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ")[1];
                String files = place(ROBBEDOES).ask("site-files " + name);
                boolean shared = row == AddressRow.SHARED_SITE_LIST_LACKING || row == AddressRow.NAMESAKE_AMBIGUOUS;
                String guardName = shared ? name + "-shared"
                    : row == AddressRow.PROVIDER_LACKING ? name + "-provider" : name + " own";
                Microcopy words = HohenheimMicrocopy.INSTANCE_MIGRATE.of(switch (row) {
                    case SHARED_SITE_LIST_LACKING -> "move_server_target_lacks_site_access_list";
                    case PROVIDER_LACKING -> "move_server_target_lacks_auth_provider";
                    case NAMESAKE_AMBIGUOUS -> "move_server_namesake_list_ambiguous";
                    case OLDER_SOURCE_SITE_GUARD -> "move_server_source_sends_unguarded";
                    default -> "move_server_target_keeps_site_guard";
                }).withArg("server", "Kuifje").withArg("site", name).withArg("here", "Kuifje");
                if (row == AddressRow.PROVIDER_LACKING) {
                    MovingApps.signInWith(name, guardName);
                    words = words.withArg("provider", guardName);
                } else {
                    MovingApps.list(guardName);
                    MovingApps.guardSite(name, guardName);
                    if (shared) {
                        ADDRESSES.add(guardName + "-gate");
                        assertThat(MovingApps.holdList(guardName)).isEqualTo("ok");
                        words = words.withArg("list", guardName).withArg("name", guardName).withArg("count", 2);
                    }
                }
                if (row == AddressRow.NAMESAKE_AMBIGUOUS) {
                    assertThat(kuifje.ask("guarded-list " + guardName)).startsWith("guarded-list ");
                    assertThat(kuifje.ask("guarded-list " + guardName)).startsWith("guarded-list ");
                }
                boolean older = row == AddressRow.OLDER_TARGET_SITE_GUARD;
                boolean olderSource = row == AddressRow.OLDER_SOURCE_SITE_GUARD;
                if (older) {
                    assertThat(kuifje.ask("lands-lists off")).isEqualTo("ok");
                }
                if (olderSource) {
                    settleLinked();
                    MovedSites.sendsGuards = false;
                }
                String refused;
                try {
                    refused = refusedIn(() -> addressMoveAsked(after("site-holds ", place(ROBBEDOES).ask(
                        "site-holds " + name)).split(" ")[0], "Kuifje"));
                } finally {
                    kuifje.ask("lands-lists on");
                    MovedSites.sendsGuards = true;
                }
                // Rule 3's older source: Kuifje refuses the landing of a site sent without its guard, and the master's
                // run is refused in Kuifje's words, exactly as any refused landing's.
                assertThat(refused).as("step 1: refused in words").isEqualTo(MovingApps.english(words));
                assertThat(place(ROBBEDOES).ask("site-holds " + name)).as("step 1: served on the master as it was")
                    .endsWith(" " + code + " none");
                assertThat(place(ROBBEDOES).ask("site-facts " + name)).as("step 1: no move stored")
                    .isEqualTo("site-facts none");
                assertThat(place(ROBBEDOES).ask("site-files " + name)).as("step 1: its files").isEqualTo(files);
                assertThat(MovingApps.listsNamed(name)).as("step 1: its lists here as they were")
                    .isEqualTo(older || olderSource ? "lists-named 1" : "lists-named 0");
                assertThat(kuifje.ask("site-holds " + name)).as("step 1: nothing on Kuifje")
                    .isEqualTo("site-holds none");
            }
            case SETTLED_LANDING_KEEPS_SHARED_LIST -> {
                // 1. Kuifje's address is guarded by a list a disabled site of Kuifje names too, so it stays there; the
                //    master holds a list of that name.
                String[] made = after("site ", kuifje.ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                String shared = name + "-shared";
                assertThat(kuifje.ask("guarded-list " + shared)).startsWith("guarded-list ");
                assertThat(kuifje.ask("guard-site " + name + " " + shared)).isEqualTo("ok");
                assertThat(kuifje.ask("list-holder " + shared)).isEqualTo("ok");
                MovingApps.guardedList(shared);
                settleLinked();

                // 2. Kuifje stops right after it ordered the landing: its run ends unknown, and the master lands it.
                assertThat(kuifje.ask("lose-land stopped")).isEqualTo("ok");
                assertThat(refusedIn(() -> addressMoveAsked(peer + "-" + made[0], "Robbedoes")))
                    .as("step 2: its landing unknown").isEqualTo(OperationRunStatus.ABANDONED.name());
                assertThat(Poll.value("the landing on the master", Duration.ofSeconds(30), Duration.ofMillis(50),
                    () -> MovingApps.siteHolds(name).endsWith(" " + made[1] + " none") ? "landed" : null))
                    .as("step 2: landed on the master").isEqualTo("landed");

                // 3. The staying holder on Kuifje goes; then Kuifje's boot settles the move as landed and retires it.
                assertThat(kuifje.ask("drop-holder " + shared)).isEqualTo("ok");
                assertThat(kuifje.ask("address-recover " + name)).as(() -> "step 3: Kuifje said:\n" + kuifje.tail())
                    .isEqualTo("address-recovered trashed");

                // 4. The list stayed on Kuifje, as it was when the move was sent: it never moved along.
                assertThat(kuifje.ask("lists-named " + shared)).as("step 4: the list on Kuifje")
                    .isEqualTo("lists-named 1");
            }
            case RETIRE_BREAKS_LIST_HELD, RETIRE_KEEPS_A_LIST_NAMED_MEANWHILE -> {
                boolean namedMeanwhile = row == AddressRow.RETIRE_KEEPS_A_LIST_NAMED_MEANWHILE;
                // 1. Kuifje's address is guarded by a list only it uses; it lands on the master, and Kuifje's retire
                //    breaks right after it took the address out of service.
                String[] made = after("site ", kuifje.ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                String own = name + "-own";
                assertThat(kuifje.ask("guarded-list " + own)).startsWith("guarded-list ");
                assertThat(kuifje.ask("guard-site " + name + " " + own)).isEqualTo("ok");
                String guards = kuifje.ask("guard-codes " + name).split(" \\| ")[0];
                settleLinked();
                assertThat(kuifje.ask("retire-break OUT_OF_SERVICE")).isEqualTo("ok");
                OperationRun ended;
                try {
                    ended = ended(addressMoveAsked(peer + "-" + made[0], "Robbedoes"));
                } finally {
                    kuifje.ask("retire-break off");
                }
                assertThat(ended.status()).as("step 1: it landed").isEqualTo(OperationRunStatus.SUCCEEDED);
                assertThat(MovingApps.guardCodes(name).split(" \\| ")[0]).as("step 1: its list on the master")
                    .isEqualTo(guards);

                // 2. Still leaving on Kuifje: its operator can neither rename the list nor point another site at it.
                String held = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_list_held")
                    .withArg("list", own).withArg("move", HohenheimMicrocopy.INSTANCE_MIGRATE
                        .of("move_address_moving").withArg("name", name).withArg("server", ROBBEDOES.name())));
                assertThat(kuifje.ask("list-rename " + own + " " + own + "-renamed")).as("step 2: a rename")
                    .isEqualTo("list-rename refused " + held);
                String gate = MovingApps.STAFF_LIST + "-gate";
                assertThat(kuifje.ask("list-point " + gate + " " + own))
                    .as("step 2: a new holder").isEqualTo("list-point refused " + held);
                try {
                    if (namedMeanwhile) {
                        // 2b. A build without the hold points that site at the list behind every gate.
                        assertThat(kuifje.ask("list-point-behind " + gate + " " + own)).isEqualTo("ok");
                    }

                    // 3. Kuifje's boot finishes the retire; the list is on the master as it was. Named meanwhile, it
                    //    stays on Kuifje and guards the site pointed at it; else it is gone from Kuifje.
                    assertThat(kuifje.ask("address-recover " + name)).as(() -> "step 3: Kuifje said:\n"
                        + kuifje.tail()).isEqualTo("address-recovered trashed");
                    assertThat(kuifje.ask("lists-named " + own)).as("step 3: on Kuifje")
                        .isEqualTo(namedMeanwhile ? "lists-named 1" : "lists-named 0");
                    if (namedMeanwhile) {
                        assertThat(kuifje.ask("site-guard " + gate)).as("step 3: the site pointed at it")
                            .isEqualTo("site-guard " + own);
                    }
                    assertThat(MovingApps.guardCodes(name).split(" \\| ")[0]).as("step 3: on the master")
                        .isEqualTo(guards);
                } finally {
                    if (namedMeanwhile) {
                        kuifje.ask("list-point-behind " + gate + " " + MovingApps.STAFF_LIST);
                    }
                }
            }
            case OLDER_TARGET_OWN_PATH_LIST -> {
                // 1. The master's address has a second path /own guarded by a list only it uses; Kuifje, of a build
                //    before access lists moved, holds a list of that name.
                String code = after("site ", place(ROBBEDOES).ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ")[1];
                String own = name + "-own";
                MovingApps.guardedList(own);
                MovingApps.protect(name, "/own", own);
                assertThat(kuifje.ask("guarded-list " + own)).startsWith("guarded-list ");
                String kuifjeLists = kuifje.ask("lists-named " + own);
                assertThat(kuifje.ask("lands-lists off")).isEqualTo("ok");
                String run;
                try {
                    settleLinked();
                    run = moved(assistant(), code, KUIFJE, "step 1");
                } finally {
                    kuifje.ask("lands-lists on");
                }
                // 2. It moved as that build moves it: its path on Kuifje's own list of that name, said in the outcome,
                //    Kuifje holding no second list of that name, and the master keeping its own.
                assertThat(run).as("step 2: the run, what the servers said:\n%s", moveLines())
                    .contains("status: succeeded")
                    .contains(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_path_guarded")
                        .withArg("path", "/own").withArg("site", name).withArg("list", own)
                        .withArg("server", "Kuifje").withArg("from", "Robbedoes")))
                    .doesNotContain("with its rules, their secrets and its code");
                assertThat(kuifje.ask("lists-named " + own)).as("step 2: no second list on Kuifje")
                    .isEqualTo(kuifjeLists);
                assertThat(MovingApps.listsNamed(own)).as("step 2: the master keeps its own")
                    .isEqualTo("lists-named 1");
                assertThat(kuifje.ask("site-holds " + name)).as("step 2: on Kuifje").endsWith(" " + code + " none");
            }
            case ACCESS_LISTS_UNREAD -> {
                // 1. Kuifje reads no access list the plan names: the master's address, its path guarded by a list, is
                //    refused before anything starts in words naming the list, and nothing changed on either server.
                String code = after("site ", place(ROBBEDOES).ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ")[1];
                String files = place(ROBBEDOES).ask("site-files " + name);
                assertThat(kuifje.ask("access-lists unread")).isEqualTo("ok");
                String refused;
                try {
                    refused = refusedIn(() -> addressMoveAsked(after("site-holds ", place(ROBBEDOES).ask(
                        "site-holds " + name)).split(" ")[0], "Kuifje"));
                } finally {
                    kuifje.ask("access-lists read");
                }
                assertThat(refused).as("step 1: refused in words naming the list").isEqualTo(MovingApps.english(
                    HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_target_lacks_access_list")
                        .withArg("server", "Kuifje").withArg("list", MovingApps.STAFF_LIST)
                        .withArg("path", "/releases").withArg("site", name)));
                assertThat(place(ROBBEDOES).ask("site-holds " + name)).as("step 1: served on the master as it was")
                    .endsWith(" " + code + " none");
                assertThat(place(ROBBEDOES).ask("site-facts " + name)).as("step 1: no move stored")
                    .isEqualTo("site-facts none");
                assertThat(place(ROBBEDOES).ask("site-files " + name)).as("step 1: its files").isEqualTo(files);
                assertThat(kuifje.ask("site-holds " + name)).as("step 1: nothing on Kuifje")
                    .isEqualTo("site-holds none");
            }
            case LANDING_FAILS_AFTER_RECORDS, TAKE_BACK_BREAKS_AFTER_TRASH -> {
                // 1. A byte of every file changes on its way into the master's place: the first file put is caught.
                //    In the take-back row, the take-back that follows breaks once after the record went to the trash.
                boolean breaks = row == AddressRow.TAKE_BACK_BREAKS_AFTER_TRASH;
                String[] made = after("site ", kuifje.ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                String files = kuifje.ask("site-files " + name);
                settleLinked();
                String before = MovingApps.recordCounts();
                int[] arriving = {0};
                AppMoveReceiver.checkpointArriving = siteId -> arriving[0] = siteId;
                if (breaks) {
                    AppMoveReceiver.checkpointTakenBack = siteId -> {
                        AppMoveReceiver.checkpointTakenBack = id -> {
                        };
                        throw new IllegalStateException("the take-back broke");
                    };
                }
                MovedAddress.landing = MovingApps::changingFirstByte;
                String ended;
                try {
                    ended = refusedIn(() -> addressMoveAsked(peer + "-" + made[0], "Robbedoes"));
                } finally {
                    MovedAddress.landing = UnaryOperator.identity();
                    AppMoveReceiver.checkpointArriving = siteId -> {
                    };
                    AppMoveReceiver.checkpointTakenBack = siteId -> {
                    };
                }
                if (breaks) {
                    assertThat(ended).as("step 1: settled not landed").isEqualTo(MovingApps.english(
                        HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_land_not_landed").withArg("name", name)
                            .withArg("server", "Robbedoes")));
                } else {
                    assertThat(ended).as("step 1: refused, naming the file").contains("did not land as it was sent");
                }

                // 2. The master took back exactly what the landing made: its record, names, redirect, protected path
                //    and certificate, no file of it in its site-files place, and nothing that was there before.
                assertThat(arriving[0]).as("step 2: its records had landed").isPositive();
                assertThat(MovingApps.recordCounts()).as("step 2: what the master stores").isEqualTo(before);
                assertThat(MovingApps.siteHolds(name)).as("step 2: no record on the master").isEqualTo("site-holds none");
                assertThat(MovingApps.placeHolds(arriving[0])).as("step 2: no file of it in the master's place")
                    .isEqualTo("place-holds 0");

                // 3. Kuifje serves it as it was, its move undone, and takes uploads again.
                assertThat(kuifje.ask("site-holds " + name)).as("step 3: on Kuifje").endsWith(" " + made[1] + " none");
                assertThat(kuifje.ask("site-files " + name)).as("step 3: its files").isEqualTo(files);
                assertThat(kuifje.ask("site-facts " + name)).as("step 3: no move stored").isEqualTo("site-facts none");
                assertThat(kuifje.ask("site-upload " + name + " /after.txt after")).as("step 3: an upload")
                    .isEqualTo("site-upload uploaded");
            }
            case SLUG_TAKEN_THERE -> {
                // 1. Kuifje restarts once the records of the master's address landed beside the other one: its boot
                //    takes them back, and both servers hold what they held.
                String[] made = after("site ", place(ROBBEDOES).ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                String other = name.toUpperCase(Locale.ROOT);
                String otherId = after("site ", kuifje.ask("site " + other));
                String files = MovingApps.siteFiles(name);
                String held = kuifje.ask("site-slugs " + other);
                assertThat(held).as("step 1: the other one's slug").isEqualTo("site-slugs " + name + " none");
                settleLinked();
                assertThat(kuifje.ask("restart-while-landing on")).isEqualTo("ok");
                String ended;
                try {
                    ended = refusedIn(() -> addressMoveAsked(made[0], "Kuifje"));
                } finally {
                    kuifje.ask("restart-while-landing off");
                }
                assertThat(ended).as("step 1: settled not landed").isEqualTo(MovingApps.english(
                    HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_land_not_landed").withArg("name", name)
                        .withArg("server", "Kuifje")));
                assertThat(kuifje.ask("landing-restarted")).isEqualTo("landing-restarted taken-back");
                assertThat(kuifje.ask("site-slugs " + name)).as("step 1: nothing of it on Kuifje")
                    .isEqualTo("site-slugs none none");
                assertThat(kuifje.ask("site-slugs " + other)).as("step 1: the other one").isEqualTo(held);
                assertThat(MovingApps.siteSlugs(name)).as("step 1: on the master")
                    .isEqualTo("site-slugs " + name + " none");
                assertThat(MovingApps.siteFacts(name)).as("step 1: no move stored").isEqualTo("site-facts none");

                // 2. Asked again it lands under the next free slug with every file; the other one keeps its own.
                OperationRun moved = ended(addressMoveAsked(made[0], "Kuifje"));
                assertThat(moved.status()).as("step 2: moved").isEqualTo(OperationRunStatus.SUCCEEDED);
                assertThat(MovingApps.english(moved.outcome())).as("step 2: its outcome names the slug")
                    .contains(slugWords(name, name, ROBBEDOES, name + "-2", KUIFJE));
                assertThat(kuifje.ask("site-slugs " + name)).as("step 2: its slug on Kuifje")
                    .isEqualTo("site-slugs " + name + "-2 none");
                assertThat(kuifje.ask("site-files " + name)).as("step 2: its files").isEqualTo(files);
                assertThat(kuifje.ask("site-slugs " + other)).as("step 2: the other one").isEqualTo(held);

                // 3. It moves back: its own slug on the master, no word left of the one it had on Kuifje.
                settleLinked();
                OperationRun back = ended(addressMoveAsked(peer + "-" + after("site-holds ",
                    kuifje.ask("site-holds " + name)).split(" ")[0], "Robbedoes"));
                assertThat(back.status()).as("step 3: moved back").isEqualTo(OperationRunStatus.SUCCEEDED);
                assertThat(MovingApps.english(back.outcome())).as("step 3: its outcome names the slug")
                    .contains(slugWords(name, name + "-2", KUIFJE, name, ROBBEDOES));
                assertThat(MovingApps.siteSlugs(name)).as("step 3: its slug on the master")
                    .isEqualTo("site-slugs " + name + " none");
                assertThat(MovingApps.siteFacts(name)).as("step 3: its facts").isEqualTo("site-facts moved_from");

                // 4. The other one in Kuifje's trash holds its slug still: the next free one again, and the outcome
                //    says so when the landing's answer is lost and the move ends as the target is asked again.
                assertThat(kuifje.ask("unsite " + otherId)).startsWith("unsite ");
                settleLinked();
                assertThat(place(ROBBEDOES).ask("lose-land dropped")).isEqualTo("ok");
                OperationRun again = ended(addressMoveAsked(after("site-holds ", MovingApps.siteHolds(name))
                    .split(" ")[0], "Kuifje"));
                assertThat(again.status()).as("step 4: moved again").isEqualTo(OperationRunStatus.SUCCEEDED);
                assertThat(MovingApps.english(again.outcome())).as("step 4: its outcome names the slug")
                    .contains(slugWords(name, name, ROBBEDOES, name + "-2", KUIFJE));
                assertThat(kuifje.ask("site-slugs " + name)).as("step 4: its slug on Kuifje")
                    .isEqualTo("site-slugs " + name + "-2 none");
            }
            case SLUG_NAMES_PERMISSION -> {
                // 1. Who may sign in to the master's address is named by its slug on both servers, and another address
                //    of Kuifje holds that slug: refused as Kuifje is asked, naming it and its code, before anything
                //    stops and with nothing changed on either server.
                String[] made = after("site ", place(ROBBEDOES).ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                String provider = name + "-provider";
                String other = name.toUpperCase(Locale.ROOT);
                String otherId = after("site ", kuifje.ask("site " + other));
                String holder = holderOf(kuifje, other);
                MovingApps.signInWithRealm(name, provider);
                assertThat(kuifje.ask("realm-provider " + provider + " none")).isEqualTo("ok");
                settleLinked();
                for (String key : List.of("move_server_slug_taken", "move_server_slug_in_trash")) {
                    if (key.endsWith("trash")) {
                        // 2. In Kuifje's trash the other one holds it still: refused, saying where it is.
                        assertThat(kuifje.ask("unsite " + otherId)).startsWith("unsite ");
                    }
                    slugRefused(key, ended(addressMoveAsked(made[0], "Kuifje")), key, name, holder, KUIFJE);
                    assertThat(MovingApps.siteHolds(name)).as(key + ": served on the master as it was")
                        .endsWith(" " + made[1] + " none");
                    assertThat(MovingApps.siteFacts(name)).as(key + ": no move stored").isEqualTo("site-facts none");
                    assertThat(kuifje.ask("site-holds " + name)).as(key + ": nothing on Kuifje")
                        .isEqualTo("site-holds none");
                }

                // 3. Kuifje's provider names the permission itself, so nothing there depends on the slug: it lands.
                assertThat(kuifje.ask("realm-provider " + provider + " site.internal")).isEqualTo("ok");
                assertThat(refusedIn(() -> addressMoveAsked(made[0], "Kuifje"))).as("step 3: moved")
                    .isEqualTo(OperationRunStatus.SUCCEEDED.name());
                assertThat(kuifje.ask("site-slugs " + name)).as("step 3: its slug on Kuifje")
                    .isEqualTo("site-slugs " + name + "-2 none");

                // 4. Kuifje moves it on to Haddock, where the permission is named by the slug it gave up and another
                //    address holds that one: Haddock's refusal reaches Kuifje's run before anything stops there.
                assertThat(haddock.ask("site " + other)).startsWith("site ");
                assertThat(haddock.ask("realm-provider " + provider + " none")).isEqualTo("ok");
                settleLinked();
                String onKuifje = kuifje.ask("site-holds " + name);
                String facts = kuifje.ask("site-facts " + name);
                String key = after("site-holds ", onKuifje).split(" ")[0];
                slugRefused("step 4", ended(addressMoveAsked(peer + "-" + key, "Haddock")), "move_server_slug_taken",
                    name, holderOf(haddock, other), HADDOCK);
                assertThat(kuifje.ask("site-holds " + name)).as("step 4: served on Kuifje").isEqualTo(onKuifje);
                assertThat(kuifje.ask("site-facts " + name)).as("step 4: no move stored").isEqualTo(facts);
                assertThat(haddock.ask("site-holds " + name)).as("step 4: nothing on Haddock")
                    .isEqualTo("site-holds none");

                // 5. Back on the master, whose provider names no permission, it has the slug it had there: the
                //    permission its visitors hold still opens it.
                assertThat(refusedIn(() -> addressMoveAsked(peer + "-" + key, "Robbedoes"))).as("step 5: moved back")
                    .isEqualTo(OperationRunStatus.SUCCEEDED.name());
                assertThat(MovingApps.siteSlugs(name)).as("step 5: its slug on the master")
                    .isEqualTo("site-slugs " + name + " none");
            }
            case TARGET_RESTARTS_WHILE_LANDING -> {
                // 1. Kuifje's address moves to the master; what its move away left stays in Kuifje's trash.
                String[] made = after("site ", kuifje.ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                settleLinked();
                assertThat(refusedIn(() -> addressMoveAsked(peer + "-" + made[0], "Robbedoes"))).as("step 1: moved")
                    .isEqualTo(OperationRunStatus.SUCCEEDED.name());
                String files = MovingApps.siteFiles(name);
                assertThat(kuifje.ask("site-slugs " + name)).as("step 1: Kuifje's leftover")
                    .isEqualTo("site-slugs none " + name);

                // 2. Moving it back, Kuifje restarts once its records landed: its boot takes them back.
                assertThat(kuifje.ask("restart-while-landing on")).isEqualTo("ok");
                String ended;
                try {
                    ended = refusedIn(() -> addressMoveAsked(after("site-holds ", MovingApps.siteHolds(name))
                        .split(" ")[0], "Kuifje"));
                } finally {
                    kuifje.ask("restart-while-landing off");
                }
                assertThat(ended).as("step 2: settled not landed").isEqualTo(MovingApps.english(
                    HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_land_not_landed").withArg("name", name)
                        .withArg("server", "Kuifje")));
                assertThat(kuifje.ask("landing-restarted"))
                    .as(() -> "step 2: its boot took it back; Kuifje said:\n" + kuifje.tail())
                    .isEqualTo("landing-restarted taken-back");

                // 3. Kuifje holds no live record of it, and its leftover has its slug back, its own.
                assertThat(kuifje.ask("site-holds " + name)).as("step 3: nothing live on Kuifje")
                    .isEqualTo("site-holds none");
                assertThat(kuifje.ask("site-slugs " + name)).as("step 3: the leftover's slug")
                    .isEqualTo("site-slugs none " + name);

                // 4. The master serves it again, as it was, and takes uploads again.
                assertThat(MovingApps.siteHolds(name)).as("step 4: on the master").endsWith(" " + made[1] + " none");
                assertThat(MovingApps.siteFiles(name)).as("step 4: its files").isEqualTo(files);
                assertThat(MovingApps.siteFacts(name)).as("step 4: no move stored").isEqualTo("site-facts moved_from");
                assertThat(MovingApps.siteUpload(name, "/after.txt", "after")).as("step 4: an upload")
                    .isEqualTo("site-upload uploaded");
            }
            case SOURCE_WITHOUT_ROOM -> {
                // 1. Kuifje counts no byte free: the move to the master asks it no room and succeeds.
                String[] made = after("site ", kuifje.ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                String files = kuifje.ask("site-files " + name);
                settleLinked();
                assertThat(kuifje.ask("address-room 0")).isEqualTo("ok");
                OperationRun ended;
                try {
                    ended = ended(addressMoveAsked(peer + "-" + made[0], "Robbedoes"));
                } finally {
                    kuifje.ask("address-room off");
                }
                assertThat(ended.status()).as("step 1: it moved: %s", ended.outcome() == null ? ""
                    : MovingApps.english(ended.outcome())).isEqualTo(OperationRunStatus.SUCCEEDED);

                // 2. The master serves it with every file; Kuifje keeps none of them.
                assertThat(MovingApps.siteHolds(name)).as("step 2: on the master").endsWith(" " + made[1] + " none");
                assertThat(MovingApps.siteFiles(name)).as("step 2: with its files").isEqualTo(files);
                assertThat(kuifje.ask("site-stored " + name)).as("step 2: none on Kuifje").isEqualTo("site-stored 0");
            }
            case FILES_CHANGE_WHILE_SENT -> {
                // 1. The first file of the pack Kuifje sends reads one byte otherwise than the pack it measured: the
                //    move is refused in its words, the master's land checkpoint never reached.
                String[] made = after("site ", kuifje.ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                String files = kuifje.ask("site-files " + name);
                settleLinked();
                String changedWords = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                    .of("move_address_sent_changed").withArg("name", name).withArg("server", "Robbedoes"));
                boolean[] ordered = new boolean[1];
                AppMoveReceiver.checkpointLandOrder = transfer -> ordered[0] = true;
                try {
                    assertThat(kuifje.ask("pack-change on")).isEqualTo("ok");
                    String ended;
                    try {
                        ended = refusedIn(() -> addressMoveAsked(peer + "-" + made[0], "Robbedoes"));
                    } finally {
                        kuifje.ask("pack-change off");
                    }
                    assertThat(ended).as("step 1: in the move's words").isEqualTo(changedWords);
                    assertThat(ordered[0]).as("step 1: the land order never sent").isFalse();

                    // 2. The same file reads one byte longer than listed as it is sent: the same event, refused in
                    //    the same words, the land checkpoint never reached.
                    assertThat(kuifje.ask("pack-change grow")).isEqualTo("ok");
                    try {
                        ended = refusedIn(() -> addressMoveAsked(peer + "-" + made[0], "Robbedoes"));
                    } finally {
                        kuifje.ask("pack-change off");
                    }
                    assertThat(ended).as("step 2: in the move's words").isEqualTo(changedWords);
                    assertThat(ordered[0]).as("step 2: the land order never sent").isFalse();
                } finally {
                    AppMoveReceiver.checkpointLandOrder = transfer -> {
                    };
                }

                // 3. Nothing of it is on the master; Kuifje serves it as it was, its move undone, and takes uploads.
                assertThat(MovingApps.siteHolds(name)).as("step 3: nothing on the master").isEqualTo("site-holds none");
                assertThat(kuifje.ask("site-holds " + name)).as("step 3: on Kuifje").endsWith(" " + made[1] + " none");
                assertThat(kuifje.ask("site-files " + name)).as("step 3: its files").isEqualTo(files);
                assertThat(kuifje.ask("site-facts " + name)).as("step 3: no move stored").isEqualTo("site-facts none");
                assertThat(kuifje.ask("site-upload " + name + " /after.txt after")).as("step 3: an upload")
                    .isEqualTo("site-upload uploaded");
            }
            case SHARES_ITS_NAME_WITH_A_HOST_FOLDER -> {
                // 1. The master's address at the root of the name, its folder at /files of it: refused in words.
                String folder = name + "-folder";
                ADDRESSES.add(folder);
                String[] made = after("site ", place(ROBBEDOES).ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                Row served = Models.get(SiteModel.class).findById(MovingApps.pathSite(folder, hostname, "/files", null));
                served.set(SiteModel.SETTINGS, new LinkedHashMap<>(Map.of(StaticUpstreamKind.ROOT_PATH.getName(),
                    "/srv/" + name)));
                Models.get(SiteModel.class).save(served);
                assertThat(refusedIn(() -> addressMoveAsked(made[0], "Kuifje"))).as("step 1: refused in words")
                    .isEqualTo(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_sharer_refused")
                        .withArg("name", name).withArg("address", hostname).withArg("sharer", folder)
                        .withArg("reason", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_address_host_folder")
                            .withArg("name", folder).withArg("folder", "/srv/" + name))));
                for (String site : List.of(name, folder)) {
                    assertThat(MovingApps.siteFacts(site)).as("step 1: nothing of %s held", site)
                        .isEqualTo("site-facts none");
                }

                // 2. Paused, as the words say, it serves nothing of the name: the address moves, and it stays.
                MovingApps.pause(folder);
                assertThat(refusedIn(() -> addressMoveAsked(made[0], "Kuifje"))).as("step 2: moved, the servers said:"
                    + "\n%s", moveLines()).isEqualTo(OperationRunStatus.SUCCEEDED.name());
                assertThat(kuifje.ask("site-holds " + name)).as("step 2: on Kuifje").endsWith(" " + made[1] + " none");
                assertThat(kuifje.ask("site-holds " + folder)).as("step 2: alone").isEqualTo("site-holds none");
                assertThat(MovingApps.siteHolds(folder)).as("step 2: the paused one stays").doesNotContain(
                    "site-holds none");
            }
            case SHARES_ITS_NAME_WITH_AN_APP -> {
                // 1. Kuifje's app is refused, naming the address at /.well-known of its name; it runs on.
                String known = name + "-known";
                String appKey = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + hostname))
                    .split(" ")[0];
                String started = kuifje.ask("started " + appKey);
                String knownKey = after("path-site ", kuifje.ask("path-site " + known + " " + hostname
                    + " /.well-known"));
                settleLinked();
                assertThat(refusedIn(() -> moveAsked(appKey, "Robbedoes", TenantConduits.operator(), Uuids.v7())))
                    .as("step 1: refused in words").isEqualTo(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                        .of("move_server_name_shared").withArg("name", name).withArg("address", hostname)
                        .withArg("sharer", known)));
                assertThat(kuifje.ask("started " + appKey)).as("step 1: its app runs on").isEqualTo(started);

                // 2. The address, asked itself, is refused naming the app's site and the app.
                assertThat(refusedIn(() -> addressMoveAsked(peer + "-" + knownKey, "Robbedoes")))
                    .as("step 2: refused in words").isEqualTo(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                        .of("move_address_sharer_serves_app").withArg("name", known).withArg("address", hostname)
                        .withArg("sharer", name + "-site").withArg("app", name)));
                assertThat(kuifje.ask("site-facts " + known)).as("step 2: nothing held").isEqualTo("site-facts none");

                // 3. Paused, it serves nothing, but its name's DNS would leave with it, and the app's site its
                //    visitors: refused in the same words.
                assertThat(kuifje.ask("pause " + known)).isEqualTo("ok");
                settleLinked();
                assertThat(refusedIn(() -> addressMoveAsked(peer + "-" + knownKey, "Robbedoes")))
                    .as("step 3: refused in words").isEqualTo(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                        .of("move_address_sharer_serves_app").withArg("name", known).withArg("address", hostname)
                        .withArg("sharer", name + "-site").withArg("app", name)));
            }
            case LANDING_FAILS_AT_THE_SECOND_OF_ITS_NAME -> {
                // 1. The three files of the first are in the master's place when the first file of the second lands
                //    changed: refused, naming that file.
                String known = name + "-known";
                String[] made = after("sites ", kuifje.ask("shared-name-sites " + name + " " + hostname)).split(" ");
                Map<String, String> files = Map.of(name, kuifje.ask("site-files " + name), known,
                    kuifje.ask("site-files " + known));
                settleLinked();
                String before = MovingApps.recordCounts();
                int[] arriving = {0};
                AtomicInteger put = new AtomicInteger();
                AppMoveReceiver.checkpointArriving = siteId -> arriving[0] = siteId;
                MovedAddress.landing = in -> put.incrementAndGet() > 3 ? MovingApps.changingFirstByte(in) : in;
                String ended;
                try {
                    ended = refusedIn(() -> addressMoveAsked(peer + "-" + made[0], "Robbedoes"));
                } finally {
                    MovedAddress.landing = UnaryOperator.identity();
                    AppMoveReceiver.checkpointArriving = siteId -> {
                    };
                }
                assertThat(ended).as("step 1: refused, naming the file").contains(made[3])
                    .contains("did not land as it was sent");

                // 2. The master took back both: no record, certificate or list of theirs, no file in its place.
                assertThat(MovingApps.recordCounts()).as("step 2: what the master stores").isEqualTo(before);
                assertThat(MovingApps.listsNamed(name)).as("step 2: no list of theirs").isEqualTo("lists-named 0");
                assertThat(MovingApps.placeHolds(arriving[0])).as("step 2: no file of the first")
                    .isEqualTo("place-holds 0");

                // 3. Kuifje serves both as they were, their move undone, and takes uploads to both again.
                for (String site : List.of(name, known)) {
                    assertThat(kuifje.ask("site-files " + site)).as("step 3: files of %s", site)
                        .isEqualTo(files.get(site));
                    assertThat(kuifje.ask("site-facts " + site)).as("step 3: no move of %s stored", site)
                        .isEqualTo("site-facts none");
                    assertThat(kuifje.ask("site-upload " + site + " /after.txt after")).as("step 3: to %s", site)
                        .isEqualTo("site-upload uploaded");
                }
            }
            case SOURCE_ADDRESS_NOT_SET -> {
                // 1. Nothing tells whether the record points at Kuifje: refused, nothing held, the record as it was.
                String[] made = after("site ", kuifje.ask("own-files-site " + name + " " + hostname + " 50"))
                    .split(" ");
                int record = DnsFixtures.record(zone, name, "A", KUIFJE_IP);
                DnsZoneStore.INSTANCE.reload();
                assertThat(kuifje.ask("local-ip none")).isEqualTo("ok");
                settleLinked();
                assertThat(refusedIn(() -> addressMoveAsked(peer + "-" + made[0], "Robbedoes")))
                    .as("step 1: refused in words").isEqualTo(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                        .of("move_server_source_unaddressed").withArg("address", hostname).withArg("type", "A")
                        .withArg("server", "Kuifje").withArg("field", HohenheimMicrocopy.HOHENHEIM_FIELD
                            .of("public_ipv4"))));
                assertThat(kuifje.ask("site-facts " + name)).as("step 1: nothing held").isEqualTo("site-facts none");
                answersAt(record, hostname, KUIFJE, "step 1");

                // 2. Filled in as the words say, the move repoints the record.
                assertThat(kuifje.ask("local-ip " + KUIFJE_IP)).isEqualTo("ok");
                assertThat(place(ROBBEDOES).ask("local-ip " + MASTER_IP)).isEqualTo("ok");
                try {
                    settleLinked();
                    assertThat(refusedIn(() -> addressMoveAsked(peer + "-" + made[0], "Robbedoes")))
                        .as("step 2: moved, the servers said:\n%s", moveLines())
                        .isEqualTo(OperationRunStatus.SUCCEEDED.name());
                    answersAt(record, hostname, ROBBEDOES, "step 2");
                } finally {
                    kuifje.ask("local-ip none");
                    place(ROBBEDOES).ask("local-ip none");
                }
            }
            case NAME_SERVED_THERE_ON_ANOTHER_PATH -> {
                // 1. The master serves /.well-known of the name, as one of Kuifje's two does: refused, naming it.
                String there = name + "-there";
                String known = name + "-known";
                ADDRESSES.addAll(List.of(there, known));
                MovingApps.pathSite(there, hostname, "/.well-known", null);
                String[] made = after("sites ", kuifje.ask("shared-name-sites " + name + " " + hostname)).split(" ");
                settleLinked();
                assertThat(refusedIn(() -> addressMoveAsked(peer + "-" + made[0], "Robbedoes")))
                    .as("step 1: refused in words").isEqualTo(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                        .of("move_server_address_taken").withArg("address", hostname)));

                // 2. At /api it is in no one's way: both land beside it, each at its path, all three served there.
                Row route = Models.get(SiteDomainModel.class).find().noCache()
                    .where(SiteDomainModel.HOSTNAME.eq(hostname)).first();
                route.set(SiteDomainModel.PATH, "/api");
                Models.get(SiteDomainModel.class).save(route);
                assertThat(refusedIn(() -> addressMoveAsked(peer + "-" + made[0], "Robbedoes"))).as("step 2: moved,"
                    + " the servers said:\n%s", moveLines()).isEqualTo(OperationRunStatus.SUCCEEDED.name());
                for (String site : List.of(name, known, there)) {
                    assertThat(Models.get(SiteModel.class).find().noCache().where(SiteModel.NAME.eq(site)).first()
                        .get(SiteModel.ENABLED)).as("step 2: %s served", site).isEqualTo(Boolean.TRUE);
                }
            }
            default -> throw new IllegalStateException("no row " + row);
        }
    }

    /** @return the run the master starts for a move of the address of that key, asked as its operator */
    private static Long addressMoveAsked(String subject, String server) {
        return OperationPipeline.invoke(OperationRequest.of(InstanceOperations.MOVE_ADDRESS_TO_SERVER,
                CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjectKeys(List.of(subject))
            .form(Map.of(InstanceOperations.TARGET_SERVER.getName(), server)).invocation(Uuids.v7())).run();
    }

    /**
     * An app built from Git takes its connection along: the connection made on Kuifje stays one thing with one home
     * and one code, the server the app goes to holds a copy that builds with the same key, never shared with the
     * master nor changed there, a landing that fails leaves no copy, and a move back home lands on the connection
     * itself and leaves no copy where it was. The key travels only inside the move's sealed archive: it is in no run's
     * text and in no record the master keeps. A copy reaches no more than its home gives it, whoever moves it.
     */
    @Test
    void aGitBuiltAppTakesItsConnectionAlong() throws Exception {
        String name = "shop-from-git";
        MADE.add(name);
        String hostname = name + "." + ZONE;
        String[] made = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + hostname))
            .split(" ");
        String code = made[1];
        McpHttpSession assistant = assistant();
        try {
            // 1. Kuifje makes a connection and the app builds from it there; the master keeps one record of it, under
            //    Kuifje, without its key. Aimed at a private address and given to a tenant, it reaches the public
            //    internet alone.
            String[] connection = after("git-connection ", kuifje.ask("git-connection " + name + "-git")).split(" ");
            String git = connection[1];
            assertThat(kuifje.ask("git-source " + made[0] + " " + connection[0])).isEqualTo("ok");
            String key = after("git-access ", kuifje.ask("git-access " + name));
            assertThat(key).as("step 1: Kuifje builds with the connection's key").matches("[0-9a-f]{64}");
            assertThat(kuifje.ask("git-reach " + git)).as("step 1: a tenant's connection reaches the public internet")
                .isEqualTo("git-reach public");
            settleLinked();
            assertThat(CodeHomes.peerOf(git)).as("step 1: its one home").isEqualTo(peer);
            assertThat(PeerRecords.byCodes(peer, List.of(git))).as("step 1: kept once, without its key")
                .singleElement().satisfies(kept -> assertThat(kept.document()).doesNotContain("PRIVATE KEY"));

            // 2. A move to the master whose landing fails there leaves no copy of the connection on the master, and
            //    the app builds on Kuifje as before.
            FakeNativeDaemons.DURING_START.set(() -> {
                throw new IllegalStateException("the daemon refused the start");
            });
            String failed;
            try {
                failed = moved(assistant, code, ROBBEDOES, "step 2");
            } finally {
                FakeNativeDaemons.DURING_START.set(null);
            }
            assertThat(failed).as("step 2: the run failed in the start's words").doesNotContain("status: succeeded")
                .contains("the daemon refused the start");
            assertThat(place(ROBBEDOES).ask("git-held " + git)).as("step 2: no copy on the master")
                .isEqualTo("git-held none");
            assertThat(kuifje.ask("git-access " + name)).as("step 2: Kuifje still builds with it")
                .isEqualTo("git-access " + key);

            // 3. The app moves to Haddock, which never held the connection but holds another of its own: Haddock
            //    builds with the same key from a copy under the same code whose home is Kuifje, the app's settings
            //    naming that copy's own row there (never Kuifje's number, which may name another connection there);
            //    the copy, landed by an administrator, still reaches the public internet alone; Kuifje keeps its own;
            //    the master still answers Kuifje for the code and keeps nothing of it under Haddock; the run never
            //    names the key.
            String decoy = after("git-connection ", haddock.ask("git-connection other-git")).split(" ")[0];
            String run = moved(assistant, code, HADDOCK, "step 3");
            assertThat(run).as("step 3: the run, what the two servers said:\n%s", moveLines())
                .contains("status: succeeded").doesNotContain("PRIVATE KEY").doesNotContain(key);
            assertThat(haddock.ask("git-access " + name)).as("step 3: Haddock builds with the same key")
                .isEqualTo("git-access " + key);
            String held = haddock.ask("git-held " + git);
            assertThat(held).as("step 3: a copy whose home is Kuifje").endsWith(" Kuifje");
            String copy = held.split(" ")[1];
            assertThat(copy).as("step 3: the copy is a row of its own").isNotEqualTo(decoy);
            assertThat(haddock.ask("git-named " + name)).as("step 3: the app names the copy's row")
                .isEqualTo("git-named " + copy);
            assertThat(haddock.ask("git-reach " + git)).as("step 3: no wider reach after an administrator's move")
                .isEqualTo("git-reach public");
            assertThat(kuifje.ask("git-held " + git)).as("step 3: Kuifje keeps its own")
                .isEqualTo("git-held " + connection[0] + " own");
            settleLinked();
            assertThat(CodeHomes.peerOf(git)).as("step 3: still one home").isEqualTo(peer);
            assertThat(PeerRecords.byCodes(peerOf(HADDOCK), List.of(git))).as("step 3: no record under Haddock")
                .isEmpty();

            // 3b. What uses a connection is read from every schema naming one: a template on Haddock naming the copy
            //     is a user of it beside the app.
            String template = after("git-template ", haddock.ask("git-template shop-template " + copy));
            assertThat(haddock.ask("git-users " + git)).as("step 3b: the app and the template use it")
                .isEqualTo("git-users " + name + ",shop-template");
            assertThat(haddock.ask("template-gone " + template)).isEqualTo("ok");

            // 4. Haddock's copy is its home's to change: its operator is refused, told of no other linked server.
            assertThat(haddock.ask("git-rename " + git + " renamed")).as("step 4: refused on the copy")
                .isEqualTo("git-rename refused " + MovingApps.english(HohenheimMicrocopy.VIOLATIONS
                    .of("git_connection_held").withArg("name", name + "-git").withArg("server", "another server")));

            // 5. The app moves home to Kuifje: it lands on the connection itself (no second row there), builds with
            //    the same key, and Haddock keeps no copy.
            long before = Long.parseLong(after("git-connections ", kuifje.ask("git-connections")));
            assertThat(moved(assistant, code, KUIFJE, "step 5")).as("step 5: the run").contains("status: succeeded");
            assertThat(kuifje.ask("git-access " + name)).as("step 5: builds with the same key at home")
                .isEqualTo("git-access " + key);
            assertThat(kuifje.ask("git-connections")).as("step 5: no second row at home")
                .isEqualTo("git-connections " + before);
            assertThat(haddock.ask("git-held " + git)).as("step 5: no copy left on Haddock")
                .isEqualTo("git-held none");
            assertThat(kuifje.ask("git-reach " + git)).as("step 5: still the public internet alone at home")
                .isEqualTo("git-reach public");

            // 6. Both servers are kept to people now, and the two talk straight to each other in a move: Kuifje's own
            //    run and Haddock's copy of the connection say "another server"; whoever is shown both reads the names.
            keep(true);
            String quiet = moved(assistant, code, HADDOCK, "step 6");
            assertThat(quiet).as("step 6: the run, what the two servers said:\n%s", moveLines())
                .contains("status: succeeded");
            Matcher runCode = RUN_CODE.matcher(quiet);
            assertThat(runCode.find()).as("step 6: its code in %s", quiet).isTrue();
            assertThat(kuifje.ask("run " + runCode.group())).as("step 6: as Kuifje reads it")
                .contains("another server").doesNotContain("Haddock");
            assertThat(haddock.ask("git-held " + git)).as("step 6: the copy's home").endsWith(" another server");
        } finally {
            keep(false);
            settleLinked();
        }
    }

    /** Keeps every linked server to this master's operator, or opens them again. */
    private static void keep(boolean kept) {
        for (Row server : LinkedServers.all()) {
            UUID id = server.get(LinkedServerModel.ID);
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(id))
                .assign(LinkedServerModel.KEPT_SINCE, kept ? Now.instant() : null).updateAll();
            if (kept) {
                ServerSight.keepNew(id, TenantConduits.operator());
            }
        }
    }

    /**
     * A release-managed app built from Git moves with the image its serving release runs: it lands serving that image
     * of the same commit under its code, builds there with the connection it took along, and serves at home until it
     * serves there, the proxy forwarding to its serving release while the app's record is moving. A landing that
     * fails leaves it serving at home and nothing there; one that never built is refused in step 1, before anything
     * stops; a backup of it stays refused, since only a move carries what built it.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"application", "static-site"})
    void aReleaseManagedAppBuiltFromGitMovesWithItsServingImage(String kind) throws Exception {
        String name = "git-" + kind;
        String unbuilt = name + "-unbuilt";
        MADE.addAll(List.of(name, unbuilt));
        assertThat(place(ROBBEDOES).ask("release-host")).startsWith("release-host ");
        FakeDockerDaemon robbedoes = MovingApps.docker();
        McpHttpSession assistant = assistant();
        try {
            // 1. Kuifje's app builds from a connection of its own; its serving release runs an image of the commit, and
            //    the proxy forwards its address to it.
            String[] connection = after("git-connection ", kuifje.ask("git-connection " + name + "-git")).split(" ");
            String[] made = after("built-app ", kuifje.ask("built-app " + name + " " + kind + " " + name + "."
                + ZONE + " " + connection[0] + " built")).split(" ");
            String code = made[1];
            String key = after("git-access ", kuifje.ask("git-access " + name));
            assertThat(key).as("step 1: it builds with the connection's key").matches("[0-9a-f]{64}");
            String serving = kuifje.ask("serving " + name);
            assertThat(serving).as("step 1: a release of the commit").startsWith("serving " + MovingApps.COMMIT
                + " sha256:");
            String image = serving.substring(serving.lastIndexOf(' ') + 1);
            String home = kuifje.ask("upstream " + name);
            assertThat(home).as("step 1: served").startsWith("upstream served ");
            String releaseStatus = home.substring(home.lastIndexOf(' ') + 1);

            // 2. A backup of it is still refused: only a move carries the image its repository was built into.
            assertThat(kuifje.ask("backup-now " + name)).as("step 2: a backup refused")
                .isEqualTo("backup-now refused " + MovingApps.english(HohenheimMicrocopy.VIOLATIONS
                    .of("instance_backup_source_unreproducible").withArg("name", name)));

            // 3. An app of the same source that never built is refused in step 1, in words, and stays as it was.
            String[] never = after("built-app ", kuifje.ask("built-app " + unbuilt + " " + kind + " " + unbuilt
                + "." + ZONE + " " + connection[0] + " unbuilt")).split(" ");
            settleLinked();
            String untouched = kuifje.ask("holds " + unbuilt);
            assertThat(refusedIn(() -> moveAsked(never[0], "Robbedoes", TenantConduits.operator(), Uuids.v7())))
                .as("step 3: refused in step 1").isEqualTo(MovingApps.english(HohenheimMicrocopy.VIOLATIONS
                    .of("application_never_built").withArg("name", unbuilt)));
            assertThat(kuifje.ask("holds " + unbuilt)).as("step 3: untouched").isEqualTo(untouched);

            // 3b. While Docker on the host Robbedoes would run it does not answer, Robbedoes refuses it at the ticket,
            //     naming its Docker and that host, before anything stopped or was sent: it serves at home as before.
            String before = kuifje.ask("holds " + name);
            String host = HostModel.labelOf(Integer.parseInt(after("release-host ", place(ROBBEDOES)
                .ask("release-host"))));
            robbedoes.answering(false);
            String silent;
            try {
                silent = refusedIn(() -> moveAsked(made[0], "Robbedoes", TenantConduits.operator(), Uuids.v7()));
            } finally {
                robbedoes.answering(true);
            }
            assertThat(silent).as("step 3b: refused at the ticket, in its words").startsWith(MovingApps.english(
                HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_runtime_silent").withArg("runtime",
                    HostModel.runtimeLabel(HostModel.RUNTIME_DOCKER)).withArg("host", host)
                    .withArg("server", "Robbedoes").withArg("reason", ""))).contains("Connection refused");
            assertThat(kuifje.ask("holds " + name)).as("step 3b: untouched").isEqualTo(before);
            assertThat(kuifje.ask("upstream " + name)).as("step 3b: served at home").isEqualTo(home);

            // 4. A landing whose start fails on Robbedoes leaves it served at home, never stopped, and nothing there.
            robbedoes.failNextCreate(new IOException("the daemon refused the create"));
            String failed = moved(assistant, code, ROBBEDOES, "step 4");
            assertThat(failed).as("step 4: the run failed in the landing's words\n%s", moveLines())
                .doesNotContain("status: succeeded").contains("step 3: Stop the app (skipped)")
                .contains("outcome: Restore of " + name + " failed: Deploy of " + name + " failed: ");
            assertThat(kuifje.ask("upstream " + name)).as("step 4: served at home").isEqualTo(home);
            assertThat(place(ROBBEDOES).ask("holds " + name)).as("step 4: nothing there").isEqualTo("holds none");
            assertThat(place(ROBBEDOES).ask("git-held " + connection[1])).as("step 4: no copy of the connection")
                .isEqualTo("git-held none");

            // 5. The move lands: while Robbedoes starts it, Kuifje's proxy still forwards its address to the serving
            //    release, whose status the move leaves alone. Robbedoes serves the image it carried, of the same
            //    commit, under its code, nothing built, and builds with the same key; Kuifje holds it no more.
            AtomicReference<String> during = new AtomicReference<>();
            robbedoes.duringNextStart(() -> {
                try {
                    during.set(kuifje.ask("upstream " + name));
                } catch (Exception unasked) {
                    throw new IllegalStateException(unasked);
                }
            });
            String run = moved(assistant, code, ROBBEDOES, "step 5");
            assertThat(run).as("step 5: the run, what the servers said:\n%s", moveLines()).contains("status: succeeded")
                .contains("outcome: " + code + " runs on Robbedoes now").contains("with the same code")
                .contains("step 3: Stop the app (skipped)").doesNotContain("PRIVATE KEY").doesNotContain(key);
            assertThat(during.get()).as("step 5: served at home while it lands").startsWith("upstream served ")
                .endsWith(" " + releaseStatus);
            assertThat(robbedoes.calls()).as("step 5: the carried image loaded").contains("image-load:" + image);
            assertThat(place(ROBBEDOES).ask("serving " + name)).as("step 5: the same commit and image")
                .isEqualTo(serving);
            assertThat(place(ROBBEDOES).ask("upstream " + name)).as("step 5: served there")
                .startsWith("upstream served ");
            assertThat(place(ROBBEDOES).ask("git-access " + name)).as("step 5: builds with the same key")
                .isEqualTo("git-access " + key);
            assertThat(kuifje.ask("holds " + name)).as("step 5: Kuifje holds it no more").isEqualTo("holds none");
        } finally {
            settleLinked();
        }
    }

    /**
     * An app moves with the containers that run its image (a worker and an admin of an API, each with its own command,
     * secret and site): step 1 names them, or refuses naming the one holding what a move does not carry; they land
     * there following the landed app, on the image it carried, under their codes, every moved name repointed, served
     * and answered by the master's name server, the admin's answered there with its path prefix and response headers,
     * and passed on from home until old DNS answers expire; home holds none of them, also when it settles a landing it
     * never heard at its boot. A container's failing start there takes the whole move back and leaves nothing there,
     * not even in the trash. The app moves back with its containers, nothing deleted by hand: home replaces what their
     * move away left in its trash, and the master's trashing of its own copies hands every moved name on, still
     * served. A landing there that fails then leaves the master as it was, each code still naming its leftover, so the
     * next move there replaces those leftovers. Moving a container alone stays refused, in words that say to move its
     * app.
     *
     * AIDEV-NOTE: before the followers moved along, step 1 said the app could move and its retire here was refused
     * while containers followed it: landed there, not retired here, on two servers.
     */
    @Test
    void anAppMovesWithTheContainersThatRunItsImage() throws Exception {
        String name = "api-followed";
        String worker = name + "-worker";
        String admin = name + "-admin";
        String adminHost = admin + "." + ZONE;
        MADE.addAll(List.of(name, worker, admin));
        assertThat(place(ROBBEDOES).ask("release-host")).startsWith("release-host ");
        FakeDockerDaemon robbedoes = MovingApps.docker();
        McpHttpSession assistant = assistant();
        try {
            // 1. Kuifje's API serves a release built of its repository; the worker and the admin run its image, each
            //    with a secret and a site of its own, the admin's name pointed at Kuifje.
            String[] connection = after("git-connection ", kuifje.ask("git-connection " + name + "-git")).split(" ");
            String[] made = after("built-app ", kuifje.ask("built-app " + name + " application " + name + "."
                + ZONE + " " + connection[0] + " built")).split(" ");
            String code = made[1];
            String serving = kuifje.ask("serving " + name);
            String image = serving.substring(serving.lastIndexOf(' ') + 1);
            Map<String, String[]> followers = new LinkedHashMap<>();
            for (String follower : List.of(admin, worker)) {
                followers.put(follower, after("follower ", kuifje.ask("follower " + follower + " " + name + " "
                    + follower + "." + ZONE)).split(" "));
                assertThat(kuifje.ask("follower-of " + follower)).as("step 1: %s runs the app's image", follower)
                    .isEqualTo("follower-of " + name + " " + image + " " + InstanceModel.STATUS_RUNNING);
            }
            String adminCertificate = followers.get(admin)[2];
            assertThat(kuifje.ask("serves " + adminHost)).as("step 1: the admin's name")
                .isEqualTo("serves " + admin + "-site " + adminCertificate);
            int record = DnsFixtures.record(zone, admin, "A", KUIFJE_IP);
            Map<String, Integer> records = new LinkedHashMap<>();
            records.put(name + "." + ZONE, DnsFixtures.record(zone, name, "A", KUIFJE_IP));
            records.put(adminHost, record);
            records.put(worker + "." + ZONE, DnsFixtures.record(zone, worker, "A", KUIFJE_IP));
            // Kuifje's Docker host answers at Kuifje's address: the master repoints the moved names from it.
            assertThat(kuifje.ask("docker-host-ip " + KUIFJE_IP)).isEqualTo("ok");
            // The app's name and the admin's each have a path prefix and a response header of their own.
            String appHost = name + "." + ZONE;
            Map<String, String> shapes = new LinkedHashMap<>();
            for (String hostname : List.of(appHost, adminHost)) {
                String shape = kuifje.ask("address-shape " + hostname + " /" + hostname.substring(0,
                    hostname.indexOf('.')) + " X-Served-As " + hostname);
                assertThat(shape).as("step 1: %s shaped", hostname).startsWith("address-shape /");
                shapes.put(hostname, shape);
            }
            settleLinked();
            // Somebody who is no administrator holds the console of the worker, by the master's grant.
            UUID holder = ApiSupport.user(worker + "@move.test", "Holder of " + worker);
            String workerCode = followers.get(worker)[1];
            RecordGrants.grant(GrantSubjectType.USER, holder, InstanceModel.MODEL_ID,
                subjectOf(KUIFJE, InstanceModel.MODEL_ID, workerCode), HohenheimCapabilities.CONSOLE, true);

            // 2. A container moved alone is refused, in words that say to move its app.
            assertThat(refusedIn(() -> moveAsked(followers.get(worker)[0], "Robbedoes", TenantConduits.operator(),
                Uuids.v7()))).as("step 2: refused alone").isEqualTo(MovingApps.english(HohenheimMicrocopy
                .INSTANCE_MIGRATE.of("move_server_follower_alone").withArg("name", worker).withArg("app", name)));

            // 3. A container holding what a move does not carry refuses its app's move in step 1, naming it; nothing
            //    of them changed.
            assertThat(kuifje.ask("schedule " + followers.get(admin)[0] + " add")).isEqualTo("ok");
            String untouched = kuifje.ask("holds " + admin);
            assertThat(refusedIn(() -> moveAsked(made[0], "Robbedoes", TenantConduits.operator(), Uuids.v7())))
                .as("step 3: refused in step 1").isEqualTo(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                    .of("move_server_follower_refused").withArg("name", admin).withArg("app", name)
                    .withArg("reason", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_keeps_schedules")
                        .withArg("name", admin).withArg("count", 1L))));
            assertThat(kuifje.ask("holds " + admin)).as("step 3: untouched").isEqualTo(untouched);
            assertThat(kuifje.ask("schedule " + followers.get(admin)[0] + " remove")).isEqualTo("ok");

            // 4. A container whose start fails on Robbedoes takes the whole move back: the app and both containers
            //    serve at home as before, nothing of them on Robbedoes, not even in its trash.
            String home = kuifje.ask("upstream " + name);
            robbedoes.duringNextStart(() -> robbedoes.failNextCreate(new IOException("the daemon refused it")));
            String failed = moved(assistant, code, ROBBEDOES, "step 4");
            assertThat(failed).as("step 4: the run failed in the container's landing words\n%s", moveLines())
                .doesNotContain("status: succeeded").contains("outcome: Restore of " + admin + " failed");
            assertThat(kuifje.ask("upstream " + name)).as("step 4: served at home").isEqualTo(home);
            for (String each : List.of(name, admin, worker)) {
                assertThat(place(ROBBEDOES).ask("holds " + each)).as("step 4: no %s there", each)
                    .isEqualTo("holds none");
            }
            for (String follower : followers.keySet()) {
                assertThat(kuifje.ask("follower-of " + follower)).as("step 4: %s runs at home", follower)
                    .isEqualTo("follower-of " + name + " " + image + " " + InstanceModel.STATUS_RUNNING);
            }
            assertThat(kuifje.ask("serves " + adminHost)).as("step 4: the admin's name at home")
                .isEqualTo("serves " + admin + "-site " + adminCertificate);
            assertThat(Models.get(InstanceModel.class).find().withTrashed().noCache()
                .where(InstanceModel.NAME.in(List.of(name, admin, worker))).all())
                .as("step 4: nothing of the taken-back landing in Robbedoes's trash").isEmpty();

            // 5. The move lands, step 1 naming the containers going along: Robbedoes runs them under their codes,
            //    following the landed app on the image it carried, each with its own secret, the admin's name
            //    repointed and answered there with its certificate, every moved name with its path prefix and
            //    response headers; Kuifje holds none of them and passes every moved name on until old DNS answers
            //    expire.
            MovingApps.dockerHostIp(MASTER_FAKE_HOST, MASTER_IP);
            String run = moved(assistant, code, ROBBEDOES, "step 5");
            assertThat(run).as("step 5: the run, what the servers said:\n%s", moveLines()).contains("status: succeeded")
                .contains(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_followers_along")
                    .withArg("containers", admin + ", " + worker)));
            assertThat(place(ROBBEDOES).ask("serving " + name)).as("step 5: the app's image").isEqualTo(serving);
            for (Map.Entry<String, String[]> follower : followers.entrySet()) {
                String there = place(ROBBEDOES).ask("holds " + follower.getKey());
                assertThat(there).as("step 5: %s there under its code", follower.getKey())
                    .startsWith("holds ").endsWith(" none")
                    .contains(" " + follower.getValue()[1] + " " + InstanceModel.STATUS_RUNNING + " ");
                assertThat(place(ROBBEDOES).ask("follower-of " + follower.getKey()))
                    .as("step 5: %s follows the landed app", follower.getKey())
                    .isEqualTo("follower-of " + name + " " + image + " " + InstanceModel.STATUS_RUNNING);
                assertThat(place(ROBBEDOES).ask("variables " + there.split(" ")[1]))
                    .as("step 5: %s keeps its secret", follower.getKey())
                    .isEqualTo("variables " + MovingApps.VARIABLE + "=token-of-" + follower.getKey());
                assertThat(kuifje.ask("holds " + follower.getKey())).as("step 5: Kuifje holds no %s", follower.getKey())
                    .isEqualTo("holds none");
            }
            assertThat(place(ROBBEDOES).ask("serves " + adminHost)).as("step 5: the admin's name answered there")
                .isEqualTo("serves " + admin + "-site " + adminCertificate);
            for (Map.Entry<String, Integer> moved : records.entrySet()) {
                answersAt(moved.getValue(), moved.getKey(), ROBBEDOES, "step 5");
            }
            for (String hostname : List.of(appHost, adminHost)) {
                assertThat(place(ROBBEDOES).ask("address-shape " + hostname))
                    .as("step 5: %s keeps its path prefix and response headers", hostname)
                    .isEqualTo(shapes.get(hostname));
                assertThat(kuifje.ask("passes-on " + hostname)).as("step 5: Kuifje passes %s on", hostname)
                    .isEqualTo("passes-on true");
            }
            assertThat(kuifje.ask("holds " + name)).as("step 5: Kuifje holds the app no more").isEqualTo("holds none");

            // 6. The app moves back to Kuifje with both containers, nothing deleted by hand: Kuifje replaced what their
            //    move away left in its trash, and runs them under their codes; Robbedoes trashed its copies, holding
            //    one leftover of each, and every moved name points at Kuifje, served and answered. The right given on
            //    the worker went along each way.
            settleLinked();
            assertThat(rightsOn(InstanceModel.MODEL_ID, subjectOf(ROBBEDOES, InstanceModel.MODEL_ID, workerCode)))
                .as("step 6: held on Robbedoes").containsExactly(holder + " " + HohenheimCapabilities.CONSOLE);
            String back = moved(assistant, code, KUIFJE, "step 6");
            assertThat(back).as("step 6: the run back, what the servers said:\n%s", moveLines())
                .contains("status: succeeded")
                .contains("The copy Kuifje kept in its trash from an earlier move away was deleted for good");
            assertThat(kuifje.ask("serving " + name)).as("step 6: the app serves its image on Kuifje again")
                .isEqualTo(serving);
            for (String each : List.of(name, admin, worker)) {
                assertThat(kuifje.ask("holds " + each)).as("step 6: %s is on Kuifje again", each)
                    .startsWith("holds ").doesNotContain("holds none");
                if (!each.equals(name)) {
                    assertThat(kuifje.ask("follower-of " + each)).as("step 6: %s follows the app on Kuifje", each)
                        .isEqualTo("follower-of " + name + " " + image + " " + InstanceModel.STATUS_RUNNING);
                }
                assertThat(kuifje.ask("leftovers " + each)).as("step 6: no leftover of %s on Kuifje", each)
                    .isEqualTo("leftovers 0");
                assertThat(place(ROBBEDOES).ask("holds " + each)).as("step 6: Robbedoes holds no %s", each)
                    .isEqualTo("holds none");
                assertThat(place(ROBBEDOES).ask("leftovers " + each)).as("step 6: one leftover of %s there", each)
                    .isEqualTo("leftovers 1");
            }
            for (Map.Entry<String, Integer> moved : records.entrySet()) {
                answersAt(moved.getValue(), moved.getKey(), KUIFJE, "step 6");
            }

            // 6b. A landing on Robbedoes that fails is taken back and leaves Robbedoes as it was before it began: the
            //     code of the app and of each container names what their move away left in its trash there, before
            //     the landing and after it, and nothing else of them is there.
            Map<String, String> codes = new LinkedHashMap<>();
            codes.put(name, code);
            followers.forEach((follower, values) -> codes.put(follower, values[1]));
            Map<String, String> leftoversThere = new LinkedHashMap<>();
            for (Map.Entry<String, String> each : codes.entrySet()) {
                List<Row> kept = Models.get(InstanceModel.class).find().withTrashed().noCache()
                    .where(InstanceModel.NAME.eq(each.getKey())).where(InstanceModel.MOVE_TO.isNotNull()).all()
                    .stream().filter(InstanceModel.SOFT_DELETE::isTrashed).toList();
                assertThat(kept).as("step 6b: Robbedoes keeps one leftover of %s", each.getKey()).hasSize(1);
                leftoversThere.put(each.getKey(), String.valueOf((Object) kept.getFirst().get(InstanceModel.ID)));
                assertThat(RecordCodes.keyOfCode(InstanceModel.MODEL_ID, each.getValue()))
                    .as("step 6b: before the landing, %s's code names its leftover", each.getKey())
                    .isEqualTo(leftoversThere.get(each.getKey()));
            }
            settleLinked();
            assertThat(rightsOn(InstanceModel.MODEL_ID, subjectOf(KUIFJE, InstanceModel.MODEL_ID, workerCode)))
                .as("step 6: and back on Kuifje").containsExactly(holder + " " + HohenheimCapabilities.CONSOLE);
            robbedoes.duringNextStart(() -> robbedoes.failNextCreate(new IOException("the daemon refused it")));
            String failedAgain = moved(assistant, code, ROBBEDOES, "step 6b");
            assertThat(failedAgain).as("step 6b: the run failed in the container's landing words\n%s", moveLines())
                .doesNotContain("status: succeeded").contains("outcome: Restore of " + admin + " failed");
            for (Map.Entry<String, String> each : codes.entrySet()) {
                assertThat(RecordCodes.keyOfCode(InstanceModel.MODEL_ID, each.getValue()))
                    .as("step 6b: after the landing taken back, %s's code names its leftover", each.getKey())
                    .isEqualTo(leftoversThere.get(each.getKey()));
                assertThat(place(ROBBEDOES).ask("holds " + each.getKey())).as("step 6b: no %s there", each.getKey())
                    .isEqualTo("holds none");
                assertThat(place(ROBBEDOES).ask("leftovers " + each.getKey()))
                    .as("step 6b: the one leftover of %s there", each.getKey()).isEqualTo("leftovers 1");
                assertThat(kuifje.ask("holds " + each.getKey())).as("step 6b: %s still on Kuifje", each.getKey())
                    .doesNotContain("holds none");
            }

            // 6c. The next move there lands, nothing purged by hand: Robbedoes replaces what their move away left in
            //     its trash and runs the app and both containers.
            settleLinked();
            String again = moved(assistant, code, ROBBEDOES, "step 6c");
            assertThat(again).as("step 6c: the run, what the servers said:\n%s", moveLines())
                .contains("status: succeeded")
                .contains("The copy Robbedoes kept in its trash from an earlier move away was deleted for good");
            for (String each : codes.keySet()) {
                assertThat(place(ROBBEDOES).ask("holds " + each)).as("step 6c: %s runs on Robbedoes", each)
                    .startsWith("holds ").doesNotContain("holds none");
                assertThat(kuifje.ask("holds " + each)).as("step 6c: Kuifje holds no %s", each)
                    .isEqualTo("holds none");
            }

            // 7. Kuifje stops before it hears that a second API landed with its admin: its boot settle retires both
            //    there as a heard landing does, the admin's name repointed and passed on.
            String stranded = "api-stranded";
            String strandedAdmin = stranded + "-admin";
            String strandedHost = strandedAdmin + "." + ZONE;
            MADE.addAll(List.of(stranded, strandedAdmin));
            String[] second = after("built-app ", kuifje.ask("built-app " + stranded + " application " + stranded
                + "." + ZONE + " " + connection[0] + " built")).split(" ");
            String secondServing = kuifje.ask("serving " + stranded);
            assertThat(kuifje.ask("follower " + strandedAdmin + " " + stranded + " " + strandedHost))
                .startsWith("follower ");
            int strandedRecord = DnsFixtures.record(zone, strandedAdmin, "A", KUIFJE_IP);
            settleLinked();
            assertThat(kuifje.ask("lose-land stopped")).isEqualTo("ok");
            Long runId = moveAsked(second[0], "Robbedoes", TenantConduits.operator(), Uuids.v7());
            assertThat(ended(runId).status()).as("step 7: the run, its landing unheard\n%s", moveLines())
                .isEqualTo(OperationRunStatus.ABANDONED);
            assertThat(kuifje.ask("recover " + second[0]))
                .as(() -> "step 7: its boot settles the move; Kuifje said:\n" + kuifje.tail())
                .isEqualTo("recovered trashed");
            assertThat(place(ROBBEDOES).ask("follower-of " + strandedAdmin)).as("step 7: the admin landed")
                .isEqualTo("follower-of " + stranded + " " + secondServing.substring(secondServing.lastIndexOf(' ')
                    + 1) + " " + InstanceModel.STATUS_RUNNING);
            assertThat(kuifje.ask("holds " + strandedAdmin)).as("step 7: Kuifje holds no admin")
                .isEqualTo("holds none");
            assertThat((String) Models.get(DnsRecordModel.class).find().noCache()
                .where(DnsRecordModel.ID.eq(strandedRecord)).first().get(DnsRecordModel.VALUE))
                .as("step 7: the admin's name repointed; the servers said:\n%s", moveLines()).isEqualTo(MASTER_IP);
            assertThat(kuifje.ask("passes-on " + strandedHost)).as("step 7: Kuifje passes the admin's name on")
                .isEqualTo("passes-on true");
        } finally {
            kuifje.ask("docker-host-ip none");
            MovingApps.dockerHostIp(MASTER_FAKE_HOST, "none");
            settleLinked();
        }
    }

    /**
     * A Git connection is made once and given to an app on another server in one call of the master's tools: the
     * server the app lives on gets it from its home straight, sealed for that one hand-over, with its home's reach; a
     * home that does not answer refuses the pick before anything changes; the key is never in an answer or a record
     * the master keeps.
     *
     * AIDEV-NOTE: the forks serve no apps role (every role but databases is off there), so a settings write on a
     * fork's app stops at its panel after the hand-over (step 6); the holder that writes settings is the master here.
     */
    @Test
    void aConnectionMadeOnceIsGivenToAnAppOnAnyServer() throws Exception {
        McpHttpSession assistant = assistant();
        MADE.addAll(List.of("pick-site", "pick-master-site"));
        try {
            // 1. Kuifje makes a connection (its home: aimed at a private address and given to a tenant, so the public
            //    internet alone); the master has a static site that builds from Git once it is given one.
            String[] made = after("git-connection ", kuifje.ask("git-connection pick-kuifje-git")).split(" ");
            String git = made[1];
            String key = after("git-key ", kuifje.ask("git-key " + git));
            String[] own = after("static-app ", place(ROBBEDOES).ask("static-app pick-master-site")).split(" ");
            settleLinked();

            // 2. Given while Kuifje does not answer, the call is refused in words before anything changes: the master
            //    holds no copy and its app names no connection.
            relay.retarget(closedPort());
            McpHttpSession.Answer silent;
            try {
                silent = assistant.call("app_static_site_set", Map.of("code", own[1], "git_connection", git,
                    "repository", MovingApps.REPOSITORY));
            } finally {
                relay.retarget(kuifje.port());
            }
            assertThat(silent.error()).as("step 2: refused: " + silent.text()).isTrue();
            assertThat(silent.text()).as("step 2: in words").contains(MovingApps.english(HohenheimMicrocopy.VIOLATIONS
                .of("git_connection_bring_home_silent").withArg("server", "Kuifje").withArg("code", git)));
            assertThat(place(ROBBEDOES).ask("git-held " + git)).as("step 2: no copy").isEqualTo("git-held none");
            assertThat(place(ROBBEDOES).ask("git-named pick-master-site")).as("step 2: the app unchanged")
                .isEqualTo("git-named null");

            // 3. Kuifje answering, on another build than the master in this link protocol (no refusal for that), ONE
            //    call of the master's tool gives the master's app Kuifje's connection (its code decides nothing of
            //    where the call runs): the master holds a copy under the same code whose home is Kuifje, handed by
            //    Kuifje straight, the app's settings naming that copy, and builds with the same key; the copy reaches
            //    the public internet alone, as its home gives it; Kuifje counts one holder.
            Row home = LinkedServers.check(kuifjeLink());
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(home.get(LinkedServerModel.ID)))
                .assign(LinkedServerModel.BUILD, "another-build").updateAll();
            assertThat(LinkState.of(kuifjeLink())).as("step 3: another build is reachable")
                .isEqualTo(LinkState.REACHABLE);
            McpHttpSession.Answer given = assistant.call("app_static_site_set", Map.of("code", own[1],
                "git_connection", git, "repository", MovingApps.REPOSITORY));
            assertThat(given.error()).as("step 3: given in one call: " + given.text()).isFalse();
            String held = place(ROBBEDOES).ask("git-held " + git);
            assertThat(held).as("step 3: a copy whose home is Kuifje").endsWith(" Kuifje");
            assertThat(place(ROBBEDOES).ask("git-named pick-master-site")).as("step 3: the app names the copy")
                .isEqualTo("git-named " + held.split(" ")[1]);
            assertThat(place(ROBBEDOES).ask("git-access pick-master-site")).as("step 3: built with Kuifje's key")
                .isEqualTo("git-access " + key);
            assertThat(place(ROBBEDOES).ask("git-reach " + git)).as("step 3: no wider reach than its home gives it")
                .isEqualTo("git-reach public");
            assertThat(kuifje.ask("git-held-by " + git)).as("step 3: Kuifje recorded its holder")
                .isEqualTo("git-held-by 1");

            // 4. The master keeps one record of the connection, under Kuifje, without its key: the copy it holds is
            //    never a second record, and the code keeps its one home.
            settleLinked();
            assertThat(CodeHomes.peerOf(git)).as("step 4: still Kuifje's").isEqualTo(peer);
            assertThat(PeerRecords.byCodes(peer, List.of(git))).as("step 4: kept once, without its key")
                .singleElement().satisfies(kept -> assertThat(kept.document()).doesNotContain("PRIVATE KEY"));

            // 5. No key in any answer: the refusal, the pick, and a read of the connection.
            for (McpHttpSession.Answer answer : List.of(silent, given,
                    assistant.call("read", Map.of("codes", List.of(git))))) {
                assertThat(answer.text()).as("step 5: no key in an answer").doesNotContain("PRIVATE KEY");
            }

            // 6. A linked server is a holder the same way: a call naming Haddock's app and the master's connection
            //    runs on Haddock, which gets the connection from the master straight, with its key and its reach.
            String[] master = after("git-connection ", place(ROBBEDOES).ask("git-connection pick-git")).split(" ");
            String masterKey = after("git-key ", place(ROBBEDOES).ask("git-key " + master[1]));
            String[] site = after("static-app ", haddock.ask("static-app pick-site")).split(" ");
            settleLinked();
            McpHttpSession.Answer onHaddock = assistant.call("app_static_site_set", Map.of("code", site[1],
                "git_connection", master[1], "repository", MovingApps.REPOSITORY));
            assertThat(haddock.ask("git-held " + master[1])).as("step 6: a copy whose home is Robbedoes: %s",
                onHaddock.text()).endsWith(" Robbedoes");
            assertThat(haddock.ask("git-key " + master[1])).as("step 6: the same key")
                .isEqualTo("git-key " + masterKey);
            assertThat(haddock.ask("git-reach " + master[1])).as("step 6: the same reach")
                .isEqualTo("git-reach public");
            assertThat(onHaddock.text()).as("step 6: no key in the answer").doesNotContain("PRIVATE KEY");
            assertThat(place(ROBBEDOES).ask("git-held-by " + master[1])).as("step 6: the master recorded Haddock")
                .isEqualTo("git-held-by 1");

            // 7. A carried write's order brings only the Git connections that write names, each once: one the call
            //    did not name, or the same one asked again, is no order, and a write naming none carries none.
            Row haddockLink = Objects.requireNonNull(LinkedServers.byId(UUID.fromString(peerOf(HADDOCK))));
            String install = String.valueOf((Object) haddockLink.get(LinkedServerModel.ID));
            AccessContext operator = TenantConduits.operator();
            String ordered = ConnectionHandOvers.orderFor(haddockLink, new PeerCalls.Call(ConnectionHandOvers.SURFACE,
                Map.of("code", site[1], "git_connection", master[1]), operator, true));
            assertThat(ConnectionHandOvers.of(ordered, install, git)).as("step 7: not named by the call").isNull();
            assertThat(ConnectionHandOvers.of(ordered, install, master[1])).as("step 7: the one it named").isNotNull();
            assertThat(ConnectionHandOvers.of(ordered, install, master[1])).as("step 7: once").isNull();
            assertThat(ConnectionHandOvers.orderFor(haddockLink, new PeerCalls.Call(ConnectionHandOvers.SURFACE,
                Map.of("code", site[1], "repository", MovingApps.REPOSITORY), operator, true)))
                .as("step 7: a write naming no connection carries no order").isNull();

            // 8. A hand-over lands only from the home the master names: a connection sealed by Haddock (which holds a
            //    copy of the master's) is refused in words when the master names Robbedoes as its home.
            Map<String, Object> named = Map.of("home", "Robbedoes", "home_token", ControllerIdentity.token());
            assertThat(MovingApps.english(Objects.requireNonNull(ConnectionHandOvers.notFromHome(master[1],
                Map.of("@code", master[1], "@home", haddockLink.get(LinkedServerModel.REMOTE_TOKEN)), named))))
                .as("step 8: from another server").isEqualTo(MovingApps.english(HohenheimMicrocopy.VIOLATIONS
                    .of("git_connection_bring_not_from_home").withArg("code", master[1])
                    .withArg("server", "Robbedoes")));
            assertThat(ConnectionHandOvers.notFromHome(master[1], Map.of("@code", master[1], "@home",
                ControllerIdentity.token()), named)).as("step 8: from its home").isNull();

            // 9. Kuifje gives its connection a new key and name: the master's copy holds both at its next renewal,
            //    with its home's reach; the key is in no record the master keeps of Kuifje.
            String newKey = after("git-key ", kuifje.ask("git-rekey " + git + " pick-kuifje-renamed"));
            assertThat(newKey).as("step 9: a new key").isNotEqualTo(key);
            settleLinked();
            ConnectionHandOvers.renewHeld();
            assertThat(place(ROBBEDOES).ask("git-key " + git)).as("step 9: the new key")
                .isEqualTo("git-key " + newKey);
            assertThat(place(ROBBEDOES).ask("git-access pick-master-site")).as("step 9: built with the new key")
                .isEqualTo("git-access " + newKey);
            assertThat((String) heldRow(git).get(GitProviderModel.NAME)).as("step 9: the new name")
                .isEqualTo("pick-kuifje-renamed");
            assertThat(place(ROBBEDOES).ask("git-reach " + git)).as("step 9: still its home's reach")
                .isEqualTo("git-reach public");
            assertThat(PeerRecords.byCodes(peer, List.of(git))).as("step 9: kept without its key")
                .singleElement().satisfies(kept -> assertThat(kept.document()).doesNotContain("PRIVATE KEY"));

            // 10. Kuifje deletes it: at its next renewal the master's copy is marked so, its key wiped, its app's
            //     source pick says so in words and its builds refuse in them.
            assertThat(kuifje.ask("git-delete " + git)).isEqualTo("ok");
            ConnectionHandOvers.renewHeld();
            String deletedWords = MovingApps.english(HohenheimMicrocopy.VIOLATIONS.of("git_connection_deleted_at_home")
                .withArg("name", "pick-kuifje-renamed").withArg("code", git).withArg("server", "Kuifje"));
            assertThat(MovingApps.english(Objects.requireNonNull(GitProviders.deletedAtHome(heldRow(git)))))
                .as("step 10: the copy says so").isEqualTo(deletedWords);
            Row app = Models.get(InstanceModel.class).find().noCache()
                .where(InstanceModel.NAME.eq("pick-master-site")).first();
            assertThat(MovingApps.english(Objects.requireNonNull(GitConnectionPicks.SEAM.require()
                .note(Objects.requireNonNull(app))))).as("step 10: on the app").isEqualTo(deletedWords);
            assertThat(place(ROBBEDOES).ask("git-access pick-master-site")).as("step 10: its builds refuse in words")
                .isEqualTo("git-access refused " + deletedWords);
            assertThat(place(ROBBEDOES).ask("git-key " + git)).as("step 10: its key wiped").isEqualTo("git-key none");

            // 11. "Used on": the master's own connection names Haddock, the server it handed it to, both in the list
            //     of servers it may renew it for and in what the servers say they hold (GitConnectionHolds).
            Row masterConnection = Models.get(GitProviderModel.class).find().noCache()
                .where(GitProviderModel.ID.eq(Integer.valueOf(master[0]))).first();
            assertThat(LinkedServers.namesOf(Objects.requireNonNull(masterConnection).get(GitProviderModel.HELD_BY)))
                .as("step 11: handed to Haddock").containsExactly("Haddock");
            assertThat(GitConnectionHolds.usedOn(master[1])).as("step 11: Haddock says it holds a copy")
                .containsExactly("Haddock");

            // 12. The source pick of the master's own apps offers the cluster's connections it does not hold by their
            //     code, Kuifje's under Kuifje's name; picking one brings it here through the same hand-over, and the
            //     pick stores the copy's own row, offered by that row from then on.
            String[] formGit = after("git-connection ", kuifje.ask("git-connection pick-form-git")).split(" ");
            settleLinked();
            EditContext admin = EditContext.of(operator);
            Select<?> pick = (Select<?>) FieldFormEntryRegistry.INSTANCE.deriveEntry(
                GitProviderRefField.builder(GitSourceSchema.PROVIDER_ID).build());
            assertThat(pick.options().resolve(admin)).as("step 12: offered by its code")
                .filteredOn(option -> formGit[1].equals(option.value())).singleElement()
                .satisfies(option -> assertThat(MovingApps.english(Objects.requireNonNull(option.group())))
                    .isEqualTo("Kuifje"));
            Object picked = SubmittedValueCoercion.coerceEntryOrThrow(pick, formGit[1], admin);
            String heldForm = place(ROBBEDOES).ask("git-held " + formGit[1]);
            assertThat(heldForm).as("step 12: brought from Kuifje").endsWith(" Kuifje");
            assertThat(picked).as("step 12: the copy's own row").isEqualTo(Integer.valueOf(heldForm.split(" ")[1]));
            assertThat(pick.options().resolve(admin)).as("step 12: no longer offered by its code")
                .noneMatch(option -> formGit[1].equals(option.value()));
            assertThat(kuifje.ask("git-held-by " + formGit[1])).as("step 12: Kuifje recorded the master")
                .isEqualTo("git-held-by 1");

            // 13. A copy nothing names is removed where it is held, and its home's held_by follows: the copy the pick
            //     brought, which no app or template names, is gone once a hand-over's life passed.
            Now.setOffset(ConnectionHandOvers.LIFE.plusMinutes(1));
            try {
                ConnectionHandOvers.renewHeld();
            } finally {
                Now.setOffset(Duration.ZERO);
            }
            assertThat(place(ROBBEDOES).ask("git-held " + formGit[1])).as("step 13: removed")
                .isEqualTo("git-held none");
            assertThat(kuifje.ask("git-held-by " + formGit[1])).as("step 13: Kuifje's held_by followed")
                .isEqualTo("git-held-by 0");
            assertThat(place(ROBBEDOES).ask("git-held " + git)).as("step 13: a copy an app names stays")
                .endsWith(" Kuifje");

            // 14. (Daystrom, 2026-12-05) The copy removed in step 13 left its code retired here, still naming the
            //     removed row's key, so a pick took the code for one held here and was refused "Nothing here is named
            //     ...". Now ONE call of the master's tool brings it again from Kuifje: a copy here whose home is
            //     Kuifje, the app naming it and building with Kuifje's key, Kuifje counting the master again.
            String formKey = after("git-key ", kuifje.ask("git-key " + formGit[1]));
            McpHttpSession.Answer again = assistant.call("app_static_site_set", Map.of("code", own[1],
                "git_connection", formGit[1], "repository", MovingApps.REPOSITORY));
            assertThat(again.error()).as("step 14: given again in one call: " + again.text()).isFalse();
            String heldAgain = place(ROBBEDOES).ask("git-held " + formGit[1]);
            assertThat(heldAgain).as("step 14: brought again from Kuifje").endsWith(" Kuifje");
            assertThat(place(ROBBEDOES).ask("git-named pick-master-site")).as("step 14: the app names it")
                .isEqualTo("git-named " + heldAgain.split(" ")[1]);
            assertThat(place(ROBBEDOES).ask("git-access pick-master-site")).as("step 14: built with Kuifje's key")
                .isEqualTo("git-access " + formKey);
            assertThat(kuifje.ask("git-held-by " + formGit[1])).as("step 14: Kuifje counts the master again")
                .isEqualTo("git-held-by 1");
            assertThat(again.text()).as("step 14: no key in the answer").doesNotContain("PRIVATE KEY");

            // 15. The app builds from the master's own connection instead, so nothing here uses Kuifje's copy, and the
            //     renewal removes it while Kuifje does not answer: the let-go Kuifje did not hear leaves the master
            //     in its held_by, a name too many. Once Kuifje answers, a later check tells it again and its held_by
            //     follows.
            assertThat(assistant.call("app_static_site_set", Map.of("code", own[1], "git_connection", master[1],
                "repository", MovingApps.REPOSITORY)).error()).as("step 15: the master's own connection").isFalse();
            try {
                relay.retarget(closedPort());
                Now.setOffset(ConnectionHandOvers.LIFE.plusMinutes(1));
                try {
                    ConnectionHandOvers.renewHeld();
                } finally {
                    relay.retarget(kuifje.port());
                }
                assertThat(place(ROBBEDOES).ask("git-held " + formGit[1])).as("step 15: removed")
                    .isEqualTo("git-held none");
                assertThat(kuifje.ask("git-held-by " + formGit[1])).as("step 15: unheard, a name too many")
                    .isEqualTo("git-held-by 1");
                ConnectionHandOvers.renewHeld();
                assertThat(kuifje.ask("git-held-by " + formGit[1])).as("step 15: not due yet, still unheard")
                    .isEqualTo("git-held-by 1");
                Now.setOffset(ConnectionHandOvers.LIFE.plusMinutes(3));
                ConnectionHandOvers.renewHeld();
                assertThat(kuifje.ask("git-held-by " + formGit[1])).as("step 15: told again and heard")
                    .isEqualTo("git-held-by 0");
            } finally {
                Now.setOffset(Duration.ZERO);
            }

            // 16. The form's pick asks the same one question (HeldWhereUsed.bringMissing): the code of the copy
            //     removed again names no row here, so the pick brings it from Kuifje and stores the copy's own row.
            Object pickedAgain = SubmittedValueCoercion.coerceEntryOrThrow(pick, formGit[1], admin);
            String heldThird = place(ROBBEDOES).ask("git-held " + formGit[1]);
            assertThat(heldThird).as("step 16: brought again from Kuifje").endsWith(" Kuifje");
            assertThat(pickedAgain).as("step 16: the copy's own row")
                .isEqualTo(Integer.valueOf(heldThird.split(" ")[1]));
            assertThat(kuifje.ask("git-held-by " + formGit[1])).as("step 16: Kuifje counts the master again")
                .isEqualTo("git-held-by 1");

            // 17. A holder names another server as one its copy was passed on to only inside a move the master
            //     ticketed, of that app from that server to that one: Haddock naming Kuifje for no such move is
            //     refused in words, and the master's connection is still handed to Haddock alone.
            String kuifjeToken = String.valueOf((Object) kuifjeLink().get(LinkedServerModel.REMOTE_TOKEN));
            Map<String, Object> passed = ConnectionHandOvers.holdersAsked(haddockLink, new LinkedHashMap<>(Map.of(
                "op", "pass", "code", master[1], "to", kuifjeToken, "app", own[1])));
            assertThat(MovingApps.english(Objects.requireNonNull(StoredRefusalWords.read(String.valueOf(
                passed.get("refusal")))))).as("step 17: refused in words").isEqualTo(MovingApps.english(
                    HohenheimMicrocopy.VIOLATIONS.of("git_connection_pass_unknown").withArg("code", master[1])
                        .withArg("server", "Haddock")));
            assertThat(place(ROBBEDOES).ask("git-held-by " + master[1])).as("step 17: still Haddock alone")
                .isEqualTo("git-held-by 1");

            // 18. A server the home never handed a connection to is answered alike whatever the code names: one of
            //     the master's own, a copy the master holds, or nothing at all; the words tell nothing of where it is.
            List<String> answers = new ArrayList<>();
            for (String asked : List.of(master[1], formGit[1], "G999999")) {
                Map<String, Object> renewal = ConnectionHandOvers.renew(Map.of("code", asked, "token", kuifjeToken,
                    "version", "none"));
                answers.add(MovingApps.english(Objects.requireNonNull(StoredRefusalWords.read(String.valueOf(
                    renewal.get("refusal"))))).replace(asked, "X"));
            }
            assertThat(answers).as("step 18: one answer").containsOnly(MovingApps.english(HohenheimMicrocopy
                .VIOLATIONS.of("git_connection_renew_not_holder").withArg("code", "X").withArg("server", "Robbedoes")));

            // 19. Kuifje leaves the cluster: the master tells the servers it still manages (as LinkedServers.forget
            //     asks once a managed server's link is removed), and Haddock's copy of Kuifje's connection is
            //     Haddock's own from then on: it keeps its key, and Haddock's operator may change and delete it.
            McpHttpSession.Answer toHaddock = assistant.call("app_static_site_set", Map.of("code", site[1],
                "git_connection", formGit[1], "repository", MovingApps.REPOSITORY));
            assertThat(haddock.ask("git-held " + formGit[1])).as("step 19: a copy whose home is Kuifje: %s",
                toHaddock.text()).endsWith(" Kuifje");
            assertThat(ConnectionHandOvers.homeLeft(kuifjeToken)).as("step 19: Haddock heard it").isEqualTo(1);
            assertThat(haddock.ask("git-held " + formGit[1])).as("step 19: Haddock's own").endsWith(" own");
            assertThat(haddock.ask("git-key " + formGit[1])).as("step 19: the same key")
                .isEqualTo("git-key " + formKey);
            assertThat(haddock.ask("git-rename " + formGit[1] + " adopted-git")).as("step 19: changed by Haddock")
                .isEqualTo("git-rename ok");
            assertThat(haddock.ask("git-delete " + formGit[1])).isEqualTo("ok");
        } finally {
            settleLinked();
        }
    }

    /** What a move does not take along, each a row of the losses table. */
    enum Loss {
        /** The app is grouped in an environment of a project. */
        ENVIRONMENT,
        /** The app was made by another record here. */
        GENERATED_FOR,
        /** The app has a schedule. */
        SCHEDULE,
        /** The app has a running preview. */
        PREVIEW,
        /** A protected path of the app's site is guarded by an access list the server it goes to has no namesake of. */
        ACCESS_LIST,
        /** The app backs up to a target the server it goes to has no target of that name for: judged there. */
        BACKUP_TARGET
    }

    /**
     * Nothing is lost in silence in a move: what a move does not take along refuses it in words that name the thing
     * and what to do, before anything of the app stops, and the app keeps running where it is from the same start.
     */
    @ParameterizedTest
    @EnumSource(Loss.class)
    void aMoveRefusesWhatItWouldLoseBeforeTheAppStops(Loss row) throws Exception {
        String name = "loss-" + row.name().toLowerCase().replace('_', '-');
        MADE.add(name);
        String[] made = after("app ", place(ROBBEDOES).ask("moving-app " + name + " " + MASTER_IP + " " + name + "."
            + ZONE)).split(" ");
        int appId = Integer.parseInt(made[0]);
        String started = place(ROBBEDOES).ask("started " + made[0]);
        List<Runnable> undo = new ArrayList<>();
        Microcopy words;
        try {
            // 1. The master's app holds the row's thing.
            switch (row) {
                case ENVIRONMENT -> {
                    Row project = Models.get(ProjectModel.class).createEmptyRow();
                    project.set(ProjectModel.NAME, name + "-project");
                    Models.get(ProjectModel.class).save(project);
                    Row environment = Models.get(EnvironmentModel.class).createEmptyRow();
                    environment.set(EnvironmentModel.PROJECT_ID, project.get(ProjectModel.ID));
                    environment.set(EnvironmentModel.NAME, name + "-staging");
                    Models.get(EnvironmentModel.class).save(environment);
                    assign(appId, InstanceModel.ENVIRONMENT_ID, environment.get(EnvironmentModel.ID));
                    undo.add(() -> {
                        assign(appId, InstanceModel.ENVIRONMENT_ID, null);
                        HardDeletes.where(Models.get(EnvironmentModel.class),
                            EnvironmentModel.ID.eq(environment.get(EnvironmentModel.ID)));
                        HardDeletes.where(Models.get(ProjectModel.class), ProjectModel.ID.eq(project.get(ProjectModel.ID)));
                    });
                    words = HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_keeps_environment")
                        .withArg("name", name).withArg("environment", name + "-staging");
                }
                case GENERATED_FOR -> {
                    assign(appId, InstanceModel.GENERATED_BY, "stack");
                    assign(appId, InstanceModel.GENERATED_FOR_ID, 1);
                    undo.add(() -> {
                        assign(appId, InstanceModel.GENERATED_FOR_ID, null);
                        assign(appId, InstanceModel.GENERATED_BY, null);
                    });
                    words = HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_generated_for").withArg("name", name)
                        .withArg("owner", "stack");
                }
                case SCHEDULE -> {
                    Row schedule = Models.get(RecordScheduleModel.class).createEmptyRow();
                    schedule.set(RecordScheduleModel.MODEL, InstanceModel.MODEL_ID.toString());
                    schedule.set(RecordScheduleModel.RECORD_ID, String.valueOf(appId));
                    schedule.set(RecordScheduleModel.NAME, "nightly restart");
                    schedule.set(RecordScheduleModel.CRON, "0 4 * * *");
                    schedule.set(RecordScheduleModel.ENABLED, false);
                    Models.get(RecordScheduleModel.class).save(schedule);
                    undo.add(() -> HardDeletes.where(Models.get(RecordScheduleModel.class),
                        RecordScheduleModel.ID.eq(schedule.get(RecordScheduleModel.ID))));
                    words = HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_keeps_schedules").withArg("name", name)
                        .withArg("count", 1L);
                }
                case PREVIEW -> {
                    Row preview = Models.get(PreviewDeploymentModel.class).createEmptyRow();
                    preview.set(PreviewDeploymentModel.APPLICATION_ID, appId);
                    preview.set(PreviewDeploymentModel.GIT_REF, "feature/loss");
                    preview.set(PreviewDeploymentModel.HOSTNAME, name + "-preview.preview.test");
                    preview.set(PreviewDeploymentModel.STATUS, PreviewDeploymentModel.STATUS_RUNNING);
                    Models.get(PreviewDeploymentModel.class).save(preview);
                    undo.add(() -> HardDeletes.where(Models.get(PreviewDeploymentModel.class),
                        PreviewDeploymentModel.ID.eq(preview.get(PreviewDeploymentModel.ID))));
                    words = HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_keeps_previews").withArg("name", name)
                        .withArg("count", 1L);
                }
                case ACCESS_LIST -> {
                    Row site = Objects.requireNonNull(Models.get(SiteModel.class).find().noCache()
                        .where(SiteModel.INSTANCE_ID.eq(appId)).first(), "the app's site");
                    // Another site here names the list too, so it stays here and the path needs Kuifje's namesake.
                    int list = MovingApps.guardedList(name + "-list");
                    assertThat(MovingApps.holdList(name + "-list")).isEqualTo("ok");
                    Row path = Models.get(ProtectedPathModel.class).createEmptyRow();
                    path.set(ProtectedPathModel.SITE_ID, site.get(SiteModel.ID));
                    path.set(ProtectedPathModel.PATH, "/private");
                    path.set(ProtectedPathModel.ACCESS_LIST_ID, list);
                    Models.get(ProtectedPathModel.class).save(path);
                    undo.add(() -> {
                        HardDeletes.where(Models.get(ProtectedPathModel.class),
                            ProtectedPathModel.ID.eq(path.get(ProtectedPathModel.ID)));
                        HardDeletes.where(Models.get(SiteModel.class), SiteModel.NAME.eq(name + "-list-gate"));
                        HardDeletes.where(Models.get(AccessRuleModel.class), AccessRuleModel.ACCESS_LIST_ID.eq(list));
                        HardDeletes.where(Models.get(AccessListModel.class), AccessListModel.ID.eq(list));
                    });
                    words = HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_target_lacks_access_list")
                        .withArg("server", "Kuifje").withArg("list", name + "-list").withArg("path", "/private")
                        .withArg("site", name + "-site");
                }
                case BACKUP_TARGET -> {
                    Row target = Models.get(BackupTargetModel.class).createEmptyRow();
                    target.set(BackupTargetModel.NAME, name + "-offsite");
                    target.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
                    target.set(BackupTargetModel.SETTINGS, Map.of(LocalFolderStorageKind.FOLDER.getName(),
                        Files.createDirectories(directory.resolve(name)).toString()));
                    Models.get(BackupTargetModel.class).save(target);
                    assign(appId, InstanceModel.BACKUP_TARGET_ID, target.get(BackupTargetModel.ID));
                    undo.add(() -> {
                        assign(appId, InstanceModel.BACKUP_TARGET_ID, null);
                        HardDeletes.where(Models.get(BackupTargetModel.class),
                            BackupTargetModel.ID.eq(target.get(BackupTargetModel.ID)));
                    });
                    words = HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_backup_target_missing")
                        .withArg("name", name).withArg("target", name + "-offsite").withArg("server", "Kuifje");
                }
                default -> throw new IllegalStateException("no loss " + row);
            }

            // 2. Moving it to Kuifje is refused in those words, before anything of it stops: it runs on the master
            //    from the same start, and Kuifje holds nothing of it.
            assertThat(refusedIn(() -> OperationPipeline.invoke(OperationRequest.of(InstanceOperations.MOVE_TO_SERVER,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjectKeys(List.of(made[0]))
                .form(Map.of(InstanceOperations.TARGET_SERVER.getName(), "Kuifje")).invocation(Uuids.v7())).run()))
                .as("step 2: refused in words").isEqualTo(MovingApps.english(words));
            assertThat(place(ROBBEDOES).ask("started " + made[0])).as("step 2: still running from the same start")
                .isEqualTo(started);
            assertThat(kuifje.ask("left-of " + name + " " + name + "." + ZONE + " " + made[1]))
                .as("step 2: nothing on Kuifje").isEqualTo("nothing");
        } finally {
            undo.forEach(Runnable::run);
        }
    }

    /** Sets one column of the app {@code appId} as the system, past every write hook: a row's state for a journey. */
    private static void assign(int appId, Field<?, ?> field, Object value) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId)).assign(field, value).updateAll();
    }

    /** @return the connection or copy the master stores under the code */
    private static Row heldRow(String code) {
        return Objects.requireNonNull(Models.get(GitProviderModel.class).find().noCache().where(GitProviderModel.ID.eq(
            Integer.valueOf(Objects.requireNonNull(RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code))))).first());
    }

    /** @return the text of the run the master's tool started to move the app {@code code} to {@code to} */
    private static String moved(McpHttpSession assistant, String code, Server to, String step) throws Exception {
        McpHttpSession.Answer moved = assistant.call("app_move", Map.of("code", code, "to", "hohenheim",
            InstanceOperations.TARGET_SERVER.getName(), to.name()));
        assertThat(moved.error()).as(step + ": " + moved.text()).isFalse();
        Matcher runCode = RUN_CODE.matcher(moved.text());
        assertThat(runCode.find()).as(step + ": a run").isTrue();
        return McpCalls.followed(assistant, runCode.group(), step).text();
    }

    /**
     * The forward of one leg of the there-and-back journey: the server the app left passes its address on to the
     * server it went to until its end, a move back ends it, and an unaddressed target gets none.
     */
    private static void forwardSteps(int leg, String step, String name, String hostname, String run, int kuifjeHttp,
                                     int kuifjeHttps, int haddockHttp, int haddockHttps) throws Exception {
        String challenge = "/.well-known/acme-challenge/";
        switch (leg) {
            case 1 -> {
                // a. Kuifje passes a visitor of the address on to Haddock, Haddock's own HTTP-01 answer included.
                assertThat(haddock.ask("offer-challenge leg1 " + hostname)).isEqualTo("ok");
                assertThat(https(kuifjeHttps, hostname, challenge + "leg1"))
                    .as(step + ": Kuifje answers with Haddock's answer").contains("answer-leg1");
                // a1. Kuifje's daily sweep of unused certificates runs while it forwards: the certificate it keeps
                //     for the moved address names only the address of a trashed leftover, yet it stays, Kuifje's TLS
                //     still answers the address with it, and a2c below still dials the address https because of it.
                assertThat(kuifje.ask("clean-certificates")).isEqualTo("ok");
                assertThat(kuifje.ask("cert-names " + name + "-cert")).as(step + ": kept through the sweep")
                    .isEqualTo("cert-names " + hostname);
                assertThat(presentedNames(kuifjeHttps, hostname)).as(step + ": Kuifje's TLS answers it with it")
                    .contains(hostname);
                // a1b. The renewal look selects no row naming a name Kuifje passes on: the shared certificate, due
                //      by its expiry 45 days from now, is not ordered while the forward runs (c: it is after).
                assertThat(kuifje.ask("cert-due " + name + "-shared-cert 45"))
                    .as(step + ": the shared certificate is not renewed while forwarded").isEqualTo("cert-due false");
                // a2. Asked over plain http, as a certificate authority asks it, Kuifje passes it on over plain http
                //     to Haddock's port 80 (Haddock's plain port here), never sending it to https first.
                assertThat(kuifje.ask("route-address " + HADDOCK_IP + " " + haddockHttp)).isEqualTo("ok");
                try {
                    String plain = ProxyTestSupport.rawRequest(kuifjeHttp, hostname, challenge + "leg1");
                    assertThat(statusOf(plain)).as(step + ": answered over plain http, not redirected:\n%s", plain)
                        .startsWith("HTTP/1.1 200");
                    assertThat(plain).as(step + ": with Haddock's answer").contains("answer-leg1");
                    // a2b. A name of it no certificate covers on Kuifje goes on over plain http too: Haddock's own
                    //      redirect answers it, which Haddock's plain port gives only to a plain dial (an https dial
                    //      there fails). A name a working certificate covers is sent to https first by Kuifje's
                    //      force-HTTPS gate (its address's force_ssl, latched on by that certificate), before the
                    //      forward: never on over plain http.
                    String uncovered = ProxyTestSupport.rawRequest(kuifjeHttp, "plain-" + hostname, "/plain");
                    assertThat(statusOf(uncovered)).as(step + ": a name no certificate covers:\n%s", uncovered)
                        .startsWith("HTTP/1.1 30");
                    assertThat(uncovered).as(step + ": Haddock's redirect").contains("/plain-landed");
                    // a2b1. Its prefix entry passed on answers as Haddock answers it itself: the path sent on whole,
                    //       with that entry's response header alone, never the plain entry's too.
                    String direct = ProxyTestSupport.rawRequest(haddockHttp, "plain-" + hostname, "/p/plain");
                    assertThat(direct).as(step + ": Haddock answers the prefix entry itself:\n%s", direct)
                        .containsIgnoringCase("X-Path-Entry: prefix").doesNotContainIgnoringCase("X-Served-As");
                    String passedOn = ProxyTestSupport.rawRequest(kuifjeHttp, "plain-" + hostname, "/p/plain");
                    assertThat(statusOf(passedOn)).as(step + ": passed on:\n%s", passedOn).isEqualTo(statusOf(direct));
                    assertThat(passedOn).as(step + ": the prefix entry's header alone:\n%s", passedOn)
                        .containsIgnoringCase("X-Path-Entry: prefix").doesNotContainIgnoringCase("X-Served-As");
                    String covered = ProxyTestSupport.rawRequest(kuifjeHttp, hostname, "/plain");
                    assertThat(covered).as(step + ": a name a certificate covers, the gate's answer")
                        .startsWith("HTTP/1.1 301").contains("Location: https://" + hostname)
                        .doesNotContain("/plain-landed");
                    // a2c. The gate out of the way, the forward itself decides, at Haddock's https port: a name a
                    //      certificate covers is dialled https there and answered with Haddock's redirect.
                    assertThat(kuifje.ask("route-address " + HADDOCK_IP + " " + haddockHttps)).isEqualTo("ok");
                    try {
                        assertThat(kuifje.ask("https-gate " + hostname + " off")).isEqualTo("https-gate off 1");
                        String dialledHttps = ProxyTestSupport.rawRequest(kuifjeHttp, hostname, "/plain");
                        assertThat(statusOf(dialledHttps)).as(step + ": a covered name, the gate off:\n%s",
                            dialledHttps).startsWith("HTTP/1.1 30");
                        assertThat(dialledHttps).as(step + ": Haddock's redirect, over https")
                            .contains("/plain-landed");
                        // a2d. Fail closed, and every certificate row naming a moved name stays as it was while the
                        //      forward runs: the row of the address's certificate, and the row naming the moved
                        //      shared- name and an address Kuifje keeps, each with its material not loaded, still name
                        //      their moved names, and the forward still dials each https. A row without its material
                        //      holds no chain the dial could trust, so this step alone has Kuifje's dials trust both
                        //      certificates as their authorities (read before their material goes).
                        String shared = "shared-" + hostname;
                        assertThat(kuifje.ask("cert-names " + name + "-shared-cert"))
                            .as(step + ": the shared certificate names both while Kuifje forwards")
                            .isEqualTo("cert-names " + shared + ",stays-" + hostname);
                        try {
                            assertThat(kuifje.ask("https-gate " + shared + " off")).isEqualTo("https-gate off 1");
                            assertThat(kuifje.ask("trust " + name + "-cert," + name + "-shared-cert")).isEqualTo("ok");
                            assertThat(kuifje.ask("cert-material " + name + "-cert off"))
                                .isEqualTo("cert-material unloaded");
                            assertThat(kuifje.ask("cert-material " + name + "-shared-cert off"))
                                .isEqualTo("cert-material unloaded");
                            try {
                                for (String moved : List.of(hostname, shared)) {
                                    String unloaded = ProxyTestSupport.rawRequest(kuifjeHttp, moved, "/plain");
                                    assertThat(statusOf(unloaded)).as(step + ": %s, its certificate not loaded:\n%s",
                                        moved, unloaded).startsWith("HTTP/1.1 30");
                                    assertThat(unloaded).as(step + ": %s, Haddock's redirect, over https", moved)
                                        .contains("/plain-landed");
                                }
                            } finally {
                                assertThat(kuifje.ask("cert-material " + name + "-shared-cert on"))
                                    .isEqualTo("cert-material loaded");
                                assertThat(kuifje.ask("cert-material " + name + "-cert on"))
                                    .isEqualTo("cert-material loaded");
                                assertThat(kuifje.ask("trust none")).isEqualTo("ok");
                            }
                            // a2e. Trusted for the names a row here declares, never for another: shared- is dialled
                            //      with the trust Kuifje's own rows give it (no override). Then Kuifje's shared row
                            //      declares stays- alone, its chain unchanged and still served, so shared- is still
                            //      dialled https: Haddock answers it with the very chain Kuifje holds for stays-,
                            //      which is not trusted for shared-.
                            String own = ProxyTestSupport.rawRequest(kuifjeHttp, shared, "/plain");
                            assertThat(statusOf(own)).as(step + ": %s, the chain of its own row:\n%s", shared, own)
                                .startsWith("HTTP/1.1 30");
                            try {
                                assertThat(kuifje.ask("cert-declares " + name + "-shared-cert stays-" + hostname))
                                    .isEqualTo("cert-declares stays-" + hostname);
                                String other = ProxyTestSupport.rawRequest(kuifjeHttp, shared, "/plain");
                                assertThat(statusOf(other)).as(step + ": %s, a chain held for another name:\n%s",
                                    shared, other).startsWith("HTTP/1.1 503");
                            } finally {
                                assertThat(kuifje.ask("cert-declares " + name + "-shared-cert back"))
                                    .isEqualTo("cert-declares " + shared + ",stays-" + hostname);
                            }
                            // a2f. An operator's ordinary site proxied to https:// the moved name, which Haddock
                            //      answers with the chain Kuifje holds for that name while it forwards it: an
                            //      ordinary dial trusts the public authorities alone, as it did before forwards
                            //      trusted a held chain, and is refused.
                            String ordinary = "ordinary-" + hostname;
                            assertThat(kuifje.ask("ordinary-site " + name + "-ordinary " + ordinary + " " + hostname
                                + " " + haddockHttps)).isEqualTo("ok");
                            try {
                                String dialled = ProxyTestSupport.rawRequest(kuifjeHttp, ordinary, "/plain");
                                assertThat(statusOf(dialled)).as(step + ": an ordinary site's dial:\n%s", dialled)
                                    .startsWith("HTTP/1.1 5");
                            } finally {
                                assertThat(kuifje.ask("ordinary-site " + name + "-ordinary off")).isEqualTo("ok");
                            }
                        } finally {
                            assertThat(kuifje.ask("https-gate " + shared + " on")).isEqualTo("https-gate on 1");
                        }
                    } finally {
                        assertThat(kuifje.ask("https-gate " + hostname + " on")).isEqualTo("https-gate on 1");
                    }
                } finally {
                    assertThat(kuifje.ask("route-address " + HADDOCK_IP + " " + haddockHttps)).isEqualTo("ok");
                }
                // a3. A Haddock that does not take the connection is the site's "temporarily unavailable" answer with
                //     its Retry-After within the dial's five seconds, never a hang.
                try (Silent silent = Silent.open()) {
                    assertThat(kuifje.ask("route-address " + HADDOCK_IP + " " + silent.port())).isEqualTo("ok");
                    Now.Stopwatch watch = Now.stopwatch();
                    String unanswered = https(kuifjeHttps, hostname, "/");
                    long waited = Duration.ofNanos(watch.elapsedNanos()).toMillis();
                    assertThat(statusOf(unanswered)).as(step + ": unavailable:\n%s", unanswered)
                        .startsWith("HTTP/1.1 503");
                    assertThat(unanswered).as(step + ": try again later").containsIgnoringCase("Retry-After: 30");
                    assertThat(waited).as(step + ": within the dial's five seconds and the page, in ms")
                        .isBetween(4_000L, 8_000L);
                } finally {
                    assertThat(kuifje.ask("route-address " + HADDOCK_IP + " " + haddockHttps)).isEqualTo("ok");
                }
                // b. Its leftover says so, for the record's TTL; the run said it too.
                String[] forwards = kuifje.ask("forwards " + name).split(" ");
                assertThat(forwards[1]).as(step + ": to Haddock").isEqualTo("Haddock");
                assertThat(Long.parseLong(forwards[2])).as(step + ": for the record's TTL").isBetween(200L, 300L);
                assertThat(run).as(step + ": said").containsPattern("Kuifje passes visitors of the moved addresses"
                    + " on to Haddock until .+, as long as an old DNS answer can still send them here");
                // c. Its end ends it by itself: past it, Kuifje's timer clears the forward, drops the certificate it
                //    kept only for the moved address, takes the moved name off the certificate naming an address it
                //    keeps too, and answers the address as a name it does not know.
                String unknown = statusOf(ProxyTestSupport.rawRequest(kuifjeHttp, "unknown-" + hostname, "/"));
                assertThat(kuifje.ask("offset 6")).isEqualTo("ok");
                try {
                    assertThat(kuifje.ask("forward-ended " + name)).as(step + ": ended by itself")
                        .isEqualTo("forward-ended true");
                    assertThat(kuifje.ask("cert-names " + name + "-cert")).as(step + ": its certificate went")
                        .isEqualTo("cert-names none");
                    assertThat(kuifje.ask("cert-names " + name + "-shared-cert"))
                        .as(step + ": the shared certificate names only the address Kuifje keeps")
                        .isEqualTo("cert-names stays-" + hostname);
                    assertThat(kuifje.ask("cert-due " + name + "-shared-cert 45"))
                        .as(step + ": the renewal look selects it again").isEqualTo("cert-due true");
                    assertThat(statusOf(ProxyTestSupport.rawRequest(kuifjeHttp, hostname, challenge + "leg1")))
                        .as(step + ": past its end").isEqualTo(unknown);
                } finally {
                    assertThat(kuifje.ask("offset 0")).isEqualTo("ok");
                }
            }
            case 2 -> {
                // a. Back on Kuifje, Kuifje answers the address itself, never with Haddock's answer.
                assertThat(kuifje.ask("forwards " + name)).as(step + ": Kuifje forwards nothing").isEqualTo(
                    "forwards none");
                // Haddock still holds an answer for that token and name: a forward would have brought it here.
                assertThat(https(kuifjeHttps, hostname, challenge + "leg1")).as(step + ": Kuifje answers it itself")
                    .startsWith("HTTP/1.1 ").doesNotContain("answer-leg1");
                // b. Haddock passes it on to Kuifje now.
                assertThat(kuifje.ask("offer-challenge leg2 " + hostname)).isEqualTo("ok");
                assertThat(https(haddockHttps, hostname, challenge + "leg2"))
                    .as(step + ": Haddock answers with Kuifje's answer").contains("answer-leg2");
                assertThat(haddock.ask("forwards " + name)).as(step + ": Haddock's leftover says so")
                    .startsWith("forwards Kuifje ");
            }
            case 3 -> {
                // a. Haddock has no public address: nothing forwards, said in the run.
                assertThat(run).as(step + ": no forward").contains(MovingApps.english(HohenheimMicrocopy
                    .INSTANCE_MIGRATE.of("move_server_not_forwarded").withArg("here", "Kuifje")
                    .withArg("server", "Haddock")));
                assertThat(kuifje.ask("forwards " + name)).as(step + ": on Kuifje").isEqualTo("forwards none");
                // b. The move back to Haddock ended the forward Haddock still held to Kuifje before the app landed:
                //    Haddock answers the address itself, never with Kuifje's answer.
                assertThat(haddock.ask("forwards " + name)).as(step + ": on Haddock").isEqualTo("forwards none");
                // Kuifje still holds an answer for that token and name: a forward would have brought it here.
                assertThat(https(haddockHttps, hostname, challenge + "leg2")).as(step + ": Haddock answers it itself")
                    .startsWith("HTTP/1.1 ").doesNotContain("answer-leg2");
            }
            default -> throw new IllegalStateException("no leg " + leg);
        }
    }

    /** @return the status line of a raw HTTP answer, whose lines RawHttp may end with a bare newline */
    private static String statusOf(String response) {
        return response.split("\r?\n", 2)[0];
    }

    /**
     * @return the raw answer to a GET of {@code path} over https at the loopback {@code port}, naming {@code host} as
     *         SNI and Host, any certificate accepted: a visitor whose DNS points there
     */
    private static String https(int port, String host, String path) throws Exception {
        try (SSLSocket socket = tlsTo(port, host)) {
            socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: " + host
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** @return the DNS names of the certificate the loopback {@code port} answers the TLS name {@code host} with */
    private static List<String> presentedNames(int port, String host) throws Exception {
        try (SSLSocket socket = tlsTo(port, host)) {
            socket.startHandshake();
            X509Certificate leaf = (X509Certificate) socket.getSession().getPeerCertificates()[0];
            Collection<List<?>> alternatives = leaf.getSubjectAlternativeNames();
            return alternatives == null ? List.of() : alternatives.stream()
                .filter(alternative -> Integer.valueOf(2).equals(alternative.get(0)))
                .map(alternative -> String.valueOf(alternative.get(1))).toList();
        }
    }

    /** @return a socket connected to the loopback {@code port}, naming {@code host} as SNI, any certificate accepted */
    private static SSLSocket tlsTo(int port, String host) throws Exception {
        SSLSocket socket = (SSLSocket) trustingAll().getSocketFactory().createSocket();
        try {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            socket.setSoTimeout(10_000);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setServerNames(List.of(new SNIHostName(host)));
            socket.setSSLParameters(parameters);
            return socket;
        } catch (Exception | Error failed) {
            socket.close();
            throw failed;
        }
    }

    /** @return a TLS context that accepts any certificate, for a test's own client */
    private static SSLContext trustingAll() throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, null);
        return context;
    }

    /** A loopback port whose accept queue is full, so a dial to it is never taken: a server that does not answer. */
    private static final class Silent implements AutoCloseable {

        private final ServerSocket server;
        private final List<Socket> queued = new ArrayList<>();

        private Silent(ServerSocket server) {
            this.server = server;
        }

        /** @return a silent port, its queue filled until a connect to it is no longer taken within a second */
        static Silent open() throws IOException {
            Silent silent = new Silent(new ServerSocket(0, 1, InetAddress.getLoopbackAddress()));
            for (int tried = 0; tried < 16; tried++) {
                Socket socket = new Socket();
                try {
                    socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), silent.port()), 1000);
                    silent.queued.add(socket);
                } catch (SocketTimeoutException full) {
                    socket.close();
                    return silent;
                }
            }
            silent.close();
            throw new IllegalStateException("the accept queue of a loopback port never filled");
        }

        int port() {
            return this.server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            for (Socket socket : this.queued) {
                socket.close();
            }
            this.server.close();
        }
    }

    /**
     * TLS handshakes naming one address, one after another against one port, until closed: what a visitor's browser
     * meets while a move lands there.
     */
    private static final class Handshakes implements AutoCloseable {

        private final List<String> outcomes = new CopyOnWriteArrayList<>();
        private final Thread loop;
        private volatile boolean running = true;

        Handshakes(int port, String name) throws Exception {
            SSLContext context = trustingAll();
            this.loop = Thread.ofVirtual().name("handshakes").start(() -> {
                while (this.running) {
                    this.outcomes.add(handshake(context, port, name));
                }
            });
        }

        private static String handshake(SSLContext context, int port, String name) {
            try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
                socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 2000);
                SSLParameters parameters = socket.getSSLParameters();
                parameters.setServerNames(List.of(new SNIHostName(name)));
                socket.setSSLParameters(parameters);
                socket.setSoTimeout(5000);
                socket.startHandshake();
                return "answered";
            } catch (ConnectException refused) {
                return "refused";
            } catch (Exception failed) {
                return "tls failure " + failed.getMessage();
            }
        }

        /** @return every outcome after the first answered handshake that was no answered handshake */
        List<String> failuresOnceAnswered() {
            List<String> all = List.copyOf(this.outcomes);
            int first = all.indexOf("answered");
            return first < 0 ? List.of("never answered") : all.subList(first, all.size()).stream()
                .filter(outcome -> !"answered".equals(outcome)).distinct().toList();
        }

        @Override
        public void close() throws InterruptedException {
            this.running = false;
            this.loop.join(Duration.ofSeconds(10));
        }
    }

    /**
     * The second leg's cut: Kuifje's leftover holds its own and its site's codes again, a living site's address there
     * holds the app's address code, and the move back fails after its sites landed: in the words of that holder, the
     * app running on Haddock again, the leftover holding its codes as before. The address code is freed after.
     *
     * @param carried the app's codes where it runs, "moved-codes APP SITE ADDRESS CERTIFICATE"
     */
    private static void cutLandingAfterItsSites(McpHttpSession assistant, String name, String hostname, String code,
                                                String carried) throws Exception {
        String[] codes = after("moved-codes ", carried).split(" ");
        String[] left = after("moved-keys ", kuifje.ask("moved-keys " + name)).split(" ");
        String holderSite = after("site ", kuifje.ask("site " + name + "-holder"));
        String holderName = "holder-" + hostname;
        String holderAddress = after("address ", kuifje.ask("address " + holderSite + " " + holderName));
        try {
            // a. The leftover holds its codes again; the living address the app's address code.
            assertThat(kuifje.ask("hold-code " + InstanceModel.MODEL_ID + " " + left[0] + " " + codes[0]))
                .isEqualTo("ok");
            assertThat(kuifje.ask("hold-code " + SiteModel.MODEL_ID + " " + left[1] + " " + codes[1]))
                .isEqualTo("ok");
            assertThat(kuifje.ask("hold-code " + SiteDomainModel.MODEL_ID + " " + holderAddress + " " + codes[2]))
                .isEqualTo("ok");

            // b. The move back is refused in the holder's words, after its sites landed there.
            McpHttpSession.Answer moved = assistant.call("app_move", Map.of("code", code, "to", "hohenheim",
                InstanceOperations.TARGET_SERVER.getName(), KUIFJE.name()));
            assertThat(moved.error()).as("cut: " + moved.text()).isFalse();
            Matcher runCode = RUN_CODE.matcher(moved.text());
            assertThat(runCode.find()).as("cut: a run").isTrue();
            String run = McpCalls.followed(assistant, runCode.group(), "cut").text();
            assertThat(run).as("cut: the run, what the two servers said:\n%s", moveLines())
                .contains("status: " + OperationRunStatus.REFUSED.storageKey())
                .contains(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_code_held")
                    .withArg("code", codes[2]).withArg("holder", HohenheimMicrocopy.INSTANCE_MIGRATE
                        .of("move_server_holder_address").withArg("name", holderName))
                    .withArg("server", KUIFJE.name())));

            // c. The app runs on Haddock again; Kuifje's leftover holds its own and its site's codes as before.
            assertThat(haddock.ask("holds " + name)).as("cut: it runs on Haddock again")
                .startsWith("holds ").isNotEqualTo("holds none");
            assertThat(kuifje.ask("holds " + name)).as("cut: no live record on Kuifje").isEqualTo("holds none");
            assertThat(kuifje.ask("moved-codes " + name)).as("cut: the leftover's codes")
                .startsWith("moved-codes " + codes[0] + " " + codes[1] + " ");
            // d. The failed landing left no site holding the address on Kuifje: only the leftover's, in its trash,
            //    which the next try's check counts as the app's own, so that try lands.
            assertThat(kuifje.ask("address-holders " + hostname)).as("cut: who holds the address on Kuifje")
                .isEqualTo("address-holders " + name + "-site:trashed");
        } finally {
            // e. The address code is free again; the holder goes.
            assertThat(kuifje.ask("hold-code " + SiteDomainModel.MODEL_ID + " none " + codes[2])).isEqualTo("ok");
            kuifje.ask("unsite " + holderSite);
        }
        settleLinked();
    }

    private static String outcomeWords(OperationRunStatus status, String reason) {
        return status == OperationRunStatus.ABANDONED
            ? reason + " " + MovingApps.english(ZenitRefusalReason.OUTCOME_UNKNOWN.message()) : reason;
    }

    /** How a move fails before the app runs on the other server, each a row of the failures table. */
    enum Failure {
        /** The app's database is used by another app here too: refused before anything stops, naming that app. */
        DATABASE_USED_ELSEWHERE(ROBBEDOES, true),
        /** The app's database is not active: refused before anything stops, naming its status. */
        DATABASE_NOT_ACTIVE(ROBBEDOES, true),
        /** The other server refuses the check: it holds an app of the name already. */
        TARGET_REFUSES(ROBBEDOES, false),
        /** The transfer breaks after its first part arrived. */
        TRANSFER_BREAKS(ROBBEDOES, false),
        /** The transfer to the other linked server breaks after its first part arrived there. */
        TRANSFER_TO_LINKED_BREAKS(HADDOCK, false),
        /** The transfer breaks and Kuifje never hears whether the other server discarded it. */
        ABORT_UNANSWERED(ROBBEDOES, false),
        /** What arrived differs from what was sent. */
        CHECKSUM_MISMATCHES(ROBBEDOES, false),
        /** The app does not start on the other server. */
        START_FAILS(ROBBEDOES, false),
        /** Neither the destination start nor the attempt to restart on Kuifje succeeds. */
        TAKE_BACK_FAILS(ROBBEDOES, false),
        /** The app's code names another app living on the other server. */
        CODE_HELD(ROBBEDOES, false),
        /** The app's code names another app in the other server's trash, no leftover of this one. */
        CODE_HELD_TRASHED(ROBBEDOES, false),
        /** The app's address is one of a site in the other server's trash, no leftover of this one. */
        ADDRESS_HELD_TRASHED(ROBBEDOES, true),
        /** The other server cannot build the runtime image the app runs inside: refused before anything stops. */
        RUNTIME_IMAGE_BUILD_FAILS(ROBBEDOES, true),
        /** The other server's daemon refuses to pull the app's image: refused before anything stops. */
        IMAGE_PULL_FAILS(ROBBEDOES, true),
        /**
         * Something that is not the app holds the handle its landing makes on the other server: the landing is
         * refused naming it, and its take-back removes only what it noted it made, never that holder.
         */
        HANDLE_HELD(ROBBEDOES, false),
        /**
         * The transfer is ended there (its source's settle) just as its landing is ordered: the landing is refused in
         * words, never run untracked.
         */
        LAND_AFTER_ENDED(ROBBEDOES, false);

        /** The server the move goes to. */
        final Server to;

        /** Whether it is refused before the app stops. */
        final boolean beforeStop;

        Failure(Server to, boolean beforeStop) {
            this.to = to;
            this.beforeStop = beforeStop;
        }
    }

    /**
     * A failed move keeps Kuifje's files and address and reports whether the source recovered.
     */
    @ParameterizedTest
    @EnumSource(Failure.class)
    void aMoveThatFailsBeforeTheStartLeavesTheSourceAsItWas(Failure failure) throws Exception {
        String name = "move-" + failure.name().toLowerCase().replace('_', '-');
        String hostname = name + "." + ZONE;
        String[] made = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + hostname)).split(" ");
        String appKey = made[0];
        String code = made[1];
        String certificate = made[2];
        settle(kuifje);
        Place target = place(failure.to);
        Row planted = null;
        String trashedSite = null;
        String expected;
        // The row HANDLE_HELD's holder of the handle the landing makes on the master, and that handle.
        FakeNativeDaemons.FakeWorkload holder = new FakeNativeDaemons.FakeWorkload();
        String[] heldHandle = {null};
        Integer masterHost = Models.get(HostModel.class).find().noCache()
            .where(HostModel.NAME.eq(MASTER_FAKE_HOST)).first().get(HostModel.ID);
        try {
            // 1. The failure is set up: the master's words for it are what the run ends with.
            switch (failure) {
                case DATABASE_USED_ELSEWHERE -> {
                    String other = after("app ", kuifje.ask("moving-app " + name + "-other " + KUIFJE_IP + " other-"
                        + hostname)).split(" ")[0];
                    assertThat(kuifje.ask("attach-database " + appKey + " " + name + "-db")).isEqualTo("ok");
                    assertThat(kuifje.ask("attach-database " + other + " " + name + "-db")).isEqualTo("ok");
                    expected = MovingApps.english(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_attached")
                        .withArg("name", name).withArg("database", name + "-db")
                        .withArg("others", name + "-other"));
                }
                case DATABASE_NOT_ACTIVE -> {
                    assertThat(kuifje.ask("attach-database " + appKey + " " + name + "-db "
                        + DatabaseModel.STATUS_PROVISIONING)).isEqualTo("ok");
                    expected = MovingApps.english(HohenheimMicrocopy.VIOLATIONS.of("migrate_database_not_active")
                        .withArg("database", name + "-db").withArg("status", DatabaseModel.STATUS_PROVISIONING));
                }
                case TARGET_REFUSES -> {
                    planted = Models.get(InstanceModel.class).createEmptyRow();
                    planted.set(InstanceModel.NAME, name);
                    planted.set(InstanceModel.KIND, FakeNativeDaemons.nativeKind().toString());
                    planted.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/image")));
                    planted.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
                    Models.get(InstanceModel.class).save(planted);
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_name_taken")
                        .withArg("name", name));
                }
                case TRANSFER_BREAKS, TRANSFER_TO_LINKED_BREAKS, ABORT_UNANSWERED -> {
                    if (failure == Failure.ABORT_UNANSWERED) {
                        assertThat(kuifje.ask("lose-land abort")).isEqualTo("ok");
                    }
                    assertThat(kuifje.ask("noise " + appKey + " noise.bin " + (AppMoveReceiver.PART_BYTES + 1024)))
                        .isEqualTo("ok");
                    assertThat(target.ask("break-parts on")).isEqualTo("ok");
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_transfer_broke")
                        .withArg("sent", (long) AppMoveReceiver.PART_BYTES));
                }
                case CHECKSUM_MISMATCHES -> {
                    AppMoveReceiver.checkpointReceived = file -> {
                        try {
                            byte[] bytes = Files.readAllBytes(file);
                            bytes[bytes.length / 2] ^= 0x01;
                            Files.write(file, bytes);
                        } catch (Exception unwritable) {
                            throw new IllegalStateException(unwritable);
                        }
                    };
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_checksum"));
                }
                case START_FAILS, TAKE_BACK_FAILS -> {
                    FakeNativeDaemons.DURING_START.set(() -> {
                        throw new IllegalStateException("the daemon refused the start");
                    });
                    if (failure == Failure.TAKE_BACK_FAILS) {
                        assertThat(kuifje.ask("fail-start on")).isEqualTo("ok");
                    }
                    // A start failing there and the restart failing here: it is known to be here, stopped, and said.
                    Microcopy failed = HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_failed")
                        .withArg("reason", "the daemon refused the start");
                    expected = MovingApps.english(failure == Failure.START_FAILS ? failed
                        : Microcopy.sentences(List.of(failed, HohenheimMicrocopy.INSTANCE_MIGRATE
                            .of("move_server_stopped_here").withArg("name", name))));
                }
                case CODE_HELD, CODE_HELD_TRASHED -> {
                    planted = Models.get(InstanceModel.class).createEmptyRow();
                    planted.set(InstanceModel.NAME, name + "-holder");
                    planted.set(InstanceModel.KIND, FakeNativeDaemons.nativeKind().toString());
                    planted.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/image")));
                    planted.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
                    Models.get(InstanceModel.class).save(planted);
                    InstanceModel.CODE.adopt(Models.get(InstanceModel.class),
                        String.valueOf((Object) planted.get(InstanceModel.ID)), code);
                    boolean trashed = failure == Failure.CODE_HELD_TRASHED;
                    if (trashed) {
                        Models.get(InstanceModel.class).delete(planted);
                    }
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of(trashed
                            ? "move_server_code_held_trashed" : "move_server_code_held").withArg("code", code)
                        .withArg("holder", HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_holder_app")
                            .withArg("name", name + "-holder"))
                        .withArg("server", ROBBEDOES.name()));
                }
                case ADDRESS_HELD_TRASHED -> {
                    Place master = place(ROBBEDOES);
                    trashedSite = after("site ", master.ask("site " + name + "-holder"));
                    assertThat(master.ask("address " + trashedSite + " " + hostname)).startsWith("address ");
                    assertThat(master.ask("unsite " + trashedSite)).startsWith("unsite ");
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_address_in_trash")
                        .withArg("address", hostname).withArg("site", name + "-holder")
                        .withArg("server", ROBBEDOES.name()));
                }
                case RUNTIME_IMAGE_BUILD_FAILS -> {
                    assertThat(kuifje.ask("on-image " + appKey + " node-24-chrome")).isEqualTo("ok");
                    Microcopy killed = HohenheimMicrocopy.VIOLATIONS.of("runtime_image_build_failed")
                        .withArg("name", "node-24-chrome").withArg("reason", "The build exited 137");
                    FakeNativeDaemons.DURING_IMAGE_BUILD.set(() -> {
                        throw Violations.ofForm(killed);
                    });
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_prepare_failed")
                        .withArg("server", ROBBEDOES.name()).withArg("reason", killed));
                }
                case IMAGE_PULL_FAILS -> {
                    FakeNativeDaemons.IMAGES_UNPULLABLE.add(MASTER_FAKE_HOST + " fake/image");
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_prepare_failed")
                        .withArg("server", ROBBEDOES.name()).withArg("reason", HohenheimMicrocopy.VIOLATIONS
                            .of("image_pull_failed").withArg("image", "fake/image").withArg("host", MASTER_FAKE_HOST)
                            .withArg("reason", "pull access denied for fake/image")));
                }
                case HANDLE_HELD -> {
                    FakeNativeDaemons.BEFORE_LANDING.set(spec -> {
                        heldHandle[0] = spec.handle();
                        FakeNativeDaemons.daemonOf(masterHost).put(spec.handle(), holder);
                    });
                    // Its words name the handle, known once the landing chose it.
                    expected = null;
                }
                case LAND_AFTER_ENDED -> {
                    AppMoveReceiver.checkpointLandOrder = transfer -> AppMoveReceiver.settled(code, tokenOf(KUIFJE));
                    expected = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_transfer_ended")
                        .withArg("server", ROBBEDOES.name()));
                }
                default -> throw new IllegalStateException("an unknown failure " + failure);
            }

            // 2. The move is asked as the Move tab asks it; its run fails in those words. A database is refused
            //    before the app stops.
            UUID invocation = Uuids.v7();
            Long runId = moveAsked(appKey, failure.to.name(), TenantConduits.operator(), invocation);
            assertThat(runId).as("step 2: a run").isNotNull();
            String[] steps = after("run ", kuifje.ask("run " + invocation)).split(" \\| ");
            OperationRunStatus status = failure == Failure.ABORT_UNANSWERED ? OperationRunStatus.ABANDONED
                : OperationRunStatus.REFUSED;
            assertThat(ended(runId).status()).as("step 2: the master's run (%s)", String.join(" | ", steps))
                .isEqualTo(status);
            assertThat(steps[0]).as("step 2: Kuifje's run").isEqualTo(status.name());
            if (status == OperationRunStatus.ABANDONED) {
                assertThat(steps[steps.length - 1]).doesNotContain("as it was", "Nothing stayed");
            }
            if (expected != null) {
                assertThat(steps[steps.length - 1]).as("step 2: in its words").isEqualTo(outcomeWords(status, expected));
            } else {
                assertThat(steps[steps.length - 1]).as("step 2: in words naming the holder")
                    .contains("Instance '" + heldHandle[0] + "' already exists at the server and was left as it is");
            }
            if (failure.beforeStop) {
                assertThat(String.join(" | ", steps)).as("step 2: nothing stopped").doesNotContain("is stopped");
            }
            if (failure == Failure.START_FAILS || failure == Failure.TAKE_BACK_FAILS) {
                String backHere = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of(
                    failure == Failure.START_FAILS ? "move_server_restarted" : "move_server_not_restarted")
                    .withArg("name", name));
                assertThat(List.of(steps)).as("step 2: whether it runs on Kuifje again").contains(backHere);
                if (failure == Failure.TAKE_BACK_FAILS) {
                    assertThat(backHere).isEqualTo("The restart of " + name + " here was not confirmed");
                }
            }
        } finally {
            assertThat(target.ask("break-parts off")).isEqualTo("ok");
            assertThat(kuifje.ask("fail-start off")).isEqualTo("ok");
            AppMoveReceiver.checkpointReceived = file -> {
            };
            FakeNativeDaemons.DURING_START.set(null);
            FakeNativeDaemons.DURING_IMAGE_BUILD.set(null);
            FakeNativeDaemons.IMAGES_UNPULLABLE.clear();
            AppMoveReceiver.checkpointLandOrder = transfer -> {
            };
            FakeNativeDaemons.BEFORE_LANDING.set(null);
            if (planted != null) {
                Model instances = Models.get(InstanceModel.class);
                InstanceModel.CODE.forget(instances, instances.getResolvedDatasource(),
                    List.of(String.valueOf((Object) planted.get(InstanceModel.ID))));
                HardDeletes.byId(instances, planted.get(InstanceModel.ID));
            }
            if (trashedSite != null) {
                HardDeletes.where(Models.get(SiteDomainModel.class),
                    SiteDomainModel.SITE_ID.eq(Integer.parseInt(trashedSite)));
                HardDeletes.byId(Models.get(SiteModel.class), Integer.parseInt(trashedSite));
            }
        }

        // 3. Kuifje's app runs on Kuifje as it did, its file and address with it; one whose start there failed stays
        //    stopped, said in step 2.
        if (failure == Failure.TAKE_BACK_FAILS) {
            assertThat(kuifje.ask("started " + appKey)).as("step 3: stopped on Kuifje")
                .doesNotStartWith("started " + InstanceModel.STATUS_RUNNING + " ");
        } else {
            assertThat(kuifje.ask("started " + appKey)).as("step 3: it runs on Kuifje again")
                .startsWith("started " + InstanceModel.STATUS_RUNNING + " ");
        }
        assertThat(kuifje.ask("volume-file " + appKey + " " + MovingApps.FILE)).as("step 3: its file")
            .isEqualTo("volume-file shop " + name);
        assertThat(kuifje.ask("serves " + hostname)).as("step 3: its address")
            .isEqualTo("serves " + name + "-site " + certificate);
        if (failure == Failure.TRANSFER_BREAKS || failure == Failure.TRANSFER_TO_LINKED_BREAKS
                || failure == Failure.ABORT_UNANSWERED) {
            assertThat(kuifje.ask("unfile " + appKey + " noise.bin")).isEqualTo("ok");
        }

        // 4. Nothing of it is on the server it was going to: no app, no site, no address, no transfer in its
        //    staging; the master's record says Kuifje holds its code.
        assertThat(target.ask("left-of " + name + " " + hostname + " " + code))
            .as("step 4: nothing on %s", failure.to.name())
            .isEqualTo("nothing");
        settle(kuifje);
        assertThat(CodeHomes.peerOf(code)).as("step 4: the code lives on Kuifje").isEqualTo(peer);
        if (failure == Failure.HANDLE_HELD) {
            // 5. The holder of the handle is untouched on the master: the landing's take-back removed only what it
            //    noted it made.
            try {
                assertThat(FakeNativeDaemons.daemonOf(masterHost).get(heldHandle[0])).as("step 5: the holder stays")
                    .isSameAs(holder);
            } finally {
                FakeNativeDaemons.daemonOf(masterHost).remove(heldHandle[0]);
            }
        }
    }

    /**
     * Kuifje's app runs inside the runtime image node-24-chrome, which Robbedoes never built: Robbedoes builds it in
     * the step "Ask the other server", the run saying so while it builds, and the app runs on Kuifje all that time;
     * once built the move lands, the step's line naming the build.
     */
    @Test
    void theServerAnAppMovesToBuildsItsRuntimeImageWhileTheAppStillRuns() throws Exception {
        String name = "move-builds-first";
        MADE.add(name);
        String hostname = name + "." + ZONE;
        String[] made = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + hostname)).split(" ");
        String appKey = made[0];
        String code = made[1];
        assertThat(kuifje.ask("on-image " + appKey + " node-24-chrome")).isEqualTo("ok");
        settle(kuifje);
        String built = MASTER_FAKE_HOST + " node-24-chrome";
        CountDownLatch building = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeNativeDaemons.DURING_IMAGE_BUILD.set(() -> {
            building.countDown();
            ThreadWaits.hold(release);
        });
        UUID invocation = Uuids.v7();
        try {
            // 1. The move is asked; Robbedoes's host holds no build of node-24-chrome, so the ask orders one.
            Long runId = moveAsked(appKey, ROBBEDOES.name(), TenantConduits.operator(), invocation);
            assertThat(runId).as("step 1: a run").isNotNull();
            ThreadWaits.await(building, Duration.ofSeconds(30), "the build of node-24-chrome on Robbedoes");

            // 2. While it builds, the app runs on Kuifje, neither stopped nor leaving, and the run is at its second
            //    step, saying what Robbedoes builds.
            assertThat(kuifje.ask("holds " + name)).as("step 2: it runs on Kuifje while Robbedoes builds")
                .isEqualTo("holds " + appKey + " " + code + " " + InstanceModel.STATUS_RUNNING + " " + KUIFJE.host()
                    + " none");
            assertThat(kuifje.ask("started " + appKey)).as("step 2: never stopped")
                .startsWith("started " + InstanceModel.STATUS_RUNNING + " ");
            OperationRun asking = CommittedWrites.awaitValue(OperationRunModel.MODEL_ID, Duration.ofSeconds(30), () -> {
                OperationRun now = OperationRuns.of(runId, TenantConduits.operator());
                return now != null && now.progressMessage() != null ? now : null;
            });
            assertThat(asking).as("step 2: the run says what is made").isNotNull();
            assertThat(List.of(asking.status(), asking.stepsDone(),
                    TenantConduits.operator().text(Objects.requireNonNull(asking.progressMessage()))))
                .as("step 2: the second step, naming the build").containsExactly(OperationRunStatus.RUNNING, 1L,
                    "Robbedoes, while the app still runs here: building the runtime image node-24-chrome on "
                        + MASTER_FAKE_HOST);
        } finally {
            release.countDown();
        }
        try {
            // 3. Built, the move lands: the second step's line names the build, and the app runs on Robbedoes.
            String[] steps = after("run ", kuifje.ask("run " + invocation)).split(" \\| ");
            assertThat(steps[0]).as("step 3: the move succeeded (%s)", String.join(" | ", steps))
                .isEqualTo(OperationRunStatus.SUCCEEDED.name());
            assertThat(steps[2]).as("step 3: the second step's line")
                .contains(ROBBEDOES.name() + " takes it on " + MASTER_FAKE_HOST)
                .contains(ROBBEDOES.name() + " built the runtime image node-24-chrome on " + MASTER_FAKE_HOST
                    + " while the app still ran here.");
            assertThat(after("holds ", place(ROBBEDOES).ask("holds " + name)))
                .as("step 3: it runs on Robbedoes under its code")
                .endsWith(code + " " + InstanceModel.STATUS_RUNNING + " " + MASTER_FAKE_HOST + " none");
            assertThat(FakeNativeDaemons.RUNTIME_IMAGES_BUILT).as("step 3: Robbedoes's host holds the build")
                .contains(built);
        } finally {
            FakeNativeDaemons.DURING_IMAGE_BUILD.set(null);
            FakeNativeDaemons.RUNTIME_IMAGES_BUILT.remove(built);
        }
    }

    /** How the answer of a landing goes missing, each a row of the lost answers table. */
    enum Lost {
        /** Kuifje never heard the landing asked: it was never asked, so nothing landed. */
        NOT_LANDED("unsent", false, "move_server_land_not_landed"),
        /** The master landed the app and its answer was lost on the way back. */
        LANDED("dropped", true, null),
        /** HTTP 200 without a readable landing reply after the order reached the master. */
        MALFORMED("malformed", true, null),
        /** Kuifje stopped between sending the archive and its landing's answer, and settles its stored fact. */
        SOURCE_RESTARTS(null, false, null),
        /**
         * The master landed the app, and Kuifje stopped before it heard so: its boot settles the move, and the master
         * repoints the addresses from its own order, no order of Kuifje's needed.
         */
        SOURCE_STOPS_AFTER_LANDING("stopped", true, "move_server_land_unknown"),
        /**
         * As SOURCE_STOPS_AFTER_LANDING, and the master restarted too, forgetting every order: the addresses are
         * repointed from its own records all the same.
         */
        ORDERS_LOST("stopped", true, "move_server_land_unknown"),
        /**
         * As SOURCE_STOPS_AFTER_LANDING, and Kuifje stopped once more inside its retire, right after it took the app's
         * sites out of service: its boot settle reads the names that moved from what the move stored, its sites in the
         * trash, never from a carry of its live sites (none), and retires the certificate of those names.
         */
        SOURCE_STOPS_IN_ITS_RETIRE("stopped", true, "move_server_land_unknown");

        final String lose;
        final boolean onMaster;

        /** The words the move's run was refused in, null for a run that succeeded or none. */
        final String refusedIn;

        Lost(String lose, boolean onMaster, String refusedIn) {
            this.lose = lose;
            this.onMaster = onMaster;
            this.refusedIn = refusedIn;
        }
    }

    /**
     * A landing whose answer never reached Kuifje ends with the app on exactly one server: Kuifje asks the master how
     * the move stands there; landed, the app is taken out of service on Kuifje; not landed, the master removes what it
     * received and the app runs on Kuifje again. A Kuifje that stopped in between settles the same way from what its
     * record stored (SOURCE_RESTARTS runs the boot settle on that stored fact directly, in the child). Landed, the
     * address in the master's zone points at the master, whoever asked last; else it still points at Kuifje.
     */
    @ParameterizedTest
    @EnumSource(Lost.class)
    void aLostLandingAnswerEndsWithTheAppOnExactlyOneServer(Lost lost) throws Exception {
        String name = "lost-" + lost.name().toLowerCase().replace('_', '-');
        MADE.add(name);
        String hostname = name + "." + ZONE;
        String[] made = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + hostname)).split(" ");
        String appKey = made[0];
        String code = made[1];
        int record = DnsFixtures.record(zone, name, "A", KUIFJE_IP);
        settle(kuifje);

        // 1. The answer goes missing as the row says, and the move or the boot settle ends.
        if (lost == Lost.SOURCE_RESTARTS) {
            assertThat(kuifje.ask("stranded " + appKey + " " + ControllerIdentity.token() + " Robbedoes"))
                .as("step 1: the stored fact is settled: here again").isEqualTo("stranded "
                    + InstanceModel.STATUS_RUNNING + " none");
        } else {
            assertThat(kuifje.ask("lose-land " + lost.lose)).isEqualTo("ok");
            UUID invocation = Uuids.v7();
            Long runId = moveAsked(appKey, "Robbedoes", TenantConduits.operator(), invocation);
            String[] steps = after("run ", kuifje.ask("run " + invocation)).split(" \\| ");
            OperationRunStatus status = lost.refusedIn == null ? OperationRunStatus.SUCCEEDED
                : lost.onMaster ? OperationRunStatus.ABANDONED : OperationRunStatus.REFUSED;
            assertThat(ended(runId).status()).as("step 1: the master's run (%s)", String.join(" | ", steps))
                .isEqualTo(status);
            assertThat(steps[0]).as("step 1: Kuifje's own run").isEqualTo(status.name());
            if (lost.refusedIn != null) {
                String words = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of(lost.refusedIn)
                    .withArg("name", name).withArg("server", "Robbedoes"));
                assertThat(steps[steps.length - 1]).as("step 1: in its words").isEqualTo(outcomeWords(status, words));
            }
            if (lost == Lost.SOURCE_STOPS_AFTER_LANDING || lost == Lost.ORDERS_LOST
                    || lost == Lost.SOURCE_STOPS_IN_ITS_RETIRE) {
                if (lost == Lost.ORDERS_LOST) {
                    AppMoveOrders.forgetAll();
                }
                if (lost == Lost.SOURCE_STOPS_IN_ITS_RETIRE) {
                    assertThat(kuifje.ask("retire-sites " + appKey)).isEqualTo("ok");
                }
                assertThat(kuifje.ask("recover " + appKey))
                    .as(() -> "step 1: its boot settles the move; Kuifje said:\n" + kuifje.tail())
                    .isEqualTo("recovered trashed");
            }
            if (lost == Lost.SOURCE_STOPS_IN_ITS_RETIRE) {
                // 1b. The certificate of the moved name renews no more on Kuifje, or is gone: its name was read.
                assertThat(kuifje.ask("cert-codes")).as("step 1b: Kuifje's certificates")
                    .doesNotContain(":" + name + "-cert:" + hostname + ":true");
            }
        }

        // 2. The app is on exactly one server.
        Row onMaster = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first();
        if (lost.onMaster) {
            assertThat(onMaster).as("step 2: on the master").isNotNull();
            assertThat((String) onMaster.get(InstanceModel.STATUS)).as("step 2: running there")
                .isEqualTo(InstanceModel.STATUS_RUNNING);
            assertThat(RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf((Object) onMaster.get(
                InstanceModel.ID)))).as("step 2: under its code").isEqualTo(code);
            assertThat(kuifje.ask("trashed " + appKey)).as("step 2: in Kuifje's trash").isEqualTo("trashed true");
        } else {
            assertThat(kuifje.ask("started " + appKey)).as("step 2: it runs on Kuifje again")
                .startsWith("started " + InstanceModel.STATUS_RUNNING + " ");
            assertThat(place(ROBBEDOES).ask("left-of " + name + " " + hostname + " " + code))
                .as("step 2: nothing on the master")
                .isEqualTo("nothing");
        }

        // 3. The address in the master's zone points where the app runs. Not for SOURCE_STOPS_IN_ITS_RETIRE: a real
        //    retire asks the master, which repoints, before its sites go (Run.retire); this row takes them out before
        //    any ask, so the master holds no record of Kuifje's address left to repoint from.
        if (lost != Lost.SOURCE_STOPS_IN_ITS_RETIRE) {
            assertThat((String) Models.get(DnsRecordModel.class).find().noCache()
                .where(DnsRecordModel.ID.eq(record)).first().get(DnsRecordModel.VALUE)).as("step 3: the address")
                .isEqualTo(lost.onMaster ? MASTER_IP : KUIFJE_IP);
        }
    }

    /** How a landing that outlasts any one request ends, each a row of the long landings table. */
    enum Ending {
        /** It lands. */
        LANDS(false),
        /** The app does not start there. */
        FAILS(false),
        /** Kuifje stops while the app lands there, and settles the move at its boot. */
        SOURCE_RESTARTS(false),
        /** It hangs past Kuifje's patience: Kuifje has the master take it back, and the app runs on Kuifje again. */
        HANGS(false),
        /** It passes the step it ends landed from as the patience ends: the master refuses the take-back. */
        LANDS_AS_PATIENCE_ENDS(true),
        /** It hangs and Kuifje stops meanwhile: its boot settle has the master take it back past the patience. */
        SOURCE_RESTARTS_WHILE_IT_HANGS(false),
        /**
         * Something fails on the master right after its landing's transaction committed: it is landed, never taken
         * back, and Kuifje's run says what failed as a finding on the landed app.
         */
        FAILS_AFTER_LANDED(false);

        /** Whether the landing is held past the step it ends landed from, else at the app's start. */
        final boolean heldPast;

        Ending(boolean heldPast) {
            this.heldPast = heldPast;
        }
    }

    /**
     * A landing is ordered, never awaited in one request, so no proxy's request timeout can cut it: Kuifje's land call
     * is answered at once, the master lands the app on its own for as long as it takes (held here at the app's start
     * until the journey lets it go), and Kuifje follows it by short asks, its run showing the step the master is at.
     * Landed, the addresses point at the master within one ask of the landing's end, and the run never says it asks
     * again; failed, the app runs on Kuifje again within one ask; a Kuifje that stopped meanwhile settles it at its
     * boot to the same end. A landing that hangs past the patience Kuifje told with its order takes itself back: the
     * master counts that patience on its own clock at Kuifje's next ask, takes the landing back at its next step and
     * says so, and only then does the app run on Kuifje again, its code back with Kuifje; one that passed the step it
     * ends landed from refuses the take-back and lands; a Kuifje that stopped meanwhile meets the same take-back at
     * its boot settle's ask.
     *
     * AIDEV-NOTE: the forks talk to each other without a proxy in between, so the proxy's own request timeout
     * (RouteEntry.DEFAULT_REQUEST_TIMEOUT_MS) is never in this path: what this proves is that no call outlasts its
     * ask; that the proxy then cuts nothing is for the rehearsal on two real servers. Only the master's clock is
     * moved: moving Kuifje's past the patience in one step outruns the leases its move's run holds (30 s), which then
     * ends abandoned, so Kuifje's own order to take the landing back (AppMoves.Run.abandon) is not walked here.
     */
    @ParameterizedTest
    @EnumSource(Ending.class)
    void aLandingOfAnyLengthIsFollowedByShortAsks(Ending ending) throws Exception {
        String name = "long-" + ending.name().toLowerCase().replace('_', '-');
        MADE.add(name);
        String hostname = name + "." + ZONE;
        String[] made = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + hostname)).split(" ");
        String appKey = made[0];
        String code = made[1];
        int record = DnsFixtures.record(zone, name, "A", KUIFJE_IP);
        String own = name + "-own";
        if (ending == Ending.FAILS) {
            // Its site is guarded by a list only it uses, which moves along with it.
            assertThat(kuifje.ask("guarded-list " + own)).startsWith("guarded-list ");
            assertThat(kuifje.ask("guard-site " + name + "-site " + own)).isEqualTo("ok");
        }
        settle(kuifje);
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Runnable hold = () -> {
            reached.countDown();
            try {
                if (!release.await(2, TimeUnit.MINUTES)) {
                    throw new IllegalStateException("the journey never let the landing go");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            if (ending == Ending.FAILS) {
                throw new IllegalStateException("the daemon refused the start");
            }
        };
        if (ending.heldPast) {
            AppMoveReceiver.checkpointPast = transfer -> hold.run();
        } else {
            FakeNativeDaemons.DURING_START.set(hold);
        }
        if (ending == Ending.FAILS_AFTER_LANDED) {
            AppMoveReceiver.checkpointLanded = transfer -> {
                throw new IllegalStateException("the record of its landing could not be noted");
            };
        }
        // Whether the master took the landing back, each time it was told to.
        LinkedBlockingQueue<Boolean> takenBack = new LinkedBlockingQueue<>();
        AppMoveReceiver.checkpointAbandon = takenBack::add;
        Duration offset = Now.offset();
        Duration pastThePatience = offset.plus(AppMoves.LANDING_FLOOR).plusMinutes(1);
        UUID invocation = Uuids.v7();
        boolean restarts = ending == Ending.SOURCE_RESTARTS || ending == Ending.SOURCE_RESTARTS_WHILE_IT_HANGS;
        Long runId;
        String[] recovered = {null};
        Thread recovering = null;
        Now.Stopwatch sinceTheEnd;
        try {
            try {
                // 1. The move to the master is asked; its landing there reaches the app's start, or the step it ends
                //    landed from, and holds.
                if (restarts) {
                    assertThat(kuifje.ask("lose-land stopped")).isEqualTo("ok");
                }
                runId = moveAsked(appKey, "Robbedoes", TenantConduits.operator(), invocation);
                assertThat(reached.await(90, TimeUnit.SECONDS)).as("step 1: the landing holds; Kuifje said:"
                    + "\n%s", moveLines()).isTrue();

                // 2. Kuifje's land call ended long ago: the master answers that the app still lands. Kuifje follows
                //    it, or its patience ends, or it stopped and boots, as the row says.
                assertThat(AppMoveReceiver.settled(code, tokenOf(KUIFJE)).get("state")).as("step 2: still landing")
                    .isEqualTo("landing");
                switch (ending) {
                    case SOURCE_RESTARTS, SOURCE_RESTARTS_WHILE_IT_HANGS -> {
                        assertThat(ended(runId).status()).as("step 2: its run ended as a stop leaves it")
                            .isEqualTo(OperationRunStatus.ABANDONED);
                        recovering = Thread.ofVirtual().start(() -> {
                            try {
                                recovered[0] = kuifje.ask("recover " + appKey);
                            } catch (Exception failed) {
                                recovered[0] = String.valueOf(failed);
                            }
                        });
                        if (ending == Ending.SOURCE_RESTARTS_WHILE_IT_HANGS) {
                            // 2b. The master's clock passes the patience Kuifje told with its order: the next ask of
                            //     Kuifje's boot settle has the landing take itself back.
                            Now.setOffset(pastThePatience);
                            assertThat(takenBack.poll(60, TimeUnit.SECONDS))
                                .as("step 2b: the settle's ask took the landing back; Kuifje said:\n%s", moveLines())
                                .isTrue();
                        }
                    }
                    case LANDS, FAILS, FAILS_AFTER_LANDED -> {
                        String starting = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                            .of("move_server_landing_restoring").withArg("server", "Robbedoes")
                            .withArg("name", name));
                        String since = starting + ", since ";
                        String shown = CommittedWrites.awaitValue(OperationRunModel.MODEL_ID, Duration.ofSeconds(30),
                            () -> {
                                OperationRun now = OperationRuns.of(runId, TenantConduits.operator());
                                String line = now == null || now.progressMessage() == null ? null
                                    : TenantConduits.operator().text(now.progressMessage());
                                return line != null && line.startsWith(since) ? line : null;
                            });
                        assertThat(shown).as("step 2: the master's run shows the master's own step and since when")
                            .startsWith(since).doesNotContain("longer than expected");
                        // 2a. Its sites and lists land in the transaction that ends its arrival: until then the master
                        //     holds no list of it that a person could see or write.
                        assertThat(MovingApps.listsNamed(own)).as("step 2a: no list of it on the master while it lands")
                            .isEqualTo("lists-named 0");
                    }
                    case HANGS, LANDS_AS_PATIENCE_ENDS -> {
                        // 2. The master's clock passes the patience Kuifje told: at Kuifje's next ask the master
                        //    takes back a landing held at the app's start, and refuses for one past its landing.
                        Now.setOffset(pastThePatience);
                        assertThat(takenBack.poll(60, TimeUnit.SECONDS))
                            .as("step 2: whether the master takes it back; Kuifje said:\n%s", moveLines())
                            .isEqualTo(ending == Ending.HANGS);
                        if (ending == Ending.HANGS) {
                            // 2b. The master's run says the landing is being taken back.
                            String taking = MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE
                                .of("move_server_abandoning").withArg("server", "Robbedoes").withArg("name", name));
                            String said = CommittedWrites.awaitValue(OperationRunModel.MODEL_ID,
                                Duration.ofSeconds(30), () -> {
                                    OperationRun now = OperationRuns.of(runId, TenantConduits.operator());
                                    return now != null && now.progressMessage() != null && taking.equals(
                                        TenantConduits.operator().text(now.progressMessage())) ? taking : null;
                                });
                            assertThat(said).as("step 2b: the run says the landing is taken back").isEqualTo(taking);
                        }
                    }
                    default -> throw new IllegalStateException("no ending " + ending);
                }
            } finally {
                sinceTheEnd = Now.stopwatch();
                release.countDown();
                FakeNativeDaemons.DURING_START.set(null);
                AppMoveReceiver.checkpointPast = transfer -> {
                };
            }

            // 3. The landing ends as the row says, and the source acts on it within one ask.
            Duration oneAsk = AppMoves.ASK_INTERVAL.plusSeconds(3);
            switch (ending) {
                case LANDS, LANDS_AS_PATIENCE_ENDS, FAILS_AFTER_LANDED -> {
                    Row repointed = CommittedWrites.awaitValue(DnsRecordModel.MODEL_ID, Duration.ofSeconds(30), () -> {
                        Row now = Models.get(DnsRecordModel.class).find().noCache()
                            .where(DnsRecordModel.ID.eq(record)).first();
                        return now != null && MASTER_IP.equals(now.get(DnsRecordModel.VALUE)) ? now : null;
                    });
                    Duration took = Duration.ofNanos(sinceTheEnd.elapsedNanos());
                    System.out.println("LANDING ENDED: the addresses were repointed " + took.toMillis()
                        + " ms after the landing was let go");
                    assertThat(repointed).as("step 3: the address points at the master").isNotNull();
                    assertThat(took).as("step 3: within one ask of the landing's end").isLessThan(oneAsk);
                    String run = after("run ", kuifje.ask("run " + runOf(runId)));
                    assertThat(run).as("step 3: Kuifje's run").startsWith(OperationRunStatus.SUCCEEDED.name())
                        .contains(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_landed")
                            .withArg("code", code).withArg("server", "Robbedoes")))
                        .doesNotContain("asks Robbedoes again");
                    if (ending == Ending.FAILS_AFTER_LANDED) {
                        assertThat(run).as("step 3: what failed after the landing, as a finding")
                            .contains("but what followed its landing there failed")
                            .contains("the record of its landing could not be noted");
                        assertThat(kuifje.ask("holds " + name)).as("step 3: no live record on Kuifje")
                            .isEqualTo("holds none");
                    }
                }
                case FAILS -> {
                    OperationRun refused = ended(runId);
                    Duration took = Duration.ofNanos(sinceTheEnd.elapsedNanos());
                    System.out.println("LANDING FAILED: the source's run ended " + took.toMillis()
                        + " ms after the landing was let go");
                    assertThat(refused.status()).as("step 3: refused").isEqualTo(OperationRunStatus.REFUSED);
                    assertThat(took).as("step 3: within one ask of the landing's end").isLessThan(oneAsk);
                    assertThat(kuifje.ask("started " + appKey)).as("step 3: it runs on Kuifje again")
                        .startsWith("started " + InstanceModel.STATUS_RUNNING + " ");
                    assertThat(place(ROBBEDOES).ask("left-of " + name + " " + hostname + " " + code))
                        .as("step 3: nothing on the master").isEqualTo("nothing");
                    assertThat(MovingApps.listsNamed(own)).as("step 3: no list of it on the master")
                        .isEqualTo("lists-named 0");
                    assertThat(kuifje.ask("lists-named " + own)).as("step 3: its list on Kuifje as it was")
                        .isEqualTo("lists-named 1");
                }
                case HANGS -> {
                    assertThat(ended(runId).status()).as("step 3: refused").isEqualTo(OperationRunStatus.REFUSED);
                    String run = after("run ", kuifje.ask("run " + invocation));
                    assertThat(run).as("step 3: Kuifje's run says the move took itself back, and the app runs there")
                        .startsWith(OperationRunStatus.REFUSED.name())
                        .contains(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_restarted")
                            .withArg("name", name)))
                        .contains("Robbedoes confirmed that it cancelled the landing of " + name + " after ")
                        .doesNotContain("nothing of it is left");
                    assertThat(kuifje.ask("started " + appKey)).as("step 3: it runs on Kuifje again")
                        .startsWith("started " + InstanceModel.STATUS_RUNNING + " ");
                }
                case SOURCE_RESTARTS -> {
                    recovering.join(Duration.ofSeconds(60));
                    assertThat(recovered[0]).as("step 3: its boot settled it; Kuifje said:\n%s", moveLines())
                        .isEqualTo("recovered trashed");
                    Row onMaster = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name))
                        .first();
                    assertThat(onMaster).as("step 3: on the master").isNotNull();
                    assertThat((String) onMaster.get(InstanceModel.STATUS)).as("step 3: running there")
                        .isEqualTo(InstanceModel.STATUS_RUNNING);
                }
                case SOURCE_RESTARTS_WHILE_IT_HANGS -> {
                    recovering.join(Duration.ofSeconds(60));
                    assertThat(recovered[0]).as("step 3: its boot settled it: here again; Kuifje said:\n%s",
                        moveLines()).startsWith("recovered ").endsWith(" none");
                    String started = Poll.value("the app running on Kuifje again", Duration.ofSeconds(30),
                        Duration.ofMillis(250), () -> {
                            String now = kuifjeSays("started " + appKey);
                            return now.startsWith("started " + InstanceModel.STATUS_RUNNING + " ") ? now : null;
                        });
                    assertThat(started).as("step 3: it runs on Kuifje again").isNotNull();
                }
                default -> throw new IllegalStateException("no ending " + ending);
            }

            // 4. Taken back, nothing of the app is left on the master, its code is Kuifje's again and its address
            //    still points at Kuifje.
            if (ending == Ending.HANGS || ending == Ending.SOURCE_RESTARTS_WHILE_IT_HANGS) {
                assertThat(place(ROBBEDOES).ask("left-of " + name + " " + hostname + " " + code))
                    .as("step 4: nothing on the master").isEqualTo("nothing");
                settle(kuifje);
                assertThat(CodeHomes.peerOf(code)).as("step 4: the code lives on Kuifje").isEqualTo(peer);
                assertThat((String) Models.get(DnsRecordModel.class).find().noCache()
                    .where(DnsRecordModel.ID.eq(record)).first().get(DnsRecordModel.VALUE))
                    .as("step 4: the address").isEqualTo(KUIFJE_IP);
            }
        } finally {
            Now.setOffset(offset);
            AppMoveReceiver.checkpointAbandon = taken -> {
            };
            AppMoveReceiver.checkpointLanded = transfer -> {
            };
        }
    }

    /** @return what Kuifje answers {@code command}, for a poll that cannot throw */
    private static String kuifjeSays(String command) {
        try {
            return kuifje.ask(command);
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** @return the invocation of the master's run, which the run Kuifje ran of it is found by */
    private static String runOf(long runId) throws Exception {
        return ended(runId).invocationId().toString();
    }

    /** What the master is asked by someone or toward somewhere it does not order a move for, each a row. */
    enum Unordered {
        /** A server on another build in this link protocol: no refusal, the move lands there. */
        OTHER_BUILD_TARGET,
        /** A server that speaks a newer link protocol: refused in words naming the server to update. */
        OTHER_PROTOCOL_TARGET,
        /** A target asked to take an archive whose format its build does not read: refused there, nothing made. */
        UNREAD_ARCHIVE,
        /** A person who is no administrator of the master, on the panel and through the assistant's tool. */
        NO_OPERATOR,
        /** A server marked silent that answers nothing when the order asks it either: refused in the mark's words. */
        MARKED_SILENT_SILENT,
        /** A server marked silent that answers when the order asks it: the move lands there, its mark corrected. */
        MARKED_SILENT_ANSWERING;

        /** @return whether the move lands on Haddock in this row */
        boolean lands() {
            return switch (this) {
                case OTHER_BUILD_TARGET, MARKED_SILENT_ANSWERING -> true;
                case OTHER_PROTOCOL_TARGET, UNREAD_ARCHIVE, NO_OPERATOR, MARKED_SILENT_SILENT -> false;
            };
        }
    }

    /**
     * The master orders no move to a server that speaks another link protocol, none for a person who is no
     * administrator, and none to a server marked silent that answers nothing when the order asks it: refused before
     * Kuifje's app stops, it keeps running from the same start; a target refuses an archive it does not read before it
     * makes anything. A server on another build in this protocol is no refusal (2026-12-10: every call refused for one
     * commit's difference), and neither is a server marked silent that answers when asked: the order asks it once,
     * believes it, and the move lands there (2026-12-04: moves refused for a minute after a restart).
     */
    @ParameterizedTest
    @EnumSource(Unordered.class)
    void theMasterOrdersNoMoveItCannotStandBehind(Unordered row) throws Exception {
        String name = "unordered-" + row.name().toLowerCase().replace('_', '-');
        MADE.add(name);
        String[] made = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + name + "." + ZONE))
            .split(" ");
        String appKey = made[0];
        String code = made[1];
        settle(kuifje);
        String started = kuifje.ask("started " + appKey);
        switch (row) {
            case OTHER_BUILD_TARGET -> {
                // 1. Haddock answers on another build in this link protocol: the move lands there.
                UUID haddockId = linkNamed("Haddock").get(LinkedServerModel.ID);
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(haddockId))
                    .assign(LinkedServerModel.BUILD, "another-build").updateAll();
                assertThat(refusedIn(() -> moveAsked(appKey, "Haddock", TenantConduits.operator(), Uuids.v7())))
                    .as("step 1: it lands; what the servers said:\n%s", moveLines())
                    .isEqualTo(OperationRunStatus.SUCCEEDED.name());
            }
            case OTHER_PROTOCOL_TARGET -> {
                // 1. Gaston answers in a newer link protocol: the move to it is refused in words naming which to update.
                UUID gaston = plant("gaston", "https://gaston.cluster.test");
                try {
                    Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(gaston))
                        .assign(LinkedServerModel.LAST_SEEN_AT, Now.instant())
                        .assign(LinkedServerModel.FAILING_SINCE, Now.instant())
                        .assign(LinkedServerModel.LAST_FAILURE, LinkFailure.NEWER_PROTOCOL.token())
                        .assign(LinkedServerModel.BUILD, "another-build").updateAll();
                    assertThat(refusedIn(() -> moveAsked(appKey, "gaston", TenantConduits.operator(), Uuids.v7())))
                        .as("step 1: refused in words").isEqualTo(MovingApps.english(HohenheimMicrocopy
                            .INSTANCE_MIGRATE.of("move_server_newer_protocol").withArg("server", "gaston")));
                } finally {
                    Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(gaston)).delete();
                }
            }
            case UNREAD_ARCHIVE -> {
                // 1. The source announces an archive of a format the target's build does not read (an app owning
                //    folders, toward a build before them): the target refuses it before it makes anything or mints.
                Map<String, Object> plan = new LinkedHashMap<>();
                plan.put("code", code);
                plan.put("name", name);
                plan.put("kind", FakeNativeDaemons.nativeKind().toString());
                plan.put("source", "source-server");
                plan.put("half", MoveKeys.half().wire());
                plan.put(AppMoveReceiver.MANIFEST, BackupManifest.FORMAT_VERSION + 1);
                Map<String, Object> refused = AppMoveReceiver.receive(plan, TenantConduits.operator());
                assertThat(refused).as("step 1: no ticket").doesNotContainKey("ticket");
                Microcopy said = StoredRefusalWords.read(String.valueOf(refused.get("refusal")));
                assertThat(MovingApps.english(Objects.requireNonNull(said, "step 1: words")))
                    .as("step 1: refused in words naming the server to update")
                    .isEqualTo(MovingApps.english(AppMoveReceiver.archiveUnread(LinkedServers.ownName(),
                        BackupManifest.FORMAT_VERSION + 1, BackupManifest.FORMAT_VERSION)));
                // 1b. Ordered through the master toward Haddock, whose build reads the plan, the same archive is
                //     refused there before it mints: the order is not spent and passes no Git connection, so it can
                //     be asked again, and is refused again in the same words, never as an order already asked.
                AppMoveOrders.Target toHaddock = Objects.requireNonNull(AppMoveOrders.target("Haddock", LinkedServers.all()), "Haddock");
                AppMoveOrders.Order order = new AppMoveOrders.Order("", TenantConduits.operator().detach(),
                    Now.instant().plus(AppMoveOrders.LIFE), code, name, String.valueOf(plan.get("kind")),
                    "source-server", toHaddock, Set.of(), new AtomicBoolean(), false);
                Map<String, Object> asked = new LinkedHashMap<>(plan);
                asked.put("op", AppMoveOrders.OP_TICKET);
                asked.put("server", "Haddock");
                for (int ask = 1; ask <= 2; ask++) {
                    Map<String, Object> answer = AppMoveOrders.asked(order, asked);
                    assertThat(answer).as("step 1b: no ticket at ask %s", ask).doesNotContainKey("ticket");
                    assertThat(MovingApps.english(Objects.requireNonNull(StoredRefusalWords.read(String.valueOf(
                        answer.get("refusal"))), "step 1b: words"))).as("step 1b: Haddock's words at ask %s", ask)
                        .isEqualTo(MovingApps.english(AppMoveReceiver.archiveUnread("Haddock",
                            BackupManifest.FORMAT_VERSION + 1, BackupManifest.FORMAT_VERSION)));
                }
                assertThat(order.ticketed()).as("step 1b: the order is not spent").isFalse();
                assertThat(AppMoveOrders.passable("source-server", toHaddock.token(), code, "any-connection"))
                    .as("step 1b: no pass is left").isFalse();
                // 1c. A target on a build before archive formats were announced names no format it reads: it reads
                //     up to 4, so the master refuses its ticket to a folder-carrying archive as Haddock refused.
                assertThat(MovingApps.english(Objects.requireNonNull(AppMoveReceiver.archiveUnread("Older",
                    BackupManifest.VERSION_FOLDERS, null), "step 1c: refused")))
                    .as("step 1c: an older target reads up to 4").contains("up to format "
                        + BackupManifest.VERSION_WITHOUT_FOLDERS);
                assertThat(AppMoveReceiver.archiveUnread("Older", BackupManifest.VERSION_WITHOUT_FOLDERS, null))
                    .as("step 1c: and takes an archive without folders").isNull();
            }
            case MARKED_SILENT_SILENT -> {
                // 1. Lagaffe was marked silent at a call that timed out and answers nothing now either: the order asks
                //    it once and is refused in the words the mark says today.
                UUID lagaffe = plant("lagaffe", "https://lagaffe.cluster.test");
                try {
                    markSilent(lagaffe);
                    assertThat(refusedIn(() -> moveAsked(appKey, "lagaffe", TenantConduits.operator(), Uuids.v7())))
                        .as("step 1: refused in words").isEqualTo(MovingApps.english(HohenheimMicrocopy
                            .INSTANCE_MIGRATE.of("move_server_not_reachable").withArg("server", "lagaffe")));
                } finally {
                    Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(lagaffe)).delete();
                }
            }
            case MARKED_SILENT_ANSWERING -> {
                // 1. Haddock answers, but the master marked it silent at a call that timed out: the order asks it once,
                //    the move lands there, and the mark says it answers again.
                UUID haddockId = linkNamed("Haddock").get(LinkedServerModel.ID);
                try {
                    markSilent(haddockId);
                    assertThat(refusedIn(() -> moveAsked(appKey, "Haddock", TenantConduits.operator(), Uuids.v7())))
                        .as("step 1: it lands; what the servers said:\n%s", moveLines())
                        .isEqualTo(OperationRunStatus.SUCCEEDED.name());
                    assertThat(LinkState.of(linkNamed("Haddock")))
                        .as("step 1: the mark corrected by that ask").isEqualTo(LinkState.REACHABLE);
                } finally {
                    Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(haddockId))
                        .assign(LinkedServerModel.LAST_FAILURE, null).assign(LinkedServerModel.FAILING_SINCE, null)
                        .updateAll();
                }
            }
            case NO_OPERATOR -> {
                // 1. A person who is no administrator asks it on the master's panel and through its tool: refused.
                UUID stranger = ApiSupport.user(name + "@cluster.test", "Move Stranger");
                AccessContext access = AccessContext.of(TenantConduits.stubFor(new UserPrincipal(stranger,
                    "Move Stranger")));
                assertThat(refusedIn(() -> moveAsked(appKey, "Robbedoes", access, Uuids.v7())))
                    .as("step 1: refused on the panel").isNotEqualTo(OperationRunStatus.SUCCEEDED.name());
                McpHttpSession.Answer refused = McpHttpSession.open(McpHttpSession.endpoint(APP.port(),
                    HohenheimMcpModule.SERVER_NAME), "Authorization", "Bearer " + ApiKeyService.create(stranger,
                    name, List.of(McpScopes.server(HohenheimMcpModule.SERVER_NAME), "*"), null).plaintext())
                    .call("app_move", Map.of("code", code, "to", "hohenheim", InstanceOperations.TARGET_SERVER
                        .getName(), "Robbedoes"));
                assertThat(refused.error()).as("step 1: refused through the tool: " + refused.text()).isTrue();
            }
            default -> throw new IllegalStateException("an unknown row " + row);
        }

        // 2. Refused, nothing moved: Kuifje's app runs from the same start, and the master holds no app of its name;
        //    landed, it runs on Haddock and nowhere else.
        if (row.lands()) {
            assertThat(haddock.ask("holds " + name)).as("step 2: it runs on Haddock").startsWith("holds ")
                .isNotEqualTo("holds none");
            assertThat(kuifje.ask("holds " + name)).as("step 2: no live record on Kuifje").isEqualTo("holds none");
            settleLinked();
        } else {
            assertThat(kuifje.ask("started " + appKey)).as("step 2: it still runs from the same start")
                .isEqualTo(started);
        }
        assertThat(Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first())
            .as("step 2: nothing on the master").isNull();
    }

    /** Marks a linked server silent as a call that timed out leaves it, since now. */
    private static void markSilent(UUID server) {
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(server))
            .assign(LinkedServerModel.LAST_FAILURE, LinkFailure.SILENT.token())
            .assign(LinkedServerModel.FAILING_SINCE, Now.instant()).updateAll();
    }

    /** A shape of the records of a moved name, each a row of the record-shapes table. */
    enum Shape {
        /** An address record of the old server only. */
        A_ONLY(ZONE, List.of("A " + KUIFJE_IP), null, MASTER_HOST, List.of("A " + MASTER_IP), "repointed", null),
        /** An IPv4 and an IPv6 record of the old server, the new one without IPv6: the IPv6 record goes. */
        A_AND_AAAA_TO_V4_ONLY(ZONE, List.of("A " + KUIFJE_IP, "AAAA " + KUIFJE_V6), null, MASTER_HOST,
            List.of("A " + MASTER_IP), "repointed removed", "move_server_aaaa_removed"),
        /** No IPv6 record, the new server has IPv6: none is made. */
        NO_AAAA_INVENTED(ZONE, List.of("A " + KUIFJE_IP), MASTER_V6, MASTER_HOST, List.of("A " + MASTER_IP),
            "repointed", null),
        /** An alias of the old server's name: now one of the new server's. */
        CNAME_TO_SOURCE(ZONE, List.of("CNAME " + CHILD_HOST + "."), null, MASTER_HOST,
            List.of("CNAME " + MASTER_HOST + "."), "aliased", null),
        /** An alias of the old server's name, and the master knows no name of the new one: a person makes it one. */
        CNAME_NO_TARGET_NAME(ZONE, List.of("CNAME " + CHILD_HOST + "."), null, null,
            List.of("CNAME " + CHILD_HOST + "."), "alias_left", "move_server_make_alias"),
        /** A name in a zone no server of the cluster holds: a person points it. */
        OUTSIDE_ZONES(ELSEWHERE, List.of(), null, MASTER_HOST, List.of(), "outside", "move_server_point_elsewhere"),
        /** A record of the name pointing at neither server: left alone. */
        POINTS_ELSEWHERE(ZONE, List.of("A " + ELSEWHERE_IP), null, MASTER_HOST, List.of("A " + ELSEWHERE_IP),
            "elsewhere", "move_server_left_elsewhere"),
        /** The new server's public IPv4 address is not set: the A record is never removed, a person is told. */
        A_TARGET_UNADDRESSED(ZONE, List.of("A " + KUIFJE_IP), null, MASTER_HOST, List.of("A " + KUIFJE_IP),
            "unaddressed", "move_server_target_unaddressed", false),
        /** Neither address of the new server is known: the old server's AAAA stays too, as nothing reaches it. */
        AAAA_KEPT_WITHOUT_A(ZONE, List.of("A " + KUIFJE_IP, "AAAA " + KUIFJE_V6), null, MASTER_HOST,
            List.of("A " + KUIFJE_IP, "AAAA " + KUIFJE_V6), "unaddressed", "move_server_target_unaddressed", false),
        /** A dynamic DNS token keeps the record of the old server: its owner points it, left as it is and said. */
        DYNAMIC_KEPT(ZONE, List.of("A " + KUIFJE_IP), null, MASTER_HOST, List.of("A " + KUIFJE_IP), "dynamic",
            "move_server_dynamic_left", true, Held.DYNAMIC),
        /** The zone's wildcard answers the name with the old server's IPv4: the name gets its own A record. */
        WILDCARD_A(ZONE, List.of("A " + KUIFJE_IP), null, MASTER_HOST, List.of("A " + MASTER_IP), "own_record",
            "move_server_own_record", true, Held.WILDCARD),
        /** The wildcard answers both families with the old server, the new one has IPv6: both of its own. */
        WILDCARD_BOTH(ZONE, List.of("A " + KUIFJE_IP, "AAAA " + KUIFJE_V6), MASTER_V6, MASTER_HOST,
            List.of("A " + MASTER_IP, "AAAA " + MASTER_V6), "own_record", "move_server_own_record", true,
            Held.WILDCARD),
        /** The wildcard answers with another address: the name gets nothing of its own. */
        WILDCARD_ELSEWHERE(ZONE, List.of("A " + ELSEWHERE_IP), null, MASTER_HOST, List.of(), "elsewhere",
            "move_server_left_elsewhere", true, Held.WILDCARD),
        /** The wildcard answers with the old server, the new one's IPv4 is not set: nothing made, a person told. */
        WILDCARD_UNADDRESSED(ZONE, List.of("A " + KUIFJE_IP), null, MASTER_HOST, List.of(), "unaddressed",
            "move_server_target_unaddressed", false, Held.WILDCARD),
        /** The old server's IPv6 address, spelled otherwise than its server declares it: the same address. */
        AAAA_SPELLED_OTHERWISE(ZONE, List.of("A " + KUIFJE_IP, "AAAA 2001:db8:0:0:0:0:0:10"), MASTER_V6, MASTER_HOST,
            List.of("A " + MASTER_IP, "AAAA " + MASTER_V6), "repointed", null),
        /** The old server's public IPv4 is not known any more: the record is left, never said to point elsewhere. */
        SOURCE_UNKNOWN(ZONE, List.of("A " + KUIFJE_IP), null, MASTER_HOST, List.of("A " + KUIFJE_IP),
            "source_unknown", "move_server_source_unknown");

        /** How the zone holds the row's records before the move. */
        enum Held {
            /** As the name's own records. */
            OWN,
            /** As the name's own records, a dynamic DNS token keeping each. */
            DYNAMIC,
            /** As a wildcard answering the name, which has no record of its own. */
            WILDCARD
        }

        final String zone;
        final List<String> before;
        final String toV6;
        final String toHost;
        final List<String> after;
        final String changes;

        /** The key of the words a move's outcome says for the name, null for none. */
        final String words;

        /** Whether the new server's public IPv4 address is known. */
        final boolean addressed;

        final Held held;

        Shape(String zone, List<String> before, String toV6, String toHost, List<String> after, String changes,
              String words) {
            this(zone, before, toV6, toHost, after, changes, words, true, Held.OWN);
        }

        Shape(String zone, List<String> before, String toV6, String toHost, List<String> after, String changes,
              String words, boolean addressed) {
            this(zone, before, toV6, toHost, after, changes, words, addressed, Held.OWN);
        }

        Shape(String zone, List<String> before, String toV6, String toHost, List<String> after, String changes,
              String words, boolean addressed, Held held) {
            this.addressed = addressed;
            this.held = held;
            this.zone = zone;
            this.before = before;
            this.toV6 = toV6;
            this.toHost = toHost;
            this.after = after;
            this.changes = changes;
            this.words = words;
        }
    }

    /**
     * The master repoints a moved name by the shape of its records in the zones the cluster holds: an address of the
     * old server points at the new one, an IPv6 record goes when the new server has no IPv6 and none is made when the
     * old one had none, an alias of the old server becomes one of the new server when the master knows its name; a
     * record pointing elsewhere or kept by a dynamic DNS token is left alone, an A record is never removed; a name
     * only the zone's wildcard answered gets its own record, which the zone then answers for every type instead of
     * the wildcard; what a person must still do is said in words; asked again, nothing changes.
     */
    @ParameterizedTest
    @EnumSource(Shape.class)
    void aMovedNameIsRepointedByTheShapeOfItsRecords(Shape shape) throws Exception {
        String row = "shape-" + shape.name().toLowerCase().replace('_', '-');
        boolean wildcard = shape.held == Shape.Held.WILDCARD;
        String owner = wildcard ? "app." + row : row;
        String name = owner + "." + shape.zone;
        // 1. The master's zone holds the name's records as the row says.
        for (String record : shape.before) {
            String[] parts = record.split(" ");
            int stored = DnsFixtures.record(zone, wildcard ? DnsNames.wildcardBelow(row) : owner, parts[0], parts[1]);
            if (shape.held == Shape.Held.DYNAMIC) {
                DynamicDnsService.mintFor(stored);
            }
        }
        // The name server answers from what it loaded: the rows the fixture wrote, as a zone edit reloads it.
        DnsZoneStore.INSTANCE.reload();
        Map<String, Object> asked = new LinkedHashMap<>();
        asked.put("names", List.of(name));
        asked.put("from_v4", shape == Shape.SOURCE_UNKNOWN ? null : KUIFJE_IP);
        asked.put("from_v6", KUIFJE_V6);
        asked.put("from_host", CHILD_HOST);
        asked.put("to_v4", shape.addressed ? MASTER_IP : null);
        asked.put("to_v6", shape.toV6);
        asked.put("to_host", shape.toHost);

        // 2. The master repoints them: the records and what it reports of the name are as the row says.
        Map<String, Set<AppMoveRepoints.AddressChange>> report = repointed(asked, name);
        assertThat(recordsOf(owner)).as("step 2: the records").containsExactlyInAnyOrderElementsOf(shape.after);
        if (wildcard) {
            // The wildcard stays as it was; the zone answers the name from its own records alone, for every type.
            assertThat(recordsOf(DnsNames.wildcardBelow(row))).as("step 2: the wildcard")
                .containsExactlyInAnyOrderElementsOf(shape.before);
            List<String> answering = shape.after.isEmpty() ? shape.before : shape.after;
            for (int type : List.of(Type.A, Type.AAAA)) {
                assertThat(answered(name, type)).as("step 2: the zone's %s answer", Type.string(type))
                    .containsExactlyInAnyOrderElementsOf(answering.stream()
                        .filter(record -> record.startsWith(Type.string(type) + " "))
                        .map(record -> Type.string(type) + " " + address(record.split(" ")[1])).toList());
            }
        }
        assertThat(report.get(name).stream().map(AppMoveRepoints.AddressChange::token).toList())
            .as("step 2: what it reports").containsExactly(shape.changes.split(" "));

        // 3. The move's outcome says what a person must still do for the name, in words; nothing for the rest.
        List<String> words = AppMoveRepoints.lines(report, "Robbedoes", MASTER_IP, CHILD_HOST, false).stream()
            .map(MovingApps::english).toList();
        assertThat(words).as("step 3: the words").isEqualTo(shape.words == null ? List.of()
            : List.of(MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of(shape.words).withArg("address", name)
                .withArg("server", "Robbedoes").withArg("to", MASTER_IP).withArg("from", CHILD_HOST))));

        // 4. Asked again, as every later settle asks it, nothing changes.
        Map<String, Set<AppMoveRepoints.AddressChange>> again = repointed(asked, name);
        assertThat(recordsOf(owner)).as("step 4: the records stay").containsExactlyInAnyOrderElementsOf(shape.after);
        assertThat(again.get(name).stream().anyMatch(change -> change.repointed)).as("step 4: still repointed")
            .isEqualTo(report.get(name).stream().anyMatch(change -> change.repointed));
    }

    /** What an operation is asked of an app in a move, each a verb of the busy table. */
    enum Verb {
        START, STOP, DEPLOY, BACKUP, DESTROY, DELETE_FOR_GOOD, MOVE, SITE_CHANGE, ADDRESS_ADD, ADDRESS_REMOVE,
        ADDRESS_CERTIFICATE, PATH_REMOVE
    }

    /** Which side of a move the app is on, as its record stores it. */
    enum Side {
        /** The server it leaves: moving away, its destination stored. */
        LEAVING,
        /** The server it lands on: arriving, its source stored, until the landing clears it. */
        ARRIVING
    }

    /** While an app moves, this is refused: a row per operation and side. */
    enum Busy {
        START_LEAVING(Verb.START, Side.LEAVING),
        STOP_LEAVING(Verb.STOP, Side.LEAVING),
        DEPLOY_LEAVING(Verb.DEPLOY, Side.LEAVING),
        BACKUP_LEAVING(Verb.BACKUP, Side.LEAVING),
        DESTROY_LEAVING(Verb.DESTROY, Side.LEAVING),
        DELETE_FOR_GOOD_LEAVING(Verb.DELETE_FOR_GOOD, Side.LEAVING),
        MOVE_LEAVING(Verb.MOVE, Side.LEAVING),
        SITE_CHANGE_LEAVING(Verb.SITE_CHANGE, Side.LEAVING),
        ADDRESS_ADD_LEAVING(Verb.ADDRESS_ADD, Side.LEAVING),
        ADDRESS_REMOVE_LEAVING(Verb.ADDRESS_REMOVE, Side.LEAVING),
        ADDRESS_CERTIFICATE_LEAVING(Verb.ADDRESS_CERTIFICATE, Side.LEAVING),
        PATH_REMOVE_LEAVING(Verb.PATH_REMOVE, Side.LEAVING),
        START_ARRIVING(Verb.START, Side.ARRIVING),
        STOP_ARRIVING(Verb.STOP, Side.ARRIVING),
        DEPLOY_ARRIVING(Verb.DEPLOY, Side.ARRIVING),
        BACKUP_ARRIVING(Verb.BACKUP, Side.ARRIVING),
        DESTROY_ARRIVING(Verb.DESTROY, Side.ARRIVING),
        DELETE_FOR_GOOD_ARRIVING(Verb.DELETE_FOR_GOOD, Side.ARRIVING),
        MOVE_ARRIVING(Verb.MOVE, Side.ARRIVING),
        SITE_CHANGE_ARRIVING(Verb.SITE_CHANGE, Side.ARRIVING),
        ADDRESS_ADD_ARRIVING(Verb.ADDRESS_ADD, Side.ARRIVING),
        ADDRESS_REMOVE_ARRIVING(Verb.ADDRESS_REMOVE, Side.ARRIVING),
        ADDRESS_CERTIFICATE_ARRIVING(Verb.ADDRESS_CERTIFICATE, Side.ARRIVING),
        PATH_REMOVE_ARRIVING(Verb.PATH_REMOVE, Side.ARRIVING);

        final Verb verb;
        final Side side;

        Busy(Verb verb, Side side) {
            this.verb = verb;
            this.side = side;
        }
    }

    /**
     * While an app moves, a person's operation on it, a change of its site and of its addresses are refused in words
     * that say so, on the server it leaves and on the one it lands on alike: the app, its site and its addresses stay
     * as the move carried them.
     */
    @ParameterizedTest
    @EnumSource(Busy.class)
    void whileAnAppMovesEveryChangeOfItIsRefused(Busy busy) throws Exception {
        String name = "busy-" + busy.name().toLowerCase().replace('_', '-');
        MADE.add(name);
        String hostname = name + "." + ZONE;
        String[] made = after("app ", place(ROBBEDOES).ask("moving-app " + name + " " + MASTER_IP + " " + hostname))
            .split(" ");
        String appKey = made[0];
        int appId = Integer.parseInt(appKey);
        Row site = Models.get(SiteModel.class).find().noCache().where(SiteModel.INSTANCE_ID.eq(appId)).first();
        assertThat(site).as("its site").isNotNull();
        int siteId = site.get(SiteModel.ID);

        // 1. The app is in a move, as its record stores it on the side the row names; a start is asked of it stopped,
        //    as a move leaves it.
        if (busy.verb == Verb.START) {
            instanceAsked(InstanceOperations.STOP, appKey);
            assertThat((String) Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(appId))
                .first().get(InstanceModel.STATUS)).as("step 1: stopped").isEqualTo(InstanceModel.STATUS_STOPPED);
        }
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
            .assign(busy.side == Side.LEAVING ? InstanceModel.MOVE_TO : InstanceModel.MOVE_FROM, tokenOf(KUIFJE))
            .assign(InstanceModel.MOVE_TO_NAME, busy.side == Side.LEAVING ? "Kuifje" : (Object) null).updateAll();
        // Written behind the model, so said as a move's own mark says it: a record here is in a move.
        MoveWork.marking();
        if (busy.verb == Verb.PATH_REMOVE) {
            // A protected path of its site, made as the system makes it, which no person's gate meets.
            Row path = Models.get(ProtectedPathModel.class).createEmptyRow();
            path.set(ProtectedPathModel.SITE_ID, siteId);
            path.set(ProtectedPathModel.PATH, "/held");
            path.set(ProtectedPathModel.ACCESS_LIST_ID, MovingApps.guardedList(name + "-path"));
            Models.get(ProtectedPathModel.class).save(path);
        }
        Microcopy expected = busy.side == Side.LEAVING
            ? HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_moving").withArg("name", name)
                .withArg("server", "Kuifje")
            : HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_arriving").withArg("name", name);
        try {
            // 2. Asked as an operator asks it, it is refused in those words.
            assertThat(refusedWhileMoving(busy.verb, appKey, siteId, name)).as("step 2: refused in words")
                .isEqualTo(MovingApps.english(expected));

            // 3. The app, its site and its address are as they were.
            assertThat(Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(appId)).first())
                .as("step 3: the app is still here").isNotNull();
            assertThat(Models.get(SiteDomainModel.class).find().noCache().where(SiteDomainModel.SITE_ID.eq(siteId))
                .all().stream().map(domain -> (String) domain.get(SiteDomainModel.HOSTNAME)).toList())
                .as("step 3: its address alone").containsExactly(hostname);
            assertThat(Models.get(ProtectedPathModel.class).find().noCache()
                .where(ProtectedPathModel.SITE_ID.eq(siteId)).all())
                .as("step 3: its protected paths").hasSize(busy.verb == Verb.PATH_REMOVE ? 1 : 0);
        } finally {
            Models.get(InstanceModel.class).find().withTrashed().where(InstanceModel.ID.eq(appId))
                .assign(InstanceModel.MOVE_TO, (Object) null).assign(InstanceModel.MOVE_TO_NAME, (Object) null)
                .assign(InstanceModel.MOVE_FROM, (Object) null).updateAll();
            Models.get(ProtectedPathModel.class).find().where(ProtectedPathModel.SITE_ID.eq(siteId)).delete();
        }
    }

    /** The system's own work on an app, each a column of the waiting table. */
    enum Work {
        /** A start the system asks (a crash's bring-back, the spam service's app). */
        SYSTEM_START(true),
        /** A start a record schedule's step asks: refused, so the step's run says it did not run. */
        SCHEDULED_START(false),
        /** A deploy the scheduled check of a source asks for a new commit. */
        POLLED_DEPLOY(true),
        /** A restart the system asks (a container following its app's new version, a saved resize). */
        SYSTEM_RESTART(true),
        /** Saved memory and cpu ceilings brought to the workload. */
        CEILINGS(true);

        /** Whether it waits a move out quietly; else it is refused in the move's words. */
        final boolean waits;

        Work(boolean waits) {
            this.waits = waits;
        }
    }

    /** While an app moves, the system's own work waits it out: a row per work and side. */
    enum Waits {
        SYSTEM_START_LEAVING(Work.SYSTEM_START, Side.LEAVING),
        SCHEDULED_START_LEAVING(Work.SCHEDULED_START, Side.LEAVING),
        POLLED_DEPLOY_LEAVING(Work.POLLED_DEPLOY, Side.LEAVING),
        SYSTEM_RESTART_LEAVING(Work.SYSTEM_RESTART, Side.LEAVING),
        CEILINGS_LEAVING(Work.CEILINGS, Side.LEAVING),
        SYSTEM_START_ARRIVING(Work.SYSTEM_START, Side.ARRIVING),
        SCHEDULED_START_ARRIVING(Work.SCHEDULED_START, Side.ARRIVING),
        POLLED_DEPLOY_ARRIVING(Work.POLLED_DEPLOY, Side.ARRIVING),
        SYSTEM_RESTART_ARRIVING(Work.SYSTEM_RESTART, Side.ARRIVING),
        CEILINGS_ARRIVING(Work.CEILINGS, Side.ARRIVING);

        final Work work;
        final Side side;

        Waits(Work work, Side side) {
            this.work = work;
            this.side = side;
        }
    }

    /**
     * The system's own work that meets an app in a move is skipped quietly, on the server it leaves and on the one it
     * lands on alike: nothing is refused, nothing changes on the app, no alert is raised; a schedule's step is refused
     * in the move's words instead, with no alert either, so its run records that it did not run. Once the move ended,
     * the same work runs.
     */
    @ParameterizedTest
    @EnumSource(Waits.class)
    void theSystemsOwnWorkWaitsOutAMove(Waits row) throws Exception {
        String name = "waits-" + row.name().toLowerCase().replace('_', '-');
        MADE.add(name);
        String appKey = after("app ", place(ROBBEDOES).ask("moving-app " + name + " " + MASTER_IP + " " + name + "."
            + ZONE)).split(" ")[0];
        int appId = Integer.parseInt(appKey);
        // 1. The app runs, stopped first for a start, and is in a move on the row's side.
        if (row.work == Work.SYSTEM_START || row.work == Work.SCHEDULED_START) {
            instanceAsked(InstanceOperations.STOP, appKey);
        }
        String before = place(ROBBEDOES).ask("started " + appKey);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
            .assign(row.side == Side.LEAVING ? InstanceModel.MOVE_TO : InstanceModel.MOVE_FROM, tokenOf(KUIFJE))
            .assign(InstanceModel.MOVE_TO_NAME, row.side == Side.LEAVING ? "Kuifje" : (Object) null).updateAll();
        try {
            // 2. The work is asked: it ends without a refusal, or a schedule's in the move's words; the app is as it
            //    was, no alert about it.
            String expected = row.work.waits ? "ran" : MovingApps.english(row.side == Side.LEAVING
                ? HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_moving").withArg("name", name)
                    .withArg("server", "Kuifje")
                : HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_arriving").withArg("name", name));
            assertThat(systemWork(row.work, appId)).as("step 2: how it ended").isEqualTo(expected);
            assertThat(place(ROBBEDOES).ask("started " + appKey)).as("step 2: the app as it was").isEqualTo(before);
            assertThat(Models.get(NotificationInboxModel.class).find().noCache()
                .where(NotificationInboxModel.REPEAT_KEY.like("%" + Alerts.about(InstanceModel.MODEL_ID, appKey)))
                .first()).as("step 2: no alert").isNull();
        } finally {
            Models.get(InstanceModel.class).find().withTrashed().where(InstanceModel.ID.eq(appId))
                .assign(InstanceModel.MOVE_TO, (Object) null).assign(InstanceModel.MOVE_TO_NAME, (Object) null)
                .assign(InstanceModel.MOVE_FROM, (Object) null).updateAll();
        }

        // 3. The move ended: the same work runs, and the app runs.
        assertThat(systemWork(row.work, appId)).as("step 3: how it ended").isEqualTo("ran");
        assertThat(place(ROBBEDOES).ask("started " + appKey)).as("step 3: it ran")
            .startsWith("started " + InstanceModel.STATUS_RUNNING + " ");
    }

    /** @return "ran" once the system did the work the row names to the master's app, else its refusal's words */
    private static String systemWork(Work work, int appId) {
        InstanceService instances = new InstanceService();
        try {
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.INSTANCE_RESIZE, () -> {
                switch (work) {
                    case SYSTEM_START -> instances.start(appId, DeployTrigger.SYSTEM);
                    case SCHEDULED_START -> instances.start(appId, DeployTrigger.SCHEDULE);
                    case POLLED_DEPLOY -> instances.deploy(appId, DeployTrigger.POLL);
                    case SYSTEM_RESTART -> instances.restart(appId, DeployTrigger.SYSTEM);
                    case CEILINGS -> instances.applyCeilings(appId);
                }
            });
            return "ran";
        } catch (DomainRefusal | Violations refused) {
            return wordsOf(refused);
        }
    }

    /**
     * A managed server that does not answer a sync is the link's state, never a failure of the master's background
     * work: two syncs asked of it stamp it failing and say so once, naming the call it did not answer.
     */
    @Test
    void aServerThatDoesNotAnswerASyncIsItsStateNeverAnError() throws Exception {
        UUID silent = plant("lagaffe-sync", "https://lagaffe-sync.cluster.test");
        List<String> lines = new CopyOnWriteArrayList<>();
        LogLines.captureInto(lines);
        try {
            // 1. Its sync is asked twice, as two nudges ask it.
            ClusterRecords.request(silent);
            ClusterRecords.request(silent);
            assertThat(ClusterRecords.awaitAsked(Duration.ofSeconds(60))).as("step 1: answered").isTrue();
            awaitSyncs();
        } finally {
            BlastLog.setLogSink(null);
        }
        try {
            // 2. No background work failed; the server's silence is said once, naming the call.
            assertThat(lines).as("step 2: no failure").noneMatch(line -> line.contains("background work failed"));
            // Said at most once: none when a minute check of it stamped it failing first.
            assertThat(lines.stream().filter(line -> line.contains("lagaffe-sync did not answer a sync")).toList())
                .as("step 2: said once: %s", lines).hasSizeLessThanOrEqualTo(1)
                .allMatch(line -> line.contains("generations call"));
            // 3. The link says it does not answer, as its minute check would.
            assertThat((String) Models.get(LinkedServerModel.class).find().noCache()
                .where(LinkedServerModel.ID.eq(silent)).first().get(LinkedServerModel.LAST_FAILURE))
                .as("step 3: stamped").isNotNull();
        } finally {
            ClusterRecords.forget(silent);
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(silent)).delete();
        }
    }

    /** What a move's order is asked, each a row of the orders table. */
    enum Asked {
        /** A carried call that writes but is no move: no order is made, so nothing can be asked under one. */
        OTHER_WRITE(null),
        /** A ticket for another app than the one the order is for. */
        TICKET_OTHER_APP("move_server_order_other_app"),
        /** A ticket to another server than the one the order is for. */
        TICKET_OTHER_TARGET("move_server_order_other_server"),
        /** A repointing: the master's own work on every settle that ends landed, never bought by an order. */
        REPOINT_UNDER_ORDER("move_server_other_build");

        final String refusal;

        Asked(String refusal) {
            this.refusal = refusal;
        }
    }

    /**
     * The master makes an order only for a carried move, bound to what it knows of it: the app's code, the server it
     * leaves and the one it goes to, and the app's own addresses; a ticket asked under it for anything else, or any
     * other step, is refused in words.
     */
    @ParameterizedTest
    @EnumSource(Asked.class)
    void anOrderBuysOnlyTheMoveItWasMadeFor(Asked asked) throws Exception {
        String name = "ordered-" + asked.name().toLowerCase().replace('_', '-');
        MADE.add(name);
        String hostname = name + "." + ZONE;
        String[] made = after("app ", kuifje.ask("moving-app " + name + " " + KUIFJE_IP + " " + hostname)).split(" ");
        String appKey = made[0];
        String code = made[1];
        settle(kuifje);
        Row link = kuifjeLink();

        // 1. A carried call of the app: a restart makes no order; the move to Robbedoes makes one, bound to the app's
        //    code, to Robbedoes and to the app's address as the master keeps them.
        boolean move = asked != Asked.OTHER_WRITE;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("operation", (move ? InstanceOperations.MOVE_TO_SERVER : InstanceOperations.RESTART).id().toString());
        body.put("subject", appKey);
        body.put("invocation", Uuids.v7().toString());
        body.put("input", Map.of("mode", "form", "values", Map.of(InstanceOperations.TARGET_SERVER.getName(),
            "Robbedoes")));
        AppMoveOrders.Ordered ordered = AppMoveOrders.orderFor(link, new PeerCalls.Call(CarriedOperations.SURFACE,
            body, TenantConduits.operator(), true));
        assertThat(ordered.refusal()).as("step 1: not refused").isNull();
        if (!move) {
            assertThat(ordered.id()).as("step 1: no order for a call that moves nothing").isNull();
            return;
        }
        AppMoveOrders.Order order = AppMoveOrders.of(ordered.id(), String.valueOf((Object) link.get(
            LinkedServerModel.ID)));
        assertThat(order).as("step 1: an order to Kuifje").isNotNull();
        assertThat(order.code()).as("step 1: for the app's code").isEqualTo(code);
        assertThat(order.target().name()).as("step 1: to Robbedoes").isEqualTo("Robbedoes");
        assertThat(order.names()).as("step 1: its addresses").containsExactly(hostname);

        // 2. Asked for anything else, it is refused in words.
        Map<String, Object> step = new LinkedHashMap<>();
        switch (asked) {
            case TICKET_OTHER_APP -> {
                step.put("op", "ticket");
                step.put("code", code + "X");
                step.put("server", "Robbedoes");
            }
            case TICKET_OTHER_TARGET -> {
                step.put("op", "ticket");
                step.put("code", code);
                step.put("server", "Kuifje");
            }
            case REPOINT_UNDER_ORDER -> {
                order.ticketed().set(true);
                step.put("op", "repoint");
                step.put("names", List.of(hostname));
            }
            default -> throw new IllegalStateException("an unknown row " + asked);
        }
        Microcopy words = StoredRefusalWords.read(String.valueOf(AppMoveOrders.asked(order, step).get("refusal")));
        assertThat(words).as("step 2: refused").isNotNull();
        Microcopy expected = HohenheimMicrocopy.INSTANCE_MIGRATE.of(asked.refusal).withArg("code", code)
            .withArg("server", "Robbedoes").withArg("address", "shop." + ZONE);
        assertThat(MovingApps.english(words)).as("step 2: in words").isEqualTo(MovingApps.english(expected));
    }

    /** How a ticket is presented, each a row of the ticket table. */
    enum Presented {
        /** The ticket opened its transfer already. */
        SECOND_USE(403, "spent"),
        /** For another app than the one it was minted for. */
        OTHER_APP(403, "other_app"),
        /** From another server than the one it was minted for. */
        OTHER_SERVER(403, "other_source"),
        /** With a proof not made of the move's keys. */
        WRONG_PROOF(403, "proof"),
        /** Past its life. */
        EXPIRED(401, "expired"),
        /** Without a ticket. */
        MISSING(401, "unknown");

        final int status;
        final String refusal;

        Presented(int status, String refusal) {
            this.status = status;
            this.refusal = refusal;
        }
    }

    /**
     * The master opens a move's transfer only on the single-use ticket it minted for that move, for its app and source
     * server, with a proof of the move's keys, before it expires; every other presentation is refused by name and
     * opens nothing.
     */
    @ParameterizedTest
    @EnumSource(Presented.class)
    void aTicketOpensOneTransferOfItsAppFromItsServerInItsLife(Presented presented) throws Exception {
        // 1. The master mints a ticket for app MV1 from server "source-server", as the master orders a move to it.
        Minted minted = mint("move-ticket-" + presented.name().toLowerCase());
        String ticket = minted.ticket();
        MoveKeys.Derived keys = minted.keys();

        // 2. Presented as the row says, the open is refused by name and opens no transfer.
        String code = presented == Presented.OTHER_APP ? "MV2" : "MV1";
        String from = presented == Presented.OTHER_SERVER ? "another-server" : "source-server";
        Map<String, Object> open = new LinkedHashMap<>();
        open.put("code", code);
        open.put("source", from);
        open.put("size", 1024L);
        open.put("proof", presented == Presented.WRONG_PROOF
            ? MoveKeys.derive(MoveKeys.half().own(), minted.half(), ticket)
                .proof(AppMoveReceiver.openProof(ticket, code, from, 1024L))
            : keys.proof(AppMoveReceiver.openProof(ticket, code, from, 1024L)));
        String credential = presented == Presented.MISSING ? null : ticket;
        HttpResponse<String> first = null;
        try {
            if (presented == Presented.SECOND_USE) {
                first = post(ClusterEndpoints.MOVE_OPEN, credential, open);
                assertThat(first.statusCode()).as("step 2: the first use opens (%s)", first.body()).isEqualTo(200);
            }
            if (presented == Presented.EXPIRED) {
                Now.setOffset(AppMoveReceiver.LIFE.plusMinutes(1));
            }
            HttpResponse<String> refused = post(ClusterEndpoints.MOVE_OPEN, credential, open);
            assertThat(refused.statusCode()).as("step 2: refused (%s)", refused.body()).isEqualTo(presented.status);
            assertThat(refused.body()).as("step 2: by name").contains("\"" + presented.refusal + "\"")
                .doesNotContain("transfer");
        } finally {
            Now.setOffset(Duration.ZERO);
            if (first != null) {
                Matcher transfer = Pattern.compile("\"transfer\"\\s*:\\s*\"([^\"]+)\"").matcher(first.body());
                if (transfer.find()) {
                    post(ClusterEndpoints.MOVE_ABORT, transfer.group(1), Map.of());
                }
            }
        }
    }

    /** A ticket the master minted for app MV1 from "source-server": its text, the target's half and the keys. */
    private record Minted(String ticket, String half, MoveKeys.Derived keys) {
    }

    /** @return a ticket the master minted for app MV1 of that name from server "source-server" */
    private static Minted mint(String name) {
        MoveKeys.Half source = MoveKeys.half();
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("code", "MV1");
        plan.put("name", name);
        plan.put("kind", FakeNativeDaemons.nativeKind().toString());
        plan.put("source", "source-server");
        plan.put("half", source.wire());
        plan.put("settings", Map.of("image", "fake/image"));
        Map<String, Object> minted = AppMoveReceiver.receive(plan, TenantConduits.operator());
        assertThat(minted).as("minted").containsKey("ticket").doesNotContainKey("refusal");
        String ticket = String.valueOf(minted.get("ticket"));
        MoveKeys.Derived keys = MoveKeys.derive(source.own(), String.valueOf(minted.get("half")), ticket);
        assertThat(keys).as("the keys agree").isNotNull();
        return new Minted(ticket, String.valueOf(minted.get("half")), keys);
    }

    /** An endpoint of a move between servers and a body it cannot read, each a row of the malformed table. */
    enum Malformed {
        OPEN_TEXT(ClusterEndpoints.MOVE_OPEN, "not json", 400, "body"),
        OPEN_ARRAY(ClusterEndpoints.MOVE_OPEN, "[1, 2]", 400, "body"),
        OPEN_FIELDS(ClusterEndpoints.MOVE_OPEN, "{\"code\": 5, \"size\": \"big\"}", 400, "body"),
        PART_TEXT(ClusterEndpoints.MOVE_PART, "not json", 400, "body"),
        PART_FIELDS(ClusterEndpoints.MOVE_PART, "{\"offset\": \"x\", \"data\": \"%%\"}", 400, "part"),
        LAND_TEXT(ClusterEndpoints.MOVE_LAND, "not json", 400, "body"),
        /** An ask of how a landing stands reads no body: it says the transfer was never ordered to land. */
        LANDING_TEXT(ClusterEndpoints.MOVE_LANDING, "not json", 200, "open"),
        /** An abort reads no body: it aborts. */
        ABORT_TEXT(ClusterEndpoints.MOVE_ABORT, "not json", 200, null),
        MOVE_TEXT(ClusterEndpoints.MOVE, "not json", 400, null),
        /** Read as a settle of no app this build knows: refused in words, as another build's is. */
        MOVE_FIELDS(ClusterEndpoints.MOVE, "{\"op\": \"settle\", \"code\": 7}", 200, "refusal"),
        /** An op the move endpoint does not declare, under any order: an unknown call, before the order is read. */
        MOVE_NEW_OP(ClusterEndpoints.MOVE, "{\"op\": \"a_newer_op\", \"order\": \"gone\"}", 404,
            LinkCallError.UNKNOWN_CALL.token()),
        /** A known step under an order the master does not hold: answered as an order that is gone, not as unknown. */
        MOVE_GONE(ClusterEndpoints.MOVE, "{\"op\": \"ticket\", \"order\": \"gone\"}", 404,
            LinkCallError.NO_SUCH_ORDER.token()),
        SETTLE_TEXT(ClusterEndpoints.MOVE_SETTLE, "not json", 400, null),
        SETTLE_FIELDS(ClusterEndpoints.MOVE_SETTLE, "{\"code\": 7}", 400, null),
        /** An op this build does not declare: an unknown call, never read as a settle. */
        SETTLE_NEWER_OP(ClusterEndpoints.MOVE_SETTLE, "{\"op\": \"a_newer_op\", \"code\": \"AP1\", \"source\": \"x\"}",
            404, null);

        final Endpoint<?> endpoint;
        final String body;
        final int status;
        final String names;

        Malformed(Endpoint<?> endpoint, String body, int status, String names) {
            this.endpoint = endpoint;
            this.body = body;
            this.status = status;
            this.names = names;
        }
    }

    /**
     * Every endpoint of a move between servers answers a body it cannot read with its clean refusal, never a failure
     * of its own: the transfer endpoints on the server an app lands on, the master's order endpoint and a managed
     * server's settle endpoint.
     */
    @ParameterizedTest
    @EnumSource(Malformed.class)
    void aMoveEndpointRefusesABodyItCannotRead(Malformed row) throws Exception {
        // 1. The credential the endpoint asks: an open transfer's, a ticket, the key a managed server presents its
        //    master (a planted one's) or the master's key to Kuifje.
        Endpoint<?> endpoint = row.endpoint;
        String credential;
        int port = APP.port();
        String transfer = null;
        UUID planted = null;
        if (endpoint == ClusterEndpoints.MOVE) {
            planted = plant("lagaffe-move-" + row.name().toLowerCase(), "https://lagaffe-move.cluster.test");
            credential = SecureTokens.randomToken(32);
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(planted))
                .assign(LinkedServerModel.LINK_KEY_DIGEST, LinkedServers.digestOf(credential)).updateAll();
        } else if (endpoint == ClusterEndpoints.MOVE_SETTLE) {
            credential = String.valueOf((Object) kuifjeLink().get(LinkedServerModel.LINK_KEY));
            port = kuifje.port();
        } else {
            Minted minted = mint("move-malformed-" + row.name().toLowerCase());
            credential = minted.ticket();
            if (endpoint != ClusterEndpoints.MOVE_OPEN) {
                Map<String, Object> open = new LinkedHashMap<>();
                open.put("code", "MV1");
                open.put("source", "source-server");
                open.put("size", 1024L);
                open.put("proof", minted.keys().proof(AppMoveReceiver.openProof(minted.ticket(), "MV1",
                    "source-server", 1024L)));
                HttpResponse<String> opened = post(ClusterEndpoints.MOVE_OPEN, minted.ticket(), open);
                assertThat(opened.statusCode()).as("step 1: opened (%s)", opened.body()).isEqualTo(200);
                Matcher found = Pattern.compile("\"transfer\"\\s*:\\s*\"([^\"]+)\"").matcher(opened.body());
                assertThat(found.find()).as("step 1: its transfer").isTrue();
                transfer = found.group(1);
                credential = transfer;
            }
        }
        try {
            // 2. The body it cannot read is refused cleanly, by name where the endpoint names its refusals.
            HttpResponse<String> answered = postText(port, endpoint, credential, row.body);
            assertThat(answered.statusCode()).as("step 2: %s", answered.body()).isEqualTo(row.status);
            if (row.names != null) {
                assertThat(answered.body()).as("step 2: by name").contains("\"" + row.names + "\"");
            }
        } finally {
            if (transfer != null) {
                post(ClusterEndpoints.MOVE_ABORT, transfer, Map.of());
            }
            if (planted != null) {
                ClusterRecords.forget(planted);
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(planted)).delete();
            }
        }
    }

    /** @return what the master repointed of the name, as a settle reports it */
    private static Map<String, Set<AppMoveRepoints.AddressChange>> repointed(Map<String, Object> asked,
                                                                                    String name) {
        Map<String, Set<AppMoveRepoints.AddressChange>> changes = new LinkedHashMap<>();
        changes.put(name, new LinkedHashSet<>());
        AppMoveRepoints.merge(changes, ExecutionIdentity.supplyDetachedAsSystem(HohenheimSystemPurposes.APP_MOVE_SETTLE,
            () -> AppMoveRepoints.here(asked)));
        return AppMoveRepoints.read(Map.of("addresses", AppMoveRepoints.report(changes)));
    }

    /** Asserts the record of the moved name points at the server, is served, and the master's name server says so. */
    private static void answersAt(int record, String hostname, Server server, String step) throws Exception {
        Row stored = Models.get(DnsRecordModel.class).find().noCache().where(DnsRecordModel.ID.eq(record)).first();
        assertThat((String) stored.get(DnsRecordModel.VALUE)).as("%s: %s repointed; the servers said:\n%s", step,
            hostname, moveLines()).isEqualTo(server.ip());
        assertThat((Object) stored.get(DnsRecordModel.ENABLED)).as("%s: %s still served", step, hostname)
            .isNotEqualTo(Boolean.FALSE);
        assertThat(answered(hostname, Type.A)).as("%s: the master's name server answers %s", step, hostname)
            .containsExactly("A " + server.ip());
    }

    /** @return what the master's name server answers for the name and type, each "TYPE VALUE" */
    private static List<String> answered(String name, int type) throws Exception {
        Message response = new DnsResponder(DnsZoneStore.INSTANCE).respond(Message.newQuery(
            Record.newRecord(Name.fromString(name + "."), type, DClass.IN)));
        return response == null ? List.of() : response.getSection(Section.ANSWER).stream()
            .filter(record -> record.getType() == type)
            .map(record -> Type.string(type) + " " + address(record.rdataToString())).toList();
    }

    /** @return the address in one spelling, whichever spelling it was given in */
    private static String address(String given) {
        try {
            return InetAddress.getByName(given).getHostAddress();
        } catch (UnknownHostException unreadable) {
            throw new IllegalArgumentException(given, unreadable);
        }
    }

    /** @return the records of the owner in the master's zone, each "TYPE VALUE" */
    private static List<String> recordsOf(String owner) {
        return Models.get(DnsRecordModel.class).find().noCache().where(DnsRecordModel.ZONE_ID.eq(zone))
            .where(DnsRecordModel.NAME.eq(owner)).all().stream()
            .map(record -> record.get(DnsRecordModel.TYPE) + " " + record.get(DnsRecordModel.VALUE)).toList();
    }

    /** @return the English words the operator was refused in, doing as the verb says to the app in a move */
    private static String refusedWhileMoving(Verb verb, String appKey, int siteId, String name) throws Exception {
        AccessContext operator = TenantConduits.operator();
        return switch (verb) {
            case START -> refusedIn(() -> instanceAsked(InstanceOperations.START, appKey));
            case STOP -> refusedIn(() -> instanceAsked(InstanceOperations.STOP, appKey));
            case DEPLOY -> unavailableWhileMoving(InstanceOperations.DEPLOY, appKey);
            case BACKUP -> refusedIn(() -> instanceAsked(InstanceOperations.BACKUP, appKey));
            case DESTROY -> unavailableWhileMoving(InstanceOperations.DELETE, appKey);
            case DELETE_FOR_GOOD -> unavailableWhileMoving(InstanceOperations.DESTROY_WITH_DATA, appKey);
            case MOVE -> refusedIn(() -> OperationPipeline.invoke(OperationRequest.of(InstanceOperations.MOVE_TO_SERVER,
                    CmsPlacementSurface.ADMIN_ACTION).caller(operator).subjectKeys(List.of(appKey))
                .form(Map.of(InstanceOperations.TARGET_SERVER.getName(), "Haddock")).invocation(Uuids.v7())).run());
            case SITE_CHANGE -> refusedAsPerson(() -> {
                Row site = Models.get(SiteModel.class).findById(siteId);
                site.set(SiteModel.NAME, name + "-renamed");
                Models.get(SiteModel.class).save(site);
            });
            case ADDRESS_ADD -> refusedAsPerson(() -> {
                Row domain = new Row();
                domain.set(SiteDomainModel.SITE_ID, siteId);
                domain.set(SiteDomainModel.HOSTNAME, "added-" + name + "." + ZONE);
                Models.get(SiteDomainModel.class).save(domain);
            });
            case ADDRESS_REMOVE -> refusedAsPerson(() -> Models.get(SiteDomainModel.class).find()
                .where(SiteDomainModel.SITE_ID.eq(siteId)).delete());
            case ADDRESS_CERTIFICATE -> refusedAsPerson(() -> {
                Row domain = Models.get(SiteDomainModel.class).find().noCache()
                    .where(SiteDomainModel.SITE_ID.eq(siteId)).first();
                domain.set(SiteDomainModel.CERTIFICATE_ID, null);
                Models.get(SiteDomainModel.class).save(domain);
            });
            case PATH_REMOVE -> refusedAsPerson(() -> Models.get(ProtectedPathModel.class).find()
                .where(ProtectedPathModel.SITE_ID.eq(siteId)).delete());
        };
    }

    private static String unavailableWhileMoving(Operation<Row, ?, ?> operation, String appKey) {
        DomainRefusal blocked = assertThrows(DomainRefusal.class, () -> instanceAsked(operation, appKey));
        assertThat(blocked.reason()).isEqualTo(ZenitRefusalReason.OPERATION_UNAVAILABLE);
        assertThat(blocked.externalReceiptKey()).as("the move blocked the call before its claim").isNull();
        return wordsOf(blocked);
    }

    /** @return the run of an operation the operator asks of the master's own app */
    private static Long instanceAsked(Operation<Row, ?, ?> operation, String appKey) {
        return OperationPipeline.invoke(OperationRequest.of(operation, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TenantConduits.operator()).subjectKeys(List.of(appKey)).invocation(Uuids.v7())).run();
    }

    /** @return the English words a write the operator makes was refused in; "written" when it was not */
    private static String refusedAsPerson(Runnable write) {
        AccessContext operator = TenantConduits.operator();
        try {
            ExecutionIdentity.supply(ExecutionIdentity.caller(operator, CallerChannel.of(operator)), () -> {
                write.run();
                return null;
            });
            return "written";
        } catch (DomainRefusal | Violations refused) {
            return wordsOf(refused);
        }
    }

    /** @return the English words of a refusal, "refused" when it carries none */
    private static String wordsOf(RuntimeException refused) {
        Microcopy words = switch (refused) {
            case DomainRefusal domain -> domain.words();
            case Violations violations -> violations.isEmpty() ? null : violations.all().getFirst().message();
            default -> throw refused;
        };
        return words == null ? "refused" : MovingApps.english(words);
    }

    /** @return the server's controller identity, as the master's link knows it */
    private static String tokenOf(Server server) {
        return server == ROBBEDOES ? ControllerIdentity.token()
            : String.valueOf((Object) linkNamed(server.name()).get(LinkedServerModel.REMOTE_TOKEN));
    }

    /** @return the master's link to Kuifje */
    private static Row kuifjeLink() {
        return linkNamed("Kuifje");
    }

    /** @return the master's link to the linked server of that name */
    private static Row linkNamed(String name) {
        return LinkedServers.all().stream().filter(row -> name.equals(row.get(LinkedServerModel.NAME))).findFirst()
            .orElseThrow();
    }

    /** @return the lines of the forked servers' output about moves, for a failed step to name what they said */
    private static String moveLines() {
        return Stream.of(kuifje, haddock).flatMap(fork -> fork.tail().lines()
            .filter(line -> line.contains("MOVE") || line.contains("CLUSTER") || line.contains("BACKUP")
                || line.contains("xception")))
            .collect(Collectors.joining("\n"));
    }
    /** @return the lines of the forked servers' output about moves, codes and certificates */
    private static String codeLines() {
        return Stream.of(kuifje, haddock).flatMap(fork -> fork.tail().lines()
            .filter(line -> line.contains("MOVE") || line.contains("record_code") || line.contains("ACME")
                || line.contains("CertificateStore") || line.contains("xception")))
            .collect(Collectors.joining("\n"));
    }

    /** @return where the server answers the forks' commands: the master in this JVM, a linked server in its fork */
    private static Place place(Server server) {
        if (server == ROBBEDOES) {
            return ForkedHohenheim.Child::answerHere;
        }
        ForkedHohenheim fork = server == KUIFJE ? kuifje : haddock;
        return fork::ask;
    }

    /** @return the id the master's grants name a record of a server by: its own id, or a held record's key */
    private static String subjectOf(Server server, Identifier model, String code) {
        String peer = peerOf(server);
        return peer == null ? Objects.requireNonNull(RecordCodes.keyOfCode(model, code), code)
            : PeerRecords.byCodes(peer, List.of(code)).stream().filter(kept -> kept.model().equals(model)).findFirst()
                .map(kept -> HeldRow.of(peer, kept.key()).subjectKey()).orElseThrow();
    }

    /** @return who holds what on a record by the master's grants, as "person right" */
    private static List<String> rightsOn(Identifier model, String subject) {
        return RecordGrants.listForRecord(model, subject).stream().map(grant -> grant.get(RecordGrantModel.SUBJECT_ID)
            + " " + grant.get(RecordGrantModel.CAPABILITY)).toList();
    }

    /** @return the master's key of what it keeps of the server, null for the master itself */
    private static String peerOf(Server server) {
        return server == ROBBEDOES ? null : ClusterRecords.peerKey(linkNamed(server.name()));
    }

    /** Waits until both linked servers told the master what they hold now. */
    private static void settleLinked() throws Exception {
        settle(kuifje);
        settle(haddock);
    }

    /** @return the run the master starts for a move of Kuifje's app asked as the Move tab asks it */
    private static Long moveAsked(String appKey, String server, AccessContext caller, UUID invocation) {
        return OperationPipeline.invoke(OperationRequest.of(InstanceOperations.MOVE_TO_SERVER,
                CmsPlacementSurface.ADMIN_ACTION).caller(caller).subjectKeys(List.of(peer + "-" + appKey))
            .form(Map.of(InstanceOperations.TARGET_SERVER.getName(), server)).invocation(invocation)).run();
    }

    /**
     * @return the English words a move asked by {@code asked} was refused in, whether at its asking or by its run; the
     *         run's status when it was not refused
     */
    private static String refusedIn(Callable<Long> asked) throws Exception {
        Long runId;
        try {
            runId = asked.call();
        } catch (DomainRefusal | Violations refused) {
            return wordsOf(refused);
        }
        if (runId == null) {
            return "done";
        }
        OperationRun ended = ended(runId);
        if (ended.status() != OperationRunStatus.REFUSED) {
            return ended.status().name();
        }
        return ended.outcome() == null ? "refused" : MovingApps.english(ended.outcome());
    }

    /**
     * @return the master's answer to a JSON body posted to the endpoint on its plain port, with no link key, naming
     *         {@code credential} as a move's transfer calls do (none when null)
     */
    private static HttpResponse<String> post(Endpoint<?> endpoint, String credential, Map<String, Object> body)
            throws Exception {
        return postText(APP.port(), endpoint, credential, Zenit.DRY.toJson(body));
    }

    /** @return the answer to {@code body} posted as JSON to the endpoint on the plain port, as {@link #post} does */
    private static HttpResponse<String> postText(int port, Endpoint<?> endpoint, String credential, String body)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                + endpoint.toUrl())).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (credential != null) {
            request.header("Authorization", "Bearer " + credential);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    /** @return the run once it ended, as its administrator sees it */
    private static OperationRun ended(long runId) throws Exception {
        OperationRun ended = CommittedWrites.awaitValue(OperationRunModel.MODEL_ID, Duration.ofSeconds(90), () -> {
            OperationRun now = OperationRuns.of(runId, TenantConduits.operator());
            return now != null && now.status().isTerminal() ? now : null;
        });
        assertThat(ended).as("the run ended\nKuifje said:\n%s", kuifje.tail()).isNotNull();
        return ended;
    }

    /** @return the master's assistant, connected with a key of its "Hohenheim assistant" preset */
    private static McpHttpSession assistant() {
        McpHostServer server = McpHostServers.routed(HohenheimMcpModule.SERVER_NAME);
        CredentialPresets.Preset preset = server.credentialPreset(TenantConduits.operator());
        assertThat(preset).as("the preset is offered").isNotNull();
        List<String> scopes = ApiKeyService.presetScopes(TenantConduits.operator(), preset);
        return McpHttpSession.open(McpHttpSession.endpoint(APP.port(), HohenheimMcpModule.SERVER_NAME),
            "Authorization", "Bearer " + ApiKeyService.create(TenantConduits.operator(),
                TenantConduits.operatorUser().get(UserModel.ID), "app-move", scopes, null).plaintext());
    }

    /** @return the row of the Move tab's server table for {@code server}, from its opening tag to its end */
    private static String moveRow(String page, String server) {
        int start = page.indexOf("data-move-server=\"" + server + "\"");
        assertThat(start).as("a row for %s", server).isNotNegative();
        int end = page.indexOf("</pl-table-row>", start);
        return page.substring(start, end < 0 ? page.length() : end);
    }

    /** @return the Move tab's servers on the master's page of the address of that key, as its operator opens it */
    @SuppressWarnings("unchecked")
    private static List<MoveServerView> addressMoveRows(String key) {
        PanelResourceCalls.Answer opened = PanelResourceCalls.tab(HohenheimSlugs.ADMIN, HohenheimSlugs.SITES, key,
            HohenheimSlugs.Tab.MIGRATE, TenantConduits.operator());
        assertThat(opened.result()).as("the Move tab of the address %s answers", key).isNotNull();
        return (List<MoveServerView>) ((Map<String, Object>) opened.result().get()).get("servers");
    }

    /** @return the row of the Move tab's servers for {@code server} */
    private static MoveServerView serverRow(List<MoveServerView> rows, Server server) {
        return rows.stream().filter(row -> row.name().equals(server.name())).findFirst()
            .orElseThrow(() -> new AssertionError("no row for " + server.name() + " in " + rows));
    }

    /** @return the English words of a move's outcome saying the address's protected path is guarded on {@code to} */
    private static String guardedWords(String name, Server to, Server from) {
        return MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_path_guarded")
            .withArg("path", "/releases").withArg("site", name).withArg("list", MovingApps.STAFF_LIST)
            .withArg("server", to.name()).withArg("from", from.name()));
    }

    /** @return the English words of a move's outcome saying the internal name the site has on {@code to} */
    private static String slugWords(String site, String before, Server from, String slug, Server to) {
        return MovingApps.english(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_slug_changed")
            .withArg("site", site).withArg("before", before).withArg("from", from.name()).withArg("slug", slug)
            .withArg("server", to.name()));
    }

    /** @return the live address of that name on the fork as a refusal names it: its name and code */
    private static String holderOf(ForkedHohenheim fork, String name) throws Exception {
        String[] held = fork.ask("site-holds " + name).split(" ");
        return name + " (" + held[held.length - 2] + ")";
    }

    /** The run ended refused in {@code key}'s words, in step 2, which asks the other server: nothing stopped yet. */
    private static void slugRefused(String step, OperationRun run, String key, String site, String holder, Server on) {
        assertThat(run.status()).as(step + ": refused").isEqualTo(OperationRunStatus.REFUSED);
        assertThat(MovingApps.english(run.outcome())).as(step + ": in words").isEqualTo(MovingApps.english(
            HohenheimMicrocopy.INSTANCE_MIGRATE.of(key).withArg("site", site).withArg("slug", site)
                .withArg("server", on.name()).withArg("holder", holder)));
        assertThat(run.currentStep()).as(step + ": as the other server is asked, before anything stops").isEqualTo(1);
    }
}
