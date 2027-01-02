package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.server.files.HostPlaces;
import be.elevenways.hohenheim.test.ScratchPlaces;
import be.elevenways.hohenheim.server.traffic.HohenheimTraffic;
import be.elevenways.hohenheim.server.security.KernelRecords;
import be.elevenways.zenit.traffic.common.HitFacts;
import be.elevenways.zenit.traffic.common.TrafficHit;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.hohenheim.server.files.InstanceSftpRealm;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.cluster.LinkFailure;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.instance.CertificateHandOverOperations;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.CertificateHandOverModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.ControllerIdentityModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DnsPeerModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.EnvironmentModel;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.ServerRecords;
import be.elevenways.hohenheim.server.host.SshRecording;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.test.AlertMails;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.FakeNetbird;
import be.elevenways.hohenheim.test.PrivateNamesWorld;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceLinkModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SpeedRunModel;
import be.elevenways.hohenheim.model.StackDeploymentModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.HohenheimSettingsBoot;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.auth.ProteusSignIn;
import be.elevenways.hohenheim.server.cms.LinkedServerParts;
import be.elevenways.hohenheim.server.cms.SiteWrites;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.dns.SecondaryZoneService;
import be.elevenways.hohenheim.server.instance.AppLinks;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceStats;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.network.PrivateNames;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.task.CleanOrphanCertificates;
import be.elevenways.hohenheim.server.proxy.ProxyReloadHooks;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.proxy.SiteDispatcher;
import be.elevenways.hohenheim.server.recovery.PutBack;
import be.elevenways.hohenheim.server.speed.SpeedHeld;
import be.elevenways.hohenheim.server.speed.SpeedProgram;
import be.elevenways.hohenheim.server.speed.SpeedResults;
import be.elevenways.hohenheim.server.speed.SpeedRuns;
import be.elevenways.hohenheim.server.speed.SpeedStandIn;
import be.elevenways.hohenheim.server.speed.SpeedStates;
import be.elevenways.hohenheim.server.vpn.VpnConnections;
import be.elevenways.hohenheim.server.vpn.VpnDeviceNames;
import be.elevenways.hohenheim.server.vpn.VpnDnsListener;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeNativeDaemons;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.i18n.MessageResolvers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.testsupport.thread.ThreadWaits;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpCarriedCalls;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.identity.IdentityProviderRegistry;
import be.elevenways.zenit.auth.test.TestSessions;
import be.elevenways.constateur.ReferenceTable;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.Operations;
import be.elevenways.zenit.common.operation.SecretResult;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.code.CodeBlockModel;
import be.elevenways.zenit.common.orm.code.CodeBlocks;
import be.elevenways.zenit.common.orm.code.CodeWant;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeKinds;
import be.elevenways.zenit.common.orm.code.RecordCodeModel;
import be.elevenways.zenit.common.orm.history.ActionModel;
import be.elevenways.zenit.common.orm.history.HistoryText;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.peer.SharedModels;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.session.SessionToken;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import be.elevenways.zenit.common.task.orm.SystemTaskModel;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.delivery.envelope.MailEnvelope;
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.OutgoingMessage;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.delivery.test.support.FakeTransport;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.http.SessionCookies;
import be.elevenways.zenit.server.http.ZenitHttpServer;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.peer.CarriedReads;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.peer.SharedRows;
import be.elevenways.zenit.server.peer.SharedStates;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.security.SecurityEvents;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import be.elevenways.zenit.server.task.TaskRuntime;
import be.elevenways.zenit.server.task.TaskSchedule;
import be.elevenways.zenit.server.task.TaskService;
import be.elevenways.zenit.sftp.server.SftpServer;
import be.elevenways.zenit.sftp.server.SftpSessionInfo;
import be.elevenways.zenit.sftp.server.SftpVoucher;
import be.elevenways.zenit.test.support.CommittedWrites;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.MigratedDatabase;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.OutboundTlsStub;
import be.elevenways.zenit.test.support.TestAccessContexts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
import java.util.Arrays;

/**
 * A second, real Hohenheim in a child JVM on this JVM's classpath, for the journeys of two linked servers: its own
 * SQLite file and keyring, HTTP on a free port, every role off but the databases, and its outbound calls to the other
 * server's host name routed to that server's port through a TLS relay of its own.
 *
 * AIDEV-NOTE: the child stays up until {@link #close()}, says when it is ready and on which port, and reads its
 * commands from stdin: stdin ending (this JVM gone, or closing it) stops its runtime and ends it, so a child never
 * outlives a dead parent. Commands run its REAL entry points (the operations, the probe), never a stub. The gap this
 * fills belongs in zenit-test-support beside RuntimeStopProbe: a long-lived forked server with a command channel.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ForkedHohenheim implements AutoCloseable {

    /** Every line the child answers starts with this. */
    private static final String MARK = "FORKED_HOHENHEIM ";

    /** The host of Kuifje's own the fake runtime's apps run on ("fake-app"). */
    static final String FAKE_HOST = "kuifje-fake-host";

    /** The heap a whole Hohenheim runtime with every role off boots in. */
    private static final long HEAP = 512L * 1024 * 1024;

    /** How long a cold child may take to boot; far above what one takes, so a failure names the boot. */
    private static final Duration BOOT_LIMIT = Duration.ofMinutes(3);

    private static final Duration ANSWER_LIMIT = Duration.ofSeconds(60);

    /** The Proteus realm both servers of a journey sign people in with: its endpoint and realm client. */
    static final String PROTEUS_ENDPOINT = "https://proteus.cluster.test/";
    static final String PROTEUS_REALM_CLIENT = "hohenheim";

    /**
     * Sets this process's Proteus sign-in up as every server of a journey has it, so a person is named alike on both;
     * its provider is registered by the boot that follows, or by ProteusSignIn.registerIfConfigured.
     */
    static void proteusSettings() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.AuthProteus.ENABLED, true);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.AuthProteus.ENDPOINT, PROTEUS_ENDPOINT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.AuthProteus.REALM_CLIENT, PROTEUS_REALM_CLIENT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.AuthProteus.ACCESS_KEY, "realm-key");
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.AuthProteus.REQUIRED_PERMISSION, "hohenheim.cluster");
    }

    private final RunningProcess process;
    private final BlockingQueue<String> answers = new LinkedBlockingQueue<>();
    private final Deque<String> tail = new ArrayDeque<>();
    private final int port;
    private final String token;
    private final Duration bootTime;

    private ForkedHohenheim(@NonNull RunningProcess process, @NonNull Path log) throws Exception {
        this.process = process;
        long started = System.nanoTime();
        Thread.ofVirtual().name("forked-hohenheim-output").start(() -> this.read(log));
        String ready = this.next(BOOT_LIMIT);
        this.bootTime = Duration.ofNanos(System.nanoTime() - started);
        String[] parts = ready.split(" ");
        if (parts.length != 3 || !"ready".equals(parts[0])) {
            throw new IllegalStateException("the forked Hohenheim did not boot: " + ready + "\n" + this.tail());
        }
        this.port = Integer.parseInt(parts[1]);
        this.token = parts[2];
    }

    /**
     * Boots a child Hohenheim.
     *
     * @param directory    its working directory, holding its keyring: every child of one journey shares it
     * @param database     its SQLite file, migrated from the template when new
     * @param name         its own server name
     * @param masterHost   the host name its calls to the other server use
     * @param masterPort   the other server's plain HTTP port
     * @param freshIdentity whether it mints a controller identity of its own on this database
     */
    public static @NonNull ForkedHohenheim start(@NonNull Path directory, @NonNull Path database,
                                                 @NonNull String name, @NonNull String masterHost, int masterPort,
                                                 boolean freshIdentity)
            throws Exception {
        return start(directory, database, name, masterHost, masterPort, freshIdentity, false);
    }

    /**
     * {@link #start(Path, Path, String, String, int, boolean)}, the other server silent from the first call on when
     * {@code masterSilent}: its calls reach nothing until "mend", as after "cut".
     */
    public static @NonNull ForkedHohenheim start(@NonNull Path directory, @NonNull Path database,
                                                 @NonNull String name, @NonNull String masterHost, int masterPort,
                                                 boolean freshIdentity, boolean masterSilent)
            throws Exception {
        return start(directory, database, name, masterHost, masterPort, freshIdentity, masterSilent, "");
    }

    /**
     * {@link #start(Path, Path, String, String, int, boolean, boolean)} with more roles than the databases one on,
     * named by their settings' last word ({@code proxy}), comma-separated; its proxy listens on free ports.
     */
    public static @NonNull ForkedHohenheim start(@NonNull Path directory, @NonNull Path database,
                                                 @NonNull String name, @NonNull String masterHost, int masterPort,
                                                 boolean freshIdentity, boolean masterSilent, @NonNull String roles)
            throws Exception {
        RunningProcess process = Subprocess.ofJavaMain(Child.class, database.toString(), name, masterHost,
                String.valueOf(masterPort), String.valueOf(freshIdentity), String.valueOf(masterSilent), roles)
            .maxHeap(HEAP)
            .directory(directory)
            .environment("JANEWAY_DISABLED", "1")
            .mergeStderr()
            .streamStdout()
            .stdinPipe()
            .start();
        try {
            return new ForkedHohenheim(process, directory.resolve(name + ".log"));
        } catch (Exception | Error failed) {
            process.stopTree();
            throw failed;
        }
    }

    /** @return the port its HTTP server listens on */
    int port() {
        return this.port;
    }

    /** @return its controller identity */
    @NonNull String token() {
        return this.token;
    }

    /** @return how long it took from the fork to ready */
    @NonNull Duration bootTime() {
        return this.bootTime;
    }

    /** @return what the child answered one command with, after the command's word */
    public @NonNull String ask(@NonNull String command) throws Exception {
        OutputStream stdin = this.process.stdin();
        stdin.write((command + "\n").getBytes(StandardCharsets.UTF_8));
        stdin.flush();
        return this.next(ANSWER_LIMIT);
    }

    /** Ends the child: its stdin closes, so it stops its runtime and exits. */
    @Override
    public void close() throws Exception {
        try {
            this.process.stdin().close();
            this.process.await(Duration.ofSeconds(60));
        } catch (IOException | TimeoutException stuck) {
            this.process.stopTree();
        }
    }

    private @NonNull String next(@NonNull Duration within) throws Exception {
        String answer = this.answers.poll(within.toMillis(), TimeUnit.MILLISECONDS);
        if (answer == null) {
            throw new IllegalStateException("the forked Hohenheim answered nothing within " + within + "\n"
                + this.tail());
        }
        return answer;
    }

    private void read(@NonNull Path log) {
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(this.process.stdout(),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = lines.readLine()) != null) {
                Files.writeString(log, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                synchronized (this.tail) {
                    this.tail.addLast(line);
                    if (this.tail.size() > 200) {
                        this.tail.removeFirst();
                    }
                }
                if (line.startsWith(MARK)) {
                    this.answers.add(line.substring(MARK.length()));
                }
            }
        } catch (IOException ended) {
            // The child is gone.
        }
        this.answers.add("gone");
    }

    /** @return the child's last lines of output, for a failure to name what it said */
    public @NonNull String tail() {
        synchronized (this.tail) {
            return String.join("\n", this.tail);
        }
    }

    /** The child's entry point: boot, say ready, answer commands until stdin ends. */
    public static final class Child {

        /** Its calls to the other server; "cut" points them at a port nothing listens on, "mend" back. */
        private static TlsRelay relay;

        /** The other server's plain HTTP port. */
        private static int masterPort;

        /** The port its own panel listens on, which an "outside-site" site forwards to. */
        private static int panelPort;

        /** The fake runtime's host "moving-app" makes its apps on: Kuifje's own until "hosting" names another. */
        private static String movingHost = FAKE_HOST;

        /** The latch a held start waits on ("hold-start"), null while none is held. */
        private static final AtomicReference<CountDownLatch> HELD_START = new AtomicReference<>();

        /** Counted down once the held start reached its wait ("start-reached"), null while none is held. */
        private static final AtomicReference<CountDownLatch> START_REACHED = new AtomicReference<>();

        /** What a restart while an address landed here left of it ("restart-while-landing"), null before one. */
        private static final AtomicReference<String> LANDING_RESTARTED = new AtomicReference<>();

        /** The update script of an "update-app" app's template: a line the fake runtime records as run. */
        static final String UPDATE_SCRIPT = "echo updated";

        /** The SFTP security events since the last "sftp-events", each its type and the voucher's reason. */
        private static final List<String> SFTP_EVENTS = new CopyOnWriteArrayList<>();

        public static void main(String[] args) throws Exception {
            Path database = Path.of(args[0]);
            String name = args[1];
            String masterHost = args[2];
            masterPort = Integer.parseInt(args[3]);
            boolean freshIdentity = Boolean.parseBoolean(args[4]);
            boolean masterSilent = args.length > 5 && Boolean.parseBoolean(args[5]);

            HohenheimSettingsBoot.forceDefinitions();
            // No JUnit extension reaches this process: its addresses serve scratch folders as the tests' own do.
            HostPlaces.MACHINE.install(new ScratchPlaces());
            // Every role off but the databases and those the start names: the journey makes databases on this server
            // from its master, and a server serves the Databases list only with that role.
            List<String> roles = args.length > 6 && !args[6].isBlank() ? List.of(args[6].split(",")) : List.of();
            for (HohenheimRoles.Role role : HohenheimRoles.Role.values()) {
                Zenit.SETTINGS_VALUES.setValue(role.setting(), role == HohenheimRoles.Role.DATABASES
                    || roles.contains(role.name().toLowerCase(Locale.ROOT)));
            }
            if (roles.contains("proxy")) {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTP_PORT, 0);
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTPS_PORT, 0);
            }
            MigratedDatabase file = MigratedDatabase.existingSqliteFile(() -> database);
            file.beforeAll(null);
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, file.location().url());
            HohenheimDatabase.init();
            ServerSettings.VALUES.setValue(ServerSettings.Network.AUTO_START_HTTP, false);

            ServerMain.main(new String[0]);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.NAME, name);
            // Its Proteus sign-in, the realm the journey's servers share; offered here once its settings are.
            proteusSettings();
            if (IdentityProviderRegistry.get(ProteusSignIn.SLUG) == null) {
                ProteusSignIn.registerIfConfigured();
            }
            // Its calls to the other server: that host name, over TLS, to the other server's plain port; installed
            // once the runtime holds its outbound network, before anything is served or asked.
            relay = TlsRelay.open();
            OutboundTlsStub stub = OutboundFixture.routeTls(masterHost, relay.port());
            relay.start(stub.serverContext(), masterSilent ? closedPort() : masterPort);
            ZenitHttpServer http = ServerZenitRuntime.createServer(0);
            http.start();
            panelPort = http.getPort();
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.BOOT, () -> {
                if (freshIdentity) {
                    Db.run(HohenheimDatabase.datasource(), () -> Models.get(ControllerIdentityModel.class).find()
                        .all().forEach(row -> Models.get(ControllerIdentityModel.class)
                            .delete(row.get(ControllerIdentityModel.ID))));
                    ControllerIdentity.forgetForTest();
                }
                ControllerIdentity.resolve();
            });
            answer("ready " + http.getPort() + " " + ControllerIdentity.token());

            BufferedReader commands = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String command;
            while ((command = commands.readLine()) != null) {
                answer(answerHere(command));
            }
            // AIDEV-NOTE: the network fixtures this process opened (its master's route above and the routes its
            // commands added after it) end with the process, never closed here: closing the first while later ones
            // stand threw (OutboundFixture's close order), main ended before its exit, and a running proxy's
            // non-daemon threads kept the JVM up until close() gave up a minute later (AppMoveJourneyTest's 61 s
            // teardown, 2026-12-15). A failed stop is printed and exits 1, never left to keep the process alive.
            int status = 0;
            try {
                ServerZenitRuntime.stop();
                http.stop();
            } catch (RuntimeException | Error failed) {
                failed.printStackTrace(System.out);
                status = 1;
            }
            System.exit(status);
        }

        /**
         * Runs one command as the system and answers its outcome, a refusal in its English words: what a child
         * answers on its stdin, and what the master's own JVM answers the same commands with.
         */
        static @NonNull String answerHere(@NonNull String command) {
            try {
                return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.BOOT, () -> run(command));
            } catch (Violations refused) {
                return "refused " + words(refused);
            } catch (DomainRefusal refused) {
                return "refused "
                    + refused.shown().tryResolve(LocaleChain.ofTags("en"), MessageResolvers.getDefault());
            } catch (RuntimeException | AssertionError failed) {
                // A command's failure is its answer: a child that died of one would answer nothing more.
                return "error " + failed;
            }
        }

        private static KernelRecords kernel;

        /** Runs one command through the server's own entry points; answers its outcome. */
        private static @NonNull String run(@NonNull String command) {
            String[] words = command.split(" ");
            return switch (words[0]) {
                case "offer" -> {
                    // "offer" issues the code of the test account; "offer N" that of test account N, so two
                    // administrators can hold a code each at once.
                    AccessContext caller = words.length < 2 ? TestAccessContexts.allAllowed()
                        : AccessContext.of(TestAccessContexts.stubConduit(), TestAccessContexts.authenticated(
                            TestAccessContexts.accountId(Long.parseLong(words[1])), "p" + words[1]),
                            TestAccessContexts.allowAll());
                    SecretResult<?> issued = OperationPipeline.invoke(OperationRequest.of(LinkedServerParts.OFFER_JOIN,
                        CmsPlacementSurface.ADMIN_ACTION).caller(caller)).value();
                    yield "code " + issued.secret().reveal();
                }
                case "add" -> "added " + OperationPipeline.invoke(OperationRequest.of(LinkedServerParts.ADD,
                        CmsPlacementSurface.ADMIN_ACTION).caller(TestAccessContexts.allAllowed())
                    .form(Map.of("name", words[1], "address", words[2], "join_code", words[3],
                        "who_sees", "everyone"))).value();
                case "remove-master" -> {
                    Row master = LinkedServers.master();
                    if (master == null) {
                        yield "none";
                    }
                    yield "removed " + OperationPipeline.invoke(OperationRequest.of(LinkedServerParts.REMOVE,
                            CmsPlacementSurface.ADMIN_ACTION).caller(TestAccessContexts.allAllowed())
                        .subjectKeys(List.of(String.valueOf((Object) master.get(LinkedServerModel.ID))))).value();
                }
                case "probe" -> {
                    LinkedServers.sweep();
                    // The check asks the master for code numbers in the background: that ends before the answer.
                    ClusterCodes.awaitIdle(Duration.ofSeconds(50));
                    yield rows();
                }
                // "cut" makes the master stop answering, as this server sees it; "mend" makes it answer again.
                case "cut" -> {
                    relay.retarget(closedPort());
                    yield "ok";
                }
                case "mend" -> {
                    relay.retarget(masterPort);
                    yield "ok";
                }
                // "app NAME" stores an app as a deploy does before it starts: "app <id> <code>".
                case "app" -> {
                    Row app = Models.get(InstanceModel.class).createEmptyRow();
                    app.set(InstanceModel.NAME, words[1]);
                    app.set(InstanceModel.KIND, "hohenheim:docker_container");
                    app.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine")));
                    app.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
                    Models.get(InstanceModel.class).save(app);
                    String key = String.valueOf((Object) app.get(InstanceModel.ID));
                    yield "app " + key + " " + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, key);
                }
                // "release-app NAME" stores an app of a kind that keeps releases, not deployed yet: "app <id> <code>".
                case "release-app" -> {
                    Row app = Models.get(InstanceModel.class).createEmptyRow();
                    app.set(InstanceModel.NAME, words[1]);
                    app.set(InstanceModel.KIND, ApplicationKind.ID.toString());
                    app.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine", "tag", "latest")));
                    app.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
                    Models.get(InstanceModel.class).save(app);
                    String key = String.valueOf((Object) app.get(InstanceModel.ID));
                    yield "app " + key + " " + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, key);
                }
                // "stack NAME" stores a stack on the local daemon, never deployed: "stack <id>".
                case "stack" -> {
                    Row stack = Models.get(StackModel.class).createEmptyRow();
                    stack.set(StackModel.NAME, words[1]);
                    stack.set(StackModel.HOST_ID, HostModel.localHostId());
                    Models.get(StackModel.class).save(stack);
                    yield "stack " + stack.get(StackModel.ID);
                }
                // "keep-release ID": the app keeps an earlier release to roll back to, generated as the engine does.
                // "serve-release ID": a release of the app runs and serves it, generated the same way.
                case "keep-release", "serve-release" -> {
                    boolean serves = "serve-release".equals(words[0]);
                    int applicationId = Integer.parseInt(words[1]);
                    Map<String, Object> spec = new LinkedHashMap<>();
                    spec.put(ReleaseKind.IMAGE.getName(), "registry.test/kept:stable");
                    spec.put("commit_sha", "kept0000aaaa");
                    spec.put(InstanceKindFields.MEMORY_LIMIT_MB, 256);
                    try {
                        GeneratedRows.as(new GeneratedRows.Attribution(ApplicationReleases.SOURCE,
                            InstanceModel.MODEL_ID.toString(), applicationId), () -> {
                            Row release = Models.get(InstanceModel.class).createEmptyRow();
                            release.set(InstanceModel.NAME, (serves ? "serving-" : "kept-") + applicationId);
                            release.set(InstanceModel.KIND, ReleaseKind.ID.toString());
                            release.set(InstanceModel.SETTINGS, spec);
                            release.set(InstanceModel.RUNTIME_ROLE, serves ? InstanceModel.ROLE_SERVING
                                : InstanceModel.ROLE_RETIRED);
                            Models.get(InstanceModel.class).save(release);
                            if (serves) {
                                Models.get(InstanceModel.class).find()
                                    .where(InstanceModel.ID.eq(release.get(InstanceModel.ID)))
                                    .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
                            }
                        });
                    } catch (Exception failed) {
                        throw new IllegalStateException("the release was not stored", failed);
                    }
                    yield "ok";
                }
                // "apps N" stores N apps as "app" does, in ONE transaction: one commit, so one nudge and one sync.
                case "apps" -> {
                    int many = Integer.parseInt(words[1]);
                    InstanceModel instances = Models.get(InstanceModel.class);
                    instances.getResolvedDatasource().withTransaction(transaction -> {
                        for (int at = 0; at < many; at++) {
                            Row app = instances.createEmptyRow();
                            app.set(InstanceModel.NAME, "batch-app-" + Now.millis() + "-" + at);
                            app.set(InstanceModel.KIND, "hohenheim:docker_container");
                            app.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine")));
                            app.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
                            instances.save(app);
                        }
                    });
                    yield "ok";
                }
                // "stack-deploys ID": "stack-deploys <count> <reasons>" of the stack's deployment records here.
                case "stack-deploys" -> {
                    List<String> reasons = new ArrayList<>();
                    for (Row deployment : Models.get(StackDeploymentModel.class).find().noCache()
                            .where(StackDeploymentModel.STACK_ID.eq(Integer.parseInt(words[1])))
                            .orderBy(StackDeploymentModel.ID, SortOrder.ASC).all()) {
                        reasons.add(String.valueOf((Object) deployment.get(StackDeploymentModel.REASON)));
                    }
                    yield ("stack-deploys " + reasons.size() + " " + String.join(",", reasons)).trim();
                }
                // "offers-statements": what telling the master what each thing here offers costs, measured on this
                // thread alone as the master's read of that state: "statements <executed> <prepared> entries <told>
                // empty <told with nothing to offer>", then a tab and the statements' SQL.
                case "offers-statements" -> {
                    AccessContext caller = ClusterHandlers.masterCaller(Objects.requireNonNull(LinkedServers.master(),
                        "this server has a master"));
                    DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(InstanceModel.class)
                        .getResolvedDatasource());
                    List<SharedRow> told = new ArrayList<>();
                    DatasourceProbe.Statements cost;
                    try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                        cost = probe.statementsOf(() -> told.addAll(SharedRows.rows(caller, CarriedOperations.OFFERS,
                            null, SharedRows.MAX_PAGE).rows()));
                    }
                    long empty = told.stream().filter(row -> "{}".equals(row.document())).count();
                    yield "statements " + cost.executed().size() + " " + cost.prepared().size() + " entries "
                        + told.size() + " empty " + empty + "\t"
                        + String.join(" | ", cost.executed()).replaceAll("\\s+", " ");
                }
                // "fake-app NAME" deploys an app on the daemon-free fake runtime of a host of Kuifje's own, so it runs:
                // "app <id> <code>".
                case "fake-app" -> fakeApp(words[1], null);
                // "update-app NAME" deploys such an app from a template of its own that declares an update script:
                // "app <id> <code>".
                case "update-app" -> fakeApp(words[1], fakeTemplate(words[1] + "-template", false, UPDATE_SCRIPT));
                // "updates ID": "updates <count> <scripts>" of the app updates run inside the app's workload here.
                case "updates" -> {
                    List<String> runs = FakeNativeDaemons.updateRunsOf(Integer.parseInt(words[1]));
                    yield ("updates " + runs.size() + " " + String.join(";", runs)).trim();
                }
                // "fake-host NAME" admits another host of the fake runtime here: "host <id>".
                case "fake-host" -> "host " + HostFixtures.admittedIncusHost(words[1]);
                // "template NAME" makes an approved template of the fake runtime's kind, beside the fake host it runs
                // on: "template <id> <code> <host id>". "template NAME game" makes it a service publishing one game
                // port, which Put something online asks a host port for.
                case "template" -> {
                    int id = fakeTemplate(words[1], words.length > 2 && words[2].equals("game"), null);
                    yield "template " + id + " " + RecordCodes.codeUnjudged(InstanceTemplateModel.MODEL_ID,
                        String.valueOf(id)) + " " + fakeHost();
                }
                // "access-list NAME" stores an access list as its admin form does: "access-list <id>".
                case "access-list" -> {
                    Row list = Models.get(AccessListModel.class).createEmptyRow();
                    list.set(AccessListModel.NAME, words[1]);
                    Models.get(AccessListModel.class).save(list);
                    yield "access-list " + list.get(AccessListModel.ID);
                }
                // "named NAME": "named <id> <host id> <code>" of the app of that name here, "none" without one.
                case "named" -> {
                    Row app = Models.get(InstanceModel.class).find().noCache()
                        .where(InstanceModel.NAME.eq(words[1])).first();
                    yield app == null ? "none" : "named " + app.get(InstanceModel.ID) + " "
                        + app.get(InstanceModel.HOST_ID) + " "
                        + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf((Object) app.get(
                            InstanceModel.ID)));
                }
                // "engine NAME" stores a running PostgreSQL database server on the fake host: "engine <id>".
                case "engine" -> {
                    Row engine = Models.get(DatabaseEngineModel.class).createEmptyRow();
                    engine.set(DatabaseEngineModel.NAME, words[1]);
                    engine.set(DatabaseEngineModel.ENGINE, "postgres");
                    engine.set(DatabaseEngineModel.HOST_ID, fakeHost());
                    engine.set(DatabaseEngineModel.ROOT_USER, "root");
                    engine.set(DatabaseEngineModel.ROOT_PASSWORD, "kuifje-root-secret");
                    engine.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_ACTIVE);
                    Models.get(DatabaseEngineModel.class).save(engine);
                    yield "engine " + engine.get(DatabaseEngineModel.ID);
                }
                // "database NAME": "database <id> <engine> <placement>" of the database of that name here, "none"
                // without one.
                case "database" -> {
                    Row database = Models.get(DatabaseModel.class).find().noCache()
                        .where(DatabaseModel.NAME.eq(words[1])).first();
                    yield database == null ? "none" : "database " + database.get(DatabaseModel.ID) + " "
                        + database.get(DatabaseModel.ENGINE) + " " + database.get(DatabaseModel.PLACEMENT);
                }
                // "database-history NAME": once no provisioning job runs here, "history" and each stored change of the
                // database of that name, oldest first, as "<op> <actor kind>", joined by semicolons.
                case "database-history" -> {
                    if (!DatabaseService.awaitProvisioningIdle(Duration.ofSeconds(50))) {
                        yield "provisioning still runs";
                    }
                    Row database = Models.get(DatabaseModel.class).find().noCache()
                        .where(DatabaseModel.NAME.eq(words[1])).first();
                    if (database == null) {
                        yield "none";
                    }
                    List<String> changes = new ArrayList<>();
                    for (RecordedChanges.Recorded change : RecordedChanges.of(Models.get(DatabaseModel.class),
                            database.get(DatabaseModel.ID))) {
                        changes.add(change.op() + " " + change.action().get(ActionModel.ACTOR_KIND));
                    }
                    yield "history " + String.join(";", changes);
                }
                // "started ID": "started <status> <when what runs last started>" of the app's record here.
                case "started" -> {
                    Row app = Models.get(InstanceModel.class).find().noCache()
                        .where(InstanceModel.ID.eq(Integer.parseInt(words[1]))).first();
                    yield app == null ? "none" : "started " + app.get(InstanceModel.STATUS) + " "
                        + app.get(InstanceModel.STARTED_AT);
                }
                // "push-stats ID MEMORY": a second later, one stats reading of MEMORY bytes into the stream Kuifje's
                // hub opened for the app, once it holds one; "pushed false" when no viewer opened it within the wait.
                case "push-stats" -> {
                    int id = Integer.parseInt(words[1]);
                    boolean open = waited(() -> InstanceStats.viewers(id) > 0 && FakeNativeDaemons.statsOpen(id));
                    Now.setOffset(Now.offset().plus(Duration.ofSeconds(1)));
                    yield "pushed " + (open && FakeNativeDaemons.pushStats(id, "{\"cpu_stats\":{\"cpu_usage\":"
                        + "{\"total_usage\":1000},\"system_cpu_usage\":10000,\"online_cpus\":4},\"memory_stats\":"
                        + "{\"usage\":" + words[2] + ",\"limit\":1073741824},\"networks\":{}}"));
                }
                // "stats-viewers ID COUNT": "viewers N" once Kuifje's hub holds COUNT viewers of the app, or after
                // the wait.
                case "stats-viewers" -> {
                    int id = Integer.parseInt(words[1]);
                    int count = Integer.parseInt(words[2]);
                    waited(() -> InstanceStats.viewers(id) == count);
                    yield "viewers " + InstanceStats.viewers(id);
                }
                // "push-console ID WORDS": "pushed true" once the hub attached to the app's console (a viewer opened
                // its channel) and WORDS were printed on it, or "pushed false" after the wait.
                case "push-console" -> {
                    int id = Integer.parseInt(words[1]);
                    String text = String.join(" ", List.of(words).subList(2, words.length)) + "\n";
                    yield "pushed " + waited(() -> FakeNativeDaemons.pushConsole(id, text));
                }
                // "snapshots ID": "snapshots <count> <notes>" of the app's snapshot records here, oldest first.
                case "snapshots" -> {
                    List<String> notes = new ArrayList<>();
                    for (Row snapshot : Models.get(InstanceSnapshotModel.class).find().noCache()
                            .where(InstanceSnapshotModel.INSTANCE_ID.eq(Integer.parseInt(words[1])))
                            .orderBy(InstanceSnapshotModel.ID, SortOrder.ASC).all()) {
                        notes.add(String.valueOf((Object) snapshot.get(InstanceSnapshotModel.NOTE)));
                    }
                    yield ("snapshots " + notes.size() + " " + String.join(";", notes)).trim();
                }
                // "gone ID": "gone <true|false>", whether the app's record here is deleted.
                case "gone" -> "gone " + (Models.get(InstanceModel.class).find().noCache()
                    .where(InstanceModel.ID.eq(Integer.parseInt(words[1]))).first() == null);
                // "hold-start": the next start on the fake runtime waits there until "release-start".
                case "hold-start" -> {
                    CountDownLatch latch = new CountDownLatch(1);
                    CountDownLatch reached = new CountDownLatch(1);
                    HELD_START.set(latch);
                    START_REACHED.set(reached);
                    FakeNativeDaemons.DURING_START.set(() -> {
                        reached.countDown();
                        ThreadWaits.hold(latch);
                    });
                    yield "ok";
                }
                // "start-reached": "reached" once the held start waits, the deploy holding the app meanwhile.
                case "start-reached" -> {
                    ThreadWaits.await(Objects.requireNonNull(START_REACHED.get(), "a start is held"),
                        Duration.ofSeconds(30), "the held start");
                    yield "reached";
                }
                case "release-start" -> {
                    CountDownLatch latch = HELD_START.getAndSet(null);
                    if (latch != null) {
                        latch.countDown();
                    }
                    yield "ok";
                }
                // "run-stop INVOCATION": whether a stop was asked of the run carried here under that invocation,
                // waiting for it as its row is written.
                case "run-stop" -> {
                    UUID invocation = UUID.fromString(words[1]);
                    try {
                        yield "run-stop " + CommittedWrites.await(OperationRunModel.MODEL_ID, Duration.ofSeconds(30),
                            () -> {
                                Row run = Models.get(OperationRunModel.class).find().noCache()
                                    .where(OperationRunModel.INVOCATION_ID.eq(invocation)).first();
                                return run != null && run.get(OperationRunModel.STOP_REQUESTED_AT) != null;
                            });
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        yield "error interrupted";
                    }
                }
                // "code MODEL KEY": the record's current code here.
                case "code" -> "code " + RecordCodes.codeUnjudged(model(words[1]), words[2]);
                // "key-of MODEL CODE": the key of the record a code, a retired spelling too, names here.
                case "key-of" -> "key " + RecordCodes.keyOfCode(model(words[1]), words[2]);
                // Every current allocated code here, sorted, joined by semicolons, once what a join left to renumber
                // after it answered (run history and the like) has its new numbers.
                case "codes" -> {
                    if (!ClusterCodes.awaitIdle(Duration.ofSeconds(50))) {
                        yield "codes still being renumbered";
                    }
                    List<String> codes = new ArrayList<>();
                    for (Row code : new RecordCodeModel(Models.get(LinkedServerModel.class).getResolvedDatasource())
                            .find().noCache().where(RecordCodeModel.NUMBER.isNotNull())
                            .where(RecordCodeModel.RETIRED_AT.isNull()).all()) {
                        codes.add(code.get(RecordCodeModel.CODE));
                    }
                    Collections.sort(codes);
                    yield "codes " + String.join(";", codes);
                }
                // How many things the join card says get a new code when this server joins.
                case "renumbers" -> "renumbers " + ClusterCodes.renumberedAtJoin();
                // "left PREFIX": the numbers this server's granted blocks of the prefix still hold.
                case "left" -> {
                    long left = 0;
                    for (CodeWant want : CodeBlocks.wants(Models.get(LinkedServerModel.class)
                            .getResolvedDatasource())) {
                        if (want.prefix().equals(words[1])) {
                            left = want.left();
                        }
                    }
                    yield "left " + left;
                }
                // "local-host": the host this server itself runs on, by its id and code.
                case "local-host" -> {
                    int local = HostModel.localHostId();
                    yield "host " + local + " " + RecordCodes.codeUnjudged(HostModel.MODEL_ID, String.valueOf(local));
                }
                // "sftp HOST": this server's SFTP listener, on a free port, reached at HOST from outside; its security
                // events are kept for "sftp-events" from now on.
                case "sftp" -> {
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.ENABLED, true);
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PORT, 0);
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sftp.PUBLIC_HOST, words[1]);
                    SecurityEvents.addSink(event -> {
                        Map<String, String> detail = event.detail() == null ? Map.of() : event.detail();
                        if ("sftp".equals(detail.get("lane"))) {
                            SFTP_EVENTS.add(event.type() + " " + detail.getOrDefault("voucher", "-"));
                        }
                    });
                    HohenheimSftp.startIfEnabled();
                    yield HohenheimSftp.server() == null ? "sftp failed " + HohenheimSftp.failure()
                        : "sftp " + HohenheimSftp.server().port();
                }
                // "sftp-events": the SFTP security events since the last ask, "events <type reason>,...".
                case "sftp-events" -> {
                    List<String> seen = new ArrayList<>(SFTP_EVENTS);
                    SFTP_EVENTS.removeAll(seen);
                    yield "events " + String.join(",", seen);
                }
                // "sftp-asked": how often this server asked its master about an SFTP login.
                case "sftp-asked" -> "asked " + ClusterSftp.asked();
                // "sftp-ask ADDRESS PASSWORD": this server's voucher asked of its master directly, past its own SFTP
                // budgets: "vouch <Yes|No|Doubt>".
                case "sftp-ask" -> "vouch " + ClusterSftp.VOUCHER.vouch(words[1],
                    new SftpVoucher.Password(words[2])).getClass().getSimpleName();
                // "sftp-settle": waits for the asks of the master a session started in the background: "settled
                // <true|false>".
                case "sftp-settle" -> "settled " + SftpServer.awaitVoucherAsks(Duration.ofSeconds(20));
                // "sftp-open CODE": who the open SFTP sessions on that site's or app's files are, as its Files tab
                // lists them to an operator (one making no account here): "open <name>;...".
                case "sftp-open" -> {
                    List<String> named = new ArrayList<>();
                    for (SftpSessionInfo session : HohenheimSftp.openOn(TestAccessContexts.allAllowed(),
                            Objects.requireNonNull(InstanceSftpRealm.rootOf(words[1])))) {
                        named.add(session.attribution());
                    }
                    yield "open " + String.join(";", named);
                }
                // "path-of SITE": the code of that site's protected path here: "path <code>", "path null" for none.
                case "path-of" -> {
                    Object site = RecordCodes.keyOfCode(SiteModel.MODEL_ID, words[1]);
                    Row path = site == null ? null : Models.get(ProtectedPathModel.class).find().noCache()
                        .where(ProtectedPathModel.SITE_ID.eq(Integer.valueOf(String.valueOf(site)))).first();
                    yield "path " + (path == null ? null : RecordCodes.codeUnjudged(ProtectedPathModel.MODEL_ID,
                        String.valueOf((Object) path.get(ProtectedPathModel.ID))));
                }
                // "site-named NAME": "site <code>" of this server's site of that name, "site null" for none.
                case "site-named" -> {
                    Row site = Models.get(SiteModel.class).find().noCache().where(SiteModel.NAME.eq(words[1])).first();
                    yield "site " + (site == null ? null : RecordCodes.codeUnjudged(SiteModel.MODEL_ID,
                        String.valueOf((Object) site.get(SiteModel.ID))));
                }
                case "rows" -> rows();
                // "traffic N COUNTRY ADDRESS PATH": N requests of a country in one second, and one attack of the address.
                case "traffic" -> {
                    for (int i = 0; i <= Integer.parseInt(words[1]); i++) {
                        boolean attack = i == Integer.parseInt(words[1]);
                        HohenheimTraffic.live().offer(new TrafficHit(Now.instant(), "1", "", attack ? words[4] : "/",
                            "GET", 200, 0, 0, 0, words[3], null, null,
                            new HitFacts(words[2], attack ? "attack" : null)));
                    }
                    yield "ok";
                }
                case "traffic-heard" -> "heard " + HohenheimTraffic.live().heardInside();
                case "offset" -> {
                    Now.setOffset(Duration.ofMinutes(Long.parseLong(words[1])));
                    yield "ok";
                }
                // "uncode MODEL PREFIX": the model's rows lose their codes and this server its blocks of the prefix,
                // as rows written before the model declared its code kind, on a server that joined before it did:
                // "uncoded <rows> <blocks>".
                case "uncode" -> {
                    Datasource datasource = Models.get(LinkedServerModel.class).getResolvedDatasource();
                    RecordCodeModel codes = new RecordCodeModel(datasource);
                    long rows = codes.find().noCache().where(RecordCodeModel.MODEL.eq(words[1])).count();
                    codes.find().where(RecordCodeModel.MODEL.eq(words[1])).delete();
                    CodeBlockModel blocks = new CodeBlockModel(datasource);
                    long held = blocks.find().noCache().where(CodeBlockModel.PREFIX.eq(words[2])).count();
                    blocks.find().where(CodeBlockModel.PREFIX.eq(words[2])).delete();
                    yield "uncoded " + rows + " " + held;
                }
                // "uncoded MODEL": "uncoded <rows of the model here with no code> of <rows>", the rows and their codes
                // read at one moment: a task run that found nothing to do goes with its code between two reads.
                case "uncoded" -> {
                    int[] uncoded = uncodedOf(Objects.requireNonNull(Models.get(model(words[1])),
                        "a model of this server"));
                    yield "uncoded " + uncoded[0] + " of " + uncoded[1];
                }
                // "waiting": "waiting <model>=<rows without a code>;..." of every allocated kind this server numbers,
                // "waiting -" when every row has its code; no codes call is on its way by then.
                case "waiting" -> {
                    if (!ClusterCodes.awaitIdle(Duration.ofSeconds(50))) {
                        yield "waiting on the master still";
                    }
                    Datasource numbered = Models.get(LinkedServerModel.class).getResolvedDatasource();
                    List<String> waiting = new ArrayList<>();
                    for (RecordCodeBehaviour.Allocated kind : RecordCodeKinds.allocated()) {
                        Model model = Models.get(kind.modelId());
                        if (model == null || kind.isGivenWhenShown() || !model.resolvesDatasource()
                                || model.getResolvedDatasource() != numbered) {
                            continue;
                        }
                        int uncoded = uncodedOf(model)[0];
                        if (uncoded > 0) {
                            waiting.add(kind.modelId() + "=" + uncoded);
                        }
                    }
                    yield "waiting " + (waiting.isEmpty() ? "-" : String.join(";", waiting));
                }
                // "no-numbers", after "cut": the blocks of numbers held here are used up: "no-numbers <blocks>".
                case "no-numbers" -> {
                    if (!ClusterCodes.awaitIdle(Duration.ofSeconds(50))) {
                        yield "a codes call is on its way still";
                    }
                    CodeBlockModel blocks = new CodeBlockModel(Models.get(LinkedServerModel.class)
                        .getResolvedDatasource());
                    yield "no-numbers " + blocks.find().where(CodeBlockModel.NEXT.isNotNull())
                        .assign(CodeBlockModel.NEXT, null).updateAll();
                }
                // "newest MODEL": "newest <key> <its code, or none>" of the row of the highest key here.
                case "newest" -> {
                    Model model = Objects.requireNonNull(Models.get(model(words[1])), "a model of this server");
                    Row newest = model.find().noCache().orderBy(model.getPrimaryKeyField(), SortOrder.DESC).first();
                    String key = newest == null ? null
                        : String.valueOf((Object) newest.get(model.getPrimaryKeyField().getName()));
                    yield key == null ? "newest none" : "newest " + key + " " + Objects.requireNonNullElse(
                        RecordCodes.codeUnjudged(model.getModelId(), key), "none");
                }
                // "mail-ready ADDRESS": an administrator reads this server's inbox, its alerts are mailed to ADDRESS,
                // and mail goes out inline: "ok".
                case "mail-ready" -> {
                    UUID admin = ApiSupport.user("mail-admin@hohenheim.local", "Mail Admin");
                    GrantService.createDirectGrant(GrantSubjectType.USER, admin, HohenheimSources.ADMIN_ACCESS.value(),
                        true);
                    FakeTransport.install();
                    Notifications.install(new NotificationDispatcher(Map.of(DeliveryChannel.MAIL,
                        List.of(TransportTypes.create("fake://ok", DsnOrigin.OPERATOR))), 1, true));
                    Row channel = Models.get(NotificationChannelModel.class).createEmptyRow();
                    channel.set(NotificationChannelModel.NAME, "mail-ready");
                    channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_MAIL);
                    channel.set(NotificationChannelModel.ADDRESS, words[1]);
                    channel.set(NotificationChannelModel.LOCALE, "en");
                    Models.get(NotificationChannelModel.class).save(channel);
                    yield "ok";
                }
                // "alert SUBJECT": an alert that a server cannot be reached, about SUBJECT: "alert <the inbox items it
                // wrote> mailed <the subjects it mailed>".
                case "alert" -> {
                    FakeTransport.reset();
                    Alerts.send(NotificationEvents.HOST_UNREACHABLE, words[1], Microcopy.literal(words[1]), null);
                    long items = Models.get(NotificationInboxModel.class).find().noCache()
                        .where(NotificationInboxModel.REPEAT_KEY.eq(NotificationEvents.HOST_UNREACHABLE.token() + ":"
                            + words[1])).count();
                    List<String> mailed = new ArrayList<>();
                    for (OutgoingMessage sent : FakeTransport.sent()) {
                        mailed.add(AlertMails.subject(sent.messageAs(MailEnvelope.class)));
                    }
                    yield "alert " + items + " mailed " + String.join(",", mailed);
                }
                // "store-in ID FOLDER": app ID's backups go to a storage in that folder here: "ok".
                case "store-in" -> {
                    Row storage = Models.get(BackupTargetModel.class).createEmptyRow();
                    storage.set(BackupTargetModel.NAME, "storage-of-" + words[1]);
                    storage.set(BackupTargetModel.KIND, LocalFolderStorageKind.ID.toString());
                    storage.set(BackupTargetModel.SETTINGS, Map.of(LocalFolderStorageKind.FOLDER.getName(), words[2]));
                    Models.get(BackupTargetModel.class).save(storage);
                    Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(Integer.parseInt(words[1])))
                        .assign(InstanceModel.BACKUP_TARGET_ID, storage.get(BackupTargetModel.ID)).updateAll();
                    yield "ok";
                }
                // "image-app NAME DATA": an app of releases on this server's own fake Docker daemon, never deployed,
                // the data folder DATA: "app <id> <code>".
                case "image-app" -> {
                    imageApps();
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, words[2]);
                    int id = FakeApps.application(words[1], "v1");
                    yield "app " + id + " " + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(id));
                }
                // "press OPERATION ID": the operator presses that background operation of app ID, and its run ends:
                // "pressed <its status, steps and outcome>" (MovingApps.runOf).
                case "press" -> {
                    UUID invocation = Uuids.v7();
                    OperationPipeline.invoke(OperationRequest.of(Operations.require(model(words[1])),
                            CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                        .subjectKeys(List.of(words[2])).invocation(invocation));
                    yield "pressed " + MovingApps.runOf(invocation.toString());
                }
                // "tasks": "tasks <whether its task runtime runs>".
                case "tasks" -> "tasks " + TaskRuntime.isRunning();
                // "put-back": whether it still looks for the backups made since the archive it was put back from.
                case "put-back" -> "put-back " + (PutBack.standing() == null ? "no" : "looks");
                case "stored-backups" -> StoredBackups.all();
                // "recovery-storage BUCKET SECRET": this server's recovery archive went to that bucket: "ok".
                case "recovery-storage" -> StoredBackups.recoveryStorage(words[1], words[2]);
                case "unopened-files" -> StoredBackups.unopened();
                case "night-after" -> StoredBackups.nightAfter(words[1]);
                case "restore-found" -> StoredBackups.restoreFound(words[1], words[2]);
                // "fire TYPE": the type's schedule fires now through its own claim, as its boot slot fires it, measured
                // on this thread: "run <the schedule's newest run's key> <its code, or none while it waits for one>
                // new <whether this fire wrote that run> boot <the schedule's last boot fire before, or never> tx
                // <every transaction settlement and autocommit change, comma-joined, or none> inserts <inserts into
                // the run table>".
                case "fire" -> {
                    TaskService service = Objects.requireNonNull(TaskRuntime.service(), "the task runtime runs");
                    TaskSchedule schedule = service.schedulesForType(words[1]).getFirst();
                    Long scheduleId = schedule.scheduleRow().get(SystemTaskModel.ID);
                    Row scheduled = service.taskModel().find().noCache().where(SystemTaskModel.ID.eq(scheduleId))
                        .first();
                    Object lastBoot = scheduled == null ? null : scheduled.get(SystemTaskModel.LAST_BOOT_FIRED_AT);
                    String before = newestRun(service, scheduleId);
                    DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) service.historyModel()
                        .getResolvedDatasource());
                    DatasourceProbe.Statements cost;
                    List<String> settled;
                    try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                        cost = probe.statementsOf(schedule::fireBootNow);
                        settled = probe.lifecycle();
                    }
                    String key = newestRun(service, scheduleId);
                    String code = key == null ? null
                        : RecordCodes.codeUnjudged(service.historyModel().getModelId(), key);
                    long inserts = cost.executed().stream().filter(sql -> sql.trim().toLowerCase().startsWith("insert")
                        && sql.contains(service.historyModel().getTableName())).count();
                    yield "run " + key + " " + (code == null ? "none" : code) + " new " + !Objects.equals(key, before)
                        + " boot " + (lastBoot == null ? "never" : lastBoot) + " tx "
                        + (settled.isEmpty() ? "none" : String.join(",", settled)) + " inserts " + inserts;
                }
                // "record-codes MODEL KEY": every code row this server stores for the record, current and retired, on
                // the datasource the model resolves to: "record-codes <n> [<code>/<number>/<retired at, or
                // current>]...".
                case "record-codes" -> {
                    Model model = Objects.requireNonNull(Models.get(model(words[1])), "a model of this server");
                    List<String> held = new ArrayList<>();
                    for (Row code : new RecordCodeModel(model.getResolvedDatasource()).find().noCache()
                            .where(RecordCodeModel.MODEL.eq(words[1])).where(RecordCodeModel.RECORD_KEY.eq(words[2]))
                            .all()) {
                        Object retired = code.get(RecordCodeModel.RETIRED_AT);
                        held.add(code.get(RecordCodeModel.CODE) + "/" + code.get(RecordCodeModel.NUMBER) + "/"
                            + (retired == null ? "current" : retired));
                    }
                    yield ("record-codes " + held.size() + " " + String.join(" ", held)).trim();
                }
                // "runs-datasource": "runs-datasource <whether the task runtime's run model resolves to the datasource
                // this server's codes are numbered on> <that datasource>".
                case "runs-datasource" -> {
                    Datasource runs = Objects.requireNonNull(TaskRuntime.service(), "the task runtime runs")
                        .historyModel().getResolvedDatasource();
                    yield "runs-datasource "
                        + (runs == Models.get(LinkedServerModel.class).getResolvedDatasource()) + " " + runs;
                }
                // "site NAME" makes a site through the site create operation, as an administrator's form does.
                case "site" -> "site " + OperationPipeline.invoke(OperationRequest.of(SiteWrites.CREATE,
                        CmsPlacementSurface.ADMIN_ACTION).caller(TestAccessContexts.allAllowed())
                    .form(Map.of("name", words[1], "upstream_kind", "hohenheim:static",
                        "settings", Map.of("root_path", "/tmp/" + words[1]), "enabled", false))).value();
                // "sites N" stores N sites in ONE transaction: one commit, so one nudge and one sync.
                case "sites" -> {
                    int many = Integer.parseInt(words[1]);
                    SiteModel sites = Models.get(SiteModel.class);
                    sites.getResolvedDatasource().withTransaction(transaction -> {
                        for (int at = 0; at < many; at++) {
                            String name = "batch-" + Now.millis() + "-" + at;
                            Row site = sites.createEmptyRow();
                            site.set(SiteModel.NAME, name);
                            site.set(SiteModel.SLUG, name);
                            site.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
                            site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
                            site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp/" + name));
                            site.set(SiteModel.ENABLED, false);
                            sites.save(site);
                        }
                    });
                    yield "ok";
                }
                // "site-enabled ID": "enabled <true|false>" of the site's record here.
                case "site-enabled" -> {
                    Row site = Models.get(SiteModel.class).find().noCache()
                        .where(SiteModel.ID.eq(Integer.parseInt(words[1]))).first();
                    yield site == null ? "none" : "enabled " + site.get(SiteModel.ENABLED);
                }
                // "address SITE HOSTNAME" gives a site an exact address, as its Addresses tab's form stores one.
                case "address" -> {
                    Row domain = Models.get(SiteDomainModel.class).createEmptyRow();
                    domain.set(SiteDomainModel.SITE_ID, Integer.parseInt(words[1]));
                    domain.set(SiteDomainModel.HOSTNAME, words[2]);
                    domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
                    domain.set(SiteDomainModel.FORCE_SSL, false);
                    Models.get(SiteDomainModel.class).save(domain);
                    yield "address " + domain.get(SiteDomainModel.ID);
                }
                // "estate N" stores N sites, each with one address and one certificate covering it, in ONE commit.
                case "estate" -> {
                    int many = Integer.parseInt(words[1]);
                    SiteModel sites = Models.get(SiteModel.class);
                    sites.getResolvedDatasource().withTransaction(transaction -> {
                        for (int at = 0; at < many; at++) {
                            String name = "estate-" + Now.millis() + "-" + at;
                            Row site = sites.createEmptyRow();
                            site.set(SiteModel.NAME, name);
                            site.set(SiteModel.SLUG, name);
                            site.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
                            site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
                            site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp/" + name));
                            site.set(SiteModel.ENABLED, false);
                            sites.save(site);
                            Row domain = Models.get(SiteDomainModel.class).createEmptyRow();
                            domain.set(SiteDomainModel.SITE_ID, site.get(SiteModel.ID));
                            domain.set(SiteDomainModel.HOSTNAME, name + ".kuifje.test");
                            domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
                            domain.set(SiteDomainModel.FORCE_SSL, false);
                            Models.get(SiteDomainModel.class).save(domain);
                            certificate(name + "-cert", name + ".kuifje.test", CertificateModel.STATUS_ACTIVE, 0);
                        }
                    });
                    yield "ok";
                }
                // "certificate NAME DOMAINS" stores a Let's Encrypt certificate whose renewal failed once.
                case "certificate" -> "certificate " + certificate(words[1], words[2], CertificateModel.STATUS_ERROR,
                    1).get(CertificateModel.ID);
                // "renewed ID" stores a certificate's renewal as having worked.
                case "renewed" -> {
                    Row cert = Models.get(CertificateModel.class).findById(Integer.parseInt(words[1]));
                    cert.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
                    cert.set(CertificateModel.ERROR_COUNT, 0);
                    cert.set(CertificateModel.RENEWAL_ERROR, null);
                    Models.get(CertificateModel.class).save(cert);
                    yield "ok";
                }
                case "describe" -> {
                    Row site = Models.get(SiteModel.class).findById(Integer.parseInt(words[1]));
                    site.set(SiteModel.DESCRIPTION, words[2]);
                    Models.get(SiteModel.class).save(site);
                    yield "ok";
                }
                case "unsite" -> "unsite " + OperationPipeline.invoke(OperationRequest.of(SiteWrites.DELETE,
                        CmsPlacementSurface.ADMIN_ACTION).caller(TestAccessContexts.allAllowed())
                    .subjects(List.of(Models.get(SiteModel.class).findById(Integer.parseInt(words[1]))))).value();
                // "secret VALUE" stores an environment's variable holding VALUE as its secret.
                case "secret" -> {
                    Row project = Models.get(ProjectModel.class).createEmptyRow();
                    project.set(ProjectModel.NAME, "kept-project-" + Now.millis());
                    Models.get(ProjectModel.class).save(project);
                    Row environment = Models.get(EnvironmentModel.class).createEmptyRow();
                    environment.set(EnvironmentModel.PROJECT_ID, project.get(ProjectModel.ID));
                    environment.set(EnvironmentModel.NAME, "kept-environment");
                    Models.get(EnvironmentModel.class).save(environment);
                    Row variable = Models.get(InstanceVariableModel.class).createEmptyRow();
                    variable.set(InstanceVariableModel.ENVIRONMENT_ID, environment.get(EnvironmentModel.ID));
                    variable.set(InstanceVariableModel.KEY, "KEPT_SECRET");
                    variable.set(InstanceVariableModel.KIND, InstanceVariableModel.KIND_SECRET);
                    variable.set(InstanceVariableModel.SECRET_VALUE, words[1]);
                    Models.get(InstanceVariableModel.class).save(variable);
                    yield "variable " + variable.get(InstanceVariableModel.ID);
                }
                // "app-link FROM TO PORTS" stores that app FROM may reach app TO on PORTS, as app_link declares it:
                // "link <id>".
                case "app-link" -> {
                    Row link = Models.get(InstanceLinkModel.class).createEmptyRow();
                    link.set(InstanceLinkModel.INSTANCE_ID, Integer.parseInt(words[1]));
                    link.set(InstanceLinkModel.TARGET_INSTANCE_ID, Integer.parseInt(words[2]));
                    link.set(InstanceLinkModel.PORTS, words[3]);
                    Models.get(InstanceLinkModel.class).save(link);
                    yield "link " + link.get(InstanceLinkModel.ID);
                }
                // "link-apps A B PORTS": the operator has app A reach app B on PORTS, as app_link does:
                // "linked <the name it is told>".
                case "link-apps" -> "linked " + AppLinks.link(Models.get(InstanceModel.class).findById(
                    Integer.parseInt(words[1])), Integer.parseInt(words[2]), words[3], TenantConduits.operator()).name();
                // "names-of A B": "names <the names B's container answers to on the link network of A reaching it>".
                case "names-of" -> "names " + String.join(",", imageApps().daemon().aliasesOf(
                    AppLinks.linkHandle(Integer.parseInt(words[1]), Integer.parseInt(words[2])),
                    FakeDockerDaemon.handleOf(Objects.requireNonNull(ApplicationReleases.consumerInstanceOf(
                        Integer.parseInt(words[2]))))));
                // "image-tag ID TAG": app ID of releases runs the image at TAG from its next deploy on.
                case "image-tag" -> {
                    FakeApps.setSettings(Integer.parseInt(words[1]), words[2]);
                    yield "ok";
                }
                // "only-looks WHETHER": this server's own choice of what its master may do here.
                case "only-looks" -> {
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Cluster.MASTER_ONLY_LOOKS,
                        Boolean.valueOf(words[1]));
                    yield "ok";
                }
                // "round MINUTE": the clock stands MINUTE minutes on and the minute's task leads a round of checks where
                // this server leads one: "round <how many targets it judged>".
                case "round" -> {
                    Now.setOffset(Duration.ofMinutes(Long.parseLong(words[1])));
                    yield "round " + CheckRounds.lead();
                }
                // "outages KEY": "outages <how many of the outside target KEY were told and ended> <open while one that
                // was told goes on, else failing, answers, or - for a target never seen answering>".
                case "outages" -> {
                    String address = words[1].substring(words[1].indexOf(':') + 1);
                    Row open = Models.get(SiteOutageModel.class).find().noCache()
                        .where(SiteOutageModel.OPEN_KEY.eq(words[1])).first();
                    yield "outages " + Models.get(SiteOutageModel.class).find().noCache()
                        .where(SiteOutageModel.ADDRESS.eq(address)).where(SiteOutageModel.ENDED_AT.isNotNull()).count()
                        + " " + (open == null ? "-" : open.get(SiteOutageModel.DOWN_ALERTED_AT) != null ? "open"
                            : open.get(SiteOutageModel.DOWN_SINCE) != null ? "failing" : "answers");
                }
                // Every shared kind this server holds rows of, as "model=count" sorted, joined by semicolons: the rows
                // it serves, so an address of a trashed site is none.
                case "counts" -> {
                    List<String> counts = new ArrayList<>();
                    for (Model model : SharedModels.served()) {
                        Criteria living = model.getSchema().getBehaviour(SharedWithPeersBehaviour.class).living();
                        long count = living == null ? model.find().noCache().count()
                            : model.find().noCache().where(living).count();
                        if (count > 0) {
                            counts.add(model.getModelId() + "=" + count);
                        }
                    }
                    Collections.sort(counts);
                    yield "counts " + String.join(";", counts);
                }
                // "tell-master": what a server's start says to its master once it serves (ServerMain's step "master
                // told").
                case "tell-master" -> {
                    ClusterNudge.serving();
                    yield "told " + ClusterNudge.awaitIdle(Duration.ofSeconds(50));
                }
                // Waits until every nudge this server asked has been sent to its master.
                case "settle" -> "settled " + ClusterNudge.awaitIdle(Duration.ofSeconds(50));
                // Asks its MASTER for that master's shared generations with the key it holds: it is not their master.
                case "read-master" -> {
                    Row master = LinkedServers.master();
                    if (master == null) {
                        yield "none";
                    }
                    LinkCalls.Answer answer = LinkCalls.generations(master.get(LinkedServerModel.BASE_URL),
                        master.get(LinkedServerModel.LINK_KEY));
                    yield "status " + (answer instanceof LinkCalls.Answered answered ? answered.status() : -1);
                }
                // "master-build <build>" reads its master as running another build than the one that answered last.
                case "master-build" -> {
                    Row master = LinkedServers.master();
                    yield "master-build " + (master == null ? 0 : Models.get(LinkedServerModel.class).find()
                        .where(LinkedServerModel.ID.eq(master.get(LinkedServerModel.ID)))
                        .assign(LinkedServerModel.BUILD, words[1]).updateAll());
                }
                // "api-key" mints an API key of this server's administrator, as its key page does.
                case "api-key" -> "api-key " + ApiKeyService.create(TenantConduits.operatorUser().get(UserModel.ID),
                    "cluster-refusal-admin", List.of("hohenheim.*"), null).plaintext();
                // "session" signs this server's administrator in: the Cookie header its browser then sends.
                case "session" -> "session " + SessionCookies.requestHeaderValue(Zenit.getSessionStore().get(
                    SessionToken.of(TestSessions.signedIn(TenantConduits.operatorUser().get(UserModel.ID)))));
                // "mcp-key SCOPES" mints this server's administrator a key with the comma-joined scopes.
                case "mcp-key" -> "mcp-key " + ApiKeyService.create(TenantConduits.operatorUser().get(UserModel.ID),
                    "cluster-carried-own", List.of(words[1].split(",")), null).plaintext();
                // "variables APP": the app's variables as "key=value" sorted, joined by semicolons.
                case "variables" -> {
                    List<String> variables = new ArrayList<>();
                    new InstanceVariables().valuesFor(Integer.parseInt(words[1]))
                        .forEach((key, value) -> variables.add(key + "=" + value));
                    Collections.sort(variables);
                    yield "variables " + String.join(";", variables);
                }
                // "secret-digest APP KEY": what the app's secret variable holds, by its SHA-256 alone, never the value.
                case "secret-digest" -> {
                    Row secret = Models.get(InstanceVariableModel.class).find()
                        .where(InstanceVariableModel.INSTANCE_ID.eq(Integer.parseInt(words[1])))
                        .where(InstanceVariableModel.KEY.eq(words[2])).first();
                    String held = secret == null ? null : secret.get(InstanceVariableModel.SECRET_VALUE);
                    yield held == null ? "digest none"
                        : "digest " + secret.get(InstanceVariableModel.KIND) + " " + SecureTokens.sha256Hex(held);
                }
                // The newest action recorded here: "action <actor kind> <through kind> <actor as history names it>".
                case "last-action" -> {
                    Row action = new ActionModel(Models.get(LinkedServerModel.class).getResolvedDatasource()).find()
                        .noCache().orderBy(ActionModel.CREATED_AT, SortOrder.DESC)
                        .orderBy(ActionModel.ID, SortOrder.DESC).first();
                    PrincipalRef actor = action == null ? null : ActionModel.ACTOR_PRINCIPAL.read(action);
                    Microcopy named = actor == null ? null : HistoryText.named(actor);
                    yield action == null ? "none" : "action " + action.get(ActionModel.ACTOR_KIND) + " "
                        + action.get(ActionModel.THROUGH_KIND) + " " + (named == null ? "nobody"
                        : AccessContext.anonymous().text(named));
                }
                // "tool-master CODE PERSON": this server, with the key it holds for its master, asks that master to
                // run a read of CODE as the person PERSON names: it is not their master.
                case "tool-master" -> {
                    Row master = LinkedServers.master();
                    if (master == null) {
                        yield "none";
                    }
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("person", words[2]);
                    body.put("name", "Somebody");
                    body.put("permissions", List.of("*"));
                    body.put("scopes", List.of("mcp:hohenheim", "*"));
                    body.put("surface", McpCarriedCalls.SURFACE.toString());
                    body.put("call", Map.of("server", "hohenheim", "tool", "read",
                        "arguments", Map.of("codes", List.of(words[1]))));
                    LinkCalls.Answer answer = LinkCalls.carried(master.get(LinkedServerModel.BASE_URL),
                        master.get(LinkedServerModel.LINK_KEY), body, "en");
                    yield "status " + (answer instanceof LinkCalls.Answered answered ? answered.status() : -1);
                }
                // "hosting HOST IPV4 UID" readies this server to host moved apps on the fake runtime's host HOST,
                // answering IPV4, folders given UID; "moving-app" makes its apps there from then on: "hosting <id>".
                case "hosting" -> {
                    movingHost = words[1];
                    yield "hosting " + MovingApps.hosting(words[1], words[2], Integer.parseInt(words[3]));
                }
                // "route HOST PORT": this server's calls to HOST reach the plain port PORT over TLS, as its calls to
                // its master do: another linked server's public address, as the master knows it.
                case "route" -> {
                    try {
                        TlsRelay routed = TlsRelay.open();
                        OutboundTlsStub stub = OutboundFixture.routeTls(words[1], routed.port());
                        routed.start(stub.serverContext(), Integer.parseInt(words[2]));
                    } catch (IOException unopened) {
                        throw new UncheckedIOException(unopened);
                    }
                    yield "ok";
                }
                // "moving-app NAME IPV4 HOSTNAMES [KEPT]" makes the app a move between servers carries (MovingApps),
                // on the host "hosting" named (Kuifje's own by default) answering IPV4, its site at the comma-joined
                // HOSTNAMES, its certificate naming the comma-joined KEPT addresses too: "app <id> <code> <sha256>".
                case "moving-app" -> MovingApps.make(words[1], movingHost, words[2], List.of(words[3].split(",")),
                    words.length > 4 ? List.of(words[4].split(",")) : List.of());
                // "git-connection NAME": an SSH Git connection made here (MovingApps.gitConnection).
                case "git-connection" -> MovingApps.gitConnection(words[1]);
                // "git-source APP CONNECTION": the app builds from that connection's id here: "ok".
                case "git-source" -> {
                    MovingApps.gitSource(Integer.parseInt(words[1]), Integer.parseInt(words[2]));
                    yield "ok";
                }
                // "git-access NAME": what a build of that app clones with here, as a digest (MovingApps.gitAccess).
                case "git-access" -> MovingApps.gitAccess(words[1]);
                // "git-held CODE": the connection the code names here and its home (MovingApps.gitHeld).
                case "git-held" -> MovingApps.gitHeld(words[1]);
                // "git-connections": "git-connections <n>", the connections stored here.
                case "git-connections" -> "git-connections " + MovingApps.gitConnections();
                // "git-rename CODE NAME": the operator renames that connection here (MovingApps.gitRename).
                case "git-rename" -> MovingApps.gitRename(words[1], words[2]);
                // "git-reach CODE": what that connection's API calls may reach here (MovingApps.gitReach).
                case "git-reach" -> MovingApps.gitReach(words[1]);
                // "git-named NAME": the connection id that app's settings name here (MovingApps.gitNamed).
                case "git-named" -> MovingApps.gitNamed(words[1]);
                // "git-template NAME CONNECTION": a template here naming that connection id (MovingApps.gitTemplate).
                case "git-template" -> MovingApps.gitTemplate(words[1], Integer.parseInt(words[2]));
                // "template-gone ID": that template deleted here: "ok".
                case "template-gone" -> MovingApps.templateGone(Integer.parseInt(words[1]));
                // "git-users CODE": what uses that connection here (MovingApps.gitUsers).
                case "git-users" -> MovingApps.gitUsers(words[1]);
                // "static-app NAME": a static site app here on a Docker host (MovingApps.staticApp).
                case "static-app" -> MovingApps.staticApp(words[1], movingHost);
                // "built-app NAME KIND HOSTNAMES CONNECTION built|unbuilt": a release-managed app here on the fake
                // Docker daemon building from that connection, serving a release of MovingApps.COMMIT when built
                // (MovingApps.releasedApp).
                case "built-app" -> MovingApps.releasedApp(words[1], words[2], movingHost,
                    List.of(words[3].split(",")), Integer.parseInt(words[4]), "built".equals(words[5]));
                // "follower NAME APP HOSTNAMES": a started container taking its image from APP, with a secret and a
                // site (MovingApps.follower): "follower <id> <code> <certificate sha256>".
                case "follower" -> MovingApps.follower(words[1], words[2], List.of(words[3].split(",")));
                // "follower-of NAME": the app it takes its image from, that image and its status
                // (MovingApps.followerOf).
                case "follower-of" -> MovingApps.followerOf(words[1]);
                // "schedule ID add|remove": a switched-off schedule on the record, or none (MovingApps.schedule).
                case "schedule" -> MovingApps.schedule(Integer.parseInt(words[1]), "add".equals(words[2]));
                // "release-host": readies this server to take release-managed apps (MovingApps.releaseHost).
                case "release-host" -> MovingApps.releaseHost(movingHost);
                // "docker-host-ip IPV4|none": the public IPv4 of the Docker host release-managed apps here run on
                // (MovingApps.dockerHostIp): "ok".
                case "docker-host-ip" -> {
                    MovingApps.dockerHostIp(movingHost, words[1]);
                    yield "ok";
                }
                // "address-shape HOSTNAME [PATH HEADER VALUE]": the address's path prefix and response headers,
                // given first when named (MovingApps.addressShape).
                case "address-shape" -> MovingApps.addressShape(words[1], words.length > 4 ? words[2] : null,
                    words.length > 4 ? words[3] : null, words.length > 4 ? words[4] : null);
                // "serving NAME": the commit and image its serving release runs (MovingApps.serving).
                case "serving" -> MovingApps.serving(words[1]);
                // "upstream NAME": whether the proxy forwards its address here, and why (MovingApps.upstream).
                case "upstream" -> MovingApps.upstream(words[1]);
                // "backup-now NAME": a backup of it, or the words it is refused in (MovingApps.backupNow).
                case "backup-now" -> MovingApps.backupNow(words[1]);
                // "git-key CODE": the digest of the key that connection clones with here (MovingApps.gitKey).
                case "git-key" -> MovingApps.gitKey(words[1]);
                // "git-held-by CODE": how many servers this home handed that connection to (MovingApps.gitHeldBy).
                case "git-held-by" -> MovingApps.gitHeldBy(words[1]);
                // "git-rekey CODE NAME": the operator gives that connection a new key and name here (MovingApps).
                case "git-rekey" -> MovingApps.gitRekey(words[1], words[2]);
                // "git-delete CODE": that connection deleted here, by the system: "ok".
                case "git-delete" -> MovingApps.gitDelete(words[1]);
                // "on-image ID NAME": the app's record here runs inside the runtime image named NAME: "ok".
                case "on-image" -> {
                    Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(Integer.parseInt(words[1])))
                        .assign(InstanceModel.RUNTIME_IMAGE_ID, (Object) Models.get(RuntimeImageModel.class)
                            .findByName(words[2]).get(RuntimeImageModel.ID)).updateAll();
                    yield "ok";
                }
                // "holds NAME": the live app of that name here (MovingApps.holds).
                case "holds" -> MovingApps.holds(words[1]);
                // "leftovers NAME": "leftovers <n>", the records of that name a move away left in the trash here.
                case "leftovers" -> "leftovers " + MovingApps.leftovers(words[1]);
                // "own-files-site NAME HOSTNAMES LIMITMB": an address of its own with its files, a redirect and a
                // protected path (MovingApps.ownFilesSite): "site <id> <code> <certificate sha256>".
                case "own-files-site" -> MovingApps.ownFilesSite(words[1], List.of(words[2].split(",")),
                    Integer.parseInt(words[3]));
                // "shared-name-sites NAME HOSTNAME": two addresses of their own serving one name
                // (MovingApps.sharedNameSites): "sites <id> <code> <id> <code>".
                case "shared-name-sites" -> MovingApps.sharedNameSites(words[1], words[2]);
                // "path-site NAME HOSTNAME PATH": an address of its own at PATH of the name (MovingApps.pathSite):
                // "path-site <id>".
                case "path-site" -> "path-site " + MovingApps.pathSite(words[1], words[2], words[3], null);
                // "pause NAME": the live address of that name here serves nothing from now on: "ok".
                case "pause" -> {
                    MovingApps.pause(words[1]);
                    yield "ok";
                }
                // "site-holds NAME": the live address of that name here (MovingApps.siteHolds).
                case "site-holds" -> MovingApps.siteHolds(words[1]);
                // "site-files NAME": the files the live address of that name serves (MovingApps.siteFiles).
                case "site-files" -> MovingApps.siteFiles(words[1]);
                // "site-stored NAME": "site-stored <n>", what the storages here keep of the newest record of it.
                case "site-stored" -> MovingApps.siteStored(words[1]);
                // "site-upload NAME PATH TEXT": the upload of TEXT as PATH, as a person's (MovingApps.siteUpload).
                case "site-upload" -> MovingApps.siteUpload(words[1], words[2], words[3]);
                // "site-codes NAME": the codes of the address of that name and its parts (MovingApps.siteCodes).
                case "site-codes" -> MovingApps.siteCodes(words[1]);
                // "untrash-site NAME": the newest record of that name taken out of the trash, or the refusal's words.
                case "untrash-site" -> MovingApps.untrashSite(words[1]);
                // "site-facts NAME": the move facts the newest record of that name holds (MovingApps.siteFacts).
                case "site-facts" -> MovingApps.siteFacts(words[1]);
                // "plant-facts NAME": a stale write of the live address's settings without its facts: "ok".
                case "plant-facts" -> {
                    MovingApps.plantFacts(words[1]);
                    yield "ok";
                }
                // "site-leftovers NAME": what a move away left in the trash here (MovingApps.siteLeftovers).
                case "site-leftovers" -> MovingApps.siteLeftovers(words[1]);
                // "local-ip IPV4|none": this server's own host answers IPV4 as its public address: "ok".
                case "local-ip" -> {
                    MovingApps.localIp(words[1]);
                    yield "ok";
                }
                // "address-room FREE|off": this server counts FREE bytes free on every disk an address's move
                // judges, or what the disk says again: "ok".
                case "address-room" -> {
                    long free = "off".equals(words[1]) ? -1 : Long.parseLong(words[1]);
                    MovedAddress.freeSeen = free < 0 ? java.util.function.LongUnaryOperator.identity()
                        : disk -> Math.min(disk, free);
                    yield "ok";
                }
                // "older-receive on|off": from "on", this server answers a master's address ticket as a build before
                // it knew that call does (AppMoveReceiver.knowsAddressReceive): "ok".
                case "older-receive" -> {
                    AppMoveReceiver.knowsAddressReceive = !"on".equals(words[1]);
                    yield "ok";
                }
                // "retire-break OUT_OF_SERVICE|FILES_REMOVED|off": the next retire of an address here breaks once,
                // right after that step of it (MovedAddress.retiring): "ok".
                case "retire-break" -> {
                    MovedAddress.Retired at = "off".equals(words[1]) ? null : MovedAddress.Retired.valueOf(words[1]);
                    MovedAddress.retiring = at == null ? step -> {
                    } : step -> {
                        if (step == at) {
                            MovedAddress.retiring = done -> {
                            };
                            throw new IllegalStateException("the retire broke");
                        }
                    };
                    yield "ok";
                }
                // "remove-break on|off": from "on", the storage refuses the next file an address's retire here
                // removes, once (MovedAddress.removing): "ok".
                case "remove-break" -> {
                    MovedAddress.removing = "on".equals(words[1]) ? key -> {
                        MovedAddress.removing = removed -> {
                        };
                        throw new IllegalStateException("the storage refused the delete");
                    } : key -> {
                    };
                    yield "ok";
                }
                // "access-lists unread|read": from "unread", a master's ticket here reads no access list its plan
                // names, as one its master did not pass on (AppMoveReceiver.relaysAccessLists): "ok".
                case "access-lists" -> {
                    AppMoveReceiver.relaysAccessLists = !"unread".equals(words[1]);
                    yield "ok";
                }
                // "lands-lists off|on": from "off", a ticket here answers carries without access lists, as a build
                // before they moved with a site did (AppMoveReceiver.landsAccessLists): "ok".
                case "lands-lists" -> {
                    AppMoveReceiver.landsAccessLists = !"off".equals(words[1]);
                    yield "ok";
                }
                // "list-holder NAME": a disabled site here names the access list NAME too (MovingApps.holdList).
                case "list-holder" -> MovingApps.holdList(words[1]);
                // "drop-holder NAME": the disabled site naming the access list NAME too is gone for good: "ok".
                case "drop-holder" -> MovingApps.dropHolder(words[1]);
                // "guard-site SITE LIST": the live site SITE is guarded by the access list LIST here: "ok".
                case "guard-site" -> {
                    MovingApps.guardSite(words[1], words[2]);
                    yield "ok";
                }
                // "list-rename LIST NEW": this server's operator renames the access list LIST to NEW
                // (MovingApps.listRename).
                case "list-rename" -> MovingApps.listRename(words[1], words[2]);
                // "list-point SITE LIST": this server's operator points the live site SITE at the access list LIST
                // (MovingApps.listPoint).
                case "list-point" -> MovingApps.listPoint(words[1], words[2]);
                // "list-point-behind SITE LIST": the site SITE, trashed or not, is pointed at the access list LIST by a
                // write behind every gate, as a build without the hold of a moving list makes it: "ok".
                case "list-point-behind" -> MovingApps.listPointBehind(words[1], words[2]);
                // "site-guard SITE": "site-guard <the name of the access list the site SITE names>", "none" for no
                // list, "missing" for a list this server does not hold.
                case "site-guard" -> MovingApps.siteGuard(words[1]);
                // "site-history NAME": "site-history" and each stored change of the live site NAME, oldest first, as
                // "<op>:<actor kind>:<origin>", joined by semicolons (RecordedChanges).
                case "site-history" -> MovingApps.siteHistory(words[1]);
                // "retire-sites ID": the app's sites taken out of service and their codes given up, as its retire's
                // first step does, then stopped before the names it moved are read: "ok".
                case "retire-sites" -> MovingApps.retireSites(Integer.parseInt(words[1]));
                // "cert-declares NICE NAMES|back": the certificate of that name declares the comma-joined NAMES, its
                // chain as it was, saved as a person's edit would save it; "back" declares what it did before:
                // "cert-declares <names>".
                case "cert-declares" -> MovingApps.certDeclares(words[1], words[2]);
                // "ordinary-site NAME SERVED HOST PORT|off": an operator's site NAME at SERVED proxies to
                // https://HOST, which this server's dials reach at the loopback PORT; "off" removes it: "ok".
                case "ordinary-site" -> MovingApps.ordinarySite(words[1], words.length > 2 ? words[2] : null,
                    words.length > 3 ? words[3] : null, words.length > 4 ? Integer.parseInt(words[4]) : 0);
                // "guard-codes NAME": the codes of what guards the live address NAME (MovingApps.guardCodes).
                case "guard-codes" -> MovingApps.guardCodes(words[1]);
                // "lists-named PREFIX": how many access lists here are named PREFIX or "PREFIX ..." (MovingApps).
                case "lists-named" -> MovingApps.listsNamed(words[1]);
                // "site-change NAME FROM TO|-": a person's rename of FROM to TO, or delete of FROM, in the files of
                // the live address of that name (MovingApps.siteChange).
                case "site-change" -> MovingApps.siteChange(words[1], words[2], words[3]);
                // "site-tool NAME PATH TEXT": the file tool's write of TEXT as PATH into the live address of that
                // name, as its operator asks it (MovingApps.siteToolWrite).
                case "site-tool" -> MovingApps.siteToolWrite(words[1], words[2], words[3]);
                // "staged CODE": what the files under this server's staging folder hold, but a transfer of CODE it
                // receives (MovingApps.staged).
                case "staged" -> MovingApps.staged(words[1]);
                // "plain-name SITENAME HOSTNAME": the live site of that name serves HOSTNAME too, no certificate
                // covering it, and redirects /plain (MovingApps.plainName): "ok".
                case "plain-name" -> {
                    MovingApps.plainName(words[1], words[2]);
                    yield "ok";
                }
                // "shared-name SITENAME CERTNAME HOSTNAME STAYS": the live site of that name serves HOSTNAME too, with
                // the certificate CERTNAME of its own naming STAYS too (MovingApps.sharedName): "ok".
                case "shared-name" -> {
                    MovingApps.sharedName(words[1], words[2], words[3], words[4]);
                    yield "ok";
                }
                // "pack-change on|grow|off": from "on", the first file an address's move reads a fourth time (the
                // first file of its second pack, for an address of three files) changes its first byte; from "grow",
                // that file reads one byte longer than listed: "ok".
                case "pack-change" -> {
                    AtomicInteger reads = new AtomicInteger();
                    UnaryOperator<InputStream> change = "on".equals(words[1]) ? MovingApps::changingFirstByte
                        : MovingApps::growingByOne;
                    MovedAddress.packing = "off".equals(words[1]) ? UnaryOperator.identity()
                        : in -> reads.incrementAndGet() != 4 ? in : change.apply(in);
                    yield "ok";
                }
                // "address-recover NAME": the boot settle of every move this server's records were leaving, then the
                // address of that name as it ended: "address-recovered live", or "address-recovered trashed".
                case "address-recover" -> {
                    AppMoves.recoverInterrupted();
                    yield "address-recovered " + Poll.value("the settle of address " + words[1],
                        Duration.ofSeconds(30), Duration.ofMillis(50), () -> MovingApps.addressSettled(words[1]));
                }
                // "restart-while-landing on|off": from "on", the next address landing here stops once its records
                // landed, as a restart stops it, and this server's boot recovery runs: "ok".
                case "restart-while-landing" -> {
                    if ("on".equals(words[1])) {
                        LANDING_RESTARTED.set(null);
                    }
                    AppMoveReceiver.checkpointArriving = "on".equals(words[1]) ? siteId -> {
                        AppMoveReceiver.checkpointArriving = id -> {
                        };
                        try {
                            LANDING_RESTARTED.set(MovingApps.restartedWhileLanding(siteId));
                        } catch (RuntimeException failed) {
                            LANDING_RESTARTED.set("failed " + failed);
                        }
                        throw new IllegalStateException("the server restarted");
                    } : siteId -> {
                    };
                    yield "ok";
                }
                // "landing-restarted": "landing-restarted <what the boot left of the arriving address>".
                case "landing-restarted" -> "landing-restarted " + LANDING_RESTARTED.get();
                // "site-slugs NAME": the slugs of the live address of that name and of what moves away left of it.
                case "site-slugs" -> MovingApps.siteSlugs(words[1]);
                // "guarded-list NAME": an access list of that name letting one network in: "guarded-list <id>".
                case "guarded-list" -> "guarded-list " + MovingApps.guardedList(words[1]);
                // "realm-provider NAME PERMISSION": the realm sign-in provider of that name here asks it, none for no
                // permission of its own (MovingApps.realmProvider): "ok".
                case "realm-provider" -> {
                    MovingApps.realmProvider(words[1], "none".equals(words[2]) ? null : words[2]);
                    yield "ok";
                }
                // "guard SITENAME": the live site of that name gets a redirect and a protected path
                // (MovingApps.guard): "ok".
                case "guard" -> {
                    MovingApps.guard(Models.get(SiteModel.class).find().noCache()
                        .where(SiteModel.NAME.eq(words[1])).first().get(SiteModel.ID));
                    yield "ok";
                }
                // "move-address-here KEY SERVER": the move of this server's address KEY to SERVER asked on this
                // server's own panel as its operator: "run <MovingApps.runOf of it>".
                case "move-address-here" -> {
                    UUID invocation = UUID.randomUUID();
                    OperationPipeline.invoke(OperationRequest.of(InstanceOperations.MOVE_ADDRESS_TO_SERVER,
                            CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                        .subjectKeys(List.of(words[1]))
                        .form(Map.of(InstanceOperations.TARGET_SERVER.getName(), words[2])).invocation(invocation))
                        .run();
                    yield "run " + MovingApps.runOf(invocation.toString());
                }
                // "owner ID": "owner <uid>" the app's folder was given here.
                case "owner" -> "owner " + MovingApps.ownerOf(Integer.parseInt(words[1]));
                // "left-of NAME HOSTNAME CODE": what of the app is here (MovingApps.leftOf).
                case "left-of" -> MovingApps.leftOf(words[1], words[2], words[3]);
                // "break-parts on|off": from "on", a transfer here breaks once its first part arrived.
                case "break-parts" -> {
                    AppMoveReceiver.checkpointPart = "on".equals(words[1]) ? transfer -> {
                        if (transfer.received > 0) {
                            throw new IllegalStateException("the connection broke");
                        }
                    } : transfer -> {
                    };
                    yield "ok";
                }
                // "recover ID": the boot settle of the moves this server's apps were leaving, then the app as it
                // ended: "recovered trashed", or "recovered <status> <move_to or none>".
                case "recover" -> {
                    int id = Integer.parseInt(words[1]);
                    AppMoves.recoverInterrupted();
                    yield "recovered " + Poll.value("the settle of app " + id, Duration.ofSeconds(30),
                        Duration.ofMillis(50), () -> {
                            Row app = Models.get(InstanceModel.class).find().noCache().withTrashed()
                                .where(InstanceModel.ID.eq(id)).first();
                            if (app == null || app.get(InstanceModel.DELETED_AT) != null) {
                                return "trashed";
                            }
                            return app.get(InstanceModel.MOVE_TO) != null ? null
                                : app.get(InstanceModel.STATUS) + " none";
                        });
                }
                // "serves HOSTNAME": "serves <site> <certificate sha256>" this server answers HOSTNAME with.
                case "serves" -> MovingApps.serves(words[1]);
                // "volume-file ID FILE": "volume-file <what the app's folder holds in FILE, or none>".
                case "volume-file" -> "volume-file " + MovingApps.readFile(Integer.parseInt(words[1]), words[2]);
                // "noise ID FILE BYTES" writes BYTES random bytes as FILE into the app's folder.
                case "noise" -> {
                    MovingApps.writeNoise(Integer.parseInt(words[1]), words[2], Integer.parseInt(words[3]));
                    yield "ok";
                }
                // "unfile ID FILE" removes FILE from the app's folder.
                case "unfile" -> {
                    MovingApps.removeFile(Integer.parseInt(words[1]), words[2]);
                    yield "ok";
                }
                // "config ID": "config <path=content;...>" of the app's config files here.
                case "config" -> "config " + MovingApps.configOf(Integer.parseInt(words[1]));
                // "trashed ID": "trashed <true|false>", whether the app's record here is in the trash.
                case "trashed" -> "trashed " + (Models.get(InstanceModel.class).find().noCache()
                    .where(InstanceModel.ID.eq(Integer.parseInt(words[1]))).first() == null
                    && Models.get(InstanceModel.class).find().noCache().withTrashed()
                    .where(InstanceModel.ID.eq(Integer.parseInt(words[1]))).first() != null);
                // "run INVOCATION|CODE": "run <status | each step's line | outcome>" once the run here ended.
                case "run" -> "run " + MovingApps.runOf(words[1]);
                // "lose-land MODE": the next move's landing answer is lost, "unsent" before it is asked, "dropped"
                // after the other server landed it.
                case "lose-land" -> {
                    AppMoves.LOSE_LAND_ANSWER.set(words[1]);
                    yield "ok";
                }
                // "hold-code MODEL KEY CODE": CODE stops naming what holds it here and names the record KEY, or
                // nothing for KEY "none", as a give-up that never ran, or another record taking it, leaves it.
                case "hold-code" -> {
                    Model model = Objects.requireNonNull(Models.get(model(words[1])), "a model of this server");
                    RecordCodeBehaviour.Allocated codes = (RecordCodeBehaviour.Allocated) RecordCodeKinds.of(
                        model(words[1]));
                    String holder = RecordCodes.keyOfCode(model(words[1]), words[3]);
                    if (holder != null && words[3].equalsIgnoreCase(RecordCodes.codeUnjudged(model(words[1]),
                            holder))) {
                        codes.forget(model, model.getResolvedDatasource(), List.of(holder));
                    }
                    if (!"none".equals(words[2])) {
                        codes.adopt(model, words[2], words[3]);
                    }
                    yield "ok";
                }
                // "fail-start on|off": from "on", every start on the fake runtime here fails.
                case "fail-start" -> {
                    FakeNativeDaemons.DURING_START.set("on".equals(words[1]) ? () -> {
                        throw new IllegalStateException("the daemon refused the start");
                    } : null);
                    yield "ok";
                }
                // "moved-codes NAME": "moved-codes <app> <site> <address> <certificate>", the current codes of the
                // live app of that name, else of what a move away left of it in the trash, and of its site, address
                // and certificate here; "moved-keys NAME" the same records' keys.
                case "moved-codes" -> MovingApps.movedCodes(words[1], false);
                case "moved-keys" -> MovingApps.movedCodes(words[1], true);
                // "settled CODE SOURCE": how this server answers the server of controller identity SOURCE asking how
                // the move of the app CODE to it stands: "settled <state>".
                case "settled" -> "settled " + AppMoveReceiver.settled(words[1], words[2]).get("state");
                // "stranded ID TARGET NAME": the app as a stop between its transfer and its landing's answer leaves
                // it (stopped, stored as moving to the server of controller identity TARGET named NAME), then the
                // boot settle: "stranded <status> <move_to or none>" after it.
                case "stranded" -> {
                    int id = Integer.parseInt(words[1]);
                    InstanceService instances = new InstanceService();
                    instances.holdingClaim(id, () -> {
                        instances.stop(id);
                        return instances.markMovingAway(id, words[2], words[3], true);
                    });
                    AppMoves.recoverInterrupted();
                    Row app = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(id)).first();
                    yield app == null ? "none" : "stranded " + app.get(InstanceModel.STATUS) + " "
                        + Objects.requireNonNullElse(app.get(InstanceModel.MOVE_TO), "none");
                }
                // "untrash ID": restores the app's record from the trash: "untrash restored", or the refusal's words.
                case "untrash" -> {
                    Row trashed = Models.get(InstanceModel.class).find().noCache().withTrashed()
                        .where(InstanceModel.ID.eq(Integer.parseInt(words[1]))).first();
                    try {
                        InstanceModel.SOFT_DELETE.restore(Objects.requireNonNull(trashed, "a trashed app"));
                        yield "untrash restored";
                    } catch (Violations refused) {
                        yield "untrash " + HohenheimViolations.reasonOf(refused);
                    }
                }
                // "cert-names NAME": "cert-names <the names the certificate of that name orders at its renewal>".
                case "cert-names" -> {
                    Row certificate = Models.get(CertificateModel.class).find().noCache()
                        .where(CertificateModel.NICE_NAME.eq(words[1])).first();
                    yield "cert-names " + (certificate == null ? "none"
                        : String.join(",", CertificateCoverage.namesOf(certificate)));
                }
                // "attach-database ID NAME [STATUS]": the app uses the database of that name here, made active (or of
                // that status) when there is none yet.
                case "attach-database" -> {
                    Row database = Models.get(DatabaseModel.class).find().noCache()
                        .where(DatabaseModel.NAME.eq(words[2])).first();
                    if (database == null) {
                        database = Models.get(DatabaseModel.class).createEmptyRow();
                        database.set(DatabaseModel.NAME, words[2]);
                        database.set(DatabaseModel.ENGINE, "postgres");
                        database.set(DatabaseModel.DB_USER, "appuser");
                        database.set(DatabaseModel.DB_PASSWORD, "s3cret");
                        database.set(DatabaseModel.DB_NAME, "appdb");
                        database.set(DatabaseModel.STATUS, words.length > 3 ? words[3] : DatabaseModel.STATUS_ACTIVE);
                        database.set(DatabaseModel.HOST_ID, HostModel.localHostId());
                        Models.get(DatabaseModel.class).save(database);
                    }
                    Row link = Models.get(InstanceDatabaseModel.class).createEmptyRow();
                    link.set(InstanceDatabaseModel.INSTANCE_ID, Integer.parseInt(words[1]));
                    link.set(InstanceDatabaseModel.DATABASE_ID, database.get(DatabaseModel.ID));
                    link.set(InstanceDatabaseModel.ENV_PREFIX, "DB");
                    Models.get(InstanceDatabaseModel.class).save(link);
                    yield "ok";
                }
                // "proxy HTTPS_PORT": this server's proxy runs, HTTP on a free port and HTTPS on HTTPS_PORT once it
                // holds a certificate, its routes rebuilt after every routing write as ServerMain's proxy has them:
                // "proxy <http port>".
                case "proxy" -> {
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTPS_PORT, Integer.parseInt(words[1]));
                    ProxyServer proxy = ProxyTestSupport.startProxy();
                    ServerMain.adoptProxyServer(proxy);
                    ProxyReloadHooks.install();
                    yield "proxy " + ProxyTestSupport.httpPort(proxy);
                }
                // "proxy-port": the HTTP port of the proxy this server runs, its boot's when started with the proxy
                // role: "proxy <http port>", "proxy none" while none runs.
                case "proxy-port" -> {
                    ProxyServer running = ServerMain.getProxyServer();
                    yield "proxy " + (running == null ? "none" : String.valueOf(ProxyTestSupport.httpPort(running)));
                }
                // "route-address IP PORT": this server's dials of the public address IP reach the loopback PORT.
                case "route-address" -> {
                    OutboundFixture.route(words[1], Integer.parseInt(words[2]));
                    yield "ok";
                }
                // "trust NAME[,NAME...]": this proxy's TLS dials trust the certificates of those names as their
                // authorities; "trust none": its dials trust the public authorities again.
                case "trust" -> {
                    if ("none".equals(words[1])) {
                        SiteDispatcher.overrideTrustedUpstreamSslContextForTests(null);
                    } else {
                        MovingApps.trust(List.of(words[1].split(",")));
                    }
                    yield "ok";
                }
                // "https-gate HOST off|on": this server's force-HTTPS gate for HOST taken away (the global setting
                // and the force_ssl of each address row of HOST, its latch disarmed) or put back as it was
                // (MovingApps.httpsGate): "https-gate off|on N", N the rows of HOST.
                case "https-gate" -> MovingApps.httpsGate(words[1], "on".equals(words[2]));
                // "cert-material NAME off|on": the certificate of that name keeps its row, its names and its status,
                // with its material set aside ("off") or put back ("on"); then whether this proxy's store holds it
                // (MovingApps.certMaterial).
                case "cert-material" -> MovingApps.certMaterial(words[1], "on".equals(words[2]));
                // "offer-challenge TOKEN HOST": this proxy answers TOKEN's HTTP-01 challenge for HOST with
                // "answer-TOKEN".
                case "offer-challenge" -> {
                    ServerMain.getProxyServer().getAcmeService().offerHttpChallenge(words[1], "answer-" + words[1],
                        Set.of(words[2]));
                    yield "ok";
                }
                // "forwards NAME": what a move away left here of the app forwards (MovingApps.forwards).
                case "forwards" -> MovingApps.forwards(words[1]);
                // "forward-ended NAME": "forward-ended <true|false>", whether within ten seconds no record a move away
                // left here of the app holds a forward any more, its end included.
                case "forward-ended" -> "forward-ended " + waited(() -> MovingApps.forwardCleared(words[1]));
                // "address-holders HOSTNAME": "address-holders" and each site holding the address here, as
                // "<name>:<live|trashed>", comma-separated; "none" for none.
                case "address-holders" -> MovingApps.addressHolders(words[1]);
                // "cert-due NAME [DAYS]": "cert-due <true|false>", whether the certificate of that name is due for its
                // order, looked at DAYS days from now (none: now) with the forwards this server runs now.
                case "cert-due" -> "cert-due " + MovingApps.certDue(words[1],
                    Duration.ofDays(words.length > 2 ? Integer.parseInt(words[2]) : 0));
                // "clean-certificates": the daily sweep of unused certificates (CleanOrphanCertificates) runs: "ok".
                case "clean-certificates" -> {
                    CleanOrphanCertificates.clean();
                    yield "ok";
                }
                // "passes-on HOSTNAME": "passes-on <true|false>", whether a forward here passes that name on now.
                case "passes-on" -> "passes-on " + MoveForwards.passedOn().contains(words[1].toLowerCase(Locale.ROOT));
                // "cert-rows HOSTNAME": "cert-rows <ids>", the comma-joined ids of every certificate row naming it,
                // "cert-rows none" for none.
                case "cert-rows" -> MovingApps.certRows(words[1]);
                // "cert-codes": every certificate here and every code row of the certificate kind
                // (MovingApps.certificateCodes).
                case "cert-codes" -> MovingApps.certificateCodes();
                // "codes-follow-up": the minute check's renumbering of the codes a join left (ClusterCodes.ask) ran
                // here to its end: "codes-follow-up <whether it ended within thirty seconds>".
                case "codes-follow-up" -> {
                    ClusterCodes.ask();
                    yield "codes-follow-up " + ClusterCodes.awaitIdle(Duration.ofSeconds(30));
                }
                // "outside-ready IPV4": a server of the outside checks' journey: its host declares the public IPV4,
                // an administrator reads its inbox, and its alerts are delivered inline.
                case "outside-ready" -> {
                    Row local = Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
                    local.set(HostModel.PUBLIC_IPV4, words[1]);
                    Models.get(HostModel.class).save(local);
                    UUID admin = ApiSupport.user("outside-admin@hohenheim.local", "Outside Admin");
                    GrantService.createDirectGrant(GrantSubjectType.USER, admin, HohenheimSources.ADMIN_ACCESS.value(),
                        true);
                    Notifications.install(new NotificationDispatcher(Map.of(), 1, true));
                    yield "ok";
                }
                // "outside-site NAME HOSTNAME": an enabled site at the exact address HOSTNAME whose proxy forwards to
                // this server's own panel, routed at once: "outside-site <id>".
                case "outside-site" -> {
                    Row site = ProxyTestSupport.setupSite("hohenheim:address", words[1],
                        "outside-" + words[1].toLowerCase(Locale.ROOT),
                        Map.of("forward_host", "127.0.0.1", "forward_port", panelPort));
                    ProxyTestSupport.addDomain(site, words[2], "exact", null, false);
                    ServerMain.getProxyServer().reload();
                    yield "outside-site " + site.get(SiteModel.ID);
                }
                // "outside-point SITE PORT": the proxy forwards the outside site SITE to the loopback PORT from now on,
                // the panel's for "panel".
                case "outside-point" -> {
                    Row site = Objects.requireNonNull(Models.get(SiteModel.class).findById(Integer.parseInt(words[1])));
                    site.set(SiteModel.SETTINGS, new LinkedHashMap<>(Map.of("forward_host", "127.0.0.1", "forward_port",
                        "panel".equals(words[2]) ? panelPort : Integer.parseInt(words[2]))));
                    Models.get(SiteModel.class).save(site);
                    ServerMain.getProxyServer().reload();
                    yield "ok";
                }
                // "resolve HOST IP PORT": HOST resolves to IP for this server's dials, which reach the loopback PORT.
                case "resolve" -> {
                    OutboundFixture.routeResolved(words[1], InetAddress.ofLiteral(words[2]),
                        Integer.parseInt(words[3]));
                    yield "ok";
                }
                // "outside-item EVENT KEY": "item <title>|<body>" of the administrator's inbox item of the event about
                // the outside target KEY, in English; "item none" while none was told.
                case "outside-item" -> {
                    Row item = Models.get(NotificationInboxModel.class).find().noCache()
                        .where(NotificationInboxModel.REPEAT_KEY.eq(words[1] + ":"
                            + Alerts.about(SiteOutageModel.MODEL_ID, words[2]))).first();
                    yield item == null ? "item none" : "item " + item.get(NotificationInboxModel.TITLE) + "|"
                        + item.get(NotificationInboxModel.BODY);
                }
                // "order-app NAME ORDER WAIT" deploys an app on the fake runtime of Kuifje's own host with that start
                // order and wait in seconds ("-" for none), so it runs: "app <id> <handle>".
                case "order-app" -> {
                    Map<String, Object> settings = new LinkedHashMap<>(Map.of("image", "fake/image"));
                    settings.put(StartOrder.ORDER, "-".equals(words[2]) ? null : Integer.parseInt(words[2]));
                    settings.put(StartOrder.WAIT, "-".equals(words[3]) ? null : Integer.parseInt(words[3]));
                    Row app = Models.get(InstanceModel.class).createEmptyRow();
                    app.set(InstanceModel.NAME, words[1]);
                    app.set(InstanceModel.KIND, FakeNativeDaemons.nativeKind().toString());
                    app.set(InstanceModel.SETTINGS, settings);
                    app.set(InstanceModel.HOST_ID, fakeHost());
                    Models.get(InstanceModel.class).save(app);
                    int id = app.get(InstanceModel.ID);
                    new InstanceService().deploy(id);
                    yield "app " + id + " " + FakeNativeDaemons.handleOf(id);
                }
                // "server-down": Kuifje's own fake host went down and came back, every workload on it stopped.
                case "server-down" -> {
                    FakeNativeDaemons.serverWentDown(fakeHost());
                    yield "ok";
                }
                // "sweep": the status sweep a start fires first: "swept <records>".
                case "sweep" -> "swept " + new InstanceStatusReconciler().sweep().size();
                // "starts": "starts <handles>" the fake runtime started here since the host last went down.
                case "starts" -> "starts " + String.join(",", FakeNativeDaemons.STARTS);
                // "daemon": "daemon <state>" of what the fake host holds (FakeNativeDaemons.stateOf).
                case "daemon" -> "daemon " + FakeNativeDaemons.stateOf(fakeHost());
                // "daemon-restore STATE": the fake host holds what a daemon that outlived the last process held.
                case "daemon-restore" -> {
                    FakeNativeDaemons.restore(fakeHost(), words.length > 1 ? words[1] : "");
                    yield "ok";
                }
                // "background-idle": "background-idle <whether the background work ended within fifty seconds>".
                case "background-idle" -> "background-idle "
                    + HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(50));
                // "statuses ID...": "statuses <status of each app here>", space-separated in the asked order.
                case "statuses" -> {
                    List<String> statuses = new ArrayList<>();
                    for (int index = 1; index < words.length; index++) {
                        Row app = Models.get(InstanceModel.class).find().noCache()
                            .where(InstanceModel.ID.eq(Integer.parseInt(words[index]))).first();
                        statuses.add(app == null ? "none" : String.valueOf((Object) app.get(InstanceModel.STATUS)));
                    }
                    yield "statuses " + String.join(" ", statuses);
                }
                // "private-names ORIGIN LABEL" makes a real zone here carrying the private names: "ending <ending>".
                case "private-names" -> {
                    PrivateNamesWorld.realZone(words[1], words[2]);
                    yield "ending " + PrivateNames.ending();
                }
                // "own-network NAME MEMBER" makes a network here with one app: "named <full name> <address>".
                case "own-network" -> "named " + PrivateNamesWorld.network(words[1], words[2]);
                // "vpn-connect PORT" saves this server's VPN connection to the FakeNetbird answering in plain HTTP on
                // the loopback PORT, reached through a TLS relay of its own: "saved <words>".
                case "vpn-connect" -> "saved " + vpnConnect(Integer.parseInt(words[1]));
                // "vpn-poll" runs this server's poll of the VPN: "devices <name=address,...>".
                case "vpn-poll" -> {
                    VpnDeviceNames.poll();
                    yield "devices " + String.join(",", PrivateNamesWorld.deviceNames());
                }
                // "vpn-listen PORT" makes this server a device on its loopback, answering on PORT: "listens <where>".
                case "vpn-listen" -> {
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.VPN_INTERFACE, "lo");
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.INSIDE_DNS_PORT,
                        Integer.parseInt(words[1]));
                    VpnDnsListener.follow();
                    yield "listens " + VpnDnsListener.answersOn();
                }
                // "drop-zone ORIGIN" deletes this server's zone of that origin, as its page's delete does: "dropped".
                case "drop-zone" -> {
                    Row zone = Models.get(DnsZoneModel.class).findByOrigin(words[1]);
                    if (zone != null) {
                        Models.get(DnsZoneModel.class).delete(zone);
                        DnsZoneStore.INSTANCE.reload();
                    }
                    yield "dropped";
                }
                // "dns-peer NAME KEY SECRET PORT" knows a primary by its transfer key, transferring from the loopback
                // PORT: "peer <id>".
                case "dns-peer" -> {
                    Row peer = Models.get(DnsPeerModel.class).createEmptyRow();
                    peer.set(DnsPeerModel.NAME, words[1]);
                    peer.set(DnsPeerModel.PEER_TYPE, DnsPeerModel.TYPE_NAMESERVER);
                    peer.set(DnsPeerModel.TSIG_KEY_NAME, words[2]);
                    peer.set(DnsPeerModel.TSIG_ALGORITHM, "hmac-sha256");
                    peer.set(DnsPeerModel.TSIG_SECRET, words[3]);
                    peer.set(DnsPeerModel.TRANSFER_HOST, "127.0.0.1");
                    peer.set(DnsPeerModel.TRANSFER_PORT, Integer.parseInt(words[4]));
                    peer.set(DnsPeerModel.ENABLED, true);
                    Models.get(DnsPeerModel.class).save(peer);
                    yield "peer " + peer.get(DnsPeerModel.ID);
                }
                // "replica ORIGIN" pulls this server's copy of the zone now: "replica <pulled> <its private names>".
                case "replica" -> {
                    Row zone = Models.get(DnsZoneModel.class).findByOrigin(words[1]);
                    yield zone == null ? "replica none" : "replica " + SecondaryZoneService.pullNow(
                        zone.get(DnsZoneModel.ID)) + " " + zone.get(DnsZoneModel.PRIVATE_NAMES);
                }
                // "dig NAME TYPE SIDE" asks one side of this server's store: "dig <RCODE> <answers>".
                case "dig" -> {
                    try {
                        yield "dig " + PrivateNamesWorld.dig(words[1], words[2], words[3]);
                    } catch (Exception failed) {
                        throw new IllegalStateException(failed);
                    }
                }
                // "acme DIRECTORY": this server orders from the ACME directory at DIRECTORY, Let's Encrypt on, a DNS-01
                // order waiting no propagation time: "ok".
                case "acme" -> {
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, true);
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, words[1]);
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL, "acme-test@example.com");
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_PROPAGATION_SECONDS, 0);
                    yield "ok";
                }
                // "hand-cert ID NAME FOLDER": an administrator hands the certificate for NAME to app ID in FOLDER, as
                // app_certificate does: "handed <certificate> ordering <true|false>", or "refused <words>".
                case "hand-cert" -> {
                    CertificateHandOverOperations.HandedOver handed = OperationPipeline.invoke(OperationRequest.of(
                            CertificateHandOverOperations.HAND_OVER, CmsPlacementSurface.ADMIN_ACTION)
                        .caller(TenantConduits.operator())
                        .subjects(List.of(Models.get(InstanceModel.class).findById(Integer.parseInt(words[1]))))
                        .form(Map.of("name", words[2], "folder", words[3]))).value();
                    yield "handed " + handed.certificate() + " ordering " + handed.ordering();
                }
                // "hand-state ID FOLDER": "hand-state <certificate id, or none> <written> <its failure, or ->" of the
                // hand-over of app ID in FOLDER; "hand-state gone" for none.
                case "hand-state" -> {
                    Row handOver = Models.get(CertificateHandOverModel.class).findAt(Integer.parseInt(words[1]),
                        words[2]);
                    yield handOver == null ? "hand-state gone" : "hand-state "
                        + Objects.requireNonNullElse(handOver.get(CertificateHandOverModel.CERTIFICATE_ID), "none")
                        + " " + (handOver.get(CertificateHandOverModel.WRITTEN_AT) != null) + " "
                        + Objects.requireNonNullElse(handOver.get(CertificateHandOverModel.RENEWAL_ERROR), "-");
                }
                // "app-file ID PATH": "app-file <hash of what app ID's workload holds at PATH> <whether it is a
                // certificate chain>", or "app-file none".
                case "app-file" -> {
                    String held = FakeNativeDaemons.stagedFile(fakeHost(), Integer.parseInt(words[1]), words[2]);
                    yield held == null ? "app-file none" : "app-file " + Integer.toHexString(held.hashCode()) + " "
                        + held.startsWith("-----BEGIN CERTIFICATE-----");
                }
                // "renew-cert NAME": the certificate of NAME renews now as the renewal sweep renews it: "renewed
                // <whether it was issued>".
                case "renew-cert" -> {
                    Row certificate = Models.get(CertificateModel.class).find().noCache()
                        .where(CertificateModel.DOMAIN_NAMES_TEXT.eq(words[1])).first();
                    yield "renewed " + ServerMain.getProxyServer().getAcmeService().renewCertificate(
                        Objects.requireNonNull(certificate, "a certificate of " + words[1]),
                        Models.get(CertificateModel.class));
                }
                // "speed-stand-in ARCHIVE DATA": this server measures with the stand-in program packed at ARCHIVE
                // (SpeedStandIn), scored against its reference, in the data folder DATA: "host <its own record's id>".
                case "speed-stand-in" -> {
                    try {
                        SpeedProgram.SOURCE.install(SpeedStandIn.source(Path.of(words[1])));
                    } catch (IOException unread) {
                        throw new UncheckedIOException(unread);
                    }
                    SpeedResults.REFERENCE.install(() -> ReferenceTable.Lookup.of(SpeedStandIn.reference()));
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, words[2]);
                    yield "host " + HostModel.localHostId();
                }
                // "ssh-key ACCOUNT FINGERPRINT": its own machine last said this one key and no sign-in is known: "ok".
                case "ssh-key" -> {
                    String at = Now.instant().toString();
                    ServerRecords.change(HostModel.localHostId(), record -> HostPreflight.recordKeyed(record,
                        Map.of("ssh_keys", Map.of("asked", at, "read", at, "keys", List.of(Map.of("account", words[1],
                            "key", words[2], "type", "ED25519", "changed", at, "seen", at)))), Now.instant()));
                    yield "ok";
                }
                // "ssh-recording STANDING": its recorder stands so, as its minute says it: "ok".
                case "ssh-recording" -> {
                    KernelRecords.stands(Objects.requireNonNull(SshRecording.Standing.of(words[1])));
                    yield "ok";
                }
                // "ssh-sign-in FOLDER SESSION ADDRESS": root signs in, by its log and by the kernel's records: "ok".
                case "ssh-sign-in" -> {
                    kernel = new KernelRecords(Path.of(words[1]), Now.instant());
                    kernel.signIn(Long.parseLong(words[2]), "root", words[3]);
                    yield "ok";
                }
                // "ssh-run SESSION WORD...": that sign-in starts a program: "ok".
                case "ssh-run" -> {
                    kernel.write(kernel.run(Long.parseLong(words[1]), Arrays.copyOfRange(words, 2, words.length)));
                    kernel.follow();
                    yield "ok";
                }
                // "ssh-hand-over": hands over what is not yet, and answers once that was tried: "ok".
                case "ssh-hand-over" -> {
                    SshRecordLink.INSTANCE.handOver();
                    yield "ok";
                }
                case "ssh-sent-while-kept" -> {
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SSH_RECORDING_SENT_WHILE_KEPT, true);
                    yield "ok";
                }
                // "speed-runs": its own machine's runs, newest first: "runs <outcome>/<reason>,...".
                case "speed-runs" -> {
                    Row local = Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
                    List<String> runs = new ArrayList<>();
                    for (Row run : SpeedRuns.runsOf(SpeedRuns.machineOf(local), 100)) {
                        runs.add(run.get(SpeedRunModel.OUTCOME) + "/" + run.get(SpeedRunModel.REASON));
                    }
                    yield "runs " + String.join(",", runs);
                }
                // "speed-pid": "pid <id>" once the running program of its own machine said its process, else "pid
                // none".
                case "speed-pid" -> {
                    Row local = Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
                    Row running = SpeedRuns.running(SpeedRuns.machineOf(local));
                    Row whole = running == null ? null
                        : Models.get(SpeedRunModel.class).findById(running.get(SpeedRunModel.ID));
                    yield "pid " + (whole == null || whole.get(SpeedRunModel.PID) == null ? "none"
                        : whole.get(SpeedRunModel.PID));
                }
                // "speed-older read|surface|off": from "read", this server tells and answers nothing of speed as the
                // build before speed's read did (5cfbf710c: carried reads served, this read declared nowhere, so its
                // carried read answers CarriedReads' own refusal of an undeclared read); from "surface", as a build
                // before carried reads did (no zenit:read surface: the call answers 404 unknown call); its state kind
                // is not declared in either: "ok".
                case "speed-older" -> {
                    ClusterCalls.WITHHELD.remove(CarriedReads.SURFACE);
                    if ("off".equals(words[1])) {
                        SpeedStates.declare();
                        SpeedHeld.init();
                    } else {
                        SharedStates.withdraw(SpeedStates.KIND);
                        if ("surface".equals(words[1])) {
                            ClusterCalls.WITHHELD.add(CarriedReads.SURFACE);
                        } else {
                            CarriedReads.declare(SpeedHeld.READ, HostModel.class, (subject, asked, after, limit,
                                                                                   person) -> {
                                throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND,
                                    "This read is not served for another install");
                            });
                        }
                    }
                    yield "ok";
                }
                // "speed-lie more|stuck|huge|weekly|facts": from now on this server answers its master's speed read
                // as a broken or hostile build might: "more" says there is more for ever with no rows, "stuck" gives
                // the same cursor again, "huge" one page of 10000 runs, "weekly" a weekday of 9 and an hour of 40,
                // "facts" a fact of the wrong kind, an unknown fact and two runs of an unknown outcome; "speed-older
                // off" ends it: "ok".
                case "speed-lie" -> {
                    String mode = words[1];
                    AtomicInteger pages = new AtomicInteger();
                    CarriedReads.declare(SpeedHeld.READ, HostModel.class, (subject, asked, after, limit, person) -> {
                        Map<String, Object> machine = new LinkedHashMap<>();
                        machine.put("kind", "machine");
                        machine.put("name", "Kuifje");
                        machine.put("weekly", null);
                        machine.put("facts", Map.of());
                        List<Map<String, Object>> rows = new ArrayList<>();
                        String next = null;
                        switch (mode) {
                            case "more" -> next = String.valueOf(pages.incrementAndGet());
                            case "stuck" -> next = "1";
                            case "huge" -> {
                                for (int at = 0; at < 10_000; at++) {
                                    rows.add(Map.of("kind", "run", "id", at, "startedAt", Now.instant().toString(),
                                        "outcome", "measured"));
                                }
                            }
                            case "weekly" -> {
                                machine.put("weekly", Map.of("weekday", 9, "hour", 40, "minute", 0));
                                rows.add(machine);
                            }
                            case "facts" -> {
                                machine.put("facts", Map.of("processor.model", "Lying CPU", "processor.threads", "four",
                                    "no.such.fact", "anything"));
                                rows.add(machine);
                                for (int at = 1; at <= 2; at++) {
                                    rows.add(Map.of("kind", "run", "id", at, "startedAt", Now.instant().toString(),
                                        "outcome", "no-such-outcome", "trigger", "person"));
                                }
                            }
                            default -> throw new IllegalArgumentException("no lie " + mode);
                        }
                        return new CarriedReads.Page(rows, next);
                    });
                    yield "ok";
                }
                default -> "unknown " + command;
            };
        }

        /** Saves this server's VPN connection to a FakeNetbird's plain port, over a TLS relay to its address. */
        private static @NonNull String vpnConnect(int plainPort) {
            try {
                TlsRelay vpnRelay = TlsRelay.open();
                OutboundTlsStub vpnStub = OutboundFixture.routeTls(FakeNetbird.HOST, vpnRelay.port());
                vpnRelay.start(vpnStub.serverContext(), plainPort);
            } catch (IOException failed) {
                throw new UncheckedIOException(failed);
            }
            return VpnConnections.save(FakeNetbird.ADDRESS, Secret.of(FakeNetbird.TOKEN), null, null)
                .tryResolve(LocaleChain.ofTags("en"), MessageResolvers.getDefault());
        }

        /** @return how many rows of the model here have no code, and how many it holds, read at one moment */
        private static int @NonNull [] uncodedOf(@NonNull Model model) {
            List<String> keys = new ArrayList<>();
            int[] coded = {0};
            model.getResolvedDatasource().withTransaction(transaction -> {
                for (Row row : model.find().noCache().withTrashed().all()) {
                    keys.add(String.valueOf((Object) row.get(model.getPrimaryKeyField().getName())));
                }
                coded[0] = RecordCodes.codesUnjudged(model.getModelId(), keys).size();
            });
            return new int[] {keys.size() - coded[0], keys.size()};
        }

        /** @return whether the condition held within ten seconds */
        private static boolean waited(@NonNull BooleanSupplier condition) {
            try {
                Poll.until("a condition of the journey", Duration.ofSeconds(10), condition);
                return true;
            } catch (AssertionError late) {
                return false;
            }
        }


        /** @return the id of Kuifje's own host of the fake runtime, admitted on first use */
        private static int fakeHost() {
            FakeNativeDaemons.register();
            Row host = Models.get(HostModel.class).findByName(FAKE_HOST);
            return host != null ? host.get(HostModel.ID) : HostFixtures.admittedIncusHost(FAKE_HOST);
        }

        /**
         * @param game         whether it is a service publishing one game port
         * @param updateScript the update script it declares, null for none
         * @return the id of a new approved template of the fake runtime's kind
         */
        private static int fakeTemplate(@NonNull String name, boolean game, @Nullable String updateScript) {
            fakeHost();
            Row template = Models.get(InstanceTemplateModel.class).createEmptyRow();
            template.set(InstanceTemplateModel.NAME, name);
            template.set(InstanceTemplateModel.KIND, FakeNativeDaemons.nativeKind().toString());
            Map<String, Object> settings = new LinkedHashMap<>(Map.of("image", "fake/image"));
            if (game) {
                settings.put(PublishedPort.FIELD, new LinkedHashMap<>(Map.of("game", "25565/tcp")));
            }
            template.set(InstanceTemplateModel.SETTINGS, settings);
            template.set(InstanceTemplateModel.UPDATE_SCRIPT, updateScript);
            template.set(InstanceTemplateModel.APPROVED_AT, Now.instant());
            Models.get(InstanceTemplateModel.class).save(template);
            return template.get(InstanceTemplateModel.ID);
        }

        /**
         * Deploys an app on the fake runtime of Kuifje's own host, so it runs.
         *
         * @param template the template it was made from, null for none
         * @return the answer naming the app's id and code, as "fake-app" answers
         */
        private static @NonNull String fakeApp(@NonNull String name, @Nullable Integer template) {
            int hostId = fakeHost();
            Row app = Models.get(InstanceModel.class).createEmptyRow();
            app.set(InstanceModel.NAME, name);
            app.set(InstanceModel.KIND, FakeNativeDaemons.nativeKind().toString());
            app.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/image")));
            app.set(InstanceModel.HOST_ID, hostId);
            app.set(InstanceModel.TEMPLATE_ID, template);
            Models.get(InstanceModel.class).save(app);
            int id = app.get(InstanceModel.ID);
            new InstanceService().deploy(id);
            return "app " + id + " " + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(id));
        }

        /** @return a stored Let's Encrypt certificate of {@code domains}, expiring in thirty days */
        private static @NonNull Row certificate(@NonNull String name, @NonNull String domains, @NonNull String status,
                                                int errors) {
            Row cert = Models.get(CertificateModel.class).createEmptyRow();
            cert.set(CertificateModel.NICE_NAME, name);
            cert.set(CertificateModel.DOMAIN_NAMES_TEXT, domains);
            cert.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_LETSENCRYPT);
            cert.set(CertificateModel.STATUS, status);
            cert.set(CertificateModel.ERROR_COUNT, errors);
            cert.set(CertificateModel.AUTO_RENEW, true);
            cert.set(CertificateModel.EXPIRES_ON, Now.instant().plus(Duration.ofDays(30)));
            Models.get(CertificateModel.class).save(cert);
            return cert;
        }

        /** @return every linked server as {@code name|role|state|failure|pinned token}, joined by semicolons */
        private static @NonNull String rows() {
            List<String> rows = new ArrayList<>();
            for (Row row : LinkedServers.all()) {
                LinkFailure failure = LinkFailure.byToken(row.get(LinkedServerModel.LAST_FAILURE));
                rows.add(row.get(LinkedServerModel.NAME) + "|" + row.get(LinkedServerModel.ROLE) + "|"
                    + LinkState.of(row).token() + "|"
                    + (failure == null ? "-" : failure.token()) + "|" + row.get(LinkedServerModel.REMOTE_TOKEN));
            }
            return "rows " + (rows.isEmpty() ? "-" : String.join(";", rows));
        }

        private static @NonNull String words(@NonNull Violations refused) {
            List<String> words = new ArrayList<>();
            for (Violation violation : refused) {
                words.add(violation.message().tryResolve(LocaleChain.ofTags("en"), MessageResolvers.getDefault()));
            }
            return String.join(" / ", words);
        }

        private static void answer(@NonNull String line) {
            System.out.println(MARK + line.replace('\n', ' '));
            System.out.flush();
        }

        /** The fake Docker daemon the apps of releases run on in this process, made at its first use. */
        private static @Nullable FakeApps images;

        private static synchronized @NonNull FakeApps imageApps() {
            try {
                if (images == null) {
                    images = FakeApps.install((SqlDatasource) Models.get(InstanceModel.class).getResolvedDatasource());
                }
                return images;
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        }

        private static @NonNull Identifier model(@NonNull String id) {
            return Objects.requireNonNull(Identifier.tryParse(id), "a model id");
        }

        /** @return the key of the newest run of the schedule the task runtime's run model holds, null for none */
        private static @Nullable String newestRun(@NonNull TaskService service, @Nullable Long scheduleId) {
            Row run = service.historyModel().find().noCache().withTrashed()
                .where(SystemTaskHistoryModel.SYSTEM_TASK_ID.eq(scheduleId))
                .orderBy(service.historyModel().getPrimaryKeyField(), SortOrder.DESC).first();
            return run == null ? null
                : String.valueOf((Object) run.get(service.historyModel().getPrimaryKeyField().getName()));
        }

        /** @return a loopback port nothing listens on */
        private static int closedPort() {
            try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                return socket.getLocalPort();
            } catch (IOException failed) {
                throw new IllegalStateException(failed);
            }
        }
    }
}
