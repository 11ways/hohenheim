package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.AppLinks;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.runtime.WorkloadNetworks;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.task.VerifyWorkloadIsolation;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The workload isolation sweep on a REAL remote Docker host and its REAL kernel, with the shapes of a server that was
 * found rewriting its apps' chains every five minutes (Gobelijn, 2026-12-17): an app whose outgoing connections fill
 * its counting sets, one with a published port, one linked to it. Two sweeps in a row write nothing, every rule handle
 * stays; one rule deleted by hand is repaired by the next sweep, for exactly that app.
 *
 * AIDEV-NOTE: the host is the live ssh lane's (daystrom), enrolled through the product as a Docker host; its rules
 * live in this test controller's own table there, never in the machine's own Hohenheim's. The host record and the apps
 * carry the is1- prefix; the daemon's names carry this controller's token, and teardown removes them all.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real remote Docker host; runs only when asked for by class
class WorkloadIsolationSweepLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Unique per live class: the authorized_keys sweep is keyed on this name. */
    private static final String HOST = "is1-iso";

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static Boolean savedNftables;
    private static HostShell shell;
    private static boolean pulledThere;

    @BeforeAll
    static void setUp() {
        remote = LiveIncusHost.requireSshLane();
        savedNftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        datasource = APP.database();
        Db.run(datasource, () -> {
            HostFixtures.admitLocal();
            remote.enrollDockerThroughProduct(HOST);
            shell = HostShell.forHost(Models.get(HostModel.class).findByName(HOST));
            pulledThere = !shell.run("docker image inspect " + HostShell.quote(TestImages.ALPINE)
                + " >/dev/null 2>&1").ok();
        });
    }

    @AfterAll
    static void tearDown() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, savedNftables);
        if (shell != null && pulledThere) {
            shell.run("docker rmi " + HostShell.quote(TestImages.ALPINE) + " >/dev/null 2>&1; true", 120);
        }
        if (remote != null) {
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        }
    }

    @Test
    void twoSweepsWriteNothingAndAHandDeletedRuleIsRepairedForItsAppAlone() {
        Db.run(datasource, () -> {
            try {
                journey();
            } catch (IOException failed) {
                throw new AssertionError(failed);
            }
        });
    }

    private static void journey() throws IOException {
        int there = Models.get(HostModel.class).findByName(HOST).get(HostModel.ID);
        InstanceService instances = new InstanceService();
        List<Integer> apps = new ArrayList<>();
        Integer[] linked = new Integer[2];
        try {
            // 1. Two apps on the remote host: one that connects out, one publishing a port, the first linked to the
            //    second.
            int out = app("is1-out", there, Map.of(), apps);
            int port = app("is1-port", there, Map.of("container_port", 8080), apps);
            for (int each : apps) {
                instances.deploy(each);
            }
            AppLinks.link(row(out), port, "8080", TenantConduits.operator());
            linked[0] = out;
            linked[1] = port;
            String link = "link " + AppLinks.linkHandle(out, port);
            List<String> chains = new ArrayList<>();
            for (String network : List.of(networkOf(out), networkOf(port),
                    WorkloadNetworks.networkName(AppLinks.linkHandle(out, port)))) {
                String key = WorkloadNetworkPolicy.chainKey(network);
                chains.add(WorkloadNetworkPolicy.forwardChain(key));
                chains.add(WorkloadNetworkPolicy.inputChain(key));
            }

            // 2. The first sweep finds every chain as the deploys wrote it, and starts counting the outgoing app.
            VerifyWorkloadIsolation.HostOutcome first = outcomeOf(VerifyWorkloadIsolation.sweep());
            assertThat(first.repaired()).as("step 2: nothing to repair after the deploys").isEmpty();
            assertThat(first.errors()).as("step 2: no error").isEmpty();
            assertThat(first.enforced()).as("step 2: every app and the link enforced")
                .contains(handle(out), handle(port), link);

            // 3. The outgoing app connects out: its counting set fills with an element the kernel counts and expires.
            new HostService().clientFor(there).exec(handle(out), List.of("/bin/sh", "-c",
                "wget -q -T 3 -O /dev/null http://1.1.1.1/ ; true"));
            String counted = nft("list set inet " + WorkloadNetworkPolicy.table() + " acc_tc4_"
                + WorkloadNetworkPolicy.chainKey(networkOf(out)));
            System.out.println("=== step 3: the outgoing app's connection set\n" + counted);
            assertThat(counted).as("step 3: the kernel filled the set by itself").contains("expires");

            // 4. Two sweeps in a row repair nothing and write nothing: every rule handle stays.
            String before = handles(chains);
            System.out.println("=== step 4: the chains as the kernel lists them\n" + before);
            for (int sweep = 1; sweep <= 2; sweep++) {
                VerifyWorkloadIsolation.HostOutcome again = outcomeOf(VerifyWorkloadIsolation.sweep());
                assertThat(again.repaired()).as("step 4: sweep %s repairs nothing", sweep).isEmpty();
                assertThat(again.errors()).as("step 4: sweep %s says no error", sweep).isEmpty();
                assertThat(again.held()).as("step 4: sweep %s holds nothing", sweep).isEmpty();
            }
            assertThat(handles(chains)).as("step 4: THE ASSERTION, no rule was written again").isEqualTo(before);

            // 5. One deny deleted by hand in the published app's input chain: the next sweep repairs that app alone.
            String input = WorkloadNetworkPolicy.inputChain(WorkloadNetworkPolicy.chainKey(networkOf(port)));
            String listed = nft("-a list chain inet " + WorkloadNetworkPolicy.table() + " " + input);
            String rule = listed.lines().filter(line -> line.contains(" ip daddr 169.254.0.0/16 drop # handle "))
                .findFirst().orElseThrow();
            nft("delete rule inet " + WorkloadNetworkPolicy.table() + " " + input + " handle "
                + rule.substring(rule.lastIndexOf(' ') + 1));
            VerifyWorkloadIsolation.HostOutcome mended = outcomeOf(VerifyWorkloadIsolation.sweep());
            assertThat(mended.repaired()).as("step 5: THE ASSERTION, exactly that app repaired")
                .containsExactly(handle(port));
            assertThat(mended.enforced()).as("step 5: the others left alone").contains(handle(out), link);
            assertThat(nft("list chain inet " + WorkloadNetworkPolicy.table() + " " + input))
                .as("step 5: the deny is back").contains(" ip daddr 169.254.0.0/16 drop");
        } finally {
            if (linked[0] != null) {
                try {
                    AppLinks.unlink(row(linked[0]), linked[1], TenantConduits.operator());
                } catch (RuntimeException gone) {
                    System.out.println("=== cleanup: link -> " + gone.getMessage());
                }
            }
            for (int app : apps) {
                try {
                    instances.destroy(app);
                } catch (RuntimeException gone) {
                    System.out.println("=== cleanup: app " + app + " -> " + gone.getMessage());
                }
            }
        }
    }

    /** @return a container app on the server, sleeping, with these settings beside its image */
    private static int app(String name, int serverId, Map<String, Object> more, List<Integer> apps) {
        Map<String, Object> settings = new LinkedHashMap<>(more);
        settings.put("image", TestImages.ALPINE);
        settings.put("command", "sleep 600");
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name + "-" + System.nanoTime());
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.HOST_ID, serverId);
        row.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        apps.add(id);
        return id;
    }

    private static Row row(int app) {
        return Models.get(InstanceModel.class).findById(app);
    }

    private static String handle(int app) {
        return ControllerScope.handle(ControllerScope.KIND_INSTANCE, app);
    }

    private static String networkOf(int app) {
        return WorkloadNetworks.networkName(handle(app));
    }

    /** @return the sweep's outcome for the remote host */
    private static VerifyWorkloadIsolation.HostOutcome outcomeOf(List<VerifyWorkloadIsolation.HostOutcome> outcomes) {
        System.out.println("=== sweep: " + outcomes);
        return outcomes.stream().filter(outcome -> outcome.server().equals(HOST)).findFirst().orElseThrow();
    }

    /** @return every chain as the remote kernel lists it with its rule handles */
    private static String handles(List<String> chains) throws IOException {
        StringBuilder listed = new StringBuilder();
        for (String chain : chains) {
            listed.append(nft("-a list chain inet " + WorkloadNetworkPolicy.table() + " " + chain));
        }
        return listed.toString();
    }

    /** @return what nft printed on the remote host for these arguments, which must succeed */
    private static String nft(String arguments) throws IOException {
        HostShell.Result result = shell.run("nft " + arguments);
        if (!result.ok()) {
            throw new IOException("nft " + arguments + " on " + HOST + " failed: " + result.text());
        }
        return result.text();
    }
}
