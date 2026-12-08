package be.elevenways.hohenheim.server.task;
import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusKernelIsolation;
import be.elevenways.hohenheim.server.incus.IncusTransport;
import be.elevenways.hohenheim.server.incus.IncusWebSocket;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.hohenheim.server.util.Http11;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * Isolation is a SECURITY BOUNDARY, so a sweep that cannot confirm it -- or that had to cut
 * a workload off to keep one -- must reach an operator, not a log file.
 *
 * AIDEV-NOTE: both sweeps used to report every one of those states through Blast.log and
 * nothing else: no throw (so the run recorded COMPLETED and AttentionCollector.failedTasks
 * structurally could not fire), no Alerts reference, no isolation collector and no isolation
 * notification event. This class pins the operator-reachable artifact, not the log line;
 * asserting on log output here would be re-asserting the defect.
 */
class IsolationVisibilityTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String HOST = "daystrom";
    private static final String HANDLE = "hoh-instance-7";
    private static final String LIVE_TAP = "tapc97b9701";

    private static HttpServer receiver;
    private static OutboundFixture destination;
    private static SystemTaskHistoryModel registeredHistory;
    private static final AtomicInteger DELIVERIES = new AtomicInteger();

    @BeforeAll
    static void setUp() throws Exception {

        receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/", exchange -> {
            DELIVERIES.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        receiver.start();
        // Webhooks refuse loopback destinations under every policy: the fixture resolves a public-looking host to the
        // stub, as a real destination would be reached.
        destination = OutboundFixture.route("isolation-watch.example.test", receiver.getAddress().getPort());

        // Inline delivery, the CertExpiryAlertTest shape: the receiver's count is settled
        // by the time publish() returns, so no polling and no sleeping.
        Notifications.install(new NotificationDispatcher(Map.of(
            DeliveryChannel.WEBHOOK, List.of(TransportTypes.create("webhook://default", DsnOrigin.OPERATOR))), 1, true));

        NotificationChannelModel channels = Models.get(NotificationChannelModel.class);
        Row channel = channels.createEmptyRow();
        channel.set(NotificationChannelModel.NAME, "isolation-watch");
        channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_WEBHOOK);
        channel.set(NotificationChannelModel.FORMAT, NotificationChannelModel.FORMAT_GENERIC);
        channel.set(NotificationChannelModel.URL,
            "http://" + destination.host() + ":" + receiver.getAddress().getPort() + "/hook");
        // Subscribed to the isolation event ONLY: a channel that receives this because it
        // subscribes to everything would prove nothing about the event's existence.
        channel.set(NotificationChannelModel.EVENTS,
            List.of(NotificationEvents.WORKLOAD_ISOLATION.token()));
        channels.save(channel);
    }

    @AfterAll
    static void tearDown() throws Exception {
        Notifications.install(null);
        if (destination != null) {
            destination.close();
        }
        if (receiver != null) {
            receiver.stop(0);
        }
        IsolationFindings.forgetTransitionStateForTest(null);
        if (registeredHistory != null) {
            Models.unregisterInstance(registeredHistory);
            registeredHistory = null;
        }
    }

    @Test
    void anUnconfirmedOrContainedHostReachesAnOperatorAndNotJustTheLog() {
        IsolationFindings.forgetTransitionStateForTest(null);
        DELIVERIES.set(0);

        // 1. A clean sweep says nothing and fails nothing. A collector that always fires is
        //    the same defect as one that never does.
        assertThatCode(() -> VerifyWorkloadIsolation.report(List.of(
                new VerifyWorkloadIsolation.HostOutcome(HOST, true, List.of("site-a"),
                    List.of(), List.of(), List.of()))).publish())
            .as("step 1: a fully enforced host must not fail the run")
            .doesNotThrowAnyException();
        assertThat(DELIVERIES.get()).as("step 1: and must not alert").isZero();

        // 2. "This host's workloads' isolation is UNCONFIRMED" -- enforcement is off while
        //    workloads run. It FAILS the run (which is what puts it on the dashboard) and
        //    it reaches a person the first time.
        VerifyWorkloadIsolation task = new VerifyWorkloadIsolation();
        IsolationFindings.IsolationUnresolved unconfirmed = catchThrowableOfType(
            IsolationFindings.IsolationUnresolved.class,
            () -> VerifyWorkloadIsolation.report(List.of(
                new VerifyWorkloadIsolation.HostOutcome(HOST, false, List.of(), List.of(),
                    List.of(), List.of("per-workload enforcement is off"), IsolationFindings.enforcementOff(2))))
                .publish(new DefaultTaskContext(task)));
        assertThat(unconfirmed).as("step 2: an unconfirmed host must fail the task run").isNotNull();
        assertThat(DELIVERIES.get())
            .as("step 2: and must notify an operator, not only the log")
            .isEqualTo(1);
        // The failure the dashboard shows is worded; the machine reading keeps its token beside it, on the exception
        // and in the run's own reports.
        assertThat(unconfirmed.getMessage()).as("step 2: the shown failure is a sentence")
            .isEqualTo("Could not confirm that what runs on " + HOST + " is kept apart: per-app firewall rules are "
                + "switched off there, so its 2 app networks can be neither checked nor repaired")
            .doesNotContain("UNCONFIRMED");
        assertThat(unconfirmed.findings()).as("step 2: the raw finding keeps its token")
            .containsExactly(HOST + ": isolation UNCONFIRMED: per-workload enforcement is off");
        assertThat(task.getReports()).as("step 2: and lands in the run's reports, a field of its own")
            .containsExactly(HOST + ": isolation UNCONFIRMED: per-workload enforcement is off");

        // 3. The same unresolved state on the next five-minute tick still fails the run --
        //    the dashboard item must not disappear -- but does NOT re-notify. 288 identical
        //    messages a day is how a channel stops being read.
        assertThatThrownBy(() -> VerifyWorkloadIsolation.report(List.of(
                new VerifyWorkloadIsolation.HostOutcome(HOST, false, List.of(), List.of(),
                    List.of(), List.of("per-workload enforcement is off")))).publish())
            .as("step 3: an unresolved state keeps failing the run")
            .isInstanceOf(IsolationFindings.IsolationUnresolved.class);
        assertThat(DELIVERIES.get())
            .as("step 3: but a persistent state alerts on the transition only")
            .isEqualTo(1);

        // 4. CONTAINMENT is the sharp end: a tenant just lost availability so its
        //    neighbours would keep their boundary. That alerts every single run.
        IsolationFindings.IsolationUnresolved contained = catchThrowableOfType(
            IsolationFindings.IsolationUnresolved.class,
            () -> VerifyWorkloadIsolation.report(List.of(
                new VerifyWorkloadIsolation.HostOutcome(HOST, true, List.of(), List.of(),
                    List.of("stopped instance " + HANDLE),
                    List.of("containment failed: daemon refused")))).publish());
        assertThat(contained).as("step 4: a contained workload must fail the run").isNotNull();
        assertThat(contained.findings()).as("step 4: naming the workload in the raw reading")
            .containsExactly(HOST + ": stopped instance " + HANDLE, HOST + ": containment failed: daemon refused");
        assertThat(contained.getMessage()).as("step 4: and saying what happened in words")
            .isEqualTo("1 app on " + HOST + " was stopped or cut off because its isolation could not be "
                + "repaired. The isolation of 1 app on " + HOST + " could not be checked or repaired");
        assertThat(DELIVERIES.get())
            .as("step 4: and must always notify")
            .isEqualTo(2);
        assertThatThrownBy(() -> VerifyWorkloadIsolation.report(List.of(
                new VerifyWorkloadIsolation.HostOutcome(HOST, true, List.of(), List.of(),
                    List.of("stopped instance " + HANDLE), List.of()))).publish())
            .isInstanceOf(IsolationFindings.IsolationUnresolved.class);
        assertThat(DELIVERIES.get())
            .as("step 4: containment is never damped")
            .isEqualTo(3);

        // 5. The Incus sweep is the same mechanism, so its findings publish identically.
        IsolationFindings.forgetTransitionStateForTest(null);
        assertThatThrownBy(() -> VerifyIncusIsolation.report(List.of(
                new VerifyIncusIsolation.HostOutcome(HOST, true, List.of(), List.of(),
                    List.of(HANDLE), List.of()))).publish())
            .as("step 5: the Incus tier must publish through the same lane")
            .isInstanceOf(IsolationFindings.IsolationUnresolved.class);
        assertThat(DELIVERIES.get()).as("step 5: and reach the same channel").isEqualTo(4);

        // 6. The dashboard half: a failed run of either sweep becomes an attention item.
        //    This is the projection the executor's throw is FOR -- before it, the task
        //    always recorded success, so this collector could never see it.
        registerTaskHistoryIfAbsent();
        recordFailedRun(VerifyWorkloadIsolation.ID.toString());
        List<AttentionItem> items = new ArrayList<>();
        AttentionCollector.failedTasks(items);
        assertThat(items)
            .as("step 6: the failed isolation sweep must reach the dashboard")
            .anySatisfy(item -> assertThat(item.title().args().get("task"))
                .as("step 6: named by the task's worded label, never its id")
                .isEqualTo(new VerifyWorkloadIsolation().label()));
    }

    /**
     * The daemon losing an interface NAME is not the same as a host refusing to answer, and
     * conflating them let a running guest keep connectivity while the sweep declined to
     * judge it -- no repair, no stop, and no way to tell the two apart.
     */
    @Test
    void aWorkloadWhoseInterfaceTheDaemonCannotNameIsRepairedThenContained() throws Exception {
        // 1. No live interface for a running workload is its OWN signal, not a generic
        //    unreadable-kernel IOException.
        FakeDaemon nameless = new FakeDaemon(null);
        IncusKernelIsolation blind = new IncusKernelIsolation(nameless, enforcingKernel());
        assertThatThrownBy(() -> blind.inspect(HANDLE))
            .as("step 1: an unnameable interface must be distinguishable by TYPE")
            .isInstanceOf(IncusKernelIsolation.NoLiveInterface.class);

        // 2. An unreadable KERNEL stays what it always was: a plain IOException, and never
        //    the new signal. The host-level "refusing to answer is not evidence of a leak"
        //    rule must survive this change untouched.
        IncusKernelIsolation unreadable = new IncusKernelIsolation(
            new FakeDaemon(LIVE_TAP), (args, stdin) -> new NftRunner.Result(1, "", "boom"));
        assertThatThrownBy(() -> unreadable.inspect(HANDLE))
            .as("step 2: an unreadable kernel must NOT become the new signal")
            .isInstanceOf(IOException.class)
            .isNotInstanceOf(IncusKernelIsolation.NoLiveInterface.class);

        // 3. REPAIR: the missing name is a divergence, so enforce() reloads the device --
        //    which is exactly what rebuilds the daemon's NIC accounting -- and returns
        //    clean. Before the fix nothing was reloaded and nothing was stopped.
        FakeDaemon healing = new FakeDaemon(null);
        healing.tapAfterReload = LIVE_TAP;
        assertThatCode(() -> new IncusKernelIsolation(healing, enforcingKernel()).enforce(HANDLE))
            .as("step 3: a reload that restores the interface is a repair")
            .doesNotThrowAnyException();
        assertThat(healing.reloads)
            .as("step 3: and the repair must actually have been attempted")
            .isEqualTo(1);

        // 4. CONTAIN: a workload the daemon still cannot name after its own reload is
        //    refused, which is the signal VerifyIncusIsolation stops it on.
        FakeDaemon stubborn = new FakeDaemon(null);
        assertThatThrownBy(() -> new IncusKernelIsolation(stubborn, enforcingKernel())
                .enforce(HANDLE))
            .as("step 4: an unnameable workload must be refused, not skipped")
            .isInstanceOf(IOException.class);
        assertThat(stubborn.reloads)
            .as("step 4: and only after the repair was tried")
            .isEqualTo(1);
    }

    // === helpers ==========================================================

    /** A kernel whose ruleset isolates {@link #LIVE_TAP} correctly. */
    private static NftRunner enforcingKernel() {
        StringBuilder ruleset = new StringBuilder("table bridge incus {\n  chain fwd {\n");
        for (String range : List.of("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
                "169.254.0.0/16")) {
            ruleset.append("    iifname \"").append(LIVE_TAP).append("\" ip daddr ")
                .append(range).append(" drop\n");
        }
        for (String range : List.of("fc00::/7", "fe80::/10")) {
            ruleset.append("    iifname \"").append(LIVE_TAP).append("\" ip6 daddr ")
                .append(range).append(" drop\n");
        }
        ruleset.append("  }\n}\n");
        return (args, stdin) -> new NftRunner.Result(0, ruleset.toString(), "");
    }

    /**
     * An Incus daemon that runs one workload with one NIC, whose host interface name it
     * may or may not currently know.
     */
    private static final class FakeDaemon extends IncusClient {

        private String tap;
        private String tapAfterReload;
        private int reloads;

        private FakeDaemon(String tap) {
            super(new UnusedTransport());
            this.tap = tap;
        }

        @Override
        public Map<String, Object> instance(String name) {
            Map<String, Object> nic = new LinkedHashMap<>();
            nic.put("type", "nic");
            Map<String, Object> devices = new LinkedHashMap<>();
            devices.put("eth0", nic);
            Map<String, Object> config = new LinkedHashMap<>();
            if (this.tap != null) {
                config.put("volatile.eth0.host_name", this.tap);
            }
            Map<String, Object> instance = new LinkedHashMap<>();
            instance.put("devices", devices);
            instance.put("config", config);
            return instance;
        }

        /**
         * THE definition write every re-apply goes through (IncusClient.editInstance), answered in Java: the edit is
         * applied to the definition as read and the reload counted.
         */
        @Override
        public void editInstance(String name, DefinitionEdit edit, FailedWrite failedWrite) throws IOException {
            Map<String, Object> instance = instance(name);
            @SuppressWarnings("unchecked")
            Map<String, Object> devices = (Map<String, Object>) instance.get("devices");
            @SuppressWarnings("unchecked")
            Map<String, Object> config = (Map<String, Object>) instance.get("config");
            edit.apply(config, devices);
            this.reloads++;
            if (this.tapAfterReload != null) {
                this.tap = this.tapAfterReload;
            }
        }
    }

    /** The wire this fake never uses: it answers in Java, above the transport. */
    private static final class UnusedTransport implements IncusTransport {

        @Override
        public Http11.Raw exchange(String method, String pathAndQuery, String jsonBody,
                                   long timeoutMs) {
            throw new UnsupportedOperationException("the fake daemon answers in Java");
        }

        @Override
        public Http11.Raw exchangeUpload(String method, String pathAndQuery, Path bodyFile,
                                         String contentType, Map<String, String> extraHeaders,
                                         long timeoutMs) {
            throw new UnsupportedOperationException("the fake daemon answers in Java");
        }

        @Override
        public Http11.Raw exchangeDownload(String method, String pathAndQuery, Path destination,
                                           long maxBytes, long timeoutMs) {
            throw new UnsupportedOperationException("the fake daemon answers in Java");
        }

        @Override
        public IncusWebSocket openWebSocket(String pathAndQuery, long connectTimeoutMs) {
            throw new UnsupportedOperationException("the fake daemon answers in Java");
        }

        @Override
        public String describe() {
            return "fake incus daemon";
        }
    }

    /**
     * The task service is stopped in this lane, so its datasource-scoped model is not
     * registered; the InstanceAttentionTest precedent registers it by hand. Only OURS is
     * unregistered afterwards, because a stale instance would outlive the datasource the
     * next class swaps in.
     */
    private static void registerTaskHistoryIfAbsent() {
        if (Models.get(SystemTaskHistoryModel.MODEL_ID) != null) {
            return;
        }
        registeredHistory = new SystemTaskHistoryModel(Datasources.getDefault());
        Models.registerInstance(registeredHistory);
    }

    private static void recordFailedRun(String typePath) {
        SystemTaskHistoryModel history = Models.get(SystemTaskHistoryModel.class);
        Row run = history.createEmptyRow();
        run.set(SystemTaskHistoryModel.TASK_TYPE, typePath);
        run.set(SystemTaskHistoryModel.STATUS, TaskStatus.FAILED.name());
        run.set(SystemTaskHistoryModel.STARTED_AT, Now.instant());
        run.set(SystemTaskHistoryModel.ENDED_AT, Now.instant());
        run.set(SystemTaskHistoryModel.ERROR, "isolation UNCONFIRMED");
        history.save(run);
    }
}
