package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.InstanceExec;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceShell;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.ExecSupport;
import be.elevenways.hohenheim.server.runtime.GuestUnreachable;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.io.FileOwner;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A terminal and the files of an Incus guest against the REAL daemon: a system container deployed through the product
 * is shelled into, browsed and changed through the same services the panel, the MCP tools and SFTP use, running and
 * stopped, and a virtual machine whose agent does not answer is refused in the one wording every lane shares.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs the real Incus test host
class IncusGuestAccessLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    // AIDEV-NOTE: unique per live class BY REQUIREMENT (the authorized_keys sweep is keyed on hohenheim-<name>).
    private static final String HOST = "live-incus-guest-access";

    private static final String IMAGE = "alpine/3.22";

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final Duration INTERVAL = Duration.ofMillis(100);

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static String enrolledFingerprint;

    @BeforeAll
    static void setUp() {
        remote = LiveIncusHost.requirePrimary();
        datasource = APP.database();
        Db.run(datasource, () -> enrolledFingerprint = remote.enrollThroughProduct(HOST, "hohenheim-live-guest"));
    }

    @AfterAll
    static void tearDown() {
        if (remote != null) {
            System.out.println("=== cleanup: shared objects -> " + remote.releaseControllerSharedObjects());
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        }
        if (remote != null && enrolledFingerprint != null) {
            try {
                remote.removeTrustEntry(enrolledFingerprint);
            } catch (IOException ignored) {
                // nothing enrolled, nothing to remove
            }
        }
    }

    @Test
    void aSystemContainersShellAndFilesWorkRunningAndStopped() {
        Db.run(datasource, () -> {
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("image", IMAGE);
            settings.put("memory_limit_mb", 128);
            int id = instanceRecord("guest-access", settings);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            InstanceService service = new InstanceService();
            InstanceFiles files = new InstanceFiles();
            FileRoot root = FileRoot.app(id);
            try {
                service.deploy(id);

                // 1. A shell through the product funnel, as root: the operator holds exec, so the uid gate passes.
                StringBuilder output = new StringBuilder();
                AtomicBoolean ended = new AtomicBoolean();
                InstanceShell.Session shell = new InstanceShell().open(id, TenantConduits.operatorPrincipal(),
                    80, 24, text -> append(output, text), () -> ended.set(true));
                assertThat(shell.runsAsRoot()).as("step 1: an Incus guest's shell runs as its root").isTrue();
                shell.write("echo hh-$((6*7))\n");
                awaitOutput(output, "hh-42", "step 1: a typed command runs and answers");

                // 2. The terminal follows a resize.
                shell.resize(120, 40);
                shell.write("stty size\n");
                awaitOutput(output, "40 120", "step 2: stty size reads the new geometry");

                // 3. Ctrl-C interrupts a running sleep: the next command answers at once, not after 300 s.
                shell.write("sleep 300\n");
                Poll.until("step 3: the sleep runs", WAIT, INTERVAL, () -> processes(handle).contains("sleep 300"));
                shell.write("\u0003");
                shell.write("echo after-$((1+1))\n");
                awaitOutput(output, "after-2", "step 3: Ctrl-C ended the sleep");
                assertThat(processes(handle)).as("step 3: no sleep is left").doesNotContain("sleep 300");

                // 4. exit ends the session cleanly: the socket's end cue runs and the session reads closed.
                shell.write("exit\n");
                Poll.until("step 4: exit ends the session", WAIT, INTERVAL, () -> ended.get() && !shell.isOpen());

                // 5. A closed tab leaves no process behind: the foreground program dies with its shell.
                StringBuilder second = new StringBuilder();
                InstanceShell.Session tab = new InstanceShell().open(id, TenantConduits.operatorPrincipal(),
                    80, 24, text -> append(second, text), () -> { });
                tab.write("sleep 777\n");
                Poll.until("step 5: the tab's sleep runs", WAIT, INTERVAL,
                    () -> processes(handle).contains("sleep 777"));
                tab.close(InstanceShell.EndReason.CLIENT);
                Poll.until("step 5: closing the tab ends its sleep", WAIT, INTERVAL,
                    () -> !processes(handle).contains("sleep 777"));

                // 6. app_exec's service runs in the guest, as its root.
                InstanceExec.Run run = new InstanceExec().run(id, "id -u");
                assertThat(List.of(run.exitCode(), run.output().strip())).as("step 6: exec runs as root")
                    .containsExactly(0, "0");

                // 7. The Files tree is the guest's own root.
                assertThat(files.volumeRoots(root)).as("step 7: one root, the guest's /").containsExactly("/");
                assertThat(files.list(root, "/").entries()).as("step 7: / lists the guest's system")
                    .extracting(InstanceFiles.Entry::name).contains("etc", "srv");

                // 8. Write, read, mkdir, rename and delete keep owner and mode: what lands in a folder owned by 1000
                //    is owned by 1000, a replaced file keeps its 0600, a new folder is 0755.
                guest(handle, "mkdir /srv/own && chown 1000:1000 /srv/own && chmod 0750 /srv/own"
                    + " && printf old > /srv/own/keep.txt && chown 1000:1000 /srv/own/keep.txt"
                    + " && chmod 0600 /srv/own/keep.txt");
                files.write(root, "/srv/own/a.txt", "hello".getBytes(StandardCharsets.UTF_8));
                files.write(root, "/srv/own/keep.txt", "new".getBytes(StandardCharsets.UTF_8));
                files.makeDirectory(root, "/srv/own/sub");
                files.write(root, "/srv/own/sub/x.txt", "x".getBytes(StandardCharsets.UTF_8));
                assertThat(guest(handle, "stat -c '%n %a %u:%g' /srv/own/a.txt /srv/own/keep.txt /srv/own/sub"
                        + " /srv/own/sub/x.txt"))
                    .as("step 8: owner and mode as the guest itself reads them")
                    .isEqualTo("/srv/own/a.txt 644 1000:1000\n/srv/own/keep.txt 600 1000:1000\n"
                        + "/srv/own/sub 755 1000:1000\n/srv/own/sub/x.txt 644 1000:1000");
                assertThat(files.stat(root, "/srv/own/keep.txt"))
                    .as("step 8: the service reads the same owner and mode")
                    .extracting(InstanceFiles.Entry::mode, InstanceFiles.Entry::owner)
                    .containsExactly("0600", new FileOwner(1000, 1000));
                assertThat(files.readText(root, "/srv/own/keep.txt")).as("step 8: its new content reads back")
                    .isEqualTo("new");
                files.rename(root, "/srv/own/a.txt", "/srv/own/b.txt");
                assertThat(keyOf(catchThrowable(() -> files.rename(root, "/srv/own/b.txt", "/srv/own/keep.txt"))))
                    .as("step 8: a rename onto an existing file is refused").isEqualTo("files_exists");
                files.delete(root, "/srv/own/sub");
                assertThat(files.list(root, "/srv/own").entries()).as("step 8: renamed, and the folder deleted whole")
                    .extracting(InstanceFiles.Entry::name).containsExactlyInAnyOrder("b.txt", "keep.txt");

                // 9. Stopped, the same tree is read and written (the daemon reaches a stopped container's files);
                //    a command is refused in the guest-unreachable words.
                service.stop(id);
                files.write(root, "/srv/own/stopped.txt", "while stopped".getBytes(StandardCharsets.UTF_8));
                assertThat(files.readText(root, "/srv/own/stopped.txt")).as("step 9: a stopped guest's file reads")
                    .isEqualTo("while stopped");
                assertThat(files.list(root, "/srv/own").entries()).as("step 9: and lists")
                    .extracting(InstanceFiles.Entry::name).contains("stopped.txt", "b.txt");
                assertThat(keyOf(catchThrowable(() -> new InstanceExec().run(id, "id -u"))))
                    .as("step 9: exec in a stopped guest is refused in the shared words")
                    .isEqualTo("guest_not_running");
            } finally {
                remote.forceDelete(handle);
            }
        });
    }

    /**
     * A virtual machine whose agent does not answer (an empty one: no system, no agent): its files and its commands
     * are refused in the same words, stopped and running.
     */
    @Test
    void aVirtualMachineWithoutAnAnsweringAgentIsRefusedInOneWording() {
        Db.run(datasource, () -> {
            IncusClient incus = new HostService().incusClientFor(HOST);
            IncusInstanceRuntime runtime = new IncusInstanceRuntime(incus, Egress.OPEN,
                IncusWorkloadType.VIRTUAL_MACHINE);
            String handle = "pxb-agentless-" + UUID.randomUUID().toString().substring(0, 8);
            InstanceSpec spec = InstanceSpec.builder(handle, "none", ResourceLimits.none(),
                new ContainerHardening.Profile("live", List.of()), OwnerLabels.of(InstanceModel.MODEL_ID, 1)).build();
            try {
                incus.createInstance(Map.of("name", handle, "type", "virtual-machine", "source", Map.of("type", "none"),
                    "config", Map.of("limits.memory", "256MiB", "security.secureboot", "false")));

                // 1. Stopped: the files lane and exec both say it is not running.
                assertThat(reasonOf(catchThrowable(() -> runtime.listDirectory(handle, "/", 10))))
                    .as("step 1: a stopped VM's files").isEqualTo(GuestUnreachable.Reason.NOT_RUNNING);
                assertThat(reasonOf(catchThrowable(() -> runtime.runExec(spec, List.of("true"),
                        ExecSupport.ExecOptions.inHome(null), 10_000))))
                    .as("step 1: a stopped VM's exec").isEqualTo(GuestUnreachable.Reason.NOT_RUNNING);

                // 2. Running with no agent: both say the agent does not answer.
                incus.changeState(handle, "start", -1, false);
                assertThat(reasonOf(catchThrowable(() -> runtime.listDirectory(handle, "/", 10))))
                    .as("step 2: a silent agent's files").isEqualTo(GuestUnreachable.Reason.AGENT_SILENT);
                assertThat(reasonOf(catchThrowable(() -> runtime.runExec(spec, List.of("true"),
                        ExecSupport.ExecOptions.inHome(null), 10_000))))
                    .as("step 2: a silent agent's exec").isEqualTo(GuestUnreachable.Reason.AGENT_SILENT);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } finally {
                remote.forceDelete(handle);
            }
        });
    }

    // -- plumbing -------------------------------------------------------------

    private static int instanceRecord(String name, Map<String, Object> settings) {
        Row host = Models.get(HostModel.class).findByName(HOST);
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:system_container");
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, host.get(HostModel.ID));
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** The guest's process list over the host's own CLI. */
    private static String processes(String handle) {
        return guest(handle, "ps -o args");
    }

    /** One shell command inside the guest, over the host's own CLI. */
    private static String guest(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void append(StringBuilder output, String text) {
        synchronized (output) {
            output.append(text);
        }
    }

    private static void awaitOutput(StringBuilder output, String expected, String failure) {
        try {
            Poll.until(failure, WAIT, INTERVAL, () -> {
                synchronized (output) {
                    return output.toString().contains(expected);
                }
            });
        } catch (AssertionError timedOut) {
            synchronized (output) {
                throw new AssertionError(failure + " (looking for '" + expected + "'; the terminal produced: "
                    + output + ")", timedOut);
            }
        }
    }

    private static GuestUnreachable.Reason reasonOf(Throwable thrown) {
        return thrown instanceof GuestUnreachable unreachable ? unreachable.reason() : null;
    }

    private static String keyOf(Throwable thrown) {
        if (!(thrown instanceof Violations violations)) {
            return thrown == null ? "" : thrown.getClass().getSimpleName() + ": " + thrown.getMessage();
        }
        List<Violation> all = violations.all();
        return all.isEmpty() ? "" : all.get(0).message().key();
    }
}
