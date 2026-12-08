package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.zenit.test.support.TestAccessContexts;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.cms.InstanceAttention;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.RootDisk;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.task.ObserveInstanceDisk;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import be.elevenways.zenit.server.operation.OperationTold;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The OBSERVED-disk signal against a REAL Incus daemon: a workload with an ENFORCED root
 * quota is measured, real growth moves the number, and the growth trips the attention
 * item. Every figure comes from the daemon; the host's own CLI is the arbiter.
 *
 * AIDEV-NOTE: this exists on Incus and NOT on Docker on purpose. Incus enforces the root
 * disk through a btrfs qgroup and reports {@code disk.root.total}/{@code usage} in its
 * instance state; Docker accepts {@code --storage-opt size=2G} on overlayfs and enforces
 * nothing, so there is no ceiling to be near and no honest percentage to compute. The
 * Docker half of the contract -- that its instances are simply never measured -- is proven
 * in {@link InstanceAttentionTest} step 4 instead of by a live test that would have to
 * assert an absence against a daemon.
 *
 * Every assertion is scoped to THIS class's own instance handle, never a daemon-wide count.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class IncusDiskSignalLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String HOST = "live-incus-disk";

    private static final String IMAGE = "alpine/3.22";

    /** Small enough that a few hundred MB of writes is a large, visible fraction. */
    private static final int ROOT_DISK_GB = 2;

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;

    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();

        datasource = APP.database();

        Db.run(datasource, () -> remote.enrollThroughProduct(HOST, "hohenheim-live-disk"));
    }

    @AfterAll
    static void tearDown() {
        if (remote != null) {
            System.out.println("=== cleanup: shared objects -> "
                + remote.releaseControllerSharedObjects());
            System.out.println("=== cleanup: authorized_keys -> "
                + remote.releaseAuthorizedKeys());
            System.out.println("=== cleanup: incus trust -> " + remote.releaseTrustEntries());
        }
    }

    @Test
    void realDiskGrowthIsObservedAndTripsTheAttentionItem() {
        Db.run(datasource, () -> {
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("image", IMAGE);
            settings.put(RootDisk.SETTING, ROOT_DISK_GB);
            int id = instanceRecord("incus-disk", settings);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            InstanceService service = new InstanceService();

            try {
                // 1. Deploy with a DECLARED root quota the driver really enforces.
                InstanceStatus deployed = service.deploy(id);
                assertThat(deployed.state())
                    .as("step 1: deploy reports RUNNING").isEqualTo(ContainerState.RUNNING);
                assertThat(stored(id).get(InstanceModel.DISK_OBSERVED_AT))
                    .as("step 1: nothing has measured its disk yet").isNull();

                // 2. The sweeper measures it. The LIMIT it reads back must be the declared
                //    quota, and the usage must be a real, non-zero figure -- a driver that
                //    returned zeros would pass a weaker assertion than this.
                ObserveInstanceDisk.Observation first = ObserveInstanceDisk.observe(id);
                assertThat(first).as("step 2: the driver answered at all").isNotNull();
                assertThat(first.measured())
                    .as("step 2: and the answer was a MEASUREMENT, not a refusal").isTrue();
                assertThat(first.limitBytes())
                    .as("step 2: the enforced ceiling is the declared %s GB", ROOT_DISK_GB)
                    .isEqualTo(ROOT_DISK_GB * 1024L * 1024 * 1024);
                assertThat(first.usedBytes())
                    .as("step 2: and a real occupancy was read, below the ceiling")
                    .isPositive().isLessThan(first.limitBytes());
                assertThat((Long) stored(id).get(InstanceModel.DISK_USED_BYTES))
                    .as("step 2: the observation was stamped on the record")
                    .isEqualTo(first.usedBytes());

                // 3. A comfortable instance raises NOTHING. Without this half the item in
                //    step 5 would prove only that the collector always fires.
                assertThat(diskItems())
                    .as("step 3: a mostly-empty root disk raises no attention item")
                    .isEmpty();

                // 4. REAL GROWTH: write into the workload's own root and observe again.
                //    The number has to MOVE, and by roughly what was written -- a stale or
                //    cached figure passes step 2 and fails here.
                remote.exec(handle,
                    "dd if=/dev/zero of=/root/filler bs=1M count=1800 2>/dev/null;"
                        + " sync; echo written");
                ObserveInstanceDisk.Observation grown = ObserveInstanceDisk.observe(id);
                assertThat(grown).as("step 4: the driver answered again").isNotNull();
                assertThat(grown.usedBytes())
                    .as("step 4: the observed usage grew by roughly the 1800 MB written")
                    .isGreaterThan(first.usedBytes() + 1_500L * 1024 * 1024);

                // 5. And the growth trips the attention item -- "actual disk
                //    growth trips quota/attention", end to end. At ~90% of the
                //    ceiling it is a WARNING: worth watching, not yet broken.
                assertThat(diskItems())
                    .as("step 5: the near-full instance is now the ONE item raised, as a"
                        + " warning at roughly 90%% of its ceiling")
                    .containsExactly("warning /admin/instances/" + id + "/page/overview");

                // 6. Keep writing until the QUOTA ITSELF stops it. dd is expected to fail
                //    here -- that failure IS the enforcement, and it is why an Incus root
                //    disk has an honest percentage at all.
                remote.exec(handle,
                    "dd if=/dev/zero of=/root/filler2 bs=1M count=400 2>&1 | tail -1;"
                        + " sync; true");
                ObserveInstanceDisk.Observation full = ObserveInstanceDisk.observe(id);
                assertThat(full).as("step 6: the driver still answers on a full disk")
                    .isNotNull();
                assertThat(full.usedBytes())
                    .as("step 6: the workload could not exceed its enforced ceiling")
                    .isLessThanOrEqualTo(full.limitBytes());
                assertThat((double) full.usedBytes() / full.limitBytes())
                    .as("step 6: and it is now against that ceiling").isGreaterThan(0.95);
                assertThat(diskItems())
                    .as("step 6: which escalates the item from warning to ERROR")
                    .containsExactly("error /admin/instances/" + id + "/page/overview");

                // 7. WITHOUT CORRUPTING THE INSTANCE: it is still running and still usable
                //    after being driven into its ceiling, and freeing space is enough to
                //    recover -- a filled quota is a bounded condition, not a broken one.
                assertThat(service.liveStatus(id).state())
                    .as("step 7: the instance is still running after filling its disk")
                    .isEqualTo(ContainerState.RUNNING);
                assertThat(remote.exec(handle, "rm -f /root/filler /root/filler2; sync;"
                        + " echo still-alive"))
                    .as("step 7: and still executes commands").contains("still-alive");
                ObserveInstanceDisk.observe(id);
                assertThat(diskItems())
                    .as("step 7: once the space is freed the item clears by itself")
                    .isEmpty();
            } catch (IOException daemon) {
                throw new RuntimeException(daemon);
            } finally {
                try {
                    service.destroy(id);
                } catch (RuntimeException ignored) {
                    // best effort
                }
                remote.forceDelete(handle);
            }
        });
    }

    /**
     * (found 2026-12-07) A first root size on an existing container of a btrfs pool whose quota groups do not count:
     * Kumulus' read 0 bytes with 93 GiB in it until a manual rescan. The deploy has the pool count it again and says
     * done only once it did.
     */
    @Test
    void aFirstRootSizeOnABtrfsPoolIsCountedBeforeTheDeploySaysDone() {
        Db.run(datasource, () -> {
            String pool = "kc1-btrfs";
            String mount = PrivilegedHelper.INCUS_POOLS + "/" + pool;
            remote.enrollSshLaneThroughProduct(HOST);
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("image", IMAGE);
            settings.put(GuestStoragePool.SETTING, pool);
            int id = instanceRecord("kc1-root-count", settings);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            InstanceService service = new InstanceService();
            try {
                remote.hostCommand("incus", "storage", "create", pool, "btrfs", "size=6GiB");

                // 1. A container without a root size on its own btrfs pool, holding 600 MB that do not compress.
                assertThat(service.deploy(id).state()).as("step 1: deployed without a size")
                    .isEqualTo(ContainerState.RUNNING);
                assertThat(remote.exec(handle, "head -c 629145600 /dev/urandom > /root/filler; sync; echo written"))
                    .as("step 1: 600 MB written").contains("written");
                service.stop(id);

                // 2. The pool's quota groups say they are inconsistent, as Kumulus' did (a quota group assigned
                //    without a rescan is how daystrom gets there).
                assertThat(remote.hostCommand("sh", "-c", HostShell.quote("M=" + mount + "; btrfs quota enable $M"
                        + " && btrfs quota rescan -w $M >/dev/null && id=$(btrfs subvolume show $M/containers/"
                        + handle + " | awk '/Subvolume ID:/{print $3}') && btrfs qgroup create 1/100 $M"
                        + " && btrfs qgroup assign --no-rescan 0/$id 1/100 $M; btrfs qgroup show $M 2>&1 | head -2")))
                    .as("step 2: the pool does not count").contains("inconsistent");

                // 3. THE ASSERTION (fourth review of 2026-12-08): a first size saved while the pool does not count is
                //    written at once on the stopped container, unjudged as origin wrote it, and the save says the limit
                //    was not verified; the limit is on the pool. Counted (by hand: the deploy counts only a root that
                //    reads nothing), its deploy runs it.
                Row row = Models.get(InstanceModel.class).findById(id);
                Map<String, Object> sized = new LinkedHashMap<>(settings);
                sized.put(RootDisk.SETTING, 3);
                row.set(InstanceModel.SETTINGS, sized);
                List<String> said = OperationTold.around(() -> {
                    Models.get(InstanceModel.class).save(row);
                    return null;
                }).told().stream().map(HohenheimViolations::textOf).toList();
                System.out.println("=== step 3 said: " + said);
                assertThat(said).as("step 3: the save says the limit was not verified")
                    .contains("This app's root disk was given 3 GB, and as the pool " + pool + " could not be read,"
                        + " that the limit holds what the root holds was not verified.");
                assertThat(RootDisk.declaredGb(InstanceModel.settingsOf(stored(id)))).as("step 3: stored")
                    .isEqualTo(3);
                assertThat(remote.hostCommand("incus", "config", "device", "get", handle, "root", "size").trim())
                    .as("step 3: on Incus at the save").isEqualTo("3GiB");
                assertThat(remote.rootLimitOnPool(handle, pool, "step 3 after the save"))
                    .as("step 3: held on the pool at the save")
                    .isEqualTo("3221225472");
                remote.hostCommand("sh", "-c", HostShell.quote("btrfs quota rescan -w " + mount + " >/dev/null"));
                assertThat(service.deploy(id).state()).as("step 3: deployed with its first size")
                    .isEqualTo(ContainerState.RUNNING);
                assertThat(remote.hostCommand("sh", "-c", HostShell.quote("btrfs qgroup show " + mount
                        + " 2>&1 | head -2; btrfs quota rescan -s " + mount)))
                    .as("step 3: the pool counts, and no count runs any more")
                    .doesNotContain("inconsistent").contains("no rescan operation in progress");
                Matcher used = Pattern.compile("\"used\":\\s*(\\d+)").matcher(remote.query("/1.0/storage-pools/"
                    + pool + "/volumes/container/" + handle + "/state"));
                assertThat(used.find()).as("step 3: the root reads a figure").isTrue();
                assertThat(Long.parseLong(used.group(1))).as("step 3: what it holds")
                    .isGreaterThan(600L * 1000 * 1000);

                // 4. Its read says inside the app df shows the whole pool, not this limit.
                assertThat(IncusPools.rootDiskLines(List.of(stored(id)), TestAccessContexts.allAllowedReading(
                        LocaleChain.ofTags("en"), ShippedCatalogs.shared()))
                    .get(String.valueOf(id)).value())
                    .as("step 4: the root disk read says what df shows")
                    .isEqualTo("Limited to 3 GB. Inside the app, df shows the whole pool, not this limit; the limit"
                        + " counts the compressed bytes the disk takes on the pool.");
            } catch (IOException daemon) {
                throw new RuntimeException(daemon);
            } finally {
                try {
                    service.destroy(id);
                } catch (RuntimeException ignored) {
                    // best effort
                }
                remote.forceDelete(handle);
                try {
                    remote.hostCommand("incus", "storage", "delete", pool);
                } catch (IOException ignored) {
                    // best effort; the next run's create says so
                }
            }
        });
    }

    /**
     * (G2, G2b 2026-12-08) A container's root limit given, raised and lowered by a save, read on the btrfs pool itself
     * with {@code btrfs qgroup show} after each change: a first size below what the root holds is refused, a running
     * raise lands, a lowering below use is refused, a STOPPED lowering is on the pool when the save returns, and a pool
     * that lost the limit while Incus kept its config is repaired by the next change.
     */
    @Test
    void aContainersRootLimitIsJudgedAndHeldOnThePoolAtEverySave() {
        Db.run(datasource, () -> {
            remote.enrollSshLaneThroughProduct(HOST);
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("image", IMAGE);
            settings.put("memory_limit_mb", 256);
            int id = instanceRecord("g2-root-live", settings);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            InstanceService service = new InstanceService();
            try {
                // 1. A running container with NO size, holding 700 MB that do not compress: a first size of 1 GiB
                //    is below what it holds and its room, refused in words; the record and the pool keep none.
                assertThat(service.deploy(id).state()).as("step 1: running").isEqualTo(ContainerState.RUNNING);
                // A root with no size is the default profile's device, which Incus does not give per instance.
                String pool = remote.hostCommand("incus", "profile", "device", "get", "default", "root", "pool").trim();
                String mount = PrivilegedHelper.INCUS_POOLS + "/" + pool;
                assertThat(remote.exec(handle, "head -c 734003200 /dev/urandom > /root/filler; sync; echo written"))
                    .as("step 1: 700 MB written").contains("written");
                remote.hostCommand("sh", "-c", HostShell.quote("btrfs filesystem sync " + mount));
                assertThat(remote.rootLimitOnPool(handle, pool, "step 1 before")).as("step 1: no limit on the pool")
                    .isEqualTo("none");
                String pid = remote.exec(handle, "sleep 900 >/dev/null 2>&1 & echo $!").trim();
                Throwable first = catchThrowable(() -> saveRoot(id, settings, 1));
                System.out.println("=== step 1 refusal: " + first);
                assertThat(first).as("step 1: THE ASSERTION, a first size below its use refused")
                    .isInstanceOf(Violations.class);
                assertThat(((Violations) first).all().get(0).message().key()).as("step 1: in its words")
                    .isEqualTo("root_disk_below_use");
                assertThat(RootDisk.declaredGb(InstanceModel.settingsOf(stored(id))))
                    .as("step 1: the record keeps none")
                    .isNull();
                assertThat(remote.rootLimitOnPool(handle, pool, "step 1 after the refusal"))
                    .as("step 1: the pool keeps none")
                    .isEqualTo("none");

                // 2. A first size above it, saved while it runs, is on the pool when the save returns, and the guest
                //    kept running (its process lives).
                saveRoot(id, settings, 2);
                assertThat(remote.rootLimitOnPool(handle, pool, "step 2 after the first size"))
                    .as("step 2: 2 GiB on the pool")
                    .isEqualTo("2147483648");
                assertThat(remote.exec(handle, "kill -0 " + pid + " && echo alive")).as("step 2: never restarted")
                    .contains("alive");

                // 3. A lowering to 1 GiB is below what it holds: refused in words, the record and the pool keep 2 GiB.
                Throwable below = catchThrowable(() -> saveRoot(id, settings, 1));
                System.out.println("=== step 3 refusal: " + below);
                assertThat(below).as("step 3: THE ASSERTION, refused below its use").isInstanceOf(Violations.class);
                assertThat(((Violations) below).all().get(0).message().key()).as("step 3: in its words")
                    .isEqualTo("root_disk_below_use");
                assertThat(RootDisk.declaredGb(InstanceModel.settingsOf(stored(id)))).as("step 3: the record keeps 2")
                    .isEqualTo(2);
                assertThat(remote.rootLimitOnPool(handle, pool, "step 3 after the refusal"))
                    .as("step 3: the pool keeps 2 GiB")
                    .isEqualTo("2147483648");

                // 4. Freed and STOPPED, the lowering is on Incus and on the pool when the save returns, before any
                //    deploy; its deploy then runs it at that size.
                remote.exec(handle, "rm -f /root/filler; sync; echo freed");
                remote.hostCommand("sh", "-c", HostShell.quote("btrfs filesystem sync " + mount));
                service.stop(id);
                saveRoot(id, settings, 1);
                assertThat(remote.rootLimitOnPool(handle, pool, "step 4 after the stopped lowering"))
                    .as("step 4: THE ASSERTION, 1 GiB on the pool at the save").isEqualTo("1073741824");
                assertThat(remote.hostCommand("incus", "config", "device", "get", handle, "root", "size").trim())
                    .as("step 4: and on Incus").isEqualTo("1GiB");
                assertThat(service.deploy(id).state()).as("step 4: its deploy runs it")
                    .isEqualTo(ContainerState.RUNNING);
                assertThat(remote.rootLimitOnPool(handle, pool, "step 4 after the deploy")).as("step 4: still 1 GiB")
                    .isEqualTo("1073741824");

                // 5. The pool loses the limit while Incus keeps its config (here: Incus set to 2 GiB by hand, then
                //    the quota group's limit cleared); saving 2 GiB writes what Incus already holds, which alone
                //    would change nothing, and the change repairs it.
                remote.hostCommand("incus", "config", "device", "set", handle, "root", "size=2GiB");
                remote.hostCommand("sh", "-c", HostShell.quote("M=" + mount
                    + "; id=$(btrfs subvolume show $M/containers/" + handle + " | awk '/Subvolume ID:/{print $3}');"
                    + " btrfs qgroup limit none 0/$id $M"));
                assertThat(remote.rootLimitOnPool(handle, pool, "step 5 after the limit was lost")).as("step 5: none")
                    .isEqualTo("none");
                saveRoot(id, settings, 2);
                assertThat(remote.rootLimitOnPool(handle, pool, "step 5 after the change"))
                    .as("step 5: THE ASSERTION, repaired")
                    .isEqualTo("2147483648");

                // 6. (third review) A deploy never lowers a root: Incus holding more than the record (as a save
                //    interrupted between its write and its read-back leaves it; here set by hand) is kept by the
                //    stopped container's deploy, which says it, the pool's limit as it was.
                service.stop(id);
                remote.hostCommand("incus", "config", "device", "set", handle, "root", "size=3GiB");
                String heldLimit = remote.rootLimitOnPool(handle, pool, "step 6 before the deploy");
                assertThat(service.deploy(id).state()).as("step 6: its deploy runs it")
                    .isEqualTo(ContainerState.RUNNING);
                assertThat(List.of(remote.hostCommand("incus", "config", "device", "get", handle, "root", "size")
                            .trim(),
                        remote.rootLimitOnPool(handle, pool, "step 6 after the deploy")))
                    .as("step 6: THE ASSERTION, the larger size kept on Incus and on the pool")
                    .containsExactly("3GiB", heldLimit);
            } catch (IOException daemon) {
                throw new RuntimeException(daemon);
            } finally {
                try {
                    service.destroy(id);
                } catch (RuntimeException ignored) {
                    // best effort
                }
                remote.forceDelete(handle);
            }
        });
    }

    /** Saves the root size through the model, as the panel and the assistant's tools write it. */
    private static void saveRoot(int id, Map<String, Object> settings, int rootGb) {
        Map<String, Object> sized = new LinkedHashMap<>(InstanceModel.settingsOf(stored(id)));
        sized.putAll(settings);
        sized.put(RootDisk.SETTING, rootGb);
        Row row = stored(id);
        row.set(InstanceModel.SETTINGS, sized);
        Models.get(InstanceModel.class).save(row);
    }

    /** The disk attention items as "severity url"; scoped by the caller's own ids. */
    private static List<String> diskItems() {
        List<AttentionItem> items = new ArrayList<>();
        InstanceAttention.instancesLowOnDisk(items);
        List<String> rendered = new ArrayList<>();
        for (AttentionItem item : items) {
            rendered.add(item.severity().key() + " " + targetUrl(item));
        }
        return rendered;
    }

    private static Row stored(int id) {
        return Models.get(InstanceModel.class).findById(id);
    }

    private static int instanceRecord(String name, Map<String, Object> settings) {
        Row host = Models.get(HostModel.class).findByName(HOST);
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:system_container");
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, host.get(HostModel.ID));
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /**
     * The item's destination as a path, blank when it has none -- the contract the
     * removed {@code AttentionItem.url()} had, kept so this projection still pins URL
     * LITERALS rather than rebuilding them from the same builder the code uses.
     */
    private static String targetUrl(AttentionItem item) {
        return item.target() == null ? "" : item.target().toUrl();
    }
}
