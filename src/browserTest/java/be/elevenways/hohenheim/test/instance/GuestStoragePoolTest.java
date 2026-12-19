package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstancePlacement;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.GuestSwap;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.setting.ContentLocales;
import be.elevenways.zenit.common.validation.Violations;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A guest's disks on the storage pool it names, daemon-free: the pools read from the daemon with their room, the root
 * disk and the data disks made on the named pool, an unknown pool or one without room for every disk still to make
 * refused in words before the daemon is asked to make anything, a page's read of the pools held to a short deadline,
 * a copy's data disk asked of its source's pool and taken back when the copy fails part-way, a call the daemon refuses
 * while its own operation holds the instance asked again within its budget, and the write's rules for the setting.
 * The real daemon's half is IncusStoragePoolLiveTest.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class GuestStoragePoolTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "guest-pool-";

    private static final long GIB = 1024L * 1024 * 1024;

    @Test
    void aGuestsDisksGoToThePoolItNamesAndARefusalComesFirst() throws Exception {
        FakeIncusTransport daemon = new FakeIncusTransport();
        IncusClient client = new IncusClient(daemon);
        IncusInstanceRuntime incus = new IncusInstanceRuntime(client, Egress.OPEN, IncusWorkloadType.VIRTUAL_MACHINE,
            null);

        // 1. The pools are the daemon's, each with its driver and room, read when asked: nothing is typed twice.
        daemon.secondPoolUsedBytes = 10 * GIB;
        assertThat(IncusPools.of(client)).as("step 1: both pools, as the daemon reports them").containsExactly(
            new IncusPools.Pool("default-pool", "zfs", "Created", new DiskSpace(100 * GIB, 100 * GIB)),
            new IncusPools.Pool(FakeIncusTransport.SECOND_POOL, "btrfs", "Created", new DiskSpace(50 * GIB, 40 * GIB)));

        // 2. A guest naming the second pool is made with its root disk there, sized as declared, in the create body
        //    itself: the volume never exists on the default pool first.
        incus.create(spec("pool-vm", FakeIncusTransport.SECOND_POOL, 20));
        assertThat(rootOf(daemon)).as("step 2: the root disk on the named pool")
            .containsEntry("pool", FakeIncusTransport.SECOND_POOL).containsEntry("size", "20GiB");

        // 3. Its extra disk goes to the same pool, and none to the default one.
        incus.ensureDisk(spec("pool-vm", FakeIncusTransport.SECOND_POOL, 20), "data", 5);
        assertThat(daemon.secondPoolVolumes).as("step 3: the data disk's volume on the named pool").hasSize(1);
        assertThat(daemon.customVolumes).as("step 3: and nothing on the default pool").isEmpty();

        // 4. A pool the daemon does not hold is refused naming the pools it does, and nothing is made.
        int made = daemon.instances.size();
        Throwable unknown = catchThrowable(() -> incus.create(spec("pool-missing", "nvme", null)));
        assertThat(keyOf(unknown)).as("step 4: refused as an unknown pool").isEqualTo("storage_pool_unknown");
        assertThat(wordsOf(unknown)).as("step 4: naming the pool and the pools there are")
            .contains("nvme").contains("default-pool, " + FakeIncusTransport.SECOND_POOL);
        assertThat(daemon.instances).as("step 4: nothing made").hasSize(made);

        // 5. A root disk larger than the pool's free room is refused in words before the daemon is asked: 40 GiB free
        //    of 50, and 41 asked.
        Throwable full = catchThrowable(() -> incus.create(spec("pool-full", FakeIncusTransport.SECOND_POOL, 41)));
        assertThat(keyOf(full)).as("step 5: refused for room").isEqualTo("storage_pool_no_room");
        assertThat(wordsOf(full)).as("step 5: naming the pool").contains(FakeIncusTransport.SECOND_POOL);
        assertThat(daemon.instances).as("step 5: nothing made").hasSize(made);

        // 6. A guest that names no pool and no size keeps today's default: no root device of its own, so the
        //    default profile's pool and the image's size stand.
        incus.create(spec("pool-default", null, null));
        assertThat(daemon.lastCreateBody.get("devices")).as("step 6: no root override")
            .asInstanceOf(InstanceOfAssertFactories.MAP).doesNotContainKey("root");

        // 7. The data disks a guest holds count toward the room asked of its pool, beside its root disk: 10 GiB root
        //    and a 100 GiB data disk on a pool with 40 GiB free are refused before the daemon is asked, naming the
        //    whole 110 GiB.
        made = daemon.instances.size();
        InstanceSpec withData = spec("pool-data", FakeIncusTransport.SECOND_POOL, 10)
            .withDataDisksGb(Map.of("data", 100));
        Throwable data = catchThrowable(() -> incus.create(withData));
        assertThat(keyOf(data)).as("step 7: refused for room").isEqualTo("storage_pool_no_room");
        assertThat(((Violations) data).all().get(0).message().args().get("need")).as("step 7: root and data disk")
            .isEqualTo(110 * GIB);
        assertThat(daemon.instances).as("step 7: nothing made").hasSize(made);
        // The same guest with a data disk that fits is made.
        incus.create(spec("pool-data", FakeIncusTransport.SECOND_POOL, 10).withDataDisksGb(Map.of("data", 20)));
        assertThat(daemon.instances).as("step 7: made when its disks fit").hasSize(made + 1);

        // 8. A data disk added later asks its pool for its whole size before its volume is made: 45 GiB of 40 free.
        int volumes = daemon.secondPoolVolumes.size();
        Throwable disk = catchThrowable(() -> incus.ensureDisk(spec("pool-vm", FakeIncusTransport.SECOND_POOL, 20),
            "big", 45));
        assertThat(keyOf(disk)).as("step 8: the new disk refused for room").isEqualTo("storage_pool_no_room");
        assertThat(daemon.secondPoolVolumes).as("step 8: no volume made").hasSize(volumes);

        // 9. A page's read of the pools holds every request to its own short deadline, never the client's 30 s.
        daemon.longestTimeoutMs = 0;
        IncusPools.of(client.capped(3_000));
        assertThat(daemon.longestTimeoutMs).as("step 9: each read held to the short deadline").isEqualTo(3_000L);
        assertThat(catchThrowable(() -> client.capped(3_000).importInstance(Path.of("x.tar"), "never", Map.of(),
            null))).as("step 9: a capped client only reads").isInstanceOf(IOException.class);

        // 10. A copy of the guest asks its data disk's copy of the pool the disk is on, noting that volume before it
        //     asks; the daemon fails the copy part-way, its volume made, and taking back what the copy noted leaves no
        //     volume and no instance of it.
        Map<String, Map<String, Object>> volumesBefore = Map.copyOf(daemon.secondPoolVolumes);
        daemon.failNextVolumeCopy = true;
        Noted noted = new Noted();
        Throwable copy = catchThrowable(() -> incus.copyFrom(spec("pool-vm", FakeIncusTransport.SECOND_POOL, 20),
            spec("pool-copy", FakeIncusTransport.SECOND_POOL, 20), false, noted));
        incus.takeBack(noted.workload, noted.volumes);
        assertThat(List.of(copy instanceof IncusClient.ApiException, daemon.volumeCopies.size(),
                daemon.volumeCopies.get(0).startsWith(FakeIncusTransport.SECOND_POOL + ": "), noted.volumes.size(),
                Map.copyOf(daemon.secondPoolVolumes).keySet(), daemon.instances.containsKey("pool-copy")))
            .as("step 10: THE ASSERTION, refused, asked once of the source's pool, nothing of the copy left (%s)", copy)
            .containsExactly(true, 1, true, 1, volumesBefore.keySet(), false);

        // 10b. An instance or a volume that holds one of the copy's names before it refuses the copy naming it, nothing
        //      is noted, and the take-back leaves it as it was: a copy removes only what it made (R2, R3).
        Map<String, Object> strangerInstance = new LinkedHashMap<>(daemon.instances.get("pool-vm"));
        daemon.instances.put("pool-stranger", strangerInstance);
        String heldVolume = IncusInstanceRuntime.volumeNameOf(spec("pool-copy-2", FakeIncusTransport.SECOND_POOL,
            20), "data");
        Map<String, Object> strangerVolume = new LinkedHashMap<>(Map.of("name", heldVolume, "config", Map.of()));
        daemon.secondPoolVolumes.put(heldVolume, strangerVolume);
        for (String target : List.of("pool-stranger", "pool-copy-2")) {
            Noted refusedNotes = new Noted();
            Throwable refused = catchThrowable(() -> incus.copyFrom(spec("pool-vm", FakeIncusTransport.SECOND_POOL,
                20), spec(target, FakeIncusTransport.SECOND_POOL, 20), false, refusedNotes));
            incus.takeBack(refusedNotes.workload, refusedNotes.volumes);
            String named = "pool-stranger".equals(target) ? "'pool-stranger' already exists"
                : heldVolume + "' already exists";
            assertThat(List.of(String.valueOf(refused == null ? null : refused.getMessage()).contains(named),
                    String.valueOf(refusedNotes.workload), refusedNotes.volumes.size(),
                    daemon.instances.get("pool-stranger") == strangerInstance,
                    daemon.secondPoolVolumes.get(heldVolume) == strangerVolume,
                    daemon.instances.containsKey("pool-copy-2")))
                .as("step 10b (%s): THE ASSERTION, refused naming it, nothing noted, the holder untouched (%s)",
                    target, refused)
                .containsExactly(true, "null", 0, true, true, false);
        }
        daemon.instances.remove("pool-stranger");
        daemon.secondPoolVolumes.remove(heldVolume);

        // 10c. Another takes the copy's name between its look and its request: the daemon answers "already exists"
        //      at once, as Incus 7.3 does, so the copy made no instance, its note is withdrawn, and the take-back
        //      removes the data disk the copy made and leaves the other's instance as it is.
        Map<String, Object> racer = new LinkedHashMap<>(Map.of("name", "pool-raced", "config", Map.of()));
        daemon.takesNextCreateName = racer;
        Noted racedNotes = new Noted();
        Map<String, Map<String, Object>> volumesBeforeRace = Map.copyOf(daemon.secondPoolVolumes);
        Throwable raced = catchThrowable(() -> incus.copyFrom(spec("pool-vm", FakeIncusTransport.SECOND_POOL, 20),
            spec("pool-raced", FakeIncusTransport.SECOND_POOL, 20), false, racedNotes));
        incus.takeBack(racedNotes.workload, racedNotes.volumes);
        assertThat(List.of(raced instanceof IncusClient.ApiException refused && refused.isAlreadyExists(),
                String.valueOf(racedNotes.workload), racedNotes.volumes.size(),
                daemon.instances.get("pool-raced") == racer, Map.copyOf(daemon.secondPoolVolumes).keySet()))
            .as("step 10c: THE ASSERTION, refused as already existing, its note withdrawn, the racer untouched, the"
                + " copy's disk gone (%s)", raced)
            .containsExactly(true, "null", 1, true, volumesBeforeRace.keySet());
        daemon.instances.remove("pool-raced");

        // 11. A snapshot restore the daemon refuses twice as busy with its own operation is asked again and taken;
        //     one still refused when its budget has passed is the refusal itself.
        daemon.busyRestores = 2;
        client.whenIdle(Duration.ofSeconds(30), () -> client.restoreSnapshot("pool-vm", "way-back"));
        assertThat(List.of(daemon.busyRestores, daemon.restoresTaken))
            .as("step 11: refused twice, then taken once").containsExactly(0, List.of("pool-vm@way-back"));
        daemon.busyRestores = Integer.MAX_VALUE;
        Throwable busy = catchThrowable(() -> client.whenIdle(Duration.ofMillis(600),
            () -> client.restoreSnapshot("pool-vm", "way-back")));
        assertThat(busy).as("step 11: past its budget the busy refusal is the answer")
            .isInstanceOfSatisfying(IncusClient.ApiException.class, refused -> assertThat(refused.isBusy()).isTrue());
        assertThat(daemon.restoresTaken).as("step 11: and nothing more was restored").hasSize(1);

        // 12. An in-place restore lands its export as a stand-in at "<handle>-restoring" only under names nothing
        //     holds: an instance there it did not note is a stranger, which refuses the restore naming it before
        //     anything is made, nothing is noted, and neither the replace nor putting the way back removes it.
        Map<String, Object> strangerStandIn = new LinkedHashMap<>(daemon.instances.get("pool-vm"));
        daemon.instances.put("pool-vm-restoring", strangerStandIn);
        Noted standInNotes = new Noted();
        Throwable replaced = catchThrowable(() -> incus.replaceFromBackup(spec("pool-vm",
            FakeIncusTransport.SECOND_POOL, 20), Path.of("never-read.tar"), Map.of(), false, standInNotes,
            GuestSwap.Way.REFRESH));
        incus.returnTo(spec("pool-vm", FakeIncusTransport.SECOND_POOL, 20), "never-kept");
        assertThat(List.of(String.valueOf(replaced == null ? null : replaced.getMessage())
                    .contains("'pool-vm-restoring' already exists"), String.valueOf(standInNotes.workload),
                standInNotes.volumes.size(), daemon.instances.get("pool-vm-restoring") == strangerStandIn))
            .as("step 12: THE ASSERTION, refused naming it, nothing noted, the stranger untouched (%s)", replaced)
            .containsExactly(true, "null", 0, true);
        daemon.instances.remove("pool-vm-restoring");
    }

    @Test
    void theWriteKeepsAPoolOnlyAnOperatorChoseAndOnlyWhereItMeansSomething() {
        Model instances = Models.get(InstanceModel.class);
        Row adminUser = Models.get(UserModel.class).find()
            .where(UserModel.EMAIL.eq("test@hohenheim.local")).first();
        UserPrincipal admin = new UserPrincipal(adminUser.get(UserModel.ID), "Test Admin");
        UUID tenantId = ApiSupport.user("pool-tenant@hohenheim.local", "Pool Tenant");
        UserPrincipal tenant = new UserPrincipal(tenantId, "Pool Tenant");
        try {
            // 1. A tenant's create naming a pool is refused on the setting: choosing a server's disks is host power.
            Throwable chosen = catchThrowable(() -> TenantConduits.as(tenant, () -> instances.save(
                machine("tenant", SystemContainerKind.ID.toString(), FakeIncusTransport.SECOND_POOL))));
            assertThat(violationKeys(chosen)).as("step 1: only an operator chooses the pool")
                .contains("settings." + GuestStoragePool.SETTING + "=storage_pool_operator");

            // 2. An operator's machine naming a pool is written, and a write repeating the same pool passes.
            TenantConduits.as(admin, () -> instances.save(
                machine("pooled", SystemContainerKind.ID.toString(), FakeIncusTransport.SECOND_POOL)));
            Row pooled = instances.find().where(InstanceModel.NAME.eq(PREFIX + "pooled")).first();
            assertThat(GuestStoragePool.declaredIn(InstanceModel.settingsOf(pooled))).as("step 2: written")
                .isEqualTo(FakeIncusTransport.SECOND_POOL);
            assertThat(catchThrowable(() -> TenantConduits.as(admin, () -> instances.save(
                withPool(pooled, FakeIncusTransport.SECOND_POOL))))).as("step 2: the same pool again passes").isNull();

            // 3. The kept rule: changing the pool of a made machine is refused, and so is clearing it.
            for (String changed : new String[] {"default-pool", ""}) {
                Row stored = instances.find().where(InstanceModel.NAME.eq(PREFIX + "pooled")).first();
                assertThat(violationKeys(catchThrowable(() -> TenantConduits.as(admin, () -> instances.save(
                        withPool(stored, changed))))))
                    .as("step 3: '%s' instead is refused", changed)
                    .contains("settings." + GuestStoragePool.SETTING + "=storage_pool_kept");
            }

            // 4. A machine made without a pool: clearing the empty setting passes, naming one later is refused.
            TenantConduits.as(admin, () -> instances.save(machine("plain", SystemContainerKind.ID.toString(), null)));
            Row plain = instances.find().where(InstanceModel.NAME.eq(PREFIX + "plain")).first();
            assertThat(catchThrowable(() -> TenantConduits.as(admin, () -> instances.save(withPool(plain, "")))))
                .as("step 4: clearing an empty pool passes").isNull();
            Row cleared = instances.find().where(InstanceModel.NAME.eq(PREFIX + "plain")).first();
            assertThat(violationKeys(catchThrowable(() -> TenantConduits.as(admin, () -> instances.save(
                    withPool(cleared, FakeIncusTransport.SECOND_POOL))))))
                .as("step 4: naming a pool later is refused")
                .contains("settings." + GuestStoragePool.SETTING + "=storage_pool_kept");

            // 5. A kind whose runtime has no pools (a Docker container) is refused a pool at the write, in words.
            assertThat(violationKeys(catchThrowable(() -> TenantConduits.as(admin, () -> instances.save(
                    machine("docker", DockerContainerKind.ID.toString(), FakeIncusTransport.SECOND_POOL))))))
                .as("step 5: a Docker container has no pool to choose")
                .contains("settings." + GuestStoragePool.SETTING + "=storage_pool_kind");

            // 6. A guest arriving on another server that cannot be asked keeps its pool and says nothing: nothing is
            //    cleared on a guess, and the kind gate then refuses in words that the server could not be asked.
            int silent = HostFixtures.admittedIncusHost(PREFIX + "silent");
            Map<String, Object> settings = Map.of(GuestStoragePool.SETTING, FakeIncusTransport.SECOND_POOL);
            InstancePlacement.Arrival arrival = InstancePlacement.poolOnArrival(silent, null, settings);
            assertThat(arrival.settings()).as("step 6: the pool is kept").isEqualTo(settings);
            assertThat(arrival.told()).as("step 6: nothing said").isNull();
            Models.get(HostModel.class).delete(silent);
        } finally {
            for (Row row : instances.find().withTrashed().where(InstanceModel.NAME.startsWith(PREFIX)).all()) {
                HardDeletes.byId(instances, row.get(InstanceModel.ID));
            }
        }
    }

    private static Row machine(String name, String kind, String pool) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, PREFIX + name);
        row.set(InstanceModel.KIND, kind);
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "debian/12");
        if (pool != null) {
            settings.put(GuestStoragePool.SETTING, pool);
        }
        row.set(InstanceModel.SETTINGS, settings);
        return row;
    }

    private static Row withPool(Row stored, String pool) {
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(stored));
        settings.put(GuestStoragePool.SETTING, pool);
        stored.set(InstanceModel.SETTINGS, settings);
        return stored;
    }

    private static String violationKeys(Throwable thrown) {
        assertThat(thrown).isInstanceOf(Violations.class);
        StringBuilder keys = new StringBuilder();
        for (var violation : ((Violations) thrown).all()) {
            keys.append(violation.fieldName()).append('=').append(violation.message().key()).append(' ');
        }
        return keys.toString();
    }

    private static InstanceSpec spec(String handle, String pool, Integer rootDiskGb) {
        return InstanceSpec.builder(handle, "debian/12", ResourceLimits.none(),
                new ContainerHardening.Profile("fake", List.of()),
                OwnerLabels.of(InstanceModel.MODEL_ID, Math.abs(handle.hashCode())))
            .rootDiskGb(rootDiskGb)
            .storagePool(pool)
            .build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> rootOf(FakeIncusTransport daemon) {
        return (Map<String, Object>) ((Map<String, Object>) daemon.lastCreateBody.get("devices")).get("root");
    }

    /** Keeps what a copy notes it makes, as the controller's journal of a landing copy does. */
    private static final class Noted implements NativeSnapshotSupport.Made {
        private String workload;
        private final List<NativeSnapshotSupport.MadeVolume> volumes = new ArrayList<>();

        @Override
        public void workload(String handle) {
            this.workload = handle;
        }

        @Override
        public void volume(NativeSnapshotSupport.MadeVolume volume) {
            this.volumes.add(volume);
        }

        @Override
        public void notWorkload(String handle) {
            this.workload = null;
        }

        @Override
        public void notVolume(NativeSnapshotSupport.MadeVolume volume) {
            this.volumes.remove(volume);
        }
    }

    private static String keyOf(Throwable thrown) {
        assertThat(thrown).as("refused with Violations").isInstanceOf(Violations.class);
        return ((Violations) thrown).all().get(0).message().key();
    }

    private static String wordsOf(Throwable thrown) {
        return ContentLocales.forSender(((Violations) thrown).all().get(0).message(), null);
    }
}
