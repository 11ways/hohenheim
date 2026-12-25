package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceVariableLine;
import be.elevenways.hohenheim.instance.InstanceVariableOperations;
import be.elevenways.hohenheim.model.EnvironmentModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TabPresses;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.conduit.ConduitAttributes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.test.support.EndpointConduit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An app's Variables tab on both panels, over its own rows and the names its settings hold: a plain value shown, a
 * secret, an unknown kind and a setting withheld before any render state, never another app's or an environment's
 * value; a holder of config sets, replaces and removes from it, a viewer reads it alone.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
class InstanceVariablesSectionTest extends HohenheimTestBase {

    private static final String PREFIX = "variables-section-";
    private static final String SECRET_PLAINTEXT = "never-rendered-secret";
    private static final String UNKNOWN_PLAINTEXT = "never-rendered-unknown";

    private static final String SETTING_PLAINTEXT = "never-rendered-setting";

    private static int ownInstance;
    private static int foreignInstance;
    private static UserPrincipal viewer;

    @BeforeAll
    static void seed() {
        ownInstance = instance(PREFIX + "own");
        foreignInstance = instance(PREFIX + "foreign");
        variable(ownInstance, null, "ZZ_PLAIN", InstanceVariableModel.KIND_PLAIN, "visible-config");
        variable(ownInstance, null, "AA_SECRET", InstanceVariableModel.KIND_SECRET, SECRET_PLAINTEXT);
        int unknown = variable(ownInstance, null, "MM_UNKNOWN", InstanceVariableModel.KIND_PLAIN, UNKNOWN_PLAINTEXT);
        // A kind no reader knows, written past the model's own vocabulary as a legacy row would carry it.
        Models.get(InstanceVariableModel.class).find().where(InstanceVariableModel.ID.eq(unknown))
            .assign(InstanceVariableModel.KIND, "legacy_kind").updateAll();
        variable(foreignInstance, null, "FOREIGN_KEY", InstanceVariableModel.KIND_PLAIN, "foreign-value");
        variable(null, environment(), "ENVIRONMENT_KEY", InstanceVariableModel.KIND_PLAIN, "environment-value");

        UUID viewerId = ApiSupport.user(PREFIX + "viewer@hohenheim.local", "Variables Viewer");
        RecordGrants.grant(GrantSubjectType.USER, viewerId, InstanceModel.MODEL_ID, ownInstance,
            HohenheimCapabilities.VIEW, true);
        viewer = new UserPrincipal(viewerId, "Variables Viewer");
    }

    @Test
    void anAppsVariablesTabListsThemAndSetsReplacesAndRemovesThem() {
        AccessContext admin = AccessContext.of(conduit(HohenheimSlugs.ADMIN, operator(), null));
        AccessContext delegate = AccessContext.of(conduit(HohenheimSlugs.MANAGE, viewer, null));

        // 1. The operator's tab: the app's own three by name, then the names its settings hold in the same order, a
        //    variable before the setting of its name, which says that it does not count; never the other app's.
        List<InstanceVariableLine> lines = TabPresses.lines(HohenheimSlugs.ADMIN, ownInstance, admin);
        assertThat(lines).as("step 1: the app's own and its settings' names").extracting(InstanceVariableLine::at)
            .containsExactly("variable:AA_SECRET", "variable:MM_UNKNOWN", "setting:SETTING_ONLY", "variable:ZZ_PLAIN",
                "setting:ZZ_PLAIN");
        assertThat(lines).as("step 1: the setting a variable overrides").filteredOn(InstanceVariableLine::overridden)
            .extracting(InstanceVariableLine::at).containsExactly("setting:ZZ_PLAIN");
        assertThat(lines).as("step 1: only the plain value is shown").extracting(InstanceVariableLine::value)
            .containsExactly(null, null, null, "visible-config", null);
        assertThat(lines).as("step 1: a setting is changed in the settings").allSatisfy(line -> {
            assertThat(line.settings() != null).isEqualTo(line.at().startsWith("setting:"));
            assertThat(line.change() == null).isEqualTo(line.at().startsWith("setting:"));
            assertThat(line.remove() == null).isEqualTo(line.at().startsWith("setting:"));
        });

        assertThat(TabPresses.variables(HohenheimSlugs.ADMIN, ownInstance, admin).get("deploys"))
            .as("step 1: a container of an image has no Deploy, its change waits for the next start").isEqualTo(false);

        // 2. No withheld text reaches the render state anywhere.
        assertThat(String.valueOf(TabPresses.variables(HohenheimSlugs.ADMIN, ownInstance, admin)))
            .as("step 2: no withheld text").doesNotContain(SECRET_PLAINTEXT, UNKNOWN_PLAINTEXT, SETTING_PLAINTEXT);

        // 3. A VIEW delegate on /manage reads the same variables, no name of the settings and no button.
        Map<String, Object> viewed = TabPresses.variables(HohenheimSlugs.MANAGE, ownInstance, delegate);
        assertThat(TabPresses.lines(HohenheimSlugs.MANAGE, ownInstance, delegate)).as("step 3: the variables alone")
            .allSatisfy(line -> assertThat(line.change() == null && line.remove() == null).isTrue())
            .extracting(InstanceVariableLine::at)
            .containsExactly("variable:AA_SECRET", "variable:MM_UNKNOWN", "variable:ZZ_PLAIN");
        assertThat(viewed.get("set")).as("step 3: nor the heading's button").isNull();
        assertThat(String.valueOf(viewed)).as("step 3: no withheld text on /manage either")
            .doesNotContain(SECRET_PLAINTEXT, UNKNOWN_PLAINTEXT, SETTING_PLAINTEXT);

        // 4. Posted anyway, the delegate's set writes nothing.
        assertThat(PanelResourceCalls.invokeOnTab(HohenheimSlugs.MANAGE, HohenheimSlugs.INSTANCES, ownInstance,
            HohenheimSlugs.Tab.VARIABLES, InstanceVariableOperations.SET_VARIABLE.id(),
            Map.of("key", "AA_SECRET", "kind", "secret", "secret_value", "typed-by-a-viewer"),
            CmsConfirmation.PLAIN_PROOF, delegate).status()).as("step 4: refused").isIn(403, 404);
        assertThat(stored("AA_SECRET", InstanceVariableModel.SECRET_VALUE)).as("step 4: unchanged")
            .isEqualTo(SECRET_PLAINTEXT);

        // 5. The tenant scope is the instance's VIEW reach: never the foreign instance's or the environment's values.
        assertThat(TenantScopes.INSTANCE_VARIABLES.criteria(delegate)).as("step 5: the tenant scope narrows")
            .isNotNull();
        List<String> reachable = Models.get(InstanceVariableModel.class).find()
            .where(TenantScopes.INSTANCE_VARIABLES.criteria(delegate))
            .all().stream().map(row -> String.valueOf((Object) row.get(InstanceVariableModel.KEY))).toList();
        assertThat(reachable).as("step 5: only the viewable instance's values")
            .containsExactlyInAnyOrder("AA_SECRET", "MM_UNKNOWN", "ZZ_PLAIN");

        // 6. The secret is replaced from its own line, which asks the value alone: another name posted with it is
        //    refused, writing nothing to either.
        assertThat(TabPresses.press(line("AA_SECRET", admin).change(), Map.of("key", "ZZ_PLAIN", "secret_value",
            "rotated-secret"), admin).status()).as("step 6: another name is refused").isEqualTo(422);
        assertThat(stored("AA_SECRET", InstanceVariableModel.SECRET_VALUE)).as("step 6: not replaced yet")
            .isEqualTo(SECRET_PLAINTEXT);
        assertThat(TabPresses.press(line("AA_SECRET", admin).change(), Map.of("secret_value", "rotated-secret"),
            admin).status()).as("step 6: replaced").isEqualTo(200);
        assertThat(stored("AA_SECRET", InstanceVariableModel.SECRET_VALUE)).as("step 6: the new one is stored")
            .isEqualTo("rotated-secret");
        assertThat(stored("ZZ_PLAIN", InstanceVariableModel.PLAIN_VALUE)).as("step 6: the other is untouched")
            .isEqualTo("visible-config");

        // 7. A plain one is changed from its line, and a new one of each kind set from the heading, each at its place
        //    in the alphabet whatever its case.
        TabPresses.press(line("ZZ_PLAIN", admin).change(), Map.of("kind", "plain", "plain_value", "changed-config"),
            admin);
        TabPresses.set(HohenheimSlugs.ADMIN, ownInstance, Map.of("key", "bb_new", "kind", "plain", "plain_value",
            "new-config"), admin);
        TabPresses.set(HohenheimSlugs.ADMIN, ownInstance, Map.of("key", "CC_KEY", "kind", "secret", "secret_value",
            "new-secret-value"), admin);
        assertThat(line("ZZ_PLAIN", admin).value()).as("step 7: changed").isEqualTo("changed-config");
        assertThat(line("bb_new", admin).value()).as("step 7: a new plain one").isEqualTo("new-config");
        assertThat(line("CC_KEY", admin).value()).as("step 7: a new secret, not shown").isNull();
        assertThat(stored("CC_KEY", InstanceVariableModel.SECRET_VALUE)).as("step 7: stored")
            .isEqualTo("new-secret-value");
        assertThat(TabPresses.lines(HohenheimSlugs.ADMIN, ownInstance, admin)).as("step 7: alphabetical")
            .extracting(InstanceVariableLine::key).containsExactly("AA_SECRET", "bb_new", "CC_KEY", "MM_UNKNOWN",
                "SETTING_ONLY", "ZZ_PLAIN", "ZZ_PLAIN");

        // 8. Refused, writing nothing: a plain value for a name that holds a secret, and a secret too short to mask.
        assertThat(TabPresses.set(HohenheimSlugs.ADMIN, ownInstance, Map.of("key", "AA_SECRET", "kind", "plain",
            "plain_value", "downgraded"), admin).status()).as("step 8: a secret never turns plain").isEqualTo(422);
        assertThat(TabPresses.press(line("AA_SECRET", admin).change(), Map.of("secret_value", "abc"), admin).status())
            .as("step 8: too short").isEqualTo(422);
        assertThat(TabPresses.press(line("AA_SECRET", admin).change(), Map.of("secret_value", ""), admin).status())
            .as("step 8: empty").isEqualTo(422);
        assertThat(stored("AA_SECRET", InstanceVariableModel.SECRET_VALUE)).as("step 8: unchanged")
            .isEqualTo("rotated-secret");

        //    A Replace drawn before its variable turned plain still stores the secret it asked, never an empty value.
        InstanceVariableLine drawn = line("CC_KEY", admin);
        TabPresses.press(drawn.remove(), Map.of(), admin);
        TabPresses.set(HohenheimSlugs.ADMIN, ownInstance, Map.of("key", "CC_KEY", "kind", "plain", "plain_value",
            "turned-plain"), admin);
        assertThat(TabPresses.press(drawn.change(), Map.of("secret_value", "typed-for-a-secret"), admin).status())
            .as("step 8: an earlier drawn Replace").isEqualTo(200);
        assertThat(stored("CC_KEY", InstanceVariableModel.SECRET_VALUE)).as("step 8: the typed secret is stored")
            .isEqualTo("typed-for-a-secret");

        // 9. Removed from its line, the setting of its name counts again.
        assertThat(TabPresses.press(line("ZZ_PLAIN", admin).remove(), Map.of(), admin).status()).as("step 9: removed")
            .isEqualTo(200);
        assertThat(TabPresses.lines(HohenheimSlugs.ADMIN, ownInstance, admin)).as("step 9: the setting counts again")
            .filteredOn(line -> line.key().equals("ZZ_PLAIN")).singleElement()
            .satisfies(line -> assertThat(line.overridden()).isFalse());

        // 10. Moved onto a Node.js that does not read its container's limit, the app is told its memory by Hohenheim: a
        //     line of its own, in words and offering nothing to press, beside a NODE_OPTIONS of the app's that says
        //     nothing of the heap and in place of none that does.
        Row noded = Models.get(InstanceModel.class).findById(ownInstance);
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(noded));
        settings.put("image", "hohenheim/node-16");
        settings.put("tag", "2");
        settings.put("memory_limit_mb", 1024);
        noded.set(InstanceModel.SETTINGS, settings);
        Models.get(InstanceModel.class).save(noded);
        TabPresses.set(HohenheimSlugs.ADMIN, ownInstance, Map.of("key", "NODE_OPTIONS", "kind", "plain", "plain_value",
            "--enable-source-maps"), admin);
        assertThat(TabPresses.lines(HohenheimSlugs.ADMIN, ownInstance, admin)).as("step 10: its own and what is given")
            .filteredOn(line -> line.key().equals("NODE_OPTIONS")).extracting(InstanceVariableLine::at)
            .containsExactly("variable:NODE_OPTIONS", "given:NODE_OPTIONS");
        assertThat(TabPresses.lines(HohenheimSlugs.MANAGE, ownInstance, delegate)).as("step 10: ASSERTED, in words")
            .filteredOn(line -> line.at().equals("given:NODE_OPTIONS")).singleElement().satisfies(line -> {
                assertThat(line.value()).isEqualTo("--max-old-space-size=704");
                assertThat(line.given()).contains("704 MB").contains("1 GB").contains("next restart");
                assertThat(line.change() == null && line.remove() == null).isTrue();
            });
        TabPresses.press(line("NODE_OPTIONS", admin).change(), Map.of("kind", "plain", "plain_value",
            "--max-old-space-size=900"), admin);
        assertThat(TabPresses.lines(HohenheimSlugs.ADMIN, ownInstance, admin)).as("step 10: what the app says wins")
            .filteredOn(line -> line.key().equals("NODE_OPTIONS")).extracting(InstanceVariableLine::value)
            .containsExactly("--max-old-space-size=900");
    }

    private static InstanceVariableLine line(String key, AccessContext access) {
        return TabPresses.line(HohenheimSlugs.ADMIN, ownInstance, key, access);
    }

    private static Object stored(String key, Field<String, ?> field) {
        return Models.get(InstanceVariableModel.class).find().noCache()
            .where(InstanceVariableModel.INSTANCE_ID.eq(ownInstance)).where(InstanceVariableModel.KEY.eq(key)).first()
            .get(field);
    }

    private static EndpointConduit conduit(String panel, Principal principal, String instanceId) {
        EndpointConduit conduit = EndpointConduit.fullPageRequest();
        conduit.setAttribute(ConduitAttributes.PRINCIPAL, principal);
        conduit.setParameter(CmsEndpoints.PANEL_PARAM, panel);
        conduit.setParameter(CmsEndpoints.RESOURCE_PARAM, HohenheimSlugs.INSTANCES);
        if (instanceId != null) {
            conduit.setParameter(CmsEndpoints.RESOURCE_ID_PARAM, instanceId);
        }
        return conduit;
    }

    private static UserPrincipal operator() {
        Row admin = Models.get(UserModel.class).find().where(UserModel.EMAIL.eq("test@hohenheim.local")).first();
        return new UserPrincipal(admin.get(UserModel.ID), "Test Admin");
    }

    private static int instance(String name) {
        Model instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(
            Map.of("image", "alpine", "tag", "latest", "command", "sleep 300",
                InstanceKindFields.ENVIRONMENT_VARIABLES, Map.of("SETTING_ONLY", SETTING_PLAINTEXT, "ZZ_PLAIN",
                    SETTING_PLAINTEXT))));
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        instances.save(row);
        return row.get(InstanceModel.ID);
    }

    private static int environment() {
        Row project = Models.get(ProjectModel.class).createEmptyRow();
        project.set(ProjectModel.NAME, PREFIX + "project");
        Models.get(ProjectModel.class).save(project);
        Row environment = Models.get(EnvironmentModel.class).createEmptyRow();
        environment.set(EnvironmentModel.PROJECT_ID, project.get(ProjectModel.ID));
        environment.set(EnvironmentModel.NAME, PREFIX + "environment");
        Models.get(EnvironmentModel.class).save(environment);
        return environment.get(EnvironmentModel.ID);
    }

    private static int variable(Integer instance, Integer environment, String key, String kind, String value) {
        Model variables = Models.get(InstanceVariableModel.class);
        Row row = variables.createEmptyRow();
        row.set(InstanceVariableModel.INSTANCE_ID, instance);
        row.set(InstanceVariableModel.ENVIRONMENT_ID, environment);
        row.set(InstanceVariableModel.KEY, key);
        row.set(InstanceVariableModel.KIND, kind);
        if (InstanceVariableModel.KIND_SECRET.equals(kind)) {
            row.set(InstanceVariableModel.SECRET_VALUE, value);
        } else {
            row.set(InstanceVariableModel.PLAIN_VALUE, value);
        }
        variables.save(row);
        int id = row.get(InstanceVariableModel.ID);
        return id;
    }
}
