package be.elevenways.hohenheim.server.speed;

import be.elevenways.domino.server.ServerDominoFile;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SpeedRunModel;
import be.elevenways.hohenheim.model.SpeedWeeklyModel;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.cms.SpeedOperations;
import be.elevenways.hohenheim.server.cms.SpeedParts;
import be.elevenways.hohenheim.server.cms.SpeedTab;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerProgramCheck;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.HohenheimShown;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.constateur.Disturbance;
import be.elevenways.constateur.Fact;
import be.elevenways.constateur.Family;
import be.elevenways.constateur.Launcher;
import be.elevenways.constateur.LeftOutReason;
import be.elevenways.constateur.PinnedRuntime;
import be.elevenways.constateur.ReferenceTable;
import be.elevenways.constateur.ResultFile;
import be.elevenways.constateur.RunSummary;
import be.elevenways.constateur.Scratch;
import be.elevenways.constateur.Watchdog;
import be.elevenways.constateur.words.BenchWords;
import be.elevenways.zenit.browsertest.ShownText;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.lease.RunClaims;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.test.support.CommittedWrites;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.server.speed.SpeedStandIn.control;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An operator measures the controller's own server with a STAND-IN program (Constateur's real command, protocol,
 * result file, scratch file, room rule and stop over stand-in workloads, built from its test fixtures), and the Speed
 * tab, the server's read and the assistant's tool say what it measured, board FO178 screens 1 and 3; the speed view
 * then puts every machine and the computers added by hand side by side, two of them beside each other (screen 2).
 *
 * AIDEV-NOTE: the stand-in rides a download built here (a {@code constateur/bench} launcher running StandInBench on
 * this test's own classpath), handed to {@link SpeedProgram#SOURCE}; everything after that is the product's own road:
 * the real local shell unpacks it under the data folder, starts it, follows its lines, stores its process and signals
 * it. The launcher reads a mode file first, so a step can make it print a line that is no JSON, end without a word or
 * be given an option the program refuses. Scores read against the stand-in's reference (500 per workload, so a
 * processor step of 10 units in 10 ms reads 200). Another Hohenheim process is stood in for by an independent lease
 * coordinator (Leases.independent), and a follower that dies by its lease being revoked, which is what production
 * sees when a follower is lost. The stand-in's steps take no real time ({@link #machine}): a step that needs a run
 * still going slows its steps until its stop arrives, or holds its disk part on a file it removes, and a follower
 * hears its revoked lease at once ({@link #renewNow}), never after a renewal interval.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SpeedJourneyTest extends HohenheimHttpTestBase {

    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");
    private static final Duration WAIT = Duration.ofSeconds(60);

    /** A run's row in the tab's list, never its state, note or number cells. */
    private static final Pattern RUN_ROW = Pattern.compile("data-hh-speed-run(?![-\\w])");

    @Test
    void anOperatorMeasuresAServerSeesItStopsItAndTheTabClaimsOnlyWhatWasEstablished(@TempDir Path work)
            throws Exception {
        Path control = work.resolve("control.properties");
        Path mode = work.resolve("mode");
        Files.writeString(control, "");
        Files.writeString(mode, "");
        Path hold = work.resolve("disk-hold");
        // The tested folder is this run's own and starts empty: a red run before never leaves its program, its lock, a
        // result file or a stand-in still holding that lock where this one measures.
        String dataBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH,
            Files.createDirectories(work.resolve("data")).toString());
        SpeedProgram.Source sourceBefore = SpeedProgram.SOURCE.installed();
        SpeedResults.Reference referenceBefore = SpeedResults.REFERENCE.installed();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        Path archive = SpeedStandIn.pack(work, control, mode);
        String archiveSum = SpeedProgram.sha256(archive);
        AtomicReference<CountDownLatch> gate = new AtomicReference<>();
        CountDownLatch unpacking = new CountDownLatch(1);
        SpeedProgram.Source standInSource = new SpeedProgram.Source() {
            @Override
            public String sha256() {
                return archiveSum;
            }

            @Override
            public Path copy() throws IOException {
                CountDownLatch held = gate.get();
                if (held != null) {
                    // A follower frozen in its unpack, until the step lets it go on.
                    unpacking.countDown();
                    try {
                        held.await(WAIT.toSeconds(), TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted in the unpack", interrupted);
                    }
                }
                Path copy = Files.createTempFile("stand-in-", ".tar.gz");
                Files.copy(archive, copy, StandardCopyOption.REPLACE_EXISTING);
                return copy;
            }
        };
        SpeedProgram.SOURCE.install(standInSource);
        SpeedResults.REFERENCE.install(() -> ReferenceTable.Lookup.of(SpeedStandIn.reference()));
        int localId = HostModel.localHostId();
        Row local = Objects.requireNonNull(Models.get(HostModel.class).findById(localId));
        String machine = ServerMachines.keyOf(local);
        String name = SpeedProgram.nameOf(local);
        String page = "/admin/" + HohenheimSlugs.HOSTS + "/" + localId + "/page/" + HohenheimSlugs.Tab.SPEED;
        List<Integer> extra = new ArrayList<>();
        try {
            clear(localId, machine);

            // 1. Never measured: the tab offers Measure now, says no number was measured and that the weekly run is
            //    off, five figures saying "Never measured." (never "not in the last six months", which is for a
            //    machine measured longer ago), and the read says it too; nothing is stored. Every page and read of
            //    this journey also shows nothing no person would accept (ShownText).
            String never = shown(page);
            assertThat(never).as("step 1: the tab answers").contains("data-hh-speed")
                .contains("How fast " + name + " is").contains("Never measured.")
                .doesNotContain("Not measured in the last six months")
                .contains("Measured only when asked: the weekly run is off.").contains("data-hh-speed-measure")
                .contains("/invoke/hohenheim.measure_server_speed")
                .as("step 1: Measure now is a button opening its dialog, never a form above the lead")
                .doesNotContain("name=\"without_disk\"")
                .doesNotContainPattern(RUN_ROW.pattern());
            assertThat(count(never, "data-hh-speed-figure=\"")).as("step 1: five figures always").isEqualTo(5);
            assertThat(read(localId)).as("step 1: the read says no number")
                .containsEntry("speed one-core", "Never measured.")
                .containsEntry("speed when", "Never measured. Measured only when asked: the"
                    + " weekly run is off.");
            assertThat(runs(machine)).as("step 1: nothing stored").isEmpty();

            // 2. Measure now, the launcher printing a line that is no JSON first, from an environment that sets every
            //    variable the Java runtime reads (a service unit's JAVA_TOOL_OPTIONS, seen live): one run, its five
            //    steps the five numbers, its outcome in words; the program ran with the launcher's flags alone; the
            //    row holds the machine, the tested folder, the result path and the process the program said, and the
            //    summary the tab reads; the tab shows the five numbers with their sentences, the run, and what the
            //    machine said about itself in seven lines; nothing stays behind.
            machine(control);
            Files.writeString(mode, "noise");
            HostShell.SHELLS.install(SpeedStandIn.withJavaOptions(HostShell.SHELLS.require()));
            OperationRun first;
            try {
                first = measure(localId, false);
            } finally {
                HostShell.SHELLS.restoreInstalled(shellsBefore);
            }
            Files.writeString(mode, "");
            assertThat(ResultFile.fromJson(Objects.requireNonNull(newest(machine).get(SpeedRunModel.RESULT))).facts()
                .get(Fact.RUNTIME_FLAGS.key())).as("step 2: the flags the result reports are the launcher's alone")
                .isEqualTo(PinnedRuntime.FLAGS);
            assertThat(words(Objects.requireNonNull(first.outcome()))).as("step 2: the run says how it ended")
                .isEqualTo(name + ": Measured");
            assertThat(first.stepsDone()).as("step 2: five numbers, five steps").isEqualTo(5L);
            Row stored = newest(machine);
            assertThat(stored.get(SpeedRunModel.MACHINE)).as("step 2: the machine").isEqualTo(machine);
            assertThat((String) stored.get(SpeedRunModel.FOLDER)).as("step 2: the folder as the machine resolved it")
                .isEqualTo(DataDirectory.path().toRealPath().toString());
            assertThat((String) stored.get(SpeedRunModel.RESULT_PATH)).as("step 2: the result path it ran with")
                .isEqualTo(DataDirectory.path().toRealPath() + "/" + SpeedProgram.HOME + "/run-"
                    + stored.get(SpeedRunModel.ID)
                    + "-" + stored.get(SpeedRunModel.FOLLOWER) + ".json");
            assertThat((Long) stored.get(SpeedRunModel.PID)).as("step 2: the process it said, stored").isPositive();
            assertThat((String) stored.get(SpeedRunModel.SUMMARY)).as("step 2: the summary written once")
                .contains("\"one-core\"");
            Map<String, String> measured = read(localId);
            assertThat(measured.get("speed one-core")).as("step 2: one core against the stand-in's reference")
                .startsWith("200. 2 times the reference. Varies ");
            assertThat(measured.get("speed all-cores")).as("step 2: all cores names the threads it ran on")
                .contains(". 1 core. Varies ");
            assertThat(measured.get("speed disk")).as("step 2: the disk number and what it is")
                .startsWith("20. Reading and writing large and small blocks.");
            assertThat(measured.get("speed safe-writes")).as("step 2: safe writes, what it is")
                .contains("What a database feels when it saves.");
            assertThat(measured.get("speed run 1")).as("step 2: the run in the read").contains("Asked by ")
                .contains("One core 200");
            String afterFirst = shown(page);
            assertThat(count(afterFirst, "data-hh-speed-figure=\"")).as("step 2: five figures").isEqualTo(5);
            assertThat(RUN_ROW.matcher(afterFirst).results().count()).as("step 2: one run listed").isEqualTo(1);
            assertThat(afterFirst).as("step 2: the scale is the stand-in's provisional one")
                .contains("A provisional scale")
                .as("step 2: what it said about itself").contains("What " + name + " said about itself at the last run")
                .contains("Stand-in CPU 9000").contains("kernel 6.12.48").contains("Workloads version 1")
                .contains("data-hh-speed-fact=\"Tested folder\"").contains("data-hh-speed-fact=\"Benchmark\"");
            assertThat(count(afterFirst, "data-hh-speed-fact=\"")).as("step 2: the board's seven lines")
                .isEqualTo(7);
            assertThat(leftovers()).as("step 2: no scratch file and no result file stay").isEmpty();
            assertThat(controllerCopies()).as("step 2: the controller keeps no copy of the download").isEmpty();

            // 3. Stop measuring: a slow run is stopped through the operation once its process is stored by the
            //    run's own road; SIGTERM reaches it (exit 4), it ends "Stopped", keeps nothing and leaves nothing.
            //    A process whose command line names another run's result path is never signalled.
            machine(control, "stepMillis", "40");
            long slow = start(localId, false);
            Poll.until("step 3: the slow run's process is stored", WAIT, () -> pidOf(machine) != null);
            assertThat(shown(page)).as("step 3: the tab while it runs").contains("data-hh-speed-running");
            assertThat(words(stop(localId))).as("step 3: the stop was delivered, in words")
                .isEqualTo(name + "'s measurement was asked to stop; it removes its file.");
            OperationRun stopped = ended(slow);
            assertThat(words(Objects.requireNonNull(stopped.outcome()))).as("step 3: stopped")
                .isEqualTo(name + ": Stopped");
            assertThat(newest(machine).get(SpeedRunModel.RESULT)).as("step 3: a stopped run keeps nothing")
                .isNull();
            assertThat(leftovers()).as("step 3: nothing stays in the data folder").isEmpty();
            RunningProcess sleeper = Objects.requireNonNull(HostShell.local().start("exec sleep 30",
                Duration.ofMinutes(1)));
            assertThat(SpeedProgram.ask(HostShell.local(), "/nowhere/" + SpeedProgram.HOME + "/run-1.json", true,
                false))
                .as("step 3: no process of that run lives here").isEqualTo(SpeedProgram.Seen.GONE);
            assertThat(sleeper.isAlive()).as("step 3: and another process is never signalled").isTrue();
            sleeper.stop();
            sleeper.close();

            // 4. Too little room (Jelle's ruling): the program leaves the disk part out in its own numbers and
            //    measures the rest (exit 3); the run is stored, the disk numbers keep their earlier values with
            //    their date, and an alert and the run list say why, in the program's numbers.
            machine(control, "freeBytes", "5000000000");
            OperationRun roomy = measure(localId, false);
            assertThat(words(Objects.requireNonNull(roomy.outcome()))).as("step 4: the rest is measured")
                .isEqualTo(name + ": Measured in part");
            String room = shown(page);
            assertThat(room).as("step 4: the disk part not measured, in the program's numbers")
                .contains("data-hh-speed-left-out").contains("The disk part of " + name + " was not measured")
                .contains("to stay free there").contains("The rest was measured")
                .as("step 4: no refusal and no second button beside it (the choice stays in Measure now's dialog)")
                .doesNotContain("data-hh-speed-refused").doesNotContain("data-hh-speed-without-disk");
            Map<String, String> kept = read(localId);
            assertThat(kept.get("speed disk")).as("step 4: the disk number kept, dated").startsWith("20. ")
                .contains("Measured on ");
            assertThat(kept.get("speed one-core")).as("step 4: one core is this run's").startsWith("200. ")
                .doesNotContain("Measured on");
            assertThat(kept.get("speed run 1")).as("step 4: the run says the disk part was not measured and why")
                .contains("Disk part not measured: Too little room");
            assertThat(kept.get("speed left-out")).as("step 4: the read says it too")
                .contains("The disk part of " + name + " was not measured");

            // 4b. A machine whose only run is clean, a few of its passes disturbed (too few to set a number), and
            //     whose disk part was left out for room: the run reads "Clean" without naming what disturbed those
            //     passes, and the disk, never measured on it, reads "Never measured" with why, never "not in the
            //     last six months" (Daystrom's disk on Starfleet). The same words on its tab.
            int cleanServer = server("speed-clean");
            extra.add(cleanServer);
            Row roomRun = newest(machine);
            RunSummary roomSummary = Objects.requireNonNull(RunSummary.parse(roomRun.get(SpeedRunModel.SUMMARY)));
            RunSummary cleanSummary = new RunSummary(roomSummary.workloadSet(), roomSummary.durationSeconds(),
                Disturbance.Judgement.State.CLEAN.key(), List.of(Disturbance.Reason.CPU_CONTENDED.key()),
                roomSummary.families(), null, Map.of(), List.of(), List.of());
            SpeedRunModel cleanRuns = Models.get(SpeedRunModel.class);
            Row cleanRun = cleanRuns.createEmptyRow();
            cleanRun.set(SpeedRunModel.MACHINE, "speed-clean.invalid");
            cleanRun.set(SpeedRunModel.TRIGGER, SpeedRuns.Trigger.PERSON.key());
            cleanRun.set(SpeedRunModel.STARTED_AT, roomRun.get(SpeedRunModel.STARTED_AT));
            cleanRun.set(SpeedRunModel.ENDED_AT, roomRun.get(SpeedRunModel.ENDED_AT));
            cleanRun.set(SpeedRunModel.OUTCOME, roomRun.get(SpeedRunModel.OUTCOME));
            cleanRun.set(SpeedRunModel.SUMMARY, cleanSummary.json());
            cleanRun.set(SpeedRunModel.RESULT, roomRun.get(SpeedRunModel.RESULT));
            cleanRuns.save(cleanRun);
            Map<String, String> clean = read(cleanServer);
            assertThat(clean.get("speed run 1")).as("step 4b: clean, no pass's disturbance named beside it")
                .contains(": Clean.").doesNotContain("Other programs kept the processor busy.");
            assertThat(clean.get("speed disk")).as("step 4b: never measured, and why")
                .isEqualTo("Never measured. The last run left it out: Too little room");
            String cleanTab = "/admin/" + HohenheimSlugs.HOSTS + "/" + cleanServer + "/page/"
                + HohenheimSlugs.Tab.SPEED;
            assertThat(shown(cleanTab)).as("step 4b: the tab says the same")
                .contains("Never measured. The last run left it out: Too little room")
                .doesNotContain("Other programs kept the processor busy.");

            // 5. Measured without the disk part on purpose: the run says so, and no alert claims a refusal.
            machine(control);
            OperationRun partial = measure(localId, true);
            assertThat(words(Objects.requireNonNull(partial.outcome()))).as("step 5: measured in part")
                .isEqualTo(name + ": Measured in part");
            Map<String, String> asked = read(localId);
            assertThat(asked.get("speed run 1")).as("step 5: the run says it left the disk part out")
                .contains("Without the disk part.").doesNotContain("Disk part not measured");
            assertThat(asked).as("step 5: left out on purpose is no alert").doesNotContainKey("speed left-out");

            // 6. A disturbed run is kept and marked, its processor numbers quiet in the list, set aside beside the
            //    chart's line; the figure shows the newest value not disturbed, with its date.
            machine(control, "share", "0.5");
            measure(localId, true);
            SpeedResults.Speed speed = SpeedResults.of(machine);
            assertThat(speed.runs().getFirst().disturbed(Family.ONE_CORE)).as("step 6: disturbed, kept").isTrue();
            String disturbed = shown(page);
            assertThat(read(localId).get("speed run 1")).as("step 6: marked in the list").contains(": Disturbed. ")
                .contains("It got too small a share of the processor.");
            assertThat(disturbed).as("step 6: its processor numbers quiet in the list")
                .contains("<span class=\"text-muted\">200</span>")
                .as("step 6: set aside beside the line in the chart").contains("class=\"aside-point\"")
                .contains("data-hh-speed-chart=\"one-core\"");
            assertThat(read(localId).get("speed one-core")).as("step 6: the newest undisturbed value, dated")
                .startsWith("200. ").contains("Measured on ");

            // 7. A changed fact and a moved number: the next clean run's kernel is another and its processor numbers
            //    dropped; the alert names both, never a cause, the figure its earlier level until the run before,
            //    the chart marks the run and is picked by its number, one chart at a time.
            machine(control);
            measure(localId, false);
            machine(control, "fact.system.kernel", "6.12.57", "work", "7");
            measure(localId, false);
            String changed = shown(page);
            assertThat(changed).as("step 7: the drop, named").contains("data-hh-speed-changed")
                .contains("One core dropped by 30%").contains(" between ")
                .contains("Between those two runs these changed: Kernel from 6.12.48 to 6.12.57.")
                .as("step 7: the run where the facts changed is marked").contains("class=\"marker-line\"")
                .as("step 7: one chart, the dropped number picked").contains("data-hh-speed-chart=\"one-core\"");
            assertThat(count(changed, "data-hh-speed-chart=\"")).as("step 7: one chart").isEqualTo(1);
            assertThat(count(changed, "data-hh-speed-pick=\"")).as("step 7: a picker of five").isEqualTo(5);
            assertThat(shown(page + "?number=memory")).as("step 7: the address picks")
                .contains("data-hh-speed-chart=\"memory\"").doesNotContain("data-hh-speed-chart=\"one-core\"");
            assertThat(read(localId).get("speed one-core")).as("step 7: its earlier level until the run before")
                .contains("Was 200 until ");
            assertThat(read(localId).get("speed changed")).as("step 7: the read names it too, and never a cause")
                .contains("One core dropped by 30%").contains("Kernel from 6.12.48 to 6.12.57")
                .doesNotContain("because");
            assertThat(read(localId).get("speed run 1")).as("step 7: the run says what changed since the one before")
                .contains("Kernel changed since the run before.");

            // 8. The program refuses an option (exit 2): "Could not run" with its own reason. A launcher that ends
            //    without the program's last word: "Outcome unknown", never failed, and its machine said it is gone.
            Files.writeString(mode, "usage");
            OperationRun refusedRun = measure(localId, false);
            assertThat(words(Objects.requireNonNull(refusedRun.outcome()))).as("step 8: the program's own refusal")
                .isEqualTo(name + ": Could not run");
            Files.writeString(mode, "silent");
            OperationRun silent = measure(localId, false);
            Files.writeString(mode, "");
            assertThat(words(Objects.requireNonNull(silent.outcome()))).as("step 8: no end seen, none claimed")
                .isEqualTo(name + ": Outcome unknown");
            assertThat(newest(machine).get(SpeedRunModel.REASON)).as("step 8: Hohenheim's own reason")
                .isEqualTo(SpeedRuns.OwnReason.NO_END_SEEN.key());

            // 9. Hohenheim's ceiling: a run that outlives it is sent SIGTERM, ends "Stopped" with that reason.
            machine(control, "stepMillis", "40");
            long overlong = start(localId, false);
            Poll.until("step 9: the overlong run's process is stored", WAIT, () -> pidOf(machine) != null);
            Now.setOffset(Duration.ofMinutes(16).plusSeconds(5));
            OperationRun ceiling = ended(overlong);
            Now.setOffset(Duration.ZERO);
            assertThat(words(Objects.requireNonNull(ceiling.outcome()))).as("step 9: stopped at the ceiling")
                .isEqualTo(name + ": Stopped");
            assertThat(newest(machine).get(SpeedRunModel.REASON)).as("step 9: by Hohenheim's ceiling")
                .isEqualTo(SpeedRuns.OwnReason.CEILING.key());
            assertThat(leftovers()).as("step 9: nothing stays").isEmpty();

            // 10. The reads stay flat as runs AND servers grow: one more run, then two more servers whose machines
            //     have runs of their own, the same statements. Read inside a request scope as every read is.
            machine(control);
            int serverA = server("speed-a");
            int serverB = server("speed-b");
            extra.add(serverA);
            extra.add(serverB);
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(SpeedRunModel.class)
                .getResolvedDatasource());
            List<DatasourceProbe.Statements> reads = new ArrayList<>();
            for (int round = 0; round < 3; round++) {
                if (round == 1) {
                    measure(localId, false);
                }
                if (round == 2) {
                    copyRuns(machine, "speed-a.invalid");
                    copyRuns(machine, "speed-b.invalid");
                }
                List<String> keys = round < 2 ? List.of(String.valueOf(localId))
                    : List.of(String.valueOf(localId), String.valueOf(serverA), String.valueOf(serverB));
                Runnable reading = () -> TenantConduits.as(null,
                    () -> SpeedTab.readLines(keys, TenantConduits.operator()));
                reading.run();
                try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                    reads.add(probe.statementsOf(reading));
                }
            }
            reads.get(0).requireFlat(reads.get(1), "step 10: THE ASSERTION, the speed reads flat as runs grow");
            reads.get(0).requireFlat(reads.get(2), "step 10: THE ASSERTION, and as servers grow");
            assertThat(read(serverA).get("speed one-core")).as("step 10: another server reads its own machine's")
                .startsWith("200. ");

            // 11. The weekly run: off, the minute task acts on nothing; set by the assistant's tool to this very
            //     minute, it first runs at its NEXT occurrence, never in the hour it was set; a week on it runs once.
            //     A machine whose running run does not answer is recorded once with why, not tried every minute.
            int before = runs(machine).size();
            assertThat(SpeedWeekly.runDue()).as("step 11: nothing is switched on").isZero();
            assertThat(runs(machine)).as("step 11: and nothing was written").hasSize(before);
            McpHttpSession admin = McpCalls.presetSession(Objects.requireNonNull(McpHostServers.routed(
                HohenheimMcpModule.SERVER_NAME)), URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String code = McpCalls.code(HostModel.MODEL_ID, localId, TenantConduits.operator());
            ZonedDateTime office = Now.instant().atZone(OfficeZone.office()).truncatedTo(ChronoUnit.MINUTES);
            McpHttpSession.Answer weekly = admin.call("server_speed_set", Map.of("code", code, "action", "weekly",
                "weekday", String.valueOf(office.getDayOfWeek().getValue()),
                "time", String.format("%02d:%02d", office.getHour(), office.getMinute())));
            assertThat(weekly.error()).as("step 11: the tool sets the weekly time: " + weekly.text()).isFalse();
            assertThat(weekly.text()).as("step 11: in words, with its first time").contains("is measured every")
                .contains("the first time is");
            assertThat(SpeedWeekly.runDue()).as("step 11: never in the hour it was set").isZero();
            Now.setOffset(Duration.ofDays(7));
            assertThat(SpeedWeekly.runDue()).as("step 11: its next occurrence").isEqualTo(1);
            assertThat(newest(machine).get(SpeedRunModel.TRIGGER)).as("step 11: by the weekly run")
                .isEqualTo(SpeedRuns.Trigger.WEEKLY.key());
            assertThat(SpeedWeekly.runDue()).as("step 11: once in that hour").isZero();
            int silentRun = runningRow("speed-a.invalid", "/srv/" + SpeedProgram.HOME + "/run-0.json");
            weeklyRow(serverA, Now.instant().atZone(OfficeZone.office()).minusMinutes(1));
            assertThat(SpeedWeekly.runDue()).as("step 11: the silent machine's hour").isEqualTo(1);
            assertThat(read(serverA).get("speed run 1")).as("step 11: recorded with why").contains("Skipped. ")
                .contains("the machine did not answer whether it still runs");
            assertThat(SpeedWeekly.runDue()).as("step 11: and not tried again that hour").isZero();

            // 12. A machine that does not answer at recovery keeps its run running, never declared over.
            assertThat(SpeedRuns.settle()).as("step 12: the run nobody follows is asked about").isPositive();
            assertThat(Models.get(SpeedRunModel.class).findById(silentRun).get(SpeedRunModel.OUTCOME))
                .as("step 12: no answer, still running").isEqualTo(SpeedOutcome.RUNNING.key());
            Models.get(SpeedRunModel.class).find().where(SpeedRunModel.ID.eq(silentRun)).delete();
            Now.setOffset(Duration.ZERO);
            HardDeletes.row(Models.get(HostModel.class), Objects.requireNonNull(Models.get(HostModel.class)
                .findById(serverA)));
            extra.remove(Integer.valueOf(serverA));
            assertThat(Models.get(SpeedWeeklyModel.class).find().noCache()
                .where(SpeedWeeklyModel.HOST_ID.eq(serverA)).all()).as("step 12: a removed server's weekly row goes"
                + " with it").isEmpty();

            // 13. The install-phase window: a run this process follows, its program not started yet, is left alone by
            //     another process's settle step, and a second measurement beside it is refused.
            Leases rival = Leases.independent(Models.get(SpeedRunModel.class).getResolvedDatasource());
            machine(control);
            int held = SpeedRuns.open(local, SpeedRuns.Trigger.PERSON, "Ada", true);
            assertThat(SpeedRuns.settle(rival)).as("step 13: another process finds no lost follower").isZero();
            assertThatThrownBy(() -> SpeedRuns.open(local, SpeedRuns.Trigger.PERSON, "Ada", true))
                .as("step 13: never a second beside it").isInstanceOf(SpeedProgram.Refused.class);
            assertThat(SpeedRuns.measure(local, held, true, SpeedRuns.Listener.NONE))
                .as("step 13: its follower measures it to its end").isEqualTo(SpeedOutcome.MEASURED);

            // 14. A lost follower whose program still runs: left while it runs, never signalled; once it ended, the
            //     result it wrote is its outcome, picked up, and its result file removed. Its disk part is held until
            //     the follower has let it go.
            Files.writeString(hold, "");
            machine(control, "diskHold", hold.toString());
            long lostOp = start(localId, false);
            Poll.until("step 14: the process is stored", WAIT, () -> pidOf(machine) != null);
            int lost = SpeedRuns.idOf(Objects.requireNonNull(SpeedRuns.running(machine)));
            assertThat(RunClaims.of(rival, SpeedRuns.RUN_KEYS).stopElsewhere("", List.of()))
                .as("step 14: its follower's lease is taken away").isEqualTo(1);
            assertThat(SpeedRuns.settle(rival)).as("step 14: the lost follower is found").isEqualTo(1);
            assertThat(outcomeOf(lost)).as("step 14: its program still runs: left").isEqualTo(SpeedOutcome.RUNNING
                .key());
            renewNow(lost);
            ended(lostOp);
            Files.delete(hold);
            Poll.until("step 14: picked up once it ended", WAIT, () -> {
                SpeedRuns.settle(rival);
                return !SpeedOutcome.RUNNING.key().equals(outcomeOf(lost));
            });
            Row picked = Objects.requireNonNull(Models.get(SpeedRunModel.class).findById(lost));
            assertThat((String) picked.get(SpeedRunModel.OUTCOME)).as("step 14: what the program measured")
                .isEqualTo(SpeedOutcome.MEASURED.key());
            assertThat((String) picked.get(SpeedRunModel.REASON)).as("step 14: marked picked up")
                .isEqualTo(SpeedRuns.OwnReason.PICKED_UP.key());
            assertThat((String) picked.get(SpeedRunModel.SUMMARY)).as("step 14: its numbers kept").isNotNull();
            assertThat(leftovers()).as("step 14: its result file removed").isEmpty();

            // 15. A lost follower whose program died hard mid-disk: no result, "outcome unknown"; the scratch file it
            //     left is removed by the program's own leftover sweep, run once for that machine.
            Files.writeString(hold, "");
            machine(control, "diskHold", hold.toString());
            long deadOp = start(localId, false);
            Poll.until("step 15: the disk part's scratch file exists", WAIT, () -> !scratchFiles().isEmpty());
            int dead = SpeedRuns.idOf(Objects.requireNonNull(SpeedRuns.running(machine)));
            long deadPid = Objects.requireNonNull(pidOf(machine));
            RunClaims.of(rival, SpeedRuns.RUN_KEYS).stopElsewhere("", List.of());
            renewNow(dead);
            ended(deadOp);
            assertThat(HostShell.local().run("kill -KILL " + deadPid).ok()).as("step 15: the program dies hard")
                .isTrue();
            Files.delete(hold);
            Poll.until("step 15: the run is judged", WAIT, () -> {
                SpeedRuns.settle(rival);
                return !SpeedOutcome.RUNNING.key().equals(outcomeOf(dead));
            });
            assertThat(outcomeOf(dead)).as("step 15: no result, none claimed")
                .isEqualTo(SpeedOutcome.OUTCOME_UNKNOWN.key());
            assertThat((String) Models.get(SpeedRunModel.class).findById(dead).get(SpeedRunModel.REASON))
                .as("step 15: its follower was lost").isEqualTo(SpeedRuns.OwnReason.NOT_FOLLOWED.key());
            assertThat(leftovers()).as("step 15: the leftover sweep removed its scratch file").isEmpty();

            // 16. The machine's lock: a launch another install made holds it, so Measure now is refused there, in
            //     words, and recorded.
            machine(control, "stepMillis", "200");
            SpeedProgram.Installed installed = SpeedProgram.install(Objects.requireNonNull(
                ServerMachines.shellRecord(ServerMachines.recordsOf(local))));
            String otherPath = installed.resultFile(0, "otherinstall");
            RunningProcess other = Objects.requireNonNull(installed.shell().start(installed.command(otherPath, false),
                Duration.ofMinutes(2)));
            BufferedReader otherLines = new BufferedReader(new InputStreamReader(other.stdout(),
                StandardCharsets.UTF_8));
            assertThat(otherLines.readLine()).as("step 16: the other launch holds the lock").startsWith("pid ");
            CompletableFuture<Void> drained = CompletableFuture.runAsync(() -> drain(otherLines));
            int beforeLock = runs(machine).size();
            measure(localId, false);
            List<Row> afterLock = runs(machine);
            assertThat(afterLock).as("step 16: one run recorded").hasSize(beforeLock + 1);
            assertThat(afterLock).extracting(row -> row.get(SpeedRunModel.OUTCOME) + " "
                    + row.get(SpeedRunModel.REASON)).as("step 16: refused by the machine, and why")
                .contains(SpeedOutcome.SKIPPED.key() + " " + SpeedRuns.Skip.ALREADY_MEASURING.key());
            assertThat(read(localId).values()).as("step 16: in words")
                .anyMatch(line -> line.contains("A measurement was already running on this machine."));
            assertThat(SpeedProgram.ask(HostShell.local(), otherPath, true, false)).as("step 16: the other ends")
                .isEqualTo(SpeedProgram.Seen.STOPPED);
            other.await(Duration.ofSeconds(30));
            drained.join();
            other.close();

            // 17. Hohenheim stops: its shutdown step asks the run it follows to stop and waits until it is recorded
            //     "stopped", Hohenheim restarted, with nothing left behind.
            machine(control, "stepMillis", "40");
            long restarted = start(localId, false);
            Poll.until("step 17: the process is stored", WAIT, () -> pidOf(machine) != null);
            assertThat(SpeedRuns.stopFollowed()).as("step 17: the step asked the one run").isEqualTo(1);
            assertThat(words(Objects.requireNonNull(ended(restarted).outcome()))).as("step 17: stopped")
                .isEqualTo(name + ": Stopped");
            // (Step 11's weekly run started a week ahead on the shifted clock, so it stays the newest by its start.)
            assertThat(runs(machine)).extracting(row -> row.get(SpeedRunModel.OUTCOME) + " "
                    + row.get(SpeedRunModel.REASON)).as("step 17: stopped because Hohenheim stopped")
                .contains(SpeedOutcome.STOPPED.key() + " " + SpeedRuns.OwnReason.RESTARTED.key());
            assertThat(leftovers()).as("step 17: nothing stays").isEmpty();

            // 17b. Hohenheim stops and the service's SIGTERM reaches the program before Hohenheim's own stop does (its
            //      own machine: systemd signals both at once): the run ends "Stopped" with "Stopped while Hohenheim was
            //      stopping.", in the run list of the tab and in the read, never "Hohenheim was restarted", which
            //      only a stop of its own that was delivered says.
            long outside = start(localId, false);
            Poll.until("step 17b: the process is stored", WAIT, () -> pidOf(machine) != null);
            assertThat(SpeedRuns.seenStopping()).as("step 17b: the run is seen while Hohenheim stops").isEqualTo(1);
            Row outsideRow = Objects.requireNonNull(Models.get(SpeedRunModel.class)
                .findById(Objects.requireNonNull(SpeedRuns.running(machine)).get(SpeedRunModel.ID)));
            assertThat(SpeedProgram.ask(HostShell.local(), (String) outsideRow.get(SpeedRunModel.RESULT_PATH), true,
                    false))
                .as("step 17b: the service's SIGTERM reaches the program").isEqualTo(SpeedProgram.Seen.STOPPED);
            assertThat(words(Objects.requireNonNull(ended(outside).outcome()))).as("step 17b: stopped")
                .isEqualTo(name + ": Stopped");
            assertThat((String) Models.get(SpeedRunModel.class).findById(outsideRow.get(SpeedRunModel.ID))
                .get(SpeedRunModel.REASON)).as("step 17b: stored as seen while stopping")
                .isEqualTo(SpeedRuns.OwnReason.STOPPING.key());
            assertThat(read(localId).values()).as("step 17b: the read says why")
                .anyMatch(line -> line.contains(": Stopped. ") && line.contains("Stopped while Hohenheim was stopping."));
            assertThat(shown(page)).as("step 17b: the tab's run list says why")
                .contains("Stopped while Hohenheim was stopping.");
            assertThat(leftovers()).as("step 17b: nothing stays").isEmpty();

            // 18. Two records of one machine share a weekly hour: the machine is measured once, and the other
            //     record's slot is recorded skipped with why, once.
            int twinA = server("speed-c");
            int twinB = server("speed-c");
            extra.add(twinA);
            extra.add(twinB);
            Now.setOffset(Duration.ZERO);
            ZonedDateTime hour = Now.instant().atZone(OfficeZone.office()).minusMinutes(1);
            weeklyRow(twinA, hour);
            weeklyRow(twinB, hour);
            assertThat(SpeedWeekly.runDue()).as("step 18: one run and one skip").isEqualTo(2);
            assertThat(runs("speed-c.invalid")).extracting(row -> (String) row.get(SpeedRunModel.REASON))
                .as("step 18: the second record's skip, with why").contains(SpeedRuns.Skip.SECOND_RECORD.key());
            assertThat(SpeedWeekly.runDue()).as("step 18: recorded once").isZero();
            Models.get(SpeedWeeklyModel.class).find().where(SpeedWeeklyModel.HOST_ID.in(List.of(twinA, twinB)))
                .delete();
            Models.get(SpeedRunModel.class).find().where(SpeedRunModel.MACHINE.eq("speed-c.invalid")).delete();

            // 19. A follower frozen in its unpack for longer than its lease lives: another process's settle step ends
            //     the run, whose program never started; the follower wakes, launches nothing, and that end stands.
            HostShell.local().run("rm -rf -- " + HostShell.quote(DataDirectory.path().resolve(SpeedProgram.HOME)
                .resolve(archiveSum.substring(0, 16)).toString()));
            CountDownLatch thawed = new CountDownLatch(1);
            gate.set(thawed);
            long frozen = start(localId, false);
            assertThat(unpacking.await(WAIT.toSeconds(), TimeUnit.SECONDS)).as("step 19: the follower unpacks")
                .isTrue();
            int frozenRun = SpeedRuns.idOf(Objects.requireNonNull(SpeedRuns.running(machine)));
            assertThat(RunClaims.of(rival, SpeedRuns.RUN_KEYS).stopElsewhere("", List.of()))
                .as("step 19: its follower's lease is taken away").isEqualTo(1);
            assertThat(SpeedRuns.settle(rival)).as("step 19: the lost follower is found").isEqualTo(1);
            gate.set(null);
            thawed.countDown();
            assertThat(words(Objects.requireNonNull(ended(frozen).outcome()))).as("step 19: as the settle step ended it")
                .isEqualTo(name + ": Outcome unknown");
            Row neverStarted = Objects.requireNonNull(Models.get(SpeedRunModel.class).findById(frozenRun));
            assertThat(neverStarted.get(SpeedRunModel.OUTCOME) + " " + neverStarted.get(SpeedRunModel.REASON))
                .as("step 19: the end stands").isEqualTo(SpeedOutcome.OUTCOME_UNKNOWN.key() + " "
                    + SpeedRuns.OwnReason.NEVER_STARTED.key());
            assertThat((Object) neverStarted.get(SpeedRunModel.RESULT_PATH)).as("step 19: no path stored after its end")
                .isNull();
            assertThat((Object) neverStarted.get(SpeedRunModel.PID)).as("step 19: nothing launched").isNull();

            // 20. Following survives its own hiccups: a progress write fails and the caller's listener throws; the
            //     program's lines are read on to its end, every family is still told and the run ends measured.
            machine(control);
            DatasourceProbe hiccups = DatasourceProbe.on((SqlDatasource) Models.get(SpeedRunModel.class)
                .getResolvedDatasource());
            int hiccup = SpeedRuns.open(local, SpeedRuns.Trigger.PERSON, "Ada", true);
            List<Family> heard = new ArrayList<>();
            SpeedOutcome survived;
            try (DatasourceProbe.Armed failing = hiccups.beforeNextPrepare(sql -> sql.toLowerCase(Locale.ROOT)
                    .startsWith("update") && sql.contains("progress"), () -> {
                        throw new IllegalStateException("step 20: a progress write fails");
                    })) {
                survived = SpeedRuns.measure(local, hiccup, true, new SpeedRuns.Listener() {
                    @Override
                    public void familyEnded(Family family, Double score, LeftOutReason leftOut) {
                        heard.add(family);
                        if (heard.size() == 1) {
                            throw new IllegalStateException("step 20: a listener fails");
                        }
                    }
                });
                assertThat(failing.fired()).as("step 20: a progress write failed").isTrue();
            }
            assertThat(survived).as("step 20: measured all the same").isEqualTo(SpeedOutcome.MEASURED);
            assertThat(heard).as("step 20: every family told, in order").containsExactly(Family.values());
            assertThat(leftovers()).as("step 20: nothing stays").isEmpty();

            // 21. A lost run whose file claims "stopped": the program keeps no file of a stopped run and its reader
            //     refuses that outcome in one (Outcome.written), so it is no result: outcome unknown, not followed,
            //     keeping nothing, and the file removed.
            String measuredResult = Objects.requireNonNull(Models.get(SpeedRunModel.class).findById(hiccup)
                .get(SpeedRunModel.RESULT));
            String stoppedResult = measuredResult.replaceFirst("\"outcome\"\\s*:\\s*\"measured\"",
                "\"outcome\":\"stopped\"");
            assertThat(stoppedResult).as("step 21: a result that says stopped").isNotEqualTo(measuredResult);
            Path planted = DataDirectory.path().resolve(SpeedProgram.HOME).resolve("run-0-plantedstop.json");
            Files.writeString(planted, stoppedResult);
            int stoppedLost = runningRow(machine, planted.toString());
            assertThat(SpeedRuns.settle(rival)).as("step 21: the lost run is found").isEqualTo(1);
            Row pickedStopped = Objects.requireNonNull(Models.get(SpeedRunModel.class).findById(stoppedLost));
            assertThat(pickedStopped.get(SpeedRunModel.OUTCOME) + " " + pickedStopped.get(SpeedRunModel.REASON))
                .as("step 21: no result, outcome unknown").isEqualTo(SpeedOutcome.OUTCOME_UNKNOWN.key() + " "
                    + SpeedRuns.OwnReason.NOT_FOLLOWED.key());
            assertThat((Object) pickedStopped.get(SpeedRunModel.RESULT)).as("step 21: it keeps nothing")
                .isNull();
            assertThat(planted).as("step 21: its result file removed").doesNotExist();

            // 22. A machine without flock cannot be measured, said in its own words, before anything is unpacked.
            HostShell.Shells realShells = HostShell.SHELLS.require();
            String flockAsked = ServerProgramCheck.lines(List.of(ServerPrograms.FLOCK));
            HostShell.SHELLS.install(server -> server == null ? realShells.of(null) : (script, timeout) ->
                script.equals(flockAsked) ? new HostShell.Result(0, "missing flock")
                    : realShells.of(server).run(script, timeout));
            try {
                OperationRun noFlock = measure(localId, false);
                assertThat(words(Objects.requireNonNull(noFlock.outcome()))).as("step 22: cannot be measured")
                    .isEqualTo(name + ": " + words(SpeedOutcome.CANNOT_MEASURE.words()));
            } finally {
                HostShell.SHELLS.restoreInstalled(shellsBefore);
            }
            assertThat(read(localId).values()).as("step 22: in its own words")
                .anyMatch(line -> line.contains("This machine cannot be measured: it lacks flock."));

            // 23. A machine whose process list could not be read did not answer: never "the program is gone".
            Path noProcesses = Files.createDirectories(work.resolve("no-proc"));
            HostShell blind = (script, timeout) -> HostShell.local().run(script.replace("/proc/", noProcesses + "/"),
                timeout);
            assertThat(SpeedProgram.ask(blind, "/nowhere/" + SpeedProgram.HOME + "/run-1.json", false, false))
                .as("step 23: did not answer").isEqualTo(SpeedProgram.Seen.NOT_ANSWERED);

            // 24. Two unpacks into one folder at once, through two shells: one move wins, the other keeps the
            //     winner's copy of the same build, nothing nests; a temporary folder older than an unpack may take
            //     is removed, a fresh one (another unpack's, maybe in use) is kept.
            String own = archiveSum.substring(0, 16);
            Path race = Files.createDirectories(work.resolve("race").resolve(SpeedProgram.HOME));
            Path stale = Files.createDirectories(race.resolve(own + ".part.stale1"));
            Path fresh = Files.createDirectories(race.resolve(own + ".part.fresh1"));
            assertThat(HostShell.local().run("touch -d '10 minutes ago' " + HostShell.quote(stale.toString())).ok())
                .as("step 24: a stale temporary folder").isTrue();
            String raceFolder = work.resolve("race").toString();
            List<CompletableFuture<Void>> unpacks = new ArrayList<>();
            for (int each = 0; each < 2; each++) {
                HostShell shell = HostShell.local();
                unpacks.add(CompletableFuture.runAsync(() -> unpackInto(shell, raceFolder, own, archive)));
            }
            unpacks.forEach(CompletableFuture::join);
            assertThat(names(race)).as("step 24: one copy, the fresh temporary kept, the stale one gone")
                .containsExactlyInAnyOrder(own, fresh.getFileName().toString());
            assertThat(names(race.resolve(own))).as("step 24: nothing nested").containsExactly(Launcher.FOLDER);
            assertThat(race.resolve(own).resolve(Launcher.FOLDER).resolve(Launcher.UNIX_NAME))
                .as("step 24: the program").isExecutable();
            //     The program's folder of before its rename to Constateur goes by the same means, and only while its
            //     lock is free: a measurement running from it holds that lock and keeps all of it; once free, its
            //     builds, a stale temporary folder and its lock go, and the folder itself once nothing else is in it.
            Path formerTested = Files.createDirectories(work.resolve("former"));
            Path former = Files.createDirectories(formerTested.resolve(SpeedProgram.FORMER_HOME));
            Files.createDirectories(former.resolve("0123456789abcdef").resolve("zenit-bench"));
            Path formerPart = Files.createDirectories(former.resolve("0123456789abcdef.part.old1"));
            assertThat(HostShell.local().run("touch -d '10 minutes ago' " + HostShell.quote(formerPart.toString()))
                .ok()).as("step 24: a stale temporary folder of the former program").isTrue();
            Path formerLock = Files.createFile(former.resolve(SpeedProgram.LOCK));
            HostShell holding = (script, timeout) -> HostShell.local().run("exec 7>>"
                + HostShell.quote(formerLock.toString()) + " && flock -n 7 && { " + script + "\n}", timeout);
            assertThat(SpeedProgram.clearFormerHome(holding, formerTested.toString()))
                .as("step 24: a measurement holds the former folder's lock").isEqualTo("busy");
            assertThat(names(former)).as("step 24: nothing of it taken").containsExactlyInAnyOrder("0123456789abcdef",
                formerPart.getFileName().toString(), SpeedProgram.LOCK);
            Files.writeString(former.resolve("notes.txt"), "not the program's");
            assertThat(SpeedProgram.clearFormerHome(HostShell.local(), formerTested.toString()))
                .as("step 24: what is not the program's stays, said").isEqualTo("kept: notes.txt");
            assertThat(names(former)).as("step 24: the program's own went").containsExactly("notes.txt");
            Files.delete(former.resolve("notes.txt"));
            assertThat(SpeedProgram.clearFormerHome(HostShell.local(), formerTested.toString()))
                .as("step 24: then the folder goes").isEqualTo("gone");
            assertThat(names(formerTested)).as("step 24: nothing left of the former name").isEmpty();
            assertThat(SpeedProgram.clearFormerHome(HostShell.local(), formerTested.toString()))
                .as("step 24: a machine without it is told nothing").isEmpty();

            // 25. Stopping Hohenheim fits the service's stop time: the shutdown step waits the program's own stop bound
            //     and a margin, which leaves at least half of the unit's TimeoutStopSec to the rest of the stop.
            Matcher stopSec = Pattern.compile("(?m)^TimeoutStopSec=(\\d+)$")
                .matcher(Files.readString(Path.of("tools/install-host.sh")));
            assertThat(stopSec.find()).as("step 25: the unit's stop time").isTrue();
            Duration serviceStop = Duration.ofSeconds(Long.parseLong(stopSec.group(1)));
            assertThat(SpeedRuns.STOP_GRACE).as("step 25: the program's own bound fits in the wait")
                .isGreaterThan(Duration.ofSeconds(Watchdog.GRACE_SECONDS).plusMillis(Scratch.CLOSE_MILLIS))
                .as("step 25: well under the service's stop time").isLessThanOrEqualTo(serviceStop.dividedBy(2));

            // 26. A running run whose machine has no server record left can never be asked: it ends "outcome
            //     unknown", its server removed, instead of running for good.
            int orphan = runningRow("speed-gone.invalid", "/srv/" + SpeedProgram.HOME + "/run-0-gone.json");
            assertThat(SpeedRuns.settle(rival)).as("step 26: the lost run is found").isEqualTo(1);
            Row orphaned = Objects.requireNonNull(Models.get(SpeedRunModel.class).findById(orphan));
            assertThat(orphaned.get(SpeedRunModel.OUTCOME) + " " + orphaned.get(SpeedRunModel.REASON))
                .as("step 26: outcome unknown, its server removed").isEqualTo(SpeedOutcome.OUTCOME_UNKNOWN.key() + " "
                    + SpeedRuns.OwnReason.SERVER_REMOVED.key());
            //     A run whose follower recorded that Hohenheim's own stop reached its program as Hohenheim restarted
            //     (a machine reached by ssh: systemd ends the local client before the end is seen) ends "stopped",
            //     Hohenheim restarted, once its program is found gone without a result; one without that record
            //     ends "outcome unknown".
            Path home = DataDirectory.path().resolve(SpeedProgram.HOME);
            int delivered = runningRow(machine, home.resolve("run-0-delivered.json").toString());
            Models.get(SpeedRunModel.class).find().where(SpeedRunModel.ID.eq(delivered))
                .assign(SpeedRunModel.REASON, SpeedRuns.OwnReason.RESTARTED.key()).updateAll();
            int undelivered = runningRow(machine, home.resolve("run-0-undelivered.json").toString());
            assertThat(SpeedRuns.settle(rival)).as("step 26: both lost runs are found").isEqualTo(2);
            assertThat(outcomeOf(delivered) + " " + Models.get(SpeedRunModel.class).findById(delivered)
                .get(SpeedRunModel.REASON)).as("step 26: our stop was delivered")
                .isEqualTo(SpeedOutcome.STOPPED.key() + " " + SpeedRuns.OwnReason.RESTARTED.key());
            assertThat(outcomeOf(undelivered) + " " + Models.get(SpeedRunModel.class).findById(undelivered)
                .get(SpeedRunModel.REASON)).as("step 26: no stop of ours was recorded")
                .isEqualTo(SpeedOutcome.OUTCOME_UNKNOWN.key() + " " + SpeedRuns.OwnReason.NOT_FOLLOWED.key());

            // 27. An install with no run and nothing switched on: a minute costs the settle step's one indexed read,
            //     and once per life of the weekly rows' cache (ten minutes, longer than a minute) one read of them.
            clear(localId, machine);
            Runnable minute = () -> {
                SpeedRuns.settle();
                SpeedWeekly.runDue();
            };
            Models.get(SpeedWeeklyModel.class).invalidateQueryCache();
            DatasourceProbe idle = DatasourceProbe.on((SqlDatasource) Models.get(SpeedRunModel.class)
                .getResolvedDatasource());
            try (DatasourceProbe.Armed ignored = idle.measuringOnlyThisThread()) {
                assertThat(idle.statementsOf(minute).executed()).as("step 27: the first minute of a cache life")
                    .hasSize(2);
                assertThat(idle.statementsOf(minute).executed()).as("step 27: every other minute of it").hasSize(1);
            }

            // 28. Two unpackings at once each get their own copy of this build's download, checked against its pin,
            //     and the controller keeps none of it.
            SpeedProgram.SOURCE.restoreInstalled(sourceBefore);
            SpeedProgram.Source shipped = SpeedProgram.SOURCE.require();
            // The steps after this one measure with the stand-in again, never with the shipped program.
            SpeedProgram.SOURCE.install(standInSource);
            CompletableFuture<Path> one = CompletableFuture.supplyAsync(() -> copyOf(shipped));
            CompletableFuture<Path> two = CompletableFuture.supplyAsync(() -> copyOf(shipped));
            Path oneCopy = one.join();
            Path twoCopy = two.join();
            try {
                assertThat(oneCopy).as("step 28: never one file for both").isNotEqualTo(twoCopy);
                assertThat(SpeedProgram.sha256(oneCopy)).as("step 28: both the pinned bytes")
                    .isEqualTo(shipped.sha256()).isEqualTo(SpeedProgram.sha256(twoCopy));
            } finally {
                Files.deleteIfExists(oneCopy);
                Files.deleteIfExists(twoCopy);
            }
            assertThat(controllerCopies()).as("step 28: no copy beside the data").isEmpty();

            // 29. Every member of the program's vocabularies and Hohenheim's own has its words in both catalogs: the
            //     program's in constateur-words' catalogs on the classpath, Hohenheim's own in its own resources.
            Path resources = Path.of("src/server/resources");
            try (URLClassLoader own29 = new URLClassLoader(new URL[] {resources.toUri().toURL()}, null)) {
                ShippedCatalogs catalogs = new ShippedCatalogs("META-INF/microcopy/", own29);
                for (String tag : List.of("en", "nl")) {
                    Set<String> keys = catalogs.keysFor(LocaleChain.ofTags(tag));
                    for (Map.Entry<String, Microcopy> member : SpeedWords.everyKey().entrySet()) {
                        assertThat(keys).as("step 29: " + tag + " words for " + member.getKey())
                            .contains(member.getValue().key());
                    }
                }
            }
            // constateur-words' own catalogs alone: the jar (or folder) BenchWords loads from, no other module's
            // beside it.
            URL benchWords = BenchWords.class.getProtectionDomain().getCodeSource().getLocation();
            try (URLClassLoader words29 = new URLClassLoader(new URL[] {benchWords}, null)) {
                ShippedCatalogs shipped29 = new ShippedCatalogs("META-INF/microcopy/", words29);
                for (String tag : List.of("en", "nl")) {
                    Set<String> keys = shipped29.keysFor(LocaleChain.ofTags(tag));
                    for (Map.Entry<String, Microcopy> member : BenchWords.everyKey().entrySet()) {
                        assertThat(keys).as("step 29: " + tag + " bench words for " + member.getKey())
                            .contains(member.getValue().key());
                    }
                }
            }

            // 30. Every machine side by side (board FO178 screen 2), from this world's runs: one row per MACHINE (a
            //     second record of speed-a's machine adds none), a machine never measured says so, and the local
            //     machine's uneven processor numbers stand as their slowest and fastest pass while the disturbed run
            //     after them is left out of the row; the view shows it all to an operator.
            int twin = server("speed-a");
            int neverMeasured = server("speed-never");
            extra.add(twin);
            extra.add(neverMeasured);
            // The local machine starts this step from its own clean slate, on the real clock: steps above moved time
            // and left runs dated after now, which would stand before these two.
            Now.setOffset(Duration.ZERO);
            clear(localId, machine);
            machine(control, "uneven", "true");
            measure(localId, false);
            machine(control, "share", "0.5");
            measure(localId, true);
            machine(control);
            assertThat(SpeedResults.of(machine).runs().getFirst().disturbed(Family.ONE_CORE))
                .as("step 30: the newest run disturbed one core").isTrue();
            List<SpeedMachines.Machine> side = SpeedMachines.all();
            assertThat(side.stream().filter(each -> each.key().equals("this-speed-a.invalid")).count())
                .as("step 30: two records of one machine are one row").isEqualTo(1L);
            SpeedParts.SpeedRow localRow = SpeedParts.rowOf(machineOf(side, "this-" + machine));
            assertThat(localRow.measuredAt()).as("step 30: measured at its newest run")
                .isEqualTo(SpeedResults.of(machine).measured().getFirst().startedAt());
            assertThat(localRow.numbers()).as("step 30: the disk, whose disturbance the stand-in cannot tell (it reads"
                + " no drive counters: not known), stays in the row").containsKey(Family.DISK.key());
            assertThat(words(Objects.requireNonNull(localRow.numbers().get("one-core"))))
                .as("step 30: the disturbed run left out, the uneven one as its slowest and fastest pass, with its own"
                    + " date since it is older than the row's Measured date")
                .matches("\\d+ to \\d+ \\(.+\\)");
            assertThat(words(Objects.requireNonNull(localRow.numbers().get(Family.DISK.key()))))
                .as("step 30: the disk number of the run before the one without the disk part, dated so too")
                .matches("\\d+ \\(.+\\)");
            assertThat(words(localRow.note())).as("step 30: marked uneven, with its hardware line")
                .contains("Uneven").contains("Stand-in CPU 9000").contains("4 threads");
            SpeedParts.SpeedRow neverRow = SpeedParts.rowOf(machineOf(side, "this-speed-never.invalid"));
            assertThat(words(Objects.requireNonNull(neverRow.measured()))).as("step 30: never measured")
                .isEqualTo("Never measured");
            assertThat(neverRow.measuredAt()).as("step 30: no date").isNull();
            String view = shown("/admin/" + HohenheimSlugs.SPEED);
            assertThat(view).as("step 30: the view, its marks as badges")
                .contains("data-hh-speed-mark")
                .contains("Never measured").contains("Uneven").contains("data-hh-speed-pair")
                .as("step 30: a measured machine's date in the list's short date words, never its state's text")
                .contains("class=\"cms-cell-recent\"")
                .as("step 30: the name, then its hardware line after a space")
                .containsPattern("data-hh-speed-machine-name[^>]*>[^<]+</span> <span[^>]*data-hh-speed-machine-line")
                .as("step 30: the two pickers side by side, the button on their line")
                .containsPattern("(?s)<pl-field-row[\\s>].*name=\"first\".*name=\"second\".*<pl-form-actions[\\s>]");
            String tool = Objects.requireNonNull(OperationPipeline.invoke(OperationRequest.of(SpeedParts.READ_ALL,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()).invocation(Uuids.v7())
                .form(Map.of())).value());
            HohenheimShown.TEXT.assertNothingBroken("step 30: the assistant's side-by-side read", tool);
            assertThat(tool).as("step 30: the assistant's read builds a line from the parts that exist")
                .containsPattern("(?m)^" + Pattern.quote(machineOf(side, "this-speed-never.invalid").name())
                    + ": Never measured\\.$");

            // 30b. A machine measured seven months ago is "Not measured in the last six months", never "Never
            //      measured": one read and one word, in its row and on its tab.
            int sevenMonths = server("speed-old");
            extra.add(sevenMonths);
            copyRuns(machine, "speed-old.invalid");
            Models.get(SpeedRunModel.class).find().where(SpeedRunModel.MACHINE.eq("speed-old.invalid"))
                .assign(SpeedRunModel.STARTED_AT, Now.instant().minus(Duration.ofDays(213))).updateAll();
            SpeedParts.SpeedRow oldRow = SpeedParts.rowOf(machineOf(SpeedMachines.all(), "this-speed-old.invalid"));
            assertThat(words(Objects.requireNonNull(oldRow.measured()))).as("step 30b: in its row")
                .isEqualTo("Not measured in the last six months");
            assertThat(oldRow.numbers()).as("step 30b: no number of it in reach").isEmpty();
            assertThat(read(sevenMonths).values()).as("step 30b: the tab's own words")
                .anyMatch(line -> line.contains("Not measured in the last six months."));

            // 31. A computer added by hand: its file read by the program's own reader stands under the name given,
            //     marked added by hand; a cut-off file, one of another format version and one that is no result are
            //     refused in words, the same file twice too; a later file of the same machine under that name is its
            //     next run, one of another machine under it is refused and stands under another name.
            String text = Objects.requireNonNull(newest(machine).get(SpeedRunModel.RESULT));
            assertThat(words(addResult("Jelle's laptop", text))).as("step 31: added")
                .isEqualTo("Jelle's laptop was added.");
            assertThat(refusal(() -> addResult("Jelle's laptop", text.substring(0, text.length() / 2))))
                .as("step 31: a cut-off file").isEqualTo("Not a whole file: it was cut off, or it is no JSON.");
            assertThat(refusal(() -> addResult("Jelle's laptop", text.replace("\"formatVersion\": 1",
                    "\"formatVersion\": 2"))))
                .as("step 31: another format version")
                .isEqualTo("A result file of another format version than this Hohenheim reads.");
            assertThat(refusal(() -> addResult("Jelle's laptop", "{\"format\": \"something-else\"}")))
                .as("step 31: no result").isEqualTo("Not a result file of the measuring program.");
            assertThat(refusal(() -> addResult("Jelle's laptop", text))).as("step 31: the same file twice")
                .isEqualTo("This file was already added for Jelle's laptop.");
            // A file a person uploads is untrusted: the program's reader refuses what it does not take, never with an
            // Error, and Hohenheim refuses a file that does not say which machine it is or is dated ahead.
            String damaged = "A result file with a part missing or damaged.";
            assertThat(refusal(() -> addResult("Jelle's laptop", text.replace("\"formatVersion\": 1,",
                    "\"formatVersion\": 1,\n  \"deep\": " + "[".repeat(100_000) + "]".repeat(100_000) + ","))))
                .as("step 31: nested a hundred thousand deep").isEqualTo(damaged);
            assertThat(refusal(() -> addResult("Jelle's laptop", text.replaceFirst("\"durationSeconds\": [0-9.E]+",
                    "\"durationSeconds\": 1e999")))).as("step 31: a number beyond a double").isEqualTo(damaged);
            assertThat(refusal(() -> addResult("Jelle's laptop", text.replace("\"formatVersion\": 1,",
                    "\"formatVersion\": 1,\n  \"formatVersion\": 1,")))).as("step 31: a key twice").isEqualTo(damaged);
            assertThat(refusal(() -> addResult("Jelle's laptop", text.replace("\"processor.threads\": 4,",
                    "\"processor.threads\": \"four\",")))).as("step 31: a fact of another kind").isEqualTo(damaged);
            assertThat(refusal(() -> addResult("Somebody's", text.replace("\"system.architecture\": \"amd64\"",
                    "\"system.architecture\": null"))))
                .as("step 31: a file without the facts that say which machine it is")
                .isEqualTo("This file does not say which machine it comes from (Architecture not known), so it cannot"
                    + " stand as a computer.");
            assertThat(refusal(() -> addResult("Somebody's", startedAt(text, Now.instant().plus(Duration.ofDays(1))))))
                .as("step 31: a file dated ahead of this server's clock").startsWith("This file says it was measured at")
                .endsWith("the clock of that computer is wrong. Set it right and measure again.");
            assertThat(refusal(() -> addResult("Somebody's", text + " ".repeat(ResultFile.MOST_BYTES))))
                .as("step 31: a file past the size bound, on the operation's own road").startsWith(
                    "A result file holds at most ");
            assertThat(SpeedResults.computerNames()).as("step 31: none of them stands").doesNotContainKey(
                "Somebody's");
            String later = startedAt(text, Now.instant().plusSeconds(60));
            assertThat(words(addResult("Jelle's laptop", later))).as("step 31: its next run")
                .isEqualTo("The file was added as the next run of Jelle's laptop.");
            String otherMachine = startedAt(text, Now.instant().plusSeconds(120))
                .replace("Stand-in CPU 9000", "Other CPU 1");
            assertThat(refusal(() -> addResult("Jelle's laptop", otherMachine)))
                .as("step 31: another machine, that name")
                .isEqualTo("This file comes from another machine than the earlier results of Jelle's laptop: give it"
                    + " another name.");
            assertThat(words(addResult("Roel's MacBook", otherMachine))).as("step 31: under another name")
                .isEqualTo("Roel's MacBook was added.");
            side = SpeedMachines.all();
            SpeedMachines.Machine laptop = machineOf(side, "added-Jelle's laptop");
            assertThat(laptop.speed().measured()).as("step 31: two runs of the laptop").hasSize(2);
            assertThat(words(SpeedParts.rowOf(laptop).note())).as("step 31: marked").contains("added by hand");
            assertThat(SpeedParts.rowOf(laptop).measuredAt()).as("step 31: with its date").isNotNull();
            assertThat(SpeedParts.rowOf(laptop).measured()).as("step 31: its numbers its own").isNull();

            // 31b. Two identical uploads at once: one lands, the other does not.
            String twinFile = startedAt(text, Now.instant().plusSeconds(240));
            List<CompletableFuture<String>> twins = List.of(
                CompletableFuture.supplyAsync(() -> attempt("Twins", twinFile)),
                CompletableFuture.supplyAsync(() -> attempt("Twins", twinFile)));
            List<String> outcomes = twins.stream().map(CompletableFuture::join).toList();
            assertThat(outcomes).as("step 31b: one added").containsOnlyOnce("Twins was added.");
            assertThat(SpeedResults.computerNames().get("Twins")).as("step 31b: one run stored").isEqualTo(1L);
            removeComputer("Twins");

            // 31c. At most 50 computers are kept, and of each its newest 26 runs.
            SpeedRunModel runModel = Models.get(SpeedRunModel.class);
            List<String> fillers = new ArrayList<>();
            for (int at = SpeedResults.computerNames().size(); at < SpeedComputers.MOST_COMPUTERS; at++) {
                fillers.add("Filler " + at);
                plantComputerRun("Filler " + at, Now.instant().minus(Duration.ofDays(1)));
            }
            assertThat(refusal(() -> addResult("One too many", startedAt(text, Now.instant().plusSeconds(300)))))
                .as("step 31c: one computer too many").isEqualTo("At most 50 computers are kept: remove one first.");
            runModel.find().where(SpeedRunModel.MACHINE.isNull()).and(SpeedRunModel.COMPUTER.in(fillers)).delete();
            for (int day = 1; day <= SpeedComputers.MOST_RUNS; day++) {
                plantComputerRun("Jelle's laptop", Now.instant().minus(Duration.ofDays(day)));
            }
            assertThat(words(addResult("Jelle's laptop", startedAt(text, Now.instant().plusSeconds(300)))))
                .as("step 31c: its next run").isEqualTo("The file was added as the next run of Jelle's laptop.");
            assertThat(SpeedResults.computerNames().get("Jelle's laptop")).as("step 31c: its newest 26 runs stay")
                .isEqualTo((long) SpeedComputers.MOST_RUNS);
            assertThat(runModel.find().noCache().where(SpeedRunModel.COMPUTER.eq("Jelle's laptop"))
                .and(SpeedRunModel.STARTED_AT.lt(Now.instant().minus(Duration.ofDays(SpeedComputers.MOST_RUNS - 3)
                    .plusHours(12))))
                .count()).as("step 31c: the oldest went").isZero();
            assertThat(SpeedMachines.of("added-Jelle's laptop")).as("step 31c: one row's lookup reads its own")
                .isNotNull();

            // 32. Two machines beside each other by the program's own comparison: the processor differs, the rest is
            //     the same in one line.
            String pair = shown("/admin/" + HohenheimSlugs.SPEED + "?first=" + encoded("this-" + machine)
                + "&second=" + encoded("added-Roel's MacBook"));
            assertThat(pair).as("step 32: the pair panel").contains("data-hh-speed-pair-heading")
                .contains("data-hh-speed-pair-line=\"differs\"").contains("Other CPU 1")
                .contains("data-hh-speed-pair-line=\"same\"");

            // 32b. Two results whose sync promise is not known (the stand-in reads none): their disk numbers stand
            //      side by side, and the panel says beside them that whether the drives were asked the same promise
            //      is not known (Jelle's ruling: said, not refused).
            measure(localId, false);
            String promise = shown("/admin/" + HohenheimSlugs.SPEED + "?first=" + encoded("this-" + machine)
                + "&second=" + encoded("this-" + machine));
            assertThat(promise).as("step 32b: the promise not known, said beside the disk numbers")
                .contains("whether the two drives were asked the same promise is not known");

            // 32c. A server measured through a service that set Java options as well, beside a workstation (seen live
            //      on Starfleet): every family says it was started with other Java options and names them, never the
            //      generic refusal; how full the tested folder is reads as a percent, the protections as how many of
            //      them differ and which, a model the firmware left as a placeholder as not known, and the same facts
            //      as the tab's facts word them. The words seen live are what the page check catches.
            String server = Objects.requireNonNull(newest(machine).get(SpeedRunModel.RESULT))
                .replaceFirst("\"runtime\\.flags\": \\[[^\\]]*\\]", "\"runtime.flags\": [\"-Xms128m\", \"-Xmx768m\","
                    + " \"-XX:MaxMetaspaceSize=256m\", \"-XX:+UseSerialGC\", \"-XX:+UseSerialGC\", \"-Xmx1g\","
                    + " \"-XX:-UsePerfData\"]")
                .replace("\"machine.model\": null", "\"machine.model\": \"System Product Name\"")
                .replace("\"kernel.protections\": null", "\"kernel.protections\": {\"mds\": \"Not affected\","
                    + " \"retbleed\": \"Mitigation: IBRS\", \"spectre_v2\": \"Mitigation: Retpolines\"}")
                .replace("\"folder.total-bytes\": null", "\"folder.total-bytes\": 100000000000")
                .replace("\"folder.free-bytes\": null", "\"folder.free-bytes\": 30000000000");
            String workstation = Objects.requireNonNull(newest(machine).get(SpeedRunModel.RESULT))
                .replace("\"machine.model\": null", "\"machine.model\": \"KVM\"")
                .replace("\"kernel.protections\": null", "\"kernel.protections\": {\"mds\": \"Vulnerable\","
                    + " \"retbleed\": \"Mitigation: IBRS\", \"spectre_v2\": \"Mitigation: Enhanced IBRS\"}")
                .replace("\"folder.total-bytes\": null", "\"folder.total-bytes\": 100000000000")
                .replace("\"folder.free-bytes\": null", "\"folder.free-bytes\": 80000000000");
            assertThat(words(addResult("Pair server", server))).as("step 32c: the server's file").isEqualTo(
                "Pair server was added.");
            assertThat(words(addResult("Pair workstation", workstation))).as("step 32c: the workstation's file")
                .isEqualTo("Pair workstation was added.");
            String optioned = shown("/admin/" + HohenheimSlugs.SPEED + "?first=" + encoded("added-Pair server")
                + "&second=" + encoded("added-Pair workstation"));
            String optionedText = ShownText.of(optioned);
            // A property's label stands on the line above its value (ShownText).
            assertThat(optionedText).as("step 32c: every family names the other options")
                .containsPattern("(?m)^All cores\nNot compared: started with other Java options: -Xms128m, -Xmx768m,?"
                    + " and -XX:MaxMetaspaceSize=256m$")
                .containsPattern("(?m)^Safe writes\nNot compared: started with other Java options: -Xms128m")
                .doesNotContain("another Java runtime")
                .as("step 32c: a percent is a percent")
                .contains("How full the tested folder is\n70% full\nagainst\n20% full")
                .as("step 32c: the protections as how many differ and which, never one run-on line")
                .containsPattern("(?m)^Protections\n2 of 3 differ: mds,? and spectre_v2$")
                .doesNotContain("Mitigation: Retpolines")
                .as("step 32c: a placeholder is no model").contains("Machine model\nNot known on Pair server")
                .doesNotContain("System Product Name")
                .as("step 32c: the same facts worded as the tab's facts word them")
                .containsPattern("(?m)^The same\nLinux, .*\\b4 threads\\b").doesNotContain("System kind");
            assertThat(HohenheimShown.TEXT.flaws(String.join("\n", "How full the tested folder is", "70 B", "against",
                    "20 B", "Machine model", "KVM", "against", "System Product Name", "Protections",
                    ("gather_data_sampling: Not affected, indirect_target_selection: Mitigation: Aligned"
                        + " branch/return thunks, ").repeat(8))))
                .as("step 32c: the words seen live are each caught").hasSize(3);

            // 33. The side-by-side read stays flat as machines, runs and computers grow.
            DatasourceProbe sideProbe = DatasourceProbe.on((SqlDatasource) Models.get(SpeedRunModel.class)
                .getResolvedDatasource());
            List<DatasourceProbe.Statements> sideReads = new ArrayList<>();
            for (int round = 0; round < 2; round++) {
                if (round == 1) {
                    extra.add(server("speed-c"));
                    copyRuns(machine, "speed-c.invalid");
                    addResult("Third computer", startedAt(text, Now.instant().plusSeconds(180)));
                }
                // The list, and one row's lookup by its key (which reads its own origin alone).
                Runnable listing = () -> TenantConduits.as(null, () -> {
                    SpeedMachines.all();
                    SpeedMachines.of("this-" + machine);
                });
                listing.run();
                try (DatasourceProbe.Armed ignored = sideProbe.measuringOnlyThisThread()) {
                    sideReads.add(sideProbe.statementsOf(listing));
                }
            }
            sideReads.get(0).requireFlat(sideReads.get(1), "step 33: THE ASSERTION, side by side flat as it grows");

            // 34. A computer is removed with its runs.
            assertThat(words(removeComputer("Jelle's laptop"))).as("step 34: removed")
                .isEqualTo("Jelle's laptop and its results were removed.");
            assertThat(SpeedMachines.of("added-Jelle's laptop")).as("step 34: gone").isNull();
        } finally {
            // A run a red step left followed is stopped the proper way, never left running beside the next run.
            Files.deleteIfExists(hold);
            SpeedRuns.stopFollowed();
            Now.setOffset(Duration.ZERO);
            SpeedProgram.SOURCE.restoreInstalled(sourceBefore);
            SpeedResults.REFERENCE.restoreInstalled(referenceBefore);
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, dataBefore);
            clear(localId, machine);
            Models.get(SpeedRunModel.class).find().where(SpeedRunModel.MACHINE.in(List.of("speed-a.invalid",
                "speed-b.invalid", "speed-c.invalid", "speed-gone.invalid", "speed-old.invalid",
                "speed-clean.invalid"))).delete();
            Models.get(SpeedRunModel.class).find().where(SpeedRunModel.MACHINE.isNull()).delete();
            for (int id : extra) {
                Row row = Models.get(HostModel.class).findById(id);
                if (row != null) {
                    HardDeletes.row(Models.get(HostModel.class), row);
                }
            }
        }
    }

    private static SpeedMachines.Machine machineOf(List<SpeedMachines.Machine> machines, String key) {
        return machines.stream().filter(each -> each.key().equals(key)).findFirst()
            .orElseThrow(() -> new AssertionError("no row " + key + " among " + machines.stream()
                .map(SpeedMachines.Machine::key).toList()));
    }

    private static Microcopy addResult(String name, String text) {
        return Objects.requireNonNull(OperationPipeline.invoke(OperationRequest.of(SpeedParts.ADD,
                CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
            .preset(new SpeedParts.AddInput(name, new ServerDominoFile("bench.json", "application/json",
                text.getBytes(StandardCharsets.UTF_8))))).value());
    }

    /** @return the words an add answered, or the words it was refused with, or that it failed without landing */
    private static String attempt(String name, String text) {
        try {
            return words(addResult(name, text));
        } catch (Violations refused) {
            List<String> said = new ArrayList<>();
            for (Violation violation : refused) {
                said.add(words(violation.message()));
            }
            return String.join(" / ", said);
        } catch (RuntimeException failed) {
            return "failed: " + failed.getClass().getSimpleName();
        }
    }

    /** Plants one run of a computer added by hand, as an add stores it but without its file. */
    private static void plantComputerRun(String computer, Instant startedAt) {
        SpeedRunModel model = Models.get(SpeedRunModel.class);
        Row row = model.createEmptyRow();
        row.set(SpeedRunModel.COMPUTER, computer);
        row.set(SpeedRunModel.TRIGGER, SpeedRuns.Trigger.FILE.key());
        row.set(SpeedRunModel.WITHOUT_DISK, false);
        row.set(SpeedRunModel.STARTED_AT, startedAt);
        row.set(SpeedRunModel.ENDED_AT, startedAt);
        row.set(SpeedRunModel.OUTCOME, SpeedOutcome.MEASURED.key());
        model.save(row);
    }

    private static Microcopy removeComputer(String name) {
        return Objects.requireNonNull(OperationPipeline.invoke(OperationRequest.of(SpeedParts.REMOVE,
                CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
            .preset(new SpeedParts.RemoveInput(name))).value());
    }

    /** @return the words of the refusal a call raised, in English */
    private static String refusal(Runnable call) {
        try {
            call.run();
        } catch (Violations refused) {
            List<String> said = new ArrayList<>();
            for (Violation violation : refused) {
                said.add(words(violation.message()));
            }
            return String.join(" / ", said);
        }
        throw new AssertionError("the call was not refused");
    }

    /** @return a result file's text with another start: another run of the same machine */
    private static String startedAt(String text, Instant at) {
        return text.replaceFirst("\"startedAt\": \"[^\"]+\"", "\"startedAt\": \"" + at + "\"");
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** @return the measure run, once it ended */
    private static OperationRun measure(int serverId, boolean withoutDisk) {
        return ended(start(serverId, withoutDisk));
    }

    private static long start(int serverId, boolean withoutDisk) {
        Long runId = OperationPipeline.invoke(OperationRequest.of(SpeedOperations.MEASURE,
                CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
            .subjectKeys(List.of(String.valueOf(serverId))).preset(new SpeedOperations.Measure(withoutDisk))
            .invocation(Uuids.v7())).run();
        return Objects.requireNonNull(runId);
    }

    private static Microcopy stop(int serverId) {
        return Objects.requireNonNull(OperationPipeline.invoke(OperationRequest.of(SpeedOperations.STOP,
                CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
            .subjectKeys(List.of(String.valueOf(serverId))).invocation(Uuids.v7())).value());
    }

    private static OperationRun ended(long runId) {
        try {
            return CommittedWrites.awaitValue(OperationRunModel.MODEL_ID, WAIT, () -> {
                OperationRun now = OperationRuns.of(runId, TenantConduits.operator());
                return now != null && now.status().isTerminal() ? now : null;
            });
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for run " + runId, interrupted);
        }
    }

    /** Settles until the run is "outcome unknown": its program first gets SIGTERM, then is found gone. */
    private static void settledUnknown(int runId, String step) {
        Poll.until(step + ": the recovery finds the program gone", WAIT, () -> {
            SpeedRuns.settle();
            return SpeedOutcome.OUTCOME_UNKNOWN.key().equals(Models.get(SpeedRunModel.class).findById(runId)
                .get(SpeedRunModel.OUTCOME));
        });
    }

    private static void unpackInto(HostShell shell, String tested, String name, Path archive) {
        try {
            SpeedProgram.unpack(shell, tested, name, archive);
        } catch (SpeedProgram.Refused refused) {
            throw new IllegalStateException("an unpack was refused: " + refused.key() + " " + refused.args());
        }
    }

    /** @return the names in a folder */
    private static List<String> names(Path folder) throws IOException {
        List<String> found = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
            entries.forEach(entry -> found.add(entry.getFileName().toString()));
        }
        return found;
    }

    private static void drain(BufferedReader lines) {
        try {
            while (lines.readLine() != null) {
                // The program's last lines, read so it never waits on a full pipe.
            }
        } catch (IOException closed) {
            // Its pipe closed with it.
        }
    }

    private static Path copyOf(SpeedProgram.Source source) {
        try {
            return source.copy();
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
    }

    private static String outcomeOf(int runId) {
        return Objects.requireNonNull(Models.get(SpeedRunModel.class).findById(runId)).get(SpeedRunModel.OUTCOME);
    }

    /** @return the scratch files in the data folder */
    private static List<Path> scratchFiles() {
        List<Path> found = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(DataDirectory.path(), Scratch.GLOB)) {
            files.forEach(found::add);
        } catch (IOException unlisted) {
            throw new IllegalStateException(unlisted);
        }
        return found;
    }

    private static Long pidOf(String machine) {
        Row running = SpeedRuns.running(machine);
        if (running == null) {
            return null;
        }
        Row whole = Models.get(SpeedRunModel.class).findById(running.get(SpeedRunModel.ID));
        return whole == null ? null : whole.get(SpeedRunModel.PID);
    }

    private static List<Row> runs(String machine) {
        return SpeedRuns.runsOf(machine, 1000);
    }

    private static Row newest(String machine) {
        return runs(machine).getFirst();
    }

    /** @return a server record of this test on a machine of its own that answers nothing (ssh to a .invalid name) */
    private static int server(String host) {
        HostModel hosts = Models.get(HostModel.class);
        Row row = hosts.createEmptyRow();
        row.set(HostModel.NAME, "bh1-" + host + "-" + McpCalls.letters());
        row.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        row.set(HostModel.MODE, HostModel.MODE_SSH);
        row.set(HostModel.SSH_TARGET, "root@" + host + ".invalid");
        hosts.save(row);
        return row.get(HostModel.ID);
    }

    /** Gives another machine the local machine's measured runs, as rows its own runs would have written. */
    private static void copyRuns(String from, String to) {
        SpeedRunModel model = Models.get(SpeedRunModel.class);
        for (Row run : SpeedRuns.runsOf(from, 1000)) {
            if (run.get(SpeedRunModel.SUMMARY) == null) {
                continue;
            }
            Row copy = model.createEmptyRow();
            copy.set(SpeedRunModel.MACHINE, to);
            copy.set(SpeedRunModel.TRIGGER, run.get(SpeedRunModel.TRIGGER));
            copy.set(SpeedRunModel.STARTED_AT, run.get(SpeedRunModel.STARTED_AT));
            copy.set(SpeedRunModel.ENDED_AT, run.get(SpeedRunModel.ENDED_AT));
            copy.set(SpeedRunModel.OUTCOME, run.get(SpeedRunModel.OUTCOME));
            copy.set(SpeedRunModel.SUMMARY, run.get(SpeedRunModel.SUMMARY));
            copy.set(SpeedRunModel.RESULT, run.get(SpeedRunModel.RESULT));
            model.save(copy);
        }
    }

    /** @return a run left "running" on a machine, as a follower gone with its process leaves it */
    private static int runningRow(String machine, String resultPath) {
        SpeedRunModel model = Models.get(SpeedRunModel.class);
        Row row = model.createEmptyRow();
        row.set(SpeedRunModel.MACHINE, machine);
        row.set(SpeedRunModel.TRIGGER, SpeedRuns.Trigger.PERSON.key());
        row.set(SpeedRunModel.STARTED_AT, Now.instant().minus(Duration.ofDays(1)));
        row.set(SpeedRunModel.OUTCOME, SpeedOutcome.RUNNING.key());
        row.set(SpeedRunModel.RESULT_PATH, resultPath);
        row.set(SpeedRunModel.FOLLOWER, "silent" + McpCalls.letters());
        model.save(row);
        return SpeedRuns.idOf(row);
    }

    /** Switches a server's weekly run on at a time, set long before it. */
    private static void weeklyRow(int serverId, ZonedDateTime at) {
        SpeedWeeklyModel model = Models.get(SpeedWeeklyModel.class);
        Row row = model.createEmptyRow();
        row.set(SpeedWeeklyModel.HOST_ID, serverId);
        row.set(SpeedWeeklyModel.WEEKDAY, at.getDayOfWeek().getValue());
        row.set(SpeedWeeklyModel.HOUR, at.getHour());
        row.set(SpeedWeeklyModel.MINUTE, at.getMinute());
        row.set(SpeedWeeklyModel.SET_AT, Instant.EPOCH);
        model.save(row);
    }

    /** @return the speed lines of the server's read, by name */
    private static Map<String, String> read(int serverId) {
        Map<String, String> said = new LinkedHashMap<>();
        for (RecordReadLines.Line line : SpeedTab.readLines(List.of(String.valueOf(serverId)),
                TenantConduits.operator()).getOrDefault(String.valueOf(serverId), List.of())) {
            said.put(line.name(), line.value());
        }
        HohenheimShown.TEXT.assertNothingBroken("the read of server " + serverId, String.join("\n", said.values()));
        return said;
    }

    /** @return a page as the operator is served it, once it is shown to say nothing no person would accept */
    private String shown(String path) throws Exception {
        HttpResponse<String> page = adminGet(path);
        assertThat(page.statusCode()).as(path + " answers").isEqualTo(200);
        HohenheimShown.TEXT.assertNothingBroken(path, ShownText.of(page.body()));
        return page.body();
    }

    /** @return scratch files and run result files left in the data folder */
    private static List<Path> leftovers() throws Exception {
        List<Path> found = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(DataDirectory.path(), Scratch.GLOB)) {
            files.forEach(found::add);
        }
        Path home = DataDirectory.path().resolve(SpeedProgram.HOME);
        if (Files.isDirectory(home)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(home, "run-*.json")) {
                files.forEach(found::add);
            }
        }
        return found;
    }

    /** @return copies of a download the controller kept beside its data, which it never does */
    private static List<Path> controllerCopies() throws Exception {
        List<Path> found = new ArrayList<>();
        Path home = DataDirectory.path().resolve(SpeedProgram.HOME);
        if (Files.isDirectory(home)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(home, "*.tar.gz*")) {
                files.forEach(found::add);
            }
        }
        return found;
    }

    private static void clear(int serverId, String machine) {
        Models.get(SpeedRunModel.class).find().where(SpeedRunModel.MACHINE.eq(machine)).delete();
        Models.get(SpeedWeeklyModel.class).find().where(SpeedWeeklyModel.HOST_ID.eq(serverId)).delete();
    }

    /** Describes the stand-in machine of the next runs: Stand-in Vendor's, its steps taking no real time unless set. */
    private static void machine(Path control, String... settings) throws IOException {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("fact.runtime.vendor", "Stand-in Vendor");
        values.put("stepMillis", "0");
        for (int at = 0; at < settings.length; at += 2) {
            values.put(settings[at], settings[at + 1]);
        }
        control(control, values);
    }

    /** Runs the run's follower's lease renewal now (Leases.heartbeatHeld), so it hears at once that it was revoked. */
    private static void renewNow(int runId) {
        Row run = Objects.requireNonNull(Models.get(SpeedRunModel.class).findById(runId));
        String token = Objects.requireNonNull(run.get(SpeedRunModel.FOLLOWER));
        Leases.of(Models.get(SpeedRunModel.class).getResolvedDatasource()).heartbeatHeld(SpeedRuns.RUN_KEYS.key(token));
    }

    private static int count(String html, String needle) {
        int found = 0;
        for (int at = html.indexOf(needle); at >= 0; at = html.indexOf(needle, at + needle.length())) {
            found++;
        }
        return found;
    }

    private static String words(Microcopy copy) {
        return copy.resolve(ENGLISH, Zenit.getMessageResolver());
    }
}
