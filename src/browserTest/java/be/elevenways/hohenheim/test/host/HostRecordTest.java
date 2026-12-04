package be.elevenways.hohenheim.test.host;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.server.host.HostAdmission;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The grown host record as a journey, daemon-free: admission gates placement,
 * admit needs a passing preflight, removal refuses while owned resources remain,
 * and a probe failure is TYPED and STORED instead of swallowed into zeroed
 * capacity.
 */
class HostRecordTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static SqlDatasource datasource;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        // ONE database per test class: the controller identity (and therefore every
        // daemon resource name) resolves through the CURRENT datasource, and a Db scope
        // is thread-local -- so a second, unregistered database would hand any
        // thread-hopping work a different controller's token than the records came from.
    }

    private static int instanceRecord(String name, Integer serverId) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "command", "sleep 60"));
        if (serverId != null) {
            row.set(InstanceModel.HOST_ID, serverId);
        }
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /** Admission and posture gate instance placement BEFORE any daemon contact. */
    @Test
    void admissionAndPostureGateInstancePlacement() {
        Db.run(datasource, () -> {
            int localId = HostModel.localHostId();
            Row local = Models.get(HostModel.class).findById(localId);
            local.set(HostModel.ADMISSION, HostModel.ADMISSION_BLOCKED);
            local.set(HostModel.POSTURE, HostModel.POSTURE_TRUSTED_ONLY);
            Models.get(HostModel.class).save(local);
            int id = instanceRecord("gate-victim", null);
            InstanceService service = new InstanceService();

            // 1. A host with no successful probe is never silently trusted: default
            //    admission is blocked and the deploy is refused BY NAME.
            assertThat(catchThrowable(() -> service.deploy(id)))
                .as("step 1: a blocked host refuses placement")
                .isInstanceOfSatisfying(Violations.class, violations ->
                    assertThat(violations.all()).anySatisfy(violation ->
                        assertThat(violation.message().key()).isEqualTo("host_not_admitted")));
            assertThat((String) Models.get(InstanceModel.class).findById(id)
                    .get(InstanceModel.STATUS))
                .as("step 1: and the record is untouched -- nothing pretended to deploy")
                .isEqualTo(InstanceModel.STATUS_CREATED);

            // 2. Admitted but trusted-only ("operator-owned workloads only"): the operator's own instance passes the
            //    posture, and a tenant's is refused by it. Whose it is is the bucket it is charged to.
            local.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
            Models.get(HostModel.class).save(local);
            String charged = Models.get(InstanceModel.class).findById(id).get(InstanceModel.QUOTA_BUCKET);
            assertThat(charged).as("step 2: the operator's create is charged to the operator")
                .isEqualTo(OwnerBudget.INSTANCES.operatorBucket());
            assertThat(HostAdmission.instancePlacementRefusal(localId, WorkloadIsolation.SHARED_KERNEL, charged))
                .as("step 2: THE ASSERTION, a fresh trusted-only local host takes its operator's own app").isNull();
            assertThat(catchThrowable(() -> HostAdmission.requireInstancePlacement(localId,
                    WorkloadIsolation.SHARED_KERNEL, OwnerBudget.INSTANCES.bucketOf("user:hostrecord-tenant"))))
                .as("step 2: and refuses a tenant's for its posture")
                .isInstanceOfSatisfying(Violations.class, violations ->
                    assertThat(violations.all()).anySatisfy(violation ->
                        assertThat(violation.message().key()).isEqualTo("host_posture_refuses")));
            assertThat(catchThrowable(() -> HostAdmission.requireInstancePlacement(localId,
                    WorkloadIsolation.SHARED_KERNEL, null)))
                .as("step 2: as it refuses a workload whose owner nobody can name")
                .isInstanceOf(Violations.class);

            // 3. Cordoning an admitted host refuses NEW placement again.
            local.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
            local.set(HostModel.ADMISSION, HostModel.ADMISSION_CORDONED);
            Models.get(HostModel.class).save(local);
            HostFixtures.acknowledgePosture(local);
            assertThat(catchThrowable(() -> service.deploy(id)))
                .as("step 3: a cordoned host refuses new placement")
                .isInstanceOfSatisfying(Violations.class, violations ->
                    assertThat(violations.all()).anySatisfy(violation ->
                        assertThat(violation.message().key()).isEqualTo("host_not_admitted")));

            // 4. The admit transition itself is gated on a PASSING preflight.
            local.set(HostModel.PREFLIGHT_OK, false);
            Models.get(HostModel.class).save(local);
            assertThat(catchThrowable(() -> HostAdmission.requireAdmittable(local)))
                .as("step 4: admit refuses without a passing preflight")
                .isInstanceOfSatisfying(Violations.class, violations ->
                    assertThat(violations.all()).anySatisfy(violation ->
                        assertThat(violation.message().key()).isEqualTo("admit_needs_preflight")));
            local.set(HostModel.PREFLIGHT_OK, true);
            HostAdmission.requireAdmittable(local);   // step 4b: and passes with one

            // Restore the local host for other tests in this class.
            local.set(HostModel.ADMISSION, HostModel.ADMISSION_BLOCKED);
            Models.get(HostModel.class).save(local);
        });
    }

    /**
     * Removal refuses while stacks or live instances still reference the host, and a trashed GENERATED instance (a
     * product tier's destroyed runtime) is history, no owner: it is detached so the removal works under enforced
     * foreign keys. An app the trash keeps refuses until its Delete for good (HostRemovalAgreementTest).
     */
    @Test
    void removalRefusesWhileOwnedResourcesRemain() {
        Db.run(datasource, () -> {
            HostService servers = new HostService();
            servers.add("edge-owned", "deploy@edge-owned.example");
            int serverId = HostModel.canonicalHostId("edge-owned");

            // 1. A live instance on the host blocks removal, with counts in the refusal.
            int[] made = {0};
            generated(() -> made[0] = instanceRecord("holds-the-host", serverId));
            int instanceId = made[0];
            assertThat(catchThrowable(() -> servers.remove("edge-owned")))
                .as("step 1: removal refuses while a live instance references the host")
                .isInstanceOfSatisfying(Violations.class, violations ->
                    assertThat(violations.all()).anySatisfy(violation ->
                        assertThat(violation.message().key()).isEqualTo("server_in_use")));
            assertThat(Models.get(HostModel.class).findByName("edge-owned"))
                .as("step 1: the host row survives the refused delete").isNotNull();

            // 2. A stack on the host blocks removal too, even with no instances left.
            generated(() -> InstanceModel.SOFT_DELETE.trash(StoredRows.byId(Models.get(InstanceModel.class),
                instanceId)));
            Row stack = Models.get(StackModel.class).createEmptyRow();
            stack.set(StackModel.NAME, "edge-stack");
            stack.set(StackModel.HOST_ID, serverId);
            Models.get(StackModel.class).save(stack);
            assertThat(catchThrowable(() -> servers.remove("edge-owned")))
                .as("step 2: removal refuses while a stack references the host")
                .isInstanceOf(Violations.class);

            // 3. With every owner gone (the instance already soft-deleted), removal works.
            //    The trashed row still named the host, which the foreign key refuses; the
            //    removal detaches that history pointer instead of refusing forever or
            //    purging the row (its backups outlive it).
            Models.get(StackModel.class).delete(stack.get(StackModel.ID));
            servers.remove("edge-owned");
            assertThat(Models.get(HostModel.class).findByName("edge-owned"))
                .as("step 3: an unowned host removes cleanly").isNull();
            // Trashed: a default find hides it by design, so the kept row is read as stored.
            Row trashed = StoredRows.byId(Models.get(InstanceModel.class), instanceId);
            assertThat(trashed).as("step 3: the trashed instance row is kept").isNotNull();
            assertThat((Object) trashed.get(InstanceModel.HOST_ID))
                .as("step 3: with its host pointer detached").isNull();
        });
    }

    /** Runs a write as a product tier's own generated work: its instance rows carry that tier's attribution. */
    private static void generated(Runnable write) {
        OwnedInstances.inScopeUnchecked("host-record-test", StackModel.MODEL_ID, 0, write);
    }

    /** A probe failure is a TYPED, STORED outcome that also blocks admission. */
    @Test
    void probeFailuresAreTypedAndStoredAndBlockAdmission() {
        Db.run(datasource, () -> {
            HostService servers = new HostService();
            servers.add("edge-dark", "nobody@edge-dark.hohenheim-test.invalid");

            // 1. A remote host with no pinned key is not even attempted: the refusal is
            //    OURS and typed, never an ssh error we would have to guess at.
            assertThat(servers.probeAndStore("edge-dark").errorKind())
                .as("step 1: an unpinned host fails closed with its own class")
                .isEqualTo("not_pinned");

            // 1b. Once it is pinned and credentialled, the live probe fails with a NAMED
            //     class, not a silent null. (The pin is a locally generated key: this
            //     host does not resolve, so nothing ever presents one.)
            Row dark = Models.get(HostModel.class).findByName("edge-dark");
            HostKeys.ensureIdentity(dark);
            dark.set(HostModel.HOST_KEY, dark.get(HostModel.IDENTITY_PUBLIC_KEY));
            dark.set(HostModel.HOST_KEY_FINGERPRINT,
                HostKeys.fingerprintOf(dark.get(HostModel.IDENTITY_PUBLIC_KEY)));
            Models.get(HostModel.class).save(dark);
            HostService.Summary summary = servers.probeAndStore("edge-dark");
            assertThat(summary.reachable())
                .as("step 1b: the invalid host is unreachable").isFalse();
            assertThat(summary.errorKind())
                .as("step 1b: and the failure is typed, never a zeroed shrug")
                .isIn("dns", "unreachable", "timeout");

            // 2. The typed outcome is STORED on the record: columns, not memory.
            Row stored = Models.get(HostModel.class).findByName("edge-dark");
            assertThat((String) stored.get(HostModel.LAST_ERROR_KIND))
                .as("step 2: last_error_kind persisted").isEqualTo(summary.errorKind());
            assertThat((String) stored.get(HostModel.LAST_ERROR))
                .as("step 2: the human detail persisted too").isNotBlank();
            assertThat((Object) stored.get(HostModel.LAST_SEEN_AT))
                .as("step 2: a host never reached has no last_seen_at").isNull();

            // 3. And a failing probe BLOCKS the host: the typed failure and the admission
            //    verdict live on the same row, so no reader can see one without the other.
            //    AIDEV-NOTE: this used to call HostService.storedStates() and assert it
            //    constructed no DockerClient -- tautological, since storedStates was on no
            //    render path and had no other caller. The invariant that matters (rendering
            //    a host page touches no daemon) is asserted on the REAL path by
            //    HostOverviewTest, and boot by RoleRestrictedBootTest; the machinery is
            //    deleted.
            assertThat(String.valueOf((Object) stored.get(HostModel.ADMISSION)))
                .as("step 3: a host that failed its probe is admission-blocked")
                .isEqualTo(HostModel.ADMISSION_BLOCKED);

            servers.remove("edge-dark");
        });
    }
}
