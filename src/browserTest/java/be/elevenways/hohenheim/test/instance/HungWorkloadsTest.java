package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.HungWorkloads;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.PublishedPortProbe;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.task.RestartHungWorkloads;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.net.Turns;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A workload a site serves that is down while its container runs is restarted, and only that: one that keeps connecting
 * without answering, or keeps failing while it is stuck waiting for memory. A refused connect, an error answer of its
 * own, a busy app that serves, a stopped record or a crash policy of none is neither.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class HungWorkloadsTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** How the fake workload answers the probe. */
    private enum Answer { OK, SERVER_ERROR, SILENT, REFUSED, LANE_FAILED }

    @Test
    void aWorkloadThatConnectsWithoutAnsweringIsRestartedAfterThreeSweeps() throws Exception {
        try (FakeApps apps = FakeApps.install((SqlDatasource) APP.database())) {
            apps.daemon().installContainerKind();
            Db.run(APP.database(), () -> watch(apps.daemon()));
        }
    }

    private static void watch(FakeDockerDaemon daemon) {
        Answer[] answer = {Answer.SILENT};
        List<Runnable> queued = new ArrayList<>();
        HungWorkloads watch = new HungWorkloads(new InstanceService(), server -> probe(answer), queued::add);
        int app = served("hang-app", InstanceModel.CRASH_RESTART);
        String handle = FakeDockerDaemon.handleOf(app);
        List<String> before = daemon.callsFor(handle);

        // 1. Two silent sweeps are patience, not a verdict.
        assertThat(watch.sweep()).as("step 1: the first silent sweep restarts nothing").doesNotContain(app);
        assertThat(watch.sweep()).as("step 1: nor the second").doesNotContain(app);

        // 2. An answer in between, even an error one, starts the count over: the process answers.
        answer[0] = Answer.SERVER_ERROR;
        assertThat(watch.sweep()).as("step 2: a 500 is an answer").doesNotContain(app);
        answer[0] = Answer.SILENT;
        assertThat(watch.sweep()).as("step 2: so silence counts from one again").doesNotContain(app);
        assertThat(watch.sweep()).doesNotContain(app);

        // 3. A refused connect is no evidence of a hang (a host the probe cannot reach refuses every connect),
        //    and neither is a probe lane that could not run (no curl on the host, ssh down).
        answer[0] = Answer.REFUSED;
        assertThat(watch.sweep()).as("step 3: a refused connect restarts nothing").doesNotContain(app);
        answer[0] = Answer.SILENT;
        watch.sweep();
        watch.sweep();
        answer[0] = Answer.LANE_FAILED;
        assertThat(watch.sweep()).as("step 3: a lane that could not run restarts nothing").doesNotContain(app);
        answer[0] = Answer.SILENT;
        watch.sweep();
        watch.sweep();
        assertThat(queued).as("step 3: nothing queued yet").isEmpty();

        // A body can stall or reset after headers. An incomplete curl report proves no hang either.
        for (HostShell.Result curl : List.of(new HostShell.Result(28, "200:1"), new HostShell.Result(56, "503:1"),
                new HostShell.Result(28, "000:0"), new HostShell.Result(56, ""), new HostShell.Result(28, "bad"))) {
            PublishedPortProbe shell = PublishedPortProbe.over((script, timeout) -> script.contains("--write-out")
                ? curl : new HostShell.Result(0, ""));
            HungWorkloads remote = new HungWorkloads(new InstanceService(), server -> shell, queued::add);
            if (curl.text().endsWith(":1")) {
                try {
                    assertThat(shell.httpStatus(8080, "/")).isEqualTo(Integer.parseInt(curl.text().substring(0, 3)));
                } catch (IOException | InterruptedException failedProbe) {
                    throw new AssertionError("step 3: headers were received", failedProbe);
                }
            }
            for (int i = 0; i < 3; i++) assertThat(remote.sweep()).as("step 3: %s", curl).isEmpty();
        }
        assertThat(answerWithoutEnd()).as("step 3: the controller's own lane too, and no body holds the sweep up")
            .isEqualTo(503);
        PublishedPortProbe silent = PublishedPortProbe.over((script, timeout) -> script.contains("--write-out")
            ? new HostShell.Result(28, "000:1") : new HostShell.Result(0, ""));
        watch = new HungWorkloads(new InstanceService(), server -> answer[0] == Answer.SILENT
            ? silent : probe(answer), queued::add);
        assertThat(watch.sweep()).isEmpty();
        assertThat(watch.sweep()).isEmpty();

        // 4. A queue receipt proves neither a sustained hang nor a successful restart.
        RestartHungWorkloads task = new RestartHungWorkloads(watch);
        task.executor(new DefaultTaskContext(task));
        assertThat(task.getReports()).as("step 4: a check was queued, not a completed restart")
            .containsExactly(HohenheimMicrocopy.INSTANCE.of("hung_checks_queued").withArg("count", 1));
        assertThat(queued).hasSize(1);
        assertThat(RecordedChanges.withFact(Models.get(InstanceModel.class), app,
            HohenheimActivityAction.RESTARTED_UNANSWERED)).as("step 4: no premature history").isEmpty();
        answer[0] = Answer.OK;
        queued.removeFirst().run();
        answer[0] = Answer.SILENT;
        queueAgain(watch, app);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
            .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_NONE).updateAll();
        queued.removeFirst().run();
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
            .assign(InstanceModel.CRASH_POLICY, InstanceModel.CRASH_RESTART).updateAll();
        queueAgain(watch, app);
        daemon.unreachable(handle);
        queued.removeFirst().run();
        daemon.answers(handle);
        queueAgain(watch, app);
        setSiteEnabled(app, false);
        queued.removeFirst().run();
        setSiteEnabled(app, true);
        assertThat(daemon.callsFor(handle)).as("step 4: recovered, opted out, unverifiable or no site")
            .isEqualTo(before);
        // Admission can still refuse after the final probe; neither a move nor an install spends a restart.
        queueAgain(watch, app);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
            .assign(InstanceModel.MOVE_TO, "other-server").bypassBehaviours().updateAll();
        queued.removeFirst().run();
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
            .assign(InstanceModel.MOVE_TO, null).assign(InstanceModel.INSTALL_STATE, InstanceModel.INSTALL_INSTALLING)
            .bypassBehaviours().updateAll();
        queueAgain(watch, app);
        queued.removeFirst().run();
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
            .assign(InstanceModel.INSTALL_STATE, InstanceModel.INSTALL_INSTALLED).bypassBehaviours().updateAll();
        assertThat(daemon.callsFor(handle)).as("step 4: both denied before halt").isEqualTo(before);
        queueAgain(watch, app);
        new InstanceService().restart(app);
        List<String> replaced = daemon.callsFor(handle);
        queued.removeFirst().run();
        assertThat(daemon.callsFor(handle)).as("step 4: a replacement inherits no hang").isEqualTo(replaced);
        // A hung guest whose container drifted from its definition is restarted all the same, made anew as declared:
        // never skipped in silence (the audit of 2026-12-12 skipped it).
        daemon.drift(handle);
        queueAgain(watch, app);
        queued.removeFirst().run();
        assertThat(daemon.callsFor(handle).stream().skip(replaced.size()).toList())
            .as("step 4: THE ASSERTION, the drifted hung workload is stopped, made anew and started once")
            .containsSubsequence("stop:" + handle, "create:" + handle, "start:" + handle)
            .containsOnlyOnce("start:" + handle);
        List<RecordedChanges.Recorded> restarts = RecordedChanges.withFact(Models.get(InstanceModel.class), app,
            HohenheimActivityAction.RESTARTED_UNANSWERED);
        assertThat(restarts).as("step 4: the history names why").hasSize(1);
        String why = String.valueOf(restarts.getFirst().fact(HohenheimActivityAction.RESTARTED_UNANSWERED)
            .get(HohenheimActivityAction.REASON_KEY));
        assertThat(List.of(String.valueOf(StoredRefusalWords.read(why) == null ? null
                : StoredRefusalWords.read(why).key()), HohenheimViolations.storedText(why)))
            .as("step 4: THE ASSERTION, as keyed words, never one language's text")
            .containsExactly("workload_no_http_answer",
                "It accepts connections but gave no HTTP answer within 5 seconds");
        assertThat(watch.sweep()).as("step 4: the count starts over after a restart").doesNotContain(app);

        // 5. A workload that keeps hanging after its restarts is left alone: a restart is evidently no cure.
        watch.sweep();
        assertThat(watch.sweep()).as("step 5: the second restart").contains(app);
        queued.removeFirst().run();
        watch.sweep();
        watch.sweep();
        assertThat(watch.sweep()).as("step 5: the third restart").contains(app);
        queued.removeFirst().run();
        for (int sweep = 0; sweep < 6; sweep++) {
            assertThat(watch.sweep()).as("step 5: no fourth restart within the hour").doesNotContain(app);
        }
        assertThat(RecordedChanges.withFact(Models.get(InstanceModel.class), app,
            HohenheimActivityAction.RESTARTED_UNANSWERED)).as("step 5: three restarts in all").hasSize(3);

        // 6. A workload whose crash policy asks for no restart is never restarted.
        int kept = served("hang-kept", InstanceModel.CRASH_NONE);
        for (int sweep = 0; sweep < 4; sweep++) {
            assertThat(watch.sweep()).as("step 6: crash policy none is left alone").doesNotContain(kept);
        }

        // 7. A stopped record is no workload to probe.
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app))
            .assign(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED).updateAll();
        for (int sweep = 0; sweep < 4; sweep++) {
            assertThat(watch.sweep()).as("step 7: a stopped record is not probed").doesNotContain(app);
        }
        assertThat(queued).isEmpty();

        // 8. A broken source tree is irrelevant: only restart what is already serving.
        FakeWorkspaceDaemon workspace = FakeWorkspaceDaemon.install();
        try {
            int source = FakeWorkspaceDaemon.sourceWorkspace("hang-source", HostModel.localHostId(), "build", 8080);
            new InstanceService().deploy(source);
            expose("hang-source", source);
            int starts = workspace.starts;
            int created = workspace.created.size();
            int execs = workspace.execs.size();
            workspace.buildExitCode = 1;
            queueAgain(watch, source);
            queued.removeFirst().run();
            assertThat(workspace.starts).as("step 8: same workspace restarted").isEqualTo(starts + 1);
            assertThat(workspace.created).hasSize(created);
            assertThat(workspace.execs).hasSize(execs);
            setSiteEnabled(source, false);
        } finally {
            FakeWorkspaceDaemon.uninstall();
        }

        // 9. A release switch drops queued evidence. Only the now-serving release can be restarted.
        int owner = FakeApps.application("hang-release", "v1");
        ApplicationReleases.converge(owner, Map.of());
        expose("hang-release", owner);
        int old = ApplicationReleases.consumerInstanceOf(owner);
        queueAgain(watch, old);
        FakeApps.setSettings(owner, "v2");
        ApplicationReleases.converge(owner, Map.of());
        int active = ApplicationReleases.consumerInstanceOf(owner);
        assertThat(active).isNotEqualTo(old);
        // The switch hands the old release's stop to the drain's own thread: it is stopped before anything is counted.
        assertThat(ReleaseEngine.awaitDrainsIdle(Duration.ofSeconds(20))).as("step 9: the drain ended").isTrue();
        String live = FakeDockerDaemon.handleOf(active);
        int calls = daemon.callsFor(live).size();
        List<String> retired = daemon.callsFor(FakeDockerDaemon.handleOf(old));
        assertThat(retired).as("step 9: the switch stopped the old release")
            .endsWith("stop:" + FakeDockerDaemon.handleOf(old));
        queued.removeFirst().run();
        assertThat(daemon.callsFor(FakeDockerDaemon.handleOf(old))).isEqualTo(retired);
        assertThat(daemon.callsFor(live)).hasSize(calls);
        queueAgain(watch, active);
        queued.removeFirst().run();
        assertThat(daemon.callsFor(live).stream().skip(calls).toList())
            .as("step 9: no release deployment").containsExactly("stop:" + live, "start:" + live);
        assertThat(ApplicationReleases.consumerInstanceOf(owner)).isEqualTo(active);
        setSiteEnabled(owner, false);

        // 10. A real stop attempt counts even when the daemon rejects it and the operator restores service.
        int failing = served("hang-failing", InstanceModel.CRASH_RESTART);
        String failed = FakeDockerDaemon.handleOf(failing);
        daemon.refuseStopOf(failed);
        for (int attempt = 0; attempt < 3; attempt++) {
            queueAgain(watch, failing);
            queued.removeFirst().run();
            assertThat(daemon.callsFor(failed)).endsWith("stop-refused:" + failed);
            daemon.allowStopOf(failed);
            new InstanceService().restart(failing);
            daemon.refuseStopOf(failed);
        }
        for (int i = 0; i < 3; i++) assertThat(watch.sweep()).as("step 10: no fourth attempt").isEmpty();
        daemon.allowStopOf(failed);
        assertThat(RecordedChanges.withFact(Models.get(InstanceModel.class), failing,
            HohenheimActivityAction.RESTARTED_UNANSWERED)).isEmpty();
    }

    @Test
    void aWorkloadStuckWaitingForMemoryIsRestartedOnceThoughItAnswersNowAndThen() throws Exception {
        Db.run(APP.database(), () -> GrantService.createDirectGrant(GrantSubjectType.USER, ApiSupport.user(
            "starved-admin-" + UUID.randomUUID() + "@hohenheim.local", "Starved Admin"),
            HohenheimSources.ADMIN_ACCESS.value(), true));
        try (FakeApps apps = FakeApps.install((SqlDatasource) APP.database())) {
            apps.daemon().installContainerKind();
            HostShell.Shells before = HostShell.SHELLS.installed();
            HostShell.Shells real = HostShell.SHELLS.require();
            // The share of the last minute the app's kernel says all its work stood still, null for no such file.
            String[] stalled = {null};
            HostShell.SHELLS.install(server -> (script, timeout) -> !script.contains("memory.pressure")
                ? real.of(server).run(script, timeout) : stalled[0] == null
                ? new HostShell.Result(1, "cat: memory.pressure: Operation not supported")
                : new HostShell.Result(0, "some avg10=98.15 avg60=97.55 avg300=30.69 total=109519874\n"
                    + "full avg10=60.00 avg60=" + stalled[0] + " avg300=18.30 total=65337576\n"));
            try {
                Db.run(APP.database(), () -> starve(apps.daemon(), stalled));
            } finally {
                HostShell.SHELLS.restoreInstalled(before);
            }
        }
    }

    private static void starve(FakeDockerDaemon daemon, String[] stalled) {
        Answer[] answer = {Answer.OK};
        List<Runnable> queued = new ArrayList<>();
        HungWorkloads watch = new HungWorkloads(new InstanceService(), server -> probe(answer), queued::add);
        int app = served("starved-app", InstanceModel.CRASH_RESTART);
        String handle = FakeDockerDaemon.handleOf(app);
        List<String> before = daemon.callsFor(handle);

        // 1. An import, a long report, many visitors: at its memory limit and slow, but it serves.
        stalled[0] = "58.72";
        neverQueued(watch, app, "step 1: a busy app that answers in time");

        // 2. An app that answers 500 by its own bug: its memory holds nothing up, or nothing says how its memory is.
        answer[0] = Answer.SERVER_ERROR;
        stalled[0] = "29.00";
        neverQueued(watch, app, "step 2: a 500 while its memory lets it work");
        stalled[0] = null;
        neverQueued(watch, app, "step 2: a 500 with a pressure nobody could read");

        // 3. The app of 2026-12-21: errors, silence and a lucky answer in turns, stuck waiting for memory throughout.
        stalled[0] = "58.72";
        fall(watch, answer, app);

        // 4. The final check decides anew: an answer, and silence beside a pressure nobody could read, restart nothing.
        answer[0] = Answer.OK;
        queued.removeFirst().run();
        fall(watch, answer, app);
        answer[0] = Answer.SILENT;
        stalled[0] = null;
        queued.removeFirst().run();
        assertThat(daemon.callsFor(handle)).as("step 4: neither touched it").isEqualTo(before);

        // 5. Still stuck, it is restarted, though the kernel killed one of its processes for memory meanwhile.
        stalled[0] = "58.72";
        fall(watch, answer, app);
        daemon.reportWorkloadDead(handle);
        queued.removeFirst().run();
        assertThat(daemon.callsFor(handle).stream().skip(before.size()).toList())
            .as("step 5: THE ASSERTION, restarted once").containsExactly("stop:" + handle, "start:" + handle);
        List<RecordedChanges.Recorded> restarts = RecordedChanges.withFact(Models.get(InstanceModel.class), app,
            HohenheimActivityAction.RESTARTED_UNANSWERED);
        assertThat(restarts).as("step 5: the history names why").hasSize(1);
        String why = String.valueOf(restarts.getFirst().fact(HohenheimActivityAction.RESTARTED_UNANSWERED)
            .get(HohenheimActivityAction.REASON_KEY));
        assertThat(List.of(HohenheimViolations.storedText(why), HohenheimViolations.storedMessage(why)
                .resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver())))
            .as("step 5: what was seen, in each reader's language")
            .containsExactly("It was stuck waiting for memory: all its work stood still for 59% of the last minute,"
                    + " and it answered with error 500",
                "Ze zat vast omdat ze op geheugen wachtte: al haar werk stond 59% van de laatste minuut stil,"
                    + " en ze antwoordde met fout 500");

        // 6. Stuck again within the hour: a second restart is no cure, whether it fails now and then or says nothing at
        //    all, and an administrator is told so once.
        List<String> restarted = daemon.callsFor(handle);
        neverQueued(watch, app, "step 6: failing again");
        answer[0] = Answer.SILENT;
        neverQueued(watch, app, "step 6: silent sweep after sweep");
        assertThat(queued).isEmpty();
        assertThat(daemon.callsFor(handle)).as("step 6: left as it is").isEqualTo(restarted);
        Row told = Poll.value("step 6: the inbox item of the app left alone", Duration.ofSeconds(10),
            () -> Models.get(NotificationInboxModel.class).find().noCache()
                .where(NotificationInboxModel.REPEAT_KEY.eq(NotificationEvents.INSTANCE_CRASH_LOOP.token() + ":"
                    + Alerts.about(InstanceModel.MODEL_ID, app))).first());
        assertThat(List.of(told.get(NotificationInboxModel.TITLE), told.get(NotificationInboxModel.BODY),
                told.get(NotificationInboxModel.REPEATS)))
            .as("step 6: said once, naming what was seen")
            .containsExactly("starved-app is stuck and a restart did not help", "starved-app is stuck and a restart in"
                + " the past hour did not help, so it is left as it is until that hour has passed. What was seen: It"
                + " was stuck waiting for memory: all its work stood still for 59% of the last minute, and it answered"
                + " with error 500", 1);
        setSiteEnabled(app, false);
    }

    /** Six sweeps, more than any count of them asks for, none of which queues a restart of {@code app}. */
    private static void neverQueued(HungWorkloads watch, int app, String why) {
        for (int sweep = 1; sweep <= 6; sweep++) {
            assertThat(watch.sweep()).as("%s, sweep %s", why, sweep).doesNotContain(app);
        }
    }

    /** Three of four sweeps find it failing, one an answer between them; the fourth queues it. */
    private static void fall(HungWorkloads watch, Answer[] answer, int app) {
        for (Answer now : List.of(Answer.SERVER_ERROR, Answer.SILENT, Answer.OK)) {
            answer[0] = now;
            assertThat(watch.sweep()).as("not enough yet at %s", now).doesNotContain(app);
        }
        answer[0] = Answer.SERVER_ERROR;
        assertThat(watch.sweep()).as("the third failure of the last four sweeps").contains(app);
    }

    /** @return what the controller's own lane makes of an answer whose headers arrive and whose body never ends */
    private static int answerWithoutEnd() {
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Integer> asked = CompletableFuture.supplyAsync(() -> {
                try {
                    return PublishedPortProbe.local().httpStatus(server.getLocalPort(), "/");
                } catch (IOException | InterruptedException failed) {
                    throw new IllegalStateException(failed);
                }
            });
            try (Socket visitor = server.accept()) {
                visitor.getOutputStream().write("HTTP/1.1 503 Busy\r\nContent-Length: 100\r\n\r\nhalf"
                    .getBytes(StandardCharsets.US_ASCII));
                return asked.get(PublishedPortProbe.HTTP_WAIT.toSeconds() * 2, TimeUnit.SECONDS);
            }
        } catch (IOException | InterruptedException | ExecutionException | TimeoutException held) {
            throw new AssertionError("step 3: the probe did not end with its own wait", held);
        }
    }

    private static void setSiteEnabled(int instanceId, boolean enabled) {
        SiteModel sites = Models.get(SiteModel.class);
        List<Row> matches = sites.find().where(SiteModel.INSTANCE_ID.eq(instanceId)).all();
        assertThat(matches).as("one site serving instance %s", instanceId).hasSize(1);
        Row site = matches.getFirst();
        site.set(SiteModel.ENABLED, enabled);
        sites.save(site);
    }

    private static void queueAgain(HungWorkloads watch, int app) {
        assertThat(watch.sweep()).isEmpty();
        assertThat(watch.sweep()).isEmpty();
        assertThat(watch.sweep()).containsExactly(app);
    }

    /** A deployed docker container exposed by an enabled site. */
    private static int served(String name, String crashPolicy) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "fake/app");
        settings.put("tag", "v1");
        settings.put("container_port", 8080);
        Row instance = Models.get(InstanceModel.class).createEmptyRow();
        instance.set(InstanceModel.NAME, name);
        instance.set(InstanceModel.KIND, DockerContainerKind.ID.toString());
        instance.set(InstanceModel.HOST_ID, HostModel.localHostId());
        instance.set(InstanceModel.SETTINGS, settings);
        instance.set(InstanceModel.CRASH_POLICY, crashPolicy);
        Models.get(InstanceModel.class).save(instance);
        int id = instance.get(InstanceModel.ID);
        new InstanceService().deploy(id);
        expose(name, id);
        return id;
    }

    private static void expose(String name, int id) {
        // A site only routes, and so only reaches its workload, through a domain with a hostname.
        ProxyTestSupport.addDomain(ProxyTestSupport.setupInstanceSite("Site " + name, name, id),
            name + ".hang.test", SiteDomainModel.MATCH_EXACT, null, false);
    }

    /** A probe lane answering as {@code answer} says. */
    private static PublishedPortProbe probe(Answer[] answer) {
        return new PublishedPortProbe() {
            @Override
            public boolean accepts(int port) {
                return answer[0] != Answer.REFUSED;
            }

            @Override
            public boolean serves(int port) {
                return this.accepts(port);
            }

            @Override
            public int httpStatus(int port, @NonNull String path) throws IOException {
                return switch (answer[0]) {
                    case OK -> 200;
                    case SERVER_ERROR -> 500;
                    case SILENT -> 0;
                    case REFUSED -> throw new IOException("connection refused");
                    case LANE_FAILED -> throw new IOException("the host could not run the probe (exit 127)");
                };
            }

            @Override
            public <T> T converse(int port, @NonNull Duration wait, @NonNull Function<Turns, T> talk) {
                return talk.apply(Turns.NONE);
            }

            @Override
            public PublishedPortProbe.HttpAnswer get(int port, @NonNull String path, Secret bearer, int maxBytes,
                                                     @NonNull Duration wait) {
                return null;
            }
        };
    }
}
