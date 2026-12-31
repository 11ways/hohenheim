package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.InstanceConsoles;
import be.elevenways.hohenheim.server.instance.InstanceExec;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.GrantAdministration;
import be.elevenways.zenit.auth.server.GrantAdministration.RecordGrantChange;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.KnownCapabilities;
import be.elevenways.zenit.common.security.RecordCapabilityDecision;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.server.cms.ConsoleModes;
import be.elevenways.hohenheim.server.cms.InstanceExecPage;
import be.elevenways.zenit.server.operation.OperationPipeline;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The instance capability SPLIT: console, power, config, destroy and exec are separate
 * verbs with separate enforcement, {@code manage} is the umbrella that implies the first
 * four (never exec), and the delegation boundary refuses what a holder does not hold.
 *
 * This is the capability-split journey, driven as tests: "delegate console+power
 * (NOT exec, NOT config) and PROVE the delegate cannot change config, run exec or
 * delegate exec". Every refusal asserts the resulting STATE (the row did not move, no
 * grant was written) as well as the refusal identity -- a status-only check passes for a
 * refusal that already wrote the row.
 *
 * No daemon is needed: every refusal fires before any driver call, and every positive
 * anchor is asserted through the DISTINCT next-gate violation, which is what separates
 * "the capability gate let this through" from "nothing ran".
 */
class InstanceCapabilitySplitTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "capsplit-";

    private static UUID consoleUserId;
    private static UUID powerUserId;
    private static UUID managerUserId;
    private static UserPrincipal consolePrincipal;
    private static UserPrincipal powerPrincipal;
    private static UserPrincipal managerPrincipal;
    private static String consoleSession;

    private static int instanceId;

    @BeforeAll
    static void seed() {
        consoleUserId = ApiSupport.user("console-only@capsplit.test", "Console Only");
        powerUserId = ApiSupport.user("power-only@capsplit.test", "Power Only");
        managerUserId = ApiSupport.user("manager@capsplit.test", "Manager");
        consolePrincipal = new UserPrincipal(consoleUserId, "Console Only");
        powerPrincipal = new UserPrincipal(powerUserId, "Power Only");
        managerPrincipal = new UserPrincipal(managerUserId, "Manager");

        consoleSession = sessionFor(consoleUserId).token();

        instanceId = instance(PREFIX + "alpha");

        // The delegation under test: console + power, and NOTHING else.
        RecordGrants.grant(GrantSubjectType.USER, consoleUserId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.CONSOLE, true);
        RecordGrants.grant(GrantSubjectType.USER, powerUserId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.POWER, true);
        RecordGrants.grant(GrantSubjectType.USER, managerUserId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.MANAGE, true);
    }

    @AfterAll
    static void cleanUp() {
        Model instances = Models.get(InstanceModel.class);
        for (Row row : instances.find().where(InstanceModel.NAME.startsWith(PREFIX))
                .withTrashed().all()) {
            HardDeletes.byId(instances, row.get(InstanceModel.ID));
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

    private static AccessContext contextOf(UserPrincipal principal) {
        return AccessContext.of(TenantConduits.stubFor(principal));
    }

    private static String violationKeys(Throwable thrown) {
        assertThat(thrown).isInstanceOf(Violations.class);
        StringBuilder keys = new StringBuilder();
        for (var violation : ((Violations) thrown).all()) {
            keys.append(violation.message().key()).append(' ');
        }
        return keys.toString();
    }

    /** The delegation-refusal IDENTITY: GrantAdministration keys every refusal "refused". */
    private static String refusalTargets(Throwable thrown) {
        assertThat(thrown).isInstanceOf(Violations.class);
        StringBuilder targets = new StringBuilder();
        for (var violation : ((Violations) thrown).all()) {
            targets.append(violation.message().filters().get("target")).append(' ');
        }
        return targets.toString();
    }

    private static Row storedInstance() {
        return Models.get(InstanceModel.class).find()
            .where(InstanceModel.ID.eq(instanceId)).withTrashed().first();
    }

    // -- the journeys ---------------------------------------------------------

    /**
     * The vocabulary is DECLARED the way the gates need it, and the declarations that
     * matter for security are structural rather than conventional.
     */
    @Test
    void theVocabularyDeclaresExecOnItsOwnAndTheNarrowVerbsDelegable() {
        // Step 1: every narrow verb the gates name exists and is delegable, so an
        // operator can hand out console ALONE.
        for (String capability : List.of(HohenheimCapabilities.VIEW, HohenheimCapabilities.CONSOLE,
                HohenheimCapabilities.POWER, HohenheimCapabilities.CONFIG, HohenheimCapabilities.DESTROY)) {
            assertThat(KnownCapabilities.get(InstanceModel.MODEL_ID, capability))
                .as("step 1: " + capability + " must be a registered instance capability")
                .isNotNull();
            assertThat(KnownCapabilities.isDelegable(InstanceModel.MODEL_ID, capability))
                .as("step 1: " + capability + " must be delegable")
                .isTrue();
        }

        // Step 2: exec is registered and given on its own (FO295: running commands is a right, off until somebody
        // who holds it gives it), and nobody holds it for owning the app.
        assertThat(KnownCapabilities.get(InstanceModel.MODEL_ID, HohenheimCapabilities.EXEC))
            .as("step 2: exec must be a registered capability").isNotNull();
        assertThat(KnownCapabilities.isDelegable(InstanceModel.MODEL_ID, HohenheimCapabilities.EXEC))
            .as("step 2: exec is a right somebody may be given").isTrue();
        assertThat(KnownCapabilities.isOwnerImplied(InstanceModel.MODEL_ID, HohenheimCapabilities.EXEC))
            .as("step 2: exec must never be owner-implied").isFalse();

        // Step 3 (LOAD-BEARING): exec is implied by NOTHING. This is the clause the
        // capability split rests on: a stored manage grant must never have gained it.
        assertThat(KnownCapabilities.impliersOf(InstanceModel.MODEL_ID, HohenheimCapabilities.EXEC))
            .as("step 3: no capability may imply exec").isEmpty();

        // Step 4: manage IS the umbrella over exactly the five verbs that rode it before
        // the split -- not over files/snapshots/backups/image_any, which would silently
        // widen every already-stored manage row.
        assertThat(KnownCapabilities.impliersOf(InstanceModel.MODEL_ID, HohenheimCapabilities.CONSOLE))
            .as("step 4: console is implied by manage").containsExactly(HohenheimCapabilities.MANAGE);
        for (String untouched : List.of(HohenheimCapabilities.FILES_READ, HohenheimCapabilities.FILES_WRITE,
                HohenheimCapabilities.SNAPSHOTS, HohenheimCapabilities.BACKUPS, HohenheimCapabilities.IMAGE_ANY)) {
            assertThat(KnownCapabilities.impliersOf(InstanceModel.MODEL_ID, untouched))
                .as("step 4: " + untouched + " must NOT be reachable through manage")
                .isEmpty();
        }
    }

    /**
     * POSITIVE ANCHOR + the umbrella: a manage grant keeps exactly the authority it had
     * before the split, through the framework's implied-grant row -- so no stored row
     * needed migrating.
     */
    @Test
    void aManageGrantStillCarriesTheFiveVerbsItAlwaysDidAndNothingMore() {
        AccessContext manager = contextOf(managerPrincipal);

        // Step 1: the umbrella row DECIDES it -- not a grant row, which is what proves
        // the implication is doing the work rather than a leftover fixture.
        for (String implied : List.of(HohenheimCapabilities.VIEW, HohenheimCapabilities.CONSOLE,
                HohenheimCapabilities.POWER, HohenheimCapabilities.CONFIG, HohenheimCapabilities.DESTROY)) {
            assertThat(manager.capabilityDecision(InstanceModel.MODEL_ID, instanceId, implied))
                .as("step 1: manage must imply " + implied + " through the umbrella row")
                .isEqualTo(RecordCapabilityDecision.IMPLIED_GRANT);
        }

        // Step 2: and manage still decides itself by its own grant.
        assertThat(manager.capabilityDecision(InstanceModel.MODEL_ID, instanceId,
                HohenheimCapabilities.MANAGE))
            .as("step 2: manage itself is a plain positive grant")
            .isEqualTo(RecordCapabilityDecision.GRANT_ALLOWED);

        // Step 3 (LOAD-BEARING): manage does NOT reach exec, nor the artifact and file
        // verbs it never carried.
        for (String outside : List.of(HohenheimCapabilities.EXEC, HohenheimCapabilities.SNAPSHOTS,
                HohenheimCapabilities.BACKUPS, HohenheimCapabilities.FILES_READ, HohenheimCapabilities.FILES_WRITE)) {
            assertThat(manager.hasCapability(InstanceModel.MODEL_ID, instanceId, outside))
                .as("step 3: manage must NOT confer " + outside).isFalse();
        }

        // Step 4: an explicit DENY of a narrow verb beats the umbrella, so an operator
        // can hand out manage-minus-one.
        RecordGrants.grant(GrantSubjectType.USER, managerUserId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.DESTROY, false);
        try {
            assertThat(contextOf(managerPrincipal)
                    .capabilityDecision(InstanceModel.MODEL_ID, instanceId, HohenheimCapabilities.DESTROY))
                .as("step 4: an explicit deny must beat the manage umbrella")
                .isEqualTo(RecordCapabilityDecision.GRANT_DENIED);
        } finally {
            // In a finally: a deny left behind would decide what another journey sees.
            RecordGrants.revoke(GrantSubjectType.USER, managerUserId, InstanceModel.MODEL_ID,
                instanceId, HohenheimCapabilities.DESTROY);
        }
        assertThat(contextOf(managerPrincipal)
                .hasCapability(InstanceModel.MODEL_ID, instanceId, HohenheimCapabilities.DESTROY))
            .as("step 4: revoking the deny restores the umbrella exactly").isTrue();
    }

    /** POSITIVE ANCHOR: the console-only delegate really can see and console the box. */
    @Test
    void theConsoleDelegateCanSeeTheInstanceAndReachItsConsole() throws Exception {
        AccessContext delegate = contextOf(consolePrincipal);

        // Step 1: console implies view, so the delegate holds view WITHOUT anyone having
        // granted it -- the operator never has to remember a second checkbox.
        assertThat(delegate.capabilityDecision(InstanceModel.MODEL_ID, instanceId,
                HohenheimCapabilities.VIEW))
            .as("step 1: console must imply view")
            .isEqualTo(RecordCapabilityDecision.IMPLIED_GRANT);

        // Step 2: which is what makes /manage reachable and the record listed. The list
        // CONTENT is the assertion; a status-only check would pass on an empty list.
        HttpResponse<String> list = httpGet("/manage/instances", consoleSession);
        assertThat(list.statusCode()).as("step 2: the scoped list renders").isEqualTo(200);
        assertThat(list.body())
            .as("step 2: a console-only delegate sees the instance it may console")
            .contains(PREFIX + "alpha");

        // Step 3: the console WebSocket's own principal-only walk (no conduit at open
        // time) answers the same way.
        assertThat(HohenheimAccess.hasInstanceCapability(
                consolePrincipal, instanceId, HohenheimCapabilities.CONSOLE))
            .as("step 3: the principal-only console walk allows the delegate").isTrue();

        // Step 4: and the console COMMAND funnel passes the capability gate -- the
        // refusal that follows is the console session's, not the gate's. Without this
        // anchor every refusal below would also pass on a path that simply never runs.
        Throwable sent = catchThrowable(() -> TenantConduits.as(consolePrincipal,
            () -> InstanceConsoles.sendCommand(instanceId, "say hello")));
        assertThat(violationKeys(sent))
            .as("step 4: the console gate is passed; the refusal is the session's")
            .doesNotContain("instance_not_permitted");
    }

    /**
     * The refusal half of the capability split: the console delegate cannot change config,
     * destroy or exec -- asserted on the resulting STATE, not on a status code.
     */
    @Test
    void theConsoleDelegateCannotChangeConfigDestroyOrExec() throws Exception {
        String originalName = storedInstance().get(InstanceModel.NAME);

        // Step 1: CONFIG. The write pipeline is the enforcement point (a form that omits
        // a field is an affordance, not a gate), so the write is driven straight at the
        // model under the delegate's identity -- the shape a direct POST or a revision
        // restore would take.
        Throwable configEdit = catchThrowable(() -> TenantConduits.as(consolePrincipal, () -> {
            Row row = Models.get(InstanceModel.class).findById(instanceId);
            row.set(InstanceModel.NAME, PREFIX + "seized");
            Models.get(InstanceModel.class).save(row);
        }));
        assertThat(violationKeys(configEdit))
            .as("step 1: a console-only delegate is refused a config edit")
            .contains("instance_not_permitted");
        assertThat(storedInstance().get(InstanceModel.NAME))
            .as("step 1 (STATE): the refusal must not have written the row")
            .isEqualTo(originalName);

        // Step 2: DESTROY. The record must still be live afterwards -- a refusal that
        // stamped deleted_at would pass a violation-only assertion.
        Throwable destroy = catchThrowable(() ->
            TenantConduits.as(consolePrincipal, () -> new InstanceService().destroy(instanceId)));
        assertThat(violationKeys(destroy))
            .as("step 2: a console-only delegate is refused a destroy")
            .contains("instance_not_permitted");
        assertThat(storedInstance().get(InstanceModel.DELETED_AT))
            .as("step 2 (STATE): the instance must still be live").isNull();

        // Step 3: POWER. Console is not power; the delegate cannot start the workload.
        Throwable deploy = catchThrowable(() ->
            TenantConduits.as(consolePrincipal, () -> new InstanceService().deploy(instanceId)));
        assertThat(violationKeys(deploy))
            .as("step 3: console does not carry power")
            .contains("instance_not_permitted");

        // Step 4: EXEC. The clause the gate calls "cannot run exec" -- and it is a REAL
        // refusal now, because the exec surface exists and enforces its own capability.
        Throwable exec = catchThrowable(() ->
            TenantConduits.as(consolePrincipal, () -> new InstanceExec().run(instanceId, "id")));
        assertThat(violationKeys(exec))
            .as("step 4: a console-only delegate is refused an exec")
            .contains("instance_not_permitted");
        assertThat(contextOf(consolePrincipal)
                .hasCapability(InstanceModel.MODEL_ID, instanceId, HohenheimCapabilities.EXEC))
            .as("step 4: and the walk agrees the delegate holds no exec").isFalse();

        // Step 5: the exec MODE is not reachable either -- the admin panel gate answers
        // first here, which is stated rather than relied on: the enforcing check is the
        // funnel in step 4 plus InstanceExecPage.visibleFor.
        assertThat(httpGet("/admin/instances/" + instanceId + "/page/exec", consoleSession)
                .statusCode())
            .as("step 5: the exec mode is not reachable for the delegate")
            .isNotEqualTo(200);
    }

    /**
     * The delegation half: a console-only delegate cannot pass on what it does not hold, and exec is passed on by
     * nobody below admin but who holds it and manages the app -- asserted on the stored rows, because a refusal that
     * still wrote the grant would pass a message-only test.
     */
    @Test
    void theConsoleDelegateCannotDelegateConfigDestroyOrExec() {
        AccessContext delegate = contextOf(consolePrincipal);

        // Step 1: what it HOLDS, it may pass on -- the positive anchor without which
        // every refusal below could be explained by a broken boundary.
        List<RecordGrantChange> passOnConsole = List.of(new RecordGrantChange(
            GrantSubjectType.USER, powerUserId, HohenheimCapabilities.CONSOLE, Boolean.TRUE));
        assertThat(GrantAdministration.requireAuthorizedRecordDiff(delegate,
                InstanceModel.MODEL_ID, instanceId, "grants", passOnConsole))
            .as("step 1: a console holder may delegate console")
            .hasSize(1);

        // Step 2: CONFIG -- refused for lack of the capability itself.
        Throwable config = catchThrowable(() -> GrantAdministration.requireAuthorizedRecordDiff(
            delegate, InstanceModel.MODEL_ID, instanceId, "grants",
            List.of(new RecordGrantChange(GrantSubjectType.USER, powerUserId, HohenheimCapabilities.CONFIG,
                Boolean.TRUE))));
        assertThat(refusalTargets(config))
            .as("step 2: refused because the actor does not hold config")
            .contains("record_grant");

        // Step 3: DESTROY -- same refusal identity.
        Throwable destroy = catchThrowable(() -> GrantAdministration.requireAuthorizedRecordDiff(
            delegate, InstanceModel.MODEL_ID, instanceId, "grants",
            List.of(new RecordGrantChange(GrantSubjectType.USER, powerUserId, HohenheimCapabilities.DESTROY,
                Boolean.TRUE))));
        assertThat(refusalTargets(destroy))
            .as("step 3: refused because the actor does not hold destroy")
            .contains("record_grant");

        // Step 4 (LOAD-BEARING): EXEC is refused the same way: nobody hands on what they do not hold.
        Throwable exec = catchThrowable(() -> GrantAdministration.requireAuthorizedRecordDiff(
            delegate, InstanceModel.MODEL_ID, instanceId, "grants",
            List.of(new RecordGrantChange(GrantSubjectType.USER, powerUserId, HohenheimCapabilities.EXEC,
                Boolean.TRUE))));
        assertThat(refusalTargets(exec))
            .as("step 4: exec is refused because the actor does not hold it")
            .contains("record_grant");

        // Step 5: the same refusal for the widest non-admin authority there is. This is
        // the delegation rule: no per-record grant administrator, however broad, gives
        // exec without holding it. (There is deliberately no separate "access.manage" capability --
        // the per-record boundary IS holding a delegable capability, and it is strictly
        // narrower than a dedicated one would be.)
        Throwable byManager = catchThrowable(() -> GrantAdministration.requireAuthorizedRecordDiff(
            contextOf(managerPrincipal), InstanceModel.MODEL_ID, instanceId, "grants",
            List.of(new RecordGrantChange(GrantSubjectType.USER, powerUserId, HohenheimCapabilities.EXEC,
                Boolean.TRUE))));
        assertThat(refusalTargets(byManager))
            .as("step 5: even a manage holder cannot give exec")
            .contains("record_grant");

        // Step 6: who holds exec passes it to nobody; what they hold beside it (console) they hand on as anybody
        // does. Holding it and managing the app, they give it.
        UUID runnerId = ApiSupport.user("runner@capsplit.test", "Runner");
        AccessContext runner = contextOf(new UserPrincipal(runnerId, "Runner"));
        List<RecordGrantChange> passOnExec = List.of(new RecordGrantChange(GrantSubjectType.USER, powerUserId,
            HohenheimCapabilities.EXEC, Boolean.TRUE));
        RecordGrants.grant(GrantSubjectType.USER, runnerId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.EXEC, true);
        assertThat(runner.hasCapability(InstanceModel.MODEL_ID, instanceId, HohenheimCapabilities.EXEC))
            .as("step 6: the runner may run commands").isTrue();
        RecordGrants.grant(GrantSubjectType.USER, runnerId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.CONSOLE, true);
        assertThat(GrantAdministration.requireAuthorizedRecordDiff(runner, InstanceModel.MODEL_ID, instanceId,
            "grants", passOnConsole)).as("step 6: console they hand on").hasSize(1);
        assertThat(refusalTargets(catchThrowable(() -> GrantAdministration.requireAuthorizedRecordDiff(runner,
            InstanceModel.MODEL_ID, instanceId, "grants", passOnExec))))
            .as("step 6: THE ASSERTION -- exec they do not").contains("record_handed_on");
        RecordGrants.grant(GrantSubjectType.USER, runnerId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.MANAGE, true);
        assertThat(GrantAdministration.requireAuthorizedRecordDiff(runner, InstanceModel.MODEL_ID, instanceId,
            "grants", passOnExec)).as("step 6: managing the app beside it, they do").hasSize(1);

        // Step 7 (STATE): not one of those refusals wrote a row.
        for (String capability : List.of(HohenheimCapabilities.CONFIG, HohenheimCapabilities.DESTROY,
                HohenheimCapabilities.EXEC)) {
            assertThat(contextOf(powerPrincipal)
                    .hasCapability(InstanceModel.MODEL_ID, instanceId, capability))
                .as("step 7 (STATE): no refused delegation may have granted " + capability)
                .isFalse();
        }
    }

    /** The power-only delegate: the mirror journey, so neither verb is a synonym. */
    @Test
    void thePowerDelegateCanPowerButCannotConsole() {
        // Step 1: POSITIVE ANCHOR -- the power gate is passed and the refusal that
        // follows belongs to host admission, a DIFFERENT gate entirely.
        Throwable deploy = catchThrowable(() ->
            TenantConduits.as(powerPrincipal, () -> new InstanceService().deploy(instanceId)));
        assertThat(violationKeys(deploy))
            .as("step 1: a power holder passes the capability gate")
            .doesNotContain("instance_not_permitted");

        // Step 2: and cannot reach the console, by either face of the walk.
        assertThat(HohenheimAccess.hasInstanceCapability(
                powerPrincipal, instanceId, HohenheimCapabilities.CONSOLE))
            .as("step 2: power does not carry console (principal-only walk)").isFalse();
        Throwable command = catchThrowable(() -> TenantConduits.as(powerPrincipal,
            () -> InstanceConsoles.sendCommand(instanceId, "say hello")));
        assertThat(violationKeys(command))
            .as("step 2: the console command funnel refuses a power-only holder")
            .contains("instance_not_permitted");

        // Step 3: power still implies view, so the delegate is not locked out of the
        // page carrying the button.
        assertThat(contextOf(powerPrincipal)
                .hasCapability(InstanceModel.MODEL_ID, instanceId, HohenheimCapabilities.VIEW))
            .as("step 3: power implies view").isTrue();

        // Step 4: and it does not carry config -- the row must not move.
        String originalName = storedInstance().get(InstanceModel.NAME);
        Throwable edit = catchThrowable(() -> TenantConduits.as(powerPrincipal, () -> {
            Row row = Models.get(InstanceModel.class).findById(instanceId);
            row.set(InstanceModel.NAME, PREFIX + "power-seized");
            Models.get(InstanceModel.class).save(row);
        }));
        assertThat(violationKeys(edit))
            .as("step 4: power does not carry config").contains("instance_not_permitted");
        assertThat(storedInstance().get(InstanceModel.NAME))
            .as("step 4 (STATE): the row did not move").isEqualTo(originalName);
    }

    /**
     * ADMIN ANCHOR: an operator can still do everything, including exec and the config
     * edit the delegates were refused. Without this the whole suite would pass on a
     * completely broken instance tier.
     */
    @Test
    void anAdministratorStillHoldsEveryVerbIncludingExec() {
        // The suite's seeded admin holds "*", which is the hohenheim admin permission.
        Row admin = Models.get(UserModel.class).find()
            .where(UserModel.EMAIL.eq("test@hohenheim.local")).first();
        assertThat(admin).as("the seeded admin must exist").isNotNull();
        AccessContext operator = contextOf(
            new UserPrincipal(admin.get(UserModel.ID), "Test Admin"));

        // Step 1: every registered capability, exec included, resolves through the ADMIN
        // bypass row.
        for (String capability : List.of(HohenheimCapabilities.MANAGE, HohenheimCapabilities.VIEW,
                HohenheimCapabilities.CONSOLE, HohenheimCapabilities.POWER, HohenheimCapabilities.CONFIG,
                HohenheimCapabilities.DESTROY, HohenheimCapabilities.EXEC, HohenheimCapabilities.SNAPSHOTS,
                HohenheimCapabilities.BACKUPS, HohenheimCapabilities.FILES_READ,
                HohenheimCapabilities.FILES_WRITE, HohenheimCapabilities.IMAGE_ANY)) {
            assertThat(operator.capabilityDecision(InstanceModel.MODEL_ID, instanceId, capability))
                .as("step 1: an admin holds " + capability + " by bypass")
                .isEqualTo(RecordCapabilityDecision.ADMIN_BYPASS);
        }

        // Step 1b: the exec operation the exec tab places is offered to the operator and never to
        //          the console-only delegate, and the tab places exactly that operation.
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        assertThat(OperationPipeline.offer(InstanceOperations.EXEC, operator, instance))
            .as("step 1b: exec is offered to an operator").isInstanceOf(OperationPipeline.Offer.Available.class);
        assertThat(OperationPipeline.offer(InstanceOperations.EXEC, contextOf(consolePrincipal), instance))
            .as("step 1b: never to a console-only delegate")
            .isNotInstanceOf(OperationPipeline.Offer.Available.class);
        assertThat(ConsoleModes.operator().tabs())
            .as("step 1b: the console's one-off command mode places the exec operation")
            .filteredOn(tab -> HohenheimSlugs.Tab.EXEC.equals(tab.slug()))
            .singleElement().satisfies(tab -> assertThat(tab.actions())
                .singleElement().matches(action -> action.id().equals(InstanceOperations.EXEC.id())));
        assertThat(ConsoleModes.delegated().tabs())
            .as("step 1b: and the delegated console has no one-off command mode")
            .noneMatch(tab -> HohenheimSlugs.Tab.EXEC.equals(tab.slug()));

        // Step 2: and the tenant-write invariant never fires for an operator, so the
        // config edit the delegates were refused genuinely lands.
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        String originalName = row.get(InstanceModel.NAME);
        row.set(InstanceModel.NAME, PREFIX + "renamed-by-admin");
        Models.get(InstanceModel.class).save(row);
        try {
            assertThat(storedInstance().get(InstanceModel.NAME))
                .as("step 2 (STATE): the operator's edit landed")
                .isEqualTo(PREFIX + "renamed-by-admin");
        } finally {
            // The console journey finds the record by its seeded name in the tenant list.
            Row renamed = Models.get(InstanceModel.class).findById(instanceId);
            renamed.set(InstanceModel.NAME, originalName);
            Models.get(InstanceModel.class).save(renamed);
        }

        // Step 3: an operator gives exec, and it is effective: exec alone, never the config or the removal of the app;
        // and its holder hands on neither those nor exec itself.
        RecordGrants.grant(GrantSubjectType.USER, consoleUserId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.EXEC, true);
        try {
            assertThat(contextOf(consolePrincipal)
                    .hasCapability(InstanceModel.MODEL_ID, instanceId, HohenheimCapabilities.EXEC))
                .as("step 3: an operator-planted exec grant is effective").isTrue();
            for (String beyond : List.of(HohenheimCapabilities.CONFIG, HohenheimCapabilities.DESTROY,
                    HohenheimCapabilities.MANAGE)) {
                assertThat(contextOf(consolePrincipal).hasCapability(InstanceModel.MODEL_ID, instanceId, beyond))
                    .as("step 3: exec is not " + beyond).isFalse();
                Throwable relay = catchThrowable(() -> GrantAdministration.requireAuthorizedRecordDiff(
                    contextOf(consolePrincipal), InstanceModel.MODEL_ID, instanceId, "grants",
                    List.of(new RecordGrantChange(GrantSubjectType.USER, powerUserId, beyond, Boolean.TRUE))));
                assertThat(refusalTargets(relay)).as("step 3: a holder of exec cannot give " + beyond)
                    .contains("record_grant");
            }
            assertThat(refusalTargets(catchThrowable(() -> GrantAdministration.requireAuthorizedRecordDiff(
                contextOf(consolePrincipal), InstanceModel.MODEL_ID, instanceId, "grants",
                List.of(new RecordGrantChange(GrantSubjectType.USER, powerUserId, HohenheimCapabilities.EXEC,
                    Boolean.TRUE)))))).as("step 3: nor exec itself").contains("record_handed_on");
        } finally {
            // In a finally: the console journey asserts the delegate holds no exec.
            RecordGrants.revoke(GrantSubjectType.USER, consoleUserId, InstanceModel.MODEL_ID,
                instanceId, HohenheimCapabilities.EXEC);
        }
    }
}
