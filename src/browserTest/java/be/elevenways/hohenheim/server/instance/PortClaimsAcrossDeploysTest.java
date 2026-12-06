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
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A workload's published ports get their own host numbers back at every deploy: each claim is taken back by the port it
 * was made for, and a claim made before claims recorded their port goes to a port whose settings name its number
 * before an open port is matched.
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

    /** @return each port's host number as a deploy of these ports, {@code name, spec} pairs in order, claims it */
    private static Map<String, Integer> claimed(Row instance, List<String> ports) {
        Map<String, Object> declared = new LinkedHashMap<>();
        for (int at = 0; at < ports.size(); at += 2) {
            declared.put(ports.get(at), ports.get(at + 1));
        }
        Map<String, Object> settings = new LinkedHashMap<>(Map.of("image", "images:alpine/3.22"));
        settings.put(PublishedPort.FIELD, declared);
        int id = instance.get(InstanceModel.ID);
        InstanceSpec spec = KIND.specFor(id, settings);
        InstanceService.Resolved resolved = new InstanceService.Resolved(instance, KIND,
            new IncusInstanceRuntime(new IncusClient(new FakeIncusTransport()), Egress.OPEN,
                IncusWorkloadType.CONTAINER), spec, HostModel.localHostId(), Map.of(), settings, null);
        Map<String, Integer> numbers = new LinkedHashMap<>();
        for (PortPublication publication : PortPublications.ensureClaimed(resolved, id).publications()) {
            numbers.put(publication.name(), publication.preallocatedPort());
        }
        return numbers;
    }
}
