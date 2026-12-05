package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DnsPeerModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.server.cluster.ForkedHohenheim;
import be.elevenways.hohenheim.server.proxy.ProxyReloadHooks;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.test.DnsFixtures;
import be.elevenways.zenit.test.support.MigratedDatabase;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.ServerZenitRuntime;
import be.elevenways.zenit.server.cli.HostConsole;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.RuntimeStopProbe;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Hohenheim stop ends every worker that reads the database before the runtime closes it: the real ServerMain boots
 * a proxy and a DNS secondary whose refresh is in flight, the runtime stops, and nothing logs a failure.
 *
 * AIDEV-NOTE: a forked JVM (RuntimeStopProbe.fork), never this one: the stop is the process's last act, and only a
 * process of its own shows what its workers print once the datasource is gone. The fork prints a marker before the
 * stop, and everything after it is what the stop caused. The primary peer of the secondary zone is a UDP socket that
 * hears the refresh's SOA query and never answers, so the refresh is provably in flight when the stop comes.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class ShutdownOrderJourneyTest {

    private static final String STOP_BEGIN = "SHUTDOWN_JOURNEY_STOP_BEGIN";
    private static final String PROXY_STATE = "SHUTDOWN_JOURNEY_PROXY_STATE=";
    private static final String LINGERING = "SHUTDOWN_JOURNEY_LINGERING=";
    private static final String DONE = "SHUTDOWN_JOURNEY_DONE";
    private static final String STEPS_STARTED = "SHUTDOWN_JOURNEY_PROXY_AND_DNS=";
    private static final String HELD_STEP = "held before the proxy";
    private static final String BOOT_STEP_FAILED = "hohenheim.boot_step_failed";
    private static final String UNCAUGHT = "SHUTDOWN_JOURNEY_UNCAUGHT=";

    /** The host name a fork's calls to its master would use; it has none, so they reach nothing. */
    private static final String ORDER_MASTER = "master.ordered.test";

    /** The workers Hohenheim's stop must end: the lanes that read the database, by thread-name prefix. */
    private static final List<String> WORKERS = List.of("dns-secondary", "dns-notify", "acme-renewal",
        "hohenheim-boot-recovery");

    /** What a stop that closed the datasource under a running worker prints, and any other failure or trace. */
    private static final List<String> FAILURES = List.of("Datasource is required but was null", "ERROR",
        "Exception in thread", "Caused by:", "\tat ", "shutdown_step_failed", "Failed to stop", "reload failed",
        "still ran", "pools_unterminated");

    @Test
    void aStopEndsEveryDatabaseWorkerBeforeTheDatasourceCloses(@TempDir Path directory) throws Exception {
        // The fork restores its database from the machine's migrated template, as every in-JVM class does.
        RuntimeStopProbe.Outcome outcome = RuntimeStopProbe.fork(Probe.class, directory.resolve("shutdown.log"));
        String output = outcome.output();

        // 1. The fork booted the real ServerMain, its secondary refresh reached the primary, and the stop ran.
        assertThat(outcome.exitCode()).as("step 1: the fork exited cleanly; its output:\n%s", output).isZero();
        assertThat(outcome.truncated()).as("step 1: the whole output was kept").isFalse();
        assertThat(output).as("step 1: the stop ran and the fork reported after it").contains(STOP_BEGIN, DONE);

        // 2. The stop ended the proxy and every database worker: none of their threads outlived it.
        assertThat(output).as("step 2: the proxy is stopped").contains(PROXY_STATE + ProxyServer.State.STOPPED);
        assertThat(output).as("step 2: no database worker outlived the stop").contains(LINGERING + "[]");

        // 3. Nothing the stop caused logged a failure: no worker and no late proxy reload read a closed datasource.
        List<String> failed = new ArrayList<>();
        for (String line : output.substring(output.indexOf(STOP_BEGIN)).split("\n")) {
            if (FAILURES.stream().anyMatch(line::contains)) {
                failed.add(line);
            }
        }
        assertThat(failed).as("step 3: the stop logged no failure").isEmpty();
    }

    /**
     * A stop that comes while the boot steps still start (a deploy's restart a minute into the boot, Starfleet
     * 2026-12-04 17:08): the step starting finishes, no step after it starts, and nothing reads a closed datasource.
     */
    @Test
    void aStopDuringTheBootStepsStartsNoStepAfterIt(@TempDir Path directory) throws Exception {
        RuntimeStopProbe.Outcome outcome = RuntimeStopProbe.fork(MidBootProbe.class,
            directory.resolve("mid-boot.log"));
        String output = outcome.output();

        // 1. The fork booted the runtime, its boot steps reached the held step before the proxy, and the stop came
        //    there.
        assertThat(outcome.exitCode()).as("step 1: the fork exited cleanly; its output:\n%s", output).isZero();
        assertThat(output).as("step 1: the stop ran mid-boot and the fork reported after it").contains(STOP_BEGIN, DONE);

        // 2. The step the stop met finished; the boot said it started no step after it, and started neither the proxy
        //    nor DNS with its secondary replication. Red before S1: both started after the datasource closed.
        // Blast.log may colour each argument after the first, so the step's name is asserted apart from the sentence.
        assertThat(output).as("step 2: the boot stopped starting steps at the proxy, saying so")
            .contains("the server is stopping; boot step").contains("proxy listeners")
            .contains("and those after it not started");
        assertThat(output).as("step 2: no proxy and no DNS were started").contains(STEPS_STARTED + "none");
        assertThat(output).as("step 2: no database worker outlived the stop").contains(LINGERING + "[]");

        // 3. (S2) The held step, released once the stop ended the runtime pools, submitted to a stopped pool as a
        //    recovery step does: its failure was logged as the step's own, and the boot thread ended without an
        //    uncaught throw. Red before S2: the throw left ServerMain.start uncaught.
        assertThat(output).as("step 3: the held step's failure was logged as its own")
            .contains(BOOT_STEP_FAILED).contains(HELD_STEP);
        assertThat(output).as("step 3: and nothing escaped the boot thread").doesNotContain(UNCAUGHT);

        // 4. Nothing the stop caused logged any other failure: no step read a closed datasource.
        List<String> failed = new ArrayList<>();
        for (String line : output.substring(output.indexOf(STOP_BEGIN)).split("\n")) {
            if (line.contains(BOOT_STEP_FAILED)) {
                continue;
            }
            if (FAILURES.stream().anyMatch(line::contains) || line.contains("has no datasource")
                    || line.contains("Datasource is closed")) {
                failed.add(line);
            }
        }
        assertThat(failed).as("step 4: the stop logged no other failure").isEmpty();
    }

    /**
     * A Hohenheim stopped while its server's ordered start holds the first app's wait, then started again as a new
     * process on the same database while the daemon kept running: the stop ends the wait at once instead of being
     * held by it, and the new process's first sweep goes on from where the order was, every app that should run
     * running, none started twice.
     */
    @Test
    void aRestartDuringAnOrderedStartGoesOnFromWhereItWas(@TempDir Path directory) throws Exception {
        Path database = directory.resolve("ordered.db");
        ForkedHohenheim kuifje = ForkedHohenheim.start(directory, database, "Kuifje", ORDER_MASTER, 1, true, true);
        String[] first;
        String[] second;
        String[] loose;
        String daemon;
        try {
            first = kuifje.ask("order-app ordered-first 1 600").split(" ");
            second = kuifje.ask("order-app ordered-second 2 -").split(" ");
            loose = kuifje.ask("order-app ordered-loose - -").split(" ");
            assertThat(first[0]).as("step 1: three apps run, %s", kuifje.tail()).isEqualTo("app");
            String ids = first[1] + " " + second[1] + " " + loose[1];

            // 1. The server went down with them running and came back: the first sweep starts the first app and
            //    holds its ten minutes; the others still claim their workload, nothing of them written.
            assertThat(kuifje.ask("server-down")).as("step 1: the server went down").isEqualTo("ok");
            assertThat(kuifje.ask("sweep")).as("step 1: swept").startsWith("swept ");
            Poll.until("the first app in order started", Duration.ofSeconds(30), Poll.DEFAULT_INTERVAL,
                () -> asked(kuifje, "starts").equals("starts " + first[2]));
            Poll.until("the first app's start stamped", Duration.ofSeconds(30), Poll.DEFAULT_INTERVAL,
                () -> asked(kuifje, "statuses " + ids).equals("statuses running running running"));
            assertThat(kuifje.ask("starts")).as("step 1: only the first started, its wait holds the rest")
                .isEqualTo("starts " + first[2]);
            daemon = kuifje.ask("daemon").substring("daemon ".length());
        } finally {
            // 2. Hohenheim stops while the wait holds the lane (its stdin closes, as a service stop ends it).
            kuifje.close();
        }
        Poll.until("the stop ended the ordered start", Duration.ofSeconds(10), Poll.DEFAULT_INTERVAL,
            () -> kuifje.tail().contains("stopped while waiting"));
        assertThat(kuifje.tail()).as("step 2: no pool outlived the stop, the wait did not hold it")
            .doesNotContain("unterminated").doesNotContain("Datasource is closed");

        // 3. Started again on the same database, the daemon as the stop left it: the first sweep goes on from where it
        //    was, the second app and then the unordered one, the first never again.
        try (ForkedHohenheim again = ForkedHohenheim.start(directory, database, "Kuifje", ORDER_MASTER, 1, false,
                true)) {
            assertThat(again.ask("daemon-restore " + daemon)).as("step 3: the daemon kept running").isEqualTo("ok");
            assertThat(again.ask("sweep")).as("step 3: swept").startsWith("swept ");
            assertThat(again.ask("background-idle")).as("step 3: the order ran to its end")
                .isEqualTo("background-idle true");
            assertThat(again.ask("starts")).as("step 3: in order from where it was, none started twice")
                .isEqualTo("starts " + second[2] + "," + loose[2]);
            assertThat(again.ask("statuses " + first[1] + " " + second[1] + " " + loose[1]))
                .as("step 3: every app that should run runs").isEqualTo("statuses running running running");
        }
    }

    /** @return what the fork answered, or its failure as text, for a poll */
    private static String asked(ForkedHohenheim fork, String command) {
        try {
            return fork.ask(command);
        } catch (Exception failed) {
            return "error " + failed;
        }
    }

    /**
     * The mid-boot fork: ServerMain's boot steps with one held step put before the proxy, which waits until the stop
     * ended the runtime pools and then submits to its pool; the fork reports what started.
     */
    public static final class MidBootProbe {

        public static void main(String[] args) throws Exception {
            JobRunner listening = JobRunner.create("silent-primary");
            try (DatagramSocket primary = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))) {
                listening.startBlockingThread(() -> Probe.hear(primary, new CountDownLatch(1)));
                Probe.prepare(primary.getLocalPort());
                CountDownLatch reached = new CountDownLatch(1);
                CountDownLatch released = new CountDownLatch(1);
                JobRunnerGroup.Member pool = RuntimeJobs.GROUP.member("mid-boot-held", JobRunnerGroup.StopMode.DRAIN);
                List<HostStep> steps = new ArrayList<>(ServerMain.bootSteps());
                int proxy = steps.stream().map(HostStep::name).toList().indexOf("proxy listeners");
                steps.add(proxy, HostStep.always(HELD_STEP, () -> {
                    reached.countDown();
                    try {
                        released.await(60, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    pool.get().fireAndForget(() -> { });
                }));

                Thread boot = new Thread(() -> ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.BOOT, () -> {
                    if (ServerZenitRuntime.run(new String[0], HostConsole.SYSTEM, new HohenheimHost())) {
                        ServerMain.startSteps(steps);
                    }
                }), "mid-boot");
                boot.setUncaughtExceptionHandler((thread, thrown) -> System.out.println(UNCAUGHT + thrown));
                boot.start();
                if (!reached.await(60, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the boot steps never reached the held step");
                }
                System.out.println(STOP_BEGIN);
                Thread stop = new Thread(ServerZenitRuntime::stop, "mid-boot-stop");
                stop.start();
                // The stop ends the runtime pools before its owned resources, whose Hohenheim steps wait for the held
                // one: released only then, it meets the stopped pool as a late recovery step would.
                while (poolOpen(pool)) {
                    Thread.onSpinWait();
                }
                released.countDown();
                boot.join(60_000);
                stop.join(60_000);
                System.out.println(STEPS_STARTED + (ServerMain.getProxyServer() == null ? "none" : "proxy"));
                System.out.println(LINGERING + Probe.lingeringWorkers());
                System.out.println(DONE);
            }
            System.exit(0);
        }

        /** @return whether the pool still takes work: a stopped runtime's refuses it (JobRunnerGroup.Member.get) */
        private static boolean poolOpen(JobRunnerGroup.@NonNull Member pool) {
            try {
                pool.get();
                return true;
            } catch (IllegalStateException stopped) {
                return false;
            }
        }
    }

    /** The fork's entry point: boot, wait for the refresh to reach the primary, stop, report. */
    public static final class Probe {

        public static void main(String[] args) throws Exception {
            JobRunner listening = JobRunner.create("silent-primary");
            try (DatagramSocket primary = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))) {
                CountDownLatch queried = new CountDownLatch(1);
                listening.startBlockingThread(() -> hear(primary, queried));
                prepare(primary.getLocalPort());

                ServerMain.main(new String[0]);
                if (!queried.await(60, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the secondary refresh never queried its primary");
                }

                System.out.println(STOP_BEGIN);
                ServerZenitRuntime.stop();
                // A write landing during the stop reloads the proxy after its commit: it must change nothing now.
                ProxyReloadHooks.reload();
                awaitSecondaryRefresh();
                ProxyServer proxy = ServerMain.getProxyServer();
                System.out.println(PROXY_STATE + (proxy == null ? "ABSENT" : proxy.getState()));
                System.out.println(LINGERING + lingeringWorkers());
                System.out.println(DONE);
            }
            System.exit(0);
        }

        /**
         * Proxy and DNS on, every other role off; a private database holding a secondary zone whose primary is the
         * silent socket at {@code primaryPort} (no TCP listener behind it).
         */
        static void prepare(int primaryPort) throws Exception {
            HohenheimSettingsBoot.forceDefinitions();
            for (HohenheimRoles.Role role : HohenheimRoles.Role.values()) {
                Zenit.SETTINGS_VALUES.setValue(role.setting(),
                    role == HohenheimRoles.Role.PROXY || role == HohenheimRoles.Role.DNS);
            }
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.HTTP_PORT, 0);
            // ServerMain opens what database.url names, as on a host: here a migrated file the fork's exit leaves.
            MigratedDatabase database = MigratedDatabase.sqliteFile("hohenheim.db");
            database.beforeAll(null);
            ServerSettings.VALUES.setValue(ServerSettings.Database.URL, database.location().url());
            HohenheimDatabase.init();
            ServerSettings.VALUES.setValue(ServerSettings.Network.AUTO_START_HTTP, false);
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.BOOT, () -> secondaryZone(primaryPort));
        }

        /** Waits for the primary's first query; it is never answered. */
        static void hear(DatagramSocket primary, CountDownLatch queried) {
            try {
                primary.receive(new DatagramPacket(new byte[512], 512));
                queried.countDown();
            } catch (Exception closed) {
                // The probe is ending.
            }
        }

        /** A secondary zone pulling from the silent primary. */
        private static void secondaryZone(int primaryPort) {
            DnsPeerModel peers = Models.get(DnsPeerModel.class);
            Row peer = peers.createEmptyRow();
            peer.set(DnsPeerModel.NAME, "silent-primary");
            peer.set(DnsPeerModel.TRANSFER_HOST, "127.0.0.1");
            peer.set(DnsPeerModel.TRANSFER_PORT, primaryPort);
            peer.set(DnsPeerModel.ENABLED, true);
            peers.save(peer);
            DnsFixtures.createZone("shutdown.example", DnsZoneModel.ROLE_SECONDARY, peer.get(DnsPeerModel.ID));
        }

        /**
         * Gives a secondary refresh a stop left running the time its blocked SOA query needs to end and write into
         * the closed datasource, so that failure prints; a correct stop left none, and this returns at once.
         */
        private static void awaitSecondaryRefresh() throws InterruptedException {
            for (Thread thread : workerThreads()) {
                if (thread.getName().startsWith("dns-secondary")) {
                    thread.join(10_000);
                }
            }
        }

        /**
         * @return the names of the database workers' threads still alive once each had a moment to end: a pool
         *         reports its termination just before its last thread returns
         */
        static List<String> lingeringWorkers() throws InterruptedException {
            List<String> names = new ArrayList<>();
            for (Thread thread : workerThreads()) {
                thread.join(5_000);
                if (thread.isAlive()) {
                    names.add(thread.getName());
                }
            }
            names.sort(String::compareTo);
            return names;
        }

        /** The threads of the database workers: a serial lane's carries the prefix, a pool's the prefix and a dash. */
        private static List<Thread> workerThreads() {
            List<Thread> threads = new ArrayList<>();
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                String name = thread.getName();
                if (WORKERS.stream().anyMatch(prefix -> name.equals(prefix) || name.startsWith(prefix + "-"))) {
                    threads.add(thread);
                }
            }
            return threads;
        }
    }
}
