package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.cluster.ClusterJourneys;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PreflightFinding;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerProgramCheck;
import be.elevenways.hohenheim.server.host.ServerProgramInstall;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.source.GitCheckout;
import be.elevenways.hohenheim.server.task.ReapIncusControllers;
import be.elevenways.hohenheim.server.task.ServerHeartbeats;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeIncusSocket;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.testsupport.thread.ThreadWaits;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.task.TaskRuntime;
import be.elevenways.zenit.server.task.TaskService;
import be.elevenways.zenit.test.support.CommittedWrites;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A program a server lacks, found by its own heartbeat instead of by a failed deploy: a quiet fact on its page and in
 * its read while nothing there needs it, an attention item once something does (on a master too, for the servers it
 * manages), the work that needs it refused in words before it starts, and all of it gone at the next heartbeat once the
 * program is there; an operator's Install what is missing installs exactly what the page lists, through the helper.
 *
 * AIDEV-NOTE: the controller's own server answers through a shell installed on {@link HostShell#SHELLS} that says what
 * a machine without git would; every other server keeps its real shell.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ServerProgramsJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");

    @BeforeAll
    static void boot() throws Exception {
        HohenheimEndpoints.init();
    }

    @Test
    void aMissingProgramIsSaidQuietlyRaisedOnceNeededRefusedInWordsAndGoneOnceThere() {
        Db.run(APP.database(), () -> {
            HostModel hosts = Models.get(HostModel.class);
            int localId = HostModel.localHostId();
            HostFixtures.LocalHostState localBefore = HostFixtures.captureLocal();
            HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
            HostShell.Shells real = HostShell.SHELLS.require();
            Set<String> missing = new LinkedHashSet<>(List.of("git"));
            List<String> asked = new ArrayList<>();
            HostShell local = (script, timeoutSeconds) -> {
                asked.add(script);
                return new HostShell.Result(0, answer(missing));
            };
            // The Incus server step 7 adds answers through the same shell: one machine lacking what `missing` names.
            Set<Integer> answeredHere = new LinkedHashSet<>(List.of(localId));
            HostShell.SHELLS.install(server -> server != null && answeredHere.contains(server.get(HostModel.ID))
                ? local : real.of(server));
            String own = LinkedServers.ownName();
            InstanceModel instances = Models.get(InstanceModel.class);
            Row app = instances.createEmptyRow();
            Row vm = instances.createEmptyRow();
            Row incus = hosts.createEmptyRow();
            UUID linked = null;
            UUID tenant = null;
            try {
                // 1. A heartbeat whose shell has no git: the page says it quietly, the read names its package and that
                //    nothing there needs it yet, and nothing is raised.
                heartbeat(local);
                assertThat(facts(localId)).as("step 1: one quiet fact on the page")
                    .containsExactly("Not installed: git");
                assertThat(read(localId)).as("step 1: the read says it, needed by nothing yet")
                    .contains("program git: not installed (package git); nothing there needs it yet");
                assertThat(items()).as("step 1: nothing is raised while nothing needs it").isEmpty();

                // 2. An app there builds from a Git repository: now it is raised, once, opening the server, and the
                //    read says what needs it.
                app.set(InstanceModel.NAME, "programs-journey-app");
                app.set(InstanceModel.KIND, "hohenheim:application");
                app.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("repository_url",
                    "https://git.example.test/acme/programs.git")));
                app.set(InstanceModel.HOST_ID, localId);
                instances.save(app);
                int appId = app.get(InstanceModel.ID);
                String raised = "warning git is not installed on " + own + " | Builds from a Git repository are"
                    + " refused. Install it with Install what is missing on the page of " + own + ". -> /admin/hosts/"
                    + localId + "/open";
                assertThat(items()).as("step 2: one item, in words, opening the server").containsExactly(raised);
                assertThat(read(localId)).as("step 2: the read says what needs it")
                    .contains("program git: not installed (package git); needed for building from a Git repository");

                // 3. Its build is refused in those words before anything is cloned: the controller's shell was asked,
                //    and no checkout exists.
                File checkout = GitCheckout.directoryFor(InstanceModel.MODEL_ID, appId);
                asked.clear();
                DomainRefusal refused = catchThrowableOfType(DomainRefusal.class, () -> GitCheckout.materialize(
                    InstanceModel.MODEL_ID, appId, "main", InstanceModel.settingsOf(app), checkout));
                assertThat(refused).as("step 3: the build is refused").isNotNull();
                assertThat(refused.is(HohenheimRefusalReason.HOST_PROGRAM_MISSING)).as("step 3: as a missing program")
                    .isTrue();
                assertThat(words(refused.shown())).as("step 3: in the exact words")
                    .isEqualTo("git is not installed on " + own + ", so the source cannot be checked out. Install it"
                        + " with Install what is missing on the page of " + own + ".");
                assertThat(asked).as("step 3: the controller's own shell was asked for git, once").hasSize(1);
                assertThat(checkout).as("step 3: nothing was cloned").doesNotExist();

                // 4. A server this one manages told the same of its own machine: the master raises it, naming that
                //    server, from its kept record.
                linked = ClusterJourneys.plant("merlina-journey", "https://merlina-journey.example.test");
                PeerRecords.keep(linked.toString(), HostModel.MODEL_ID, "990001", "local", Zenit.DRY.toJson(Map.of(
                    "id", 990001, "name", HostModel.LOCAL_HOST_NAME, "capabilities", Map.of(ServerProgramCheck.KEY,
                        Map.of("missing", List.of("git"), "needed", Map.of("git",
                            List.of(ProgramUses.GIT_BUILDS.id().toString())))))));
                assertThat(items()).as("step 4: the master raises it for the server it manages, by its name")
                    .containsExactly(raised, "warning git is not installed on merlina-journey | Builds from a Git"
                        + " repository are refused. Install it with Install what is missing on the page of"
                        + " merlina-journey. -> /admin/servers");

                // 5. The read costs the same statements however many programs of one use are missing: each use is
                //    judged once.
                missing.clear();
                missing.add("ssh");
                heartbeat(local);
                DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
                Runnable reading = () -> TenantConduits.as(null, () -> ServerProgramCheck.readLines(
                    List.of(String.valueOf(localId)), TenantConduits.operator()));
                reading.run();
                DatasourceProbe.Statements few = probe.statementsOf(reading);
                missing.addAll(List.of("ssh-keygen", "ssh-keyscan"));
                heartbeat(local);
                reading.run();
                few.requireFlat(probe.statementsOf(reading), "step 5: the read, flat as programs grow");

                // 6. The next heartbeat finds git and every base program, and lacks only Incus's client, which the
                //    installer brings with an Incus pool and nothing on this Docker server needs: the item, the fact
                //    and the missing lines are gone, and nothing is said of Incus.
                missing.clear();
                missing.add("incus");
                heartbeat(local);
                assertThat(items()).as("step 6: only the managed server's own item is left").hasSize(1)
                    .allMatch(item -> item.contains("merlina-journey"));
                assertThat(facts(localId)).as("step 6: nothing on the page").isEmpty();
                assertThat(read(localId)).as("step 6: the read says nothing is missing")
                    .containsExactly("programs: no program it needs or the installer always brings is missing");

                // 7. A virtual machine on an Incus server of its is given a TPM while that machine lacks swtpm: the
                //    save is refused in the words of the missing program before any deploy, nothing of the TPM is
                //    stored, and nothing there needs swtpm yet.
                missing.add("swtpm");
                incus.set(HostModel.NAME, "programs-journey-incus");
                incus.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
                incus.set(HostModel.MODE, HostModel.MODE_LOCAL);
                incus.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
                incus.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
                hosts.save(incus);
                HostFixtures.acknowledgePosture(incus);
                HostPreflight.store("programs-journey-incus", new HostPreflight.Report(
                    List.of(new HostPreflight.Check("daemon", HostPreflight.STATUS_PASS, true, "ok")),
                    Map.of(HostPreflight.MEM_TOTAL_FACT, 65536L * 1024 * 1024), true, Now.instant(), null));
                int incusId = incus.get(HostModel.ID);
                answeredHere.add(incusId);
                vm.set(InstanceModel.NAME, "programs-journey-vm");
                vm.set(InstanceModel.KIND, "hohenheim:vm");
                vm.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "debian/12",
                    "memory_limit_mb", 256)));
                vm.set(InstanceModel.HOST_ID, incusId);
                instances.save(vm);
                int vmId = vm.get(InstanceModel.ID);
                Row withTpm = instances.findById(vmId);
                Map<String, Object> tpm = new LinkedHashMap<>(InstanceModel.settingsOf(withTpm));
                tpm.put("tpm", true);
                withTpm.set(InstanceModel.SETTINGS, tpm);
                Violations refusedTpm = catchThrowableOfType(Violations.class, () -> instances.save(withTpm));
                assertThat((Object) refusedTpm).as("step 7: the TPM is refused").isNotNull();
                assertThat(words(refusedTpm.all().get(0).message())).as("step 7: in the exact words")
                    .isEqualTo("swtpm is not installed on programs-journey-incus, so no virtual machine there can"
                        + " have a TPM. Install it with Install what is missing on the page of programs-journey-incus.");
                assertThat(InstanceModel.settingsOf(instances.findById(vmId))).as("step 7: nothing of it is stored")
                    .doesNotContainKey("tpm");
                assertThat(ProgramUses.GUEST_TPM.neededOn(hosts.findById(incusId)))
                    .as("step 7: nothing there needs swtpm yet").isEmpty();

                // 8. With swtpm there the TPM is kept, and from then on that server needs swtpm: its heartbeat
                //    raises it once it goes missing.
                missing.remove("swtpm");
                instances.save(withTpm);
                assertThat(InstanceModel.settingsOf(instances.findById(vmId))).as("step 8: the TPM is kept")
                    .containsEntry("tpm", true);
                assertThat(ProgramUses.GUEST_TPM.neededOn(hosts.findById(incusId)))
                    .as("step 8: the server needs swtpm for it").containsExactly(ServerPrograms.SWTPM);

                // 9. (S1, S2) Its privileged helper was older when the last heartbeat read git missing; the helper is
                //    brought level by hand and git installed. The next read of the server asks the helper again and
                //    finds it level, and it never reads the programs itself: that is the heartbeat's work (shell
                //    calls, drives written, a disk pool settled), which a page read must not do (S2).
                missing.clear();
                missing.add("git");
                heartbeat(local);
                Runnable older = () -> HostPreflight.storeCheck(hosts.findById(localId), PrivilegedHelperCheck.NAME,
                    PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(1),
                        PrivilegedHelperCheck.levelCommand(hosts.findById(localId))));
                older.run();
                missing.clear();
                HostShell levelled = new HostShell() {
                    @Override
                    public HostShell.Result run(String script, long timeoutSeconds) {
                        if (script.contains(PrivilegedHelper.Verb.HELPER_VERSION.token())) {
                            return new HostShell.Result(0, PrivilegedHelper.VERSION + " 1");
                        }
                        return local.run(script, timeoutSeconds);
                    }

                    @Override
                    public boolean elevated() {
                        return false;
                    }
                };
                HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), localId)
                    ? levelled : real.of(server));
                //    9a. Through the server's registered read: the helper reads level; this served app runs no task
                //        service, so no heartbeat could be asked and the read promises no fresh reading.
                Map<String, String> after = McpCalls.readLines(HostModel.MODEL_ID, localId, TenantConduits.operator());
                assertThat(after.get(PrivilegedHelperCheck.READ_LINE)).as("step 9a: the helper is read level")
                    .contains("version " + PrivilegedHelper.VERSION).doesNotContain("older");
                assertThat(after).as("step 9a: no heartbeat to ask here, so no fresh reading is promised")
                    .doesNotContainKey(PrivilegedHelperCheck.READING_AGAIN_LINE);
                assertThat(read(localId)).as("step 9a: THE ASSERTION, the read did not read the programs itself")
                    .anyMatch(line -> line.startsWith("program git: not installed (package git)"));
                //    9b. Older again, read where a heartbeat can be asked: it asks exactly this server's heartbeat
                //        once, and says the fresh reading is on its way.
                older.run();
                List<Integer> heartbeats = new ArrayList<>();
                Map<String, List<RecordReadLines.Line>> asking = PrivilegedHelperCheck.readLines(
                    List.of(String.valueOf(localId)), TenantConduits.operator(), server -> {
                        heartbeats.add(server.get(HostModel.ID));
                        return true;
                    });
                assertThat(heartbeats).as("step 9b: the heartbeat of this server was asked, once")
                    .containsExactly(localId);
                assertThat(asking.get(String.valueOf(localId))).extracting(line -> line.name() + ": " + line.value())
                    .as("step 9b: the read says the helper is level and the fresh reading is on its way")
                    .contains(PrivilegedHelperCheck.READING_AGAIN_LINE + ": Being read again now that its"
                        + " privileged helper is level: what the last reading could not see shows here once this"
                        + " reading is done.");
                //    9c. The heartbeat runs (as its task does): git is no longer missing, and the next read asks no
                //        heartbeat and promises nothing, as the helper's stored check now passes.
                heartbeat(local);
                assertThat(read(localId)).as("step 9c: the heartbeat read the programs with the level helper")
                    .containsExactly("programs: no program it needs or the installer always brings is missing");
                Map<String, List<RecordReadLines.Line>> settled = PrivilegedHelperCheck.readLines(
                    List.of(String.valueOf(localId)), TenantConduits.operator(), server -> {
                        heartbeats.add(server.get(HostModel.ID));
                        return true;
                    });
                assertThat(heartbeats).as("step 9c: no second heartbeat asked").hasSize(1);
                assertThat(settled.get(String.valueOf(localId))).extracting(RecordReadLines.Line::name)
                    .as("step 9c: and no fresh reading promised").containsExactly(PrivilegedHelperCheck.READ_LINE);
                HostPreflight.storeCheck(hosts.findById(localId), PrivilegedHelperCheck.NAME, null);

                // 10. (C3) git and curl are missing; an operator runs Install what is missing on the server: one
                //     background run, one call of the helper's arm naming exactly those two programs (names, never
                //     packages), both installed, and the run says so per program. The heartbeat it asks reads the
                //     server again (run here as its task would): nothing is missing, and the action is offered no more.
                Set<String> failing = new LinkedHashSet<>();
                List<String> installs = new ArrayList<>();
                HostShell installing = new HostShell() {
                    @Override
                    public HostShell.Result run(String script, long timeoutSeconds) {
                        if (!script.contains(PrivilegedHelper.Verb.PROGRAMS_INSTALL.token())) {
                            return levelled.run(script, timeoutSeconds);
                        }
                        installs.add(script);
                        StringBuilder said = new StringBuilder();
                        for (ServerProgram program : ServerPrograms.REGISTRY) {
                            String command = program.command();
                            if (!script.contains(" " + HostShell.quote(command))) {
                                continue;
                            }
                            if (failing.contains(command)) {
                                said.append("failed ").append(command).append(" E: Unable to locate package ")
                                    .append(program.debianPackage()).append('\n');
                            } else {
                                said.append(missing.remove(command) ? "installed " : "present ").append(command)
                                    .append('\n');
                            }
                        }
                        return new HostShell.Result(0, said.toString());
                    }

                    @Override
                    public boolean elevated() {
                        return false;
                    }
                };
                HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), localId)
                    ? installing : real.of(server));
                missing.addAll(List.of("git", "curl"));
                heartbeat(local);
                assertThat(read(localId)).as("step 10: the read lists both")
                    .anyMatch(line -> line.startsWith("program git: not installed"))
                    .anyMatch(line -> line.startsWith("program curl: not installed"));
                Long runId = OperationPipeline.invoke(OperationRequest.of(HostParts.INSTALL_MISSING_PROGRAMS,
                        CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                    .subjectKeys(List.of(String.valueOf(localId))).invocation(Uuids.v7())).run();
                assertThat(runId).as("step 10: a run to follow").isNotNull();
                OperationRun ended = ended(runId);
                assertThat(ended).as("step 10: the run ended").isNotNull();
                assertThat(ended.status()).as("step 10: it succeeded").isEqualTo(OperationRunStatus.SUCCEEDED);
                assertThat(words(Objects.requireNonNull(ended.outcome()))).as("step 10: per program, in words")
                    .isEqualTo("git is installed on " + own + " now (package git). curl is installed on " + own
                        + " now (package curl).");
                assertThat(installs).as("step 10: the helper's arm was called once, by the two names").hasSize(1)
                    .allMatch(script -> script.contains("programs-install 'git' 'curl'"));
                heartbeat(local);
                assertThat(read(localId)).as("step 10: the next reading finds nothing missing")
                    .containsExactly("programs: no program it needs or the installer always brings is missing");
                assertThat(ServerProgramCheck.installable(hosts.findById(localId))).as("step 10: nothing left to offer")
                    .isEmpty();

                // 10a. Asked again with nothing left, the install is refused for this server in words saying nothing
                //      is missing that Hohenheim installs there: never the bare not-applicable answer, which an MCP
                //      call words as "Nothing here is named SR1" of a server that exists (found 2026-12-07).
                installs.clear();
                DomainRefusal nothingLeft = catchThrowableOfType(DomainRefusal.class, () -> OperationPipeline.invoke(
                    OperationRequest.of(HostParts.INSTALL_MISSING_PROGRAMS, CmsPlacementSurface.ADMIN_ACTION)
                        .caller(TenantConduits.operator()).subjectKeys(List.of(String.valueOf(localId)))
                        .invocation(Uuids.v7())).run());
                assertThat(nothingLeft).as("step 10a: refused").isNotNull();
                assertThat(nothingLeft.is(ZenitRefusalReason.OPERATION_UNAVAILABLE))
                    .as("step 10a: as unavailable, not as a server that is not there").isTrue();
                assertThat(words(nothingLeft.shown())).as("step 10a: in the exact words")
                    .isEqualTo("Nothing is missing on " + own + " that Hohenheim can install there.");
                assertThat(installs).as("step 10a: the helper was never asked").isEmpty();

                // 11. The package manager fails for curl: git is installed all the same, curl is said to have failed
                //     with the package manager's last line, and the server's heartbeat is asked once to read it again.
                missing.addAll(List.of("git", "curl"));
                failing.add("curl");
                heartbeat(local);
                installs.clear();
                List<Integer> askedAgain = new ArrayList<>();
                ServerProgramInstall.Done partly = ServerProgramInstall.install(hosts.findById(localId), installing,
                    server -> askedAgain.add(server.get(HostModel.ID)));
                assertThat(partly.outcomes()).extracting(outcome -> outcome.program().command() + " "
                        + outcome.said().token() + " " + outcome.line())
                    .as("step 11: git installed, curl failed with the last line")
                    .containsExactly("git installed ", "curl failed E: Unable to locate package curl");
                assertThat(words(ServerProgramInstall.words(partly, own))).as("step 11: the run's words")
                    .isEqualTo("git is installed on " + own + " now (package git). curl could not be installed on "
                        + own + " (package curl): E: Unable to locate package curl. " + own + " is being read again"
                        + " now: its page says what is still missing once that reading is done.");
                assertThat(askedAgain).as("step 11: its heartbeat was asked once").containsExactly(localId);
                heartbeat(local);
                assertThat(read(localId)).as("step 11: only curl is still missing").hasSize(1)
                    .allMatch(line -> line.startsWith("program curl: not installed (package curl)"));

                // 11b. (H1 point 3) The same failure through the operation: git is installed and curl is not, so the
                //      run ends FAILED, never "succeeded", in its words per program, its step left undone.
                missing.add("git");
                heartbeat(local);
                installs.clear();
                Long failedRun = OperationPipeline.invoke(OperationRequest.of(HostParts.INSTALL_MISSING_PROGRAMS,
                        CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                    .subjectKeys(List.of(String.valueOf(localId))).invocation(Uuids.v7())).run();
                OperationRun partlyRun = ended(Objects.requireNonNull(failedRun));
                assertThat(partlyRun).as("step 11b: the run ended").isNotNull();
                assertThat(partlyRun.status()).as("step 11b: it failed").isEqualTo(OperationRunStatus.FAILED);
                assertThat(words(Objects.requireNonNull(partlyRun.outcome()))).as("step 11b: in its words, per program")
                    .isEqualTo("git is installed on " + own + " now (package git). curl could not be installed on "
                        + own + " (package curl): E: Unable to locate package curl.");
                assertThat(partlyRun.leftAnyUndone()).as("step 11b: its step is left undone").isTrue();
                assertThat(installs).as("step 11b: the helper's arm was called once").hasSize(1);

                // 12. A name outside what the installer installs, an undeclared one or one that comes with its
                //     storage, is refused before the helper is asked anything.
                installs.clear();
                for (List<String> names : List.of(List.of("curl", "nc"), List.of("zfs"))) {
                    assertThat(catchThrowableOfType(IllegalArgumentException.class,
                        () -> ServerProgramInstall.run(installing, names)))
                        .as("step 12: %s is refused", names).isNotNull();
                }
                assertThat(installs).as("step 12: the helper was never asked").isEmpty();

                // 13. A tenant is refused before anything runs.
                UUID tenantId = ApiSupport.user("programs-journey-tenant@hohenheim.local", "Programs Tenant");
                tenant = tenantId;
                Throwable refusedTenant = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(
                        HostParts.INSTALL_MISSING_PROGRAMS, CmsPlacementSurface.ADMIN_ACTION)
                    .caller(AccessContext.of(TenantConduits.stubFor(new UserPrincipal(tenantId, "Programs Tenant"))))
                    .subjectKeys(List.of(String.valueOf(localId))).invocation(Uuids.v7())).run());
                assertThat(refusedTenant).as("step 13: the tenant is refused").isInstanceOf(DomainRefusal.class);
                assertThat(installs).as("step 13: the helper was never asked").isEmpty();

                // 14. (C3 point 5) The stored check said a newer helper exists; the helper was brought level since. The
                //     next read asks it again at once and no longer tells the operator to run what was just run.
                HostPreflight.storeCheck(hosts.findById(localId), PrivilegedHelperCheck.NAME,
                    PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(PrivilegedHelper.VERSION - 1),
                        PrivilegedHelperCheck.levelCommand(hosts.findById(localId))));
                assertThat(words(Objects.requireNonNull(HostPreflight.storedFinding(hosts.findById(localId),
                    PrivilegedHelperCheck.NAME)))).as("step 14: it said a newer helper exists")
                    .contains("Version " + PrivilegedHelper.VERSION + " exists");
                Map<String, String> levelledRead = McpCalls.readLines(HostModel.MODEL_ID, localId,
                    TenantConduits.operator());
                assertThat(levelledRead.get(PrivilegedHelperCheck.READ_LINE)).as("step 14: asked again, level now")
                    .isEqualTo("Its privileged helper is version " + PrivilegedHelper.VERSION + ", what this"
                        + " Hohenheim asks of it.");
                HostPreflight.storeCheck(hosts.findById(localId), PrivilegedHelperCheck.NAME, null);

                // 15. (H1 points 3 and 4) curl is missing and the helper is version 14, which does all else but cannot
                //     install from the service on its own machine: the read says so in the words that name the
                //     action, and Install what is missing is refused before a run starts, the helper never asked.
                int[] helperAt = {14};
                HostShell aged = new HostShell() {
                    @Override
                    public HostShell.Result run(String script, long timeoutSeconds) {
                        if (script.contains(PrivilegedHelper.Verb.HELPER_VERSION.token())
                                && !script.contains(PrivilegedHelper.Verb.PROGRAMS_INSTALL.token())) {
                            return new HostShell.Result(0, helperAt[0] + " 1");
                        }
                        return installing.run(script, timeoutSeconds);
                    }

                    @Override
                    public boolean elevated() {
                        return false;
                    }
                };
                HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), localId)
                    ? aged : real.of(server));
                heartbeat(local);
                assertThat(ServerProgramCheck.installable(hosts.findById(localId))).extracting(ServerProgram::command)
                    .as("step 15: curl is installable").containsExactly("curl");
                PrivilegedHelperCheck.askAndStore(hosts.findById(localId));
                String helperSays = words(Objects.requireNonNull(HostPreflight.storedFinding(hosts.findById(localId),
                    PrivilegedHelperCheck.NAME)));
                assertThat(helperSays).as("step 15: the read names the action and the version it needs")
                    .startsWith("Its privileged helper is version 14, which does all else this Hohenheim asks of it,"
                        + " but installing the programs this server lacks needs version 15: Install what is missing"
                        + " is refused until it is level. Bring it level with: ");
                installs.clear();
                DomainRefusal notYet = catchThrowableOfType(DomainRefusal.class, () -> OperationPipeline.invoke(
                    OperationRequest.of(HostParts.INSTALL_MISSING_PROGRAMS, CmsPlacementSurface.ADMIN_ACTION)
                        .caller(TenantConduits.operator()).subjectKeys(List.of(String.valueOf(localId)))
                        .invocation(Uuids.v7())).run());
                assertThat(notYet).as("step 15: refused before a run starts").isNotNull();
                assertThat(words(notYet.shown())).as("step 15: in words naming the helper's state")
                    .isEqualTo("Nothing can be installed on " + own + " until its privileged helper can install"
                        + " programs. " + helperSays);
                assertThat(installs).as("step 15: the helper was never asked").isEmpty();

                // 15b. (S3 point 4) The helper's stored check carries a finding this build does not know (a newer
                //      Hohenheim's): Install what is missing is refused in its stored words, never offered.
                HostPreflight.storeCheck(hosts.findById(localId), PrivilegedHelperCheck.NAME, new HostPreflight.Check(
                    PrivilegedHelperCheck.NAME, HostPreflight.STATUS_WARN, false, "A finding of a newer Hohenheim"));
                Microcopy unknown = PrivilegedHelperCheck.installRefusal(hosts.findById(localId));
                assertThat(unknown).as("step 15b: refused").isNotNull();
                assertThat(words(Objects.requireNonNull(unknown))).as("step 15b: in the stored words")
                    .contains("A finding of a newer Hohenheim");

                // 16. (H1 point 4) Nothing is missing and the helper is one version older than the drive reads of its
                //     heartbeat answer whole (43: each drive's own temperature limit), though it does all this
                //     server's work needs: the read says so, never "nothing this server uses needs it" (Gobelijn, a
                //     helper 36 beside a jar of 44, 2026-12-16). Brought level, the next read asks the heartbeat once,
                //     so the drive lines the old helper could not fill are read again; so does a passing helper whose
                //     version rose since.
                missing.clear();
                heartbeat(local);
                assertThat(StorageAreas.helperNeeded(hosts.findById(localId))).as("step 16: this server's work needs no"
                    + " more than 8").isLessThanOrEqualTo(8);
                assertThat(PrivilegedHelper.heartbeatWanted()).as("step 16: its drive reads whole need 43")
                    .isEqualTo(PrivilegedHelper.TEMPERATURE_LIMIT_SINCE);
                helperAt[0] = PrivilegedHelper.heartbeatWanted() - 1;
                PrivilegedHelperCheck.askAndStore(hosts.findById(localId));
                assertThat(words(Objects.requireNonNull(HostPreflight.storedFinding(hosts.findById(localId),
                    PrivilegedHelperCheck.NAME)))).as("step 16: the read says what the older helper cannot read")
                    .startsWith("Its privileged helper is version 42, which does all this Hohenheim's work here needs,"
                        + " but reading this server's drives and their health whole needs version 43: until it is level"
                        + " some of it reads as not known or assumed.");
                helperAt[0] = PrivilegedHelper.VERSION;
                List<Integer> readAgain = new ArrayList<>();
                Predicate<Row> counting = server -> {
                    readAgain.add(server.get(HostModel.ID));
                    return true;
                };
                PrivilegedHelperCheck.readLines(List.of(String.valueOf(localId)), TenantConduits.operator(), counting);
                assertThat(readAgain).as("step 16: level now, the heartbeat is asked once").containsExactly(localId);
                HostPreflight.storeCheck(hosts.findById(localId), PrivilegedHelperCheck.NAME,
                    PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(PrivilegedHelper.heartbeatWanted()),
                        PrivilegedHelperCheck.levelCommand(hosts.findById(localId))));
                assertThat(HostPreflight.storedFindingOf(hosts.findById(localId), PrivilegedHelperCheck.NAME))
                    .as("step 16: a passing helper 9 that says a newer one exists")
                    .isEqualTo(PreflightFinding.HELPER_UPDATE_AVAILABLE);
                PrivilegedHelperCheck.readLines(List.of(String.valueOf(localId)), TenantConduits.operator(), counting);
                assertThat(readAgain).as("step 16: its version rose, so the heartbeat is asked again")
                    .containsExactly(localId, localId);
                HostPreflight.storeCheck(hosts.findById(localId), PrivilegedHelperCheck.NAME, null);

                // 17. (S3 point 1) The Incus server's heartbeat reads it while swtpm is installed: its read of the
                //     programs came first and is held there, the install finishes, and ten asks meet the run under
                //     way. Once it ends, exactly one more run starts by itself, and the read says nothing is missing.
                missing.clear();
                missing.add("swtpm");
                FakeIncusSocket incusDaemon = incusDaemon();
                Row reached = hosts.findById(incusId);
                reached.set(HostModel.INCUS_URL, incusDaemon.url());
                hosts.save(reached);
                AtomicInteger reads = new AtomicInteger();
                CountDownLatch inRead = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                HostShell held = (script, timeoutSeconds) -> {
                    if (!script.contains(HostStorage.MARK)) {
                        return new HostShell.Result(0, "");
                    }
                    String said = answer(missing);
                    if (reads.incrementAndGet() == 1) {
                        inRead.countDown();
                        ThreadWaits.hold(release);
                    }
                    return new HostShell.Result(0, HostStorage.MARK + ServerProgramCheck.PART + "\n" + said + "\n"
                        + HostStorage.STATUS + "0\n" + HostStorage.MARK + HostStorage.END + "\n");
                };
                HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), incusId)
                    ? held : real.of(server));
                TaskService tasks = TaskRuntime.start(APP.database());
                try {
                    // The runtime's stop below ends this opt-in with the rest of it.
                    TaskRuntime.optIn(ReapIncusControllers.ID);
                    assertThat(ServerHeartbeats.askNow(hosts.findById(incusId))).as("step 17: the heartbeat starts")
                        .isTrue();
                    ThreadWaits.await(inRead, Duration.ofSeconds(20), "step 17: the heartbeat reads the server");
                    missing.clear();
                    for (int ask = 1; ask <= 10; ask++) {
                        assertThat(ServerHeartbeats.askNow(hosts.findById(incusId)))
                            .as("step 17: ask %s is owed a reading", ask).isTrue();
                    }
                    release.countDown();
                    assertThat(tasks.awaitIdle(Duration.ofSeconds(30))).as("step 17: the heartbeats settle").isTrue();
                    assertThat(reads.get()).as("step 17: the held run and exactly one more").isEqualTo(2);
                    assertThat(read(incusId)).as("step 17: the read says nothing is missing")
                        .containsExactly("programs: no program it needs or the installer always brings is missing");
                } finally {
                    release.countDown();
                    TaskRuntime.stop();
                    try {
                        incusDaemon.close();
                    } catch (IOException unclosed) {
                        throw new UncheckedIOException(unclosed);
                    }
                }

                // 18. (D1, lambik 2026-12-05) One machine, two records: the controller's own and its Incus server's,
                //     whose record still holds the line an older Hohenheim wrote ("version N-1, what this Hohenheim
                //     asks of it") after a deploy raised the helper. Red before: the boot's ask of the controller's
                //     own record left the Incus record's line as it was, so its restart was refused for a helper that
                //     did it, and its read said a level that was no longer true.
                int restartSince = PrivilegedHelper.Verb.SERVER_RESTART.since();
                HostPreflight.Check olderLine = HostPreflight.Check.of(PrivilegedHelperCheck.NAME,
                    HostPreflight.STATUS_PASS, false,
                    PreflightFinding.HELPER_LEVEL.with("installed", restartSince - 1));
                helperAt[0] = PrivilegedHelper.VERSION;
                HostShell.SHELLS.install(server -> server != null && (Objects.equals(server.get(HostModel.ID), localId)
                    || Objects.equals(server.get(HostModel.ID), incusId)) ? aged : real.of(server));
                HostPreflight.storeCheck(hosts.findById(incusId), PrivilegedHelperCheck.NAME, olderLine);
                PrivilegedHelperCheck.askLocal();
                assertThat(installedOf(incusId)).as("step 18: THE ASSERTION, the boot's ask of this machine's helper"
                    + " stores its answer on the machine's Incus record too").isEqualTo(PrivilegedHelper.VERSION);
                HostPreflight.storeCheck(hosts.findById(incusId), PrivilegedHelperCheck.NAME, olderLine);
                assertThat(PrivilegedHelperCheck.verbRefusal(hosts.findById(incusId),
                    PrivilegedHelper.Verb.SERVER_RESTART)).as("step 18: an offer judges the stored line").isNotNull();
                assertThat(installedOf(incusId)).as("step 18: and asks the server nothing")
                    .isEqualTo(restartSince - 1);
                Row restartRecord = PrivilegedHelperCheck.askedForVerb(hosts.findById(incusId),
                    PrivilegedHelper.Verb.SERVER_RESTART);
                assertThat(PrivilegedHelperCheck.verbRefusal(restartRecord, PrivilegedHelper.Verb.SERVER_RESTART))
                    .as("step 18: the restart that runs judges the helper as it is now, by one ask").isNull();
                assertThat(installedOf(incusId)).as("step 18: stored").isEqualTo(PrivilegedHelper.VERSION);
                assertThat(McpCalls.readLines(HostModel.MODEL_ID, incusId, TenantConduits.operator())
                        .get(PrivilegedHelperCheck.READ_LINE))
                    .as("step 18: its read says the line that ask stored")
                    .isEqualTo("Its privileged helper is version " + PrivilegedHelper.VERSION + ", what this"
                        + " Hohenheim asks of it.");
                helperAt[0] = restartSince - 1;
                HostPreflight.storeCheck(hosts.findById(incusId), PrivilegedHelperCheck.NAME, olderLine);
                Row stillOlder = PrivilegedHelperCheck.askedForVerb(hosts.findById(incusId),
                    PrivilegedHelper.Verb.SERVER_RESTART);
                Microcopy olderRefusal = PrivilegedHelperCheck.verbRefusal(stillOlder,
                    PrivilegedHelper.Verb.SERVER_RESTART);
                assertThat(olderRefusal).as("step 18: a helper that really is older is refused").isNotNull();
                assertThat(words(Objects.requireNonNull(olderRefusal))).as("step 18: in the words of what it is now")
                    .startsWith("This needs version " + restartSince + " of the privileged helper of")
                    .contains("version " + (restartSince - 1));
                // 18b. (Robbedoes 2026-12-06) A helper that cannot be asked again keeps its older line, which its read
                //      judges against the version this Hohenheim asks now, never as the level an older one asked.
                HostShell unreachable = new HostShell() {
                    @Override
                    public HostShell.Result run(String script, long timeoutSeconds) {
                        return new HostShell.Result(255, "ssh: connect to host: Connection refused");
                    }

                    @Override
                    public boolean elevated() {
                        return false;
                    }
                };
                HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), incusId)
                    ? unreachable : real.of(server));
                HostPreflight.storeCheck(hosts.findById(incusId), PrivilegedHelperCheck.NAME, olderLine);
                assertThat(McpCalls.readLines(HostModel.MODEL_ID, incusId, TenantConduits.operator())
                        .get(PrivilegedHelperCheck.READ_LINE))
                    .as("step 18b: its read says the older version, never as what this Hohenheim asks")
                    .contains("version " + (restartSince - 1)).doesNotContain("what this Hohenheim asks of it");
                assertThat(installedOf(incusId)).as("step 18b: its stored line is left as it was")
                    .isEqualTo(restartSince - 1);
                HostPreflight.storeCheck(hosts.findById(localId), PrivilegedHelperCheck.NAME, null);
                HostPreflight.storeCheck(hosts.findById(incusId), PrivilegedHelperCheck.NAME, null);
            } finally {
                HostShell.SHELLS.restoreInstalled(shellsBefore);
                if (linked != null) {
                    PeerRecords.forget(linked.toString());
                    HardDeletes.byId(Models.get(LinkedServerModel.class), linked);
                }
                if (tenant != null) {
                    HardDeletes.byId(Models.get(UserModel.class), tenant);
                }
                if (app.get(InstanceModel.ID) != null) {
                    HardDeletes.byId(instances, app.get(InstanceModel.ID));
                }
                if (vm.get(InstanceModel.ID) != null) {
                    HardDeletes.byId(instances, vm.get(InstanceModel.ID));
                }
                if (incus.get(HostModel.ID) != null) {
                    HardDeletes.byId(hosts, incus.get(HostModel.ID));
                }
                localBefore.restore();
            }
        });
    }

    /** @return the helper version the server's stored check names, null for none */
    private static Integer installedOf(int serverId) {
        Object installed = HostPreflight.storedFindingArg(Objects.requireNonNull(
            Models.get(HostModel.class).findById(serverId)), PrivilegedHelperCheck.NAME, "installed");
        return installed == null ? null : Integer.valueOf(String.valueOf(installed));
    }


    /** @return a fake Incus daemon on a unix socket of its own */
    private static FakeIncusSocket incusDaemon() {
        try {
            return FakeIncusSocket.start();
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }
    /** @return what the program check prints on a machine lacking {@code missing} and holding every other program */
    private static String answer(Set<String> missing) {
        StringBuilder printed = new StringBuilder();
        for (ServerProgram program : ServerPrograms.REGISTRY) {
            printed.append(missing.contains(program.command()) ? "missing " : "present ").append(program.command())
                .append('\n');
        }
        return printed.toString();
    }

    /** One heartbeat of the controller's own server, its read answered by {@code shell}'s program check alone. */
    private static void heartbeat(HostShell shell) {
        Row local = Models.get(HostModel.class).findById(HostModel.localHostId());
        String printed = HostStorage.MARK + ServerProgramCheck.PART + "\n"
            + shell.run(ServerProgramCheck.lines(ServerPrograms.checkedOn(local))).text() + "\n" + HostStorage.STATUS
            + "0\n" + HostStorage.MARK + HostStorage.END + "\n";
        HostProbe.recordSuccess(HostModel.LOCAL_HOST_NAME, null, null, null,
            HostStorage.read((script, timeoutSeconds) -> new HostShell.Result(0, printed),
                ServerPrograms.checkedOn(local)));
    }

    /** @return the missing-program items on the dashboard, as "severity title | detail -> target" */
    private static List<String> items() {
        List<AttentionItem> items = new ArrayList<>();
        HostAttention.programsMissing(items);
        List<String> words = new ArrayList<>();
        for (AttentionItem item : items) {
            words.add(item.severity().key() + " " + words(item.title()) + " | "
                + (item.detail() == null ? "" : words(item.detail()))
                + (item.target() == null ? "" : " -> " + item.target().toUrl()));
        }
        return words;
    }

    /** @return the server page's program facts, as "label: value" */
    private static List<String> facts(int serverId) {
        List<String> facts = new ArrayList<>();
        for (WidgetFact fact : HostOverviewState.programFacts(Models.get(HostModel.class).findById(serverId), ENGLISH,
                Zenit.getMessageResolver())) {
            facts.add(fact.label() + ": " + fact.value());
        }
        return facts;
    }

    /** @return the server read's program lines, as "name: value" */
    private static List<String> read(int serverId) {
        List<String> said = new ArrayList<>();
        for (RecordReadLines.Line line : ServerProgramCheck.readLines(List.of(String.valueOf(serverId)),
                TenantConduits.operator()).getOrDefault(String.valueOf(serverId), List.of())) {
            said.add(line.name() + ": " + line.value());
        }
        return said;
    }

    private static String words(Microcopy copy) {
        return copy.resolve(ENGLISH, Zenit.getMessageResolver());
    }

    /** @return the run once it ended, null when it did not within 30 seconds */
    private static OperationRun ended(long runId) {
        try {
            return CommittedWrites.awaitValue(OperationRunModel.MODEL_ID, Duration.ofSeconds(30), () -> {
                OperationRun now = OperationRuns.of(runId, TenantConduits.operator());
                return now != null && now.status().isTerminal() ? now : null;
            });
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for run " + runId, interrupted);
        }
    }
}
