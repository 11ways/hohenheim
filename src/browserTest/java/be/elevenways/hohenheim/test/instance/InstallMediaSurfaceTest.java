package be.elevenways.hohenheim.test.instance;

import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.hohenheim.server.cms.HostMediaTab;
import be.elevenways.hohenheim.server.cms.InstanceDevicesPage;
import be.elevenways.hohenheim.server.cms.PutOnline;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.cms.server.panel.PartsForms;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.test.PanelEntryViews;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstallMediaFetchModel;
import be.elevenways.hohenheim.instance.GuestDrivers;
import be.elevenways.hohenheim.instance.InstallMediaFetchState;
import be.elevenways.hohenheim.instance.InstallMediaFetchView;
import be.elevenways.hohenheim.server.instance.InstallMedia;
import be.elevenways.hohenheim.server.instance.InstallMediaFetches;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceTemplateCapture;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.DeviceAttachSupport;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.server.runtime.ImagePublishSupport;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.edit.submit.SubmittedValueCoercion;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.StubHost;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Interactive installs: an {@code install_media} VM is created EMPTY, an
 * operator-published ISO attaches as a cdrom device with the learned boot-order
 * policy, the attach is OPERATOR-ONLY and charges no quota, the tenant form neither
 * offers nor accepts the type, and a stopped instance captures into an UNAPPROVED
 * prepared template. Driver truth rides {@link FakeIncusTransport}; funnel truth
 * rides an in-memory device-capable kind (the InstanceDeviceSurfaceTest shape).
 */
class InstallMediaSurfaceTest extends HohenheimTestBase {

    private static final String PREFIX = "media-surf-";

    /** handle -> the fake daemon's device state for the funnel journeys. */
    private static final Map<String, FakeMediaWorkload> DAEMON = new ConcurrentHashMap<>();

    private static Integer hostId;
    private static UUID tenantId;

    private final List<Integer> instances = new ArrayList<>();

    @BeforeAll
    static void seedFixtures() {
        FakeMediaKind.register();

        Row host = Models.get(HostModel.class).createEmptyRow();
        host.set(HostModel.NAME, PREFIX + "host");
        host.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        host.set(HostModel.MODE, HostModel.MODE_LOCAL);
        host.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        host.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        Models.get(HostModel.class).save(host);
        HostFixtures.acknowledgePosture(host);
        hostId = host.get(HostModel.ID);

        tenantId = ApiSupport.user("media-surf-tenant@surface.test", "Media Surface Tenant");
    }

    @AfterAll
    static void removeHost() {
        if (hostId != null) {
            Models.get(HostModel.class).delete(hostId);
            hostId = null;
        }
        DAEMON.clear();
        FakeMediaRuntime.publishedAliases.clear();
    }

    @AfterEach
    void cleanUp() {
        Model devices = Models.get(InstanceDeviceModel.class);
        for (Row row : devices.find()
                .where(InstanceDeviceModel.NAME.startsWith(PREFIX)).all()) {
            devices.delete(row.get(InstanceDeviceModel.ID));
        }
        for (Integer id : this.instances) {
            HardDeletes.byId(Models.get(InstanceModel.class), id);
            DAEMON.remove(handleOf(id));
        }
        this.instances.clear();
        Model templates = Models.get(InstanceTemplateModel.class);
        for (Row row : templates.find()
                .where(InstanceTemplateModel.NAME.startsWith(PREFIX)).all()) {
            templates.delete(row.get(InstanceTemplateModel.ID));
        }
    }

    // -- driver truth ---------------------------------------------------------

    /**
     * The empty-VM origin: {@code source.type=none} for a VM, a NAMED refusal for a
     * container, and the blank-image gate stepping aside exactly for this origin.
     */
    @Test
    void installMediaOriginCreatesAnEmptyVmAndOnlyAVm() throws Exception {
        // 1. A VM spec with the install_media origin creates from source type=none:
        //    no alias, no protocol, no server -- there is no image anywhere.
        FakeIncusTransport daemon = new FakeIncusTransport();
        IncusInstanceRuntime vm = new IncusInstanceRuntime(new IncusClient(daemon),
            Egress.OPEN, IncusWorkloadType.VIRTUAL_MACHINE, null);
        vm.create(mediaSpec("media-surf-empty"));
        Map<String, Object> source = sourceOf(daemon);
        assertThat(source)
            .as("step 1: an install_media VM creates from source type=none")
            .containsEntry("type", "none")
            .doesNotContainKey("alias")
            .doesNotContainKey("protocol")
            .doesNotContainKey("server")
            .doesNotContainKey("fingerprint");

        // 2. A CONTAINER with the same origin is refused by name before any create:
        //    a shared-kernel workload has no firmware to boot media with.
        FakeIncusTransport containerDaemon = new FakeIncusTransport();
        IncusInstanceRuntime container = new IncusInstanceRuntime(
            new IncusClient(containerDaemon), Egress.OPEN, IncusWorkloadType.CONTAINER, null);
        assertThat(catchThrowable(() -> container.create(mediaSpec("media-surf-ct"))))
            .as("step 2: a container cannot declare install_media")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("install_media");
        assertThat(containerDaemon.lastCreateBody)
            .as("step 2: and the refusal happened before any create reached the daemon")
            .isNull();

        // 3. resolve() answers for an imageless VM whatever its origin: the image is the DEPLOY's requirement
        //    (aMachineWithoutAnImageChangesItsDevicesAndGoesAwayOnlyItsDeployNeedsOne), never every verb's.
        Row record = Models.get(InstanceModel.class).createEmptyRow();
        record.set(InstanceModel.NAME, PREFIX + "resolve");
        record.set(InstanceModel.KIND, "hohenheim:vm");
        record.set(InstanceModel.SETTINGS,
            Map.of("image_origin", ImageOrigin.INSTALL_MEDIA.key()));
        record.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(record);
        int recordId = record.get(InstanceModel.ID);
        this.instances.add(recordId);
        InstanceService.Resolved resolved = new InstanceService().resolve(recordId);
        assertThat(resolved.spec().image())
            .as("step 3: an install_media VM resolves with a blank image").isEmpty();
        assertThat(resolved.spec().imageOrigin())
            .as("step 3: and the spec carries the declared origin")
            .isEqualTo(ImageOrigin.INSTALL_MEDIA);
    }

    /**
     * The cdrom device at the daemon: attaches only a present ISO volume, carries the
     * learned boot-order policy (root above media), and detaching never deletes the
     * shared medium.
     */
    @Test
    @SuppressWarnings("unchecked")
    void cdromAttachesPresentIsoMediaWithRootAboveIt() throws Exception {
        FakeIncusTransport daemon = new FakeIncusTransport();
        IncusClient client = new IncusClient(daemon);
        IncusInstanceRuntime vm = new IncusInstanceRuntime(client, Egress.OPEN,
            IncusWorkloadType.VIRTUAL_MACHINE, null);
        InstanceSpec spec = mediaSpec("media-surf-cdrom");
        vm.create(spec);

        // 1. Absent media is refused by name, pointing the operator at the media surface.
        assertThat(catchThrowable(() -> vm.ensureCdrom(spec, "install", "win-iso")))
            .as("step 1: an absent ISO volume refuses by name")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("win-iso")
            .hasMessageContaining("import the ISO");

        // 2. The ISO import lane places an iso-typed volume in the managed pool.
        java.nio.file.Path iso = java.nio.file.Files.createTempFile("media-surf", ".iso");
        java.nio.file.Files.writeString(iso, "fake-iso-bytes");
        try {
            client.importIsoVolume("default-pool", "win-iso", iso);
        } finally {
            java.nio.file.Files.deleteIfExists(iso);
        }
        assertThat(daemon.customVolumes.get("win-iso"))
            .as("step 2: the imported medium is an ISO volume on the managed pool")
            .containsEntry("content_type", "iso");

        // 3. A non-ISO volume is refused: a block volume in the drive is not media.
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("name", "data-vol");
        client.createCustomVolume("default-pool", block);
        assertThat(catchThrowable(() -> vm.ensureCdrom(spec, "install", "data-vol")))
            .as("step 3: a non-iso volume is refused as install media")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("not an ISO volume");

        // 4. The attach lands the cdrom WITH the boot-order policy: media at 5, the
        //    root disk raised ABOVE it at 10 (the prepare-windows-template finding).
        vm.ensureCdrom(spec, "install", "win-iso");
        Map<String, Object> devices = devicesOf(daemon, spec.handle());
        assertThat(devices).as("step 4: the cdrom device exists").containsKey("install");
        @SuppressWarnings("unchecked")
        Map<String, Object> cdrom = (Map<String, Object>) devices.get("install");
        assertThat(cdrom)
            .as("step 4: it references the ISO volume with the media boot priority, on the daemon's own bus")
            .containsEntry("source", "win-iso")
            .containsEntry("boot.priority", "5")
            .doesNotContainKey("io.bus");
        @SuppressWarnings("unchecked")
        Map<String, Object> root = (Map<String, Object>) devices.get("root");
        assertThat(root)
            .as("step 4: and the ROOT disk holds the HIGHER priority, so a bootable"
                + " disk stops re-entering the installer")
            .containsEntry("boot.priority", "10")
            .doesNotContainKey("io.bus");

        // 5. Detaching removes the DEVICE and keeps the shared medium: the volume is
        //    operator-published state other instances may still install from.
        vm.removeDevice(spec, "install", false);
        assertThat(devicesOf(daemon, spec.handle()))
            .as("step 5: the cdrom device is gone").doesNotContainKey("install");
        assertThat(daemon.customVolumes)
            .as("step 5: the ISO volume survives the detach").containsKey("win-iso");

        // 6. The container flavour refuses ensureCdrom outright.
        IncusInstanceRuntime container = new IncusInstanceRuntime(client, Egress.OPEN,
            IncusWorkloadType.CONTAINER, null);
        assertThat(catchThrowable(() -> container.ensureCdrom(spec, "install", "win-iso")))
            .as("step 6: only a virtual machine boots install media")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("virtual machine");

        // 7. A guest on standard hardware (Windows Setup has no virtio driver): its create puts the root disk on NVMe
        //    and adds the USB tablet it points with, nothing else of the definition changes.
        InstanceSpec standard = mediaSpec("media-surf-standard", GuestDrivers.STANDARD);
        vm.create(standard);
        @SuppressWarnings("unchecked")
        Map<String, Object> standardRoot = (Map<String, Object>) devicesOf(daemon, standard.handle()).get("root");
        assertThat(standardRoot).as("step 7: the root disk on NVMe").containsEntry("io.bus", "nvme")
            .containsEntry("path", "/");
        assertThat(String.valueOf(configOf(daemon, standard.handle()).get("raw.qemu.conf")))
            .as("step 7: and a USB tablet on the machine's USB controller")
            .isEqualTo("[device \"hoh_tablet\"]\ndriver = \"usb-tablet\"\nbus = \"qemu_usb.0\"\n");

        // 8. Its install media goes in a USB optical drive, its root disk keeps NVMe under the higher boot priority,
        //    and a data disk lands on NVMe too.
        vm.ensureCdrom(standard, "install", "win-iso");
        vm.ensureDisk(standard, "data", 2);
        Map<String, Object> standardDevices = devicesOf(daemon, standard.handle());
        assertThat((Map<String, Object>) standardDevices.get("install")).as("step 8: the ISO in a USB optical drive")
            .containsEntry("io.bus", "usb").containsEntry("boot.priority", "5");
        assertThat((Map<String, Object>) standardDevices.get("root")).as("step 8: the root disk on NVMe, booted first")
            .containsEntry("io.bus", "nvme").containsEntry("boot.priority", "10");
        assertThat((Map<String, Object>) standardDevices.get("data")).as("step 8: the data disk on NVMe")
            .containsEntry("io.bus", "nvme");

        // 9. Its drivers in, the guest moves to virtio: the next converge takes the bus off its root disk and the
        //    tablet away, and the deploy's device reconcile (here by hand) brings its media and disks back on the
        //    daemon's own bus.
        InstanceSpec virtio = mediaSpec("media-surf-standard", GuestDrivers.VIRTIO);
        vm.create(virtio);
        vm.ensureCdrom(virtio, "install", "win-iso");
        vm.ensureDisk(virtio, "data", 2);
        Map<String, Object> moved = devicesOf(daemon, virtio.handle());
        assertThat((Map<String, Object>) moved.get("root")).as("step 9: the root disk back on the default bus")
            .doesNotContainKey("io.bus").containsEntry("boot.priority", "10");
        assertThat((Map<String, Object>) moved.get("install")).as("step 9: the drive too").doesNotContainKey("io.bus");
        assertThat((Map<String, Object>) moved.get("data")).as("step 9: and the data disk").doesNotContainKey("io.bus");
        assertThat(configOf(daemon, virtio.handle())).as("step 9: no tablet is added any more")
            .doesNotContainKey("raw.qemu.conf");

        // 10. A system container drives no disk bus or pointer of its own: refused by name before the daemon hears it.
        FakeIncusTransport containerDaemon = new FakeIncusTransport();
        IncusInstanceRuntime lxc = new IncusInstanceRuntime(new IncusClient(containerDaemon), Egress.OPEN,
            IncusWorkloadType.CONTAINER, null);
        InstanceSpec standardContainer = InstanceSpec.builder("media-surf-lxc", "images:debian/12",
                ResourceLimits.of(512, null), new ContainerHardening.Profile("incus-ct", List.of()),
                OwnerLabels.of(InstanceModel.MODEL_ID, 9378))
            .guestDrivers(GuestDrivers.STANDARD).build();
        assertThat(catchThrowable(() -> lxc.create(standardContainer)))
            .as("step 10: standard hardware is a virtual machine's").isInstanceOf(IOException.class)
            .hasMessageContaining("standard hardware");
        assertThat(containerDaemon.lastCreateBody).as("step 10: refused before any create").isNull();
    }

    /** Publishing captures ONLY a stopped workload, and registers the alias. */
    @Test
    void publishImageDemandsAStoppedWorkload() throws Exception {
        FakeIncusTransport daemon = new FakeIncusTransport();
        IncusInstanceRuntime vm = new IncusInstanceRuntime(new IncusClient(daemon),
            Egress.OPEN, IncusWorkloadType.VIRTUAL_MACHINE, null);
        InstanceSpec spec = mediaSpec("media-surf-publish");
        vm.create(spec);

        daemon.instanceStatus = "Running";
        assertThat(catchThrowable(() -> vm.publishImage(spec, "tpl-test", null)))
            .as("step 1: a running workload cannot be published (torn filesystem)")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("STOPPED");

        daemon.instanceStatus = "Stopped";
        String fingerprint = vm.publishImage(spec, "tpl-test", "captured for the test");
        assertThat(daemon.lastPublishedAlias)
            .as("step 2: the publish carried the alias").isEqualTo("tpl-test");
        assertThat(fingerprint)
            .as("step 2: and the returned fingerprint is the alias's resolution")
            .isEqualTo("fp-published-tpl-test");
    }

    // -- funnel truth ---------------------------------------------------------

    /**
     * The cdrom attach through {@link InstanceDevices}: operator work lands at the
     * daemon and charges NO quota; a tenant delegate -- CONFIG included -- gets the
     * tier's uniform refusal and leaves no row.
     */
    @Test
    void cdromAttachIsOperatorOnlyAndChargesNothing() {
        int instanceId = mediaCapableInstance("media-surf-funnel");
        String handle = handleOf(instanceId);
        InstanceDevices devices = new InstanceDevices();

        // 1. Operator/system work attaches: row + daemon device, no quota stamp.
        devices.attachCdrom(instanceId, PREFIX + "install", "win-iso");
        Row row = deviceRows(instanceId).get(0);
        assertThat((String) row.get(InstanceDeviceModel.TYPE))
            .as("step 1: the desired-state row is a cdrom")
            .isEqualTo(InstanceDeviceModel.TYPE_CDROM);
        assertThat((String) row.get(InstanceDeviceModel.SOURCE_MEDIA))
            .as("step 1: naming its medium").isEqualTo("win-iso");
        assertThat((String) row.get(InstanceDeviceModel.QUOTA_BUCKET))
            .as("step 1: a cdrom charges NO quota bucket -- it references shared"
                + " operator media, it allocates nothing")
            .isNull();
        assertThat(DAEMON.get(handle).cdroms)
            .as("step 1: and the DAEMON holds the cdrom")
            .containsEntry(PREFIX + "install", "win-iso");

        // 2. A tenant holding CONFIG on the instance is refused with the tier's
        //    UNIFORM refusal (media provenance is arbitrary bootable code), and no
        //    second row appears.
        RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.CONFIG, true);
        Throwable refused = catchThrowableInTenantScope(() ->
            devices.attachCdrom(instanceId, PREFIX + "tenant-cd", "win-iso"));
        assertThat(refused)
            .as("step 2: a CONFIG-holding tenant is refused")
            .isInstanceOf(Violations.class)
            .hasMessageContaining("instance_not_permitted");
        assertThat(deviceRows(instanceId))
            .as("step 2: and no row was left behind").hasSize(1);

        // 3. The POSITIVE anchor for the same tenant scope: a disk attach still lands,
        //    so step 2 measured the operator gate and not a broken tenant lane.
        TenantConduits.as(new UserPrincipal(tenantId, "Media Surface Tenant"), () ->
            devices.attachDisk(instanceId, PREFIX + "disk", 2));
        assertThat(DAEMON.get(handle).disks)
            .as("step 3: the same tenant's disk attach works")
            .containsEntry(PREFIX + "disk", 2);

        // 4. DETACH symmetry: the same CONFIG-holding tenant may not eject the
        //    operator's install medium either (mid-install, say) -- same uniform
        //    refusal, row and daemon device untouched.
        Throwable ejectRefused = catchThrowableInTenantScope(() ->
            devices.detach(instanceId, PREFIX + "install"));
        assertThat(ejectRefused)
            .as("step 4: a CONFIG-holding tenant may not detach install media")
            .isInstanceOf(Violations.class)
            .hasMessageContaining("instance_not_permitted");
        assertThat(DAEMON.get(handle).cdroms)
            .as("step 4: the daemon still holds the cdrom")
            .containsEntry(PREFIX + "install", "win-iso");

        // 5. The tenant CAN detach its own disk -- step 4 measured the cdrom
        //    gate, not a broken tenant detach lane.
        TenantConduits.as(new UserPrincipal(tenantId, "Media Surface Tenant"), () ->
            devices.detach(instanceId, PREFIX + "disk"));
        assertThat(DAEMON.get(handle).disks)
            .as("step 5: the tenant's own disk detaches fine").isEmpty();

        // 6. Operator detach removes the cdrom at the daemon and its row.
        devices.detach(instanceId, PREFIX + "install");
        assertThat(DAEMON.get(handle).cdroms)
            .as("step 6: the daemon cdrom is gone").isEmpty();
    }

    /** The tenant device form neither OFFERS cdrom nor ACCEPTS a hand-posted one. */
    @Test
    void theTenantDeviceFormNeitherOffersNorAcceptsCdrom() {
        int instanceId = mediaCapableInstance("media-surf-form");
        PanelResource<Row> resource = PanelEntryViews.of(HohenheimSlugs.MANAGE, HohenheimSlugs.INSTANCE_DEVICES);

        Map<String, Object> submitted = new LinkedHashMap<>();
        submitted.put("instance_id", instanceId);
        submitted.put("type", InstanceDeviceModel.TYPE_CDROM);
        submitted.put("name", PREFIX + "sneak");
        assertThat(catchThrowable(() -> SubmittedValueCoercion
                .coerceFormOrThrow(PartsForms.formSpec(resource), submitted)))
            .as("a hand-posted type=cdrom fails the tenant form's own coercion --"
                + " the select declares disk and nic only")
            .isInstanceOf(Violations.class);

        Map<String, Object> disk = new LinkedHashMap<>();
        disk.put("instance_id", instanceId);
        disk.put("type", InstanceDeviceModel.TYPE_DISK);
        disk.put("name", PREFIX + "ok");
        disk.put("size_gb", 1);
        Map<String, Object> coerced = SubmittedValueCoercion
            .coerceFormOrThrow(PartsForms.formSpec(resource), disk);
        assertThat(coerced)
            .as("the positive anchor: a disk submit coerces through the same spec")
            .containsEntry("type", InstanceDeviceModel.TYPE_DISK);
    }

    /**
     * Install media from the record: the Devices tab's attach asks only which ISO, picked from the media on the
     * record's own host (read through the production client lane), and the put-online wizard offers the same media
     * for an empty VM.
     */
    @Test
    void theRecordAttachesInstallMediaPickedFromItsHostsMedia() throws Exception {
        try (FakeIncusSocket incus = FakeIncusSocket.start()) {
            incus.daemon.customVolumes.put("debian.iso",
                Map.of("name", "debian.iso", "content_type", "iso", "description", "Debian 13"));
            incus.daemon.customVolumes.put("virtio-win.iso", Map.of("name", "virtio-win.iso", "content_type", "iso"));
            incus.daemon.customVolumes.put("data", Map.of("name", "data", "content_type", "block"));
            Integer socketHostId = socketHost(incus);
            try {
                int instanceId = mediaCapableInstance("media-surf-attach");
                Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
                    .assign(InstanceModel.HOST_ID, socketHostId).updateAll();
                Row instance = Models.get(InstanceModel.class).findById(instanceId);

                // 1. The Devices tab places the attach as an operation on the record itself.
                Operation<Row, ?, ?> attach = tabOperation("attach_install_media");
                assertThat(attach).as("step 1: the Devices tab places attach-install-media").isNotNull();

                // 2. Its form asks only which ISO: no instance id (it is the record), no size (it is a CD), and the
                //    choice is the ISO volumes of the record's host, never a block volume or free text.
                FormSpec form = OperationPipeline.inputForm(attachRequest(attach, instance));
                assertThat(form.entries()).as("step 2: one entry, the medium")
                    .extracting(FormEntry::name).containsExactly("installMedia");
                assertThat(((Select<?>) form.entries().get(0)).options()
                        .resolve(EditContext.of(TenantConduits.operator())).stream()
                        .map(option -> (Object) option.value()).toList())
                    .as("step 2: picked from the host's ISO volumes").containsExactly("debian.iso", "virtio-win.iso");

                // 3. A medium the host does not hold is refused by the pick, and nothing is attached.
                assertThat(catchThrowable(() -> OperationPipeline.invoke(attachRequest(attach, instance)
                        .form(Map.of("installMedia", "elsewhere.iso")))))
                    .as("step 3: an ISO that is not on the host is refused").isInstanceOf(Violations.class);
                assertThat(deviceRows(instanceId)).as("step 3: nothing is attached").isEmpty();

                // 4. Attaching it puts that ISO in the record's drive.
                OperationPipeline.invoke(attachRequest(attach, instance).form(Map.of("installMedia", "debian.iso")));
                assertThat(deviceRows(instanceId)).as("step 4: one cdrom row naming the medium").singleElement()
                    .satisfies(row -> {
                        assertThat((String) row.get(InstanceDeviceModel.TYPE)).isEqualTo(InstanceDeviceModel.TYPE_CDROM);
                        assertThat((String) row.get(InstanceDeviceModel.SOURCE_MEDIA)).isEqualTo("debian.iso");
                    });
                assertThat(DAEMON.get(handleOf(instanceId)).cdroms).as("step 4: and the daemon holds it")
                    .containsValue("debian.iso");

                // 4b. A full drive is offered one more ISO, which goes in a drive of its own beside the first: an
                //     installer and its driver disc (the reported "Not found: Nothing here is named AP1").
                assertThat(OperationPipeline.offer(attach, TenantConduits.operator(),
                        Models.get(InstanceModel.class).findById(instanceId)))
                    .as("step 4b: a machine holding an ISO is offered another")
                    .isNotInstanceOf(OperationPipeline.Offer.Hidden.class);
                OperationPipeline.invoke(attachRequest(attach, Models.get(InstanceModel.class).findById(instanceId))
                    .form(Map.of("installMedia", "virtio-win.iso")));
                assertThat(DAEMON.get(handleOf(instanceId)).cdroms).as("step 4b: two drives, one ISO each")
                    .containsExactly(Map.entry("cdrom", "debian.iso"), Map.entry("cdrom2", "virtio-win.iso"));

                // 4c. The same ISO twice is refused in words naming the drive that holds it, and no third drive comes.
                Throwable twice = catchThrowable(() -> OperationPipeline.invoke(attachRequest(attach,
                    Models.get(InstanceModel.class).findById(instanceId)).form(Map.of("installMedia", "debian.iso"))));
                assertThat(twice).as("step 4c: the same ISO twice").isInstanceOf(Violations.class);
                assertThat(MicrocopyText.say(((Violations) twice).all().getFirst().message()))
                    .as("step 4c: in words")
                    .isEqualTo("debian.iso is already in drive cdrom: one ISO goes in one drive");
                assertThat(deviceRows(instanceId)).as("step 4c: still two drives").hasSize(2);

                // 4d. The app's read names what sits in each drive, to an operator.
                assertThat(InstanceDevices.driveLines(List.of(Models.get(InstanceModel.class).findById(instanceId)),
                        TenantConduits.operator()).get(String.valueOf(instanceId)))
                    .as("step 4d: a line per drive")
                    .extracting(line -> line.name() + ": " + line.value())
                    .containsExactly("drive cdrom: debian.iso, started from before its own disk",
                        "drive cdrom2: virtio-win.iso, started from before its own disk");

                // 4e. An app with no drive is refused in words that say so, never that the app is not there.
                Row container = Models.get(InstanceModel.class).createEmptyRow();
                container.set(InstanceModel.NAME, PREFIX + "lxc");
                container.set(InstanceModel.KIND, SystemContainerKind.ID.toString());
                container.set(InstanceModel.SETTINGS, Map.of("image", "images:debian/12"));
                container.set(InstanceModel.HOST_ID, socketHostId);
                Models.get(InstanceModel.class).save(container);
                this.instances.add(container.get(InstanceModel.ID));
                Throwable noDrive = catchThrowable(() -> OperationPipeline.invoke(attachRequest(attach, container)
                    .form(Map.of("installMedia", "debian.iso"))));
                assertThat(noDrive).as("step 4e: refused").isInstanceOf(DomainRefusal.class);
                assertThat(MicrocopyText.say(((DomainRefusal) noDrive).words()))
                    .as("step 4e: in words naming the app and why")
                    .endsWith(PREFIX + "lxc has no drive for an ISO: only a virtual machine boots install media");

                // 5. The put-online machine wizard offers the same media, so an empty VM is created with its ISO.
                FormSpec machine = OperationPipeline.inputForm(OperationRequest.of(PutOnline.PUT_MACHINE_ONLINE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()));
                FormEntry media = machine.entries().stream().filter(entry -> entry.name().equals("installMedia"))
                    .findFirst().orElse(null);
                assertThat(media).as("step 5: the machine wizard asks for install media").isInstanceOf(Select.class);
                assertThat(((Select<?>) media).options().resolve(EditContext.of(TenantConduits.operator())))
                    .as("step 5: offering the ISO on the host that holds it").anySatisfy(option -> {
                        assertThat(option.value()).isEqualTo("debian.iso");
                        assertThat(MicrocopyText.say(option.group())).isEqualTo(PREFIX + "socket-host");
                    });

                // 6. With no ISO on any host, both picks say so in words from the one home: the record's pick names
                //    its host, the wizard's (every host) says none holds one, never a bare "No results".
                incus.daemon.customVolumes.remove("debian.iso");
                incus.daemon.customVolumes.remove("virtio-win.iso");
                EditContext operator = EditContext.of(TenantConduits.operator());
                FormSpec emptyMachine = OperationPipeline.inputForm(OperationRequest.of(PutOnline.PUT_MACHINE_ONLINE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator()));
                Select<?> emptyPick = (Select<?>) emptyMachine.entries().stream()
                    .filter(entry -> entry.name().equals("installMedia")).findFirst().orElseThrow();
                assertThat(emptyPick.options().resolve(operator)).as("step 6: the wizard has nothing to offer")
                    .isEmpty();
                assertThat(emptyPick.emptyReason(operator)).as("step 6: and says why in words").isNotNull()
                    .extracting(Microcopy::key).isEqualTo("install_media_none_anywhere");
                Select<?> recordPick = (Select<?>) OperationPipeline.inputForm(attachRequest(attach, instance))
                    .entries().get(0);
                assertThat(recordPick.emptyReason(operator)).as("step 6: the record's pick names its host")
                    .isNotNull().extracting(Microcopy::key).isEqualTo("install_media_none");

                // 7. The Devices tab places the detach beside the attach, offered while a drive holds an ISO.
                Operation<Row, ?, ?> detach = tabOperation("detach_install_media");
                assertThat(detach).as("step 7: the Devices tab places detach-install-media").isNotNull();
                assertThat(OperationPipeline.offer(detach, TenantConduits.operator(), instance))
                    .as("step 7: offered to the operator while the drive holds an ISO")
                    .isNotInstanceOf(OperationPipeline.Offer.Hidden.class);

                // 8. Detaching takes both ISOs out of the record's drives and the daemon's, leaving nothing to detach;
                //    a detach of empty drives is refused in words, never as an app that is not there.
                OperationPipeline.invoke(attachRequest(detach, instance));
                assertThat(deviceRows(instanceId)).as("step 8: no device row is left").isEmpty();
                assertThat(DAEMON.get(handleOf(instanceId)).cdroms).as("step 8: the daemon's drives are empty")
                    .isEmpty();
                assertThat(OperationPipeline.offer(detach, TenantConduits.operator(),
                        Models.get(InstanceModel.class).findById(instanceId)))
                    .as("step 8: so the detach is no longer offered")
                    .isInstanceOf(OperationPipeline.Offer.Hidden.class);
                Throwable empty = catchThrowable(() -> OperationPipeline.invoke(attachRequest(detach,
                    Models.get(InstanceModel.class).findById(instanceId))));
                assertThat(empty).as("step 8: an empty drive's detach is refused").isInstanceOf(DomainRefusal.class);
                assertThat(MicrocopyText.say(((DomainRefusal) empty).words())).as("step 8: in words")
                    .startsWith("No ISO is in a drive of ").endsWith(": there is nothing to take out");
            } finally {
                // The derived device name carries no PREFIX, so its row goes here; the instance goes back to the
                // class host, whose cleanup removes it, and the socket host leaves empty.
                Models.get(InstanceDeviceModel.class).find()
                    .where(InstanceDeviceModel.SOURCE_MEDIA.in(List.of("debian.iso", "virtio-win.iso")))
                    .all().forEach(row -> Models.get(InstanceDeviceModel.class).delete(row.get(InstanceDeviceModel.ID)));
                Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.eq(socketHostId))
                    .assign(InstanceModel.HOST_ID, hostId).updateAll();
                Models.get(HostModel.class).delete(socketHostId);
            }
        }
    }

    /**
     * A fetch's "Available" ending is about its volume: deleting the medium forgets it, and a volume the host no longer
     * lists (removed outside Hohenheim) stops showing as available on the tab. A fetch follows a redirect, each hop
     * judged again, and is refused one from HTTPS to plain HTTP naming the hop; the server's read lists its media from
     * the tab's own view: ready with its size, failed with why.
     */
    @Test
    void aFetchedMediumsAvailableEndingFollowsItsVolume() throws Exception {
        try (FakeIncusSocket incus = FakeIncusSocket.start()) {
            incus.daemon.customVolumes.put("fetched.iso", Map.of("name", "fetched.iso", "content_type", "iso"));
            incus.daemon.customVolumes.put("outside.iso", Map.of("name", "outside.iso", "content_type", "iso"));
            Integer socketHostId = socketHost(incus);
            try {
                Row server = Models.get(HostModel.class).findById(socketHostId);
                int fetched = readyFetch(socketHostId, "fetched.iso");
                readyFetch(socketHostId, "outside.iso");

                // 1. While both volumes exist, both fetches read Available on the tab.
                assertThat(availableFetches(server)).as("step 1: both fetched media read available")
                    .containsExactlyInAnyOrder("fetched.iso", "outside.iso");

                // 2. Deleting a medium forgets its ended fetch: the row is gone and the tab no longer says Available.
                new InstallMedia().delete(server, "fetched.iso");
                assertThat(Models.get(InstallMediaFetchModel.class).findById(fetched))
                    .as("step 2: the deleted medium's fetch row is forgotten").isNull();
                assertThat(availableFetches(server)).as("step 2: and the tab no longer lists it as available")
                    .containsExactly("outside.iso");

                // 3. A volume removed outside Hohenheim: its Available ending follows the host's listing.
                incus.daemon.customVolumes.remove("outside.iso");
                assertThat(availableFetches(server)).as("step 3: a volume the host no longer lists is not available")
                    .isEmpty();

                // 4. A fetch through a redirect (Microsoft's fwlink, a release page's latest link) follows it: the
                //    ISO the second address serves lands on the host with its size.
                byte[] iso = new byte[3072];
                try (StubHost plain = StubHost.start("isos.test");
                     StubHost secure = StubHost.startSecure("secure.test")) {
                    plain.serve("/latest", StubHost.Answer.redirect(plain.url("/files/live.iso")));
                    plain.serve("/files/live.iso", StubHost.Answer.ok("application/octet-stream", iso));
                    new InstallMedia().transfer(server, "live.iso", plain.url("/latest"), ProgressSink.SILENT,
                        () -> { });
                    assertThat(plain.hits("/files/live.iso")).as("step 4: the redirect was followed").isEqualTo(1);
                    assertThat(incus.daemon.customVolumes.get("live.iso")).as("step 4: the ISO is on the host")
                        .containsEntry("content_type", "iso").containsEntry("config", Map.of("size", "3072"));

                    // 5. A redirect from HTTPS to plain HTTP is never followed: the fetch fails naming the hop it was
                    //    refused at, and that reason is its stored ending.
                    secure.serve("/iso", StubHost.Answer.status(301, Map.of("Location", plain.url("/files/live.iso"))));
                    int refused = InstallMediaFetches.start(server, "downgraded.iso", progress -> new InstallMedia()
                        .transfer(server, "downgraded.iso", secure.url("/iso"), progress, progress::importing));
                    Row ended = Poll.value("the downgraded fetch ending", Duration.ofSeconds(10), () -> {
                        Row row = Models.get(InstallMediaFetchModel.class).findById(refused);
                        return InstallMediaFetches.stateOf(row).active() ? null : row;
                    });
                    String why = "download redirected from https://secure.test:" + secure.port()
                        + " to http://isos.test:" + plain.port() + ", which is not followed (HTTP 301): a move from"
                        + " HTTPS to plain HTTP is never followed";
                    assertThat((String) ended.get(InstallMediaFetchModel.ERROR)).as("step 5: refused, naming the hop")
                        .isEqualTo(why);
                    assertThat(plain.hits("/files/live.iso")).as("step 5: the plain address was never asked")
                        .isEqualTo(1);

                    // 6. The server's read lists its media from the tab's own view: the refused fetch with why, the
                    //    fetched ISO ready with its size.
                    assertThat(HostMediaTab.readLines(List.of(String.valueOf(socketHostId)), TenantConduits.operator())
                            .get(String.valueOf(socketHostId)))
                        .as("step 6: the server's read")
                        .extracting(line -> line.name() + ": " + line.value())
                        .containsExactly("media downgraded.iso: Failed: " + why, "media live.iso: Ready, 3 KB");
                }
            } finally {
                Models.get(InstallMediaFetchModel.class).find()
                    .where(InstallMediaFetchModel.HOST_ID.eq(socketHostId)).delete();
                Models.get(HostModel.class).delete(socketHostId);
            }
        }
    }

    /** A stored READY fetch of {@code name} onto the host, as the background lane writes its ending. */
    private static int readyFetch(int serverId, @NonNull String name) {
        Row row = Models.get(InstallMediaFetchModel.class).createEmptyRow();
        row.set(InstallMediaFetchModel.HOST_ID, serverId);
        row.set(InstallMediaFetchModel.NAME, name);
        row.set(InstallMediaFetchModel.STATE, InstallMediaFetchState.READY.token());
        row.set(InstallMediaFetchModel.PROGRESS, 1.0);
        row.set(InstallMediaFetchModel.FINISHED_AT, Now.instant());
        Models.get(InstallMediaFetchModel.class).save(row);
        return row.get(InstallMediaFetchModel.ID);
    }

    /** The names the host's Install media tab shows as fetched and available. */
    private static List<String> availableFetches(@NonNull Row server) {
        return HostMediaTab.view(server).fetches().stream()
            .filter(fetch -> !fetch.active() && fetch.reason() == null)
            .map(InstallMediaFetchView::name).toList();
    }

    /**
     * A machine whose record names no image changes its devices and goes away; only its deploy needs an image. An
     * ISO-installed VM declares the install_media origin; a VM the put-online wizard left on the catalog origin
     * without one (its first start refused, the record kept) is the record whose Detach met the deploy's refusal.
     */
    @Test
    void aMachineWithoutAnImageChangesItsDevicesAndGoesAwayOnlyItsDeployNeedsOne() throws Exception {
        try (FakeIncusSocket incus = FakeIncusSocket.start()) {
            incus.daemon.customVolumes.put("debian.iso",
                Map.of("name", "debian.iso", "content_type", "iso", "description", "Debian 13"));
            Integer socketHostId = socketHost(incus);
            Model instances = Models.get(InstanceModel.class);
            List<Integer> machines = new ArrayList<>();
            try {
                Operation<Row, ?, ?> attach = tabOperation("attach_install_media");
                Operation<Row, ?, ?> detach = tabOperation("detach_install_media");
                for (ImageOrigin origin : List.of(ImageOrigin.INSTALL_MEDIA, ImageOrigin.CATALOG)) {
                    String step = origin.key() + ": ";
                    Row machine = instances.createEmptyRow();
                    machine.set(InstanceModel.NAME, PREFIX + "imageless-" + origin.key());
                    machine.set(InstanceModel.KIND, "hohenheim:vm");
                    machine.set(InstanceModel.SETTINGS, Map.of(ImageOrigin.SETTING, origin.key()));
                    machine.set(InstanceModel.HOST_ID, socketHostId);
                    instances.save(machine);
                    int machineId = machine.get(InstanceModel.ID);
                    machines.add(machineId);

                    // 1. The Devices tab puts an ISO in the imageless machine's drive.
                    OperationPipeline.invoke(attachRequest(attach, instances.findById(machineId))
                        .form(Map.of("installMedia", "debian.iso")));
                    assertThat(deviceRows(machineId)).as("step 1 " + step + "the drive holds the ISO")
                        .singleElement()
                        .satisfies(row -> assertThat((String) row.get(InstanceDeviceModel.SOURCE_MEDIA))
                            .isEqualTo("debian.iso"));

                    // 2. And takes it out again: the detach never asks for an image.
                    OperationPipeline.invoke(attachRequest(detach, instances.findById(machineId)));
                    assertThat(deviceRows(machineId)).as("step 2 " + step + "the drive is empty again").isEmpty();

                    // 3. A NIC attaches and detaches the same way.
                    new InstanceDevices().attachNic(machineId, PREFIX + "eth1");
                    new InstanceDevices().detach(machineId, PREFIX + "eth1");
                    assertThat(deviceRows(machineId)).as("step 3 " + step + "no NIC row is left").isEmpty();
                }

                // 4. The deploy is the one verb that needs an image: the catalog machine without one is refused by
                //    name, the install_media machine is not refused for it.
                Throwable deploy = catchThrowable(() -> new InstanceService().deploy(machines.get(1)));
                assertThat(deploy).as("step 4: a catalog machine without an image does not deploy")
                    .isInstanceOf(Violations.class);
                assertThat(((Violations) deploy).all()).as("step 4: refused for its image, by name")
                    .anySatisfy(violation -> assertThat(violation.fieldName()).isEqualTo("settings.image"));
                Throwable emptyDeploy = catchThrowable(() -> new InstanceService().deploy(machines.get(0)));
                if (emptyDeploy instanceof Violations refused) {
                    assertThat(refused.all()).as("step 4: an install_media machine is never refused for its image")
                        .noneSatisfy(violation -> assertThat(violation.fieldName()).isEqualTo("settings.image"));
                }

                // 5. The machine that never deployed goes away when destroyed.
                new InstanceService().destroy(machines.get(1));
                assertThat(instances.findById(machines.get(1)))
                    .as("step 5: the imageless catalog machine is destroyed").isNull();
            } finally {
                Models.get(InstanceDeviceModel.class).find().where(InstanceDeviceModel.SOURCE_MEDIA.eq("debian.iso"))
                    .all().forEach(row -> Models.get(InstanceDeviceModel.class).delete(row.get(InstanceDeviceModel.ID)));
                machines.forEach(id -> HardDeletes.byId(instances, id));
                Models.get(HostModel.class).delete(socketHostId);
            }
        }
    }

    /** @return a new admitted Incus host served by this fake socket */
    private static Integer socketHost(FakeIncusSocket incus) {
        Row socketHost = Models.get(HostModel.class).createEmptyRow();
        socketHost.set(HostModel.NAME, PREFIX + "socket-host");
        socketHost.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        socketHost.set(HostModel.MODE, HostModel.MODE_LOCAL);
        socketHost.set(HostModel.INCUS_URL, incus.url());
        socketHost.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        socketHost.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        Models.get(HostModel.class).save(socketHost);
        HostFixtures.acknowledgePosture(socketHost);
        return socketHost.get(HostModel.ID);
    }

    private static OperationRequest<Row, ?, ?> attachRequest(Operation<Row, ?, ?> attach, Row instance) {
        return OperationRequest.of(attach, CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
            .subjects(List.of(instance));
    }

    /** @return the Devices tab's placed operation with this id, or null when the tab places none */
    private static Operation<Row, ?, ?> tabOperation(String id) {
        return new InstanceDevicesPage().actions().stream()
            .map(PanelAction::operation)
            .filter(operation -> operation.id().equals(Identifier.of("hohenheim", id)))
            .map(operation -> {
                @SuppressWarnings("unchecked")
                Operation<Row, ?, ?> typed = (Operation<Row, ?, ?>) operation;
                return typed;
            })
            .findFirst().orElse(null);
    }

    // -- capture --------------------------------------------------------------

    /**
     * Template capture: a STOPPED instance publishes and mints an UNAPPROVED prepared
     * template; running and tenant-originated calls refuse; the record settles back.
     */
    @Test
    void captureMintsAnUnapprovedPreparedTemplate() {
        int instanceId = mediaCapableInstance("media-surf-capture");
        Row instance = Models.get(InstanceModel.class).findById(instanceId);

        // 1. A RUNNING record refuses by name before anything is stamped.
        stampStatus(instanceId, InstanceModel.STATUS_RUNNING);
        assertThat(catchThrowable(() -> new InstanceTemplateCapture().capture(instanceId)))
            .as("step 1: a running instance cannot be captured")
            .isInstanceOf(Violations.class)
            .hasMessageContaining("template_capture_requires_stopped");

        // 2. A tenant-originated call is refused with the tier's uniform refusal.
        stampStatus(instanceId, InstanceModel.STATUS_STOPPED);
        RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.MANAGE, true);
        Throwable refused = catchThrowableInTenantScope(() ->
            new InstanceTemplateCapture().capture(instanceId));
        assertThat(refused)
            .as("step 2: capture is operator-only even for a manage holder")
            .isInstanceOf(Violations.class)
            .hasMessageContaining("instance_not_permitted");

        // 3. The operator capture publishes and mints the template.
        int templateId = new InstanceTemplateCapture().capture(instanceId);
        Row template = Models.get(InstanceTemplateModel.class).findById(templateId);
        assertThat(template).as("step 3: the template row exists").isNotNull();
        assertThat((Object) template.get(InstanceTemplateModel.APPROVED_AT))
            .as("step 3: it is UNAPPROVED -- capture and approval are two acts")
            .isNull();
        assertThat((Object) template.get(InstanceTemplateModel.KIND))
            .as("step 3: it keeps the instance's kind")
            .isEqualTo(instance.get(InstanceModel.KIND));
        Map<?, ?> settings = (Map<?, ?>) template.get(InstanceTemplateModel.SETTINGS);
        assertThat(String.valueOf(settings.get("image")))
            .as("step 3: the settings image is the published alias")
            .startsWith("tpl-media-surf-capture");
        assertThat(settings.get("image_origin"))
            .as("step 3: declared PREPARED -- resolved in the daemon's own store")
            .isEqualTo(ImageOrigin.PREPARED.key());
        assertThat(String.valueOf((Object) template.get(InstanceTemplateModel.SOURCE)))
            .as("step 3: the source records where it came from")
            .contains("captured from instance #" + instanceId);
        assertThat(FakeMediaRuntime.publishedAliases)
            .as("step 3: and the DAEMON really published that alias")
            .contains(String.valueOf(settings.get("image")));

        // 4. The record settled back to STOPPED, not stuck capturing.
        Row after = Models.get(InstanceModel.class).findById(instanceId);
        assertThat((String) after.get(InstanceModel.STATUS))
            .as("step 4: the record is back at stopped after the capture")
            .isEqualTo(InstanceModel.STATUS_STOPPED);
    }

    // -- the media surface ----------------------------------------------------

    /**
     * The Install media tab is INCUS-only and admin-panel-gated, its endpoints refuse
     * a non-admin, and deleting a referenced medium is refused BY NAME before any
     * daemon contact -- the reconcile would otherwise fail later, which is the worse
     * place to find out.
     */
    @Test
    void theHostMediaTabIsAdminAndIncusOnlyAndProtectsReferencedMedia() throws Exception {
        // 1. The tab renders for an admin on an INCUS host. The fixture daemon is
        //    unreachable, so the page states that by name instead of failing.
        var tab = adminGet("/admin/hosts/" + hostId + "/page/install-media");
        assertThat(tab.statusCode())
            .as("step 1: the Install media tab renders on an incus host").isEqualTo(200);

        // 2. A DOCKER host does not offer the tab at all: its daemon has no ISO
        //    volume to hold (hide AND 404, the devices-tab shape).
        Row docker = Models.get(HostModel.class).createEmptyRow();
        docker.set(HostModel.NAME, PREFIX + "docker-host");
        docker.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        docker.set(HostModel.MODE, HostModel.MODE_LOCAL);
        Models.get(HostModel.class).save(docker);
        Integer dockerId = docker.get(HostModel.ID);
        try {
            assertThat(adminGet("/admin/hosts/" + dockerId
                    + "/page/install-media").statusCode())
                .as("step 2: a docker host answers 404 for the media tab").isEqualTo(404);
        } finally {
            Models.get(HostModel.class).delete(dockerId);
        }

        // 2b. An UN-ENROLLED https Incus host renders the tab with the trust refusal
        //     as its named load error instead of 500ing: client CONSTRUCTION refusals
        //     (no pinned certificate) ride the same lane as an unreachable daemon.
        //     Found live on the first walkthrough of this page.
        Row unenrolled = Models.get(HostModel.class).createEmptyRow();
        unenrolled.set(HostModel.NAME, PREFIX + "unenrolled");
        unenrolled.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        unenrolled.set(HostModel.MODE, HostModel.MODE_SSH);
        unenrolled.set(HostModel.SSH_TARGET, "root@unenrolled.test");
        unenrolled.set(HostModel.INCUS_URL, "https://unenrolled.test:8443");
        Models.get(HostModel.class).save(unenrolled);
        Integer unenrolledId = unenrolled.get(HostModel.ID);
        try {
            var trustRefused = adminGet("/admin/hosts/" + unenrolledId
                + "/page/install-media");
            assertThat(trustRefused.statusCode())
                .as("step 2b: an un-enrolled host's media tab renders (200), never 500s")
                .isEqualTo(200);
            assertThat(trustRefused.body())
                .as("step 2b: and states the trust refusal by name")
                .contains("no pinned Incus server certificate");
        } finally {
            Models.get(HostModel.class).delete(unenrolledId);
        }

        // 3. The fetch endpoint refuses a NON-admin outright (the endpoint declares
        //    the admin permission), so media provenance stays an operator act.
        TestSession tenant = sessionFor(tenantId);
        var refused = httpPostForm("/servers/" + hostId + "/media/fetch",
            "name=sneaky&url=https://example.test/x.iso", tenant.token(), tenant.csrf());
        assertThat(refused.statusCode())
            .as("step 3: a tenant cannot reach the media fetch endpoint")
            .isIn(401, 403, 404);

        // 4. An admin fetch with a NON-http URL is refused by the URL policy before
        //    any download or daemon contact, and lands back on the tab with the error.
        var badUrl = httpPostForm("/servers/" + hostId + "/media/fetch",
            "name=media-surf-iso&url=file:///etc/passwd", sessionToken, csrfToken);
        assertThat(badUrl.statusCode())
            .as("step 4: the refusal is a redirect back to the tab").isIn(302, 303);
        var flash = popFlash(badUrl);
        assertThat(flash)
            .as("step 4: a refusal flash was stashed").isNotNull();
        assertThat(flash.message().key())
            .as("step 4: and it names the URL policy refusal")
            .isEqualTo("media_url_invalid");

        // 4b. An http URL at a NON-PUBLIC address (loopback, the cloud metadata
        //     address) is refused by the outbound guard by name, before any daemon
        //     contact or connection: the fetch runs on the controller's network.
        for (String privateUrl : List.of("http://127.0.0.1:8080/x.iso",
                "http://169.254.169.254/latest/meta-data", "http://[::1]/x.iso")) {
            var privateFetch = httpPostForm("/servers/" + hostId + "/media/fetch",
                "name=media-surf-iso&url=" + URLEncoder.encode(privateUrl, StandardCharsets.UTF_8),
                sessionToken, csrfToken);
            assertThat(privateFetch.statusCode())
                .as("step 4b: a private-address fetch redirects back to the tab: " + privateUrl)
                .isIn(302, 303);
            var privateFlash = popFlash(privateFetch);
            assertThat(privateFlash)
                .as("step 4b: a refusal flash was stashed for " + privateUrl).isNotNull();
            assertThat(privateFlash.message().key())
                .as("step 4b: and it is the named non-public refusal for " + privateUrl)
                .isEqualTo("media_url_not_public");
        }

        // 5. Deleting a medium a cdrom row still references is refused BY NAME,
        //    naming the instance, before any daemon contact.
        int instanceId = mediaCapableInstance("media-surf-holder");
        new InstanceDevices().attachCdrom(instanceId, PREFIX + "cd", "held-iso");
        var inUse = httpPostForm("/servers/" + hostId + "/media/delete",
            "name=held-iso", sessionToken, csrfToken);
        assertThat(inUse.statusCode())
            .as("step 5: the in-use refusal redirects back to the tab").isIn(302, 303);
        var inUseFlash = popFlash(inUse);
        assertThat(inUseFlash)
            .as("step 5: an in-use refusal flash was stashed").isNotNull();
        assertThat(inUseFlash.message().key())
            .as("step 5: and it is the named in-use refusal, decided from the rows"
                + " BEFORE any daemon contact")
            .isEqualTo("media_in_use");
    }

    /**
     * Managing install media is its OWN permission, not a facet of being an admin.
     * The subject here is a FULL admin (the wildcard grant every operator starts
     * with) carrying an explicit denial of just this one permission: it neither sees
     * the tab nor reaches the endpoints, and lifting the denial is what changes that.
     * Some admins may, some may not -- which a permission folded into admin.access
     * could never express.
     */
    @Test
    void installMediaIsItsOwnPermissionSeparateFromBeingAnAdmin() throws Exception {
        UUID operatorId = ApiSupport.user("media-surf-operator@hohenheim.local", "Media Operator");
        GrantService.createDirectGrant(GrantSubjectType.USER, operatorId, "*", true);
        Row denial = GrantService.createDirectGrant(GrantSubjectType.USER, operatorId,
            HohenheimSources.MEDIA_MANAGE.value(), false);
        TestSession operator = sessionFor(operatorId);

        try {
            // 1. THE CONTROL: this really is an admin. A neighbouring tab on the very
            //    same record answers, so step 2 is about the media permission and not
            //    about a principal who can reach nothing.
            assertThat(httpGet("/admin/hosts/" + hostId + "/page/overview",
                    operator.token()).statusCode())
                .as("step 1: the operator IS an admin -- another server tab answers")
                .isEqualTo(200);

            // 2. HIDE: the tab is filtered out of the record's own tab strip, so the
            //    surface never offers an affordance that could only refuse.
            var overview = httpGet("/admin/hosts/" + hostId + "/page/overview",
                operator.token());
            assertThat(overview.body())
                .as("step 2: the media tab is not offered in the tab strip")
                .doesNotContain("/page/install-media");

            // 2b. AND ENFORCE: its route refuses too. 403 rather than 404 is the
            //     framework's requiredPermission lane (visibleFor is the 404 one), and
            //     it is the right shape here -- the tab's EXISTENCE is public product
            //     knowledge, only this host's media is not.
            assertThat(httpGet("/admin/hosts/" + hostId + "/page/install-media",
                    operator.token()).statusCode())
                .as("step 2b: an admin denied the media permission cannot open the tab")
                .isEqualTo(403);

            // 3. Nor can they reach the write endpoints -- the gate is not the page.
            assertThat(httpPostForm("/servers/" + hostId + "/media/fetch",
                    "name=media-surf-nope&url=https://example.test/x.iso",
                    operator.token(), operator.csrf()).statusCode())
                .as("step 3: nor fetch")
                .isIn(401, 403, 404);
            assertThat(httpPostForm("/servers/" + hostId + "/media/delete",
                    "name=held-iso", operator.token(), operator.csrf()).statusCode())
                .as("step 3: nor delete")
                .isIn(401, 403, 404);
            assertThat(httpPostForm("/servers/" + hostId + "/media/upload?name=media-surf-nope",
                    "", operator.token(), operator.csrf()).statusCode())
                .as("step 3: nor upload -- the streaming lane declares the same permission")
                .isIn(401, 403, 404);

            // 4. THE POSITIVE ANCHOR: lift the denial and exactly this opens, which is
            //    what makes steps 2-3 a gate rather than a broken page.
            GrantService.deleteDirectGrant(GrantSubjectType.USER, operatorId,
                denial.get(be.elevenways.zenit.auth.model.GrantModel.ID));
            TestSession granted = sessionFor(operatorId);

            assertThat(httpGet("/admin/hosts/" + hostId + "/page/install-media",
                    granted.token()).statusCode())
                .as("step 4: the media permission is what opens the tab")
                .isEqualTo(200);
        } finally {
            Models.get(UserModel.class).delete(operatorId);
        }
    }

    /**
     * A CONTAINER captures like a VM now: its kind declares an image origin, so the
     * minted template's prepared alias is resolved in the host's own store instead of
     * being re-resolved against simplestreams under a name that is not there.
     */
    @Test
    void aContainerKindCapturesIntoAPreparedTemplateToo() {
        InstanceKindHandler container = InstanceKinds.getHandler(
            SystemContainerKind.ID.toString());

        assertThat(container)
            .as("the incus container kind is registered").isNotNull();
        assertThat(container.supportsTemplateCapture())
            .as("a container declares template capture")
            .isTrue();

        // The declaration and its enforcement land together: the origin field exists,
        // offers exactly catalog and prepared, and specFor CARRIES the choice into the
        // spec -- an unwired vocabulary is what kept this kind out of capture before.
        assertThat(SystemContainerKind.IMAGE_ORIGIN.getValues().keySet())
            .as("the container offers catalog, prepared and imported, and NOT install media"
                + " -- a shared-kernel workload has no firmware to boot an ISO with")
            .containsExactlyInAnyOrder(ImageOrigin.CATALOG.key(), ImageOrigin.PREPARED.key(),
                ImageOrigin.IMPORTED.key());

        InstanceSpec prepared = container.specFor(4242, Map.of(
            "image", "tpl-captured-thing",
            "image_origin", ImageOrigin.PREPARED.key()));
        assertThat(prepared.imageOrigin())
            .as("specFor carries the declared origin into the spec")
            .isEqualTo(ImageOrigin.PREPARED);

        // And the default is unchanged for every container that declares nothing,
        // so adding the field cannot have repointed existing workloads.
        assertThat(container.specFor(4243, Map.of("image", "images:debian/12")).imageOrigin())
            .as("an undeclared origin still means the catalog")
            .isEqualTo(ImageOrigin.CATALOG);
    }

    // -- plumbing -------------------------------------------------------------

    /** Run the body inside a tenant request scope and return what it threw. */
    private Throwable catchThrowableInTenantScope(@NonNull Runnable body) {
        Throwable[] thrown = new Throwable[1];
        TenantConduits.as(new UserPrincipal(tenantId, "Media Surface Tenant"), () -> {
            thrown[0] = catchThrowable(body::run);
        });
        return thrown[0];
    }

    private static void stampStatus(int instanceId, @NonNull String status) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        row.set(InstanceModel.STATUS, status);
        Models.get(InstanceModel.class).save(row);
    }

    private static String handleOf(int instanceId) {
        return "media-surf-instance-" + instanceId;
    }

    private int mediaCapableInstance(String name) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, FakeMediaKind.ID.toString());
        row.set(InstanceModel.SETTINGS, Map.of("image", "fake/image"));
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        this.instances.add(id);
        DAEMON.put(handleOf(id), new FakeMediaWorkload());
        return id;
    }

    private static List<Row> deviceRows(int instanceId) {
        return Models.get(InstanceDeviceModel.class).find()
            .where(InstanceDeviceModel.INSTANCE_ID.eq(instanceId)).all();
    }

    private static InstanceSpec mediaSpec(String handle) {
        return mediaSpec(handle, GuestDrivers.VIRTIO);
    }

    private static InstanceSpec mediaSpec(String handle, GuestDrivers drivers) {
        return InstanceSpec.builder(handle, "",
                ResourceLimits.of(1024, null),
                new ContainerHardening.Profile("incus-vm", List.of()),
                OwnerLabels.of(InstanceModel.MODEL_ID, 9377))
            .imageOrigin(ImageOrigin.INSTALL_MEDIA)
            .rootDiskGb(null)
            .guestDrivers(drivers)
            .build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> configOf(FakeIncusTransport daemon, String handle) {
        return (Map<String, Object>) daemon.instances.get(handle).get("config");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sourceOf(FakeIncusTransport daemon) {
        return (Map<String, Object>) daemon.lastCreateBody.get("source");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> devicesOf(FakeIncusTransport daemon, String handle) {
        return (Map<String, Object>) daemon.instances.get(handle).get("devices");
    }

    // -- the in-memory media-capable kind -------------------------------------

    private static final class FakeMediaWorkload {
        final Map<String, Integer> disks = new LinkedHashMap<>();
        final Map<String, String> cdroms = new LinkedHashMap<>();
    }

    private static final class FakeMediaRuntime
            implements InstanceRuntime, DeviceAttachSupport, ImagePublishSupport {

        static final List<String> publishedAliases = new ArrayList<>();

        @Override
        public @NonNull String create(@NonNull InstanceSpec spec) {
            DAEMON.computeIfAbsent(spec.handle(), handle -> new FakeMediaWorkload());
            return spec.handle();
        }

        @Override public void start(@NonNull String handle) {}

        @Override public void stop(@NonNull String handle, int graceSeconds) {}

        @Override public void destroy(@NonNull String handle) { DAEMON.remove(handle); }

        @Override
        public @NonNull InstanceStatus status(@NonNull String handle) {
            return new InstanceStatus(DAEMON.containsKey(handle)
                ? ContainerState.RUNNING : ContainerState.ABSENT, null);
        }

        private @NonNull FakeMediaWorkload require(InstanceSpec spec) throws IOException {
            FakeMediaWorkload workload = DAEMON.get(spec.handle());
            if (workload == null) {
                throw new IOException("no workload " + spec.handle());
            }
            return workload;
        }

        @Override
        public void ensureDisk(@NonNull InstanceSpec spec, @NonNull String name, int sizeGb)
                throws IOException {
            require(spec).disks.put(name, sizeGb);
        }

        @Override
        public Integer diskSizeGb(@NonNull InstanceSpec spec, @NonNull String name)
                throws IOException {
            return require(spec).disks.get(name);
        }

        @Override
        public void resizeDisk(@NonNull InstanceSpec spec, @NonNull String name, int sizeGb)
                throws IOException {
            require(spec).disks.put(name, sizeGb);
        }

        @Override
        public void ensureNic(@NonNull InstanceSpec spec, @NonNull String name) {
        }

        @Override
        public void ensureCdrom(@NonNull InstanceSpec spec, @NonNull String name,
                                @NonNull String mediaVolume) throws IOException {
            require(spec).cdroms.put(name, mediaVolume);
        }

        @Override
        public void removeDevice(@NonNull InstanceSpec spec, @NonNull String name,
                                 boolean disk) throws IOException {
            FakeMediaWorkload workload = require(spec);
            workload.disks.remove(name);
            workload.cdroms.remove(name);
        }

        @Override
        public void deleteVolumes(@NonNull InstanceSpec spec, @NonNull List<String> names) {
        }

        @Override
        public @NonNull String publishImage(@NonNull InstanceSpec spec, @NonNull String alias,
                                            String description) {
            publishedAliases.add(alias);
            return "fp-published-" + alias;
        }
    }

    /** An incus-runtime kind whose runtime carries devices, media AND publish. */
    private static final class FakeMediaKind implements InstanceKindHandler {

        @Override public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.NONE; }

        static final Identifier ID = Identifier.of("hohenheim", "fake_media_capable");
        static final Schema SETTINGS_SCHEMA = new Schema();
        static final StringField IMAGE = SETTINGS_SCHEMA.addField(
            StringField.builder().name("image").build());

        /** Holds the kind's id for this class version: a reloaded class takes it over from the version before it. */
        static void register() {
            InstanceKinds.replace(new FakeMediaKind());
        }

        @Override public @NonNull Identifier typeId() { return ID; }

        @Override public @NonNull String getDisplayName() { return "Fake media-capable"; }

        @Override public Icon getIcon() { return Icon.of("flask"); }

        @Override public BadgeColor color() { return ColorHue.GRAY; }

        @Override public Schema getSchema() { return SETTINGS_SCHEMA; }

        @Override public @NonNull Set<String> supportedRuntimes() { return Set.of(HostModel.RUNTIME_INCUS); }

        @Override public boolean supportsDevices() { return true; }

        @Override public boolean supportsInstallMedia() { return true; }

        @Override public boolean supportsTemplateCapture() { return true; }

        @Override
        public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
            return new FakeMediaRuntime();
        }

        @Override
        public @NonNull InstanceSpec specFor(int instanceId,
                                             @NonNull Map<String, Object> settings) {
            return InstanceSpec.builder("media-surf-instance-" + instanceId,
                    String.valueOf(settings.getOrDefault("image", "fake/image")),
                    ResourceLimits.of(512, null),
                    new ContainerHardening.Profile("fake-media", List.of()),
                    OwnerLabels.of(InstanceModel.MODEL_ID, instanceId))
                .build();
        }

        @Override
        public int defaultFootprintMb(@NonNull Map<String, Object> settings) {
            return 512;
        }
    }
}
