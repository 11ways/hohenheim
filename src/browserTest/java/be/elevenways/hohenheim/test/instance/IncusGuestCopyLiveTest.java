package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.RunWaits;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The copy of a running app as a new one ON THE INCUS DRIVER, against the real remote daemon: a Debian system
 * container and an Alpine virtual machine are each copied through the copy operation's background run while they run
 * on, and each copy is an ordinary app of its own with the source's content, its own MAC and address, and (the
 * container's) its own machine-id.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class IncusGuestCopyLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    // Unique across live classes: the product's authorized_keys comment is hohenheim-<name>.
    private static final String HOST = "live-incus-copy";

    private static final String CONTAINER_IMAGE = "debian/13";
    private static final String VM_IMAGE = "alpine/3.22/cloud";

    /** A copy starts its machine through the ordinary deploy; a virtual machine's boot is the longest part. */
    private static final Duration COPY_BUDGET = Duration.ofMinutes(4);

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();
        datasource = APP.database();
        Db.run(datasource, () -> {
            remote.enrollThroughProduct(HOST, "hohenheim-live-copy");
        });
    }

    @AfterAll
    static void tearDown() {
        if (remote == null) {
            return;
        }
        System.out.println("=== cleanup: shared objects -> " + remote.releaseControllerSharedObjects());
        System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        System.out.println("=== cleanup: trust -> " + remote.releaseTrustEntries());
    }

    @Test
    void aRunningContainerAndVirtualMachineAreCopiedAsNewAppsOfTheirOwn() {
        Db.run(datasource, () -> {
            int hostId = Models.get(HostModel.class).findByName(HOST).get(HostModel.ID);
            InstanceService service = new InstanceService();
            IncusClient incus = new HostService().incusClientFor(HOST);
            List<Integer> made = new ArrayList<>();
            try {
                // 1. A running Debian container with a marker inside is copied: the copy is a new running app holding
                //    the marker, with its own MAC, address and machine-id, while the source runs on unchanged.
                int containerId = record("pxg-copy-ct", "hohenheim:system_container", hostId,
                    Map.of("image", CONTAINER_IMAGE, "memory_limit_mb", 256));
                made.add(containerId);
                assertThat(service.deploy(containerId).running()).as("step 1: the source runs").isTrue();
                String container = handleOf(containerId);
                exec(container, "echo copied-v1 > /root/marker");
                int containerCopy = copied(service, incus, containerId, "pxg-copy-ct-2", made, "step 1");
                String containerCopyHandle = handleOf(containerCopy);
                assertThat(exec(containerCopyHandle, "cat /root/marker")).as("step 1: the content came along")
                    .isEqualTo("copied-v1");
                assertThat(exec(containerCopyHandle, "cat /etc/machine-id"))
                    .as("step 1: a machine-id of its own").isNotBlank()
                    .isNotEqualTo(exec(container, "cat /etc/machine-id"));

                // 2. A running Alpine virtual machine is copied the same way: a new running app with its own MAC and
                //    address; its run says the machine-id it keeps.
                int vmId = record("pxg-copy-vm", "hohenheim:vm", hostId,
                    Map.of("image", VM_IMAGE, "memory_limit_mb", 512));
                made.add(vmId);
                assertThat(service.deploy(vmId).running()).as("step 2: the source runs").isTrue();
                copied(service, incus, vmId, "pxg-copy-vm-2", made, "step 2");
            } finally {
                for (int id : made.reversed()) {
                    try {
                        service.destroy(id);
                    } catch (RuntimeException ignored) {
                        // the daemon cleanup below is the fallback
                    }
                    remote.forceDelete(handleOf(id));
                }
            }
        });
    }

    /**
     * Copies the running app through its operation's run and proves what every copy is: a new running app on the
     * same host attributed to its own record, its MAC and address its own, the source still running on its own.
     *
     * @return the copy's id
     */
    private static int copied(InstanceService service, IncusClient incus, int sourceId, String name,
                              List<Integer> made, String step) {
        String source = handleOf(sourceId);
        String sourceMac = mac(source);
        String sourceAddress = addressOf(incus, source, step);
        AccessContext operator = TenantConduits.operator();
        Row subject = Models.get(InstanceModel.class).findById(sourceId);
        Long runId = OperationPipeline.invoke(OperationRequest.of(InstanceOperations.COPY,
                CmsPlacementSurface.ADMIN_ACTION).caller(operator).subjects(List.of(subject))
            .form(Map.of("name", name))).run();
        assertThat(runId).as(step + ": the copy is a background run").isNotNull();
        OperationRun run = RunWaits.ended(runId, operator, step, COPY_BUDGET);
        assertThat(run.status())
            .as(step + ": the copy succeeded (%s)", run.outcome() == null ? null : operator.text(run.outcome()))
            .isEqualTo(OperationRunStatus.SUCCEEDED);
        Row copy = Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(name)).first();
        assertThat(copy).as(step + ": the copy is an app of its own").isNotNull();
        int copyId = copy.get(InstanceModel.ID);
        made.add(copyId);
        String told = operator.text(run.stepDetail(0));
        System.out.println("=== " + step + ": copy run took "
            + Duration.between(run.startedAt(), run.endedAt()).toMillis() + " ms; it says: " + told);
        System.out.println("=== " + step + ": space (btrfs total / exclusive / shared, bytes):\n" + host("sh", "-c",
            "'btrfs filesystem du -s --raw /var/lib/incus/storage-pools/default/*/" + handleOf(copyId)
                + " /var/lib/incus/storage-pools/default/*/" + source + "'"));

        String copyHandle = handleOf(copyId);
        assertThat(told).as(step + ": the run names the new app and what stays behind").contains("#" + copyId)
            .contains("SSH host keys");
        assertThat(told.contains("machine-id")).as(step + ": a virtual machine's copy says the machine-id it keeps")
            .isEqualTo("hohenheim:vm".equals(subject.get(InstanceModel.KIND)));
        assertThat((String) copy.get(InstanceModel.STATUS)).as(step + ": the copy runs")
            .isEqualTo(InstanceModel.STATUS_RUNNING);
        assertThat((Integer) copy.get(InstanceModel.HOST_ID)).as(step + ": on the source's host")
            .isEqualTo(subject.get(InstanceModel.HOST_ID));
        String labels = query("/1.0/instances/" + copyHandle);
        OwnerLabels.of(InstanceModel.MODEL_ID, copyId).forEach((label, value) -> assertThat(labels)
            .as(step + ": the daemon attributes the copy to its own record (label %s)", label)
            .contains("\"user." + label + "\": \"" + value + "\""));
        assertThat(mac(copyHandle)).as(step + ": a MAC of its own").isNotBlank().isNotEqualTo(sourceMac);
        assertThat(addressOf(incus, copyHandle, step)).as(step + ": an address of its own")
            .isNotEqualTo(sourceAddress);
        assertThat(service.liveStatus(sourceId).state()).as(step + ": the source ran on")
            .isEqualTo(ContainerState.RUNNING);
        assertThat(mac(source)).as(step + ": the source kept its MAC").isEqualTo(sourceMac);
        return copyId;
    }

    private static int record(String name, String kind, int hostId, Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    private static String handleOf(int id) {
        return ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
    }

    /** The guest's address once DHCP has answered. */
    private static String addressOf(IncusClient incus, String handle, String step) {
        return Poll.value(step + ": an address of " + handle, Duration.ofMinutes(2), Duration.ofSeconds(2),
            () -> LiveIncusHost.ipv4Of(incus, handle));
    }

    private static String mac(String handle) {
        try {
            return remote.macOf(handle);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String exec(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String query(String path) {
        try {
            return remote.query(path);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String host(String... command) {
        try {
            return remote.hostCommand(command);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
