package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SpeedRunModel;
import be.elevenways.hohenheim.model.SpeedWeeklyModel;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.cms.SpeedOperations;
import be.elevenways.hohenheim.server.cms.SpeedTab;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.ServerProgramCheck;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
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
import be.elevenways.zenit.bench.Family;
import be.elevenways.zenit.bench.LeftOutReason;
import be.elevenways.zenit.bench.ReferenceTable;
import be.elevenways.zenit.bench.Scratch;
import be.elevenways.zenit.bench.StandInBench;
import be.elevenways.zenit.bench.Watchdog;
import be.elevenways.zenit.bench.Workload;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.lease.RunClaims;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.test.support.CommittedWrites;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An operator measures the controller's own server with a STAND-IN program (zenit-bench's real command, protocol,
 * result file, scratch file, room rule and stop over stand-in workloads, built from its test fixtures), and the Speed
 * tab, the server's read and the assistant's tool say what it measured, board FO178 screens 1 and 3.
 *
 * AIDEV-NOTE: the stand-in rides a download built here (a {@code zenit-bench/bench} launcher running StandInBench on
 * this test's own classpath), handed to {@link SpeedProgram#SOURCE}; everything after that is the product's own road:
 * the real local shell unpacks it under the data folder, starts it, follows its lines, stores its process and signals
 * it. The launcher reads a mode file first, so a step can make it print a line that is no JSON, end without a word or
 * be given an option the program refuses. Scores read against the stand-in's reference (500 per workload, so a
 * processor step of 10 units in 10 ms reads 200). Another Hohenheim process is stood in for by an independent lease
 * coordinator (Leases.independent), and a follower that dies by its lease being revoked, which is what production
 * sees when a follower is lost.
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
    void anOperatorMeasuresAServerSeesItStopsItAndTheTabClaimsOnlyWhatWasEstablished() throws Exception {
        Path work = Files.createTempDirectory("speed-journey");
        Path control = work.resolve("control.properties");
        Path mode = work.resolve("mode");
        Files.writeString(control, "");
        Files.writeString(mode, "");
        // The tested folder is this run's own and starts empty: a red run before never leaves its program, its lock, a
        // result file or a stand-in still holding that lock where this one measures.
        String dataBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.DATA_PATH);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH,
            Files.createDirectories(work.resolve("data")).toString());
        SpeedProgram.Source sourceBefore = SpeedProgram.SOURCE.installed();
        SpeedResults.Reference referenceBefore = SpeedResults.REFERENCE.installed();
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        Path archive = standIn(work, control, mode);
        String archiveSum = SpeedProgram.sha256(archive);
        AtomicReference<CountDownLatch> gate = new AtomicReference<>();
        CountDownLatch unpacking = new CountDownLatch(1);
        SpeedProgram.SOURCE.install(new SpeedProgram.Source() {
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
        });
        SpeedResults.REFERENCE.install(() -> ReferenceTable.Lookup.of(standInReference()));
        int localId = HostModel.localHostId();
        Row local = Objects.requireNonNull(Models.get(HostModel.class).findById(localId));
        String machine = ServerMachines.keyOf(local);
        String name = SpeedProgram.nameOf(local);
        String page = "/admin/" + HohenheimSlugs.HOSTS + "/" + localId + "/page/" + HohenheimSlugs.Tab.SPEED;
        List<Integer> extra = new ArrayList<>();
        try {
            clear(localId, machine);

            // 1. Never measured: the tab offers Measure now, says no number was measured and that the weekly run is
            //    off, five figures saying the same, and the read says it too; nothing is stored.
            String never = adminGet(page).body();
            assertThat(never).as("step 1: the tab answers").contains("data-hh-speed")
                .contains("How fast " + name + " is").contains("Not measured in the last six months.")
                .contains("Measured only when asked: the weekly run is off.").contains("data-hh-speed-measure")
                .doesNotContainPattern(RUN_ROW.pattern());
            assertThat(count(never, "data-hh-speed-figure=\"")).as("step 1: five figures always").isEqualTo(5);
            assertThat(read(localId)).as("step 1: the read says no number")
                .containsEntry("speed one-core", "Not measured in the last six months.")
                .containsEntry("speed when", "Not measured in the last six months. Measured only when asked: the"
                    + " weekly run is off.");
            assertThat(runs(machine)).as("step 1: nothing stored").isEmpty();

            // 2. Measure now, the launcher printing a line that is no JSON first: one run, its five steps the five
            //    numbers, its outcome in words; the row holds the machine, the tested folder, the result path and the
            //    process the program said, and the summary the tab reads; the tab shows the five numbers with their
            //    sentences, the run, and what the machine said about itself in seven lines; nothing stays behind.
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor"));
            Files.writeString(mode, "noise");
            OperationRun first = measure(localId, false);
            Files.writeString(mode, "");
            assertThat(words(Objects.requireNonNull(first.outcome()))).as("step 2: the run says how it ended")
                .isEqualTo(name + ": Measured");
            assertThat(first.stepsDone()).as("step 2: five numbers, five steps").isEqualTo(5L);
            Row stored = newest(machine);
            assertThat(stored.get(SpeedRunModel.MACHINE)).as("step 2: the machine").isEqualTo(machine);
            assertThat((String) stored.get(SpeedRunModel.FOLDER)).as("step 2: the folder as the machine resolved it")
                .isEqualTo(DataDirectory.path().toRealPath().toString());
            assertThat((String) stored.get(SpeedRunModel.RESULT_PATH)).as("step 2: the result path it ran with")
                .isEqualTo(DataDirectory.path().toRealPath() + "/.zenit-bench/run-" + stored.get(SpeedRunModel.ID)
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
            String afterFirst = adminGet(page).body();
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
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor", "stepMillis", "40"));
            long slow = start(localId, false);
            Poll.until("step 3: the slow run's process is stored", WAIT, () -> pidOf(machine) != null);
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
            assertThat(SpeedProgram.ask(HostShell.local(), "/nowhere/.zenit-bench/run-1.json", true, false))
                .as("step 3: no process of that run lives here").isEqualTo(SpeedProgram.Seen.GONE);
            assertThat(sleeper.isAlive()).as("step 3: and another process is never signalled").isTrue();
            sleeper.stop();
            sleeper.close();

            // 4. Too little room (Jelle's ruling): the program leaves the disk part out in its own numbers and
            //    measures the rest (exit 3); the run is stored, the disk numbers keep their earlier values with
            //    their date, and an alert and the run list say why, in the program's numbers.
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor", "freeBytes", "5000000000"));
            OperationRun roomy = measure(localId, false);
            assertThat(words(Objects.requireNonNull(roomy.outcome()))).as("step 4: the rest is measured")
                .isEqualTo(name + ": Measured in part");
            String room = adminGet(page).body();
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

            // 5. Measured without the disk part on purpose: the run says so, and no alert claims a refusal.
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor"));
            OperationRun partial = measure(localId, true);
            assertThat(words(Objects.requireNonNull(partial.outcome()))).as("step 5: measured in part")
                .isEqualTo(name + ": Measured in part");
            Map<String, String> asked = read(localId);
            assertThat(asked.get("speed run 1")).as("step 5: the run says it left the disk part out")
                .contains("Without the disk part.").doesNotContain("Disk part not measured");
            assertThat(asked).as("step 5: left out on purpose is no alert").doesNotContainKey("speed left-out");

            // 6. A disturbed run is kept and marked, its processor numbers quiet in the list, set aside beside the
            //    chart's line; the figure shows the newest value not disturbed, with its date.
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor", "share", "0.5"));
            measure(localId, true);
            SpeedResults.Speed speed = SpeedResults.of(machine);
            assertThat(speed.runs().getFirst().disturbed(Family.ONE_CORE)).as("step 6: disturbed, kept").isTrue();
            String disturbed = adminGet(page).body();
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
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor"));
            measure(localId, false);
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor", "fact.system.kernel", "6.12.57",
                "work", "7"));
            measure(localId, false);
            String changed = adminGet(page).body();
            assertThat(changed).as("step 7: the drop, named").contains("data-hh-speed-changed")
                .contains("One core dropped by 30%").contains(" between ")
                .contains("Between those two runs these changed: Kernel from 6.12.48 to 6.12.57.")
                .as("step 7: the run where the facts changed is marked").contains("class=\"marker-line\"")
                .as("step 7: one chart, the dropped number picked").contains("data-hh-speed-chart=\"one-core\"");
            assertThat(count(changed, "data-hh-speed-chart=\"")).as("step 7: one chart").isEqualTo(1);
            assertThat(count(changed, "data-hh-speed-pick=\"")).as("step 7: a picker of five").isEqualTo(5);
            assertThat(adminGet(page + "?number=memory").body()).as("step 7: the address picks")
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
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor", "stepMillis", "40"));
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
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor"));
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
            int silentRun = runningRow("speed-a.invalid", "/srv/.zenit-bench/run-0.json");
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
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor"));
            int held = SpeedRuns.open(local, SpeedRuns.Trigger.PERSON, "Ada", true);
            assertThat(SpeedRuns.settle(rival)).as("step 13: another process finds no lost follower").isZero();
            assertThatThrownBy(() -> SpeedRuns.open(local, SpeedRuns.Trigger.PERSON, "Ada", true))
                .as("step 13: never a second beside it").isInstanceOf(SpeedProgram.Refused.class);
            assertThat(SpeedRuns.measure(local, held, true, SpeedRuns.Listener.NONE))
                .as("step 13: its follower measures it to its end").isEqualTo(SpeedOutcome.MEASURED);

            // 14. A lost follower whose program still runs: left while it runs, never signalled; once it ended, the
            //     result it wrote is its outcome, picked up, and its result file removed.
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor", "stepMillis", "8"));
            long lostOp = start(localId, false);
            Poll.until("step 14: the process is stored", WAIT, () -> pidOf(machine) != null);
            int lost = SpeedRuns.idOf(Objects.requireNonNull(SpeedRuns.running(machine)));
            assertThat(RunClaims.of(rival, SpeedRuns.RUN_KEYS).stopElsewhere("", List.of()))
                .as("step 14: its follower's lease is taken away").isEqualTo(1);
            assertThat(SpeedRuns.settle(rival)).as("step 14: the lost follower is found").isEqualTo(1);
            assertThat(outcomeOf(lost)).as("step 14: its program still runs: left").isEqualTo(SpeedOutcome.RUNNING
                .key());
            ended(lostOp);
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
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor", "stepMillis", "15"));
            long deadOp = start(localId, false);
            Poll.until("step 15: the disk part's scratch file exists", WAIT, () -> !scratchFiles().isEmpty());
            int dead = SpeedRuns.idOf(Objects.requireNonNull(SpeedRuns.running(machine)));
            long deadPid = Objects.requireNonNull(pidOf(machine));
            RunClaims.of(rival, SpeedRuns.RUN_KEYS).stopElsewhere("", List.of());
            ended(deadOp);
            assertThat(HostShell.local().run("kill -KILL " + deadPid).ok()).as("step 15: the program dies hard")
                .isTrue();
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
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor", "stepMillis", "200"));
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
            control(control, Map.of("fact.runtime.vendor", "Stand-in Vendor", "stepMillis", "40"));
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

            // 21. A lost run whose program wrote "stopped" in its result: that is its own outcome, picked up as it is,
            //     keeping nothing, and its result file removed.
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
                .as("step 21: stopped, picked up").isEqualTo(SpeedOutcome.STOPPED.key() + " "
                    + SpeedRuns.OwnReason.PICKED_UP.key());
            assertThat((Object) pickedStopped.get(SpeedRunModel.RESULT)).as("step 21: a stopped run keeps nothing")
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
            assertThat(SpeedProgram.ask(blind, "/nowhere/.zenit-bench/run-1.json", false, false))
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
            assertThat(names(race.resolve(own))).as("step 24: nothing nested").containsExactly("zenit-bench");
            assertThat(race.resolve(own).resolve("zenit-bench/bench")).as("step 24: the program").isExecutable();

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
            int orphan = runningRow("speed-gone.invalid", "/srv/.zenit-bench/run-0-gone.json");
            assertThat(SpeedRuns.settle(rival)).as("step 26: the lost run is found").isEqualTo(1);
            Row orphaned = Objects.requireNonNull(Models.get(SpeedRunModel.class).findById(orphan));
            assertThat(orphaned.get(SpeedRunModel.OUTCOME) + " " + orphaned.get(SpeedRunModel.REASON))
                .as("step 26: outcome unknown, its server removed").isEqualTo(SpeedOutcome.OUTCOME_UNKNOWN.key() + " "
                    + SpeedRuns.OwnReason.SERVER_REMOVED.key());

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

            // 29. Every member of the program's vocabularies and Hohenheim's own has its words in both catalogs.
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
        } finally {
            // A run a red step left followed is stopped the proper way, never left running beside the next run.
            SpeedRuns.stopFollowed();
            Now.setOffset(Duration.ZERO);
            SpeedProgram.SOURCE.restoreInstalled(sourceBefore);
            SpeedResults.REFERENCE.restoreInstalled(referenceBefore);
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.DATA_PATH, dataBefore);
            clear(localId, machine);
            Models.get(SpeedRunModel.class).find().where(SpeedRunModel.MACHINE.in(List.of("speed-a.invalid",
                "speed-b.invalid", "speed-gone.invalid"))).delete();
            for (int id : extra) {
                Row row = Models.get(HostModel.class).findById(id);
                if (row != null) {
                    HardDeletes.row(Models.get(HostModel.class), row);
                }
            }
        }
    }

    /**
     * @return the stand-in download: a launcher running StandInBench on this test's classpath, packed as the real;
     *         its mode file makes it print a line that is no JSON first (noise), end without a word (silent) or hand
     *         the program an option it refuses (usage)
     */
    private static Path standIn(Path work, Path control, Path mode) throws Exception {
        Path folder = Files.createDirectories(work.resolve("pack/zenit-bench"));
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Files.writeString(folder.resolve("bench"), "#!/bin/sh\ncase \"$(cat " + HostShell.quote(mode.toString())
            + " 2>/dev/null)\" in\n  noise) echo 'this line is no JSON' ;;\n  silent) exit 0 ;;\n"
            + "  usage) set -- \"$@\" --no-such-option ;;\nesac\nexec " + HostShell.quote(java.toString()) + " -D"
            + StandInBench.CONTROL + "=" + HostShell.quote(control.toString()) + " -cp "
            + HostShell.quote(System.getProperty("java.class.path")) + " " + StandInBench.class.getName()
            + " \"$@\"\n");
        Path archive = work.resolve("stand-in.tar.gz");
        HostShell.Result packed = HostShell.local().run("chmod 755 " + HostShell.quote(folder.resolve("bench")
            .toString()) + " && tar -czf " + HostShell.quote(archive.toString()) + " -C "
            + HostShell.quote(work.resolve("pack").toString()) + " zenit-bench");
        assertThat(packed.ok()).as("the stand-in download is packed: " + packed.text()).isTrue();
        return archive;
    }

    /** @return the stand-in's reference: 500 for each of its workloads, as StandInBench measures against */
    private static ReferenceTable standInReference() {
        Map<String, Double> values = new LinkedHashMap<>();
        for (Workload workload : List.of(Workload.ONE_CORE_COMPRESS, Workload.ALL_CORES_COMPRESS,
                Workload.MEMORY_LATENCY_ONE, Workload.DISK_SEQUENTIAL_READ, Workload.SAFE_WRITES_SYNCED)) {
            values.put(workload.key(), 500.0);
        }
        return new ReferenceTable(new ReferenceTable.Identity("stand-in", true), Workload.SET_VERSION,
            "a stand-in machine", values, List.of(), List.of());
    }

    private static void control(Path control, Map<String, String> values) throws Exception {
        StringBuilder text = new StringBuilder();
        values.forEach((key, value) -> text.append(key).append('=').append(value).append('\n'));
        Files.writeString(control, text.toString());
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
        return said;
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
