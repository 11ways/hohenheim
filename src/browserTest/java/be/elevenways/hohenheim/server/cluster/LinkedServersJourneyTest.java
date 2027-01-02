package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.zenit.auth.AuthEndpoints;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimChannels;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimStatsFunctions;
import be.elevenways.hohenheim.app.PutOnlineGroup;
import be.elevenways.hohenheim.cluster.CarriedCallRefusal;
import be.elevenways.hohenheim.cluster.ClusterEndpoints;
import be.elevenways.hohenheim.cluster.JoinRefusal;
import be.elevenways.hohenheim.cluster.LinkCallError;
import be.elevenways.hohenheim.cluster.LinkFailure;
import be.elevenways.hohenheim.cluster.LinkProtocol;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.InstanceTemplateOperations;
import be.elevenways.hohenheim.instance.InstanceVariableLine;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.cms.SystemOperations;
import be.elevenways.hohenheim.model.InstanceLinkModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SshProgramModel;
import be.elevenways.hohenheim.model.SshRecorderModel;
import be.elevenways.hohenheim.model.SshSignInModel;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.backup.BackupManifest;
import be.elevenways.hohenheim.server.cms.AppKindWrites;
import be.elevenways.hohenheim.server.cms.AppStates;
import be.elevenways.hohenheim.server.cms.ClusterAttention;
import be.elevenways.hohenheim.server.cms.DatabaseRecordWrites;
import be.elevenways.hohenheim.server.cms.InstallationCounts;
import be.elevenways.hohenheim.server.cms.InstanceTemplateParts;
import be.elevenways.hohenheim.server.cms.LinkedServerParts;
import be.elevenways.hohenheim.server.cms.PutOnline;
import be.elevenways.hohenheim.server.cms.SiteKindWrites;
import be.elevenways.hohenheim.server.cms.SiteParts;
import be.elevenways.hohenheim.server.cms.SiteWrites;
import be.elevenways.hohenheim.server.cms.SpeedOperations;
import be.elevenways.hohenheim.server.cms.SpeedParts;
import be.elevenways.hohenheim.server.cms.StackOperations;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.files.InstanceSftpRealm;
import be.elevenways.hohenheim.server.files.SiteFiles;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.hohenheim.server.security.SshRecords;
import be.elevenways.hohenheim.server.host.system.SystemHeld;
import be.elevenways.hohenheim.server.host.SshRecording;
import be.elevenways.hohenheim.server.speed.SpeedHeld;
import be.elevenways.hohenheim.server.speed.SpeedKnown;
import be.elevenways.hohenheim.server.speed.SpeedMachines;
import be.elevenways.hohenheim.server.speed.SpeedOutcome;
import be.elevenways.hohenheim.server.speed.SpeedResults;
import be.elevenways.hohenheim.server.speed.SpeedStandIn;
import be.elevenways.hohenheim.server.speed.SpeedStates;
import be.elevenways.constateur.RunSummary;
import be.elevenways.hohenheim.site.SiteOperations;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.hohenheim.test.SecretTraces;
import be.elevenways.hohenheim.test.SftpTestClient;
import be.elevenways.hohenheim.test.HohenheimShown;
import be.elevenways.hohenheim.test.RunWaits;
import be.elevenways.hohenheim.test.TabPresses;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeNativeDaemons;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.MessageResolvers;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpCarriedCalls;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.ai.server.mcp.host.McpScopes;
import be.elevenways.zenit.auth.CapabilityScopes;
import be.elevenways.zenit.auth.model.ApiKeyPrincipal;
import be.elevenways.zenit.auth.model.SshKeyModel;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.SshKeys;
import be.elevenways.zenit.auth.test.TestAccounts;
import be.elevenways.constateur.Disturbance;
import be.elevenways.constateur.Fact;
import be.elevenways.constateur.Family;
import be.elevenways.constateur.Json;
import be.elevenways.constateur.ReferenceTable;
import be.elevenways.constateur.Workload;
import be.elevenways.zenit.browsertest.ShownText;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.cms.common.resource.PlacedCreates;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.server.panel.PlacedCreateWrites;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.channel.ChannelHandler;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormStep;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.edit.SummaryLine;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationResult;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.code.CodeGrantModel;
import be.elevenways.zenit.common.orm.code.CodeGrants;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeKinds;
import be.elevenways.zenit.common.orm.code.RecordCodeModel;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.datasource.context.RemoveFromDatasource;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.migration.FrozenModel;
import be.elevenways.zenit.common.orm.model.GlobalModelHooks;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelHook;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.peer.MasterWord;
import be.elevenways.zenit.common.peer.PeerModelSyncModel;
import be.elevenways.zenit.common.peer.PeerRecordModel;
import be.elevenways.zenit.common.peer.SharedModels;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Accountability;
import be.elevenways.zenit.common.security.AccountabilityOrigin;
import be.elevenways.zenit.common.security.CredentialPresets;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.common.security.SystemPrincipal;
import be.elevenways.zenit.common.security.ZenitPrincipalKind;
import be.elevenways.zenit.common.security.ArgumentMask;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import be.elevenways.zenit.common.task.orm.SystemTaskModel;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.forms.common.render.FormState;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.server.http.RateLimitMiddleware;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.CodeHomes;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.server.peer.PeerCalls;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.peer.RelayedChannels;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.peer.SharedRowsPage;
import be.elevenways.zenit.server.peer.SharedStates;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.sftp.server.SftpVoucher;
import be.elevenways.zenit.test.support.CommittedWrites;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.FakeChannelLink;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.OutboundTlsStub;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.zenit.test.support.TestAccessContexts;
import com.sun.net.httpserver.HttpServer;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.checkerframework.checker.nullness.qual.Nullable;

import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.after;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.awaitSyncs;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.closedPort;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.plant;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.settle;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Two real Hohenheims linked end to end: this JVM's served app is the master Robbedoes, a forked JVM is Kuifje; they
 * join with a one-time code, check each other, alert past the outage grace when one stops and again when it answers,
 * refuse another database at the address, part with and without the other side answering, make one link at a time,
 * undo a join whose confirmation never came on both sides by themselves, and refuse what the one-master rule and the
 * join code forbid; a sweep asks silent servers at the same time. The master keeps its own record of what Kuifje has,
 * its rows read a page at a time over the link. Kuifje takes its code numbers from the master: joining renumbers it,
 * and it makes things from its blocks while the master is silent.
 * AIDEV-NOTE: each side reaches the other the way production does, an https call through its one pinned fetcher:
 * the other's host name is an OutboundFixture TLS stub routed to a TlsRelay in front of the other's plain port. Time
 * is moved (Now.setOffset), never waited for. Alerts are counted at a webhook channel (inline delivery), as
 * SiteOutagesTest counts its own.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class LinkedServersJourneyTest {

    private static final String MASTER_HOST = "robbedoes.cluster.test";
    private static final String CHILD_HOST = "kuifje.cluster.test";
    private static final String CHILD_ADDRESS = "https://" + CHILD_HOST;
    private static final String ALERT_HOST = "cluster-alerts.example.test";

    /** The master's own site, so its numbers run past the ones a fresh Kuifje had. */
    private static final String OWN_SITE = "cluster-codes-own-site";

    /** The master's own site in the journey of carried tool calls. */
    private static final String CARRIED_SITE = "cluster-carried-own-site";

    /** The master's own app, so its dashboard counts one in the journey of carried tool calls. */
    private static final String OWN_APP = "cluster-carried-own-app";

    /** The model of scheduled tasks, whose code kind (TK) came after linked servers held rows of it. */
    private static final String SCHEDULES = SystemTaskModel.MODEL_ID.toString();

    /** The model of task runs, whose code kind (TR) came after linked servers held rows of it. */
    private static final String RUNS = SystemTaskHistoryModel.MODEL_ID.toString();

    /** What the master says once it went on with what a restored Kuifje has. */
    private static final String GONE_ON = "This server now remembers what Kuifje has.";

    /** How a carried call of a relayed link names its stream, as the relay reads it. */
    private static final String STREAM_FIELD = "\"stream\":\"";

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app()
        .withSetting(HohenheimSettings.Cluster.NAME, "Robbedoes")
        .withSetting(ServerSettings.Network.MAIN_URL, "https://" + MASTER_HOST);

    private static final List<String> BODIES = new CopyOnWriteArrayList<>();
    private static HttpServer receiver;
    private static OutboundFixture alerts;
    private static TlsRelay relay;
    private static OutboundTlsStub child;

    @BeforeAll
    static void setUp() throws Exception {
        receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            synchronized (BODIES) {
                BODIES.add(body);
                BODIES.notifyAll();
            }
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        receiver.start();
        int port = receiver.getAddress().getPort();
        alerts = OutboundFixture.route(ALERT_HOST, port);
        Notifications.install(new NotificationDispatcher(Map.of(DeliveryChannel.WEBHOOK,
            List.of(TransportTypes.create("webhook://default", DsnOrigin.OPERATOR))), 1, true));
        NotificationChannelModel channels = Models.get(NotificationChannelModel.class);
        Row channel = channels.createEmptyRow();
        channel.set(NotificationChannelModel.NAME, "cluster-alerts");
        channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_WEBHOOK);
        channel.set(NotificationChannelModel.FORMAT, NotificationChannelModel.FORMAT_GENERIC);
        channel.set(NotificationChannelModel.URL, "http://" + ALERT_HOST + ":" + port + "/hook");
        channel.set(NotificationChannelModel.EVENTS, List.of());
        channels.save(channel);

        // The master's calls to Kuifje: its name over TLS, relayed to whichever child listens now (none yet).
        relay = TlsRelay.open();
        child = OutboundFixture.routeTls(CHILD_HOST, relay.port());
        relay.start(child.serverContext(), closedPort());
    }

    @AfterAll
    static void tearDown() throws Exception {
        Now.setOffset(Duration.ZERO);
        if (child != null) {
            child.close();
        }
        if (relay != null) {
            relay.close();
        }
        Notifications.install(null);
        if (alerts != null) {
            alerts.close();
        }
        if (receiver != null) {
            receiver.stop(0);
        }
        HardDeletes.where(Models.get(NotificationChannelModel.class),
            NotificationChannelModel.NAME.eq("cluster-alerts"));
        HardDeletes.where(Models.get(SiteModel.class), SiteModel.NAME.in(List.of(OWN_SITE, CARRIED_SITE)));
        HardDeletes.where(Models.get(InstanceModel.class), InstanceModel.NAME.eq(OWN_APP));
        forgetLinks();
    }

    /**
     * Forgets every link this master holds and what it kept of each.
     *
     * AIDEV-NOTE: a journey that links Kuifje parts with it as one of its steps; a journey red before that step left
     * its link behind, and the next journey's add was refused linked_server_name_taken (2026-12-01), so each journey
     * linking Kuifje forgets what is left in its finally, as the class does at its end.
     */
    private static void forgetLinks() {
        awaitSyncs();
        for (Row linked : Models.get(LinkedServerModel.class).find().all()) {
            ClusterRecords.forget(linked.get(LinkedServerModel.ID));
        }
        Models.get(LinkedServerModel.class).find().delete();
    }

    /**
     * The master keeps its own record of everything Kuifje has: it takes it all in at the add, hears of every change
     * on Kuifje at once, keeps it while Kuifje is silent, notices once that Kuifje's database was put back to an
     * earlier state and applies nothing then, forgets it with the link, and hands Kuifje's rows to nobody but its
     * master.
     */
    @Test
    void theMasterRemembersWhatALinkedServerHas(@TempDir Path directory, TestReporter reporter) throws Exception {
        Path kuifjeDb = directory.resolve("kuifje.db");
        ForkedHohenheim kuifje = boot(directory, kuifjeDb, true, reporter);
        relay.retarget(kuifje.port());
        try {
            // 1. Kuifje holds a site before it is linked, and the join card counts every coded thing there as
            //    getting a new code; the master has a site of its own. The add takes in everything Kuifje has, in the
            //    background, and the kept counts per kind equal Kuifje's own; the list's Sites column is Kuifje's own
            //    count.
            String early = after("site ", kuifje.ask("site early-site"));
            String earlyCode = after("code ", kuifje.ask("code " + SiteModel.MODEL_ID + " " + early));
            assertThat(Integer.parseInt(after("renumbers ", kuifje.ask("renumbers"))))
                .as("step 1: the join card counts every coded thing on Kuifje").isEqualTo(codesOf(kuifje).size());
            String ownSite = masterSite(OWN_SITE);
            add(codeOf(kuifje.ask("offer")));
            awaitSyncs();
            Row server = only();
            String peer = ClusterRecords.peerKey(server);
            String masterKey = server.get(LinkedServerModel.LINK_KEY);
            String own = kuifje.ask("counts");
            assertThat(kept(peer)).as("step 1: the master keeps what Kuifje has, kind by kind").isEqualTo(own);
            assertThat(PeerRecords.read(peer, SiteModel.MODEL_ID, early)).as("step 1: the site made before the link")
                .isNotNull();
            assertThat((Object) server.get(LinkedServerModel.IN_STEP_SINCE)).as("step 1: in step").isNotNull();
            assertThat((Integer) server.get(LinkedServerModel.SITES)).as("step 1: Kuifje's own count of sites")
                .isEqualTo(Integer.parseInt(countOf(own, SiteModel.MODEL_ID)));

            // 1b. The join renumbered Kuifje: its site has a new code and the old one still names it there. No
            //     current code of Kuifje is one of the master's, and the master answers that each of Kuifje's lives
            //     on Kuifje and its own site here.
            String renamed = after("code ", kuifje.ask("code " + SiteModel.MODEL_ID + " " + early));
            assertThat(renamed).as("step 1b: the site has a new code").isNotEqualTo(earlyCode).startsWith("S");
            assertThat(kuifje.ask("key-of " + SiteModel.MODEL_ID + " " + earlyCode))
                .as("step 1b: the old code still names it on Kuifje").isEqualTo("key " + early);
            List<String> kuifjeCodes = codesOf(kuifje);
            assertThat(kuifjeCodes).as("step 1b: Kuifje's codes and the master's are disjoint").contains(renamed)
                .doesNotContainAnyElementsOf(masterCodes());
            for (String each : kuifjeCodes) {
                assertThat(CodeHomes.peerOf(each)).as("step 1b: %s lives on Kuifje", each).isEqualTo(peer);
            }
            String ownCode = RecordCodes.codeUnjudged(SiteModel.MODEL_ID, ownSite);
            assertThat(ownCode).as("step 1b: the master's site has a code").isNotNull();
            assertThat(CodeHomes.peerOf(ownCode)).as("step 1b: the master's own site lives here").isNull();

            // 2. A site made on Kuifje through its real operation is known here at once: Kuifje nudges, the master
            //    syncs; nobody runs the minute check.
            String made = after("site ", kuifje.ask("site later-site"));
            settle(kuifje);
            PeerRecords.KeptRecord kept = PeerRecords.read(peer, SiteModel.MODEL_ID, made);
            assertThat(kept).as("step 2: the new site is kept").isNotNull();
            assertThat(kept.title()).as("step 2: under its name").isEqualTo("later-site");
            //    Beside the record, the master holds the state Kuifje tells of each of its apps and of each site of
            //    its own, told at once too: the new site under its name, with the verdict Kuifje's own list leads with.
            Map<String, Object> told = toldState(peer, "website-" + made);
            assertThat(told).as("step 2: the master holds the new site's state").isNotNull();
            assertThat(told.get("name")).as("step 2: under its name").isEqualTo("later-site");
            assertThat(told.get("source")).as("step 2: a website").isEqualTo("website");
            assertThat(((Map<?, ?>) told.get("health")).get("tone")).as("step 2: with Kuifje's verdict").isNotNull();
            //    A site of its own is an address, never an app (board FO137): the master's Apps list leaves it out,
            //    and its Sites list draws it from that state, its copy revived from the state's typed wire: a row
            //    under Kuifje's name in the Server column that exists now a server is linked, opening the master's
            //    own page of it; the Server filter offers both servers.
            assertThat(titled(masterApps("later-site"), "later-site")).as("step 2: no row of the Apps list").isNull();
            String listed = masterList(HohenheimSlugs.SITES, "later-site");
            assertThat(listed).as("step 2: the master's Sites list names the server")
                .contains("data-column=\"server\"").contains("\"filter.server\"");
            String laterRow = rowOf(listed, "later-site");
            String heldPage = "/admin/" + HohenheimSlugs.SITES + "/" + peer + "-" + made + "/page/"
                + RecordOverview.SLUG;
            assertThat(laterRow).as("step 2: the row names Kuifje").contains("Kuifje");
            assertThat(laterRow).as("step 2: a linked server's row opens its site's own page here").contains(heldPage);
            assertThat(titled(listed, OWN_SITE)).as("step 2: the search narrows the list to Kuifje's site").isNull();
            assertThat(titled(masterList(HohenheimSlugs.SITES, OWN_SITE), OWN_SITE))
                .as("step 2: the master's own site beside it").isNotNull();
            //    That page, the page a website of the master's opens, is drawn from what Kuifje told: Kuifje's app
            //    under its name, its server named, never the master's own app of that number; its band names, from the
            //    site's own tabs, those that show what runs on Kuifje and are not offered yet, and no other (its
            //    Addresses tab is offered: step 2b, and so are the redirects Kuifje keeps of it); its switch is offered,
            //    as it runs where the site lives (2b).
            HttpResponse<String> typed = asAdministrator(heldPage);
            assertThat(typed.statusCode()).as("step 2: the master's page of Kuifje's app").isEqualTo(200);
            assertThat(typed.body()).as("step 2: Kuifje's app, by Kuifje's facts").contains("later-site")
                .contains("Kuifje").doesNotContain(OWN_SITE)
                .contains("Protection, Traffic, Access log, " + english(CmsMicrocopy.of("revisions"))
                    + " and History wait");
            assertThat(pagesLinked(typed.body(), "/admin/" + HohenheimSlugs.SITES + "/" + peer + "-" + made))
                .as("step 2: the overview, the Addresses tab, the kept redirects, the Move tab and who may do what,"
                    + " no other").containsExactlyInAnyOrder(RecordOverview.SLUG, SiteParts.DOMAINS_TAB,
                    HohenheimSlugs.REDIRECTS, HohenheimSlugs.Tab.MIGRATE, AuthEndpoints.RECORD_ACCESS_SLUG);
            assertThat(asAdministrator("/admin/" + HohenheimSlugs.SITES + "/" + peer + "-" + made).statusCode())
                .as("step 2: the master serves no form of Kuifje's site").isEqualTo(404);
            //    Its state settles: with nothing changed on Kuifje, two reads answer the same generations, so a
            //    transfer is never retried for a fact that moves by itself (a countdown, a "since").
            assertThat(bodyOf(LinkCalls.generations(CHILD_ADDRESS, masterKey)))
                .as("step 2: the state's generation stays while nothing moves")
                .isEqualTo(bodyOf(LinkCalls.generations(CHILD_ADDRESS, masterKey)));

            // 2b. The master's Sites, Addresses and Certificates lists draw Kuifje's beside its own, by the master's own
            //     cells from Kuifje's record and the state Kuifje told: each under Kuifje's name in the Server column,
            //     offering no selection box; a site's row opens its page here (step 2), an address or certificate
            //     opens nothing; the master's own site stands beside them.
            String laterAddress = after("address ", kuifje.ask("address " + made + " later.kuifje.test"));
            String cert = after("certificate ", kuifje.ask("certificate later-cert later.kuifje.test"));
            settle(kuifje);
            String sites = masterList(HohenheimSlugs.SITES, "later-site");
            assertThat(rowOf(sites, "name", "later-site")).as("step 2b: Kuifje's site, its address from its record")
                .contains("Kuifje").contains("later.kuifje.test").contains("data-column=\"tls\"")
                .doesNotContain("pl-table-select-row").contains(heldPage);
            assertThat(sites).as("step 2b: the Sites list names the servers").contains("\"filter.server\"");
            assertThat(titled(masterList(HohenheimSlugs.SITES, OWN_SITE), "name", OWN_SITE))
                .as("step 2b: the master's own site beside it").isNotNull();
            assertThat(rowOf(masterList(HohenheimSlugs.DOMAINS, "later.kuifje.test"), "hostname", "later.kuifje.test"))
                .as("step 2b: Kuifje's address, the app it serves named from Kuifje's record, its reach as told")
                .contains("Kuifje").contains("later-site").contains("data-state=")
                .doesNotContain("pl-table-select-row").doesNotContainPattern("href=\"[^\"]");
            //     A site's own Addresses tab lists that site's addresses only, so it has no Server column or filter,
            //     though the address list it is drawn from has them for an administrator while a server is linked.
            Row ownDomain = Models.get(SiteDomainModel.class).createEmptyRow();
            ownDomain.set(SiteDomainModel.SITE_ID, Integer.parseInt(ownSite));
            ownDomain.set(SiteDomainModel.HOSTNAME, "own.robbedoes.test");
            ownDomain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
            ownDomain.set(SiteDomainModel.FORCE_SSL, false);
            //     The master's own write of a shared kind costs no read of the links: a server with no master nudges
            //     nobody, so a nudge of a write in the background never lands in a list's count (step 3).
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(PeerRecordModel.class)
                .getResolvedDatasource());
            DatasourceProbe.Statements ownWrite = probe.statementsOf(() -> {
                Models.get(SiteDomainModel.class).save(ownDomain);
                assertThat(ClusterNudge.awaitIdle(Duration.ofSeconds(20))).as("step 2b: the nudge settled").isTrue();
            });
            assertThat(ownWrite.executedNaming("linked_servers"))
                .as("step 2b: the master's own write reads no link: %s", naming(ownWrite, "linked_servers")).isZero();
            HttpResponse<String> addressesTab = asAdministrator("/admin/" + HohenheimSlugs.SITES + "/" + ownSite
                + "/page/" + SiteParts.DOMAINS_TAB);
            assertThat(addressesTab.statusCode()).as("step 2b: the master's own site's Addresses tab").isEqualTo(200);
            assertThat(addressesTab.body()).as("step 2b: the tab lists the site's address, no server's")
                .contains("own.robbedoes.test").doesNotContain("later.kuifje.test")
                .doesNotContain("data-column=\"server\"").doesNotContain("\"filter.server\"");
            //     Kuifje's site's Addresses tab on the master lists the addresses Kuifje keeps of that site, drawn as
            //     the address list draws them, never the master's own of a site of that number; it offers no add, edit
            //     or remove.
            String heldTab = "/admin/" + HohenheimSlugs.SITES + "/" + peer + "-" + made + "/page/"
                + SiteParts.DOMAINS_TAB;
            HttpResponse<String> heldAddresses = asAdministrator(heldTab);
            assertThat(heldAddresses.statusCode()).as("step 2b: Kuifje's site's Addresses tab").isEqualTo(200);
            assertThat(rowOf(heldAddresses.body(), "hostname", "later.kuifje.test"))
                .as("step 2b: Kuifje's address of that site, its reach as told").contains("data-state=")
                .doesNotContain("pl-table-select-row").doesNotContainPattern("href=\"[^\"]");
            assertThat(heldAddresses.body()).as("step 2b: none of the master's own")
                .doesNotContain("own.robbedoes.test").doesNotContain("data-column=\"server\"")
                .doesNotContain("/" + HohenheimSlugs.DOMAINS + "/create");
            //     Enable pressed on that page switches Kuifje's site on ON Kuifje, and Disable switches it off again,
            //     each judged there; the master's record follows.
            assertThat(typed.body()).as("step 2b: the site's switch is offered").contains("enable_site");
            assertThat(pressOnPage(HohenheimSlugs.SITES, SiteOperations.ENABLE, peer + "-" + made))
                .as("step 2b: the page's Enable answered").isNotNull();
            assertThat(kuifje.ask("site-enabled " + made)).as("step 2b: switched on on Kuifje")
                .isEqualTo("enabled true");
            settle(kuifje);
            assertThat(pressOnPage(HohenheimSlugs.SITES, SiteOperations.DISABLE, peer + "-" + made))
                .as("step 2b: the page's Disable answered").isNotNull();
            assertThat(kuifje.ask("site-enabled " + made)).as("step 2b: switched off on Kuifje")
                .isEqualTo("enabled false");
            settle(kuifje);
            assertThat(rowOf(masterList(HohenheimSlugs.CERTIFICATES, "later-cert"), "nice_name", "later-cert"))
                .as("step 2b: Kuifje's certificate, failing as Kuifje told it").contains("Kuifje")
                .contains("data-state=\"renewal_failing\"").doesNotContain("pl-table-select-row")
                .doesNotContainPattern("href=\"[^\"]");
            //    A certificate renewed on Kuifje is no shared-model write, and still reaches the master's list at once.
            assertThat(kuifje.ask("renewed " + cert)).isEqualTo("ok");
            settle(kuifje);
            assertThat(rowOf(masterList(HohenheimSlugs.CERTIFICATES, "later-cert"), "nice_name", "later-cert"))
                .as("step 2b: the renewal reached the master's list").contains("Kuifje")
                .doesNotContain("renewal_failing");

            // 3. A change and a removal there are followed; the trashed site's address, which is never trashed itself,
            //    leaves with it, as Kuifje's own Addresses list no longer shows it.
            assertThat(kuifje.ask("describe " + made + " described-on-kuifje")).isEqualTo("ok");
            settle(kuifje);
            assertThat(PeerRecords.read(peer, SiteModel.MODEL_ID, made).document())
                .as("step 3: the change is kept").contains("described-on-kuifje");
            assertThat(kuifje.ask("unsite " + made)).startsWith("unsite ");
            settle(kuifje);
            assertThat(PeerRecords.read(peer, SiteModel.MODEL_ID, made)).as("step 3: the removal is followed").isNull();
            assertThat(toldState(peer, "website-" + made)).as("step 3: its app's state went with it").isNull();
            assertThat(PeerRecords.read(peer, SiteDomainModel.MODEL_ID, laterAddress))
                .as("step 3: and its address with it").isNull();
            assertThat(titled(masterList(HohenheimSlugs.SITES, "later-site"), "later-site"))
                .as("step 3: and its row left the Sites list at once").isNull();
            assertThat(kept(peer)).as("step 3: in step again").isEqualTo(kuifje.ask("counts"));

            //    The master's statements per sync stay flat as Kuifje's rows grow: one site or six, in one commit.
            ForkedHohenheim writer = kuifje;
            DatasourceProbe.Statements one = probe.statementsOf(() -> grow(writer, "sites 1"));
            DatasourceProbe.Statements six = probe.statementsOf(() -> grow(writer, "sites 6"));
            for (String table : List.of(PeerRecordModel.TABLE, PeerModelSyncModel.TABLE)) {
                assertThat(six.executedNaming(table)).as("step 3: statements on %s for six sites as for one", table)
                    .isEqualTo(one.executedNaming(table)).isPositive();
            }
            //    The master's Apps list reads the same statements on the kept records and the links for one of
            //    Kuifje's apps as for thirty-four, and with one linked server as with three.
            grow(writer, "apps 1");
            DatasourceProbe.Statements fewApps = quietStatements(probe, () -> masterApps("app"));
            grow(writer, "apps 33");
            DatasourceProbe.Statements manyApps = quietStatements(probe, () -> masterApps("app"));
            //    Two more linked servers, one of them having told a state this build cannot read: that app stays
            //    listed, saying so, never left out.
            List<UUID> planted = new ArrayList<>();
            DatasourceProbe.Statements threeServers;
            String unreadable;
            try {
                planted.add(plant("gaston", "https://gaston.cluster.test"));
                planted.add(plant("lagaffe", "https://lagaffe.cluster.test"));
                keepState(String.valueOf(planted.getFirst()), "website-1", "gaston-site",
                    "{\"source\":\"from-a-newer-build\"}");
                threeServers = quietStatements(probe, () -> masterApps("app"));
                unreadable = rowOf(masterApps("gaston-site"), "gaston-site");
            } finally {
                Models.get(PeerRecordModel.class).find().where(PeerRecordModel.PEER.in(
                    planted.stream().map(String::valueOf).toList())).delete();
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.in(planted)).delete();
            }
            assertThat(unreadable).as("step 3: an unreadable state is listed under its server, saying so")
                .contains("gaston").contains("This server cannot read what gaston told of this app");
            for (String table : List.of(PeerRecordModel.TABLE, "linked_servers")) {
                assertThat(manyApps.executedNaming(table))
                    .as("step 3: the list's reads on %s stay flat: %s, where few read %s", table,
                        naming(manyApps, table), naming(fewApps, table))
                    .isEqualTo(fewApps.executedNaming(table)).isPositive();
                assertThat(threeServers.executedNaming(table))
                    .as("step 3: %s read as often for three servers: %s, where one server read %s", table,
                        naming(threeServers, table), naming(fewApps, table))
                    .isEqualTo(fewApps.executedNaming(table));
            }
            //    The Sites, Addresses and Certificates lists read the same statements on the kept records and the
            //    links for one of Kuifje's sites, addresses and certificates as for forty, and with three servers.
            List<String> lists = List.of(HohenheimSlugs.SITES, HohenheimSlugs.DOMAINS, HohenheimSlugs.CERTIFICATES);
            assertThat(kuifje.ask("estate 1")).isEqualTo("ok");
            settle(kuifje);
            Map<String, DatasourceProbe.Statements> fewThings = new LinkedHashMap<>();
            for (String list : lists) {
                fewThings.put(list, quietStatements(probe, () -> masterList(list, "estate")));
            }
            assertThat(kuifje.ask("estate 39")).isEqualTo("ok");
            settle(kuifje);
            Map<String, DatasourceProbe.Statements> manyThings = new LinkedHashMap<>();
            for (String list : lists) {
                manyThings.put(list, quietStatements(probe, () -> masterList(list, "estate")));
            }
            Map<String, DatasourceProbe.Statements> threeServersThings = new LinkedHashMap<>();
            List<UUID> plantedAgain = new ArrayList<>();
            try {
                plantedAgain.add(plant("gaston", "https://gaston.cluster.test"));
                plantedAgain.add(plant("lagaffe", "https://lagaffe.cluster.test"));
                for (String list : lists) {
                    threeServersThings.put(list, quietStatements(probe, () -> masterList(list, "estate")));
                }
            } finally {
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.in(plantedAgain)).delete();
            }
            for (String list : lists) {
                for (String table : List.of(PeerRecordModel.TABLE, "linked_servers")) {
                    assertThat(manyThings.get(list).executedNaming(table))
                        .as("step 3: the %s list's reads on %s stay flat as rows grow: %s, where few read %s", list,
                            table, naming(manyThings.get(list), table), naming(fewThings.get(list), table))
                        .isEqualTo(fewThings.get(list).executedNaming(table)).isPositive();
                    assertThat(threeServersThings.get(list).executedNaming(table))
                        .as("step 3: the %s list reads %s as often for three servers: %s, where one server read %s",
                            list, table, naming(threeServersThings.get(list), table),
                            naming(fewThings.get(list), table))
                        .isEqualTo(fewThings.get(list).executedNaming(table));
                }
            }

            //    The wire pages: Kuifje's sites read three at a time through the master's own wire come over more
            //    than one page, each once, exactly the sites the master keeps.
            LinkWire wire = new LinkWire(CHILD_ADDRESS, masterKey);
            List<String> paged = new ArrayList<>();
            int pages = 0;
            String cursor = null;
            do {
                SharedRowsPage page = wire.rows(SiteModel.MODEL_ID, cursor, 3);
                page.rows().forEach(row -> paged.add(row.key()));
                cursor = page.next();
                pages++;
            } while (cursor != null && pages < 100);
            assertThat(cursor).as("step 3: the pages end").isNull();
            assertThat(pages).as("step 3: more than one page").isGreaterThan(1);
            assertThat(paged).as("step 3: every site once, the ones the master keeps").doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(keptKeys(peer, SiteModel.MODEL_ID));

            // 4. A secret value of an app variable stays on Kuifje: the master keeps the variable, never its value,
            //    neither in its record nor in its table.
            String secret = "kept-secret-" + SecureTokens.randomToken(8);
            String variable = after("variable ", kuifje.ask("secret " + secret));
            settle(kuifje);
            String keptVariable = PeerRecords.read(peer, InstanceVariableModel.MODEL_ID, variable).document();
            assertThat(keptVariable).as("step 4: the variable is kept").contains("KEPT_SECRET");
            assertThat(keptVariable.contains(secret)).as("step 4: its value is not").isFalse();
            assertThat(storedDocument(peer, InstanceVariableModel.MODEL_ID, variable).contains(secret))
                .as("step 4: nor in the master's table").isFalse();

            // 4a. An app link made on Kuifje is kept with what a person declared: the two apps and the ports.
            String reaching = after("app ", kuifje.ask("app link-reaching")).split(" ")[0];
            String reached = after("app ", kuifje.ask("app link-reached")).split(" ")[0];
            String link = after("link ", kuifje.ask("app-link " + reaching + " " + reached + " 53/udp"));
            settle(kuifje);
            assertThat(PeerRecords.read(peer, InstanceLinkModel.MODEL_ID, link).document().replace("\\/", "/"))
                .as("step 4a: the link is kept with its apps and ports").contains("\"instance_id\":" + reaching)
                .contains("\"target_instance_id\":" + reached).contains("\"ports\":\"53/udp\"");
            assertThat(kept(peer)).as("step 4a: in step").isEqualTo(kuifje.ask("counts"));

            // 4b. The master stops answering Kuifje: an app made there still gets a code, from a block the master
            //     granted it at the join; the master names Kuifje as where that code lives.
            assertThat(kuifje.ask("cut")).isEqualTo("ok");
            String appCode = after("app ", kuifje.ask("app offline-app")).split(" ")[1];
            assertThat(appCode).as("step 4b: the app has a code").startsWith("AP");
            assertThat(CodeHomes.peerOf(appCode)).as("step 4b: its number lies in Kuifje's blocks").isEqualTo(peer);

            // 4c. With its sites' numbers used up and the master still silent, a new site is refused in the declared
            //     words, and nothing is written.
            long left = Long.parseLong(after("left ", kuifje.ask("left S")));
            assertThat(left).as("step 4c: numbers left before").isPositive();
            assertThat(kuifje.ask("sites " + left)).isEqualTo("ok");
            String full = kuifje.ask("counts");
            assertThat(kuifje.ask("sites 1")).as("step 4c: refused in words").isEqualTo("refused No numbers are left"
                + " for new sites; this server gets more from its master when that answers.");
            assertThat(kuifje.ask("counts")).as("step 4c: nothing written").isEqualTo(full);

            // 4d. The master answers again: Kuifje's minute check brings a new block, granted as asked for with
            //     Kuifje's key and not from a browser, and a site is made.
            assertThat(kuifje.ask("mend")).isEqualTo("ok");
            assertThat(originsOf(CodeGrantModel.MODEL_ID, kuifje, "probe", "rows Robbedoes|managed_by|reachable|"))
                .as("step 4d: the grant's origin").containsOnly(AccountabilityOrigin.API.token());
            assertThat(kuifje.ask("left S")).as("step 4d: a new block").isNotEqualTo("left 0");
            after("site ", kuifje.ask("site after-the-block"));
            settle(kuifje);

            // 4e. (2026-12-02) Kuifje gains two kinds of record code after it holds rows of them: with its master
            //     silent, its schedules and their runs lose their codes and their blocks, as rows a server wrote
            //     before a framework change gave those kinds codes (TK, TR) and before its master granted it any.
            assertThat(kuifje.ask("cut")).isEqualTo("ok");
            assertThat(kuifje.ask("uncode " + SCHEDULES + " TK")).as("step 4e: its schedules had codes")
                .doesNotStartWith("uncoded 0 ");
            assertThat(kuifje.ask("uncode " + RUNS + " TR")).as("step 4e: they lose their runs' too")
                .doesNotStartWith("uncoded 0 ");

            // 5. Kuifje is down: everything kept stays, and so do its counts.
            String keptBefore = kept(peer);
            Integer sitesBefore = only().get(LinkedServerModel.SITES);
            kuifje.close();
            LinkedServers.sweep();
            awaitSyncs();
            assertThat(stateOf(only())).as("step 5: Kuifje does not answer").isEqualTo(LinkState.NOT_ANSWERING);
            assertThat(kept(peer)).as("step 5: everything kept stays").isEqualTo(keptBefore);
            assertThat((Integer) only().get(LinkedServerModel.SITES)).as("step 5: its count stays")
                .isEqualTo(sitesBefore);
            assertThat(toldState(peer, "website-" + early)).as("step 5: the state Kuifje last told stays")
                .isNotNull();
            //    The master's list keeps Kuifje's apps as Kuifje had them, receding: no state glyph, and the notice
            //    saying Kuifje does not answer and since when (the row's own HTTPS cell, which said when it was last
            //    seen, is offered in the column picker since board FO137 draws no HTTPS column).
            String silentList = masterApps("offline-app");
            String silentRow = rowOf(silentList, "offline-app");
            assertThat(silentRow).as("step 5: the silent server's row recedes").contains(" inactive")
                .doesNotContain("pl-state-glyph");
            assertThat(silentList).as("step 5: the notice says so").contains("Kuifje does not answer since")
                .contains("Its apps are shown as it had them when it last answered.");
            //    The browser draws the Server filter from the page's data: Kuifje's choice carries the board's words
            //    for a silent server ("Kuifje, does not answer"), counted.
            assertThat(silentList).as("step 5: the Server filter names the silent server as the board does")
                .containsPattern("\"filter\\.server\",\\$\\d+:\\[[^\\]]*\"server_silent_option\"");
            //    The Sites and Certificates lists keep Kuifje's as Kuifje had them, receding the same way, under the
            //    notice saying so in their own words.
            String silentSites = masterList(HohenheimSlugs.SITES, "early-site");
            assertThat(rowOf(silentSites, "name", "early-site")).as("step 5: Kuifje's site recedes")
                .contains(" inactive").contains("Last seen").doesNotContain("pl-state-glyph");
            assertThat(silentSites).as("step 5: the Sites notice").contains("Kuifje does not answer since")
                .contains("Its sites are shown as it had them when it last answered.");
            String silentCertificates = masterList(HohenheimSlugs.CERTIFICATES, "later-cert");
            assertThat(rowOf(silentCertificates, "nice_name", "later-cert")).as("step 5: Kuifje's certificate recedes")
                .contains(" inactive").contains("Last seen");
            assertThat(silentCertificates).as("step 5: the Certificates notice")
                .contains("Its certificates are shown as it had them when it last answered.");

            // 5b. Kuifje starts over those rows, its master still silent: it starts and its task runtime with it; a
            //     schedule that fires meanwhile writes its run, uncoded. Its log says each by its event. Its master
            //     answers again, the next exchange brings the blocks, and the rows have their codes with no restart.
            //     A boot slot inside the boot claim window of Kuifje's last start (TaskSettings
            //     .BOOT_CLAIM_WINDOW_SECONDS, five minutes) is refused its claim, as that start's run stands for it,
            //     and writes none; the fire that writes one comes ten minutes later. The clock goes back before the
            //     master answers.
            //     AIDEV-TODO: the rows read uncoded in words in a tool answer and a list is not asserted: Kuifje's
            //     tools list no task_schedule or task_run kind (its list kinds are permission and spam_*), and the
            //     framework's list and read write "?" for a row without a code (zenit-ai McpAnswers).
            kuifje = boot(directory, kuifjeDb, false, reporter, true);
            assertThat(kuifje.ask("tasks")).as("step 5b: THE ASSERTION, it started, its task runtime too")
                .isEqualTo("tasks true");
            assertThat(kuifje.ask("uncoded " + SCHEDULES)).as("step 5b: its schedules wait for their codes")
                .doesNotStartWith("uncoded 0 ");
            assertThat(kuifje.ask("runs-datasource")).as("step 5b: its runs live where its codes are numbered")
                .startsWith("runs-datasource true ");
            String shared = kuifje.ask("fire hohenheim:check_foreign_keys");
            reporter.publishEntry("step5b.sharedFire", shared);
            reporter.publishEntry("step5b.sharedRunCodes",
                kuifje.ask("record-codes " + RUNS + " " + shared.split(" ")[1]));
            assertThat(shared).as("step 5b: a boot slot inside the window shares the last start's run")
                .contains(" new false ");
            assertThat(kuifje.ask("offset 10")).isEqualTo("ok");
            String fired = kuifje.ask("fire hohenheim:check_foreign_keys");
            reporter.publishEntry("step5b.fire", fired);
            assertThat(fired).as("step 5b: THE ASSERTION, the fired schedule wrote its run, uncoded")
                .startsWith("run ").contains(" none new true ").doesNotStartWith("run null");
            String run = fired.split(" ")[1];
            assertThat(kuifje.ask("record-codes " + RUNS + " " + run))
                .as("step 5b: no code row names the run, nor did one").isEqualTo("record-codes 0");
            assertThat(kuifje.ask("offset 0")).isEqualTo("ok");
            String log = Files.readString(directory.resolve("Kuifje.log"));
            assertThat(log).as("step 5b: the start's fill said its rows wait")
                .contains("zenit.record_code.fill_waiting")
                .as("step 5b: the run written uncoded said so")
                .contains("zenit.record_code.written_uncoded")
                .as("step 5b: no fill failed").doesNotContain("zenit.record_code.fill_skipped");
            int port = kuifje.port();
            assertThat(kuifje.ask("mend")).isEqualTo("ok");
            assertThat(kuifje.ask("probe")).as("step 5b: Kuifje reaches its master")
                .startsWith("rows Robbedoes|managed_by|reachable|");
            assertThat(List.of(kuifje.ask("uncoded " + SCHEDULES).startsWith("uncoded 0 of "),
                    kuifje.ask("uncoded " + RUNS).startsWith("uncoded 0 of "),
                    kuifje.ask("code " + RUNS + " " + run).startsWith("code TR"), kuifje.port() == port))
                .as("step 5b: THE ASSERTION, every row has its code now, the run too, in the same process")
                .containsExactly(true, true, true, true);
            reporter.publishEntry("step5b.firedRunCodesAfter", kuifje.ask("record-codes " + RUNS + " " + run));
            assertThat(Files.readString(directory.resolve("Kuifje.log")))
                .as("step 5b: the block's fill failed nowhere").doesNotContain("zenit.record_code.fill_skipped");
            kuifje.close();

            // 6. Kuifje's database is put back to an earlier state: the copy taken now, before one more site the
            //    master takes in. The state, the attention item and the alert come once; nothing kept changes.
            Path earlier = directory.resolve("kuifje-earlier.db");
            copy(kuifjeDb, earlier);
            kuifje = boot(directory, kuifjeDb, false, reporter);
            relay.retarget(kuifje.port());
            String afterCopy = after("site ", kuifje.ask("site after-copy"));
            settle(kuifje);
            String lostCode = PeerRecords.read(peer, SiteModel.MODEL_ID, afterCopy).code();
            long granted = CodeGrants.highest(Models.get(LinkedServerModel.class).getResolvedDatasource(), peer, null)
                .get(SiteModel.CODE.prefix());
            String keptBeforeRestore = kept(peer);
            kuifje.close();
            Path restored = directory.resolve("kuifje-restored.db");
            copy(earlier, restored);
            kuifje = boot(directory, restored, false, reporter);
            relay.retarget(kuifje.port());
            int restoredBefore = count("linked_server_restored_subject");
            LinkedServers.sweep();
            awaitSyncs();
            assertThat(stateOf(only())).as("step 6: restored to an earlier state").isEqualTo(LinkState.RESTORED);
            assertThat(english(LinkState.RESTORED.label(null))).isEqualTo("Restored to an earlier state");
            assertThat(ClusterRecords.kinds(only().get(LinkedServerModel.WENT_BACK))).as("step 6: the sites went back")
                .contains(SiteModel.MODEL_ID);
            List<AttentionItem> items = new ArrayList<>();
            ClusterAttention.linkedServers(items);
            assertThat(items).as("step 6: one attention item").hasSize(1);
            assertThat(english(items.getFirst().title())).isEqualTo("Kuifje was restored to an earlier state");
            LinkedServers.sweep();
            awaitSyncs();
            assertThat(count("linked_server_restored_subject") - restoredBefore).as("step 6: one alert, once")
                .isEqualTo(1);
            assertThat(kept(peer)).as("step 6: nothing kept changes").isEqualTo(keptBeforeRestore);
            assertThat(Files.readString(directory.resolve("Kuifje.log"))).as("step 6: told how far it was granted"
                + " numbers, Kuifje closed the blocks that went back").contains("was put back to an earlier state;");

            // 6b. Kuifje's page on the master, as it is opened, asks Kuifje what it has now and says what only the
            //     master still remembers; the button's dialog names what is forgotten. A Kuifje that does not answer is
            //     said so, with no button.
            relay.retarget(closedPort());
            String unknown = serverPage(peer);
            assertThat(unknown).as("step 6b: a silent Kuifje")
                .contains("What differs is not known: what Kuifje has now could not be read.")
                .doesNotContain("linked_server_go_on?");
            relay.retarget(kuifje.port());
            String differs = serverPage(peer);
            assertThat(differs).as("step 6b: what only the master remembers")
                .containsPattern("Robbedoes remembers 1 \\w+ that Kuifje no longer has: after-copy\\.")
                .contains("Go on with what Kuifje has now");
            assertThat(kept(peer)).as("step 6b: opening the page writes nothing").isEqualTo(keptBeforeRestore);

            // 6c. Kuifje loses one more site after the page was opened: the press is refused, nothing is forgotten.
            assertThat(kuifje.ask("unsite " + early)).startsWith("unsite ");
            settle(kuifje);
            assertThat(pressed(goOnAddress(differs))).as("step 6c: refused in words")
                .contains("What Kuifje no longer has is not what you were shown. Look at its page again; nothing was"
                    + " forgotten.");
            assertThat(kept(peer)).as("step 6c: not what was shown, nothing forgotten").isEqualTo(keptBeforeRestore);
            assertThat(stateOf(only())).as("step 6c: still restored").isEqualTo(LinkState.RESTORED);

            // 6d. Shown both, the press makes the master's record exactly what Kuifje has: in step, no attention item,
            //     and the mark of the one alert is gone, so a later restore alerts again.
            String both = serverPage(peer);
            assertThat(both).as("step 6d: both are named")
                .containsPattern("remembers 2 \\w+ that Kuifje no longer has: after-copy, early-site\\.");
            assertThat(pressed(goOnAddress(both))).as("step 6d: pressed").contains(GONE_ON);
            awaitSyncs();
            assertThat(PeerRecords.read(peer, SiteModel.MODEL_ID, afterCopy)).as("step 6d: forgotten").isNull();
            assertThat(kept(peer)).as("step 6d: what Kuifje has now").isEqualTo(kuifje.ask("counts"));
            assertThat(stateOf(only())).as("step 6d: in step").isEqualTo(LinkState.REACHABLE);
            assertThat((Object) only().get(LinkedServerModel.IN_STEP_SINCE)).as("step 6d: since now").isNotNull();
            assertThat((Object) only().get(LinkedServerModel.RESTORED_AT)).as("step 6d: a later restore alerts")
                .isNull();
            List<AttentionItem> decided = new ArrayList<>();
            ClusterAttention.linkedServers(decided);
            assertThat(decided).as("step 6d: nothing needs attention").isEmpty();
            assertThat(serverPage(peer)).as("step 6d: nothing is left to decide").contains("In step since")
                .doesNotContain("linked_server_go_on?");
            String site = after("site ", kuifje.ask("site after-going-on"));
            settle(kuifje);
            assertThat(kept(peer)).as("step 6d: and its changes arrive again").isEqualTo(kuifje.ask("counts"));
            String nextCode = PeerRecords.read(peer, SiteModel.MODEL_ID, site).code();
            assertThat(SiteModel.CODE.number(nextCode)).as("step 6d: THE ASSERTION, %s lies above all Kuifje"
                + " was granted before, so %s, the code of the site it lost, names no other", nextCode, lostCode)
                .isGreaterThan(granted);

            // 6e. Only the number of the sites went back: nothing differs, and going on is still offered, for only it
            //     ends the state. After the page was opened a site of Kuifje changes and one check of Kuifje gets no
            //     answer. Pressed while it is silent, the button says so; pressed once it answers, before any check
            //     noticed, it goes on: neither loses anything. Pressed once more, it says that nothing is left.
            wentBack(peer);
            String same = serverPage(peer);
            assertThat(same).as("step 6e: nothing differs").contains("What is remembered here is what Kuifje has now.");
            String drawn = goOnAddress(same);
            assertThat(kuifje.ask("describe " + site + " changed-while-open")).isEqualTo("ok");
            settle(kuifje);
            relay.retarget(closedPort());
            LinkedServers.sweep();
            awaitSyncs();
            assertThat(stateOf(only())).as("step 6e: a check got no answer").isEqualTo(LinkState.NOT_ANSWERING);
            assertThat(pressed(drawn)).as("step 6e: THE ASSERTION, silent, said in words")
                .contains("What Kuifje has now could not be read, so nothing was changed.");
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(UUID.fromString(peer)))
                .assign(LinkedServerModel.LAST_FAILURE, LinkFailure.OTHER_SERVER.token()).updateAll();
            assertThat(pressed(drawn)).as("step 6e: another database answers there, never told as silence")
                .contains("Another database answers at its address.");
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(UUID.fromString(peer)))
                .assign(LinkedServerModel.LAST_FAILURE, LinkFailure.UNREACHABLE.token()).updateAll();
            assertThat(ClusterRecords.wentBack(only())).as("step 6e: nothing was decided").isTrue();
            assertThat(keptSite(peer, site)).as("step 6e: nor taken in").doesNotContain("changed-while-open");
            relay.retarget(kuifje.port());
            assertThat(pressed(drawn)).as("step 6e: THE ASSERTION, it answers again, so it goes on").contains(GONE_ON);
            assertThat(keptSite(peer, site)).as("step 6e: what it has now").contains("changed-while-open");
            assertThat(ClusterRecords.wentBack(only())).as("step 6e: decided").isFalse();
            assertThat(pressed(drawn)).as("step 6e: pressed again, in words")
                .contains("There is nothing to decide about Kuifje now.");
            LinkedServers.sweep();
            awaitSyncs();
            assertThat(stateOf(only())).as("step 6e: in step").isEqualTo(LinkState.REACHABLE);

            // 6f. Only a difference, nothing lost: said as such, and pressed it is taken in.
            wentBack(peer);
            assertThat(kuifje.ask("describe " + site + " changed-before")).isEqualTo("ok");
            settle(kuifje);
            String changed = serverPage(peer);
            assertThat(changed).as("step 6f: one difference").contains("1 thing is different on Kuifje.")
                .doesNotContain("that Kuifje no longer has");
            assertThat(pressed(goOnAddress(changed))).as("step 6f: pressed").contains(GONE_ON);
            awaitSyncs();
            assertThat(keptSite(peer, site)).as("step 6f: taken in").contains("changed-before");
            assertThat(stateOf(only())).as("step 6f: in step").isEqualTo(LinkState.REACHABLE);

            // 7. Refusals at the three calls. An administrator signed in on Kuifje (a session cookie, never a link
            //    key) is refused 403 before any call answers: the framework's CSRF guard exempts a self-authenticating
            //    call for non-interactive callers only. Generations and rows answer the called server's master
            //    alone: that administrator's own API key and a wrong key are 401; Kuifje, a server the master manages,
            //    presenting its own valid key to the master's generations is 403. Changed and codes answer only a
            //    server the called one manages: the master presenting its valid key to Kuifje's is 403.
            String cookie = after("session ", kuifje.ask("session"));
            String panel = "/admin/" + HohenheimSlugs.SERVERS;
            assertThat(statusAtKuifje(kuifje, panel, cookie, false)).as("step 7: the cookie signs the administrator in")
                .isEqualTo(200);
            assertThat(statusAtKuifje(kuifje, panel, null, false)).as("step 7: nobody is signed in without it")
                .isNotEqualTo(200);
            for (Endpoint<Object> call : List.of(ClusterEndpoints.GENERATIONS, ClusterEndpoints.ROWS,
                    ClusterEndpoints.CHANGED, ClusterEndpoints.CODES)) {
                assertThat(statusAtKuifje(kuifje, call.toUrl(), cookie, true))
                    .as("step 7: %s, a signed-in administrator", call.toUrl()).isEqualTo(403);
            }
            List<String> notLinkKeys = List.of(after("api-key ", kuifje.ask("api-key")), SecureTokens.randomToken(32));
            for (String key : notLinkKeys) {
                assertThat(statusOf(LinkCalls.generations(CHILD_ADDRESS, key))).as("step 7: generations, no link key")
                    .isEqualTo(401);
                assertThat(statusOf(LinkCalls.rows(CHILD_ADDRESS, key, SiteModel.MODEL_ID.toString(), null, 10)))
                    .as("step 7: rows, no link key").isEqualTo(401);
                assertThat(statusOf(LinkCalls.changed(CHILD_ADDRESS, key))).as("step 7: changed, no link key")
                    .isEqualTo(401);
                assertThat(statusOf(LinkCalls.codes(CHILD_ADDRESS, key, List.of(), null)))
                    .as("step 7: codes, no link key").isEqualTo(401);
            }
            assertThat(kuifje.ask("read-master")).as("step 7: a managed server reads nothing of its master")
                .isEqualTo("status 403");
            assertThat(statusOf(LinkCalls.changed(CHILD_ADDRESS, masterKey)))
                .as("step 7: a master does not nudge the server it manages").isEqualTo(403);
            assertThat(statusOf(LinkCalls.codes(CHILD_ADDRESS, masterKey, List.of(), null)))
                .as("step 7: a master takes no code numbers from the server it manages").isEqualTo(403);
            assertThat(statusOf(LinkCalls.generations(CHILD_ADDRESS, masterKey)))
                .as("step 7: its master reads it").isEqualTo(200);

            // 8. Removing the link forgets everything kept of Kuifje.
            assertThat(remove(only())).isEqualTo(LinkedServers.Removal.LEFT.token());
            awaitSyncs();
            assertThat(kept(peer)).as("step 8: nothing of Kuifje is kept").isEqualTo("counts ");
            assertThat(PeerRecords.read(peer, SiteModel.MODEL_ID, early)).isNull();
        } finally {
            try {
                kuifje.close();
            } finally {
                forgetLinks();
            }
        }
    }

    /**
     * An assistant connected to the master works on Kuifje's app by its code as if it lived on the master: the call
     * is carried to Kuifje and runs there on the master's word, as the person the master names, with no account of
     * theirs on Kuifje; its answer is unchanged, a change made there is in the master's record before the answer, and
     * Kuifje's history names the person, by the master's name for them, through the master. A code of the master
     * never leaves it; a call naming both servers' things, a caller who is no administrator of the master and a silent
     * Kuifje are refused in words, with nothing written there; and Kuifje's key cannot speak for anybody on its master.
     */
    @Test
    void aToolCallAboutKuifjesAppRunsThereAsThePerson(@TempDir Path directory, TestReporter reporter)
            throws Exception {
        ForkedHohenheim kuifje = boot(directory, directory.resolve("kuifje.db"), true, reporter);
        relay.retarget(kuifje.port());
        try {
            // 0. The master runs the build Kuifje runs, so it knows the kind of the app Kuifje will hold (the fake
            //    runtime's, declared for this class alone).
            FakeNativeDaemons.register();
            // 1. Kuifje is linked and holds an app that runs (on a daemon-free fake runtime of a host of its own); the
            //    master names Kuifje as where its code lives. A key of the "Hohenheim assistant" preset connects the
            //    master's administrator to the master; Kuifje holds no account of that person.
            add(codeOf(kuifje.ask("offer")));
            awaitSyncs();
            String peer = ClusterRecords.peerKey(only());
            String[] app = after("app ", kuifje.ask("fake-app carried-app")).split(" ");
            String appKey = app[0];
            String appCode = app[1];
            settle(kuifje);
            assertThat(CodeHomes.peerOf(appCode)).as("step 1: the app lives on Kuifje").isEqualTo(peer);
            // A run's code is a code like any other: Kuifje numbers its runs from its master's blocks, so run_read of a
            // run started there is carried there as an app's code is.
            assertThat(Long.parseLong(after("left ", kuifje.ask("left RUN")))).as("step 1: Kuifje numbers its runs"
                + " from its master's blocks").isPositive();
            UUID operatorId = TenantConduits.operatorUser().get(UserModel.ID);
            String person = UserModel.personName(TenantConduits.operatorUser());
            McpHostServer server = McpHostServers.routed(HohenheimMcpModule.SERVER_NAME);
            CredentialPresets.Preset preset = server.credentialPreset(TenantConduits.operator());
            assertThat(preset).as("step 1: the preset is offered").isNotNull();
            List<String> scopes = ApiKeyService.presetScopes(TenantConduits.operator(), preset);
            McpHttpSession master = McpHttpSession.open(McpHttpSession.endpoint(APP.port(),
                HohenheimMcpModule.SERVER_NAME), bearer(ApiKeyService.create(TenantConduits.operator(), operatorId,
                "cluster-carried", scopes, null).plaintext()));
            //    Kuifje runs another build than the master and the master another than Kuifje knows, in one link
            //    protocol: nothing below is refused for it, a build is information only.
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(only().get(LinkedServerModel.ID)))
                .assign(LinkedServerModel.BUILD, "kuifje-another-build").updateAll();
            assertThat(kuifje.ask("master-build robbedoes-another-build")).as("step 1: Kuifje reads another build")
                .isEqualTo("master-build 1");
            assertThat(stateOf(only())).as("step 1: another build is reachable").isEqualTo(LinkState.REACHABLE);

            // 2. A read of Kuifje's app on the master answers what Kuifje's own connection answers the same person
            //    holding a key of the same scopes there: Kuifje covers the app's record capabilities exactly as the
            //    master says this key covers them, and its permissions as the master decides them.
            McpHttpSession.Answer read = master.call("read", Map.of("codes", List.of(appCode)));
            assertThat(read.error()).as("step 2: read " + read.text()).isFalse();
            McpHttpSession own = McpHttpSession.open(McpHttpSession.endpoint(kuifje.port(),
                HohenheimMcpModule.SERVER_NAME), bearer(after("mcp-key ", kuifje.ask("mcp-key "
                + String.join(",", scopes)))));
            assertThat(read.text()).as("step 2: Kuifje's own answer").contains(appCode)
                .isEqualTo(own.call("read", Map.of("codes", List.of(appCode))).text());

            // 3. A write on the master is made on Kuifje: the master's record of Kuifje is in step when it answers,
            //    and Kuifje's history names the person by the master's name for them alone, never after their kind,
            //    through the master.
            McpHttpSession.Answer set = master.call("variable_set",
                Map.of("owner", appCode, "set", List.of(Map.of("key", "GREETING", "value", "carried"))));
            assertThat(set.error()).as("step 3: set " + set.text()).isFalse();
            assertThat(kuifje.ask("variables " + appKey)).as("step 3: written on Kuifje")
                .isEqualTo("variables GREETING=carried");
            assertThat(kept(peer)).as("step 3: the master's record is in step").isEqualTo(kuifje.ask("counts"));
            assertThat(kuifje.ask("last-action")).as("step 3: Kuifje names the person through the master")
                .isEqualTo("action " + ZenitPrincipalKind.SPOKEN_FOR.id() + " " + ZenitPrincipalKind.LINKED_INSTALL.id()
                    + " " + person);
            settle(kuifje);
            //    By the app's code the master's describe and its list of the app's children are carried to Kuifje as
            //    a read is: each answers what Kuifje's own connection answers, the variable just set listed.
            McpHttpSession.Answer described = master.call("describe", Map.of("code", appCode));
            assertThat(described.error()).as("step 3: describe " + described.text()).isFalse();
            assertThat(described.text()).as("step 3: Kuifje's own describe")
                .isEqualTo(own.call("describe", Map.of("code", appCode)).text());
            Map<String, Object> ofApp = Map.of("kind", "variable", "of", appCode);
            McpHttpSession.Answer children = master.call("list", ofApp);
            assertThat(children.error()).as("step 3: list of the app " + children.text()).isFalse();
            assertThat(children.text()).as("step 3: Kuifje's own list of its variables").contains("GREETING")
                .isEqualTo(own.call("list", ofApp).text());
            //    The master's own list of apps names Kuifje's app beside its own, by its code and under Kuifje's
            //    name, the one list of every server: the Server filter keeps one server's, and the list reads the kept
            //    records and the links as often for three linked servers as for one.
            Map<String, Object> apps = Map.of("kind", "app", "search", "carried-app");
            McpHttpSession.Answer allApps = master.call("list", apps);
            assertThat(allApps.error()).as("step 3b: list " + allApps.text()).isFalse();
            assertThat(allApps.text()).as("step 3b: Kuifje's app, by its code, under Kuifje")
                .contains(appCode + " carried-app server: Kuifje").contains("server");
            McpHttpSession.Answer kuifjeApps = master.call("list", Map.of("kind", "app", "search", "carried-app",
                "filter", List.of(Map.of("field", "server", "value", "Kuifje"))));
            assertThat(kuifjeApps.text()).as("step 3b: the Server filter keeps Kuifje's").contains(appCode);
            McpHttpSession.Answer onMaster = master.call("list", Map.of("kind", "app", "search", "carried-app",
                "filter", List.of(Map.of("field", "server", "value", "Robbedoes"))));
            assertThat(onMaster.error()).as("step 3b: " + onMaster.text()).isFalse();
            assertThat(onMaster.text()).as("step 3b: and the master's own alone").doesNotContain(appCode);
            //    A tool Kuifje does not know (one a newer master lists that Kuifje's build has not yet) and a surface
            //    it does not serve are refused for that call alone, in words naming Kuifje to update, nothing
            //    changed; the next call is carried as before. The caller is the person by a key of the preset's
            //    scopes, as the master carries them: the server includes no parts, so every tool is offered to every
            //    caller it admits and a missing one can only be this build's (on a server with parts, a narrowed key
            //    gets "unknown tool" for it, as for a tool hidden from it: McpHostedCallersTest).
            AccessContext keyed = AccessContext.detached(new ApiKeyPrincipal(operatorId, person, UUID.randomUUID(),
                "cluster-carried", scopes));
            String notKnown = "Kuifje does not know this call yet: update Kuifje to use it. Nothing was changed there.";
            PeerCalls.Answer unknownTool = PeerCalls.carry(peer, new PeerCalls.Call(McpCarriedCalls.SURFACE,
                Map.of("server", HohenheimMcpModule.SERVER_NAME, "tool", "a_tool_of_a_newer_build", "arguments",
                    Map.of("code", appCode)), keyed, true));
            assertThat(unknownTool).as("step 3c: a tool Kuifje does not know").isInstanceOfSatisfying(
                PeerCalls.Refused.class, refused -> assertThat(english(refused.words())).isEqualTo(notKnown));
            Identifier newerSurface = Objects.requireNonNull(Identifier.tryParse("hohenheim:a_newer_surface"));
            PeerCalls.Answer unknownSurface = PeerCalls.carry(peer, new PeerCalls.Call(newerSurface,
                Map.of("code", appCode), keyed, false));
            assertThat(unknownSurface).as("step 3c: a surface Kuifje does not serve").isInstanceOfSatisfying(
                PeerCalls.Refused.class, refused -> assertThat(english(refused.words())).isEqualTo(notKnown));
            assertThat(kuifje.ask("variables " + appKey)).as("step 3c: nothing changed on Kuifje")
                .isEqualTo("variables GREETING=carried");
            assertThat(master.call("read", Map.of("codes", List.of(appCode))).error())
                .as("step 3c: the next call is carried").isFalse();
            DatasourceProbe listProbe = DatasourceProbe.on((SqlDatasource) Models.get(PeerRecordModel.class)
                .getResolvedDatasource());
            DatasourceProbe.Statements listOne = quietStatements(listProbe, () -> master.call("list", apps));
            List<UUID> listPlants = new ArrayList<>();
            DatasourceProbe.Statements listThree;
            try {
                listPlants.add(plant("gaston", "https://gaston.cluster.test"));
                listPlants.add(plant("lagaffe", "https://lagaffe.cluster.test"));
                listThree = quietStatements(listProbe, () -> master.call("list", apps));
            } finally {
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.in(listPlants)).delete();
            }
            for (String table : List.of(PeerRecordModel.TABLE, "linked_servers")) {
                assertThat(listThree.executedNaming(table)).as("step 3b: the list reads %s as often for three"
                    + " servers", table).isEqualTo(listOne.executedNaming(table)).isPositive();
            }
            //     The places a person reads the master's apps in say one number by one rule (board FO137): its
            //     dashboard's tile counts the master's own (and says whose), as its installation's own count does; its
            //     Apps list's count line counts those and Kuifje's one app, on two Hohenheims.
            ApiSupport.instance(OWN_APP);
            String dashboard = asAdministrator("/admin/dashboard").body();
            int tileAt = dashboard.indexOf("data-hh-stat=\"apps\"");
            assertThat(tileAt).as("step 3b: the dashboard draws the Apps tile").isNotNegative();
            int tile = number(dashboard.substring(tileAt, dashboard.indexOf("</pl-stat-card>", tileAt)),
                ">\\s*(\\d+)\\s*<", "the dashboard's Apps tile");
            int countLine = number(masterApps(""), "(\\d+) apps? on 2 Hohenheims", "the Apps list's count line");
            assertThat(tile).as("step 3b: the tile counts the master's apps as its installation does")
                .isEqualTo(InstallationCounts.read().apps()).isPositive();
            assertThat(countLine).as("step 3b: the count line adds Kuifje's one app to the tile's")
                .isEqualTo(tile + 1);
            //     A kind whose list hides some rows by a base of its own lists Kuifje's only as the master judges
            //     them against it: Kuifje's addresses, which it serves only while their site lives (the very base of
            //     the master's address list), are listed under Kuifje, and so is the site they serve.
            String addressed = after("site ", kuifje.ask("site carried-addressed"));
            assertThat(kuifje.ask("address " + addressed + " carried.kuifje.test")).startsWith("address ");
            settle(kuifje);
            McpHttpSession.Answer addresses = master.call("list", Map.of("kind", "hostname",
                "search", "carried.kuifje.test"));
            assertThat(addresses.text()).as("step 3b: Kuifje's address, judged by the list's own base")
                .contains("carried.kuifje.test").contains("server: Kuifje");
            assertThat(master.call("list", Map.of("kind", "address", "search", "carried-addressed")).text())
                .as("step 3b: Kuifje's live site").contains("server: Kuifje");
            //     A base the master cannot judge is told by the holder: Kuifje tells which of its variables the
            //     variables list's base keeps (its own query of an app's variables), and the master lists that one
            //     under Kuifje by what it was told, never by a copy of the rule.
            McpHttpSession.Answer variables = master.call("list", Map.of("kind", "variable", "search", "GREETING"));
            assertThat(variables.error()).as("step 3b: list variables " + variables.text()).isFalse();
            assertThat(variables.text()).as("step 3b: Kuifje's variable, as Kuifje told it against the list's base")
                .contains("GREETING").contains("server: Kuifje");
            //     Kuifje runs its SFTP listener: a read of its app on the master says its files live on Kuifje and go
            //     in by SFTP at Kuifje's address and port, never at "this server's own address", the master's.
            String sftpPort = after("sftp ", kuifje.ask("sftp sftp.kuifje.test"));
            McpHttpSession.Answer filesWay = master.call("read", Map.of("codes", List.of(appCode)));
            assertThat(filesWay.error()).as("step 3b: read " + filesWay.text()).isFalse();
            assertThat(filesWay.text()).as("step 3b: the SFTP words name Kuifje")
                .contains("This app's files live on Kuifje, not on the server you asked: large files go in by SFTP"
                    + " there, at sftp.kuifje.test, port " + sftpPort + ",")
                .doesNotContain("own address");

            // 4. A code of the master's own site is read on the master: nothing is sent to Kuifje. A read naming that
            //    site and Kuifje's app is refused in words, and nothing is sent either.
            String ownCode = RecordCodes.codeUnjudged(SiteModel.MODEL_ID, masterSite(CARRIED_SITE));
            int sent = relay.accepted();
            McpHttpSession.Answer here = master.call("read", Map.of("codes", List.of(ownCode)));
            assertThat(here.error()).as("step 4: read here " + here.text()).isFalse();
            assertThat(here.text()).as("step 4: the master's site").contains(CARRIED_SITE);
            McpHttpSession.Answer both = master.call("read", Map.of("codes", List.of(appCode, ownCode)));
            assertThat(both.error()).as("step 4: both servers refused").isTrue();
            assertThat(both.text()).as("step 4: in words").isEqualTo("The records this call names are kept on"
                + " different servers. Name the records of one server per call.");
            assertThat(relay.accepted()).as("step 4: no call reached Kuifje").isEqualTo(sent);

            // 5. A caller who is no administrator of the master is shown no server there, so the code answers as one
            //    nobody gave, before anything is sent, and Kuifje writes nothing.
            UUID stranger = ApiSupport.user("cluster-stranger@cluster.test", "Cluster Stranger");
            int before = relay.accepted();
            McpHttpSession strange = McpHttpSession.open(McpHttpSession.endpoint(APP.port(),
                HohenheimMcpModule.SERVER_NAME), bearer(ApiKeyService.create(stranger, "cluster-stranger",
                List.of(McpScopes.server(HohenheimMcpModule.SERVER_NAME), "*"), null).plaintext()));
            McpHttpSession.Answer refused = strange.call("variable_set",
                    Map.of("owner", appCode, "set", List.of(Map.of("key", "GREETING", "value", "stranger"))));
            assertThat(refused.error()).as("step 5: refused").isTrue();
            assertThat(refused.text()).as("step 5: as an unknown code").contains("Nothing here is named " + appCode + ".")
                .isEqualTo(strange.call("variable_set", Map.of("owner", "AP999999", "set",
                    List.of(Map.of("key", "GREETING", "value", "stranger")))).text().replace("AP999999", appCode));
            assertThat(relay.accepted()).as("step 5: nothing was sent for it").isEqualTo(before);
            assertThat(kuifje.ask("variables " + appKey)).as("step 5: Kuifje wrote nothing")
                .isEqualTo("variables GREETING=carried");

            // 5a. A view-only key of the administrator cannot write directly or gain a write through the link.
            List<String> viewOnly = List.of(McpScopes.server(HohenheimMcpModule.SERVER_NAME),
                CapabilityScopes.format(InstanceModel.MODEL_ID, HohenheimCapabilities.VIEW));
            McpHttpSession narrowMaster = McpHttpSession.open(McpHttpSession.endpoint(APP.port(),
                HohenheimMcpModule.SERVER_NAME), bearer(ApiKeyService.create(operatorId, "cluster-view",
                    viewOnly, null).plaintext()));
            McpHttpSession narrowOwn = McpHttpSession.open(McpHttpSession.endpoint(kuifje.port(),
                HohenheimMcpModule.SERVER_NAME), bearer(after("mcp-key ", kuifje.ask("mcp-key "
                    + String.join(",", viewOnly)))));
            for (McpHttpSession session : List.of(narrowOwn, narrowMaster)) {
                McpHttpSession.Answer denied = session.call("variable_set", Map.of("owner", appCode,
                    "set", List.of(Map.of("key", "GREETING", "value", "view-key"))));
                assertThat(denied.error()).as("step 5a: refused at either endpoint").isTrue();
                assertThat(kuifje.ask("variables " + appKey)).isEqualTo("variables GREETING=carried");
            }

            int beforePanel = relay.accepted();
            //    By panel too: the same person's Restart, pressed on the master's page of Kuifje's app, is refused, and
            //    asked on the panel's own surface past that page it is refused as of an app that is not there: nothing
            //    is sent, and Kuifje's app did not start again.
            AccessContext strangerAccess = AccessContext.of(TenantConduits.stubFor(
                new UserPrincipal(stranger, "Cluster Stranger")));
            Instant runningSince = startedOn(kuifje, appKey, "step 5");
            assertThat(PanelResourceCalls.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES,
                    InstanceOperations.RESTART_NOW.id(), peer + "-" + appKey, Map.of(), CmsConfirmation.PLAIN_PROOF,
                    strangerAccess).result())
                .as("step 5: the page's Restart is refused").isNull();
            assertThat(catchThrowableOfType(DomainRefusal.class, () -> OperationPipeline.invoke(OperationRequest
                .of(InstanceOperations.RESTART_NOW, CmsPlacementSurface.ADMIN_ACTION).caller(strangerAccess)
                .subjectKeys(List.of(peer + "-" + appKey)))).reason()).as("step 5: refused on the panel's surface")
                .isEqualTo(ZenitRefusalReason.NOT_FOUND);
            assertThat(relay.accepted()).as("step 5: nothing was sent for the stranger's panel").isEqualTo(beforePanel);
            assertThat(startedOn(kuifje, appKey, "step 5")).as("step 5: Kuifje's app did not start again")
                .isEqualTo(runningSince);

            // 6. Kuifje, with the key it holds for its master, cannot have the master run anything as a person.
            assertThat(kuifje.ask("tool-master " + ownCode + " " + operatorId))
                .as("step 6: a managed server speaks for nobody on its master").isEqualTo("status 403");

            // 7. Kuifje does not answer: a read of its app answers what the master remembers of it, as its page's
            //    card says it, under the words saying since when Kuifje does not answer and that nothing was read
            //    from it now.
            relay.retarget(closedPort());
            McpHttpSession.Answer silent = master.call("read", Map.of("codes", List.of(appCode)));
            relay.retarget(kuifje.port());
            assertThat(silent.error()).as("step 7: answered " + silent.text()).isFalse();
            assertThat(silent.text()).as("step 7: from what the master remembers, marked so")
                .startsWith("Kuifje does not answer since ").contains("This is what Robbedoes remembers of it")
                .contains("nothing was read from it now").contains(appCode + " carried-app")
                .contains("State when last seen: ");

            // 8. The master's list opens Kuifje's app on the SAME page a workload of the master opens (its Instances
            //    page, the key it keeps it by), drawn from what Kuifje told alone: its name, its host there and its
            //    server, never the master's own app of that number. Its band names, from the app's own tabs, those that
            //    show what runs on Kuifje and are not offered yet, and the page offers the record's own Restart and
            //    Stop, as Kuifje tells it
            //    offers them; Roll back, which Kuifje tells does not apply to an app of a kind that keeps no release,
            //    is not offered, as a local page of that kind offers none; nor is App update, which Kuifje tells does
            //    not apply to an app whose template declares no update script.
            String listKey = peer + "-" + appKey;
            String appBase = "/admin/" + HohenheimSlugs.INSTANCES + "/" + listKey;
            String appPage = appBase + "/page/" + RecordOverview.SLUG;
            assertThat(rowOf(masterApps("carried-app"), "carried-app")).as("step 8: its row opens that page")
                .contains(appPage);
            HttpResponse<String> shown = asAdministrator(appPage);
            assertThat(shown.statusCode()).as("step 8: the master's page of Kuifje's app").isEqualTo(200);
            assertThat(shown.body()).as("step 8: by Kuifje's facts").contains("carried-app")
                .contains(ForkedHohenheim.FAKE_HOST).contains("Kuifje")
                .contains("Network and History wait").doesNotContain("Console, logs, files")
                .contains("restart_instance_now").contains("stop_instance_now").doesNotContain("rollback_instance")
                .doesNotContain(InstanceOperations.APP_UPDATE.id().getPath());
            assertThat(pagesLinked(shown.body(), appBase))
                .as("step 8: beside the overview only the tabs drawn from what Kuifje tells and the master keeps, the"
                    + " Move tab of the master's own servers and who may do what, which the master decides")
                .contains(HohenheimSlugs.Tab.STATS).isSubsetOf(RecordOverview.SLUG, HohenheimSlugs.Tab.STATS,
                    HohenheimSlugs.Tab.VARIABLES, HohenheimSlugs.Tab.VOLUMES, HohenheimSlugs.Tab.DATABASES,
                    HohenheimSlugs.Tab.BACKUPS,
                    HohenheimSlugs.Tab.PROVISIONING, HohenheimSlugs.Tab.CONSOLE, HohenheimSlugs.Tab.MIGRATE,
                    AuthEndpoints.RECORD_ACCESS_SLUG);
            assertThat(asAdministrator(appBase + "/page/deployments").statusCode())
                .as("step 8: a tab that shows what runs on Kuifje is not served").isEqualTo(404);
            assertThat(asAdministrator(appBase).statusCode()).as("step 8: nor is a form of it").isEqualTo(404);
            Row twin = Models.get(InstanceModel.class).findById(Integer.parseInt(appKey));
            if (twin != null) {
                assertThat(shown.body()).as("step 8: never the master's own app of that number")
                    .doesNotContain(">" + twin.get(InstanceModel.NAME) + "<");
            }
            //    Its reads stay flat: the same statements on the kept records and the links with one linked server
            //    as with three.
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(PeerRecordModel.class)
                .getResolvedDatasource());
            DatasourceProbe.Statements oneServer = quietStatements(probe, () -> asAdministrator(appPage));
            List<UUID> planted = new ArrayList<>();
            DatasourceProbe.Statements threeServers;
            try {
                planted.add(plant("gaston", "https://gaston.cluster.test"));
                planted.add(plant("lagaffe", "https://lagaffe.cluster.test"));
                threeServers = quietStatements(probe, () -> asAdministrator(appPage));
            } finally {
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.in(planted)).delete();
            }
            for (String table : List.of(PeerRecordModel.TABLE, "linked_servers")) {
                assertThat(threeServers.executedNaming(table)).as("step 8: the page reads %s as often for three"
                    + " servers", table).isEqualTo(oneServer.executedNaming(table)).isPositive();
            }

            // 9. Restart pressed on that page (its button's own invoke route) restarts it ON Kuifje, as the person. The
            //    press is answered while Kuifje is still starting the app, with a run the master's page follows to
            //    Kuifje's end: Kuifje's record says it started again, later, and Kuifje's history names the person
            //    through the master. Red before: the press was held for the whole restart, which the page's address
            //    ended after 30 s ("We could not confirm the result").
            Instant startedBefore = startedOn(kuifje, appKey, "step 9");
            assertThat(kuifje.ask("offset 1")).isEqualTo("ok");
            assertThat(kuifje.ask("hold-start")).isEqualTo("ok");
            assertThat(pressOnPage(HohenheimSlugs.INSTANCES, InstanceOperations.RESTART_NOW, listKey))
                .as("step 9: the page's Restart answered while Kuifje's app starts").isNotNull();
            assertThat(kuifje.ask("start-reached")).isEqualTo("reached");
            OperationRun restarting = OperationRuns.openFor(InstanceOperations.INSTANCE, listKey,
                TenantConduits.operator());
            assertThat(restarting).as("step 9: THE ASSERTION, a run of the app the page follows").isNotNull();
            assertThat(Objects.requireNonNull(restarting.operation()).id()).as("step 9: the restart's")
                .isEqualTo(InstanceOperations.RESTART_NOW.id());
            assertThat(asAdministrator(appPage).body()).as("step 9: the app's page says it is restarting")
                .contains("data-cms-run-id=\"" + restarting.id() + "\"");
            assertThat(kuifje.ask("release-start")).isEqualTo("ok");
            OperationRun restartedRun = RunWaits.ended(restarting.id(), TenantConduits.operator(), "step 9");
            assertThat(restartedRun.status()).as("step 9: it ends as Kuifje's restart did (%s)",
                restartedRun.outcome()).isEqualTo(OperationRunStatus.SUCCEEDED);
            Instant restarted = startedOn(kuifje, appKey, "step 9");
            assertThat(restarted).as("step 9: restarted on Kuifje").isAfter(startedBefore);
            assertThat(kuifje.ask("last-action")).as("step 9: Kuifje names the person through the master")
                .isEqualTo("action " + ZenitPrincipalKind.SPOKEN_FOR.id() + " " + ZenitPrincipalKind.LINKED_INSTALL.id()
                    + " " + person);

            // 9b. The page's Variables tab sets and replaces a secret ON Kuifje, whose value stays there alone.
            variablesOfKuifjesApp(kuifje, directory, master, listKey, appKey, appCode, person);

            // 10. The same restart asked of the master's assistant goes through the same carrier and runs on Kuifje.
            assertThat(kuifje.ask("offset 2")).isEqualTo("ok");
            McpHttpSession.Answer power = master.call("power", Map.of("code", appCode, "action", "restart"));
            assertThat(power.error()).as("step 10: " + power.text()).isFalse();
            assertThat(startedOn(kuifje, appKey, "step 10")).as("step 10: restarted on Kuifje").isAfter(restarted);
            assertThat(kuifje.ask("offset 0")).isEqualTo("ok");

            // 11. Deploy runs on Kuifje in the background, followed by the master's own run. A stop the person asks
            //     where they watch it, on the master, reaches Kuifje's run at once; the master's run ends as Kuifje's
            //     ends.
            assertThat(kuifje.ask("hold-start")).isEqualTo("ok");
            UUID deploying = Uuids.v7();
            Long run = invokeHeld(kuifje, InstanceOperations.DEPLOY, listKey, deploying).run();
            assertThat(run).as("step 11: the master runs it as a run of its own").isNotNull();
            //     Stop pressed on the app's page while that deploy is still starting it is refused, in words, never
            //     answered as done while nothing stops (the deploy ends below, the app running).
            assertThat(kuifje.ask("start-reached")).isEqualTo("reached");
            OperationRun refusedStop = RunWaits.ended(RunWaits.runOf(invokeHeld(kuifje, InstanceOperations.STOP_NOW,
                listKey, Uuids.v7())), TenantConduits.operator(), "step 11");
            assertThat(refusedStop.status()).as("step 11: a Stop while it starts is refused")
                .isEqualTo(OperationRunStatus.REFUSED);
            assertThat(english(Objects.requireNonNull(refusedStop.outcome()))).as("step 11: in words").isNotBlank();
            assertThat(OperationRuns.requestStop(run, TenantConduits.operator())).as("step 11: stopped on the master")
                .isTrue();
            assertThat(kuifje.ask("run-stop " + deploying)).as("step 11: the stop reached Kuifje's run")
                .isEqualTo("run-stop true");
            assertThat(kuifje.ask("release-start")).isEqualTo("ok");
            OperationRun ended = CommittedWrites.awaitValue(OperationRunModel.MODEL_ID, Duration.ofSeconds(60), () -> {
                OperationRun now = OperationRuns.of(run, TenantConduits.operator());
                return now != null && now.status().isTerminal() ? now : null;
            });
            assertThat(ended).as("step 11: the master's run ended").isNotNull();
            assertThat(ended.status()).as("step 11: as Kuifje's did").isEqualTo(OperationRunStatus.SUCCEEDED);
            assertThat(ended.stepsDone()).as("step 11: its step done").isEqualTo(1L);

            //     Stop pressed on the page stops it ON Kuifje, a run of the master's that ends as Kuifje's does:
            //     Kuifje's record says it is stopped.
            settle(kuifje);
            assertThat(pressOnPage(HohenheimSlugs.INSTANCES, InstanceOperations.STOP_NOW, listKey))
                .as("step 11: the page's Stop answered")
                .isNotNull();
            OperationRun stopping = OperationRuns.recentFor(InstanceOperations.INSTANCE, listKey, 1,
                TenantConduits.operator()).getFirst();
            assertThat(Objects.requireNonNull(stopping.operation()).id()).as("step 11: the stop's run")
                .isEqualTo(InstanceOperations.STOP_NOW.id());
            assertThat(RunWaits.ended(stopping.id(), TenantConduits.operator(), "step 11").status())
                .as("step 11: it ends as Kuifje's stop did").isEqualTo(OperationRunStatus.SUCCEEDED);
            assertThat(after("started ", kuifje.ask("started " + appKey)).split(" ")[0])
                .as("step 11: stopped on Kuifje").isEqualTo(InstanceModel.STATUS_STOPPED);
            //     Roll back is not offered (step 8), and pressed anyway it is refused here: nothing is asked of Kuifje,
            //     and Kuifje's app stays as it was.
            settle(kuifje);
            awaitSyncs();
            int beforeRollback = relay.accepted();
            assertThat(pressOnPage(HohenheimSlugs.INSTANCES, InstanceOperations.ROLLBACK, listKey))
                .as("step 11: the page's Roll back is refused here").isNull();
            assertThat(relay.accepted()).as("step 11: nothing was asked of Kuifje").isEqualTo(beforeRollback);
            assertThat(after("started ", kuifje.ask("started " + appKey)).split(" ")[0])
                .as("step 11: Kuifje's app is as it was").isEqualTo(InstanceModel.STATUS_STOPPED);

            // 11b. An app of a kind that keeps releases: its page offers Roll back dead, in Kuifje's words, while
            //      Kuifje keeps no earlier release of it, and live once Kuifje keeps one: what Kuifje tells it offers
            //      reaches the master's page with Kuifje's next change (settle waits for a sync that STARTED after
            //      Kuifje told it, never only for one already under way).
            String releasing = after("app ", kuifje.ask("release-app carried-releases")).split(" ")[0];
            settle(kuifje);
            awaitSyncs();
            String releasingPage = "/admin/" + HohenheimSlugs.INSTANCES + "/" + peer + "-" + releasing + "/page/"
                + RecordOverview.SLUG;
            assertThat(asAdministrator(releasingPage).body()).as("step 11b: Roll back offered, dead in Kuifje's words")
                .contains("rollback_instance").contains("This app keeps no earlier release");
            assertThat(kuifje.ask("keep-release " + releasing)).isEqualTo("ok");
            settle(kuifje);
            awaitSyncs();
            assertThat(asAdministrator(releasingPage).body()).as("step 11b: Roll back live once Kuifje keeps one")
                .contains("rollback_instance").doesNotContain("This app keeps no earlier release");
            //      Its Move tab says in one sentence why such an app moves to no other host and what does work, and its
            //      page offers no Move host, as Kuifje tells it: Kuifje would only refuse it.
            String stays = asAdministrator("/admin/" + HohenheimSlugs.INSTANCES + "/" + peer + "-" + releasing
                + "/page/" + HohenheimSlugs.Tab.MIGRATE).body();
            assertThat(stays).as("step 11b: why it stays on its host").contains("data-move-host-stays")
                .contains("carried-releases cannot move to another host of its server").contains("linked server")
                .doesNotContain("data-move-host-elsewhere");
            assertThat(asAdministrator(releasingPage).body()).as("step 11b: no Move host offered")
                .doesNotContain(InstanceOperations.MIGRATE.id().getPath());

            //      Nothing serves it: its Stop and Restart are dead, saying so. Once a release of it runs on Kuifje they
            //      are live, and its console and gauges are that release's, read from the releases the master keeps of
            //      Kuifje. Red before: the app's own kept record, which never runs, answered for all of them.
            assertThat(asAdministrator(releasingPage).body()).as("step 11b: Stop and Restart in sight, dead")
                .contains("stop_instance_now").contains("restart_instance_now").contains("It is not running");
            assertThat(kuifje.ask("serve-release " + releasing)).isEqualTo("ok");
            settle(kuifje);
            awaitSyncs();
            assertThat(asAdministrator(releasingPage).body()).as("step 11b: THE ASSERTION, live once a release runs")
                .contains("stop_instance_now").contains("restart_instance_now").doesNotContain("It is not running")
                .contains("hh-instance-gauges");
            assertThat(asAdministrator("/admin/" + HohenheimSlugs.INSTANCES + "/" + peer + "-" + releasing + "/page/"
                + HohenheimSlugs.Tab.CONSOLE).body()).as("step 11b: its console is the running release's")
                .contains("<pl-terminal");

            // 11c. Kuifje's stack opens on the master's Stacks page, the page a stack of the master opens, its overview
            //      drawn from what Kuifje told. Kuifje tells that Deploy applies to it and Stop and Roll back do not (it
            //      runs nothing and has no deployment to go back to); its Services tab, which shows what runs on
            //      Kuifje, is not served.
            String stackKey = after("stack ", kuifje.ask("stack carried-stack"));
            settle(kuifje);
            awaitSyncs();
            String stackBase = "/admin/" + HohenheimSlugs.STACKS + "/" + peer + "-" + stackKey;
            String stackPage = stackBase + "/page/" + RecordOverview.SLUG;
            //      A stack is no app (board FO137: what its services are made from): the master's Stacks list holds
            //      Kuifje's beside its own, its row opening that page; the Apps list has no row of it.
            assertThat(rowOf(masterList(HohenheimSlugs.STACKS, "carried-stack"), "carried-stack"))
                .as("step 11c: its row on the Stacks list opens that page").contains("Kuifje").contains(stackPage);
            assertThat(titled(masterApps("carried-stack"), "carried-stack")).as("step 11c: no row of the Apps list")
                .isNull();
            HttpResponse<String> stackShown = asAdministrator(stackPage);
            assertThat(stackShown.statusCode()).as("step 11c: the master's page of Kuifje's stack").isEqualTo(200);
            assertThat(stackShown.body()).as("step 11c: by Kuifje's facts, offering what Kuifje tells")
                .contains("carried-stack").contains("Kuifje").contains("deploy_stack")
                .doesNotContain("stop_stack").doesNotContain("rollback_stack");
            assertThat(asAdministrator(stackBase + "/page/" + HohenheimSlugs.Tab.SERVICES).statusCode())
                .as("step 11c: its Services tab is not served").isEqualTo(404);
            //      Deploy pressed on that page (its button's own invoke route) deploys it ON Kuifje, through the
            //      carrier: Kuifje records the deployment, asked by hand, and the call went to Kuifje.
            assertThat(kuifje.ask("stack-deploys " + stackKey)).as("step 11c: never deployed")
                .isEqualTo("stack-deploys 0");
            int beforeDeploy = relay.accepted();
            assertThat(pressOnPage(HohenheimSlugs.STACKS, StackOperations.DEPLOY, peer + "-" + stackKey))
                .as("step 11c: the page's Deploy answered").isNotNull();
            assertThat(relay.accepted()).as("step 11c: carried to Kuifje").isGreaterThan(beforeDeploy);
            assertThat(kuifje.ask("stack-deploys " + stackKey)).as("step 11c: deployed on Kuifje, by hand")
                .isEqualTo("stack-deploys 1 manual");
            settle(kuifje);

            // 11d. What Kuifje tells its master each thing offers costs it the same statements for its few things as
            //      for 38 more apps, and it tells nothing of a thing nothing applies to.
            String[] few = kuifje.ask("offers-statements").split("\t", 2);
            assertThat(kuifje.ask("apps 38")).isEqualTo("ok");
            settle(kuifje);
            String[] many = kuifje.ask("offers-statements").split("\t", 2);
            String[] fewCounts = few[0].split(" ");
            String[] manyCounts = many[0].split(" ");
            assertThat(manyCounts[1] + " " + manyCounts[2])
                .as("step 11d: flat as Kuifje's apps grow\nfew: %s\nmany: %s", few[1], many[1])
                .isEqualTo(fewCounts[1] + " " + fewCounts[2]);
            assertThat(Integer.parseInt(manyCounts[4])).as("step 11d: every new app is told what it offers")
                .isEqualTo(Integer.parseInt(fewCounts[4]) + 38);
            assertThat(manyCounts[6]).as("step 11d: no entry tells nothing").isEqualTo("0");

            // 11e. Snapshot pressed on the master's page with a note (its dialog's field, the form the master draws
            //      from the operation itself) takes the snapshot ON Kuifje with that note, typed there.
            assertThat(kuifje.ask("snapshots " + appKey)).as("step 11e: none yet").isEqualTo("snapshots 0");
            PanelResourceCalls.Answer snapshot = PanelResourceCalls.invoke(HohenheimSlugs.ADMIN,
                HohenheimSlugs.INSTANCES, InstanceOperations.SNAPSHOT.id(), listKey,
                Map.of(InstanceOperations.NOTE.getName(), "before-the-carried-change"), CmsConfirmation.PLAIN_PROOF,
                TenantConduits.operator());
            assertThat(snapshot.result()).as("step 11e: the page's Snapshot answered (%s)", snapshot.status())
                .isNotNull();
            assertThat(kuifje.ask("snapshots " + appKey)).as("step 11e: taken on Kuifje with the note")
                .isEqualTo("snapshots 1 before-the-carried-change");
            settle(kuifje);
            //      The snapshot is Kuifje's app's data, so the master keeps it: its Backups tab lists it in its
            //      snapshots section, by the note Kuifje keeps, and offers its restore, which runs on Kuifje.
            awaitSyncs();
            HttpResponse<String> heldBackups = asAdministrator(appBase + "/page/" + HohenheimSlugs.Tab.BACKUPS);
            assertThat(heldBackups.statusCode()).as("step 11e: the master serves the app's Backups tab").isEqualTo(200);
            assertThat(heldBackups.body()).as("step 11e: Kuifje's snapshot, kept by the master")
                .contains("before-the-carried-change").contains("restore_snapshot");

            // 11f. A console command asked with no line is refused BY KUIFJE on the dialog's line field, in the words
            //      a call about the master's own app is refused in, and nothing is sent to its workload.
            Row ownApp = Models.get(InstanceModel.class).createEmptyRow();
            ownApp.set(InstanceModel.NAME, "carried-own-app");
            ownApp.set(InstanceModel.KIND, "hohenheim:docker_container");
            ownApp.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine")));
            ownApp.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
            Models.get(InstanceModel.class).save(ownApp);
            try {
                Violations ownRefused = assertThrows(Violations.class, () -> OperationPipeline.invoke(
                    OperationRequest.of(InstanceOperations.CONSOLE_COMMAND, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(TenantConduits.operator()).subjectKeys(List.of(String.valueOf((Object) ownApp.get(
                        InstanceModel.ID)))).form(Map.of(InstanceOperations.COMMAND.getName(), ""))));
                int beforeLine = relay.accepted();
                Violations there = assertThrows(Violations.class, () -> OperationPipeline.invoke(OperationRequest
                    .of(InstanceOperations.CONSOLE_COMMAND, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(TenantConduits.operator()).subjectKeys(List.of(listKey))
                    .form(Map.of(InstanceOperations.COMMAND.getName(), ""))));
                assertThat(relay.accepted()).as("step 11f: asked of Kuifje").isGreaterThan(beforeLine);
                assertThat(there.all()).as("step 11f: on the line field").extracting(Violation::path)
                    .containsExactly(InstanceOperations.COMMAND.getName());
                assertThat(words(there)).as("step 11f: in the master's own words for its own app")
                    .isEqualTo(words(ownRefused));
                assertThat(PanelResourceCalls.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES,
                        InstanceOperations.CONSOLE_COMMAND.id(), listKey, Map.of(InstanceOperations.COMMAND.getName(),
                        ""), CmsConfirmation.PLAIN_PROOF, TenantConduits.operator()).status())
                    .as("step 11f: the page's dialog shows it again, refused").isEqualTo(422);
            } finally {
                HardDeletes.where(Models.get(InstanceModel.class), InstanceModel.ID.eq(ownApp.get(InstanceModel.ID)));
            }

            // 11g. Back up, which Kuifje refuses while the app names no backup target there, reads on the master as
            //      the master refuses its own: the same reason and words.
            UUID backupInvocation = Uuids.v7();
            Executable backupCall = () -> OperationPipeline.invoke(OperationRequest
                .of(InstanceOperations.BACKUP, CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                .subjectKeys(List.of(listKey)).invocation(backupInvocation));
            int beforeBackup = relay.accepted();
            DomainRefusal backup = assertThrows(DomainRefusal.class, backupCall);
            int afterBackup = relay.accepted();
            assertThat(afterBackup).as("step 11g: Kuifje judged the backup").isGreaterThan(beforeBackup);
            assertThat(backup.reason()).as("step 11g: unavailable there")
                .isEqualTo(ZenitRefusalReason.OPERATION_UNAVAILABLE);
            assertThat(english(backup.shown())).as("step 11g: in the words of a local refusal").isEqualTo(english(
                HohenheimMicrocopy.VIOLATIONS.of("instance_backup_target_none").withArg("name", "carried-app")));
            assertThat(backup.externalReceiptKey()).as("step 11g: the master settled the refusal").isNotNull();
            DomainRefusal backupReplay = assertThrows(DomainRefusal.class, backupCall);
            assertThat(backupReplay.reason()).isEqualTo(backup.reason());
            assertThat(english(backupReplay.shown())).isEqualTo(english(backup.shown()));
            assertThat(backupReplay.externalReceiptKey()).isEqualTo(backup.externalReceiptKey());
            assertThat(relay.accepted()).as("step 11g: replay never asks Kuifje again").isEqualTo(afterBackup);

            // 11h. Delete pressed on the master's page of another of Kuifje's apps: its dialog names the app and
            //      Kuifje from what the master keeps, the app is deleted ON Kuifje, and the master's list loses the
            //      row by the ordinary sync.
            String[] doomed = after("app ", kuifje.ask("fake-app carried-delete")).split(" ");
            settle(kuifje);
            awaitSyncs();
            String doomedKey = peer + "-" + doomed[0];
            String doomedPage = asAdministrator("/admin/" + HohenheimSlugs.INSTANCES + "/" + doomedKey + "/page/"
                + RecordOverview.SLUG).body();
            assertThat(doomedPage).as("step 11h: Delete is offered").contains(InstanceOperations.DELETE.id().getPath());
            assertThat(rowOf(masterApps("carried-delete"), "carried-delete")).as("step 11h: listed").isNotNull();
            assertThat(PanelResourceCalls.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES,
                    InstanceOperations.DELETE.id(), doomedKey, Map.of(), CmsConfirmation.PLAIN_PROOF,
                    TenantConduits.operator()).result())
                .as("step 11h: the page's Delete answered").isNotNull();
            assertThat(kuifje.ask("gone " + doomed[0])).as("step 11h: deleted on Kuifje").isEqualTo("gone true");
            settle(kuifje);
            awaitSyncs();
            assertThat(titled(masterApps("carried-delete"), "carried-delete"))
                .as("step 11h: the master's list lost it").isNull();
            //      The dialog's body rode its page as its words, or as its copy for the browser to word.
            assertThat(doomedPage.contains("from Kuifje but keeps its data") || doomedPage.contains(
                "delete_confirm_held")).as("step 11h: the dialog names the app and its server").isTrue();

            // 11i. A template Kuifje holds is listed in the master's template catalog beside the master's own, under
            //      Kuifje's name, and its row offers the create as Kuifje tells it offers it. The form the master draws
            //      for it asks Kuifje's own choices, from what the master keeps of Kuifje: Kuifje's host, by its name,
            //      and none of the master's hosts.
            String[] template = after("template ", kuifje.ask("template carried-template")).split(" ");
            String templateKey = peer + "-" + template[0];
            String templateCode = template[1];
            int kuifjeHost = Integer.parseInt(template[2]);
            settle(kuifje);
            awaitSyncs();
            String catalog = "/admin/" + HohenheimSlugs.INSTANCE_TEMPLATES;
            String listed = asAdministrator(catalog).body();
            assertThat(listed).as("step 11i: the catalog lists Kuifje's template under Kuifje")
                .contains("carried-template").contains("Kuifje")
                .contains(InstanceTemplateOperations.CREATE_INSTANCE_FROM_TEMPLATE.id().getPath());
            FormEntry hostPick = OperationPipeline.inputForm(OperationRequest.of(
                    InstanceTemplateOperations.CREATE_INSTANCE_FROM_TEMPLATE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).subjectKeys(List.of(templateKey)))
                .findEntry(InstanceTemplateOperations.HOST_ID.getName());
            assertThat(hostPick).as("step 11i: a host pick").isInstanceOf(Select.class);
            //      Each choice is one of Kuifje's hosts by Kuifje's id, drawn with no fact of the master's (a host
            //      pick of the master's own hosts words each one's state and memory).
            Map<String, Object> hostChoices = new LinkedHashMap<>();
            for (FieldOption<?> option : ((OptionSource.Static<?>) ((Select<?>) Objects.requireNonNull(hostPick))
                    .options()).options()) {
                hostChoices.put(english(option.label()), option.value());
                assertThat(option.description()).as("step 11i: no fact of the master's on %s", option.label())
                    .isNull();
            }
            Map<String, Object> keptHosts = new LinkedHashMap<>();
            for (Row host : PeerRecords.rowsOf(peer, Models.get(HostModel.class))) {
                keptHosts.put(String.valueOf((Object) host.get(HostModel.NAME)), host.get(HostModel.ID));
            }
            assertThat(hostChoices).as("step 11i: Kuifje's hosts by Kuifje's ids").isEqualTo(keptHosts)
                .containsEntry(ForkedHohenheim.FAKE_HOST, kuifjeHost);
            //      The catalog reads as often for three linked servers as for one.
            DatasourceProbe catalogProbe = DatasourceProbe.on((SqlDatasource) Models.get(PeerRecordModel.class)
                .getResolvedDatasource());
            DatasourceProbe.Statements catalogOne = quietStatements(catalogProbe, () -> asAdministrator(catalog));
            List<UUID> more = new ArrayList<>();
            DatasourceProbe.Statements catalogThree;
            try {
                more.add(plant("gaston", "https://gaston.cluster.test"));
                more.add(plant("lagaffe", "https://lagaffe.cluster.test"));
                catalogThree = quietStatements(catalogProbe, () -> asAdministrator(catalog));
            } finally {
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.in(more)).delete();
            }
            for (String table : List.of(PeerRecordModel.TABLE, "linked_servers")) {
                assertThat(catalogThree.executedNaming(table)).as("step 11i: the catalog reads %s as often for three"
                    + " servers", table).isEqualTo(catalogOne.executedNaming(table)).isPositive();
            }

            // 11j. A name left empty is refused BY KUIFJE on the dialog's name field, and Kuifje makes nothing.
            Violations unnamed = assertThrows(Violations.class, () -> OperationPipeline.invoke(OperationRequest
                .of(InstanceTemplateOperations.CREATE_INSTANCE_FROM_TEMPLATE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).subjectKeys(List.of(templateKey))
                .form(Map.of(InstanceTemplateOperations.NAME.getName(), "",
                    InstanceTemplateOperations.HOST_ID.getName(), String.valueOf(kuifjeHost)))));
            assertThat(unnamed.all()).as("step 11j: on the name field").extracting(Violation::path)
                .containsExactly(InstanceTemplateOperations.NAME.getName());
            assertThat(PanelResourceCalls.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCE_TEMPLATES,
                    InstanceTemplateParts.CREATE_ON_SERVER.id(), templateKey,
                    Map.of(InstanceTemplateOperations.NAME.getName(), "",
                        InstanceTemplateOperations.HOST_ID.getName(), String.valueOf(kuifjeHost)),
                    CmsConfirmation.PLAIN_PROOF, TenantConduits.operator()).status())
                .as("step 11j: the row's dialog shows it again, refused").isEqualTo(422);

            // 11k. Created from the catalog row on Kuifje: Kuifje makes the app with its own operation on its own
            //      host, numbered from the master's blocks, names the person through the master, and the master's
            //      Apps list draws it at once (the carried write brought the master's record in step).
            ActionResult<?> made = PanelResourceCalls.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCE_TEMPLATES,
                InstanceTemplateParts.CREATE_ON_SERVER.id(), templateKey,
                Map.of(InstanceTemplateOperations.NAME.getName(), "made-on-kuifje",
                    InstanceTemplateOperations.HOST_ID.getName(), String.valueOf(kuifjeHost)),
                CmsConfirmation.PLAIN_PROOF, TenantConduits.operator()).result();
            assertThat(made).as("step 11k: the row's create answered").isNotNull();
            String[] madeThere = after("named ", kuifje.ask("named made-on-kuifje")).split(" ");
            assertThat(madeThere[1]).as("step 11k: on Kuifje's own host").isEqualTo(String.valueOf(kuifjeHost));
            assertThat(CodeHomes.peerOf(madeThere[2])).as("step 11k: its code lives on Kuifje").isEqualTo(peer);
            assertThat(kuifje.ask("last-action")).as("step 11k: Kuifje names the person through the master")
                .isEqualTo("action " + ZenitPrincipalKind.SPOKEN_FOR.id() + " " + ZenitPrincipalKind.LINKED_INSTALL.id()
                    + " " + person);
            settle(kuifje);
            awaitSyncs();
            assertThat(rowOf(masterApps("made-on-kuifje"), "made-on-kuifje")).as("step 11k: the master lists it")
                .contains(peer + "-" + madeThere[0]);
            settle(kuifje);

            // 11l. The master's assistant creates from the same template by its code, naming Kuifje's host by its code
            //      as every creating tool names a host: the call is carried to Kuifje, which makes the app there.
            String kuifjeHostCode = after("code ", kuifje.ask("code " + HostModel.MODEL_ID + " " + kuifjeHost));
            McpHttpSession.Answer tooled = master.call("app_create_from_template", Map.of("template", templateCode,
                "name", "tooled-on-kuifje", AppKindWrites.HOST, kuifjeHostCode));
            assertThat(tooled.error()).as("step 11l: " + tooled.text()).isFalse();
            assertThat(kuifje.ask("named tooled-on-kuifje")).as("step 11l: made on Kuifje").startsWith("named ");
            settle(kuifje);

            // 11m. Put something online's service create of a game template Kuifje holds runs ON Kuifje: Kuifje judges
            //      the input before any run starts (a name left empty is refused on its field and nothing runs), then
            //      the master's run follows Kuifje's to its end and Kuifje holds the app, made on its own host.
            String[] game = after("template ", kuifje.ask("template carried-game game")).split(" ");
            String gameKey = peer + "-" + game[0];
            settle(kuifje);
            awaitSyncs();
            Map<String, Object> served = new LinkedHashMap<>();
            served.put(InstanceTemplateOperations.NAME.getName(), "");
            served.put(InstanceTemplateOperations.HOST_ID.getName(), String.valueOf(kuifjeHost));
            served.put(InstanceTemplateOperations.VARIABLES, Map.of());
            served.put(PutOnline.PORTS, Map.of("game", ""));
            served.put(PutOnline.GAME_ADDRESS.getName(), "");
            Violations unnamedService = assertThrows(Violations.class, () -> OperationPipeline.invoke(OperationRequest
                .of(PutOnline.PUT_SERVICE_ONLINE, CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                .subjectKeys(List.of(gameKey)).form(served)));
            assertThat(unnamedService.all()).as("step 11m: refused by Kuifje on the name field")
                .extracting(Violation::path).containsExactly(InstanceTemplateOperations.NAME.getName());
            assertThat(kuifje.ask("named served-on-kuifje")).as("step 11m: nothing ran").isEqualTo("none");
            //      The wizard's Next on its Options step (the validation lane the panel's step route asks) answers
            //      the Ports step's summary as Kuifje judged the answers: the name, Kuifje's own host by its name,
            //      then the template's port; nothing runs.
            served.put(InstanceTemplateOperations.NAME.getName(), "served-on-kuifje");
            List<FormStep> serviceSteps = PutOnline.PUT_SERVICE_ONLINE.input().form().steps();
            FormStep portsStep = serviceSteps.stream().filter(step -> step.id().equals(PutOnline.PORTS)).findFirst()
                .orElseThrow();
            List<String> beforePorts = serviceSteps.subList(0, serviceSteps.indexOf(portsStep)).stream()
                .flatMap(step -> step.entryNames().stream()).toList();
            int beforeSummary = relay.accepted();
            List<SummaryLine> summarized = OperationPipeline.validate(OperationRequest.of(PutOnline.PUT_SERVICE_ONLINE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjectKeys(List.of(gameKey))
                .form(served), beforePorts, portsStep);
            assertThat(relay.accepted()).as("step 11m: the summary was asked of Kuifje").isGreaterThan(beforeSummary);
            assertThat(summarized).extracting(line -> english(line.value()))
                .as("step 11m: the name, then Kuifje's host").startsWith("served-on-kuifje", ForkedHohenheim.FAKE_HOST);
            assertThat(summarized).as("step 11m: then the template's port").hasSizeGreaterThan(2);
            assertThat(kuifje.ask("named served-on-kuifje")).as("step 11m: still nothing ran").isEqualTo("none");
            served.put(InstanceTemplateOperations.NAME.getName(), "served-on-kuifje");
            Long serviceRun = OperationPipeline.invoke(OperationRequest.of(PutOnline.PUT_SERVICE_ONLINE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjectKeys(List.of(gameKey))
                .form(served)).run();
            assertThat(serviceRun).as("step 11m: the master runs it as a run of its own").isNotNull();
            OperationRun serviceEnded = CommittedWrites.awaitValue(OperationRunModel.MODEL_ID, Duration.ofSeconds(60),
                () -> {
                    OperationRun now = OperationRuns.of(serviceRun, TenantConduits.operator());
                    return now != null && now.status().isTerminal() ? now : null;
                });
            assertThat(serviceEnded).as("step 11m: the master's run ended").isNotNull();
            assertThat(serviceEnded.status()).as("step 11m: as Kuifje's did (%s)", serviceEnded.outcome())
                .isEqualTo(OperationRunStatus.SUCCEEDED);
            //      Its run says once where it runs (board FO136 Run): the run's own title, then "on Kuifje".
            assertThat(english(Objects.requireNonNull(serviceEnded.title(), "a titled run"))).as("step 11m: titled")
                .endsWith(" on Kuifje");
            String[] servedThere = after("named ", kuifje.ask("named served-on-kuifje")).split(" ");
            assertThat(servedThere[1]).as("step 11m: on Kuifje's own host").isEqualTo(String.valueOf(kuifjeHost));
            assertThat(CodeHomes.peerOf(servedThere[2])).as("step 11m: its code lives on Kuifje").isEqualTo(peer);
            settle(kuifje);

            // 11n. Put something online with an access list, on a template Kuifje holds: the master's form offers
            //      Kuifje's access lists by Kuifje's ids and none of the master's own; Kuifje judges the chosen key
            //      through its own pick, so a list it does not hold is refused on that field and its own one passes.
            int kuifjeList = Integer.parseInt(after("access-list ", kuifje.ask("access-list kuifje-staff")));
            Row masterList = Models.get(AccessListModel.class).createEmptyRow();
            masterList.set(AccessListModel.NAME, "master-only");
            Models.get(AccessListModel.class).save(masterList);
            settle(kuifje);
            awaitSyncs();
            String listEntry = SiteModel.ACCESS_LIST_ID.getInputName();
            FormEntry listPick = OperationPipeline.inputForm(OperationRequest.of(PutOnline.PUT_ONLINE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjectKeys(List.of(templateKey)))
                .findEntry(listEntry);
            assertThat(listPick).as("step 11n: an access list choice").isInstanceOf(Select.class);
            Map<String, Object> listChoices = new LinkedHashMap<>();
            for (FieldOption<?> option : ((OptionSource.Static<?>) ((Select<?>) Objects.requireNonNull(listPick))
                    .options()).options()) {
                listChoices.put(english(option.label()), option.value());
            }
            Map<String, Object> keptLists = new LinkedHashMap<>();
            for (Row list : PeerRecords.rowsOf(peer, Models.get(AccessListModel.class))) {
                keptLists.put(String.valueOf((Object) list.get(AccessListModel.NAME)), list.get(AccessListModel.ID));
            }
            assertThat(listChoices).as("step 11n: Kuifje's lists by Kuifje's ids").isEqualTo(keptLists)
                .containsEntry("kuifje-staff", kuifjeList).doesNotContainKey("master-only");
            //      The drawn choice keeps what the pick says when it offers nothing, as Kuifje's own form says it.
            assertThat(english(Objects.requireNonNull(((Select<?>) listPick).emptyReason(
                EditContext.of(TenantConduits.operator()))))).as("step 11n: the pick's own empty words")
                .isEqualTo("No access lists yet. Make one under Access; you can pick it on the site later.");
            Violations foreign = assertThrows(Violations.class, () -> OperationPipeline.validate(OperationRequest
                .of(PutOnline.PUT_ONLINE, CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                .subjectKeys(List.of(templateKey)).form(Map.of(listEntry, String.valueOf(kuifjeList + 100_000))),
                List.of(listEntry)));
            assertThat(foreign.all()).as("step 11n: a list Kuifje does not hold is refused there")
                .extracting(Violation::path).containsExactly(listEntry);
            OperationPipeline.validate(OperationRequest.of(PutOnline.PUT_ONLINE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).subjectKeys(List.of(templateKey))
                .form(Map.of(listEntry, String.valueOf(kuifjeList))), List.of(listEntry));
            Models.get(AccessListModel.class).delete(masterList);

            // 11o. App update pressed on the master's page of Kuifje's app whose template declares an update script
            //      runs that script inside the app ON Kuifje, and Kuifje's history names the person through the
            //      master. Whether the app has a script is Kuifje's to tell: the master's own template of that id is
            //      never read for it.
            String updating = after("app ", kuifje.ask("update-app carried-update")).split(" ")[0];
            settle(kuifje);
            awaitSyncs();
            String updateKey = peer + "-" + updating;
            assertThat(asAdministrator("/admin/" + HohenheimSlugs.INSTANCES + "/" + updateKey + "/page/"
                + RecordOverview.SLUG).body()).as("step 11o: App update is offered")
                .contains(InstanceOperations.APP_UPDATE.id().getPath());
            assertThat(kuifje.ask("updates " + updating)).as("step 11o: never updated").isEqualTo("updates 0");
            assertThat(pressOnPage(HohenheimSlugs.INSTANCES, InstanceOperations.APP_UPDATE, updateKey))
                .as("step 11o: the page's App update answered").isNotNull();
            assertThat(kuifje.ask("updates " + updating)).as("step 11o: the script ran inside the app on Kuifje")
                .isEqualTo("updates 1 " + ForkedHohenheim.Child.UPDATE_SCRIPT);
            assertThat(kuifje.ask("last-action")).as("step 11o: Kuifje names the person through the master")
                .isEqualTo("action " + ZenitPrincipalKind.SPOKEN_FOR.id() + " " + ZenitPrincipalKind.LINKED_INSTALL.id()
                    + " " + person);
            settle(kuifje);

            // 11p. Move host on the master's page of Kuifje's app: its dialog's host entry offers Kuifje's hosts by
            //      Kuifje's ids, as the master keeps them, and none of the master's. A move to the host the app runs on
            //      is refused BY KUIFJE in its own words and nothing moves; a move to Kuifje's other host is made ON
            //      Kuifje, which names the person through the master.
            int otherHost = Integer.parseInt(after("host ", kuifje.ask("fake-host kuifje-other-host")));
            String mover = after("app ", kuifje.ask("fake-app carried-mover")).split(" ")[0];
            settle(kuifje);
            awaitSyncs();
            String moverKey = peer + "-" + mover;
            assertThat(asAdministrator("/admin/" + HohenheimSlugs.INSTANCES + "/" + moverKey + "/page/"
                + RecordOverview.SLUG).body()).as("step 11p: Move host is offered")
                .contains(InstanceOperations.MIGRATE.id().getPath());
            FormEntry destination = OperationPipeline.inputForm(OperationRequest.of(InstanceOperations.MIGRATE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjectKeys(List.of(moverKey)))
                .findEntry(InstanceOperations.TARGET_HOST.name());
            assertThat(destination).as("step 11p: a host choice").isInstanceOf(Select.class);
            Map<String, Object> moveChoices = new LinkedHashMap<>();
            for (FieldOption<?> option : ((OptionSource.Static<?>) ((Select<?>) Objects.requireNonNull(destination))
                    .options()).options()) {
                moveChoices.put(english(option.label()), option.value());
            }
            Map<String, Object> keptDestinations = new LinkedHashMap<>();
            for (KeptRow host : PeerRecords.rowsOf(peer, Models.get(HostModel.class))) {
                keptDestinations.put(host.title(), String.valueOf((Object) host.get(HostModel.ID)));
            }
            assertThat(moveChoices).as("step 11p: Kuifje's hosts by Kuifje's ids").isEqualTo(keptDestinations)
                .containsValues(String.valueOf(kuifjeHost), String.valueOf(otherHost));
            int beforeMove = relay.accepted();
            Violations sameHost = assertThrows(Violations.class, () -> OperationPipeline.invoke(OperationRequest
                .of(InstanceOperations.MIGRATE, CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                .subjectKeys(List.of(moverKey))
                .form(Map.of(InstanceOperations.TARGET_HOST.name(), String.valueOf(kuifjeHost)))));
            assertThat(sameHost.all()).as("step 11p: correct the destination on the form").extracting(Violation::path)
                .containsExactly(InstanceOperations.TARGET_HOST.name());
            assertThat(relay.accepted()).as("step 11p: asked of Kuifje").isGreaterThan(beforeMove);
            assertThat(words(sameHost)).as("step 11p: refused in Kuifje's words").isEqualTo(english(
                HohenheimMicrocopy.VIOLATIONS.of("migrate_same_host").withArg("name", "carried-mover")));
            assertThat(after("named ", kuifje.ask("named carried-mover")).split(" ")[1])
                .as("step 11p: nothing moved").isEqualTo(String.valueOf(kuifjeHost));
            assertThat(PanelResourceCalls.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES,
                    InstanceOperations.MIGRATE.id(), moverKey,
                    Map.of(InstanceOperations.TARGET_HOST.name(), String.valueOf(otherHost)),
                    CmsConfirmation.PLAIN_PROOF, TenantConduits.operator()).result())
                .as("step 11p: the page's Move host answered").isNotNull();
            assertThat(after("named ", kuifje.ask("named carried-mover")).split(" ")[1])
                .as("step 11p: moved on Kuifje").isEqualTo(String.valueOf(otherHost));
            assertThat(kuifje.ask("last-action")).as("step 11p: Kuifje names the person through the master")
                .isEqualTo("action " + ZenitPrincipalKind.SPOKEN_FOR.id() + " " + ZenitPrincipalKind.LINKED_INSTALL.id()
                    + " " + person);
            settle(kuifje);
            awaitSyncs();

            // 11q. The choices read what the master keeps of Kuifje ONCE per drawn choice: drawing the move's form (its
            //      host and its database server) costs one statement on the kept records per choice more than drawing
            //      the snapshot's (a note, no choice) of the same app, and not one more with thirty more hosts kept.
            DatasourceProbe keptProbe = DatasourceProbe.on((SqlDatasource) Models.get(PeerRecordModel.class)
                .getResolvedDatasource());
            Runnable moveForm = () -> OperationPipeline.inputForm(OperationRequest.of(InstanceOperations.MIGRATE,
                CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjectKeys(List.of(moverKey)));
            Runnable noteForm = () -> OperationPipeline.inputForm(OperationRequest.of(InstanceOperations.SNAPSHOT,
                CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjectKeys(List.of(moverKey)));
            List<String> plantedHosts = new ArrayList<>();
            int noteReads;
            int fewReads;
            int manyReads;
            try (DatasourceProbe.Armed ignored = keptProbe.measuringOnlyThisThread()) {
                noteReads = keptProbe.statementsOf(noteForm).executedNaming(PeerRecordModel.TABLE);
                fewReads = keptProbe.statementsOf(moveForm).executedNaming(PeerRecordModel.TABLE);
                for (int at = 0; at < 30; at++) {
                    String hostKey = String.valueOf(900_000 + at);
                    plantedHosts.add(hostKey);
                    PeerRecords.keep(peer, HostModel.MODEL_ID, hostKey, "planted-host-" + at,
                        Zenit.DRY.toJson(Map.of("id", 900_000 + at, "name", "planted-host-" + at)));
                }
                manyReads = keptProbe.statementsOf(moveForm).executedNaming(PeerRecordModel.TABLE);
            } finally {
                Models.get(PeerRecordModel.class).find().where(PeerRecordModel.PEER.eq(peer))
                    .where(PeerRecordModel.MODEL.eq(HostModel.MODEL_ID.toString()))
                    .where(PeerRecordModel.RECORD_KEY.in(plantedHosts)).delete();
            }
            assertThat(fewReads).as("step 11q: one read of the kept records for each of the two choices")
                .isEqualTo(noteReads + 2);
            assertThat(manyReads).as("step 11q: flat as the kept hosts grow").isEqualTo(fewReads);

            // 11r. Kuifje's apps' live memory and CPU on the master's page: the overview draws them as a local app's
            //      overview does. The app Kuifje stopped (step 11) uses none, said in words, from its kept state.
            assertThat(asAdministrator(appPage).body()).as("step 11r: a stopped app's gauges say it uses none")
                .contains("It is not running, so it uses none.").doesNotContain("hh-instance-gauges");
            //      A running one gets the gauges element a local app's overview draws. Its link names the app by its
            //      key among every server's; the master opens Kuifje's OWN stats channel there with one prompt call,
            //      as the person, and the readings Kuifje's hub decodes arrive on the master's link in order, as data.
            String gaugedKey = after("app ", kuifje.ask("fake-app carried-gauges")).split(" ")[0];
            settle(kuifje);
            awaitSyncs();
            String gaugedList = peer + "-" + gaugedKey;
            assertThat(asAdministrator("/admin/" + HohenheimSlugs.INSTANCES + "/" + gaugedList + "/page/"
                + RecordOverview.SLUG).body()).as("step 11r: a running app's page draws the live gauges")
                .contains("hh-instance-gauges");
            //      Its Stats tab is served on the master too: the live charts of Kuifje's app, by the same key.
            HttpResponse<String> stats = asAdministrator("/admin/" + HohenheimSlugs.INSTANCES + "/" + gaugedList
                + "/page/" + HohenheimSlugs.Tab.STATS);
            assertThat(stats.statusCode()).as("step 11r: the master serves Kuifje's app's Stats tab").isEqualTo(200);
            assertThat(stats.body()).as("step 11r: its charts follow Kuifje's app by its key")
                .contains("data-hh-app-usage").contains(gaugedList);
            int beforeGauges = relay.accepted();
            FakeChannelLink<Object, Object> gauges = new FakeChannelLink<>(HohenheimChannels.INSTANCE_STATS,
                "held-gauges").principal(TenantConduits.operator().principal());
            ChannelHandler<Object, Object> gaugesLink = RelayedChannels.handler(gauges);
            gaugesLink.onOpen(gaugedList);
            assertThat(relay.accepted()).as("step 11r: one call opened it on Kuifje").isEqualTo(beforeGauges + 1);
            String gaugesStream = streamOpened(relay, beforeGauges);
            assertThat(kuifje.ask("push-stats " + gaugedKey + " 268435456")).as("step 11r: Kuifje's hub reads")
                .isEqualTo("pushed true");
            assertThat(kuifje.ask("push-stats " + gaugedKey + " 536870912")).as("step 11r: and reads again")
                .isEqualTo("pushed true");
            List<String> memories = new ArrayList<>();
            List<Object> samples = gauges.awaitSubmitted(frame -> frame instanceof Map<?, ?>, 2,
                Duration.ofSeconds(10));
            for (Object sample : samples) {
                memories.add(String.valueOf(((Map<?, ?>) sample).get(HohenheimStatsFunctions.Metric.MEMORY.key())));
            }
            assertThat(memories).as("step 11r: both readings, in order").containsExactly("268435456", "536870912");
            //      The page is left: the end is carried, and Kuifje's hub holds no viewer of the app any more. The end
            //      travels beside the close, never waited for, and Kuifje may end the stream first (a reading the closed
            //      link no longer takes ends it there): the journey waits for that call at the relay before it counts.
            int beforeLeave = relay.accepted();
            gauges.close();
            gaugesLink.onClose();
            awaitEndCarried(relay, beforeLeave, gaugesStream, "step 11r");
            assertThat(kuifje.ask("stats-viewers " + gaugedKey + " 0")).as("step 11r: Kuifje's hub is released")
                .isEqualTo("viewers 0");
            assertThat(RelayedChannels.relaying()).as("step 11r: nothing relayed here").isZero();
            //      A person who is given nothing on Kuifje is refused before anything is sent, as of a server that is
            //      not linked: its name is not told.
            int beforeStranger = relay.accepted();
            DomainRefusal strangerGauges = assertThrows(DomainRefusal.class, () -> RelayedChannels.handler(
                new FakeChannelLink<>(HohenheimChannels.INSTANCE_STATS, "stranger-gauges").principal(
                    new UserPrincipal(stranger, "Cluster Stranger"))).onOpen(gaugedList));
            assertThat(strangerGauges.getMessage()).as("step 11r: refused in words").isEqualTo("The server"
                + " this is kept on is no longer linked to this server; nothing was changed.");
            assertThat(relay.accepted()).as("step 11r: nothing sent for it").isEqualTo(beforeStranger);
            //      Its console is served on the master too, the one console Kuifje's own page shows: the Console tab
            //      opens the console channel by the app's key, and a link of it opens Kuifje's own console there with
            //      one prompt call, as the person; what the app prints there arrives on the master's link as text,
            //      the plain console's newlines made terminal line ends. Its kept episodes are Kuifje's, read there.
            HttpResponse<String> console = asAdministrator("/admin/" + HohenheimSlugs.INSTANCES + "/" + gaugedList
                + "/page/" + HohenheimSlugs.Tab.CONSOLE);
            assertThat(console.statusCode()).as("step 11r: the master serves Kuifje's app's Console tab")
                .isEqualTo(200);
            assertThat(console.body()).as("step 11r: its terminal follows Kuifje's app's console by its key")
                .contains("<pl-terminal").contains(HohenheimChannels.INSTANCE_CONSOLE.getId().toString())
                .contains(gaugedList).contains("console_command_instance");
            int beforeConsole = relay.accepted();
            FakeChannelLink<Object, Object> terminal = new FakeChannelLink<>(HohenheimChannels.INSTANCE_CONSOLE,
                "held-console").principal(TenantConduits.operator().principal());
            ChannelHandler<Object, Object> terminalLink = RelayedChannels.handler(terminal);
            terminalLink.onOpen(gaugedList);
            assertThat(relay.accepted()).as("step 11r: one call opened the console on Kuifje")
                .isEqualTo(beforeConsole + 1);
            String consoleStream = streamOpened(relay, beforeConsole);
            assertThat(kuifje.ask("push-console " + gaugedKey + " Server started"))
                .as("step 11r: the app prints on Kuifje").isEqualTo("pushed true");
            assertThat(terminal.awaitSubmitted(frame -> String.valueOf(frame).contains("Server started"), 1,
                Duration.ofSeconds(10))).as("step 11r: what it printed, as the terminal writes it")
                .anySatisfy(frame -> assertThat(frame).isEqualTo("Server started\r\n"));
            int beforeConsoleLeave = relay.accepted();
            terminal.close();
            terminalLink.onClose();
            awaitEndCarried(relay, beforeConsoleLeave, consoleStream, "step 11r");
            assertThat(RelayedChannels.relaying()).as("step 11r: the console is no longer relayed here").isZero();
            //      Kuifje not answering for a moment, the tab still opens: its terminal stands and the episodes'
            //      card says in words that Kuifje's kept episodes could not be read, never "none kept".
            relay.retarget(closedPort());
            HttpResponse<String> unread = asAdministrator("/admin/" + HohenheimSlugs.INSTANCES + "/" + gaugedList
                + "/page/" + HohenheimSlugs.Tab.CONSOLE);
            relay.retarget(kuifje.port());
            assertThat(unread.statusCode()).as("step 11r: the Console tab opens while its episodes are unread")
                .isEqualTo(200);
            assertThat(unread.body()).as("step 11r: the live console stands, the episodes said unread")
                .contains("<pl-terminal").contains("data-console-episodes-unreadable")
                .contains("The stored console output could not be read now.")
                .doesNotContain("No stored console output yet.");

            // 11s. Create database on the master asks the server first (board FO136 New-Database): this server, then
            //      Kuifje; drawn for Kuifje, its host choice is Kuifje's own hosts by Kuifje's ids, none of the
            //      master's, and the form submits to the same address naming Kuifje.
            String newDatabase = "/admin/" + HohenheimSlugs.DATABASES + "/new";
            String localForm = asAdministrator(newDatabase).body();
            assertThat(localForm).as("step 11s: the choice is drawn first").contains("data-cms-place-choice")
                .contains("data-cms-place=\"" + peer + "\"").contains("Kuifje").contains("This server.");
            String kuifjeForm = asAdministrator(newDatabase + "?" + PlacedCreates.PARAM + "=" + peer).body();
            assertThat(kuifjeForm).as("step 11s: drawn for Kuifje, its hosts").contains(ForkedHohenheim.FAKE_HOST)
                .contains(PlacedCreates.PARAM + "=" + peer);
            //      The form reads what the master keeps of Kuifje as often for three linked servers as for one.
            DatasourceProbe formProbe = DatasourceProbe.on((SqlDatasource) Models.get(PeerRecordModel.class)
                .getResolvedDatasource());
            String kuifjeFormPath = newDatabase + "?" + PlacedCreates.PARAM + "=" + peer;
            DatasourceProbe.Statements formOne = quietStatements(formProbe, () -> asAdministrator(kuifjeFormPath));
            List<UUID> others = new ArrayList<>();
            DatasourceProbe.Statements formThree;
            try {
                others.add(plant("gaston", "https://gaston.cluster.test"));
                others.add(plant("lagaffe", "https://lagaffe.cluster.test"));
                formThree = quietStatements(formProbe, () -> asAdministrator(kuifjeFormPath));
            } finally {
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.in(others)).delete();
            }
            for (String table : List.of(PeerRecordModel.TABLE, "linked_servers")) {
                assertThat(formThree.executedNaming(table)).as("step 11s: the form reads %s as often for three"
                    + " servers", table).isEqualTo(formOne.executedNaming(table)).isPositive();
            }
            //      A linked server that never told it makes databases (an older build, or its databases role off) is
            //      not offered, and the form asked for it anyway says so in words and draws nothing.
            UUID unserved = plant("gaston", "https://gaston.cluster.test");
            try {
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(unserved))
                    .assign(LinkedServerModel.BUILD, LinkedServers.ownVersion()).updateAll();
                assertThat(asAdministrator(newDatabase).body()).as("step 11s: offered only where databases are made")
                    .contains("data-cms-place=\"" + peer + "\"").doesNotContain("data-cms-place=\"" + unserved + "\"");
                HttpResponse<String> unservedForm = asAdministrator(newDatabase + "?" + PlacedCreates.PARAM + "="
                    + unserved);
                assertThat(unservedForm.statusCode()).as("step 11s: refused").isEqualTo(404);
                assertThat(unservedForm.body()).as("step 11s: in words")
                    .contains("gaston has no Databases list, so nothing can be made there.");
            } finally {
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(unserved)).delete();
            }

            // 11t. A name Kuifje refuses comes back on the name field, in Kuifje's words, on the form drawn for
            //      Kuifje again (board FO136 Refusal); Kuifje makes nothing.
            Map<String, Object> database = new LinkedHashMap<>();
            // The child looks up one space-delimited name; the leading dash alone makes this one invalid.
            String rejectedName = "-bad-name-";
            database.put(DatabaseModel.NAME.getName(), rejectedName);
            database.put(DatabaseModel.ENGINE.getName(), "postgres");
            database.put(DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_DEDICATED);
            database.put(DatabaseModel.DB_NAME.getName(), "shop_stats");
            database.put(DatabaseModel.HOST_ID.getName(), String.valueOf(kuifjeHost));
            PanelResourceCalls.Answer refusedDatabase = PanelResourceCalls.submitCreateForm(HohenheimSlugs.ADMIN,
                HohenheimSlugs.DATABASES, Map.of(PlacedCreates.PARAM, peer), database, TenantConduits.operator());
            assertThat(refusedDatabase.status()).as("step 11t: refused on the form").isEqualTo(422);
            assertThat(refusedDatabase.redirectedTo()).as("step 11t: still editing the draft").isNull();
            FormState refusedForm = (FormState) ((RenderTemplateResult) Objects.requireNonNull(refusedDatabase.result()))
                .get().get("form");
            var nameEntry = refusedForm.entries().stream().filter(field -> DatabaseModel.NAME.getName()
                .equals(field.name())).findFirst().orElseThrow();
            assertThat(nameEntry.value()).as("step 11t: the submitted name survives").isEqualTo(rejectedName);
            assertThat(nameEntry.violations()).extracting(violation -> violation.message().key())
                .containsExactly("database_name_invalid");
            assertThat(kuifje.ask("database " + rejectedName)).as("step 11t: nothing made on Kuifje").isEqualTo("none");
            //      A create of a list Kuifje does not keep (its sites role is off) carried there anyway is refused
            //      there in words, never as another version, and nothing is made.
            DomainRefusal unkept = assertThrows(DomainRefusal.class, () -> CarriedOperations.answered(PeerCalls.carry(
                peer, new PeerCalls.Call(PlacedCreateWrites.SURFACE, Map.of("panel", HohenheimSlugs.ADMIN, "resource",
                    HohenheimSlugs.SITES, "values", Map.of(SiteModel.NAME.getName(), "unkept-on-kuifje")),
                    TenantConduits.operator(), true))));
            assertThat(english(unkept.shown())).as("step 11t: Kuifje says it keeps no such list")
                .isEqualTo("That server has no such list, so nothing was made there.");

            // 11u. Created on Kuifje: Kuifje makes the database through its own create, names the person through
            //      the master, and the master's answer lands where the made database is shown: its Databases list,
            //      narrowed to Kuifje's, Kuifje's databases drawn beside its own (read as often for three servers).
            database.put(DatabaseModel.NAME.getName(), "made_on_kuifje");
            PanelResourceCalls.Answer madeDatabase = PanelResourceCalls.submitCreateForm(HohenheimSlugs.ADMIN,
                HohenheimSlugs.DATABASES, Map.of(PlacedCreates.PARAM, peer), database, TenantConduits.operator());
            assertThat(madeDatabase.status()).as("step 11u: made").isLessThan(400);
            assertThat(kuifje.ask("database made_on_kuifje")).as("step 11u: on Kuifje, as asked")
                .startsWith("database ").endsWith(" postgres " + DatabaseModel.PLACEMENT_DEDICATED);
            assertThat(kuifje.ask("last-action")).as("step 11u: Kuifje names the person through the master")
                .isEqualTo("action " + ZenitPrincipalKind.SPOKEN_FOR.id() + " " + ZenitPrincipalKind.LINKED_INSTALL.id()
                    + " " + person);
            //      Kuifje's history of it holds the person's create alone: the status its provisioning job stamps
            //      afterwards is that job's own outcome, the system's, never the person having changed it.
            List<String> databaseHistory = List.of(after("history ", kuifje.ask("database-history made_on_kuifje"))
                .split(";"));
            assertThat(databaseHistory.getFirst()).as("step 11u: the person's create")
                .isEqualTo("CREATE " + ZenitPrincipalKind.SPOKEN_FOR.id());
            assertThat(databaseHistory.subList(1, databaseHistory.size()))
                .as("step 11u: then the provisioning's stamp, the system's: %s", databaseHistory).isNotEmpty()
                .allMatch(change -> change.equals("UPDATE " + SystemPrincipal.INSTANCE.reference().storedKind()));
            assertThat(Models.get(DatabaseModel.class).find().noCache()
                .where(DatabaseModel.NAME.eq("made_on_kuifje")).first()).as("step 11u: nothing made here").isNull();
            settle(kuifje);
            awaitSyncs();
            String landing = Objects.requireNonNull(madeDatabase.redirectedTo(), "step 11u: the made create lands");
            assertThat(landing).as("step 11u: on the Databases list, narrowed to Kuifje")
                .startsWith("/admin/" + HohenheimSlugs.DATABASES).contains("filter.server=kuifje");
            //      Its row draws what Kuifje told of it, as Kuifje's own list draws it: its state glyph, the name it is
            //      shown by, no project, no app using it and no backup yet.
            assertThat(rowOf(asAdministrator(landing).body(), "made_on_kuifje"))
                .as("step 11u: the made database is shown there, as Kuifje's").contains("data-row-key=\"" + peer + "-")
                .contains("data-cms-health=").contains("No project").contains("No app").contains("Never");
            String databasesPath = "/admin/" + HohenheimSlugs.DATABASES;
            DatasourceProbe.Statements databasesOne = quietStatements(formProbe, () -> asAdministrator(databasesPath));
            List<UUID> databasePlants = new ArrayList<>();
            DatasourceProbe.Statements databasesThree;
            try {
                databasePlants.add(plant("gaston", "https://gaston.cluster.test"));
                databasePlants.add(plant("lagaffe", "https://lagaffe.cluster.test"));
                databasesThree = quietStatements(formProbe, () -> asAdministrator(databasesPath));
            } finally {
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.in(databasePlants)).delete();
            }
            for (String table : List.of(PeerRecordModel.TABLE, "linked_servers")) {
                assertThat(databasesThree.executedNaming(table)).as("step 11u: the list reads %s as often for three"
                    + " servers", table).isEqualTo(databasesOne.executedNaming(table)).isPositive();
            }

            // 11v. The master's assistant makes one on Kuifje the same way, naming Kuifje's host by its code: the
            //      call is carried to Kuifje under the same gate.
            McpHttpSession.Answer toolDatabase = master.call("database_set", Map.of("name", "tooled_on_kuifje",
                "engine", "postgres", DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_DEDICATED,
                DatabaseModel.DB_NAME.getName(), "tooled_stats", DatabaseRecordWrites.HOST, kuifjeHostCode));
            assertThat(toolDatabase.error()).as("step 11v: " + toolDatabase.text()).isFalse();
            assertThat(kuifje.ask("database tooled_on_kuifje")).as("step 11v: made on Kuifje").startsWith("database ");
            settle(kuifje);

            // 11w. The master's Database servers list shows Kuifje's beside its own, under Kuifje's name, its host
            //      by the name Kuifje keeps for it, its state as Kuifje told it (board FO136 Database-Engines), read
            //      as often for three servers as for one.
            String engineKey = after("engine ", kuifje.ask("engine kuifje-pg"));
            settle(kuifje);
            awaitSyncs();
            String engines = masterList(HohenheimSlugs.DATABASE_ENGINES, "kuifje-pg");
            assertThat(rowOf(engines, "kuifje-pg")).as("step 11w: Kuifje's database server, under Kuifje, on its host")
                .contains("Kuifje").contains(ForkedHohenheim.FAKE_HOST)
                .as("step 11w: THE ASSERTION -- who may use it and its kind, as Kuifje told them (S3.5)")
                .contains("Everyone may use it").contains("PostgreSQL");
            //      The Databases list's Database servers card names it too, under Kuifje, and keeps the servers the
            //      list's Server filter keeps: Kuifje's alone, none of Kuifje's for this server's own.
            assertThat(asAdministrator(databasesPath + "?filter.server=kuifje").body())
                .as("step 11w: the card names Kuifje's database server").contains("kuifje-pg").contains("on Kuifje");
            assertThat(asAdministrator(databasesPath + "?filter.server=robbedoes").body())
                .as("step 11w: and keeps the Server filter").doesNotContain("kuifje-pg");
            //      What the master keeps of it is what it IS, never its superuser password: that stays on Kuifje,
            //      where everything needing it runs.
            String keptEngine = PeerRecords.read(peer, DatabaseEngineModel.MODEL_ID, engineKey).document();
            assertThat(keptEngine).as("step 11w: the engine is kept").contains("kuifje-pg");
            assertThat(keptEngine.contains("kuifje-root-secret") || keptEngine.contains(
                DatabaseEngineModel.ROOT_PASSWORD.getName())).as("step 11w: its password is not").isFalse();
            String enginesPath = "/admin/" + HohenheimSlugs.DATABASE_ENGINES;
            DatasourceProbe.Statements enginesOne = quietStatements(formProbe, () -> asAdministrator(enginesPath));
            List<UUID> enginePlants = new ArrayList<>();
            DatasourceProbe.Statements enginesThree;
            try {
                enginePlants.add(plant("gaston", "https://gaston.cluster.test"));
                enginePlants.add(plant("lagaffe", "https://lagaffe.cluster.test"));
                enginesThree = quietStatements(formProbe, () -> asAdministrator(enginesPath));
            } finally {
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.in(enginePlants)).delete();
            }
            for (String table : List.of(PeerRecordModel.TABLE, "linked_servers")) {
                assertThat(enginesThree.executedNaming(table)).as("step 11w: the list reads %s as often for three"
                    + " servers", table).isEqualTo(enginesOne.executedNaming(table)).isPositive();
            }

            // 11x. Put something online on the master asks On which server first (board FO136 Put-Online): this
            //      server, then Kuifje. Drawn for Kuifje, its cards are every template Kuifje offers and no way out to
            //      a catalogue that could use none of them; nothing put online without a template is offered there (no
            //      carrier takes an operation without a subject to another server yet). A template card opens the
            //      wizard over Kuifje's template, whose run is carried there (step 11m), and an unlinked choice names
            //      no server.
            String putOnline = "/admin/" + HohenheimSlugs.PUT_ONLINE;
            assertThat(asAdministrator(putOnline).body()).as("step 11x: asks where first")
                .contains("data-cms-place-choice").contains("data-cms-place=\"" + peer + "\"")
                .contains("On which server").contains("data-hh-put-online-group=\""
                    + PutOnlineGroup.ADDRESS.token() + "\"");
            //      A linked server that told it offers none of its templates to be put online (an older build, or
            //      none it keeps may be) is not offered, as New database leaves out one that makes no databases.
            UUID offersNothing = plant("gaston", "https://gaston.cluster.test");
            try {
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(offersNothing))
                    .assign(LinkedServerModel.BUILD, LinkedServers.ownVersion()).updateAll();
                assertThat(asAdministrator(putOnline).body()).as("step 11x: offered only where a template is")
                    .contains("data-cms-place=\"" + peer + "\"")
                    .doesNotContain("data-cms-place=\"" + offersNothing + "\"");
            } finally {
                Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(offersNothing)).delete();
            }
            String onKuifje = putOnline + "?" + PlacedCreates.PARAM + "=" + peer;
            String kuifjeChooser = asAdministrator(onKuifje).body();
            assertThat(kuifjeChooser).as("step 11x: drawn for Kuifje, its templates").contains("carried-template")
                .contains("carried-game")
                .doesNotContain("data-hh-put-online-group=\"" + PutOnlineGroup.ADDRESS.token() + "\"")
                .doesNotContain("value=\"catalog\"");
            assertThat(asAdministrator(onKuifje + "&choice=template:carried-template").headers()
                    .firstValue("location").orElse("")).as("step 11x: its card opens the wizard over Kuifje's")
                .contains(PlacedCreates.PARAM + "=" + peer).contains("template=" + templateKey);
            assertThat(asAdministrator(onKuifje + "&choice=catalog").headers().firstValue("location"))
                .as("step 11x: no way out to a catalogue is offered there").isEmpty();
            String wizard = asAdministrator(onKuifje + "&template=" + templateKey).body();
            assertThat(wizard).as("step 11x: the wizard over Kuifje's template").contains("data-hh-put-online-what")
                .contains("carried-template").contains(templateKey).doesNotContain("data-cms-place-choice");

            // 12. Kuifje does not answer: its app's page says so once, since when, offers Try again (the Servers list's
            //     re-check of Kuifje's link) and none of Kuifje's verbs, and shows what the master remembers of it.
            List<String> offeredTabs = pagesLinked(asAdministrator(appPage).body(), appBase);
            assertThat(offeredTabs).as("step 12: the tabs its page offers while Kuifje answers").contains(
                HohenheimSlugs.Tab.CONSOLE, HohenheimSlugs.Tab.STATS, HohenheimSlugs.Tab.BACKUPS,
                HohenheimSlugs.Tab.MIGRATE);
            relay.retarget(closedPort());
            LinkedServers.sweep();
            awaitSyncs();
            //     A tab offered a moment ago says Kuifje does not answer, by its own address; one never offered for
            //     Kuifje's app stays not found. Red before: the Console tab was not found too, as every offer of a
            //     silent server's app is hidden and the tab asked those alone whether it is there.
            for (String tab : offeredTabs) {
                HttpResponse<String> silentTab = asAdministrator(appBase + "/page/" + tab);
                if (RecordOverview.SLUG.equals(tab)) {
                    assertThat(silentTab.statusCode()).as("step 12: its overview still opens").isEqualTo(200);
                    continue;
                }
                assertThat(silentTab.statusCode()).as("step 12: THE ASSERTION, %s is not available now, never not"
                    + " found", tab).isEqualTo(503);
                assertThat(silentTab.body()).as("step 12: %s names who does not answer", tab)
                    .contains("Kuifje does not answer now");
            }
            for (String never : List.of(HohenheimSlugs.Tab.FILES, HohenheimSlugs.Tab.SHELL)) {
                assertThat(asAdministrator(appBase + "/page/" + never).statusCode())
                    .as("step 12: %s was never offered for it", never).isEqualTo(404);
            }
            //     A live view of Kuifje's app opened now is refused before anything is sent, in those words too.
            int silentSent = relay.accepted();
            DomainRefusal silentGauges = assertThrows(DomainRefusal.class, () -> RelayedChannels.handler(
                new FakeChannelLink<>(HohenheimChannels.INSTANCE_STATS, "silent-gauges").principal(
                    TenantConduits.operator().principal())).onOpen(listKey));
            assertThat(silentGauges.getMessage()).as("step 12: a live view says Kuifje does not answer")
                .startsWith("Kuifje does not answer since ");
            assertThat(relay.accepted()).as("step 12: no live view was sent for").isEqualTo(silentSent);
            String silentPage = asAdministrator(appPage).body();
            //     Its template stays in the catalog and offers no create; a create asked anyway is refused before it
            //     is sent, in the words Kuifje's pages say it with, and nothing is made there.
            String silentCatalog = asAdministrator("/admin/" + HohenheimSlugs.INSTANCE_TEMPLATES).body();
            DomainRefusal silentCreate = assertThrows(DomainRefusal.class, () -> OperationPipeline.invoke(
                OperationRequest.of(InstanceTemplateOperations.CREATE_INSTANCE_FROM_TEMPLATE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                    .subjectKeys(List.of(templateKey)).form(Map.of(InstanceTemplateOperations.NAME.getName(),
                        "silent-on-kuifje", InstanceTemplateOperations.HOST_ID.getName(),
                        String.valueOf(kuifjeHost)))));
            relay.retarget(kuifje.port());
            assertThat(silentCatalog).as("step 12: the catalog keeps Kuifje's template").contains("carried-template")
                .doesNotContain(InstanceTemplateOperations.CREATE_INSTANCE_FROM_TEMPLATE.id().getPath());
            // The operation's preflight gets the same dated refusal as a live view, before any create is sent.
            assertThat(silentCreate.reason()).as("step 12: refused before dispatch")
                .isEqualTo(ZenitRefusalReason.OPERATION_UNAVAILABLE);
            assertThat(silentCreate.externalReceiptKey()).as("step 12: no receipt spent on validation").isNull();
            assertThat(english(silentCreate.shown())).as("step 12: a create says Kuifje does not answer")
                .startsWith("Kuifje does not answer since ").endsWith(". Nothing can be changed until Kuifje answers.");
            assertThat(kuifje.ask("named silent-on-kuifje")).as("step 12: nothing made there").isEqualTo("none");
            assertThat(silentPage).as("step 12: the page says Kuifje does not answer")
                .contains("Kuifje does not answer since")
                .contains("Nothing can be changed until Kuifje answers.").contains("What Robbedoes remembers")
                .contains(LinkedServerParts.CHECK.id().getPath()).contains("Try again");
            assertThat(silentPage).as("step 12: and offers no verb").doesNotContain("deploy_instance")
                .doesNotContain("restart_instance").doesNotContain("stop_instance");
            //     An operation that does not run where its subject lives is refused on Kuifje's app, sending nothing.
            DomainRefusal capture = assertThrows(DomainRefusal.class, () -> OperationPipeline.invoke(OperationRequest
                .of(InstanceOperations.CAPTURE_TEMPLATE, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).subjectKeys(List.of(listKey))));
            assertThat(capture.reason()).as("step 12: a capture of Kuifje's app is no record here")
                .isEqualTo(ZenitRefusalReason.NOT_FOUND);
            LinkedServers.sweep();
            awaitSyncs();
            assertThat(stateOf(only())).as("step 12: Kuifje answers again").isNotEqualTo(LinkState.NOT_ANSWERING);

            assertThat(remove(only())).isEqualTo(LinkedServers.Removal.LEFT.token());
        } finally {
            try {
                kuifje.close();
            } finally {
                forgetLinks();
            }
        }
    }

    /**
     * A managed server's speed on its master (board FO178): Kuifje measures itself and keeps its runs, and the
     * master's operator, who works on the master, opens Kuifje's Speed tab there, measures Kuifje with the stand-in
     * program, sees the run and its numbers, stops one, and reads Kuifje's row beside the others from what Kuifje told;
     * a Kuifje on a build without speed reads "not known on this build", a silent one its last told numbers with their
     * date; the assistant measures Kuifje by its server's code; and a page that does not show speed asks Kuifje
     * nothing. Every number is scored against the master's reference, the stand-in's here.
     */
    @Test
    void aManagedServersSpeedIsMeasuredThereAndShownOnItsMaster(@TempDir Path directory, TestReporter reporter)
            throws Exception {
        Path work = Files.createDirectories(directory.resolve("speed"));
        Path control = work.resolve("control.properties");
        Path mode = work.resolve("mode");
        Files.writeString(mode, "");
        // The stand-in's steps take no real time: its scores come from its units, never from the clock.
        SpeedStandIn.control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor", "stepMillis", "0"));
        Path archive = SpeedStandIn.pack(work, control, mode);
        SpeedResults.Reference referenceBefore = SpeedResults.REFERENCE.installed();
        SpeedResults.REFERENCE.install(() -> ReferenceTable.Lookup.of(SpeedStandIn.reference()));
        ForkedHohenheim kuifje = boot(directory, directory.resolve("kuifje.db"), true, reporter);
        relay.retarget(kuifje.port());
        try {
            // 1. Kuifje runs a build before carried reads when it is linked (no zenit:read surface: the read answers
            //    404 unknown call, as such a build really does): its row beside the master's machines reads "not
            //    known on this build", and its Speed tab on the master says so from that real answer, never an error
            //    page and never "did not answer", offering nothing to press.
            String kuifjeHost = after("host ", kuifje.ask("speed-stand-in " + archive + " "
                + Files.createDirectories(work.resolve("kuifje-data"))));
            assertThat(kuifje.ask("speed-older surface")).isEqualTo("ok");
            add(codeOf(kuifje.ask("offer")));
            awaitSyncs();
            String peer = ClusterRecords.peerKey(only());
            String listKey = peer + "-" + kuifjeHost;
            String tab = "/admin/" + HohenheimSlugs.HOSTS + "/" + listKey + "/page/" + HohenheimSlugs.Tab.SPEED;
            SpeedMachines.Machine older = kuifjeMachine();
            assertThat(older.known().known()).as("step 1: a build without speed")
                .isEqualTo(SpeedKnown.NOT_KNOWN_ON_BUILD);
            assertThat(english(Objects.requireNonNull(SpeedParts.rowOf(older).measured()))).as("step 1: in words")
                .isEqualTo("Not known on this build of Kuifje");
            HttpResponse<String> olderTab = asAdministrator(tab);
            assertThat(olderTab.statusCode()).as("step 1: the tab answers").isEqualTo(200);
            HohenheimShown.TEXT.assertNothingBroken("step 1: the older build's tab", ShownText.of(olderTab.body()));
            assertThat(olderTab.body()).as("step 1: saying why, nothing to press").contains("data-hh-speed-told")
                .contains("Not known on this build of Kuifje").contains("runs a build that does not know this question")
                .doesNotContain("Kuifje did not answer").doesNotContain("data-hh-speed-measure");
            //    The build after carried reads and before this read (5cfbf710c) answers the read with CarriedReads'
            //    refusal of a read it does not serve: the same words.
            assertThat(kuifje.ask("speed-older read")).isEqualTo("ok");
            assertThat(shown(tab)).as("step 1: a build with carried reads, without this one")
                .contains("Not known on this build of Kuifje").doesNotContain("Kuifje did not answer")
                .doesNotContain("data-hh-speed-measure");

            // 1b. Kuifje under an older master: a master that does not declare the speed state kind skips it as not
            //     declared there, keeps nothing of it and stays in step with everything else.
            assertThat(kuifje.ask("speed-older off")).isEqualTo("ok");
            SharedStates.withdraw(SpeedStates.KIND);
            try {
                LinkedServers.sweep();
                awaitSyncs();
                assertThat(stateOf(only())).as("step 1b: Kuifje reachable").isEqualTo(LinkState.REACHABLE);
                assertThat((String) only().get(LinkedServerModel.SKIPPED)).as("step 1b: the kind named as skipped")
                    .contains(SpeedStates.KIND.toString());
                assertThat(PeerRecords.everyPeer(SpeedStates.KIND)).as("step 1b: nothing of it kept").isEmpty();
            } finally {
                SpeedStates.declare();
            }

            // 2. Kuifje's build knows speed now: its tab on the master is read where Kuifje's machine lives, never
            //    measured, with Measure now offered; its row beside the others says "Never measured".
            LinkedServers.sweep();
            awaitSyncs();
            SpeedMachines.Machine never = kuifjeMachine();
            assertThat(never.known().known()).as("step 2: live").isEqualTo(SpeedKnown.LIVE);
            assertThat(english(Objects.requireNonNull(SpeedParts.rowOf(never).measured())))
                .as("step 2: never measured").isEqualTo("Never measured");
            assertThat(shown(tab)).as("step 2: Kuifje's tab on the master")
                .contains("Never measured.").contains("data-hh-speed-measure")
                .doesNotContain("data-hh-speed-told");

            // 2b. Kuifje's SSH keys on the master are read there too, and named there: the name is Kuifje's own.
            String key = "SHA256:kuifje0000000000000000000000000000000000000";
            assertThat(kuifje.ask("ssh-key root " + key)).isEqualTo("ok");
            String keys = "/admin/" + HohenheimSlugs.HOSTS + "/" + listKey + "/page/" + HohenheimSlugs.Tab.SSH_KEYS;
            assertThat(shown(keys)).as("step 2b").contains("SHA256:kuifje00", "No name", "Name it")
                .contains("When a key was used is not known");
            OperationPipeline.invoke(OperationRequest.of(SystemOperations.NAME_SSH_KEY,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjectKeys(List.of(listKey))
                .invocation(Uuids.v7()).form(Map.of(SystemOperations.SSH_KEY.getName(), key,
                    SystemOperations.SSH_KEY_NAME.getName(), "Jelle, laptop"))).run();
            assertThat(shown(keys)).as("step 2b: named at Kuifje").contains("Jelle, laptop", "Change the name")
                .doesNotContain("No name");

            // 2c. Kuifje's recovery sheet on the master, drawn from what it remembers, so it is there when Kuifje is not:
            //     where its storage is and how it is brought back, and that its key is told to no other server.
            assertThat(kuifje.ask("recovery-storage offsite-kuifje secret-of-kuifje")).isEqualTo("ok");
            settle(kuifje);
            assertThat(shown("/admin/" + HohenheimSlugs.HOSTS + "/" + listKey + "/page/"
                    + HohenheimSlugs.Tab.RECOVERY_SHEET)).as("step 2c")
                .contains("https://s3.example.test", "offsite-kuifje", "control-plane/control-plane-20270101-033000.zrec",
                    "rclone --config /root/recovery.conf lsf", "tells its secrets to no other server", "allow_private_networks")
                .doesNotContain("secret-of-kuifje").doesNotContain("data-hh-recovery-key=")
                .doesNotContain("data-hh-recovery-download");

            // 3. The master's operator measures Kuifje from the master: the run is the master's own, carried to
            //    Kuifje, which measures itself and keeps the run; Kuifje's tab and row on the master then show that
            //    run and its numbers (one core 200 on the stand-in's scale), the disk part left out staying empty.
            Long measuring = OperationPipeline.invoke(OperationRequest.of(SpeedOperations.MEASURE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjectKeys(List.of(listKey))
                .invocation(Uuids.v7()).form(Map.of("without_disk", "true"))).run();
            assertThat(measuring).as("step 3: a run of the master's own").isNotNull();
            assertThat(english(Objects.requireNonNull(endedRun(measuring).outcome()))).as("step 3: measured")
                .contains("Measured");
            assertThat(kuifje.ask("speed-runs")).as("step 3: Kuifje keeps the run").startsWith("runs measured");
            settle(kuifje);
            SpeedParts.SpeedRow told = SpeedParts.rowOf(kuifjeMachine());
            assertThat(english(Objects.requireNonNull(told.numbers().get(Family.ONE_CORE.key()))))
                .as("step 3: its row, from what Kuifje told").isEqualTo("200");
            assertThat(told.numbers()).as("step 3: the disk part left out stays empty")
                .doesNotContainKey(Family.DISK.key());
            assertThat(told.host()).as("step 3: the row opens Kuifje's tab").isEqualTo(listKey);
            // The counts Kuifje told cross the link as small JSON numbers and are read as the counts they are: its
            // row says its threads as its tab does, never "cores not known"; which Hohenheim holds it is its own
            // piece after the name, never part of its hardware line.
            assertThat(english(Objects.requireNonNull(told.cell().line()))).as("step 3: its hardware line")
                .isEqualTo("Stand-in CPU 9000, 4 threads").doesNotContain("on ");
            assertThat(english(Objects.requireNonNull(told.cell().where()))).as("step 3: where it is held")
                .isEqualTo("on " + kuifjeMachine().server());
            assertThat(shown(tab)).as("step 3: the run and its numbers on the master")
                .containsPattern("data-hh-speed-run-number[^>]*>200<")
                .as("step 3: its tab's processor line counts the same threads").contains("4 threads");

            // 4. A measurement started from the master is stopped from the master: the stop reaches Kuifje's run,
            //    which keeps nothing, and the master's run ends stopped.
            SpeedStandIn.control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor", "stepMillis", "40"));
            Long stopping = OperationPipeline.invoke(OperationRequest.of(SpeedOperations.MEASURE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjectKeys(List.of(listKey))
                .invocation(Uuids.v7()).form(Map.of("without_disk", "true"))).run();
            Poll.until("step 4: Kuifje's program said its process", Duration.ofSeconds(60),
                () -> !speedAsk(kuifje, "speed-pid").equals("pid none"));
            assertThat(OperationPipeline.invoke(OperationRequest.of(SpeedOperations.STOP,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).subjectKeys(List.of(listKey))
                .invocation(Uuids.v7())).value()).as("step 4: the stop is said").isNotNull();
            assertThat(english(Objects.requireNonNull(endedRun(Objects.requireNonNull(stopping)).outcome())))
                .as("step 4: the master's run ends stopped").endsWith(": Stopped");
            assertThat(kuifje.ask("speed-runs")).as("step 4: Kuifje's run stopped").startsWith("runs stopped/");
            SpeedStandIn.control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor", "stepMillis", "0"));

            // 5. The assistant measures Kuifje through the master by Kuifje's server's code: it runs there.
            KeptRow kuifjeServer = PeerRecords.rowsOf(peer, Models.get(HostModel.class)).stream()
                .filter(kept -> kept.key().equals(kuifjeHost)).findFirst().orElseThrow();
            String serverCode = kuifjeServer.code();
            assertThat(serverCode).as("step 5: Kuifje's server has a code").isNotNull();
            UUID operatorId = TenantConduits.operatorUser().get(UserModel.ID);
            McpHostServer server = McpHostServers.routed(HohenheimMcpModule.SERVER_NAME);
            CredentialPresets.Preset preset = Objects.requireNonNull(server.credentialPreset(TenantConduits.operator()));
            McpHttpSession assistant = McpHttpSession.open(McpHttpSession.endpoint(APP.port(),
                HohenheimMcpModule.SERVER_NAME), bearer(ApiKeyService.create(TenantConduits.operator(), operatorId,
                "cluster-speed", ApiKeyService.presetScopes(TenantConduits.operator(), preset), null).plaintext()));
            McpHttpSession.Answer measured = assistant.call("server_speed_set", Map.of("code",
                Objects.requireNonNull(serverCode), "action", "measure", "without_disk", true));
            assertThat(measured.error()).as("step 5: measure " + measured.text()).isFalse();
            Poll.until("step 5: Kuifje measured a third time", Duration.ofSeconds(60), () -> {
                String runs = speedAsk(kuifje, "speed-runs");
                return runs.startsWith("runs measured") && runs.split(",").length == 3;
            });

            // 5b. Kuifje answers its master's speed read as a broken or hostile build might: the master holds the
            //     bounds (pages, a cursor that moves on, rows, time) and takes every value by its kind and range, so
            //     the tab answers, says it could not read the answer, and never hangs.
            for (String lie : List.of("more", "stuck", "huge")) {
                assertThat(kuifje.ask("speed-lie " + lie)).isEqualTo("ok");
                Now.Stopwatch took = Now.stopwatch();
                HttpResponse<String> lied = asAdministrator(tab);
                assertThat(lied.statusCode()).as("step 5b: %s, the tab answers", lie).isEqualTo(200);
                HohenheimShown.TEXT.assertNothingBroken("step 5b: " + lie, ShownText.of(lied.body()));
                assertThat(lied.body()).as("step 5b: %s, said in words", lie)
                    .contains("Kuifje answered something this Hohenheim cannot read")
                    .doesNotContain("data-hh-speed-measure");
                assertThat(Duration.ofNanos(took.elapsedNanos())).as("step 5b: %s, within the read's bound", lie)
                    .isLessThan(Duration.ofSeconds(40));
            }
            assertThat(kuifje.ask("speed-lie weekly")).isEqualTo("ok");
            HttpResponse<String> weekly = asAdministrator(tab);
            HohenheimShown.TEXT.assertNothingBroken("step 5b: a told weekly time out of range", ShownText.of(weekly.body()));
            assertThat(weekly.statusCode()).as("step 5b: a weekday of 9 and an hour of 40").isEqualTo(200);
            assertThat(weekly.body()).as("step 5b: that weekly time is not known")
                .contains("Whether it is measured every week is not known.");
            assertThat(kuifje.ask("speed-lie facts")).isEqualTo("ok");
            SpeedHeld.Answered lying = SpeedHeld.of(kuifjeServer, TenantConduits.operator());
            assertThat(lying.known()).as("step 5b: it answered").isEqualTo(SpeedKnown.LIVE);
            assertThat(lying.facts().get(Fact.PROCESSOR_MODEL.key())).as("step 5b: a fact of its kind")
                .isEqualTo("Lying CPU");
            assertThat(lying.facts().get(Fact.PROCESSOR_THREADS.key())).as("step 5b: a fact of another kind")
                .isNull();
            assertThat(lying.facts()).as("step 5b: an unknown fact is left out").doesNotContainKey("no.such.fact");
            assertThat(lying.speed().runs()).extracting(SpeedResults.Run::outcome)
                .as("step 5b: an unknown outcome, told twice, reads as not known")
                .containsExactly(SpeedOutcome.OUTCOME_UNKNOWN, SpeedOutcome.OUTCOME_UNKNOWN);
            assertThat(asAdministrator(tab).statusCode()).as("step 5b: the tab answers").isEqualTo(200);
            assertThat(kuifje.ask("speed-older off")).isEqualTo("ok");

            // 6. A page that does not show speed asks Kuifje nothing about it, and neither does the side-by-side
            //    view, which reads what Kuifje told. Kuifje silent: its row keeps its last told numbers with their
            //    date, and its tab says it did not answer, drawn from what it told, offering nothing to press.
            settle(kuifje);
            int asked = relay.accepted();
            assertThat(asAdministrator("/admin/" + HohenheimSlugs.HOSTS).statusCode()).as("step 6: the Servers list")
                .isEqualTo(200);
            String view = shown("/admin/" + HohenheimSlugs.SPEED);
            assertThat(view).as("step 6: Kuifje's row in the view, held by Kuifje's Hohenheim after its name")
                .contains("data-hh-speed-machine").contains("data-hh-speed-machine-where");
            assertThat(relay.accepted()).as("step 6: Kuifje was asked nothing").isEqualTo(asked);
            relay.retarget(closedPort());
            LinkedServers.sweep();
            assertThat(stateOf(only())).as("step 6: Kuifje does not answer").isEqualTo(LinkState.NOT_ANSWERING);
            SpeedMachines.Machine silent = kuifjeMachine();
            assertThat(silent.known().known()).as("step 6: what it last told").isEqualTo(SpeedKnown.LAST_TOLD);
            SpeedParts.SpeedRow silentRow = SpeedParts.rowOf(silent);
            assertThat(english(Objects.requireNonNull(silentRow.measured())))
                .as("step 6: the link's state in its words, and when its state was taken")
                .startsWith("Does not answer since ").contains("; shown as it last told it, taken at ");
            assertThat(silentRow.measuredAt()).as("step 6: the date of its last told run").isNotNull();
            assertThat(english(Objects.requireNonNull(silentRow.numbers().get(Family.ONE_CORE.key()))))
                .as("step 6: its last told number").isEqualTo("200");
            assertThat(shown(tab)).as("step 6: the tab from what Kuifje told")
                .contains("data-hh-speed-told").contains("Does not answer since")
                .containsPattern("data-hh-speed-run-number[^>]*>200<").doesNotContain("data-hh-speed-measure");
            relay.retarget(kuifje.port());
            LinkedServers.sweep();
            awaitSyncs();
            assertThat(remove(only())).isEqualTo(LinkedServers.Removal.LEFT.token());
        } finally {
            SpeedResults.REFERENCE.restoreInstalled(referenceBefore);
            try {
                kuifje.close();
            } finally {
                forgetLinks();
            }
        }
    }

    /**
     * What is started over SSH on Kuifje stands on its master within a second, is made up for after a time apart without
     * a row missed or counted twice, stays on Kuifje while the master keeps Kuifje to chosen people, and goes with the
     * link. What a record says and how it is stored is SshRecorderJourneyTest's.
     */
    @Test
    void whatIsStartedOverSshOnKuifjeStandsOnItsMaster(@TempDir Path directory, TestReporter reporter) throws Exception {
        Path recorded = Files.createDirectories(directory.resolve("recorded"));
        ForkedHohenheim kuifje = boot(directory, directory.resolve("kuifje.db"), true, reporter);
        relay.retarget(kuifje.port());
        try {
            add(codeOf(kuifje.ask("offer")));
            awaitSyncs();
            UUID id = only().get(LinkedServerModel.ID);

            // 1. Kuifje records: a sign-in and its programs are here within a second, with nothing secret in them.
            assertThat(kuifje.ask("ssh-recording on")).isEqualTo("ok");
            assertThat(kuifje.ask("ssh-sign-in " + recorded + " 3 185.220.101.47")).isEqualTo("ok");
            assertThat(kuifje.ask("ssh-run 3 mysql -phunter2hunter2")).isEqualTo("ok");
            Poll.until("step 1: here", Duration.ofSeconds(5), () -> startedOnKuifje().size() == 1);
            assertThat(startedOnKuifje()).as("step 1").containsExactly("mysql -p" + ArgumentMask.MASKED + " x1");
            assertThat(signInsOfKuifje()).as("step 1").containsExactly("root 185.220.101.47 started 1");

            // 2. The master is away for a while, one program is started again and another anew: nothing is lost and
            //    nothing counted twice, also when all is handed over once more.
            assertThat(kuifje.ask("cut")).isEqualTo("ok");
            assertThat(kuifje.ask("ssh-run 3 mysql -phunter2hunter2")).isEqualTo("ok");
            assertThat(kuifje.ask("ssh-run 3 uname -a")).isEqualTo("ok");
            assertThat(kuifje.ask("ssh-hand-over")).isEqualTo("ok");
            assertThat(startedOnKuifje()).as("step 2: away").containsExactly("mysql -p" + ArgumentMask.MASKED + " x1");
            assertThat(kuifje.ask("mend")).isEqualTo("ok");
            assertThat(kuifje.ask("ssh-hand-over")).isEqualTo("ok");
            assertThat(kuifje.ask("ssh-hand-over")).isEqualTo("ok");
            assertThat(startedOnKuifje()).as("step 2: back").containsExactly("mysql -p" + ArgumentMask.MASKED + " x2",
                "uname -a x1");
            assertThat(signInsOfKuifje()).as("step 2").containsExactly("root 185.220.101.47 started 3");

            // 3. The master comes to keep Kuifje to chosen people: once Kuifje heard that, nothing more leaves it until
            //    its own setting says so, and then all of it does.
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(id))
                .assign(LinkedServerModel.KEPT_SINCE, Now.instant()).updateAll();
            assertThat(kuifje.ask("ssh-hand-over")).isEqualTo("ok");
            assertThat(kuifje.ask("ssh-run 3 id")).isEqualTo("ok");
            assertThat(kuifje.ask("ssh-hand-over")).isEqualTo("ok");
            assertThat(startedOnKuifje()).as("step 3: kept").hasSize(2);
            assertThat(kuifje.ask("ssh-sent-while-kept")).isEqualTo("ok");
            assertThat(kuifje.ask("ssh-hand-over")).isEqualTo("ok");
            assertThat(startedOnKuifje()).as("step 3: its own word").hasSize(3).contains("id x1");
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(id))
                .assign(LinkedServerModel.KEPT_SINCE, null).updateAll();

            // 4. Kuifje's link answers and its recorder says nothing: told once after five minutes of that, never for
            //    the time this master was not there to hear it; and its next word ends it.
            Instant later = Now.instant().plus(Duration.ofMinutes(30));
            SshRecordLink.INSTANCE.lookForSilence(later);
            assertThat(standingOf(id)).as("step 4: just started looking").isEqualTo(SshRecording.Standing.ON);
            SshRecordLink.INSTANCE.lookForSilence(later.plus(SshRecordLink.SILENT_AFTER).plusSeconds(1));
            SshRecordLink.INSTANCE.lookForSilence(later.plus(SshRecordLink.SILENT_AFTER).plusSeconds(61));
            assertThat(standingOf(id)).as("step 4: silent").isEqualTo(SshRecording.Standing.SILENT);
            assertThat(countOnce("ssh_recording_silent", 1)).as("step 4: told once").isEqualTo(1);
            assertThat(kuifje.ask("ssh-recording on")).isEqualTo("ok");
            assertThat(kuifje.ask("ssh-hand-over")).isEqualTo("ok");
            assertThat(standingOf(id)).as("step 4: heard again").isEqualTo(SshRecording.Standing.ON);

            // 5. Switched off on Kuifje: the master is told, and holds what it has.
            assertThat(kuifje.ask("ssh-recording off")).isEqualTo("ok");
            assertThat(kuifje.ask("ssh-hand-over")).isEqualTo("ok");
            assertThat(standingOf(id)).as("step 5: off").isEqualTo(SshRecording.Standing.OFF);
            assertThat(countOnce("ssh_recording_ended", 1)).as("step 5: told").isEqualTo(1);
            assertThat(startedOnKuifje()).as("step 5").hasSize(3);

            // 6. The link goes, and with it all that was kept of Kuifje.
            assertThat(remove(only())).isEqualTo(LinkedServers.Removal.LEFT.token());
            assertThat(startedOnKuifje()).as("step 6").isEmpty();
            assertThat(signInsOfKuifje()).as("step 6").isEmpty();
        } finally {
            try {
                kuifje.close();
            } finally {
                forgetLinks();
            }
        }
    }

    /** @return each program the master holds of a linked server, with how often it was started */
    private static List<String> startedOnKuifje() {
        return Models.get(SshProgramModel.class).find().noCache().where(SshProgramModel.SERVER_ID.isNotNull())
            .orderBy(SshProgramModel.FIRST_AT, SortOrder.ASC).all().stream()
            .map(row -> row.get(SshProgramModel.COMMAND) + " x" + row.get(SshProgramModel.TIMES)).toList();
    }

    private static List<String> signInsOfKuifje() {
        return Models.get(SshSignInModel.class).find().noCache().where(SshSignInModel.SERVER_ID.isNotNull()).all().stream()
            .map(row -> row.get(SshSignInModel.ACCOUNT) + " " + row.get(SshSignInModel.ADDRESS) + " started "
                + row.get(SshSignInModel.STARTED)).toList();
    }

    private static SshRecording.Standing standingOf(UUID server) {
        return SshRecording.Standing.of(SshRecords.recorder(server).get(SshRecorderModel.STATE));
    }

    /** @return the one machine the master shows of Kuifje beside its own */
    private static SpeedMachines.Machine kuifjeMachine() {
        List<SpeedMachines.Machine> told = SpeedMachines.all().stream()
            .filter(each -> each.origin() == SpeedMachines.Origin.MANAGED).toList();
        assertThat(told).as("one machine of Kuifje beside the master's").hasSize(1);
        return told.getFirst();
    }

    /** @return a page of the master as its administrator is served it, shown to say nothing no person would accept */
    private static String shown(String path) {
        HttpResponse<String> page = asAdministrator(path);
        assertThat(page.statusCode()).as(path + " answers").isEqualTo(200);
        HohenheimShown.TEXT.assertNothingBroken(path, ShownText.of(page.body()));
        return page.body();
    }

    /**
     * What a master knows of a managed server's speed is worded from that server's link state, one vocabulary
     * (SpeedKnown) for its row beside the others and for its Speed tab: every LinkState is a row. Only a reachable link
     * shows what it told as it is; another server at its address shows nothing told as Gaston's; every other state
     * shows what Gaston last told, dated by when the master took it, with the link's state in its own words.
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(LinkState.class)
    void aManagedServersSpeedIsSaidByItsLinkState(LinkState state) {
        SpeedResults.Reference referenceBefore = SpeedResults.REFERENCE.installed();
        SpeedResults.REFERENCE.install(() -> ReferenceTable.Lookup.of(SpeedStandIn.reference()));
        UUID planted = plant("gaston", "https://gaston.cluster.test");
        String peer = String.valueOf(planted);
        Instant measured = Now.instant().minus(Duration.ofDays(2)).truncatedTo(ChronoUnit.SECONDS);
        try {
            // 1. Gaston told one machine, measured two days ago, its tab opening on Gaston's server record 7; its
            //    link stands in this row's state.
            keepTold(peer, "gaston.example", told(measured));
            LinkedServerModel links = Models.get(LinkedServerModel.class);
            switch (state) {
                case REACHABLE -> links.find().where(LinkedServerModel.ID.eq(planted))
                    .assign(LinkedServerModel.LAST_SEEN_AT, Now.instant()).updateAll();
                case JOINING -> links.find().where(LinkedServerModel.ID.eq(planted))
                    .assign(LinkedServerModel.CONFIRMED_AT, null).updateAll();
                case NOT_CHECKED -> {
                }
                case RESTORED -> links.find().where(LinkedServerModel.ID.eq(planted))
                    .assign(LinkedServerModel.LAST_SEEN_AT, Now.instant())
                    .assign(LinkedServerModel.WENT_BACK, SpeedStates.KIND.toString()).updateAll();
                case NOT_ANSWERING, REFUSING, OTHER_SERVER, OLDER_PROTOCOL, NEWER_PROTOCOL -> {
                    LinkFailure failure = Arrays.stream(LinkFailure.values())
                        .filter(each -> LinkState.ofFailure(each) == state).findFirst().orElseThrow();
                    links.find().where(LinkedServerModel.ID.eq(planted))
                        .assign(LinkedServerModel.LAST_SEEN_AT, Now.instant().minus(Duration.ofMinutes(5)))
                        .assign(LinkedServerModel.FAILING_SINCE, Now.instant())
                        .assign(LinkedServerModel.LAST_FAILURE, failure.token()).updateAll();
                }
            }
            Row link = links.find().noCache().where(LinkedServerModel.ID.eq(planted)).first();
            assertThat(stateOf(Objects.requireNonNull(link))).as("step 1: the link's state").isEqualTo(state);

            // 2. Its row beside the others says what the master knows, as SpeedKnown judges this state.
            SpeedKnown expected = switch (state) {
                case REACHABLE -> SpeedKnown.LIVE;
                case OTHER_SERVER -> SpeedKnown.NOT_THE_SERVER;
                case JOINING, NOT_CHECKED, NOT_ANSWERING, REFUSING, OLDER_PROTOCOL, NEWER_PROTOCOL, RESTORED ->
                    SpeedKnown.LAST_TOLD;
            };
            SpeedMachines.Machine machine = SpeedMachines.all().stream()
                .filter(each -> each.origin() == SpeedMachines.Origin.MANAGED).findFirst().orElseThrow();
            assertThat(machine.known().known()).as("step 2: what is known").isEqualTo(expected);
            SpeedParts.SpeedRow row = SpeedParts.rowOf(machine);
            switch (expected) {
                case LIVE -> {
                    assertThat(row.measured()).as("step 2: shown as it is").isNull();
                    assertThat(row.measuredAt()).as("step 2: its run's date").isEqualTo(measured);
                    assertThat(row.numbers()).as("step 2: its number").containsKey(Family.ONE_CORE.key());
                }
                case NOT_THE_SERVER -> {
                    assertThat(english(Objects.requireNonNull(row.measured()))).as("step 2: nothing of it shown")
                        .isEqualTo("Not the server that joined: nothing it told is shown as gaston's");
                    assertThat(row.measuredAt()).as("step 2: no date of it").isNull();
                    assertThat(row.numbers()).as("step 2: no number of it").isEmpty();
                }
                case LAST_TOLD -> {
                    assertThat(english(Objects.requireNonNull(row.measured())))
                        .as("step 2: the link's state in its words, then when its state was taken")
                        .startsWith(english(state.label(LinkState.silentSince(link))) + "; shown as it last told it,"
                            + " taken at ");
                    assertThat(row.measuredAt()).as("step 2: its last told run's date").isEqualTo(measured);
                    assertThat(row.numbers()).as("step 2: its last told number").containsKey(Family.ONE_CORE.key());
                }
                case OWN, NOT_KNOWN_ON_BUILD, DID_NOT_ANSWER, NEVER_TOLD, UNREADABLE ->
                    throw new AssertionError("no link state judges a told machine " + expected);
            }

            // 3. Its Speed tab reads the same knowledge, worded by the same words (a reachable one is read live).
            SpeedMachines.Held held = Objects.requireNonNull(SpeedMachines.heldFor(peer + "-7"));
            assertThat(held.known()).as("step 3: the tab's knowledge is the row's").isEqualTo(machine.known());
        } finally {
            Models.get(PeerRecordModel.class).find().where(PeerRecordModel.PEER.eq(peer)).delete();
            Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(planted)).delete();
            SpeedResults.REFERENCE.restoreInstalled(referenceBefore);
        }
    }

    /** @return a machine's told state entry: one clean run measured at {@code measured}, on server record 7 */
    private static String told(Instant measured) {
        Map<String, Object> workload = Map.of("key", Workload.ONE_CORE_COMPRESS.key(), "median", 1000.0, "passes",
            List.of(1000.0, 1000.0));
        Map<String, Object> family = Map.of("state", Disturbance.Judgement.State.CLEAN.key(), "uneven", false,
            "threads", 1, "marks", List.of(), "numbers", Map.of(), "workloads", List.of(workload));
        String summary = Json.line(Map.of("workloadSet", 1, "durationSeconds", 10.0, "verdict",
            Disturbance.Judgement.State.CLEAN.key(), "families", Map.of(Family.ONE_CORE.key(), family)));
        SpeedResults.Run run = new SpeedResults.Run(1, "gaston.example", measured, SpeedOutcome.MEASURED, "person",
            null, false, null, null, null, null, RunSummary.parse(summary));
        return Zenit.DRY.toJson(Map.of("host", 7, "runs", List.of(SpeedResults.wireOf(run)), "measuredBefore", false,
            "facts", Map.of(Fact.PROCESSOR_MODEL.key(), "Gaston CPU")));
    }

    /** Keeps a machine's speed state as a linked server's told one, as the master's sync keeps it. */
    private static void keepTold(String peer, String key, String document) {
        Row row = Models.get(PeerRecordModel.class).createEmptyRow();
        row.set(PeerRecordModel.ID, Uuids.v7());
        row.set(PeerRecordModel.PEER, peer);
        row.set(PeerRecordModel.MODEL, SpeedStates.KIND.toString());
        row.set(PeerRecordModel.RECORD_KEY, key);
        row.set(PeerRecordModel.TITLE, "Gaston");
        row.set(PeerRecordModel.DOCUMENT, document);
        row.set(PeerRecordModel.DIGEST, "planted");
        row.set(PeerRecordModel.FIRST_SEEN, Now.instant());
        row.set(PeerRecordModel.LAST_CHANGED, Now.instant());
        Models.get(PeerRecordModel.class).insert(row, Change.PLAIN);
    }

    /** @return the master's run, once it ended */
    private static OperationRun endedRun(long run) throws InterruptedException {
        OperationRun ended = CommittedWrites.awaitValue(OperationRunModel.MODEL_ID, Duration.ofSeconds(60), () -> {
            OperationRun now = OperationRuns.of(run, TenantConduits.operator());
            return now != null && now.status().isTerminal() ? now : null;
        });
        assertThat(ended).as("the master's run ended").isNotNull();
        return ended;
    }

    /** @return Kuifje's answer, for a poll's condition */
    private static String speedAsk(ForkedHohenheim kuifje, String command) {
        try {
            return kuifje.ask(command);
        } catch (Exception failed) {
            throw new IllegalStateException(command + " was not answered", failed);
        }
    }

    /**
     * A person of the master puts a large file online on Kuifje: the master's assistant makes the address there,
     * naming Kuifje's host as every create names its server, and the person signs in to Kuifje's own SFTP as
     * themselves, by their key or an API key of theirs on the master, which the master vouches for; Kuifje holds no
     * account of theirs. The file is served at the address's hostname on Kuifje, and by a signed link made through the
     * master.
     */
    @Test
    void aPersonOfTheMasterPutsAFileOnAnAddressOfKuifje(@TempDir Path directory, TestReporter reporter)
            throws Exception {
        ForkedHohenheim kuifje = ForkedHohenheim.start(directory, directory.resolve("kuifje.db"), "Kuifje",
            MASTER_HOST, APP.port(), true, false, "proxy");
        reporter.publishEntry("childBootMs", String.valueOf(kuifje.bootTime().toMillis()));
        relay.retarget(kuifje.port());
        List<Runnable> restore = new ArrayList<>();
        List<Integer> madeHere = new ArrayList<>();
        UUID operatorId = TenantConduits.operatorUser().get(UserModel.ID);
        try (SftpTestClient sftp = SftpTestClient.start()) {
            // 1. Kuifje is linked; the master's administrator calls the master's assistant tools with a key of the
            //    assistant preset, and holds an SSH key there.
            add(codeOf(kuifje.ask("offer")));
            awaitSyncs();
            String peer = ClusterRecords.peerKey(only());
            String email = TenantConduits.operatorUser().get(UserModel.EMAIL);
            String person = UserModel.personName(TenantConduits.operatorUser());
            McpHostServer server = McpHostServers.routed(HohenheimMcpModule.SERVER_NAME);
            List<String> scopes = ApiKeyService.presetScopes(TenantConduits.operator(),
                Objects.requireNonNull(server.credentialPreset(TenantConduits.operator())));
            McpHttpSession master = McpHttpSession.open(McpHttpSession.endpoint(APP.port(),
                HohenheimMcpModule.SERVER_NAME), bearer(ApiKeyService.create(TenantConduits.operator(), operatorId,
                "fs1-carried", scopes, null).plaintext()));
            KeyPair laptop = KeyUtils.generateKeyPair("ssh-ed25519", 256);
            Row key = SshKeys.add(operatorId, "laptop", PublicKeyEntry.toString(laptop.getPublic()));
            String[] kuifjeHost = after("host ", kuifje.ask("local-host")).split(" ");
            String ownHost = RecordCodes.codeUnjudged(HostModel.MODEL_ID, String.valueOf(HostModel.localHostId()));

            // 2. The address is made on Kuifje by naming Kuifje's own host: the answer names it by the code both
            //    servers know, and Kuifje as the server holding it; the master holds no site row of it.
            McpHttpSession.Answer made = master.call("address_static_files_set", Map.of("name", "fs1-film",
                "own_files", true, "own_files_limit_mb", 51_200, SiteKindWrites.SERVER, kuifjeHost[1]));
            assertThat(made.error()).as("step 2: " + made.text()).isFalse();
            Matcher coded = Pattern.compile("\\bS\\d+\\b").matcher(made.text());
            assertThat(coded.find()).as("step 2: the site's code: " + made.text()).isTrue();
            String siteCode = coded.group();
            assertThat(made.text()).as("step 2: held by Kuifje").contains("server: Kuifje");
            assertThat(after("site ", kuifje.ask("site-named fs1-film"))).as("step 2: made on Kuifje")
                .isEqualTo(siteCode);
            assertThat(siteNamed("fs1-film")).as("step 2: the master has no such site").isNull();
            settle(kuifje);
            assertThat(CodeHomes.peerOf(siteCode)).as("step 2: the master names Kuifje as its home").isEqualTo(peer);
            //    Naming the master's own host makes the address on the master, and Kuifje has none of it.
            McpHttpSession.Answer here = master.call("address_static_files_set", Map.of("name", "fs1-here",
                "own_files", true, SiteKindWrites.SERVER, ownHost));
            assertThat(here.error()).as("step 2: here " + here.text()).isFalse();
            Row hereSite = siteNamed("fs1-here");
            assertThat(hereSite).as("step 2: made on the master").isNotNull();
            madeHere.add(hereSite.get(SiteModel.ID));
            assertThat(here.text()).as("step 2: naming no other server").doesNotContain("server: ");
            //    A host of the master that is another machine names no place an address is served from: refused in
            //    words, nothing made.
            int remote = HostFixtures.admittedIncusHost("fs1-remote");
            McpHttpSession.Answer elsewhere = master.call("address_static_files_set", Map.of("name", "fs1-elsewhere",
                SiteKindWrites.SERVER, RecordCodes.codeUnjudged(HostModel.MODEL_ID, String.valueOf(remote))));
            assertThat(elsewhere.error()).as("step 2: refused").isTrue();
            assertThat(elsewhere.text()).as("step 2: in words").contains("is another machine");
            assertThat(siteNamed("fs1-elsewhere")).as("step 2: nothing made").isNull();
            //    The panel's create form draws what it always drew: server is an argument of the tools alone.
            assertThat(SiteWrites.CREATE.input().form().entries()).as("step 2: the panel's create form")
                .extracting(FormEntry::name).doesNotContain(SiteKindWrites.SERVER);

            // 3. Through the master the address's settings change on Kuifje and its hostname is made there, and its
            //    read says the room Kuifje has and how its files go in: by SFTP at Kuifje, as the person themselves.
            //    A signed-link path shows its new secret once, to an account: through the master no account of
            //    Kuifje's stands behind the call, so it is refused there in those words (step 9 has Kuifje's own
            //    administrator make it).
            assertThat(master.call("address_static_files_set", Map.of("code", siteCode, "autoindex", true)).error())
                .as("step 3: a setting").isFalse();
            McpHttpSession.Answer named = master.call("hostname_set", Map.of("address", siteCode,
                "hostname", "film.kuifje.test"));
            assertThat(named.error()).as("step 3: hostname " + named.text()).isFalse();
            McpHttpSession.Answer carriedPath = master.call("protected_path_set", Map.of("address", siteCode,
                "path", "/private", "signed_link", true));
            assertThat(carriedPath.error()).as("step 3: refused through the master").isTrue();
            assertThat(carriedPath.text()).as("step 3: in words")
                .contains("A signed link's secret is shown only to the account that made it",
                    "a local account that manages the address on the installation that holds it",
                    "sign links for an existing signed path through the master");
            String sftpPort = after("sftp ", kuifje.ask("sftp sftp.kuifje.test"));
            McpHttpSession.Answer read = master.call("read", Map.of("codes", List.of(siteCode)));
            assertThat(read.text()).as("step 3: read " + read.text()).contains(SiteFiles.ROOM_LINE)
                .contains("This address's own files live on Kuifje").contains("port " + sftpPort)
                .contains("<your address on Robbedoes>." + siteCode);
            McpHttpSession.Answer written = master.call("file_write", Map.of("code", siteCode, "path", "/hello.txt",
                "content", "hello from the master"));
            assertThat(written.error()).as("step 3: file_write " + written.text()).isFalse();

            // 4. The person signs in to Kuifje's SFTP as themselves by their key on the master, and by an API key of
            //    theirs there as the password: each upload lands in the address's files on Kuifje, and Kuifje's list
            //    of open sessions names the person as the master named them.
            int port = Integer.parseInt(sftpPort);
            String login = email + "." + siteCode;
            try (SftpTestClient.Connection keyed = sftp.signIn(port, login, laptop)) {
                SftpTestClient.writeBytes(keyed.sftp(), "/film.bin",
                    "a film, small for now".getBytes(StandardCharsets.UTF_8));
                keyed.sftp().mkdir("/private");
                SftpTestClient.writeBytes(keyed.sftp(), "/private/film.bin",
                    "the film, for one customer".getBytes(StandardCharsets.UTF_8));
                assertThat(kuifje.ask("sftp-open " + siteCode)).as("step 4: Kuifje's open sessions")
                    .isEqualTo("open " + person);
            }
            String password = ApiKeyService.create(TenantConduits.operator(), operatorId, "fs1-sftp",
                InstanceSftpRealm.sitePasswordScopes(TenantConduits.operator()), null).plaintext();
            try (SftpTestClient.Connection passworded = sftp.signIn(port, login, password)) {
                assertThat(SftpTestClient.names(passworded.sftp(), "/")).as("step 4: by API key")
                    .contains("film.bin", "hello.txt", "private");
            }
            assertThat(master.call("file_read", Map.of("code", siteCode, "path", "/film.bin")).text())
                .as("step 4: the film is the address's file on Kuifje").contains("a film, small for now");

            // 5. The films are served at the address's hostname by Kuifje's proxy (step 9 protects the private one).
            int proxy = Integer.parseInt(after("proxy ", kuifje.ask("proxy-port")));
            assertThat(ProxyTestSupport.rawRequest(proxy, "film.kuifje.test", "/film.bin"))
                .as("step 5: served at its hostname").startsWith("HTTP/1.1 200").endsWith("a film, small for now");
            assertThat(ProxyTestSupport.rawRequest(proxy, "film.kuifje.test", "/private/film.bin"))
                .as("step 5: and the private one, while no path protects it").startsWith("HTTP/1.1 200");

            // 6. The master answers each password Kuifje asks about, its no's bounded per server: a yes gives the
            //    attempt back, ten no's spend the budget, and past it even the right password is answered as an
            //    unreachable master answers, doubt, which refuses at sign-in.
            for (int i = 0; i < 3; i++) {
                assertThat(kuifje.ask("sftp-ask " + email + " " + password)).as("step 6: yes " + i)
                    .isEqualTo("vouch Yes");
            }
            for (int i = 0; i < 10; i++) {
                assertThat(kuifje.ask("sftp-ask " + email + " znit_wrong_" + i)).as("step 6: no " + i)
                    .isEqualTo("vouch No");
            }
            assertThat(kuifje.ask("sftp-ask " + email + " znit_wrong_10")).as("step 6: past the budget")
                .isEqualTo("vouch Doubt");
            assertThat(kuifje.ask("sftp-ask " + email + " " + password)).as("step 6: the right one too")
                .isEqualTo("vouch Doubt");
            RateLimitMiddleware.limiter().clear();

            // 7. Every refusal answers the refusal every login gets; only Kuifje's event says which it was: a key
            //    nobody registered (the master says no), the person's key while Kuifje cannot reach the master, an
            //    account of the master that is given nothing there, and a disabled one.
            kuifje.ask("sftp-events");
            KeyPair stranger = KeyUtils.generateKeyPair("ssh-ed25519", 256);
            refusedOnKuifje(kuifje, catchThrowable(() -> sftp.signIn(port, login, stranger)),
                SecurityEventTypes.SSH_PUBLICKEY_FAILED + " no", "step 7: the master says no");
            kuifje.ask("cut");
            refusedOnKuifje(kuifje, catchThrowable(() -> sftp.signIn(port, login, laptop)),
                SecurityEventTypes.SSH_PUBLICKEY_FAILED + " doubt", "step 7: the master cannot be reached");
            kuifje.ask("mend");
            UUID plain = TestAccounts.create("fs1-plain@cluster.test", "Plain Person", true, true);
            KeyPair plainKey = KeyUtils.generateKeyPair("ssh-ed25519", 256);
            SshKeys.add(plain, "plain", PublicKeyEntry.toString(plainKey.getPublic()));
            refusedOnKuifje(kuifje, catchThrowable(() -> sftp.signIn(port, "fs1-plain@cluster.test." + siteCode,
                plainKey)), SecurityEventTypes.SSH_PUBLICKEY_FAILED + " no", "step 7: given nothing there");
            enabled(operatorId, false);
            try {
                refusedOnKuifje(kuifje, catchThrowable(() -> sftp.signIn(port, login, laptop)),
                    SecurityEventTypes.SSH_PUBLICKEY_FAILED + " no", "step 7: a disabled account");
            } finally {
                enabled(operatorId, true);
            }

            // 7b. Given that address, a person who is no administrator signs in to it by their own key; the right taken
            //     away, they are nobody there again.
            String subject = HeldRow.of(peer, PeerRecords.byCodes(peer, List.of(siteCode)).getFirst().key())
                .subjectKey();
            RecordGrants.grant(GrantSubjectType.USER, plain, SiteModel.MODEL_ID, subject,
                HohenheimCapabilities.MANAGE, true);
            try (SftpTestClient.Connection given = sftp.signIn(port, "fs1-plain@cluster.test." + siteCode, plainKey)) {
                assertThat(SftpTestClient.names(given.sftp(), "/")).as("step 7b: the address's files")
                    .contains("film.bin");
            }
            RecordGrants.revoke(GrantSubjectType.USER, plain, SiteModel.MODEL_ID, subject,
                HohenheimCapabilities.MANAGE);
            kuifje.ask("sftp-events");
            refusedOnKuifje(kuifje, catchThrowable(() -> sftp.signIn(port, "fs1-plain@cluster.test." + siteCode,
                plainKey)), SecurityEventTypes.SSH_PUBLICKEY_FAILED + " no", "step 7b: taken away");

            // 8. A session lives on the master's word: unreachable mid-session it keeps the last word, and the master
            //    is not asked again within thirty seconds of that doubt; back again it goes on; once the master says
            //    no (the key removed there), the next request asks, and the session ends.
            try (SftpTestClient.Connection held = sftp.signIn(port, login, laptop)) {
                kuifje.ask("cut");
                kuifje.ask("offset 11");
                long askedThen = Long.parseLong(after("asked ", kuifje.ask("sftp-asked")));
                assertThat(SftpTestClient.names(held.sftp(), "/")).as("step 8: kept while the master is silent")
                    .contains("film.bin");
                assertThat(kuifje.ask("sftp-settle")).isEqualTo("settled true");
                kuifje.ask("mend");
                assertThat(SftpTestClient.names(held.sftp(), "/")).as("step 8: and after").contains("film.bin");
                assertThat(kuifje.ask("sftp-settle")).isEqualTo("settled true");
                assertThat(after("asked ", kuifje.ask("sftp-asked"))).as("step 8: one ask, none within the pause")
                    .isEqualTo(String.valueOf(askedThen + 1));
                SshKeys.removeOwn(operatorId, key.get(SshKeyModel.ID));
                kuifje.ask("offset 22");
                // One request (a stat): the ask it starts may end the session before a listing's next request.
                assertThat(held.sftp().stat("/film.bin").getSize()).as("step 8: served on the last word meanwhile")
                    .isEqualTo("a film, small for now".length());
                assertThat(kuifje.ask("sftp-settle")).isEqualTo("settled true");
                assertThat(catchThrowable(() -> SftpTestClient.names(held.sftp(), "/")))
                    .as("step 8: the master's no ended the session").isNotNull();
                assertThat(held.session().waitFor(List.of(ClientSession.ClientSessionEvent.CLOSED),
                    Duration.ofSeconds(20).toMillis())).as("step 8: by closing the connection")
                    .contains(ClientSession.ClientSessionEvent.CLOSED);
            } finally {
                kuifje.ask("offset 0");
            }

            // 9. Kuifje's own administrator, an enabled account of Kuifje with the person's address, decides alone:
            //    the person's API key is refused there as a wrong password, and the master is never asked.
            McpHttpSession kuifjeOwn = McpHttpSession.open(McpHttpSession.endpoint(kuifje.port(),
                HohenheimMcpModule.SERVER_NAME), bearer(after("mcp-key ", kuifje.ask("mcp-key "
                + String.join(",", scopes)))));
            long askedBefore = Long.parseLong(after("asked ", kuifje.ask("sftp-asked")));
            kuifje.ask("sftp-events");
            refusedOnKuifje(kuifje, catchThrowable(() -> sftp.signIn(port, login, password)),
                SecurityEventTypes.SSH_PASSWORD_FAILED + " local", "step 9: Kuifje's own account");
            assertThat(after("asked ", kuifje.ask("sftp-asked"))).as("step 9: the master was not asked")
                .isEqualTo(String.valueOf(askedBefore));
            //    On Kuifje, which a master manages, only the master's carried call names a server: its own
            //    administrator naming even Kuifje's own host is refused in words, and naming the master's host is
            //    refused too (a code there may be the old spelling of a host of Kuifje's); nothing is made.
            McpHttpSession.Answer local = kuifjeOwn.call("address_static_files_set", Map.of("name",
                "fs1-mastered", SiteKindWrites.SERVER, kuifjeHost[1]));
            assertThat(local.error()).as("step 9: refused on Kuifje " + local.text()).isTrue();
            assertThat(local.text()).as("step 9: in words").contains("This server is managed by another");
            McpHttpSession.Answer mastered = kuifjeOwn.call("address_static_files_set", Map.of("name",
                "fs1-mastered", SiteKindWrites.SERVER, ownHost));
            assertThat(mastered.error()).as("step 9: the master's host refused on Kuifje " + mastered.text())
                .isTrue();
            assertThat(kuifje.ask("site-named fs1-mastered")).as("step 9: nothing made").isEqualTo("site null");
            //    Kuifje's administrator protects the private folder with a signed link; a link made through the
            //    master opens the file there, and without it the path is refused.
            McpHttpSession.Answer guarded = kuifjeOwn.call("protected_path_set", Map.of("address", siteCode,
                "path", "/private", "signed_link", true));
            assertThat(guarded.error()).as("step 9: protected " + guarded.text()).isFalse();
            String pathCode = after("path ", kuifje.ask("path-of " + siteCode));
            assertThat(pathCode).as("step 9: the path is Kuifje's").startsWith("PP");
            assertThat(ProxyTestSupport.rawRequest(proxy, "film.kuifje.test", "/private/film.bin"))
                .as("step 9: unsigned, refused").startsWith("HTTP/1.1 404");
            McpHttpSession.Answer link = master.call("address_link_make", Map.of("protected_path", pathCode,
                "path", "/private/film.bin", "minutes", 10));
            assertThat(link.error()).as("step 9: link " + link.text()).isFalse();
            Matcher signed = Pattern.compile("(?:https?://[^/\\s]+)?(/\\S*?)\\?expires=(\\d+)"
                + "&signature=([0-9a-f]{64})").matcher(link.text());
            assertThat(signed.find()).as("step 9: the answer carries the link: " + link.text()).isTrue();
            assertThat(ProxyTestSupport.rawRequest(proxy, "film.kuifje.test", signed.group(1) + "?expires="
                + signed.group(2) + "&signature=" + signed.group(3))).as("step 9: the signed link opens it")
                .startsWith("HTTP/1.1 200").endsWith("the film, for one customer");

            // 10. This master has no master of its own: whether it has one is known without a statement, so a login
            //     no local credential matched and a site read of its own administrator read nothing of the link; a
            //     key nobody registered on its own SFTP is refused as always, and nobody is asked.
            int ownPort = SftpTestClient.startServer(restore);
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(SiteModel.class)
                .getResolvedDatasource());
            boolean asks;
            int askStatements;
            int linkReads;
            try (DatasourceProbe.Armed measured = probe.measuringOnlyThisThread()) {
                probe.reset();
                asks = ClusterSftp.VOUCHER.asks();
                askStatements = probe.roundTrips();
                SiteFiles.readLines(List.of(String.valueOf(hereSite.get(SiteModel.ID))), TenantConduits.operator());
                linkReads = probe.queriesAgainst(LinkedServerModel.MODEL_ID);
            }
            assertThat(asks).as("step 10: nobody to ask").isFalse();
            assertThat(askStatements).as("step 10: known without a statement").isZero();
            assertThat(linkReads).as("step 10: a site read reads nothing of the link").isZero();
            long asked = ClusterSftp.asked();
            SftpTestClient.refusedAtSignIn(catchThrowable(() -> sftp.signIn(ownPort, login, stranger)), "step 10");
            assertThat(ClusterSftp.asked()).as("step 10: no call made").isEqualTo(asked);
        } finally {
            enabled(operatorId, true);
            HohenheimSftp.stop();
            restore.forEach(Runnable::run);
            Models.get(HostModel.class).find().where(HostModel.NAME.eq("fs1-remote")).delete();
            madeHere.forEach(id -> HardDeletes.byId(Models.get(SiteModel.class), id));
            forgetLinks();
        }
    }

    /** @return the master's own site of that name, null for none */
    private static @Nullable Row siteNamed(String name) {
        return Models.get(SiteModel.class).find().noCache().where(SiteModel.NAME.eq(name)).first();
    }

    /** Turns the master's account on or off, as its administrator would. */
    private static void enabled(UUID account, boolean on) {
        Row user = Objects.requireNonNull(Models.get(UserModel.class).findById(account));
        if (!Objects.equals(user.get(UserModel.ENABLED), on)) {
            user.set(UserModel.ENABLED, on);
            Models.get(UserModel.class).save(user);
        }
    }

    /** Asserts Kuifje refused a sign-in with the refusal every login gets, and that its one event says which. */
    private static void refusedOnKuifje(ForkedHohenheim kuifje, Throwable thrown, String event, String step)
            throws Exception {
        SftpTestClient.refusedAtSignIn(thrown, step);
        assertThat(kuifje.ask("sftp-events")).as(step + ": the event says which").isEqualTo("events " + event);
    }

    /** How a managed server reads each answer its master gives an SFTP ask: an old master's included. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("sftpAnswers")
    void aMastersSftpAnswerIsAYesOnlyWhenItSaysSo(String row, LinkCalls.Answer answer, Class<?> read) {
        assertThat(ClusterSftp.read(Models.get(LinkedServerModel.class).createEmptyRow(), "roel@example.test",
            answer)).as(row).isInstanceOf(read);
    }

    static Stream<Arguments> sftpAnswers() {
        return Stream.of(
            Arguments.of("an old master does not know the call", new LinkCalls.Answered(404,
                Map.of(LinkCallError.KEY, LinkCallError.UNKNOWN_CALL.token())), SftpVoucher.No.class),
            Arguments.of("the master says no", new LinkCalls.Answered(200, Map.of("vouched", false)),
                SftpVoucher.No.class),
            Arguments.of("an answer that cannot be read", new LinkCalls.Answered(200, Map.of("vouched", true)),
                SftpVoucher.No.class),
            Arguments.of("the master refuses the key", new LinkCalls.Answered(401, Map.of()), SftpVoucher.No.class),
            Arguments.of("the master speaks an older link protocol", new LinkCalls.Failed(LinkFailure.OLDER_PROTOCOL),
                SftpVoucher.No.class),
            Arguments.of("the master is too busy", new LinkCalls.Answered(429, Map.of()), SftpVoucher.Doubt.class),
            Arguments.of("the master fails", new LinkCalls.Answered(503, Map.of()), SftpVoucher.Doubt.class),
            Arguments.of("the master cannot be reached", new LinkCalls.Failed(LinkFailure.UNREACHABLE),
                SftpVoucher.Doubt.class));
    }

    private static String[] bearer(String key) {
        return new String[] {"Authorization", "Bearer " + key};
    }

    /**
     * The Variables tab of Kuifje's app on the master, pressed as its buttons post: a plain variable and a secret are
     * set, the secret is replaced, and both are removed, each shown by the page that follows the answer; no typed
     * secret stands in the master's database, page or log, nor in clear in any file of Kuifje's.
     */
    private static void variablesOfKuifjesApp(ForkedHohenheim kuifje, Path directory, McpHttpSession master,
                                              String listKey, String appKey, String appCode, String person)
            throws Exception {
        AccessContext operator = TenantConduits.operator();
        String tab = "/admin/" + HohenheimSlugs.INSTANCES + "/" + listKey + "/page/" + HohenheimSlugs.Tab.VARIABLES;
        String shownValue = "panel-plain-" + SecureTokens.randomToken(12);
        String first = "panel-first-" + SecureTokens.randomToken(12);
        String second = "panel-second-" + SecureTokens.randomToken(12);
        String refused = "panel-refused-" + SecureTokens.randomToken(12);
        String third = "assistant-third-" + SecureTokens.randomToken(12);
        try (SecretTraces traces = SecretTraces.watch()) {
            // a. What Kuifje's app holds is listed, with the presses Kuifje tells it offers.
            assertThat(TabPresses.line(HohenheimSlugs.ADMIN, listKey, "GREETING", operator).value())
                .as("step 9b: a plain value as Kuifje told it").isEqualTo("carried");

            // b. A plain variable and a secret set from the heading's button; the page that follows shows both.
            assertThat(TabPresses.set(HohenheimSlugs.ADMIN, listKey, Map.of("key", "PANEL_MODE", "kind", "plain",
                "plain_value", shownValue), operator).status()).as("step 9b: the plain one is saved").isEqualTo(200);
            assertThat(TabPresses.set(HohenheimSlugs.ADMIN, listKey, Map.of("key", "PANEL_KEY", "kind", "secret",
                "secret_value", first), operator).status()).as("step 9b: the secret is saved").isEqualTo(200);
            String after = asAdministrator(tab).body();
            assertThat(after).as("step 9b: shown by the refresh, no sync awaited").contains("PANEL_MODE")
                .contains(shownValue).contains("PANEL_KEY");
            assertThat(kuifje.ask("secret-digest " + appKey + " PANEL_KEY")).as("step 9b: Kuifje holds the secret")
                .isEqualTo("digest secret " + SecureTokens.sha256Hex(first));
            assertThat(kuifje.ask("last-action")).as("step 9b: Kuifje names the person through the master")
                .isEqualTo("action " + ZenitPrincipalKind.SPOKEN_FOR.id() + " " + ZenitPrincipalKind.LINKED_INSTALL.id()
                    + " " + person);

            // c. Replaced from its own line, which asks the value alone.
            InstanceVariableLine line = TabPresses.line(HohenheimSlugs.ADMIN, listKey, "PANEL_KEY", operator);
            assertThat(line.value()).as("step 9b: a secret's value is not on its line").isNull();
            assertThat(TabPresses.press(line.change(), Map.of("secret_value", second), operator).status())
                .as("step 9b: replaced").isEqualTo(200);
            assertThat(kuifje.ask("secret-digest " + appKey + " PANEL_KEY")).as("step 9b: Kuifje holds the new one")
                .isEqualTo("digest secret " + SecureTokens.sha256Hex(second));

            // d. Refused by Kuifje, the dialog drawn again never repeats what was typed.
            PanelResourceCalls.Answer nameless = TabPresses.set(HohenheimSlugs.ADMIN, listKey, Map.of("key", " ",
                "kind", "secret", "secret_value", refused), operator);
            assertThat(nameless.status()).as("step 9b: a secret without a name is refused").isEqualTo(422);
            assertThat(String.valueOf(((RenderTemplateResult) nameless.result()).get()).contains(refused))
                .as("step 9b: the refused dialog repeats no secret").isFalse();

            // e. The assistant's own way for the same secret, whose call the master logs.
            McpHttpSession.Answer called = master.call("variable_set", Map.of("owner", appCode, "secret",
                List.of(Map.of("key", "PANEL_KEY", "value", third))));
            assertThat(called.error()).as("step 9b: set by the assistant").isFalse();
            assertThat(kuifje.ask("secret-digest " + appKey + " PANEL_KEY")).as("step 9b: Kuifje holds the third")
                .isEqualTo("digest secret " + SecureTokens.sha256Hex(third));

            // f. The searches find what is kept, so finding no secret says something: the app's name stands in clear in
            //    the master's tables, the plain value in the documents it keeps encrypted.
            SqlDatasource kept = (SqlDatasource) Models.get(PeerRecordModel.class).getResolvedDatasource();
            assertThat(SecretTraces.inDatabase(kept, "carried-app")).as("step 9b: the search reads the master's tables")
                .contains(PeerRecordModel.TABLE);
            assertThat(keptDocumentsHolding(shownValue)).as("step 9b: the plain value is kept by the master")
                .isPositive();
            assertThat(SecretTraces.inFiles(directory, shownValue)).as("step 9b: and stands in Kuifje's database file")
                .anyMatch(file -> file.startsWith("kuifje.db"));
            String shown = asAdministrator(tab).body();
            for (Map.Entry<String, String> typed : Map.of("the first", first, "the second", second, "the refused",
                    refused, "the assistant's", third).entrySet()) {
                assertThat(SecretTraces.inDatabase(kept, typed.getValue()))
                    .as("step 9b: tables of the master holding %s secret", typed.getKey()).isEmpty();
                assertThat(keptDocumentsHolding(typed.getValue()))
                    .as("step 9b: opened documents of the master holding %s secret", typed.getKey()).isZero();
                assertThat(SecretTraces.inFiles(directory, typed.getValue()))
                    .as("step 9b: files of Kuifje, its log among them, holding %s secret in clear", typed.getKey())
                    .isEmpty();
                assertThat(traces.logged(typed.getValue())).as("step 9b: lines of the master's log holding %s secret",
                    typed.getKey()).isZero();
                assertThat(shown.contains(typed.getValue()) || after.contains(typed.getValue()))
                    .as("step 9b: %s secret is on no page", typed.getKey()).isFalse();
            }

            // g. Removed from their lines: gone from Kuifje and from the page that follows.
            for (String key : List.of("PANEL_KEY", "PANEL_MODE")) {
                assertThat(TabPresses.press(TabPresses.line(HohenheimSlugs.ADMIN, listKey, key, operator).remove(),
                    Map.of(), operator).status()).as("step 9b: %s removed", key).isEqualTo(200);
            }
            assertThat(asAdministrator(tab).body()).as("step 9b: the page lists neither").contains("GREETING")
                .doesNotContain("PANEL_KEY").doesNotContain("PANEL_MODE");
            assertThat(kuifje.ask("variables " + appKey)).as("step 9b: nor does Kuifje's app hold them")
                .isEqualTo("variables GREETING=carried");
        }
    }

    /** @return how many of the records the master keeps of linked servers hold the value once opened */
    private static long keptDocumentsHolding(String value) {
        return Models.get(PeerRecordModel.class).find().noCache().all().stream()
            .filter(row -> String.valueOf((Object) row.get(PeerRecordModel.DOCUMENT)).contains(value)).count();
    }

    /** @return when what runs of Kuifje's app last started, as Kuifje's record says, asserting that it runs */
    private static Instant startedOn(ForkedHohenheim kuifje, String appKey, String step) throws Exception {
        String[] started = after("started ", kuifje.ask("started " + appKey)).split(" ");
        assertThat(started[0]).as(step + ": it runs on Kuifje").isEqualTo(InstanceModel.STATUS_RUNNING);
        return Instant.parse(started[1]);
    }

    /**
     * @return the answer of a verb pressed on the master's page of Kuifje's app, through the invoke route its button
     *         posts to (the panel's admission, the action's offer and the pipeline), null when it answered a refusal
     */
    private static @Nullable ActionResult<?> pressOnPage(String entry, Operation<Row, Void, ?> operation, String key) {
        return PanelResourceCalls.invoke(HohenheimSlugs.ADMIN, entry, operation.id(), key,
            CmsConfirmation.PLAIN_PROOF, TenantConduits.operator());
    }

    /** @return the outcome of a verb the master's page of a linked server's app offers, asked by its administrator */
    private static OperationResult<?> invokeHeld(ForkedHohenheim kuifje, Operation<Row, Void, ?> operation, String key,
                                                 UUID invocation) {
        try {
            return OperationPipeline.invoke(OperationRequest.of(operation, CmsPlacementSurface.ADMIN_ACTION)
                .caller(TenantConduits.operator()).subjectKeys(List.of(key)).invocation(invocation));
        } catch (DomainRefusal refused) {
            throw new AssertionError(operation.id() + " was refused: " + TenantConduits.operator().text(refused.shown())
                + "\nKuifje said:\n" + kuifje.tail(),
                refused);
        }
    }

    /** @return the slugs of the record tabs a page links under a record's address, in order, once each */
    private static List<String> pagesLinked(String body, String base) {
        Matcher links = Pattern.compile(Pattern.quote(base) + "/page/([a-z0-9_-]+)").matcher(body);
        Set<String> slugs = new LinkedHashSet<>();
        while (links.find()) {
            slugs.add(links.group(1));
        }
        return List.copyOf(slugs);
    }

    /** @return the master's page of a linked server, as its administrator opens it */
    private static String serverPage(String peer) {
        HttpResponse<String> page = asAdministrator("/admin/" + HohenheimSlugs.SERVERS + "/" + peer + "/page/"
            + RecordOverview.SLUG);
        assertThat(page.statusCode()).as("the server's page").isEqualTo(200);
        return page.body();
    }

    /** @return the page the administrator stands on after pressing a button of the master at its drawn address */
    private static String pressed(String address) {
        return ClusterJourneys.pressed(APP.port(), address).body();
    }

    /** Has the master find Kuifje's sites at a lower number than it keeps, as after a restore that lost nothing. */
    private static void wentBack(String peer) {
        PeerModelSyncModel syncs = Models.get(PeerModelSyncModel.class);
        Row sites = syncs.find().noCache().where(PeerModelSyncModel.PEER.eq(peer))
            .where(PeerModelSyncModel.MODEL.eq(SiteModel.MODEL_ID.toString())).first();
        sites.set(PeerModelSyncModel.GENERATION, sites.get(PeerModelSyncModel.GENERATION) + 1000);
        syncs.save(sites);
        LinkedServers.sweep();
        awaitSyncs();
        assertThat(stateOf(only())).as("Kuifje's sites went back").isEqualTo(LinkState.RESTORED);
    }

    /** @return what the master keeps of a site of Kuifje */
    private static String keptSite(String peer, String site) {
        return PeerRecords.read(peer, SiteModel.MODEL_ID, site).document();
    }

    /** @return where the page's Go on button posts, the mark it was drawn with included, as its data escapes it */
    private static String goOnAddress(String page) {
        Matcher address = Pattern.compile("\"(/admin/" + HohenheimSlugs.SERVERS
            + "/[^\"]*linked_server_go_on\\?[^\"]*)\"").matcher(page);
        assertThat(address.find()).as("the page offers to go on").isTrue();
        return address.group(1).replace("&amp;", "&").replace("\\u0026", "&");
    }

    /** @return Kuifje's current allocated codes */
    private static List<String> codesOf(ForkedHohenheim kuifje) throws Exception {
        String codes = after("codes ", kuifje.ask("codes"));
        return codes.isEmpty() ? List.of() : List.of(codes.split(";"));
    }

    /** @return the master's own current allocated codes */
    private static List<String> masterCodes() {
        List<String> codes = new ArrayList<>();
        for (Row code : new RecordCodeModel(Models.get(LinkedServerModel.class).getResolvedDatasource()).find()
                .noCache().where(RecordCodeModel.NUMBER.isNotNull()).where(RecordCodeModel.RETIRED_AT.isNull())
                .all()) {
            codes.add(code.get(RecordCodeModel.CODE));
        }
        return codes;
    }

    /** Asserts the master answers that each code lives on that linked server; null: nothing here has it. */
    private static void livesOn(List<String> codes, String peer, String step) {
        assertThat(codes).as(step + ": Kuifje has codes").isNotEmpty();
        for (String each : codes) {
            assertThat(CodeHomes.peerOf(each)).as("%s: where %s lives", step, each).isEqualTo(peer);
        }
    }

    /** @return whether a grant of the master that never came into force holds the code's number */
    private static boolean voidGrantHolds(String code) {
        RecordCodeBehaviour.Allocated kind = RecordCodeKinds.allocatedOf(code);
        long number = kind.number(code);
        return new CodeGrantModel(Models.get(LinkedServerModel.class).getResolvedDatasource()).find().noCache()
            .where(CodeGrantModel.PREFIX.eq(kind.prefix())).where(CodeGrantModel.FIRST.lte(number))
            .where(CodeGrantModel.LAST.gte(number)).where(CodeGrantModel.CONFIRMED_AT.isNull()).count() == 1;
    }

    /** @return the key of the master's own site of that name, made once */
    private static String masterSite(String name) {
        SiteModel sites = Models.get(SiteModel.class);
        Row site = sites.createEmptyRow();
        site.set(SiteModel.NAME, name);
        site.set(SiteModel.SLUG, name);
        site.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp/" + name));
        site.set(SiteModel.ENABLED, false);
        sites.save(site);
        return String.valueOf((Object) site.get(SiteModel.ID));
    }

    /** Asks Kuifje to make things in one commit ("sites 6", "apps 33") and waits until the master took them in. */
    private static void grow(ForkedHohenheim kuifje, String ask) {
        try {
            assertThat(kuifje.ask(ask)).isEqualTo("ok");
            settle(kuifje);
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** @return the stream of the relayed link the one call counted after {@code before} opened on Kuifje */
    private static String streamOpened(TlsRelay relay, int before) {
        List<String> asked = relay.asked(before);
        assertThat(asked).as("one call opened the link").hasSize(1);
        String call = asked.getFirst();
        assertThat(call).as("the call opened a relayed link").contains("\"op\":\"open\"").contains(STREAM_FIELD);
        int at = call.indexOf(STREAM_FIELD) + STREAM_FIELD.length();
        return call.substring(at, call.indexOf('"', at));
    }

    /**
     * Waits until the end of the relayed link of {@code stream} reached Kuifje's relay as the one call after
     * {@code before}: the master carries it beside the link's close, never waited for, so a count taken before it
     * arrived would count it for whatever the journey does next.
     */
    private static void awaitEndCarried(TlsRelay relay, int before, String stream, String step) {
        Poll.until(step + ": the end carried to Kuifje", Duration.ofSeconds(10), () -> relay.asked(before).stream()
            .anyMatch(call -> call.contains("\"op\":\"end\"") && call.contains(STREAM_FIELD + stream + "\"")));
        assertThat(relay.accepted()).as(step + ": one call carried the end").isEqualTo(before + 1);
    }

    /**
     * What a page read costs once warm, counted with this master's syncs, nudges and hostname refreshes settled first
     * (DashboardAttentionJourneyTest's measure).
     *
     * AIDEV-NOTE: the page is served on the server's own thread, so the probe counts every thread while it is read; a
     * cold first render may read what later renders find cached. A nudge of the master's own write in the background
     * read linked_servers once to ask who the master is, landing in one count and not the next (the Domains list read
     * it three times for few rows and twice for many, 2026-12-01; four and five, 2026-12-15): a server with no master
     * now reads nothing to nudge (ClusterNudge.tellMaster, step 2b). A server just linked has its hostname resolved in
     * the background, which reads linked_servers too; a slow resolver put that in a count (1 against 3, 2026-12-23).
     * What Kuifje writes on its own reaches its master too, whose sync of it then fell inside a count that had waited
     * for every sync before it (1 against 4, 2026-12-23): no wait here ends what Kuifje starts, so a count stands once
     * two reads after each other agree on the link's tables.
     */
    private static DatasourceProbe.Statements quietStatements(DatasourceProbe probe, Runnable read) {
        assertThat(ClusterNudge.awaitIdle(Duration.ofSeconds(20))).as("nudges settled before a count").isTrue();
        assertThat(HohenheimSecurity.awaitHostnamesIdle(Duration.ofSeconds(60)))
            .as("hostnames resolved before a count").isTrue();
        awaitSyncs();
        read.run();
        DatasourceProbe.Statements counted = probe.statementsOf(read);
        for (int attempt = 0; attempt < 5; attempt++) {
            awaitSyncs();
            DatasourceProbe.Statements next = probe.statementsOf(read);
            if (ofTheLink(next).equals(ofTheLink(counted))) {
                return next;
            }
            counted = next;
        }
        throw new AssertionError("no two reads after each other agree on the link's tables, the last: "
            + ofTheLink(counted));
    }

    /** @return the statements a measure executed on what the master keeps of its linked servers, in one order */
    private static List<String> ofTheLink(DatasourceProbe.Statements statements) {
        return Stream.of(PeerRecordModel.TABLE, "linked_servers")
            .flatMap(table -> naming(statements, table).stream()).sorted().toList();
    }

    /** @return the statements a measure executed that name {@code table}, so a count that differs says which read */
    private static List<String> naming(DatasourceProbe.Statements statements, String table) {
        return statements.executed().stream().filter(sql -> sql.contains(table)).toList();
    }

    /** @return what the master keeps of a linked server, kind by kind, as Kuifje's "counts" answers its own */
    private static String kept(String peer) {
        List<String> counts = new ArrayList<>();
        PeerRecords.counts(peer).forEach((model, count) -> {
            if (count > 0) {
                counts.add(model + "=" + count);
            }
        });
        Collections.sort(counts);
        return "counts " + String.join(";", counts);
    }

    /** @return the keys of the records (up to 500) the master keeps of one kind of a linked server */
    private static List<String> keptKeys(String peer, Identifier model) {
        return PeerRecords.page(peer, model, null, 500).entries().stream().map(PeerRecords.KeptEntry::key).toList();
    }

    /** @return the state a linked server last told of one of its apps, as the master keeps it; null when none */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> toldState(String peer, String app) {
        PeerRecords.KeptRecord kept = PeerRecords.read(peer, AppStates.KIND, app);
        return kept == null ? null : (Map<String, Object>) Zenit.DRY.parseJsonTree(kept.document());
    }

    /**
     * @param cookie the Cookie header sent, null for none
     * @param post   whether it is a cluster call (a POST with an empty JSON body and no link key) or a page read
     * @return the status Kuifje answers on its own port, no redirect followed
     */
    private static int statusAtKuifje(ForkedHohenheim kuifje, String path, String cookie, boolean post)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + kuifje.port() + path));
        if (cookie != null) {
            request.header("Cookie", cookie);
        }
        if (post) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}"));
        }
        try (HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    /** @return the count one kind has in a "counts" answer */
    private static String countOf(String counts, Identifier model) {
        for (String entry : counts.substring("counts ".length()).split(";")) {
            if (entry.startsWith(model + "=")) {
                return entry.substring(entry.indexOf('=') + 1);
            }
        }
        return "0";
    }

    /** @return the number a text says where {@code pattern}'s one group stands, its first match */
    private static int number(String text, String pattern, String where) {
        Matcher found = Pattern.compile(pattern, Pattern.MULTILINE).matcher(text);
        assertThat(found.find()).as("%s says a number", where).isTrue();
        return Integer.parseInt(found.group(1));
    }

    /** @return the master's Apps list searched for {@code search}, as its administrator's browser is sent it */
    private static String masterApps(String search) {
        HttpResponse<String> answer = asAdministrator("/admin/" + HohenheimSlugs.APPS + "?text=" + search);
        assertThat(answer.statusCode()).as("the master's Apps list answers").isEqualTo(200);
        return answer.body();
    }

    /** @return the master's list of one entry searched for {@code search}, as its administrator's browser is sent it */
    private static String masterList(String slug, String search) {
        HttpResponse<String> answer = asAdministrator("/admin/" + slug + "?text=" + search);
        assertThat(answer.statusCode()).as("the master's %s list answers", slug).isEqualTo(200);
        return answer.body();
    }

    /** @return the master's answer to a page its administrator's browser asks for, redirects not followed */
    private static HttpResponse<String> asAdministrator(String path) {
        return ClusterJourneys.asAdministrator(APP.port(), path);
    }

    /**
     * @return the table row of a list page whose title cell reads {@code name}, from its opening tag to its end; the
     *         search box and the return addresses repeating the name are no row of it
     */
    private static String rowOf(String page, String name) {
        return rowOf(page, "name", name);
    }

    /** {@link #rowOf(String, String)} of a list whose title column is {@code column} */
    private static String rowOf(String page, String column, String name) {
        String row = titled(page, column, name);
        if (row == null) {
            throw new AssertionError("no row of the list is titled " + name + "; the list draws "
                + (page.split("<pl-table-row", -1).length - 1) + " rows"
                + (page.contains("data-cms-list-tool-note") ? ", its count line: " + page.substring(
                    page.indexOf("data-cms-list-tool-note"), Math.min(page.length(),
                        page.indexOf("data-cms-list-tool-note") + 200)) : ""));
        }
        return row;
    }

    /** @return the table row of a list page whose title cell reads {@code name}, null when none is */
    private static String titled(String page, String name) {
        return titled(page, "name", name);
    }

    /** {@link #titled(String, String)} of a list whose title column is {@code column} */
    private static String titled(String page, String column, String name) {
        String title = ">" + name + "<";
        int start = page.indexOf("<pl-table-row");
        while (start >= 0) {
            int end = page.indexOf("</pl-table-row>", start);
            String row = page.substring(start, end < 0 ? page.length() : end);
            int cell = row.indexOf("data-column=\"" + column + "\"");
            if (cell >= 0) {
                int close = row.indexOf("</pl-table-cell>", cell);
                if (row.substring(cell, close < 0 ? row.length() : close).replaceAll(">\\s+", ">")
                        .replaceAll("\\s+<", "<").contains(title)) {
                    return row;
                }
            }
            start = page.indexOf("<pl-table-row", start + 1);
        }
        return null;
    }

    /** Keeps a state document as a linked server's told one, as the master's sync keeps it. */
    private static void keepState(String peer, String key, String title, String document) {
        Row row = Models.get(PeerRecordModel.class).createEmptyRow();
        row.set(PeerRecordModel.ID, Uuids.v7());
        row.set(PeerRecordModel.PEER, peer);
        row.set(PeerRecordModel.MODEL, AppStates.KIND.toString());
        row.set(PeerRecordModel.RECORD_KEY, key);
        row.set(PeerRecordModel.TITLE, title);
        row.set(PeerRecordModel.DOCUMENT, document);
        row.set(PeerRecordModel.DIGEST, "planted");
        row.set(PeerRecordModel.FIRST_SEEN, Now.instant());
        row.set(PeerRecordModel.LAST_CHANGED, Now.instant());
        Models.get(PeerRecordModel.class).insert(row, Change.PLAIN);
    }

    /** @return the body a link call was answered with */
    private static Map<String, Object> bodyOf(LinkCalls.Answer answer) {
        assertThat(answer).as("the call was answered").isInstanceOf(LinkCalls.Answered.class);
        return ((LinkCalls.Answered) answer).body();
    }

    /** @return the HTTP status a call was answered with, -1 when nothing came back */
    private static int statusOf(LinkCalls.Answer answer) {
        return answer instanceof LinkCalls.Answered answered ? answered.status() : -1;
    }

    /** @return the master's stored document column of one kept record, as its table holds it */
    private static String storedDocument(String peer, Identifier model, String key) {
        StringField peerField = StringField.builder("peer").build();
        StringField modelField = StringField.builder("model").build();
        StringField recordKey = StringField.builder("record_key").build();
        TextField document = TextField.builder().name("document").build();
        List<Row> rows = new ArrayList<>();
        Db.run(Models.get(PeerRecordModel.class).getResolvedDatasource(), () -> rows.addAll(
            new FrozenModel(PeerRecordModel.TABLE, peerField, modelField, recordKey, document).find()
                .where(peerField.eq(peer)).where(modelField.eq(model.toString())).where(recordKey.eq(key)).all()));
        assertThat(rows).as("one stored record").hasSize(1);
        return String.valueOf((Object) rows.getFirst().get(document));
    }

    @Test
    void twoHohenheimsJoinCheckEachOtherAndPart(@TempDir Path directory, TestReporter reporter) throws Exception {
        Path kuifjeDb = directory.resolve("kuifje.db");
        ForkedHohenheim kuifje = boot(directory, kuifjeDb, true, reporter);
        relay.retarget(kuifje.port());
        try {
            // 1. The managed side issues a join code: twelve letters shown as three groups of four.
            String code = codeOf(kuifje.ask("offer"));
            assertThat(code).as("step 1: the code is shown in groups").matches("[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}");

            // 2. The master adds it: both sides hold the link, each pinning the other's controller identity.
            assertThat(add(code)).as("step 2: the add answers the name").isEqualTo("Kuifje");
            Row kuifjeRow = only();
            assertThat(LinkedServers.roleOf(kuifjeRow)).as("step 2: the master manages Kuifje")
                .isEqualTo(LinkRole.MANAGES);
            assertThat((String) kuifjeRow.get(LinkedServerModel.REMOTE_TOKEN)).as("step 2: Kuifje's identity pinned")
                .isEqualTo(kuifje.token());
            assertThat((String) kuifjeRow.get(LinkedServerModel.BASE_URL)).isEqualTo(CHILD_ADDRESS);
            assertThat(kuifje.ask("rows")).as("step 2: Kuifje is managed by Robbedoes, its identity pinned")
                .isEqualTo("rows Robbedoes|managed_by|reachable|-|" + ControllerIdentity.token());

            // 3. After a probe each side reads the other as reachable.
            assertThat(LinkedServers.sweep()).as("step 3: the master asks Kuifje").isEqualTo(1);
            assertThat(stateOf(only())).as("step 3: the master reads Kuifje reachable").isEqualTo(LinkState.REACHABLE);
            assertThat(kuifje.ask("probe")).as("step 3: Kuifje reads its master reachable")
                .isEqualTo("rows Robbedoes|managed_by|reachable|-|" + ControllerIdentity.token());

            // 4. Check now asks at once.
            assertThat(check(only())).as("step 4: Check now answers the state").isEqualTo(LinkState.REACHABLE.token());

            // 5. Kuifje stops answering (its address refuses every call, as a stopped server's does): the master says
            //    at once that it does not answer since then, and asks it every minute, but alerts nobody and raises
            //    no item inside the grace a site outage waits too; past it, one alert and one item, and a further
            //    failing check alerts no more.
            relay.retarget(closedPort());
            int downBefore = count("linked_server_down_subject");
            assertThat(LinkedServers.sweep()).as("step 5: the sweep asks a failing server too").isEqualTo(1);
            Row silent = only();
            assertThat(stateOf(silent)).as("step 5: does not answer").isEqualTo(LinkState.NOT_ANSWERING);
            assertThat((Object) silent.get(LinkedServerModel.FAILING_SINCE)).as("step 5: since when").isNotNull();
            Now.setOffset(Duration.ofMinutes(1));
            assertThat(LinkedServers.sweep()).as("step 5: asked again a minute later").isEqualTo(1);
            assertThat(count("linked_server_down_subject") - downBefore).as("step 5: one failed check alerts nobody")
                .isZero();
            List<AttentionItem> items = new ArrayList<>();
            ClusterAttention.linkedServers(items);
            assertThat(items).as("step 5: no attention item inside the grace").isEmpty();
            Now.setOffset(Alerts.DOWN_AFTER);
            LinkedServers.sweep();
            check(only());
            assertThat(count("linked_server_down_subject") - downBefore).as("step 5: one alert past the grace")
                .isEqualTo(1);
            ClusterAttention.linkedServers(items);
            assertThat(items).as("step 5: one attention item").hasSize(1);
            //    Since when is when Kuifje last answered, the moment every held page says too (one source).
            Instant lastAnswered = LinkState.silentSince(only());
            assertThat(english(items.getFirst().title())).as("step 5: it names the server and since when")
                .startsWith("Kuifje does not answer since").isEqualTo(english(HohenheimMicrocopy.ATTENTION_TITLE
                    .of("linked_server_not_answering").withArg("name", "Kuifje").withArg("since", lastAnswered)));

            // 6. Kuifje answers again: the next sweep reads it, the recovery alerts once, and the item is gone. A
            //    failure that ends inside the grace (the address answers nothing for one check) alerts neither way.
            //    Kuifje's own word to its master may end the silence before that sweep: then its thread alerts.
            int recoveredBefore = count("linked_server_recovered_subject");
            relay.retarget(kuifje.port());
            assertThat(LinkedServers.sweep()).as("step 6: asked at the next sweep").isEqualTo(1);
            assertThat(stateOf(only())).as("step 6: reachable again").isEqualTo(LinkState.REACHABLE);
            assertThat(countOnce("linked_server_recovered_subject", recoveredBefore + 1) - recoveredBefore)
                .as("step 6: one recovery alert").isEqualTo(1);
            items.clear();
            ClusterAttention.linkedServers(items);
            assertThat(items).as("step 6: nothing needs attention").isEmpty();
            relay.retarget(closedPort());
            LinkedServers.sweep();
            assertThat(stateOf(only())).as("step 6: a short failure").isEqualTo(LinkState.NOT_ANSWERING);
            relay.retarget(kuifje.port());
            //    Kuifje started again and tells its master so: the master asks back at once, so the silence ends with
            //    that answer, no round of the master's own in between. Red before: it lasted until that round.
            assertThat(kuifje.ask("tell-master")).as("step 6: Kuifje's word reached its master").isEqualTo("told true");
            assertThat(CommittedWrites.await(LinkedServerModel.MODEL_ID, Duration.ofSeconds(30),
                () -> stateOf(only()) == LinkState.REACHABLE))
                .as("step 6: THE ASSERTION, over at once, inside the grace").isTrue();
            assertThat(count("linked_server_down_subject") - downBefore).as("step 6: no stop alert for it")
                .isEqualTo(1);
            assertThat(count("linked_server_recovered_subject") - recoveredBefore)
                .as("step 6: no recovery alert without a stop alert").isEqualTo(1);
            Now.setOffset(Duration.ZERO);
            //    Something else answers at Kuifje's address (a web page, as a catch-all site of the address's own
            //    server answers): the master says so in those words, never that Kuifje does not answer.
            HttpServer elsewhere = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            elsewhere.createContext("/", exchange -> {
                byte[] page = "<html><body>Welcome</body></html>".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/html");
                exchange.sendResponseHeaders(200, page.length);
                exchange.getResponseBody().write(page);
                exchange.close();
            });
            elsewhere.start();
            try {
                relay.retarget(elsewhere.getAddress().getPort());
                LinkedServers.sweep();
                assertThat((String) only().get(LinkedServerModel.LAST_FAILURE)).as("step 6: a bad answer")
                    .isEqualTo(LinkFailure.BAD_ANSWER.token());
                assertThat(english(Objects.requireNonNull(LinkState.verdict(only())
                    .detail(), "step 6: a verdict saying why"))).as("step 6: in words saying something else answers")
                    .isEqualTo("Something else answers at its address: what came back is no Hohenheim's answer.");
            } finally {
                relay.retarget(kuifje.port());
                elsewhere.stop(0);
            }
            LinkedServers.sweep();
            assertThat(stateOf(only())).as("step 6: Kuifje answers again").isEqualTo(LinkState.REACHABLE);

            // 6b. The link protocol decides, never the build. Kuifje answering on another build in this protocol is
            //     reachable, its build kept as information and nothing raised; one sending no number (a build before
            //     the number) speaks the first protocol. One answering in a newer protocol is said at once naming the
            //     server to update, alerts nobody even past the outage grace, and every carried call is refused before
            //     it is sent, in those words; a call refused there for its protocol (Kuifje updated since its last
            //     check) is said so too and marks it at once; its next answer in this protocol heals it.
            String kuifjeToken = kuifje.token();
            AtomicReference<Object> spoken = new AtomicReference<>(LinkProtocol.VERSION);
            AtomicReference<Object> callsIn = new AtomicReference<>(LinkProtocol.VERSION);
            List<String> reached = new CopyOnWriteArrayList<>();
            HttpServer speaking = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            speaking.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                reached.add(path);
                Map<String, Object> answer = new LinkedHashMap<>();
                int status = 200;
                if (path.equals(ClusterEndpoints.STATUS.toUrl())) {
                    answer.put("name", "Kuifje");
                    answer.put("token", kuifjeToken);
                    answer.put("build", spoken.get() == null ? "a-build-before-the-number" : "another-build");
                    answer.put("time", Now.instant().toString());
                    answer.put("apps", 0);
                    answer.put("sites", 0);
                    if (spoken.get() != null) {
                        answer.put(LinkProtocol.KEY, spoken.get());
                    }
                } else {
                    status = 409;
                    answer.put("refusal", LinkProtocol.REFUSAL);
                    answer.put(LinkProtocol.KEY, callsIn.get());
                }
                byte[] json = Zenit.DRY.toJson(answer).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, json.length);
                exchange.getResponseBody().write(json);
                exchange.close();
            });
            speaking.start();
            String kuifjePeer = ClusterRecords.peerKey(only());
            PeerCalls.Call carriedRead = new PeerCalls.Call(McpCarriedCalls.SURFACE, Map.of("server",
                HohenheimMcpModule.SERVER_NAME, "tool", "read", "arguments", Map.of("codes", List.of("AP1"))),
                TenantConduits.operator(), false);
            String newerWords = "Kuifje speaks a newer link protocol than this server, so no call is carried there"
                + " until this server is updated; nothing was changed.";
            int downBeforeProtocol = count("linked_server_down_subject");
            try {
                relay.retarget(speaking.getAddress().getPort());
                LinkedServers.sweep();
                assertThat(stateOf(only())).as("step 6b: another build, this protocol: reachable")
                    .isEqualTo(LinkState.REACHABLE);
                assertThat((String) only().get(LinkedServerModel.BUILD)).as("step 6b: its build kept as information")
                    .isEqualTo("another-build");
                items.clear();
                ClusterAttention.linkedServers(items);
                assertThat(items).as("step 6b: another build raises nothing").isEmpty();
                spoken.set(null);
                LinkedServers.sweep();
                assertThat(stateOf(only())).as("step 6b: no number is the first protocol")
                    .isEqualTo(LinkProtocol.FIRST == LinkProtocol.VERSION ? LinkState.REACHABLE
                        : LinkState.OLDER_PROTOCOL);

                spoken.set(LinkProtocol.VERSION + 1);
                LinkedServers.sweep();
                assertThat(stateOf(only())).as("step 6b: a newer protocol").isEqualTo(LinkState.NEWER_PROTOCOL);
                assertThat(english(LinkState.NEWER_PROTOCOL.label(null))).isEqualTo("Speaks a newer link protocol");
                assertThat(english(Objects.requireNonNull(LinkState.verdict(only()).detail(), "step 6b: why")))
                    .as("step 6b: which server to update")
                    .isEqualTo("Update this server: until then the two servers do not work together.");
                assertThat((String) only().get(LinkedServerModel.BUILD)).as("step 6b: its build still shown")
                    .isEqualTo("another-build");
                items.clear();
                ClusterAttention.linkedServers(items);
                assertThat(items).as("step 6b: one item at once").hasSize(1);
                assertThat(english(items.getFirst().title())).as("step 6b: naming the server to update")
                    .isEqualTo("Kuifje speaks a newer link protocol: update this server");
                Now.setOffset(Alerts.DOWN_AFTER.plusMinutes(1));
                LinkedServers.sweep();
                assertThat(count("linked_server_down_subject") - downBeforeProtocol)
                    .as("step 6b: no outage alert, past the grace either").isZero();
                Now.setOffset(Duration.ZERO);
                // A sync an earlier good answer asked may still read its generations: it ends before the count.
                awaitSyncs();
                reached.clear();
                assertThat(PeerCalls.carry(kuifjePeer, carriedRead)).as("step 6b: a carried call refused")
                    .isInstanceOfSatisfying(PeerCalls.Refused.class, refused ->
                        assertThat(english(refused.words())).isEqualTo(newerWords));
                assertThat(reached).as("step 6b: refused before it is sent")
                    .doesNotContain(ClusterEndpoints.CALL.toUrl());

                spoken.set(LinkProtocol.VERSION);
                LinkedServers.sweep();
                awaitSyncs();
                assertThat(stateOf(only())).as("step 6b: its status in this protocol heals it")
                    .isEqualTo(LinkState.REACHABLE);
                callsIn.set(LinkProtocol.VERSION + 1);
                assertThat(PeerCalls.carry(kuifjePeer, carriedRead)).as("step 6b: a call refused there for its"
                    + " protocol").isInstanceOfSatisfying(PeerCalls.Refused.class, refused ->
                        assertThat(english(refused.words())).isEqualTo(newerWords));
                assertThat(stateOf(only())).as("step 6b: marked at once").isEqualTo(LinkState.NEWER_PROTOCOL);
            } finally {
                Now.setOffset(Duration.ZERO);
                relay.retarget(kuifje.port());
                speaking.stop(0);
            }
            LinkedServers.sweep();
            assertThat(stateOf(only())).as("step 6b: Kuifje in this protocol again").isEqualTo(LinkState.REACHABLE);
            items.clear();
            ClusterAttention.linkedServers(items);
            assertThat(items).as("step 6b: nothing needs attention").isEmpty();
            //     Kuifje itself answers a call in another protocol with 409, its own number and nothing read, and a
            //     call naming no number (a build before it) as the first protocol.
            String generations = "http://127.0.0.1:" + kuifje.port() + ClusterEndpoints.GENERATIONS.toUrl();
            String key = only().get(LinkedServerModel.LINK_KEY);
            HttpResponse<String> otherProtocol = postWithProtocol(generations, key,
                String.valueOf(LinkProtocol.VERSION + 1));
            assertThat(otherProtocol.statusCode()).as("step 6b: Kuifje refuses another protocol").isEqualTo(409);
            Map<?, ?> refusedThere = (Map<?, ?>) Zenit.DRY.parseJsonTree(otherProtocol.body());
            assertThat(refusedThere.get("refusal")).as("step 6b: as another protocol").isEqualTo(LinkProtocol.REFUSAL);
            assertThat(LinkProtocol.said(refusedThere.get(LinkProtocol.KEY))).as("step 6b: saying its own number")
                .isEqualTo(LinkProtocol.VERSION);
            assertThat(postWithProtocol(generations, key, null).statusCode())
                .as("step 6b: no number is the first protocol").isEqualTo(LinkProtocol.FIRST == LinkProtocol.VERSION
                    ? 200 : 409);

            // 7. Another database answers at the address (a copy with its own identity): "not the server that
            //    joined", alerted at once since it never heals by itself, and nothing further is sent there, neither
            //    by the sweep, Check now nor Remove.
            kuifje.close();
            Path copyDb = directory.resolve("kuifje-copy.db");
            copy(kuifjeDb, copyDb);
            kuifje = boot(directory, copyDb, true, reporter);
            relay.retarget(kuifje.port());
            int downBeforeCopy = count("linked_server_down_subject");
            LinkedServers.sweep();
            Row other = only();
            assertThat(stateOf(other)).as("step 7: not the server that joined").isEqualTo(LinkState.OTHER_SERVER);
            assertThat(english(LinkState.OTHER_SERVER.label(null))).isEqualTo("Not the server that joined");
            assertThat(count("linked_server_down_subject") - downBeforeCopy).as("step 7: alerted at once")
                .isEqualTo(1);
            // A sync an earlier good answer asked may still be on its way: it ends before the count is taken.
            awaitSyncs();
            int sent = relay.accepted();
            assertThat(LinkedServers.sweep()).as("step 7: the sweep asks it nothing").isZero();
            assertThat(check(other)).isEqualTo(LinkState.OTHER_SERVER.token());
            assertThat(remove(other)).as("step 7: removed here only").isEqualTo(LinkedServers.Removal.NOT_SENT.token());
            assertThat(relay.accepted()).as("step 7: nothing was sent there").isEqualTo(sent);
            assertThat(LinkedServers.all()).isEmpty();
            // The copy still holds the link; removing it there finds no link here any more.
            assertThat(kuifje.ask("remove-master")).isEqualTo("removed " + LinkedServers.Removal.LEFT.token());
            assertThat(kuifje.ask("rows")).isEqualTo("rows -");

            // 8. Remove from the master with Kuifje up: both sides forget the link, and the codes Kuifje made while
            //    linked live on no server here any more: nothing here has them.
            add(codeOf(kuifje.ask("offer")));
            List<String> removedCodes = codesOf(kuifje);
            livesOn(removedCodes, ClusterRecords.peerKey(only()), "step 8: before removing");
            assertThat(remove(only())).as("step 8: removed on both")
                .isEqualTo(LinkedServers.Removal.LEFT.token());
            assertThat(kuifje.ask("rows")).as("step 8: Kuifje forgot it too").isEqualTo("rows -");
            livesOn(removedCodes, null, "step 8: removed");
            // And with Kuifje not answering: the master forgets it and says Kuifje still holds it until removed
            // there.
            add(codeOf(kuifje.ask("offer")));
            List<String> downCodes = codesOf(kuifje);
            livesOn(downCodes, ClusterRecords.peerKey(only()), "step 8: before removing a silent server");
            relay.retarget(closedPort());
            assertThat(remove(only())).as("step 8: removed here only")
                .isEqualTo(LinkedServers.Removal.KEPT_THERE.token());
            assertThat(LinkedServers.all()).isEmpty();
            livesOn(downCodes, null, "step 8: a silent server removed");
            relay.retarget(kuifje.port());
            assertThat(kuifje.ask("rows")).as("step 8: Kuifje still holds the link")
                .startsWith("rows Robbedoes|managed_by|");
            assertThat(kuifje.ask("remove-master")).isEqualTo("removed " + LinkedServers.Removal.LEFT.token());
            // Removed on Kuifje with its master up: the master forgets the link as well, recorded as asked with
            // Kuifje's key and not from a browser.
            add(codeOf(kuifje.ask("offer")));
            assertThat(originsOf(LinkedServerModel.MODEL_ID, kuifje, "remove-master",
                "removed " + LinkedServers.Removal.LEFT.token())).as("step 8: the origin of the master's own removal")
                .containsExactly(AccountabilityOrigin.API.token());
            assertThat(LinkedServers.all()).as("step 8: removed on Kuifje, forgotten here too").isEmpty();

            // 9. One link is made at a time. Two joins reach Kuifje at the same instant, each with a valid code of
            //    its own: exactly one links a master, the other is refused in words. A join Robbedoes never
            //    recorded (these come from the test, not its add) leaves only void grants here: Kuifje's codes from
            //    them live on no server Robbedoes knows. Two adds on the master at once: exactly one links Kuifje,
            //    the other is refused in words.
            String first = codeOf(kuifje.ask("offer 1"));
            String second = codeOf(kuifje.ask("offer 2"));
            List<Object> joins = atOnce(() -> LinkCalls.join(CHILD_ADDRESS, joinBody(first)),
                () -> LinkCalls.join(CHILD_ADDRESS, joinBody(second)));
            List<Integer> statuses = new ArrayList<>();
            String refusal = null;
            for (Object join : joins) {
                LinkCalls.Answered answered = (LinkCalls.Answered) join;
                statuses.add(answered.status());
                if (answered.status() != 200) {
                    refusal = english(JoinRefusal.byToken(String.valueOf(answered.body().get("refusal"))).message());
                }
            }
            assertThat(statuses).as("step 9: one join links, one is refused").containsExactlyInAnyOrder(200, 409);
            assertThat(refusal).as("step 9: in words").isEqualTo(english(JoinRefusal.HAS_MASTER.message()));
            assertThat(kuifje.ask("rows")).as("step 9: Kuifje holds one master")
                .startsWith("rows Robbedoes|managed_by|").doesNotContain(";");
            List<String> unrecorded = codesOf(kuifje);
            assertThat(unrecorded).as("step 9: the join renumbered Kuifje").isNotEmpty();
            for (String each : unrecorded) {
                assertThat(voidGrantHolds(each)).as("step 9: %s lies in a void grant", each).isTrue();
                assertThat(CodeHomes.peerOf(each)).as("step 9: %s lives on no server here", each).isNull();
            }
            // That master's keys are the test's, not Robbedoes': removing it there finds no link here.
            assertThat(kuifje.ask("remove-master")).isEqualTo("removed " + LinkedServers.Removal.LEFT.token());
            String third = codeOf(kuifje.ask("offer 1"));
            String fourth = codeOf(kuifje.ask("offer 2"));
            List<Object> adds = atOnce(() -> addOrRefusal(third), () -> addOrRefusal(fourth));
            assertThat(adds).as("step 9: one add links Kuifje, the other is refused in words")
                .containsExactlyInAnyOrder("Kuifje", "refused Another linked server already has this name.");
            assertThat(kuifje.ask("rows")).as("step 9: Kuifje holds one master")
                .startsWith("rows Robbedoes|managed_by|").doesNotContain(";");
            assertThat(remove(only())).isEqualTo(LinkedServers.Removal.LEFT.token());

            // 10. The answer of a join is lost on its way back (the master's relay cuts it off): Kuifje committed the
            //     link, the master holds none and says Kuifje did not answer. Kuifje says it is joining, not
            //     confirmed, and a refused check inside the window keeps it; past the window its next check undoes
            //     the join by itself: no master, its own numbering again, the app's new code kept and its old
            //     spelling still naming it, the master's grant void. A fresh code then joins again, confirmed at once.
            awaitSyncs();
            String[] lostApp = after("app ", kuifje.ask("app lost-answer-app")).split(" ");
            String lost = codeOf(kuifje.ask("offer"));
            UUID lostAttempt = Uuids.v7();
            relay.dropAnswers(true);
            try {
                DomainRefusal uncertain = assertThrows(DomainRefusal.class, () -> add(lost, lostAttempt));
                assertThat(uncertain.reason()).isEqualTo(ZenitRefusalReason.OUTCOME_UNKNOWN);
                assertThat(english(uncertain.shown())).as("step 10: the master heard no answer")
                    .startsWith(CHILD_ADDRESS + " did not answer.");
            } finally {
                relay.dropAnswers(false);
            }
            int afterLoss = relay.accepted();
            assertThat(assertThrows(DomainRefusal.class, () -> add(lost, lostAttempt)).reason())
                .as("step 10: replay still needs reconciliation").isEqualTo(ZenitRefusalReason.OUTCOME_UNKNOWN);
            assertThat(relay.accepted()).as("step 10: no second join").isEqualTo(afterLoss);
            assertThat(LinkedServers.all()).as("step 10: the master holds no link").isEmpty();
            String joining = "rows Robbedoes|managed_by|" + LinkState.JOINING.token() + "|";
            assertThat(kuifje.ask("rows")).as("step 10: Kuifje is joining, not confirmed").startsWith(joining);
            String renumbered = after("code ", kuifje.ask("code " + InstanceModel.MODEL_ID + " " + lostApp[0]));
            assertThat(renumbered).as("step 10: the join renumbered the app").isNotEqualTo(lostApp[1]);
            assertThat(voidGrantHolds(renumbered)).as("step 10: in a grant the master never put in force").isTrue();
            assertThat(kuifje.ask("probe")).as("step 10: refused inside the window, it stays joining")
                .startsWith(joining);
            // A minute past the window a join waits for its confirmation (LinkedServers.CONFIRM_WITHIN).
            assertThat(kuifje.ask("offset " + LinkedServers.CONFIRM_WITHIN.plusMinutes(1).toMinutes())).isEqualTo("ok");
            assertThat(kuifje.ask("probe")).as("step 10: past the window Kuifje undoes the join").isEqualTo("rows -");
            // Kuifje's clock is set back now: the task runs it records meanwhile are stamped after step 11's join, and
            // that join still renumbers each of them (core's taken-in codes, never the clock; TR556 lived on no server
            // in step 11, 4 of 5 runs of 2026-12-05, while the join judged by time).
            assertThat(kuifje.ask("offset 0")).isEqualTo("ok");
            assertThat(after("code ", kuifje.ask("code " + InstanceModel.MODEL_ID + " " + lostApp[0])))
                .as("step 10: the app keeps its new code").isEqualTo(renumbered);
            assertThat(kuifje.ask("key-of " + InstanceModel.MODEL_ID + " " + lostApp[1]))
                .as("step 10: its old spelling still names it").isEqualTo("key " + lostApp[0]);
            assertThat(CodeHomes.peerOf(renumbered)).as("step 10: its code lives on no server here").isNull();
            assertThat(add(codeOf(kuifje.ask("offer")))).as("step 10: a fresh code joins again").isEqualTo("Kuifje");
            assertThat(stateOf(only())).as("step 10: confirmed on the master").isEqualTo(LinkState.REACHABLE);
            assertThat(kuifje.ask("rows")).as("step 10: and on Kuifje")
                .startsWith("rows Robbedoes|managed_by|reachable|");
            assertThat(remove(only())).isEqualTo(LinkedServers.Removal.LEFT.token());

            // 11. The master records the link and stops before its confirming call (the add's commit alone, as a
            //     master that stopped right after it leaves it), and Kuifje cannot reach it: both sides say joining.
            //     Past the window Kuifje undoes its join; the master, reaching Kuifje again, is refused and forgets
            //     its unconfirmed row. Neither side is left linked alone, and nobody repaired anything.
            awaitSyncs();
            UUID heldId = Uuids.v7();
            String heldKey = SecureTokens.randomToken(32);
            LinkCalls.Answered held = (LinkCalls.Answered) LinkCalls.join(CHILD_ADDRESS,
                joinBody(codeOf(kuifje.ask("offer")), heldId, heldKey));
            assertThat(held.status()).as("step 11: Kuifje took the join").isEqualTo(200);
            List<String> heldCodes = codesOf(kuifje);
            assertThat(kuifje.ask("cut")).isEqualTo("ok");
            LinkedServers.recorded(heldId, "Kuifje", CHILD_ADDRESS, heldKey, held.body(), null);
            livesOn(heldCodes, heldId.toString(), "step 11: recorded");
            assertThat(stateOf(only())).as("step 11: the master's row is not confirmed").isEqualTo(LinkState.JOINING);
            assertThat(kuifje.ask("rows")).as("step 11: nor Kuifje's").startsWith(joining);
            // From the clock it joined on (set back to none in step 10), a minute past LinkedServers.CONFIRM_WITHIN.
            assertThat(kuifje.ask("offset " + LinkedServers.CONFIRM_WITHIN.plusMinutes(1).toMinutes())).isEqualTo("ok");
            assertThat(kuifje.ask("probe")).as("step 11: past the window, its master out of reach, Kuifje undoes it")
                .isEqualTo("rows -");
            assertThat(kuifje.ask("offset 0")).isEqualTo("ok");
            assertThat(kuifje.ask("mend")).isEqualTo("ok");
            awaitSyncs();
            LinkedServers.sweep();
            assertThat(LinkedServers.all()).as("step 11: refused by Kuifje, the master forgets its unconfirmed row")
                .isEmpty();
            livesOn(heldCodes, null, "step 11: the unconfirmed row forgotten");

            // 12. Refusals, each in words: a second master, a managed server adding one, a master getting a master,
            //     then a wrong, a used and an expired code, and the spent failure budget.
            String used = codeOf(kuifje.ask("offer"));
            add(used);
            assertThat(kuifje.ask("offer")).as("step 12: a managed server gets no second master")
                .isEqualTo("refused " + english(JoinRefusal.HAS_MASTER.message()));
            assertThat(kuifje.ask("add Gaston https://gaston.cluster.test WWWW-WWWW-WWWW"))
                .as("step 12: a managed server adds no server")
                .isEqualTo("refused This server is managed by Robbedoes; a managed server manages no other servers.");
            // An operation a fact keeps from running is offered dead with its reason, and refused in those words.
            DomainRefusal mastered = assertThrows(DomainRefusal.class, () -> OperationPipeline.invoke(
                OperationRequest.of(LinkedServerParts.OFFER_JOIN, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(TestAccessContexts.allAllowed())));
            assertThat(english(mastered.shown())).as("step 12: a master gets no master")
                .isEqualTo(english(JoinRefusal.MANAGES_OTHERS.message()));
            remove(only());
            // The master's own address is refused before anything is sent.
            assertThat(words(assertThrows(Violations.class, () -> OperationPipeline.invoke(
                OperationRequest.of(LinkedServerParts.ADD, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(TestAccessContexts.allAllowed())
                    .form(Map.of("name", "Self", "address", "https://" + MASTER_HOST,
                        "join_code", "WWWW-WWWW-WWWW", "who_sees", "everyone"))))))
                .as("step 12: this server's own address")
                .isEqualTo("This is this server's own address. Enter the address of the other Hohenheim.");
            //    A loopback address, which no link call of this server ever reaches, is refused on the address field in
            //    words saying so, before any join code is spent; nothing is sent.
            int beforeLoopback = relay.accepted();
            Violations loopback = assertThrows(Violations.class, () -> OperationPipeline.invoke(
                OperationRequest.of(LinkedServerParts.ADD, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(TestAccessContexts.allAllowed())
                    .form(Map.of("name", "Loop", "address", "https://127.0.0.1", "join_code", "WWWW-WWWW-WWWW", "who_sees", "everyone"))));
            assertThat(loopback.all()).as("step 12: on the address field").extracting(Violation::path)
                .containsExactly("address");
            assertThat(words(loopback)).as("step 12: saying why it is never reached")
                .startsWith("This server cannot call that address: ");
            assertThat(relay.accepted()).as("step 12: nothing was sent for it").isEqualTo(beforeLoopback);

            // The expired code first, then Kuifje's clock stays ahead: the failure budget only ever moves forward.
            String late = codeOf(kuifje.ask("offer"));
            // A minute past the code's life (LinkedServers.CODE_LIFE), from the clock it was offered on (set back to
            // none in step 11).
            assertThat(kuifje.ask("offset " + LinkedServers.CODE_LIFE.plusMinutes(1).toMinutes())).isEqualTo("ok");
            assertThat(refusedAdd(late)).as("step 12: an expired code")
                .isEqualTo(english(JoinRefusal.EXPIRED.message()));
            assertThat(refusedAdd("WWWW-WWWW-WWWW")).as("step 12: a wrong code")
                .isEqualTo(english(JoinRefusal.NO_SUCH_CODE.message()));
            assertThat(refusedAdd(used)).as("step 12: a used code")
                .isEqualTo(english(JoinRefusal.NO_SUCH_CODE.message()));
            refusedAdd("WWWW-WWWW-WWWX");
            refusedAdd("WWWW-WWWW-WWWY");
            String right = codeOf(kuifje.ask("offer"));
            assertThat(refusedAdd(right)).as("step 12: the budget is spent, so even the right code is not looked at")
                .isEqualTo(english(JoinRefusal.TOO_MANY_TRIES.message()));
            assertThat(LinkedServers.all()).as("step 12: no refused join linked anything").isEmpty();
        } finally {
            try {
                kuifje.close();
            } finally {
                forgetLinks();
            }
        }
    }

    /**
     * The link protocol number is bound to every shape that crosses the link, read from the homes that declare them:
     * a change of one fails here until its author states how an older server reads it, and a change it would misread
     * raises the number (src/browserTest/resources/link-protocol.pin says how).
     */
    @Test
    void theLinkProtocolNumberIsBoundToTheShapesThatCrossTheLink() throws Exception {
        // 1. The shapes as this build declares them are the ones pinned; a change fails, writing the file to decide.
        Path pin = Path.of(System.getProperty("user.dir"), "src", "browserTest", "resources", "link-protocol.pin");
        List<String> lines = Files.readAllLines(pin);
        List<String> shapes = linkShapes();
        String digest = SecureTokens.sha256Hex(String.join("\n", shapes)).substring(0, 16);
        List<String> pinned = lines.stream().filter(line -> line.startsWith(SHAPE)).map(line -> line.substring(
            SHAPE.length())).toList();
        if (!pinned.equals(shapes)) {
            List<String> proposal = new ArrayList<>(lines.stream().filter(line -> !line.startsWith(SHAPE)).toList());
            proposal.add(DECIDED + digest + " " + UNDECIDED + " <what changed, and why an older server ignores or"
                + " refuses it, or misreads it>");
            shapes.forEach(shape -> proposal.add(SHAPE + shape));
            Path proposed = Path.of(System.getProperty("user.dir"), "build", "link-protocol", "link-protocol.pin");
            Files.createDirectories(proposed.getParent());
            Files.write(proposed, proposal);
        }
        assertThat(shapes).as("step 1: the shapes that cross the link changed. Decide how a server on an older build"
            + " reads the change: one that IGNORES it or REFUSES it per call (a new call, op, key, kind or field it"
            + " does not know) keeps LinkProtocol.VERSION; one it would MISREAD (a key whose meaning or shape changed)"
            + " raises LinkProtocol.VERSION by one. Then copy %s over %s, its '%s' replaced by 'ignores' or 'misreads'"
            + " and its words by what changed", "build/link-protocol/link-protocol.pin", "src/browserTest/resources/"
            + "link-protocol.pin", UNDECIDED).isEqualTo(pinned);

        // 2. The last decision names these shapes, each decision says how an older server reads its change, and the
        //    number is the first plus one for each change an older server would misread.
        List<String[]> decided = lines.stream().filter(line -> line.startsWith(DECIDED))
            .map(line -> line.substring(DECIDED.length()).split(" ", 3)).toList();
        assertThat(decided).as("step 2: decisions").isNotEmpty();
        assertThat(decided.getFirst()[1]).as("step 2: the first decision is the first protocol").isEqualTo("first");
        assertThat(decided.getLast()[0]).as("step 2: the last decision names these shapes").isEqualTo(digest);
        long misread = 0;
        for (String[] decision : decided.subList(1, decided.size())) {
            assertThat(decision[1]).as("step 2: decided how an older server reads it: %s", decision[0])
                .isIn("ignores", "misreads");
            misread += "misreads".equals(decision[1]) ? 1 : 0;
        }
        assertThat(LinkProtocol.VERSION).as("step 2: the number is the first plus each change misread")
            .isEqualTo(LinkProtocol.FIRST + misread);
    }

    private static final String SHAPE = "shape ";
    private static final String DECIDED = "decided ";
    private static final String UNDECIDED = "undecided";

    /** @return every shape that crosses the link, one line each, sorted: read from the homes that declare them */
    private static List<String> linkShapes() throws Exception {
        List<String> shapes = new ArrayList<>();
        for (Field field : ClusterEndpoints.class.getFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.get(null) instanceof Endpoint<?> endpoint) {
                shapes.add("call " + endpoint.toUrl());
            }
        }
        shapes.add("join body " + keys(LinkedServers.joinBody("code", "https://" + MASTER_HOST, "key", "ticket")));
        shapes.add("status answer " + keys(LinkedServers.ownStatus((Row) null)));
        MasterWord word = MasterWord.of(TestAccessContexts.allAllowed(), List.of()).ofRecords(Set.of(),
            Map.of(InstanceModel.MODEL_ID, Map.of("7", Set.of("view")))).withOrder("order");
        shapes.add("carried call " + keys(ClusterCalls.carriedBody("person", "name", word, McpCarriedCalls.SURFACE,
            Map.of())));
        shapes.add("carried call records " + word.wire().get("records"));
        shapes.addAll(ClusterSftp.shapes());
        shapes.addAll(TrafficWire.shapes());
        shapes.addAll(SpeedHeld.shapes());
        shapes.addAll(SystemHeld.shapes());
        shapes.addAll(SpeedStates.shapes());
        shapes.add("shared row " + components(SharedRow.class));
        shapes.add("shared rows page " + components(SharedRowsPage.class));
        shapes.add("move plan " + String.join(" ", AppMoveOrders.FROM_SOURCE.stream().sorted().toList()));
        shapes.add("move address plan " + String.join(" ", AppMoveOrders.FROM_ADDRESS_SOURCE.stream().sorted()
            .toList()));
        shapes.add("move plan when given " + String.join(" ", AppMoveOrders.FROM_SOURCE_WHEN_GIVEN.stream().sorted()
            .toList()));
        shapes.add("move archive formats " + BackupManifest.VERSION_WITHOUT_PROFILE + "-" + BackupManifest.FORMAT_VERSION);
        shapes.add("move ticket answer " + keys(AppMoveOrders.passedOn(AppMoveReceiver.ticketAnswer("ticket", "half",
            "host", null, null, List.of(), null, null), null, "token", "name")));
        shapes.add("move settle body " + keys(AppMoves.settleBody("code", "server")));
        shapes.add("move target settle body " + keys(AppMoveOrders.settleAsked("code", "source")));
        shapes.add("move repoint body op " + keys(AppMoveOrders.repointAsked(List.of(), null, null, null, null, null,
            null)));
        shapes.add("link header " + LinkProtocol.HEADER);
        shapes.add("other protocol answer " + keys(LinkProtocol.refusalBody()) + " refusal=" + LinkProtocol.REFUSAL);
        // Each op as the endpoint or surface taking it reads it.
        for (String op : List.of(AppMoveOrders.OP_TICKET, AppMoveOrders.OP_SETTLE)) {
            shapes.add("op " + ClusterEndpoints.MOVE.toUrl() + " " + op);
        }
        shapes.add("op " + ClusterEndpoints.MOVE_SETTLE.toUrl() + " " + AppMoveOrders.OP_REPOINT);
        shapes.add("op surface " + AppMoveReceiver.SURFACE + " " + AppMoveReceiver.OP_RECEIVE);
        shapes.add("op surface " + AppMoveReceiver.SURFACE + " " + AppMoveReceiver.OP_RECEIVE_ADDRESS);
        for (String op : List.of(ConnectionHandOvers.BRING, ConnectionHandOvers.RENEW, ConnectionHandOvers.HOLDER_LEFT,
                ConnectionHandOvers.HOLDER_ADDED)) {
            shapes.add("op " + ClusterEndpoints.CONNECTION.toUrl() + " " + op);
        }
        for (String op : List.of(ConnectionHandOvers.OP_CHECK, ConnectionHandOvers.HOME_LEFT, ConnectionHandOvers.RENEW,
                ConnectionHandOvers.HOLDER_LEFT, ConnectionHandOvers.HOLDER_ADDED)) {
            shapes.add("op " + ClusterEndpoints.CONNECTION_RENEW.toUrl() + " " + op);
        }
        for (String op : List.of(LinkedChallenges.OP_HOLDS, LinkedChallenges.OP_PUBLISH, LinkedChallenges.OP_CLEANUP)) {
            shapes.add("op " + ClusterEndpoints.CHALLENGE.toUrl() + " " + op);
        }
        for (JoinRefusal refusal : JoinRefusal.values()) {
            shapes.add("join refusal " + refusal.token());
        }
        for (CarriedCallRefusal refusal : CarriedCallRefusal.values()) {
            shapes.add("carried call refusal " + refusal.token() + (refusal.answeredByTheServer() ? " answered" : ""));
        }
        for (LinkFailure failure : LinkFailure.values()) {
            shapes.add("link failure " + failure.token());
        }
        for (LinkCallError error : LinkCallError.values()) {
            shapes.add("call error " + LinkCallError.KEY + "=" + error.token());
        }
        for (Model model : SharedModels.served()) {
            List<String> fields = new ArrayList<>();
            model.getSchema().getFields().forEach((name, field) -> fields.add(name + ":"
                + field.getClass().getSimpleName()));
            Collections.sort(fields);
            shapes.add("shared kind " + model.getModelId() + " " + String.join(" ", fields));
        }
        Collections.sort(shapes);
        return shapes;
    }

    private static String keys(Map<String, Object> body) {
        return String.join(" ", body.keySet().stream().sorted().toList());
    }

    private static String components(Class<? extends Record> record) {
        List<String> names = new ArrayList<>();
        for (RecordComponent component : record.getRecordComponents()) {
            names.add(component.getName());
        }
        return String.join(" ", names);
    }

    /**
     * Three linked servers that never answer are all judged in one sweep within about one call's wait: the sweep asks
     * them at the same time, each check writing its own row.
     */
    @Test
    void silentServersAreAskedAtTheSameTime() throws Exception {
        List<Socket> held = new CopyOnWriteArrayList<>();
        List<OutboundTlsStub> routes = new ArrayList<>();
        // A listener that takes every connection and says nothing: each call waits for its own deadline.
        try (ExecutorService holder = Executors.newVirtualThreadPerTaskExecutor();
             ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            holder.submit(() -> {
                while (!silent.isClosed()) {
                    held.add(silent.accept());
                }
                return null;
            });
            // Each call waits two seconds, not the ten a production call may take: the rule is the sweep's, not the
            // deadline's length (LinkCalls' test seam).
            LinkCalls.overrideDeadlineForTest(Duration.ofSeconds(2));
            try {
                for (String name : List.of("gaston", "lagaffe", "prunelle")) {
                    String host = name + ".cluster.test";
                    routes.add(OutboundFixture.routeTls(host, silent.getLocalPort()));
                    plant(name, "https://" + host);
                }

                // 1. One of them alone: Check now waits a whole call for nothing, the yardstick of one silent server.
                Now.Stopwatch one = Now.stopwatch();
                LinkedServers.check(LinkedServers.all().getFirst());
                Duration alone = Duration.ofNanos(one.elapsedNanos());
                assertThat(alone).as("step 1: a silent server costs a wait").isGreaterThan(Duration.ofSeconds(1));

                // 2. The sweep asks all three at the same time: together they take about as long as one, never three
                //    one after another.
                Now.Stopwatch all = Now.stopwatch();
                assertThat(LinkedServers.sweep()).as("step 2: all three asked").isEqualTo(3);
                Duration together = Duration.ofNanos(all.elapsedNanos());
                assertThat(together).as("step 2: judged within one wait, not one after another (one took %s)", alone)
                    .isLessThan(alone.multipliedBy(2));

                // 3. Each is judged on its own row: none answers.
                for (Row row : LinkedServers.all()) {
                    assertThat(stateOf(row)).as("step 3: %s does not answer", (Object) row.get(LinkedServerModel.NAME))
                        .isEqualTo(LinkState.NOT_ANSWERING);
                }
            } finally {
                LinkCalls.overrideDeadlineForTest(null);
                // The planted rows go first: a later close failing must not leave them for the other journey.
                Models.get(LinkedServerModel.class).find().delete();
                for (int at = routes.size() - 1; at >= 0; at--) {
                    routes.get(at).close();
                }
                // The listener ends, then its accepting thread, so no connection is taken after the held ones close.
                silent.close();
                holder.close();
                for (Socket socket : held) {
                    socket.close();
                }
            }
        }
    }

    /** Boots Kuifje on its database and publishes how long it took. */
    private static ForkedHohenheim boot(Path directory, Path database, boolean freshIdentity, TestReporter reporter)
            throws Exception {
        return boot(directory, database, freshIdentity, reporter, false);
    }

    /** @param masterSilent whether Kuifje's calls to the master reach nothing from its start until "mend" */
    private static ForkedHohenheim boot(Path directory, Path database, boolean freshIdentity, TestReporter reporter,
                                        boolean masterSilent) throws Exception {
        ForkedHohenheim kuifje = ForkedHohenheim.start(directory, database, "Kuifje", MASTER_HOST, APP.port(),
            freshIdentity, masterSilent);
        reporter.publishEntry("childBootMs", String.valueOf(kuifje.bootTime().toMillis()));
        return kuifje;
    }

    private static String codeOf(String answer) {
        assertThat(answer).as("the child issued a code").startsWith("code ");
        return answer.substring("code ".length());
    }

    private static String add(String code) {
        return add(code, Uuids.v7());
    }

    private static String add(String code, UUID invocation) {
        return OperationPipeline.invoke(OperationRequest.of(LinkedServerParts.ADD, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TestAccessContexts.allAllowed()).invocation(invocation)
            .form(Map.of("name", "Kuifje", "address", CHILD_ADDRESS, "join_code", code, "who_sees", "everyone"))).value();
    }

    private static String refusedAdd(String code) {
        DomainRefusal refused = assertThrows(DomainRefusal.class, () -> add(code));
        assertThat(refused.field()).isEqualTo("join_code");
        assertThat(refused.externalReceiptKey()).isNotNull();
        return english(refused.shown());
    }

    /** @return what an add answered: the name it linked, or "refused" and its words */
    private static Object addOrRefusal(String code) {
        try {
            return add(code);
        } catch (Violations refused) {
            return "refused " + words(refused);
        } catch (DomainRefusal refused) {
            assertThat(refused.field()).isEqualTo("name");
            assertThat(refused.externalReceiptKey()).isNotNull();
            return "refused " + english(refused.shown());
        }
    }

    /**
     * @return a join's body as Robbedoes sends it, presenting {@code code}, a key of its own and its ticket for the
     *         code numbers
     */
    private static Map<String, Object> joinBody(String code) {
        return joinBody(code, Uuids.v7(), SecureTokens.randomToken(32));
    }

    /** @return a join's body as Robbedoes sends it for the row {@code id}, Kuifje to present {@code key} to it */
    private static Map<String, Object> joinBody(String code, UUID id, String key) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("name", "Robbedoes");
        body.put("base_url", "https://" + MASTER_HOST);
        body.put("token", ControllerIdentity.token());
        body.put("build", LinkedServers.ownVersion());
        body.put(LinkProtocol.KEY, LinkProtocol.VERSION);
        body.put("key", key);
        body.put("ticket", ClusterCodes.ticket(id, key));
        return body;
    }

    /** @return what each call answered, the calls started together on threads of their own */
    @SafeVarargs
    private static List<Object> atOnce(Callable<Object>... calls) throws Exception {
        CyclicBarrier start = new CyclicBarrier(calls.length);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Object>> started = new ArrayList<>();
            for (Callable<Object> call : calls) {
                started.add(pool.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    return call.call();
                }));
            }
            List<Object> answers = new ArrayList<>();
            for (Future<Object> answer : started) {
                answers.add(answer.get(60, TimeUnit.SECONDS));
            }
            return answers;
        }
    }

    private static String check(Row row) {
        return OperationPipeline.invoke(OperationRequest.of(LinkedServerParts.CHECK, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TestAccessContexts.allAllowed())
            .subjectKeys(List.of(String.valueOf((Object) row.get(LinkedServerModel.ID))))).value();
    }

    /** @return the answer of a link call at {@code url} with the master's key, naming {@code protocol} or none */
    private static HttpResponse<String> postWithProtocol(String url, String key, @Nullable String protocol)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{}"));
        if (protocol != null) {
            request.header(LinkProtocol.HEADER, protocol);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String remove(Row row) {
        return OperationPipeline.invoke(OperationRequest.of(LinkedServerParts.REMOVE, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TestAccessContexts.allAllowed())
            .subjectKeys(List.of(String.valueOf((Object) row.get(LinkedServerModel.ID))))).value();
    }

    /**
     * Has the linked server do what {@code ask} says, its answer starting with {@code answered}.
     *
     * @return the origin each write and removal of the model's rows on this master was attributed to meanwhile
     */
    private static List<String> originsOf(Identifier model, ForkedHohenheim server, String ask, String answered)
            throws Exception {
        List<String> origins = new CopyOnWriteArrayList<>();
        ModelHook<SaveToDatasource> written = context -> noteOrigin(origins, model, context.getModel());
        ModelHook<RemoveFromDatasource> removed = context -> noteOrigin(origins, model, context.getModel());
        GlobalModelHooks.addBeforeWriteHook(written);
        GlobalModelHooks.addBeforeRemoveHook(removed);
        try {
            assertThat(server.ask(ask)).as(ask).startsWith(answered);
        } finally {
            GlobalModelHooks.removeBeforeWriteHook(written);
            GlobalModelHooks.removeBeforeRemoveHook(removed);
        }
        return List.copyOf(origins);
    }

    private static void noteOrigin(List<String> origins, Identifier model, @Nullable Model written) {
        if (written != null && model.equals(written.getModelId())) {
            origins.add(Accountability.current().origin().token());
        }
    }

    /** @return the one linked server of the master */
    private static Row only() {
        List<Row> rows = LinkedServers.all();
        assertThat(rows).as("the master holds one link").hasSize(1);
        return rows.getFirst();
    }

    private static LinkState stateOf(Row row) {
        return LinkState.of(row);
    }

    /** @return how many webhook bodies carry this alert's catalog key */
    /** @return {@link #count} once it is at least the wanted number, or as it stands after ten seconds */
    private static int countOnce(String key, int wanted) throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        synchronized (BODIES) {
            for (long left = 1; count(key) < wanted && left > 0; left = (until - System.nanoTime()) / 1_000_000) {
                BODIES.wait(left);
            }
        }
        return count(key);
    }

    private static int count(String key) {
        return (int) BODIES.stream().filter(body -> body.contains(key)).count();
    }

    private static String english(Microcopy copy) {
        return copy.tryResolve(LocaleChain.ofTags("en"), MessageResolvers.getDefault());
    }

    private static String words(Violations refused) {
        List<String> words = new ArrayList<>();
        for (Violation violation : refused) {
            words.add(english(violation.message()));
        }
        return String.join(" / ", words);
    }

    /** Copies a stopped server's SQLite file, with its write-ahead log when one is left. */
    private static void copy(Path from, Path to) throws Exception {
        Files.copy(from, to);
        for (String suffix : List.of("-wal", "-shm")) {
            Path side = from.resolveSibling(from.getFileName() + suffix);
            if (Files.exists(side)) {
                Files.copy(side, to.resolveSibling(to.getFileName() + suffix));
            }
        }
    }
}
