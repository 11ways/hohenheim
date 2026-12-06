package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.instance.FakeIncusTransport;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A workload's published ports get their own host numbers back at every deploy: each claim is taken back by the port it
 * was made for, and a claim made before claims recorded their port goes to a port whose settings name its number
 * before an open port is matched. A running workload whose ports change in place holds claims for exactly what its
 * daemon publishes afterwards, whether the daemon took the change or refused it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class PortClaimsAcrossDeploysTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final SystemContainerKind KIND = new SystemContainerKind();

    /**
     * One row per redeploy: the ports as first deployed (game claimed before voice), whether those claims lose the port
     * they were made for (as claims made before it was recorded), and the ports as deployed again, {@code {game}}
     * standing for the host port game was first given.
     */
    static Stream<Arguments> redeploys() {
        return Stream.of(
            Arguments.of("two open ports declared in the other order keep their own numbers",
                false, List.of("voice", "9987/tcp", "game", "25565/tcp")),
            Arguments.of("a chosen port takes back its unrecorded claim before an open port is matched",
                true, List.of("voice", "9987/tcp", "game", "{game}:25565/tcp")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("redeploys")
    void eachPortGetsItsOwnNumberBack(String redeploy, boolean unrecorded, List<String> again) {
        Db.run(APP.database(), () -> {
            Row instance = Models.get(InstanceModel.class).createEmptyRow();
            instance.set(InstanceModel.NAME, "port-claims-" + unrecorded);
            instance.set(InstanceModel.KIND, KIND.typeId().toString());
            Models.get(InstanceModel.class).save(instance);
            int id = instance.get(InstanceModel.ID);
            try {
                // 1. The first deploy claims a number for each port, recorded for that port.
                Map<String, Integer> first = claimed(instance, List.of("game", "25565/tcp", "voice", "9987/tcp"));
                assertThat(first.values()).as("step 1: two numbers").doesNotHaveDuplicates().hasSize(2);
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, id).stream()
                        .map(claim -> (String) claim.get(PortAllocationModel.PORT_NAME)).sorted().toList())
                    .as("step 1: each claim names its port").containsExactly("game", "voice");
                if (unrecorded) {
                    for (Row claim : PortLedger.claimsOf(InstanceModel.MODEL_ID, id)) {
                        claim.set(PortAllocationModel.PORT_NAME, null);
                        Models.get(PortAllocationModel.class).save(claim);
                    }
                }

                // 2. THE ASSERTION: deployed again, each port is given the number it had.
                List<String> spelled = again.stream()
                    .map(spec -> spec.replace("{game}", String.valueOf(first.get("game")))).toList();
                assertThat(claimed(instance, spelled)).as("step 2: " + redeploy).isEqualTo(first);
                assertThat(PortLedger.claimsOf(InstanceModel.MODEL_ID, id)).as("step 2: and no third claim")
                    .hasSize(2);
            } finally {
                PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, id);
                HardDeletes.byId(Models.get(InstanceModel.class), id);
            }
        });
    }

    @Test
    void anInPlaceUpdateLeavesClaimsForWhatTheDaemonPublishes() {
        Db.run(APP.database(), () -> {
            Row instance = Models.get(InstanceModel.class).createEmptyRow();
            instance.set(InstanceModel.NAME, "port-claims-in-place");
            instance.set(InstanceModel.KIND, KIND.typeId().toString());
            Models.get(InstanceModel.class).save(instance);
            int id = instance.get(InstanceModel.ID);
            try {
                updatedInPlace(instance, id);
            } catch (IOException daemon) {
                throw new UncheckedIOException(daemon);
            } finally {
                PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, id);
                HardDeletes.byId(Models.get(InstanceModel.class), id);
            }
        });
    }

    /** The steps of {@link #anInPlaceUpdateLeavesClaimsForWhatTheDaemonPublishes}, on a fake Incus daemon. */
    private static void updatedInPlace(Row instance, int id) throws IOException {
        FakeIncusTransport daemon = new FakeIncusTransport();
        IncusInstanceRuntime incus = new IncusInstanceRuntime(new IncusClient(daemon), Egress.OPEN,
            IncusWorkloadType.CONTAINER);
        List<String> saved = List.of("game", "25565/tcp", "extra", "7777/tcp");

        // 1. A running system container publishes two ports, each on the claim made for it.
        InstanceSpec deployed = PortPublications.ensureClaimed(resolvedFor(instance, incus,
            List.of("game", "25565/tcp", "voice", "9987/tcp")), id);
        incus.create(deployed);
        incus.start(deployed.handle());
        daemon.instanceStatus = "Running";
        Map<String, Integer> first = numbersOf(deployed);
        assertThat(claims(id)).as("step 1: both claims held")
            .containsExactlyInAnyOrder("game " + first.get("game") + " held", "voice " + first.get("voice") + " held");

        // 2. Saved with voice dropped and a port added, the daemon refuses the write (its new proxy fails to start, as
        //    measured on daystrom): voice's proxy, which the refusal left down, leaves the definition, game's stays,
        //    and the claims are exactly what it publishes: game held, voice and the refused port released, none left
        //    releasing.
        daemon.refuseNextInstanceEdit = "Failed to start device \"hohport-tcp-7777\": Connect IP must be one of the"
            + " instance's static IPv4 addresses";
        IOException refused = assertThrows(IOException.class,
            () -> PortPublications.updateInPlace(resolvedFor(instance, incus, saved), id));
        assertThat(refused.getMessage()).as("step 2: the daemon's refusal").contains("Failed to start device");
        assertThat(proxiesOf(daemon, deployed.handle())).as("step 2: the definition says what forwards")
            .containsExactly("hohport-tcp-25565");
        assertThat(incus.status(deployed.handle()).publishedFor(25565, "tcp").hostPort())
            .as("step 2: game still on its number").isEqualTo(first.get("game"));
        assertThat(claims(id)).as("step 2: the claims follow what is published")
            .containsExactly("game " + first.get("game") + " held");

        // 3. The same save applied again and taken: the added port is claimed and published, and the claims are again
        //    exactly what is published, none left releasing.
        PortPublications.updateInPlace(resolvedFor(instance, incus, saved), id);
        int extra = incus.status(deployed.handle()).publishedFor(7777, "tcp").hostPort();
        assertThat(claims(id)).as("step 3: game kept, the added port held")
            .containsExactlyInAnyOrder("game " + first.get("game") + " held", "extra " + extra + " held");
    }

    /** @return each port's host number as a deploy of these ports, {@code name, spec} pairs in order, claims it */
    private static Map<String, Integer> claimed(Row instance, List<String> ports) {
        int id = instance.get(InstanceModel.ID);
        return numbersOf(PortPublications.ensureClaimed(resolvedFor(instance, new IncusInstanceRuntime(
            new IncusClient(new FakeIncusTransport()), Egress.OPEN, IncusWorkloadType.CONTAINER), ports), id));
    }

    /** @return the workload resolved on the local host with these ports, {@code name, spec} pairs in order */
    private static InstanceService.Resolved resolvedFor(Row instance, IncusInstanceRuntime runtime, List<String> ports) {
        Map<String, Object> declared = new LinkedHashMap<>();
        for (int at = 0; at < ports.size(); at += 2) {
            declared.put(ports.get(at), ports.get(at + 1));
        }
        Map<String, Object> settings = new LinkedHashMap<>(Map.of("image", "images:alpine/3.22"));
        settings.put(PublishedPort.FIELD, declared);
        InstanceSpec spec = KIND.specFor(instance.get(InstanceModel.ID), settings);
        return new InstanceService.Resolved(instance, KIND, runtime, spec, HostModel.localHostId(), Map.of(),
            settings, null);
    }

    /** @return each publication's claimed host port, by its port's name */
    private static Map<String, Integer> numbersOf(InstanceSpec spec) {
        Map<String, Integer> numbers = new LinkedHashMap<>();
        for (PortPublication publication : spec.publications()) {
            numbers.put(publication.name(), publication.preallocatedPort());
        }
        return numbers;
    }

    /** @return the workload's claims, each as its port's name, its number and its state */
    private static List<String> claims(int id) {
        return PortLedger.claimsOf(InstanceModel.MODEL_ID, id).stream()
            .map(claim -> claim.get(PortAllocationModel.PORT_NAME) + " " + claim.get(PortAllocationModel.PORT) + " "
                + claim.get(PortAllocationModel.STATUS)).toList();
    }

    /** @return the names of the managed proxies the workload's definition holds */
    @SuppressWarnings("unchecked")
    private static List<String> proxiesOf(FakeIncusTransport daemon, String handle) {
        return ((Map<String, Object>) daemon.instances.get(handle).get("devices")).keySet().stream()
            .filter(name -> name.startsWith("hohport-")).toList();
    }
}
