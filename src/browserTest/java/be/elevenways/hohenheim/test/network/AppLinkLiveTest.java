package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.instance.AppLinks;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.runtime.WorkloadNetworks;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * App links against a REAL daemon and REAL packets: an app resolves the app it is linked to by its stable name and
 * reaches its port, a third app neither resolves the name nor reaches the address, the reach survives a redeploy of
 * each side, and removing the link closes it at once with nothing left at the daemon.
 *
 * AIDEV-NOTE: every reachability claim is asserted on the listener's OWN reply ({@code linked-pong}), never on an exit
 * code (busybox nc exits 0 on a connect that never happened), and every negative carries a positive anchor taken with
 * the same probe. The listener is started by exec, because a container command is split on whitespace, never run by a
 * shell, and again after each redeploy of its app, which replaces the container.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class AppLinkLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final Path SOCKET = Path.of(DockerClient.DEFAULT_SOCKET);
    private static final String REPLY = "linked-pong";

    private static SqlDatasource datasource;
    private static PrivateNetns netns;

    /** App link networks the production lanes should have reclaimed and did not. */
    private static final List<String> leftovers = new ArrayList<>();

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        netns = PrivateNetns.installEnforcing();
    }

    @AfterAll
    static void tearDown() {
        PrivateNetns.uninstall(netns);
        netns = null;
        assertThat(leftovers).as("this class left no app link network behind").isEmpty();
    }

    @Test
    void anAppReachesItsLinkedAppByNameAcrossRedeploysAndAThirdAppNever() throws Exception {
        LiveLane.require(LiveLane.Need.DOCKER_SOCKET, Files.exists(SOCKET), "Docker socket not present");
        DockerClient docker = new DockerClient();
        LiveLane.requireImage(docker, TestImages.ALPINE);
        LiveLane.require(LiveLane.Need.NETNS, netns != null,
            "no private netns: the instance tier refuses to deploy unprotected");
        Db.run(datasource, () -> {
            try {
                journey(docker);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static void journey(DockerClient docker) throws IOException {
        HostFixtures.admitLocal();
        AccessContext operator = TenantConduits.operator();
        List<Integer> apps = new ArrayList<>();
        try {
            int mail = workload("applink-mail", apps);
            int resolver = workload("applink-resolver", apps);
            int third = workload("applink-third", apps);
            for (int app : apps) {
                new InstanceService().deploy(app);
            }
            listen(docker, resolver);
            String name = AppLinks.nameOf(resolver);
            String network = WorkloadNetworks.networkName(AppLinks.linkHandle(mail, resolver));

            // 1. Before the link the mail app neither resolves nor reaches the resolver.
            assertThat(asks(docker, mail, name)).as("step 1: no reach before the link").doesNotContain(REPLY);

            // 2. The link takes effect at once on both running apps: the mail app resolves the resolver by its name
            //    and gets the listener's own reply; the third app does not resolve the name, nor reach the
            //    resolver's address on the link.
            AppLinks.link(row(mail), resolver, "8080", operator);
            assertThat(reaches(docker, mail, name, "step 2")).as("step 2 anchor: by name").isTrue();
            assertThat(asks(docker, third, name)).as("step 2: the third app does not resolve the name")
                .doesNotContain(REPLY);
            String linkAddress = addressOn(docker, handle(resolver), network);
            assertThat(reaches(docker, mail, linkAddress, "step 2")).as("step 2 anchor: the address answers the linked"
                + " app").isTrue();
            assertThat(asks(docker, third, linkAddress)).as("step 2: the third app does not reach the address")
                .doesNotContain(REPLY);
            assertThat(docker.inspectNetwork(network).get("Internal")).as("step 2: the link is Docker-internal")
                .isEqualTo(Boolean.TRUE);

            // 3. A redeploy of each side keeps the reach: each new container joins before it starts.
            new InstanceService().deploy(resolver);
            listen(docker, resolver);
            assertThat(reaches(docker, mail, name, "step 3")).as("step 3: after the resolver's redeploy").isTrue();
            new InstanceService().deploy(mail);
            assertThat(reaches(docker, mail, name, "step 3")).as("step 3: after the mail app's redeploy").isTrue();

            // 4. Removing the link closes the reach at once, and its network is gone from the daemon.
            AppLinks.unlink(row(mail), resolver, operator);
            assertThat(docker.findNetworkByName(network)).as("step 4: the network is gone").isNull();
            assertThat(asks(docker, mail, name)).as("step 4: no reach any more").doesNotContain(REPLY);
        } finally {
            for (int app : apps) {
                try {
                    new InstanceService().destroy(app);
                } catch (RuntimeException ignored) {
                    // the assertions are the outcome
                }
            }
            String prefix = ControllerScope.kindPrefix(ControllerScope.KIND_APPLINK);
            for (Object entry : docker.listNetworks()) {
                if (entry instanceof Map<?, ?> found && found.get("Name") instanceof String name
                        && name.startsWith(prefix)) {
                    leftovers.add(name);
                    try {
                        docker.removeNetwork(name);
                    } catch (IOException ignored) {
                        // the AfterAll assertion reports it
                    }
                }
            }
        }
    }

    /** @return a stopped container app of the pinned image that only sleeps, declaring port 8080 */
    private static int workload(String name, List<Integer> apps) {
        Model instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", TestImages.ALPINE);
        settings.put("command", "sleep 600");
        settings.put("container_port", 8080);
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.HOST_ID, HostModel.localHostId());
        row.set(InstanceModel.SETTINGS, settings);
        instances.save(row);
        int id = row.get(InstanceModel.ID);
        apps.add(id);
        return id;
    }

    private static Row row(int app) {
        return Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(app)).first();
    }

    private static String handle(int app) {
        return ControllerScope.handle(ControllerScope.KIND_INSTANCE, app);
    }

    /** Starts a listener answering every connection on 8080 with {@link #REPLY}, kept after the exec ends. */
    private static void listen(DockerClient docker, int app) throws IOException {
        docker.exec(handle(app), List.of("/bin/sh", "-c", "setsid /bin/sh -c 'while true; do echo " + REPLY
            + " | /bin/busybox nc -l -p 8080; done' >/dev/null 2>&1 &"), List.of());
    }

    /** @return what a connection to port 8080 of the address or name answered, from inside the app's container */
    private static String asks(DockerClient docker, int app, String address) throws IOException {
        DockerClient.ExecResult result = docker.exec(handle(app), List.of("/bin/sh", "-c",
            "/bin/busybox nc -w 3 " + address + " 8080 </dev/null"), List.of());
        return result.stdout() + result.stderr();
    }

    /** @return true once the app gets the listener's reply from the address or name, within 15 seconds */
    private static boolean reaches(DockerClient docker, int app, String address, String step) {
        return Poll.value(step + ": app " + app + " reaches " + address, Duration.ofSeconds(15),
            Duration.ofMillis(300), () -> {
                try {
                    return asks(docker, app, address).contains(REPLY) ? Boolean.TRUE : null;
                } catch (IOException unanswered) {
                    return null;
                }
            });
    }

    private static String addressOn(DockerClient docker, String handle, String network) throws IOException {
        Object settings = docker.inspectContainer(handle).get("NetworkSettings");
        Object networks = settings instanceof Map<?, ?> map ? map.get("Networks") : null;
        if (networks instanceof Map<?, ?> map && map.get(network) instanceof Map<?, ?> endpoint
                && endpoint.get("IPAddress") instanceof String ip && !ip.isBlank()) {
            return ip;
        }
        throw new IllegalStateException(handle + " has no address on " + network);
    }
}
