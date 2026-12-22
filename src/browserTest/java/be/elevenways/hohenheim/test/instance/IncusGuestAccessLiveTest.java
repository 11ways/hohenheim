package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.InstanceExec;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceShell;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.WorkspaceKind;
import be.elevenways.hohenheim.server.instance.WorkspaceUids;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.runtime.CommandOutput;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.ExecFrames;
import be.elevenways.hohenheim.server.runtime.ExecSupport;
import be.elevenways.hohenheim.server.runtime.FramedExec;
import be.elevenways.hohenheim.server.runtime.GuestCannotHold;
import be.elevenways.hohenheim.server.runtime.GuestCommandSupport;
import be.elevenways.hohenheim.server.runtime.GuestUnreachable;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.sandbox.SandboxStreamBound;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveBtrfsRoot;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A terminal and the files of an Incus guest against the REAL daemon: a system container deployed through the product
 * is shelled into, browsed and changed through the same services the panel, the MCP tools and SFTP use, running and
 * stopped, a workspace's secret delivered as a file is its own user's, and a virtual machine whose agent does not
 * answer is refused in the one wording every lane shares.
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

    /** The Incus image every Hohenheim server converts its debian-13 runtime image into. */
    private static final String HOST_WORKSPACE_IMAGE = "hohenheim/debian-13";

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

                // 9. An upload streams whole (InstanceFiles.writeStreamed, the file_write upload's path): megabytes of
                //    binary land byte-identical, owned and moded as the text write beside them (step 8's a.txt); a
                //    second upload REPLACES it by one rename over it (Incus 7.3's sftp serves
                //    posix-rename@openssh.com), a 0600 file keeps its 0600, and no part file is left.
                byte[] uploaded = noise(1, 3 * 1024 * 1024 + 17);
                byte[] replacing = noise(2, 2 * 1024 * 1024 + 5);
                guest(handle, "printf old > /srv/own/secret.bin && chown 1000:1000 /srv/own/secret.bin"
                    + " && chmod 0600 /srv/own/secret.bin");
                files.writeStreamed(root, "/srv/own/big.bin", new ByteArrayInputStream(uploaded), uploaded.length,
                    null);
                assertThat(guest(handle, "sha256sum /srv/own/big.bin; stat -c '%n %a %u:%g' /srv/own/big.bin"))
                    .as("step 9: the new upload is byte-identical, 644 and its folder's owner's like step 8's a.txt")
                    .isEqualTo(sha256(uploaded) + "  /srv/own/big.bin\n/srv/own/big.bin 644 1000:1000");
                files.writeStreamed(root, "/srv/own/big.bin", new ByteArrayInputStream(replacing), replacing.length,
                    null);
                files.writeStreamed(root, "/srv/own/secret.bin", new ByteArrayInputStream(replacing),
                    replacing.length, null);
                assertThat(guest(handle, "sha256sum /srv/own/big.bin /srv/own/secret.bin;"
                        + " stat -c '%n %a %u:%g' /srv/own/big.bin /srv/own/secret.bin"))
                    .as("step 9: both replaced whole; owner and mode kept as a text write keeps keep.txt's")
                    .isEqualTo(sha256(replacing) + "  /srv/own/big.bin\n" + sha256(replacing)
                        + "  /srv/own/secret.bin\n"
                        + "/srv/own/big.bin 644 1000:1000\n/srv/own/secret.bin 600 1000:1000");
                assertThat(guest(handle, "ls -A /srv/own")).as("step 9: no part file is left")
                    .doesNotContain(".part");

                // 10. An upload that fails leaves the old file whole and no part: a stream that dies midway, and one
                //     that ends early (fewer bytes than announced).
                byte[] failing = noise(3, 2 * 1024 * 1024);
                assertThat(keyOf(catchThrowable(() -> files.writeStreamed(root, "/srv/own/big.bin",
                        dyingAfter(failing, 1024 * 1024), failing.length, null))))
                    .as("step 10: a stream dying midway is refused").isEqualTo("files_failed");
                assertThat(keyOf(catchThrowable(() -> files.writeStreamed(root, "/srv/own/big.bin",
                        new ByteArrayInputStream(failing, 0, failing.length / 2), failing.length, null))))
                    .as("step 10: a stream ending early is refused as cut short").isEqualTo("files_write_cut_short");
                assertThat(guest(handle, "sha256sum /srv/own/big.bin; LC_ALL=C ls -A /srv/own"))
                    .as("step 10: the old file is byte-identical and no part file is left")
                    .isEqualTo(sha256(replacing) + "  /srv/own/big.bin\nb.txt\nbig.bin\nkeep.txt\nsecret.bin");

                // 11. An upload announced larger than the guest's free room (statvfs@openssh.com through the daemon's
                //     sftp) is refused before its first byte in the Docker lane's words: no part is made, the old file
                //     byte-identical. The stream need not carry the announced length: it is never read.
                long free = Long.parseLong(guest(handle, "df -P -k /srv/own | awk 'NR==2 {print $4}'").strip())
                    * 1024L;
                assertThat(keyOf(catchThrowable(() -> files.writeStreamed(root, "/srv/own/big.bin",
                        new ByteArrayInputStream(failing), free + 1024L * 1024 * 1024, null))))
                    .as("step 11: an upload past the guest's free room is refused up front")
                    .isEqualTo("files_write_no_room");
                assertThat(guest(handle, "sha256sum /srv/own/big.bin; LC_ALL=C ls -A /srv/own"))
                    .as("step 11: the old file is byte-identical and no part file was made")
                    .isEqualTo(sha256(replacing) + "  /srv/own/big.bin\nb.txt\nbig.bin\nkeep.txt\nsecret.bin");

                // 12. Stopped, the same tree is read and written (the daemon reaches a stopped container's files);
                //     a command is refused in the guest-unreachable words.
                service.stop(id);
                files.write(root, "/srv/own/stopped.txt", "while stopped".getBytes(StandardCharsets.UTF_8));
                assertThat(files.readText(root, "/srv/own/stopped.txt")).as("step 12: a stopped guest's file reads")
                    .isEqualTo("while stopped");
                assertThat(files.list(root, "/srv/own").entries()).as("step 12: and lists")
                    .extracting(InstanceFiles.Entry::name).contains("stopped.txt", "b.txt");
                assertThat(keyOf(catchThrowable(() -> new InstanceExec().run(id, "id -u"))))
                    .as("step 12: exec in a stopped guest is refused in the shared words")
                    .isEqualTo("guest_not_running");

                // 13. Stopped, an upload still lands whole over the old file (the daemon's sftp reaches a stopped
                //     container's files, as step 12's text write does), and no part is left.
                files.writeStreamed(root, "/srv/own/big.bin", new ByteArrayInputStream(uploaded), uploaded.length,
                    null);
                assertThat(hostSha256(handle, "/srv/own/big.bin")).as("step 13: a stopped guest's upload landed whole")
                    .isEqualTo(sha256(uploaded));
                assertThat(files.list(root, "/srv/own").entries()).as("step 13: no part file is left")
                    .extracting(InstanceFiles.Entry::name).noneMatch(name -> name.endsWith(".part"));
            } finally {
                remote.forceDelete(handle);
            }
        });
    }

    /**
     * A command run in the background of a system container: its lines arrive while it runs and its own exit code ends
     * it; one whose follower let go runs on and is found again with its end; a stop ends it with a child that ignores
     * the TERM and one that left its session.
     */
    @Test
    void aCommandRunsInTheBackgroundOfASystemContainer() {
        Db.run(datasource, () -> {
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("image", IMAGE);
            settings.put("memory_limit_mb", 128);
            int id = instanceRecord("sm3-background", settings);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            InstanceExec exec = new InstanceExec();
            try {
                new InstanceService().deploy(id);

                // 1. Followed to its end: both streams' lines in order, its own exit code.
                List<String> lines = new CopyOnWriteArrayList<>();
                InstanceExec.Followed ended = exec.follow(id, "sh -c 'echo one; sleep 1; echo two >&2; exit 7'",
                    InstanceExec.FOLLOW_LIMIT, lines::add, stop -> { }, null);
                assertThat(ended.ending()).as("step 1: it failed").isEqualTo(InstanceExec.Ending.FAILED);
                assertThat(ended.exitCode()).as("step 1: its own exit code").isEqualTo(7);
                assertThat(lines).as("step 1: its lines").containsExactly("one", "two");

                // 2. Its limit lets go of it after 2 seconds: it runs on, and is followed again from what a run keeps.
                AtomicReference<InstanceExec.FollowedCommand> kept = new AtomicReference<>();
                InstanceExec.Followed left = exec.follow(id, "sh -c 'echo before; sleep 5; echo after; exit 3'",
                    Duration.ofSeconds(2), null, stop -> { }, kept::set);
                assertThat(left.ending()).as("step 2: let go of").isEqualTo(InstanceExec.Ending.TIMED_OUT);
                assertThat(processes(handle)).as("step 2: it runs on").contains("sleep 5");
                InstanceExec.Followed again = exec.followAgain(InstanceExec.FollowedCommand.of(kept.get().state()),
                    InstanceExec.FOLLOW_LIMIT, stop -> { });
                assertThat(again.exitCode()).as("step 2: its own exit code, found again").isEqualTo(3);
                assertThat(again.outputTail()).as("step 2: with the end of its output").isEqualTo("before\nafter\n");

                // 3. A stop ends the command and all it started.
                AtomicReference<Runnable> stop = new AtomicReference<>();
                AtomicReference<InstanceExec.Followed> stopped = new AtomicReference<>();
                CompletableFuture<Void> followed = CompletableFuture.runAsync(ExecutionContext.wrap(
                    () -> Db.run(datasource, () -> stopped.set(exec.follow(id, "sh -c 'trap \"\" TERM;"
                        + " setsid sleep 501 & sleep 502 & while :; do sleep 1; done'", InstanceExec.FOLLOW_LIMIT, null,
                        stop::set, null)))));
                Poll.until("step 3: its children run", WAIT, INTERVAL, () -> stop.get() != null
                    && processes(handle).contains("sleep 501") && processes(handle).contains("sleep 502"));
                stop.get().run();
                followed.join();
                assertThat(stopped.get().ending()).as("step 3: established stopped")
                    .isEqualTo(InstanceExec.Ending.STOPPED);
                assertThat(processes(handle)).as("step 3: nothing of it is left").doesNotContain("sleep 50");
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

    /**
     * A workspace given a secret delivered as a file: staged before its first start, the file is the user its init
     * drops to, 0400, and that user reads it through the product's exec lane.
     *
     * AIDEV-NOTE: the workspace runs from the host's own hohenheim/debian-13 Incus image (the deployed Hohenheim's), so
     * nothing is built; the journey refuses as a need when the host holds none, and never deletes that image.
     */
    @Test
    void aWorkspacesFileSecretIsItsOwnUsersToRead() {
        LiveBtrfsRoot volumes = LiveBtrfsRoot.carve(remote.shell(), remote.trustTarget());
        String savedRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, volumes.root());
        Integer[] made = {null};
        try {
            Db.run(datasource, () -> {
                VolumeBackends.Detection detection = VolumeBackends.runAndStore(HOST);
                LiveLane.require(LiveLane.Need.INCUS_HOST, detection.backend() == HostFixtures.btrfs(),
                    "the live volume root on " + HOST + " is not on btrfs: " + detection.detail());
                LiveLane.require(LiveLane.Need.INCUS_HOST, remote.shell().run("incus image info "
                    + HostShell.quote(HOST_WORKSPACE_IMAGE) + " >/dev/null").ok(),
                    "the host holds no " + HOST_WORKSPACE_IMAGE + " Incus image to run a workspace from");
                Map<String, Object> settings = new LinkedHashMap<>();
                settings.put("memory_limit_mb", 256);
                settings.put("home_quota_mb", 64);
                int id = workspaceRecord(settings);
                made[0] = id;
                String secret = "ws-file-secret-" + UUID.randomUUID();
                new InstanceVariables().setSecret(id, "WS_TOKEN", secret, VariableDelivery.FILE);

                // 1. Deployed: the secret staged into the created guest before it started.
                new InstanceService().deploy(id);

                // 2. Inside, through the product's exec lane, which runs as the workspace's own user: that user, the
                //    file its own at 0400, and its content read by it.
                int uid = WorkspaceUids.forInstance(id);
                String file = VariableDelivery.filePath("WS_TOKEN");
                InstanceExec.Run seen = new InstanceExec().run(id,
                    "/bin/sh -c 'id -u; stat -c \"%u %g %a\" " + file + "; cat " + file + "'");
                System.out.println("=== workspace file secret: exit " + seen.exitCode() + ", "
                    + seen.output().strip().split("\n").length + " lines");
                assertThat(List.of(seen.output().strip().split("\n")))
                    .as("step 2: THE ASSERTION, the workspace's user owns its file secret at 0400 and reads it (root's"
                        + " 0400 before 2026-12-07, which that user could not read)")
                    .containsExactly(String.valueOf(uid), uid + " " + uid + " 400", secret);
            });
        } finally {
            Db.run(datasource, () -> {
                if (made[0] != null) {
                    try {
                        new InstanceService().destroyWithData(made[0]);
                    } catch (RuntimeException alreadyGone) {
                        System.out.println("=== cleanup: workspace " + made[0] + " -> " + alreadyGone.getMessage());
                    }
                }
            });
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedRoot);
            volumes.close();
        }
    }

    /**
     * An app's command in a system container through the command lane, against the real daemon, in two guests with
     * user numbers of their own sharing one folder (the first with a process limit, the second without), and one
     * openrc guest that cannot hold a command's limits.
     *
     * AIDEV-NOTE: every object this journey makes on the host carries the prefix cc1- (the shared test server's rule
     * for this lane's objects): the guests, the folder under /var/tmp, and the one /etc/subgid line it adds only when
     * it was absent and removes by its exact text.
     */
    @Test
    void anAppsCommandIsBoundedAndEndsEverythingItStarted() {
        Db.run(datasource, () -> {
            IncusClient incus = new HostService().incusClientFor(HOST);
            IncusInstanceRuntime runtime = new IncusInstanceRuntime(incus, Egress.OPEN, IncusWorkloadType.CONTAINER);
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String one = "cc1-lane-" + suffix;
            String two = "cc1-peer-" + suffix;
            String openrc = "cc1-oprc-" + suffix;
            String folder = "/var/tmp/cc1-shared-" + suffix;
            boolean subgidAdded = false;
            try {
                subgidAdded = remote.shell().run("grep -qx 'root:" + SHARED_GID + ":1' /etc/subgid && echo kept"
                    + " || { usermod --add-subgids " + SHARED_GID + "-" + SHARED_GID + " root && echo added; }")
                    .text().strip().equals("added");
                assertThat(remote.shell().run("mkdir " + folder + " && chgrp " + SHARED_GID + " " + folder
                    + " && chmod 2775 " + folder).ok()).as("the shared folder is made").isTrue();
                for (String handle : List.of(one, two)) {
                    Map<String, Object> config = new LinkedHashMap<>(Map.of("security.idmap.isolated", "true",
                        "raw.idmap", "gid " + SHARED_GID + " " + SHARED_GID, "limits.memory", "256MiB"));
                    if (handle.equals(one)) {
                        config.put("limits.processes", "200");
                    }
                    incus.createInstance(Map.of("name", handle, "type", "container",
                        "source", Map.of("type", "image", "alias", COMMAND_IMAGE, "protocol", "simplestreams",
                            "server", IncusInstanceRuntime.IMAGE_SERVER),
                        "config", config,
                        "devices", Map.of("shared", Map.of("type", "disk", "source", folder, "path", "/shared"))));
                    incus.changeState(handle, "start", -1, false);
                    Poll.until("the guest " + handle + " answers", WAIT, INTERVAL, () -> answers(handle));
                }
                InstanceSpec lane = commandSpec(one);
                InstanceSpec peer = commandSpec(two);

                // 1. Its two outputs come apart, and past the limit the rest is counted and dropped.
                Ran apart = run(runtime, lane, List.of("/bin/sh", "-c", "printf out-one; printf err-two >&2"),
                    null, null, 30_000, 1024);
                assertThat(List.of(apart.exit(), apart.output().stdout(), apart.output().stderr()))
                    .as("step 1: exit 0, standard output and error apart").containsExactly(0, "out-one", "err-two");
                Ran bounded = run(runtime, lane, List.of("/bin/sh", "-c",
                    "head -c 5000 /dev/zero | tr '\\0' a; printf e >&2"), null, null, 30_000, 100);
                assertThat(List.of(bounded.output().stdout().length() + bounded.output().stderr().length(),
                        bounded.output().stdoutBytes(), bounded.output().stderrBytes(), bounded.output().truncated()))
                    .as("step 1: 100 bytes given of both together, every byte counted, the rest dropped")
                    .containsExactly(100, 5000L, 1L, true);

                // 2. What a command leaves behind ends with it: a setsid child holding its output ends when the
                //    command does (not at the deadline), and a deadline ends the command and its setsid child.
                Ran left = run(runtime, lane, List.of("/bin/sh", "-c", "setsid sleep 4711 & echo started"),
                    null, null, 60_000, 1024);
                assertThat(List.of(left.exit(), left.timedOut(), left.output().stdout().strip()))
                    .as("step 2: the command ended on its own").containsExactly(0, false, "started");
                assertThat(left.tookMs()).as("step 2: at its end, not at its deadline").isLessThan(30_000);
                assertThat(everyProcess(one)).as("step 2: its background child is gone")
                    .doesNotContain("sleep 4711");
                Ran late = run(runtime, lane, List.of("/bin/sh", "-c", "setsid sleep 4712 & exec sleep 600"),
                    null, null, 3_000, 1024);
                assertThat(List.of(late.exit(), late.timedOut())).as("step 2: the deadline ended it")
                    .containsExactly(-1, true);
                assertThat(late.tookMs()).as("step 2: at its deadline").isLessThan(30_000);
                assertThat(everyProcess(one)).as("step 2: the deadline ended its setsid child too")
                    .doesNotContain("sleep 4712").doesNotContain("sleep 600");

                // 3. A user of its own, in its own group, in the directory asked; one it cannot enter is exit 126.
                Ran user = run(runtime, lane, List.of("/bin/sh", "-c", "id -u; id -g; pwd"), 1000, "/tmp",
                    30_000, 1024);
                assertThat(user.output().stdout().strip()).as("step 3: uid and gid 1000, in /tmp")
                    .isEqualTo("1000\n1000\n/tmp");
                Ran missing = run(runtime, lane, List.of("pwd"), 1000, "/nope", 30_000, 1024);
                assertThat(missing.exit()).as("step 3: a directory it cannot enter is refused, not /")
                    .isEqualTo(126);

                // 4. A fork bomb is held inside its command's group, below the guest's process limit, and another
                //    command still answers while it runs; its deadline ends every process of it.
                CompletableFuture<Ran> bomb = CompletableFuture.supplyAsync(() -> run(runtime, lane,
                    List.of("/bin/sh", "-c", "f(){ f|f& }; f; exec sleep 600"), null, null, 20_000, 1024));
                Poll.until("step 4: the bomb reaches its group's limit", WAIT, INTERVAL,
                    () -> bombed(one) >= 140);
                Ran alive = run(runtime, lane, List.of("echo", "alive"), null, null, 30_000, 1024);
                assertThat(List.of(alive.exit(), alive.output().stdout().strip()))
                    .as("step 4: another command answers beside the bomb").containsExactly(0, "alive");
                assertThat(guest(one, "cat /sys/fs/cgroup/pids.max")).as("step 4: the guest's process limit")
                    .isEqualTo("200");
                assertThat(bombed(one)).as("step 4: the bomb held at three quarters of it").isLessThanOrEqualTo(150);
                assertThat(bomb.join().timedOut()).as("step 4: the bomb ended at its deadline").isTrue();
                assertThat(guest(one, "find /sys/fs/cgroup/hohenheim.exec -mindepth 1 -type d | wc -l"))
                    .as("step 4: no command's group is left").isEqualTo("0");
                assertThat(Integer.parseInt(guest(one, "cat /sys/fs/cgroup/pids.current")))
                    .as("step 4: the guest is back to its own few processes").isLessThan(40);

                // 4b. The command's group is capped at the caller's cap, lowered to three quarters of the guest's own
                //     limit; a guest without a limit (every guest made before the setting) still caps it.
                List<String> ownCap = List.of("/bin/sh", "-c",
                    "cat /sys/fs/cgroup$(cut -d: -f3 /proc/self/cgroup)/pids.max");
                assertThat(List.of(run(runtime, lane, ownCap, null, null, 30_000, 1024, 1024).output().stdout().strip(),
                        run(runtime, lane, ownCap, null, null, 30_000, 1024, 100).output().stdout().strip(),
                        run(runtime, peer, ownCap, null, null, 30_000, 1024, 64).output().stdout().strip()))
                    .as("step 4b: 150 of the guest's 200, the caller's 100 below that, 64 where the guest has none")
                    .containsExactly("150", "100", "64");

                // 4c. A sink that never returns defeats neither the deadline nor the call: the command's processes
                //     are gone at the deadline while the sink still blocks, and the write bound ends the call.
                CountDownLatch never = new CountDownLatch(1);
                long blockedFrom = Now.millis();
                CompletableFuture<Ran> blocked;
                try (SandboxStreamBound ignored = SandboxStreamBound.lowered(Duration.ofSeconds(8))) {
                    blocked = CompletableFuture.supplyAsync(() -> run(runtime, lane, List.of("/bin/sh", "-c",
                        "echo x; setsid sleep 4714 & exec sleep 600"), null, null, 2_000, 1024, 1024,
                        (stderr, data) -> {
                            try {
                                never.await();
                            } catch (InterruptedException interrupted) {
                                throw new InterruptedIOException("the sink was interrupted");
                            }
                        }));
                    Poll.until("step 4c: the deadline ends the command while its sink blocks", WAIT, INTERVAL,
                        () -> !everyProcess(one).contains("sleep 4714") && !everyProcess(one).contains("sleep 600"));
                    assertThat(blocked.isDone()).as("step 4c: the processes went while the sink still blocked")
                        .isFalse();
                    Throwable cut = catchThrowable(blocked::join);
                    assertThat(String.valueOf(cut)).as("step 4c: the write bound ended the call")
                        .contains("did not read within its write bound");
                }
                assertThat(Now.millis() - blockedFrom).as("step 4c: within the bound, not at the 600 s sleep")
                    .isLessThan(30_000);

                // 4d. A sink that throws unchecked while output flows: the failure reaches the caller as it is, the
                //     command's processes are gone, and no thread of the lane outlives the call.
                int[] pieces = {0};
                Throwable thrown = catchThrowable(() -> run(runtime, lane, List.of("/bin/sh", "-c",
                    "yes hohenheim-flow | head -c 50000000"), null, null, 30_000, 1024, 1024, (stderr, data) -> {
                        if (++pieces[0] == 3) {
                            throw new IllegalStateException("the sink broke");
                        }
                    }));
                assertThat(thrown).as("step 4d: the sink's own failure").isInstanceOf(IllegalStateException.class)
                    .hasMessage("the sink broke");
                assertThat(everyProcess(one)).as("step 4d: the flowing command is gone")
                    .doesNotContain("hohenheim-flow");
                assertThat(Thread.getAllStackTraces().keySet().stream().filter(Thread::isAlive)
                        .map(Thread::getName).filter(name -> name.startsWith("incus-command-output-io-")).toList())
                    .as("step 4d: no reader, exit waiter or kill of the lane is left").isEmpty();

                // 5. Two guests with user numbers of their own: different ranges, each changes the other's files in
                //    the shared folder and reads their owner as nobody, and root of one is nobody in the other.
                assertThat(remote.hostCommand("incus", "config", "get", one, "volatile.idmap.base"))
                    .as("step 5: two ranges of their own")
                    .isNotEqualTo(remote.hostCommand("incus", "config", "get", two, "volatile.idmap.base"));
                run(runtime, lane, List.of("/bin/sh", "-c", "umask 002; echo one > /shared/one.txt"), SHARED_GID,
                    null, 30_000, 1024);
                Ran changed = run(runtime, peer, List.of("/bin/sh", "-c", "umask 002; echo two >> /shared/one.txt"
                    + " && mv /shared/one.txt /shared/moved.txt && stat -c '%u %g' /shared/moved.txt"), SHARED_GID,
                    null, 30_000, 1024);
                assertThat(List.of(changed.exit(), changed.output().stdout().strip()))
                    .as("step 5: the peer changed and renamed the file, its owner nobody to it")
                    .containsExactly(0, "65534 " + SHARED_GID);
                // The lane runs a user in the group of its own number, so the peer's root writes in the folder's
                // group over the host's own CLI (an exec's group, measured: the daemon gives no supplementary groups).
                remote.hostCommand("incus", "exec", "--group", String.valueOf(SHARED_GID), two, "--", "sh", "-c",
                    HostShell.quote("echo root > /shared/root.txt && chmod 644 /shared/root.txt"));
                Ran rootless = run(runtime, lane, List.of("/bin/sh", "-c", "stat -c %u /shared/root.txt;"
                    + " echo more >> /shared/root.txt"), null, null, 30_000, 1024);
                assertThat(List.of(rootless.output().stdout().strip(), rootless.exit() != 0))
                    .as("step 5: the peer's root is nobody here and its file is not this root's to change")
                    .containsExactly("65534", true);
                assertThat(guest(one, "cat /shared/moved.txt")).as("step 5: both wrote the one file")
                    .isEqualTo("one\ntwo");

                // 6. A guest that cannot hold a command's limits (openrc keeps its init in the root of its cgroup tree,
                //    so no controller can be enabled below it) refuses the command in its typed words, and nothing ran.
                incus.createInstance(Map.of("name", openrc, "type", "container",
                    "source", Map.of("type", "image", "alias", IMAGE, "protocol", "simplestreams",
                        "server", IncusInstanceRuntime.IMAGE_SERVER),
                    "config", Map.of("limits.memory", "128MiB")));
                incus.changeState(openrc, "start", -1, false);
                Poll.until("the guest " + openrc + " answers", WAIT, INTERVAL, () -> answers(openrc));
                Throwable refused = catchThrowable(() -> run(runtime, commandSpec(openrc), List.of("touch",
                    "/tmp/cc1-ran"), null, null, 30_000, 1024, 1024));
                assertThat(refused).as("step 6: refused as a guest that cannot hold it").hasCauseInstanceOf(
                    GuestCannotHold.class);
                assertThat(GuestCannotHold.refusalOf(refused).all().get(0).message().key())
                    .as("step 6: in its keyed words").isEqualTo("guest_command_cannot_hold");
                assertThat(guest(openrc, "test -e /tmp/cc1-ran && echo ran || echo not-run"))
                    .as("step 6: nothing ran").isEqualTo("not-run");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } finally {
                remote.forceDelete(one);
                remote.forceDelete(two);
                remote.forceDelete(openrc);
                remote.shell().run("rm -rf " + folder);
                if (subgidAdded) {
                    remote.shell().run("sed -i '/^root:" + SHARED_GID + ":1$/d' /etc/subgid");
                }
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

    /** A workspace record on the host, running from {@link #HOST_WORKSPACE_IMAGE}. */
    private static int workspaceRecord(Map<String, Object> settings) {
        RuntimeImageModel images = Models.get(RuntimeImageModel.class);
        Row image = images.find().where(RuntimeImageModel.NAME.eq("live-host-debian-13")).first();
        if (image == null) {
            image = images.createEmptyRow();
            image.set(RuntimeImageModel.NAME, "live-host-debian-13");
            image.set(RuntimeImageModel.DOCKER_IMAGE, "hohenheim/debian-13:1");
            image.set(RuntimeImageModel.INCUS_IMAGE, HOST_WORKSPACE_IMAGE);
            image.set(RuntimeImageModel.BUILD_CONTEXT, "images/debian-13");
            image.set(RuntimeImageModel.ENABLED, true);
            images.save(image);
        }
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "guest-access-workspace");
        row.set(InstanceModel.KIND, WorkspaceKind.ID.toString());
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, Models.get(HostModel.class).findByName(HOST).get(HostModel.ID));
        row.set(InstanceModel.RUNTIME_IMAGE_ID, image.get(RuntimeImageModel.ID));
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** The group number the command lane journey's guests share a folder by. */
    private static final int SHARED_GID = 4247;

    /**
     * The command lane journey's guest image: a systemd one, whose init leaves the pids controller free below the
     * guest's root for a command's own limit (an openrc guest, alpine, cannot give it; see IncusCommandLane).
     */
    private static final String COMMAND_IMAGE = "debian/13";

    /** One command's ending, its output and how long it took. */
    private record Ran(int exit, boolean timedOut, CommandOutput output, long tookMs) {}

    private static Ran run(IncusInstanceRuntime runtime, InstanceSpec spec, List<String> words, Integer user,
                           String cwd, long deadlineMs, long limit) {
        return run(runtime, spec, words, user, cwd, deadlineMs, limit, 1024);
    }

    private static Ran run(IncusInstanceRuntime runtime, InstanceSpec spec, List<String> words, Integer user,
                           String cwd, long deadlineMs, long limit, int processes) {
        return run(runtime, spec, words, user, cwd, deadlineMs, limit, processes, null);
    }

    /** @param sink where the output goes as well, before it is kept; null keeps it only */
    private static Ran run(IncusInstanceRuntime runtime, InstanceSpec spec, List<String> words, Integer user,
                           String cwd, long deadlineMs, long limit, int processes, ExecFrames sink) {
        CommandOutput output = new CommandOutput(limit, null);
        long started = Now.millis();
        try {
            FramedExec ran = runtime.runCommand(spec, new GuestCommandSupport.GuestCommand(words, user, cwd, Map.of(),
                deadlineMs, processes), (stderr, data) -> {
                    if (sink != null) {
                        sink.accept(stderr, data);
                    }
                    output.accept(stderr, data);
                });
            output.finish();
            return new Ran(ran.exitCode(), ran.timedOut(), output, Now.millis() - started);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static InstanceSpec commandSpec(String handle) {
        return InstanceSpec.builder(handle, COMMAND_IMAGE, ResourceLimits.none(),
            new ContainerHardening.Profile("live", List.of()), OwnerLabels.of(InstanceModel.MODEL_ID, 1)).build();
    }

    private static boolean answers(String handle) {
        try {
            return remote.exec(handle, "echo up").equals("up");
        } catch (IOException notYet) {
            return false;
        }
    }

    /** The processes in every command group of the guest together, 0 when none is there. */
    private static int bombed(String handle) {
        return Integer.parseInt(guest(handle, "cat /sys/fs/cgroup/hohenheim.exec/*/pids.current 2>/dev/null"
            + " | awk '{ s += $1 } END { print s + 0 }'"));
    }

    /** The guest's process list over the host's own CLI. */
    private static String processes(String handle) {
        return guest(handle, "ps -o args");
    }

    /** Every process of a systemd guest, over the host's own CLI (procps lists only the caller's own without -e). */
    private static String everyProcess(String handle) {
        return guest(handle, "ps -eo args");
    }

    /** One shell command inside the guest, over the host's own CLI. */
    private static String guest(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return {@code length} bytes no compressor shrinks, the same for the same seed */
    private static byte[] noise(long seed, int length) {
        byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return a stream serving {@code bytes} up to {@code at}, then failing as a dropped connection does */
    private static InputStream dyingAfter(byte[] bytes, int at) {
        return new InputStream() {
            private int served;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                return this.read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] into, int offset, int length) throws IOException {
                if (length == 0) {
                    return 0;
                }
                if (this.served >= at) {
                    throw new IOException("the upload's connection dropped");
                }
                int count = Math.min(length, at - this.served);
                System.arraycopy(bytes, this.served, into, offset, count);
                this.served += count;
                return count;
            }
        };
    }

    /** @return the sha256 of a guest's file as the host's own CLI pulls it, running or stopped */
    private static String hostSha256(String handle, String path) {
        String copy = "/tmp/hohenheim-live-" + UUID.randomUUID() + ".bin";
        try {
            try {
                remote.hostCommand("incus", "file", "pull", handle + path, copy);
                return remote.hostCommand("sha256sum", copy).split("\\s+")[0];
            } finally {
                remote.hostCommand("rm", "-f", copy);
            }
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
