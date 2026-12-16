package be.elevenways.hohenheim.test.docker;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ProcessDockerTransport;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.LiveTestServer;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A folder bound inside another folder of an app that runs as its own user, on Daystrom's real Docker daemon: its
 * mount point in the outer folder is the app's, so the app writes there, and once that folder is bound no more the
 * mount point an earlier container left root-owned is given to the app, which writes there again.
 *
 * AIDEV-NOTE: Daystrom is reached over plain ssh as root, its daemon through {@code docker system dial-stdio}, as
 * NotKeptFolderLiveTest reaches its filesystems; never through LiveRemoteHost, whose enrolled host is a file of each
 * developer's machine and may be another server altogether (on archdev it was starfleet.life until 2026-12-16 22:35,
 * Daystrom since). The folders are plain
 * directories made as root under a volume root of this class's own ({@code /var/tmp/rl1-...}), given to the app's
 * number as a materialise gives them; what is under test is what Docker makes of a nested bind and what the runtime's
 * create gives before it. Everything this class makes on Daystrom starts with {@code rl1-} or is a container of its
 * instance's handle; it removes them all.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs Daystrom's Docker over ssh; runs via `zenit-dev test --all`
class NestedFolderMountPointLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** The server name the runtime's daemon is read under. */
    private static final String SERVER = "rl1-daystrom";

    /** The instance the containers are attributed to: no row, an id no test world uses. */
    private static final int INSTANCE = 955_431;

    /** The number the app runs as, as WorkspaceUids gives one. */
    private static final int USER = 200_431;

    @Test
    void aNestedFoldersMountPointIsTheAppsAndOneBoundNoMoreLeavesNothingItCannotUse() {
        // The live host, reached over plain ssh as root: -Dhohenheim.live.docker.host=user@host, else the enrolled
        // test server.
        LiveTestServer.Reached live = LiveTestServer.overSsh("hohenheim.live.docker.host");
        HostShell shell = live.shell();
        String host = live.target();
        HostShell.Result reached = shell.run("docker version --format '{{.Server.Version}}'");
        LiveLane.require(LiveLane.Need.REMOTE_HOST, reached.ok(), host + " answers no Docker over ssh: "
            + reached.text());
        String root = "/var/tmp/rl1-" + UUID.randomUUID();
        String data = root + "/" + INSTANCE + "/data";
        String analysis = root + "/" + INSTANCE + "/analysis";
        HostShell.Result made = shell.run("mkdir -p " + HostShell.quote(data) + " " + HostShell.quote(analysis)
            + " && chown " + USER + ":" + USER + " " + HostShell.quote(data) + " " + HostShell.quote(analysis)
            + " && chmod 0700 " + HostShell.quote(data) + " " + HostShell.quote(analysis));
        LiveLane.require(LiveLane.Need.REMOTE_HOST, made.ok(), host + " made no folders as root: " + made.text());
        String saved = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, root);
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, INSTANCE);
        try {
            Db.run(APP.database(), () -> {
                List<String> dial = new ArrayList<>(List.of("ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10",
                    host));
                dial.addAll(ProcessDockerTransport.DIAL_STDIO);
                DockerClient docker = new DockerClient(new ProcessDockerTransport(dial));
                LiveLane.requireImage(docker, TestImages.ALPINE);
                try {
                    journey(RemoteDocker.runtime(docker, SERVER), shell, handle, data, analysis);
                } catch (IOException failed) {
                    throw new UncheckedIOException(failed);
                }
            });
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, saved);
            shell.run("rm -rf " + HostShell.quote(root));
        }
    }

    /** The two steps of the journey on one handle, its container destroyed after them. */
    private static void journey(@NonNull DockerInstanceRuntime runtime, @NonNull HostShell shell,
                                @NonNull String handle, @NonNull String data, @NonNull String analysis)
            throws IOException {
        try {
            // 1. THE ASSERTION (a folder declared inside another, AP26's VO18): its mount point inside data is the
            //    app's, never root's, and the app writes into the nested folder.
            Map<String, String> both = new LinkedHashMap<>();
            both.put(data, "/home/site/data");
            both.put(analysis, "/home/site/data/analysis");
            runtime.create(spec(handle, both, "/home/site/data/analysis/one"));
            runtime.start(handle);
            Poll.until("step 1: the app wrote into the nested folder", Duration.ofSeconds(30),
                Duration.ofMillis(200), () -> owner(shell, analysis + "/one").startsWith(USER + ":"));
            System.out.println("RL1 LIVE step 1: " + shell.run("stat -c '%n %u:%g %a' "
                + HostShell.quote(data + "/analysis") + " " + HostShell.quote(analysis + "/one")).text());
            assertThat(owner(shell, data + "/analysis"))
                .as("step 1: THE ASSERTION, the mount point inside data is the app's")
                .isEqualTo(USER + ":" + USER);

            // 2. The mount point as Docker left it before this repair: root's, 0755 (shown by hand on Daystrom
            //    2026-12-16 with Docker 29.7.1). The folder is then bound no more; the container made in its place
            //    gives it to the app, which writes there inside data, and nothing of root's is left.
            runtime.stop(handle, 5);
            shell.run("chown 0:0 " + HostShell.quote(data + "/analysis") + " && chmod 0755 "
                + HostShell.quote(data + "/analysis"));
            runtime.create(spec(handle, Map.of(data, "/home/site/data"), "/home/site/data/analysis/two"));
            runtime.start(handle);
            Poll.until("step 2: the app wrote where the folder was", Duration.ofSeconds(30),
                Duration.ofMillis(200), () -> owner(shell, data + "/analysis/two").startsWith(USER + ":"));
            HostShell.Result rootOwned = shell.run("find " + HostShell.quote(data) + " "
                + HostShell.quote(analysis) + " -uid 0");
            System.out.println("RL1 LIVE step 2: " + shell.run("stat -c '%n %u:%g %a' "
                + HostShell.quote(data + "/analysis") + " " + HostShell.quote(data + "/analysis/two")).text()
                + " root-owned: [" + rootOwned.text().trim() + "]");
            assertThat(List.of(owner(shell, data + "/analysis"), rootOwned.text().trim()))
                .as("step 2: THE ASSERTION, the former mount point is the app's and nothing is root's")
                .containsExactly(USER + ":" + USER, "");
        } finally {
            runtime.destroy(handle);
        }
    }

    /** @return a spec of the app running as its own user over {@code binds}, writing {@code file} and then idling */
    private static @NonNull InstanceSpec spec(@NonNull String handle, @NonNull Map<String, String> binds,
                                              @NonNull String file) {
        return InstanceSpec.builder(handle, TestImages.ALPINE, ResourceLimits.none(), ContainerHardening.SERVICE,
                OwnerLabels.of(InstanceModel.MODEL_ID, INSTANCE))
            .command(List.of("/bin/sh", "-c", "touch " + file + " && exec sleep 600"))
            .runUser(USER)
            .binds(binds)
            .build();
    }

    /**
     * @return "uid:gid" of a path on the host, or what the host answered when it has none; a file the app writes is
     *         its number's with group 0, as Docker runs a bare numeric User (Daystrom, 2026-12-16)
     */
    private static @NonNull String owner(@NonNull HostShell shell, @NonNull String path) {
        try {
            return shell.run("stat -c '%u:%g' " + HostShell.quote(path)).text().trim();
        } catch (RuntimeException unreadable) {
            return String.valueOf(unreadable.getMessage());
        }
    }
}
