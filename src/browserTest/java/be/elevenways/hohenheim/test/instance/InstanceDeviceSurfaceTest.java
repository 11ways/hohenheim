package be.elevenways.hohenheim.test.instance;

import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.hohenheim.instance.InstanceAttachmentOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceVerb;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.server.panel.PartsReads;
import be.elevenways.zenit.cms.server.panel.ResourceVerbs;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.test.PanelEntryViews;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.auth.CapabilityScopes;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.quota.Quotas;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The operator surface over InstanceDevices -- the thing that did not exist. The
 * mechanism was complete, quota-guarded and live-proven while attachDisk / resizeDisk /
 * attachNic / detach had NO production caller: nothing a human or an API client could
 * reach wrote an {@code instance_devices} row.
 *
 * These journeys assert that the surface is the SAME FUNNEL and not a second one: the
 * form and the API both drive the daemon (not just the row), both refuse by the same
 * NAMED identity, and a refusal -- quota, capability or daemon -- leaves NO partial
 * device row and spends nothing in the reservation ledger.
 *
 * AIDEV-NOTE: the daemon is an in-memory DeviceAttachSupport runtime registered as a
 * fake kind (the InstanceMigrationTest shape). It exists so "did the volume actually get
 * created / resized / deleted" is an ASSERTION rather than an inference from a row.
 */
class InstanceDeviceSurfaceTest extends HohenheimTestBase {

    private static final String NAME_PREFIX = "devsurf-";

    /** A real delegated tenant plus its API key: the /api/v1 lane speaks keys only. */
    private static UUID tenantId;
    private static String tenantKey;

    /**
     * A SECOND delegate holding only {@code view} on the same instances, with a key whose
     * scopes deliberately include {@code config} its owner does not hold on any record --
     * so key narrowing can never be the thing that refuses and the RECORD-capability gate
     * is what the authorization journey measures.
     */
    private static UUID viewerId;
    private static String viewerKey;

    /** An admitted INCUS host, because the fake device kind declares that runtime. */
    private static Integer hostId;

    private final List<Integer> instances = new ArrayList<>();
    private Integer previousDiskCap;

    @BeforeAll
    static void registerKind() {
        FakeDeviceDaemon.Kind.register();

        Row host = Models.get(HostModel.class).createEmptyRow();
        host.set(HostModel.NAME, NAME_PREFIX + "host");
        host.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        host.set(HostModel.MODE, HostModel.MODE_LOCAL);
        host.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        host.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        Models.get(HostModel.class).save(host);
        HostFixtures.acknowledgePosture(host);
        hostId = host.get(HostModel.ID);

        tenantId = ApiSupport.user("devsurf-tenant@surface.test", "Device Surface Tenant");
        tenantKey = ApiKeyService.create(tenantId, NAME_PREFIX + "key",
            List.of(CapabilityScopes.format(InstanceModel.MODEL_ID, HohenheimCapabilities.MANAGE)),
            null).plaintext();

        viewerId = ApiSupport.user("devsurf-viewer@surface.test", "Device Surface Viewer");
        viewerKey = ApiKeyService.create(viewerId, NAME_PREFIX + "viewer-key",
            List.of(CapabilityScopes.format(InstanceModel.MODEL_ID, HohenheimCapabilities.VIEW),
                CapabilityScopes.format(InstanceModel.MODEL_ID, HohenheimCapabilities.CONFIG)),
            null).plaintext();
    }

    /** The shared fixture must not leave an admitted incus host behind: InstancePlacement
     *  walks every host row, so a stray one would silently change another class's answers. */
    @AfterAll
    static void removeHost() {
        if (hostId != null) {
            Models.get(HostModel.class).delete(hostId);
            hostId = null;
        }
    }

    @AfterEach
    void cleanUp() {
        FakeDeviceDaemon.refuses = false;
        Model devices = Models.get(InstanceDeviceModel.class);
        for (Row row : devices.find()
                .where(InstanceDeviceModel.NAME.startsWith(NAME_PREFIX)).all()) {
            devices.delete(row.get(InstanceDeviceModel.ID));
        }
        for (Integer id : this.instances) {
            HardDeletes.byId(Models.get(InstanceModel.class), id);
            FakeDeviceDaemon.DAEMON.remove(handleOf(id));
        }
        this.instances.clear();
        if (this.previousDiskCap != null) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER,
                this.previousDiskCap);
            this.previousDiskCap = null;
        }
    }

    private static String handleOf(int instanceId) {
        return FakeDeviceDaemon.handleOf(instanceId);
    }

    private int instanceRecord(String name, String kind) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image"));
        if (FakeDeviceDaemon.Kind.ID.toString().equals(kind)) {
            row.set(InstanceModel.HOST_ID, hostId);
        }
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        this.instances.add(id);
        RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, id,
            HohenheimCapabilities.MANAGE, true);
        return id;
    }

    /** An instance the tenant holds NOTHING on -- the no-existence-oracle lane. */
    private int ungrantedInstance(String name) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, FakeDeviceDaemon.Kind.ID.toString());
        row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image"));
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        this.instances.add(id);
        return id;
    }

    /** A live workload on the fake daemon, so the attach lane is not the ABSENT one. */
    private int deviceCapableInstance(String name) {
        int id = instanceRecord(name, FakeDeviceDaemon.Kind.ID.toString());
        FakeDeviceDaemon.DAEMON.put(handleOf(id), new FakeDeviceDaemon.Workload());
        return id;
    }

    private static List<Row> deviceRows(int instanceId) {
        return Models.get(InstanceDeviceModel.class).find()
            .where(InstanceDeviceModel.INSTANCE_ID.eq(instanceId)).all();
    }

    /**
     * The whole point of the Devices tab: an operator opens an instance, sees a Devices tab,
     * attaches a disk, grows it, and detaches it -- and every one of those acts lands at
     * the DAEMON, not merely in a row.
     */
    @Test
    void theDevicesTabAttachesResizesAndDetachesAtTheDaemon() throws Exception {
        int instanceId = deviceCapableInstance("devsurf-journey");
        int otherId = deviceCapableInstance("devsurf-elsewhere");
        String handle = handleOf(instanceId);
        String device = NAME_PREFIX + "data";

        // 1. The tab EXISTS and offers both attach affordances, each a create UNDER this instance (its fixed parent).
        //    Before this tab there was no page, no link and no route that could write a device row at all.
        HttpResponse<String> tab = adminGet("/admin/instances/" + instanceId + "/page/devices");
        assertThat(tab.statusCode())
            .as("step 1: the Devices tab renders").isEqualTo(200);
        assertThat(tab.body())
            .as("step 1: and it offers attach-disk and attach-NIC under this instance")
            .contains("/admin/instance-devices/new?parent=" + instanceId + "&amp;type=disk")
            .contains("/admin/instance-devices/new?parent=" + instanceId + "&amp;type=nic")
            .as("step 1: under the lead sentence the shared record heading draws")
            .contains("data-cms-tab-lead")
            .contains("Data disks and extra network interfaces attached to this app")
            .as("step 1: and the devices table stands in its own section under its own heading")
            .contains("id=\"devices\"");
        assertThat(texts(tab.body(), "h2")).as("step 1: the devices section's heading").contains("Devices");

        // 1b. The create forms show the instance as the record it is, never a number to type; a NIC form asks no size,
        //     a disk form does (the entries follow DeviceType.details()).
        String nicForm = adminGet("/admin/instance-devices/new?parent=" + instanceId + "&type=nic").body();
        assertThat(nicForm).as("step 1b: the instance is no input of the form").doesNotContain("name=\"instance_id\"")
            .as("step 1b: it reads as the instance's name").contains(">devsurf-journey<");
        assertThat(conditionalHidden(nicForm, "size_gb")).as("step 1b: a NIC form hides the size").isTrue();
        String diskForm = adminGet("/admin/instance-devices/new?parent=" + instanceId + "&type=disk").body();
        assertThat(conditionalHidden(diskForm, "size_gb")).as("step 1b: a disk form shows the size").isFalse();
        assertThat(diskForm).as("step 1b: the disk form is headed by what it attaches").contains("Attach a disk")
            .doesNotContain("New device");
        assertThat(nicForm).as("step 1b: and the NIC form names a network interface")
            .contains("Attach a network interface").doesNotContain("New device");

        // 2. Attaching a disk through the form creates the VOLUME at the daemon, under the instance the create names:
        //    a posted instance_id naming another instance is no part of the write.
        HttpResponse<String> attached = adminPostForm("/admin/instance-devices/new?parent=" + instanceId,
            "instance_id=" + otherId + "&type=disk&name=" + device + "&size_gb=2");
        assertThat(attached.statusCode())
            .as("step 2: the attach form was accepted").isIn(302, 303);
        assertThat(attached.headers().firstValue("location").orElse(""))
            .as("step 2: and lands on the instance's Devices tab, not the device record")
            .contains("/admin/instances/" + instanceId + "/page/devices");
        assertThat(FakeDeviceDaemon.DAEMON.get(handle).disks.get(device))
            .as("step 2: the DAEMON holds a 2 GB volume -- a form that wrote only the row"
                + " would report success and attach nothing")
            .isEqualTo(2);
        assertThat(deviceRows(otherId)).as("step 2: the posted other instance got nothing").isEmpty();
        Row row = deviceRows(instanceId).get(0);
        assertThat((Integer) row.get(InstanceDeviceModel.SIZE_GB))
            .as("step 2: and the desired-state row agrees").isEqualTo(2);

        // 3. Editing the size RESIZES the volume at the daemon; a posted instance never moves the device.
        HttpResponse<String> resized = adminPostEdit(
            "/admin/instance-devices/" + row.get(InstanceDeviceModel.ID),
            "instance_id=" + otherId + "&type=disk&name=" + device + "&size_gb=5");
        assertThat(resized.statusCode())
            .as("step 3: the resize form was accepted").isIn(200, 302, 303);
        assertThat(FakeDeviceDaemon.DAEMON.get(handle).disks.get(device))
            .as("step 3: the daemon volume grew to 5 GB").isEqualTo(5);
        assertThat((Integer) Models.get(InstanceDeviceModel.class).findById(row.get(InstanceDeviceModel.ID))
                .get(InstanceDeviceModel.INSTANCE_ID))
            .as("step 3: and the device stays on its instance").isEqualTo(instanceId);

        // 4. Attaching an extra NIC is the same door.
        HttpResponse<String> nic = adminPostForm("/admin/instance-devices/new?parent=" + instanceId,
            "type=nic&name=" + NAME_PREFIX + "net");
        assertThat(nic.statusCode())
            .as("step 4: the NIC attach was accepted").isIn(200, 302, 303);
        assertThat(FakeDeviceDaemon.DAEMON.get(handle).nics)
            .as("step 4: the daemon carries the extra NIC")
            .contains(NAME_PREFIX + "net");

        // 5. Deleting the row DETACHES at the daemon and DELETES the volume -- the
        //    reason this delete is typed-confirmed destructive rather than a row removal.
        HttpResponse<String> detached = adminPostForm(
            "/admin/instance-devices/" + row.get(InstanceDeviceModel.ID) + "/delete", confirmed(""));
        assertThat(detached.statusCode())
            .as("step 5: the detach was accepted").isIn(200, 302, 303);
        assertThat(FakeDeviceDaemon.DAEMON.get(handle).disks)
            .as("step 5: the volume is GONE at the daemon, not merely unlisted")
            .doesNotContainKey(device);
        assertThat(deviceRows(instanceId))
            .as("step 5: and only the NIC row survives").hasSize(1);
    }

    /**
     * The Devices tab shows each device only the columns meaningful for its type: a disk its size, install media its
     * ISO, a NIC neither, and an ISO name never reads as a size.
     */
    @Test
    void eachDeviceRowFillsOnlyTheColumnsItsTypeDeclares() throws Exception {
        int instanceId = deviceCapableInstance("devsurf-columns");
        InstanceDevices devices = new InstanceDevices();
        devices.attachDisk(instanceId, NAME_PREFIX + "data", 2);
        devices.attachNic(instanceId, NAME_PREFIX + "net");
        devices.attachCdrom(instanceId, NAME_PREFIX + "cd", "debian.iso");

        // 1. The tab draws one row per device under a size AND an install media column.
        HttpResponse<String> tab = adminGet("/admin/instances/" + instanceId + "/page/devices");
        assertThat(tab.statusCode()).as("step 1: the Devices tab renders").isEqualTo(200);
        Map<String, Map<String, String>> rows = deviceTable(tab.body());
        assertThat(rows).as("step 1: one row per device")
            .containsOnlyKeys(NAME_PREFIX + "data", NAME_PREFIX + "net", NAME_PREFIX + "cd");
        assertThat(rows.get(NAME_PREFIX + "data")).as("step 1: the columns, in order")
            .containsOnlyKeys("Name", "Type", "Size", "Install media (ISO volume)");

        // 2. The disk shows its size, in the unit its field declares, and no medium.
        assertThat(rows.get(NAME_PREFIX + "data")).as("step 2: the disk's size, no medium")
            .containsEntry("Size", "2 GB").containsEntry("Install media (ISO volume)", "");

        // 3. The install media shows its ISO under its own column, never under the size.
        assertThat(rows.get(NAME_PREFIX + "cd")).as("step 3: the ISO under install media, no size")
            .containsEntry("Size", "").containsEntry("Install media (ISO volume)", "debian.iso");

        // 4. The NIC declares neither.
        assertThat(rows.get(NAME_PREFIX + "net")).as("step 4: a NIC fills neither column")
            .containsEntry("Size", "").containsEntry("Install media (ISO volume)", "");
    }

    /**
     * The Devices tab's install-media section shows the drive's state and the one change it allows: an empty drive
     * the ISO pick with its attach on one line, a full one the ISO it holds with its detach, never both.
     */
    @Test
    void theInstallMediaSectionOffersTheAttachOrTheDetachNeverBoth() throws Exception {
        int instanceId = deviceCapableInstance("devsurf-media");

        // 1. An empty drive: the section says so and draws the pick and its submit as one inline form, no detach.
        String empty = adminGet("/admin/instances/" + instanceId + "/page/devices").body();
        assertThat(texts(empty, "pl-section-header-lead")).as("step 1: the lead says the drive is empty")
            .anySatisfy(lead -> assertThat(lead).startsWith("The drive is empty."));
        assertThat(empty).as("step 1: the attach is the inline page form")
            .contains("data-cms-page-action-inline")
            .doesNotContain("id=\"detach-media\"");
        // The pick is required since 714359ed8 (an attach requires its ISO), so its label carries the required mark.
        assertThat(texts(empty, "pl-label")).as("step 1: its pick is labelled ISO, required, under the heading")
            .contains("ISO required");

        // 2. A drive holding an ISO: the section names it and offers the detach, and no second attach.
        new InstanceDevices().attachCdrom(instanceId, NAME_PREFIX + "cd", "debian.iso");
        String full = adminGet("/admin/instances/" + instanceId + "/page/devices").body();
        assertThat(texts(full, "pl-section-header-lead")).as("step 2: the lead names the ISO in the drive")
            .anySatisfy(lead -> assertThat(lead).startsWith("debian.iso is in the drive."));
        assertThat(full).as("step 2: the detach is offered, the attach is not")
            .contains("id=\"detach-media\"")
            .doesNotContain("data-cms-page-action-inline");
    }

    /**
     * Detaching the install media on the Devices tab leaves the tab showing an empty drive once the run lands, in the
     * same document: the operator never reloads to learn the cdrom row is gone.
     */
    @Test
    void detachingTheInstallMediaShowsTheEmptyDriveWithoutAReload() {
        int instanceId = deviceCapableInstance("devsurf-detach");
        new InstanceDevices().attachCdrom(instanceId, NAME_PREFIX + "detach-cd", "debian.iso");
        String cdromRow = "pl-table-row:has-text('" + NAME_PREFIX + "detach-cd')";

        // 1. The tab lists the drive's cdrom row and offers the detach.
        navigateToApp("/admin/instances/" + instanceId + "/page/devices");
        waitForHydration();
        page.evaluate("() => { window.__detachJourney = 'same document'; }");
        assertCount(cdromRow, 1, "step 1: the cdrom row is listed");

        // 2. The operator detaches it and confirms in the shell dialog.
        page.locator("#detach-media [data-cms-page-action-submit]").click();
        page.locator("[data-cms-confirm-ok]:visible").click();

        // 3. Once the detach has run, the tab shows the drive empty and the row gone, without a reload.
        page.waitForCondition(() -> page.locator(cdromRow).count() == 0
            && page.locator("pl-section-header-lead:has-text('The drive is empty.')").count() == 1);
        assertThat(deviceRows(instanceId)).as("step 3: the record holds no cdrom row").isEmpty();
        assertThat(page.evaluate("() => window.__detachJourney"))
            .as("step 3: the same document, never a reload").isEqualTo("same document");
    }

    /**
     * On a phone the Devices tab's table scrolls inside the framework's scroll area instead of being clipped at the
     * screen's edge, so every column stays reachable.
     */
    @Test
    void theDevicesTableScrollsOnAPhoneInsteadOfClippingItsColumns() {
        int instanceId = deviceCapableInstance("devsurf-phone");
        new InstanceDevices().attachDisk(instanceId, NAME_PREFIX + "phone-data-disk", 20);
        new InstanceDevices().attachCdrom(instanceId, NAME_PREFIX + "phone-cd", "debian-13-netinst-amd64.iso");
        String scroller = "pl-scroll-area.cms-table-scroll";

        // 1. On a phone the devices table sits in the framework's scroll area.
        page.setViewportSize(390, 844);
        navigateToApp("/admin/instances/" + instanceId + "/page/devices");
        waitForHydration();
        assertCount(scroller + " pl-table", 1, "step 1: the devices table sits in the scroll area");

        // 2. It is a real scrollport: the table is wider than the phone, and the box scrolls rather than clips.
        assertThat((Boolean) page.locator(scroller + " > .viewport")
                .evaluate("el => el.scrollWidth > el.clientWidth + 1"))
            .as("step 2: the table overflows the scrollport that holds it").isTrue();
        page.setViewportSize(1280, 900);
    }

    /** @return the Devices tab's rows by device name, each its cells' text by column heading */
    private static Map<String, Map<String, String>> deviceTable(String html) {
        List<String> heads = texts(html, "pl-table-head");
        Map<String, Map<String, String>> rows = new LinkedHashMap<>();
        Matcher body = Pattern.compile("<pl-table-body[^>]*>(.*?)</pl-table-body>", Pattern.DOTALL).matcher(html);
        if (!body.find()) {
            return rows;
        }
        Matcher row = Pattern.compile("<pl-table-row[^>]*>(.*?)</pl-table-row>", Pattern.DOTALL)
            .matcher(body.group(1));
        while (row.find()) {
            List<String> cells = texts(row.group(1), "pl-table-cell");
            Map<String, String> byHead = new LinkedHashMap<>();
            for (int index = 0; index < heads.size() && index < cells.size(); index++) {
                byHead.put(heads.get(index), cells.get(index));
            }
            rows.put(cells.isEmpty() ? "" : cells.get(0), byHead);
        }
        return rows;
    }

    /** @return the tag-free, whitespace-folded text of every {@code element} in the markup, in order */
    private static List<String> texts(String html, String element) {
        Matcher matcher = Pattern.compile("<" + element + "[^>]*>(.*?)</" + element + ">", Pattern.DOTALL)
            .matcher(html);
        List<String> texts = new ArrayList<>();
        while (matcher.find()) {
            texts.add(matcher.group(1).replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim());
        }
        return texts;
    }

    /**
     * Every refusal lane the surface can hit, and the one property that matters for all
     * of them: NOTHING is left half-attached. A quota refusal, a capability refusal and
     * a daemon refusal each leave zero device rows and an untouched ledger.
     */
    @Test
    void everyRefusalIsNamedAndLeavesNoPartialDeviceRow() throws Exception {
        String bucket = OwnerBudget.DISK_GB.bucketOf("");
        int instanceId = deviceCapableInstance("devsurf-refusals");
        String handle = handleOf(instanceId);
        long usedBefore = Quotas.usedOf(bucket);

        // 1. A driver WITHOUT DeviceAttachSupport refuses by name before anything is
        //    written. This is the assertion that proves the form goes through
        //    InstanceDevices at all: a plain row write would have succeeded here.
        int dockerId = instanceRecord("devsurf-docker", "hohenheim:docker_container");
        HttpResponse<String> unsupported = apiPost("/api/v1/instances/" + dockerId
            + "/devices", "type=disk&name=" + NAME_PREFIX + "x&size_gb=1");
        assertThat(unsupported.statusCode())
            .as("step 1: a device on a runtime that cannot carry one is refused")
            .isEqualTo(422);
        assertThat(unsupported.body())
            .as("step 1: BY NAME -- devices_unsupported, not a bare status")
            .contains("devices_unsupported");
        assertThat(deviceRows(dockerId))
            .as("step 1: and no row was written for a driver that could never honour it")
            .isEmpty();

        // 1b. The SURFACE must agree with that refusal instead of advertising against it.
        //     A Docker instance used to render the Devices tab plus Add-disk and Add-NIC
        //     buttons whose every POST could only ever answer devices_unsupported -- an
        //     affordance that can only refuse, which reads as a broken product rather than
        //     as a tier without the feature. The tab now hides AND 404s by kind, and this
        //     assertion sits beside the refusal on purpose: the DECLARATION
        //     (InstanceKindHandler.supportsDevices) and the ENFORCEMENT
        //     (InstanceDevices.requireSupport) are pinned as one answer, not two.
        HttpResponse<String> dockerTab =
            adminGet("/admin/instances/" + dockerId + "/page/devices");
        assertThat(dockerTab.statusCode())
            .as("step 1b: the devices tab of a Docker instance does not exist")
            .isEqualTo(404);
        HttpResponse<String> dockerRecord = adminGet("/admin/instances/" + dockerId);
        assertThat(dockerRecord.statusCode())
            .as("step 1b: while the record itself opens fine -- the tab is what is gone")
            .isEqualTo(200);
        assertThat(dockerRecord.body())
            .as("step 1b: and its tab strip offers no devices link either")
            .doesNotContain("/instances/" + dockerId + "/page/devices");

        // 2. Over quota: the named refusal, no row, nothing spent.
        this.previousDiskCap = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER,
            (int) usedBefore + 1);
        HttpResponse<String> overQuota = apiPost("/api/v1/instances/" + instanceId
            + "/devices", "type=disk&name=" + NAME_PREFIX + "big&size_gb=9");
        assertThat(overQuota.statusCode())
            .as("step 2: an over-cap attach is refused").isEqualTo(422);
        assertThat(overQuota.body())
            .as("step 2: by the SAME named identity the ledger raises")
            .contains("disk_quota_reached");
        assertThat(deviceRows(instanceId))
            .as("step 2: a refused attach leaves NO device row").isEmpty();
        assertThat(Quotas.usedOf(bucket))
            .as("step 2: and spends nothing").isEqualTo(usedBefore);
        assertThat(FakeDeviceDaemon.DAEMON.get(handle).disks)
            .as("step 2: the daemon was never contacted").isEmpty();
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER,
            this.previousDiskCap);

        // 3. The DAEMON refuses after the row was written: the row must be reverted, or
        //    the ledger would count a disk that does not exist. This is the lane that
        //    cannot be checked by looking at a happy path.
        FakeDeviceDaemon.refuses = true;
        HttpResponse<String> daemonRefused = apiPost("/api/v1/instances/" + instanceId
            + "/devices", "type=disk&name=" + NAME_PREFIX + "ghost&size_gb=1");
        FakeDeviceDaemon.refuses = false;
        assertThat(daemonRefused.statusCode())
            .as("step 3: a daemon refusal is a refusal, not a success")
            .isEqualTo(422);
        assertThat(daemonRefused.body())
            .as("step 3: named device_attach_failed, carrying the daemon's own words")
            .contains("device_attach_failed");
        assertThat(deviceRows(instanceId))
            .as("step 3: the row written before the daemon call was REVERTED")
            .isEmpty();
        assertThat(Quotas.usedOf(bucket))
            .as("step 3: so the ledger does not count a disk the daemon never made")
            .isEqualTo(usedBefore);

        // 4. Resizing something that is not there, and a disk-only operation on a NIC,
        //    are each their own named refusal rather than a generic failure.
        HttpResponse<String> missing = apiPost("/api/v1/instances/" + instanceId
            + "/devices/resize", "name=" + NAME_PREFIX + "nope&size_gb=3");
        assertThat(missing.statusCode()).as("step 4: resizing an absent device refuses")
            .isEqualTo(422);
        assertThat(missing.body())
            .as("step 4: by name").contains("device_not_found");

        // A graphics card is a device of the server now, given by an operator (app_device_set, the Devices tab):
        // this owner's lane refuses it in those words, and a token that is no member stays unknown.
        HttpResponse<String> serverDevice = apiPost("/api/v1/instances/" + instanceId
            + "/devices", "type=gpu&name=" + NAME_PREFIX + "gpu");
        assertThat(serverDevice.statusCode())
            .as("step 4: a device of the server is not this lane's").isEqualTo(422);
        assertThat(serverDevice.body())
            .as("step 4: and says who gives it").contains("device_given_by_operator");
        HttpResponse<String> unknownType = apiPost("/api/v1/instances/" + instanceId
            + "/devices", "type=fpga&name=" + NAME_PREFIX + "fpga");
        assertThat(unknownType.statusCode())
            .as("step 4: the device vocabulary stays closed").isEqualTo(422);
        assertThat(unknownType.body())
            .as("step 4: and says which value it rejected")
            .contains("device_type_unknown");
        assertThat(deviceRows(instanceId))
            .as("step 4: none of the refusals left anything behind").isEmpty();
    }

    /**
     * The API lane is the same funnel as the panel: an automation client attaches,
     * lists, resizes and detaches, and the list projection carries no column that was
     * not enumerated.
     */
    @Test
    void theApiLaneDrivesTheSameDevicesAsThePanel() throws Exception {
        int instanceId = deviceCapableInstance("devsurf-api");
        String handle = handleOf(instanceId);
        String device = NAME_PREFIX + "apidisk";

        // 1. Attach through the API: the daemon carries it.
        HttpResponse<String> attach = apiPost("/api/v1/instances/" + instanceId
            + "/devices", "type=disk&name=" + device + "&size_gb=3");
        assertThat(attach.statusCode()).as("step 1: the API attach succeeded")
            .isEqualTo(200);
        assertThat(FakeDeviceDaemon.DAEMON.get(handle).disks.get(device))
            .as("step 1: with a real 3 GB volume at the daemon").isEqualTo(3);

        // 2. It reads back through the API, and the projection is a whitelist: the
        //    quota bucket a tenant must never see is absent BY NAME.
        HttpResponse<String> listed = apiGet("/api/v1/instances/" + instanceId + "/devices");
        assertThat(listed.statusCode()).as("step 2: the device list answers").isEqualTo(200);
        assertThat(listed.body())
            .as("step 2: naming the device and its size")
            .contains(device).contains("\"size_gb\"");
        assertThat(listed.body())
            .as("step 2: and never the internal ledger bucket")
            .doesNotContain("quota_bucket");

        // 3. Resize and detach through the API reach the daemon too.
        HttpResponse<String> resize = apiPost("/api/v1/instances/" + instanceId
            + "/devices/resize", "name=" + device + "&size_gb=6");
        assertThat(resize.statusCode()).as("step 3: the API resize succeeded").isEqualTo(200);
        assertThat(FakeDeviceDaemon.DAEMON.get(handle).disks.get(device))
            .as("step 3: the daemon volume is 6 GB").isEqualTo(6);

        HttpResponse<String> detach = apiPost("/api/v1/instances/" + instanceId
            + "/devices/detach", "name=" + device);
        assertThat(detach.statusCode()).as("step 4: the API detach succeeded").isEqualTo(200);
        assertThat(FakeDeviceDaemon.DAEMON.get(handle).disks)
            .as("step 4: and the volume is gone at the daemon").isEmpty();
        assertThat(deviceRows(instanceId))
            .as("step 4: with no row left over").isEmpty();

        // 5. An instance this tenant holds nothing on is INVISIBLE, not forbidden: the
        //    device lane inherits the no-existence-oracle rule the rest of /api/v1 keeps.
        int foreign = ungrantedInstance("devsurf-foreign");
        FakeDeviceDaemon.DAEMON.put(handleOf(foreign), new FakeDeviceDaemon.Workload());
        assertThat(apiGet("/api/v1/instances/" + foreign + "/devices").statusCode())
            .as("step 5: listing another tenant's devices reads as MISSING")
            .isEqualTo(404);
        HttpResponse<String> forced = apiPost("/api/v1/instances/" + foreign
            + "/devices", "type=disk&name=" + NAME_PREFIX + "steal&size_gb=1");
        assertThat(forced.statusCode())
            .as("step 5: and so does attaching to it").isEqualTo(404);
        assertThat(FakeDeviceDaemon.DAEMON.get(handleOf(foreign)).disks)
            .as("step 5: with nothing created on the foreign workload").isEmpty();
        assertThat(deviceRows(foreign))
            .as("step 5: and no row minted for it").isEmpty();
    }

    /**
     * AUTHORIZATION, which is the lane the refusal journey above does NOT cover: a
     * delegate who can SEE an instance but does not hold {@code config} cannot touch its
     * devices -- and the one that matters most is DETACH, which deletes a backing volume
     * at the daemon.
     *
     * AIDEV-NOTE: written 2026-08-13 because there was none, while
     * an earlier audit claimed the surface test asserted "every refusal lane
     * (capability, quota, daemon)". Step 1 of
     * {@link #everyRefusalIsNamedAndLeavesNoPartialDeviceRow} is {@code devices_unsupported},
     * which is a DRIVER capability on a docker kind -- not an authorization decision -- so
     * {@code requireOperationCapability(instanceId, CONFIG)} at InstanceDevices :53/:89/
     * :129/:161 had zero coverage. Nothing was exploitable (the check is present at all
     * four mutators); this is regression risk, and the surface makes it real:
     * InstanceAttachmentParts.devicesManage() scopes its READ predicate to {@code view}, so a
     * view-only delegate really is shown the device list and the edit route, and the
     * mutator gate is the only thing between it and a deleted volume.
     */
    @Test
    void aViewOnlyDelegateIsShownTheDevicesAndCanChangeNoneOfThem() throws Exception {
        int instanceId = deviceCapableInstance("devsurf-authz");
        String handle = handleOf(instanceId);
        String device = NAME_PREFIX + "authz-disk";

        // 1. The operator-tier holder attaches a real disk, so every refusal below has
        //    something to actually destroy.
        assertThat(apiPost("/api/v1/instances/" + instanceId + "/devices",
                "type=disk&name=" + device + "&size_gb=4").statusCode())
            .as("step 1: the fixture disk was attached").isEqualTo(200);
        assertThat(FakeDeviceDaemon.DAEMON.get(handle).disks.get(device))
            .as("step 1: and the daemon really holds it at 4 GB").isEqualTo(4);

        // 2. THE PREMISE: a VIEW-only delegate can SEE the instance and its devices.
        //    Without this the refusals below would be indistinguishable from the
        //    no-existence-oracle 404 the foreign-instance journey already pins.
        RecordGrants.grant(GrantSubjectType.USER, viewerId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.VIEW, true);
        HttpResponse<String> listed = keyGet(viewerKey,
            "/api/v1/instances/" + instanceId + "/devices");
        assertThat(listed.statusCode())
            .as("step 2: a view delegate really can list this instance's devices")
            .isEqualTo(200);
        assertThat(listed.body())
            .as("step 2: naming the very device it must not be able to remove")
            .contains(device);

        // 3. THE ATTACK, all four mutators. Each is refused by the CAPABILITY gate's own
        //    named violation -- not 404 (the record is visible), not devices_unsupported
        //    (the driver carries devices), not a quota key.
        record Attempt(String route, String body, String what) {}
        for (Attempt attempt : List.of(
                new Attempt("/devices", "type=disk&name=" + NAME_PREFIX + "steal&size_gb=1",
                    "attaching a disk"),
                new Attempt("/devices", "type=nic&name=" + NAME_PREFIX + "stealnic",
                    "attaching a NIC"),
                new Attempt("/devices/resize", "name=" + device + "&size_gb=99",
                    "resizing someone else's disk"),
                new Attempt("/devices/detach", "name=" + device,
                    "DETACHING it, which deletes the backing volume"))) {
            HttpResponse<String> refused = keyPost(viewerKey,
                "/api/v1/instances/" + instanceId + attempt.route(), attempt.body());
            assertThat(refused.statusCode())
                .as("step 3: " + attempt.what() + " is refused, typed")
                .isEqualTo(422);
            assertThat(refused.body())
                .as("step 3: " + attempt.what() + " is refused BY THE CAPABILITY GATE,"
                    + " named -- a bare 422 cannot tell config from quota or from a"
                    + " driver that has no devices")
                .contains("instance_not_permitted");
        }

        // 4. STATE, not just status: nothing moved. A refusal that already wrote the row
        //    or already spoke to the daemon would pass every assertion above.
        assertThat(FakeDeviceDaemon.DAEMON.get(handle).disks)
            .as("step 4: the daemon still holds exactly the original volume, unresized")
            .isEqualTo(Map.of(device, 4));
        assertThat(FakeDeviceDaemon.DAEMON.get(handle).nics)
            .as("step 4: and no NIC was attached").isEmpty();
        assertThat(deviceRows(instanceId))
            .as("step 4: with exactly the one row the operator created").hasSize(1);

        // 5. POSITIVE ANCHOR: the SAME detach through a holder of the capability lands,
        //    at the daemon. Without it, step 3 would pass on a device lane that refuses
        //    everyone -- which is precisely how an untested gate rots into a broken one.
        assertThat(apiPost("/api/v1/instances/" + instanceId + "/devices/detach",
                "name=" + device).statusCode())
            .as("step 5: the config holder's detach is accepted").isEqualTo(200);
        assertThat(FakeDeviceDaemon.DAEMON.get(handle).disks)
            .as("step 5: and the volume is gone at the daemon, so the gate refused"
                + " AUTHORITY in step 3 and nothing else")
            .isEmpty();
    }

    /**
     * The affordance half of the journey above: the /manage device surface must OFFER
     * edit and detach exactly to the principals whose POST it would accept.
     *
     * This is the other end of the same defect. Everything was already refused correctly,
     * but the list gated its synthesized edit link and its destructive detach button on
     * the TYPE-level update/delete permission, which is a NAME and therefore blind to
     * "does this principal hold CONFIG on THIS device's instance". A view-only delegate
     * was shown a detach button that could only 422. zenit-cms grew
     * {@code updatableBy}/{@code deletableBy} for it and this resource answers them with
     * the very capability {@code InstanceDevices} demands.
     */
    @Test
    void theDeviceSurfaceOffersWritesOnlyToPrincipalsWhoseWritesWouldLand() throws Exception {
        int instanceId = deviceCapableInstance("devsurf-affordance");
        String device = NAME_PREFIX + "affordance-disk";
        assertThat(apiPost("/api/v1/instances/" + instanceId + "/devices",
                "type=disk&name=" + device + "&size_gb=4").statusCode())
            .as("step 1: the fixture disk was attached").isEqualTo(200);
        Row row = deviceRows(instanceId).get(0);

        PanelResource<Row> resource = PanelEntryViews.of(HohenheimSlugs.MANAGE, HohenheimSlugs.INSTANCE_DEVICES);
        Panel panel = PanelRegistry.getBySlug(HohenheimSlugs.MANAGE);
        AccessContext viewer = AccessContext.of(TenantConduits.stubFor(
            new UserPrincipal(viewerId, "Device Surface Viewer")));
        AccessContext operator = AccessContext.of(TenantConduits.stubFor(
            new UserPrincipal(tenantId, "Device Surface Tenant")));

        // 2. THE PREMISE, again: view-only really can SEE this device, so an absent
        //    affordance below is a WRITE decision and not the row being invisible.
        RecordGrants.grant(GrantSubjectType.USER, viewerId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.VIEW, true);
        assertThat(PartsReads.<Row>loadRow(new PanelRequest(panel, viewer.conduit(), viewer, null), resource,
            row.get(InstanceDeviceModel.ID), viewer))
            .as("step 2: the view delegate's read scope is an allow, not a deny")
            .isNotNull();
        assertThat(HohenheimAccess.hasInstanceCapability(viewer, instanceId,
                HohenheimCapabilities.VIEW))
            .as("step 2: and it really holds view on this instance").isTrue();

        // 3. The affordances are WITHHELD from it -- both of them, and the destructive
        //    one is the whole point: a detach button deletes a tenant's volume.
        assertThat(ResourceVerbs.permitsBy(panel, resource, ResourceVerb.UPDATE, row, viewer))
            .as("step 3: a view-only delegate is offered no edit affordance").isFalse();
        assertThat(detachOffered(row, viewer))
            .as("step 3: nor a detach button that could only be refused").isFalse();
        assertThat(ResourceVerbs.permitsBy(panel, resource, ResourceVerb.CREATE, null, viewer))
            .as("step 3: nor an attach (create) affordance: every attach it could submit is refused by the"
                + " mutator gate with instance_not_permitted (pinned by the authorization journey)")
            .isFalse();

        // 4. And they are OFFERED to the config holder, so step 3 measured AUTHORITY and
        //    not a surface that refuses everyone -- the way an untested gate rots.
        RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.CONFIG, true);
        assertThat(ResourceVerbs.permitsBy(panel, resource, ResourceVerb.UPDATE, row, operator))
            .as("step 4: a config holder keeps its edit affordance").isTrue();
        assertThat(detachOffered(row, operator))
            .as("step 4: and its detach button").isTrue();
        assertThat(ResourceVerbs.permitsBy(panel, resource, ResourceVerb.CREATE, null, operator))
            .as("step 4: and its attach affordance").isTrue();

        // 5. Revoking the capability takes the affordances away again, so the answer
        //    tracks the live grant graph rather than anything cached at wiring time.
        RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.CONFIG, false);
        AccessContext revoked = AccessContext.of(TenantConduits.stubFor(
            new UserPrincipal(tenantId, "Device Surface Tenant")));
        assertThat(ResourceVerbs.permitsBy(panel, resource, ResourceVerb.UPDATE, row, revoked))
            .as("step 5: a revoked capability withdraws the edit affordance").isFalse();
        assertThat(detachOffered(row, revoked))
            .as("step 5: and the detach button").isFalse();
    }

    // -- transport --------------------------------------------------------------

    /** The API lane authenticates by KEY only; this is a real delegated tenant's key. */
    private HttpResponse<String> apiGet(String path) throws Exception {
        return keyGet(tenantKey, path);
    }

    private HttpResponse<String> apiPost(String path, String body) throws Exception {
        return keyPost(tenantKey, path, body);
    }

    /** Whether the detach is offered to this caller: the operation's own offer. */
    private static boolean detachOffered(Row device, AccessContext access) {
        return !(OperationPipeline.offer(InstanceAttachmentOperations.DETACH_DEVICE, access, device)
            instanceof OperationPipeline.Offer.Hidden);
    }

    /** Whether the form's conditional entry at {@code path} renders hidden (its condition unmet). */
    private static boolean conditionalHidden(String html, String path) {
        Matcher fieldset = Pattern.compile("<fieldset[^>]*data-conditional-entry=\"" + Pattern.quote(path)
            + "\"[^>]*>").matcher(html);
        assertThat(fieldset.find()).as("the form carries the conditional entry " + path).isTrue();
        return Pattern.compile("\\shidden(\\s|=|>)").matcher(fieldset.group()).find();
    }
}
