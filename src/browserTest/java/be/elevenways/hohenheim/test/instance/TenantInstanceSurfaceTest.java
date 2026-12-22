package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.InstanceTemplateOperations;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.InstanceLogModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.GrantModel;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The /manage instance projection: what a delegated tenant may SEE and DO with the
 * instance tier, and -- the load-bearing half -- what a second tenant may not.
 *
 * No daemon is needed: every refusal proven here fires before any driver call, and the
 * successful paths are record writes. Power actions are asserted through the VIOLATION
 * KEY they refuse with, which is what separates "the capability gate stopped this" from
 * "the host would not have taken it anyway".
 */
class TenantInstanceSurfaceTest extends HohenheimTestBase {

    private static final String PREFIX = "tenant-surface-";

    private static UUID tenantAId;
    private static UUID tenantBId;
    private static String sessionA;
    private static String csrfA;
    private static UserPrincipal principalA;

    private static Integer instanceAId;
    private static Integer instanceBId;
    private static Integer approvedTemplateId;
    private static Integer unapprovedTemplateId;
    private static Integer admittedHostId;
    private static Integer previousLimit;
    private static HostFixtures.LocalHostState localBefore;

    /**
     * Seed two tenants, their instances and templates, and BLOCK the local host.
     *
     * AIDEV-NOTE: the journeys prove the placement refusals (step 1 of the revocation
     * journey, step 3 of the creation journey) against a fleet with no admitted host, so
     * this class ESTABLISHES that state instead of inheriting it: the local host is one row
     * shared by every class in the fork, and a class that admitted it earlier made the
     * deploy pass placement and the create land on it (2026-09-24). The journeys are
     * independent of each other's order: each one that changes shared state (a grant, the
     * admitted host, the quota) hands it back in a finally, and each one that needs tenant
     * A's manage grant re-asserts it first.
     */
    @BeforeAll
    static void seed() throws Exception {
        // Both list twins must contain the fixture row regardless of earlier classes' inventory.
        freshSeededDatabase();
        localBefore = HostFixtures.captureLocal();
        HostFixtures.blockLocal();

        tenantAId = ApiSupport.user("tenant-a@surface.test", "Tenant A");
        tenantBId = ApiSupport.user("tenant-b@surface.test", "Tenant B");
        principalA = new UserPrincipal(tenantAId, "Tenant A");

        TestSession session = sessionFor(tenantAId);
        sessionA = session.token();
        csrfA = session.csrf();

        instanceAId = instance(PREFIX + "alpha");
        instanceBId = instance(PREFIX + "bravo");
        RecordGrants.grant(GrantSubjectType.USER, tenantAId, InstanceModel.MODEL_ID, instanceAId,
            HohenheimCapabilities.MANAGE, true);
        RecordGrants.grant(GrantSubjectType.USER, tenantBId, InstanceModel.MODEL_ID, instanceBId,
            HohenheimCapabilities.MANAGE, true);

        approvedTemplateId = template(PREFIX + "approved", true);
        unapprovedTemplateId = template(PREFIX + "unapproved", false);

        previousLimit = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Quota.MAX_INSTANCES_PER_OWNER);
    }

    @AfterAll
    static void cleanUp() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Quota.MAX_INSTANCES_PER_OWNER,
            previousLimit == null ? 0 : previousLimit);
        Model instances = Models.get(InstanceModel.class);
        for (Row row : instances.find().withTrashed().where(InstanceModel.NAME.startsWith(PREFIX)).all()) {
            for (Row schedule : Models.get(RecordScheduleModel.class)
                    .findForRecord(InstanceModel.MODEL_ID, row.get(InstanceModel.ID))) {
                Models.get(RecordScheduleModel.class).delete(schedule.get(RecordScheduleModel.ID));
            }
            HardDeletes.byId(instances, row.get(InstanceModel.ID));
        }
        Model templates = Models.get(InstanceTemplateModel.class);
        for (Row row : templates.find().where(InstanceTemplateModel.NAME.startsWith(PREFIX)).all()) {
            templates.delete(row.get(InstanceTemplateModel.ID));
        }
        if (admittedHostId != null) {
            Models.get(HostModel.class).delete(admittedHostId);
        }
        if (localBefore != null) {
            localBefore.restore();
        }
    }

    // -- fixtures -------------------------------------------------------------

    private static int instance(String name) {
        Model instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(
            Map.of("image", "alpine", "tag", "latest", "command", "sleep 300")));
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        instances.save(row);
        return row.get(InstanceModel.ID);
    }

    /** A workspace, a kind that mounts declared volumes, on the seeded runtime image its kind requires. */
    private static int workspace(String name) {
        Model instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:workspace");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of()));
        Row image = Models.get(RuntimeImageModel.class).find().where(RuntimeImageModel.NAME.eq("node-22")).first();
        row.set(InstanceModel.RUNTIME_IMAGE_ID, image == null ? null : image.get(RuntimeImageModel.ID));
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        instances.save(row);
        return row.get(InstanceModel.ID);
    }

    private static int template(String name, boolean approved) {
        Model templates = Models.get(InstanceTemplateModel.class);
        Row row = templates.createEmptyRow();
        row.set(InstanceTemplateModel.NAME, name);
        row.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
        row.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(
            Map.of("image", "alpine", "tag", "latest", "command", "sleep 300")));
        if (approved) {
            row.set(InstanceTemplateModel.APPROVED_AT, Now.instant());
            row.set(InstanceTemplateModel.APPROVED_BY_USER_ID, TenantConduits.operatorUser().get(UserModel.ID));
        }
        templates.save(row);
        return row.get(InstanceTemplateModel.ID);
    }

    private HttpResponse<String> tenantGet(String path) throws Exception {
        return httpGet(path, sessionA);
    }

    private HttpResponse<String> tenantPost(String path, String body) throws Exception {
        return httpPostForm(path, body, sessionA, csrfA);
    }

    private static String violationKeys(Throwable thrown) {
        assertThat(thrown).isInstanceOf(Violations.class);
        StringBuilder keys = new StringBuilder();
        for (var violation : ((Violations) thrown).all()) {
            keys.append(violation.message().key()).append(' ');
        }
        return keys.toString();
    }

    // -- the journeys ---------------------------------------------------------

    /** A manage grant on ONE instance opens /manage and shows exactly that instance. */
    @Test
    void oneGrantOpensTheProjectionAndNeverShowsAnotherTenantsInstance() throws Exception {
        ensureManageGrant();
        // 1. Panel eligibility comes from the INSTANCE grant alone: tenant A owns no
        //    site at all, and /manage is the panel built for exactly this tenant. The
        //    redirect chain is FOLLOWED: a bounce to the login page is a 302 too, so a
        //    status alone cannot tell access from its absence.
        HttpResponse<String> panel = httpGetFollowingRedirects("/manage", sessionA);
        assertThat(panel.statusCode())
            .as("step 1: an instance-only grant makes /manage reachable (landed on %s)",
                panel.uri())
            .isEqualTo(200);
        assertThat(panel.uri().getPath())
            .as("step 1: and the chain LANDS inside /manage, never on a login or setup page")
            .startsWith("/manage");

        // 1b. The landing DASHBOARD: tenant A's placement-blocked instance is an
        //     attention item -- named, HOST-FREE -- and tenant B's never appears.
        HttpResponse<String> dash = tenantGet("/manage/dashboard");
        assertThat(dash.statusCode()).as("step 1b: the dashboard renders").isEqualTo(200);
        assertThat(dash.body())
            .as("step 1b: the blocked instance is surfaced by name")
            .contains(PREFIX + "alpha");
        assertThat(dash.body())
            .as("step 1b: another tenant's instance never appears on the dashboard")
            .doesNotContain(PREFIX + "bravo");
        assertThat(dash.body())
            .as("step 1b: no placement refusal key leaks host inventory")
            .doesNotContain("host_not_admitted");

        // 2. The list CONTENT is the assertion, not the status: a leak here is a name
        //    in the body, and a status-only check would pass while leaking.
        HttpResponse<String> list = tenantGet("/manage/instances");
        assertThat(list.statusCode()).as("step 2: the scoped list renders").isEqualTo(200);
        assertThat(list.body())
            .as("step 2: tenant A's own instance is listed")
            .contains(PREFIX + "alpha");
        assertThat(list.body())
            .as("step 2: tenant B's instance NEVER appears in tenant A's list")
            .doesNotContain(PREFIX + "bravo");

        // 3. The instance-tier admin panel stays shut.
        assertThat(tenantGet("/admin/instances").statusCode())
            .as("step 3: the admin surface refuses the tenant").isEqualTo(403);

        // 4. The tenant's own detail page renders; the execution and placement fields
        //    are absent from the delegated form.
        HttpResponse<String> detail = tenantGet("/manage/instances/" + instanceAId);
        assertThat(detail.statusCode()).as("step 4: the tenant's own record opens").isEqualTo(200);
        assertThat(detail.body())
            .as("step 4: kind, settings and the host pick are not authorable here")
            .doesNotContain("name=\"kind\"")
            .doesNotContain("name=\"settings.image\"")
            .doesNotContain("name=\"server_id\"");

        // 5. The overview's RECENT ACTIVITY band is operator-only, and censored the same way
        //    the host fact and the install error are: by never being added to the delegated
        //    tree. The shared zenit.activity source is gated on the admin permission, so a
        //    band rendered here could only ever be empty -- which reads as a broken widget,
        //    and would still put the audit log's shape in front of a tenant.
        HttpResponse<String> overview = tenantGet(
            "/manage/instances/" + instanceAId + "/page/overview");
        assertThat(overview.statusCode()).as("step 5: the tenant's front door opens").isEqualTo(200);
        assertThat(overview.body())
            .as("step 5: the delegated front door grows no activity band")
            .doesNotContain("Recent activity")
            .doesNotContain("/manage/activity/")
            .doesNotContain("/admin/activity/");
    }

    /** COUNTERFACTUAL: an unowned id and a nonexistent id are indistinguishable. */
    @Test
    void probingAnUnownedIdAnswersExactlyLikeAnIdThatDoesNotExist() throws Exception {
        int absentId = 900_000_000;
        assertThat(Models.get(InstanceModel.class).findById(absentId))
            .as("step 1: the control id really does not exist").isNull();

        HttpResponse<String> foreign = tenantGet("/manage/instances/" + instanceBId);
        HttpResponse<String> absent = tenantGet("/manage/instances/" + absentId);

        assertThat(foreign.statusCode())
            .as("step 2: an instance owned by tenant B reads as MISSING, not forbidden")
            .isEqualTo(404);
        assertThat(absent.statusCode()).as("step 2: as does an id nobody owns").isEqualTo(404);
        assertThat(foreign.statusCode())
            .as("step 3: the two answers are the same status")
            .isEqualTo(absent.statusCode());
        assertThat(foreign.body())
            .as("step 3: and the same body -- no existence oracle")
            .isEqualTo(absent.body());
        assertThat(foreign.body())
            .as("step 3: and neither carries the other tenant's instance name")
            .doesNotContain(PREFIX + "bravo");

        // 4. The subpages carry the same scope; a tab is not a side door. The CONTENT is
        //    the assertion here, exactly as it is for the record itself: the answer must
        //    be the SAME one an id nobody owns gets, so a tab can never become the
        //    existence oracle the detail page is not. (The name check below is only a
        //    backstop -- today's refusal is a generic envelope that structurally carries
        //    no record data, and a bare doesNotContain against it would prove nothing.)
        for (String tab : new String[] {"console", "variables", "provisioning", "backups"}) {
            HttpResponse<String> foreignTab =
                tenantGet("/manage/instances/" + instanceBId + "/page/" + tab);
            HttpResponse<String> absentTab =
                tenantGet("/manage/instances/" + absentId + "/page/" + tab);
            assertThat(foreignTab.statusCode())
                .as("step 4: the " + tab + " tab of a foreign instance is missing too")
                .isEqualTo(404);
            assertThat(foreignTab.body())
                .as("step 4: and the " + tab + " tab answers BYTE-IDENTICALLY to a tab of"
                    + " an id nobody owns -- no per-record detail reaches the refusal")
                .isEqualTo(absentTab.body());
            assertThat(foreignTab.body())
                .as("step 4: which in particular never carries tenant B's name")
                .doesNotContain(PREFIX + "bravo");
        }
    }

    /** COUNTERFACTUAL: revoking between render and act refuses the act. */
    @Test
    void revokingTheGrantBetweenRenderAndActRefusesTheAction() {
        ensureManageGrant();
        // 1. With the grant, the power funnel gets PAST the capability gate and is
        //    stopped by the NEXT gate instead -- the local host is not admitted for
        //    instance placement. The distinct violation key is the evidence that the
        //    capability check passed rather than that nothing ran.
        Throwable withGrant = catchThrowable(() ->
            TenantConduits.as(principalA, () -> new InstanceService().deploy(instanceAId)));
        // instance_placement_blocked, not host_not_admitted: the placement gate withholds
        // the host's NAME from a tenant-originated call. What this step proves is unchanged
        // -- the refusal moved PAST the capability gate to the next one.
        assertThat(violationKeys(withGrant))
            .as("step 1: a manage holder passes the capability gate and meets host admission")
            .contains("instance_placement_blocked")
            .doesNotContain("instance_not_permitted");
        assertThat(violationKeys(withGrant))
            .as("step 1: and NOT the host-naming key -- that one interpolates the machine's"
                + " name, which is operator inventory this tier withholds from a tenant")
            .doesNotContain("host_not_admitted");

        // 2. Revoke, then act again with NOTHING else changed: the refusal moves to the
        //    capability gate. The grant was already in force when step 1 ran; what this
        //    pins is that the gate is asked at EXECUTION, every time.
        RecordGrants.revoke(GrantSubjectType.USER, tenantAId, InstanceModel.MODEL_ID, instanceAId,
            HohenheimCapabilities.MANAGE);
        Throwable revoked = catchThrowable(() ->
            TenantConduits.as(principalA, () -> new InstanceService().deploy(instanceAId)));
        assertThat(violationKeys(revoked))
            .as("step 2: with the grant gone the SAME call is refused by the capability gate")
            .contains("instance_not_permitted");

        // 3. The walk itself agrees, through the principal-only face the WebSocket
        //    console uses -- the same decision, asked without a conduit.
        assertThat(HohenheimAccess.canManageInstance(principalA, instanceAId))
            .as("step 3: the principal-only walk answers no as well").isFalse();

        // 4. Restore the grant the other journeys re-assert anyway.
        RecordGrants.grant(GrantSubjectType.USER, tenantAId, InstanceModel.MODEL_ID, instanceAId,
            HohenheimCapabilities.MANAGE, true);
        Throwable restored = catchThrowable(() ->
            TenantConduits.as(principalA, () -> new InstanceService().deploy(instanceAId)));
        assertThat(violationKeys(restored))
            .as("step 4: re-granting restores the pre-revocation refusal exactly")
            .contains("instance_placement_blocked");
    }

    /** Snapshot and backup answer to their OWN capabilities, not to manage. */
    @Test
    void artifactActionsDemandTheirOwnCapabilityAndScopeTheirLists() throws Exception {
        ensureManageGrant();
        // 1. manage alone does not buy a snapshot.
        Throwable noSnapshots = catchThrowable(() -> TenantConduits.as(principalA,
            () -> new be.elevenways.hohenheim.server.instance.InstanceSnapshots()
                .create(instanceAId, null)));
        assertThat(violationKeys(noSnapshots))
            .as("step 1: a manage-only holder cannot snapshot")
            .contains("instance_not_permitted");

        // 2. With the snapshots capability the SAME call passes the gate and is stopped
        //    by the driver-level requirement instead.
        RecordGrants.grant(GrantSubjectType.USER, tenantAId, InstanceModel.MODEL_ID, instanceAId,
            HohenheimCapabilities.SNAPSHOTS, true);
        Throwable withSnapshots = catchThrowable(() -> TenantConduits.as(principalA,
            () -> new be.elevenways.hohenheim.server.instance.InstanceSnapshots()
                .create(instanceAId, null)));
        assertThat(violationKeys(withSnapshots))
            .as("step 2: the capability gate is passed; the refusal is now the driver's")
            .doesNotContain("instance_not_permitted");

        // 3. And it never reaches ANOTHER tenant's instance, capability or not.
        Throwable foreign = catchThrowable(() -> TenantConduits.as(principalA,
            () -> new be.elevenways.hohenheim.server.instance.InstanceSnapshots()
                .create(instanceBId, null)));
        assertThat(violationKeys(foreign))
            .as("step 3: snapshots on tenant B's instance stay refused")
            .contains("instance_not_permitted");

        // 4. The delegated backup list is scoped by the BACKUPS capability, which this
        //    tenant does not hold: the page renders, with nothing in it.
        HttpResponse<String> backups = tenantGet("/manage/instance-backups");
        assertThat(backups.statusCode()).as("step 4: the scoped list renders").isEqualTo(200);
        assertThat(backups.body())
            .as("step 4: and carries neither tenant's instance names")
            .doesNotContain(PREFIX + "alpha").doesNotContain(PREFIX + "bravo");
    }

    /** Cross-tenant schedules: a schedule of B's instance is invisible to A. */
    @Test
    void schedulesOfAnotherTenantsInstanceAreNotListed() throws Exception {
        ensureManageGrant();
        Model schedules = Models.get(RecordScheduleModel.class);
        Row mine = schedules.createEmptyRow();
        mine.set(RecordScheduleModel.MODEL, InstanceModel.MODEL_ID.toString());
        mine.set(RecordScheduleModel.RECORD_ID, String.valueOf(instanceAId));
        mine.set(RecordScheduleModel.NAME, PREFIX + "mine");
        mine.set(RecordScheduleModel.CRON, "0 4 * * *");
        mine.set(RecordScheduleModel.ENABLED, true);
        schedules.save(mine);

        Row theirs = schedules.createEmptyRow();
        theirs.set(RecordScheduleModel.MODEL, InstanceModel.MODEL_ID.toString());
        theirs.set(RecordScheduleModel.RECORD_ID, String.valueOf(instanceBId));
        theirs.set(RecordScheduleModel.NAME, PREFIX + "theirs");
        theirs.set(RecordScheduleModel.CRON, "0 5 * * *");
        theirs.set(RecordScheduleModel.ENABLED, true);
        schedules.save(theirs);

        HttpResponse<String> list = tenantGet("/manage/instance-schedules");
        assertThat(list.statusCode()).as("step 1: the scoped schedule list renders").isEqualTo(200);
        assertThat(list.body())
            .as("step 1: tenant A sees the schedule of its own instance")
            .contains(PREFIX + "mine");
        assertThat(list.body())
            .as("step 1: and never the schedule of tenant B's instance")
            .doesNotContain(PREFIX + "theirs");

        HttpResponse<String> foreign = tenantGet("/manage/instance-schedules/"
            + theirs.get(RecordScheduleModel.ID));
        assertThat(foreign.statusCode())
            .as("step 2: opening it directly reads as missing").isEqualTo(404);
        assertThat(foreign.body())
            .as("step 2: and the refusal body never names tenant B's instance")
            .doesNotContain(PREFIX + "theirs");

        schedules.delete(theirs.get(RecordScheduleModel.ID));
        schedules.delete(mine.get(RecordScheduleModel.ID));
    }

    /**
     * The creation-authority decision end to end: permission, placement, ownership and
     * a per-TENANT quota bucket.
     */
    @Test
    void creationNeedsAuthorityAndPlacementAndChargesTheTenantsOwnQuota() throws Exception {
        ensureManageGrant();
        String createUrl = ApiSupport.fromTemplateTarget(HohenheimSlugs.MANAGE, approvedTemplateId);
        // Each permission/placement transition opens a new logical create, never reuses a refused command envelope.
        Row createGrant = null;
        try {
            // 1. The catalog offers only APPROVED templates, and only those.
            HttpResponse<String> catalog = tenantGet("/manage/instance-templates");
            assertThat(catalog.statusCode()).as("step 1: the tenant catalog renders").isEqualTo(200);
            assertThat(catalog.body()).as("step 1: an approved template is offered")
                .contains(PREFIX + "approved");
            assertThat(catalog.body()).as("step 1: an unapproved one is not even visible")
                .doesNotContain(PREFIX + "unapproved");

            // 2. Without hohenheim.instances.create the submit is refused BY NAME, and
            //    nothing persists.
            HttpResponse<String> unauthorized = tenantPost(createUrl, "name=" + PREFIX + "created"
                + "&" + ApiSupport.fromTemplateTransport());
            assertThat(unauthorized.body())
                .as("step 2: a tenant without create authority is refused, named")
                .contains("You are not allowed to create apps");
            assertThat(Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq(PREFIX + "created")).count())
                .as("step 2: the refused create persisted NOTHING").isZero();

            // 3. With the permission but NO admitted host, placement refuses -- it never
            //    falls back to the local daemon, which is the whole point of the decision.
            createGrant = GrantService.createDirectGrant(GrantSubjectType.USER, tenantAId,
                HohenheimAccess.INSTANCES_CREATE.value(), true);
            HttpResponse<String> nowhere = tenantPost(createUrl, "name=" + PREFIX + "created"
                + "&" + ApiSupport.fromTemplateTransport());
            assertThat(nowhere.body())
                .as("step 3: no admitted host means a NAMED placement refusal")
                .contains("No admitted host currently accepts this app");
            assertThat(Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq(PREFIX + "created")).count())
                .as("step 3: still nothing persisted").isZero();

            // 4. An operator admits a host with a posture that accepts hostile containers. A tenant is never
            //    offered the host pick: a host it NAMES ANYWAY (the field's own input name) is refused and nothing
            //    lands; without it, placement decides.
            admittedHostId = admittedHost();
            HttpResponse<String> named = tenantPost(createUrl, "name=" + PREFIX + "created"
                + "&" + InstanceTemplateOperations.HOST_ID.getInputName() + "=" + HostModel.localHostId() + "&"
                + ApiSupport.fromTemplateTransport());
            assertThat(named.statusCode()).as("step 4: a tenant-named host is refused").isEqualTo(422);
            assertThat(Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq(PREFIX + "created")).count())
                .as("step 4: the refused create persisted NOTHING").isZero();
            HttpResponse<String> created = tenantPost(createUrl, "name=" + PREFIX + "created"
                + "&" + ApiSupport.fromTemplateTransport());
            assertThat(created.statusCode()).as("step 4: the create lands").isIn(302, 303);
            Row instance = Models.get(InstanceModel.class).find()
                .where(InstanceModel.NAME.eq(PREFIX + "created")).first();
            assertThat(instance).as("step 4: the instance exists").isNotNull();
            assertThat((Integer) instance.get(InstanceModel.HOST_ID))
                .as("step 4: it landed on the ADMITTED host, not the one the tenant named")
                .isEqualTo(admittedHostId);

            // 5. The creator owns it: a manage grant exists, so the record is reachable on
            //    the very surface that created it. A create whose result the creator cannot
            //    see would be a create in name only.
            assertThat(HohenheimAccess.manageSubjectsOf(InstanceModel.MODEL_ID,
                    instance.get(InstanceModel.ID)))
                .as("step 5: the creator holds manage on what it created")
                .contains(new SubjectTag(GrantSubjectType.USER, tenantAId).token());
            assertThat(tenantGet("/manage/instances").body())
                .as("step 5: and it shows up in the tenant's own list")
                .contains(PREFIX + "created");

            // 6. The QUOTA charged the TENANT's bucket, not the operator's -- the whole
            //    reason a per-owner cap can bind a self-service create at all.
            String tenantBucket = OwnerBudget.INSTANCES.bucketOf(
                HohenheimAccess.packSubjects(java.util.Set.of(
                    new SubjectTag(GrantSubjectType.USER, tenantAId).token())));
            assertThat((String) instance.get(InstanceModel.QUOTA_BUCKET))
                .as("step 6: the create is charged to the creating tenant's bucket")
                .isEqualTo(tenantBucket);
            assertThat((String) instance.get(InstanceModel.QUOTA_BUCKET))
                .as("step 6: and emphatically NOT to the shared operator bucket")
                .isNotEqualTo(OwnerBudget.INSTANCES.bucketOf(""));

            // 7. And the cap binds: set the tenant's limit to what it already uses and the
            //    next create is refused by name.
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Quota.MAX_INSTANCES_PER_OWNER,
                (int) OwnerBudget.INSTANCES.usedBy(HohenheimAccess.packSubjects(
                    java.util.Set.of(new SubjectTag(GrantSubjectType.USER, tenantAId).token()))));
            HttpResponse<String> capped = tenantPost(createUrl, "name=" + PREFIX + "over-cap"
                + "&" + ApiSupport.fromTemplateTransport());
            assertThat(capped.body())
                .as("step 7: the per-owner cap refuses the next create, named")
                .contains("App quota reached");
            assertThat(Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq(PREFIX + "over-cap")).count())
                .as("step 7: and nothing landed").isZero();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Quota.MAX_INSTANCES_PER_OWNER, 0);

            // 8. An UNAPPROVED template stays unusable even by direct id: the catalog's omission is UX, the
            //    template's scope is the gate. It is concealed exactly like a missing template, BEFORE any input is
            //    read: nothing about it is rendered, so a guessed id learns nothing.
            HttpResponse<String> unapproved = tenantPost(
                ApiSupport.fromTemplateTarget(HohenheimSlugs.MANAGE, unapprovedTemplateId),
                "name=" + PREFIX + "sneaky" + "&" + ApiSupport.fromTemplateTransport());
            assertThat(unapproved.statusCode()).as("step 8: an unapproved template answers as missing")
                .isEqualTo(404);
            assertThat(unapproved.body())
                .as("step 8: and nothing about the unapproved template is rendered")
                .doesNotContain(PREFIX + "unapproved");
            HttpResponse<String> missing = tenantPost(ApiSupport.fromTemplateTarget(HohenheimSlugs.MANAGE, 999999999),
                "name=" + PREFIX + "sneaky" + "&" + ApiSupport.fromTemplateTransport());
            assertThat(missing.statusCode())
                .as("step 8: an unapproved id answers exactly like an id that does not exist")
                .isEqualTo(unapproved.statusCode());
            assertThat(Models.get(InstanceModel.class).find()
                    .where(InstanceModel.NAME.eq(PREFIX + "sneaky")).count())
                .as("step 8: nothing landed").isZero();
        } finally {
            handBackCreation(createGrant);
        }
    }

    /**
     * Undo what the creation journey leaves behind, so no other journey meets an admitted
     * host, a create permission or a binding quota it did not set up itself.
     */
    private static void handBackCreation(@Nullable Row createGrant) {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Quota.MAX_INSTANCES_PER_OWNER,
            previousLimit == null ? 0 : previousLimit);
        if (createGrant != null) {
            GrantService.deleteDirectGrant(GrantSubjectType.USER, tenantAId,
                createGrant.get(GrantModel.ID));
        }
        Model instances = Models.get(InstanceModel.class);
        for (String name : List.of("created", "over-cap", "sneaky")) {
            for (Row row : instances.find().withTrashed().where(InstanceModel.NAME.eq(PREFIX + name)).all()) {
                HardDeletes.byId(instances, row.get(InstanceModel.ID));
            }
        }
        if (admittedHostId != null) {
            Models.get(HostModel.class).delete(admittedHostId);
            admittedHostId = null;
        }
    }

    /**
     * Re-assert tenant A's manage grant. The journeys share a server, and one that revokes
     * mid-way (or aborts before restoring) must not decide what another one is testing.
     */
    private static void ensureManageGrant() {
        RecordGrants.grant(GrantSubjectType.USER, tenantAId, InstanceModel.MODEL_ID, instanceAId,
            HohenheimCapabilities.MANAGE, true);
    }

    /**
     * The tenant tabs really RENDER under /manage, and the write controls follow the
     * capability rather than the tab: a tab whose form is drawn for a read-only holder is
     * a UI that promises authority the service will refuse.
     */
    @Test
    void filesAndStatsTabsRenderAndTheWriteControlsFollowTheCapability() throws Exception {
        ensureManageGrant();
        String filesUrl = "/manage/instances/" + instanceAId + "/page/files";

        // 1. The Stats tab renders. The instance is not deployed, so the honest answer is
        //    what was kept of it and no figure now (d718a5faf) -- a figure of nothing would
        //    be an invented reading.
        HttpResponse<String> stats = tenantGet("/manage/instances/" + instanceAId + "/page/stats");
        assertThat(stats.statusCode()).as("step 1: the stats tab renders").isEqualTo(200);
        assertThat(stats.body())
            .as("step 1: a stopped instance draws its span and says it has no reading now")
            .contains("data-hh-usage-card=\"memory\"").contains("No reading");

        // 2. A manage holder WITHOUT files.read is not offered the Files tab AT ALL, so
        //    the route 404s: InstanceFilesPage.visibleFor hides AND enforces, and a tab
        //    that renders only to show a refusal is a broken-looking tab. The gate's own
        //    contract is pinned by InstanceFilesTabGateTest; this step is the reminder
        //    that the tenant surface answers the same way.
        //
        // AIDEV-NOTE: this step asserted the pre-gate 200 + refusal banner until the gate
        // landed, whose own test left this one stale.
        HttpResponse<String> unread = tenantGet(filesUrl);
        assertThat(unread.statusCode())
            .as("step 2: without files.read the files tab is absent, not merely refusing")
            .isEqualTo(404);

        // 3. With files.read but NOT files.write, no mutating form is drawn at all.
        RecordGrants.grant(GrantSubjectType.USER, tenantAId, InstanceModel.MODEL_ID, instanceAId,
            HohenheimCapabilities.FILES_READ, true);
        HttpResponse<String> readOnly = tenantGet(filesUrl);
        assertThat(readOnly.statusCode()).as("step 3: the read-only files tab renders").isEqualTo(200);
        assertThat(readOnly.body())
            .as("step 3: files.read draws no upload, mkdir or rename form")
            .doesNotContain("value=\"upload\"")
            .doesNotContain("value=\"mkdir\"")
            .doesNotContain("value=\"rename\"");

        // 4. THE ATTACK: a hand-rolled POST straight at the action endpoint, with a valid
        //    session and a valid CSRF token, from a holder of files.read and NOT
        //    files.write. The absent form is a courtesy; the SERVICE gate is the authority.
        //
        //    AIDEV-NOTE: the assertion is on the refusal's own TEXT, and that is the whole
        //    point of this step. It asserted `isIn(200, 302, 303)` until 2026-08-13, which
        //    three different refusers all satisfy -- CSRF at weight 25, zenit-auth's
        //    path-baseline middleware at weight 30 (it answers HTML without consulting
        //    Accept) and authorization at 50 -- and which a SUCCESSFUL mkdir satisfies too.
        //    Worse, step 1 of this very journey establishes the instance is not running,
        //    so the mkdir could not have landed whatever the gate did: the old assertion
        //    could not fail.
        String forgedBody = "action=mkdir&path=/data/forged&directory=/data";
        HttpResponse<String> forged = tenantPost(
            "/instances/" + instanceAId + "/files/action", forgedBody);
        assertThat(forged.statusCode())
            .as("step 4: the form lane answers with its error redirect -- not a login"
                + " bounce (401/403 or /login) and not a CSRF rejection")
            .isIn(302, 303);
        assertThat(refusalKeyOf(forged))
            .as("step 4: and the refusal it carries is the CAPABILITY one, by the key"
                + " only requireOperationCapability produces")
            .isEqualTo("instance_not_permitted");

        // 5. POSITIVE ANCHOR: grant files.write and the SAME request stops producing that
        //    refusal. Without this, step 4 would pass on an endpoint that refuses
        //    everything -- what follows is the undeployed workload's own answer, which is
        //    a different refusal and none of this step's business.
        RecordGrants.grant(GrantSubjectType.USER, tenantAId, InstanceModel.MODEL_ID, instanceAId,
            HohenheimCapabilities.FILES_WRITE, true);
        try {
            HttpResponse<String> permitted = tenantPost(
                "/instances/" + instanceAId + "/files/action", forgedBody);
            assertThat(refusalKeyOf(permitted))
                .as("step 5: with files.write the capability gate is behind us, so step 4"
                    + " measured the gate and not the daemon, the CSRF token or the route")
                .isNotEqualTo("instance_not_permitted");
        } finally {
            RecordGrants.revoke(GrantSubjectType.USER, tenantAId, InstanceModel.MODEL_ID, instanceAId,
                HohenheimCapabilities.FILES_WRITE);
        }

        // 6. And the revoke really took: the refusal is back, so no other journey in this
        //    class inherits a write grant this one minted.
        assertThat(refusalKeyOf(tenantPost("/instances/" + instanceAId + "/files/action", forgedBody)))
            .as("step 6: the borrowed capability was handed back")
            .isEqualTo("instance_not_permitted");
    }

    /**
     * The microcopy KEY of the refusal the files lane stashed for the tenant; "" when
     * it stashed none. The refusal rides the session flash, never the redirect URL.
     */
    private static String refusalKeyOf(HttpResponse<String> response) {
        var flash = popFlash(response, sessionA);
        return flash == null ? "" : flash.message().key();
    }
    /**
     * The template introduction gate: a template SCRIPT enters the system only through
     * the admin-gated import endpoint. The property is LAYERED and both layers are
     * probed: zenit-auth's {@code /admin} baseline ({@code auth.admin.access}) stops a
     * plain tenant, and the endpoint's OWN {@code hohenheim.admin.access} stops a
     * delegated auth-admin who passes the baseline. The operator import is the
     * positive anchor, and it still lands unapproved.
     */
    @Test
    void tenantCannotIntroduceACatalogScriptAndAnOperatorCan() throws Exception {
        long before = Models.get(InstanceTemplateModel.class).find()
            .where(InstanceTemplateModel.NAME.eq("Gotify")).count();

        // 1. The tenant's post never reaches the importer: zenit-auth's /admin
        //    baseline refuses it, and the catalog stays exactly as it was.
        HttpResponse<String> refused = tenantPost("/admin/instance-templates-import",
            "catalog_app=gotify");
        assertThat(refused.statusCode())
            .as("step 1: a tenant cannot reach the import endpoint")
            .isIn(302, 303, 403, 404);
        assertThat(Models.get(InstanceTemplateModel.class).find()
                .where(InstanceTemplateModel.NAME.eq("Gotify")).count())
            .as("step 1: and no template row was introduced")
            .isEqualTo(before);

        // 1b. A delegated AUTH admin (user management authority, auth.admin.access)
        //     passes the /admin baseline but must still hit the endpoint's own
        //     hohenheim.admin.access -- the layer this endpoint declares for itself.
        UUID authAdminId = ApiSupport.user("auth-admin@surface.test", "Auth Admin");
        GrantService.createDirectGrant(GrantSubjectType.USER, authAdminId, "auth.admin.access", true);
        TestSession authSession = sessionFor(authAdminId);
        HttpResponse<String> authRefused = httpPostForm("/admin/instance-templates-import",
            "catalog_app=gotify", authSession.token(), authSession.csrf());
        assertThat(authRefused.statusCode())
            .as("step 1b: an auth-admin without hohenheim.admin.access is refused"
                + " by the endpoint's own permission")
            .isIn(302, 303, 403, 404);
        assertThat(Models.get(InstanceTemplateModel.class).find()
                .where(InstanceTemplateModel.NAME.eq("Gotify")).count())
            .as("step 1b: and still no template row was introduced")
            .isEqualTo(before);

        // 2. Positive anchor: the OPERATOR's session imports the same app, and the
        //    imported row still lands unapproved (import is never the approval).
        HttpResponse<String> imported = adminPostForm("/admin/instance-templates-import",
            "catalog_app=gotify");
        assertThat(imported.statusCode())
            .as("step 2: the operator's import redirects to the new template")
            .isIn(302, 303);
        Row introduced = Models.get(InstanceTemplateModel.class).find()
            .where(InstanceTemplateModel.NAME.eq("Gotify")).first();
        assertThat(introduced).as("step 2: the template row exists now").isNotNull();
        try {
            assertThat((Object) introduced.get(InstanceTemplateModel.APPROVED_AT))
                .as("step 2: and it landed UNAPPROVED").isNull();
        } finally {
            Models.get(InstanceTemplateModel.class)
                .delete(introduced.get(InstanceTemplateModel.ID));
        }
    }

    /**
     * COUNTERFACTUAL: the Console tab answers to {@code console}, not to the view scope
     * that decides whether the RECORD is visible.
     *
     * The tab does two things a view-only delegate must not reach: it fronts the live
     * terminal socket (whose handshake demands console) and it renders the RETAINED
     * console episodes straight out of InstanceLogModel. The second one shipped ungated,
     * so the page handed out the very output the socket refused -- which is why the
     * assertions below are on the stored TEXT and not on the tab's status alone.
     */
    @Test
    void theConsoleTabAnswersToConsoleAndNotToTheViewScope() throws Exception {
        int consoleInstanceId = instance(PREFIX + "console-scope");
        Model logs = Models.get(InstanceLogModel.class);
        String marker = "RETAINED-CONSOLE-" + PREFIX + "secret-line";
        Row log = logs.createEmptyRow();
        log.set(InstanceLogModel.INSTANCE_ID, consoleInstanceId);
        log.set(InstanceLogModel.HANDLE, PREFIX + "console-handle");
        log.set(InstanceLogModel.LOG_TEXT, marker);
        log.set(InstanceLogModel.LINE_COUNT, 1);
        log.set(InstanceLogModel.SAVED_AT, Now.instant());
        logs.save(log);
        Integer logId = log.get(InstanceLogModel.ID);
        String tabUrl = "/manage/instances/" + consoleInstanceId + "/page/console";

        try {
            // 1. A VIEW-only delegate. The record itself is genuinely visible, so every
            //    refusal below is about the ACT and not about the record being hidden.
            RecordGrants.grant(GrantSubjectType.USER, tenantAId, InstanceModel.MODEL_ID, consoleInstanceId,
                HohenheimCapabilities.VIEW, true);
            assertThat(tenantGet("/manage/instances/" + consoleInstanceId).statusCode())
                .as("step 1: the view delegate really can open the record")
                .isEqualTo(200);

            // 2. THE ATTACK: the tab itself. zenit-cms 404s a slug the page does not
            //    offer, so hiding it IS the gate on the route.
            HttpResponse<String> tab = tenantGet(tabUrl);
            assertThat(tab.statusCode())
                .as("step 2: a view-only delegate has no console tab").isEqualTo(404);
            assertThat(tab.body())
                .as("step 2: and no retained console output leaked with the refusal")
                .doesNotContain(marker);

            // 3. And the deep link that selects a stored episode by id -- the actual leak
            //    shape, since the listing alone would only name the episodes.
            HttpResponse<String> deepLink = tenantGet(tabUrl + "?log=" + logId);
            assertThat(deepLink.statusCode())
                .as("step 3: selecting a stored log by id is refused too").isEqualTo(404);
            assertThat(deepLink.body())
                .as("step 3: the workload's captured output never reaches a view delegate")
                .doesNotContain(marker);

            // 4. POSITIVE ANCHOR: the console holder gets the tab AND the stored text.
            //    Without this the test would pass on a tab that is simply broken.
            RecordGrants.grant(GrantSubjectType.USER, tenantAId, InstanceModel.MODEL_ID, consoleInstanceId,
                HohenheimCapabilities.CONSOLE, true);
            HttpResponse<String> allowed = tenantGet(tabUrl + "?log=" + logId);
            assertThat(allowed.statusCode())
                .as("step 4: the console delegate opens the tab").isEqualTo(200);
            assertThat(allowed.body())
                .as("step 4: and reads the retained episode it is entitled to")
                .contains(marker);
        } finally {
            logs.find().where(InstanceLogModel.INSTANCE_ID.eq(consoleInstanceId)).delete();
        }
    }

    /**
     * The Volumes tab is the volume list of the panel it renders in: /admin's offers the add and the typed-confirm
     * delete, the /manage twin lists the same volume read-only, its link opening the twin's own read-only page.
     */
    @Test
    void theVolumesTabListsThePanelsOwnVolumeResource() throws Exception {
        int workspaceId = workspace(PREFIX + "volumes");
        Integer volumeId = InstanceVolumes.declare(workspaceId, "data", "/srv/" + PREFIX + "data", null, false)
            .get(InstanceVolumeModel.ID);
        String tab = "/instances/" + workspaceId + "/page/" + HohenheimSlugs.Tab.VOLUMES;
        String volumes = "/" + HohenheimSlugs.INSTANCE_VOLUMES;

        try {
            RecordGrants.grant(GrantSubjectType.USER, tenantAId, InstanceModel.MODEL_ID, workspaceId,
                HohenheimCapabilities.MANAGE, true);
            RecordGrants.grant(GrantSubjectType.USER, tenantAId, InstanceModel.MODEL_ID, workspaceId,
                HohenheimCapabilities.CONFIG, true);

            // 1. POSITIVE ANCHOR: the operator's tab links the volume into /admin's volume resource and offers the
            //    add under this instance, so the absences below are about the panel, not a tab that renders no links.
            assertThat(adminGet("/admin" + tab).body())
                .as("step 1: the operator's volume links into /admin's volume resource, with an add")
                .contains("/admin" + volumes + "/" + volumeId)
                .contains("/admin" + volumes + "/new?parent=" + workspaceId);

            // 2. The tenant's tab renders and lists the same volume, linked into the /manage twin.
            HttpResponse<String> tenant = tenantGet("/manage" + tab);
            assertThat(tenant.statusCode()).as("step 2: the config delegate opens the Volumes tab").isEqualTo(200);
            assertThat(tenant.body()).as("step 2: and reads the declared volume").contains("/srv/" + PREFIX + "data")
                .contains("/manage" + volumes + "/" + volumeId);

            // 3. The twin's page opens for the tenant on its overview, read-only: it offers neither an add nor the
            //    delete with data.
            HttpResponse<String> page = tenantGet("/manage" + volumes + "/" + volumeId + "/page/overview");
            assertThat(page.statusCode()).as("step 3: /manage opens its own volume page").isEqualTo(200);
            assertThat(page.body()).as("step 3: and it reads the volume").contains("/srv/" + PREFIX + "data");
            assertThat(tenant.body())
                .as("step 3: no add on the read-only twin")
                .doesNotContain("/manage" + volumes + "/new")
                .as("step 3: and no delete with data")
                .doesNotContain(VolumeOperations.DESTROY.id().getPath());
        } finally {
            Models.get(InstanceVolumeModel.class).find().where(InstanceVolumeModel.INSTANCE_ID.eq(workspaceId))
                .delete();
        }
    }

    /**
     * The delegated PROJECTION, asserted field by field on what is RENDERED.
     *
     * The rule is "no server id, no socket/daemon addresses, no host filesystem
     * paths, no raw runtime errors -- field-level, not just the wire path", and everything
     * else in this class checks capability refusals and form-field absence, which the
     * shared subpages are not covered by at all: {@code InstanceParts.manage()} declares
     * {@code InstanceOverview} and {@code InstanceProvisioningPage} verbatim, so
     * whatever those pages put in their template vars reaches a tenant unless the pages
     * themselves drop it. Every assertion below therefore names a VALUE in the body, and
     * every one of them is anchored by the same value being present on /admin -- a
     * doesNotContain against a page that failed to render would otherwise pass.
     */
    @Test
    void theDelegatedOverviewNamesNoHostAndEchoesNoDaemonError() throws Exception {
        Model servers = Models.get(HostModel.class);
        Row host = servers.createEmptyRow();
        host.set(HostModel.NAME, PREFIX + "inventory-host-01");
        host.set(HostModel.MODE, HostModel.MODE_LOCAL);
        servers.save(host);
        Integer hostId = host.get(HostModel.ID);

        // The shape InstanceInstalls really stamps: the transport's or daemon's own text,
        // which names sockets, registries and host paths nobody vetted for a tenant.
        String daemonError = "exit 1\nunix:///var/run/docker.sock: pull access denied for "
            + "registry.internal/" + PREFIX + "private-image, repository does not exist";

        Model instances = Models.get(InstanceModel.class);
        Row instance = instances.findById(instanceAId);
        instance.set(InstanceModel.HOST_ID, hostId);
        instance.set(InstanceModel.INSTALL_STATE, InstanceModel.INSTALL_FAILED);
        instance.set(InstanceModel.INSTALL_ERROR, daemonError);
        instances.save(instance);

        try {
            ensureManageGrant();
            String overview = "/instances/" + instanceAId + "/page/overview";
            String provisioning = "/instances/" + instanceAId + "/page/provisioning";

            // 1. POSITIVE ANCHOR on the operator panel: the SAME page class, rendering the
            //    very values the tenant must not get. Without this, steps 2-4 would pass
            //    against a page that renders nothing at all.
            HttpResponse<String> adminView = adminGet("/admin" + overview);
            assertThat(adminView.statusCode())
                .as("step 1: the operator's overview renders").isEqualTo(200);
            assertThat(adminView.body())
                .as("step 1: and it really does carry the host name, a link keyed on the"
                    + " numeric server id, and the daemon's own error text")
                .contains(PREFIX + "inventory-host-01")
                .contains("/admin/hosts/" + hostId)
                .contains("pull access denied");

            // 2. THE PROJECTION: the same record, the same page class, under /manage.
            HttpResponse<String> tenantView = tenantGet("/manage" + overview);
            assertThat(tenantView.statusCode())
                .as("step 2: the tenant's own overview renders").isEqualTo(200);
            assertThat(tenantView.body())
                .as("step 2: the tenant sees their own instance -- the projection is not"
                    + " simply an empty page")
                .contains(PREFIX + "alpha");
            assertThat(tenantView.body())
                .as("step 2: and NOTHING of the host: not its name, not a route carrying"
                    + " its numeric id, on either panel's spelling")
                .doesNotContain(PREFIX + "inventory-host-01")
                .doesNotContain("/hosts/" + hostId);

            // 3. The daemon's own text is a raw runtime error, and the install BADGE is
            //    what tells the tenant the install failed. State the difference: the fact
            //    survives, the transport detail does not.
            assertThat(tenantView.body())
                .as("step 3: no raw daemon/transport text reaches the delegated panel")
                .doesNotContain("pull access denied")
                .doesNotContain("docker.sock")
                .doesNotContain("registry.internal");
            assertThat(tenantView.body())
                .as("step 3: while the install-state BADGE still says so -- the tenant is"
                    + " told WHAT happened, the operator is told why")
                .contains("Install failed");

            // 4. The SECOND surface of the same field. A fix on the overview alone would
            //    pass steps 2-3 and still hand the text over one tab across.
            assertThat(adminGet("/admin" + provisioning).body())
                .as("step 4: the operator's provisioning tab shows the reason")
                .contains("pull access denied");
            HttpResponse<String> tenantProvisioning = tenantGet("/manage" + provisioning);
            assertThat(tenantProvisioning.statusCode())
                .as("step 4: the tenant's provisioning tab renders").isEqualTo(200);
            assertThat(tenantProvisioning.body())
                .as("step 4: without the daemon's text")
                .doesNotContain("pull access denied")
                .doesNotContain("docker.sock");

            // 5. THE FRONT DOOR is derived per panel now (Resource.landingSubpage), not
            //    hand-spelled per resource subclass: the delegated list's row title must
            //    still open the overview, under /manage.
            HttpResponse<String> tenantList = tenantGet("/manage/instances");
            assertThat(tenantList.statusCode())
                .as("step 5: the delegated instance list renders").isEqualTo(200);
            assertThat(tenantList.body())
                .as("step 5: and its row title opens the overview on THIS panel")
                .contains("/manage/instances/" + instanceAId + "/page/overview");
            assertThat(adminGet("/admin/instances").body())
                .as("step 5: while the operator list derives the /admin spelling")
                .contains("/admin/instances/" + instanceAId + "/page/overview");
        } finally {
            Row reset = instances.findById(instanceAId);
            reset.set(InstanceModel.HOST_ID, null);
            reset.set(InstanceModel.INSTALL_STATE, InstanceModel.INSTALL_NONE);
            reset.set(InstanceModel.INSTALL_ERROR, null);
            instances.save(reset);
            servers.delete(hostId);
        }
    }

    /** An admitted, container-accepting host an operator would have enrolled. */
    private static int admittedHost() {
        Model servers = Models.get(HostModel.class);
        Row row = servers.createEmptyRow();
        row.set(HostModel.NAME, PREFIX + "host");
        row.set(HostModel.MODE, HostModel.MODE_LOCAL);
        row.set(HostModel.POSTURE, HostModel.POSTURE_SHARED_CONTAINER);
        row.set(HostModel.ADMISSION, HostModel.ADMISSION_ADMITTED);
        row.set(HostModel.PREFLIGHT_OK, true);
        servers.save(row);
        HostFixtures.acknowledgePosture(row);
        // Placement will not CHOOSE a host whose memory nobody measured, so an admitted
        // host needs the reading a real admit always has (requireAdmittable demands a
        // passing preflight, and both batteries store mem_total).
        HostPreflight.store(PREFIX + "host", new HostPreflight.Report(
            List.of(new HostPreflight.Check("daemon", HostPreflight.STATUS_PASS, true, "ok")),
            Map.of("mem_total", 16L * 1024 * 1024 * 1024), true, Now.instant(), null));
        return row.get(HostModel.ID);
    }
}
