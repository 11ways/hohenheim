package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.server.instance.InsideFolders;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.model.InstanceTemplateVolumeModel;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.server.instance.TemplatePortability;
import be.elevenways.hohenheim.server.instance.variable.IntegerVariableType;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A template's declared VOLUMES survive export and import, and an unhonourable
 * declaration in a document is refused by name.
 *
 * AIDEV-NOTE: the defect this closes is the create-time one ({@code
 * InstanceTemplateVolumeCopyTest}) exactly one layer up. The export carried variables,
 * files and databases but not volumes, so a round-tripped template silently became one
 * that creates instances with no volumes at all -- and both the export and the import
 * reported success. The import validates through the SAME rule set the create asks
 * ({@code InstanceTemplates.requireVolumesDeclarable}), so a document that could only
 * ever fail at create time is refused while importing instead.
 *
 * A document's kind and variable settings are typed on import too: a text number would make the stored row
 * unreadable.
 */
class InstanceTemplateVolumePortabilityTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "tpl-vol-port-";

    @AfterAll
    static void cleanUp() {
        Model templates = Models.get(InstanceTemplateModel.class);
        for (Row row : templates.find().where(InstanceTemplateModel.NAME.startsWith(PREFIX)).all()) {
            int templateId = row.get(InstanceTemplateModel.ID);
            Models.get(InstanceTemplateVolumeModel.class).find()
                .where(InstanceTemplateVolumeModel.TEMPLATE_ID.eq(templateId)).delete();
            Models.get(InstanceTemplateVariableModel.class).find()
                .where(InstanceTemplateVariableModel.TEMPLATE_ID.eq(templateId)).delete();
            templates.delete(templateId);
        }
    }

    @Test
    void volumesRideTheDocumentAndAnUnhonourableDeclarationIsRefusedByName() {

        // 1. A template declaring two volumes: one quota'd, exclusive, overwritten in place and written by Hohenheim
        //    alone, one plain, and one whose files never change but for two folders inside it.
        int templateId = template(PREFIX + "source");
        InstanceTemplates.declareVolume(templateId, new InstanceTemplates.VolumeDeclaration("data", "/var/lib/app",
            256L * 1024L * 1024L, true, true, true));
        volume(templateId, "cache", "/var/cache/app", null, false);
        InstanceTemplates.declareVolume(templateId, new InstanceTemplates.VolumeDeclaration("photos", "/photos", null,
            false, false, false, true, new InsideFolders(List.of("tmp"), List.of("images/small"), true)));
        TemplatePortability portability = new TemplatePortability();

        // 2. The export NAMES them. Before this contract the document carried variables,
        //    files and databases and silently left the volumes behind.
        String document = portability.export(
            Models.get(InstanceTemplateModel.class).findById(templateId));
        assertThat(document).as("step 2: the document carries the volumes")
            .contains("\"volumes\"").contains("/var/lib/app").contains("/var/cache/app");

        // 3. The import re-creates both, with every fact that decides what an instance
        //    created from the imported template will mount: the container path, the quota,
        //    the exclusivity, whether its folder is overwritten in place and whether Hohenheim alone writes it.
        int importedId = portability.importDocument(
            resigned(document, body -> body.put("name", PREFIX + "imported")), "test");
        List<Row> imported = Models.get(InstanceTemplateVolumeModel.class)
            .findByTemplateId(importedId);
        assertThat(imported).as("step 3: every declaration round-trips").hasSize(3);
        Row photos = byName(imported, "photos");
        assertThat(List.of(photos.get(InstanceTemplateVolumeModel.LEFT_OUT),
                photos.get(InstanceTemplateVolumeModel.CHANGING), photos.get(InstanceTemplateVolumeModel.APP_DELETES)))
            .as("step 3: the folders left out, those that change and that its app deletes files itself round-trip")
            .containsExactly(List.of("tmp"), List.of("images/small"), true);
        Row data = byName(imported, "data");
        assertThat((String) data.get(InstanceTemplateVolumeModel.CONTAINER_PATH))
            .as("step 3: the container path round-trips").isEqualTo("/var/lib/app");
        assertThat((Long) data.get(InstanceTemplateVolumeModel.QUOTA_BYTES))
            .as("step 3: the quota round-trips").isEqualTo(256L * 1024L * 1024L);
        assertThat((Boolean) data.get(InstanceTemplateVolumeModel.EXCLUSIVE))
            .as("step 3: the exclusivity round-trips").isTrue();
        assertThat((Boolean) data.get(InstanceTemplateVolumeModel.IN_PLACE))
            .as("step 3: THE ASSERTION, overwritten in place round-trips").isTrue();
        assertThat(List.of(Boolean.TRUE.equals(data.get(InstanceTemplateVolumeModel.MANAGED)),
                Boolean.TRUE.equals(byName(imported, "cache").get(InstanceTemplateVolumeModel.MANAGED))))
            .as("step 3: written by Hohenheim alone round-trips, and anyone's stays so").containsExactly(true, false);
        Row cache = byName(imported, "cache");
        assertThat((Long) cache.get(InstanceTemplateVolumeModel.QUOTA_BYTES))
            .as("step 3: an unquota'd declaration stays unquota'd").isNull();
        assertThat((Boolean) cache.get(InstanceTemplateVolumeModel.EXCLUSIVE))
            .as("step 3: and a shared one stays shared").isFalse();
        assertThat((Boolean) cache.get(InstanceTemplateVolumeModel.IN_PLACE))
            .as("step 3: and a copy-on-write one stays so").isFalse();

        // 4. A name that is not a plain directory name is refused HERE, not at the first
        //    create -- and the refused import creates nothing at all.
        long before = Models.get(InstanceTemplateModel.class).find().count();
        assertThat(violationKeys(refusedImport(document, body -> {
                body.put("name", PREFIX + "escaping");
                volumeAt(body, 0).put("name", "../etc");
            })))
            .as("step 4: a traversing volume name is refused, named")
            .contains("volume_name_invalid");
        assertThat(Models.get(InstanceTemplateModel.class).find().count())
            .as("step 4: the refused import created NOTHING").isEqualTo(before);

        // 5. So is a quota no backend could apply, and a second declaration at a container
        //    path another one already holds -- the same two the create refuses.
        assertThat(violationKeys(refusedImport(document, body -> {
                body.put("name", PREFIX + "zero-quota");
                volumeAt(body, 0).put("quota_bytes", 0);
            })))
            .as("step 5: a non-positive quota is refused, named")
            .contains("volume_quota_invalid");
        assertThat(violationKeys(refusedImport(document, body -> {
                body.put("name", PREFIX + "clashing");
                // The export is name-ordered, so entry 0 is `cache`: pointing it at the
                // path `data` already holds is the collision.
                volumeAt(body, 0).put("container_path", "/var/lib/app");
            })))
            .as("step 5: two volumes at one container path are refused, named")
            .contains("volume_container_path_conflict");

        // 6. And a kind that mounts no volumes at all: the declaration could never be
        //    honoured by any instance, so importing it would be importing dead data.
        assertThat(violationKeys(refusedImport(document, body -> {
                body.put("name", PREFIX + "wrong-kind");
                body.put("kind", "hohenheim:static_site");
            })))
            .as("step 6: a volume beside a kind that mounts none is refused, named")
            .contains("template_volume_kind_unsupported");

        // 7. FALSIFIED: the very same document imports cleanly under another name, so
        //    every refusal above is about the offending declaration rather than about a
        //    document that declares volumes at all.
        assertThat(Models.get(InstanceTemplateVolumeModel.class).findByTemplateId(
                portability.importDocument(
                    resigned(document, body -> body.put("name", PREFIX + "again")), "test")))
            .as("step 7: the unedited document imports its volumes again").hasSize(3);

        // 8. A container template exported while it kept its volumes as named volumes in its settings imports them
        //    as volume rows beside the ones its document lists, a name already listed keeping its row, and its
        //    settings then carry none: its apps get a Hohenheim folder of each.
        int legacyId = portability.importDocument(resigned(document, body -> {
            body.put("name", PREFIX + "legacy-container");
            body.put("kind", "hohenheim:docker_container");
            body.put("settings", new LinkedHashMap<>(Map.of("image", "alpine", "volumes",
                Map.of("world", "/srv/world", "data", "/elsewhere"))));
        }), "test");
        assertThat(InstanceTemplates.declaredPaths(legacyId)).as("step 8: the named volumes are rows")
            .containsOnly(Map.entry("cache", "/var/cache/app"), Map.entry("photos", "/photos"),
                Map.entry("data", "/var/lib/app"), Map.entry("world", "/srv/world"));
        assertThat(RawValues.map(Models.get(InstanceTemplateModel.class).findById(legacyId)
                .get(InstanceTemplateModel.SETTINGS)))
            .as("step 8: its settings keep no named volume").doesNotContainKey("volumes").containsEntry("image",
                "alpine");
    }

    @Test
    @SuppressWarnings("unchecked")
    void textNumbersInADocumentAreStoredAsNumbersAndANonNumberIsRefusedByName() {

        // 1. A template exported as is: its document is the importer's input.
        int templateId = template(PREFIX + "numbers-source");
        TemplatePortability portability = new TemplatePortability();
        String document = portability.export(Models.get(InstanceTemplateModel.class).findById(templateId));

        // 2. A hand-edited document spells the memory limit as text and blanks the CPU limit, as a JSON editor or
        //    another tool would; the import stores them typed.
        int importedId = portability.importDocument(resigned(document, body -> {
            body.put("name", PREFIX + "numbers");
            body.put("settings", new LinkedHashMap<>(Map.of(InstanceKindFields.MEMORY_LIMIT_MB, "512",
                InstanceKindFields.CPU_LIMIT, "")));
        }), "test");

        // 3. The stored row reads back: a text number in an integer setting used to make it unreadable.
        Row imported = Models.get(InstanceTemplateModel.class).findById(importedId);
        Map<String, Object> settings = (Map<String, Object>) imported.get(InstanceTemplateModel.SETTINGS);
        assertThat(settings.get(InstanceKindFields.MEMORY_LIMIT_MB))
            .as("step 3: the text number is stored as the integer it spells").isEqualTo(512);
        assertThat(settings.get(InstanceKindFields.CPU_LIMIT))
            .as("step 3: a blank number is stored as absent").isNull();

        // 4. A value that is no number at all is refused naming the setting, before the template exists.
        assertThat(violationKeys(refusedImport(document, body -> {
                body.put("name", PREFIX + "not-a-number");
                body.put("settings", new LinkedHashMap<>(Map.of(InstanceKindFields.MEMORY_LIMIT_MB, "lots")));
            })))
            .as("step 4: a non-number is refused on its setting").contains(InstanceKindFields.MEMORY_LIMIT_MB + "=");
        assertThat(Models.get(InstanceTemplateModel.class).find()
                .where(InstanceTemplateModel.NAME.eq(PREFIX + "not-a-number")).first())
            .as("step 4: the refused document left no template behind").isNull();

        // 5. A number variable's own settings are typed the same way: its minimum spelled as text is stored as the
        //    integer, its blank maximum as absent.
        int withVariable = portability.importDocument(resigned(document, body -> {
            body.put("name", PREFIX + "variable-numbers");
            body.put("variables", List.of(numberVariable("1", "")));
        }), "test");
        Row variable = Models.get(InstanceTemplateVariableModel.class).find()
            .where(InstanceTemplateVariableModel.TEMPLATE_ID.eq(withVariable)).first();
        Map<String, Object> variableSettings =
            (Map<String, Object>) variable.get(InstanceTemplateVariableModel.SETTINGS);
        assertThat(variableSettings.get(IntegerVariableType.MIN.getName()))
            .as("step 5: the variable's text minimum is stored as the integer it spells").isEqualTo(1);
        assertThat(variableSettings.get(IntegerVariableType.MAX.getName()))
            .as("step 5: its blank maximum is stored as absent").isNull();

        // 6. A variable setting that is no number is refused naming that setting, before the template exists.
        assertThat(violationKeys(refusedImport(document, body -> {
                body.put("name", PREFIX + "variable-not-a-number");
                body.put("variables", List.of(numberVariable("few", "")));
            })))
            .as("step 6: a non-number variable setting is refused on its setting")
            .contains(IntegerVariableType.MIN.getName() + "=");
        assertThat(Models.get(InstanceTemplateModel.class).find()
                .where(InstanceTemplateModel.NAME.eq(PREFIX + "variable-not-a-number")).first())
            .as("step 6: the refused document left no template behind").isNull();
    }

    /** A document entry for a number variable whose minimum and maximum are spelled as text. */
    private static Map<String, Object> numberVariable(String min, String max) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put(IntegerVariableType.MIN.getName(), min);
        settings.put(IntegerVariableType.MAX.getName(), max);
        Map<String, Object> variable = new LinkedHashMap<>();
        variable.put("key", "WORKERS");
        variable.put("label", "Workers");
        variable.put("type", IntegerVariableType.ID.toString());
        variable.put("settings", settings);
        return variable;
    }

    // -- fixtures ---------------------------------------------------------------

    private static int template(String name) {
        Model templates = Models.get(InstanceTemplateModel.class);
        Row row = templates.createEmptyRow();
        row.set(InstanceTemplateModel.NAME, name);
        row.set(InstanceTemplateModel.KIND, ApplicationKind.ID.toString());
        row.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<String, Object>());
        templates.save(row);
        return row.get(InstanceTemplateModel.ID);
    }

    private static void volume(int templateId, String name, String containerPath,
                               Long quotaBytes, boolean exclusive) {
        InstanceTemplates.declareVolume(templateId, name, containerPath, quotaBytes, exclusive);
    }

    private static Throwable refusedImport(String document, Consumer<Map<String, Object>> edit) {
        return catchThrowable(() ->
            new TemplatePortability().importDocument(resigned(document, edit), "test"));
    }

    /**
     * The document with {@code edit} applied to its body and the checksum RE-SIGNED: a
     * hostile author signs their own edits, so what the importer must refuse about the
     * CONTENT is only reachable through a validly signed document.
     */
    @SuppressWarnings("unchecked")
    private static String resigned(String document, Consumer<Map<String, Object>> edit) {
        Map<String, Object> parsed = (Map<String, Object>) Zenit.DRY.parse(document);
        Map<String, Object> body = (Map<String, Object>) parsed.get("template");
        edit.accept(body);
        Map<String, Object> checksum = new LinkedHashMap<>();
        checksum.put("algorithm", "sha256");
        checksum.put("value", TemplatePortability.checksumOf(body));
        parsed.put("checksum", checksum);
        return Zenit.DRY.stringify(parsed);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> volumeAt(Map<String, Object> body, int index) {
        return ((List<Map<String, Object>>) body.get("volumes")).get(index);
    }

    private static Row byName(List<Row> volumes, String name) {
        for (Row volume : volumes) {
            if (name.equals(volume.get(InstanceTemplateVolumeModel.NAME))) {
                return volume;
            }
        }
        throw new AssertionError("no imported volume named " + name);
    }

    private static String violationKeys(Throwable thrown) {
        assertThat(thrown).isInstanceOf(Violations.class);
        StringBuilder keys = new StringBuilder();
        for (var violation : ((Violations) thrown).all()) {
            keys.append(violation.fieldName()).append('=')
                .append(violation.message().key()).append(' ');
        }
        return keys.toString();
    }
}
