package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.InstanceKindInfo;
import be.elevenways.hohenheim.instance.InstanceKindRegistry;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelEntry;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The admin UI's surface contract, over HTTP: the fleet list shows every kind but
 * release with a "Managed by" column, tab sets follow the kind, generated rows are
 * read-only, the runtime-image catalog refuses edits to code-owned rows, volumes
 * declare through their funnel, and the Expose action prefills the site create form.
 */
class AdminUiSurfaceTest extends HohenheimTestBase {

    private static Integer workspaceId;
    private static Integer applicationId;
    private static Integer dockerId;
    private static Integer generatedDbInstanceId;
    private static Integer releaseId;
    private static Integer databaseId;

    @BeforeAll
    static void seedFleet() {
        workspaceId = instance("ui-surface-workspace", "hohenheim:workspace");
        applicationId = instance("ui-surface-app", "hohenheim:application");
        dockerId = instance("ui-surface-docker", "hohenheim:docker_container");

        // A generated database engine container, written the way its owning tier
        // writes it (inside the GeneratedRows attribution scope).
        var databases = Models.get(DatabaseModel.class);
        Row database = databases.find().where(DatabaseModel.NAME.eq("ui-surface-db")).first();
        if (database == null) {
            database = databases.createEmptyRow();
            database.set(DatabaseModel.NAME, "ui-surface-db");
            database.set(DatabaseModel.ENGINE, "postgres");
            database.set(DatabaseModel.DB_USER, "appuser");
            database.set(DatabaseModel.DB_PASSWORD, "s3cret");
            database.set(DatabaseModel.DB_NAME, "appdb");
            databases.save(database);
        }
        databaseId = database.get(DatabaseModel.ID);
        generatedDbInstanceId = generated("ui-surface-db-engine",
            "hohenheim:database_container", "database", databaseId);
        releaseId = generated("ui-surface-release-1",
            "hohenheim:release", "application", applicationId);
    }

    private static Integer instance(String name, String kind) {
        var instances = Models.get(InstanceModel.class);
        Row existing = instances.find().where(InstanceModel.NAME.eq(name)).first();
        if (existing != null) {
            return existing.get(InstanceModel.ID);
        }
        Row row = instances.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of()));
        // A kind that cannot run without a runtime image may not be written without one
        // (InstanceDeclarations); the seeded builtin is what the create form would pick.
        InstanceKindHandler handler = InstanceKinds.getHandler(kind);
        if (handler != null && handler.requiresRuntimeImage()) {
            row.set(InstanceModel.RUNTIME_IMAGE_ID, builtinRuntimeImageId());
        }
        instances.save(row);
        return row.get(InstanceModel.ID);
    }

    /** The seeded node-22 runtime image every workspace fixture here runs inside. */
    private static Integer builtinRuntimeImageId() {
        Row image = Models.get(RuntimeImageModel.class).find()
            .where(RuntimeImageModel.NAME.eq("node-22")).first();
        return image == null ? null : image.get(RuntimeImageModel.ID);
    }

    private static Integer generated(String name, String kind, String source, int ownerId) {
        var instances = Models.get(InstanceModel.class);
        Row existing = instances.find().where(InstanceModel.NAME.eq(name)).first();
        if (existing != null) {
            return existing.get(InstanceModel.ID);
        }
        var ownerModel = "database".equals(source) ? DatabaseModel.MODEL_ID : InstanceModel.MODEL_ID;
        OwnedInstances.inScopeUnchecked(source, ownerModel, ownerId, () -> {
            Row row = instances.createEmptyRow();
            row.set(InstanceModel.NAME, name);
            row.set(InstanceModel.KIND, kind);
            row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of()));
            instances.save(row);
        });
        return instances.find().where(InstanceModel.NAME.eq(name)).first()
            .get(InstanceModel.ID);
    }

    /**
     * The fleet list: every kind visible, generated rows carry their owner (linked),
     * release rows stay with their application's Deploys tab.
     */
    @Test
    void fleetListShowsEveryKindButReleaseWithManagedBy() throws Exception {
        // Filtered to this class's fixtures: the suite shares one database, so the
        // unfiltered page 1 is other classes' rows.
        String list = adminGet("/admin/instances?filter.name=ui-surface").body();

        assertThat(list).as("authored rows are listed")
            .contains("ui-surface-workspace", "ui-surface-app", "ui-surface-docker");
        assertThat(list).as("the generated database engine is listed too")
            .contains("ui-surface-db-engine");
        assertThat(list).as("release rows are deploy artifacts, not fleet entries")
            .doesNotContain("ui-surface-release-1");
        assertThat(list).as("the managed-by cell links the owning database record")
            .contains("/admin/databases/" + databaseId);
        assertThat(list).as("the relational host filter is offered")
            .contains("filter.server.name");
        assertThat(list).as("the Expose affordance leads to a prefilled site create")
            .contains("instance_id=" + applicationId);

        // The release row's own surface is its application's detail, and its direct
        // URL answers MISSING, never a half-broken page.
        assertThat(adminGet("/admin/instances/" + releaseId).statusCode()).isEqualTo(404);
    }

    /** Tab sets follow the kind: never a tab that cannot work for that record. */
    @Test
    void tabSetsFollowTheKind() throws Exception {
        String workspace = adminGet("/admin/instances/" + workspaceId + "/page/overview").body();
        assertThat(workspace).as("a workspace mounts volumes").contains("/page/volumes");
        assertThat(workspace).as("a workspace browses its files").contains("/page/files");
        assertThat(workspace).as("a workspace has no release history")
            .doesNotContain("/page/deployments");

        String application = adminGet("/admin/instances/" + applicationId + "/page/overview").body();
        assertThat(application).as("an application deploys releases").contains("/page/deployments");
        assertThat(application).as("an application mounts volumes").contains("/page/volumes");

        String docker = adminGet("/admin/instances/" + dockerId + "/page/overview").body();
        assertThat(docker).as("a raw container keeps its volumes as Hohenheim folders of its own")
            .contains("/page/volumes");
        assertThat(docker).as("a raw container has no release history")
            .doesNotContain("/page/deployments");
        assertThat(docker).as("docker attaches no disk, yet an administrator may give it a device of its server")
            .contains("/page/devices");
    }

    /**
     * FALSIFICATION x2: a generated row's edit lane and power verbs can only refuse, so
     * the surface never offers them -- and the direct POSTs are refused too.
     */
    @Test
    void generatedRowsAreReadOnlyEverywhere() throws Exception {
        // The detail form renders read-only (no optimistic-concurrency token = no form). The
        // field NAME rides every record page's hydration vars, so the INPUT is what is absent.
        String detail = adminGet("/admin/instances/" + generatedDbInstanceId).body();
        assertThat(detail).as("no editable form is offered on a generated row")
            .doesNotContain("name=\"cms__snapshot\"");

        // A forged direct update is refused, not silently accepted.
        HttpResponse<String> update = httpPostForm(
            "/admin/instances/" + generatedDbInstanceId,
            "name=hijacked-engine", sessionToken, csrfToken);
        assertThat(update.statusCode()).as("the update endpoint refuses").isEqualTo(403);
        assertThat(Models.get(InstanceModel.class).findById(generatedDbInstanceId)
            .get(InstanceModel.NAME)).isEqualTo("ui-surface-db-engine");

        // The power verb is not offered AND its invoke answers missing.
        HttpResponse<String> deploy = httpPostForm(
            "/admin/instances/invoke/hohenheim.deploy_instance?ids=" + generatedDbInstanceId,
            "", sessionToken, csrfToken);
        assertThat(deploy.statusCode())
            .as("an operation that does not apply to a generated row answers 404 on the one invoke route")
            .isEqualTo(404);
    }

    /** The runtime-image catalog: seeded truth reads, code-owned rows refuse edits. */
    @Test
    void runtimeImageCatalogIsHonestAboutOwnership() throws Exception {
        String list = adminGet("/admin/runtime-images").body();
        assertThat(list).as("the seeded catalog renders").contains("node-22", "debian-13");

        Row builtin = Models.get(RuntimeImageModel.class).find()
            .where(RuntimeImageModel.NAME.eq("node-22")).first();
        assertThat(builtin).isNotNull();

        // FALSIFICATION: editing a built-in reports refusal, never a save the next boot
        // silently reverts.
        HttpResponse<String> update = httpPostForm(
            "/admin/runtime-images/" + builtin.get(RuntimeImageModel.ID),
            "name=node-22&docker_image=evil/image", sessionToken, csrfToken);
        assertThat(update.statusCode()).isEqualTo(403);
        assertThat(Models.get(RuntimeImageModel.class)
            .findById(builtin.get(RuntimeImageModel.ID))
            .get(RuntimeImageModel.DOCKER_IMAGE)).isNotEqualTo("evil/image");

        // An operator-authored variant stays editable: the refusal above is ownership,
        // not a frozen resource.
        var images = Models.get(RuntimeImageModel.class);
        Row custom = images.find().where(RuntimeImageModel.NAME.eq("ui-surface-custom")).first();
        if (custom == null) {
            custom = images.createEmptyRow();
            custom.set(RuntimeImageModel.NAME, "ui-surface-custom");
            custom.set(RuntimeImageModel.DOCKER_IMAGE, "example/custom:1");
            custom.set(RuntimeImageModel.BUILTIN, false);
            custom.set(RuntimeImageModel.ENABLED, true);
            images.save(custom);
        }
        HttpResponse<String> customUpdate = adminPostEdit(
            "/admin/runtime-images/" + custom.get(RuntimeImageModel.ID),
            "name=ui-surface-custom&docker_image=example/custom:2&enabled=true");
        assertThat(customUpdate.statusCode()).isIn(302, 303);
        assertThat(images.findById(custom.get(RuntimeImageModel.ID))
            .get(RuntimeImageModel.DOCKER_IMAGE)).isEqualTo("example/custom:2");
    }

    /**
     * Volumes declare through the InstanceVolumes funnel (host path derived, quota in
     * MB stored as bytes) under the instance their create names, and the guards refuse by name:
     * FALSIFICATION for the frozen owner, the home-volume protection and the kind gate. The Volumes
     * tab is the volume list itself: the use against the limit as a bar, sizes in words, the row's
     * own edit and delete, and the create under this instance.
     */
    @Test
    void volumesDeclareThroughTheFunnelAndTheGuardsHold() throws Exception {
        // A declaration makes the volume's directory on its host before its row, so the host is the fake one.
        FakeHostVolumes.install();
        try {
            this.volumesDeclared();
        } finally {
            FakeHostVolumes.uninstall();
        }
    }

    private void volumesDeclared() throws Exception {
        // 1. Declare via the CMS form opened under the workspace: quota entered in MB, stored in bytes. The owner is
        //    the create's parent, so a posted instance_id (here the docker instance) is never written.
        HttpResponse<String> create = httpPostForm("/admin/instance-volumes/new?parent=" + workspaceId,
            "instance_id=" + dockerId + "&name=data&container_path=%2Fdata&size_limit_mb=100&"
                + PanelResourceCalls.createEnvelope(),
            sessionToken, csrfToken);
        assertThat(create.statusCode()).isIn(302, 303);
        assertThat(create.headers().firstValue("location").orElse(""))
            .as("step 1: a declared volume lands on its instance's Volumes tab")
            .contains("/admin/instances/" + workspaceId + "/page/volumes");
        Row declared = Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.INSTANCE_ID.eq(workspaceId))
            .where(InstanceVolumeModel.NAME.eq("data")).first();
        assertThat(declared).as("step 1: THE ASSERTION -- written under the parent, never the posted owner")
            .isNotNull();
        assertThat((Object) declared.get(InstanceVolumeModel.QUOTA_BYTES))
            .isEqualTo(100L * 1024 * 1024);
        assertThat(String.valueOf((Object) declared.get(InstanceVolumeModel.HOST_PATH)))
            .as("the host path is derived and stored as evidence")
            .contains("/volumes/" + workspaceId + "/data");
        Integer volumeId = declared.get(InstanceVolumeModel.ID);
        declared.set(InstanceVolumeModel.USED_BYTES, 25L * 1024 * 1024);
        Models.get(InstanceVolumeModel.class).save(declared);

        // 2. The Volumes tab is the volume list narrowed to the workspace: the use against the limit as a bar and in
        //    sizes, the host directory under the mount, the row's own delete, and the create under this instance.
        String tab = adminGet("/admin/instances/" + workspaceId + "/page/volumes").body();
        assertThat(tab).contains("/data")
            .as("step 2: the use is the usage bar with its sizes in words")
            .contains("hh-usage").contains("pl-usage-bar").contains("25 MB of 100 MB")
            .as("step 2: the host directory stands under the container path")
            .contains("/volumes/" + workspaceId + "/data")
            .as("step 2: the row offers its typed-confirm delete through the one invoke route")
            .contains(VolumeOperations.DESTROY.id().getPath())
            .as("step 2: the add opens the volume create form under this instance")
            .contains("/admin/instance-volumes/new?parent=" + workspaceId)
            .as("the tab's lead sentence stands in the shared record heading")
            .contains("data-cms-tab-lead")
            .contains("Each volume is a directory on the host")
            .as("step 2: no raw byte count as visible text")
            .doesNotContain(">104857600<");

        // 3. The volume's own form names its instance read-only: no editable owner to re-point the volume with.
        String form = adminGet(CmsRoutes.detail("admin", HohenheimSlugs.INSTANCE_VOLUMES, volumeId).toUrl()).body();
        assertThat(form).as("step 3: the owner is named").contains("ui-surface-workspace")
            .as("step 3: and never an editable picker or stepper").doesNotContain("name=\"instance_id\"")
            .doesNotContain("<zf-relation-field");

        // 4. The nav-hidden list says sizes, names the instance and words what was never measured.
        String list = adminGet("/admin/instance-volumes").body();
        assertThat(list).as("step 4: sizes in words").contains("100 MB").doesNotContain(">104857600<")
            .as("step 4: the owner by name").contains("ui-surface-workspace");

        // FALSIFICATION 1: the workspace home volume refuses its own destruction.
        InstanceVolumes.declare(workspaceId, "home", "/home/site", null, false);
        Row home = Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.INSTANCE_ID.eq(workspaceId))
            .where(InstanceVolumeModel.NAME.eq("home")).first();
        HttpResponse<String> destroyHome = httpPostForm(
            CmsRoutes.invoke("admin", HohenheimSlugs.INSTANCE_VOLUMES, VolumeOperations.DESTROY.id())
                .with(CmsEndpoints.SUBJECT_PARAM, String.valueOf(home.get(InstanceVolumeModel.ID))).toUrl(),
            confirmed("", "home"), sessionToken, csrfToken);
        assertThat(destroyHome.statusCode()).isIn(302, 303);
        assertThat(Models.get(InstanceVolumeModel.class)
            .findById(home.get(InstanceVolumeModel.ID)))
            .as("the home volume survives the refusal").isNotNull();

        // FALSIFICATION 2: a kind that mounts no volumes (a database engine's container) cannot be declared onto.
        HttpResponse<String> wrongKind = httpPostForm("/admin/instance-volumes/new?parent=" + generatedDbInstanceId,
            "instance_id=" + generatedDbInstanceId + "&name=data&container_path=%2Fdata&"
                + PanelResourceCalls.createEnvelope(),
            sessionToken, csrfToken);
        assertThat(wrongKind.statusCode()).isNotIn(302, 303);
        assertThat(Models.get(InstanceVolumeModel.class).find()
            .where(InstanceVolumeModel.INSTANCE_ID.eq(generatedDbInstanceId)).count()).isZero();

        // There is deliberately NO plain delete route for a volume declaration.
        assertThat(httpPostForm("/admin/instance-volumes/" + declared.get(InstanceVolumeModel.ID)
                + "/delete", "", sessionToken, csrfToken).statusCode())
            .as("the only removal is the typed-confirm destroy action")
            .isEqualTo(404);
    }

    /**
     * FALSIFICATION: the site form's instance pick is re-narrowed server-side -- a
     * hand-posted instance the picker never offers (a generated database engine
     * publishes no site-servable port) is refused, and the exposable control passes.
     */
    @Test
    void siteUpstreamPickIsNarrowedServerSide() throws Exception {
        HttpResponse<String> refused = httpPostForm("/admin/sites/new",
            "name=ui-surface-refused-site&upstream_kind=hohenheim%3Ainstance&instance_id="
                + generatedDbInstanceId + "&" + PanelResourceCalls.createEnvelope(),
            sessionToken, csrfToken);
        assertThat(refused.statusCode())
            .as("a database engine as an upstream must not create-redirect")
            .isNotIn(302, 303);
        assertThat(Models.get(SiteModel.class).find()
            .where(SiteModel.NAME.eq("ui-surface-refused-site"))
            .count()).isZero();

        HttpResponse<String> accepted = httpPostForm("/admin/sites/new",
            "name=ui-surface-exposed-site&upstream_kind=hohenheim%3Ainstance&instance_id="
                + applicationId + "&" + PanelResourceCalls.createEnvelope(),
            sessionToken, csrfToken);
        assertThat(accepted.statusCode())
            .as("the control: the application is exposable").isIn(302, 303);
        Row site = Models.get(SiteModel.class).find()
            .where(SiteModel.NAME.eq("ui-surface-exposed-site"))
            .first();
        assertThat(site).isNotNull();
        assertThat((Object) site.get(SiteModel.INSTANCE_ID))
            .isEqualTo(applicationId);
    }

    /**
     * The sites list keeps its verbs: the placed switch, the synthesized edit and the placed delete operation, in the
     * row menu that draws them when it opens.
     */
    @Test
    void sitesListOffersItsRowActions() throws Exception {
        String menu = openedRowMenu("/admin/sites", null);
        assertThat(menu).as("the site switch renders").containsAnyOf("hohenheim:enable_site", "hohenheim:disable_site");
        assertThat(menu).as("the delete operation renders").contains("data-action-id=\"hohenheim:delete_site\"");
    }

    /**
     * The install-state vocabulary is PINNED against its classifier: a sixth member fails
     * here until a human has decided whether it is worth a badge. The switch in
     * {@code InstanceModel.isNotableInstallState} has no enum to be exhaustive over, so
     * this equality IS the exhaustiveness.
     */
    @Test
    void everyInstallStateMemberIsClassified() {
        assertThat(InstanceModel.INSTALL_STATE.getValues().keySet())
            .as("the declared install-state vocabulary")
            .containsExactlyInAnyOrder(InstanceModel.INSTALL_NONE, InstanceModel.INSTALL_PENDING,
                InstanceModel.INSTALL_INSTALLING, InstanceModel.INSTALL_INSTALLED,
                InstanceModel.INSTALL_FAILED);

        assertThat(InstanceModel.isNotableInstallState(InstanceModel.INSTALL_NONE))
            .as("'no install step' is the majority and says nothing").isFalse();
        assertThat(InstanceModel.isNotableInstallState(null))
            .as("an absent column is the same absence").isFalse();

        for (String notable : List.of(InstanceModel.INSTALL_PENDING,
                InstanceModel.INSTALL_INSTALLING, InstanceModel.INSTALL_INSTALLED,
                InstanceModel.INSTALL_FAILED)) {
            assertThat(InstanceModel.isNotableInstallState(notable))
                .as("'" + notable + "' is a state an operator can act on").isTrue();
        }

        assertThat(InstanceModel.isNotableInstallState("wedged"))
            .as("an undeclared key is SHOWN: hiding what nobody classified is how a stuck"
                + " install becomes invisible")
            .isTrue();
    }

    /**
     * Steps 1-5: the install badge renders only where there IS an install lifecycle, on
     * BOTH surfaces that present one. Step 3 and 4 are the falsification.
     */
    @Test
    void installBadgeRendersOnlyWhereThereIsAnInstallLifecycle() throws Exception {
        var instances = Models.get(InstanceModel.class);
        Row workspace = instances.findById(workspaceId);

        // 1. The fixture is a template-less record, which is the overwhelming majority.
        assertThat((Object) workspace.get(InstanceModel.INSTALL_STATE))
            .as("step 1: the fixture declares no install step")
            .isEqualTo(InstanceModel.INSTALL_NONE);

        // 2. So neither the fleet list nor the record's state band spends a badge on it. Read off the RENDERED markup:
        //    the page's script payloads (the microcopy seed, the hydration state) carry every label the client may
        //    draw, "No install step" among them, which is no badge and would make every step here pass or fail for
        //    the wrong reason.
        assertThat(rendered(adminGet("/admin/instances?filter.name=ui-surface").body()))
            .as("step 2: no per-row 'no install step' badge")
            .doesNotContain("No install step");
        String quietOverview = rendered(adminGet("/admin/instances/" + workspaceId
            + "/page/overview").body());
        assertThat(quietOverview).as("step 2: nor one in the record's Details card")
            .doesNotContain("No install step");
        assertThat(quietOverview)
            .as("step 2: the card itself still renders the states that DO say something")
            .containsPattern("data-filter-scope=\"app_overview\"[^>]*>Details</pb-microcopy>")
            .contains("<pl-badge");

        try {
            // 3. FALSIFICATION: a pending install is a state an operator acts on, and it
            //    reads on both surfaces.
            workspace.set(InstanceModel.INSTALL_STATE, InstanceModel.INSTALL_PENDING);
            instances.save(workspace);
            assertThat(rendered(adminGet("/admin/instances?filter.name=ui-surface-workspace").body()))
                .as("step 3: a pending install still reads under the status pill")
                .contains("Install pending");
            assertThat(rendered(adminGet("/admin/instances/" + workspaceId + "/page/overview").body()))
                .as("step 3: and in the Details card")
                .contains("Install pending");

            // 4. FALSIFICATION 2: a failed install is never quietly dropped.
            workspace.set(InstanceModel.INSTALL_STATE, InstanceModel.INSTALL_FAILED);
            instances.save(workspace);
            assertThat(rendered(adminGet("/admin/instances/" + workspaceId + "/page/overview").body()))
                .as("step 4: a failed install keeps its own wording")
                .contains("Install failed");
        } finally {
            workspace.set(InstanceModel.INSTALL_STATE, InstanceModel.INSTALL_NONE);
            instances.save(workspace);
        }

        // 5. Back to the majority case, and the list is quiet again.
        assertThat(rendered(adminGet("/admin/instances?filter.name=ui-surface").body()))
            .as("step 5: the badge leaves with the lifecycle")
            .doesNotContain("No install step");
    }

    /**
     * Steps 1-4: Deploy is offered per KIND DECLARATION, never per kind name, and an
     * unrecognised kind fails closed. Steps 3 and 4 are the falsification.
     */
    @Test
    void deployIsOfferedOnlyForKindsAPersonMayPower() throws Exception {
        // 1. Every registered kind answers from its own generatedOnly() declaration.
        List<String> deployable = new ArrayList<>();
        for (InstanceKindInfo entry : InstanceKindRegistry.registry()) {
            Identifier id = InstanceKindRegistry.registry().idOf(entry);
            if (id == null) {
                continue;
            }
            InstanceKindHandler handler = InstanceKinds.getHandler(id.toString());
            boolean expected = handler != null && !handler.generatedOnly();
            assertThat(InstanceKinds.isUserDeployable(id.toString()))
                .as("step 1: " + id + " is deployable exactly when it is not owner-managed")
                .isEqualTo(expected);
            if (expected) {
                deployable.add(id.toString());
            }
        }

        // 2. And that is the SAME declaration the create form's kind offer reads, so what
        //    a person may author and what a person may power cannot drift apart.
        List<String> authorable = new ArrayList<>();
        for (FieldOption<String> option : InstanceKinds.authorableOptions()) {
            authorable.add(option.value());
        }
        assertThat(deployable)
            .as("step 2: deployable kinds are exactly the authorable ones")
            .containsExactlyInAnyOrderElementsOf(authorable);

        // 3. FALSIFICATION: a kind with no handler has no driver to deploy through, so
        //    the affordance is NOT offered -- fail closed, never a button that can only
        //    refuse.
        assertThat(InstanceKinds.isUserDeployable("hohenheim:not_a_registered_kind"))
            .as("step 3: an unknown kind is not deployable").isFalse();
        assertThat(InstanceKinds.isUserDeployable(null))
            .as("step 3: neither is an absent one").isFalse();

        // 4. On the surface itself, narrowed to one row each: the authored workspace
        //    offers Deploy, the generated database engine does not.
        assertThat(adminGet("/admin/instances?filter.name=ui-surface-workspace").body())
            .as("step 4: the control -- an authored workspace offers Deploy")
            .contains("deploy_instance");
        String engine = adminGet("/admin/instances?filter.name=ui-surface-db-engine").body();
        assertThat(engine).as("step 4: the engine row is the one listed")
            .contains("ui-surface-db-engine");
        assertThat(engine)
            .as("step 4: an owner-managed kind is never offered Deploy")
            .doesNotContain("deploy_instance");
    }

    /**
     * The list toolbar's ONE quiet overflow carries the sibling catalogs, and the title
     * bar carries none of them.
     *
     * Steps 1-3 are the contract, step 4 the falsification: the demoted peers used to be
     * header link buttons in the title bar, and the whole point of declaring them as
     * related pages is that no such button can come back.
     */
    @Test
    void siblingCatalogsRideTheRelatedPagesMenu() throws Exception {
        // 1. The toolbar renders exactly one overflow. The marker is the ELEMENT, not the
        //    token: the trigger inside it carries data-cms-header-overflow, so a bare
        //    substring counts two.
        String list = adminGet("/admin/instances").body();
        assertThat(countOf(list, OVERFLOW_MENU))
            .as("step 1: the list toolbar renders its one overflow, and only one")
            .isEqualTo(1);

        // 2. Opening it is the only way to read it: the menu's content is rendered
        //    client-side into the portal, so the served HTML holds an empty element.
        assertThat(relatedItems("/admin/instances"))
            .as("step 2: every demoted catalog is offered as a related page")
            .contains("/admin/storages", "/admin/instance-quotas",
                "/admin/game-domains", "/admin/builds", "/admin/releases");

        // 3. And the sites list makes the same promise over its own two siblings.
        assertThat(relatedItems("/admin/sites"))
            .as("step 3: both of the site tier's catalogs are related pages")
            .contains("/admin/auth-providers", "/admin/previews");

        // 4. FALSIFICATION: the header-action ids the old hack minted are gone. If one
        //    came back it would render as a button beside Create, which is the shape
        //    RelatedPage exists to stop.
        assertThat(list).as("step 4: no sibling link rides a header action any more")
            .doesNotContain("backup_targets_link", "instance_quotas_link",
                "game_domains_link", "builds_link", "releases_link");
        assertThat(adminGet("/admin/sites").body())
            .as("step 4: nor on the site tier")
            .doesNotContain("auth_providers_link", "previews_link");
    }

    /**
     * FALSIFICATION of the /manage half: a delegated resource inherits its operator
     * parent's declarations, and an ADMIN peer slug is not registered in the tenant
     * panel at all -- so the tenant list must declare none. ManagePanel's own
     * registration walk would refuse a leftover at boot, which is why reaching this
     * assertion at all is half the proof.
     */
    @Test
    void theTenantPanelDeclaresNoRelatedPages() {
        Panel admin = PanelRegistry.getBySlug("admin");
        Panel manage = PanelRegistry.getBySlug("manage");
        assertThat(admin).isNotNull();
        assertThat(manage).isNotNull();

        PanelEntry operatorList = admin.entryBySlug("instances");
        PanelEntry tenantList = manage.entryBySlug("instances");
        assertThat(operatorList).isInstanceOf(PanelResource.class);
        assertThat(tenantList).isInstanceOf(PanelResource.class);

        assertThat(((PanelResource<?>) operatorList).relatedPages())
            .as("the operator list names its demoted catalogs").isNotEmpty();
        assertThat(((PanelResource<?>) tenantList).relatedPages())
            .as("the tenant list names none of them").isEmpty();
        assertThat(((PanelResource<?>) manage.entryBySlug("sites")).relatedPages())
            .as("nor does the tenant site list").isEmpty();
    }

    /**
     * The record tab strip stops at the everyday destinations; housekeeping tabs live in
     * the "More" menu. Step 3 is the falsification.
     */
    @Test
    void theTabStripFoldsHousekeepingIntoMore() throws Exception {
        String page = adminGet("/admin/instances/" + workspaceId + "/page/overview").body();

        // AIDEV-NOTE: the split is positional because the menu's items are PORTALLED to
        // the end of the document (he-bottom) while the strip's anchors stay in place.
        // The load-bearing half is therefore what is NOT in the strip window.
        int more = page.indexOf("pl-nav-more");
        assertThat(more).as("step 1: the strip renders its More disclosure").isGreaterThan(-1);
        String strip = page.substring(page.indexOf("cms-record-tabs"), more);
        String menu = page.substring(more);

        // 2. What an operator opens daily stays on the strip: the daily app tabs.
        assertThat(strip).as("step 2: the front door, the console, the files, the metrics and the backups"
                + " stay visible")
            .contains("/page/overview", "/page/console", "/page/files", "/page/stats", "/page/backups");

        // 3. FALSIFICATION: the housekeeping tabs are NOT on the strip -- they are in the
        //    menu. Before the declaration they filled the strip in declaration order and
        //    pushed Files and Stats out of it.
        for (String slug : List.of("volumes", "provisioning", "databases")) {
            assertThat(strip).as("step 3: " + slug + " is not an everyday tab")
                .doesNotContain("/page/" + slug);
            assertThat(menu).as("step 3: " + slug + " is reachable in the More menu")
                .contains("/page/" + slug);
        }
    }

    /**
     * The record action band: the first-declared verb leads, at most three verbs sit
     * inline, and a destructive one never does. Step 3 is the falsification.
     */
    @Test
    void destructiveRecordActionsAreNeverInline() throws Exception {
        String overview = "/admin/instances/" + workspaceId + "/page/overview";
        String page = adminGet(overview).body();

        int band = page.indexOf("data-cms-record-actions");
        assertThat(band).as("step 1: the record renders its action band").isGreaterThan(-1);
        int menu = page.indexOf("cms-record-actions-overflow", band);
        assertThat(menu).as("step 1: and its one overflow").isGreaterThan(band);

        String inline = page.substring(band, menu);
        // The menu draws its items when a person opens it: the served page holds its button alone.
        String overflow = openedRecordMenu(overview);

        // 2. Deploy is the FIRST placed operation actions() declares, and the band keeps
        //    declaration order, so it leads without any style saying so -- which is why
        //    it no longer declares ActionStyle.PRIMARY (that only made it render filled,
        //    on every list row, next to the red Delete). The band never grows past its
        //    cap however many actions the resource declares.
        assertThat(inline).as("step 2: the leading verb is inline")
            .contains("deploy_instance");
        int secondAction = inline.indexOf("data-action-id=",
            inline.indexOf("data-action-id=") + 1);
        assertThat(inline.indexOf("deploy_instance"))
            .as("step 2: and it is the FIRST one, on declaration order alone")
            .isLessThan(secondAction < 0 ? inline.length() : secondAction);
        assertThat(countOf(inline, "data-action-id="))
            .as("step 2: at most three verbs sit inline")
            .isLessThanOrEqualTo(3);

        // 3. FALSIFICATION: destroying an instance and its data is declared destructive,
        //    so it can never buy an inline slot -- it is in the menu's destructive tail.
        assertThat(inline).as("step 3: the irreversible verb is not inline")
            .doesNotContain("destroy_instance_data");
        assertThat(overflow).as("step 3: it is in the menu")
            .contains("destroy_instance_data");

        // 4. And the housekeeping verbs that opted out are there with it.
        assertThat(inline).as("step 4: housekeeping opted out of the inline band")
            .doesNotContain("snapshot_instance", "back_up_instance_now", "expose_instance");
        assertThat(overflow).as("step 4: and is reachable in the menu")
            .contains("snapshot_instance", "back_up_instance_now");
    }

    /** The list toolbar's one overflow MENU (the trigger's data attribute is not it). */
    private static final String OVERFLOW_MENU = "<pl-dropdown-menu class=\"cms-header-overflow\"";

    /**
     * Where that menu's content actually lives once it opens: the shell's portal.
     *
     * AIDEV-NOTE: :visible is load-bearing. Every dropdown on the page portals its
     * popup into he-bottom whether open or not (the user menu's is there too), so an
     * unqualified selector waits on the first CLOSED one and times out.
     */
    private static final String OVERFLOW_POPUP =
        "he-bottom .pl-dropdown-menu-content__popup:visible";

    /**
     * The hrefs the list toolbar's overflow offers under its "Related pages" label.
     *
     * AIDEV-NOTE: this drives the browser rather than reading the served HTML because
     * the menu's content is rendered CLIENT-side into the he-bottom portal -- the
     * pl-dropdown-menu-content the server sends is empty, so any substring assertion
     * over the response would have matched the command palette's peer index instead and
     * passed with the menu itself broken.
     */
    private List<String> relatedItems(String listPath) {
        navigateToApp(listPath);
        waitForHydration();
        page.click("[data-cms-header-overflow]");
        page.waitForSelector(OVERFLOW_POPUP + " a[href]");
        List<String> hrefs = new ArrayList<>();
        var links = page.locator(OVERFLOW_POPUP + " a[href]");
        for (int index = 0; index < links.count(); index++) {
            hrefs.add(links.nth(index).getAttribute("href"));
        }
        return hrefs;
    }

    private static int countOf(String haystack, String needle) {
        int count = 0;
        int at = haystack.indexOf(needle);
        while (at > -1) {
            count++;
            at = haystack.indexOf(needle, at + needle.length());
        }
        return count;
    }

    /** The Expose action's target: the site create form arrives prefilled. */
    @Test
    void exposePrefillsTheSiteCreateForm() throws Exception {
        String form = adminGet("/admin/sites/new?upstream_kind=hohenheim%3Ainstance"
            + "&instance_id=" + applicationId).body();
        assertThat(form)
            .as("the instance upstream's settings sub-form renders server-side, which"
                + " only happens when the prefilled card is the selection")
            .contains("name=\"settings.port\"");
        assertThat(form).as("the instance pick is present for the prefilled id")
            .contains("name=\"instance_id\"");
    }
}
