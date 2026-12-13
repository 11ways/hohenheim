package be.elevenways.hohenheim.server.task;
import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.cms.AttentionCollector;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusKernelIsolation;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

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

        // 3b. A second host is verified: the first still needs attention, without another notification.
        VerifyWorkloadIsolation mixed = new VerifyWorkloadIsolation();
        VerifyWorkloadIsolation.report(List.of(
            new VerifyWorkloadIsolation.HostOutcome(HOST, false, List.of(), List.of(), List.of(),
                List.of("per-workload enforcement is off")),
            new VerifyWorkloadIsolation.HostOutcome("other", true, List.of("site-b"), List.of(), List.of(), List.of())))
            .publish(new DefaultTaskContext(mixed));
        mixed.markCompleted(null);
        assertThat(mixed.getStatus()).isEqualTo(TaskStatus.PARTIAL);
        assertThat(DELIVERIES.get()).isOne();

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
        // 4b. A confirmed escalation beside a confirmed host still FAILS the run: confirmed work elsewhere makes only
        //     unconfirmed findings partial, never a contained workload.
        VerifyWorkloadIsolation escalated = new VerifyWorkloadIsolation();
        assertThatThrownBy(() -> VerifyWorkloadIsolation.report(List.of(
                new VerifyWorkloadIsolation.HostOutcome(HOST, true, List.of(), List.of(),
                    List.of("stopped instance " + HANDLE), List.of()),
                new VerifyWorkloadIsolation.HostOutcome("other", true, List.of("site-b"), List.of(), List.of(),
                    List.of()))).publish(new DefaultTaskContext(escalated)))
            .as("step 4b: THE ASSERTION, the escalation fails the run")
            .isInstanceOf(IsolationFindings.IsolationUnresolved.class);
        assertThat(DELIVERIES.get()).as("step 4b: and notifies").isEqualTo(4);

        // 5. The Incus sweep is the same mechanism, so its findings publish identically.
        IsolationFindings.forgetTransitionStateForTest(null);
        assertThatThrownBy(() -> VerifyIncusIsolation.report(List.of(
                new VerifyIncusIsolation.HostOutcome(HOST, true, List.of(), List.of(),
                    List.of(HANDLE), List.of()))).publish())
            .as("step 5: the Incus tier must publish through the same lane")
            .isInstanceOf(IsolationFindings.IsolationUnresolved.class);
        assertThat(DELIVERIES.get()).as("step 5: and reach the same channel").isEqualTo(5);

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

    /**
     * What a guest may reach of its own server is written on the bridge's input chain; a chain that cannot be read,
     * written or verified stops no guest, is an error and an alert once, by the first sweep whose report carries it
     * wherever it was met, and again only when the step that failed changes; it is tried again only after its wait,
     * a release removes, re-reads and writes back one bridge at a time, and nothing one guest throws ends the judging
     * of the others.
     */
    @Test
    void aServersInputChainInTroubleStopsNoGuestAndIsSaidOncePerBridge() {
        List<Integer> stops = new ArrayList<>();
        List<Integer> made = new ArrayList<>();
        AtomicReference<String> readWords = new AtomicReference<>("could not reach the kernel");
        Map<String, ChainServer> servers = new LinkedHashMap<>();
        // One server per way the chain fails, one whose first guest the daemon answers with a fault, and two without a
        // live guest whose extra bridge still holds a chain of this controller: one with no guest on it, one with one.
        // Only the failing servers' guests sit on a managed bridge, so the others' only findings are their own.
        for (String mode : List.of("read", "write", "verify")) {
            servers.put("chain-" + mode, chainServer("chain-" + mode, mode, "incusbr0", 2, made, readWords));
        }
        servers.put("chain-throws", chainServer("chain-throws", "write", null, 2, made, readWords));
        servers.put("chain-stale", chainServer("chain-stale", "stale", null, 0, made, readWords));
        servers.put("chain-held", chainServer("chain-held", "held", null, 0, made, readWords));
        servers.get("chain-throws").daemon().broken = servers.get("chain-throws").handles().getFirst();
        // The held server's isolation ACL is used by a guest of this controller on the extra bridge (stopped, so
        // the sweep has no live guest of it to judge).
        servers.get("chain-held").daemon().aclUser = "held-guest";
        servers.get("chain-held").daemon().aclUserBridge = IncusNetworkPolicy.extraNetwork();
        // A fresh verifier per server and sweep, as production's; a server this journey did not make (another
        // class's row) answers as one without a kernel lane.
        Function<Row, IncusKernelIsolation> verifierOf = server -> {
            ChainServer known = servers.get(String.valueOf((Object) server.get(HostModel.NAME)));
            return known != null ? known.verifier() : new IncusKernelIsolation(new FakeDaemon(null), null);
        };
        List<String> failing = List.of("chain-read", "chain-write", "chain-verify");

        try {
            // 1. THE ASSERTION: the chain's read, write and verify fail on three servers; both guests of each run on,
            //    the daemon was asked for no stop or reload, and each server says its bridge's trouble exactly once.
            Map<String, VerifyIncusIsolation.HostOutcome> first = outcomesOf(VerifyIncusIsolation.sweep(verifierOf,
                stops::add));
            assertThat(stops).as("step 1: no guest is stopped for its server's input chain").isEmpty();
            for (String host : failing) {
                VerifyIncusIsolation.HostOutcome outcome = first.get(host);
                assertThat(outcome.verifiable()).as("step 1: %s was judged", host).isTrue();
                assertThat(outcome.enforced()).as("step 1: %s's guests keep their isolation verdict", host)
                    .containsExactlyElementsOf(servers.get(host).handles());
                assertThat(outcome.stopped()).as("step 1: %s stops nothing", host).isEmpty();
                assertThat(outcome.errors()).as("step 1: %s says its bridge once for its two guests", host)
                    .filteredOn(error -> error.contains("bridge 'incusbr0'")).singleElement().asString()
                    .contains("run on");
                assertThat(servers.get(host).daemon().reloads).as("step 1: %s's guests were not reloaded", host)
                    .isZero();
            }
            // A kernel that cannot be read fails the release of the unused extra bridge too: said once, on its own.
            assertThat(first.get("chain-read").errors()).as("step 1: the unreadable kernel's release is said too")
                .hasSize(2).anySatisfy(error -> assertThat(error).contains(IncusNetworkPolicy.extraNetwork())
                    .contains("so it is not released"));
            String readTrouble = first.get("chain-read").errors().getFirst();
            assertThat(first.get("chain-read").errors().getFirst()).as("step 1: the read's own words")
                .contains("could not be read").contains("could not reach the kernel");
            assertThat(first.get("chain-write").errors().getFirst()).as("step 1: the write's own words")
                .contains("could not be written").contains("nft rejected");
            assertThat(first.get("chain-verify").errors().getFirst()).as("step 1: the verify's own words")
                .contains("could not be verified").contains("does not exist in the kernel");
            assertThat(servers.get("chain-read").calls().get()).as("step 1: the bridge was tried once for two guests")
                .isEqualTo(1);
            assertThat(alertsOf(first, failing)).as("step 1: the three troubles reach an operator in one alert")
                .isEqualTo(1);

            // 2. A guest whose daemon answer throws is said and the other guest of its server is judged; the servers
            //    after it were judged too (step 1), so nothing one guest threw ended the sweep.
            VerifyIncusIsolation.HostOutcome throwing = first.get("chain-throws");
            assertThat(throwing.errors()).as("step 2: the faulting guest is said, by name")
                .singleElement().asString()
                .startsWith(servers.get("chain-throws").handles().getFirst() + ": could not be judged");
            assertThat(throwing.enforced()).as("step 2: and its neighbour is judged")
                .containsExactly(servers.get("chain-throws").handles().get(1));

            // 3. The next sweep, before the wait passed, tries no chain again: each trouble stands as it was said, so
            //    it is carried in the run's reports and raises no second alert.
            Map<String, VerifyIncusIsolation.HostOutcome> second = outcomesOf(VerifyIncusIsolation.sweep(verifierOf,
                stops::add));
            assertThat(servers.get("chain-read").calls().get()).as("step 3: not tried again inside its wait")
                .isEqualTo(1);
            assertThat(second.get("chain-read").errors()).as("step 3: no new error").isEmpty();
            assertThat(second.get("chain-read").held()).as("step 3: the trouble is carried as it was said")
                .containsExactly(readTrouble);
            assertThat(alertsOf(second, failing)).as("step 3: and raises no second alert").isZero();
            assertThat(stops).as("step 3: and still nothing stopped").isEmpty();

            // 4. Past the wait, the next sweep tries the bridge again, once; the same words are no news.
            Duration offset = Now.offset();
            Map<String, VerifyIncusIsolation.HostOutcome> retried = sweepAt(offset.plus(Duration.ofMinutes(5)),
                verifierOf, stops);
            assertThat(servers.get("chain-read").calls().get()).as("step 4: tried again after its wait").isEqualTo(2);
            assertThat(retried.get("chain-read").held()).as("step 4: the same trouble is carried")
                .containsExactly(readTrouble);
            assertThat(alertsOf(retried, failing)).as("step 4: and raises no alert").isZero();
            assertThat(stops).as("step 4: stopping nothing").isEmpty();

            // 4b. Past the next wait the same step fails in other words: the words are shown, and that is no news.
            readWords.set("the kernel lane timed out after 12 s");
            Map<String, VerifyIncusIsolation.HostOutcome> reworded = sweepAt(offset.plus(Duration.ofMinutes(10)),
                verifierOf, stops);
            assertThat(servers.get("chain-read").calls().get()).as("step 4b: tried once more").isEqualTo(3);
            assertThat(reworded.get("chain-read").errors()).as("step 4b: new words of the same step are no error")
                .isEmpty();
            assertThat(reworded.get("chain-read").held()).as("step 4b: they are carried, in their own words")
                .singleElement().asString().contains("the kernel lane timed out after 12 s");
            assertThat(alertsOf(reworded, failing)).as("step 4b: and raise no alert").isZero();

            // 4c. Another step failing is news: the read answers now and the write is refused, one error, one alert.
            servers.get("chain-read").mode().set("write");
            Map<String, VerifyIncusIsolation.HostOutcome> changed = sweepAt(offset.plus(Duration.ofHours(3)),
                verifierOf, stops);
            assertThat(changed.get("chain-read").errors()).as("step 4c: the write's trouble is an error")
                .singleElement().asString().contains("could not be written");
            assertThat(alertsOf(changed, failing)).as("step 4c: one alert for the change").isEqualTo(1);
            assertThat(stops).as("step 4c: stopping nothing").isEmpty();

            // 5. A chain of this controller on a server where no guest of its own sits on that bridge any more, left
            //    by a release that could not run, is removed by the sweep; one a guest still sits on stays.
            assertThat(servers.get("chain-stale").deleted()).as("step 5: the stale chain is removed")
                .singleElement().asString().contains(IncusNetworkPolicy.EXTRA_NETWORK_PREFIX);
            assertThat(servers.get("chain-held").deleted()).as("step 5: the held one stays").isEmpty();

            // 6. A trouble first met at a guest's START (IncusInstanceRuntime.requireKernelIsolation, which says
            //    nothing and starts the guest) is said by the next sweep: one error, one alert; the sweep after it
            //    carries it.
            ChainServer starting = chainServer("chain-start", "read", "incusbr0", 1, made, readWords);
            servers.put("chain-start", starting);
            IncusKernelIsolation.HostInput atStart = starting.verifier()
                .enforceHostInput(starting.handles().getFirst());
            assertThat(atStart.troubles()).as("step 6: the start meets the trouble, unsaid").singleElement()
                .satisfies(trouble -> assertThat(trouble.unsaid()).isTrue());
            Map<String, VerifyIncusIsolation.HostOutcome> afterStart = outcomesOf(VerifyIncusIsolation.sweep(
                verifierOf, stops::add));
            assertThat(afterStart.get("chain-start").errors()).as("step 6: THE ASSERTION, the sweep says it")
                .filteredOn(error -> error.contains("bridge 'incusbr0'")).singleElement().asString()
                .contains("run on");
            assertThat(alertsOf(afterStart, List.of("chain-start"))).as("step 6: in one alert").isEqualTo(1);
            Map<String, VerifyIncusIsolation.HostOutcome> carried = outcomesOf(VerifyIncusIsolation.sweep(verifierOf,
                stops::add));
            assertThat(carried.get("chain-start").errors()).as("step 6: the next sweep raises no error").isEmpty();
            assertThat(carried.get("chain-start").held()).as("step 6: it carries the trouble").hasSize(1);
            assertThat(alertsOf(carried, List.of("chain-start"))).as("step 6: and no alert").isZero();
            assertThat(stops).as("step 6: and the guest runs on").isEmpty();

            // 7. A release that fails (the kernel refuses the delete) on a server without a live guest: one error,
            //    one alert; the next sweep fails the same way and says nothing again.
            servers.put("chain-release", chainServer("chain-release", "undeletable", null, 0, made, readWords));
            Map<String, VerifyIncusIsolation.HostOutcome> released = outcomesOf(VerifyIncusIsolation.sweep(verifierOf,
                stops::add));
            assertThat(released.get("chain-release").errors()).as("step 7: the failed release is said")
                .singleElement().asString().contains("could not be removed").contains("the helper refused");
            assertThat(alertsOf(released, List.of("chain-release"))).as("step 7: in one alert").isEqualTo(1);
            Map<String, VerifyIncusIsolation.HostOutcome> releasedAgain = outcomesOf(VerifyIncusIsolation.sweep(
                verifierOf, stops::add));
            assertThat(releasedAgain).as("step 7: the same failure is not said again").doesNotContainKey(
                "chain-release");

            // 8. A release whose bridge a guest sits on again once its chain went writes it back, and what could not
            //    be written back (the daemon reads no subnet for it) is a trouble of that bridge, said once.
            ChainServer back = chainServer("chain-back", "back", null, 0, made, readWords);
            back.daemon().aclUser = "back-guest";
            back.daemon().aclUserBridge = IncusNetworkPolicy.extraNetwork();
            back.daemon().aclSilentReads = 1;
            servers.put("chain-back", back);
            Map<String, VerifyIncusIsolation.HostOutcome> wentBack = outcomesOf(VerifyIncusIsolation.sweep(verifierOf,
                stops::add));
            assertThat(back.deleted()).as("step 8: the chain went first").hasSize(1);
            assertThat(wentBack.get("chain-back").errors()).as("step 8: THE ASSERTION, the lost chain is said")
                .singleElement().asString().contains("could not be written back")
                .contains("bridge '" + IncusNetworkPolicy.extraNetwork() + "'");
            assertThat(alertsOf(wentBack, List.of("chain-back"))).as("step 8: in one alert").isEqualTo(1);
            assertThat(stops).as("step 8: stopping nothing").isEmpty();
        } finally {
            // Stopped, as HostEvidenceTest leaves its rows: no later sweep of this database judges them.
            Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(made))
                .assign(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED).updateAll();
        }
    }

    // === helpers ==========================================================

    /** One server of the input-chain journey: its fake daemon, its kernel's failing way and its running guests. */
    private record ChainServer(FakeDaemon daemon, NftRunner kernel, AtomicReference<String> mode, AtomicInteger calls,
                               List<String> deleted, List<String> handles) {

        /** @return a fresh verifier of it, as production builds one per server and sweep */
        IncusKernelIsolation verifier() {
            return new IncusKernelIsolation(this.daemon, this.kernel);
        }
    }

    /** @return a new Incus server row with its guests running on it, whose kernel fails the chain the mode's way */
    private static ChainServer chainServer(String host, String mode, String bridge, int guests, List<Integer> made,
                                           AtomicReference<String> readWords) {
        FakeDaemon daemon = new FakeDaemon(LIVE_TAP, "fake daemon of " + host);
        daemon.bridge = bridge;
        AtomicReference<String> kernelMode = new AtomicReference<>(mode);
        AtomicInteger calls = new AtomicInteger();
        List<String> deleted = new ArrayList<>();
        int serverId = hostRow(host);
        List<String> handles = new ArrayList<>();
        for (int guest = 1; guest <= guests; guest++) {
            int id = runningGuest(host + "-" + guest, serverId);
            made.add(id);
            handles.add(ControllerScope.handle(ControllerScope.KIND_INSTANCE, id));
        }
        return new ChainServer(daemon, chainKernel(kernelMode, calls, deleted, readWords), kernelMode, calls, deleted,
            handles);
    }

    /**
     * A kernel isolating {@link #LIVE_TAP} whose input chains fail the way its mode says: "read" cannot list a chain
     * (in the words given), "write" lists none and refuses the write, "verify" takes the write and still lists none;
     * "stale", "held" and "back" hold a chain of the extra bridge until it is deleted, each deletion counted, and
     * "undeletable" holds one whose delete it refuses.
     */
    private static NftRunner chainKernel(AtomicReference<String> modeOf, AtomicInteger bridgeCalls,
                                         List<String> deletions, AtomicReference<String> readWords) {
        NftRunner acl = enforcingKernel();
        return (args, stdin) -> {
            if (args.contains("bridge") && args.contains("incus")) {
                return acl.run(args, stdin);
            }
            String mode = modeOf.get();
            String asked = String.join(" ", args);
            if (asked.contains("incusbr0") || stdin != null && stdin.contains("incusbr0")) {
                bridgeCalls.incrementAndGet();
            }
            if (mode.equals("read")) {
                return new NftRunner.Result(1, "", readWords.get());
            }
            if (stdin != null && stdin.contains("delete chain")) {
                if (mode.equals("undeletable")) {
                    return new NftRunner.Result(1, "", "the helper refused the delete");
                }
                stdin.lines().filter(line -> line.startsWith("delete chain") && line.contains(" inp_"))
                    .forEach(deletions::add);
                return new NftRunner.Result(0, "", "");
            }
            if (stdin != null) {
                return mode.equals("write") ? new NftRunner.Result(1, "", "the helper refused")
                    : new NftRunner.Result(0, "", "");
            }
            // The input chain alone, as the chain's write makes it on a bridge.
            boolean held = List.of("stale", "held", "back", "undeletable").contains(mode) && asked.contains("list chain")
                && asked.contains(" inp_") && asked.contains(IncusNetworkPolicy.EXTRA_NETWORK_PREFIX)
                && deletions.isEmpty();
            return held ? new NftRunner.Result(0, "table inet t {\n\tchain c {\n\t\ttype filter hook input priority"
                + " -10; policy accept;\n\t}\n}\n", "") : new NftRunner.Result(1, "", "Error: No such file or directory");
        };
    }

    /** @return the outcomes of one sweep run with the clock moved on by the offset, by server name */
    private static Map<String, VerifyIncusIsolation.HostOutcome> sweepAt(Duration offset,
                                                                        Function<Row, IncusKernelIsolation> verifierOf,
                                                                        List<Integer> stops) {
        Duration before = Now.offset();
        try {
            Now.setOffset(offset);
            return outcomesOf(VerifyIncusIsolation.sweep(verifierOf, stops::add));
        } finally {
            Now.setOffset(before);
        }
    }

    /** @return how many alerts publishing the named servers' outcomes of one sweep sent, which marks them said */
    private static int alertsOf(Map<String, VerifyIncusIsolation.HostOutcome> outcomes, List<String> hosts) {
        int before = DELIVERIES.get();
        try {
            VerifyIncusIsolation.report(hosts.stream().map(outcomes::get).toList()).publish();
        } catch (IsolationFindings.IsolationUnresolved failedTheRun) {
            // A run with an error fails, as it should; what is counted here is the alerts it sent.
        }
        return DELIVERIES.get() - before;
    }

    /** @return the outcomes of one sweep by server name */
    private static Map<String, VerifyIncusIsolation.HostOutcome> outcomesOf(List<VerifyIncusIsolation.HostOutcome> all) {
        Map<String, VerifyIncusIsolation.HostOutcome> byName = new LinkedHashMap<>();
        all.forEach(outcome -> byName.put(outcome.server(), outcome));
        return byName;
    }

    /** @return the id of a new Incus server row, addressed over https and never dialled: its verifier is a fake */
    private static int hostRow(String name) {
        HostModel model = Models.get(HostModel.class);
        Row host = model.createEmptyRow();
        host.set(HostModel.NAME, name);
        host.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        host.set(HostModel.MODE, HostModel.MODE_LOCAL);
        host.set(HostModel.INCUS_URL, "https://192.0.2.78:8443");
        host.set(HostModel.POSTURE, HostModel.POSTURE_VM_ISOLATED);
        model.save(host);
        return model.findByName(name).get(HostModel.ID);
    }

    /** @return the id of a new running workload record on the server */
    private static int runningGuest(String name, int serverId) {
        InstanceModel model = Models.get(InstanceModel.class);
        Row row = model.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.HOST_ID, serverId);
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
        model.save(row);
        return model.find().where(InstanceModel.NAME.eq(name)).first().get(InstanceModel.ID);
    }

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

        /** The managed bridge its NIC sits on, null for a NIC on none. */
        private String bridge;

        /** The workload whose definition this daemon answers with a fault, null for none. */
        private String broken;

        /** The one workload this daemon names as using the isolation ACL, and the bridge its NIC sits on. */
        private String aclUser;
        private String aclUserBridge;

        /** How many reads of the isolation ACL still name nobody before it names {@link #aclUser}. */
        private int aclSilentReads;

        private FakeDaemon(String tap) {
            this(tap, "fake incus daemon");
        }

        /** @param name how its transport describes itself, the key its bridges' troubles are kept under */
        private FakeDaemon(String tap, String name) {
            super(new UnusedTransport(name));
            this.tap = tap;
        }

        @Override
        public Map<String, Object> instance(String name) {
            if (name.equals(this.broken)) {
                throw new IllegalStateException("the daemon's answer for " + name + " could not be parsed");
            }
            Map<String, Object> nic = new LinkedHashMap<>();
            nic.put("type", "nic");
            String network = name.equals(this.aclUser) ? this.aclUserBridge : this.bridge;
            if (network != null) {
                nic.put("network", network);
            }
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

        @Override
        public Map<String, Object> profile(String name) {
            return Map.of("devices", Map.of("eth0", Map.of("type", "nic", "network", "incusbr0")));
        }

        @Override
        public Map<String, Object> network(String name) {
            return !"incusbr0".equals(name) ? null : Map.of("config",
                Map.of("ipv4.address", "10.175.163.1/24", "ipv6.address", "fd42:50aa:18b4:6d29::1/64"));
        }

        @Override
        public Map<String, Object> networkAcl(String name) {
            if (this.aclSilentReads > 0) {
                this.aclSilentReads--;
                return null;
            }
            return this.aclUser == null ? null : Map.of("used_by", List.of("/1.0/instances/" + this.aclUser));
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

        private final String name;

        private UnusedTransport(String name) {
            this.name = name;
        }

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
            return this.name;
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
