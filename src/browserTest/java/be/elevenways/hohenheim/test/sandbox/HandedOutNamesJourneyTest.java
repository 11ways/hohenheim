package be.elevenways.hohenheim.test.sandbox;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.SandboxAccessModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.SystemVariables;
import be.elevenways.hohenheim.server.instance.variable.StringVariableType;
import be.elevenways.hohenheim.server.sandbox.Computers;
import be.elevenways.hohenheim.server.task.SweepSandboxes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * An app's own variable under a name Hohenheim hands out, written before Hohenheim handed it out, on an installation
 * that never used sandboxes: the sweep, a save, the trash and its restore leave it, a deploy delivers it, a new write
 * of the name is refused (a template's question among the doors), and a grant that would shadow it is refused naming
 * it; the sweep and a save cost no sandbox read beyond the one that decides there is nothing to do.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class HandedOutNamesJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String PINNED = "fake/sandbox:1@sha256:" + "ef56".repeat(16);
    private static final String ROW_VALUE = "https://legacy-row.example";
    private static final String ENV_VALUE = "https://legacy-env.example";

    private static SqlDatasource datasource;
    private static FakeApps lane;
    private static FakeDockerDaemon daemon;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
        lane = FakeApps.install(datasource);
        daemon = lane.daemon();
    }

    @AfterAll
    static void tearDown() {
        if (lane != null) {
            lane.close();
            lane = null;
            daemon = null;
        }
    }

    /** Journey: two apps from before the names were Hohenheim's, one with a variable row, one an environment entry. */
    @Test
    void anAppsOwnVariableUnderAHandedOutNameStaysItsOwn() {
        Db.run(datasource, () -> {
            Model instances = Models.get(InstanceModel.class);
            String savedImages = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES, "");
            int rowApp = FakeApps.application("legacy-row", "v1");
            int envApp = FakeApps.application("legacy-env", "v1");
            Integer templateId = null;
            try {
                // 0. Each holds the name as stored before any rule judged it (a set-based write, as the data was).
                new InstanceVariables().setValue(rowApp, null, "LEGACY_URL", VariableKind.PLAIN.token(), ROW_VALUE);
                Models.get(InstanceVariableModel.class).find().where(InstanceVariableModel.INSTANCE_ID.eq(rowApp))
                    .where(InstanceVariableModel.KEY.eq("LEGACY_URL"))
                    .assign(InstanceVariableModel.KEY, SystemVariables.URL).updateAll();
                Map<String, Object> legacy = FakeApps.settingsFor("v1");
                legacy.put(InstanceKindFields.ENVIRONMENT_VARIABLES, Map.of(SystemVariables.URL, ENV_VALUE));
                instances.find().where(InstanceModel.ID.eq(envApp)).assign(InstanceModel.SETTINGS, legacy).updateAll();
                assertThat(Models.get(SandboxAccessModel.class).find().count())
                    .as("step 0: an installation that never used sandboxes").isZero();
                assertHeld(rowApp, envApp, "step 0");

                // 1. A minute's sweep decides with one read of the access rows that there is nothing to reconcile, reads
                //    the sandbox rows once, walks no daemon, and leaves both values. The sweep before it may be the
                //    hourly look of step 1b (the first of this process is), so the measured one is a minute's.
                new SweepSandboxes().executor(null);
                DatasourceProbe probe = DatasourceProbe.on(datasource);
                DatasourceProbe.Statements swept;
                try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                    swept = probe.statementsOf(() -> new SweepSandboxes().executor(null));
                }
                assertThat(List.of(swept.executedNaming("sandbox_accesses"), swept.executedNaming("sandboxes"),
                        swept.executedNaming("instance_variables"), swept.executedNaming("instances"),
                        swept.executed().size()))
                    .as("step 1: THE ASSERTION, one read each of the access and sandbox rows, nothing per app (%s)",
                        swept.executed())
                    .containsExactly(1, 1, 0, 0, 2);
                assertHeld(rowApp, envApp, "step 1");

                // 1b. An hour on, the sweep looks once for computer records no sandbox row names, though no computer
                //     image is listed: a record a make left behind never lives for ever. One read more, nothing per app.
                Duration offset = Now.offset();
                DatasourceProbe.Statements looked;
                try {
                    Now.setOffset(offset.plus(Computers.ORPHAN_LOOK));
                    try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                        looked = probe.statementsOf(() -> new SweepSandboxes().executor(null));
                    }
                } finally {
                    Now.setOffset(offset);
                }
                assertThat(List.of(looked.executedNaming("sandbox_accesses"), looked.executedNaming("sandboxes"),
                        looked.executedNaming("instance_variables"), looked.executedNaming("instances"),
                        looked.executed().size()))
                    .as("step 1b: the hourly look reads the owned records once (%s)", looked.executed())
                    .containsExactly(1, 1, 0, 1, 3);
                assertHeld(rowApp, envApp, "step 1b");

                // 2. A save of anything else, its environment growing beside the name it held, is taken, and the
                //    after-save reads no access row, so it takes no lease and waits for nothing.
                DatasourceProbe.Statements saved;
                try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
                    saved = probe.statementsOf(() -> {
                        Row row = instances.findById(envApp);
                        Map<String, Object> settings = settingsOf(row);
                        settings.put(InstanceKindFields.ENVIRONMENT_VARIABLES,
                            Map.of(SystemVariables.URL, ENV_VALUE, "GREETING", "hello"));
                        row.set(InstanceModel.SETTINGS, settings);
                        instances.save(row);
                    });
                }
                assertThat(saved.executedNaming("sandbox_accesses")).as("step 2: no access read (%s)", saved.executed())
                    .isZero();
                Row renamed = instances.findById(rowApp);
                renamed.set(InstanceModel.NAME, "legacy-row-renamed");
                instances.save(renamed);
                assertHeld(rowApp, envApp, "step 2");

                // 3. The trash and its restore take both apps and give them back as they were.
                for (int app : List.of(rowApp, envApp)) {
                    InstanceModel.SOFT_DELETE.trash(instances.findById(app));
                    InstanceModel.SOFT_DELETE.restore(Objects.requireNonNull(StoredRows.byId(instances, app)));
                }
                assertHeld(rowApp, envApp, "step 3");

                // 4. A deploy delivers each value to the release as the app's own.
                for (Map.Entry<Integer, String> delivered : Map.of(rowApp, ROW_VALUE, envApp, ENV_VALUE).entrySet()) {
                    ApplicationReleases.converge(delivered.getKey(), Map.of());
                    int releaseId = Objects.requireNonNull(ApplicationReleases.ownedServing(delivered.getKey()),
                        "step 4: its release").get(InstanceModel.ID);
                    assertThat(daemon.envOf(FakeDockerDaemon.handleOf(releaseId)))
                        .as("step 4: the release's environment holds the app's own value")
                        .containsEntry(SystemVariables.URL, delivered.getValue());
                }

                // 5. A NEW write of a handed-out name is refused by name, a variable row or an environment entry.
                Throwable newRow = catchThrowable(() -> new InstanceVariables().setValue(rowApp, null,
                    SystemVariables.SANDBOX_KEY, VariableKind.PLAIN.token(), "a-new-value"));
                assertThat(newRow).as("step 5: a new row refused").isInstanceOfSatisfying(Violations.class,
                    refused -> assertThat(refused.all().getFirst().message().key()).isEqualTo("variable_key_reserved"));
                Throwable newEntry = catchThrowable(() -> {
                    Row row = instances.findById(envApp);
                    Map<String, Object> settings = settingsOf(row);
                    settings.put(InstanceKindFields.ENVIRONMENT_VARIABLES,
                        Map.of(SystemVariables.URL, ENV_VALUE, SystemVariables.SANDBOX_KEY, "a-new-value"));
                    row.set(InstanceModel.SETTINGS, settings);
                    instances.save(row);
                });
                assertThat(newEntry).as("step 5: a new entry refused").isInstanceOfSatisfying(Violations.class,
                    refused -> assertThat(refused.all()).anySatisfy(violation -> {
                        assertThat(violation.fieldName()).isEqualTo(InstanceKindFields.ENVIRONMENT_VARIABLES);
                        assertThat(violation.message().key()).isEqualTo("variable_key_reserved");
                    }));
                assertHeld(rowApp, envApp, "step 5");

                // 5a. The app HOLDING its own row of the name changes that row through every person's door (the set the
                //     panel, the API and the assistant reach, and a secret's set), by the one held-row rule a template
                //     answer follows (step 7); it stays the app's own. The app holding none is refused a row the same way.
                new InstanceVariables().setValue(rowApp, null, SystemVariables.URL, VariableKind.PLAIN.token(),
                    "https://changed-row.example");
                assertThat(List.of(String.valueOf((Object) urlRowOf(rowApp).get(InstanceVariableModel.PLAIN_VALUE)),
                        SystemVariables.isMarked(urlRowOf(rowApp))))
                    .as("step 5a: the set changed the app's own row").containsExactly("https://changed-row.example", false);
                new InstanceVariables().setSecret(rowApp, SystemVariables.URL, "https://changed-secret.example",
                    VariableDelivery.ENVIRONMENT);
                assertThat(List.of(String.valueOf((Object) urlRowOf(rowApp).get(InstanceVariableModel.KIND)),
                        SystemVariables.isMarked(urlRowOf(rowApp))))
                    .as("step 5a: so did a secret's set").containsExactly(InstanceVariableModel.KIND_SECRET, false);
                new InstanceVariables().setValue(rowApp, null, SystemVariables.URL, VariableKind.PLAIN.token(),
                    ROW_VALUE);
                Throwable noRowSecret = catchThrowable(() -> new InstanceVariables().setSecret(envApp,
                    SystemVariables.URL, "https://new-secret.example", VariableDelivery.ENVIRONMENT));
                assertThat(noRowSecret).as("step 5a: a secret's set making a new row refused").isInstanceOfSatisfying(
                    Violations.class, refused -> assertThat(refused.all().getFirst().message().key())
                        .isEqualTo("variable_key_reserved"));
                assertThat(urlRowOf(envApp)).as("step 5a: and nothing written").isNull();
                assertHeld(rowApp, envApp, "step 5a");

                // 6. With sandbox images listed, an operator's grant to either is refused naming the variable to rename
                //    first; nothing is granted or handed out.
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES, PINNED);
                for (int app : List.of(rowApp, envApp)) {
                    Throwable granted = catchThrowable(() -> {
                        Row row = instances.findById(app);
                        Map<String, Object> settings = settingsOf(row);
                        settings.put(ApplicationKind.SANDBOXES.getName(), 1);
                        settings.put(ApplicationKind.SANDBOX_MEMORY_MB.getName(), 128);
                        settings.put(ApplicationKind.SANDBOXES_ALLOWED.getName(), 1);
                        settings.put(ApplicationKind.SANDBOX_MEMORY_ALLOWED_MB.getName(), 128);
                        row.set(InstanceModel.SETTINGS, settings);
                        instances.save(row);
                    });
                    assertThat(granted).as("step 6: the grant refused").isInstanceOfSatisfying(Violations.class,
                        refused -> assertThat(refused.all()).anySatisfy(violation -> {
                            assertThat(violation.fieldName())
                                .isEqualTo("settings." + ApplicationKind.SANDBOXES_ALLOWED.getName());
                            assertThat(violation.message().key()).isEqualTo("sandbox_grant_shadowed");
                            assertThat(MicrocopyText.say(violation.message())).contains("'" + SystemVariables.URL + "'")
                                .contains("rename that variable first");
                        }));
                    assertThat(ApplicationKind.grantsOperatorSettings(RawValues.map(
                        instances.findById(app).get(InstanceModel.SETTINGS)))).as("step 6: not granted").isFalse();
                }
                assertThat(Models.get(SandboxAccessModel.class).find().count()).as("step 6: no key handed out")
                    .isZero();
                assertHeld(rowApp, envApp, "step 6");

                // 7. A template that asked a question under the name before Hohenheim handed it out: the app made from
                //    it answers it again as its own row, an answer that would make a new row of the name is refused,
                //    and a NEW app from it is refused naming the variable before anything of it is made.
                Row asking = Models.get(InstanceTemplateModel.class).createEmptyRow();
                asking.set(InstanceTemplateModel.NAME, "legacy-asks");
                asking.set(InstanceTemplateModel.KIND, ApplicationKind.ID.toString());
                asking.set(InstanceTemplateModel.SETTINGS, FakeApps.settingsFor("v1"));
                asking.set(InstanceTemplateModel.APPROVED_AT, Instant.parse("2026-12-01T00:00:00Z"));
                Models.get(InstanceTemplateModel.class).save(asking);
                templateId = asking.get(InstanceTemplateModel.ID);
                InstanceTemplates.declareVariable(templateId, "LEGACY_ASK", "Address", "Where it is reached",
                    StringVariableType.ID.toString(), Map.of(), false, 1);
                Models.get(InstanceTemplateVariableModel.class).find()
                    .where(InstanceTemplateVariableModel.TEMPLATE_ID.eq(templateId))
                    .assign(InstanceTemplateVariableModel.KEY, SystemVariables.URL).updateAll();
                List<Row> questions = new InstanceTemplates().declaredVariables(templateId);
                instances.find().where(InstanceModel.ID.eq(rowApp)).assign(InstanceModel.TEMPLATE_ID, templateId)
                    .updateAll();
                new InstanceVariables().answer(rowApp, questions, Map.of(SystemVariables.URL, ROW_VALUE));
                assertHeld(rowApp, envApp, "step 7");
                Throwable newAnswer = catchThrowable(() -> new InstanceVariables().answer(envApp, questions,
                    Map.of(SystemVariables.URL, "https://new-answer.example")));
                assertThat(newAnswer).as("step 7: a new row by answer refused").isInstanceOfSatisfying(
                    Violations.class, refused -> assertThat(refused.all().getFirst().message().key())
                        .isEqualTo("variable_key_reserved"));
                long appsBefore = instances.find().count();
                Row template = asking;
                Throwable newApp = catchThrowable(() -> new InstanceTemplates().createFromTemplate(template,
                    "legacy-new", null, Map.of(SystemVariables.URL, "https://new-app.example"), null));
                assertThat(newApp).as("step 7: THE ASSERTION, a new app from it refused naming the variable")
                    .isInstanceOfSatisfying(Violations.class, refused -> assertThat(refused.all()).anySatisfy(v -> {
                        assertThat(v.fieldName()).isEqualTo(SystemVariables.URL);
                        assertThat(v.message().key()).isEqualTo("variable_key_reserved");
                        assertThat(MicrocopyText.say(v.message())).contains(SystemVariables.URL);
                    }));
                assertThat(instances.find().count()).as("step 7: nothing made").isEqualTo(appsBefore);
                assertHeld(rowApp, envApp, "step 7");

                // 8. A grant written around the refusal (set-based, as no door can): the sweep hands that app nothing,
                //    makes it no access row and leaves its own row, every minute alike, never failing on it.
                Map<String, Object> around = settingsOf(instances.findById(rowApp));
                around.put(ApplicationKind.SANDBOXES.getName(), 1);
                around.put(ApplicationKind.SANDBOX_MEMORY_MB.getName(), 128);
                around.put(ApplicationKind.SANDBOXES_ALLOWED.getName(), 1);
                around.put(ApplicationKind.SANDBOX_MEMORY_ALLOWED_MB.getName(), 128);
                instances.find().where(InstanceModel.ID.eq(rowApp)).assign(InstanceModel.SETTINGS, around).updateAll();
                for (int minute = 1; minute <= 2; minute++) {
                    new SweepSandboxes().executor(null);
                    assertThat(Models.get(SandboxAccessModel.class).find().count())
                        .as("step 8: sweep %d makes no access row", minute).isZero();
                }
                assertHeld(rowApp, envApp, "step 8");
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES, savedImages);
                ApplicationReleases.destroyFor(rowApp);
                ApplicationReleases.destroyFor(envApp);
                if (templateId != null) {
                    instances.find().where(InstanceModel.ID.eq(rowApp)).assign(InstanceModel.TEMPLATE_ID, null)
                        .updateAll();
                    Model questions = Models.get(InstanceTemplateVariableModel.class);
                    for (Row question : questions.find()
                            .where(InstanceTemplateVariableModel.TEMPLATE_ID.eq(templateId)).all()) {
                        questions.delete(question.get(InstanceTemplateVariableModel.ID));
                    }
                    Models.get(InstanceTemplateModel.class).delete(templateId);
                }
            }
        });
    }

    /** @return a copy of the app's settings to write back */
    private static Map<String, Object> settingsOf(Row app) {
        return new LinkedHashMap<>(RawValues.map(app.get(InstanceModel.SETTINGS)));
    }

    /** @return the app's variable row of Hohenheim's address name, null for none */
    private static Row urlRowOf(int app) {
        return Models.get(InstanceVariableModel.class).find().noCache()
            .where(InstanceVariableModel.INSTANCE_ID.eq(app))
            .where(InstanceVariableModel.KEY.eq(SystemVariables.URL)).first();
    }

    /** Asserts the row app's own row and the other app's environment entry hold their values as they were. */
    private static void assertHeld(int rowApp, int envApp, String step) {
        Row row = urlRowOf(rowApp);
        assertThat(row).as("%s: the app's own row is there", step).isNotNull();
        assertThat(List.of(String.valueOf((Object) row.get(InstanceVariableModel.PLAIN_VALUE)),
                SystemVariables.isMarked(row)))
            .as("%s: with its value, the app's own", step).containsExactly(ROW_VALUE, false);
        Map<String, Object> settings = RawValues.map(Models.get(InstanceModel.class).findById(envApp)
            .get(InstanceModel.SETTINGS));
        assertThat(RawValues.map(settings.get(InstanceKindFields.ENVIRONMENT_VARIABLES)))
            .as("%s: the other app's environment entry is there", step).containsEntry(SystemVariables.URL, ENV_VALUE);
    }
}
