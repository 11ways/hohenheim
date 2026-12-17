package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.backup.borg.BorgAddress;
import be.elevenways.hohenheim.server.backup.borg.BorgHelper;
import be.elevenways.hohenheim.server.backup.borg.BorgImage;
import be.elevenways.hohenheim.server.backup.borg.BorgRepository;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.runtime.WorkloadNetworks;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.docker.RemoteDocker;
import be.elevenways.hohenheim.test.docker.TestImages;
import be.elevenways.hohenheim.test.host.LiveRemoteHost;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.security.SshKeyPair;
import be.elevenways.zenit.server.storage.StorageCheck;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Borg helper on the live remote host's real daemon and kernel (Daystrom): Hohenheim's Borg image built there by
 * Hohenheim's own builder, a repository's server there answering on the host's own address, the Test and the Save run
 * by helpers across the real network policy, and that policy read from the kernel and proved from inside the
 * helper's network: the repository's address and port open, the internet and the host's other ports closed.
 *
 * AIDEV-NOTE: every Daystrom name this class makes starts with {@code bg1-} (its server row, the repository server's
 * container and image), except Hohenheim's own Borg image and the helpers' containers and networks, which carry
 * Hohenheim's names; the class removes them all and asserts none is left.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@Tag("slow") // live lane: needs the enrolled remote host; runs via `zenit-dev test --all`
class BorgRepositoryLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** The server row the helpers run on. */
    private static final String SERVER = "bg1-daystrom";

    private static final Duration WAIT = Duration.ofMinutes(5);

    @Test
    void aHelperReachesItsRepositoryAndNothingElseOnARealKernel() throws IOException {
        LiveRemoteHost remote = LiveRemoteHost.requireAvailable();
        Boolean nftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        // Every helper's network is enforced in the host's kernel, as on every live server.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        try {
            RemoteDocker.live(APP, remote, SERVER, () -> journey(remote));
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, nftables);
        }
    }

    private static void journey(@NonNull LiveRemoteHost remote) throws IOException {
        DockerClient docker = remote.docker();
        String host = HostKeys.parseTarget(remote.target()).host();
        System.out.println("BG1 LIVE: the remote host is " + remote.target());
        LiveLane.requireImage(docker, TestImages.ALPINE);
        Runnable removeImages = RemoteDocker.imagesPulledBy(docker, BorgImage.reference());
        BorgServer server = null;
        try {
            // 1. Hohenheim's builder builds the Borg image on the server.
            long started = Now.millis();
            BorgImage.ensure(docker, SERVER);
            System.out.println("BG1 LIVE TIMING: Borg image present after " + (Now.millis() - started) + " ms");
            assertThat(docker.inspectImage(BorgImage.reference())).as("step 1: built there").isNotNull();

            // 2. A repository's server answering on the host's own address.
            server = BorgServer.start(docker, SERVER, "bg1-sshd-live", host);
            SshKeyPair key = SshKeyPair.generate("bg1-live");
            server.authorize(key.publicKey().fileLine());
            String hostKey = server.hostKey();
            String path = BorgServer.ALLOWED + "/live";
            BorgRepository.Settings settings = new BorgRepository.Settings("bg1-live", SERVER,
                BorgAddress.parse(server.address("root", path)), hostKey, key.privateKey(), null, null, null);

            // 3. The Test: every step passes through a helper on its policied network; nothing there yet.
            started = Now.millis();
            BorgRepository.Checked checked = BorgRepository.check(settings, OutboundUrlGuard.ANY_ADDRESS);
            System.out.println("BG1 LIVE TIMING: Test in " + (Now.millis() - started) + " ms: "
                + checked.check().diagnostic());
            assertThat(checked.check().isUsable()).as("step 3: " + checked.check().diagnostic()).isTrue();
            assertThat(checked.check().steps()).as("step 3: every step passed").allMatch(StorageCheck.Step::passed);

            // 4. The Save creates the repository and reads its key and id back.
            BorgRepository.Saved saved;
            try {
                saved = BorgRepository.save(settings, OutboundUrlGuard.ANY_ADDRESS);
            } catch (BorgRepository.BorgRefusal refused) {
                throw new AssertionError("step 4: " + refused.check().diagnostic(), refused);
            }
            assertThat(saved.repositoryKey()).as("step 4: its key").startsWith("BORG_KEY "
                + saved.repository().get(BorgRepository.ID));

            // 5. While a helper runs, its network reaches the repository and nothing else, read from the kernel and
            //    proved by a probe on that network.
            String passphrase = saved.passphrase();
            AtomicReference<BorgHelper.Outcome> held = new AtomicReference<>();
            SqlDatasource datasource = APP.database();
            BorgAddress address = BorgAddress.parse(server.address("root", path));
            CompletableFuture<Void> holder = CompletableFuture.runAsync(ExecutionContext.wrap(() -> Db.run(datasource,
                () -> {
                    try {
                        held.set(BorgHelper.run(SERVER, address, InetAddress.getByName(host),
                            new BorgHelper.Secrets(key.privateKey(), hostKey, passphrase, null),
                            List.of("with-lock", BorgHelper.REPOSITORY, "sleep", "40"), WAIT));
                    } catch (IOException failed) {
                        throw new UncheckedIOException(failed);
                    }
                })));
            String network = Retry.of(Backoff.fixed(Duration.ofMillis(500)), 120).run(() -> {
                String found = helperNetwork(docker);
                if (found == null) {
                    throw new IOException("no helper network yet");
                }
                return found;
            });
            String chain = WorkloadNetworkPolicy.forwardChain(WorkloadNetworkPolicy.chainKey(network));
            String rules = remote.verifiedShell().exec("nft list chain inet " + WorkloadNetworkPolicy.table() + " "
                + chain);
            System.out.println("BG1 LIVE RULES of " + network + ":\n" + rules);
            assertThat(rules).as("step 5: the kernel holds the one destination")
                .contains("meta l4proto tcp ct original ip daddr " + host + " ct original proto-dst "
                    + server.port() + " accept");
            String probe = probe(docker, network, "nc -z -w 3 " + host + " " + server.port()
                + " && echo repository-open || echo repository-closed; nc -z -w 3 1.1.1.1 443 && echo internet-open"
                + " || echo internet-closed; nc -z -w 3 " + host + " 22 && echo host-ssh-open || echo host-ssh-closed"
                + "; ip -6 addr show dev eth0 | grep -q inet6 && echo ipv6-present || echo ipv6-absent");
            System.out.println("BG1 LIVE PROBE: " + probe);
            assertThat(probe).as("step 5: THE ASSERTION, the repository and nothing else, no IPv6 at all")
                .contains("repository-open", "internet-closed", "host-ssh-closed", "ipv6-absent");
            holder.join();
            assertThat(Objects.requireNonNull(held.get()).exitCode()).as("step 5: the holder ended well").isZero();

            // 6. Nothing of the helpers is left: no container, no network.
            assertThat(helperNetwork(docker)).as("step 6: no helper network left").isNull();
            for (Object entry : docker.listContainers(true)) {
                if (entry instanceof Map<?, ?> summary && summary.get("Names") instanceof List<?> names) {
                    assertThat(String.valueOf(names)).as("step 6: no helper left")
                        .doesNotContain(ControllerScope.kindPrefix(ControllerScope.KIND_BORG));
                }
            }
        } finally {
            if (server != null) {
                server.close();
            }
            removeImages.run();
        }
    }

    /** @return the network of the helper running now, null when none runs */
    private static String helperNetwork(@NonNull DockerClient docker) throws IOException {
        String prefix = ControllerScope.kindPrefix(ControllerScope.KIND_BORG);
        for (Object entry : docker.listNetworks()) {
            if (entry instanceof Map<?, ?> network && network.get("Name") instanceof String name
                    && name.startsWith(prefix) && name.endsWith(WorkloadNetworks.SUFFIX)) {
                return name;
            }
        }
        return null;
    }

    /** @return what a probe container on the helper's network printed */
    private static @NonNull String probe(@NonNull DockerClient docker, @NonNull String network,
                                         @NonNull String script) throws IOException {
        String name = "bg1-probe";
        try {
            docker.removeContainer(name, true);
        } catch (IOException absent) {
            // none was left
        }
        Map<String, Object> hostConfig = new LinkedHashMap<>();
        hostConfig.put("NetworkMode", network);
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Image", TestImages.ALPINE);
        spec.put("Cmd", List.of("sh", "-c", script));
        spec.put("Labels", OwnerLabels.of(HostModel.MODEL_ID, "bg1-probe"));
        spec.put("HostConfig", hostConfig);
        docker.createContainer(name, spec, ContainerHardening.SERVICE);
        try {
            docker.startContainer(name);
            docker.waitContainer(name, 60_000);
            return docker.containerLogs(name, true, true, 50);
        } finally {
            docker.removeContainer(name, true);
        }
    }
}
