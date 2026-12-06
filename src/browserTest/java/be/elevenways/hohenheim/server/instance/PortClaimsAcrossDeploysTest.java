package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusReleasingClaims;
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
 * daemon publishes afterwards, whether the daemon took the change or refused it; what the daemon could not say, or a
 * workload that does not run, leaves the claims as they are, and the releasing ones are settled by the Incus server's
 * own observer.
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
        List<String> gameOnly = List.of("game", "25565/tcp");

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
        daemon.refusedInstanceEdits.add("Failed to start device \"hohport-tcp-7777\": Connect IP must be one of the"
            + " instance's static IPv4 addresses");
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

        // 4. Saved without the extra port, the edit fails inside, before anything was written (the bridge cannot be
        //    read): no proxy is taken out of a definition the daemon never saw, and both claims are held again, as
        //    both ports still forward.
        daemon.bridgeUnreadable = true;
        IOException inside = assertThrows(IOException.class,
            () -> PortPublications.updateInPlace(resolvedFor(instance, incus, gameOnly), id));
        daemon.bridgeUnreadable = false;
        assertThat(inside.getMessage()).as("step 4: the edit's own failure").contains("the bridge could not be read");
        assertThat(proxiesOf(daemon, deployed.handle())).as("step 4: nothing taken out")
            .containsExactly("hohport-tcp-25565", "hohport-tcp-7777");
        assertThat(states(id)).as("step 4: both still forward, both held").containsExactly("extra held", "game held");
        //    Saved so again, the daemon refuses the write as invalid, which stops no device (measured on daystrom):
        //    nothing is taken out, both still held.
        daemon.refusedInstanceEdits.add("Invalid devices: Device validation failed for \"hohport-tcp-25565\"");
        assertThrows(IOException.class, () -> PortPublications.updateInPlace(resolvedFor(instance, incus, gameOnly),
            id));
        assertThat(proxiesOf(daemon, deployed.handle())).as("step 4: an invalid write takes nothing out")
            .containsExactly("hohport-tcp-25565", "hohport-tcp-7777");
        assertThat(states(id)).as("step 4: both still held").containsExactly("extra held", "game held");

        // 5. Saved so again, the daemon refuses the write and its definition can no longer be read: what it publishes
        //    is unknown, never "nothing", so the claims stay as the save left them, the dropped port's parked.
        daemon.refusedInstanceEdits.add("Failed to start device \"hohport-tcp-7777\"");
        daemon.onRefusedEdit = () -> daemon.definitionsUnreadable = true;
        IOException unread = assertThrows(IOException.class,
            () -> PortPublications.updateInPlace(resolvedFor(instance, incus, gameOnly), id));
        assertThat(incus.status(deployed.handle()).publishedKnown()).as("step 5: what it publishes is unknown")
            .isFalse();
        daemon.onRefusedEdit = null;
        daemon.definitionsUnreadable = false;
        assertThat(unread.getMessage()).as("step 5: the daemon's refusal").contains("Failed to start device");
        assertThat(states(id)).as("step 5: the claims as the save left them")
            .containsExactly("extra releasing", "game held");

        // 6. Saved so once more, the daemon refuses the write and then the removal of the proxy it left down: the
        //    definition still names that proxy, yet its claim is settled as not forwarding, game's held.
        daemon.refusedInstanceEdits.add("Failed to start device \"hohport-tcp-7777\"");
        daemon.refusedInstanceEdits.add("Failed to remove device \"hohport-tcp-7777\"");
        IOException unremoved = assertThrows(IOException.class,
            () -> PortPublications.updateInPlace(resolvedFor(instance, incus, gameOnly), id));
        assertThat(unremoved.getMessage()).as("step 6: the write's refusal").contains("Failed to start device");
        assertThat(proxiesOf(daemon, deployed.handle())).as("step 6: the proxy left down is still defined")
            .containsExactly("hohport-tcp-25565", "hohport-tcp-7777");
        assertThat(states(id)).as("step 6: settled as not forwarding").containsExactly("game held");

        // 7. The app stopped; saved with voice added, the daemon refuses the write: the proxy left down leaves the
        //    definition, and the claims are not settled from a workload that publishes nothing while it is down:
        //    voice's claim, which nothing publishes, stays held for the next start.
        daemon.instanceStatus = "Stopped";
        daemon.refusedInstanceEdits.add("Failed to start device \"hohport-tcp-9987\"");
        assertThrows(IOException.class, () -> PortPublications.updateInPlace(resolvedFor(instance, incus,
            List.of("game", "25565/tcp", "voice", "9987/tcp")), id));
        assertThat(proxiesOf(daemon, deployed.handle())).as("step 7: the proxy left down is gone")
            .containsExactly("hohport-tcp-25565");
        assertThat(states(id)).as("step 7: not settled").containsExactly("game held", "voice held");

        // 8. Parked outside an in-place update (a teardown that failed, a record deleted), the app's claims are
        //    observed by the Incus server's releasing observer (its heartbeat, ReapIncusControllers): it sees the
        //    app stopped, forwarding nothing, and releases both.
        PortLedger.claimsOf(InstanceModel.MODEL_ID, id).forEach(PortLedger::parkClaim);
        assertThat(states(id)).as("step 8: parked").containsExactly("game releasing", "voice releasing");
        assertThat(IncusReleasingClaims.sweep(HostModel.localHostId(), new IncusClient(daemon)))
            .as("step 8: both settled").isEqualTo(2);
        assertThat(states(id)).as("step 8: both released").isEmpty();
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

    /** @return the workload's claims, each as its port's name and its state, sorted */
    private static List<String> states(int id) {
        return PortLedger.claimsOf(InstanceModel.MODEL_ID, id).stream()
            .map(claim -> claim.get(PortAllocationModel.PORT_NAME) + " " + claim.get(PortAllocationModel.STATUS))
            .sorted().toList();
    }

    /** @return the names of the managed proxies the workload's definition holds */
    @SuppressWarnings("unchecked")
    private static List<String> proxiesOf(FakeIncusTransport daemon, String handle) {
        return ((Map<String, Object>) daemon.instances.get(handle).get("devices")).keySet().stream()
            .filter(name -> name.startsWith("hohport-")).toList();
    }
}
