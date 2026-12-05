package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.server.cms.WorkloadErrors;
import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.cms.HostMediaTab;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusKernelIsolation;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
import be.elevenways.hohenheim.server.instance.InstallMedia;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.quota.Quotas;
import be.elevenways.zenit.common.validation.Violations;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * VMs against the REAL remote Incus daemon: a Linux VM provisioned from
 * CLOUD-INIT through the template mechanism (typed variables, secret lane), deployed
 * through the SAME driver seam as containers, network policy enforced and proven in the
 * DAEMON'S KERNEL as well as its config -- with the boundary deliberately broken and
 * repaired in place, so the isolation assertions are known to be able to fail -- disk and
 * NIC attached and resized UNDER QUOTA, and destroyed with reclaim verified AT THE DAEMON.
 *
 * 512 MiB VM + 128 MiB peer container: the host's 3.9 GiB is the binding limit.
 */
@Tag("slow") // live lane: needs a real daemon/host/image; runs via `zenit-dev test --all`
class IncusVmLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** The interval of every wait here: each probe is a daemon or database round trip. */
    private static final Duration POLL_INTERVAL = Duration.ofMillis(2000);

    // AIDEV-NOTE: the record name must be UNIQUE across live classes: the product's
    // authorized_keys comment is hohenheim-<name> (HostKeys.rotateIdentity), and
    // LiveIncusHost.authorizeKey sweeps by that comment -- a sibling fork enrolling
    // the same name deletes this fork's live key (observed 2026-08-10: this class
    // and IncusInstanceRuntimeLiveTest both used "live-incus").
    private static final String HOST = "live-incus-vm";

    /** Small cloud-variant VM image (cloud-init + incus agent); RAM rules out fatter ones. */
    private static final String VM_IMAGE = "alpine/3.22/cloud";

    /** The isolation peer: a plain system container on the same daemon. */
    private static final String PEER_IMAGE = "alpine/3.22";

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static String enrolledFingerprint;

    /**
     * AIDEV-NOTE: the ssh ADMIN lane is enrolled here on purpose, and it is not a
     * convenience. Without it {@link IncusKernelIsolation#available()} answers false for
     * an https daemon, so the driver's start-time check returns silently and
     * {@code VerifyIncusIsolation} reports the host unverifiable and repairs nothing --
     * the VM tier would run with its kernel-truth mechanism entirely INERT, which is what
     * this class did until 2026-08-06 and is why an unisolated VM could reach a tenant
     * peer with no layer noticing. A VM-tier host without this lane cannot back the Phase
     * 8 claim, so the test host carries the configuration the claim requires.
     */
    @BeforeAll
    static void setUp() throws Exception {
        remote = LiveIncusHost.requirePrimary();

        // ONE database per test class: the controller identity (and therefore every
        // daemon resource name) resolves through the CURRENT datasource, and a Db scope
        // is thread-local -- so a second, unregistered database would hand any
        // thread-hopping work a different controller's token than the records came from.
        datasource = APP.database();

        Db.run(datasource, () -> {
            enrolledFingerprint = remote.enrollThroughProduct(HOST, "hohenheim-live-vm");
        });
    }

    /**
     * Give back both working credentials this class borrowed from a real machine, and
     * PRINT the outcome: a cleanup that fails silently leaves root access behind.
     */
    @AfterAll
    static void tearDown() {
        if (remote == null) {
            return;
        }
        System.out.println("=== cleanup: shared objects -> "
            + remote.releaseControllerSharedObjects());
        System.out.println("=== cleanup: authorized_keys -> "
            + remote.releaseAuthorizedKeys());
        if (enrolledFingerprint != null) {
            try {
                remote.removeTrustEntry(enrolledFingerprint);
            } catch (IOException ignored) {
                // nothing enrolled, nothing to remove
            }
        }
    }

    @Test
    void cloudInitVmJourneyWithQuotedDevicesAndVerifiedReclaim() {
        Db.run(datasource, () -> {
            Row host = Models.get(HostModel.class).findByName(HOST);
            int hostId = host.get(HostModel.ID);
            IncusClient incus = new HostService().incusClientFor(HOST);
            InstanceService service = new InstanceService();
            InstanceDevices devices = new InstanceDevices(service);

            String diskBucket = OwnerBudget.DISK_GB.bucketOf("");
            String nicBucket = OwnerBudget.NICS.bucketOf("");
            long diskUsedBefore = Quotas.usedOf(diskBucket);
            long nicUsedBefore = Quotas.usedOf(nicBucket);
            Integer previousDiskCap = Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER);
            Integer previousNicCap = Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Quota.MAX_EXTRA_NICS_PER_OWNER);

            // 1. The TEMPLATE is the provisioning vocabulary: cloud-init user-data with
            //    a plain {{MARK}} and a generated secret {{VM_TOKEN}} placeholder, an
            //    approved operator catalog entry -- no second provisioning mechanism.
            int templateId = vmTemplate();
            Row template = Models.get(InstanceTemplateModel.class).findById(templateId);
            int id = new InstanceTemplates().createFromTemplate(template, "vm-journey",
                hostId, Map.of("MARK", "vm-live-proof"), null);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            String volumeName = handle + "-data";

            int peerId = peerRecord(hostId);
            String peerHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, peerId);

            try {
                Map<String, String> variables = new InstanceVariables().valuesFor(id);
                String token = variables.get("VM_TOKEN");
                assertThat(token)
                    .as("step 1: the blank secret variable was generated").isNotBlank();

                // 2. Deploy through the product funnel: same seam, kind=vm.
                assertThat(service.deploy(id).state())
                    .as("step 2: deploy reports RUNNING").isEqualTo(ContainerState.RUNNING);
                Map<String, Object> definition = instanceOf(incus, handle);
                assertThat(String.valueOf(definition.get("type")))
                    .as("step 2: the daemon holds a VIRTUAL MACHINE, not a container")
                    .isEqualTo("virtual-machine");
                Map<?, ?> config = (Map<?, ?>) definition.get("config");
                assertThat(config.get("security.secureboot"))
                    .as("step 2: secure boot is declared off (unsigned images)")
                    .isEqualTo("false");
                assertThat(String.valueOf(config.get("cloud-init.user-data")))
                    .as("step 2: cloud-init user-data landed with {{MARK}} SUBSTITUTED")
                    .contains("vm-live-proof").doesNotContain("{{MARK}}");
                assertThat(String.valueOf(config.get("cloud-init.user-data")))
                    .as("step 2: and the secret variable substituted too")
                    .contains(token);
                assertThat(config.get("limits.memory"))
                    .as("step 2: the memory cap landed").isEqualTo("512MiB");
                OwnerLabels.of(InstanceModel.MODEL_ID, id).forEach((key, value) ->
                    assertThat(config.get("user." + key))
                        .as("step 2: owner label %s stamped at create", key)
                        .isEqualTo(value));
                assertThat(infoOf(handle))
                    .as("step 2: the host's own CLI sees it RUNNING").contains("RUNNING");

                // 3. Image identity: the record pins the RESOLVED fingerprint (the
                //    daemon's volatile.base_image), never the mutable alias.
                String daemonFingerprint = String.valueOf(config.get("volatile.base_image"));
                String pinned = Models.get(InstanceModel.class).findById(id)
                    .get(InstanceModel.IMAGE_FINGERPRINT);
                assertThat(pinned)
                    .as("step 3: the record pins the daemon's resolved fingerprint")
                    .isEqualTo(daemonFingerprint)
                    .matches("[0-9a-f]{64}");

                // 4. Network policy AT THE DAEMON: the NIC references the shared ACL,
                //    the ACL carries every tenant-range reject, and the kernel ruleset
                //    (nftables, incus's own table) materializes the metadata-range
                //    reject -- three independent layers of the same fact.
                Map<?, ?> nic = (Map<?, ?>) ((Map<?, ?>) definition.get("devices")).get("eth0");
                assertThat(nic.get("security.acls"))
                    .as("step 4: the VM's NIC carries the isolation ACL")
                    .isEqualTo(IncusNetworkPolicy.aclName());
                String acl = query("/1.0/network-acls/" + IncusNetworkPolicy.aclName());
                assertThat(acl)
                    .as("step 4: the daemon's ACL rejects the private+metadata ranges")
                    .contains("10.0.0.0/8").contains("169.254.0.0/16")
                    .contains("192.168.0.0/16").contains("fc00::/7");
                assertThat(hostCommand("nft", "list", "ruleset"))
                    .as("step 4: the kernel ruleset carries the metadata-range reject")
                    .contains("169.254.0.0/16");

                // 5. Cloud-init actually RAN inside the guest (agent exec, bounded wait
                //    for the agent + first boot; blank-at-t0 is the documented trap).
                // TRAP: cloud-init status exits 2 for done-with-warnings (this image
                // warns about unavailable ssh host key types), and the ssh helper
                // throws on any nonzero exit -- without the `|| true` the probe reads
                // "" forever while the daemon happily answers "status: done".
                Poll.until("VM agent up and cloud-init finished", Duration.ofMillis(600_000), POLL_INTERVAL, () ->
                    execQuietly(handle, "cloud-init status || true").contains("done"));
                assertThat(exec(handle, "cat /root/hohenheim-mark"))
                    .as("step 5: write_files wrote the substituted plain variable")
                    .isEqualTo("vm-live-proof");
                assertThat(exec(handle, "cat /root/hohenheim-secret"))
                    .as("step 5: the generated secret landed via the secret lane")
                    .isEqualTo(token);
                assertThat(exec(handle, "ls /root/"))
                    .as("step 5: runcmd ran").contains("runcmd-ran");

                // 6. IPv4 egress proven with an ADDRESS LITERAL (never a hostname:
                //    Docker blackholes forwarded IPv4 while IPv6 works, so a hostname
                //    probe can lie).
                assertThat(exec(handle,
                    "wget -q -O- --timeout=8 http://1.1.1.1/ >/dev/null 2>&1"
                        + " && echo IPV4-OK || echo IPV4-DEAD"))
                    .as("step 6: the VM reaches the v4 internet by address literal")
                    .isEqualTo("IPV4-OK");

                // 7. ISOLATION, with the failing probe AND its positive anchor: deploy
                //    a peer container, wait for its v4 address, prove the HOST can ping
                //    it (the peer is really up) while the SAME probe from the VM FAILS
                //    (the ACL rejects the private ranges).
                assertThat(service.deploy(peerId).state())
                    .as("step 7: the peer container runs")
                    .isEqualTo(ContainerState.RUNNING);
                String[] peerIp = new String[1];
                Poll.until("peer container IPv4 present", Duration.ofMillis(60_000), POLL_INTERVAL, () -> {
                    peerIp[0] = LiveIncusHost.ipv4Of(incus, peerHandle);
                    return peerIp[0] != null;
                });
                assertThat(hostCommand("ping", "-c", "1", "-W", "2", peerIp[0]))
                    .as("step 7 anchor: the HOST reaches the peer at %s", peerIp[0])
                    .contains("1 received");
                assertThat(exec(handle, "ping -c 1 -W 2 " + peerIp[0]
                        + " >/dev/null 2>&1 && echo REACHED || echo ISOLATED"))
                    .as("step 7: the SAME probe from the VM is refused by the ACL")
                    .isEqualTo("ISOLATED");

                // 7b. The CONTROL-PLANE probe. The peer above proves tenant-to-tenant; the
                //     daemon host's own bridge address is what an unisolated tenant reaches
                //     the machine running the control plane through, and no second workload
                //     is involved in it at all.
                //
                //     AIDEV-NOTE: both probes measure the VM's OWN egress rules and nothing
                //     else, and that is a property of how this product configures the NIC,
                //     not of Incus. IncusNetworkPolicy.nicDevice sets
                //     security.acls.default.ingress.action=allow, so a peer's chain does NOT
                //     block the inbound leg -- verified on daystrom 2026-08-06, where a NIC
                //     left at the daemon's own default-deny ingress kept answering ISOLATED
                //     with the sender completely unfiltered, and the product-configured one
                //     answered REACHED. Never re-derive "the peer's chain protects it": if
                //     that ingress default ever changes, step 7d is what fails.
                String gateway = gatewayOf(incus, definition);
                assertThat(exec(handle, "ping -c 1 -W 2 " + gateway
                        + " >/dev/null 2>&1 && echo REACHED || echo ISOLATED"))
                    .as("step 7b: the VM cannot reach the daemon host at %s either", gateway)
                    .isEqualTo("ISOLATED");

                // 7c. KERNEL truth for the VM's LIVE tap, read through the product's own
                //     ssh lane -- the only layer that sees the upstream teardown race, in
                //     which incusd's postStop returns on a failed interface removal and
                //     never removes the filters, leaving chains that name a DEAD tap while
                //     the restarted VM's new tap matches nothing. The daemon's config and
                //     its ACL both read back perfectly in that state.
                IncusKernelIsolation kernel = IncusKernelIsolation.forHost(
                    Models.get(HostModel.class).findByName(HOST));
                assertThat(kernel.available())
                    .as("step 7c: this host's kernel is readable, so the VM tier's"
                        + " isolation is verified and not merely configured")
                    .isTrue();
                assertThat(missingKernelRules(kernel, handle))
                    .as("step 7c: and the kernel carries every tenant-range block for the"
                        + " VM's live tap")
                    .isEmpty();

                // 7d. THE COUNTERFACTUAL, run in place: break the boundary exactly the way
                //     incusd breaks it, and require every probe above to NOTICE. An
                //     isolation assertion that has never been shown to fail is not a
                //     boundary test, and this is the one shape it must catch -- the
                //     kernel losing the rules while the daemon keeps reporting them.
                dropVmChains(handle);
                assertThat(exec(handle, "ping -c 1 -W 2 " + peerIp[0]
                        + " >/dev/null 2>&1 && echo REACHED || echo ISOLATED"))
                    .as("step 7d: step 7's own probe catches a real isolation loss")
                    .isEqualTo("REACHED");
                assertThat(exec(handle, "ping -c 1 -W 2 " + gateway
                        + " >/dev/null 2>&1 && echo REACHED || echo ISOLATED"))
                    .as("step 7d: and so does the control-plane probe")
                    .isEqualTo("REACHED");
                assertThat(missingKernelRules(kernel, handle))
                    .as("step 7d: and so does kernel truth, naming the live tap")
                    .isNotEmpty();
                assertThat(String.valueOf(instanceOf(incus, handle).get("devices")))
                    .as("step 7d: while the daemon's own config still claims isolation --"
                        + " the divergence this whole mechanism exists for")
                    .contains(IncusNetworkPolicy.aclName());

                // 7e. Repaired through the product's own per-instance lever, and the
                //     boundary is measurably back on both probes.
                enforceKernel(kernel, handle);
                assertThat(missingKernelRules(kernel, handle))
                    .as("step 7e: the repair restored the kernel rules").isEmpty();
                assertThat(exec(handle, "ping -c 1 -W 2 " + gateway
                        + " >/dev/null 2>&1 && echo REACHED || echo ISOLATED"))
                    .as("step 7e: and the VM is refused by the daemon host again")
                    .isEqualTo("ISOLATED");
                assertThat(exec(handle,
                    "wget -q -O- --timeout=8 http://1.1.1.1/ >/dev/null 2>&1"
                        + " && echo IPV4-OK || echo IPV4-DEAD"))
                    .as("step 7e: the repair did not sever the NIC")
                    .isEqualTo("IPV4-OK");

                // 8. DISK under quota: exactly 2 GB of operator headroom.
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER,
                    (int) diskUsedBefore + 2);
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Quota.MAX_EXTRA_NICS_PER_OWNER,
                    (int) nicUsedBefore + 1);

                devices.attachDisk(id, "data", 1);
                assertThat(Quotas.usedOf(diskBucket))
                    .as("step 8: the attach charged 1 GB").isEqualTo(diskUsedBefore + 1);
                String volume = query("/1.0/storage-pools/default/volumes/custom/" + volumeName);
                assertThat(volume)
                    .as("step 8: the daemon holds the 1GiB block volume")
                    .contains("\"1GiB\"").contains("block");
                assertThat(instanceOf(incus, handle).get("devices").toString())
                    .as("step 8: the disk device is attached").contains("data");
                Poll.until("guest sees the hotplugged disk", Duration.ofMillis(30_000), POLL_INTERVAL, () ->
                    execQuietly(handle, "ls /sys/block").contains("sdb"));

                // 9. Resize while RUNNING is the daemon's own refusal, surfaced by
                //    name, ledger and daemon both untouched.
                Throwable running = catchThrowable(() -> devices.resizeDisk(id, "data", 2));
                assertThat(running).isInstanceOfSatisfying(Violations.class, refused ->
                    assertThat(refused.all()).anySatisfy(violation -> {
                        assertThat(violation.message().key()).isEqualTo("device_resize_failed");
                        assertThat(String.valueOf(violation.message().args().get("reason")))
                            .as("step 9: and the reason is the daemon's own 'in use'")
                            .containsIgnoringCase("in use");
                    }));
                assertThat(Quotas.usedOf(diskBucket))
                    .as("step 9: the refused resize spent nothing")
                    .isEqualTo(diskUsedBefore + 1);
                assertThat(query("/1.0/storage-pools/default/volumes/custom/" + volumeName))
                    .as("step 9: the daemon volume is still 1GiB").contains("\"1GiB\"");

                // 10. Stopped, the resize lands: daemon size 2GiB, ledger 2 GB, and
                //     the next GB is the NAMED quota refusal.
                service.stop(id);
                devices.resizeDisk(id, "data", 2);
                assertThat(query("/1.0/storage-pools/default/volumes/custom/" + volumeName))
                    .as("step 10: the daemon really resized to 2GiB").contains("\"2GiB\"");
                assertThat(Quotas.usedOf(diskBucket))
                    .as("step 10: the ledger counts 2 GB").isEqualTo(diskUsedBefore + 2);
                Throwable overCap = catchThrowable(() -> devices.resizeDisk(id, "data", 3));
                assertThat(violationKeyOf(overCap))
                    .as("step 10: growing past the cap is the named quota refusal")
                    .isEqualTo("disk_quota_reached");
                Throwable secondDisk = catchThrowable(() -> devices.attachDisk(id, "more", 1));
                assertThat(violationKeyOf(secondDisk))
                    .as("step 10: a second disk past the cap is refused too")
                    .isEqualTo("disk_quota_reached");

                // 11. NIC under quota: the extra NIC lands on the managed secondary
                //     bridge WITH the ACL (read back), the second one is refused.
                devices.attachNic(id, "extra");
                Map<?, ?> extraNic = (Map<?, ?>) ((Map<?, ?>) instanceOf(incus, handle)
                    .get("devices")).get("extra");
                assertThat(extraNic)
                    .as("step 11: the extra NIC device exists at the daemon").isNotNull();
                assertThat(extraNic.get("security.acls"))
                    .as("step 11: and it carries the isolation ACL -- no hole")
                    .isEqualTo(IncusNetworkPolicy.aclName());
                assertThat(extraNic.get("network"))
                    .as("step 11: on the managed secondary bridge")
                    .isEqualTo(IncusNetworkPolicy.extraNetwork());
                assertThat(Quotas.usedOf(nicBucket))
                    .as("step 11: the NIC slot is counted").isEqualTo(nicUsedBefore + 1);
                Throwable secondNic = catchThrowable(() -> devices.attachNic(id, "extrb"));
                assertThat(violationKeyOf(secondNic))
                    .as("step 11: a second NIC past the cap is the named refusal")
                    .isEqualTo("nic_quota_reached");

                // 12. Redeploy CONVERGES: the rootfs, the devices and the pin survive,
                //     and the guest sees both NICs.
                assertThat(service.deploy(id).state())
                    .as("step 12: redeploy runs").isEqualTo(ContainerState.RUNNING);
                Map<String, Object> converged = instanceOf(incus, handle);
                assertThat(((Map<?, ?>) converged.get("devices")).keySet().toString())
                    .as("step 12: disk and NIC survived the converge")
                    .contains("data").contains("extra");
                assertThat((String) Models.get(InstanceModel.class).findById(id)
                        .get(InstanceModel.IMAGE_FINGERPRINT))
                    .as("step 12: the pin is unchanged").isEqualTo(pinned);
                Poll.until("guest sees the second NIC", Duration.ofMillis(600_000), POLL_INTERVAL, () ->
                    execQuietly(handle, "ls /sys/class/net").contains("eth1"));

                // 13. DESTROY with verified reclaim AT THE DAEMON: instance absent,
                //     volume absent, device rows gone, every reservation released,
                //     record soft-deleted.
                service.destroy(id);
                assertThat(catchThrowable(() -> incus.instance(handle)))
                    .as("step 13: the VM is ABSENT at the daemon")
                    .isInstanceOfSatisfying(IncusClient.ApiException.class,
                        e -> assertThat(e.isNotFound()).isTrue());
                assertThat(query("/1.0/storage-pools/default/volumes/custom"))
                    .as("step 13: the data volume is gone from the pool")
                    .doesNotContain(volumeName);
                assertThat(Models.get(InstanceDeviceModel.class).find()
                        .where(InstanceDeviceModel.INSTANCE_ID.eq(id)).all())
                    .as("step 13: the device rows died with the record").isEmpty();
                assertThat(Quotas.usedOf(diskBucket))
                    .as("step 13: the disk reservation came back").isEqualTo(diskUsedBefore);
                assertThat(Quotas.usedOf(nicBucket))
                    .as("step 13: the NIC reservation came back").isEqualTo(nicUsedBefore);
                assertThat((Object) StoredRows.byId(Models.get(InstanceModel.class), id)
                        .get(InstanceModel.DELETED_AT))
                    .as("step 13: the record is soft-deleted, not erased").isNotNull();
                service.destroy(peerId);
                assertThat(catchThrowable(() -> incus.instance(peerHandle)))
                    .as("step 13: the peer is gone too")
                    .isInstanceOfSatisfying(IncusClient.ApiException.class,
                        e -> assertThat(e.isNotFound()).isTrue());
            } finally {
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Quota.MAX_DISK_GB_PER_OWNER,
                    previousDiskCap == null ? 0 : previousDiskCap);
                Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Quota.MAX_EXTRA_NICS_PER_OWNER,
                    previousNicCap == null ? 0 : previousNicCap);
                remote.forceDelete(handle);
                remote.forceDelete(peerHandle);
                cleanupDaemonLeftovers(incus, volumeName);
            }
        });
    }

    /**
     * The ROOT disk knob against real iron: the size the product declares is the size
     * the hypervisor gives the guest, growing works only while stopped, and shrinking is
     * refused. Its own instance rather than a step in the journey above, because that
     * journey pins the disk-GB cap to exactly its attached disk's headroom and a root
     * charge would move the arithmetic under it.
     *
     * AIDEV-NOTE: the assertion that matters is the GUEST'S OWN block device size, read
     * from /sys/block/sda/size inside the VM. The daemon's own read-backs are NOT
     * independent evidence here: measured 2026-08-07 on Incus 7.3 + btrfs, growing a
     * RUNNING VM's root device updates the config and does nothing, and from then on
     * GET /1.0/instances/x, its /state disk.root.total AND `storage volume info` all
     * echo the config value while the backing file stays at the old size. Everything the
     * API can tell you agrees with itself and is wrong; only the guest disagrees.
     */
    @Test
    void aDeclaredRootDiskIsTheSizeTheGuestActuallyGets() {
        Db.run(datasource, () -> {
            Row host = Models.get(HostModel.class).findByName(HOST);
            int hostId = host.get(HostModel.ID);
            IncusClient incus = new HostService().incusClientFor(HOST);
            InstanceService service = new InstanceService();

            String diskBucket = OwnerBudget.DISK_GB.bucketOf("");
            long diskUsedBefore = Quotas.usedOf(diskBucket);

            // 1. A VM record DECLARING a 6 GB root (the image's own volume is 4 GiB,
            //    which the daemon refuses to go under -- a real constraint, not ours).
            Row row = Models.get(InstanceModel.class).createEmptyRow();
            row.set(InstanceModel.NAME, "vm-root-disk");
            row.set(InstanceModel.KIND, "hohenheim:vm");
            row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of(
                "image", VM_IMAGE, "memory_limit_mb", 512, "root_disk_gb", 6)));
            row.set(InstanceModel.HOST_ID, hostId);
            Models.get(InstanceModel.class).save(row);
            int id = row.get(InstanceModel.ID);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);

            assertThat(Quotas.usedOf(diskBucket))
                .as("step 1: the declared root disk charged the owner's disk cap")
                .isEqualTo(diskUsedBefore + 6);

            try {
                // 2. Deployed, the DAEMON holds a root device at the declared size.
                assertThat(service.deploy(id).state())
                    .as("step 2: the VM runs").isEqualTo(ContainerState.RUNNING);
                Map<?, ?> rootDevice = (Map<?, ?>) ((Map<?, ?>) instanceOf(incus, handle)
                    .get("devices")).get("root");
                assertThat(rootDevice)
                    .as("step 2: the daemon holds an explicit root device").isNotNull();
                assertThat(rootDevice.get("size"))
                    .as("step 2: at the declared size").isEqualTo("6GiB");

                // 3. THE ONLY INDEPENDENT CHECK: the GUEST's own block device is 6 GiB.
                //    /sys/block/sda/size is in 512-byte sectors.
                Poll.until("VM agent up", Duration.ofMillis(600_000), POLL_INTERVAL, () ->
                    execQuietly(handle, "cat /sys/block/sda/size").trim().matches("\\d+"));
                assertThat(Long.parseLong(exec(handle, "cat /sys/block/sda/size").trim()) * 512L)
                    .as("step 3: the guest really sees a 6 GiB disk -- the hypervisor"
                        + " enforced it, not our bookkeeping")
                    .isEqualTo(6L * 1024 * 1024 * 1024);

                // 4. Growing while RUNNING is OUR refusal, by name, BEFORE the daemon
                //    gets a chance to accept it and do nothing (the measured trap).
                Row growing = Models.get(InstanceModel.class).findById(id);
                growing.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of(
                    "image", VM_IMAGE, "memory_limit_mb", 512, "root_disk_gb", 8)));
                Models.get(InstanceModel.class).save(growing);
                assertThat(catchThrowable(() -> service.deploy(id)))
                    .as("step 4: a running root grow is refused, naming the reason")
                    .isInstanceOfSatisfying(Violations.class, refused ->
                        assertThat(refused.all()).anySatisfy(violation -> {
                            assertThat(violation.message().key())
                                .isEqualTo("instance_deploy_failed");
                            assertThat(((Microcopy) violation.message().args().get("reason")).key())
                                .as("step 4: the stopped-only rule is an unrecognised failure, said in words")
                                .isEqualTo("deploy_failed_unknown");
                        }));
                assertThat(Long.parseLong(exec(handle, "cat /sys/block/sda/size").trim()) * 512L)
                    .as("step 4: and the guest's disk is untouched by the refusal")
                    .isEqualTo(6L * 1024 * 1024 * 1024);

                // 5. Stopped, the SAME deploy lands -- and the guest sees the new size.
                service.stop(id);
                assertThat(service.deploy(id).state())
                    .as("step 5: the stopped grow deploys").isEqualTo(ContainerState.RUNNING);
                Map<?, ?> grownDevice = (Map<?, ?>) ((Map<?, ?>) instanceOf(incus, handle)
                    .get("devices")).get("root");
                assertThat(grownDevice.get("size"))
                    .as("step 5: the daemon declares 8GiB").isEqualTo("8GiB");
                Poll.until("guest sees the grown disk", Duration.ofMillis(600_000), POLL_INTERVAL, () ->
                    execQuietly(handle, "cat /sys/block/sda/size").trim().matches("\\d+"));
                assertThat(Long.parseLong(exec(handle, "cat /sys/block/sda/size").trim()) * 512L)
                    .as("step 5: and the GUEST really got the extra 2 GiB")
                    .isEqualTo(8L * 1024 * 1024 * 1024);
                assertThat(Quotas.usedOf(diskBucket))
                    .as("step 5: the grow charged only the 2 GB delta")
                    .isEqualTo(diskUsedBefore + 8);

                // 6. Shrinking is refused at the WRITE, by name -- the storage the
                //    daemon already handed out cannot be given back, so neither can the
                //    reservation. The daemon is untouched and still holds 8GiB.
                service.stop(id);
                Row shrinking = Models.get(InstanceModel.class).findById(id);
                shrinking.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of(
                    "image", VM_IMAGE, "memory_limit_mb", 512, "root_disk_gb", 5)));
                assertThat(violationKeyOf(catchThrowable(() ->
                    Models.get(InstanceModel.class).save(shrinking))))
                    .as("step 6: a shrink is refused by name")
                    .isEqualTo("root_disk_shrink");
                assertThat(((Map<?, ?>) ((Map<?, ?>) instanceOf(incus, handle)
                        .get("devices")).get("root")).get("size"))
                    .as("step 6: and the daemon still holds 8GiB")
                    .isEqualTo("8GiB");
                assertThat(Quotas.usedOf(diskBucket))
                    .as("step 6: the refused shrink released nothing")
                    .isEqualTo(diskUsedBefore + 8);

                // 7. Destroy releases the root-disk reservation like any other.
                service.destroy(id);
                assertThat(Quotas.usedOf(diskBucket))
                    .as("step 7: destroying handed the root disk's 8 GB back")
                    .isEqualTo(diskUsedBefore);
            } finally {
                remote.forceDelete(handle);
            }
        });
    }

    /**
     * A machine its emulator cannot run says why in the emulator's own words, where Incus says only "Failed to run:
     * forkqemu ... exit status 1": in the start's refusal, which the tool answers with, and in the stored reason its
     * page and read show. The device it cannot have is an operator's own {@code raw.qemu.conf}, which every converge
     * keeps.
     */
    @Test
    void aMachineItsEmulatorCannotRunSaysWhy() {
        Db.run(datasource, () -> {
            Row host = Models.get(HostModel.class).findByName(HOST);
            InstanceService service = new InstanceService();
            Row row = Models.get(InstanceModel.class).createEmptyRow();
            row.set(InstanceModel.NAME, "d1-vm-no-start");
            row.set(InstanceModel.KIND, "hohenheim:vm");
            row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", VM_IMAGE, "memory_limit_mb", 512)));
            row.set(InstanceModel.HOST_ID, host.get(HostModel.ID));
            Models.get(InstanceModel.class).save(row);
            int id = row.get(InstanceModel.ID);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            try {
                // 1. Deployed and stopped: a machine that ran.
                assertThat(service.deploy(id).state()).as("step 1: the VM runs").isEqualTo(ContainerState.RUNNING);
                service.stop(id);

                // 2. An operator gives it a device its emulator does not have, at the daemon, once the daemon's own
                //    work on the stopped machine lets it be changed (measured: "busy running a start operation").
                IncusClient incus = new HostService().incusClientFor(HOST);
                Poll.until("the daemon takes the operator's device", Duration.ofMillis(120_000), POLL_INTERVAL,
                    () -> withOperatorDevice(incus, handle));

                // 3. Its start is refused in the emulator's own words, never as an unknown failure.
                Throwable refused = catchThrowable(() -> service.start(id, DeployTrigger.MANUAL));
                assertThat(refused).as("step 3: the start is refused").isInstanceOf(Violations.class);
                Microcopy reason = (Microcopy) ((Violations) refused).all().get(0).message().args().get("reason");
                assertThat(reason.key()).as("step 3: said as a machine that did not start")
                    .isEqualTo("deploy_failed_machine_start");
                assertThat(HohenheimViolations.reasonOf(refused)).as("step 3: the refusal's words, which a customer may"
                        + " read, never the host's own lines").contains("could not start its virtual machine")
                    .doesNotContain("d1-no-such-device");

                // 4. The record keeps that reason, which its page and its read show after "It never got to run."
                Row failed = Models.get(InstanceModel.class).findById(id);
                assertThat((String) failed.get(InstanceModel.STATUS)).as("step 4: error")
                    .isEqualTo(InstanceModel.STATUS_ERROR);
                WorkloadErrors.Reading reading = WorkloadErrors.readingOf(failed, true);
                assertThat(reading.technical()).as("step 4: a technical line").isNotNull();
                assertThat(TenantConduits.operator().text(reading.technical())).as("step 4: the emulator's words")
                    .contains("'d1-no-such-device' is not a valid device model name");
                assertThat(WorkloadErrors.readingOf(failed, false).technical())
                    .as("step 4: a delegated reader is given the sentence only").isNull();
            } finally {
                remote.forceDelete(handle);
            }
        });
    }

    /** A small Linux live system booting to a root shell on its serial console, fetched straight. */
    private static final String LIVE_ISO_URL =
        "https://dl-cdn.alpinelinux.org/alpine/v3.25/releases/x86_64/alpine-virt-3.25.0-x86_64.iso";

    /** A small live system behind two redirects (GitHub's release link to its asset host), the second drive's. */
    private static final String REDIRECTING_ISO_URL = "https://github.com/ivandavidov/minimal/releases/download/"
        + "15-Dec-2019/minimal_linux_live_15-Dec-2019_64-bit_uefi.iso";

    /**
     * Starts the machine named by its first argument with its serial console attached, boots the live ISO's kernel
     * from GRUB's command line with that console (the ISO's own menu names none and waits one second), logs in as root
     * and prints what the guest answers, between two marks, to a listing of its block and input devices.
     *
     * AIDEV-NOTE: the machine's firmware (OVMF) mirrors its console on the serial port, so GRUB's menu is seen and
     * driven there; the live system's init then puts a login on the console the kernel was given.
     */
    private static final String CONSOLE_PROBE = """
        import os, pty, select, subprocess, sys, time
        subprocess.run(['incus', 'stop', '--force', sys.argv[1]], check=False)
        pid, fd = pty.fork()
        if pid == 0:
            os.execvp('incus', ['incus', 'start', sys.argv[1], '--console'])
        out = b''
        def pump(seconds, until=None):
            global out
            end = time.time() + seconds
            while time.time() < end:
                if until is not None and until in out:
                    return True
                ready, _, _ = select.select([fd], [], [], 0.2)
                if ready:
                    try:
                        out += os.read(fd, 65536)
                    except OSError:
                        return False
            return until is None or until in out
        pump(120, b'Linux virt')
        os.write(fd, b'c')
        pump(10, b'grub>')
        out = out.replace(b'grub>', b'grub:')
        os.write(fd, b'linux /boot/vmlinuz-virt modules=loop,squashfs,sd-mod,usb-storage console=ttyS0,115200\\r')
        pump(10, b'grub>')
        out = out.replace(b'grub>', b'grub:')
        os.write(fd, b'initrd /boot/initramfs-virt\\r')
        pump(20, b'grub>')
        os.write(fd, b'boot\\r')
        end = time.time() + 240
        while b'login:' not in out and time.time() < end:
            pump(5, b'login:')
        os.write(fd, b'root\\r')
        pump(5)
        os.write(fd, b'echo MARK-BEGIN; ls -l /sys/block/; grep -i name= /proc/bus/input/devices; echo MARK-END\\r')
        pump(8)
        os.write(fd, b'\\x01q')
        pump(2)
        try:
            os.kill(pid, 9)
        except OSError:
            pass
        print(out.decode('utf-8', 'replace'))
        """;

    /**
     * A machine made for an installer without virtio drivers (Windows) on standard hardware, through the product: its
     * ISOs fetched onto the server (one behind redirects) and read with their size, the first in a USB optical drive
     * it boots from, the second hot-plugged beside it, its root disk on NVMe and its pointer a USB tablet, as the
     * daemon's definition and the booted guest's own kernel both say.
     */
    @Test
    void aMachineOnStandardHardwareBootsItsIsoFromUsbOntoNvme() {
        Db.run(datasource, () -> {
            Row server = Models.get(HostModel.class).findByName(HOST);
            int hostId = server.get(HostModel.ID);
            InstanceService service = new InstanceService();
            InstanceDevices devices = new InstanceDevices(service);
            InstallMedia media = new InstallMedia();
            String live = "pxa-win-alpine.iso";
            String second = "pxa-win-mll.iso";

            Row row = Models.get(InstanceModel.class).createEmptyRow();
            row.set(InstanceModel.NAME, "pxa-win-live");
            row.set(InstanceModel.KIND, "hohenheim:vm");
            row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image_origin", "install_media",
                "guest_drivers", "standard", "memory_limit_mb", 512, "root_disk_gb", 2, "guest_agent", false)));
            row.set(InstanceModel.HOST_ID, hostId);
            Models.get(InstanceModel.class).save(row);
            int id = row.get(InstanceModel.ID);
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, id);
            try {
                // 1. Both ISOs are fetched onto the server, the second through its redirects, each hop judged again;
                //    the server's read lists them ready with their size.
                for (Map.Entry<String, String> fetch : Map.of(live, LIVE_ISO_URL, second, REDIRECTING_ISO_URL)
                        .entrySet()) {
                    media.requireFetchable(server, fetch.getKey(), fetch.getValue());
                    try {
                        media.transfer(server, fetch.getKey(), fetch.getValue(), ProgressSink.SILENT, () -> { });
                    } catch (IOException failed) {
                        throw new RuntimeException(failed);
                    }
                }
                List<String> read = HostMediaTab.readLines(List.of(String.valueOf(hostId)), TenantConduits.operator())
                    .get(String.valueOf(hostId)).stream().map(line -> line.name() + ": " + line.value()).toList();
                System.out.println("=== the server's media:\n" + String.join("\n", read));
                assertThat(read).as("step 1: both ISOs ready with their size")
                    .contains("media " + live + ": Ready, 68 MB", "media " + second + ": Ready, 10 MB");

                // 2. The live ISO in its drive, deployed: the definition puts it on USB, the root disk on NVMe under
                //    the higher boot priority, and adds the USB tablet.
                devices.attachInstallMedia(id, live);
                assertThat(service.deploy(id).state()).as("step 2: the machine runs")
                    .isEqualTo(ContainerState.RUNNING);
                // 3. The second ISO goes into a running machine's second drive.
                assertThat(devices.attachInstallMedia(id, second)).as("step 3: a drive of its own").isEqualTo("cdrom2");
                String definition = hostCommand("incus", "config", "show", handle);
                System.out.println("=== " + handle + ":\n" + definition);
                assertThat(definition).as("step 3: both ISOs on USB, the root disk on NVMe, a USB tablet")
                    .contains("io.bus: usb").contains("source: " + live).contains("source: " + second)
                    .contains("io.bus: nvme").contains("driver = \"usb-tablet\"");

                // 4. Inside the booted live system its own kernel sees the drives on USB, the disk on NVMe and the
                //    tablet.
                String console;
                try {
                    console = remote.hostCommand(300, "python3", "-c", HostShell.quote(CONSOLE_PROBE), handle);
                } catch (IOException failed) {
                    throw new RuntimeException(failed);
                }
                System.out.println("=== console of " + handle + ":\n" + console);
                assertThat(console).as("step 4: the live system answered on its console").contains("MARK-END");
                // The live system's ls colours its names; the escapes go before the names are read.
                String seen = console.substring(console.lastIndexOf("MARK-BEGIN"), console.lastIndexOf("MARK-END"))
                    .replaceAll("\u001B\\[[0-9;]*m", "");
                System.out.println("=== inside " + handle + ":\n" + seen);
                assertThat(seen.lines().filter(line -> line.contains(" sr")).toList())
                    .as("step 4: two optical drives, both on USB").hasSize(2)
                    .allSatisfy(line -> assertThat(line).contains("/usb"));
                assertThat(seen.lines().filter(line -> line.contains("nvme0n1 ->")).toList())
                    .as("step 4: the root disk an NVMe drive").singleElement()
                    .satisfies(line -> assertThat(line).contains("/nvme/"));
                assertThat(seen).as("step 4: the pointer a USB tablet").contains("QEMU USB Tablet");

                service.destroy(id);
            } finally {
                remote.forceDelete(handle);
                // A step that failed before the destroy leaves the drives' rows, which keep the media in use.
                Models.get(InstanceDeviceModel.class).find().where(InstanceDeviceModel.INSTANCE_ID.eq(id)).delete();
                for (String name : List.of(live, second)) {
                    try {
                        media.delete(server, name);
                    } catch (RuntimeException left) {
                        System.out.println("=== cleanup of " + name + " -> " + left.getMessage());
                    }
                }
                System.out.println("=== media left: " + hostCommand("incus", "storage", "volume", "list", "default",
                    "type=custom", "-c", "n", "-f", "csv"));
            }
        });
    }

    // -- fixtures -------------------------------------------------------------

    private static int vmTemplate() {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", VM_IMAGE);
        settings.put("memory_limit_mb", 512);
        settings.put("cloud_init", """
            #cloud-config
            write_files:
              - path: /root/hohenheim-mark
                content: "{{MARK}}"
              - path: /root/hohenheim-secret
                content: "{{VM_TOKEN}}"
                permissions: "0600"
            runcmd:
              - touch /root/runcmd-ran
            """);

        Row template = Models.get(InstanceTemplateModel.class).createEmptyRow();
        template.set(InstanceTemplateModel.NAME, "vm-live-fixture");
        template.set(InstanceTemplateModel.KIND, "hohenheim:vm");
        template.set(InstanceTemplateModel.SETTINGS, settings);
        template.set(InstanceTemplateModel.REINSTALL_POLICY,
            InstanceTemplateModel.REINSTALL_PRESERVE);
        template.set(InstanceTemplateModel.APPROVED_AT, Now.instant());
        Models.get(InstanceTemplateModel.class).save(template);
        int templateId = template.get(InstanceTemplateModel.ID);

        Row mark = Models.get(InstanceTemplateVariableModel.class).createEmptyRow();
        mark.set(InstanceTemplateVariableModel.TEMPLATE_ID, templateId);
        mark.set(InstanceTemplateVariableModel.KEY, "MARK");
        mark.set(InstanceTemplateVariableModel.TYPE, "hohenheim:string");
        mark.set(InstanceTemplateVariableModel.REQUIRED, true);
        mark.set(InstanceTemplateVariableModel.SETTINGS, Map.of());
        Models.get(InstanceTemplateVariableModel.class).save(mark);

        Row token = Models.get(InstanceTemplateVariableModel.class).createEmptyRow();
        token.set(InstanceTemplateVariableModel.TEMPLATE_ID, templateId);
        token.set(InstanceTemplateVariableModel.KEY, "VM_TOKEN");
        token.set(InstanceTemplateVariableModel.TYPE, "hohenheim:secret");
        token.set(InstanceTemplateVariableModel.SETTINGS,
            Map.of("generate", true, "generate_bytes", 18));
        Models.get(InstanceTemplateVariableModel.class).save(token);
        return templateId;
    }

    private static int peerRecord(int hostId) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "vm-isolation-peer");
        row.set(InstanceModel.KIND, "hohenheim:system_container");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(
            Map.of("image", PEER_IMAGE, "memory_limit_mb", 128)));
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    // -- plumbing -------------------------------------------------------------

    private static String violationKeyOf(Throwable thrown) {
        assertThat(thrown).isInstanceOf(Violations.class);
        return ((Violations) thrown).all().get(0).message().key();
    }

    private static String exec(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** Exec that answers "" instead of throwing (poll probes while the agent is down). */
    private static String execQuietly(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException notReady) {
            return "";
        }
    }

    private static String hostCommand(String... command) {
        try {
            return remote.hostCommand(command);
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

    private static String infoOf(String handle) {
        try {
            return remote.instanceInfoOrError(handle);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** @return whether the daemon took a QEMU device of an unknown model into the machine's own configuration */
    @SuppressWarnings("unchecked")
    private static boolean withOperatorDevice(IncusClient incus, String handle) {
        Map<String, Object> definition = new LinkedHashMap<>(instanceOf(incus, handle));
        Map<String, Object> config = new LinkedHashMap<>((Map<String, Object>) definition.get("config"));
        config.put("raw.qemu.conf", "[device \"d1_missing\"]\ndriver = \"d1-no-such-device\"\n");
        definition.put("config", config);
        try {
            incus.updateInstance(handle, definition);
            return true;
        } catch (IncusClient.ApiException busy) {
            if (busy.isBusy() || String.valueOf(busy.getMessage()).contains("Instance is busy running")) {
                return false;
            }
            throw new RuntimeException(busy);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static Map<String, Object> instanceOf(IncusClient incus, String handle) {
        try {
            return incus.instance(handle);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * The daemon bridge's OWN address, derived from the NIC's declared network -- the
     * one-sided probe target. Never a hardcoded subnet: the managed bridge's range is
     * auto-assigned by the daemon and differs per host.
     */
    private static String gatewayOf(IncusClient incus, Map<String, Object> definition) {
        Map<?, ?> nic = (Map<?, ?>) ((Map<?, ?>) definition.get("devices")).get("eth0");
        String network = String.valueOf(nic.get("network"));
        Map<String, Object> bridge;
        try {
            bridge = incus.network(network);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        assertThat(bridge).as("the daemon knows the NIC's network '%s'", network).isNotNull();
        String cidr = String.valueOf(((Map<?, ?>) bridge.get("config")).get("ipv4.address"));
        assertThat(cidr).as("bridge '%s' has an IPv4 subnet", network).contains("/");
        return cidr.substring(0, cidr.indexOf('/'));
    }

    /** Kernel truth for one workload, or the verifier's own refusal as a failure. */
    private static List<String> missingKernelRules(IncusKernelIsolation kernel, String handle) {
        try {
            return kernel.inspect(handle).missing();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** The product's verify-repair-reverify lever; a refusal fails the journey. */
    private static void enforceKernel(IncusKernelIsolation kernel, String handle) {
        try {
            kernel.enforce(handle);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Break the boundary the way incusd breaks it: remove the instance's bridge-filter
     * chains while it runs, leaving every daemon-side fact intact.
     */
    private static void dropVmChains(String handle) {
        for (String hook : List.of("in", "fwd", "out")) {
            try {
                remote.hostCommand("nft", "delete", "chain", "bridge",
                    IncusKernelIsolation.TABLE, hook + "." + handle + "."
                        + IncusNetworkPolicy.NIC);
            } catch (IOException absent) {
                // a chain the daemon never made is not an error; 7d measures the outcome
            }
        }
    }

    /** Best-effort daemon cleanup so the class leaves the daemon EMPTY of its resources. */
    private static void cleanupDaemonLeftovers(IncusClient incus, String volumeName) {
        try {
            incus.deleteCustomVolume("default", volumeName);
        } catch (IOException ignored) {
            // already gone (the journey's own destroy is the verified path)
        }
    }
}
