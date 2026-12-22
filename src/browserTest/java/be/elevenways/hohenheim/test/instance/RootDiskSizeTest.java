package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.GuestStoragePool;
import be.elevenways.hohenheim.server.api.ApiConduits;
import be.elevenways.hohenheim.server.cms.CmsSupport;
import be.elevenways.hohenheim.server.cms.KindSettingsWrites;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.QuotaCount;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceSnapshotModel;
import be.elevenways.hohenheim.server.incus.ControllerPresence;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceSnapshots;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.instance.RootDisk;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusRootDiskCount;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.server.runtime.RootDiskSizeSupport;
import be.elevenways.protoblast.common.thread.ExecutionContext;
import be.elevenways.protoblast.server.thread.KeyedLocks;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.thread.ThreadWaits;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;
import java.util.function.Consumer;
import java.util.stream.Stream;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.async.ForwardingProgressSink;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.server.page.ResourceWrites;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.quota.Quotas;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.test.MicrocopyText.say;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The root-disk knob, daemon-free: which tiers OFFER it, what the Incus driver puts on
 * the wire, which tiers refuse it BY NAME, and the charge into the owner disk-GB
 * bucket. The daemon-side proof that Incus really enforces the number lives in
 * {@code IncusVmLiveTest}; this class pins everything that does not need real iron.
 *
 * AIDEV-NOTE: every refusal assertion here is paired with a POSITIVE ANCHOR at the same
 * layer -- a refusal test with nothing that succeeds cannot tell "refuses the wrong
 * thing" from "refuses everything".
 */
class RootDiskSizeTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "rootdisk-";
    private static final String DISK_BUCKET = OwnerBudget.DISK_GB.bucketOf("");

    private Integer previousDiskCap;

    @AfterEach
    void cleanUp() {
        Model instances = Models.get(InstanceModel.class);
        for (Row row : instances.find().withTrashed()
                .where(InstanceModel.NAME.startsWith(PREFIX)).all()) {
            HardDeletes.byId(instances, row.get(InstanceModel.ID));
        }
        if (this.previousDiskCap != null) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER,
                this.previousDiskCap);
            this.previousDiskCap = null;
        }
    }

    @Test
    void onlyTiersThatCanEnforceARootQuotaOfferOne() throws Exception {
        // 1. The tiers whose driver really enforces a root quota DECLARE the field.
        //    Declaring it IS the capability declaration -- there is no second boolean
        //    that could disagree with it.
        assertThat(VmKind.SETTINGS_SCHEMA.getField(RootDisk.SETTING))
            .as("step 1: the Incus VM kind offers a root disk size").isNotNull();
        assertThat(SystemContainerKind.SETTINGS_SCHEMA.getField(RootDisk.SETTING))
            .as("step 1: the Incus container kind offers one too").isNotNull();

        // 2. THE POINT OF THE ITEM: the Docker tier does NOT offer a number it would
        //    ignore. Measured on daystrom 2026-08-07: docker run --storage-opt size=2G
        //    on overlayfs/ext4 exits 0 and then accepts a 2.5GB write into the root.
        assertThat(new DockerContainerKind().getSchema().getField(RootDisk.SETTING))
            .as("step 2: the Docker kind offers NO root disk size -- it could not enforce it")
            .isNull();

        // 3. The Incus VM kind carries a declared size onto the spec the driver sees.
        InstanceSpec declared = new VmKind().specFor(41, settings("alpine/3.22", 20));
        assertThat(declared.rootDiskGb())
            .as("step 3: the declared size reaches the driver").isEqualTo(20);
        InstanceSpec blank = new VmKind().specFor(41, settings("alpine/3.22", null));
        assertThat(blank.rootDiskGb())
            .as("step 3: a blank declaration inherits the image, it does not become 0")
            .isNull();

        // 4. The Incus driver puts the root device in the CREATE body -- so the
        //    workload never exists at an unquotaed size -- on the default profile's
        //    own pool, beside the isolating NIC rather than instead of it.
        FakeIncusTransport daemon = new FakeIncusTransport();
        IncusInstanceRuntime incus = new IncusInstanceRuntime(new IncusClient(daemon),
            Egress.OPEN, IncusWorkloadType.VIRTUAL_MACHINE, null);
        incus.create(spec(PREFIX + "vm", 20));
        Map<String, Object> devices = devicesOf(daemon);
        assertThat(devices).as("step 4: the NIC override is still there").containsKey("eth0");
        assertThat(devices.get("root"))
            .as("step 4: a root disk device is in the create body")
            .isInstanceOfSatisfying(Map.class, root -> {
                assertThat(root.get("type")).as("step 4: it is a disk").isEqualTo("disk");
                assertThat(root.get("path")).as("step 4: mounted at /").isEqualTo("/");
                assertThat(root.get("pool"))
                    .as("step 4: on the default profile's own pool, never a guessed name")
                    .isEqualTo("default-pool");
                assertThat(root.get("size"))
                    .as("step 4: carrying the declared size").isEqualTo("20GiB");
            });

        // 4a. The deploy of the stopped machine grows its root disk, its size alone changed: the boot priority it
        //     carries above its install media's (ensureCdrom's stamp) and its pool stay on the device, never rewritten
        //     away. A save and a deploy are the only ways a size reaches an existing workload.
        Map<String, Object> stored = daemon.instances.get(PREFIX + "vm");
        Map<String, Object> storedDevices = new LinkedHashMap<>(asMap(stored.get("devices")));
        Map<String, Object> stamped = new LinkedHashMap<>(asMap(storedDevices.get("root")));
        stamped.put("boot.priority", "10");
        storedDevices.put("root", stamped);
        stored.put("devices", storedDevices);
        daemon.instanceStatus = "Stopped";
        incus.create(spec(PREFIX + "vm", 25));
        assertThat(asMap(asMap(daemon.instances.get(PREFIX + "vm").get("devices")).get("root")))
            .as("step 4a: grown, its boot priority and pool kept")
            .containsEntry("size", "25GiB").containsEntry("boot.priority", "10").containsEntry("pool", "default-pool");

        // 4c. (found 2026-12-07) A container root on a btrfs pool given its first size must be COUNTED before the
        //     deploy says done: Kumulus' first size read 0 bytes with 93 GiB in it until a manual rescan. A root that
        //     reads nothing on a pool that says it is inconsistent is counted again through the controller's own root
        //     shell (the helper's incus-quota lines), the run told so, and the root then reads what it holds.
        String ct = PREFIX + "ct";
        List<String> scripts = new ArrayList<>();
        String[] said = {"running no\nconsistent no\n"};
        // What the state says from its next ask on, where a row sets it.
        String[] then = {null};
        boolean[] counts = {true};
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.SHELLS.install(row -> (script, timeout) -> {
            scripts.add(script);
            if (script.contains("action=rescan")) {
                if (counts[0]) {
                    said[0] = "running no\nconsistent yes\n";
                    daemon.rootUsedBytes.put(FakeIncusTransport.SECOND_POOL + "/container/" + ct, 629_661_696L);
                }
                return new HostShell.Result(0, "started\n");
            }
            if (script.contains("action=state")) {
                String now = said[0];
                if (then[0] != null) {
                    said[0] = then[0];
                    then[0] = null;
                }
                return new HostShell.Result(0, now);
            }
            return new HostShell.Result(0, "");
        });
        Row https = Models.get(HostModel.class).createEmptyRow();
        try {
            List<String> told = new ArrayList<>();
            ProgressSink run = new ForwardingProgressSink() {
                @Override
                public @NonNull ProgressSink progressTarget() {
                    return ProgressSink.SILENT;
                }

                @Override
                public void reportProgressMessage(@NonNull String message) {
                    told.add(message);
                }
            };
            IncusClient client = new IncusClient(daemon);
            IncusRootDiskCount count = new IncusRootDiskCount(client, null, run, Duration.ofSeconds(2));
            count.settle(ct, FakeIncusTransport.SECOND_POOL, IncusWorkloadType.CONTAINER);
            assertThat(rescans(scripts)).as("step 4c: THE ASSERTION, the pool was asked to count once").isEqualTo(1);
            assertThat(scripts).as("step 4c: through the helper's own lines, in the pool's folder")
                .allSatisfy(script -> assertThat(script).contains(PrivilegedHelper.INCUS_QUOTA_LINES)
                    .contains("pool='" + FakeIncusTransport.SECOND_POOL + "'"));
            assertThat(told).as("step 4c: the run is told it counts, then what it counted")
                .containsExactly("The pool ssd-pool has counted nothing on this app's root disk yet, so its size limit"
                    + " would count nothing; it is counting it now. On a large disk that takes a few minutes.",
                    "The pool ssd-pool counts 600.5 MB on this app's root disk.");
            assertThat(client.volumeUsedBytes(FakeIncusTransport.SECOND_POOL, "container", ct))
                .as("step 4c: and the root reads what it holds").isEqualTo(629_661_696L);

            // A root that reads what it holds on a consistent pool is left alone: no count, nothing told.
            scripts.clear();
            told.clear();
            count.settle(ct, FakeIncusTransport.SECOND_POOL, IncusWorkloadType.CONTAINER);
            assertThat(List.of(scripts.size(), told.size())).as("step 4c: a counted root asks the state alone")
                .containsExactly(1, 0);
            // Nor is a zfs pool's root, or a machine's: only a container's root is a btrfs quota group.
            scripts.clear();
            count.settle(ct, "default-pool", IncusWorkloadType.CONTAINER);
            count.settle(ct, FakeIncusTransport.SECOND_POOL, IncusWorkloadType.VIRTUAL_MACHINE);
            assertThat(scripts).as("step 4c: a zfs pool or a machine asks nothing").isEmpty();

            // 4e. (KC1b R3) A later deploy of a root already at its declared size asks the daemon one question, the
            //     root's usage: one that reads data asks the helper nothing (no ssh per deploy), one that reads
            //     nothing (a count an earlier deploy left failed) is counted then.
            count.settleUnread(ct, FakeIncusTransport.SECOND_POOL, IncusWorkloadType.CONTAINER);
            assertThat(scripts).as("step 4e: a root that reads data asks the helper nothing").isEmpty();
            daemon.rootUsedBytes.clear();
            told.clear();
            count.settleUnread(ct, FakeIncusTransport.SECOND_POOL, IncusWorkloadType.CONTAINER);
            assertThat(List.of(rescans(scripts), told.size())).as("step 4e: THE ASSERTION, one that reads nothing is"
                + " counted by the next deploy, the run told so").containsExactly(1L, 2);

            // 4f. (KC1b R4) A pool whose quota read failed ("unknown") is not counted: a root reading data on it is
            //     still counted again, never passed as consistent.
            scripts.clear();
            said[0] = "running no\nconsistent unknown\n";
            count.settle(ct, FakeIncusTransport.SECOND_POOL, IncusWorkloadType.CONTAINER);
            assertThat(rescans(scripts)).as("step 4f: THE ASSERTION, an unknown read is counted again").isEqualTo(1);

            // 4g. (KC1b R2) A count that ends with the pool idle and still inconsistent is started ONCE more, never
            //     per poll; then the deploy fails in words naming the pool's state as read, and that Hohenheim counts
            //     an inconsistent pool again by itself: no command for an operator to type.
            String recount = "Hohenheim counts a pool whose count is inconsistent again by itself within a few"
                + " minutes; then deploy again";
            scripts.clear();
            daemon.rootUsedBytes.clear();
            counts[0] = false;
            said[0] = "running no\nconsistent no\n";
            Throwable stuck = catchThrowable(() -> count.settle(ct, FakeIncusTransport.SECOND_POOL,
                IncusWorkloadType.CONTAINER));
            assertThat(rescans(scripts)).as("step 4g: THE ASSERTION, two counts at most").isEqualTo(2);
            assertThat(DeployFailure.of(stuck)).as("step 4g: an uncounted root")
                .isEqualTo(DeployFailure.ROOT_DISK_UNCOUNTED);
            assertThat(say(DeployFailure.reasonOf(stuck))).as("step 4g: in words naming the state and the recount")
                .isEqualTo("the pool ssd-pool could not count what this app's root disk holds (it said: running no,"
                    + " consistent no), so its size limit would count nothing. " + recount);

            // 4d. A count that does not end within its budget fails the deploy the same way; a pool whose quotas are
            //     off fails too, never passes silently.
            scripts.clear();
            said[0] = "running yes\nconsistent no\n";
            Throwable late = catchThrowable(() -> new IncusRootDiskCount(client, null, run, Duration.ZERO)
                .settle(ct, FakeIncusTransport.SECOND_POOL, IncusWorkloadType.CONTAINER));
            assertThat(late).as("step 4d: THE ASSERTION, the deploy fails as an uncounted root")
                .isInstanceOf(DeployFailure.Named.class);
            assertThat(rescans(scripts)).as("step 4d: a count already running is waited for, not started").isZero();
            assertThat(say(DeployFailure.reasonOf(late))).as("step 4d: in words naming the recount")
                .isEqualTo("the pool ssd-pool could not count what this app's root disk holds (it said: running yes,"
                    + " consistent no), so its size limit would count nothing. " + recount);
            assertThat(DeployFailure.reasonOf(late).resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 4d: and in Dutch").contains("Hohenheim telt").contains("running yes, consistent no")
                .doesNotContain("btrfs");
            said[0] = "running no\nconsistent off\n";
            assertThat(DeployFailure.of(catchThrowable(() -> count.settle(ct, FakeIncusTransport.SECOND_POOL,
                    IncusWorkloadType.CONTAINER))))
                .as("step 4d: quotas off").isEqualTo(DeployFailure.ROOT_DISK_UNCOUNTED);

            // 4i. (review of 2026-12-08) A status the count cannot read is no idle count: nothing is started while it
            //     says so, the deploy failing only when the budget ends; and a filesystem that is counted once it reads
            //     again (another's count ended) settles the root with no count of its own.
            scripts.clear();
            said[0] = "running unknown\nconsistent no\n";
            Throwable unread = catchThrowable(() -> new IncusRootDiskCount(client, null, run, Duration.ZERO)
                .settle(ct, FakeIncusTransport.SECOND_POOL, IncusWorkloadType.CONTAINER));
            assertThat(List.of(rescans(scripts), DeployFailure.of(unread))).as("step 4i: THE ASSERTION, an unread"
                + " status starts nothing and fails at the budget's end")
                .containsExactly(0L, DeployFailure.ROOT_DISK_UNCOUNTED);
            scripts.clear();
            then[0] = "running no\nconsistent yes\n";
            daemon.rootUsedBytes.put(FakeIncusTransport.SECOND_POOL + "/container/" + ct, 629_661_696L);
            count.settle(ct, FakeIncusTransport.SECOND_POOL, IncusWorkloadType.CONTAINER);
            assertThat(rescans(scripts)).as("step 4i: THE ASSERTION, counted by another meanwhile, none started")
                .isZero();

            // 4h. (KC1b R5) Where the pool cannot be asked, a root that reads data is left as it was, silently; one
            //     that reads nothing fails naming the real cause: a helper older than the count or none (the
            //     installer's command), or a daemon reached over https without an ssh lane.
            Row local = Models.get(HostModel.class).findById(HostModel.localHostId());
            String level = PrivilegedHelperCheck.levelCommand(local);
            for (String answer : List.of(PrivilegedHelper.TOO_OLD, PrivilegedHelper.MISSING)) {
                HostShell.SHELLS.install(row -> unelevated(answer));
                daemon.rootUsedBytes.put(FakeIncusTransport.SECOND_POOL + "/container/" + ct, 629_661_696L);
                told.clear();
                count.settle(ct, FakeIncusTransport.SECOND_POOL, IncusWorkloadType.CONTAINER);
                assertThat(told).as("step 4h: a root reading data under a helper that cannot count is left silent")
                    .isEmpty();
                daemon.rootUsedBytes.clear();
                Throwable unasked = catchThrowable(() -> count.settle(ct, FakeIncusTransport.SECOND_POOL,
                    IncusWorkloadType.CONTAINER));
                assertThat(say(DeployFailure.reasonOf(unasked))).as("step 4h: THE ASSERTION, named as the helper")
                    .startsWith(answer.equals(PrivilegedHelper.TOO_OLD)
                        ? "the privileged helper of this server is older than the count of the pool ssd-pool needs"
                        : "no privileged helper is installed on this server to ask the pool ssd-pool to count")
                    .contains("(" + level + ")");
            }
            https.set(HostModel.NAME, PREFIX + "https");
            https.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
            https.set(HostModel.MODE, HostModel.MODE_LOCAL);
            https.set(HostModel.INCUS_URL, "https://" + PREFIX + "https.invalid:8443");
            Models.get(HostModel.class).save(https);
            IncusRootDiskCount overHttps = new IncusRootDiskCount(client, PREFIX + "https", run, Duration.ofSeconds(2));
            Throwable laneless = catchThrowable(() -> overHttps.settle(ct, FakeIncusTransport.SECOND_POOL,
                IncusWorkloadType.CONTAINER));
            assertThat(say(DeployFailure.reasonOf(laneless))).as("step 4h: THE ASSERTION, named as the missing lane")
                .isEqualTo("Hohenheim reaches this server's Incus over https without an ssh lane, so it cannot ask the"
                    + " pool ssd-pool to count, and this app's root disk reads nothing there, so its size limit would"
                    + " count nothing. Give the server an ssh lane, then deploy again");
            daemon.rootUsedBytes.put(FakeIncusTransport.SECOND_POOL + "/container/" + ct, 629_661_696L);
            overHttps.settle(ct, FakeIncusTransport.SECOND_POOL, IncusWorkloadType.CONTAINER);

            // Every cause has words of its own in both catalogs: a cause the sentence does not match falls to the
            //     count's words, which this row tells apart.
            for (String language : List.of("en", "nl")) {
                List<String> sentences = new ArrayList<>();
                for (QuotaCount.Cause cause : QuotaCount.Cause.values()) {
                    sentences.add(DeployFailure.reasonOf(new DeployFailure.Named(DeployFailure.ROOT_DISK_UNCOUNTED,
                        "drift", Map.of("pool", "p", "command", "c", "cause", cause.token(), "state", "s")))
                        .resolve(LocaleChain.ofTags(language), Zenit.getMessageResolver()));
                }
                assertThat(sentences).as("step 4h: each cause its own words in " + language).doesNotHaveDuplicates();
            }
        } finally {
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            if (https.get(HostModel.ID) != null) {
                HardDeletes.byId(Models.get(HostModel.class), https.get(HostModel.ID));
            }
        }

        // 4b. The deploy left this controller ATTRIBUTABLE on the shared daemon: the
        //     presence marker rides the same deploy that mints the isolation ACL, so an
        //     ephemeral controller's shared leftovers can later be judged departed
        //     instead of staying UNSTAMPED (never reaped) forever -- the daystrom
        //     91-ACL accumulation.
        assertThat(daemon.aclStore)
            .as("step 4b: a deploy stamps the controller presence marker beside the ACL")
            .containsKey(ControllerPresence.aclName());

        // 5. POSITIVE ANCHOR for step 6: an UNDECLARED root disk leaves the daemon's
        //    devices alone entirely, so step 6 cannot be passing because the driver
        //    writes a root device unconditionally.
        FakeIncusTransport plain = new FakeIncusTransport();
        new IncusInstanceRuntime(new IncusClient(plain), Egress.OPEN,
            IncusWorkloadType.VIRTUAL_MACHINE, null).create(spec(PREFIX + "plain", null));
        assertThat(devicesOf(plain))
            .as("step 5: no declaration, no root device -- the image default stands")
            .doesNotContainKey("root");

        // 6. The Docker driver REFUSES a spec that declares one, by name, naming the
        //    size and saying what would otherwise happen. It never reaches the daemon:
        //    this DockerClient has no reachable socket and the refusal throws first.
        // A network policy over an nft runner that would THROW if called: the refusal
        // must land before anything touches the host, and this proves it does.
        DockerInstanceRuntime docker = new DockerInstanceRuntime(new DockerClient(),
            new WorkloadNetworkPolicy((args, stdin) -> {
                throw new IllegalStateException("the refusal must not reach nft");
            }, () -> true));
        assertThat(catchThrowable(() -> docker.create(spec(PREFIX + "docker", 20))))
            .as("step 6: docker refuses a root-disk declaration BY NAME")
            .hasMessageContaining("cannot deliver the 20GB root disk")
            .hasMessageContaining("incus capability")
            .hasMessageContaining("accept the size and enforce nothing");
    }

    /**
     * (G2, G2b 2026-12-08) Every write of a system container's root size on a btrfs pool is judged first against what
     * the root REFERENCES, read on the pool itself with the state of its count in one call (Incus repeats its own
     * config and counts the root's exclusive bytes): never below it, a lowering and a first size with room to spare;
     * nothing on a count that is not settled; a save whose size does not hold is put back; and a deploy changes no
     * running root and never fails on one, saying what it kept.
     */
    @Test
    void aContainerRootLimitIsJudgedOnItsPoolBeforeEveryWrite() throws Exception {
        FakeIncusTransport daemon = new FakeIncusTransport();
        IncusInstanceRuntime lxc = new IncusInstanceRuntime(new IncusClient(daemon), Egress.OPEN,
            IncusWorkloadType.CONTAINER, null);
        Duration bound = RootDiskSizeSupport.SAVE_BOUND;
        String ct = PREFIX + "live";
        lxc.create(pooled(ct, FakeIncusTransport.SECOND_POOL, 2));
        daemon.instanceStatus = "Running";
        // Incus's own figure is the root's EXCLUSIVE bytes (measured on daystrom: 12 MB of a fresh Debian container
        // whose quota group referenced 418 MiB); the limit counts the referenced ones, which the pool's read says.
        daemon.rootUsedBytes.put(FakeIncusTransport.SECOND_POOL + "/container/" + ct, 12_603_392L);
        FakePool pool = new FakePool(daemon);
        pool.referenced = 900L * MIB;
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        HostShell.SHELLS.install(row -> (script, timeout) -> pool.answer(script));
        String mount = "/var/lib/incus/storage-pools/ssd-pool";
        try {
            // 1. A running container's root is raised at once, and its limit read on the pool through the helper's
            //    own lines, by the container's name, a raise needing no room above what it references.
            lxc.changeRootDisk(pooled(ct, FakeIncusTransport.SECOND_POOL, 3), 3, 2, bound);
            assertThat(List.of(rootSize(daemon, ct), pool.limit(ct)))
                .as("step 1: THE ASSERTION, raised while it runs and held on the pool")
                .containsExactly("3GiB", String.valueOf(3 * GIB));
            assertThat(pool.scripts).as("step 1: read on the pool by the one text, naming the container")
                .anySatisfy(script -> assertThat(script).contains("action=root").contains("name='" + ct + "'")
                    .contains(PrivilegedHelper.INCUS_QUOTA_LINES));

            // 2. A lowering below what the root references and its room to spare is refused in words naming both,
            //    though Incus's own figure (12 MB) would allow it; nothing is written.
            pool.referenced = 2_684_354_560L;
            int written = daemon.rootSizesWritten.size();
            Throwable below = catchThrowable(() -> lxc.changeRootDisk(pooled(ct, FakeIncusTransport.SECOND_POOL, 2),
                2, 3, bound));
            assertThat(violationKeyOf(below)).as("step 2: THE ASSERTION, refused below its use")
                .isEqualTo("root_disk_below_use");
            assertThat(say(((Violations) below).all().get(0).message())).as("step 2: in words")
                .isEqualTo("This app's root disk holds 2.5 GB, so its size can be 3 GB at the least: with less, its"
                    + " writes fail");
            assertThat(List.of(rootSize(daemon, ct), daemon.rootSizesWritten.size()))
                .as("step 2: nothing written").containsExactly("3GiB", written);

            // 3. Above it, the running root is lowered and the pool holds the lower limit.
            pool.referenced = 418L * MIB;
            lxc.changeRootDisk(pooled(ct, FakeIncusTransport.SECOND_POOL, 1), 1, 3, bound);
            assertThat(List.of(rootSize(daemon, ct), pool.limit(ct)))
                .as("step 3: THE ASSERTION, lowered while it runs").containsExactly("1GiB", String.valueOf(GIB));

            // 4. A pool that lost the limit while Incus kept its config (a quota toggle) is repaired, judged: the
            //    same size written again changes nothing there, so another is written first, then the wanted one.
            pool.lostAt = daemon.rootSizesWritten.size();
            assertThat(pool.limit(ct)).as("step 4: the pool holds no limit").isEqualTo("none");
            lxc.changeRootDisk(pooled(ct, FakeIncusTransport.SECOND_POOL, 1), 1, 1, bound);
            assertThat(pool.limit(ct)).as("step 4: THE ASSERTION, the limit holds again").isEqualTo(String.valueOf(GIB));
            assertThat(daemon.rootSizesWritten.subList(pool.lostAt, daemon.rootSizesWritten.size()))
                .as("step 4: another size, then it").containsExactly(ct + " 2GiB", ct + " 1GiB");

            // 4b. A repair whose size is below what the root references now (a lost limit hides its growth) writes
            //     nothing and says so: the root keeps no limit, with both figures and the smallest that would hold.
            pool.lostAt = daemon.rootSizesWritten.size();
            pool.referenced = 1_610_612_736L;
            written = daemon.rootSizesWritten.size();
            Throwable grown = catchThrowable(() -> lxc.changeRootDisk(pooled(ct, FakeIncusTransport.SECOND_POOL, 1),
                1, 1, bound));
            assertThat(say(((Violations) grown).all().get(0).message())).as("step 4b: THE ASSERTION, in words")
                .isEqualTo("The pool ssd-pool lost the limit of this app's root disk, which now holds 1.5 GB, more"
                    + " than its size of 1 GB: it keeps no limit, as the smallest that would hold is 2 GB. Save that"
                    + " size or more");
            assertThat(List.of(daemon.rootSizesWritten.size(), pool.limit(ct))).as("step 4b: nothing written")
                .containsExactly(written, "none");
            lxc.changeRootDisk(pooled(ct, FakeIncusTransport.SECOND_POOL, 2), 2, 1, bound);
            pool.lostAt = -1;
            pool.referenced = 418L * MIB;
            lxc.changeRootDisk(pooled(ct, FakeIncusTransport.SECOND_POOL, 1), 1, 2, bound);

            // 4c. (second review) A repair whose second write fails never ends unsaid one above the size: its second
            //     write is judged on a fresh read, and when it is refused and so is the undo, the refusal says Incus
            //     now holds the larger size and the record its own.
            pool.lostAt = daemon.rootSizesWritten.size();
            pool.reads = 0;
            pool.onRead = reads -> {
                if (reads == 3) {
                    daemon.refusedInstanceEdits.add("Failed to update the root device");
                    daemon.refusedInstanceEdits.add("Failed to update the root device");
                }
            };
            Throwable halfRepaired = catchThrowable(() -> lxc.changeRootDisk(pooled(ct,
                FakeIncusTransport.SECOND_POOL, 1), 1, 1, bound));
            pool.onRead = null;
            assertThat(List.of(pool.reads, rootSize(daemon, ct))).as("step 4c: read again before the second write,"
                + " which left Incus one above").containsExactly(4, "2GiB");
            assertThat(say(((Violations) halfRepaired).all().get(0).message()))
                .as("step 4c: THE ASSERTION, the larger size said with the record's")
                .startsWith("The size could not be put back (Incus did not do it: ")
                .contains("Incus now holds a size of 2 GB for this app's root disk, while its settings keep a size"
                    + " of 1 GB. Why the change failed: ");
            lxc.changeRootDisk(pooled(ct, FakeIncusTransport.SECOND_POOL, 1), 1, 2, bound);
            assertThat(List.of(rootSize(daemon, ct), pool.limit(ct))).as("step 4c: the next save brings it back")
                .containsExactly("1GiB", String.valueOf(GIB));
            pool.lostAt = -1;

            // 5. A container on a pool that is no btrfs one keeps its rule: a grow waits for its stopped deploy, a
            //    lowering is refused. (Helper 29 and the pools that cannot be read: the table of the one rule below.)
            String zfs = PREFIX + "zfs";
            lxc.create(pooled(zfs, null, 2));
            lxc.changeRootDisk(pooled(zfs, null, 3), 3, 2, bound);
            assertThat(rootSize(daemon, zfs)).as("step 5: a running zfs root's grow waits for its deploy")
                .isEqualTo("2GiB");
            assertThat(violationKeyOf(catchThrowable(() -> lxc.changeRootDisk(pooled(zfs, null, 1), 1, 2, bound))))
                .as("step 5: and its lowering is refused").isEqualTo("root_disk_lower_pool");

            // 6. Nothing is LOWERED on a count that is not settled: each standing refuses a lowering in its own words,
            //    with nothing written; so does a figure past what a long holds, as unreadable, never thrown.
            lxc.changeRootDisk(pooled(ct, FakeIncusTransport.SECOND_POOL, 3), 3, 1, bound);
            List<String> refusals = new ArrayList<>();
            written = daemon.rootSizesWritten.size();
            for (String state : List.of("running yes\nconsistent no\n", "running no\nconsistent no\n",
                    "running no\nconsistent off\n", "running unknown\nconsistent yes\n")) {
                pool.state = state;
                pool.figures = state.contains("off") ? "figures none\n" : null;
                refusals.add(say(((Violations) catchThrowable(() -> lxc.changeRootDisk(pooled(ct,
                    FakeIncusTransport.SECOND_POOL, 2), 2, 3, bound))).all().get(0).message()));
            }
            assertThat(refusals).as("step 6: THE ASSERTION, counting, inconsistent, off and unknown in words")
                .containsExactly("The pool ssd-pool is counting what its disks hold, so what this app's root disk"
                        + " holds cannot be read now: try again in a minute",
                    "The pool ssd-pool has not counted what its disks hold, so what this app's root disk holds cannot"
                        + " be read and no size limit holds there now. Hohenheim is counting the pool again: try again"
                        + " shortly",
                    "Quotas are switched off on the pool ssd-pool, so it cannot say what this app's root disk holds"
                        + " and no size limit holds there. Switch them on with btrfs quota enable " + mount + " on the"
                        + " server as root, let the pool count, then try again",
                    "The pool ssd-pool did not say whether it has counted what its disks hold (it said: running"
                        + " unknown, consistent yes), so what this app's root disk holds cannot be read now: try again"
                        + " later");
            pool.state = "running no\nconsistent yes\n";
            pool.figures = "referenced 9999999999999999999\nlimit none\n";
            assertThat(violationKeyOf(catchThrowable(() -> lxc.changeRootDisk(pooled(ct,
                    FakeIncusTransport.SECOND_POOL, 2), 2, 3, bound))))
                .as("step 6: a figure past a long is unreadable").isEqualTo("root_disk_limit_unread");
            pool.figures = null;
            assertThat(daemon.rootSizesWritten.size()).as("step 6: nothing written").isEqualTo(written);
            for (String language : List.of("en", "nl")) {
                List<String> sentences = new ArrayList<>();
                for (QuotaCount.Standing standing : QuotaCount.Standing.values()) {
                    sentences.add(HohenheimMicrocopy.VIOLATIONS.of("root_disk_pool_not_counted")
                        .withArg("pool", "p").withArg("standing", standing.token()).withArg("command", "c")
                        .withArg("said", "s").resolve(LocaleChain.ofTags(language), Zenit.getMessageResolver()));
                }
                assertThat(sentences.subList(1, sentences.size())).as("step 6: each standing its own words in "
                    + language).doesNotHaveDuplicates();
            }

            // 6b. A pool whose count reads inconsistent is counted again by Hohenheim itself, never by a command an
            //     operator types: the refusal asks it, in the background, ONE count started however often it is
            //     asked while that runs; the server's read says it meanwhile and nothing once the pool counts again,
            //     and the lowering refused above then goes through. A pool that reads counted is asked and nothing
            //     is started.
            assertThat(QuotaCount.awaitCounts(Duration.ofSeconds(15))).as("step 6b: step 6's asks ended").isTrue();
            String localKey = String.valueOf(HostModel.localHostId());
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch countHeld = new CountDownLatch(1);
            pool.scripts.clear();
            pool.rescanStarted = started;
            pool.rescanHeld = countHeld;
            pool.afterRescan = "running no\nconsistent yes\n";
            pool.state = "running no\nconsistent no\n";
            for (int ask = 0; ask < 2; ask++) {
                assertThat(violationKeyOf(catchThrowable(() -> lxc.changeRootDisk(pooled(ct,
                        FakeIncusTransport.SECOND_POOL, 2), 2, 3, bound))))
                    .as("step 6b: refused while it is not counted, ask " + ask)
                    .isEqualTo("root_disk_pool_not_counted");
                ThreadWaits.await(started, Duration.ofSeconds(10), "the count the refusal asked");
            }
            assertThat(countingLines(localKey)).as("step 6b: the server's read says the pool is counted again")
                .containsExactly("incus storage pool ssd-pool count: ssd-pool: Hohenheim is counting what this pool"
                    + " holds again, so the root disk sizes on it cannot be read until that ends");
            countHeld.countDown();
            assertThat(QuotaCount.awaitCounts(Duration.ofSeconds(15))).as("step 6b: the count ended").isTrue();
            assertThat(List.of(rescans(pool.scripts), countingLines(localKey)))
                .as("step 6b: THE ASSERTION, counted again ONCE, and the read is quiet again").containsExactly(1L,
                    List.of());
            lxc.changeRootDisk(pooled(ct, FakeIncusTransport.SECOND_POOL, 2), 2, 3, bound);
            assertThat(List.of(rootSize(daemon, ct), pool.limit(ct))).as("step 6b: then the lowering goes through")
                .containsExactly("2GiB", String.valueOf(2 * GIB));
            lxc.changeRootDisk(pooled(ct, FakeIncusTransport.SECOND_POOL, 3), 3, 2, bound);
            pool.scripts.clear();
            new IncusRootDiskCount(new IncusClient(daemon), null, ProgressSink.SILENT, Duration.ofSeconds(10))
                .countAgain(FakeIncusTransport.SECOND_POOL);
            assertThat(QuotaCount.awaitCounts(Duration.ofSeconds(15))).as("step 6b: the counted pool's ask ended")
                .isTrue();
            assertThat(List.of(pool.scripts.stream().anyMatch(script -> script.contains("action=state")),
                    rescans(pool.scripts))).as("step 6b: a counted pool is asked, and nothing is started")
                .containsExactly(true, 0L);

            // 6c. An in-place restore whose root figures its helper could not read asks the pool the same way
            //     (IncusRootDiskCount#countsAgain, which GuestSwap's refusal words): counted, it says no and starts
            //     nothing; inconsistent, it says so and the ONE count is asked.
            pool.scripts.clear();
            IncusRootDiskCount asking = new IncusRootDiskCount(new IncusClient(daemon), null, ProgressSink.SILENT,
                Duration.ofSeconds(10));
            boolean whileCounted = asking.countsAgain(FakeIncusTransport.SECOND_POOL);
            assertThat(QuotaCount.awaitCounts(Duration.ofSeconds(15))).as("step 6c: nothing left running").isTrue();
            long startedWhileCounted = rescans(pool.scripts);
            pool.state = "running no\nconsistent no\n";
            boolean whileInconsistent = asking.countsAgain(FakeIncusTransport.SECOND_POOL);
            assertThat(QuotaCount.awaitCounts(Duration.ofSeconds(15))).as("step 6c: the count ended").isTrue();
            assertThat(List.of(whileCounted, startedWhileCounted, whileInconsistent, rescans(pool.scripts)))
                .as("step 6c: THE ASSERTION, a counted pool says no and starts nothing; an inconsistent one is counted"
                    + " again ONCE").containsExactly(false, 0L, true, 1L);
            pool.rescanStarted = null;
            pool.rescanHeld = null;
            pool.afterRescan = null;

            // 7. A FIRST size below what the root references and its room is refused, running and stopped; above
            //    it a stopped container's first size is written at the save and held.
            String bare = PREFIX + "bare";
            lxc.create(pooled(bare, FakeIncusTransport.SECOND_POOL, null));
            pool.referenced = 2_684_354_560L;
            written = daemon.rootSizesWritten.size();
            for (String status : List.of("Running", "Stopped")) {
                daemon.instanceStatus = status;
                assertThat(violationKeyOf(catchThrowable(() -> lxc.changeRootDisk(pooled(bare,
                        FakeIncusTransport.SECOND_POOL, 2), 2, null, bound))))
                    .as("step 7: THE ASSERTION, a first size below its use refused while " + status)
                    .isEqualTo("root_disk_below_use");
            }
            assertThat(daemon.rootSizesWritten.size()).as("step 7: nothing written").isEqualTo(written);
            lxc.changeRootDisk(pooled(bare, FakeIncusTransport.SECOND_POOL, 3), 3, null, bound);
            assertThat(List.of(rootSize(daemon, bare), pool.limit(bare))).as("step 7: written while stopped, held")
                .containsExactly("3GiB", String.valueOf(3 * GIB));

            // 8. A stopped container's lowering is applied and verified at the save, never left for its deploy.
            pool.referenced = 418L * MIB;
            lxc.changeRootDisk(pooled(bare, FakeIncusTransport.SECOND_POOL, 1), 1, 3, bound);
            assertThat(List.of(rootSize(daemon, bare), pool.limit(bare)))
                .as("step 8: THE ASSERTION, a stopped lowering on Incus and on the pool at the save")
                .containsExactly("1GiB", String.valueOf(GIB));

            // 9. A save whose size Incus took and the pool does not hold is put back, judged: to the size it had, or
            //    to no size at all for a first one; an undo that fails says what Incus and the record now hold.
            pool.frozenAt = daemon.rootSizesWritten.size();
            Throwable unheld = catchThrowable(() -> lxc.changeRootDisk(pooled(bare, FakeIncusTransport.SECOND_POOL,
                2), 2, 1, bound));
            assertThat(say(((Violations) unheld).all().get(0).message())).as("step 9: THE ASSERTION, put back")
                .startsWith("The root disk holds a size of 1 GB again, as before the save. Why: The pool ssd-pool does"
                    + " not hold the limit of 2 GB on this app's root disk");
            assertThat(rootSize(daemon, bare)).as("step 9: Incus holds 1 GiB again").isEqualTo("1GiB");
            String first = PREFIX + "first";
            lxc.create(pooled(first, FakeIncusTransport.SECOND_POOL, null));
            int before = daemon.rootSizesWritten.size();
            Throwable none = catchThrowable(() -> lxc.changeRootDisk(pooled(first, FakeIncusTransport.SECOND_POOL,
                2), 2, null, bound));
            assertThat(say(((Violations) none).all().get(0).message())).as("step 9: a first size put back to none")
                .startsWith("The root disk holds no size again, as before the save. Why: ");
            assertThat(daemon.rootSizesWritten.subList(before, daemon.rootSizesWritten.size()))
                .as("step 9: written, repaired as lost, then taken off again")
                .containsExactly(first + " 2GiB", first + " 3GiB", first + " 2GiB", first + " none");
            pool.onRead = reads -> {
                if (reads == 2) {
                    daemon.refusedInstanceEdits.add("Failed to update the root device");
                }
            };
            pool.reads = 0;
            Throwable stuck = catchThrowable(() -> lxc.changeRootDisk(pooled(bare, FakeIncusTransport.SECOND_POOL,
                2), 2, 1, bound));
            assertThat(say(((Violations) stuck).all().get(0).message())).as("step 9: THE ASSERTION, an undo failed")
                .startsWith("The size could not be put back (Incus did not do it: ")
                .contains("Incus now holds a size of 2 GB for this app's root disk, while its settings keep a size"
                    + " of 1 GB. Why the change failed: ");
            pool.onRead = null;
            pool.frozenAt = -1;
            lxc.changeRootDisk(pooled(bare, FakeIncusTransport.SECOND_POOL, 1), 1, 2, bound);

            // 10. THE BOUND: inside a write transaction, as the save runs it, a daemon that does not answer holds the
            //     transaction no longer than the bound and the undo's: another write waits at most that long, and the
            //     save is refused with the root as it was. (Two seconds: a pool read is never started with less than
            //     one left, the shell counting whole seconds.)
            daemon.instanceStatus = "Running";
            Model instances = Models.get(InstanceModel.class);
            Row a = instanceRow(PREFIX + "slow-a", "hohenheim:vm", null);
            instances.save(a);
            Row b = instanceRow(PREFIX + "slow-b", "hohenheim:vm", null);
            instances.save(b);
            CountDownLatch holding = new CountDownLatch(1);
            Runnable other = ExecutionContext.wrap(() -> {
                ThreadWaits.await(holding, Duration.ofSeconds(10),
                    "step 10: the transaction holds");
                instances.find().where(InstanceModel.ID.eq(b.get(InstanceModel.ID)))
                    .assign(InstanceModel.DESCRIPTION, "waited").updateAll();
            });
            Duration tight = Duration.ofSeconds(2);
            daemon.slowNextEditMs = 60_000;
            Now.Stopwatch[] waited = {null};
            CompletableFuture<Long> otherWrite =
                ThreadWaits.started("g2b-other-write",
                    new AtomicReference<>(), () -> {
                        other.run();
                        return waited[0] == null ? -1L : waited[0].elapsedNanos() / 1_000_000;
                    });
            Throwable slow = catchThrowable(() -> instances.getResolvedDatasource().withTransaction(tx -> {
                instances.find().where(InstanceModel.ID.eq(a.get(InstanceModel.ID)))
                    .assign(InstanceModel.DESCRIPTION, "holding").updateAll();
                waited[0] = Now.stopwatch();
                holding.countDown();
                try {
                    lxc.changeRootDisk(pooled(bare, FakeIncusTransport.SECOND_POOL, 2), 2, 1, tight);
                } catch (IOException daemonFailed) {
                    throw new UncheckedIOException(daemonFailed);
                }
            }));
            long otherMillis = otherWrite.get(30, TimeUnit.SECONDS);
            Violations refusedSlow = violationsIn(slow);
            assertThat(say(refusedSlow.all().get(0).message())).as("step 10: refused as too slow, put back")
                .startsWith("The root disk holds a size of 1 GB again, as before the save. Why: The server did not"
                    + " answer within ");
            assertThat(otherMillis).as("step 10: THE ASSERTION, another write waited no longer than the bound and its"
                + " undo's").isBetween(0L, 2 * tight.toMillis() + 500);
            assertThat(rootSize(daemon, bare)).as("step 10: the root as it was").isEqualTo("1GiB");

            // 10b. ONE deadline, not a budget per call: a write the daemon takes slowly leaves the wait for its
            //      operation only what is left of the bound, so the save is refused as too slow within the bound (and
            //      its undo), never a fresh cap per call; the root is put back.
            daemon.slowNextEditMs = 1_900;
            daemon.slowNextOperationWaitMs = 60_000;
            Now.Stopwatch took = Now.stopwatch();
            Throwable late = catchThrowable(() -> lxc.changeRootDisk(pooled(bare, FakeIncusTransport.SECOND_POOL, 2),
                2, 1, tight));
            long tookMillis = took.elapsedNanos() / 1_000_000;
            assertThat(say(violationsIn(late).all().get(0).message())).as("step 10b: refused as too slow, put back")
                .startsWith("The root disk holds a size of 1 GB again, as before the save. Why: The server did not"
                    + " answer within ");
            assertThat(tookMillis).as("step 10b: THE ASSERTION, the wait got what the write left of the one bound")
                .isLessThan(tight.toMillis() + 600);

            // 10c. A real interrupt stays an interrupt: never words, never an undo past it.
            daemon.interruptNextEdit = true;
            assertThat(catchThrowable(() -> lxc.changeRootDisk(pooled(bare, FakeIncusTransport.SECOND_POOL, 2), 2,
                1, bound))).as("step 10c: THE ASSERTION, the interrupt itself").isExactlyInstanceOf(
                InterruptedIOException.class);
            assertThat(rootSize(daemon, bare)).as("step 10c: nothing taken").isEqualTo("1GiB");

            // 11. A DEPLOY changes nothing by itself and never fails on the root: a running container whose stored
            //     size differs is left as it is and said; a stopped one goes through the judged change, its refusal
            //     said and the deploy going on; a pool that cannot count a root at its size is said, never thrown.
            List<String> told = new ArrayList<>();
            ProgressSink run = new ForwardingProgressSink() {
                @Override
                public @NonNull ProgressSink progressTarget() {
                    return ProgressSink.SILENT;
                }

                @Override
                public void reportProgressMessage(@NonNull String message) {
                    told.add(message);
                }
            };
            // 10d. (third review) A DEPLOY never lowers a root, running or stopped: a stored size below what Incus
            //      holds is kept and said with both sizes, saving the size applying it (origin refused it). That is
            //      also how an interrupt between a save's write and its read-back, which leaves Incus holding the new
            //      size while the save rolls back, never stays silent: the next deploy says it.
            daemon.interruptAfterNextEdit = true;
            assertThat(catchThrowable(() -> lxc.changeRootDisk(pooled(bare, FakeIncusTransport.SECOND_POOL, 2), 2,
                1, bound))).as("step 10d: the interrupt itself, after Incus took the size").isExactlyInstanceOf(
                InterruptedIOException.class);
            for (String status : List.of("Running", "Stopped")) {
                daemon.instanceStatus = status;
                told.clear();
                int writes = daemon.rootSizesWritten.size();
                lxc.create(pooled(bare, FakeIncusTransport.SECOND_POOL, 1), run);
                // The converge repeats the size Incus holds; only a write of the lower one would lower it.
                assertThat(List.of(rootSize(daemon, bare), daemon.rootSizesWritten.subList(writes,
                        daemon.rootSizesWritten.size()).contains(bare + " 1GiB")))
                    .as("step 10d: THE ASSERTION, a lower stored size is never written by a deploy while " + status)
                    .containsExactly("2GiB", false);
                assertThat(told).as("step 10d: said with both sizes while " + status).contains("The root disk keeps"
                    + " a size of 2 GB, not the 1 GB its settings ask: A deploy never makes a root disk smaller:"
                    + " saving its size applies it");
            }
            daemon.instanceStatus = "Running";
            told.clear();
            lxc.changeRootDisk(pooled(bare, FakeIncusTransport.SECOND_POOL, 1), 1, 2, bound);

            lxc.create(pooled(bare, FakeIncusTransport.SECOND_POOL, 2), run);
            assertThat(List.of(rootSize(daemon, bare), pool.limit(bare)))
                .as("step 11: THE ASSERTION, a running root is never written by a deploy")
                .containsExactly("1GiB", String.valueOf(GIB));
            assertThat(told).as("step 11: said on the run").contains("The root disk keeps a size of 1 GB, not the"
                + " 2 GB its settings ask: A deploy never changes the root disk of an app that runs: save its size to"
                + " change it");
            daemon.instanceStatus = "Stopped";
            pool.referenced = 2_684_354_560L;
            told.clear();
            lxc.create(pooled(bare, FakeIncusTransport.SECOND_POOL, 2), run);
            assertThat(told).as("step 11: a size below its use kept and said").contains("The root disk keeps a size"
                + " of 1 GB, not the 2 GB its settings ask: This app's root disk holds 2.5 GB, so its size can be 3 GB"
                + " at the least: with less, its writes fail");
            pool.referenced = 418L * MIB;
            lxc.create(pooled(bare, FakeIncusTransport.SECOND_POOL, 2), run);
            assertThat(List.of(rootSize(daemon, bare), pool.limit(bare)))
                .as("step 11: a stopped root whose size may be written is written by its deploy, held")
                .containsExactly("2GiB", String.valueOf(2 * GIB));
            // A deploy whose repair's second write is refused says what Incus now holds, one above, and the record's.
            pool.reads = 0;
            pool.onRead = reads -> {
                if (reads == 2) {
                    pool.lostAt = daemon.rootSizesWritten.size();
                }
                if (reads == 3) {
                    daemon.refusedInstanceEdits.add("Failed to update the root device");
                }
            };
            told.clear();
            lxc.create(pooled(bare, FakeIncusTransport.SECOND_POOL, 3), run);
            pool.onRead = null;
            pool.lostAt = -1;
            assertThat(told).as("step 11: THE ASSERTION, a deploy left one above says it").anySatisfy(line ->
                assertThat(line).startsWith("The root disk was to be given 3 GB, and that the pool holds it could not"
                    + " be verified: Incus did not do it: ").endsWith(": Incus now holds a size of 4 GB for this app's"
                    + " root disk, while its settings keep a size of 3 GB"));
            told.clear();
            lxc.create(pooled(bare, FakeIncusTransport.SECOND_POOL, 2), run);
            assertThat(List.of(rootSize(daemon, bare), told.contains("The root disk keeps a size of 4 GB, not the 2 GB"
                    + " its settings ask: A deploy never makes a root disk smaller: saving its size applies it")))
                .as("step 11: its next deploy never lowers it, said").containsExactly("4GiB", true);
            lxc.changeRootDisk(pooled(bare, FakeIncusTransport.SECOND_POOL, 2), 2, 3, bound);
            assertThat(List.of(rootSize(daemon, bare), pool.limit(bare))).as("step 11: its next save brings it back")
                .containsExactly("2GiB", String.valueOf(2 * GIB));
            daemon.rootUsedBytes.remove(FakeIncusTransport.SECOND_POOL + "/container/" + bare);
            pool.state = "running no\nconsistent off\n";
            told.clear();
            lxc.create(pooled(bare, FakeIncusTransport.SECOND_POOL, 2), run);
            assertThat(told).as("step 11: a root at its size the pool cannot count is said, the deploy going on")
                .anySatisfy(line -> assertThat(line).startsWith("The root disk was to be given 2 GB, and that the"
                    + " pool holds it could not be verified: "));
            pool.state = "running no\nconsistent yes\n";

            // 12. A virtual machine's saved size waits for its stopped deploy: nothing is written while it runs.
            daemon.instanceStatus = "Running";
            IncusInstanceRuntime machine = new IncusInstanceRuntime(new IncusClient(daemon), Egress.OPEN,
                IncusWorkloadType.VIRTUAL_MACHINE, null);
            String vm = PREFIX + "vm-live";
            machine.create(pooled(vm, FakeIncusTransport.SECOND_POOL, 4));
            machine.changeRootDisk(pooled(vm, FakeIncusTransport.SECOND_POOL, 5), 5, 4, bound);
            assertThat(rootSize(daemon, vm)).as("step 12: a running machine's root is left as it is").isEqualTo("4GiB");

            // 13. (second and third review) A backup about to be put back in place carries the root size it was taken
            //     under. Where the size the container keeps afterwards is at or above it, the content fits by
            //     construction: nothing is read and nothing refused, as before a size could be lowered, so a server
            //     whose helper cannot read a root (29) and a pool that is counting restore as they did. Only a size
            //     lowered since is judged: what the stand-in holds on the pool against it, with room to spare as a
            //     first size; one that does not fit is refused in words naming both figures and the smallest size
            //     that would hold, the container as it was and the stand-in gone (a refresh would fill the root to its
            //     limit and fail half-way, measured on daystrom); one the pool cannot read: the table of the one rule.
            Path export = Files.createTempFile("hohenheim-root-restore", ".json");
            Path lowered = Files.createTempFile("hohenheim-root-restore-lowered", ".json");
            String standIn = bare + "-restoring";
            try {
                Files.writeString(export, Json.stringify(daemon.instances.get(bare)));
                Map<String, Object> taller = new LinkedHashMap<>(daemon.instances.get(bare));
                Map<String, Object> tallerDevices = new LinkedHashMap<>(asMap(taller.get("devices")));
                Map<String, Object> tallerRoot = new LinkedHashMap<>(asMap(tallerDevices.get("root")));
                tallerRoot.put("size", "4GiB");
                tallerDevices.put("root", tallerRoot);
                taller.put("devices", tallerDevices);
                Files.writeString(lowered, Json.stringify(taller));
                pool.referencedOf.put(standIn, 2_684_354_560L);
                int reads = pool.reads;
                HostShell.SHELLS.install(row -> unelevated(PrivilegedHelper.TOO_OLD));
                Map<String, Object> held = daemon.instances.get(bare);
                lxc.replaceFromBackup(pooled(bare, FakeIncusTransport.SECOND_POOL, 2), export, Map.of(), false,
                    NativeSnapshotSupport.Made.UNNOTED);
                HostShell.SHELLS.install(row -> (script, timeout) -> pool.answer(script));
                pool.state = "running yes\nconsistent no\n";
                Map<String, Object> once = daemon.instances.get(bare);
                lxc.replaceFromBackup(pooled(bare, FakeIncusTransport.SECOND_POOL, 2), export, Map.of(), false,
                    NativeSnapshotSupport.Made.UNNOTED);
                pool.state = "running no\nconsistent yes\n";
                assertThat(List.of(daemon.instances.get(bare) != once, once != held, pool.reads - reads,
                        daemon.instances.containsKey(standIn), rootSize(daemon, bare)))
                    .as("step 13: THE ASSERTION, at its own size put back under helper 29 and on a counting pool,"
                        + " nothing read").containsExactly(true, true, 0, false, "2GiB");
                Map<String, Object> kept = daemon.instances.get(bare);
                Throwable tooBig = catchThrowable(() -> lxc.replaceFromBackup(pooled(bare,
                    FakeIncusTransport.SECOND_POOL, 2), lowered, Map.of(), false, NativeSnapshotSupport.Made.UNNOTED));
                assertThat(say(violationsIn(tooBig).all().get(0).message())).as("step 13: THE ASSERTION, refused")
                    .isEqualTo("What is put back holds 2.5 GB, more than this app's root disk of 2 GB holds with room"
                        + " to spare: raise its size to 3 GB at the least first, then restore again");
                assertThat(List.of(daemon.instances.get(bare) == kept, daemon.instances.containsKey(standIn),
                        rootSize(daemon, bare)))
                    .as("step 13: nothing of the container replaced, the stand-in gone").containsExactly(true, false,
                        "2GiB");
                pool.referencedOf.put(standIn, 418L * MIB);
                lxc.replaceFromBackup(pooled(bare, FakeIncusTransport.SECOND_POOL, 2), lowered, Map.of(), false,
                    NativeSnapshotSupport.Made.UNNOTED);
                assertThat(List.of(daemon.instances.get(bare) == kept, daemon.instances.containsKey(standIn),
                        rootSize(daemon, bare)))
                    .as("step 13: a lowered one that fits is put back, its size kept").containsExactly(false, false,
                        "2GiB");
            } finally {
                HostShell.SHELLS.install(row -> (script, timeout) -> pool.answer(script));
                pool.state = "running no\nconsistent yes\n";
                Files.deleteIfExists(export);
                Files.deleteIfExists(lowered);
                pool.referencedOf.clear();
            }
        } finally {
            pool.quiet();
            HostShell.SHELLS.restoreInstalled(shellsBefore);
        }
    }

    /**
     * (G2, G2b) THE SAVE: a root size saved on a system container of an Incus server reaches it in that save, running
     * or stopped, or the save is refused with nothing stored; an accepted lowering hands the owner exactly the
     * difference, so the record, the ledger and the pool agree after every save. (F2) Through the instance resource
     * (the panel, the assistant's tool) the root is changed before the save's transaction opens; (review of F2) one
     * app's resource saves go one at a time, an undo that failed is said in the refusal, and a save that changes the
     * kind with the size goes the after-save hook's way.
     */
    @Test
    void aRootSizeSavedOnAContainerIsAppliedOrRefusedInTheSave() throws Exception {
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        try (FakeIncusSocket socket = FakeIncusSocket.start()) {
            FakePool pool = new FakePool(socket.daemon);
            pool.referenced = 418L * MIB;
            HostShell.SHELLS.install(row -> (script, timeout) -> pool.answer(script));
            int server = HostFixtures.admittedIncusHost(PREFIX + "incus");
            Models.get(HostModel.class).find().where(HostModel.ID.eq(server))
                .assign(HostModel.INCUS_URL, socket.url()).updateAll();
            try {
                Map<String, Object> settings = new LinkedHashMap<>(settings("images:debian/12", 2));
                settings.put(GuestStoragePool.SETTING, FakeIncusTransport.SECOND_POOL);
                Row row = instanceRow(PREFIX + "saved", SystemContainerKind.ID.toString(), 2);
                row.set(InstanceModel.SETTINGS, settings);
                row.set(InstanceModel.HOST_ID, server);
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
                Models.get(InstanceModel.class).save(row);
                int id = row.get(InstanceModel.ID);
                InstanceService.Resolved resolved = new InstanceService().resolve(id);
                String handle = resolved.runtime().create(resolved.spec());
                socket.daemon.instanceStatus = "Running";
                socket.daemon.rootUsedBytes.put(FakeIncusTransport.SECOND_POOL + "/container/" + handle, 12_603_392L);
                long usedBefore = Quotas.usedOf(DISK_BUCKET);

                // 1. A raise saved on the running container is on its root when the save returns.
                saveRootGb(id, settings, 3);
                assertThat(List.of(rootSize(socket.daemon, handle), Quotas.usedOf(DISK_BUCKET) - usedBefore))
                    .as("step 1: THE ASSERTION, applied in the save, charged the difference")
                    .containsExactly("3GiB", 1L);

                // 2. A lowering below what it holds refuses the save: the record, the ledger and the root stay.
                pool.referenced = 2_684_354_560L;
                assertThat(violationKeyOf(catchThrowable(() -> saveRootGb(id, settings, 2))))
                    .as("step 2: THE ASSERTION, the save refused").isEqualTo("root_disk_below_use");
                assertThat(List.of(RootDisk.declaredGb(InstanceModel.settingsOf(Models.get(InstanceModel.class)
                        .findById(id))), rootSize(socket.daemon, handle), Quotas.usedOf(DISK_BUCKET) - usedBefore))
                    .as("step 2: nothing stored, written or charged").containsExactly(3, "3GiB", 1L);

                // 3. Stopped, above it, the lowering is on Incus and on the pool when the save returns, and the owner
                //    gets back exactly the two GB it gave up: no deploy is left to disagree with the record.
                pool.referenced = 418L * MIB;
                socket.daemon.instanceStatus = "Stopped";
                saveRootGb(id, settings, 1);
                assertThat(List.of(rootSize(socket.daemon, handle), pool.limit(handle),
                        Quotas.usedOf(DISK_BUCKET) - usedBefore))
                    .as("step 3: THE ASSERTION, a stopped lowering on Incus, on the pool and in the ledger")
                    .containsExactly("1GiB", String.valueOf(GIB), -1L);

                // 4. (fourth review) A pool still counting: a raise goes through in the save, unjudged as on origin,
                //    charged, and the save says that the limit was not verified; a lowering, which needs the pool,
                //    refuses the save in its words, the record, the ledger and the root kept. Counted, it is applied.
                pool.state = "running yes\nconsistent no\n";
                List<String> raised = OperationTold.around(() -> {
                    saveRootGb(id, settings, 2);
                    return null;
                }).told().stream().map(line -> say(line)).toList();
                assertThat(List.of(rootSize(socket.daemon, handle), Quotas.usedOf(DISK_BUCKET) - usedBefore))
                    .as("step 4: THE ASSERTION, a raise applied in the save and charged").containsExactly("2GiB", 0L);
                assertThat(raised).as("step 4: and the save says the limit was not verified")
                    .contains("This app's root disk was given 2 GB, and as the pool ssd-pool could not be read, that"
                        + " the limit holds what the root holds was not verified.");
                assertThat(violationKeyOf(catchThrowable(() -> saveRootGb(id, settings, 1))))
                    .as("step 4: THE ASSERTION, a lowering refuses the save").isEqualTo("root_disk_pool_not_counted");
                assertThat(List.of(RootDisk.declaredGb(InstanceModel.settingsOf(Models.get(InstanceModel.class)
                        .findById(id))), rootSize(socket.daemon, handle), Quotas.usedOf(DISK_BUCKET) - usedBefore))
                    .as("step 4: nothing stored, written or charged").containsExactly(2, "2GiB", 0L);
                pool.state = "running no\nconsistent yes\n";
                saveRootGb(id, settings, 1);
                assertThat(List.of(rootSize(socket.daemon, handle), Quotas.usedOf(DISK_BUCKET) - usedBefore))
                    .as("step 4: counted, the lowering is applied").containsExactly("1GiB", -1L);

                // 5. Clearing it stays refused: it frees nothing and would unbook everything.
                assertThat(violationKeyOf(catchThrowable(() -> saveRootGb(id, settings, null))))
                    .as("step 5: a cleared container root").isEqualTo("root_disk_clear");

                // 6. (third review) A native snapshot's restore brings back the root size the snapshot was taken with
                //    (measured on daystrom): the record follows what Incus then holds, through the ledger, and the
                //    restore says so; where the owner's disk quota cannot take the larger size, the restore is
                //    refused before it starts, in words naming the snapshot's size and the quota.
                String snapshotName = "hib-root-three";
                int snapshotId = nativeSnapshot(socket.daemon, handle, id, snapshotName, "3GiB");
                String smallerName = "hib-root-two";
                int smallerId = nativeSnapshot(socket.daemon, handle, id, smallerName, "2GiB");
                try {
                    this.previousDiskCap = Zenit.SETTINGS_VALUES.getValue(
                        HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER);
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER,
                        (int) Quotas.usedOf(DISK_BUCKET) + 1);
                    Throwable over = catchThrowable(() -> new InstanceSnapshots().restore(snapshotId));
                    assertThat(say(violationsIn(over).all().get(0).message()))
                        .as("step 6: THE ASSERTION, refused before it starts, in words naming both")
                        .startsWith("Snapshot " + snapshotName + " of " + PREFIX + "saved brings back the root disk"
                            + " size it was taken with, 3 GB, 2 GB more than its settings keep, and its owner's disk"
                            + " quota of ")
                        .endsWith(" has 1 GB left, so nothing was restored. Raise the quota or free disk space first");
                    assertThat(List.of(socket.daemon.restoresTaken.contains(handle + "@" + snapshotName),
                            rootSize(socket.daemon, handle), RootDisk.declaredGb(InstanceModel.settingsOf(
                                Models.get(InstanceModel.class).findById(id))),
                            Quotas.usedOf(DISK_BUCKET) - usedBefore))
                        .as("step 6: nothing restored, stored or charged").containsExactly(false, "1GiB", 1, -1L);
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER,
                        this.previousDiskCap == null ? 0 : this.previousDiskCap);
                    List<Microcopy> said = OperationTold.around(() -> {
                        new InstanceSnapshots().restore(snapshotId);
                        return null;
                    }).told();
                    assertThat(List.of(rootSize(socket.daemon, handle), RootDisk.declaredGb(InstanceModel.settingsOf(
                                Models.get(InstanceModel.class).findById(id))),
                            Quotas.usedOf(DISK_BUCKET) - usedBefore))
                        .as("step 6: THE ASSERTION, the record and the ledger follow the size Incus holds")
                        .containsExactly("3GiB", 3, 1L);
                    assertThat(said.stream().map(line -> say(line)).toList()).as("step 6: and the restore says so")
                        .contains("Snapshot " + snapshotName + " brought back the root disk size it was taken with,"
                            + " 3 GB, instead of a size of 1 GB: the app's settings keep that size now.");

                    // 6b. A snapshot SMALLER than the record (its size raised since) is raised back to the record's
                    //     size right after its restore, through the gate, the record and the ledger as they were, as
                    //     on origin, whose next stopped deploy grew it. Nothing is refused. (Where the pool cannot be
                    //     read, or the root holds more than the record's size: the table of the one rule.)
                    long charged = Quotas.usedOf(DISK_BUCKET) - usedBefore;
                    new InstanceSnapshots().restore(smallerId);
                    assertThat(List.of(socket.daemon.restoresTaken.contains(handle + "@" + smallerName),
                            rootSize(socket.daemon, handle), RootDisk.declaredGb(InstanceModel.settingsOf(
                                Models.get(InstanceModel.class).findById(id))),
                            Quotas.usedOf(DISK_BUCKET) - usedBefore))
                        .as("step 6b: THE ASSERTION, restored, then raised back to the record's size")
                        .containsExactly(true, "3GiB", 3, charged);
                } finally {
                    HardDeletes.byId(Models.get(InstanceSnapshotModel.class), snapshotId);
                    HardDeletes.byId(Models.get(InstanceSnapshotModel.class), smallerId);
                }

                // 7. (F2) THROUGH THE RESOURCE, the writer the panel's form, its cells and ResourceWrites.update share:
                //    the root is changed BEFORE the save's transaction opens. While a slow daemon is being asked, a
                //    write of another thread to the database is not blocked AT ALL (the daemon's own thread makes it
                //    and the save goes on only once the daemon answers), and no transaction is open on the saving
                //    thread; the row is written after, charged the difference.
                Model instances = Models.get(InstanceModel.class);
                Panel panel = ApiConduits.adminPanel();
                PanelResource<Row> resource = Objects.requireNonNull(CmsSupport.declaredRowEntry(panel,
                    HohenheimSlugs.INSTANCES));
                AccessContext operator = TenantConduits.operator();
                Row other = instanceRow(PREFIX + "other", SystemContainerKind.ID.toString(), null);
                instances.save(other);
                List<Boolean> transactionOpen = new CopyOnWriteArrayList<>();
                pool.onRead = reads -> transactionOpen.add(instances.getResolvedDatasource().hasActiveTransaction());
                long[] otherMillis = {-1};
                socket.daemon.slowNextEditMs = 1_000;
                socket.daemon.whileSlowEdit = ExecutionContext.wrap(() -> {
                    Now.Stopwatch took = Now.stopwatch();
                    instances.find().where(InstanceModel.ID.eq(other.get(InstanceModel.ID)))
                        .assign(InstanceModel.DESCRIPTION, "not waiting").updateAll();
                    otherMillis[0] = took.elapsedNanos() / 1_000_000;
                });
                long chargedBefore = Quotas.usedOf(DISK_BUCKET);
                updateRootGb(panel, resource, id, 4, operator);
                pool.onRead = null;
                assertThat(otherMillis[0]).as("step 7: THE ASSERTION, another thread's write while the daemon was"
                    + " asked was not blocked at all").isBetween(0L, 999L);
                assertThat(List.of(String.valueOf((Object) instances.findById(other.get(InstanceModel.ID))
                        .get(InstanceModel.DESCRIPTION)), transactionOpen.isEmpty(), transactionOpen.contains(true)))
                    .as("step 7: that write stands, and the pool was read with no transaction open")
                    .containsExactly("not waiting", false, false);
                assertThat(List.of(rootSize(socket.daemon, handle), RootDisk.declaredGb(InstanceModel.settingsOf(
                        instances.findById(id))), Quotas.usedOf(DISK_BUCKET) - chargedBefore))
                    .as("step 7: raised on Incus, then the record written and charged").containsExactly("4GiB", 4, 1L);

                // 8. A save landing during that outside work on an entry this save posts as stored (its name, as the
                //    form posts its whole snapshot) refuses this one STALE inside the write, after the root was
                //    changed: Incus is given back what it held before, the other save stays, nothing is charged.
                String elsewhere = PREFIX + "saved-elsewhere";
                socket.daemon.slowNextEditMs = 1;
                socket.daemon.whileSlowEdit = ExecutionContext.wrap(() -> instances.find()
                    .where(InstanceModel.ID.eq(id)).assign(InstanceModel.NAME, elsewhere).updateAll());
                int writes = socket.daemon.rootSizesWritten.size();
                chargedBefore = Quotas.usedOf(DISK_BUCKET);
                Throwable raced = catchThrowable(() -> updateRootGb(panel, resource, id, 5, operator));
                assertThat(raced).as("step 8: THE ASSERTION, refused as stale").isInstanceOf(DomainRefusal.class);
                assertThat(((DomainRefusal) raced).is(ZenitRefusalReason.STALE)).as("step 8: STALE").isTrue();
                assertThat(List.of(socket.daemon.rootSizesWritten.subList(writes,
                        socket.daemon.rootSizesWritten.size()), rootSize(socket.daemon, handle),
                        InstanceModel.nameOf(instances.findById(id)),
                        RootDisk.declaredGb(InstanceModel.settingsOf(instances.findById(id))),
                        Quotas.usedOf(DISK_BUCKET) - chargedBefore))
                    .as("step 8: written, then put back; the other save stays; nothing charged")
                    .containsExactly(List.of(handle + " 5GiB", handle + " 4GiB"), "4GiB", elsewhere, 4, 0L);

                // 9. A save through the assistant's tool takes the same path: the pool is read with no transaction
                //    open on the server's thread, the root raised, the record written.
                McpHttpSession admin = McpCalls.presetSession(
                    Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)),
                    URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME),
                    TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
                transactionOpen.clear();
                pool.onRead = reads -> transactionOpen.add(instances.getResolvedDatasource().hasActiveTransaction());
                McpHttpSession.Answer told = admin.call("app_system_container_set", Map.of("code",
                    McpCalls.code(InstanceModel.MODEL_ID, id, operator), RootDisk.SETTING, 5));
                pool.onRead = null;
                assertThat(told.error()).as("step 9: saved: " + told.text()).isFalse();
                assertThat(List.of(rootSize(socket.daemon, handle), RootDisk.declaredGb(InstanceModel.settingsOf(
                        instances.findById(id))), transactionOpen.isEmpty(), transactionOpen.contains(true)))
                    .as("step 9: THE ASSERTION, raised before the write, with no transaction open")
                    .containsExactly("5GiB", 5, false, false);
                assertThat(told.text()).as("step 9: and the answer says the save applied it")
                    .contains("This took effect as it was saved, without a restart.").doesNotContain("next deploy");

                // 10. (review of F2) TWO OVERLAPPING SAVES of one app through the resource, both drawn from the
                //     record at 5 GB: A raises it to 10 GB, B to 20 GB, B arriving while the daemon is being asked
                //     for A. B waits at the app's lock until A's row is written, then judges the record as A left it:
                //     Incus is given 10 then 20 GB and nothing is put back, the record and Incus end equal, and the
                //     owner is charged the 15 GB between 5 and 20.
                Row drawn = instances.findById(id);
                AtomicReference<Thread> second = new AtomicReference<>();
                AtomicReference<CompletableFuture<Object>> secondSave = new AtomicReference<>();
                boolean[] waitedItsTurn = {false};
                socket.daemon.slowNextEditMs = 1;
                socket.daemon.whileSlowEdit = ExecutionContext.wrap(() -> {
                    Runnable saveB = ExecutionContext.wrap(() -> updateRootGb(panel, resource, drawn, 20, operator));
                    secondSave.set(ThreadWaits.started("root-disk-second-save", second, () -> {
                        saveB.run();
                        return null;
                    }));
                    waitedItsTurn[0] = ThreadWaits.blocked(second.get(), Duration.ofSeconds(10), thread -> Arrays
                        .stream(thread.getStackTrace())
                        .anyMatch(frame -> frame.getClassName().equals(KeyedLocks.class.getName())));
                });
                writes = socket.daemon.rootSizesWritten.size();
                chargedBefore = Quotas.usedOf(DISK_BUCKET);
                updateRootGb(panel, resource, drawn, 10, operator);
                secondSave.get().get(30, TimeUnit.SECONDS);
                assertThat(waitedItsTurn[0]).as("step 10: B waited at the app's lock while the daemon was asked for A")
                    .isTrue();
                assertThat(List.of(socket.daemon.rootSizesWritten.subList(writes,
                        socket.daemon.rootSizesWritten.size()), rootSize(socket.daemon, handle),
                        RootDisk.declaredGb(InstanceModel.settingsOf(instances.findById(id))),
                        Quotas.usedOf(DISK_BUCKET) - chargedBefore))
                    .as("step 10: THE ASSERTION, one save after the other: the record and Incus equal, charged once")
                    .containsExactly(List.of(handle + " 10GiB", handle + " 20GiB"), "20GiB", 20, 15L);

                // 11. (review of F2) AN UNDO THAT FAILS is said in the refusal the operator reads: a raise to 25 GB is
                //     refused STALE after Incus took it (a rename landed meanwhile), and the daemon refuses putting
                //     20 GB back. The refusal keeps its reason and says that the root stays at 25 GB on the server
                //     and that saving the size again applies it; nothing is charged. Saving 25 GB again does apply
                //     it: the record and Incus agree, charged the 5 GB.
                AtomicBoolean armed = new AtomicBoolean();
                socket.daemon.slowNextEditMs = 1;
                socket.daemon.whileSlowEdit = ExecutionContext.wrap(() -> {
                    instances.find().where(InstanceModel.ID.eq(id)).assign(InstanceModel.NAME, PREFIX + "renamed")
                        .updateAll();
                    // The next pool read is this save's read-back, after its write: the next write is its undo's.
                    pool.onRead = reads -> {
                        if (armed.compareAndSet(false, true)) {
                            socket.daemon.refusedInstanceEdits.add("Failed to update the root device");
                        }
                    };
                });
                chargedBefore = Quotas.usedOf(DISK_BUCKET);
                Throwable unput = catchThrowable(() -> updateRootGb(panel, resource, id, 25, operator));
                pool.onRead = null;
                assertThat(unput).as("step 11: refused").isInstanceOf(DomainRefusal.class);
                assertThat(((DomainRefusal) unput).is(ZenitRefusalReason.STALE)).as("step 11: still as stale").isTrue();
                assertThat(say(((DomainRefusal) unput).shown()))
                    .as("step 11: THE ASSERTION, the refusal says where the root stays and how to apply it")
                    .contains(" Putting the root disk's size back failed too (Incus did not do it: ")
                    .endsWith("): it stays at a size of 25 GB on the server while this app's settings keep a size of"
                        + " 20 GB, and saving the size again applies it");
                assertThat(List.of(rootSize(socket.daemon, handle), RootDisk.declaredGb(InstanceModel.settingsOf(
                        instances.findById(id))), Quotas.usedOf(DISK_BUCKET) - chargedBefore))
                    .as("step 11: Incus above the record, nothing charged").containsExactly("25GiB", 20, 0L);
                updateRootGb(panel, resource, id, 25, operator);
                assertThat(List.of(rootSize(socket.daemon, handle), RootDisk.declaredGb(InstanceModel.settingsOf(
                        instances.findById(id))), Quotas.usedOf(DISK_BUCKET) - chargedBefore))
                    .as("step 11: saved again, applied and charged").containsExactly("25GiB", 25, 5L);

                // 12. (review of F2) A save that CHANGES THE KIND with the size does no outside work before its
                //     transaction, as what Incus is asked is resolved from the record, which still names the old kind.
                //     An app stored as a virtual machine, not deployed as one (its container stands for the one its
                //     first deploy as a system container makes), is turned into a system container with a root size
                //     by the assistant's tool (AppKindWrites.changed): the after-save hook brings the size to the
                //     container inside the save's transaction, as on origin, so the record and Incus agree.
                Row turned = instanceRow(PREFIX + "turned", SystemContainerKind.ID.toString(), null);
                turned.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
                turned.set(InstanceModel.HOST_ID, server);
                instances.save(turned);
                int turnedId = turned.get(InstanceModel.ID);
                InstanceService.Resolved asContainer = new InstanceService().resolve(turnedId);
                String turnedHandle = asContainer.runtime().create(asContainer.spec());
                instances.find().where(InstanceModel.ID.eq(turnedId)).assign(InstanceModel.KIND, VmKind.ID.toString())
                    .updateAll();
                transactionOpen.clear();
                pool.onRead = reads -> transactionOpen.add(instances.getResolvedDatasource().hasActiveTransaction());
                McpHttpSession.Answer turnedTold = admin.call("app_system_container_set", Map.of("code",
                    McpCalls.code(InstanceModel.MODEL_ID, turnedId, operator), KindSettingsWrites.CHANGE_KIND, true,
                    RootDisk.SETTING, 3));
                pool.onRead = null;
                assertThat(turnedTold.error()).as("step 12: turned: " + turnedTold.text()).isFalse();
                Row nowTurned = instances.findById(turnedId);
                assertThat(List.of(String.valueOf((Object) nowTurned.get(InstanceModel.KIND)),
                        RootDisk.declaredGb(InstanceModel.settingsOf(nowTurned)), rootSize(socket.daemon, turnedHandle),
                        transactionOpen.contains(true)))
                    .as("step 12: THE ASSERTION, the size reached the container inside the save's transaction")
                    .containsExactly(SystemContainerKind.ID.toString(), 3, "3GiB", true);
            } finally {
                pool.quiet();
                Model instances = Models.get(InstanceModel.class);
                for (Row row : instances.find().withTrashed().where(InstanceModel.NAME.startsWith(PREFIX)).all()) {
                    HardDeletes.byId(instances, row.get(InstanceModel.ID));
                }
                HardDeletes.byId(Models.get(HostModel.class), server);
            }
        } finally {
            HostShell.SHELLS.restoreInstalled(shellsBefore);
        }
    }

    /**
     * (fourth review of 2026-12-08) THE ONE RULE where the pool cannot be read, one row per case: a lowering (at a
     * save, or a restore under a size lowered since its backup) needs the pool and is refused without it; everything
     * origin 930161f5d did proceeds as origin did and says that the limit was not verified, and is refused or kept
     * only where the pool CAN be read and says the size is below what the root holds. The last rows: a pool of
     * another driver or one the daemon does not list is grown as on origin, a snapshot whose size could not be read
     * first is restored and followed, and a lowering the guest outgrew between the judging read and the write is put
     * back.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("oneRule")
    void aPoolThatCannotBeReadRefusesOnlyALowering(String row, RuleCase run, List<Object> expected) throws Exception {
        HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
        RuleWorld world = new RuleWorld();
        try {
            assertThat(run.observe(world)).as(row).containsExactlyElementsOf(expected);
        } finally {
            world.pool.quiet();
            HostShell.SHELLS.restoreInstalled(shellsBefore);
            for (Path file : world.files) {
                Files.deleteIfExists(file);
            }
        }
    }

    /** Each row: the case, what it does to a fresh container, and what it must observe. */
    static Stream<Arguments> oneRule() {
        String counting = "running yes\nconsistent no\n";
        String inconsistent = "running no\nconsistent no\n";
        long beyond = 3_758_096_384L;
        return Stream.of(
            Arguments.of("1. a raise at the save, helper 29: written, said unverified", (RuleCase) world -> {
                world.made(2, "Running").helper29();
                return List.of(world.outcome(() -> world.save(3, 2)), world.size(), world.toldLine("This app's"));
            }, List.of("done", "3GiB", unverified("ssd-pool", 3))),
            Arguments.of("2. a raise at the save, read below what the root holds: refused", (RuleCase) world -> {
                world.made(2, "Running").pool.referenced = beyond;
                return List.of(world.outcome(() -> world.save(3, 2)), world.size(), world.toldLine("This app's"));
            }, List.of("refused root_disk_below_use", "2GiB", "none")),
            Arguments.of("3. a first size at the save (stopped), counting: written, said", (RuleCase) world -> {
                world.made(null, "Stopped").pool.state = counting;
                return List.of(world.outcome(() -> world.save(3, null)), world.size(), world.toldLine("This app's"));
            }, List.of("done", "3GiB", unverified("ssd-pool", 3))),
            Arguments.of("4. a first size at the save, read below what the root holds: refused", (RuleCase) world -> {
                world.made(null, "Running").pool.referenced = 2_684_354_560L;
                return List.of(world.outcome(() -> world.save(2, null)), world.size());
            }, List.of("refused root_disk_below_use", "none")),
            Arguments.of("5. a stopped deploy's raise, inconsistent: written, said", (RuleCase) world -> {
                world.made(2, "Stopped").pool.state = inconsistent;
                return List.of(world.outcome(() -> world.deploy(3)), world.size(), world.toldLine("This app's"));
            }, List.of("done", "3GiB", unverified("ssd-pool", 3))),
            Arguments.of("6. a stopped deploy's raise, below what the root holds: kept, said", (RuleCase) world -> {
                world.made(2, "Stopped").pool.referenced = beyond;
                return List.of(world.outcome(() -> world.deploy(3)), world.size(), world.toldLine("The root disk"));
            }, List.of("done", "2GiB", "The root disk keeps a size of 2 GB, not the 3 GB its settings ask: This"
                + " app's root disk holds 3.5 GB, so its size can be 4 GB at the least: with less, its writes fail")),
            Arguments.of("7. a repair, the pool inconsistent at its second write: written, said", (RuleCase) world -> {
                world.made(2, "Running");
                int lost = world.daemon.rootSizesWritten.size();
                world.pool.lostAt = lost;
                world.pool.onRead = reads -> {
                    if (reads == 3) {
                        world.pool.state = inconsistent;
                    }
                };
                return List.of(world.outcome(() -> world.save(2, 2)), world.size(), world.toldLine("This app's"),
                    List.copyOf(world.daemon.rootSizesWritten.subList(lost, world.daemon.rootSizesWritten.size())));
            }, List.of("done", "2GiB", unverified("ssd-pool", 2), List.of(PREFIX + "rule 3GiB", PREFIX + "rule 2GiB"))),
            Arguments.of("8. a repair, read below what the root holds: kept, said", (RuleCase) world -> {
                world.made(1, "Running");
                world.pool.lostAt = world.daemon.rootSizesWritten.size();
                world.pool.referenced = 1_610_612_736L;
                return List.of(world.outcome(() -> world.save(1, 1)), world.size());
            }, List.of("refused root_disk_lost_below_use", "1GiB")),
            Arguments.of("9. the raise-back after a snapshot's restore, counting: written, said", (RuleCase) world ->
                restoredOnServer(world, 3, "2GiB", pool -> pool.state = counting, false, "This app's"),
                List.of(true, "3GiB", 3, unverified("ssd-pool", 3))),
            Arguments.of("10. the raise-back, read below what the root holds: kept, said", (RuleCase) world ->
                restoredOnServer(world, 3, "2GiB", pool -> pool.referenced = beyond, false, "Snapshot "),
                List.of(true, "2GiB", 3, "Snapshot hib-rule brought back the root disk size it was taken with, 2 GB,"
                    + " smaller than the 3 GB its settings keep, and raising it again did not work (This app's root"
                    + " disk holds 3.5 GB, so its size can be 4 GB at the least: with less, its writes fail): Incus"
                    + " holds the smaller size, and saving the size applies it.")),
            Arguments.of("11. a restore of a backup carrying no size, quotas off: put back, said", (RuleCase) world -> {
                world.made(2, "Running");
                Path backup = world.backup(null);
                world.pool.state = "running no\nconsistent off\n";
                world.pool.figures = "figures none\n";
                return List.of(world.outcome(() -> world.restore(backup, 2)), world.size(),
                    world.toldLine("What was put back"), world.daemon.instances.containsKey(world.standIn()));
            }, List.of("done", "2GiB", "What was put back was not weighed against this app's root disk of 2 GB, as"
                + " the pool ssd-pool could not be read, so that it fits within its limit was not verified.", false)),
            Arguments.of("12. a restore of a backup carrying no size, read below what it holds: refused",
                (RuleCase) world -> {
                    world.made(2, "Running");
                    Path backup = world.backup(null);
                    world.pool.referencedOf.put(world.standIn(), 2_684_354_560L);
                    Map<String, Object> held = world.daemon.instances.get(world.ct);
                    return List.of(world.outcome(() -> world.restore(backup, 2)), world.size(),
                        world.daemon.instances.get(world.ct) == held);
                }, List.of("refused root_disk_restore_below", "2GiB", true)),
            Arguments.of("13. a lowering at the save, helper 29: refused in its words", (RuleCase) world -> {
                world.made(2, "Running").helper29();
                int written = world.daemon.rootSizesWritten.size();
                String outcome = world.outcome(() -> world.save(1, 2));
                Row local = Models.get(HostModel.class).findById(HostModel.localHostId());
                return List.of(outcome, world.size(), world.daemon.rootSizesWritten.size() - written,
                    world.refusal.replace(PrivilegedHelperCheck.levelCommand(local), "<command>"));
            }, List.of("refused root_disk_limit_unread", "2GiB", 0, "The privileged helper of this server is older"
                + " than this Hohenheim and cannot read the limit of this app's root disk on the pool ssd-pool yet"
                + " (that needs version 30). Bring the helper level with the installer (<command>)")),
            Arguments.of("14. a lowering at the save, counting: refused", (RuleCase) world -> {
                world.made(2, "Running").pool.state = counting;
                return List.of(world.outcome(() -> world.save(1, 2)), world.size());
            }, List.of("refused root_disk_pool_not_counted", "2GiB")),
            Arguments.of("15. a restore under a size lowered since, helper 29: refused", (RuleCase) world -> {
                world.made(2, "Running");
                Path backup = world.backup("4GiB");
                world.helper29();
                Map<String, Object> held = world.daemon.instances.get(world.ct);
                return List.of(world.outcome(() -> world.restore(backup, 2)), world.size(),
                    world.daemon.instances.get(world.ct) == held);
            }, List.of("refused root_disk_limit_unread", "2GiB", true)),
            Arguments.of("16. a lowering the guest outgrew between the reads: put back, refused naming both",
                (RuleCase) world -> {
                    world.made(2, "Running");
                    int written = world.daemon.rootSizesWritten.size();
                    world.pool.onRead = reads -> {
                        if (reads == 2) {
                            world.pool.referenced = 1_610_612_736L;
                        }
                    };
                    String outcome = world.outcome(() -> world.save(1, 2));
                    return List.of(outcome, world.refusal, world.size(), List.copyOf(world.daemon.rootSizesWritten
                        .subList(written, world.daemon.rootSizesWritten.size())));
                }, List.of("refused root_disk_put_back", "The root disk holds a size of 2 GB again, as before the"
                    + " save. Why: While its size was being changed, this app's root disk came to hold 1.5 GB, more than"
                    + " the 1 GB it was given", "2GiB", List.of(PREFIX + "rule 1GiB", PREFIX + "rule 2GiB"))),
            Arguments.of("17. a pool the daemon does not list: a raise waits for the stopped deploy, which grows it,"
                + " said", (RuleCase) world -> {
                    world.made(2, "Running").unlisted();
                    String saved = world.outcome(() -> world.save(3, 2));
                    String sizeSaved = world.size();
                    world.daemon.instanceStatus = "Stopped";
                    return List.of(saved, sizeSaved, world.outcome(() -> world.deploy(3)), world.size(),
                        world.toldLine("This app's"));
                }, List.of("done", "2GiB", "done", "3GiB", unverified("gone-pool", 3))),
            Arguments.of("18. a pool the daemon does not list: a lowering refused", (RuleCase) world -> {
                world.made(2, "Running").unlisted();
                return List.of(world.outcome(() -> world.save(1, 2)), world.size());
            }, List.of("refused root_disk_pool_unknown", "2GiB")),
            Arguments.of("19. a pool of another driver: a first size waits for the stopped deploy, which writes it",
                (RuleCase) world -> {
                    world.pool(null).made(null, "Running");
                    String saved = world.outcome(() -> world.save(3, null));
                    String sizeSaved = world.size();
                    world.daemon.instanceStatus = "Stopped";
                    return List.of(saved, sizeSaved, world.outcome(() -> world.deploy(3)), world.size(),
                        world.toldLine("This app's"));
                }, List.of("done", "none", "done", "3GiB", "none")),
            Arguments.of("20. a snapshot whose size could not be read first: restored, the record follows",
                (RuleCase) world -> restoredOnServer(world, 1, "3GiB", pool -> { }, true, "Snapshot "),
                List.of(true, "3GiB", 3, "Snapshot hib-rule brought back the root disk size it was taken with, 3 GB,"
                    + " instead of a size of 1 GB: the app's settings keep that size now.")));
    }

    /** @return the sentence of a size given on a pool that could not be read */
    private static String unverified(String pool, int gb) {
        return "This app's root disk was given " + gb + " GB, and as the pool " + pool + " could not be read, that"
            + " the limit holds what the root holds was not verified.";
    }

    /** What one row of the one rule does to its world, and what it observed. */
    @FunctionalInterface
    interface RuleCase {
        List<Object> observe(RuleWorld world) throws Exception;
    }

    /** Host work a row runs and judges by its outcome. */
    @FunctionalInterface
    interface Work {
        void run() throws Exception;
    }

    /**
     * One container on a fake daemon, its btrfs pool answering through {@link FakePool}, for one row of the one rule:
     * what its saves, deploys and restores tell is kept, so is the words of a refusal.
     */
    static final class RuleWorld {

        final FakeIncusTransport daemon = new FakeIncusTransport();
        final IncusInstanceRuntime lxc = new IncusInstanceRuntime(new IncusClient(this.daemon), Egress.OPEN,
            IncusWorkloadType.CONTAINER, null);
        final FakePool pool = new FakePool(this.daemon);
        final String ct = PREFIX + "rule";
        final List<String> told = Collections.synchronizedList(new ArrayList<>());
        final List<Path> files = new ArrayList<>();
        String storagePool = FakeIncusTransport.SECOND_POOL;
        String refusal = "none";
        final ProgressSink run = new ForwardingProgressSink() {
            @Override
            public @NonNull ProgressSink progressTarget() {
                return ProgressSink.SILENT;
            }

            @Override
            public void reportProgressMessage(@NonNull String message) {
                RuleWorld.this.told.add(message);
            }
        };

        RuleWorld() {
            this.pool.referenced = 418L * MIB;
            HostShell.SHELLS.install(row -> (script, timeout) -> this.pool.answer(script));
        }

        /** Puts the container on {@code name}, null for the daemon's default pool, of another driver. */
        RuleWorld pool(String name) {
            this.storagePool = name;
            return this;
        }

        /** Makes the container with root size {@code size} (null for none), then reports it in {@code status}. */
        RuleWorld made(Integer size, String status) throws IOException {
            this.lxc.create(pooled(this.ct, this.storagePool, size));
            this.daemon.instanceStatus = status;
            return this;
        }

        /** The server's helper is version 29, too old to read a root. */
        void helper29() {
            HostShell.SHELLS.install(row -> unelevated(PrivilegedHelper.TOO_OLD));
        }

        /** Moves the container's root to a pool the daemon does not list. */
        void unlisted() {
            Map<String, Object> devices = new LinkedHashMap<>(asMap(this.daemon.instances.get(this.ct).get("devices")));
            Map<String, Object> root = new LinkedHashMap<>(asMap(devices.get("root")));
            root.put("pool", "gone-pool");
            devices.put("root", root);
            this.daemon.instances.get(this.ct).put("devices", devices);
        }

        void save(int size, Integer kept) throws IOException {
            this.lxc.changeRootDisk(pooled(this.ct, this.storagePool, size), size, kept,
                RootDiskSizeSupport.SAVE_BOUND);
        }

        void deploy(int size) throws IOException {
            this.lxc.create(pooled(this.ct, this.storagePool, size), this.run);
        }

        void restore(Path backup, int size) throws IOException {
            this.lxc.replaceFromBackup(pooled(this.ct, this.storagePool, size), backup, Map.of(), false,
                NativeSnapshotSupport.Made.UNNOTED);
        }

        String standIn() {
            return this.ct + "-restoring";
        }

        /** @return a backup of the container as it is, its root size {@code size} (null for none) */
        Path backup(String size) throws IOException {
            Map<String, Object> definition = new LinkedHashMap<>(this.daemon.instances.get(this.ct));
            Map<String, Object> devices = new LinkedHashMap<>(asMap(definition.get("devices")));
            Map<String, Object> root = new LinkedHashMap<>(asMap(devices.get("root")));
            if (size == null) {
                root.remove("size");
            } else {
                root.put("size", size);
            }
            devices.put("root", root);
            definition.put("devices", devices);
            Path file = Files.createTempFile("hohenheim-root-rule", ".json");
            this.files.add(file);
            Files.writeString(file, Json.stringify(definition));
            return file;
        }

        /** @return "done", or "refused" and the refusal's key, its words kept; what the work told kept */
        String outcome(Work work) {
            Throwable thrown = catchThrowable(() -> this.told.addAll(OperationTold.around(() -> {
                try {
                    work.run();
                } catch (RuntimeException unchecked) {
                    throw unchecked;
                } catch (Exception checked) {
                    throw new IllegalStateException(checked);
                }
                return null;
            }).told().stream().map(line -> say(line)).toList()));
            if (thrown == null) {
                return "done";
            }
            Microcopy words = violationsIn(thrown).all().get(0).message();
            this.refusal = say(words);
            return "refused " + words.key();
        }

        /** @return the root size the daemon holds, "none" for none */
        String size() {
            return asMap(this.daemon.instances.get(this.ct).get("devices")).get("root") instanceof Map<?, ?> root
                && root.get("size") != null ? String.valueOf(root.get("size")) : "none";
        }

        /** @return the first line told that starts with {@code start}, "none" for none */
        String toldLine(String start) {
            synchronized (this.told) {
                return this.told.stream().filter(line -> line.startsWith(start)).findFirst().orElse("none");
            }
        }
    }

    /**
     * Restores a native snapshot holding {@code snapshotSize} onto a stopped container of an Incus server whose
     * record keeps {@code recorded}, the pool as {@code condition} leaves it; {@code sizeUnread} fails the daemon's
     * read of the snapshot's size before the restore.
     *
     * @return whether it was restored, the root size Incus holds, the record's, and the first line told starting with
     *         {@code start}
     */
    private static List<Object> restoredOnServer(RuleWorld world, int recorded, String snapshotSize,
                                                 Consumer<FakePool> condition, boolean sizeUnread, String start)
            throws IOException {
        try (FakeIncusSocket socket = FakeIncusSocket.start()) {
            FakePool pool = new FakePool(socket.daemon);
            pool.referenced = 418L * MIB;
            HostShell.SHELLS.install(row -> (script, timeout) -> pool.answer(script));
            int server = HostFixtures.admittedIncusHost(PREFIX + "rule-incus");
            Models.get(HostModel.class).find().where(HostModel.ID.eq(server))
                .assign(HostModel.INCUS_URL, socket.url()).updateAll();
            Integer snapshotId = null;
            try {
                Map<String, Object> settings = new LinkedHashMap<>(settings("images:debian/12", recorded));
                settings.put(GuestStoragePool.SETTING, FakeIncusTransport.SECOND_POOL);
                Row row = instanceRow(PREFIX + "rule-saved", SystemContainerKind.ID.toString(), recorded);
                row.set(InstanceModel.SETTINGS, settings);
                row.set(InstanceModel.HOST_ID, server);
                row.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
                Models.get(InstanceModel.class).save(row);
                int id = row.get(InstanceModel.ID);
                InstanceService.Resolved resolved = new InstanceService().resolve(id);
                String handle = resolved.runtime().create(resolved.spec());
                // Stopped, as a restore of a running one ends in a start the fake daemon's NICs cannot answer.
                socket.daemon.instanceStatus = "Stopped";
                socket.daemon.rootUsedBytes.put(FakeIncusTransport.SECOND_POOL + "/container/" + handle, 12_603_392L);
                int taken = nativeSnapshot(socket.daemon, handle, id, "hib-rule", snapshotSize);
                snapshotId = taken;
                condition.accept(pool);
                if (sizeUnread) {
                    // The first read asks whether the snapshot exists; the second, failing, its size.
                    socket.daemon.failSnapshotReadAfter = 1;
                }
                world.outcome(() -> new InstanceSnapshots().restore(taken));
                return List.of(socket.daemon.restoresTaken.contains(handle + "@hib-rule"),
                    rootSize(socket.daemon, handle), RootDisk.declaredGb(InstanceModel.settingsOf(
                        Models.get(InstanceModel.class).findById(id))), world.toldLine(start));
            } finally {
                pool.quiet();
                if (snapshotId != null) {
                    HardDeletes.byId(Models.get(InstanceSnapshotModel.class), snapshotId);
                }
                Model instances = Models.get(InstanceModel.class);
                for (Row row : instances.find().withTrashed().where(InstanceModel.NAME.startsWith(PREFIX)).all()) {
                    HardDeletes.byId(instances, row.get(InstanceModel.ID));
                }
                HardDeletes.byId(Models.get(HostModel.class), server);
            }
        }
    }

    @Test
    void theRootDiskIsChargedToTheOwnerDiskCapLikeAnAttachedOne() {
        this.previousDiskCap = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER);
        long usedBefore = Quotas.usedOf(DISK_BUCKET);

        // 1. Creating a VM with a 10 GB root charges the SAME bucket an attached disk
        //    would -- the root disk is not a hole in the owner's disk cap.
        Row row = instanceRow(PREFIX + "charged", "hohenheim:vm", 10);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        assertThat(Quotas.usedOf(DISK_BUCKET))
            .as("step 1: the root disk spends 10 GB of the owner's disk cap")
            .isEqualTo(usedBefore + 10);
        assertThat((String) Models.get(InstanceModel.class).findById(id)
                .get(InstanceModel.ROOT_DISK_BUCKET))
            .as("step 1: the charged bucket is stamped on the row")
            .isEqualTo(DISK_BUCKET);

        // 2. Growing the declaration charges only the DELTA.
        Row grown = Models.get(InstanceModel.class).findById(id);
        grown.set(InstanceModel.SETTINGS, settings("alpine/3.22", 14));
        Models.get(InstanceModel.class).save(grown);
        assertThat(Quotas.usedOf(DISK_BUCKET))
            .as("step 2: growing 10 -> 14 charges 4 more, not 14 more")
            .isEqualTo(usedBefore + 14);

        // 3. Shrinking the DECLARATION is refused at the write, not just at deploy:
        //    the volume stays 14 GB either way, so releasing the difference would let
        //    the owner's cap permit storage the host has already handed out.
        Row shrunk = Models.get(InstanceModel.class).findById(id);
        shrunk.set(InstanceModel.SETTINGS, settings("alpine/3.22", 6));
        assertThat(violationKeyOf(catchThrowable(() ->
            Models.get(InstanceModel.class).save(shrunk))))
            .as("step 3: a shrink is refused by name").isEqualTo("root_disk_shrink");
        Row cleared = Models.get(InstanceModel.class).findById(id);
        cleared.set(InstanceModel.SETTINGS, settings("alpine/3.22", null));
        assertThat(violationKeyOf(catchThrowable(() ->
            Models.get(InstanceModel.class).save(cleared))))
            .as("step 3: and so is CLEARING it -- a blank field frees no storage")
            .isEqualTo("root_disk_shrink");
        assertThat(Quotas.usedOf(DISK_BUCKET))
            .as("step 3: neither refusal moved the charge").isEqualTo(usedBefore + 14);

        // 4. An edit that carries no settings at all must not read as "cleared" and
        //    hand the whole charge back (the partial-CMS-update trap).
        Row renamed = Models.get(InstanceModel.class).createEmptyRow();
        renamed.set(InstanceModel.ID, id);
        renamed.set(InstanceModel.NAME, PREFIX + "charged-renamed");
        Models.get(InstanceModel.class).save(renamed);
        assertThat(Quotas.usedOf(DISK_BUCKET))
            .as("step 4: a settings-less edit leaves the charge exactly where it was")
            .isEqualTo(usedBefore + 14);

        // 5. Over the cap is the NAMED refusal, and the refused write spends nothing.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER,
            (int) Quotas.usedOf(DISK_BUCKET) + 2);
        Row over = Models.get(InstanceModel.class).findById(id);
        over.set(InstanceModel.SETTINGS, settings("alpine/3.22", 40));
        assertThat(violationKeyOf(catchThrowable(() ->
            Models.get(InstanceModel.class).save(over))))
            .as("step 5: over-cap is the same named refusal an attached disk gets")
            .isEqualTo("disk_quota_reached");
        assertThat(Quotas.usedOf(DISK_BUCKET))
            .as("step 5: the refused write spent nothing").isEqualTo(usedBefore + 14);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER,
            this.previousDiskCap == null ? 0 : this.previousDiskCap);

        // 6. The soft-delete transition hands the charge back -- InstanceService.destroy
        //    soft-deletes through save(), so the remove hooks never fire there.
        Models.get(InstanceModel.class).delete(id);
        assertThat(Quotas.usedOf(DISK_BUCKET))
            .as("step 6: destroying the instance released its root disk")
            .isEqualTo(usedBefore);
    }

    @Test
    void anUnusableOrUnenforceableDeclarationIsRefusedByName() {
        // 1. POSITIVE ANCHOR: a valid declaration on a tier that CAN enforce it is
        //    accepted, so the refusals below are refusing something specific.
        Row good = instanceRow(PREFIX + "ok", "hohenheim:vm", 5);
        Models.get(InstanceModel.class).save(good);
        assertThat((Integer) good.get(InstanceModel.ID))
            .as("step 1: an enforceable declaration is accepted").isNotNull();

        // 2. Zero is not "inherit the image", it is a mistake, and it is named.
        Row zero = instanceRow(PREFIX + "zero", "hohenheim:vm", 0);
        assertThat(violationKeyOf(catchThrowable(() ->
            Models.get(InstanceModel.class).save(zero))))
            .as("step 2: a non-positive size is refused by name")
            .isEqualTo("root_disk_invalid");

        // 3. So is a value that is not a number at all.
        Row bogus = instanceRow(PREFIX + "bogus", "hohenheim:vm", null);
        Map<String, Object> settings = new LinkedHashMap<>(settings("alpine/3.22", null));
        settings.put(RootDisk.SETTING, "as big as possible");
        bogus.set(InstanceModel.SETTINGS, settings);
        assertThat(violationKeyOf(catchThrowable(() ->
            Models.get(InstanceModel.class).save(bogus))))
            .as("step 3: an unparseable size is refused by name")
            .isEqualTo("root_disk_invalid");

        // 4. THE ITEM'S CORE REFUSAL: a kind whose driver cannot enforce a root quota
        //    may not carry the number at all -- not even programmatically. Charging an
        //    owner for a limit nothing applies is the paper limit in ledger form.
        Row docker = instanceRow(PREFIX + "docker", "hohenheim:docker_container", 20);
        assertThat(violationKeyOf(catchThrowable(() ->
            Models.get(InstanceModel.class).save(docker))))
            .as("step 4: a tier that cannot enforce a root quota refuses the declaration")
            .isEqualTo("root_disk_unsupported");

        // 5. And the same Docker instance WITHOUT the declaration saves fine -- the
        //    refusal is about the root disk, not about docker instances.
        Row plainDocker = instanceRow(PREFIX + "docker-plain", "hohenheim:docker_container", null);
        Models.get(InstanceModel.class).save(plainDocker);
        assertThat((Integer) plainDocker.get(InstanceModel.ID))
            .as("step 5: a docker instance without a root disk is untouched by any of this")
            .isNotNull();
    }


    private static final long MIB = 1024L * 1024;
    private static final long GIB = 1024L * MIB;

    /** @return the id of a native snapshot's record, the fake daemon holding it at {@code size} */
    private static int nativeSnapshot(FakeIncusTransport daemon, String handle, int appId, String name, String size) {
        daemon.snapshotDefinitions.put(handle + "/" + name, Map.of("name", name, "devices", Map.of("root",
            Map.of("type", "disk", "path", "/", "pool", FakeIncusTransport.SECOND_POOL, "size", size))));
        Row snapshot = Models.get(InstanceSnapshotModel.class).createEmptyRow();
        snapshot.set(InstanceSnapshotModel.INSTANCE_ID, appId);
        snapshot.set(InstanceSnapshotModel.STATUS, InstanceSnapshotModel.STATUS_COMPLETE);
        snapshot.set(InstanceSnapshotModel.NATIVE_NAME, name);
        Models.get(InstanceSnapshotModel.class).save(snapshot);
        return snapshot.get(InstanceSnapshotModel.ID);
    }

    /** Saves the container's settings with this root size through the model directly, as a save outside the panel. */
    private static void saveRootGb(int id, Map<String, Object> settings, Integer rootGb) {
        Map<String, Object> sized = new LinkedHashMap<>(settings);
        if (rootGb == null) {
            sized.remove(RootDisk.SETTING);
        } else {
            sized.put(RootDisk.SETTING, rootGb);
        }
        Row row = Models.get(InstanceModel.class).findById(id);
        row.set(InstanceModel.SETTINGS, sized);
        Models.get(InstanceModel.class).save(row);
    }

    /**
     * Saves the container's root size through the instance resource, as the panel's form and the API write it, its
     * name posted as stored as the form posts its whole snapshot.
     */
    private static void updateRootGb(Panel panel, PanelResource<Row> resource, int id, int rootGb,
                                     AccessContext access) {
        updateRootGb(panel, resource, Models.get(InstanceModel.class).findById(id), rootGb, access);
    }

    /** {@link #updateRootGb(Panel, PanelResource, int, int, AccessContext)} from the record as it was drawn. */
    private static void updateRootGb(Panel panel, PanelResource<Row> resource, Row drawn, int rootGb,
                                     AccessContext access) {
        Map<String, Object> sized = new LinkedHashMap<>(InstanceModel.settingsOf(drawn));
        sized.put(RootDisk.SETTING, rootGb);
        ResourceWrites.update(panel, resource, Objects.requireNonNull(drawn.get(InstanceModel.ID)), drawn,
            Map.of(InstanceModel.SETTINGS.getName(), sized, InstanceModel.NAME.getInputName(),
                InstanceModel.nameOf(drawn)), access);
    }

    private static InstanceSpec pooled(String handle, String pool, Integer rootDiskGb) {
        return InstanceSpec.builder(handle, "alpine/3.22", ResourceLimits.none(),
                new ContainerHardening.Profile("fake", List.of()),
                OwnerLabels.of(InstanceModel.MODEL_ID, Math.abs(handle.hashCode())))
            .rootDiskGb(rootDiskGb)
            .storagePool(pool)
            .build();
    }

    private static String rootSize(FakeIncusTransport daemon, String handle) {
        return String.valueOf(asMap(asMap(daemon.instances.get(handle).get("devices")).get("root")).get("size"));
    }

    /**
     * The btrfs pool a fake root shell answers for: the state of its count, what its roots reference, and the limit it
     * holds on a root from every size Incus was given. Incus writes a size to the pool only where it differs from its
     * config (measured on daystrom); a pool that lost its limits at {@link #lostAt} (the count of writes then, -1 for
     * never) holds none until such a write, and one frozen at {@link #frozenAt} takes no write after it.
     */
    private static final class FakePool {

        final FakeIncusTransport daemon;
        final List<String> scripts = Collections.synchronizedList(new ArrayList<>());
        volatile String state = "running no\nconsistent yes\n";
        volatile long referenced;
        volatile int lostAt = -1;
        volatile int frozenAt = -1;
        /** Printed instead of the figures where set. */
        volatile String figures;
        /** Told the count of root reads so far, at each one. */
        volatile IntConsumer onRead;
        volatile int reads;
        /** Counted down as a count of the pool starts, where set. */
        volatile CountDownLatch rescanStarted;
        /** Awaited by a count of the pool before it answers, where set. */
        volatile CountDownLatch rescanHeld;
        /** The state a count of the pool leaves, where set. */
        volatile String afterRescan;
        /** What a named root references where it differs from {@link #referenced}: a restore's stand-in. */
        final Map<String, Long> referencedOf = new ConcurrentHashMap<>();

        FakePool(FakeIncusTransport daemon) {
            this.daemon = daemon;
        }

        HostShell.Result answer(String script) {
            this.scripts.add(script);
            if (script.contains("action=state")) {
                return new HostShell.Result(0, this.state);
            }
            if (script.contains("action=rescan")) {
                CountDownLatch startedCount = this.rescanStarted;
                if (startedCount != null) {
                    startedCount.countDown();
                }
                CountDownLatch hold = this.rescanHeld;
                if (hold != null) {
                    ThreadWaits.hold(hold);
                }
                if (this.afterRescan != null) {
                    this.state = this.afterRescan;
                }
                return new HostShell.Result(0, "started\n");
            }
            Matcher named = Pattern.compile("name='([^']+)'").matcher(script);
            if (script.contains("action=root") && named.find()) {
                this.reads++;
                IntConsumer told = this.onRead;
                if (told != null) {
                    told.accept(this.reads);
                }
                String figured = this.figures != null ? this.figures
                    : "referenced " + this.referencedOf.getOrDefault(named.group(1), this.referenced) + "\nlimit "
                    + limit(named.group(1)) + "\n";
                return new HostShell.Result(0, this.state + figured);
            }
            return new HostShell.Result(0, "");
        }

        String limit(String handle) {
            List<String> writes;
            synchronized (this.daemon.rootSizesWritten) {
                writes = List.copyOf(this.daemon.rootSizesWritten);
            }
            int end = this.frozenAt >= 0 ? Math.min(this.frozenAt, writes.size()) : writes.size();
            String config = null;
            String limit = "none";
            for (int index = 0; index <= end; index++) {
                if (index == this.lostAt) {
                    limit = "none";
                }
                if (index == end) {
                    break;
                }
                String write = writes.get(index);
                if (!write.startsWith(handle + " ")) {
                    continue;
                }
                String size = write.substring(handle.length() + 1);
                if (!size.equals(config)) {
                    limit = "none".equals(size) ? "none" : String.valueOf(Long.parseLong(size.replace("GiB", "")) * GIB);
                    config = size;
                }
            }
            return limit;
        }

        /**
         * Leaves the pool counted and waits, a bounded while, until every count asked of it in the background has
         * ended; never fails, so a test's own failure is the one said.
         */
        void quiet() {
            CountDownLatch hold = this.rescanHeld;
            if (hold != null) {
                hold.countDown();
            }
            this.rescanHeld = null;
            this.afterRescan = null;
            this.state = "running no\nconsistent yes\n";
            if (!QuotaCount.awaitCounts(Duration.ofSeconds(15))) {
                System.out.println("=== a background count of the fake pool still ran after 15 s");
            }
        }
    }

    /** @return the refusal a throwable carries, itself or as a cause */
    private static Violations violationsIn(Throwable thrown) {
        for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
            if (cause instanceof Violations violations) {
                return violations;
            }
        }
        throw new AssertionError("no refusal in " + thrown, thrown);
    }
    // -- helpers --------------------------------------------------------------

    private static Map<String, Object> settings(String image, Integer rootDiskGb) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", image);
        if (rootDiskGb != null) {
            settings.put(RootDisk.SETTING, rootDiskGb);
        }
        return settings;
    }

    private static Row instanceRow(String name, String kind, Integer rootDiskGb) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, settings("alpine/3.22", rootDiskGb));
        return row;
    }

    private static InstanceSpec spec(String handle, Integer rootDiskGb) {
        return InstanceSpec.builder(handle, "alpine/3.22", ResourceLimits.none(),
                new ContainerHardening.Profile("fake", List.of()),
                OwnerLabels.of(InstanceModel.MODEL_ID, Math.abs(handle.hashCode())))
            .rootDiskGb(rootDiskGb)
            .build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> devicesOf(FakeIncusTransport daemon) {
        assertThat(daemon.lastCreateBody).as("a create reached the daemon").isNotNull();
        return (Map<String, Object>) daemon.lastCreateBody.get("devices");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        assertThat(value).as("a map on the daemon").isInstanceOf(Map.class);
        return (Map<String, Object>) value;
    }

    /** @return how many of the scripts started a count of the pool */
    private static long rescans(List<String> scripts) {
        return scripts.stream().filter(script -> script.contains("action=rescan")).count();
    }

    /** @return what the server's read says of the pools Hohenheim counts again, each as name and value */
    private static List<String> countingLines(String serverKey) {
        List<String> said = new ArrayList<>();
        for (RecordReadLines.Line line : IncusRootDiskCount.readLines(List.of(serverKey), TenantConduits.operator())
                .getOrDefault(serverKey, List.of())) {
            said.add(line.name() + ": " + line.value());
        }
        return said;
    }

    /** @return a shell of a controller that is no root, whose helper answers every call with {@code answer} */
    private static HostShell unelevated(String answer) {
        return new HostShell() {
            @Override
            public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
                return new Result(1, answer + "\n");
            }

            @Override
            public boolean elevated() {
                return false;
            }
        };
    }

    private static String violationKeyOf(Throwable thrown) {
        assertThat(thrown)
            .as("the write was refused with Violations (a write that SUCCEEDS here means"
                + " the root-disk gate let it through)")
            .isInstanceOf(Violations.class);
        return ((Violations) thrown).all().get(0).message().key();
    }
}
