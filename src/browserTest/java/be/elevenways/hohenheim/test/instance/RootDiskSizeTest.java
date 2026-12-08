package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSettings;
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
import be.elevenways.hohenheim.server.incus.ControllerPresence;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.instance.RootDisk;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusRootDiskCount;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.security.NftRunner;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.protoblast.common.async.ForwardingProgressSink;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.quota.Quotas;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

        // 4a. Growing the stopped machine's root disk changes its size alone: the boot priority it carries above its
        //     install media's (ensureCdrom's stamp) and its pool stay on the device, never rewritten away.
        Map<String, Object> stored = daemon.instances.get(PREFIX + "vm");
        Map<String, Object> storedDevices = new LinkedHashMap<>(asMap(stored.get("devices")));
        Map<String, Object> stamped = new LinkedHashMap<>(asMap(storedDevices.get("root")));
        stamped.put("boot.priority", "10");
        storedDevices.put("root", stamped);
        stored.put("devices", storedDevices);
        daemon.instanceStatus = "Stopped";
        incus.resizeRootDisk(spec(PREFIX + "vm", 25), 25);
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
            //     per poll; then the deploy fails in words naming the pool's state as read and the command.
            String command = "btrfs quota rescan -w /var/lib/incus/storage-pools/ssd-pool";
            scripts.clear();
            daemon.rootUsedBytes.clear();
            counts[0] = false;
            said[0] = "running no\nconsistent no\n";
            Throwable stuck = catchThrowable(() -> count.settle(ct, FakeIncusTransport.SECOND_POOL,
                IncusWorkloadType.CONTAINER));
            assertThat(rescans(scripts)).as("step 4g: THE ASSERTION, two counts at most").isEqualTo(2);
            assertThat(DeployFailure.of(stuck)).as("step 4g: an uncounted root")
                .isEqualTo(DeployFailure.ROOT_DISK_UNCOUNTED);
            assertThat(say(DeployFailure.reasonOf(stuck))).as("step 4g: in words naming the state and the command")
                .isEqualTo("the pool ssd-pool could not count what this app's root disk holds (it said: running no,"
                    + " consistent no), so its size limit would count nothing. Run " + command + " on the server as"
                    + " root, then deploy again");

            // 4d. A count that does not end within its budget fails the deploy the same way; a pool whose quotas are
            //     off fails too, never passes silently.
            scripts.clear();
            said[0] = "running yes\nconsistent no\n";
            Throwable late = catchThrowable(() -> new IncusRootDiskCount(client, null, run, Duration.ZERO)
                .settle(ct, FakeIncusTransport.SECOND_POOL, IncusWorkloadType.CONTAINER));
            assertThat(late).as("step 4d: THE ASSERTION, the deploy fails as an uncounted root")
                .isInstanceOf(DeployFailure.Named.class);
            assertThat(rescans(scripts)).as("step 4d: a count already running is waited for, not started").isZero();
            assertThat(say(DeployFailure.reasonOf(late))).as("step 4d: in words naming the command")
                .isEqualTo("the pool ssd-pool could not count what this app's root disk holds (it said: running yes,"
                    + " consistent no), so its size limit would count nothing. Run " + command + " on the server as"
                    + " root, then deploy again");
            assertThat(DeployFailure.reasonOf(late).resolve(LocaleChain.ofTags("nl"), Zenit.getMessageResolver()))
                .as("step 4d: and in Dutch").contains(command).contains("running yes, consistent no");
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
                    + " count nothing. Give the server an ssh lane, or run " + command + " on the server as root,"
                    + " then deploy again");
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
