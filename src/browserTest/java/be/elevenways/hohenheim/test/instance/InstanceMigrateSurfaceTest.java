package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.hohenheim.server.cms.InstanceParts;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.instance.InstanceMigrations;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.text.HtmlEscape;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The single-instance migration SURFACE: {@code InstanceMigrations.migrateTo} had no UI
 * or API caller at all, reachable only as a side effect of draining a whole host.
 *
 * AIDEV-NOTE: the pre-fix defect this pins is an ABSENCE -- the migrate page 404d and no
 * instance row action pointed anywhere near it (verified 2026-08-11: the URL answered 404
 * and the admin list body contained no {@code /page/migrate}). The counterfactual for the
 * ADMIN-ONLY half is step 5, and it is honest about its layers: the surface gate is what
 * this class proves, and {@code InstanceMigrations.migrateTo} refuses every
 * tenant-originated call underneath it (step 6 proves that separately, so neither claim
 * rests on the other).
 */
class InstanceMigrateSurfaceTest extends HohenheimTestBase {

    private static Integer instanceId;
    private static Integer strangerHostId;
    private static Integer unpinnedHostId;
    private static UUID tenantId;
    private static String tenantSession;
    private static String tenantCsrf;

    @BeforeAll
    static void seed() {
        var instances = Models.get(InstanceModel.class);
        Row instance = instances.createEmptyRow();
        instance.set(InstanceModel.NAME, "migrate-subject");
        instance.set(InstanceModel.KIND, "hohenheim:docker_container");
        instance.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "command", "sleep 60"));
        instance.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
        instance.set(InstanceModel.HOST_ID, HostModel.localHostId());
        instances.save(instance);
        instanceId = instance.get(InstanceModel.ID);

        // A second host that is enrolled but NOT admitted: the eligible-set refusal this
        // page must name out loud instead of hiding.
        //
        // AIDEV-NOTE: the host is ADDRESSABLE (it declares its transport) so the only thing
        // wrong with it is admission. It used to be written with no mode at all, which the
        // transport read silently took for the local daemon; HostMode now refuses a missing
        // mode, so that fixture reached the unreachable refusal before admission was asked.
        // Every production write path stamps a mode (ServerResource, HostService.add).
        var servers = Models.get(HostModel.class);
        Row stranger = servers.createEmptyRow();
        stranger.set(HostModel.NAME, "migrate-stranger");
        stranger.set(HostModel.MODE, HostModel.MODE_LOCAL);
        servers.save(stranger);
        strangerHostId = servers.findByName("migrate-stranger").get(HostModel.ID);

        // An SSH-MODE host with NO pinned key, enrolled through the real funnel (add()
        // stamps MODE_SSH): building a Docker client for it fails closed in
        // HostKeys.sshArgv. The estate WILL contain such hosts (any freshly enrolled,
        // not-yet-confirmed machine), so the survey must answer for it BY NAME.
        new HostService().add("migrate-unpinned", "nobody@migrate-unpinned.invalid");
        unpinnedHostId = servers.findByName("migrate-unpinned").get(HostModel.ID);

        tenantId = ApiSupport.user("migrate-tenant@hohenheim.local", "Migrate Tenant");
        RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, instanceId,
            HohenheimCapabilities.MANAGE, true);

        TestSession session = sessionFor(tenantId);
        tenantSession = session.token();
        tenantCsrf = session.csrf();
    }

    /**
     * THE ABSENCE, closed: the migrate page exists, names the host the workload is on
     * now, and is reached from the instance's own row action.
     */
    @Test
    void theMigratePageExistsAndIsReachableFromTheInstanceRowAction() throws Exception {
        // 1. The page renders. Pre-fix this URL answered 404 -- migrateTo had no caller.
        HttpResponse<String> page = adminGet(migrateUrl());
        assertThat(page.statusCode())
            .withFailMessage("step 1: the instance migrate page does not exist, so"
                + " InstanceMigrations.migrateTo is still reachable only by draining a"
                + " whole host (HTTP %s)", page.statusCode())
            .isEqualTo(200);

        // 2. It names the source host, so the operator knows what they are moving FROM.
        assertThat(page.body()).as("step 2: the current host is named")
            .contains(HostModel.nameOf(HostModel.localHostId()));

        // 3. The admin list offers the way in.
        HttpResponse<String> list = adminGet("/admin/instances");
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body())
            .withFailMessage("step 3: no instance row action points at the migrate page")
            .contains("/page/migrate");

        // 4. An app made of releases has the page too: one sentence saying why it moves to no other host and what does
        //    work, and no host listed, eligible or not. Red before: 422, "An application never runs a container
        //    itself".
        var instances = Models.get(InstanceModel.class);
        Row released = instances.createEmptyRow();
        released.set(InstanceModel.NAME, "migrate-released");
        released.set(InstanceModel.KIND, "hohenheim:application");
        released.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "tag", "latest"));
        released.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        released.set(InstanceModel.HOST_ID, HostModel.localHostId());
        instances.save(released);
        int releasedId = released.get(InstanceModel.ID);
        try {
            HttpResponse<String> stays = adminGet("/admin/instances/" + releasedId + "/page/migrate");
            assertThat(stays.statusCode()).as("step 4: THE ASSERTION, the page opens").isEqualTo(200);
            assertThat(stays.body()).as("step 4: saying why it stays on its host")
                .contains("data-move-host-stays").contains(refusalText("migrate_releases_stay", "migrate-released"))
                .doesNotContain("data-migrate-target").doesNotContain("never runs a container itself");

            // 5. Asked anyway, by any surface and at the authority itself, the move is refused in the same words.
            Throwable asked = catchThrowable(() -> OperationPipeline.invoke(OperationRequest
                .of(InstanceOperations.MIGRATE, CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                .subjectKeys(List.of(String.valueOf(releasedId)))
                .form(Map.of(InstanceOperations.TARGET_HOST.name(), String.valueOf(strangerHostId)))));
            assertThat(asked).as("step 5: refused").isInstanceOf(DomainRefusal.class);
            assertThat(((DomainRefusal) asked).shown().key()).as("step 5: in the page's words")
                .isEqualTo("migrate_releases_stay");
            Throwable moved = catchThrowable(() -> new InstanceMigrations().migrateTo(releasedId, strangerHostId));
            assertThat(moved).as("step 5: at the authority too").isInstanceOf(Violations.class);
            assertThat(((Violations) moved).all().getFirst().message().key()).isEqualTo("migrate_releases_stay");
        } finally {
            HardDeletes.byId(instances, releasedId);
        }
    }

    /**
     * An ineligible destination is listed with the AUTHORITY'S OWN refusal beside it and
     * carries no submit button -- never a silent omission and never a button that can
     * only fail.
     */
    @Test
    void anIneligibleHostIsNamedWithItsRefusalAndOffersNoButton() throws Exception {
        HttpResponse<String> page = adminGet(migrateUrl());
        String body = page.body();

        // 1. The un-admitted host is present, by name.
        assertThat(body).as("step 1: the enrolled host is listed")
            .contains("migrate-stranger");
        assertThat(body).as("step 1: as an explicit target row")
            .contains("data-migrate-target=\"" + strangerHostId + "\"");

        // 2. With the refusal text rendered, not swallowed.
        assertThat(body)
            .withFailMessage("step 2: the host is listed without the named reason it"
                + " cannot receive the workload")
            .contains("data-migrate-refusal");

        // 3. And the survey agrees with what rendered: the same host, ineligible, with
        //    a refusal the page could resolve.
        InstanceMigrations.Destination stranger = new InstanceMigrations()
            .destinationsFor(instanceId).stream()
            .filter(candidate -> candidate.serverId() == strangerHostId)
            .findFirst().orElseThrow();
        assertThat(stranger.eligible()).as("step 3: an un-admitted host is not eligible")
            .isFalse();
        assertThat(stranger.refusal()).as("step 3: and carries a refusal at all").isNotNull();
        assertThat(stranger.refusal().key())
            .withFailMessage("step 3: the survey must carry the ADMISSION authority's own"
                + " refusal for an un-admitted host, never a generic ineligible (found"
                + " '%s')", stranger.refusal().key())
            .isEqualTo("host_not_admitted");

        // 4. The UNADDRESSABLE host (SSH mode, no pinned key): client construction
        //    fails closed, and pre-fix (2026-08-12, found by the full suite over
        //    another class's fixture host) the survey let that throw ESCAPE -- one
        //    unpinnable host in the estate 500ed the whole migrate page.
        assertThat(page.statusCode())
            .withFailMessage("step 4: one unpinnable host must not take the migrate"
                + " page down (HTTP %s)", page.statusCode())
            .isEqualTo(200);
        assertThat(body)
            .as("step 4: the unpinnable host is listed as an explicit target row,"
                + " not silently omitted")
            .contains("data-migrate-target=\"" + unpinnedHostId + "\"");

        // 5. And the survey answers for it with the placement authority's OWN named refusal. The kind-on-host verdict
        //    (InstancePlacement.kindRefusalOn) is asked FIRST, as migrateTo asks it, so a host that is not admitted is
        //    named for that before any client is constructed for it -- the throw that once escaped is never reached.
        InstanceMigrations.Destination unpinned = new InstanceMigrations()
            .destinationsFor(instanceId).stream()
            .filter(candidate -> candidate.serverId() == unpinnedHostId)
            .findFirst().orElseThrow();
        assertThat(unpinned.eligible())
            .as("step 5: an unaddressable host is not eligible").isFalse();
        assertThat(unpinned.refusal().key())
            .as("step 5: named by the placement gate, never a generic no and never a 500")
            .isEqualTo("host_not_admitted");
    }

    /**
     * A protected in-flight status blocks the move with a STATED reason rather than a
     * vanished control -- and the vocabulary is the guard's own, never a second list.
     */
    @Test
    void aProtectedStatusBlocksTheMoveWithAStatedReason() throws Exception {
        var instances = Models.get(InstanceModel.class);
        Row row = instances.findById(instanceId);
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CAPTURING);
        instances.save(row);
        try {
            // 1. The page still renders (a hidden page explains nothing).
            HttpResponse<String> page = adminGet(migrateUrl());
            assertThat(page.statusCode()).as("step 1: the page still renders").isEqualTo(200);

            // 2. And says which status holds the record.
            assertThat(page.body())
                .withFailMessage("step 2: a capture holds the record and the page says"
                    + " nothing about it")
                .contains("data-migrate-blocked");

            // 3. The model's shared vocabulary is what decided that.
            assertThat(InstanceModel.isOperable(instances.findById(instanceId)))
                .as("step 3: the shared protected-status vocabulary answers").isFalse();
        } finally {
            Row restored = instances.findById(instanceId);
            restored.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
            instances.save(restored);
        }
        assertThat(adminGet(migrateUrl()).body())
            .as("positive anchor: an operable instance renders no blocked banner")
            .doesNotContain("data-migrate-blocked");
    }

    /**
     * A refused submit redraws its form NAMING the refusal, never a success redirect -- and
     * the two refusals it can meet (the same host, an ineligible other host) are told
     * apart by the key each carries, not by a status code both shapes share.
     */
    @Test
    void arefusedSubmitSurfacesTheRefusalInsteadOfASuccessToast() throws Exception {
        int localHost = HostModel.localHostId();

        // 1. The host the workload ALREADY runs on: the migrate operation refuses it by its own name, answered on
        //    the invoke lane as a refusal (never a success redirect), naming why.
        HttpResponse<String> sameHost = invokeMigrate(localHost);
        assertThat(sameHost.statusCode())
            .withFailMessage("step 1: the refused move must answer as a refusal, never a success (HTTP %s)",
                sameHost.statusCode())
            .isEqualTo(422);
        assertRedrawnMigrateForm(sameHost, "step 1");
        assertThat(sameHost.body()).as("step 1: the answer NAMES the refusal by its own key")
            .contains(refusalText("migrate_same_host", "migrate-subject"));

        // 2. A DIFFERENT host, one the survey already called ineligible: the record must
        //    not move. Submitting the current host could never prove that -- "did not
        //    move" is true there even on a silent success.
        assertThat(new InstanceMigrations().destinationsFor(instanceId).stream()
                .anyMatch(candidate -> candidate.serverId() == strangerHostId
                    && !candidate.eligible()))
            .as("step 2: the stranger host is a genuine OTHER destination, and ineligible")
            .isTrue();
        HttpResponse<String> other = invokeMigrate(strangerHostId);
        assertThat(other.statusCode()).as("step 2: also refused").isEqualTo(422);
        assertRedrawnMigrateForm(other, "step 2");
        assertThat(other.body()).as("step 2: and named as the ADMISSION refusal, so the operator learns what to fix")
            .contains(refusalText("host_not_admitted", "migrate-stranger"))
            .doesNotContain(refusalText("migrate_same_host", "migrate-subject"));

        // 3. THE STATE: the record still names the host it started on -- a move onto the
        //    stranger would have written its id here.
        Row after = Models.get(InstanceModel.class).findById(instanceId);
        assertThat(HostModel.canonicalHostId(after.get(InstanceModel.HOST_ID)))
            .withFailMessage("step 3: a refused migration moved the record onto the"
                + " ineligible host anyway")
            .isEqualTo(localHost);
        assertThat((Object) after.get(InstanceModel.MIGRATE_TARGET_ID))
            .withFailMessage("step 3: a refused migration left a migration window open")
            .isNull();
        assertThat((String) after.get(InstanceModel.STATUS))
            .withFailMessage("step 3: a refused migration left the record mid-flight")
            .isEqualTo(InstanceModel.STATUS_STOPPED);
    }

    /**
     * THE ADMIN-ONLY GATE. A delegated tenant holding {@code manage} on this very
     * instance sees the record on /manage and can act on it -- and gets no migrate
     * affordance and no migrate ROUTE at all.
     *
     * The counterfactual is structural: put {@code instance_open_migrate} or {@code migrate_instance} in
     * {@link InstanceParts#manage()}'s actions (or {@code InstanceMigratePage} in its
     * tabs) and assertions 3 and 4 fail immediately.
     */
    @Test
    void aDelegatedTenantHasNoMigrateAffordanceAndNoMigrateRoute() throws Exception {
        // 1. The tenant genuinely reaches this instance -- without this the rest would
        //    be vacuous (an absent surface trivially offers no migrate control).
        HttpResponse<String> manageList = httpGet("/manage/instances", tenantSession);
        assertThat(manageList.statusCode()).as("step 1: the tenant reaches /manage")
            .isEqualTo(200);
        assertThat(manageList.body())
            .as("step 1: and sees the instance they hold manage on")
            .contains("migrate-subject");

        // 2. The delegated entry declares its actions and tabs itself; migrate is among
        //    neither, by construction rather than by a second predicate.
        assertThat(InstanceParts.manage().actions().stream()
                .map(PanelAction::id).map(Object::toString))
            .withFailMessage("step 2: the /manage instance entry declares the migrate"
                + " action -- placement is an operator authority")
            .noneMatch(id -> id.contains("migrate"));
        assertThat(InstanceParts.manage().tabs().declared().stream().map(RecordTab::slug))
            .withFailMessage("step 2: the /manage instance entry declares the migrate tab")
            .doesNotContain(HohenheimSlugs.Tab.MIGRATE);

        // 3. Nothing on the tenant's own record page points at the migrate page.
        HttpResponse<String> record = httpGet("/manage/instances/" + instanceId, tenantSession);
        assertThat(record.statusCode()).as("step 3: the tenant's record page renders")
            .isEqualTo(200);
        assertThat(record.body())
            .withFailMessage("step 3: the tenant's instance page offers a migrate control")
            .doesNotContain("/page/migrate");

        // 4. And the route itself is absent for them, on BOTH methods -- hide AND
        //    enforce, so a hand-typed URL is not a wider door than the rendered page.
        assertThat(httpGet("/manage/instances/" + instanceId + "/page/migrate", tenantSession)
                .statusCode())
            .withFailMessage("step 4: the tenant can GET the migrate page")
            .isEqualTo(404);
        String invoke = CmsRoutes.invoke(HohenheimSlugs.MANAGE, HohenheimSlugs.INSTANCES,
            InstanceOperations.MIGRATE.id()).with(CmsEndpoints.SUBJECT_PARAM, String.valueOf(instanceId)).toUrl();
        assertThat(httpPostForm(invoke,
                "target_server_id=" + strangerHostId, tenantSession, tenantCsrf).statusCode())
            .withFailMessage("step 4: the tenant can POST a migration")
            .isEqualTo(404);

        // 5. The tenant is not merely locked out of everything: their own power action is
        //    still declared, so step 2's absence is the migrate decision, not an empty list.
        assertThat(InstanceParts.manage().actions().stream()
                .map(PanelAction::id).map(Object::toString))
            .as("step 5: positive anchor -- the delegated surface still offers power")
            .anyMatch(id -> id.contains("deploy_instance"));
    }

    /**
     * The layered enforcer, proven on its own: even with the surface gate removed the
     * AUTHORITY refuses a tenant-originated migration.
     *
     * AIDEV-NOTE: this is why the step-5 assertions are about the SURFACE and not about a
     * privilege escalation -- {@code InstanceMigrations.migrateTo} answers first for any
     * tenant-originated call. Naming that here keeps step 5 honest instead of letting it
     * read as the only thing standing between a tenant and a host move.
     */
    @Test
    void theAuthorityRefusesATenantOriginatedMigrationRegardlessOfTheSurface() {
        UserPrincipal tenant = new UserPrincipal(tenantId, "Migrate Tenant");

        // 1. The tenant drives migrateTo DIRECTLY, bypassing every surface this class
        //    tests: the authority refuses it by name.
        Throwable refused = catchThrowable(() -> TenantConduits.as(tenant,
            () -> new InstanceMigrations().migrateTo(instanceId, strangerHostId)));
        assertThat(refused)
            .withFailMessage("step 1: a tenant-originated migrateTo was not refused by"
                + " the authority -- the CMS gate would be the ONLY thing standing"
                + " between a delegate and a host move")
            .isInstanceOf(Violations.class);
        assertThat(((Violations) refused).all())
            .as("step 1: and the refusal is the operator-only one, not an incidental"
                + " failure that happens to look like a gate")
            .anyMatch(violation ->
                violation.message().key().equals("migrate_operator_only"));

        // 2. The record did not move.
        Row after = Models.get(InstanceModel.class).findById(instanceId);
        assertThat(HostModel.canonicalHostId(after.get(InstanceModel.HOST_ID)))
            .as("step 2: the refused call moved nothing")
            .isEqualTo(HostModel.localHostId());
    }

    // -- plumbing -----------------------------------------------------------------

    private static String migrateUrl() {
        return "/admin/instances/" + instanceId + "/page/migrate";
    }

    /**
     * A refused submit redraws the migrate form it came from, still carrying its tab and the chosen destination, so a
     * bare error page fails here.
     */
    private static void assertRedrawnMigrateForm(HttpResponse<String> response, String step) {
        assertThat(response.body()).as(step + ": the migrate form is redrawn, still on its tab")
            .contains("name=\"" + CmsEndpoints.TAB_PARAM.getName() + "\"")
            .contains("value=\"" + HohenheimSlugs.Tab.MIGRATE + "\"")
            .contains("name=\"" + InstanceOperations.TARGET_HOST.name() + "\"");
    }

    /** @return a refusal key's shipped English text for this name, as the page escapes it */
    private static String refusalText(String key, String name) {
        return HtmlEscape.text(HohenheimMicrocopy.VIOLATIONS.of(key).withArg("name", name)
            .resolve(LocaleChain.ofTags("en"), new ShippedCatalogs()));
    }

    /** The no-script submit of the migrate tab's form for one destination: the operation's invoke with the tab. */
    private HttpResponse<String> invokeMigrate(int target) throws Exception {
        String path = CmsRoutes.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES,
                InstanceOperations.MIGRATE.id())
            .with(CmsEndpoints.SUBJECT_PARAM, String.valueOf(instanceId)).toUrl();
        return adminPostForm(path, ApiSupport.form(CmsEndpoints.TAB_PARAM.getName(), HohenheimSlugs.Tab.MIGRATE,
            InstanceOperations.TARGET_HOST.name(), String.valueOf(target),
            CmsEndpoints.INVOCATION_PARAM.getName(), UUID.randomUUID().toString(),
            CmsConfirmation.FIELD, CmsConfirmation.PLAIN_PROOF));
    }
}
