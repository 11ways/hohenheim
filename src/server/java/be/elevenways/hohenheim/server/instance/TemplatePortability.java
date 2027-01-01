package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindRegistry;
import be.elevenways.hohenheim.instance.NamedVolumeSettings;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceTemplateDatabaseModel;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.instance.ReadinessKind;
import be.elevenways.hohenheim.instance.StopKind;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.model.InstanceTemplateVolumeModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.game.GamePackage;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.instance.InstanceTemplates.VolumeDeclaration;
import be.elevenways.hohenheim.server.instance.variable.VariableTypes;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.server.page.RecordForms;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.edit.FormSecrets;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * Versioned template export/import: a public catalog must never be stranded as
 * unportable rows. The wire format is PLAIN JSON, written by {@code util.Json} (never
 * {@code Zenit.DRY.stringify}, whose back-references and typed numbers no JSON parser
 * reads; found 2026-11-30) and read through {@code Zenit.DRY.parse} over hand-shaped
 * maps -- deliberately NOT the typed DRY wire: an import is an UNTRUSTED external edge,
 * so the shape is hand-validated field by field and no typed revival ever runs on it.
 *
 * Integrity is a sha256 over the canonical template body (keys sorted, absent values dropped, whole numbers as
 * longs, written as plain JSON), declared inside the document and re-verified on import; a signature
 * scheme (operator keypairs) is NOT built -- checksummed, honest about it. Approval is
 * NEVER imported: every imported template lands unapproved, and an operator act is what
 * makes it tenant-selectable.
 *
 * AIDEV-NOTE: an export answered to a reader ({@link #exportAs}) withholds exactly what a read of that template
 * withholds from the same reader: its settings are compared with the values the template's form draws for that
 * reader ({@code RecordForms}, the disclosure a read says through), and every part the form drops or masks as a
 * stored secret is left out and named under {@code withheld}, inside the checksummed body; no second list of what is
 * secret (coordinator's ruling 2026-11-30). A secret question's default is its type's declared secret. Config files
 * travel as written: a file names a secret by its question ({@code {{KEY}}}), never holds it. Such a document imports,
 * each withheld question required with no default, so its create asks it again; a withheld setting arrives unset.
 *
 * AIDEV-NOTE: a runtime image travels by what it IS, its image reference ({@code runtime_image}), never by its local
 * record id; an import refuses a document naming an image this server does not hold, in words naming it.
 *
 * AIDEV-NOTE: the canonical body is written by {@code util.Json}, never {@code Zenit.DRY.stringify}: DRY shares a
 * string that occurs twice by reference when it is the SAME instance, so its text, and the digest, followed which
 * values the export's rows happened to share (a settings map read back from its column shares its repeated strings)
 * and an import's parse never does. Version 1 documents carry that digest and are refused by their version. Found
 * 2026-11-30: export then import of a seeded template was refused, no value differing.
 *
 * AIDEV-NOTE: an import stores every text the document carries as it is, null as null: trimming dropped a config
 * file's last line break and wrote an absent value as an empty one, so an exported import exported differently.
 */
public final class TemplatePortability {

    /** The document's self-identification. */
    public static final String FORMAT = "hohenheim-instance-template";

    /** The one format version this build writes and reads. */
    public static final int FORMAT_VERSION = 2;

    // -- export ---------------------------------------------------------------

    /** The full export document of one template, as a JSON string. */
    public @NonNull String export(@NonNull Row template) {
        return document(template, templateBody(template, null));
    }

    /**
     * The export document of one template as the reader reads it: every value a read of it withholds from that reader
     * left out and named, as an assistant is answered it.
     */
    public @NonNull String exportAs(@NonNull Row template, @NonNull AccessContext reader) {
        return document(template, templateBody(template, reader));
    }

    private static @NonNull String document(@NonNull Row template, @NonNull Map<String, Object> body) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("format", FORMAT);
        document.put("format_version", FORMAT_VERSION);
        document.put("exported_at", Now.instant().toString());
        Map<String, Object> checksum = new LinkedHashMap<>();
        checksum.put("algorithm", "sha256");
        checksum.put("value", checksumOf(body));
        document.put("checksum", checksum);
        document.put("template", body);
        // A package building on another travels as written; the document says what it builds on, which the
        // importing server must hold (a template's code does not travel with it).
        GamePackage declared = GamePackages.ofTemplate(template);
        if (declared != null && declared.basis() != null) {
            Map<String, Object> buildsOn = new LinkedHashMap<>();
            buildsOn.put("package", declared.basis().parent());
            buildsOn.put("name", declared.basis().parentName());
            document.put("builds_on", buildsOn);
        }
        // Plain JSON, never the panel's compact wire form: an assistant parses, edits and imports what it is answered.
        return Json.stringify(document);
    }

    /**
     * The canonical template body every checksum is computed over.
     *
     * @param reader whose read decides what is withheld, its places named under {@code withheld}; null for none
     */
    private @NonNull Map<String, Object> templateBody(@NonNull Row template, @Nullable AccessContext reader) {
        boolean withhold = reader != null;
        int templateId = template.get(InstanceTemplateModel.ID);
        List<String> withheld = new ArrayList<>();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", template.get(InstanceTemplateModel.NAME));
        body.put("description", template.get(InstanceTemplateModel.DESCRIPTION));
        body.put("kind", template.get(InstanceTemplateModel.KIND));
        body.put("version", template.get(InstanceTemplateModel.VERSION));
        body.put("settings", reader != null ? disclosedSettings(template, reader, withheld)
            : template.get(InstanceTemplateModel.SETTINGS));
        body.put("runtime_image", runtimeImageOf(template.get(InstanceTemplateModel.RUNTIME_IMAGE_ID)));
        body.put("install_image", template.get(InstanceTemplateModel.INSTALL_IMAGE));
        body.put("install_script", template.get(InstanceTemplateModel.INSTALL_SCRIPT));
        body.put("update_script", template.get(InstanceTemplateModel.UPDATE_SCRIPT));
        body.put("reinstall_policy", template.get(InstanceTemplateModel.REINSTALL_POLICY));
        // The KIND rides with the line: without it an export of a console-readiness
        // template re-imports on the column default and its line is never read again.
        body.put("readiness_kind", template.get(InstanceTemplateModel.READINESS_KIND));
        body.put("readiness_line", template.get(InstanceTemplateModel.READINESS_LINE));
        body.put("readiness_target", template.get(InstanceTemplateModel.READINESS_TARGET));
        body.put("stop_command", template.get(InstanceTemplateModel.STOP_COMMAND));
        body.put("start_command", template.get(InstanceTemplateModel.START_COMMAND));
        body.put("stop_kind", template.get(InstanceTemplateModel.STOP_KIND));
        body.put("stop_grace_seconds", template.get(InstanceTemplateModel.STOP_GRACE_SECONDS));

        List<Map<String, Object>> variables = new ArrayList<>();
        for (Row declared : Models.get(InstanceTemplateVariableModel.class)
                .findByTemplateId(templateId)) {
            Map<String, Object> variable = new LinkedHashMap<>();
            variable.put("key", declared.get(InstanceTemplateVariableModel.KEY));
            variable.put("label", declared.get(InstanceTemplateVariableModel.LABEL));
            variable.put("description", declared.get(InstanceTemplateVariableModel.DESCRIPTION));
            variable.put("type", declared.get(InstanceTemplateVariableModel.TYPE));
            variable.put("settings", declared.get(InstanceTemplateVariableModel.SETTINGS));
            variable.put("required", declared.get(InstanceTemplateVariableModel.REQUIRED));
            variable.put("role", declared.get(InstanceTemplateVariableModel.ROLE));
            boolean secret = withhold && InstanceVariables.handlerOf(declared).isSecretValue()
                && !trimmed(declared.get(InstanceTemplateVariableModel.DEFAULT_VALUE)).isEmpty();
            if (secret) withheld.add("variables." + declared.get(InstanceTemplateVariableModel.KEY) + ".default_value");
            variable.put("default_value", secret ? null : declared.get(InstanceTemplateVariableModel.DEFAULT_VALUE));
            variables.add(variable);
        }
        body.put("variables", variables);

        List<Map<String, Object>> files = new ArrayList<>();
        for (Row file : Models.get(InstanceTemplateFileModel.class).findByTemplateId(templateId)) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("container_path", file.get(InstanceTemplateFileModel.CONTAINER_PATH));
            entry.put("content", file.get(InstanceTemplateFileModel.CONTENT));
            entry.put("mode", file.get(InstanceTemplateFileModel.MODE));
            files.add(entry);
        }
        body.put("files", files);

        List<Map<String, Object>> databases = new ArrayList<>();
        for (Row declared : Models.get(InstanceTemplateDatabaseModel.class)
                .findByTemplateId(templateId)) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("engine", declared.get(InstanceTemplateDatabaseModel.ENGINE));
            entry.put("env_prefix", declared.get(InstanceTemplateDatabaseModel.ENV_PREFIX));
            entry.put("image", declared.get(InstanceTemplateDatabaseModel.IMAGE));
            databases.add(entry);
        }
        body.put("databases", databases);

        // The VOLUMES ride the document for the same reason the databases do: a template
        // whose declarations stay behind re-imports as one that creates instances with no
        // volumes at all, and every surface calls that export a success.
        List<Map<String, Object>> volumes = new ArrayList<>();
        for (Row declared : Models.get(InstanceTemplateVolumeModel.class)
                .findByTemplateId(templateId)) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", declared.get(InstanceTemplateVolumeModel.NAME));
            entry.put("container_path", declared.get(InstanceTemplateVolumeModel.CONTAINER_PATH));
            entry.put("quota_bytes", declared.get(InstanceTemplateVolumeModel.QUOTA_BYTES));
            entry.put("exclusive",
                Boolean.TRUE.equals(declared.get(InstanceTemplateVolumeModel.EXCLUSIVE)));
            entry.put("in_place", Boolean.TRUE.equals(declared.get(InstanceTemplateVolumeModel.IN_PLACE)));
            entry.put("managed", Boolean.TRUE.equals(declared.get(InstanceTemplateVolumeModel.MANAGED)));
            entry.put("write_once", Boolean.TRUE.equals(declared.get(InstanceTemplateVolumeModel.WRITE_ONCE)));
            InsideFolders.ofTemplate(declared).into(entry);
            volumes.add(entry);
        }
        body.put("volumes", volumes);
        if (!withheld.isEmpty()) body.put("withheld", withheld);
        return body;
    }

    /**
     * @return the template's settings as a read of it shows them to the reader: each part its form drops or masks as a
     *     stored secret left out, its place named withheld; a reader shown no form of it is shown none of them
     */
    private static @NonNull Map<String, Object> disclosedSettings(@NonNull Row template, @NonNull AccessContext reader,
                                                                  @NonNull List<String> withheld) {
        String key = String.valueOf((Object) template.get(InstanceTemplateModel.ID));
        RecordForms.Shown shown = RecordForms.of(InstanceTemplateModel.MODEL_ID, List.of(key), reader).get(key);
        Object drawn = shown == null ? null : shown.values().get(InstanceTemplateModel.SETTINGS.getName());
        return disclosed(RawValues.map(template.get(InstanceTemplateModel.SETTINGS)),
            drawn instanceof Map<?, ?> map ? map : Map.of(), "settings", withheld);
    }

    /** @return the stored values the drawn ones show, a map's parts judged part by part; each other one named */
    private static @NonNull Map<String, Object> disclosed(@NonNull Map<String, ?> stored, @NonNull Map<?, ?> drawn,
                                                          @NonNull String path, @NonNull List<String> withheld) {
        Map<String, Object> kept = new LinkedHashMap<>();
        for (Map.Entry<String, ?> part : stored.entrySet()) {
            String at = path + "." + part.getKey();
            Object said = drawn.get(part.getKey());
            if (!drawn.containsKey(part.getKey()) || FormSecrets.STORED_MARKER.equals(said)) {
                if (!trimmed(part.getValue()).isEmpty()) withheld.add(at);
                continue;
            }
            kept.put(part.getKey(), part.getValue() instanceof Map<?, ?> inner && said instanceof Map<?, ?> shownInner
                ? disclosed(RawValues.map(inner), shownInner, at, withheld) : part.getValue());
        }
        return kept;
    }

    /** @return the runtime image as what it is (its image references), null for none */
    private static @Nullable Map<String, Object> runtimeImageOf(@Nullable Integer runtimeImageId) {
        Row image = runtimeImageId == null ? null : Models.get(RuntimeImageModel.class).findById(runtimeImageId);
        if (image == null) return null;
        Map<String, Object> reference = new LinkedHashMap<>();
        reference.put("docker_image", image.get(RuntimeImageModel.DOCKER_IMAGE));
        reference.put("incus_image", image.get(RuntimeImageModel.INCUS_IMAGE));
        return reference;
    }

    /**
     * @return the id of this server's runtime image the document names by its references, a built-in's under any of its
     *         versions (RuntimeImages.isNamedBy); null when it names none
     * @throws Violations {@code template_import_runtime_image_missing} naming the references no image here holds
     */
    private static @Nullable Integer runtimeImageNamed(@Nullable Object named) {
        if (!(named instanceof Map<?, ?> reference)) return null;
        String docker = trimmed(reference.get("docker_image"));
        String incus = trimmed(reference.get("incus_image"));
        if (docker.isEmpty() && incus.isEmpty()) return null;
        Row otherVersion = null;
        for (Row image : Models.get(RuntimeImageModel.class).find().all()) {
            if (!incus.equals(trimmed(image.get(RuntimeImageModel.INCUS_IMAGE)))) continue;
            if (docker.equals(trimmed(image.get(RuntimeImageModel.DOCKER_IMAGE)))) {
                return image.get(RuntimeImageModel.ID);
            }
            if (RuntimeImages.isNamedBy(image, docker)) otherVersion = image;
        }
        if (otherVersion != null) return otherVersion.get(RuntimeImageModel.ID);
        throw Violations.ofField("runtime_image", reference, HohenheimMicrocopy.VIOLATIONS.of(
            "template_import_runtime_image_missing").withArg("image", docker.isEmpty() ? incus : docker));
    }

    /**
     * The checksum is computed over a CANONICAL form of the body, not its literal
     * bytes: keys sorted, nulls dropped, integral numbers folded to longs -- because
     * the verifier re-serializes what it PARSED, and a JSON round trip legitimately
     * changes number types and key order without changing meaning. Anything that DOES
     * change meaning (a value, a key, an entry) still changes the digest.
     */
    public static @NonNull String checksumOf(@NonNull Map<String, Object> body) {
        return SecureTokens.sha256Hex(Json.stringify(canonical(body)));
    }

    private static @Nullable Object canonical(@Nullable Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            java.util.TreeMap<String, Object> out = new java.util.TreeMap<>();
            map.forEach((key, entry) -> {
                Object canonical = canonical(entry);
                if (canonical != null) {
                    out.put(String.valueOf(key), canonical);
                }
            });
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(canonical(item));
            }
            return out;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            double asDouble = number.doubleValue();
            if (asDouble == Math.rint(asDouble) && !Double.isInfinite(asDouble)) {
                return number.longValue();
            }
            return asDouble;
        }
        return String.valueOf(value);
    }

    // -- import ---------------------------------------------------------------

    /**
     * What an import made: the new template, and each place its document left out as withheld (a secret's value,
     * a setting the exporting reader was not shown), which arrives unset or asked again at create.
     *
     * @param template the new template's id
     * @param leftOut  the withheld places, as the document names them
     */
    public record Imported(int template, @NonNull List<String> leftOut) {

        public Imported {
            leftOut = List.copyOf(leftOut);
        }
    }

    /**
     * Parse, verify and persist an exported document under the name it carries, beside any template of that name.
     * The created template is ALWAYS unapproved; {@code source} records where the operator says it came from.
     *
     * @return the created template row id
     * @throws Violations for an unparseable document, wrong format/version, checksum
     *         mismatch, unknown kind or variable type, or malformed entries
     */
    public int importDocument(@NonNull String json, @Nullable String source) {
        return importDocument(json, source, null, false).template();
    }

    /**
     * The import act ({@code template_import}, the import page): {@link #importDocument(String, String)} under
     * {@code name} when one is given, else the document's own, refused when a template of that name exists.
     *
     * AIDEV-NOTE: found 2026-11-30: an import beside its original made a second template of the same name, and the
     * name could not be changed without breaking the document's checksum. The name given here is no part of the
     * checksummed body; the document is verified as it was written.
     *
     * @throws Violations {@code template_import_name_taken} naming the template that has it, plus every refusal of
     *         the document
     */
    public @NonNull Imported importNamed(@NonNull String json, @Nullable String source, @Nullable String name) {
        return importDocument(json, source, name, true);
    }

    private @NonNull Imported importDocument(@NonNull String json, @Nullable String source, @Nullable String given,
                                             boolean nameUnique) {
        Object parsed;
        try {
            parsed = Zenit.DRY.parse(json);
        } catch (RuntimeException unparseable) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("template_import_unparseable"));
        }
        if (!(parsed instanceof Map<?, ?> document)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("template_import_unparseable"));
        }
        if (!FORMAT.equals(document.get("format"))) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("template_import_format"));
        }
        Object version = document.get("format_version");
        if (!(version instanceof Number number) || number.intValue() != FORMAT_VERSION) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("template_import_version")
                .withArg("version", String.valueOf(version))
                .withArg("supported", FORMAT_VERSION));
        }
        if (!(document.get("template") instanceof Map<?, ?> rawBody)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("template_import_unparseable"));
        }
        Map<String, Object> body = RawValues.map(rawBody);

        // Integrity: the declared checksum must match the body as parsed. A missing or
        // wrong checksum is a refusal, never a shrug -- unverifiable provenance on an
        // artifact that will run code is exactly what this gate exists for.
        String declared = document.get("checksum") instanceof Map<?, ?> checksum
            && checksum.get("value") instanceof String value ? value : null;
        String computed = checksumOf(body);
        if (declared == null || !SecureTokens.constantTimeEquals(declared, computed)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("template_import_checksum"));
        }
        // A document an assistant was answered leaves the declared secrets out: each such question is asked again at
        // create, required and without a default. Every withheld place is named in the import's answer.
        Set<String> askedAgain = new HashSet<>();
        List<String> leftOut = new ArrayList<>();
        if (body.get("withheld") instanceof List<?> withheld) {
            for (Object place : withheld) {
                String said = String.valueOf(place);
                leftOut.add(said);
                if (said.startsWith("variables.") && said.endsWith(".default_value")) {
                    askedAgain.add(said.substring("variables.".length(), said.length() - ".default_value".length()));
                }
            }
        }

        String name = given != null && !given.isBlank() ? given.trim() : trimmed(body.get("name"));
        if (name.isEmpty()) {
            throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("name_required"));
        }
        Row namesake = nameUnique ? Models.get(InstanceTemplateModel.class).find()
            .where(InstanceTemplateModel.NAME.eq(name)).first() : null;
        if (namesake != null) {
            throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("template_import_name_taken")
                .withArg("name", name).withArg("template", RecordCodes.nameUnjudged(InstanceTemplateModel.MODEL_ID,
                    String.valueOf((Object) namesake.get(InstanceTemplateModel.ID)))));
        }
        String kind = trimmed(body.get("kind"));
        Identifier kindId = Identifier.tryParse(kind);
        if (kindId == null || InstanceKindRegistry.registry().get(kindId) == null) {
            throw Violations.ofField("kind", kind,
                HohenheimMicrocopy.VIOLATIONS.of("instance_kind_unknown").withArg("kind", kind));
        }

        // Registered is not the same question as authorable: an imported document must not
        // land a kind the create form deliberately no longer offers.
        InstanceKinds.requireAuthorable(kind);

        List<Map<String, Object>> variables = entryList(body.get("variables"));
        // Each variable's settings typed by its type's schema, in document order, judged before anything is written.
        List<Map<String, Object>> variableSettings = new ArrayList<>();
        for (Map<String, Object> variable : variables) {
            String key = trimmed(variable.get("key"));
            if (!key.matches("^[A-Z][A-Z0-9_]*$")) {
                throw Violations.ofField("key", key, HohenheimMicrocopy.VIOLATIONS.of("variable_key_format"));
            }
            String type = trimmed(variable.get("type"));
            if (VariableTypes.getHandler(type) == null) {
                throw Violations.ofField("type", type,
                    HohenheimMicrocopy.VIOLATIONS.of("variable_type_unknown").withArg("type", type));
            }
            Object role = variable.get("role");
            if (role != null && !InstanceTemplateVariableModel.ROLE.getValues().containsKey(String.valueOf(role))) {
                throw Violations.ofField("role", role, HohenheimMicrocopy.VIOLATIONS.of("variable_role_unknown")
                    .withArg("role", String.valueOf(role)));
            }
            variableSettings.add(InstanceKindFields.typedNumbers(InstanceTemplateVariableModel.SETTINGS, type,
                RawValues.map(variable.get("settings"))));
        }
        List<Map<String, Object>> files = entryList(body.get("files"));
        // The template file model's own rule, judged before anything is written: a refusal at save time would leave
        // the template half imported.
        for (Map<String, Object> file : files) {
            ContainerFileRules.checkedPath("container_path", trimmed(file.get("container_path")));
            ContainerFileRules.checkMode("mode", file.get("mode"));
        }
        // A declared database is judged by the SAME vocabulary the record column stores:
        // an engine token no engine carries fails closed here, never at create time.
        List<Map<String, Object>> databases = entryList(body.get("databases"));
        for (Map<String, Object> database : databases) {
            String engine = trimmed(database.get("engine"));
            if (ManagedDatabase.Engine.forToken(engine) == null) {
                throw Violations.ofField("engine", engine,
                    HohenheimMicrocopy.VIOLATIONS.of("unknown_engine").withArg("engine", engine));
            }
            String prefix = trimmed(database.get("env_prefix"));
            if (!prefix.matches(InstanceDatabaseModel.PREFIX_PATTERN)) {
                throw Violations.ofField("env_prefix", prefix, HohenheimMicrocopy.VIOLATIONS.of("prefix_format"));
            }
        }
        // A declared volume is judged by the SAME rules the create-from-template copy
        // asks, so an unhonourable declaration is refused HERE rather than becoming a
        // template whose every create refuses -- or worse, one whose instances come up
        // with the volumes silently missing.
        List<VolumeDeclaration> volumes = new ArrayList<>(volumeDeclarations(entryList(body.get("volumes"))));
        // A container template exported while it declared named volumes in its settings imports them as volume rows,
        // as M014 converted the stored ones (NamedVolumeSettings), and its settings then carry none.
        Map<String, Object> importedSettings = RawValues.map(body.get("settings"));
        InstanceKindHandler importedKind = InstanceKinds.getHandler(kind);
        if (importedKind != null && importedKind.supportsVolumes()
                && !NamedVolumeSettings.of(importedSettings).isEmpty()) {
            Set<String> named = new HashSet<>();
            volumes.forEach(volume -> named.add(volume.name()));
            NamedVolumeSettings.of(importedSettings).forEach((volumeName, path) -> {
                if (named.add(volumeName)) {
                    volumes.add(new VolumeDeclaration(volumeName, path, null, false));
                }
            });
            importedSettings = NamedVolumeSettings.without(importedSettings);
        }
        InstanceTemplates.requireVolumesDeclarable(importedKind, volumes);
        // A game package is read here, before anything is written: one building on a package this server does not
        // hold is refused in its own words, never imported as a template whose apps draw nothing.
        if (RawValues.map(body.get("settings")).get(GamePackages.SETTING) instanceof String text && !text.isBlank()) {
            GamePackages.parse(text);
        }
        Integer runtimeImageId = runtimeImageNamed(body.get("runtime_image"));

        InstanceTemplateModel templates = Models.get(InstanceTemplateModel.class);
        Row template = templates.createEmptyRow();
        template.set(InstanceTemplateModel.NAME, name);
        template.set(InstanceTemplateModel.DESCRIPTION, text(body.get("description")));
        template.set(InstanceTemplateModel.KIND, kind);
        template.set(InstanceTemplateModel.SETTINGS, InstanceKindFields.typedNumbers(
            InstanceTemplateModel.SETTINGS, kind,
            importedSettings));
        template.set(InstanceTemplateModel.VERSION,
            body.get("version") instanceof Number v && v.intValue() > 0 ? v.intValue() : 1);
        template.set(InstanceTemplateModel.RUNTIME_IMAGE_ID, runtimeImageId);
        template.set(InstanceTemplateModel.INSTALL_IMAGE, text(body.get("install_image")));
        template.set(InstanceTemplateModel.INSTALL_SCRIPT, text(body.get("install_script")));
        template.set(InstanceTemplateModel.UPDATE_SCRIPT, text(body.get("update_script")));
        template.set(InstanceTemplateModel.REINSTALL_POLICY,
            InstanceTemplateModel.REINSTALL_CLEAR.equals(body.get("reinstall_policy"))
                ? InstanceTemplateModel.REINSTALL_CLEAR : InstanceTemplateModel.REINSTALL_PRESERVE);
        // An unknown token fails CLOSED to the column default rather than to a guess;
        // the model then refuses the document if it also carried a readiness line.
        ReadinessKind readinessKind = ReadinessKind.forToken(trimmed(body.get("readiness_kind")));
        template.set(InstanceTemplateModel.READINESS_KIND,
            readinessKind == null ? ReadinessKind.PORT.token() : readinessKind.token());
        template.set(InstanceTemplateModel.READINESS_LINE, text(body.get("readiness_line")));
        template.set(InstanceTemplateModel.READINESS_TARGET, text(body.get("readiness_target")));
        template.set(InstanceTemplateModel.STOP_COMMAND, text(body.get("stop_command")));
        template.set(InstanceTemplateModel.START_COMMAND, text(body.get("start_command")));
        // An unknown stop kind fails CLOSED to the column default, as the readiness kind does.
        StopKind stopKind = StopKind.forToken(trimmed(body.get("stop_kind")));
        if (stopKind != null) {
            template.set(InstanceTemplateModel.STOP_KIND, stopKind.token());
        }
        if (body.get("stop_grace_seconds") instanceof Number grace && grace.intValue() > 0) {
            template.set(InstanceTemplateModel.STOP_GRACE_SECONDS, grace.intValue());
        }
        // NEVER approved by import -- that is the operator's explicit act.
        template.set(InstanceTemplateModel.SOURCE,
            source == null || source.isBlank() ? "import" : source.trim());
        template.set(InstanceTemplateModel.SOURCE_CHECKSUM, computed);
        template.set(InstanceTemplateModel.IMPORTED_AT, Now.instant());
        templates.save(template);
        int templateId = template.get(InstanceTemplateModel.ID);

        InstanceTemplateVariableModel variableModel = Models.get(InstanceTemplateVariableModel.class);
        for (int index = 0; index < variables.size(); index++) {
            Map<String, Object> variable = variables.get(index);
            Row row = variableModel.createEmptyRow();
            row.set(InstanceTemplateVariableModel.TEMPLATE_ID, templateId);
            row.set(InstanceTemplateVariableModel.KEY, trimmed(variable.get("key")));
            row.set(InstanceTemplateVariableModel.LABEL, text(variable.get("label")));
            row.set(InstanceTemplateVariableModel.DESCRIPTION, text(variable.get("description")));
            row.set(InstanceTemplateVariableModel.TYPE, trimmed(variable.get("type")));
            row.set(InstanceTemplateVariableModel.SETTINGS, variableSettings.get(index));
            boolean again = askedAgain.contains(trimmed(variable.get("key")));
            row.set(InstanceTemplateVariableModel.REQUIRED, again || Boolean.TRUE.equals(variable.get("required")));
            row.set(InstanceTemplateVariableModel.DEFAULT_VALUE, again ? null : text(variable.get("default_value")));
            // A role says what an answer does beyond its variable; an unknown one was refused above.
            row.set(InstanceTemplateVariableModel.ROLE, text(variable.get("role")));
            // The document lists the questions in the order they are asked, so its order is their place.
            row.set(InstanceTemplateVariableModel.POSITION, index);
            variableModel.save(row);
        }

        InstanceTemplateFileModel fileModel = Models.get(InstanceTemplateFileModel.class);
        for (Map<String, Object> file : files) {
            Row row = fileModel.createEmptyRow();
            row.set(InstanceTemplateFileModel.TEMPLATE_ID, templateId);
            row.set(InstanceTemplateFileModel.CONTAINER_PATH, trimmed(file.get("container_path")));
            row.set(InstanceTemplateFileModel.CONTENT, text(file.get("content")));
            String mode = trimmed(file.get("mode"));
            row.set(InstanceTemplateFileModel.MODE, mode.isEmpty() ? "0644" : mode);
            fileModel.save(row);
        }

        InstanceTemplateDatabaseModel databaseModel = Models.get(InstanceTemplateDatabaseModel.class);
        for (Map<String, Object> database : databases) {
            Row row = databaseModel.createEmptyRow();
            row.set(InstanceTemplateDatabaseModel.TEMPLATE_ID, templateId);
            row.set(InstanceTemplateDatabaseModel.ENGINE, trimmed(database.get("engine")));
            row.set(InstanceTemplateDatabaseModel.ENV_PREFIX, trimmed(database.get("env_prefix")));
            String image = trimmed(database.get("image"));
            row.set(InstanceTemplateDatabaseModel.IMAGE, image.isEmpty() ? null : image);
            databaseModel.save(row);
        }

        for (VolumeDeclaration volume : volumes) {
            InstanceTemplates.declareVolume(templateId, volume);
        }
        return new Imported(templateId, leftOut);
    }

    // -- plumbing -------------------------------------------------------------

    /**
     * The parsed volume entries as declarations.
     *
     * AIDEV-NOTE: a quota that is present but not a number is REFUSED rather than read as
     * absent -- folding it to null would import the volume with its cap silently dropped,
     * which is the shape of defect this whole document exists to make impossible.
     *
     * @throws Violations {@code volume_quota_invalid} for an unreadable quota
     */
    private static @NonNull List<VolumeDeclaration> volumeDeclarations(
            @NonNull List<Map<String, Object>> entries) {

        List<VolumeDeclaration> declared = new ArrayList<>(entries.size());

        for (Map<String, Object> entry : entries) {
            Object quota = entry.get("quota_bytes");
            if (quota != null && !(quota instanceof Number)) {
                throw Violations.ofField("quota_bytes", quota,
                    HohenheimMicrocopy.VIOLATIONS.of("volume_quota_invalid"));
            }
            declared.add(new VolumeDeclaration(trimmed(entry.get("name")),
                trimmed(entry.get("container_path")),
                quota == null ? null : ((Number) quota).longValue(),
                Boolean.TRUE.equals(entry.get("exclusive")), Boolean.TRUE.equals(entry.get("in_place")),
                Boolean.TRUE.equals(entry.get("managed")), Boolean.TRUE.equals(entry.get("write_once")),
                InsideFolders.from(entry)));
        }
        return declared;
    }

    private static @NonNull List<Map<String, Object>> entryList(@Nullable Object value) {
        List<Map<String, Object>> entries = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    entries.add(RawValues.map(map));
                }
            }
        }
        return entries;
    }

    /** @return the document's text as it carries it, null for none: an import changes no text it stores */
    private static @Nullable String text(@Nullable Object value) {
        return value == null ? null : String.valueOf(value);
    }

}
