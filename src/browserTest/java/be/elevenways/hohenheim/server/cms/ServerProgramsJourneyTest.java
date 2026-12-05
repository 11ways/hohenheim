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
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.ServerProgramCheck;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.source.GitCheckout;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A program a server lacks, found by its own heartbeat instead of by a failed deploy: a quiet fact on its page and in
 * its read while nothing there needs it, an attention item once something does (on a master too, for the servers it
 * manages), the work that needs it refused in words before it starts, and all of it gone at the next heartbeat once the
 * program is there.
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
                    + " refused. Run the installer of this build on " + own + " again. -> /admin/hosts/" + localId
                    + "/open";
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
                    .isEqualTo("git is not installed on " + own + ", so the source cannot be checked out. Run the"
                        + " installer of this build on " + own + " again.");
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
                        + " repository are refused. Run the installer of this build on merlina-journey again."
                        + " -> /admin/servers");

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
                        + " have a TPM. Run the installer of this build on programs-journey-incus again.");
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
            } finally {
                HostShell.SHELLS.restoreInstalled(shellsBefore);
                if (linked != null) {
                    PeerRecords.forget(linked.toString());
                    HardDeletes.byId(Models.get(LinkedServerModel.class), linked);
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
}
