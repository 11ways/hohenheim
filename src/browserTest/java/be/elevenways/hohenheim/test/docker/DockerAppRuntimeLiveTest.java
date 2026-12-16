package be.elevenways.hohenheim.test.docker;

import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.ExecFollowSupport;
import be.elevenways.hohenheim.server.runtime.ExecSupport;
import be.elevenways.hohenheim.server.runtime.FramedExec;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.LiveRemoteHost;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Cleanups;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Docker app's runtime on the live remote host's real daemon (Daystrom): a long command found again by its id
 * after its follower let go of it, as a restart of Hohenheim leaves it, with its own exit code and output's end even
 * once Docker lost its stream, and a stop ending it with every program it started, signalled inside the app; and the
 * app's shared memory, set as its setting says, which PostgreSQL's parallel queries need beyond Docker's 64 MB.
 *
 * AIDEV-NOTE: every Daystrom name this class makes starts with {@code mb2-}, its server row included; the host is
 * shared, its own Hohenheim is never touched.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs the enrolled remote host; runs via `zenit-dev test --all`
class DockerAppRuntimeLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** The server row the runtime reads its daemon's host through. */
    private static final String SERVER = "mb2-daystrom";

    private static final String POSTGRES = "postgres:18-alpine";

    /**
     * A parallel hash join of 800000 rows with 256 MB of work memory: measured on daystrom 2026-12-16, its shared
     * hash table does not fit Docker's 64 MB /dev/shm ("could not resize shared memory segment") and fits 256 MB.
     */
    private static final String PARALLEL_JOIN = "CREATE TABLE t AS SELECT g AS k, md5(g::text) AS v"
        + " FROM generate_series(1, 800000) g; SET work_mem = '256MB'; SET max_parallel_workers_per_gather = 2;"
        + " SET parallel_setup_cost = 0; SET parallel_tuple_cost = 0; SET enable_mergejoin = off;"
        + " SET enable_nestloop = off; SELECT count(*) FROM t a JOIN t b ON a.v = b.v;";

    @Test
    void aLongCommandIsFoundAgainAfterItsFollowerLetGoAndAStopEndsItWithWhatItStarted() {
        LiveRemoteHost remote = LiveRemoteHost.requireAvailable();
        RemoteDocker.live(APP, remote, SERVER, () -> {
            DockerClient docker = remote.docker();
            DockerInstanceRuntime runtime = RemoteDocker.runtime(docker, SERVER);
            Runnable images = RemoteDocker.imagesPulledBy(docker, TestImages.ALPINE);
            InstanceSpec spec = InstanceSpec.builder("mb2-follow-999401", TestImages.ALPINE, ResourceLimits.none(),
                DockerContainerKind.HARDENING, OwnerLabels.of(InstanceModel.MODEL_ID, 999_401))
                .command(List.of("sleep", "600")).build();
            try {
                runtime.start(runtime.create(spec));

                // 1. A command its follower lets go of as it starts (a restart of Hohenheim) runs on, and its id
                //    finds it again: running, then ended with the exit code the daemon established.
                String exited = followAndLetGo(runtime, spec, "sleep 4; exit 7");
                assertThat(runtime.readExec(spec, exited)).as("step 1: found again, still running")
                    .isEqualTo(new ExecFollowSupport.ExecReading(true, true, null, ""));
                assertThat(Poll.value("step 1: it ends", Duration.ofSeconds(20), Duration.ofMillis(250), () -> {
                    ExecFollowSupport.ExecReading reading = read(runtime, spec, exited);
                    return reading.running() ? null : reading;
                })).as("step 1: THE ASSERTION, its own exit code after its follower was gone")
                    .isEqualTo(new ExecFollowSupport.ExecReading(true, false, 7, ""));

                // 2. A stop ends a command and the program its shell started, signalled inside the app by their
                //    numbers there: established gone, and nothing of it runs in the app any more.
                String waiting = followAndLetGo(runtime, spec, "echo waiting; sleep 300");
                Poll.until("step 2: its sleep runs", Duration.ofSeconds(10), Duration.ofMillis(100),
                    () -> "1".equals(processes(docker, spec)));
                assertThat(runtime.endExec(spec, waiting, Duration.ofSeconds(10)))
                    .as("step 2: THE ASSERTION, established gone").isTrue();
                assertThat(List.of(runtime.readExec(spec, waiting).running(), processes(docker, spec)))
                    .as("step 2: the daemon and the app agree").isEqualTo(List.of(false, "0"));

                // 3. An id the daemon does not know reads as unknown, never as ended.
                assertThat(runtime.readExec(spec, "mb2-no-such-exec")).as("step 3: unknown")
                    .isEqualTo(ExecFollowSupport.ExecReading.UNKNOWN);

                // 4. (LE4) A command that prints after its follower is gone, as one followed across a restart of
                //    Hohenheim does, runs on to its own end; its record in the app says that end: its exit code 5 and
                //    the end of its output, whatever Docker made of the stream it lost.
                String printing = followAndLetGo(runtime, spec, "echo before; sleep 2; echo after >&2; echo done;"
                    + " exit 5");
                assertThat(Poll.value("step 4: it ends", Duration.ofSeconds(20), Duration.ofMillis(250), () -> {
                    ExecFollowSupport.ExecReading reading = read(runtime, spec, printing);
                    return reading.running() ? null : reading;
                })).as("step 4: THE ASSERTION, the command's own end and output")
                    .isEqualTo(new ExecFollowSupport.ExecReading(true, false, 5, "before\nafter\ndone\n"));

                // 5. A command run bare (as in an app without a shell) that prints on both streams after its follower
                //    is gone: where Docker lost its stream it reads it ended with 126, its own word, while it runs on,
                //    and the reading says no exit code at all; where Docker kept the stream, its own exit code.
                //    AIDEV-NOTE: the 126 was measured on starfleet.life's Docker 20.10 (2026-12-16 17:0xZ, the run
                //    the enrolment file sent there, not Daystrom); Daystrom's Docker keeps the stream and says 5.
                AtomicReference<String> bare = new AtomicReference<>();
                docker.execFramed(spec.handle(), List.of("sh", "-c",
                        "sleep 1; echo out; echo err >&2; sleep 1; exit 5"),
                    List.of(), null, null, 15_000, (stderr, data) -> { }, (exec, letGo) -> {
                        bare.set(exec);
                        letGo.run();
                    });
                ExecFollowSupport.ExecReading ended = Poll.value("step 5: Docker reads it ended", Duration.ofSeconds(
                    20), Duration.ofMillis(250), () -> {
                        ExecFollowSupport.ExecReading reading = read(runtime, spec, bare.get());
                        return reading.running() ? null : reading;
                    });
                int dockerSaid = Objects.requireNonNull(docker.execState(bare.get())).exitCode();
                assertThat(ended).as("step 5: THE ASSERTION, Docker's %s read as %s", dockerSaid,
                    dockerSaid == 126 ? "no exit code" : "the command's own").isEqualTo(new ExecFollowSupport
                    .ExecReading(true, false, dockerSaid == 126 ? null : 5, ""));
            } finally {
                Cleanups.of(List.of(images, () -> RemoteDocker.removeApps(runtime, spec))).runReversed();
            }
        });
    }

    @Test
    void anAppsSharedMemoryIsItsSettingAndAParallelQueryNeedsIt() {
        LiveRemoteHost remote = LiveRemoteHost.requireAvailable();
        RemoteDocker.live(APP, remote, SERVER, () -> {
            DockerClient docker = remote.docker();
            DockerInstanceRuntime runtime = RemoteDocker.runtime(docker, SERVER);
            // What this run pulls goes with it: an image that was there before it stays.
            Runnable images = RemoteDocker.imagesPulledBy(docker, POSTGRES);
            // PostgreSQL's image declares a VOLUME, which an app keeps by its handle over every remake: a handle of
            // this run's own, its kept volumes removed after it, so no earlier run's database is found again.
            String run = Long.toString(Now.instant().toEpochMilli(), 36);
            InstanceSpec sized = postgres("mb2-shm-" + run, 999_402, ResourceLimits.fromSettings(Map.of(
                InstanceKindFields.MEMORY_LIMIT_MB, 1024, InstanceKindFields.SHM_SIZE_MB, 256)));
            InstanceSpec plain = postgres("mb2-noshm-" + run, 999_403, ResourceLimits.fromSettings(Map.of(
                InstanceKindFields.MEMORY_LIMIT_MB, 1024)));
            try {
                // 1. The setting reaches the app: its /dev/shm is the size set, the other keeps Docker's 64 MB.
                runtime.start(runtime.create(sized));
                runtime.start(runtime.create(plain));
                assertThat(List.of(shmKilobytes(docker, sized), shmKilobytes(docker, plain)))
                    .as("step 1: THE ASSERTION, df /dev/shm inside each app").isEqualTo(List.of("262144", "65536"));

                // 2. PostgreSQL 18's parallel hash join fails on Docker's 64 MB and runs at the size set.
                assertThat(psql(docker, plain)).as("step 2: at 64 MB")
                    .contains("could not resize shared memory segment");
                assertThat(psql(docker, sized)).as("step 2: THE ASSERTION, at 256 MB").contains("(1 row)")
                    .doesNotContain("ERROR");
            } finally {
                Cleanups.of(List.of(images, () -> RemoteDocker.removeApps(runtime, sized, plain))).runReversed();
            }
        });
    }

    /** @return the id of {@code script} run by {@code sh -c} in the app, its follower letting go as it starts */
    private static String followAndLetGo(DockerInstanceRuntime runtime, InstanceSpec spec, String script)
            throws IOException {
        List<String> started = new ArrayList<>();
        FramedExec framed = runtime.followExec(spec, List.of("sh", "-c", script), ExecSupport.ExecOptions.inHome(null),
            15_000, (stderr, data) -> { }, (exec, letGo) -> {
                started.add(exec);
                letGo.run();
            });
        assertThat(framed.timedOut()).as("let go of while it runs").isTrue();
        return started.getFirst();
    }

    private static ExecFollowSupport.ExecReading read(DockerInstanceRuntime runtime, InstanceSpec spec, String exec) {
        try {
            return runtime.readExec(spec, exec);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @return how many of the step's sleeps run in the app, as its own ps counts them */
    private static String processes(DockerClient docker, InstanceSpec spec) {
        try {
            return docker.exec(spec.handle(), List.of("sh", "-c",
                "ps -o args | grep -c -e '^sleep 300$' || true")).stdout().strip();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @return a PostgreSQL app's spec with the limits and /dev/shm its settings say, as ContainerSettings reads it */
    private static InstanceSpec postgres(String handle, int instanceId, ResourceLimits limits) {
        return InstanceSpec.builder(handle, POSTGRES, limits, DockerContainerKind.HARDENING,
            OwnerLabels.of(InstanceModel.MODEL_ID, instanceId)).env(Map.of("POSTGRES_PASSWORD", "mb2"))
            .tmpfs(limits.sharedMemory()).build();
    }

    /** @return the size of the app's /dev/shm in kilobytes, as df inside it says */
    private static String shmKilobytes(DockerClient docker, InstanceSpec spec) throws IOException {
        return docker.exec(spec.handle(), List.of("sh", "-c", "df -k /dev/shm | awk 'NR == 2 { print $2 }'"))
            .stdout().strip();
    }

    /** @return what psql printed for {@link #PARALLEL_JOIN}, once the server listens on TCP (its init is over) */
    private static String psql(DockerClient docker, InstanceSpec spec) {
        Poll.until("the server of " + spec.handle() + " is up", Duration.ofSeconds(60), Duration.ofMillis(500),
            () -> exitOf(docker, spec, List.of("pg_isready", "-h", "127.0.0.1", "-U", "postgres")) == 0);
        try {
            DockerClient.ExecResult result = docker.exec(spec.handle(), List.of("psql", "-h", "127.0.0.1", "-U",
                "postgres", "-c", PARALLEL_JOIN), List.of("PGPASSWORD=mb2"));
            return result.stdout() + result.stderr();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static int exitOf(DockerClient docker, InstanceSpec spec, List<String> command) {
        try {
            return docker.exec(spec.handle(), command).exitCode();
        } catch (IOException e) {
            return -1;
        }
    }
}
