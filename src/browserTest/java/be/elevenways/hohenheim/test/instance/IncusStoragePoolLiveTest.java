package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.cms.InstanceParts;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.cms.server.panel.PartsWrites;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.setting.ContentLocales;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A guest on the storage pool its operator names, on the REAL remote Incus daemon: the server's read lists the pools
 * the daemon holds with their room, a pool made with plain Incus tooling shows up at the next read, a system container
 * is made on it, and a pool without room, an unknown pool and a changed pool are refused in words.
 *
 * AIDEV-NOTE: the test's pool is a dir pool of its own (pxd-pool), made and deleted here; nothing else on the daemon
 * is touched. A dir pool enforces no root size, which is why step 4 asks the placement gate, the refusal a create
 * meets before the daemon is asked.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class IncusStoragePoolLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    // Unique across live classes: the product's authorized_keys comment is hohenheim-<name>.
    private static final String HOST = "live-incus-storage-pool";

    private static final String POOL = "pxd-pool";
    private static final String SYSTEM_CONTAINER = "hohenheim:system_container";

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();
        datasource = APP.database();
        Db.run(datasource, () -> {
            remote.enrollThroughProduct(HOST, "hohenheim-live-storage-pool");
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
    void aGuestIsMadeOnThePoolItsOperatorNamesAndTheRoomIsJudgedFirst() {
        Db.run(datasource, () -> {
            Row host = Models.get(HostModel.class).findByName(HOST);
            String hostKey = String.valueOf((Object) host.get(HostModel.ID));
            HostPreflight.runAndStore(HOST);
            InstanceService service = new InstanceService();
            AccessContext operator = TenantConduits.operator();
            Integer id = null;
            String handle = null;
            try {
                // 1. The server's read lists the daemon's pools with their driver and room, the default one said so.
                List<RecordReadLines.Line> before = IncusPools.readLines(List.of(hostKey), operator).get(hostKey);
                System.out.println("=== the server's pools before: " + before);
                assertThat(before).as("step 1: the default pool, with its room")
                    .anySatisfy(line -> assertThat(line.value()).contains("the default pool").contains("free of"));
                assertThat(before).as("step 1: no test pool yet")
                    .noneSatisfy(line -> assertThat(line.name()).isEqualTo(IncusPools.READ_LINE + POOL));

                // 2. A pool made with plain Incus tooling is in the next read, with no restart of anything.
                remote.hostCommand("incus", "storage", "create", POOL, "dir");
                List<RecordReadLines.Line> after = IncusPools.readLines(List.of(hostKey), operator).get(hostKey);
                System.out.println("=== the server's pools after: " + after);
                assertThat(after).as("step 2: the new pool, read live").anySatisfy(line -> {
                    assertThat(line.name()).isEqualTo(IncusPools.READ_LINE + POOL);
                    assertThat(line.value()).contains("Incus dir pool").contains("free of");
                });

                // 3. A system container naming that pool is made on it: its root disk is the pool's volume, and the
                //    app's read says the pool.
                id = containerRecord(host.get(HostModel.ID), POOL);
                handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
                service.deploy(id);
                assertThat(remote.hostCommand("incus", "config", "device", "get", handle, "root", "pool"))
                    .as("step 3: the root disk on the named pool").isEqualTo(POOL);
                assertThat(remote.hostCommand("incus", "storage", "volume", "list", POOL, "--format", "csv",
                    "--columns", "tn")).as("step 3: the container's volume in that pool").contains(handle);
                Row made = Models.get(InstanceModel.class).findById(id);
                assertThat(IncusPools.guestLines(List.of(made), operator).get(String.valueOf(id)).value())
                    .as("step 3: the app's read says its pool").isEqualTo(POOL);

                // 4. A root disk larger than the pool's free room is refused in words at placement, before the daemon
                //    is asked; nothing new is on the daemon.
                InstanceKindHandler kind = InstanceKinds.getHandler(SYSTEM_CONTAINER);
                Map<String, Object> huge = settings(POOL);
                huge.put("root_disk_gb", 1_000_000);
                Throwable full = catchThrowable(() -> kind.requirePlaceableOn(HOST, huge, false));
                System.out.println("=== no room: " + wordsOf(full));
                assertThat(keyOf(full)).as("step 4: refused for room").isEqualTo("storage_pool_no_room");
                assertThat(wordsOf(full)).as("step 4: naming the pool and the server").contains(POOL).contains(HOST);

                // 5. A pool the daemon does not hold is refused naming the pools it does.
                Throwable unknown = catchThrowable(() -> kind.requirePlaceableOn(HOST, settings("pxd-nosuch"), false));
                System.out.println("=== unknown pool: " + wordsOf(unknown));
                assertThat(keyOf(unknown)).as("step 5: refused as unknown").isEqualTo("storage_pool_unknown");
                assertThat(wordsOf(unknown)).as("step 5: naming the pools there are").contains(POOL);

                // 6. Moving the made guest to another pool is not offered: a changed pool is refused at the write.
                int guest = id;
                Throwable moved = catchThrowable(() -> save(guest, Map.of(GuestStoragePool.SETTING, "default")));
                System.out.println("=== changed pool: " + wordsOf(moved));
                assertThat(keyOf(moved)).as("step 6: the pool is kept").isEqualTo("storage_pool_kept");

                // 7. Destroy takes its volume off the pool.
                service.destroy(id);
                assertThat(remote.hostCommand("incus", "storage", "volume", "list", POOL, "--format", "csv",
                    "--columns", "tn")).as("step 7: the pool is empty again").doesNotContain(handle);
            } catch (IOException e) {
                throw new RuntimeException(e);
            } finally {
                if (handle != null) {
                    remote.forceDelete(handle);
                }
                try {
                    remote.hostCommand("incus", "storage", "delete", POOL);
                } catch (IOException gone) {
                    System.out.println("=== cleanup: pool " + POOL + " -> " + gone.getMessage());
                }
            }
        });
    }

    private static Map<String, Object> settings(String pool) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "alpine/3.22");
        settings.put("memory_limit_mb", 256);
        settings.put("cpu_limit", 1.0);
        settings.put(GuestStoragePool.SETTING, pool);
        return settings;
    }

    private static int containerRecord(int hostId, String pool) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "storage-pool-live");
        row.set(InstanceModel.KIND, SYSTEM_CONTAINER);
        row.set(InstanceModel.SETTINGS, settings(pool));
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** The settings saved as the admin form saves them, in one transaction. */
    private static void save(int id, Map<String, Object> changed) {
        Row stored = Models.get(InstanceModel.class).findById(id);
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(stored));
        settings.putAll(changed);
        Models.get(InstanceModel.class).getResolvedDatasource().withTransaction(transaction ->
            PartsWrites.updateRow(InstanceParts.admin(), stored, Map.of(InstanceModel.SETTINGS.getName(), settings),
                AccessContext.anonymous()));
    }

    private static String keyOf(Throwable thrown) {
        assertThat(thrown).as("refused with Violations").isInstanceOf(Violations.class);
        return ((Violations) thrown).all().get(0).message().key();
    }

    private static String wordsOf(Throwable thrown) {
        return thrown instanceof Violations refused
            ? ContentLocales.forSender(refused.all().get(0).message(), null) : String.valueOf(thrown);
    }
}
