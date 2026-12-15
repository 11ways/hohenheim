package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SpeedRunModel;
import be.elevenways.hohenheim.server.cms.SpeedTab;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.server.process.Termination;
import be.elevenways.zenit.bench.RunSummary;
import be.elevenways.zenit.bench.Family;
import be.elevenways.zenit.bench.LeftOutReason;
import be.elevenways.zenit.bench.Scratch;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The REAL measuring program, as this build carries it, on a real server through Hohenheim's own run: unpacked there
 * over ssh, run, its lines followed and its result read back, a second run stopped mid-way, and nothing of its own
 * left behind but its program folder. What SpeedJourneyTest's stand-in cannot prove: the archive, its pinned runtime and the real workloads.
 *
 * AIDEV-NOTE: the server is reached by plain ssh as root, as the other live tests reach it; its record is a bare one
 * of this test whose shell is that ssh, so nothing is enrolled. The program's folder and its result are removed at the
 * end; every name it makes there starts with the lane's prefix or is the program's own. Prints its timings and the
 * read for the landing's report.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow")
class SpeedLiveTest extends HohenheimHttpTestBase {

    /** The live server; override with {@code -Dhohenheim.live.speed.host=user@host}. */
    private static final String HOST = System.getProperty("hohenheim.live.speed.host", "root@10.47.1.99");

    @Test
    void theRealProgramMeasuresARealServerThroughHohenheimsOwnRunAndLeavesNothingBehind() throws Exception {
        HostShell live = ssh(HOST);
        HostShell.Result reachable = live.run("echo ok", 20);
        LiveLane.require(LiveLane.Need.REMOTE_HOST, reachable.ok(), "no ssh to " + HOST + ": " + reachable.text());
        String tag = McpCalls.letters();
        HostModel hosts = Models.get(HostModel.class);
        Row row = hosts.createEmptyRow();
        row.set(HostModel.NAME, "bh1-speed-" + tag);
        row.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        row.set(HostModel.MODE, HostModel.MODE_SSH);
        row.set(HostModel.SSH_TARGET, HOST);
        hosts.save(row);
        int serverId = row.get(HostModel.ID);
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), serverId)
            ? live : real.of(server));
        Row server = Objects.requireNonNull(hosts.findById(serverId));
        String machine = ServerMachines.keyOf(server);
        String tested = VolumeBackends.volumeRoot();
        try {
            // 1. One run of the real program through Hohenheim's own road, with its disk part. Daystrom keeps under
            //    10 GB free, so the program leaves the disk part out in its own numbers and measures the rest
            //    (Jelle's ruling: the run is never stopped for room); a server with room measures all five.
            List<String> heard = new ArrayList<>();
            SpeedOutcome outcome = measure(server, true, heard, tested);
            assertThat(outcome).as("step 1: the program ran there and Hohenheim saw it end")
                .isIn(SpeedOutcome.MEASURED, SpeedOutcome.MEASURED_IN_PART);
            assertThat(heard).as("step 1: the five families were heard in the program's order").hasSize(5);
            SpeedResults.Run run = SpeedResults.of(machine).runs().getFirst();
            RunSummary summary = Objects.requireNonNull(run.summary(), "step 1: the result was read back");
            assertThat(run.folder()).as("step 1: the row holds the tested folder as the machine resolved it")
                .isNotNull();
            if (outcome == SpeedOutcome.MEASURED_IN_PART) {
                RunSummary.FamilySummary disk = Objects.requireNonNull(summary.family(Family.DISK));
                assertThat(disk.leftOut()).as("step 1: the disk part was left out for room")
                    .isEqualTo(LeftOutReason.TOO_LITTLE_ROOM.key());
                assertThat(disk.numbers()).as("step 1: in the program's own numbers")
                    .containsKeys("freeBytes", "scratchBytes", "leftBytes", "minimumLeftBytes");
                assertThat(summary.family(Family.ONE_CORE)).as("step 1: the rest measured").isNotNull()
                    .matches(RunSummary.FamilySummary::measured);
            }
            assertThat(SpeedResults.factsOf(run).get("system.architecture")).as("step 1: that machine's own facts")
                .isNotNull();
            for (RecordReadLines.Line line : SpeedTab.readLines(List.of(String.valueOf(serverId)),
                    TenantConduits.operator()).getOrDefault(String.valueOf(serverId), List.of())) {
                System.out.println("SPEED LIVE READ: " + line.name() + ": " + line.value());
            }
            assertThat(left(live, tested)).as("step 1: no scratch file and no result file stay").isEqualTo("0");

            // 2. A second run is stopped mid-way: SIGTERM reaches the program proven by its result path, it ends
            //    "stopped", and the machine holds no process of it, no scratch file and no result file.
            int second = SpeedRuns.open(server, SpeedRuns.Trigger.PERSON, "bh1 live test", false);
            Instant began = Now.instant();
            CompletableFuture<SpeedOutcome> going = CompletableFuture.supplyAsync(() ->
                SpeedRuns.measure(server, second, false, SpeedRuns.Listener.NONE));
            Poll.until("step 2: the program said its process and measured its first number", Duration.ofMinutes(3),
                () -> {
                    Row now = Models.get(SpeedRunModel.class).findById(second);
                    String progress = now == null ? null : now.get(SpeedRunModel.PROGRESS);
                    return now != null && now.get(SpeedRunModel.PID) != null && progress != null
                        && progress.contains("\"measured\"");
                });
            assertThat(SpeedRuns.stop(machine)).as("step 2: the stop was delivered")
                .isEqualTo(SpeedRuns.Stopped.ASKED);
            SpeedOutcome stopped = going.get(2, TimeUnit.MINUTES);
            String resultPath = Models.get(SpeedRunModel.class).findById(second).get(SpeedRunModel.RESULT_PATH);
            System.out.println("SPEED LIVE: the second run ended " + stopped.key() + " after "
                + Duration.between(began, Now.instant()).toSeconds() + " s; result path " + resultPath);
            assertThat(stopped).as("step 2: stopped").isEqualTo(SpeedOutcome.STOPPED);
            assertThat(SpeedProgram.ask(live, Objects.requireNonNull(resultPath), false, false))
                .as("step 2: no process of it lives there").isEqualTo(SpeedProgram.Seen.GONE);
            assertThat(left(live, tested)).as("step 2: no scratch file and no result file stay").isEqualTo("0");

            // 3. Never two on one machine, held by the machine itself: a launch another install made there holds its
            //    lock, so Hohenheim's own measurement is refused, in words, and recorded; nothing of it stays.
            SpeedProgram.Installed installed = SpeedProgram.install(server);
            String otherPath = installed.resultFile(0, "bh1otherinstall");
            RunningProcess other = Objects.requireNonNull(live.start(installed.command(otherPath, false),
                Duration.ofMinutes(5)));
            try {
                BufferedReader otherLines = new BufferedReader(new InputStreamReader(other.stdout(),
                    StandardCharsets.UTF_8));
                assertThat(otherLines.readLine()).as("step 3: the other launch holds the lock").startsWith("pid ");
                int third = SpeedRuns.open(server, SpeedRuns.Trigger.PERSON, "bh1 live test", false);
                SpeedOutcome refused = SpeedRuns.measure(server, third, false, SpeedRuns.Listener.NONE);
                Row refusedRow = Objects.requireNonNull(Models.get(SpeedRunModel.class).findById(third));
                System.out.println("SPEED LIVE: a measurement beside another install's ended " + refused.key()
                    + ", reason " + refusedRow.get(SpeedRunModel.REASON) + ": " + SpeedRuns.Skip.ALREADY_MEASURING
                    .words().resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver()));
                assertThat(refused).as("step 3: refused by the machine's lock").isEqualTo(SpeedOutcome.SKIPPED);
                assertThat((String) refusedRow.get(SpeedRunModel.REASON)).as("step 3: and why")
                    .isEqualTo(SpeedRuns.Skip.ALREADY_MEASURING.key());
            } finally {
                SpeedProgram.ask(live, otherPath, true, false);
                other.await(Duration.ofMinutes(1));
                other.close();
            }
            assertThat(left(live, tested)).as("step 3: no scratch file and no result file stay").isEqualTo("0");

            // 4. The machine is clean afterwards: the program's folder, its lock with it, goes, and no process of the
            //    program runs there any more.
            HostShell.Result cleaned = live.run("rm -rf -- " + HostShell.quote(tested + "/" + SpeedProgram.HOME)
                + "; [ -e " + HostShell.quote(tested + "/" + SpeedProgram.HOME) + " ] && echo left || echo clean;"
                + " for e in /proc/[0-9]*/exe; do case $(readlink \"$e\" 2>/dev/null) in */"
                + SpeedProgram.HOME + "/*) echo running;; esac; done", 60);
            System.out.println("SPEED LIVE: after the runs the machine says " + cleaned.text().replace('\n', ' '));
            assertThat(cleaned.text().trim()).as("step 4: nothing of the program stays or runs there")
                .isEqualTo("clean");
        } finally {
            // The program's folder, then the tested folder and its parents as far as they are empty (an unpack on a
            // host without apps makes them).
            live.run("rm -rf " + HostShell.quote(tested + "/" + SpeedProgram.HOME) + "; rmdir -p "
                + HostShell.quote(tested) + " 2>/dev/null; true", 60);
            Models.get(SpeedRunModel.class).find().where(SpeedRunModel.MACHINE.eq(machine)).delete();
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            HostFixtures.remove(serverId);
        }
    }

    /** @return how many scratch and result files of the program stay in the tested folder, as the machine counts */
    private static String left(@NonNull HostShell live, @NonNull String tested) {
        HostShell.Result left = live.run("cd " + HostShell.quote(tested) + " && { ls -a; ls -a "
            + HostShell.quote(SpeedProgram.HOME) + "; } | grep -c -E " + HostShell.quote("^("
            + Scratch.GLOB.replace(".", "\\.").replace("*", ".*") + "|run-.*\\.json)$"), 20);
        System.out.println("SPEED LIVE: left " + left.text());
        return left.text().trim();
    }

    /** @return how one run through SpeedRuns ended, printing its timing and what it kept */
    private static SpeedOutcome measure(@NonNull Row server, boolean disk, @NonNull List<String> heard,
                                        @NonNull String tested)
            throws SpeedProgram.Refused {
        int runId = SpeedRuns.open(server, SpeedRuns.Trigger.PERSON, "bh1 live test", disk);
        Instant began = Now.instant();
        SpeedOutcome outcome = SpeedRuns.measure(server, runId, disk, new SpeedRuns.Listener() {
            @Override
            public void familyEnded(@NonNull Family family, @Nullable Double score, @Nullable LeftOutReason leftOut) {
                heard.add(family.key() + "=" + (leftOut != null ? "left out: " + leftOut.key() : score));
            }
        });
        Row stored = Objects.requireNonNull(Models.get(SpeedRunModel.class).findById(runId));
        System.out.println("SPEED LIVE: " + HOST + " tested folder " + tested + ", disk " + disk + ", outcome "
            + outcome.key() + " in " + Duration.between(began, Now.instant()).toSeconds() + " s, families " + heard
            + ", archive " + stored.get(SpeedRunModel.ARCHIVE) + ", reason " + stored.get(SpeedRunModel.REASON)
            + ", refusal " + String.valueOf((Object) stored.get(SpeedRunModel.REFUSAL)).replace('\n', ' '));
        return outcome;
    }

    /** @return a shell on {@code target} over plain ssh that runs, feeds and starts snippets as HostShell's own does */
    private static HostShell ssh(@NonNull String target) {
        return new HostShell() {

            private List<String> argv(String script) {
                return List.of("ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10",
                    "-o", "StrictHostKeyChecking=accept-new", target, "sh", "-c", HostShell.quote(script));
            }

            @Override
            public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
                return outcome(Subprocess.of(argv(script)).mergeStderr(), timeoutSeconds);
            }

            @Override
            public @NonNull Result runFeeding(@NonNull String script, @NonNull Path source, long timeoutSeconds) {
                try (InputStream input = Files.newInputStream(source)) {
                    return outcome(Subprocess.of(argv(script)).stdin(input).mergeStderr(), timeoutSeconds);
                } catch (IOException failed) {
                    return new Result(1, String.valueOf(failed.getMessage()));
                }
            }

            @Override
            public @Nullable RunningProcess start(@NonNull String script, @NonNull Duration timeout) {
                return Subprocess.of(argv(script)).stdinPipe().streamStdout().stderrLimit(1 << 20).timeout(timeout)
                    .stopGrace(Duration.ZERO).start();
            }

            @Override
            public @Nullable RunningProcess startFollowed(@NonNull String script, @NonNull Duration timeout,
                                                          @NonNull Duration stopGrace) {
                return Subprocess.of(argv(script)).stdinPipe().streamStdout().stderrLimit(1 << 20).timeout(timeout)
                    .stopGrace(stopGrace).ownerStopsAtExit().start();
            }

            @Override
            public @NonNull String machine() {
                return target;
            }

            private Result outcome(Subprocess builder, long timeoutSeconds) {
                try {
                    ProcessOutcome outcome = builder.timeout(Duration.ofSeconds(timeoutSeconds)).runChecked();
                    if (outcome.termination() == Termination.TIMED_OUT) {
                        return new Result(1, "the ssh command timed out");
                    }
                    return new Result(outcome.exitCode(), outcome.stdout().text().trim());
                } catch (IOException failed) {
                    return new Result(1, String.valueOf(failed.getMessage()));
                }
            }
        };
    }
}
